package com.brouken.player;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns an appendable HLS EVENT playlist into a refreshable playlist for Media3.
 *
 * Some catch-up servers return an EVENT playlist with ENDLIST even though the
 * same URL is extended with more segments later. Media3 correctly treats
 * ENDLIST as final, so it never polls that playlist again. For catch-up
 * playback only, remove that final marker from media-playlist responses.
 * Media3's normal HLS playlist tracker then polls the URL and updates its
 * timeline as the server appends segments. Segment requests remain untouched.
 */
final class GrowingHlsDataSource implements DataSource {
    private final DataSource upstream;
    private final boolean rewritePlaylists;
    private final boolean detectStalkerCatchupPlaylist;
    private final PlaylistGrowthTracker growthTracker;
    private byte[] playlist;
    private int playlistPosition;

    GrowingHlsDataSource(DataSource upstream, boolean rewritePlaylists,
            boolean detectStalkerCatchupPlaylist, PlaylistGrowthTracker growthTracker) {
        this.upstream = upstream;
        this.rewritePlaylists = rewritePlaylists;
        this.detectStalkerCatchupPlaylist = detectStalkerCatchupPlaylist;
        this.growthTracker = growthTracker;
    }

    static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;
        private final boolean rewritePlaylists;
        private final boolean detectStalkerCatchupPlaylist;
        // Media3 creates a new DataSource for each playlist reload. Share the
        // growth state across those requests for this media source.
        private final PlaylistGrowthTracker growthTracker = new PlaylistGrowthTracker();

        Factory(DataSource.Factory upstreamFactory, boolean rewritePlaylists,
                boolean detectStalkerCatchupPlaylist) {
            this.upstreamFactory = upstreamFactory;
            this.rewritePlaylists = rewritePlaylists;
            this.detectStalkerCatchupPlaylist = detectStalkerCatchupPlaylist;
        }

        @Override
        public DataSource createDataSource() {
            return new GrowingHlsDataSource(upstreamFactory.createDataSource(), rewritePlaylists,
                    detectStalkerCatchupPlaylist, growthTracker);
        }
    }

    /**
     * Tracks actual segment-list changes between Media3 playlist reloads.
     * A single unchanged response is not enough to finish catch-up: providers
     * can temporarily pause segment publication.
     */
    private static final class PlaylistGrowthTracker {
        private static final long MIN_STABLE_PERIOD_MS = 15_000L;
        private final Map<String, PlaylistProgress> progressByPlaylist = new HashMap<>();

        synchronized boolean hasFinishedGrowing(Uri uri, String body) {
            if (uri == null) return false;
            String fingerprint = fingerprint(body);
            if (fingerprint == null) return false;

            long nowMs = android.os.SystemClock.elapsedRealtime();
            long targetDurationMs = targetDurationMs(body);
            long gracePeriodMs = Math.max(MIN_STABLE_PERIOD_MS,
                    targetDurationMs > 0 ? targetDurationMs * 2L : 0L);
            String key = uri.toString();
            PlaylistProgress progress = progressByPlaylist.get(key);
            if (progress == null || !progress.fingerprint.equals(fingerprint)) {
                progressByPlaylist.put(key, new PlaylistProgress(fingerprint, nowMs));
                if (progressByPlaylist.size() > 32) {
                    progressByPlaylist.clear();
                    progressByPlaylist.put(key, new PlaylistProgress(fingerprint, nowMs));
                }
                return false;
            }
            return nowMs - progress.unchangedSinceMs >= gracePeriodMs;
        }

        private static String fingerprint(String body) {
            long mediaSequence = 0L;
            int segmentCount = 0;
            String lastSegment = null;
            for (String rawLine : body.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    try {
                        mediaSequence = Long.parseLong(
                                line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                } else if (!line.isEmpty() && !line.startsWith("#")) {
                    segmentCount++;
                    lastSegment = line;
                }
            }
            return segmentCount == 0 ? null : mediaSequence + "|" + segmentCount + "|" + lastSegment;
        }

        private static long targetDurationMs(String body) {
            String prefix = "#EXT-X-TARGETDURATION:";
            for (String rawLine : body.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.startsWith(prefix)) {
                    try {
                        return (long) (Double.parseDouble(line.substring(prefix.length()).trim()) * 1000L);
                    } catch (NumberFormatException ignored) {
                        return 0L;
                    }
                }
            }
            return 0L;
        }

        private static final class PlaylistProgress {
            final String fingerprint;
            final long unchangedSinceMs;

            PlaylistProgress(String fingerprint, long unchangedSinceMs) {
                this.fingerprint = fingerprint;
                this.unchangedSinceMs = unchangedSinceMs;
            }
        }
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        playlist = null;
        playlistPosition = 0;
        long upstreamLength = upstream.open(dataSpec);
        Uri uri = dataSpec.uri;
        String path = uri == null ? null : uri.getPath();
        boolean isM3u8Path = path != null
                && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
        // Stalker portals and Xtream-compatible panels may expose HLS through
        // PHP endpoints (live.php/timeshift.php) instead of a .m3u8 path.
        // Detect those by MIME type, so MPEG-TS responses are never buffered.
        boolean isHlsMimeType = false;
        Map<String, List<String>> responseHeaders = upstream.getResponseHeaders();
        if (responseHeaders != null) {
            for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
                if (entry.getKey() != null && "content-type".equalsIgnoreCase(entry.getKey())
                        && entry.getValue() != null) {
                    for (String value : entry.getValue()) {
                        if (value != null) {
                            String mime = value.toLowerCase(java.util.Locale.ROOT);
                            if (mime.contains("mpegurl") || mime.contains("m3u")) {
                                isHlsMimeType = true;
                                break;
                            }
                        }
                    }
                }
            }
        }
        // The MIME check also covers PHP endpoints and unusual HLS URL shapes.
        // MPEG-TS segments and ordinary video responses do not match it.
        boolean isPlaylist = isM3u8Path || isHlsMimeType;
        if (!isPlaylist || (!rewritePlaylists && !detectStalkerCatchupPlaylist)) {
            return upstreamLength;
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream(
                upstreamLength > 0 && upstreamLength < 1024 * 1024 ? (int) upstreamLength : 8192);
        byte[] buffer = new byte[8192];
        int count;
        while ((count = upstream.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            if (count > 0) output.write(buffer, 0, count);
        }

        String body = new String(output.toByteArray(), StandardCharsets.UTF_8);
        if (!body.startsWith("#EXTM3U")) {
            playlist = output.toByteArray();
        } else {
            // Some Stalker portals return catch-up HLS as a VOD playlist with
            // ENDLIST even while the selected programme is still being aired.
            // For Stalker URLs, opt in only when the playlist itself has both
            // VOD and ENDLIST markers. Ordinary live playlists are passed
            // through untouched, so their playback is not altered.
            boolean recognizedGrowingVodPlaylist = (rewritePlaylists || detectStalkerCatchupPlaylist)
                    && body.contains("#EXT-X-PLAYLIST-TYPE:VOD")
                    && body.contains("#EXT-X-ENDLIST");
            // Once a recognized catch-up or local recording playlist has
            // stopped changing for a conservative grace period, restore its
            // original VOD/ENDLIST markers. This lets Media3 finish normally
            // instead of polling an exhausted playlist and buffering forever.
            boolean catchupFinished = recognizedGrowingVodPlaylist
                    && growthTracker.hasFinishedGrowing(uri, body);
            if (catchupFinished || (!rewritePlaylists && !recognizedGrowingVodPlaylist)) {
                playlist = output.toByteArray();
            } else {
                String refreshed = body
                        .replaceAll("(?m)^#EXT-X-PLAYLIST-TYPE:VOD[ \\t]*\\r?\\n?", "#EXT-X-PLAYLIST-TYPE:EVENT\\n")
                        .replaceAll("(?m)^#EXT-X-ENDLIST[ \\t]*\\r?\\n?", "");
                playlist = refreshed.getBytes(StandardCharsets.UTF_8);
            }
        }
        return playlist.length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (playlist == null) {
            return upstream.read(buffer, offset, length);
        }
        if (playlistPosition >= playlist.length) {
            return C.RESULT_END_OF_INPUT;
        }
        int count = Math.min(length, playlist.length - playlistPosition);
        System.arraycopy(playlist, playlistPosition, buffer, offset, count);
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
        playlist = null;
        playlistPosition = 0;
        upstream.close();
    }
}
