package com.brouken.player;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.hls.HlsDataSourceFactory;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker;
import androidx.media3.exoplayer.upstream.CmcdConfiguration;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * Keeps HLS manifests and media segments resilient to short IPTV transport failures.
 * Complete manifests are validated before Media3 receives them, while interrupted
 * segment reads resume at the byte offset already delivered to the extractor.
 */
final class CatchupHlsRecovery {
    private static final String TAG = "CatchupHlsRecovery";
    // Keep the retry window shorter than the old 4.2-second sequence.
    // The live playlist is refreshed independently by Media3's tracker.
    private static final long[] RETRY_DELAYS_MS = {500, 1000, 1800};
    private CatchupHlsRecovery() {}

    static HlsMediaSource.Factory createFactory(
            GrowingHlsDataSource.Factory growingDataSourceFactory,
            boolean enable404Recovery,
            boolean enableBackgroundPlaylistRefresh) {
        RecoveryController controller = new RecoveryController(enableBackgroundPlaylistRefresh);
        controller.setPlaylistDataSourceFactory(growingDataSourceFactory);

        HlsDataSourceFactory hlsDataSourceFactory = dataType -> {
            DataSource source = growingDataSourceFactory.createDataSource();
            if (dataType == C.DATA_TYPE_MANIFEST) {
                return new PlaylistTrackingDataSource(source, controller, enableBackgroundPlaylistRefresh);
            }
            if (enable404Recovery && dataType == C.DATA_TYPE_MEDIA) {
                return new SegmentRetryDataSource(source, controller);
            }
            return source;
        };

        HlsMediaSource.Factory factory = new HlsMediaSource.Factory(hlsDataSourceFactory);
        if (enable404Recovery) {
            factory.setPlaylistTrackerFactory(
                    (dataSourceFactory, loadErrorHandlingPolicy, playlistParserFactory, cmcdConfiguration) -> {
                        HlsPlaylistTracker delegate = DefaultHlsPlaylistTracker.FACTORY.createTracker(
                                dataSourceFactory,
                                loadErrorHandlingPolicy,
                                playlistParserFactory,
                                cmcdConfiguration);
                        HlsPlaylistTracker lifecycleAwareTracker = (HlsPlaylistTracker) Proxy.newProxyInstance(
                                HlsPlaylistTracker.class.getClassLoader(),
                                new Class<?>[] {HlsPlaylistTracker.class},
                                (proxy, method, args) -> {
                                    if ("stop".equals(method.getName())) {
                                        controller.stopBackgroundPlaylistRefresh();
                                    }
                                    try {
                                        return method.invoke(delegate, args);
                                    } catch (InvocationTargetException invocationError) {
                                        throw invocationError.getCause();
                                    }
                                });
                        controller.setTracker(lifecycleAwareTracker);
                        return lifecycleAwareTracker;
                    });
        }
        return factory;
    }

    private static String safeUri(Uri uri) {
        if (uri == null) return "null";
        String path = uri.getPath();
        String suffix = "";
        if (path != null) {
            int dot = path.lastIndexOf('.');
            if (dot > path.lastIndexOf('/')) suffix = path.substring(dot);
            if (suffix.length() > 12) suffix = "";
        }
        java.util.Set<String> keys = new java.util.TreeSet<>(uri.getQueryParameterNames());
        return uri.getScheme() + "://" + uri.getHost()
                + " [pathSegments=" + uri.getPathSegments().size()
                + ", suffix=" + suffix + ", queryKeys=" + keys + "]";
    }

    private static String contentType(Map<String, List<String>> headers) {
        if (headers == null) return "unknown";
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return "missing";
    }


    private static boolean isTransient(IOException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) current).responseCode;
                if (code == 408 || code == 425 || code == 429
                        || code == 500 || code == 502 || code == 503 || code == 504) {
                    return true;
                }
            }
            if (current instanceof SocketTimeoutException
                    || current instanceof SocketException
                    || current instanceof UnknownHostException
                    || current instanceof EOFException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isExpiredSegment(IOException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) current).responseCode;
                return code == 401 || code == 403 || code == 404 || code == 410;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void closeQuietly(DataSource source) {
        try {
            source.close();
        } catch (IOException ignored) {
            // A failed request may not have acquired a connection.
        }
    }

    private static void sleepBeforeRetry(long waitMs, String operation) throws IOException {
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while retrying " + operation, interrupted);
        }
    }

    private static DataSpec resumeAt(DataSpec original, long bytesRead) {
        long remainingLength = original.length == C.LENGTH_UNSET
                ? C.LENGTH_UNSET : Math.max(0L, original.length - bytesRead);
        return original.buildUpon()
                .setPosition(original.position + bytesRead)
                .setLength(remainingLength)
                .build();
    }

    private static final class RecoveryController {
        private static final long BACKGROUND_REFRESH_INTERVAL_MS = 2000L;
        private static final long BACKGROUND_REFRESH_INITIAL_DELAY_MS = 700L;

        private final boolean enableBackgroundPlaylistRefresh;
        private volatile BackgroundPlaylistRefreshRunnable backgroundRefreshRunnable;
        private volatile HlsPlaylistTracker tracker;
        private volatile Handler trackerHandler;
        private volatile DataSource.Factory playlistDataSourceFactory;
        private volatile DataSpec activePlaylistDataSpec;
        private volatile Uri activePlaylistRequestUri;
        private volatile Uri activePlaylistUri;
        private final Map<String, PlaylistSnapshot> playlistSnapshots = new HashMap<>();

        private static final class PlaylistSnapshot {
            final long version;
            final Map<Long, Uri> segmentsBySequence;
            final Map<String, Long> sequenceByUri;

            PlaylistSnapshot(long version, Map<Long, Uri> segmentsBySequence) {
                this.version = version;
                this.segmentsBySequence = segmentsBySequence;
                this.sequenceByUri = new HashMap<>();
                for (Map.Entry<Long, Uri> entry : segmentsBySequence.entrySet()) {
                    sequenceByUri.put(entry.getValue().toString(), entry.getKey());
                }
            }
        }

        private long playlistVersion;

        RecoveryController(boolean enableBackgroundPlaylistRefresh) {
            this.enableBackgroundPlaylistRefresh = enableBackgroundPlaylistRefresh;
        }

        private void startBackgroundPlaylistRefresh() {
            if (!enableBackgroundPlaylistRefresh || activePlaylistRequestUri == null
                    || tracker == null || trackerHandler == null) {
                return;
            }
            synchronized (this) {
                if (backgroundRefreshRunnable != null) return;
                BackgroundPlaylistRefreshRunnable runnable =
                        new BackgroundPlaylistRefreshRunnable(this, trackerHandler);
                backgroundRefreshRunnable = runnable;
                trackerHandler.postDelayed(runnable, BACKGROUND_REFRESH_INITIAL_DELAY_MS);
                Log.i(TAG, "Started background catch-up playlist refresh every "
                        + BACKGROUND_REFRESH_INTERVAL_MS + " ms");
            }
        }

        private void stopBackgroundPlaylistRefresh() {
            Handler handler = trackerHandler;
            BackgroundPlaylistRefreshRunnable runnable = backgroundRefreshRunnable;
            backgroundRefreshRunnable = null;
            if (handler != null && runnable != null) {
                handler.removeCallbacks(runnable);
                Log.i(TAG, "Stopped background catch-up playlist refresh");
            }
        }

        private void refreshPlaylistInBackground() {
            HlsPlaylistTracker currentTracker = tracker;
            Uri requestUri = activePlaylistRequestUri;
            if (currentTracker == null || requestUri == null) return;
            try {
                // Use the original URI registered by Media3, not the redirect target.
                // Media3 ignores this call while the same playlist request is in flight.
                currentTracker.refreshPlaylist(requestUri);
            } catch (RuntimeException error) {
                Log.w(TAG, "Background catch-up playlist refresh failed for "
                        + safeUri(requestUri), error);
            }
        }

        private static final class BackgroundPlaylistRefreshRunnable implements Runnable {
            private final WeakReference<RecoveryController> controllerReference;
            private final Handler handler;

            BackgroundPlaylistRefreshRunnable(RecoveryController controller, Handler handler) {
                controllerReference = new WeakReference<>(controller);
                this.handler = handler;
            }

            @Override
            public void run() {
                RecoveryController controller = controllerReference.get();
                if (controller == null) return;
                controller.refreshPlaylistInBackground();
                // Weak reference prevents the main looper from retaining a released player.
                if (controller.tracker != null && controller.trackerHandler == handler) {
                    handler.postDelayed(this, BACKGROUND_REFRESH_INTERVAL_MS);
                }
            }
        }

        synchronized void onPlaylistLoaded(Uri uri, byte[] bytes) {
            if (uri == null || bytes == null || bytes.length == 0) return;
            String body = new String(bytes, StandardCharsets.UTF_8);
            if (!body.startsWith("#EXTM3U") || !body.contains("#EXTINF:")) {
                Log.w(TAG, "Playlist parse skipped: uri=" + safeUri(uri) + ", bytes=" + bytes.length
                        + ", startsWithM3u=" + body.startsWith("#EXTM3U")
                        + ", hasExtinf=" + body.contains("#EXTINF:"));
                return;
            }

            long mediaSequence = 0L;
            java.util.regex.Matcher sequenceMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXT-X-MEDIA-SEQUENCE:(\\d+)")
                    .matcher(body);
            if (sequenceMatcher.find()) {
                try {
                    mediaSequence = Long.parseLong(sequenceMatcher.group(1));
                } catch (NumberFormatException ignored) {
                    return;
                }
            }

            Map<Long, Uri> segments = new LinkedHashMap<>();
            long sequence = mediaSequence;
            boolean nextLineIsSegmentUri = false;
            String[] lines = body.split("\\r?\\n");
            for (String line : lines) {
                if (line.startsWith("#EXTINF:")) {
                    nextLineIsSegmentUri = true;
                } else if (nextLineIsSegmentUri && !line.isEmpty() && !line.startsWith("#")) {
                    Uri segmentUri = UriUtil.resolveToUri(uri.toString(), line.trim());
                    segments.put(sequence++, segmentUri);
                    nextLineIsSegmentUri = false;
                }
            }
            if (segments.isEmpty()) {
                Log.w(TAG, "Playlist parse found no segments: uri=" + uri + ", bytes=" + bytes.length);
                return;
            }

            String key = uri.toString();
            playlistVersion++;
            playlistSnapshots.put(key, new PlaylistSnapshot(playlistVersion, segments));
            activePlaylistUri = uri;
            notifyAll();
            Log.d(TAG, "Playlist loaded: uri=" + safeUri(uri) + ", sequence=" + mediaSequence
                    + ", segments=" + segments.size() + ", version=" + playlistVersion);
            startBackgroundPlaylistRefresh();
        }

        synchronized Long findSequenceForSegment(Uri segmentUri) {
            if (segmentUri == null) return null;
            for (PlaylistSnapshot snapshot : playlistSnapshots.values()) {
                Long sequence = snapshot.sequenceByUri.get(segmentUri.toString());
                if (sequence != null) return sequence;
            }
            return null;
        }

        private static final class SegmentReplacement {
            final long sequence;
            final Uri uri;

            SegmentReplacement(long sequence, Uri uri) {
                this.sequence = sequence;
                this.uri = uri;
            }
        }

        void setPlaylistDataSourceFactory(DataSource.Factory factory) {
            this.playlistDataSourceFactory = factory;
        }

        private void fetchPlaylistDirectly(Uri playlistUri) {
            DataSource.Factory factory = playlistDataSourceFactory;
            if (factory == null || playlistUri == null) return;

            Log.d(TAG, "Direct playlist refresh starting: " + safeUri(playlistUri));
            // The playlist request may have been redirected, and the tracker may not
            // yet have completed its first manifest load when a segment returns 404.
            // Reuse the full original request when available; otherwise retry the
            // original .m3u8 URI with a plain GET through the same configured factory.
            DataSpec requestSpec = activePlaylistDataSpec;
            Uri requestUri = activePlaylistRequestUri;
            if (requestSpec == null && requestUri != null) {
                requestSpec = new DataSpec(requestUri);
            }
            if (requestSpec == null) {
                Log.w(TAG, "Direct playlist refresh skipped: original playlist URI not captured yet");
                return;
            }
            DataSource source = factory.createDataSource();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try {
                // Reuse Media3's original playlist request verbatim. Stalker portals may
                // require request headers, method, or body that are absent from a bare GET.
                long openedLength = source.open(requestSpec);
                Log.d(TAG, "Direct playlist refresh opened: length=" + openedLength
                        + ", responseUri=" + safeUri(source.getUri())
                        + ", contentType=" + contentType(source.getResponseHeaders()));
                byte[] buffer = new byte[8192];
                int count;
                while ((count = source.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
                    if (count > 0) {
                        output.write(buffer, 0, count);
                        if (output.size() > 2 * 1024 * 1024) {
                            Log.w(TAG, "Direct playlist refresh exceeded size limit");
                            return;
                        }
                    }
                }
                byte[] playlistBytes = output.toByteArray();
                Log.d(TAG, "Direct playlist refresh read: bytes=" + playlistBytes.length
                        + ", uri=" + safeUri(playlistUri));
                // The portal redirects the original .m3u8 request to its timeshift host.
                // Parse relative segment URLs against the final response URI, but always
                // repeat the original request DataSpec above (not the redirected URL).
                Uri responseUri = source.getUri() != null ? source.getUri() : playlistUri;
                onPlaylistLoaded(responseUri, playlistBytes);
            } catch (IOException error) {
                Log.w(TAG, "Direct playlist refresh failed for " + safeUri(playlistUri), error);
            } finally {
                try {
                    source.close();
                } catch (IOException ignored) {
                    // Ignore close failures after the refresh attempt.
                }
            }
        }

        synchronized SegmentReplacement awaitUpdatedSegment(Uri playlistUri, long sequence, Uri failedUri,
                                                              long previousVersion, long timeoutMs)
                throws IOException {
            long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
            long nextRefreshMs = 0L;
            String key = playlistUri.toString();
            while (true) {
                PlaylistSnapshot snapshot = playlistSnapshots.get(key);
                if (snapshot != null && snapshot.version > previousVersion) {
                    Uri updatedUri = snapshot.segmentsBySequence.get(sequence);
                    if (updatedUri != null && !updatedUri.equals(failedUri)) {
                        Log.d(TAG, "Playlist changed segment sequence " + sequence + " to " + updatedUri);
                        return new SegmentReplacement(sequence, updatedUri);
                    }

                    // The server still advertises the failed URI, or has already removed
                    // that sequence. Continue from the next segment present in the refreshed
                    // playlist instead of requesting the same known-bad URL again.
                    for (Map.Entry<Long, Uri> entry : snapshot.segmentsBySequence.entrySet()) {
                        if (entry.getKey() > sequence) {
                            Log.w(TAG, "Skipping unavailable segment sequence " + sequence
                                    + " and continuing with sequence " + entry.getKey()
                                    + ": " + entry.getValue());
                            return new SegmentReplacement(entry.getKey(), entry.getValue());
                        }
                    }
                    Log.w(TAG, "Refreshed playlist has no segment after failed sequence " + sequence);
                    return null;
                }

                long now = android.os.SystemClock.elapsedRealtime();
                long remaining = deadline - now;
                if (remaining <= 0) return null;

                // refreshPlaylist() is a no-op while Media3 is already loading this playlist.
                // Re-post it periodically so a refresh is issued as soon as that load finishes.
                if (now >= nextRefreshMs) {
                    // Do not rely only on refreshPlaylist(): Media3 may already have a
                    // playlist load in flight and ignore that request. Fetch the playlist
                    // through the same configured source factory on this loader thread.
                    fetchPlaylistDirectly(playlistUri);
                    // Do not call DefaultHlsPlaylistTracker.refreshPlaylist() here.
                    // Its bundle key is not guaranteed to match the redirected URI
                    // exposed by DataSource.getUri(), and Media3 1.6.0-rc02 can NPE
                    // when asked to refresh a URI that has no registered bundle.
                    nextRefreshMs = now + 300L;
                }

                try {
                    wait(Math.min(remaining, 250L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for refreshed HLS playlist", interrupted);
                }
            }
        }

        synchronized SegmentReplacement awaitChangedSegmentUri(Uri playlistUri, long sequence,
                                                                      Uri failedUri, long timeoutMs)
                throws IOException {
            long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
            long nextRefreshMs = 0L;
            String key = playlistUri.toString();
            while (true) {
                PlaylistSnapshot snapshot = playlistSnapshots.get(key);
                if (snapshot != null) {
                    Uri updatedUri = snapshot.segmentsBySequence.get(sequence);
                    if (updatedUri != null && !updatedUri.equals(failedUri)) {
                        Log.i(TAG, "Transient segment failure recovered with refreshed URL for sequence "
                                + sequence + ": " + safeUri(updatedUri));
                        return new SegmentReplacement(sequence, updatedUri);
                    }
                }
                long now = android.os.SystemClock.elapsedRealtime();
                long remaining = deadline - now;
                if (remaining <= 0L) return null;
                if (now >= nextRefreshMs) {
                    fetchPlaylistDirectly(playlistUri);
                    nextRefreshMs = now + 300L;
                }
                try {
                    wait(Math.min(remaining, 200L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while refreshing HLS playlist after timeout", interrupted);
                }
            }
        }

        synchronized long getPlaylistVersion(Uri playlistUri) {
            if (playlistUri == null) return playlistVersion;
            PlaylistSnapshot snapshot = playlistSnapshots.get(playlistUri.toString());
            return snapshot == null ? playlistVersion : snapshot.version;
        }

        void setTracker(HlsPlaylistTracker tracker) {
            this.tracker = tracker;
            Looper looper = Looper.myLooper();
            if (looper == null) looper = Looper.getMainLooper();
            this.trackerHandler = new Handler(looper);
        }

        void onPlaylistRequested(DataSpec dataSpec) {
            if (dataSpec == null || dataSpec.uri == null) return;
            // This callback is used only by the HLS manifest data source. Keep the
            // complete original request even for PHP endpoints such as live.php and
            // timeshift.php; those URLs do not necessarily end in .m3u8.
            activePlaylistDataSpec = dataSpec;
            activePlaylistRequestUri = dataSpec.uri;
            Log.d(TAG, "Remembered original HLS playlist request: " + safeUri(dataSpec.uri));
        }

        boolean requestPlaylistRefresh() {
            return requestPlaylistRefresh(activePlaylistRequestUri);
        }

        boolean requestPlaylistRefresh(Uri playlistUri) {
            HlsPlaylistTracker currentTracker = tracker;
            Handler handler = trackerHandler;
            // Media3 indexes playlist bundles by the request URI, not the final URI
            // returned after an HTTP redirect. Passing the redirected timeshift URI
            // makes DefaultHlsPlaylistTracker.refreshPlaylist() dereference a null bundle.
            Uri trackerPlaylistUri = activePlaylistRequestUri;
            if (trackerPlaylistUri == null) trackerPlaylistUri = playlistUri;
            if (currentTracker == null || handler == null || trackerPlaylistUri == null) {
                return false;
            }
            final Uri refreshUri = trackerPlaylistUri;
            Log.d(TAG, "Requesting Media3 playlist refresh using original URI: " + safeUri(refreshUri));
            // HlsPlaylistTracker is owned by the player/application looper. Never call it
            // directly from the segment loader thread.
            return handler.post(() -> {
                try {
                    currentTracker.refreshPlaylist(refreshUri);
                } catch (RuntimeException error) {
                    Log.w(TAG, "Playlist refresh request failed for " + playlistUri, error);
                }
            });
        }
    }



    /**
     * Buffers each HLS manifest before handing it to Media3. This prevents a
     * temporary HTTP 200 response containing portal HTML or a truncated body
     * from being mistaken for a valid playlist and taking the player offline.
     */
    private static final class PlaylistTrackingDataSource implements DataSource {
        private static final long[] RETRY_DELAYS_MS = {250, 600, 1200};
        private static final int MAX_PLAYLIST_BYTES = 2 * 1024 * 1024;

        private final DataSource upstream;
        private final RecoveryController controller;
        private final boolean normalizeTargetDuration;
        private Uri playlistUri;
        private byte[] playlistBytes;
        private int playlistPosition;

        PlaylistTrackingDataSource(DataSource upstream, RecoveryController controller,
                                   boolean normalizeTargetDuration) {
            this.upstream = upstream;
            this.controller = controller;
            this.normalizeTargetDuration = normalizeTargetDuration;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            playlistUri = dataSpec.uri;
            playlistBytes = null;
            playlistPosition = 0;
            controller.onPlaylistRequested(dataSpec);

            int retryIndex = 0;
            while (true) {
                try {
                    long openedLength = upstream.open(dataSpec);
                    ByteArrayOutputStream output = new ByteArrayOutputStream(
                            openedLength > 0 && openedLength < 1024 * 1024
                                    ? (int) openedLength : 8192);
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = upstream.read(buffer, 0, buffer.length))
                            != C.RESULT_END_OF_INPUT) {
                        if (count > 0) {
                            output.write(buffer, 0, count);
                            if (output.size() > MAX_PLAYLIST_BYTES) {
                                throw new InvalidHlsPlaylistException(
                                        "HLS manifest exceeded the 2 MiB safety limit");
                            }
                        }
                    }

                    byte[] bytes = output.toByteArray();
                    if (openedLength != C.LENGTH_UNSET && bytes.length < openedLength) {
                        throw new EOFException("HLS playlist was truncated: received "
                                + bytes.length + " of " + openedLength + " bytes");
                    }
                    if (!isHlsPlaylist(bytes)) {
                        throw new InvalidHlsPlaylistException(
                                "Portal returned a non-HLS response ("
                                        + bytes.length + " bytes, contentType="
                                        + contentType(upstream.getResponseHeaders()) + ")");
                    }

                    byte[] mediaPlaylistBytes = normalizeTargetDuration
                            ? normalizeCatchupTargetDuration(bytes) : bytes;
                    playlistBytes = mediaPlaylistBytes;
                    playlistPosition = 0;
                    Uri responseUri = upstream.getUri() != null ? upstream.getUri() : playlistUri;
                    controller.onPlaylistLoaded(responseUri, mediaPlaylistBytes);
                    Log.d(TAG, "Accepted complete HLS playlist: requestUri=" + safeUri(playlistUri)
                            + ", responseUri=" + safeUri(responseUri)
                            + ", contentType=" + contentType(upstream.getResponseHeaders())
                            + ", bytes=" + bytes.length + ", retries=" + retryIndex);
                    return playlistBytes.length;
                } catch (IOException error) {
                    boolean retryable = isTransient(error)
                            || error instanceof InvalidHlsPlaylistException
                            || isRetryableHttpStatus(error);
                    if (!retryable || retryIndex >= RETRY_DELAYS_MS.length) {
                        throw error;
                    }

                    long waitMs = RETRY_DELAYS_MS[retryIndex++];
                    Log.w(TAG, "HLS playlist fetch failed; retry " + retryIndex + "/"
                            + RETRY_DELAYS_MS.length + " after " + waitMs + " ms: "
                            + safeUri(playlistUri), error);
                    closeQuietly(upstream);
                    sleepBeforeRetry(waitMs, "HLS playlist fetch");
                }
            }
        }

        private static boolean isHlsPlaylist(byte[] bytes) {
            if (bytes == null || bytes.length == 0) return false;
            int prefixLength = Math.min(bytes.length, 256);
            String prefix = new String(bytes, 0, prefixLength, StandardCharsets.UTF_8)
                    .replace("\uFEFF", "")
                    .trim();
            return prefix.startsWith("#EXTM3U");
        }

        /**
         * IPTV providers sometimes publish a TARGETDURATION much larger than
         * every real segment (for example 120 seconds for 6-second segments).
         * Media3 uses this tag to schedule live playlist reloads. For Catch-up
         * only, normalize it to the ceiling of the longest EXTINF duration so
         * the tracker follows the actual segment cadence.
         */
        private static byte[] normalizeCatchupTargetDuration(byte[] bytes) {
            String body = new String(bytes, StandardCharsets.UTF_8);
            if (!body.contains("#EXTINF:")) return bytes;

            java.util.regex.Matcher segmentMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXTINF:([0-9]+(?:\\.[0-9]+)?)")
                    .matcher(body);
            double maxSegmentSeconds = 0d;
            while (segmentMatcher.find()) {
                try {
                    maxSegmentSeconds = Math.max(maxSegmentSeconds,
                            Double.parseDouble(segmentMatcher.group(1)));
                } catch (NumberFormatException ignored) {
                    // Ignore a malformed duration; other valid segment durations still count.
                }
            }
            if (maxSegmentSeconds <= 0d) return bytes;

            long requiredTargetDuration = Math.max(1L, (long) Math.ceil(maxSegmentSeconds));
            java.util.regex.Matcher targetMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXT-X-TARGETDURATION:(\\d+)[ \\t]*$")
                    .matcher(body);
            if (targetMatcher.find()) {
                long oldTargetDuration;
                try {
                    oldTargetDuration = Long.parseLong(targetMatcher.group(1));
                } catch (NumberFormatException ignored) {
                    oldTargetDuration = requiredTargetDuration;
                }
                if (oldTargetDuration == requiredTargetDuration) return bytes;
                body = targetMatcher.replaceFirst("#EXT-X-TARGETDURATION:" + requiredTargetDuration);
            } else {
                int firstLineEnd = body.indexOf('\n');
                if (firstLineEnd < 0) return bytes;
                body = body.substring(0, firstLineEnd + 1)
                        + "#EXT-X-TARGETDURATION:" + requiredTargetDuration + "\n"
                        + body.substring(firstLineEnd + 1);
            }

            Log.i(TAG, "Normalized Catch-up EXT-X-TARGETDURATION to "
                    + requiredTargetDuration + "s from actual longest segment "
                    + maxSegmentSeconds + "s");
            return body.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (playlistBytes == null || playlistPosition >= playlistBytes.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int count = Math.min(length, playlistBytes.length - playlistPosition);
            System.arraycopy(playlistBytes, playlistPosition, buffer, offset, count);
            playlistPosition += count;
            return count;
        }

        @Override
        public Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            playlistBytes = null;
            playlistPosition = 0;
            playlistUri = null;
            upstream.close();
        }
    }

    private static final class InvalidHlsPlaylistException extends IOException {
        InvalidHlsPlaylistException(String message) {
            super(message);
        }
    }

    private static boolean isRetryableHttpStatus(IOException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) current).responseCode;
                return code == 401 || code == 403 || code == 404 || code == 410;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * Retries both failed segment opens and interrupted segment reads. A read retry
     * resumes the same segment at the exact byte offset already delivered to Media3.
     * Expired segment URLs trigger a fresh playlist request before another attempt.
     */
    private static final class SegmentRetryDataSource implements DataSource {
        private static final long[] TRANSIENT_RETRY_DELAYS_MS = {300, 700, 1400};

        private final DataSource upstream;
        private final RecoveryController controller;
        private DataSpec segmentBaseSpec;
        private long bytesRead;
        private long expectedLength = C.LENGTH_UNSET;
        private int transientRetryIndex;

        SegmentRetryDataSource(DataSource upstream, RecoveryController controller) {
            this.upstream = upstream;
            this.controller = controller;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            segmentBaseSpec = dataSpec;
            bytesRead = 0L;
            expectedLength = C.LENGTH_UNSET;
            transientRetryIndex = 0;
            return openWithRecovery(dataSpec);
        }

        private long openWithRecovery(DataSpec firstSpec) throws IOException {
            DataSpec currentSpec = firstSpec;
            int expiredRetryIndex = 0;
            int timeoutRefreshIndex = 0;
            Uri playlistUri = controller.activePlaylistUri;
            Long segmentSequence = controller.findSequenceForSegment(currentSpec.uri);

            while (true) {
                try {
                    long length = upstream.open(currentSpec);
                    expectedLength = length == C.LENGTH_UNSET ? C.LENGTH_UNSET : bytesRead + length;
                    return length;
                } catch (IOException error) {
                    if (isExpiredSegment(error) && expiredRetryIndex < RETRY_DELAYS_MS.length) {
                        // Replacing a segment after bytes have already been passed to the
                        // extractor would splice two different segments together.
                        if (bytesRead > 0L) {
                            throw error;
                        }

                        Uri failedUri = currentSpec.uri;
                        long previousVersion = controller.getPlaylistVersion(playlistUri);
                        long waitMs = RETRY_DELAYS_MS[expiredRetryIndex++];
                        Log.w(TAG, "HLS segment URL expired/unavailable; retry " + expiredRetryIndex
                                + "/" + RETRY_DELAYS_MS.length + ", sequence=" + segmentSequence
                                + ", uri=" + safeUri(failedUri));

                        closeQuietly(upstream);
                        if (segmentSequence != null && playlistUri != null) {
                            RecoveryController.SegmentReplacement replacement = controller.awaitUpdatedSegment(
                                    playlistUri, segmentSequence, failedUri, previousVersion,
                                    Math.max(750L, waitMs));
                            if (replacement != null) {
                                currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                                segmentBaseSpec = segmentBaseSpec.buildUpon()
                                        .setUri(replacement.uri)
                                        .build();
                                segmentSequence = replacement.sequence;
                                Log.d(TAG, "Retrying refreshed HLS segment sequence " + segmentSequence
                                        + ": " + safeUri(replacement.uri));
                            } else {
                                Log.w(TAG, "No replacement HLS segment found for sequence " + segmentSequence);
                                sleepBeforeRetry(waitMs, "expired HLS segment");
                            }
                        } else {
                            sleepBeforeRetry(waitMs, "expired HLS segment");
                        }
                        continue;
                    }

                    if (isTransient(error) && transientRetryIndex < TRANSIENT_RETRY_DELAYS_MS.length) {
                        long waitMs = TRANSIENT_RETRY_DELAYS_MS[transientRetryIndex++];
                        Log.w(TAG, "HLS segment open interrupted; retry " + transientRetryIndex
                                + "/" + TRANSIENT_RETRY_DELAYS_MS.length + " after " + waitMs
                                + " ms: " + safeUri(currentSpec.uri), error);
                        closeQuietly(upstream);
                        sleepBeforeRetry(waitMs, "HLS segment open");
                        continue;
                    }

                    // If repeated open timeouts persist before any bytes reach Media3,
                    // refresh the original catch-up playlist and retry this same sequence
                    // only when the provider publishes a different segment URL.
                    if (isTransient(error) && bytesRead == 0L && segmentSequence != null
                            && playlistUri != null && timeoutRefreshIndex < 2) {
                        timeoutRefreshIndex++;
                        closeQuietly(upstream);
                        RecoveryController.SegmentReplacement replacement =
                                controller.awaitChangedSegmentUri(playlistUri, segmentSequence,
                                        currentSpec.uri, 1800L);
                        if (replacement != null) {
                            currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                            segmentBaseSpec = segmentBaseSpec.buildUpon().setUri(replacement.uri).build();
                            transientRetryIndex = 0;
                            Log.i(TAG, "Retrying timed-out HLS segment with refreshed URL, sequence="
                                    + replacement.sequence);
                            continue;
                        }
                    }
                    throw error;
                }
            }
        }

        private void retryRead(IOException error) throws IOException {
            if (!isTransient(error) || transientRetryIndex >= TRANSIENT_RETRY_DELAYS_MS.length) {
                throw error;
            }
            long waitMs = TRANSIENT_RETRY_DELAYS_MS[transientRetryIndex++];
            DataSpec resumeSpec = resumeAt(segmentBaseSpec, bytesRead);
            Log.w(TAG, "HLS segment read interrupted at byte " + bytesRead
                    + "; retry " + transientRetryIndex + "/" + TRANSIENT_RETRY_DELAYS_MS.length
                    + " after " + waitMs + " ms: " + safeUri(segmentBaseSpec.uri), error);
            closeQuietly(upstream);
            sleepBeforeRetry(waitMs, "HLS segment read");
            openWithRecovery(resumeSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            while (true) {
                try {
                    int count = upstream.read(buffer, offset, length);
                    if (count > 0) {
                        bytesRead += count;
                    } else if (count == C.RESULT_END_OF_INPUT) {
                        if (expectedLength != C.LENGTH_UNSET && bytesRead < expectedLength) {
                            retryRead(new EOFException("HLS segment ended at " + bytesRead
                                    + " bytes; expected " + expectedLength));
                            continue;
                        }
                    }
                    return count;
                } catch (IOException error) {
                    retryRead(error);
                }
            }
        }

        @Override
        public Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            segmentBaseSpec = null;
            bytesRead = 0L;
            expectedLength = C.LENGTH_UNSET;
            transientRetryIndex = 0;
            upstream.close();
        }
    }

}
