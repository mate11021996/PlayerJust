package com.brouken.player;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * Diagnostic-only monitor for local files opened by an external player.
 *
 * It records whether a USB-backed document grows while playback is active.
 * It deliberately does not alter Media3 playback, its timeline, or seeking.
 */
final class LocalRecordingDiagnostics {
    private static final long SAMPLE_INTERVAL_MS = 2500L;
    private static final long HEARTBEAT_INTERVAL_MS = 30_000L;

    private final Context context;
    private final Uri uri;
    private final String suppliedMimeType;
    private final String scheme;
    private final String authority;

    private HandlerThread thread;
    private volatile Handler handler;
    private long previousSize = -1L;
    private long previousModifiedMs = -1L;
    private long lastGrowthRealtimeMs;
    private long lastHeartbeatRealtimeMs;
    private boolean firstSample = true;

    private final Runnable sampleTask = new Runnable() {
        @Override
        public void run() {
            if (handler == null) return;

            Snapshot snapshot = readSnapshot();
            long now = SystemClock.elapsedRealtime();

            if (firstSample) {
                firstSample = false;
                lastGrowthRealtimeMs = now;
                lastHeartbeatRealtimeMs = now;
                HlsDiagnostics.log("LOCAL_RECORDING_SOURCE"
                        + " scheme=" + safe(scheme)
                        + " authority=" + safe(authority)
                        + " extension=" + safe(snapshot.extension)
                        + " mime=" + safe(snapshot.mimeType)
                        + " sizeBytes=" + snapshot.sizeBytes
                        + " modifiedMs=" + snapshot.modifiedMs
                        + " sizeAvailable=" + (snapshot.sizeBytes >= 0L)
                        + " transportStreamCandidate=" + snapshot.transportStreamCandidate);
            } else {
                boolean sizeChanged = snapshot.sizeBytes >= 0L
                        && snapshot.sizeBytes != previousSize;
                boolean modifiedChanged = snapshot.modifiedMs >= 0L
                        && snapshot.modifiedMs != previousModifiedMs;

                if (sizeChanged || modifiedChanged) {
                    long delta = previousSize >= 0L && snapshot.sizeBytes >= 0L
                            ? snapshot.sizeBytes - previousSize : 0L;
                    lastGrowthRealtimeMs = now;
                    HlsDiagnostics.log("LOCAL_RECORDING_FILE_CHANGED"
                            + " sizeBytes=" + snapshot.sizeBytes
                            + " deltaBytes=" + delta
                            + " sizeChanged=" + sizeChanged
                            + " modifiedChanged=" + modifiedChanged
                            + " modifiedMs=" + snapshot.modifiedMs);
                } else if (now - lastHeartbeatRealtimeMs >= HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatRealtimeMs = now;
                    HlsDiagnostics.log("LOCAL_RECORDING_FILE_SAMPLE"
                            + " sizeBytes=" + snapshot.sizeBytes
                            + " modifiedMs=" + snapshot.modifiedMs
                            + " unchangedForMs=" + (now - lastGrowthRealtimeMs));
                }
            }

            if (snapshot.sizeBytes >= 0L) previousSize = snapshot.sizeBytes;
            if (snapshot.modifiedMs >= 0L) previousModifiedMs = snapshot.modifiedMs;

            Handler activeHandler = handler;
            if (activeHandler != null) {
                activeHandler.postDelayed(this, SAMPLE_INTERVAL_MS);
            }
        }
    };

    static LocalRecordingDiagnostics start(Context context, Uri uri, String mimeType) {
        if (context == null || uri == null) return null;
        String scheme = uri.getScheme();
        if (!ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)
                && !ContentResolver.SCHEME_FILE.equalsIgnoreCase(scheme)) {
            return null;
        }

        LocalRecordingDiagnostics diagnostics =
                new LocalRecordingDiagnostics(context, uri, mimeType);
        diagnostics.startMonitoring();
        return diagnostics;
    }

    private LocalRecordingDiagnostics(Context context, Uri uri, String mimeType) {
        this.context = context.getApplicationContext();
        this.uri = uri;
        this.suppliedMimeType = mimeType;
        this.scheme = uri.getScheme();
        this.authority = uri.getAuthority();
    }

    private void startMonitoring() {
        thread = new HandlerThread("LocalRecordingDiagnostics");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(sampleTask);
    }

    void stop() {
        Handler activeHandler = handler;
        handler = null;
        if (activeHandler != null) {
            activeHandler.removeCallbacksAndMessages(null);
        }
        HandlerThread activeThread = thread;
        thread = null;
        if (activeThread != null) {
            activeThread.quitSafely();
        }
        HlsDiagnostics.log("LOCAL_RECORDING_DIAGNOSTICS_STOPPED");
    }

    private Snapshot readSnapshot() {
        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(scheme)) {
            String path = uri.getPath();
            if (path == null || path.length() == 0) {
                path = uri.getSchemeSpecificPart();
            }
            File file = path == null ? null : new File(path);
            if (file == null || !file.exists()) {
                String fileExtension = extension(path);
                return new Snapshot(-1L, -1L, fileExtension, suppliedMimeType,
                        isTransportStream(fileExtension, suppliedMimeType));
            }
            String fileExtension = extension(file.getName());
            return new Snapshot(file.length(), file.lastModified(), fileExtension,
                    suppliedMimeType, isTransportStream(fileExtension, suppliedMimeType));
        }

        String displayName = null;
        String mimeType = suppliedMimeType;
        long sizeBytes = -1L;
        long modifiedMs = -1L;
        ContentResolver resolver = context.getContentResolver();

        if (mimeType == null || mimeType.length() == 0) {
            try {
                mimeType = resolver.getType(uri);
            } catch (RuntimeException ignored) {
                // Some document providers do not implement MIME lookup.
            }
        }

        Cursor cursor = null;
        try {
            String[] projection = new String[] {
                    OpenableColumns.DISPLAY_NAME,
                    OpenableColumns.SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
            };
            cursor = resolver.query(uri, projection, null, null, null);
        } catch (Exception ignored) {
            closeQuietly(cursor);
            cursor = null;
        }

        if (cursor == null) {
            try {
                cursor = resolver.query(uri,
                        new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                        null, null, null);
            } catch (Exception ignored) {
                cursor = null;
            }
        }

        if (cursor != null) {
            try {
                if (cursor.moveToFirst()) {
                    int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE);
                    int modifiedColumn = cursor.getColumnIndex(
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) {
                        displayName = cursor.getString(nameColumn);
                    }
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) {
                        sizeBytes = cursor.getLong(sizeColumn);
                    }
                    if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) {
                        modifiedMs = cursor.getLong(modifiedColumn);
                    }
                }
            } catch (Exception ignored) {
                // A provider can expose columns but fail while reading a row.
            } finally {
                closeQuietly(cursor);
            }
        }

        if (sizeBytes < 0L) {
            AssetFileDescriptor descriptor = null;
            try {
                descriptor = resolver.openAssetFileDescriptor(uri, "r");
                if (descriptor != null) sizeBytes = descriptor.getLength();
            } catch (Exception ignored) {
                // The provider may not expose an asset descriptor.
            } finally {
                if (descriptor != null) {
                    try {
                        descriptor.close();
                    } catch (IOException ignored) {
                        // Diagnostic-only close failure.
                    }
                }
            }
        }

        if (displayName == null || displayName.length() == 0) {
            displayName = uri.getLastPathSegment();
        }

        String extension = extension(displayName);
        return new Snapshot(sizeBytes, modifiedMs, extension, mimeType,
                isTransportStream(extension, mimeType));
    }

    private static boolean isTransportStream(String extension, String mimeType) {
        return "ts".equals(extension) || "m2ts".equals(extension) || "mts".equals(extension)
                || (mimeType != null
                    && mimeType.toLowerCase(Locale.ROOT).contains("mp2t"));
    }

    private static String extension(String name) {
        if (name == null) return "unknown";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        int dot = name.lastIndexOf('.');
        if (dot <= slash || dot == name.length() - 1) return "unknown";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String safe(String value) {
        if (value == null || value.length() == 0) return "unknown";
        return value.replace(' ', '_').replace('\n', '_').replace('\r', '_');
    }

    private static void closeQuietly(Cursor cursor) {
        if (cursor != null) {
            try {
                cursor.close();
            } catch (Exception ignored) {
                // Ignore a diagnostic cursor close failure.
            }
        }
    }

    private static final class Snapshot {
        final long sizeBytes;
        final long modifiedMs;
        final String extension;
        final String mimeType;
        final boolean transportStreamCandidate;

        Snapshot(long sizeBytes, long modifiedMs, String extension, String mimeType) {
            this(sizeBytes, modifiedMs, extension, mimeType, false);
        }

        Snapshot(long sizeBytes, long modifiedMs, String extension, String mimeType,
                 boolean transportStreamCandidate) {
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.extension = extension;
            this.mimeType = mimeType;
            this.transportStreamCandidate = transportStreamCandidate;
        }
    }
}
