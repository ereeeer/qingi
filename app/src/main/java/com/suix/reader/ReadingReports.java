package com.suix.reader;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import java.io.*;
import java.util.UUID;
import java.util.concurrent.*;

final class ReadingReports {
    static final Executor IO = Executors.newSingleThreadExecutor();
    private static final String FILE = "reading-" + UUID.randomUUID() + ".txt";
    private static long nextWrite, saved = -1;
    static File dir(Context c) { return new File(c.getNoBackupFilesDir(), "reading-reports"); }

    // Called on the main thread. Serialize all checkpoints and export selection on IO.
    static void checkpoint(Context context, boolean force) {
        long now = SystemClock.uptimeMillis();
        if (DiagnosticsRecorder.INSTANCE.activityCount() == 0 || !force && now < nextWrite) return;
        nextWrite = now + 5000;
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            try { save(app); }
            catch (IOException e) { android.util.Log.w("ReadingReports", "Checkpoint failed", e); }
        });
    }

    static File[] forExport(Context c) throws IOException {
        // Serialized behind earlier checkpoints. Include the first draw even if
        // the user opens export before the next periodic write.
        save(c);
        return ReportArchive.list(dir(c));
    }

    private static void save(Context c) throws IOException {
        DiagnosticsRecorder d = DiagnosticsRecorder.INSTANCE;
        long activity = d.activityCount();
        if (activity == 0 || activity == saved && new File(dir(c), FILE).isFile()) return;
        android.content.pm.PackageInfo info;
        try { info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0); }
        catch (PackageManager.NameNotFoundException e) { throw new IOException(e); }
        StringWriter report = new StringWriter();
        report.write("savedAt=" + java.time.Instant.now() + " scope=reading_process\n");
        report.write("versionName=" + info.versionName + "\n");
        report.write("serviceLastConnectedEpochMs=" + c.getSharedPreferences("report-state", Context.MODE_PRIVATE)
                .getLong("connected", 0) + "\n");
        d.writeReport(report, Build.VERSION.SDK_INT, info.versionCode, SettingsStore.granted(c),
                SettingsStore.prefs(c).getBoolean(SettingsStore.ACTIVE, false),
                new DiagnosticsRecorder.Settings(SettingsStore.online(c) ? DiagnosticsRecorder.Mode.ONLINE :
                        DiagnosticsRecorder.Mode.OFFLINE, SettingsStore.source(c), SettingsStore.target(c)));
        ReportArchive.write(dir(c), FILE, report.toString());
        saved = activity;
    }
}
