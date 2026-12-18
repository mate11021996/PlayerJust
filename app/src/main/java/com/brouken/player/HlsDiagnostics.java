package com.brouken.player;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small, privacy-conscious HLS diagnostic recorder for the Google TV test build. */
final class HlsDiagnostics {
    private static final String TAG = "HlsDiagnostics";
    private static File logFile;
    private static String lastAnalyzedPlaylistSignature;
    private static final Object LOCK = new Object();
    private HlsDiagnostics() {}

    static void initialize(Context context) {
        synchronized (LOCK) {
            logFile = new File(context.getFilesDir(), "catchup-hls-diagnostics.txt");
            if (logFile.exists()) logFile.delete();
            lastAnalyzedPlaylistSignature = null;
            write("=== PlayerJust Catch-up HLS diagnostics ===");
            write("Started: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            write("Device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                    + "; Android " + android.os.Build.VERSION.RELEASE);
            write("Note: URL query values and credentials are never recorded.");
        }
    }

    static void log(String message) {
        Log.i(TAG, message);
        write(message);
    }


    /**
     * Records the original EXTINF durations from a validated catch-up media playlist.
     * This is diagnostic-only: it does not rewrite, delay, or otherwise alter the playlist.
     * Identical playlist snapshots are skipped to keep the exported log compact.
     */
    static void analyzePlaylist(byte[] playlistBytes) {
        if (playlistBytes == null || playlistBytes.length == 0) return;

        String body = new String(playlistBytes, StandardCharsets.UTF_8);
        if (!body.contains("#EXTINF:")) return;

        long targetDurationSeconds = -1L;
        Matcher targetMatcher = Pattern.compile(
                "(?m)^#EXT-X-TARGETDURATION:[ \\t]*(\\d+)[ \\t]*$")
                .matcher(body);
        if (targetMatcher.find()) {
            try {
                targetDurationSeconds = Long.parseLong(targetMatcher.group(1));
            } catch (NumberFormatException ignored) {
                // Keep the value marked unknown if the manifest tag is malformed.
            }
        }

        long mediaSequence = -1L;
        Matcher sequenceMatcher = Pattern.compile(
                "(?m)^#EXT-X-MEDIA-SEQUENCE:[ \\t]*(\\d+)[ \\t]*$")
                .matcher(body);
        if (sequenceMatcher.find()) {
            try {
                mediaSequence = Long.parseLong(sequenceMatcher.group(1));
            } catch (NumberFormatException ignored) {
                // Keep the value marked unknown if the manifest tag is malformed.
            }
        }

        List<Long> durationsMillis = new ArrayList<>();
        Matcher durationMatcher = Pattern.compile(
                "(?m)^#EXTINF:([0-9]+(?:\\.[0-9]+)?)[ \\t]*,.*$")
                .matcher(body);
        long totalMillis = 0L;
        long minMillis = Long.MAX_VALUE;
        long maxMillis = Long.MIN_VALUE;
        TreeMap<Long, Integer> histogram = new TreeMap<>();
        while (durationMatcher.find()) {
            try {
                double seconds = Double.parseDouble(durationMatcher.group(1));
                if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds <= 0d) continue;
                long millis = Math.round(seconds * 1000d);
                durationsMillis.add(millis);
                totalMillis += millis;
                minMillis = Math.min(minMillis, millis);
                maxMillis = Math.max(maxMillis, millis);
                Integer count = histogram.get(millis);
                histogram.put(millis, count == null ? 1 : count + 1);
            } catch (NumberFormatException ignored) {
                // Ignore malformed EXTINF values; keep analysing valid segments.
            }
        }
        if (durationsMillis.isEmpty()) return;

        StringBuilder signature = new StringBuilder()
                .append(mediaSequence).append('|')
                .append(targetDurationSeconds).append('|');
        for (Long duration : durationsMillis) signature.append(duration).append(',');
        synchronized (LOCK) {
            if (signature.toString().equals(lastAnalyzedPlaylistSignature)) return;
            lastAnalyzedPlaylistSignature = signature.toString();
        }

        StringBuilder distribution = new StringBuilder("[");
        boolean first = true;
        for (Map.Entry<Long, Integer> entry : histogram.entrySet()) {
            if (!first) distribution.append(", ");
            first = false;
            distribution.append(formatSeconds(entry.getKey())).append("s x").append(entry.getValue());
        }
        distribution.append(']');

        StringBuilder samples = new StringBuilder("[");
        int sampleCount = durationsMillis.size();
        int shown = Math.min(sampleCount, 80);
        if (sampleCount <= 80) {
            for (int i = 0; i < sampleCount; i++) {
                if (i > 0) samples.append(", ");
                samples.append(formatSeconds(durationsMillis.get(i)));
            }
        } else {
            for (int i = 0; i < 40; i++) {
                if (i > 0) samples.append(", ");
                samples.append(formatSeconds(durationsMillis.get(i)));
            }
            samples.append(", ... , ");
            for (int i = sampleCount - 20; i < sampleCount; i++) {
                if (i > sampleCount - 20) samples.append(", ");
                samples.append(formatSeconds(durationsMillis.get(i)));
            }
        }
        samples.append(']');

        log("HLS_SEGMENT_ANALYSIS mediaSequence=" + (mediaSequence >= 0 ? mediaSequence : "unknown")
                + " targetDurationSeconds=" + (targetDurationSeconds >= 0 ? targetDurationSeconds : "unknown")
                + " segmentCount=" + sampleCount
                + " totalSeconds=" + formatSeconds(totalMillis)
                + " minSeconds=" + formatSeconds(minMillis)
                + " avgSeconds=" + String.format(Locale.US, "%.3f",
                        totalMillis / (double) durationsMillis.size() / 1000d)
                + " maxSeconds=" + formatSeconds(maxMillis)
                + " durationHistogram=" + distribution
                + " segmentDurationsSeconds=" + samples
                + (sampleCount > 80 ? " samplesTruncated=true" : " samplesTruncated=false"));
    }

    private static String formatSeconds(long millis) {
        return String.format(Locale.US, "%.3f", millis / 1000d);
    }

    private static void write(String message) {
        synchronized (LOCK) {
            if (logFile == null) return;
            String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                    + " " + message + "\n";
            try (FileOutputStream out = new FileOutputStream(logFile, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            } catch (IOException error) {
                Log.w(TAG, "Cannot write diagnostic log", error);
            }
        }
    }

    static File getLogFile() { return logFile; }
}
