package com.brouken.player;

import android.os.SystemClock;

import androidx.media3.common.C;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Seek-aware buffer policy with separate settings for catch-up and live streams.
 * HLS segment selection remains owned by Media3; non-HLS live streams use the
 * same startup/rebuffer reserve but do not get HLS-specific segment handling.
 *
 * The temporary seek override does not change the 4s startup or 8s rebuffer
 * thresholds. This policy is not installed for ordinary VOD sources.
 */
final class SeekAwareLoadControl extends DefaultLoadControl {
    static final long SEEK_BUFFER_MS = 1_000L;
    private static final long SEEK_OVERRIDE_WINDOW_MS = 10_000L;

    private final long seekBufferMs;
    private volatile long seekOverrideUntilRealtimeMs = C.TIME_UNSET;
    private final AtomicLong seekGeneration = new AtomicLong();
    private volatile long latestSeekTargetPositionMs = C.TIME_UNSET;
    private volatile long latestSeekStartedAtRealtimeMs = C.TIME_UNSET;
    private volatile long readyLoggedGeneration = -1L;

    // Keep at least two minutes of catch-up media queued ahead of the playhead.
    // Time thresholds take priority over the default allocator byte target.
    private static final int CATCHUP_MIN_BUFFER_MS = 120_000;
    private static final int CATCHUP_MAX_BUFFER_MS = 240_000;

    SeekAwareLoadControl() {
        this(CATCHUP_MIN_BUFFER_MS, CATCHUP_MAX_BUFFER_MS, SEEK_BUFFER_MS);
        HlsDiagnostics.log("HLS_AHEAD_BUFFER_CONFIG minBufferMs=" + CATCHUP_MIN_BUFFER_MS
                + " maxBufferMs=" + CATCHUP_MAX_BUFFER_MS
                + " startupBufferMs=4000 rebufferBufferMs=8000"
                + " prioritizeTimeOverSize=true");
    }

    // Live HLS uses a separate, smaller buffer reserve from catch-up.
    SeekAwareLoadControl(int minBufferMs, int maxBufferMs, long seekBufferMs) {
        super(
                new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                minBufferMs,
                maxBufferMs,
                4_000,
                8_000,
                C.LENGTH_UNSET,
                true,
                0,
                false);
        this.seekBufferMs = Math.max(1_000L, seekBufferMs);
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
            long requiredBufferUs = seekBufferMs * 1_000L;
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
