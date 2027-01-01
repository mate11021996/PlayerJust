package com.brouken.player;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
    private final boolean bufferPlaylists;
    private byte[] playlist;
    private int playlistPosition;

    GrowingHlsDataSource(DataSource upstream, boolean rewritePlaylists, boolean detectStalkerCatchupPlaylist) {
        this(upstream, rewritePlaylists, detectStalkerCatchupPlaylist, true);
    }

    private GrowingHlsDataSource(DataSource upstream, boolean rewritePlaylists,
                                 boolean detectStalkerCatchupPlaylist, boolean bufferPlaylists) {
        this.upstream = upstream;
        this.rewritePlaylists = rewritePlaylists;
        this.detectStalkerCatchupPlaylist = detectStalkerCatchupPlaylist;
        this.bufferPlaylists = bufferPlaylists;
    }

    static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;
        private final boolean rewritePlaylists;
        private final boolean detectStalkerCatchupPlaylist;

        Factory(DataSource.Factory upstreamFactory, boolean rewritePlaylists,
                boolean detectStalkerCatchupPlaylist) {
            this.upstreamFactory = upstreamFactory;
            this.rewritePlaylists = rewritePlaylists;
            this.detectStalkerCatchupPlaylist = detectStalkerCatchupPlaylist;
        }

        @Override
        public DataSource createDataSource() {
            return new GrowingHlsDataSource(
                    upstreamFactory.createDataSource(), rewritePlaylists,
                    detectStalkerCatchupPlaylist, true);
        }

        /**
         * Creates the HTTP source used inside PlaylistTrackingDataSource.
         * That outer source already buffers, validates and transforms the full manifest,
         * so buffering it here as well would create a needless second in-memory copy.
         */
        DataSource createDataSourceForPlaylistTracking() {
            return new GrowingHlsDataSource(
                    upstreamFactory.createDataSource(), rewritePlaylists,
                    detectStalkerCatchupPlaylist, false);
        }

        boolean shouldRewritePlaylists() {
            return rewritePlaylists;
        }

        boolean shouldDetectStalkerCatchupPlaylist() {
            return detectStalkerCatchupPlaylist;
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
        if (!isPlaylist || (!rewritePlaylists && !detectStalkerCatchupPlaylist)
                || !bufferPlaylists) {
            return upstreamLength;
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream(
                upstreamLength > 0 && upstreamLength < 1024 * 1024 ? (int) upstreamLength : 8192);
        byte[] buffer = new byte[8192];
        int count;
        while ((count = upstream.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            if (count > 0) output.write(buffer, 0, count);
        }

        playlist = rewritePlaylistBytes(output.toByteArray(),
                rewritePlaylists, detectStalkerCatchupPlaylist);
        return playlist.length;
    }

    /**
     * Applies the appendable catch-up playlist rewrite once the manifest has been
     * read. PlaylistTrackingDataSource calls the same helper after its single read,
     * while standalone GrowingHlsDataSource users retain the original behavior.
     */
    static byte[] rewritePlaylistBytes(byte[] bytes, boolean rewritePlaylists,
                                       boolean detectStalkerCatchupPlaylist) {
        if (bytes == null || bytes.length == 0) return bytes;
        String body = new String(bytes, StandardCharsets.UTF_8);
        if (!body.startsWith("#EXTM3U")) return bytes;

        // Some Stalker portals return catch-up HLS as a VOD playlist with
        // ENDLIST even while the selected programme is still being aired.
        // For Stalker URLs, opt in only when the playlist itself has both
        // VOD and ENDLIST markers. Ordinary live playlists are passed
        // through untouched, so their playback is not altered.
        boolean stalkerCatchupPlaylist = detectStalkerCatchupPlaylist
                && body.contains("#EXT-X-PLAYLIST-TYPE:VOD")
                && body.contains("#EXT-X-ENDLIST");
        if (!rewritePlaylists && !stalkerCatchupPlaylist) return bytes;

        String refreshed = body
                .replaceAll("(?m)^#EXT-X-PLAYLIST-TYPE:VOD[ \\t]*\\r?\\n?",
                        "#EXT-X-PLAYLIST-TYPE:EVENT\\n")
                .replaceAll("(?m)^#EXT-X-ENDLIST[ \\t]*\\r?\\n?", "");
        return refreshed.getBytes(StandardCharsets.UTF_8);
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
