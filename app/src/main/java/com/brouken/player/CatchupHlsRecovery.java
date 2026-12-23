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
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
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
    private static final long[] RETRY_DELAYS_MS = {150, 300, 600, 1000};
    private CatchupHlsRecovery() {}

    interface LiveHlsRecoveryListener {
        void onSegmentServerUnreachable(String serverHost, int consecutiveTimeouts,
                                        long latestMediaSequence);
    }

    static HlsMediaSource.Factory createFactory(
            GrowingHlsDataSource.Factory growingDataSourceFactory,
            boolean enable404Recovery,
            boolean enableBackgroundPlaylistRefresh,
            boolean enableLiveBackgroundPlaylistRefresh,
            SeekAwareLoadControl seekState,
            LiveHlsRecoveryListener liveHlsRecoveryListener) {
        RecoveryController controller = new RecoveryController(
                enableBackgroundPlaylistRefresh, enableLiveBackgroundPlaylistRefresh,
                liveHlsRecoveryListener);
        controller.setPlaylistDataSourceFactory(growingDataSourceFactory);

        HlsDataSourceFactory hlsDataSourceFactory = dataType -> {
            DataSource source = growingDataSourceFactory.createDataSource();
            HlsDiagnostics.log("HLS_DATA_SOURCE_CREATE dataType=" + dataType);
            if (dataType == C.DATA_TYPE_MANIFEST) {
                return new PlaylistTrackingDataSource(source, controller,
                        enableBackgroundPlaylistRefresh, enableLiveBackgroundPlaylistRefresh);
            }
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


    private static boolean isLiveSegmentTransportFailure(IOException error) {
        Throwable current = error;
        while (current != null) {
            // Segment delivery can fail either while opening the TCP connection
            // or after it has opened and started transferring bytes.
            if (current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof NoRouteToHostException) {
                return true;
            }
            if (current instanceof SocketException && current.getMessage() != null) {
                String message = current.getMessage().toLowerCase(java.util.Locale.ROOT);
                if (message.contains("connection reset")
                        || message.contains("connection aborted")
                        || message.contains("broken pipe")
                        || message.contains("network is unreachable")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static String connectionTimeoutHost(IOException error, Uri fallbackUri) {
        Throwable current = error;
        java.util.regex.Pattern pattern = java.util.regex.Pattern
                .compile("(?i)failed to connect to ([^/\\s]+)");
        while (current != null) {
            if (current.getMessage() != null) {
                // ConnectException and SocketTimeoutException both include the
                // real redirected segment host in common Android network errors.
                java.util.regex.Matcher matcher = pattern.matcher(current.getMessage());
                if (matcher.find()) {
                    String host = matcher.group(1).trim();
                    int colon = host.lastIndexOf(':');
                    if (colon > 0 && host.indexOf(':') == colon) host = host.substring(0, colon);
                    if (host.matches("[A-Za-z0-9._-]{1,253}")) return host;
                }
            }
            current = current.getCause();
        }
        String host = fallbackUri == null ? null : fallbackUri.getHost();
        return host != null && host.matches("[A-Za-z0-9._-]{1,253}") ? host : "unknown";
    }

    private static boolean isIncompleteStreamRead(IOException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof EOFException) return true;
            if (current instanceof java.net.ProtocolException && current.getMessage() != null
                    && current.getMessage().toLowerCase(java.util.Locale.ROOT)
                            .contains("unexpected end of stream")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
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
                    || current instanceof EOFException
                    || (current instanceof java.net.ProtocolException
                        && current.getMessage() != null
                        && current.getMessage().toLowerCase(java.util.Locale.ROOT)
                                .contains("unexpected end of stream"))) {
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
        private static final long BACKGROUND_REFRESH_INTERVAL_MS = 3500L;
        private static final long BACKGROUND_REFRESH_INITIAL_DELAY_MS = 1500L;
        // Two full connection timeouts are enough to identify a dead segment host
        // when the HLS media playlist is still being fetched successfully.
        private static final int LIVE_HLS_UNREACHABLE_THRESHOLD = 2;
        private static final long LIVE_HLS_FAILURE_WINDOW_MS = 35_000L;
        private static final long LIVE_HLS_PLAYLIST_FRESHNESS_MS = 20_000L;

        private final boolean enableBackgroundPlaylistRefresh;
        private final boolean enableLiveBackgroundPlaylistRefresh;
        private final boolean enableCatchupOutagePortalRefresh;
        private final LiveHlsRecoveryListener liveHlsRecoveryListener;
        private volatile long liveBackgroundRefreshIntervalMs = 5_000L;
        private volatile boolean liveHlsManifestConfirmed;
        // During a Live HLS outage, poll the original portal more frequently so
        // it can issue a renewed segment URL/token. Return to normal cadence after
        // a complete media segment is received.
        private volatile boolean liveTokenRefreshMode;
        // A tracker refresh can be ignored while Media3 already has a playlist
        // request in flight. Use a separate loader thread for a real portal GET.
        private boolean livePortalDirectRefreshInFlight;
        private volatile boolean catchupOutageRefreshActive;
        private boolean catchupPortalDirectRefreshInFlight;
        private volatile Runnable catchupOutagePortalRefreshRunnable;
        private long liveSegmentTimeoutWindowStartedMs = C.TIME_UNSET;
        private long liveSegmentTimeoutLastFailureMs = C.TIME_UNSET;
        private long liveSegmentTimeoutBaselineSequence = C.TIME_UNSET;
        private int liveSegmentTimeoutCount;
        private String liveSegmentTimeoutHost;
        private boolean liveSegmentTimeoutReported;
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
        // Keep the actual media-segment response host; portal request URLs often redirect.
        private volatile Uri latestLiveSegmentResponseUri;
        private final Map<String, PlaylistSnapshot> playlistSnapshots = new HashMap<>();
        // Preserve the sequence identity of recently advertised URLs even when an
        // outage refresh discards old playlist snapshots. This lets a segment request
        // already in flight be matched to its newly tokenized URL by media sequence.
        private final LinkedHashMap<String, Long> segmentSequenceHistory = new LinkedHashMap<>();
        private static final int MAX_SEGMENT_SEQUENCE_HISTORY = 512;
        private static final int CATCHUP_SEGMENT_CACHE_MAX_BYTES = 12 * 1024 * 1024;
        // A single completed catch-up TS segment can be reused by a later seek.
        // This cache issues no extra network requests and is capped at 12 MiB.
        private long cachedCatchupSegmentSequence = C.TIME_UNSET;
        private byte[] cachedCatchupSegmentBytes;

        private static final class PlaylistSnapshot {
            final long version;
            final long mediaSequence;
            final long loadedAtRealtimeMs;
            final boolean endList;
            final boolean vodPlaylist;
            final Map<Long, Uri> segmentsBySequence;
            final Map<String, Long> sequenceByUri;
            PlaylistSnapshot(long version, long mediaSequence, long loadedAtRealtimeMs,
                             boolean endList, boolean vodPlaylist,
                             Map<Long, Uri> segmentsBySequence) {
                this.version = version;
                this.mediaSequence = mediaSequence;
                this.loadedAtRealtimeMs = loadedAtRealtimeMs;
                this.endList = endList;
                this.vodPlaylist = vodPlaylist;
                this.segmentsBySequence = segmentsBySequence;
                this.sequenceByUri = new HashMap<>();
                for (Map.Entry<Long, Uri> entry : segmentsBySequence.entrySet()) {
                    sequenceByUri.put(entry.getValue().toString(), entry.getKey());
                }
            }
        }

        private long playlistVersion;

        RecoveryController(boolean enableBackgroundPlaylistRefresh,
                           boolean enableLiveBackgroundPlaylistRefresh,
                           LiveHlsRecoveryListener liveHlsRecoveryListener) {
            this.enableBackgroundPlaylistRefresh = enableBackgroundPlaylistRefresh;
            this.enableLiveBackgroundPlaylistRefresh = enableLiveBackgroundPlaylistRefresh;
            this.enableCatchupOutagePortalRefresh =
                    enableBackgroundPlaylistRefresh && !enableLiveBackgroundPlaylistRefresh;
            this.liveHlsRecoveryListener = liveHlsRecoveryListener;
        }

        private long getBackgroundPlaylistRefreshIntervalMs() {
            // Preserve the proven catch-up cadence exactly. Live HLS adapts its
            // additional poll to the manifest's real segment cadence.
            if (enableLiveBackgroundPlaylistRefresh && liveTokenRefreshMode) {
                return 2_000L;
            }
            return enableBackgroundPlaylistRefresh
                    ? BACKGROUND_REFRESH_INTERVAL_MS : liveBackgroundRefreshIntervalMs;
        }

        private void startBackgroundPlaylistRefresh() {
            if ((!enableBackgroundPlaylistRefresh && !enableLiveBackgroundPlaylistRefresh)
                    || activePlaylistRequestUri == null || tracker == null || trackerHandler == null) {
                return;
            }
            synchronized (this) {
                if (backgroundRefreshRunnable != null) return;
                BackgroundPlaylistRefreshRunnable runnable =
                        new BackgroundPlaylistRefreshRunnable(this, trackerHandler);
                backgroundRefreshRunnable = runnable;
                trackerHandler.postDelayed(runnable, BACKGROUND_REFRESH_INITIAL_DELAY_MS);
                String mode = enableBackgroundPlaylistRefresh ? "CATCHUP" : "LIVE_HLS";
                HlsDiagnostics.log("BACKGROUND_REFRESH_STARTED mode=" + mode
                        + " intervalMs=" + getBackgroundPlaylistRefreshIntervalMs());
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
            stopCatchupOutagePortalRefresh();
        }

        private void startCatchupOutagePortalRefresh() {
            Handler handler = trackerHandler;
            if (!enableCatchupOutagePortalRefresh || handler == null
                    || activePlaylistRequestUri == null) {
                return;
            }
            synchronized (this) {
                if (catchupOutageRefreshActive || catchupOutagePortalRefreshRunnable != null) {
                    return;
                }
                catchupOutageRefreshActive = true;
                Runnable runnable = new Runnable() {
                    @Override
                    public void run() {
                        if (!catchupOutageRefreshActive) return;
                        refreshCatchupPortalDirectlyAsync();
                        Handler currentHandler = trackerHandler;
                        if (catchupOutageRefreshActive && currentHandler != null
                                && catchupOutagePortalRefreshRunnable == this) {
                            currentHandler.postDelayed(this, 2_000L);
                        }
                    }
                };
                catchupOutagePortalRefreshRunnable = runnable;
                HlsDiagnostics.log("CATCHUP_PORTAL_OUTAGE_REFRESH_STARTED intervalMs=2000"
                        + " originalPortal=true trigger=segment_transport_failure");
                handler.post(runnable);
            }
        }

        private void stopCatchupOutagePortalRefresh() {
            catchupOutageRefreshActive = false;
            Handler handler = trackerHandler;
            Runnable runnable = catchupOutagePortalRefreshRunnable;
            catchupOutagePortalRefreshRunnable = null;
            if (handler != null && runnable != null) {
                handler.removeCallbacks(runnable);
            }
        }

        private void refreshCatchupPortalDirectlyAsync() {
            if (!enableCatchupOutagePortalRefresh || !catchupOutageRefreshActive) return;
            synchronized (this) {
                if (catchupPortalDirectRefreshInFlight) return;
                catchupPortalDirectRefreshInFlight = true;
            }
            Thread refreshThread = new Thread(() -> {
                Uri playlistUri = activePlaylistUri != null
                        ? activePlaylistUri : activePlaylistRequestUri;
                long beforeVersion = getPlaylistVersion(playlistUri);
                HlsDiagnostics.log("CATCHUP_PORTAL_DIRECT_REFRESH_REQUEST originalPortal=true"
                        + " previousVersion=" + beforeVersion);
                try {
                    fetchPlaylistDirectly(playlistUri);
                    long afterVersion = getPlaylistVersion(playlistUri);
                    HlsDiagnostics.log("CATCHUP_PORTAL_DIRECT_REFRESH_RESULT"
                            + " previousVersion=" + beforeVersion
                            + " currentVersion=" + afterVersion
                            + " playlistUpdated=" + (afterVersion > beforeVersion));
                } finally {
                    synchronized (RecoveryController.this) {
                        catchupPortalDirectRefreshInFlight = false;
                    }
                }
            }, "CatchupPortalOutageRefresh");
            refreshThread.setDaemon(true);
            refreshThread.start();
        }

        private void refreshPlaylistInBackground() {
            HlsPlaylistTracker currentTracker = tracker;
            Uri requestUri = activePlaylistRequestUri;
            if (currentTracker == null || requestUri == null) return;
            try {
                HlsDiagnostics.log("TRACKER_REFRESH_ATTEMPT uri=" + safeUri(requestUri));
                if (enableLiveBackgroundPlaylistRefresh && liveTokenRefreshMode) {
                    HlsDiagnostics.log("LIVE_HLS_PORTAL_TOKEN_REFRESH_POLL originalPortal=true intervalMs=2000");
                }
                // Use the original URI registered by Media3, not the redirect target.
                // Media3 ignores this call while the same playlist request is in flight.
                currentTracker.refreshPlaylist(requestUri);
                // Do not mistake tracker.refreshPlaylist() for a guaranteed HTTP
                // request: Media3 may silently coalesce it with an in-flight load.
                // During a Live outage, explicitly fetch the original portal URL
                // using its captured request spec so fresh segment URLs/tokens can
                // be observed even while the tracker is busy.
                refreshLivePortalDirectlyAsync(requestUri);
            } catch (RuntimeException error) {
                Log.w(TAG, "Background HLS playlist refresh failed for "
                        + safeUri(requestUri), error);
            }
        }

        private void refreshLivePortalDirectlyAsync(Uri playlistUri) {
            if (!enableLiveBackgroundPlaylistRefresh || !liveTokenRefreshMode
                    || playlistUri == null) {
                return;
            }
            synchronized (this) {
                if (livePortalDirectRefreshInFlight) return;
                livePortalDirectRefreshInFlight = true;
            }
            Thread refreshThread = new Thread(() -> {
                long beforeVersion = getPlaylistVersion(playlistUri);
                HlsDiagnostics.log("LIVE_HLS_PORTAL_DIRECT_REFRESH_STARTED originalPortal=true"
                        + " previousVersion=" + beforeVersion);
                try {
                    fetchPlaylistDirectly(playlistUri);
                    long afterVersion = getPlaylistVersion(playlistUri);
                    HlsDiagnostics.log("LIVE_HLS_PORTAL_DIRECT_REFRESH_FINISHED"
                            + " previousVersion=" + beforeVersion
                            + " currentVersion=" + afterVersion
                            + " playlistUpdated=" + (afterVersion > beforeVersion));
                } finally {
                    synchronized (RecoveryController.this) {
                        livePortalDirectRefreshInFlight = false;
                    }
                }
            }, "LiveHlsPortalRefresh");
            refreshThread.setDaemon(true);
            refreshThread.start();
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
                if (controller.backgroundRefreshRunnable == this
                        && controller.tracker != null && controller.trackerHandler == handler) {
                    handler.postDelayed(this, controller.getBackgroundPlaylistRefreshIntervalMs());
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

        private static long calculateLiveBackgroundRefreshIntervalMs(String body) {
            double segmentCadenceSeconds = 0d;
            java.util.regex.Matcher targetMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXT-X-TARGETDURATION:[ \\t]*(\\d+)")
                    .matcher(body);
            if (targetMatcher.find()) {
                try {
                    segmentCadenceSeconds = Long.parseLong(targetMatcher.group(1));
                } catch (NumberFormatException ignored) {
                    // Fall back to the actual EXTINF durations below.
                }
            }

            java.util.regex.Matcher segmentMatcher = java.util.regex.Pattern
                    .compile("(?m)^#EXTINF:([0-9]+(?:\\.[0-9]+)?)")
                    .matcher(body);
            while (segmentMatcher.find()) {
                try {
                    double seconds = Double.parseDouble(segmentMatcher.group(1));
                    if (!Double.isNaN(seconds) && !Double.isInfinite(seconds)) {
                        segmentCadenceSeconds = Math.max(segmentCadenceSeconds, seconds);
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore malformed segment durations.
                }
            }
            if (segmentCadenceSeconds <= 0d) return 5_000L;
            long halfSegmentMs = Math.round(segmentCadenceSeconds * 500d);
            return Math.max(3_500L, Math.min(15_000L, halfSegmentMs));
        }

        private static boolean hasRotatingTokenChange(Uri oldUri, Uri newUri) {
            if (oldUri == null || newUri == null) return false;
            String[] tokenKeys = {"lvtoken", "token", "access_token", "auth",
                    "signature", "sig", "expires", "exp", "jwt", "session"};
            for (String tokenKey : tokenKeys) {
                List<String> oldValues = oldUri.getQueryParameters(tokenKey);
                List<String> newValues = newUri.getQueryParameters(tokenKey);
                if (!oldValues.equals(newValues) && (!oldValues.isEmpty() || !newValues.isEmpty())) {
                    return true;
                }
            }
            return false;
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

            // Keep a bounded identity-only history. The old URLs are never selected for
            // playback again; they are retained solely so a reopened DataSource can tell
            // which HLS media sequence its failed request belonged to.
            for (Map.Entry<Long, Uri> entry : segments.entrySet()) {
                segmentSequenceHistory.put(entry.getValue().toString(), entry.getKey());
            }
            while (segmentSequenceHistory.size() > MAX_SEGMENT_SEQUENCE_HISTORY) {
                java.util.Iterator<String> oldest = segmentSequenceHistory.keySet().iterator();
                if (!oldest.hasNext()) break;
                oldest.next();
                oldest.remove();
            }

            String key = playlistSnapshotKey(uri);
            boolean discardOldUrlsDuringOutage = enableLiveBackgroundPlaylistRefresh
                    || (enableCatchupOutagePortalRefresh && catchupOutageRefreshActive);
            PlaylistSnapshot previousSnapshot = playlistSnapshots.get(key);
            boolean playlistIdentityChanged = discardOldUrlsDuringOutage
                    && latestPlaylistSnapshotUri != null
                    && !playlistSnapshotKey(latestPlaylistSnapshotUri).equals(key);
            if (previousSnapshot == null && discardOldUrlsDuringOutage) {
                previousSnapshot = latestPlaylistSnapshot;
            }
            int replacedSegmentUrls = 0;
            int rotatedTokenUrls = 0;
            if (previousSnapshot != null && discardOldUrlsDuringOutage) {
                for (Map.Entry<Long, Uri> entry : segments.entrySet()) {
                    Uri oldSegmentUri = previousSnapshot.segmentsBySequence.get(entry.getKey());
                    Uri newSegmentUri = entry.getValue();
                    if (oldSegmentUri != null && !oldSegmentUri.equals(newSegmentUri)) {
                        replacedSegmentUrls++;
                        if (hasRotatingTokenChange(oldSegmentUri, newSegmentUri)) {
                            rotatedTokenUrls++;
                        }
                    }
                }
            }
            if ((replacedSegmentUrls > 0 || playlistIdentityChanged) && discardOldUrlsDuringOutage) {
                // Keep only the newest manifest snapshot during an outage. Old
                // segment URLs, including expired-token URLs or URLs from a previous
                // redirected host, must not be reused.
                playlistSnapshots.clear();
                String mode = enableCatchupOutagePortalRefresh ? "CATCHUP" : "LIVE_HLS";
                if (rotatedTokenUrls > 0) {
                    HlsDiagnostics.log(mode + "_TOKEN_ROTATED tokenValuesChanged="
                            + rotatedTokenUrls + " oldTokenDiscarded=true");
                } else {
                    HlsDiagnostics.log(mode + "_SEGMENT_URLS_UPDATED changed="
                            + replacedSegmentUrls + " playlistIdentityChanged="
                            + playlistIdentityChanged + " oldUrlsDiscarded=true");
                }
            }
            boolean endList = body.contains("#EXT-X-ENDLIST");
            boolean vodPlaylist = body.contains("#EXT-X-PLAYLIST-TYPE:VOD");
            playlistVersion++;
            PlaylistSnapshot snapshot = new PlaylistSnapshot(
                    playlistVersion, mediaSequence,
                    android.os.SystemClock.elapsedRealtime(), endList, vodPlaylist, segments);
            playlistSnapshots.put(key, snapshot);
            latestPlaylistSnapshot = snapshot;
            latestPlaylistSnapshotUri = uri;
            activePlaylistUri = uri;
            notifyAll();
            if (enableLiveBackgroundPlaylistRefresh) {
                // Smart reconnects are allowed only after a real, non-VOD live
                // media playlist has been positively identified.
                liveHlsManifestConfirmed = !endList && !vodPlaylist;
            }
            if (enableLiveBackgroundPlaylistRefresh && !endList && !vodPlaylist) {
                liveBackgroundRefreshIntervalMs = calculateLiveBackgroundRefreshIntervalMs(body);
            }
            HlsDiagnostics.log("PLAYLIST_PARSED uri=" + safeUri(uri) + " mediaSequence=" + mediaSequence
                    + " segments=" + segments.size() + " version=" + playlistVersion
                    + " targetDuration=" + tagValue(body, "#EXT-X-TARGETDURATION:")
                    + " endList=" + endList
                    + " liveRefreshIntervalMs="
                    + (enableLiveBackgroundPlaylistRefresh && !endList && !vodPlaylist
                        ? liveBackgroundRefreshIntervalMs : -1L));
            if (enableLiveBackgroundPlaylistRefresh) {
                if (endList || vodPlaylist) {
                    stopBackgroundPlaylistRefresh();
                } else {
                    startBackgroundPlaylistRefresh();
                }
            } else if (enableBackgroundPlaylistRefresh) {
                startBackgroundPlaylistRefresh();
            }
        }

        synchronized Long findSequenceForSegment(Uri segmentUri) {
            if (segmentUri == null) return null;
            String key = segmentUri.toString();
            for (PlaylistSnapshot snapshot : playlistSnapshots.values()) {
                Long sequence = snapshot.sequenceByUri.get(key);
                if (sequence != null) return sequence;
            }
            return segmentSequenceHistory.get(key);
        }

        private PlaylistSnapshot latestSnapshotFor(Uri playlistUri) {
            if (playlistUri != null) {
                PlaylistSnapshot matching = playlistSnapshots.get(playlistSnapshotKey(playlistUri));
                if (matching != null) return matching;
            }
            return latestPlaylistSnapshot;
        }

        synchronized Uri getCurrentSegmentUri(long sequence) {
            PlaylistSnapshot snapshot = latestPlaylistSnapshot;
            if (snapshot == null || snapshot.endList || snapshot.vodPlaylist) return null;
            return snapshot.segmentsBySequence.get(sequence);
        }

        synchronized boolean isCatchupHlsPlayback() {
            return enableCatchupOutagePortalRefresh;
        }

        synchronized byte[] getCachedCatchupSegment(long sequence) {
            if (!enableCatchupOutagePortalRefresh || sequence == C.TIME_UNSET
                    || sequence != cachedCatchupSegmentSequence) {
                return null;
            }
            return cachedCatchupSegmentBytes;
        }

        synchronized void cacheCatchupSegment(long sequence, byte[] bytes) {
            if (!enableCatchupOutagePortalRefresh || sequence == C.TIME_UNSET
                    || bytes == null || bytes.length == 0
                    || bytes.length > CATCHUP_SEGMENT_CACHE_MAX_BYTES) {
                return;
            }
            cachedCatchupSegmentSequence = sequence;
            cachedCatchupSegmentBytes = bytes;
            HlsDiagnostics.log("CATCHUP_SEGMENT_CACHE_STORED sequence=" + sequence
                    + " bytes=" + bytes.length + " maxBytes="
                    + CATCHUP_SEGMENT_CACHE_MAX_BYTES + " entries=1");
        }

        /**
         * A few IPTV catch-up portals expose the newest EVENT segment as a growing
         * file. Its HTTP Content-Length can describe only the bytes available at the
         * instant of the request, even though EXTINF advertises the full segment.
         * Keep reading the current tail until a following segment is published.
         */
        synchronized boolean isGrowingCatchupLastSegment(Uri segmentUri, Long sequence) {
            if (!enableCatchupOutagePortalRefresh || segmentUri == null || sequence == null) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_NOT_TAIL reason=feature_or_identity_missing"
                        + " enabled=" + enableCatchupOutagePortalRefresh
                        + " sequence=" + sequence
                        + " uri=" + safeUri(segmentUri));
                return false;
            }

            // The playlist response URI can differ from the URI Media3 uses to
            // identify the tracker bundle after a portal redirect. There is only
            // one active media playlist for this player instance, so use the
            // newest validated snapshot rather than looking it up again by the
            // possibly redirected tracker URI.
            PlaylistSnapshot snapshot = latestPlaylistSnapshot;
            if (snapshot == null) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_NOT_TAIL reason=no_snapshot"
                        + " sequence=" + sequence + " uri=" + safeUri(segmentUri));
                return false;
            }
            if (snapshot.endList || snapshot.vodPlaylist) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_NOT_TAIL reason=final_playlist"
                        + " sequence=" + sequence + " endList=" + snapshot.endList
                        + " vod=" + snapshot.vodPlaylist);
                return false;
            }
            Uri listedUri = snapshot.segmentsBySequence.get(sequence);
            if (listedUri == null) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_NOT_TAIL reason=sequence_missing"
                        + " sequence=" + sequence
                        + " playlistVersion=" + snapshot.version);
                return false;
            }
            // Some catch-up portals rotate the URL/token on playlist refresh. The
            // stable identity is the HLS media sequence, not its temporary URL.
            if (segmentUri != null && !listedUri.equals(segmentUri)) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_URL_ROTATED sequence="
                        + sequence + " requestedUri=" + safeUri(segmentUri)
                        + " currentUri=" + safeUri(listedUri)
                        + " playlistVersion=" + snapshot.version);
            }
            long lastSequence = Long.MIN_VALUE;
            for (Long candidate : snapshot.segmentsBySequence.keySet()) {
                if (candidate != null && candidate > lastSequence) lastSequence = candidate;
            }
            boolean isLast = sequence.longValue() == lastSequence;
            if (!isLast) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_NOT_TAIL reason=not_latest_sequence"
                        + " sequence=" + sequence + " lastSequence=" + lastSequence
                        + " playlistVersion=" + snapshot.version);
            }
            return isLast;
        }

        void recordCatchupTransportFailure(IOException error, String phase) {
            if (!enableCatchupOutagePortalRefresh
                    || (!isExpiredSegment(error) && !isTransient(error))) {
                return;
            }
            HlsDiagnostics.log("CATCHUP_TRANSPORT_INTERRUPTION_CONFIRMED phase=" + phase
                    + " failure=" + describeHttpFailure(error));
            startCatchupOutagePortalRefresh();
        }

        synchronized boolean isLiveHlsPlayback() {
            return enableLiveBackgroundPlaylistRefresh && liveHlsManifestConfirmed;
        }

        /**
         * A live segment can be rejected after the playlist itself has refreshed
         * successfully (for example 403 on a stale segment URL). Switch to the
         * fast original-portal refresh path, but do not classify this as a dead
         * segment host or force a full player restart.
         */
        void noteLiveHlsSegmentUrlFailure(IOException error, String phase) {
            if (!isLiveHlsPlayback()
                    || (!isExpiredSegment(error) && !isIncompleteStreamRead(error))) {
                return;
            }
            final boolean modeStarted;
            synchronized (this) {
                modeStarted = !liveTokenRefreshMode;
                liveTokenRefreshMode = true;
            }
            HlsDiagnostics.log("LIVE_HLS_SEGMENT_URL_RENEWAL_REQUIRED phase=" + phase
                    + " failure=" + describeHttpFailure(error));
            if (modeStarted) {
                HlsDiagnostics.log("LIVE_HLS_TOKEN_REFRESH_MODE_STARTED intervalMs=2000"
                        + " portalRequest=original");
                startBackgroundPlaylistRefresh();
            }
        }

        void recordLiveHlsTransportFailure(Uri playlistUri, Uri segmentUri,
                                          Uri responseUri, IOException error, String phase) {
            if (!enableLiveBackgroundPlaylistRefresh || !liveHlsManifestConfirmed
                    || !isLiveSegmentTransportFailure(error)) {
                return;
            }

            final long now = android.os.SystemClock.elapsedRealtime();
            Uri hostFallbackUri = responseUri != null ? responseUri
                    : (latestLiveSegmentResponseUri != null
                        ? latestLiveSegmentResponseUri : segmentUri);
            final String serverHost = connectionTimeoutHost(error, hostFallbackUri);
            final boolean shouldNotify;
            final boolean tokenRefreshModeStarted;
            final int failureCount;
            final long mediaSequence;
            final boolean playlistFresh;
            final boolean playlistAdvanced;
            synchronized (this) {
                tokenRefreshModeStarted = !liveTokenRefreshMode;
                liveTokenRefreshMode = true;
                PlaylistSnapshot snapshot = latestSnapshotFor(playlistUri);
                if (snapshot == null) return;
                mediaSequence = snapshot.mediaSequence;
                boolean newFailureWindow = liveSegmentTimeoutWindowStartedMs == C.TIME_UNSET
                        || now - liveSegmentTimeoutWindowStartedMs > LIVE_HLS_FAILURE_WINDOW_MS
                        || (liveSegmentTimeoutHost != null
                            && !liveSegmentTimeoutHost.equalsIgnoreCase(serverHost));
                if (newFailureWindow) {
                    liveSegmentTimeoutWindowStartedMs = now;
                    liveSegmentTimeoutCount = 0;
                    liveSegmentTimeoutBaselineSequence = mediaSequence;
                    liveSegmentTimeoutHost = serverHost;
                    liveSegmentTimeoutReported = false;
                }

                liveSegmentTimeoutLastFailureMs = now;
                failureCount = ++liveSegmentTimeoutCount;
                playlistFresh = now - snapshot.loadedAtRealtimeMs <= LIVE_HLS_PLAYLIST_FRESHNESS_MS;
                playlistAdvanced = playlistFresh
                        && liveSegmentTimeoutBaselineSequence != C.TIME_UNSET
                        && mediaSequence > liveSegmentTimeoutBaselineSequence;
                String failureTag = "READ".equals(phase)
                        ? "LIVE_HLS_SEGMENT_READ_TIMEOUT"
                        : "LIVE_HLS_SEGMENT_CONNECT_TIMEOUT";
                HlsDiagnostics.log(failureTag + " host=" + serverHost
                        + " consecutiveFailures=" + failureCount
                        + " playlistFresh=" + playlistFresh
                        + " playlistAdvanced=" + playlistAdvanced
                        + " mediaSequence=" + mediaSequence
                        + " baselineSequence=" + liveSegmentTimeoutBaselineSequence);

                // Do not require MEDIA-SEQUENCE to advance. A provider can keep
                // returning a fresh but frozen playlist while its segment host is down;
                // that is also a real live-stream outage and must not suppress recovery.
                shouldNotify = failureCount >= LIVE_HLS_UNREACHABLE_THRESHOLD
                        && playlistFresh && !liveSegmentTimeoutReported;
                if (shouldNotify) liveSegmentTimeoutReported = true;
            }

            if (tokenRefreshModeStarted) {
                HlsDiagnostics.log("LIVE_HLS_TOKEN_REFRESH_MODE_STARTED intervalMs=2000"
                        + " portalRequest=original");
                startBackgroundPlaylistRefresh();
            }

            if (shouldNotify) {
                HlsDiagnostics.log("LIVE_HLS_SEGMENT_SERVER_UNREACHABLE host=" + serverHost
                        + " consecutiveFailures=" + failureCount
                        + " triggerPhase=" + phase
                        + " playlistResponsive=true playlistAdvanced=" + playlistAdvanced
                        + " mediaSequence=" + mediaSequence);
                if (liveHlsRecoveryListener != null) {
                    liveHlsRecoveryListener.onSegmentServerUnreachable(
                            serverHost, failureCount, mediaSequence);
                }
            }
        }

        synchronized void noteLiveHlsSegmentOpened(Uri segmentUri, Uri responseUri) {
            if (enableLiveBackgroundPlaylistRefresh && responseUri != null
                    && responseUri.getHost() != null) {
                latestLiveSegmentResponseUri = responseUri;
            }
        }

        synchronized void noteLiveHlsSegmentCompleted(Uri segmentUri, Uri responseUri) {
            if (enableCatchupOutagePortalRefresh && catchupOutageRefreshActive) {
                stopCatchupOutagePortalRefresh();
                HlsDiagnostics.log("CATCHUP_PORTAL_OUTAGE_REFRESH_STOPPED reason=segment_completed");
            }
            if (!enableLiveBackgroundPlaylistRefresh) return;
            if (responseUri != null && responseUri.getHost() != null) {
                latestLiveSegmentResponseUri = responseUri;
            }
            // A complete segment proves that the current token/route can deliver
            // media again. Stop accelerated portal polling and discard the outage state.
            if (liveTokenRefreshMode) {
                liveTokenRefreshMode = false;
                HlsDiagnostics.log("LIVE_HLS_TOKEN_REFRESH_MODE_STOPPED reason=segment_completed");
            }
            // An open TCP connection is not proof that the complete media segment
            // reached the player. Clear failures only after a complete segment read.
            if (liveSegmentTimeoutCount == 0) return;
            if (liveSegmentTimeoutReported) {
                HlsDiagnostics.log("LIVE_HLS_SEGMENT_SERVER_RECOVERED host="
                        + (liveSegmentTimeoutHost == null ? "unknown" : liveSegmentTimeoutHost));
            }
            liveSegmentTimeoutWindowStartedMs = C.TIME_UNSET;
            liveSegmentTimeoutLastFailureMs = C.TIME_UNSET;
            liveSegmentTimeoutBaselineSequence = C.TIME_UNSET;
            liveSegmentTimeoutCount = 0;
            liveSegmentTimeoutHost = null;
            liveSegmentTimeoutReported = false;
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
                                                              boolean allowNextSequence)
                throws IOException {
            long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
            long nextRefreshMs = 0L;
            String key = playlistSnapshotKey(playlistUri);
            while (true) {
                if (seekState != null && requestSeekGeneration != seekState.getSeekGeneration()) {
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

                    // Ordinary segment recovery may skip an unavailable segment. A
                    // growing-tail Range request must never skip: it can only resume the
                    // same HLS sequence after its URL/token has been renewed.
                    if (allowNextSequence) {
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
                    if (updatedUri == null) {
                        Log.w(TAG, "Growing catch-up sequence " + sequence
                                + " is no longer present in the refreshed playlist");
                        return null;
                    }
                    HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_URL_STILL_UNCHANGED sequence="
                            + sequence + " playlistVersion=" + snapshot.version);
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
        private final boolean analyzeLivePlaylist;
        private Uri playlistUri;
        private byte[] playlistBytes;
        private int playlistPosition;

        PlaylistTrackingDataSource(DataSource upstream, RecoveryController controller,
                                   boolean normalizeTargetDuration, boolean analyzeLivePlaylist) {
            this.upstream = upstream;
            this.controller = controller;
            this.normalizeTargetDuration = normalizeTargetDuration;
            this.analyzeLivePlaylist = analyzeLivePlaylist;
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

                    // Read-only analysis of the validated catch-up/live manifest.
                    // Only catch-up manifests are normalized before Media3 receives them.
                    if (normalizeTargetDuration || analyzeLivePlaylist) {
                        // Read-only segment-duration analysis for catch-up and recognized
                        // live HLS. Only catch-up manifests are ever normalized below.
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
        // Media3 already chooses the HLS chunk containing the seek target. Keep its
        // request on a shorter recovery path instead of starting a duplicate download.
        private static final long[] SEEK_TARGET_RETRY_DELAYS_MS = {100, 200, 350};

        private final DataSource upstream;
        private final RecoveryController controller;
        private final int dataType;
        private final SeekAwareLoadControl seekState;
        private long requestSeekGeneration;
        private long requestStartedAtRealtimeMs;
        private long targetPositionMs = C.TIME_UNSET;
        private boolean completionLogged;
        private DataSpec segmentBaseSpec;
        private long bytesRead;
        private long expectedLength = C.LENGTH_UNSET;
        private int transientRetryIndex;
        private Long requestedSegmentSequence;
        private boolean catchupGrowingTailActive;
        private boolean catchupGrowingTailFinalProbeDone;
        private byte[] cachedReadBytes;
        private int cachedReadPosition;
        private int cachedReadLimit;
        private boolean servingCachedSegment;
        private ByteArrayOutputStream catchupSegmentCapture;
        private Long catchupSegmentCaptureSequence;

        SegmentRetryDataSource(DataSource upstream, RecoveryController controller, int dataType,
                                SeekAwareLoadControl seekState) {
            this.upstream = upstream;
            this.controller = controller;
            this.dataType = dataType;
            this.seekState = seekState;
        }

        private boolean isCurrentSeekTargetRequest() {
            if (seekState == null || dataType != C.DATA_TYPE_MEDIA
                    || targetPositionMs == C.TIME_UNSET || requestSeekGeneration != seekState.getSeekGeneration()) {
                return false;
            }
            long elapsedMs = seekState.getSeekElapsedRealtimeMs();
            return elapsedMs != C.TIME_UNSET && elapsedMs <= 10_000L;
        }

        private long[] retryDelaysForCurrentRequest() {
            return isCurrentSeekTargetRequest()
                    ? SEEK_TARGET_RETRY_DELAYS_MS : TRANSIENT_RETRY_DELAYS_MS;
        }

        private boolean wasSupersededBySeek() {
            return seekState != null && requestSeekGeneration != seekState.getSeekGeneration();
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
            segmentBaseSpec = dataSpec;
            requestSeekGeneration = seekState == null ? 0L : seekState.getSeekGeneration();
            requestStartedAtRealtimeMs = android.os.SystemClock.elapsedRealtime();
            targetPositionMs = seekState == null ? C.TIME_UNSET : seekState.getSeekTargetPositionMs();
            completionLogged = false;
            bytesRead = 0L;
            expectedLength = C.LENGTH_UNSET;
            transientRetryIndex = 0;
            requestedSegmentSequence = controller.findSequenceForSegment(dataSpec.uri);
            catchupGrowingTailActive = false;
            catchupGrowingTailFinalProbeDone = false;
            cachedReadBytes = null;
            cachedReadPosition = 0;
            cachedReadLimit = 0;
            servingCachedSegment = false;
            catchupSegmentCapture = null;
            catchupSegmentCaptureSequence = null;
            Long requestedSequence = requestedSegmentSequence;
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

            // Reuse a fully downloaded catch-up segment when Media3 later seeks back
            // into that same HLS sequence. Only one segment is retained in RAM.
            if (dataType == C.DATA_TYPE_MEDIA && requestedSegmentSequence != null
                    && controller.isCatchupHlsPlayback()) {
                byte[] cached = controller.getCachedCatchupSegment(requestedSegmentSequence);
                if (cached != null && dataSpec.position >= 0L
                        && dataSpec.position < cached.length) {
                    long requestedEnd = dataSpec.length == C.LENGTH_UNSET
                            ? cached.length
                            : Math.min((long) cached.length, dataSpec.position + dataSpec.length);
                    cachedReadBytes = cached;
                    cachedReadPosition = (int) dataSpec.position;
                    cachedReadLimit = (int) requestedEnd;
                    servingCachedSegment = cachedReadLimit > cachedReadPosition;
                    if (servingCachedSegment) {
                        expectedLength = cachedReadLimit - cachedReadPosition;
                        HlsDiagnostics.log("CATCHUP_SEGMENT_CACHE_HIT sequence="
                                + requestedSegmentSequence + " position=" + dataSpec.position
                                + " bytes=" + expectedLength);
                        return expectedLength;
                    }
                }
            }
            return openWithRecovery(dataSpec);
        }

        private long openWithRecovery(DataSpec firstSpec) throws IOException {
            DataSpec currentSpec = firstSpec;
            int expiredRetryIndex = 0;
            int timeoutPlaylistRefreshAttempts = 0;
            Uri playlistUri = controller.activePlaylistUri;
            Long segmentSequence = requestedSegmentSequence != null
                    ? requestedSegmentSequence : controller.findSequenceForSegment(currentSpec.uri);
            if (requestedSegmentSequence == null && segmentSequence != null) {
                requestedSegmentSequence = segmentSequence;
            }

            while (true) {
                throwIfSuperseded();
                try {
                    long length = upstream.open(currentSpec);
                    throwIfSuperseded();
                    expectedLength = length == C.LENGTH_UNSET ? C.LENGTH_UNSET : bytesRead + length;
                    prepareCatchupSegmentCapture(currentSpec, length, segmentSequence);
                    if (dataType == C.DATA_TYPE_MEDIA) {
                        controller.noteLiveHlsSegmentOpened(currentSpec.uri, upstream.getUri());
                    }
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
                    if (dataType == C.DATA_TYPE_MEDIA) {
                        controller.recordLiveHlsTransportFailure(
                                playlistUri, currentSpec.uri, upstream.getUri(), error, "OPEN");
                        controller.noteLiveHlsSegmentUrlFailure(error, "OPEN");
                    }
                    if (isExpiredSegment(error) && expiredRetryIndex < RETRY_DELAYS_MS.length) {
                        // Replacing a segment after bytes have already been passed to the
                        // extractor would splice two different segments together.
                        if (bytesRead > 0L) {
                            // Live HLS may rotate a segment URL while a large TS response
                            // is being read. Resume the exact same media sequence at the
                            // delivered byte offset; never splice in the next live segment.
                            if (dataType == C.DATA_TYPE_MEDIA && controller.isLiveHlsPlayback()
                                    && segmentSequence != null && playlistUri != null) {
                                DataSpec renewedSpec = refreshLiveSegmentForRetry(
                                        currentSpec, playlistUri, segmentSequence, error, "OPEN_PARTIAL");
                                if (renewedSpec != null) {
                                    currentSpec = renewedSpec;
                                    continue;
                                }
                            }
                            // Catch-up growing-tail recovery remains isolated from Live TV.
                            if (dataType == C.DATA_TYPE_MEDIA && catchupGrowingTailActive
                                    && segmentSequence != null && playlistUri != null) {
                                Uri failedUri = currentSpec.uri;
                                long previousVersion = controller.getPlaylistVersion(playlistUri);
                                long waitMs = RETRY_DELAYS_MS[expiredRetryIndex++];
                                closeQuietly(upstream);
                                RecoveryController.SegmentReplacement replacement =
                                        controller.awaitUpdatedSegment(playlistUri, segmentSequence,
                                                failedUri, previousVersion, Math.max(2500L, waitMs),
                                                seekState, requestSeekGeneration, false);
                                if (replacement != null && replacement.sequence == segmentSequence) {
                                    currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                                    segmentBaseSpec = segmentBaseSpec.buildUpon()
                                            .setUri(replacement.uri).build();
                                    HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_404_RETRY sequence="
                                            + segmentSequence + " bytesRead=" + bytesRead
                                            + " refreshedUri=" + safeUri(replacement.uri));
                                    continue;
                                }
                            }
                            controller.recordCatchupTransportFailure(error, "OPEN_PARTIAL");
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
                                    Math.max(2500L, waitMs), seekState, requestSeekGeneration, true);
                            if (replacement != null) {                                currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                                segmentBaseSpec = segmentBaseSpec.buildUpon()
                                        .setUri(replacement.uri)
                                        .build();
                                segmentSequence = replacement.sequence;
                                requestedSegmentSequence = segmentSequence;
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

                    long[] retryDelays = retryDelaysForCurrentRequest();
                    if (isTransient(error) && transientRetryIndex < retryDelays.length) {
                        long waitMs = retryDelays[transientRetryIndex++];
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
                                        seekState, requestSeekGeneration, true);
                        if (replacement != null) {
                            currentSpec = currentSpec.buildUpon().setUri(replacement.uri).build();
                            segmentBaseSpec = segmentBaseSpec.buildUpon()
                                    .setUri(replacement.uri)
                                    .build();
                            segmentSequence = replacement.sequence;
                            requestedSegmentSequence = segmentSequence;
                            transientRetryIndex = 0;
                            HlsDiagnostics.log("SEGMENT_TIMEOUT_REFRESH_RETRY sequence="
                                    + segmentSequence + " uri=" + safeUri(replacement.uri));
                            continue;
                        }
                        HlsDiagnostics.log("SEGMENT_TIMEOUT_REFRESH_NO_REPLACEMENT sequence="
                                + segmentSequence);
                    }
                    controller.recordCatchupTransportFailure(error, "OPEN");
                    throw error;
                }
            }
        }

        /**
         * Re-resolves a failed Live HLS segment through the original portal and,
         * when its URL has rotated, retries the same media sequence at the exact
         * byte offset. A different sequence is never substituted for a partial read.
         */
        private DataSpec refreshLiveSegmentForRetry(DataSpec failedSpec, Uri playlistUri,
                                                    long sequence, IOException error,
                                                    String phase) throws IOException {
            if (failedSpec == null || playlistUri == null || sequence < 0L) return null;
            controller.noteLiveHlsSegmentUrlFailure(error, phase);

            Uri refreshedUri = controller.getCurrentSegmentUri(sequence);
            if (refreshedUri == null || refreshedUri.equals(failedSpec.uri)) {
                long previousVersion = controller.getPlaylistVersion(playlistUri);
                closeQuietly(upstream);
                RecoveryController.SegmentReplacement replacement =
                        controller.awaitUpdatedSegment(playlistUri, sequence, failedSpec.uri,
                                previousVersion, 3_500L, seekState, requestSeekGeneration, false);
                if (replacement == null || replacement.sequence != sequence) {
                    HlsDiagnostics.log("LIVE_HLS_SEGMENT_RENEWAL_NO_SAME_SEQUENCE"
                            + " phase=" + phase + " sequence=" + sequence
                            + " bytesRead=" + bytesRead);
                    return null;
                }
                refreshedUri = replacement.uri;
            }

            if (refreshedUri.equals(failedSpec.uri)) return null;
            closeQuietly(upstream);
            segmentBaseSpec = segmentBaseSpec.buildUpon().setUri(refreshedUri).build();
            requestedSegmentSequence = sequence;
            HlsDiagnostics.log("LIVE_HLS_SEGMENT_URL_REPLACED phase=" + phase
                    + " sequence=" + sequence + " bytesRead=" + bytesRead
                    + " urlChanged=true");
            return failedSpec.buildUpon().setUri(refreshedUri).build();
        }

        private void prepareCatchupSegmentCapture(DataSpec currentSpec, long openedLength,
                                                  Long sequence) {
            if (!controller.isCatchupHlsPlayback() || dataType != C.DATA_TYPE_MEDIA
                    || sequence == null || currentSpec == null) {
                return;
            }
            if (catchupSegmentCapture != null) {
                if (catchupSegmentCaptureSequence != null
                        && catchupSegmentCaptureSequence.equals(sequence)
                        && currentSpec.position == bytesRead) {
                    return;
                }
                catchupSegmentCapture = null;
                catchupSegmentCaptureSequence = null;
            }
            if (bytesRead != 0L || currentSpec.position != 0L) return;
            int initialCapacity = openedLength > 0L
                    ? (int) Math.min(openedLength, 64L * 1024L) : 8192;
            catchupSegmentCapture = new ByteArrayOutputStream(initialCapacity);
            catchupSegmentCaptureSequence = sequence;
        }

        private void finishCatchupSegmentCapture() {
            if (catchupSegmentCapture == null || catchupSegmentCaptureSequence == null) return;
            byte[] completeSegment = catchupSegmentCapture.toByteArray();
            if (completeSegment.length == bytesRead
                    && completeSegment.length <= 12 * 1024 * 1024) {
                controller.cacheCatchupSegment(catchupSegmentCaptureSequence, completeSegment);
            }
            catchupSegmentCapture = null;
            catchupSegmentCaptureSequence = null;
        }

        private void retryRead(IOException error) throws IOException {
            throwIfSuperseded();
            HlsDiagnostics.log("SEGMENT_READ_ERROR uri="
                    + safeUri(segmentBaseSpec == null ? null : segmentBaseSpec.uri)
                    + " bytesRead=" + bytesRead + " " + describeHttpFailure(error));
            if (dataType == C.DATA_TYPE_MEDIA) {
                controller.recordLiveHlsTransportFailure(
                        controller.activePlaylistUri,
                        segmentBaseSpec == null ? null : segmentBaseSpec.uri,
                        upstream.getUri(), error, "READ");
            }
            if (dataType == C.DATA_TYPE_MEDIA && controller.isLiveHlsPlayback()
                    && (isExpiredSegment(error) || isIncompleteStreamRead(error))
                    && segmentBaseSpec != null) {
                Long sequence = requestedSegmentSequence != null
                        ? requestedSegmentSequence
                        : controller.findSequenceForSegment(segmentBaseSpec.uri);
                if (sequence != null) {
                    DataSpec resumeSpec = resumeAt(segmentBaseSpec, bytesRead);
                    DataSpec renewedSpec = refreshLiveSegmentForRetry(
                            resumeSpec, controller.activePlaylistUri, sequence, error, "READ");
                    if (renewedSpec != null) {
                        HlsDiagnostics.log("LIVE_HLS_SEGMENT_RANGE_RENEWED sequence=" + sequence
                                + " resumePosition=" + renewedSpec.position
                                + " bytesRead=" + bytesRead
                                + " renewedUri=" + safeUri(renewedSpec.uri));
                        openWithRecovery(renewedSpec);
                        return;
                    }
                }
            }
            long[] retryDelays = retryDelaysForCurrentRequest();
            if (!isTransient(error) || transientRetryIndex >= retryDelays.length) {
                controller.recordCatchupTransportFailure(error, "READ");
                throw error;
            }
            long waitMs = retryDelays[transientRetryIndex++];
            DataSpec resumeSpec = resumeAt(segmentBaseSpec, bytesRead);
            Log.w(TAG, "HLS segment read interrupted at byte " + bytesRead
                    + "; retry " + transientRetryIndex + "/" + TRANSIENT_RETRY_DELAYS_MS.length
                    + " after " + waitMs + " ms: " + safeUri(segmentBaseSpec.uri), error);
            closeQuietly(upstream);
            sleepForRetryIfCurrent(waitMs, "HLS segment read");
            openWithRecovery(resumeSpec);
        }

        /**
         * If this is the current last segment of a non-final catch-up playlist,
         * probe the same URL with HTTP Range after EOF. The probe is repeated while
         * that segment remains the playlist tail. When the next segment appears,
         * make one final range request and then let Media3 finish this chunk.
         */
        private void refreshGrowingCatchupSegmentUri(long sequence) {
            Uri refreshedUri = controller.getCurrentSegmentUri(sequence);
            if (refreshedUri != null && !refreshedUri.equals(segmentBaseSpec.uri)) {
                HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_URL_REFRESHED sequence="
                        + sequence + " bytesRead=" + bytesRead
                        + " playlistVersion=" + controller.getPlaylistVersion(controller.activePlaylistUri));
                // Keep the byte offset while using the latest portal-issued URL/token
                // for this exact HLS sequence on the next Range request.
                segmentBaseSpec = segmentBaseSpec.buildUpon().setUri(refreshedUri).build();
            }
        }

        private boolean continueGrowingCatchupTail() throws IOException {
            if (dataType != C.DATA_TYPE_MEDIA || segmentBaseSpec == null) return false;
            Long sequence = requestedSegmentSequence != null
                    ? requestedSegmentSequence
                    : controller.findSequenceForSegment(segmentBaseSpec.uri);
            if (sequence == null) return false;

            while (true) {
                refreshGrowingCatchupSegmentUri(sequence);
                boolean isLastSegment = controller.isGrowingCatchupLastSegment(
                        segmentBaseSpec.uri, sequence);
                if (isLastSegment) {
                    if (!catchupGrowingTailActive) {
                        catchupGrowingTailActive = true;
                        HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_WAIT_START sequence="
                                + sequence + " bytesRead=" + bytesRead
                                + " intervalMs=2000");
                    }
                } else if (!catchupGrowingTailActive || catchupGrowingTailFinalProbeDone) {
                    return false;
                } else {
                    catchupGrowingTailFinalProbeDone = true;
                    HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_FINAL_RANGE_PROBE sequence="
                            + sequence + " bytesRead=" + bytesRead);
                }

                sleepForRetryIfCurrent(isLastSegment ? 2_000L : 250L,
                        "growing catch-up HLS segment");
                throwIfSuperseded();
                // The portal may rotate the token while we are waiting. Resolve the
                // same media sequence again immediately before opening the byte range.
                refreshGrowingCatchupSegmentUri(sequence);
                boolean stillLastSegment = controller.isGrowingCatchupLastSegment(
                        segmentBaseSpec.uri, sequence);
                if (!stillLastSegment) catchupGrowingTailFinalProbeDone = true;

                closeQuietly(upstream);
                DataSpec resumeSpec = resumeAt(segmentBaseSpec, bytesRead);
                try {
                    long resumedLength = openWithRecovery(resumeSpec);
                    HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_RANGE_RESULT sequence="
                            + sequence + " bytesRead=" + bytesRead
                            + " responseLength=" + resumedLength
                            + " stillLastSegment=" + stillLastSegment);
                    if (resumedLength != 0L) return true;
                    if (!stillLastSegment) {
                        HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_FINALIZED sequence="
                                + sequence + " totalBytes=" + bytesRead);
                        return false;
                    }
                } catch (HttpDataSource.InvalidResponseCodeException error) {
                    if (error.responseCode == 416) {
                        HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_RANGE_NOT_READY sequence="
                                + sequence + " bytesRead=" + bytesRead
                                + " stillLastSegment=" + stillLastSegment);
                        if (!stillLastSegment) {
                            HlsDiagnostics.log("CATCHUP_GROWING_SEGMENT_FINALIZED sequence="
                                    + sequence + " totalBytes=" + bytesRead);
                            return false;
                        }
                        // A growing resource may not have appended new bytes yet.
                        // Retry after the next bounded wait without treating 416 as
                        // a transport failure or restarting playback.
                        continue;
                    }
                    throw error;
                }
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (servingCachedSegment) {
                throwIfSuperseded();
                if (cachedReadPosition >= cachedReadLimit) return C.RESULT_END_OF_INPUT;
                int count = Math.min(length, cachedReadLimit - cachedReadPosition);
                System.arraycopy(cachedReadBytes, cachedReadPosition, buffer, offset, count);
                cachedReadPosition += count;
                bytesRead += count;
                if (cachedReadPosition >= cachedReadLimit && !completionLogged) {
                    completionLogged = true;
                    HlsDiagnostics.log("CATCHUP_SEGMENT_CACHE_READ_COMPLETE sequence="
                            + requestedSegmentSequence + " bytesRead=" + bytesRead);
                }
                return count;
            }
            while (true) {
                throwIfSuperseded();
                try {
                    int count = upstream.read(buffer, offset, length);
                    throwIfSuperseded();
                    if (count > 0) {
                        if (catchupSegmentCapture != null) {
                            if (catchupSegmentCapture.size() == bytesRead
                                    && catchupSegmentCapture.size() + count
                                            <= 12 * 1024 * 1024) {
                                catchupSegmentCapture.write(buffer, offset, count);
                            } else {
                                catchupSegmentCapture = null;
                                catchupSegmentCaptureSequence = null;
                            }
                        }
                        bytesRead += count;
                    } else if (count == C.RESULT_END_OF_INPUT) {
                        if (expectedLength != C.LENGTH_UNSET && bytesRead < expectedLength) {
                            retryRead(new EOFException("HLS segment ended at " + bytesRead
                                    + " bytes; expected " + expectedLength));
                            continue;
                        }
                        if (continueGrowingCatchupTail()) {
                            continue;
                        }
                        finishCatchupSegmentCapture();
                        if (!completionLogged) {
                            completionLogged = true;
                            if (dataType == C.DATA_TYPE_MEDIA) {
                                controller.noteLiveHlsSegmentCompleted(
                                        segmentBaseSpec == null ? null : segmentBaseSpec.uri,
                                        upstream.getUri());
                            }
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
            return servingCachedSegment ? segmentBaseSpec.uri : upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return servingCachedSegment ? java.util.Collections.emptyMap()
                    : upstream.getResponseHeaders();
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
            requestedSegmentSequence = null;
            catchupGrowingTailActive = false;
            catchupGrowingTailFinalProbeDone = false;
            cachedReadBytes = null;
            cachedReadPosition = 0;
            cachedReadLimit = 0;
            servingCachedSegment = false;
            catchupSegmentCapture = null;
            catchupSegmentCaptureSequence = null;
            upstream.close();
        }
    }

}