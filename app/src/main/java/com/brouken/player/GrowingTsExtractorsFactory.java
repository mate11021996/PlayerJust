package com.brouken.player;

import android.net.Uri;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.datasource.DataSource;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Wraps the normal TS-capable extractors and republishes an estimated,
 * timestamp-driven seek map as an active recording grows.
 *
 * The original extractor still parses every TS packet and outputs all tracks.
 * This wrapper only observes sample timestamps and byte positions; it does not
 * alter audio/video samples or decoder selection.
 */
final class GrowingTsExtractorsFactory implements ExtractorsFactory {
    private static final String TAG = "GrowingTsExtractor";
    private static final long SEEK_MAP_PUBLISH_INTERVAL_US = 500_000L;
    private static final long FALLBACK_SEEK_POINT_INTERVAL_US = 2_000_000L;
    private static final int MAX_SEEK_POINTS = 4096;

    private final ExtractorsFactory upstreamFactory;
    private final GrowingTsDataSource.FileState fileState;

    GrowingTsExtractorsFactory(ExtractorsFactory upstreamFactory,
            GrowingTsDataSource.FileState fileState) {
        this.upstreamFactory = upstreamFactory;
        this.fileState = fileState;
    }

    @Override
    public Extractor[] createExtractors() {
        return wrap(upstreamFactory.createExtractors());
    }

    @Override
    public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return wrap(upstreamFactory.createExtractors(uri, responseHeaders));
    }

    private Extractor[] wrap(Extractor[] extractors) {
        Extractor[] wrapped = new Extractor[extractors.length];
        for (int i = 0; i < extractors.length; i++) {
            wrapped[i] = new GrowingExtractor(extractors[i], fileState);
        }
        return wrapped;
    }

    private static final class GrowingExtractor implements Extractor {
        private final Extractor delegate;
        private final GrowingTsDataSource.FileState fileState;
        private final GrowingTimeline timeline = new GrowingTimeline();
        private ExtractorOutput output;
        private SeekMap originalSeekMap;
        private DynamicSeekMap dynamicSeekMap;
        private ExtractorInput currentInput;
        private volatile boolean receivedSeekMap;

        GrowingExtractor(Extractor delegate, GrowingTsDataSource.FileState fileState) {
            this.delegate = delegate;
            this.fileState = fileState;
        }

        @Override
        public boolean sniff(ExtractorInput input) throws IOException {
            return delegate.sniff(input);
        }

        @Override
        public void init(ExtractorOutput extractorOutput) {
            output = extractorOutput;
            dynamicSeekMap = new DynamicSeekMap(timeline, this, fileState);
            fileState.setOnChangedListener(() -> {
                if (receivedSeekMap && output != null) {
                    output.seekMap(dynamicSeekMap);
                }
            });
            delegate.init(new ExtractorOutput() {
                @Override
                public TrackOutput track(int id, int type) {
                    return new TrackingTrackOutput(output.track(id, type), type, GrowingExtractor.this);
                }

                @Override
                public void endTracks() {
                    output.endTracks();
                }

                @Override
                public void seekMap(SeekMap sourceSeekMap) {
                    // Keep the native TS/PCR seek map. With the initial file
                    // length available, TsExtractor scans near the end of the
                    // recording and can estimate duration for the whole file,
                    // not merely the samples decoded so far.
                    originalSeekMap = sourceSeekMap;
                    timeline.setInitialDuration(sourceSeekMap.getDurationUs());
                    fileState.setBaseDurationUs(sourceSeekMap.getDurationUs());
                    receivedSeekMap = true;
                    output.seekMap(dynamicSeekMap);
                }
            });
        }

        @Override
        public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
            currentInput = input;
            int result;
            try {
                result = delegate.read(input, seekPosition);
            } finally {
                currentInput = null;
            }

            if (receivedSeekMap && timeline.shouldPublish()) {
                output.seekMap(dynamicSeekMap);
            }
            return result;
        }

        @Override
        public void seek(long position, long timeUs) {
            currentInput = null;
            if (fileState.isBeyondInitialDuration(timeUs)
                    && fileState.getEstimatedSeekPoint(timeUs) != null) {
                // ProgressiveMediaPeriod has already positioned the data
                // source using our estimated byte offset. Do not start
                // TsExtractor's PCR binary search: its seeker was initialized
                // with the shorter file size from the recording's open time.
                // Keep the existing timestamp-adjuster offset and parse from
                // the estimated point with a short keyframe pre-roll.
                Log.d(TAG, "Direct seek into appended TS data: timeUs=" + timeUs
                        + ", bytePosition=" + position);
                delegate.seek(position, /* timeUs= */ 0L);
            } else {
                delegate.seek(position, timeUs);
            }
        }

        @Override
        public void release() {
            fileState.setOnChangedListener(null);
            delegate.release();
        }

        @Override
        public Extractor getUnderlyingImplementation() {
            return delegate.getUnderlyingImplementation();
        }

        private long currentInputPosition() {
            ExtractorInput input = currentInput;
            return input == null ? C.INDEX_UNSET : input.getPosition();
        }

        private void onSampleMetadata(long timeUs, int flags, int size, int offset, int trackType) {
            long position = currentInputPosition();
            if (position == C.INDEX_UNSET || position <= 0) return;

            // sampleMetadata is called after the sample bytes have been
            // supplied. Step back over the sample payload and a small number
            // of TS headers so seek points begin before the referenced sample.
            long packetOverhead = ((long) Math.max(0, size) / 184L) * 4L;
            long bytesToStepBack = Math.max(188L,
                    (long) Math.max(0, size) + Math.max(0, offset) + packetOverhead + 188L);
            long sampleStartPosition = Math.max(0L, position - bytesToStepBack);
            timeline.onSample(timeUs, sampleStartPosition, flags, trackType);
        }
    }

    private static final class TrackingTrackOutput implements TrackOutput {
        private final TrackOutput delegate;
        private final int trackType;
        private final GrowingExtractor owner;

        TrackingTrackOutput(TrackOutput delegate, int trackType, GrowingExtractor owner) {
            this.delegate = delegate;
            this.trackType = trackType;
            this.owner = owner;
        }

        @Override
        public void durationUs(long durationUs) {
            delegate.durationUs(durationUs);
        }

        @Override
        public void format(Format format) {
            delegate.format(format);
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput,
                int sampleDataPart) throws IOException {
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart);
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            delegate.sampleData(data, length, sampleDataPart);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                CryptoData cryptoData) {
            owner.onSampleMetadata(timeUs, flags, size, offset, trackType);
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData);
        }
    }

    private static final class DynamicSeekMap implements SeekMap {
        private final GrowingTimeline timeline;
        private final GrowingExtractor owner;
        private final GrowingTsDataSource.FileState fileState;

        DynamicSeekMap(GrowingTimeline timeline, GrowingExtractor owner,
                GrowingTsDataSource.FileState fileState) {
            this.timeline = timeline;
            this.owner = owner;
            this.fileState = fileState;
        }

        @Override
        public boolean isSeekable() {
            SeekMap source = owner.originalSeekMap;
            return (source != null && source.isSeekable()) || timeline.isSeekable();
        }

        @Override
        public long getDurationUs() {
            SeekMap source = owner.originalSeekMap;
            long sourceDurationUs = source == null ? C.TIME_UNSET : source.getDurationUs();
            long durationUs = maxKnownDuration(sourceDurationUs, timeline.getDurationUs());
            return maxKnownDuration(durationUs, fileState.getEstimatedDurationUs());
        }

        @Override
        public SeekPoints getSeekPoints(long timeUs) {
            SeekMap source = owner.originalSeekMap;
            if (source != null && source.isSeekable()
                    && (source.getDurationUs() == C.TIME_UNSET
                    || timeUs <= source.getDurationUs())) {
                return source.getSeekPoints(timeUs);
            }
            SeekPoint estimatedPoint = fileState.getEstimatedSeekPoint(timeUs);
            if (estimatedPoint != null) {
                return new SeekPoints(estimatedPoint);
            }
            return timeline.getSeekPoints(timeUs);
        }

        private static long maxKnownDuration(long firstUs, long secondUs) {
            if (firstUs == C.TIME_UNSET) return secondUs;
            if (secondUs == C.TIME_UNSET) return firstUs;
            return Math.max(firstUs, secondUs);
        }
    }

    /**
     * Stores a bounded set of timestamp-to-byte anchors. Video keyframes are
     * preferred for accurate scrubbing; audio timestamps provide a fallback
     * for audio-only TS recordings.
     */
    private static final class GrowingTimeline {
        private final List<SeekPoint> videoPoints = new ArrayList<>();
        private final List<SeekPoint> fallbackPoints = new ArrayList<>();
        private long durationUs = C.TIME_UNSET;
        private long lastFallbackTimeUs = C.TIME_UNSET;
        private long lastPublishedDurationUs = C.TIME_UNSET;
        private boolean hasVideoTrack;

        synchronized void setInitialDuration(long initialDurationUs) {
            if (initialDurationUs != C.TIME_UNSET && initialDurationUs > durationUs) {
                durationUs = initialDurationUs;
            }
        }

        synchronized void onSample(long timeUs, long position, int flags, int trackType) {
            if (timeUs == C.TIME_UNSET || timeUs < 0 || position < 0) return;

            if (durationUs == C.TIME_UNSET || timeUs > durationUs) {
                durationUs = timeUs;
            }

            if (trackType == C.TRACK_TYPE_VIDEO) {
                hasVideoTrack = true;
                boolean keyFrame = (flags & C.BUFFER_FLAG_KEY_FRAME) != 0;
                if (keyFrame) {
                    addPoint(videoPoints, timeUs, position);
                }
            } else if (trackType == C.TRACK_TYPE_AUDIO) {
                if (lastFallbackTimeUs == C.TIME_UNSET
                        || timeUs - lastFallbackTimeUs >= FALLBACK_SEEK_POINT_INTERVAL_US) {
                    addPoint(fallbackPoints, timeUs, position);
                    lastFallbackTimeUs = timeUs;
                }
            }
        }

        private static void addPoint(List<SeekPoint> points, long timeUs, long position) {
            if (!points.isEmpty()) {
                SeekPoint last = points.get(points.size() - 1);
                if (timeUs <= last.timeUs || position <= last.position) return;
            } else if (timeUs > 0 || position > 0) {
                points.add(SeekPoint.START);
            }

            points.add(new SeekPoint(timeUs, position));
            if (points.size() > MAX_SEEK_POINTS) {
                // Keep the first point and down-sample old anchors to bound
                // memory for long-running recordings.
                for (int i = points.size() - 2; i > 1; i -= 2) {
                    points.remove(i);
                }
            }
        }

        synchronized boolean shouldPublish() {
            if (durationUs == C.TIME_UNSET) return false;
            if (lastPublishedDurationUs == C.TIME_UNSET
                    || durationUs - lastPublishedDurationUs >= SEEK_MAP_PUBLISH_INTERVAL_US) {
                lastPublishedDurationUs = durationUs;
                return true;
            }
            return false;
        }

        synchronized long getDurationUs() {
            return durationUs == C.TIME_UNSET ? C.TIME_UNSET : durationUs + 10_000L;
        }

        synchronized boolean isSeekable() {
            List<SeekPoint> points = preferredPoints();
            return durationUs > 0 && points.size() >= 2;
        }

        synchronized SeekMap.SeekPoints getSeekPoints(long requestedTimeUs) {
            List<SeekPoint> points = preferredPoints();
            if (points.isEmpty()) {
                return new SeekMap.SeekPoints(SeekPoint.START);
            }

            if (requestedTimeUs <= points.get(0).timeUs) {
                return new SeekMap.SeekPoints(points.get(0));
            }

            for (int i = 1; i < points.size(); i++) {
                SeekPoint point = points.get(i);
                if (point.timeUs >= requestedTimeUs) {
                    SeekPoint previous = points.get(i - 1);
                    return point.timeUs == requestedTimeUs
                            ? new SeekMap.SeekPoints(point)
                            : new SeekMap.SeekPoints(previous, point);
                }
            }

            return new SeekMap.SeekPoints(points.get(points.size() - 1));
        }

        private List<SeekPoint> preferredPoints() {
            if (hasVideoTrack && videoPoints.size() >= 2) return videoPoints;
            if (!fallbackPoints.isEmpty()) return fallbackPoints;
            return videoPoints;
        }
    }
}
