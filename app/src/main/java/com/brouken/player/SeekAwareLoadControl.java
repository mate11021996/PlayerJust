package com.brouken.player;

import android.os.SystemClock;

import androidx.media3.common.C;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps the build-257 catch-up buffer policy, but allows playback to resume
 * sooner after an explicit seek once 2.5 seconds of media are buffered.
 *
 * The shorter threshold is active only briefly after a seek. Normal startup
 * and ordinary rebuffering continue to use the configured 4s/8s thresholds.
 */
final class SeekAwareLoadControl extends DefaultLoadControl {
    static final long SEEK_BUFFER_MS = 2_500L;
    private static final long SEEK_OVERRIDE_WINDOW_MS = 10_000L;

    private volatile long seekOverrideUntilRealtimeMs = C.TIME_UNSET;
    private final AtomicLong seekGeneration = new AtomicLong();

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

    void onSeekRequested() {
        seekGeneration.incrementAndGet();
        seekOverrideUntilRealtimeMs =
                SystemClock.elapsedRealtime() + SEEK_OVERRIDE_WINDOW_MS;
    }

    long getSeekGeneration() {
        return seekGeneration.get();
    }

    boolean isSeekOverrideActive() {
        return seekOverrideUntilRealtimeMs > SystemClock.elapsedRealtime();
    }

    void onPlaybackStarted() {
        seekOverrideUntilRealtimeMs = C.TIME_UNSET;
    }

    @Override
    public boolean shouldStartPlayback(LoadControl.Parameters parameters) {
        if (parameters.playWhenReady
                && seekOverrideUntilRealtimeMs > SystemClock.elapsedRealtime()) {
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
