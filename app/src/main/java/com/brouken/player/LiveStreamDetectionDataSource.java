package com.brouken.player;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Observes non-HLS network responses so generic M3U channel URLs can be
 * recognized as live MPEG-TS even when their URL has no Xtream-style path.
 *
 * This class does not alter, buffer, retry, or consume media bytes. Playback
 * and all transport recovery remain controlled by Media3 / PlayerActivity.
 */
final class LiveStreamDetectionDataSource implements DataSource {
    static final class State {
        private volatile boolean liveMpegTs;

        boolean isLiveMpegTs() {
            return liveMpegTs;
        }

        void observe(Uri uri, Map<String, List<String>> headers, long openedLength) {
            String contentType = "";
            boolean chunked = false;
            if (headers != null) {
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    if ("content-type".equalsIgnoreCase(entry.getKey())) {
                        for (String value : entry.getValue()) {
                            if (value != null) contentType += " " + value.toLowerCase(Locale.ROOT);
                        }
                    } else if ("transfer-encoding".equalsIgnoreCase(entry.getKey())) {
                        for (String value : entry.getValue()) {
                            if (value != null && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                                chunked = true;
                            }
                        }
                    }
                }
            }

            String path = uri == null || uri.getPath() == null
                    ? "" : uri.getPath().toLowerCase(Locale.ROOT);
            boolean transportStreamMime = contentType.contains("mp2t")
                    || contentType.contains("mpeg-ts")
                    || contentType.contains("mpeg2");
            boolean unknownLength = openedLength == C.LENGTH_UNSET;
            if (!liveMpegTs && transportStreamMime && (unknownLength || chunked)) {
                liveMpegTs = true;
                HlsDiagnostics.log("LIVE_MPEGTS_DETECTED contentType=" + contentType.trim()
                        + " contentLengthUnknown=" + unknownLength
                        + " chunked=" + chunked
                        + " urlHasTsExtension=" + (path.endsWith(".ts")
                            || path.endsWith(".m2ts") || path.endsWith(".mts")));
            }
        }
    }

    private final DataSource upstream;
    private final State state;

    LiveStreamDetectionDataSource(DataSource upstream, State state) {
        this.upstream = upstream;
        this.state = state;
    }

    static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;
        private final State state;

        Factory(DataSource.Factory upstreamFactory, State state) {
            this.upstreamFactory = upstreamFactory;
            this.state = state;
        }

        @Override
        public DataSource createDataSource() {
            return new LiveStreamDetectionDataSource(upstreamFactory.createDataSource(), state);
        }
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        long length = upstream.open(dataSpec);
        state.observe(upstream.getUri() != null ? upstream.getUri() : dataSpec.uri,
                upstream.getResponseHeaders(), length);
        return length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        return upstream.read(buffer, offset, length);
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
        upstream.close();
    }
}
