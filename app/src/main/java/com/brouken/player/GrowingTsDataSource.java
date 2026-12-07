package com.brouken.player;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.extractor.SeekPoint;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Reads a local recording while its TS file is still being appended.
 *
 * The source deliberately reports an unknown length to Media3. At the current
 * file end it waits briefly for the recorder to append more data instead of
 * immediately returning EOF. Media3's progressive extractor can therefore
 * continue reading the same open file descriptor as the recording grows.
 */
final class GrowingTsDataSource implements DataSource {
    private static final String TAG = "GrowingTsDataSource";

    /**
     * Tracks the active document independently of the playback read position.
     * Its duration estimate is based on the initial file size and the native
     * TS/PCR duration measured by Media3 when the recording is opened.
     */
    static final class FileState {
        private final Context context;
        private Uri uri;
        private long initialLength = C.LENGTH_UNSET;
        private long currentLength = C.LENGTH_UNSET;
        private long baseDurationUs = C.TIME_UNSET;
        private Runnable onChanged;
        private ScheduledExecutorService watcher;

        FileState(Context context) {
            this.context = context.getApplicationContext();
        }

        synchronized void start(Uri uri, long fileLength) {
            this.uri = uri;
            if (initialLength == C.LENGTH_UNSET && fileLength > 0) {
                initialLength = fileLength;
            }
            if (fileLength > currentLength) {
                currentLength = fileLength;
            }
            if (watcher == null) {
                watcher = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "GrowingTsFileWatcher");
                    thread.setDaemon(true);
                    return thread;
                });
                watcher.scheduleWithFixedDelay(this::refreshLength, 1, 1, TimeUnit.SECONDS);
            }
        }

        synchronized void setBaseDurationUs(long durationUs) {
            if (durationUs != C.TIME_UNSET && durationUs > 0) {
                baseDurationUs = durationUs;
            }
            notifyChanged();
        }

        synchronized void setOnChangedListener(Runnable listener) {
            onChanged = listener;
        }

        synchronized long getEstimatedDurationUs() {
            if (baseDurationUs == C.TIME_UNSET || initialLength <= 0
                    || currentLength <= initialLength) {
                return baseDurationUs;
            }
            double addedDurationUs = (double) (currentLength - initialLength)
                    * (double) baseDurationUs / (double) initialLength;
            return baseDurationUs + (long) addedDurationUs;
        }

        synchronized boolean isBeyondInitialDuration(long requestedTimeUs) {
            return baseDurationUs != C.TIME_UNSET && requestedTimeUs > baseDurationUs
                    && currentLength > initialLength && initialLength > 0;
        }

        synchronized SeekPoint getEstimatedSeekPoint(long requestedTimeUs) {
            if (baseDurationUs == C.TIME_UNSET || baseDurationUs <= 0
                    || initialLength <= 0 || currentLength <= initialLength
                    || requestedTimeUs <= baseDurationUs) {
                return null;
            }

            // Start a little before the requested timestamp so the TS parser
            // has a chance to encounter the preceding PES and video keyframe.
            // This avoids running TsExtractor's PCR binary search against the
            // stale file length captured when the recording was first opened.
            long prerollTimeUs = Math.max(0L, requestedTimeUs - 2_000_000L);
            double bytesPerUs = (double) initialLength / (double) baseDurationUs;
            long position = (long) (prerollTimeUs * bytesPerUs);
            long maxPosition = Math.max(0L, currentLength - 188L);
            position = Math.min(position, maxPosition);
            position -= position % 188L;
            // Keep the requested media time for Media3 seek resolution; only
            // the byte position is moved earlier for decoder pre-roll.
            return new SeekPoint(requestedTimeUs, position);
        }

        synchronized void stop() {
            if (watcher != null) {
                watcher.shutdownNow();
                watcher = null;
            }
            onChanged = null;
            uri = null;
        }

        private void refreshLength() {
            Uri currentUri;
            synchronized (this) {
                currentUri = uri;
            }
            if (currentUri == null) return;

            long size = queryCurrentLength(currentUri);
            Runnable listener = null;
            synchronized (this) {
                if (size > currentLength) {
                    currentLength = size;
                    listener = onChanged;
                }
            }
            if (listener != null) {
                listener.run();
            }
        }

        private long queryCurrentLength(Uri target) {
            try {
                if ("file".equalsIgnoreCase(target.getScheme())) {
                    String path = target.getPath();
                    return path == null ? C.LENGTH_UNSET : new File(path).length();
                }
                if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(target.getScheme())) {
                    ParcelFileDescriptor descriptor =
                            context.getContentResolver().openFileDescriptor(target, "r");
                    if (descriptor == null) return C.LENGTH_UNSET;
                    try {
                        return descriptor.getStatSize();
                    } finally {
                        descriptor.close();
                    }
                }
            } catch (Exception error) {
                Log.d(TAG, "Unable to refresh current recording length", error);
            }
            return C.LENGTH_UNSET;
        }

        private void notifyChanged() {
            Runnable listener = onChanged;
            if (listener != null) listener.run();
        }
    }
    private static final long EOF_POLL_INTERVAL_MS = 250L;
    private static final long END_OF_GROWTH_TIMEOUT_MS = 60_000L;
    private static final long REOPEN_AT_EOF_INTERVAL_MS = 1_000L;

    private final Context context;
    private final FileState fileState;
    private final List<TransferListener> transferListeners = new ArrayList<>();

    private FileInputStream inputStream;
    private ParcelFileDescriptor parcelFileDescriptor;
    private DataSpec openedDataSpec;
    private Uri openedUri;
    private long bytesRemaining = C.LENGTH_UNSET;
    private long lastDataReadMs;
    private long currentPosition;
    private long lastReopenAttemptMs;
    private boolean opened;
    private boolean transferStarted;
    private volatile boolean closed;

    GrowingTsDataSource(Context context, FileState fileState) {
        this.context = context.getApplicationContext();
        this.fileState = fileState;
    }

    static final class Factory implements DataSource.Factory {
        private final Context context;
        private final FileState fileState;

        Factory(Context context, FileState fileState) {
            this.context = context.getApplicationContext();
            this.fileState = fileState;
        }

        @Override
        public DataSource createDataSource() {
            return new GrowingTsDataSource(context, fileState);
        }
    }

    @Override
    public synchronized void addTransferListener(TransferListener listener) {
        if (listener != null && !transferListeners.contains(listener)) {
            transferListeners.add(listener);
        }
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        close();

        openedDataSpec = dataSpec;
        openedUri = dataSpec.uri;
        closed = false;
        // Ignore the fixed length captured by Media3 on the first open. This
        // source must remain readable past that boundary as the recorder grows.
        bytesRemaining = C.LENGTH_UNSET;
        lastDataReadMs = SystemClock.elapsedRealtime();
        currentPosition = dataSpec.position;
        lastReopenAttemptMs = 0L;

        notifyInitializing(dataSpec);

        long initialLength = C.LENGTH_UNSET;
        String scheme = openedUri.getScheme();
        if ("file".equalsIgnoreCase(scheme)) {
            String path = openedUri.getPath();
            if (path == null) {
                throw new IOException("Local TS recording has no file path");
            }
            File recordingFile = new File(path);
            initialLength = recordingFile.length();
            inputStream = new FileInputStream(recordingFile);
        } else if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)) {
            parcelFileDescriptor = context.getContentResolver().openFileDescriptor(openedUri, "r");
            if (parcelFileDescriptor == null) {
                throw new IOException("Unable to open local TS recording");
            }
            initialLength = parcelFileDescriptor.getStatSize();
            inputStream = new ParcelFileDescriptor.AutoCloseInputStream(parcelFileDescriptor);
        } else {
            throw new IOException("Unsupported local recording URI scheme: " + scheme);
        }

        try {
            // ProgressiveMediaPeriod reopens the source at the supplied byte
            // position after a seek. A seekable descriptor is required.
            inputStream.getChannel().position(dataSpec.position);
        } catch (IOException | UnsupportedOperationException error) {
            close();
            throw new IOException("Local recording provider does not support byte seeking", error);
        }

        fileState.start(openedUri, initialLength);
        opened = true;
        transferStarted = true;
        notifyStarted(dataSpec);
        Log.d(TAG, "Opened growing TS source: position=" + dataSpec.position
                + ", reportedLength=unknown");
        // Expose the size captured at open to TsExtractor so it can scan the
        // recording's tail for PCR timestamps and build a seek map for the
        // entire already-recorded programme. read() deliberately does not cap
        // reads at this size: it keeps waiting at EOF and can deliver appended
        // bytes while the recording is still active.
        Log.d(TAG, "Initial TS length for duration scan: " + initialLength);
        if (initialLength > 0) {
            long remainingLength = Math.max(0L, initialLength - dataSpec.position);
            return dataSpec.length == C.LENGTH_UNSET
                    ? remainingLength : Math.min(remainingLength, dataSpec.length);
        }
        return C.LENGTH_UNSET;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (!opened || inputStream == null) {
            throw new IOException("Growing TS source is not open");
        }
        if (closed) return C.RESULT_END_OF_INPUT;
        if (bytesRemaining == 0) return C.RESULT_END_OF_INPUT;

        while (!closed) {
            int read;
            try {
                read = inputStream.read(buffer, offset,
                        bytesRemaining == C.LENGTH_UNSET
                                ? length
                                : (int) Math.min((long) length, bytesRemaining));
            } catch (IOException error) {
                if (closed) return C.RESULT_END_OF_INPUT;
                throw error;
            }

            if (read > 0) {
                lastDataReadMs = SystemClock.elapsedRealtime();
                currentPosition += read;
                if (bytesRemaining != C.LENGTH_UNSET) {
                    bytesRemaining -= read;
                }
                notifyBytesTransferred(read);
                return read;
            }

            if (read == 0) {
                continue;
            }

            // A regular file descriptor can be read again after another
            // process appends bytes to the same file. Do not signal EOF at the
            // first end-of-file observation.
            long nowMs = SystemClock.elapsedRealtime();
            long idleMs = nowMs - lastDataReadMs;
            if (bytesRemaining != C.LENGTH_UNSET || idleMs >= END_OF_GROWTH_TIMEOUT_MS) {
                Log.d(TAG, "TS recording reached stable EOF after " + idleMs + " ms");
                return C.RESULT_END_OF_INPUT;
            }

            // SAF providers may expose a snapshot-backed descriptor whose EOF
            // never advances when another app appends to the document. Reopen
            // the same URI periodically and resume at the exact byte offset.
            if (nowMs - lastReopenAttemptMs >= REOPEN_AT_EOF_INTERVAL_MS) {
                lastReopenAttemptMs = nowMs;
                reopenAtCurrentPosition();
            }

            try {
                Thread.sleep(EOF_POLL_INTERVAL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for TS recording growth", interrupted);
            }
        }

        return C.RESULT_END_OF_INPUT;
    }

    private void reopenAtCurrentPosition() throws IOException {
        if (closed || openedUri == null) return;
        FileInputStream replacement = null;
        ParcelFileDescriptor replacementDescriptor = null;
        String scheme = openedUri.getScheme();
        try {
            if ("file".equalsIgnoreCase(scheme)) {
                String path = openedUri.getPath();
                if (path == null) return;
                replacement = new FileInputStream(new File(path));
            } else if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)) {
                replacementDescriptor = context.getContentResolver()
                        .openFileDescriptor(openedUri, "r");
                if (replacementDescriptor == null) return;
                replacement = new ParcelFileDescriptor.AutoCloseInputStream(replacementDescriptor);
            } else {
                return;
            }
            replacement.getChannel().position(currentPosition);
            FileInputStream previous = inputStream;
            inputStream = replacement;
            parcelFileDescriptor = replacementDescriptor;
            replacement = null;
            if (previous != null) previous.close();
            Log.d(TAG, "Reopened growing TS at byte " + currentPosition);
        } catch (IOException | UnsupportedOperationException error) {
            if (replacement != null) {
                try { replacement.close(); } catch (IOException ignored) { }
            } else if (replacementDescriptor != null) {
                try { replacementDescriptor.close(); } catch (IOException ignored) { }
            }
            Log.d(TAG, "Could not refresh TS descriptor at byte " + currentPosition, error);
        }
    }

    @Override
    public Uri getUri() {
        return openedUri;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return Collections.emptyMap();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        IOException closeError = null;
        FileInputStream stream = inputStream;
        inputStream = null;
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException error) {
                closeError = error;
            }
        }
        parcelFileDescriptor = null;
        opened = false;
        bytesRemaining = C.LENGTH_UNSET;
        openedUri = null;
        if (transferStarted) {
            transferStarted = false;
            notifyEnded();
        }
        if (closeError != null) throw closeError;
    }

    private void notifyInitializing(DataSpec dataSpec) {
        for (TransferListener listener : new ArrayList<>(transferListeners)) {
            listener.onTransferInitializing(this, dataSpec, false);
        }
    }

    private void notifyStarted(DataSpec dataSpec) {
        for (TransferListener listener : new ArrayList<>(transferListeners)) {
            listener.onTransferStart(this, dataSpec, false);
        }
    }

    private void notifyBytesTransferred(int bytes) {
        DataSpec spec = openedDataSpec;
        for (TransferListener listener : new ArrayList<>(transferListeners)) {
            listener.onBytesTransferred(this, spec, false, bytes);
        }
    }

    private void notifyEnded() {
        for (TransferListener listener : new ArrayList<>(transferListeners)) {
            listener.onTransferEnd(this, openedDataSpec, false);
        }
        openedDataSpec = null;
    }
}
