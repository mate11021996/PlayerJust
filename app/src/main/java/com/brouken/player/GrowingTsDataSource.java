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

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
    private static final long EOF_POLL_INTERVAL_MS = 250L;
    private static final long END_OF_GROWTH_TIMEOUT_MS = 15_000L;

    private final Context context;
    private final List<TransferListener> transferListeners = new ArrayList<>();

    private FileInputStream inputStream;
    private ParcelFileDescriptor parcelFileDescriptor;
    private DataSpec openedDataSpec;
    private Uri openedUri;
    private long bytesRemaining = C.LENGTH_UNSET;
    private long lastDataReadMs;
    private boolean opened;
    private boolean transferStarted;
    private volatile boolean closed;

    GrowingTsDataSource(Context context) {
        this.context = context.getApplicationContext();
    }

    static final class Factory implements DataSource.Factory {
        private final Context context;

        Factory(Context context) {
            this.context = context.getApplicationContext();
        }

        @Override
        public DataSource createDataSource() {
            return new GrowingTsDataSource(context);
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
        bytesRemaining = dataSpec.length;
        lastDataReadMs = SystemClock.elapsedRealtime();

        notifyInitializing(dataSpec);

        String scheme = openedUri.getScheme();
        if ("file".equalsIgnoreCase(scheme)) {
            String path = openedUri.getPath();
            if (path == null) {
                throw new IOException("Local TS recording has no file path");
            }
            inputStream = new FileInputStream(new File(path));
        } else if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)) {
            parcelFileDescriptor = context.getContentResolver().openFileDescriptor(openedUri, "r");
            if (parcelFileDescriptor == null) {
                throw new IOException("Unable to open local TS recording");
            }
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

        opened = true;
        transferStarted = true;
        notifyStarted(dataSpec);
        Log.d(TAG, "Opened growing TS source: position=" + dataSpec.position
                + ", reportedLength=unknown");
        // Unknown length prevents ProgressiveMediaPeriod from treating the
        // initial file size as the final length of the recording.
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
            long idleMs = SystemClock.elapsedRealtime() - lastDataReadMs;
            if (bytesRemaining != C.LENGTH_UNSET || idleMs >= END_OF_GROWTH_TIMEOUT_MS) {
                Log.d(TAG, "TS recording reached stable EOF after " + idleMs + " ms");
                return C.RESULT_END_OF_INPUT;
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
