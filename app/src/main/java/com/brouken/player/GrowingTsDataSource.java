/*
 * Copyright (C) 2026 OpenAI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.brouken.player;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSpec;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;

/**
 * Data source for an actively growing local MPEG-TS recording.
 *
 * <p>Unlike the normal content/file data sources, this source waits briefly at the current end
 * of the file and reopens the descriptor when the provider reports that more bytes were appended.
 */
final class GrowingTsDataSource extends BaseDataSource {
    private static final long POLL_INTERVAL_MS = 400L;
    private static final long SIZE_CHECK_INTERVAL_MS = 1500L;
    private static final long FINISHED_AFTER_NO_GROWTH_MS = 20_000L;

    static final class State implements androidx.media3.extractor.ts.GrowingTsExtractor.LengthProvider {
        private volatile long length = C.LENGTH_UNSET;

        @Override
        public long getLength() {
            return length;
        }

        void updateLength(long value) {
            if (value >= 0L) {
                length = value;
            }
        }
    }

    static final class Factory implements androidx.media3.datasource.DataSource.Factory {
        private final Context context;
        private final State state = new State();

        Factory(Context context) {
            this.context = context.getApplicationContext();
        }

        @Override
        public GrowingTsDataSource createDataSource() {
            return new GrowingTsDataSource(context, state);
        }

        State getState() {
            return state;
        }
    }

    private final Context context;
    private final State state;

    @Nullable private Uri uri;
    @Nullable private FileInputStream inputStream;
    @Nullable private AssetFileDescriptor assetFileDescriptor;
    private long position;
    private long bytesReadThisOpen;
    private long requestedLength;
    private long lastKnownLength = C.LENGTH_UNSET;
    private long lastGrowthRealtimeMs;
    private long lastSizeCheckRealtimeMs;
    private boolean hasGrown;
    private volatile boolean closed;
    private boolean opened;

    private GrowingTsDataSource(Context context, State state) {
        super(/* isNetwork= */ false);
        this.context = context;
        this.state = state;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        transferInitializing(dataSpec);
        uri = dataSpec.uri;
        position = dataSpec.position;
        bytesReadThisOpen = 0L;
        requestedLength = dataSpec.length;
        closed = false;

        long length = readCurrentLength();
        if (length < 0L) {
            throw new IOException("Unable to read the current size of the TS recording");
        }
        if (position > length) {
            throw new IOException("Requested TS recording position is beyond the current file size");
        }

        lastKnownLength = length;
        lastGrowthRealtimeMs = SystemClock.elapsedRealtime();
        lastSizeCheckRealtimeMs = lastGrowthRealtimeMs;
        hasGrown = false;
        state.updateLength(length);
        openDescriptorAt(position);
        opened = true;
        transferStarted(dataSpec);

        long available = Math.max(0L, length - position);
        return requestedLength == C.LENGTH_UNSET ? available : Math.min(available, requestedLength);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (requestedLength != C.LENGTH_UNSET && bytesReadThisOpen >= requestedLength) {
            return C.RESULT_END_OF_INPUT;
        }

        int requested = length;
        if (requestedLength != C.LENGTH_UNSET) {
            requested = (int) Math.min((long) requested, requestedLength - bytesReadThisOpen);
        }

        while (!closed) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Growing TS read interrupted");
            }

            FileInputStream stream = inputStream;
            if (stream == null) {
                throw new IOException("TS recording stream is not open");
            }

            int bytesRead = stream.read(buffer, offset, requested);
            if (bytesRead > 0) {
                position += bytesRead;
                bytesReadThisOpen += bytesRead;
                bytesTransferred(bytesRead);
                refreshLengthIfDue();
                return bytesRead;
            }

            if (bytesRead == 0) {
                return 0;
            }

            // EOF can be temporary: the recording application may still be appending to the file.
            long currentLength = readCurrentLength();
            if (currentLength >= 0L) {
                state.updateLength(currentLength);
                if (currentLength > lastKnownLength) {
                    lastKnownLength = currentLength;
                    lastGrowthRealtimeMs = SystemClock.elapsedRealtime();
                    hasGrown = true;
                }
            }

            if (currentLength > position) {
                // A provider may expose a snapshot descriptor. Reopen at the exact byte offset so
                // newly appended data is visible without restarting playback.
                openDescriptorAt(position);
                continue;
            }

            if (!hasGrown
                    || SystemClock.elapsedRealtime() - lastGrowthRealtimeMs
                    >= FINISHED_AFTER_NO_GROWTH_MS) {
                return C.RESULT_END_OF_INPUT;
            }

            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Growing TS wait interrupted");
            }
        }

        return C.RESULT_END_OF_INPUT;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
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
            } catch (IOException e) {
                closeError = e;
            }
        }
        assetFileDescriptor = null;
        uri = null;
        if (opened) {
            opened = false;
            transferEnded();
        }
        if (closeError != null) {
            throw closeError;
        }
    }

    private void openDescriptorAt(long bytePosition) throws IOException {
        closeCurrentDescriptor();
        if (closed) {
            throw new InterruptedIOException("Growing TS source closed");
        }

        Uri sourceUri = uri;
        if (sourceUri == null) {
            throw new IOException("Missing TS recording URI");
        }

        String scheme = sourceUri.getScheme();
        FileInputStream stream;
        long startOffset = 0L;

        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(scheme)) {
            String path = sourceUri.getPath();
            if (path == null) {
                throw new IOException("Invalid file URI");
            }
            stream = new FileInputStream(new File(path));
        } else if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)) {
            AssetFileDescriptor afd =
                    context.getContentResolver().openAssetFileDescriptor(sourceUri, "r");
            if (afd == null) {
                throw new IOException("Unable to open TS recording content URI");
            }
            assetFileDescriptor = afd;
            startOffset = afd.getStartOffset();
            try {
                stream = afd.createInputStream();
            } catch (IOException | RuntimeException e) {
                assetFileDescriptor = null;
                try {
                    afd.close();
                } catch (IOException ignored) {
                }
                if (e instanceof IOException) {
                    throw (IOException) e;
                }
                throw new IOException("Unable to open TS recording input stream", e);
            }
        } else {
            throw new IOException("Unsupported URI scheme for growing TS recording: " + scheme);
        }

        try {
            FileChannel channel = stream.getChannel();
            channel.position(startOffset + bytePosition);
            inputStream = stream;
        } catch (IOException | RuntimeException e) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
            assetFileDescriptor = null;
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("TS recording provider does not support byte seeking", e);
        }
    }

    private void closeCurrentDescriptor() throws IOException {
        FileInputStream stream = inputStream;
        inputStream = null;
        if (stream != null) {
            stream.close();
        }
        assetFileDescriptor = null;
    }

    private void refreshLengthIfDue() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastSizeCheckRealtimeMs < SIZE_CHECK_INTERVAL_MS) {
            return;
        }
        lastSizeCheckRealtimeMs = now;
        long currentLength = readCurrentLength();
        if (currentLength < 0L) {
            return;
        }
        state.updateLength(currentLength);
        if (currentLength > lastKnownLength) {
            lastKnownLength = currentLength;
            lastGrowthRealtimeMs = now;
            hasGrown = true;
        }
    }

    private long readCurrentLength() {
        Uri sourceUri = uri;
        if (sourceUri == null) {
            return C.LENGTH_UNSET;
        }

        String scheme = sourceUri.getScheme();
        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(scheme)) {
            String path = sourceUri.getPath();
            return path == null ? C.LENGTH_UNSET : new File(path).length();
        }

        if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)) {
            Cursor cursor = null;
            try {
                cursor = context.getContentResolver().query(
                        sourceUri,
                        new String[] {OpenableColumns.SIZE},
                        null,
                        null,
                        null);
                if (cursor != null && cursor.moveToFirst()) {
                    int column = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (column >= 0 && !cursor.isNull(column)) {
                        long length = cursor.getLong(column);
                        if (length >= 0L) {
                            return length;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Fall through to the last known size if the provider temporarily fails.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
        }
        return lastKnownLength;
    }
}
