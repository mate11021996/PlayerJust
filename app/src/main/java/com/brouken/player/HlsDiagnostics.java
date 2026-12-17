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

/** Small, privacy-conscious HLS diagnostic recorder for the Google TV test build. */
final class HlsDiagnostics {
    private static final String TAG = "HlsDiagnostics";
    private static File logFile;
    private static final Object LOCK = new Object();
    private HlsDiagnostics() {}

    static void initialize(Context context) {
        synchronized (LOCK) {
            logFile = new File(context.getFilesDir(), "catchup-hls-diagnostics.txt");
            if (logFile.exists()) logFile.delete();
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
