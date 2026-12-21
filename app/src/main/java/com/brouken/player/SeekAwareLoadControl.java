package com.brouken.player;

import android.os.SystemClock;

import androidx.media3.common.C;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Catch-up HLS buffer policy that resumes sooner after a seek while allowing
 * Media3's normal HLS loader to refill a larger forward buffer.
 *
 * The temporary seek override does not change ordinary startup or rebuffer
 * thresholds and is never installed for VOD or non-catch-up sources.
 */
final class SeekAwareLoadControl extends DefaultLoadControl {
    interface SeekListener {
        void onSeekRequested(long generation, long targetPositionMs);
    }

    static final long SEEK_BUFFER_MS = 2_500L;
    private static final long SEEK_OVERRIDE_WINDOW_MS = 10_000L;

    private volatile long seekOverrideUntilRealtimeMs = C.TIME_UNSET;
    private final AtomicLong seekGeneration = new AtomicLong();
    private volatile long latestSeekTargetPositionMs = C.TIME_UNSET;
    private volatile long latestSeekStartedAtRealtimeMs = C.TIME_UNSET;
    private volatile long readyLoggedGeneration = -1L;
    private volatile SeekListener seekListener;

    SeekAwareLoadControl() {
        super(
                new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                75_000,
                150_000,
                4_000,
                8_000,
                C.LENGTH_UNSET,
                false,
                0,
                false);
    }

    void setSeekListener(SeekListener listener) {
        seekListener = listener;
    }

    void onSeekRequested(long targetPositionMs) {
        long generation = seekGeneration.incrementAndGet();
        latestSeekTargetPositionMs = targetPositionMs;
        latestSeekStartedAtRealtimeMs = SystemClock.elapsedRealtime();
        readyLoggedGeneration = -1L;
        seekOverrideUntilRealtimeMs = latestSeekStartedAtRealtimeMs + SEEK_OVERRIDE_WINDOW_MS;
        HlsDiagnostics.log("SEEK_WINDOW_STARTED generation=" + generation
                + " targetPositionMs=" + targetPositionMs
                + " overrideMs=" + SEEK_OVERRIDE_WINDOW_MS);
        SeekListener listener = seekListener;
        if (listener != null) {
            try {
                listener.onSeekRequested(generation, targetPositionMs);
            } catch (RuntimeException error) {
                HlsDiagnostics.log("SEEK_PLAYLIST_WARMUP_SCHEDULE_ERROR generation="
                        + generation + " type=" + error.getClass().getSimpleName());
            }
        }
    }

    void onSeekRequested() {
        onSeekRequested(C.TIME_UNSET);
    }

    long getSeekGeneration() {
        return seekGeneration.get();
    }

    long getSeekTargetPositionMs() {
        return latestSeekTargetPositionMs;
    }

    long getSeekElapsedRealtimeMs() {
        long startedAt = latestSeekStartedAtRealtimeMs;
        return startedAt == C.TIME_UNSET
                ? C.TIME_UNSET : Math.max(0L, SystemClock.elapsedRealtime() - startedAt);
    }

    boolean isSeekOverrideActive() {
        return seekOverrideUntilRealtimeMs > SystemClock.elapsedRealtime();
    }

    void onPlaybackReady(long actualPositionMs) {
        long generation = seekGeneration.get();
        long startedAt = latestSeekStartedAtRealtimeMs;
        if (startedAt == C.TIME_UNSET || readyLoggedGeneration == generation) return;
        readyLoggedGeneration = generation;
        HlsDiagnostics.log("SEEK_PLAYBACK_READY generation=" + generation
                + " targetPositionMs=" + latestSeekTargetPositionMs
                + " actualPositionMs=" + actualPositionMs
                + " elapsedMs=" + Math.max(0L, SystemClock.elapsedRealtime() - startedAt));
    }

    void onPlaybackStarted(long actualPositionMs) {
        long generation = seekGeneration.get();
        long startedAt = latestSeekStartedAtRealtimeMs;
        if (startedAt != C.TIME_UNSET) {
            HlsDiagnostics.log("SEEK_PLAYBACK_RESUMED generation=" + generation
                    + " targetPositionMs=" + latestSeekTargetPositionMs
                    + " actualPositionMs=" + actualPositionMs
                    + " elapsedMs=" + Math.max(0L, SystemClock.elapsedRealtime() - startedAt));
        }
        seekOverrideUntilRealtimeMs = C.TIME_UNSET;
        latestSeekStartedAtRealtimeMs = C.TIME_UNSET;
        latestSeekTargetPositionMs = C.TIME_UNSET;
    }

    @Override
    public boolean shouldStartPlayback(LoadControl.Parameters parameters) {
        if (parameters.playWhenReady && isSeekOverrideActive()) {
            long bufferedPlayoutUs = Util.getPlayoutDurationForMediaDuration(
                    parameters.bufferedDurationUs, parameters.playbackSpeed);
            long requiredBufferUs = SEEK_BUFFER_MS * 1_000L;
            if (parameters.targetLiveOffsetUs != C.TIME_UNSET) {
                requiredBufferUs = Math.min(requiredBufferUs, parameters.targetLiveOffsetUs / 2);
            }
            if (bufferedPlayoutUs >= requiredBufferUs) {
                return true;
            }
        }
        return super.shouldStartPlayback(parameters);
    }
}
