package com.brouken.player;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/**
 * Persists the last uncaught Java exception so it can be exported after the
 * application is started again. Exception messages are intentionally omitted
 * because network exceptions can contain private IPTV URLs or tokens.
 */
final class CrashDiagnostics {
    private static final String FILE_NAME = "playerjust-last-crash.txt";
    private static boolean installed;

    private CrashDiagnostics() {}

    static synchronized void install(Context context) {
        if (installed) return;

        final Context appContext = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            writeCrashReport(appContext, thread, error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
        installed = true;
    }

    static File getLogFile(Context context) {
        return new File(context.getFilesDir(), FILE_NAME);
    }

    private static void writeCrashReport(Context context, Thread thread, Throwable error) {
        File file = getLogFile(context);
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file, false), StandardCharsets.UTF_8))) {
            writer.write("=== PlayerJust last Java crash ===");
            writer.newLine();
            writer.write("Device: " + Build.MANUFACTURER + " " + Build.MODEL);
            writer.newLine();
            writer.write("Android: " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
            writer.newLine();
            writer.write("Thread: " + (thread == null ? "unknown" : thread.getName()));
            writer.newLine();

            Throwable current = error;
            int causeDepth = 0;
            while (current != null && causeDepth++ < 8) {
                writer.newLine();
                writer.write(causeDepth == 1 ? "Exception: " : "Caused by: ");
                writer.write(current.getClass().getName());
                writer.newLine();

                StackTraceElement[] frames = current.getStackTrace();
                int frameCount = Math.min(frames.length, 120);
                for (int i = 0; i < frameCount; i++) {
                    writer.write("    at " + frames[i].toString());
                    writer.newLine();
                }
                if (frames.length > frameCount) {
                    writer.write("    ... " + (frames.length - frameCount) + " more");
                    writer.newLine();
                }
                current = current.getCause();
            }
            writer.flush();
        } catch (Throwable ignored) {
            // Never replace the original crash with a diagnostic-write failure.
        }
    }
}
