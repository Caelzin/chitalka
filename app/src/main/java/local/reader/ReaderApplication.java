package local.reader;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;

public final class ReaderApplication extends Application {
    private static final String TAG = "Chitalka";
    private static final int LIMIT = 64 * 1024;

    @Override public void onCreate() {
        super.onCreate();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                record("Необработанная ошибка (" + thread.getName() + ")", error);
            } finally {
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
    }

    synchronized void record(String event, Throwable error) {
        String details = error == null ? "" : "\n" + Log.getStackTraceString(error);
        byte[] entry = (Instant.now() + "  " + event + details + "\n\n").getBytes(StandardCharsets.UTF_8);
        File file = new File(getFilesDir(), "diagnostics.log");
        boolean append = file.length() + entry.length <= LIMIT;
        try (FileOutputStream stream = new FileOutputStream(file, append)) {
            stream.write(entry, 0, Math.min(entry.length, LIMIT));
        } catch (IOException failure) {
            Log.w(TAG, "Cannot write diagnostics", failure);
        }
    }

    synchronized String readDiagnostics() {
        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            // The report remains available without the version.
        }
        StringBuilder report = new StringBuilder("Читалка ").append(version)
                .append(", Android ").append(Build.VERSION.RELEASE).append("\n\n");
        try {
            File file = new File(getFilesDir(), "diagnostics.log");
            if (file.isFile()) report.append(Files.readString(file.toPath()));
        } catch (IOException failure) {
            report.append("Локальный журнал недоступен.\n");
        }
        ActivityManager manager = getSystemService(ActivityManager.class);
        if (manager != null) {
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(getPackageName(), 0, 8)) {
                String reason = switch (exit.getReason()) {
                    case ApplicationExitInfo.REASON_CRASH -> "сбой приложения";
                    case ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой нативного кода";
                    case ApplicationExitInfo.REASON_ANR -> "приложение не отвечало";
                    case ApplicationExitInfo.REASON_LOW_MEMORY -> "нехватка памяти";
                    default -> null;
                };
                if (reason != null) {
                    report.append(Instant.ofEpochMilli(exit.getTimestamp())).append("  Android: ")
                            .append(reason).append(" (").append(exit.getProcessName()).append(")\n");
                }
            }
        }
        if (report.toString().endsWith("\n\n")) report.append("Ошибок в журнале нет.");
        return report.toString();
    }
}
