package com.brouken.player;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.database.StandaloneDatabaseProvider;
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
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final long[] RETRY_DELAYS_MS = {150, 300, 600, 1000};
    private static final long SEEK_SEGMENT_CACHE_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_SEEK_PREFETCH_BYTES = 32L * 1024L * 1024L;
    private static final int SEEK_PREFETCH_READ_BUFFER_BYTES = 64 * 1024;
    private static SimpleCache sharedSeekSegmentCache;
    private CatchupHlsRecovery() {}

    private static synchronized SimpleCache getSeekSegmentCache(Context context) {
        if (sharedSeekSegmentCache == null) {
            File cacheDirectory = new File(context.getCacheDir(), "playerjust_hls_seek_segments");
            sharedSeekSegmentCache = new SimpleCache(cacheDirectory,
                    new LeastRecentlyUsedCacheEvictor(SEEK_SEGMENT_CACHE_BYTES),
                    new StandaloneDatabaseProvider(context.getApplicationContext()));
            HlsDiagnostics.log("SEEK_SEGMENT_CACHE_CREATED maxBytes=" + SEEK_SEGMENT_CACHE_BYTES);
        }
        return sharedSeekSegmentCache;
    }

    static HlsMediaSource.Factory createFactory(
            Context context,
            GrowingHlsDataSource.Factory growingDataSourceFactory,
            boolean enable404Recovery,
            boolean enableBackgroundPlaylistRefresh,
            SeekAwareLoadControl seekState) {
        RecoveryController controller = new RecoveryController(enableBackgroundPlaylistRefresh);
        controller.setPlaylistDataSourceFactory(growingDataSourceFactory);

        CacheDataSource.Factory cacheDataSourceFactory = enableBackgroundPlaylistRefresh
                ? new CacheDataSource.Factory()
                        .setCache(getSeekSegmentCache(context))
                        .setUpstreamDataSourceFactory(growingDataSourceFactory)
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR | CacheDataSource.FLAG_BLOCK_ON_CACHE)
                        .setEventListener(new CacheDataSource.EventListener() {
                            @Override
                            public void onCacheIgnored(int reason) {
                                HlsDiagnostics.log("SEEK_CACHE_IGNORED reason=" + reason);
                            }

                            @Override
                            public void onCachedBytesRead(long cacheSizeBytes, long cachedBytesRead) {
                                if (cachedBytesRead > 0L) {
                                    HlsDiagnostics.log("SEEK_CACHE_HIT_BYTES cacheSizeBytes="
                                            + cacheSizeBytes + " cachedBytesRead=" + cachedBytesRead);
                                }
                            }
                        })
                : null;

        // Player reads and background prefetch use the same bounded cache, but each
        // gets a timing wrapper so cache-open waits and slow reads can be distinguished.
        DataSource.Factory seekCacheFactory = cacheDataSourceFactory == null ? null
                : () -> new CacheTimingDataSource(cacheDataSourceFactory.createDataSource(), "media");
        DataSource.Factory seekPrefetchCacheFactory = cacheDataSourceFactory == null ? null
                : () -> new CacheTimingDataSource(cacheDataSourceFactory.createDataSource(), "prefetch");

        controller.setSeekCacheDataSourceFactory(seekPrefetchCacheFactory);
        controller.setSeekState(seekState);
        if (seekState != null && seekCacheFactory != null) {
            seekState.setSeekListener(controller::onSeekRequested);
        }

        HlsDataSourceFactory hlsDataSourceFactory = dataType -> {
            DataSource source = dataType == C.DATA_TYPE_MANIFEST || seekCacheFactory == null
                    ? growingDataSourceFactory.createDataSource()
                    : seekCacheFactory.createDataSource();
            HlsDiagnostics.log("HLS_DATA_SOURCE_CREATE dataType=" + dataType);
            if (dataType == C.DATA_TYPE_MANIFEST) {
                return new PlaylistTrackingDataSource(source, controller, enableBackgroundPlaylistRefresh);
            }
            // Catch-up media requests use a bounded shared cache. Media3 still owns
            // segment selection and the single network request; a selected target
            // segment is cached as it arrives and can be reused by an immediate
            // repeat seek without downloading the same bytes again.
            // HLS uses separate data types for media, initialization data and keys.
            // A catch-up transport error can occur on any non-manifest request.
            if (enable404Recovery) {
                return new SegmentRetryDataSource(source, controller, dataType, seekState);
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
                                        controller.stopSeekPrefetch();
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
        if (path != null) {            int dot = path.lastIndexOf('.');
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

    /** Records actionable transport details without writing URL query values or credentials. */
    static String describeHttpFailure(Throwable error) {
        StringBuilder details = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            if (details.length() > 0) details.append(" <- ");
            details.append(current.getClass().getSimpleName());
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                HttpDataSource.InvalidResponseCodeException httpError =
                        (HttpDataSource.InvalidResponseCodeException) current;
                details.append(" status=").append(httpError.responseCode);
                details.append(" statusText=").append(httpError.responseMessage);
                details.append(" contentType=").append(contentType(httpError.headerFields));
                details.append(" responseBytes=")
                        .append(httpError.responseBody == null ? 0 : httpError.responseBody.length);
                if (httpError.dataSpec != null) {
                    details.append(" uri=").append(safeUri(httpError.dataSpec.uri));
                }
            } else if (current instanceof HttpDataSource.HttpDataSourceException) {
                HttpDataSource.HttpDataSourceException dataError =
                        (HttpDataSource.HttpDataSourceException) current;
                if (dataError.dataSpec != null) {
                    details.append(" uri=").append(safeUri(dataError.dataSpec.uri));
                }
            }
            if (current.getMessage() != null) {
                String message = current.getMessage().replaceAll("https?://\\S+", "[url]");
                if (message.length() > 240) message = message.substring(0, 240);
                details.append(" message=").append(message);
            }
            current = current.getCause();
        }
        return details.toString();
    }

    private static void closeQuietly(DataSource source) {
        if (source == null) return;
        try {
            source.close();
        } catch (IOException | RuntimeException ignored) {
            // A failed request may not have acquired a connection. Some cache
            // implementations can also reject a close after cancellation.
        }
    }

    /**
     * Measures cache-backed open/read latency without changing request behavior.
     * Long reads can indicate cache-lock waiting, slow storage, or a slow upstream;
     * CacheDataSource hit events below help distinguish cache use from network reads.
     */
    private static final class CacheTimingDataSource implements DataSource {
        private final DataSource upstream;
        private final String role;
        private Uri openedUri;
        private long openedAtMs;
        private long openDurationMs;
        private long bytesRead;
        private long totalReadDurationMs;
        private long maxReadDurationMs;
        private long slowReadCount;
        private long readCount;
        private boolean summaryLogged;

        CacheTimingDataSource(DataSource upstream, String role) {
            this.upstream = upstream;
            this.role = role;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            openedUri = dataSpec == null ? null : dataSpec.uri;
            openedAtMs = android.os.SystemClock.elapsedRealtime();
            bytesRead = 0L;
            totalReadDurationMs = 0L;
            maxReadDurationMs = 0L;
            slowReadCount = 0L;
            readCount = 0L;
            summaryLogged = false;
            try {
                long length = upstream.open(dataSpec);
                openDurationMs = Math.max(0L,
                        android.os.SystemClock.elapsedRealtime() - openedAtMs);
                HlsDiagnostics.log("SEEK_CACHE_OPEN role=" + role
                        + " uri=" + safeUri(openedUri)
                        + " openDurationMs=" + openDurationMs
                        + " declaredLength=" + length);
                return length;
            } catch (IOException | RuntimeException error) {
                openDurationMs = Math.max(0L,
                        android.os.SystemClock.elapsedRealtime() - openedAtMs);
                HlsDiagnostics.log("SEEK_CACHE_OPEN_ERROR role=" + role
                        + " uri=" + safeUri(openedUri)
                        + " openDurationMs=" + openDurationMs
                        + " error=" + error.getClass().getSimpleName());
                throw error;
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            long startedAt = android.os.SystemClock.elapsedRealtime();
            try {
                int count = upstream.read(buffer, offset, length);
                long elapsedMs = Math.max(0L,
                        android.os.SystemClock.elapsedRealtime() - startedAt);
                readCount++;
                totalReadDurationMs += elapsedMs;
                maxReadDurationMs = Math.max(maxReadDurationMs, elapsedMs);
                if (elapsedMs >= 250L) {
                    slowReadCount++;
                    HlsDiagnostics.log("SEEK_CACHE_READ_STALL role=" + role
                            + " uri=" + safeUri(openedUri)
                            + " durationMs=" + elapsedMs
                            + " returnedBytes=" + count
                            + " totalBytesRead=" + bytesRead);
                }
                if (count > 0) {
                    bytesRead += count;
                } else if (count == C.RESULT_END_OF_INPUT) {
                    logSummary("eof");
                }
                return count;
            } catch (IOException | RuntimeException error) {
                long elapsedMs = Math.max(0L,
                        android.os.SystemClock.elapsedRealtime() - startedAt);
                HlsDiagnostics.log("SEEK_CACHE_READ_ERROR role=" + role
                        + " uri=" + safeUri(openedUri)
                        + " durationMs=" + elapsedMs
                        + " totalBytesRead=" + bytesRead
                        + " error=" + error.getClass().getSimpleName());
                throw error;
            }
        }

        private void logSummary(String reason) {
            if (summaryLogged) return;
            summaryLogged = true;
            HlsDiagnostics.log("SEEK_CACHE_SUMMARY role=" + role
                    + " reason=" + reason
                    + " uri=" + safeUri(openedUri)
                    + " openDurationMs=" + openDurationMs
                    + " bytesRead=" + bytesRead
                    + " readCalls=" + readCount
                    + " readDurationMs=" + totalReadDurationMs
                    + " maxReadDurationMs=" + maxReadDurationMs
                    + " slowReads=" + slowReadCount);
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
            logSummary("close");
            upstream.close();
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
        private static final long BACKGROUND_REFRESH_INTERVAL_MS = 3500L;
        private static final long BACKGROUND_REFRESH_INITIAL_DELAY_MS = 1500L;

        private final boolean enableBackgroundPlaylistRefresh;
        private volatile BackgroundPlaylistRefreshRunnable backgroundRefreshRunnable;
        private volatile HlsPlaylistTracker tracker;
        private volatile Handler trackerHandler;
        private volatile DataSource.Factory playlistDataSourceFactory;
        private volatile DataSpec activePlaylistDataSpec;
        private volatile Uri activePlaylistRequestUri;
        private volatile Uri activePlaylistUri;
        // Keep the first URL supplied by the IPTV portal. Some portals redirect it
        // to a timeshift host with a short-lived lvtoken; refreshing that redirected
        // URL forever can keep returning a stale token.
        private volatile DataSpec initialPlaylistDataSpec;
        private volatile Uri initialPlaylistRequestUri;
        private volatile Uri initialMediaPlaylistResponseUri;
        private volatile boolean initialRequestReturnedMediaPlaylist;
        private volatile PlaylistSnapshot latestPlaylistSnapshot;
        private volatile Uri latestPlaylistSnapshotUri;
        private final Map<String, PlaylistSnapshot> playlistSnapshots = new HashMap<>();
        private final AtomicLong seekPrefetchGeneration = new AtomicLong();
        // Keep at most one running and one newest queued prefetch. A cancelled
        // Future is explicitly removed from this queue so rapid key-repeat events
        // cannot accumulate stale work.
        private final ThreadPoolExecutor seekPrefetchExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>(), runnable -> {
                    Thread thread = new Thread(runnable, "PlayerJust-HLS-seek-prefetch");
                    thread.setDaemon(true);
                    return thread;
                });
        private volatile DataSource.Factory seekCacheDataSourceFactory;
        private volatile SeekAwareLoadControl seekState;
        private volatile DataSource activeSeekPrefetchSource;
        private volatile Future<?> activeSeekPrefetchTask;
        private volatile long activeSeekPrefetchSequence = -1L;
        private volatile Uri activeSeekPrefetchUri;
        private volatile boolean activeSeekPrefetchComplete;

        private static final class SegmentTiming {
            final Uri uri;
            final long startMs;
            final long endMs;

            SegmentTiming(Uri uri, long startMs, long endMs) {
                this.uri = uri;
                this.startMs = startMs;
                this.endMs = endMs;
            }
        }

        private static final class PlaylistSnapshot {
            final long version;
            final Map<Long, Uri> segmentsBySequence;
            final Map<String, Long> sequenceByUri;
            final Map<Long, SegmentTiming> timingBySequence;
            final long timelineDurationMs;
            final boolean hasCompleteTimelineIndex;

            PlaylistSnapshot(long version, Map<Long, Uri> segmentsBySequence,
                             Map<Long, SegmentTiming> timingBySequence,
                             long timelineDurationMs, boolean hasCompleteTimelineIndex) {
                this.version = version;
                this.segmentsBySequence = segmentsBySequence;
                this.timingBySequence = timingBySequence;
                this.timelineDurationMs = timelineDurationMs;
                this.hasCompleteTimelineIndex = hasCompleteTimelineIndex;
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
                HlsDiagnostics.log("BACKGROUND_REFRESH_STARTED intervalMs=" + BACKGROUND_REFRESH_INTERVAL_MS);
            }
        }

        private void stopBackgroundPlaylistRefresh() {
            Handler handler = trackerHandler;
            BackgroundPlaylistRefreshRunnable runnable = backgroundRefreshRunnable;
            backgroundRefreshRunnable = null;
            if (handler != null && runnable != null) {
                handler.removeCallbacks(runnable);
                HlsDiagnostics.log("BACKGROUND_REFRESH_STOPPED");
            }
        }

        private void refreshPlaylistInBackground() {
            HlsPlaylistTracker currentTracker = tracker;
            Uri requestUri = activePlaylistRequestUri;
            if (currentTracker == null || requestUri == null) return;
            try {
                HlsDiagnostics.log("TRACKER_REFRESH_ATTEMPT uri=" + safeUri(requestUri));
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

        private static String tagValue(String body, String prefix) {
            int start = body.indexOf(prefix);
            if (start < 0) return "missing";
            start += prefix.length();
            int end = body.indexOf('\n', start);
            return body.substring(start, end < 0 ? body.length() : end).trim();
        }

        /**
         * Token query values may rotate while the media-playlist identity stays the same.
         * Keep all other query parameters so separate streams on the same endpoint do
         * not collide in the recovery snapshot cache.
         */
        private static String playlistSnapshotKey(Uri uri) {
            if (uri == null) return "";
            Uri.Builder builder = uri.buildUpon().clearQuery().fragment(null);
            java.util.Set<String> names = new java.util.TreeSet<>(uri.getQueryParameterNames());
            for (String name : names) {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if ("lvtoken".equals(lower) || "token".equals(lower)
                        || "access_token".equals(lower) || "auth".equals(lower)
                        || "signature".equals(lower) || "sig".equals(lower)
                        || "expires".equals(lower) || "exp".equals(lower)
                        || "jwt".equals(lower) || "session".equals(lower)) {
                    continue;
                }
                for (String value : uri.getQueryParameters(name)) {
                    builder.appendQueryParameter(name, value);
                }
            }
            return builder.build().toString();
        }

        synchronized void onPlaylistLoaded(Uri requestUri, Uri uri, byte[] bytes) {
            if (uri == null || bytes == null || bytes.length == 0) return;
            String body = new String(bytes, StandardCharsets.UTF_8);
            if (!body.startsWith("#EXTM3U") || !body.contains("#EXTINF:")) {
                Log.w(TAG, "Playlist parse skipped: uri=" + safeUri(uri) + ", bytes=" + bytes.length
                        + ", startsWithM3u=" + body.startsWith("#EXTM3U")
                        + ", hasExtinf=" + body.contains("#EXTINF:"));
                return;
            }

            // The first successful playlist request is the portal entry point. Record
            // its redirect only when it directly returned a media playlist (not a master
            // playlist with variant URLs).
            if (!initialRequestReturnedMediaPlaylist && initialPlaylistRequestUri != null
                    && initialPlaylistRequestUri.equals(requestUri)) {
                initialRequestReturnedMediaPlaylist = true;
                initialMediaPlaylistResponseUri = uri;
                HlsDiagnostics.log("INITIAL_MEDIA_PLAYLIST_REDIRECT requestUri="
                        + safeUri(requestUri) + " responseUri=" + safeUri(uri));
            }

            long mediaSequence = 0L;
            java.util.regex.Matcher sequenceMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXT-X-MEDIA-SEQUENCE:(\\d+)")
                    .matcher(body);
            if (sequenceMatcher.find()) {                try {
                    mediaSequence = Long.parseLong(sequenceMatcher.group(1));
                } catch (NumberFormatException ignored) {
                    return;
                }
            }

            Map<Long, Uri> segments = new LinkedHashMap<>();
            Map<Long, SegmentTiming> segmentTimings = new LinkedHashMap<>();
            long sequence = mediaSequence;
            long cumulativeDurationMs = 0L;
            long pendingDurationMs = C.TIME_UNSET;
            boolean completeTimelineIndex = true;
            boolean nextLineIsSegmentUri = false;
            String[] lines = body.split("\\r?\\n");
            for (String line : lines) {
                if (line.startsWith("#EXTINF:")) {
                    nextLineIsSegmentUri = true;
                    pendingDurationMs = C.TIME_UNSET;
                    int colon = line.indexOf(':');
                    int comma = line.indexOf(',', colon + 1);
                    String durationText = line.substring(colon + 1,
                            comma >= 0 ? comma : line.length()).trim();
                    try {
                        double seconds = Double.parseDouble(durationText);
                        if (!Double.isNaN(seconds) && !Double.isInfinite(seconds)
                                && seconds > 0.0 && seconds <= 86_400.0) {
                            pendingDurationMs = Math.max(1L, Math.round(seconds * 1000.0));
                        } else {
                            completeTimelineIndex = false;
                        }
                    } catch (NumberFormatException malformedDuration) {
                        completeTimelineIndex = false;
                    }
                } else if (nextLineIsSegmentUri && !line.isEmpty() && !line.startsWith("#")) {
                    Uri segmentUri = UriUtil.resolveToUri(uri.toString(), line.trim());
                    segments.put(sequence, segmentUri);
                    if (pendingDurationMs != C.TIME_UNSET) {
                        long endMs = cumulativeDurationMs + pendingDurationMs;
                        segmentTimings.put(sequence,
                                new SegmentTiming(segmentUri, cumulativeDurationMs, endMs));
                        cumulativeDurationMs = endMs;
                    } else {
                        completeTimelineIndex = false;
                    }
                    sequence++;
                    pendingDurationMs = C.TIME_UNSET;
                    nextLineIsSegmentUri = false;
                }
            }
            completeTimelineIndex = completeTimelineIndex
                    && !segments.isEmpty() && segmentTimings.size() == segments.size();
            if (segments.isEmpty()) {
                Log.w(TAG, "Playlist parse found no segments: uri=" + uri + ", bytes=" + bytes.length);
                return;
            }

            String key = playlistSnapshotKey(uri);
            playlistVersion++;
            PlaylistSnapshot snapshot = new PlaylistSnapshot(
                    playlistVersion, segments, segmentTimings,
                    cumulativeDurationMs, completeTimelineIndex);
            playlistSnapshots.put(key, snapshot);
            latestPlaylistSnapshot = snapshot;
            latestPlaylistSnapshotUri = uri;
            activePlaylistUri = uri;
            notifyAll();
            HlsDiagnostics.log("PLAYLIST_PARSED uri=" + safeUri(uri) + " mediaSequence=" + mediaSequence
                    + " segments=" + segments.size() + " version=" + playlistVersion
                    + " timelineIndexed=" + segmentTimings.size()
                    + " timelineDurationMs=" + cumulativeDurationMs
                    + " timelineIndexComplete=" + completeTimelineIndex
                    + " targetDuration=" + tagValue(body, "#EXT-X-TARGETDURATION:")
                    + " endList=" + body.contains("#EXT-X-ENDLIST"));
            startBackgroundPlaylistRefresh();
        }

        void setSeekCacheDataSourceFactory(DataSource.Factory factory) {
            seekCacheDataSourceFactory = factory;
        }

        void setSeekState(SeekAwareLoadControl state) {
            seekState = state;
        }

        synchronized boolean isActiveSeekPrefetchSequence(Long sequence) {
            return sequence != null && activeSeekPrefetchSequence == sequence;
        }

        synchronized boolean isActiveSeekPrefetchSegment(Long sequence, Uri uri) {
            return sequence != null && uri != null
                    && activeSeekPrefetchSequence == sequence
                    && uri.equals(activeSeekPrefetchUri);
        }

        private void cancelActiveSeekPrefetch(long nextSequence, Uri nextUri) {
            activeSeekPrefetchSequence = nextSequence;
            activeSeekPrefetchUri = nextUri;
            activeSeekPrefetchComplete = false;
            seekPrefetchGeneration.incrementAndGet();

            Future<?> previousTask = activeSeekPrefetchTask;
            activeSeekPrefetchTask = null;
            if (previousTask != null) {
                previousTask.cancel(true);
                if (previousTask instanceof Runnable) {
                    // Remove cancelled queued work so the newest target reaches the worker first.
                    seekPrefetchExecutor.remove((Runnable) previousTask);
                }
            }
        }

        synchronized void onSeekRequested(long targetPositionMs, long requestSeekGeneration) {
            DataSource.Factory cacheFactory = seekCacheDataSourceFactory;
            if (cacheFactory == null || targetPositionMs == C.TIME_UNSET || targetPositionMs < 0L) {
                cancelActiveSeekPrefetch(-1L, null);
                HlsDiagnostics.log("SEEK_PREFETCH_SKIPPED generation=" + requestSeekGeneration
                        + " reason=unavailable_or_invalid_target");
                return;
            }

            SegmentTiming targetSegment;
            Long targetSequence;
            PlaylistSnapshot snapshot = latestPlaylistSnapshot;
            if (snapshot == null || !snapshot.hasCompleteTimelineIndex) {
                cancelActiveSeekPrefetch(-1L, null);
                HlsDiagnostics.log("SEEK_PREFETCH_SKIPPED generation=" + requestSeekGeneration
                        + " reason=playlist_timing_index_unavailable");
                return;
            }
            if (targetPositionMs >= snapshot.timelineDurationMs) {
                cancelActiveSeekPrefetch(-1L, null);
                HlsDiagnostics.log("SEEK_PREFETCH_SKIPPED generation=" + requestSeekGeneration
                        + " reason=target_outside_playlist targetMs=" + targetPositionMs
                        + " playlistDurationMs=" + snapshot.timelineDurationMs);
                return;
            }

            targetSegment = null;
            targetSequence = null;
            for (Map.Entry<Long, SegmentTiming> entry : snapshot.timingBySequence.entrySet()) {
                SegmentTiming timing = entry.getValue();
                if (targetPositionMs >= timing.startMs && targetPositionMs < timing.endMs) {
                    targetSequence = entry.getKey();
                    targetSegment = timing;
                    break;
                }
            }

            if (targetSegment == null || targetSequence == null) {
                cancelActiveSeekPrefetch(-1L, null);
                HlsDiagnostics.log("SEEK_PREFETCH_SKIPPED generation=" + requestSeekGeneration
                        + " reason=target_segment_not_mapped targetMs=" + targetPositionMs);
                return;
            }

            final SegmentTiming selectedSegment = targetSegment;
            final long selectedSequence = targetSequence;

            Future<?> currentTask = activeSeekPrefetchTask;
            if (activeSeekPrefetchSequence == selectedSequence
                    && selectedSegment.uri.equals(activeSeekPrefetchUri)
                    && currentTask != null
                    && !currentTask.isCancelled()
                    && (!currentTask.isDone() || activeSeekPrefetchComplete)) {
                HlsDiagnostics.log("SEEK_PREFETCH_REUSED generation=" + requestSeekGeneration
                        + " sequence=" + selectedSequence
                        + " targetMs=" + targetPositionMs
                        + " reason=same_hls_segment"
                        + " completed=" + activeSeekPrefetchComplete);
                return;
            }

            cancelActiveSeekPrefetch(selectedSequence, selectedSegment.uri);
            final long taskGeneration = seekPrefetchGeneration.get();
            HlsDiagnostics.log("SEEK_PREFETCH_QUEUED generation=" + requestSeekGeneration
                    + " taskGeneration=" + taskGeneration
                    + " sequence=" + selectedSequence
                    + " targetMs=" + targetPositionMs
                    + " segmentStartMs=" + selectedSegment.startMs
                    + " segmentEndMs=" + selectedSegment.endMs);

            Future<?> task;
            try {
                task = seekPrefetchExecutor.submit(() -> {
                    DataSource source = new SegmentRetryDataSource(
                            cacheFactory.createDataSource(), this, C.DATA_TYPE_MEDIA,
                            seekState, requestSeekGeneration, true);
                    boolean completedSuccessfully = false;
                    try {
                        if (taskGeneration != seekPrefetchGeneration.get()) {
                            closeQuietly(source);
                            return;
                        }
                        activeSeekPrefetchSource = source;
                        if (taskGeneration != seekPrefetchGeneration.get()) {
                            closeQuietly(source);
                            return;
                        }
                        long startedAt = android.os.SystemClock.elapsedRealtime();
                        long declaredLength = source.open(new DataSpec(selectedSegment.uri));
                        if (declaredLength != C.LENGTH_UNSET && declaredLength > MAX_SEEK_PREFETCH_BYTES) {
                            HlsDiagnostics.log("SEEK_PREFETCH_SKIPPED generation=" + requestSeekGeneration
                                    + " sequence=" + selectedSequence
                                    + " reason=segment_too_large declaredBytes=" + declaredLength);
                            return;
                        }

                        HlsDiagnostics.log("SEEK_PREFETCH_OPENED generation=" + requestSeekGeneration
                                + " sequence=" + selectedSequence
                                + " declaredBytes=" + declaredLength
                                + " targetMs=" + targetPositionMs);
                        byte[] buffer = new byte[SEEK_PREFETCH_READ_BUFFER_BYTES];
                        long bytesRead = 0L;
                        while (true) {
                            if (taskGeneration != seekPrefetchGeneration.get()
                                    || Thread.currentThread().isInterrupted()) {
                                throw new InterruptedIOException("Seek prefetch superseded");
                            }
                            int count = source.read(buffer, 0, buffer.length);
                            if (count == C.RESULT_END_OF_INPUT) break;
                            if (count > 0) {
                                bytesRead += count;
                                if (bytesRead > MAX_SEEK_PREFETCH_BYTES) {
                                    HlsDiagnostics.log("SEEK_PREFETCH_LIMIT_REACHED generation="
                                            + requestSeekGeneration + " sequence=" + selectedSequence
                                            + " bytesRead=" + bytesRead);
                                    return;
                                }
                            }
                        }
                        completedSuccessfully = true;
                        HlsDiagnostics.log("SEEK_PREFETCH_COMPLETE generation=" + requestSeekGeneration
                                + " sequence=" + selectedSequence
                                + " bytesRead=" + bytesRead
                                + " elapsedMs=" + Math.max(0L,
                                    android.os.SystemClock.elapsedRealtime() - startedAt));
                    } catch (IOException error) {
                        if (taskGeneration == seekPrefetchGeneration.get()) {
                            HlsDiagnostics.log("SEEK_PREFETCH_FAILED generation=" + requestSeekGeneration
                                    + " sequence=" + selectedSequence
                                    + " " + describeHttpFailure(error));
                        } else {
                            HlsDiagnostics.log("SEEK_PREFETCH_CANCELLED generation="
                                    + requestSeekGeneration + " sequence=" + selectedSequence);
                        }
                    } catch (RuntimeException error) {
                        // Keep provider/cache runtime failures inside the worker.
                        HlsDiagnostics.log("SEEK_PREFETCH_RUNTIME_ERROR generation="
                                + requestSeekGeneration + " sequence=" + selectedSequence
                                + " error=" + error.getClass().getSimpleName());
                        Log.e(TAG, "Catch-up seek prefetch failed", error);
                    } finally {
                        closeQuietly(source);
                        if (activeSeekPrefetchSource == source) activeSeekPrefetchSource = null;
                        if (taskGeneration == seekPrefetchGeneration.get()
                                && activeSeekPrefetchSequence == selectedSequence) {
                            activeSeekPrefetchComplete = completedSuccessfully;
                            if (!completedSuccessfully) {
                                activeSeekPrefetchSequence = -1L;
                                activeSeekPrefetchUri = null;
                            }
                        }
                    }
                });
            } catch (RejectedExecutionException rejected) {
                activeSeekPrefetchSequence = -1L;
                activeSeekPrefetchUri = null;
                activeSeekPrefetchComplete = false;
                HlsDiagnostics.log("SEEK_PREFETCH_REJECTED generation="
                        + requestSeekGeneration + " reason=executor_stopped");
                return;
            }
            activeSeekPrefetchTask = task;
        }

        synchronized void stopSeekPrefetch() {
            activeSeekPrefetchSequence = -1L;
            activeSeekPrefetchUri = null;
            activeSeekPrefetchComplete = false;
            seekPrefetchGeneration.incrementAndGet();
            Future<?> task = activeSeekPrefetchTask;
            activeSeekPrefetchTask = null;
            if (task != null) {
                task.cancel(true);
                if (task instanceof Runnable) {
                    seekPrefetchExecutor.remove((Runnable) task);
                }
            }
            // The worker closes its own DataSource in finally; never close it
            // concurrently from the player-release thread.
            seekPrefetchExecutor.shutdownNow();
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
            DataSpec requestSpec = getFreshPlaylistRequestDataSpec();
            Uri requestUri = requestSpec == null ? activePlaylistRequestUri : requestSpec.uri;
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
                Log.d(TAG, "Direct playlist refresh read: bytes=" + playlistBytes.length                        + ", uri=" + safeUri(playlistUri));
                // The portal redirects the original .m3u8 request to its timeshift host.
                // Parse relative segment URLs against the final response URI, but always
                // repeat the original request DataSpec above (not the redirected URL).
                Uri responseUri = source.getUri() != null ? source.getUri() : playlistUri;
                onPlaylistLoaded(requestSpec.uri, responseUri, playlistBytes);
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
                                                              long previousVersion, long timeoutMs,
                                                              SeekAwareLoadControl seekState,
                                                              long requestSeekGeneration,
                                                              boolean preserveRequestedSequence)
                throws IOException {
            long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
            long nextRefreshMs = 0L;
            String key = playlistSnapshotKey(playlistUri);
            while (true) {
                if (seekState != null && requestSeekGeneration != seekState.getSeekGeneration()
                        && !(preserveRequestedSequence && isActiveSeekPrefetchSequence(sequence))) {
                    HlsDiagnostics.log("SEEK_REFRESH_WAIT_SUPERSEDED requestGeneration="
                            + requestSeekGeneration + " currentGeneration="
                            + seekState.getSeekGeneration() + " sequence=" + sequence);
                    throw new InterruptedIOException("HLS playlist refresh wait superseded by a newer seek");
                }
                PlaylistSnapshot snapshot = playlistSnapshots.get(key);
                if ((snapshot == null || snapshot.version <= previousVersion)
                        && latestPlaylistSnapshot != null
                        && latestPlaylistSnapshot.version > previousVersion) {
                    snapshot = latestPlaylistSnapshot;
                }
                if (snapshot != null && snapshot.version > previousVersion) {
                    Uri updatedUri = snapshot.segmentsBySequence.get(sequence);
                    if (updatedUri != null && !updatedUri.equals(failedUri)) {
                        Log.d(TAG, "Playlist changed segment sequence " + sequence + " to " + updatedUri);
                        return new SegmentReplacement(sequence, updatedUri);
                    }

                    // During a user seek, changing to a later sequence would silently
                    // move playback away from the requested timestamp. Keep the requested
                    // sequence authoritative; normal playback retains the old skip-forward
                    // recovery behavior.
                    if (preserveRequestedSequence) {
                        HlsDiagnostics.log("SEEK_TARGET_SEGMENT_STILL_UNAVAILABLE sequence="
                                + sequence + " preserveTarget=true");
                        return null;
                    }

                    // For ordinary playback only, continue from the next segment present
                    // in the refreshed playlist instead of requesting the same known-bad URL.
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
                    nextRefreshMs = now + 750L;
                }

                try {
                    wait(Math.min(remaining, 50L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for refreshed HLS playlist", interrupted);
                }
            }
        }

        synchronized long getPlaylistVersion(Uri playlistUri) {
            if (playlistUri == null) return playlistVersion;
            PlaylistSnapshot snapshot = playlistSnapshots.get(playlistSnapshotKey(playlistUri));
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
            // Keep the first portal request immutable. Later Media3 refreshes may use
            // the redirected IP URL, and must not overwrite the URL that can issue a
            // fresh portal token.
            if (initialPlaylistDataSpec == null) {
                initialPlaylistDataSpec = dataSpec;
                initialPlaylistRequestUri = dataSpec.uri;
            }
            activePlaylistDataSpec = dataSpec;
            activePlaylistRequestUri = dataSpec.uri;
            Log.d(TAG, "Remembered HLS playlist request: " + safeUri(dataSpec.uri));
        }

        /**
         * For a direct media-playlist redirect, renew the playlist through the original
         * portal URL each time Media3 asks to reload the redirected media-playlist URL.
         * The tracker still sees its own registered URI; only the HTTP request is routed
         * through the portal entry point.
         */
        DataSpec getPlaylistRequestDataSpec(DataSpec requestedSpec) {
            DataSpec initial = initialPlaylistDataSpec;
            Uri initialUri = initialPlaylistRequestUri;
            Uri redirectedUri = initialMediaPlaylistResponseUri;
            if (initialRequestReturnedMediaPlaylist && initial != null && initialUri != null
                    && redirectedUri != null && requestedSpec != null && requestedSpec.uri != null
                    && !requestedSpec.uri.equals(initialUri)
                    && playlistSnapshotKey(requestedSpec.uri).equals(playlistSnapshotKey(redirectedUri))) {
                return initial;
            }
            return requestedSpec;
        }

        DataSpec getFreshPlaylistRequestDataSpec() {
            if (initialRequestReturnedMediaPlaylist && initialPlaylistDataSpec != null) {
                return initialPlaylistDataSpec;
            }
            return activePlaylistDataSpec;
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
            HlsDiagnostics.log("PLAYLIST_REQUEST uri=" + safeUri(dataSpec.uri));
            DataSpec upstreamDataSpec = controller.getPlaylistRequestDataSpec(dataSpec);
            if (upstreamDataSpec != dataSpec) {
                HlsDiagnostics.log("PLAYLIST_REFRESH_VIA_PORTAL trackerUri=" + safeUri(dataSpec.uri)
                        + " portalUri=" + safeUri(upstreamDataSpec.uri));
            }

            int retryIndex = 0;
            while (true) {
                try {
                    long openedLength = upstream.open(upstreamDataSpec);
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

                    // Read-only analysis of the original catch-up manifest. The same bytes
                    // continue through the existing normalization and Media3 pipeline.
                    if (normalizeTargetDuration) {
                        HlsDiagnostics.analyzePlaylist(bytes);
                    }

                    byte[] mediaPlaylistBytes = normalizeTargetDuration
                            ? normalizeCatchupTargetDuration(bytes) : bytes;
                    playlistBytes = mediaPlaylistBytes;
                    playlistPosition = 0;                    Uri responseUri = upstream.getUri() != null ? upstream.getUri() : playlistUri;
                    controller.onPlaylistLoaded(playlistUri, responseUri, mediaPlaylistBytes);
                    HlsDiagnostics.log("PLAYLIST_RESPONSE requestUri=" + safeUri(playlistUri)
                            + " responseUri=" + safeUri(responseUri)
                            + " contentType=" + contentType(upstream.getResponseHeaders())
                            + " bytes=" + bytes.length + " retries=" + retryIndex);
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
            return upstream.getUri();        }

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
        private static final long[] TRANSIENT_RETRY_DELAYS_MS = {200, 500, 900};

        private final DataSource upstream;
        private final RecoveryController controller;
        private final int dataType;
        private final SeekAwareLoadControl seekState;
        private final long expectedSeekGeneration;
        private final boolean preserveForSameTargetSegment;
        private Long requestSequence;
        private Uri originalRequestUri;
        private long requestSeekGeneration;
        private long requestStartedAtRealtimeMs;
        private long targetPositionMs = C.TIME_UNSET;
        private boolean completionLogged;
        private DataSpec segmentBaseSpec;
        private long bytesRead;
        private long expectedLength = C.LENGTH_UNSET;
        private int transientRetryIndex;

        SegmentRetryDataSource(DataSource upstream, RecoveryController controller, int dataType,
                                SeekAwareLoadControl seekState) {
            this(upstream, controller, dataType, seekState, C.TIME_UNSET, false);
        }

        SegmentRetryDataSource(DataSource upstream, RecoveryController controller, int dataType,
                                SeekAwareLoadControl seekState, long expectedSeekGeneration) {
            this(upstream, controller, dataType, seekState, expectedSeekGeneration, false);
        }

        SegmentRetryDataSource(DataSource upstream, RecoveryController controller, int dataType,
                                SeekAwareLoadControl seekState, long expectedSeekGeneration,
                                boolean preserveForSameTargetSegment) {
            this.upstream = upstream;
            this.controller = controller;
            this.dataType = dataType;
            this.seekState = seekState;
            this.expectedSeekGeneration = expectedSeekGeneration;
            this.preserveForSameTargetSegment = preserveForSameTargetSegment;
        }

        private boolean isCurrentSeekTargetRequest() {
            if (seekState == null || dataType != C.DATA_TYPE_MEDIA) return false;
            if (requestSeekGeneration == seekState.getSeekGeneration()
                    && targetPositionMs != C.TIME_UNSET
                    && seekState.getSeekElapsedRealtimeMs() != C.TIME_UNSET
                    && seekState.getSeekElapsedRealtimeMs() <= 15_000L) {
                return true;
            }
            return preserveForSameTargetSegment
                    && controller.isActiveSeekPrefetchSegment(requestSequence, originalRequestUri);
        }

        private boolean wasSupersededBySeek() {
            if (seekState == null || requestSeekGeneration == seekState.getSeekGeneration()) {
                return false;
            }
            return !preserveForSameTargetSegment
                    || !controller.isActiveSeekPrefetchSegment(requestSequence, originalRequestUri);
        }

        private void throwIfSuperseded() throws InterruptedIOException {
            if (wasSupersededBySeek()) {
                HlsDiagnostics.log("SEGMENT_REQUEST_SUPERSEDED dataType=" + dataType
                        + " requestGeneration=" + requestSeekGeneration
                        + " currentGeneration=" + seekState.getSeekGeneration());
                throw new InterruptedIOException("HLS segment request superseded by a newer seek");
            }
        }

        private void sleepForRetryIfCurrent(long waitMs, String operation) throws IOException {
            if (seekState == null) {
                sleepBeforeRetry(waitMs, operation);
                return;
            }
            long deadlineMs = android.os.SystemClock.elapsedRealtime() + waitMs;
            while (true) {
                throwIfSuperseded();
                long remainingMs = deadlineMs - android.os.SystemClock.elapsedRealtime();
                if (remainingMs <= 0L) return;
                try {
                    Thread.sleep(Math.min(remainingMs, 50L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while retrying " + operation, interrupted);
                }
            }
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            Long requestedSequence = controller.findSequenceForSegment(dataSpec.uri);
            if (seekState != null && expectedSeekGeneration != C.TIME_UNSET
                    && expectedSeekGeneration != seekState.getSeekGeneration()
                    && (!preserveForSameTargetSegment
                        || !controller.isActiveSeekPrefetchSegment(requestedSequence, dataSpec.uri))) {
                throw new InterruptedIOException("HLS seek prefetch superseded before open");
            }
            requestSequence = requestedSequence;
            originalRequestUri = dataSpec.uri;
            segmentBaseSpec = dataSpec;
            requestSeekGeneration = expectedSeekGeneration != C.TIME_UNSET
                    ? expectedSeekGeneration
                    : (seekState == null ? 0L : seekState.getSeekGeneration());
            requestStartedAtRealtimeMs = android.os.SystemClock.elapsedRealtime();
            targetPositionMs = seekState == null ? C.TIME_UNSET : seekState.getSeekTargetPositionMs();
            completionLogged = false;
            bytesRead = 0L;
            expectedLength = C.LENGTH_UNSET;
            transientRetryIndex = 0;
            long seekElapsedMs = seekState == null ? C.TIME_UNSET : seekState.getSeekElapsedRealtimeMs();
            HlsDiagnostics.log("SEGMENT_REQUEST dataType=" + dataType + " uri=" + safeUri(dataSpec.uri)
                    + " sequence=" + requestedSequence
                    + " position=" + dataSpec.position + " length=" + dataSpec.length
                    + " seekGeneration=" + requestSeekGeneration
                    + " seekTargetPositionMs=" + targetPositionMs
                    + " seekElapsedMs=" + seekElapsedMs);
            // Media3's HLS chunk source selects the media segment for the seek target.
            // Observe and prioritize its recovery path here rather than issuing a duplicate prefetch.
            if (seekState != null && targetPositionMs != C.TIME_UNSET
                    && seekElapsedMs != C.TIME_UNSET && seekElapsedMs <= 10_000L
                    && dataType == C.DATA_TYPE_MEDIA) {
                HlsDiagnostics.log("SEEK_SEGMENT_SELECTED generation=" + requestSeekGeneration
                        + " sequence=" + requestedSequence
                        + " targetPositionMs=" + targetPositionMs
                        + " seekElapsedMs=" + seekElapsedMs
                        + " selector=Media3_HLS");
            }
            return openWithRecovery(dataSpec);
        }

        private long openWithRecovery(DataSpec firstSpec) throws IOException {
            DataSpec currentSpec = firstSpec;
            int expiredRetryIndex = 0;
            int timeoutPlaylistRefreshAttempts = 0;
            Uri playlistUri = controller.activePlaylistUri;
            Long segmentSequence = controller.findSequenceForSegment(currentSpec.uri);

            while (true) {
                throwIfSuperseded();
                try {
                    long length = upstream.open(currentSpec);
                    throwIfSuperseded();
                    expectedLength = length == C.LENGTH_UNSET ? C.LENGTH_UNSET : bytesRead + length;
                    long openDurationMs = Math.max(0L,
                            android.os.SystemClock.elapsedRealtime() - requestStartedAtRealtimeMs);
                    long seekElapsedMs = seekState == null ? C.TIME_UNSET : seekState.getSeekElapsedRealtimeMs();
                    HlsDiagnostics.log("SEGMENT_OPENED dataType=" + dataType
                            + " uri=" + safeUri(currentSpec.uri)
                            + " responseUri=" + safeUri(upstream.getUri())
                            + " length=" + length
                            + " openDurationMs=" + openDurationMs
                            + " seekGeneration=" + requestSeekGeneration
                            + " seekTargetPositionMs=" + targetPositionMs
                            + " seekElapsedMs=" + seekElapsedMs
                            + " contentType=" + contentType(upstream.getResponseHeaders()));
                    return length;
                } catch (IOException error) {
                    throwIfSuperseded();
                    HlsDiagnostics.log("SEGMENT_OPEN_ERROR uri=" + safeUri(currentSpec.uri)
                            + " sequence=" + segmentSequence + " " + describeHttpFailure(error));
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
                                    Math.max(2500L, waitMs), seekState, requestSeekGeneration,
                                    isCurrentSeekTargetRequest());
                            if (replacement != null) {                                currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                                segmentBaseSpec = segmentBaseSpec.buildUpon()
                                        .setUri(replacement.uri)
                                        .build();
                                segmentSequence = replacement.sequence;
                                Log.d(TAG, "Retrying refreshed HLS segment sequence " + segmentSequence
                                        + ": " + safeUri(replacement.uri));
                            } else {
                                Log.w(TAG, "No replacement HLS segment found for sequence " + segmentSequence);
                                sleepForRetryIfCurrent(waitMs, "expired HLS segment");
                            }
                        } else {
                            sleepForRetryIfCurrent(waitMs, "expired HLS segment");
                        }
                        continue;
                    }

                    if (isTransient(error) && transientRetryIndex < TRANSIENT_RETRY_DELAYS_MS.length) {
                        long waitMs = TRANSIENT_RETRY_DELAYS_MS[transientRetryIndex++];
                        Log.w(TAG, "HLS segment open interrupted; retry " + transientRetryIndex
                                + "/" + TRANSIENT_RETRY_DELAYS_MS.length + " after " + waitMs
                                + " ms: " + safeUri(currentSpec.uri), error);
                        closeQuietly(upstream);
                        sleepForRetryIfCurrent(waitMs, "HLS segment open");
                        continue;
                    }

                    // Only after the normal same-URL retries fail, make one bounded
                    // portal playlist refresh attempt. This reuses build 234's original
                    // portal request (including its current token) and does not change
                    // Media3's normal background playlist polling cadence.
                    if (isTransient(error) && bytesRead == 0L && segmentSequence != null
                            && playlistUri != null && timeoutPlaylistRefreshAttempts < 1) {
                        timeoutPlaylistRefreshAttempts++;
                        closeQuietly(upstream);
                        long previousVersion = controller.getPlaylistVersion(playlistUri);
                        RecoveryController.SegmentReplacement replacement =
                                controller.awaitUpdatedSegment(playlistUri, segmentSequence,
                                        currentSpec.uri, previousVersion, 2500L,
                                        seekState, requestSeekGeneration,
                                        isCurrentSeekTargetRequest());
                        if (replacement != null) {
                            currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                            segmentBaseSpec = segmentBaseSpec.buildUpon()
                                    .setUri(replacement.uri)
                                    .build();
                            segmentSequence = replacement.sequence;
                            transientRetryIndex = 0;
                            HlsDiagnostics.log("SEGMENT_TIMEOUT_REFRESH_RETRY sequence="
                                    + segmentSequence + " uri=" + safeUri(replacement.uri));
                            continue;
                        }
                        HlsDiagnostics.log("SEGMENT_TIMEOUT_REFRESH_NO_REPLACEMENT sequence="
                                + segmentSequence);
                    }
                    throw error;
                }
            }
        }

        private void retryRead(IOException error) throws IOException {
            throwIfSuperseded();
            HlsDiagnostics.log("SEGMENT_READ_ERROR uri="
                    + safeUri(segmentBaseSpec == null ? null : segmentBaseSpec.uri)
                    + " bytesRead=" + bytesRead + " " + describeHttpFailure(error));
            if (!isTransient(error) || transientRetryIndex >= TRANSIENT_RETRY_DELAYS_MS.length) {
                throw error;
            }
            long waitMs = TRANSIENT_RETRY_DELAYS_MS[transientRetryIndex++];
            DataSpec resumeSpec = resumeAt(segmentBaseSpec, bytesRead);
            Log.w(TAG, "HLS segment read interrupted at byte " + bytesRead
                    + "; retry " + transientRetryIndex + "/" + TRANSIENT_RETRY_DELAYS_MS.length
                    + " after " + waitMs + " ms: " + safeUri(segmentBaseSpec.uri), error);
            closeQuietly(upstream);
            sleepForRetryIfCurrent(waitMs, "HLS segment read");
            openWithRecovery(resumeSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            while (true) {
                throwIfSuperseded();
                try {
                    int count = upstream.read(buffer, offset, length);
                    throwIfSuperseded();
                    if (count > 0) {
                        bytesRead += count;
                    } else if (count == C.RESULT_END_OF_INPUT) {
                        if (expectedLength != C.LENGTH_UNSET && bytesRead < expectedLength) {
                            retryRead(new EOFException("HLS segment ended at " + bytesRead
                                    + " bytes; expected " + expectedLength));
                            continue;
                        }
                        if (!completionLogged) {
                            completionLogged = true;
                            long elapsedMs = Math.max(0L,
                                    android.os.SystemClock.elapsedRealtime() - requestStartedAtRealtimeMs);
                            HlsDiagnostics.log("SEGMENT_READ_COMPLETE dataType=" + dataType
                                    + " uri=" + safeUri(segmentBaseSpec == null ? null : segmentBaseSpec.uri)
                                    + " bytesRead=" + bytesRead
                                    + " elapsedMs=" + elapsedMs
                                    + " seekGeneration=" + requestSeekGeneration
                                    + " seekTargetPositionMs=" + targetPositionMs);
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
            if (!completionLogged && requestStartedAtRealtimeMs > 0L && segmentBaseSpec != null) {
                long elapsedMs = Math.max(0L,
                        android.os.SystemClock.elapsedRealtime() - requestStartedAtRealtimeMs);
                HlsDiagnostics.log("SEGMENT_READ_CLOSED dataType=" + dataType
                        + " uri=" + safeUri(segmentBaseSpec.uri)
                        + " bytesRead=" + bytesRead
                        + " elapsedMs=" + elapsedMs
                        + " seekGeneration=" + requestSeekGeneration
                        + " currentSeekGeneration="
                        + (seekState == null ? requestSeekGeneration : seekState.getSeekGeneration())
                        + " completed=false");
            }
            segmentBaseSpec = null;
            bytesRead = 0L;
            expectedLength = C.LENGTH_UNSET;
            transientRetryIndex = 0;
            upstream.close();
        }
    }

}