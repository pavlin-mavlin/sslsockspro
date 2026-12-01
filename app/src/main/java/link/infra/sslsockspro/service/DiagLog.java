package link.infra.sslsockspro.service;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Small persistent diagnostics log for the app / service lifecycle.
 * Lines use the same "yyyy.MM.dd HH:mm:ss LOGn[...]: " format as stunnel, so they are shown
 * (and filtered by level) in the Log tab together with stunnel output.
 * The file is kept in the app-specific external files dir (readable with
 * "adb pull /sdcard/Android/data/link.infra.sslsockspro/files/diag.log") and rotated by size.
 */
public final class DiagLog {
    private static final String TAG = "SSLSocksDiag";
    private static final String FILE_NAME = "diag.log";
    private static final long MAX_FILE_SIZE = 512 * 1024;
    private static final String PREF_LAST_EXIT_TS = "diag_last_exit_timestamp";

    private DiagLog() {}

    private static File getFile(Context context) {
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            dir = context.getFilesDir();
        }
        return new File(dir, FILE_NAME);
    }

    private static String time(long time) {
        return new SimpleDateFormat("yyyy.MM.dd HH:mm:ss", Locale.US).format(new Date(time));
    }

    private static String format(long time, String msg) {
        return time(time) + " LOG5[diag]: " + msg;
    }

    /** @return the formatted log line */
    public static synchronized String log(Context context, String msg) {
        Log.i(TAG, msg);
        String line = format(System.currentTimeMillis(), msg);
        if (context == null) {
            return line;
        }
        File file = getFile(context);
        try {
            if (file.length() > MAX_FILE_SIZE) {
                File old = new File(file.getPath() + ".1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(old);
            }
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(line);
                w.write('\n');
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to write diagnostics log", e);
        }
        return line;
    }

    /** @return the last maxLines lines of the diagnostics log, newline-terminated */
    public static synchronized String tail(Context context, int maxLines) {
        ArrayDeque<String> lines = new ArrayDeque<>();
        File file = getFile(context);
        if (!file.exists()) {
            return "";
        }
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                lines.addLast(line);
                if (lines.size() > maxLines) {
                    lines.removeFirst();
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to read diagnostics log", e);
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        return sb.toString();
    }

    /**
     * Writes to the diagnostics log why previous app processes ended
     * (killed for low memory, crash, stopped by user, ...). Android 11+ only.
     */
    public static void recordExitReasons(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return;
            }
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            long lastSeen = prefs.getLong(PREF_LAST_EXIT_TS, 0);
            List<ApplicationExitInfo> infos =
                    am.getHistoricalProcessExitReasons(context.getPackageName(), 0, 16);
            long newest = lastSeen;
            // the list is ordered newest first; log oldest first
            for (int i = infos.size() - 1; i >= 0; i--) {
                ApplicationExitInfo info = infos.get(i);
                if (info.getTimestamp() <= lastSeen) {
                    continue;
                }
                newest = Math.max(newest, info.getTimestamp());
                log(context, "previous process exit at "
                        + time(info.getTimestamp())
                        + ": reason=" + reasonName(info.getReason())
                        + " status=" + info.getStatus()
                        + " importance=" + info.getImportance()
                        + " pss=" + info.getPss() + "kB rss=" + info.getRss() + "kB"
                        + " process=" + info.getProcessName()
                        + (info.getDescription() != null ? " desc=" + info.getDescription() : ""));
            }
            if (newest != lastSeen) {
                prefs.edit().putLong(PREF_LAST_EXIT_TS, newest).apply();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to read process exit reasons", e);
        }
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case 1: return "EXIT_SELF";
            case 2: return "SIGNALED";
            case 3: return "LOW_MEMORY";
            case 4: return "CRASH";
            case 5: return "CRASH_NATIVE";
            case 6: return "ANR";
            case 7: return "INITIALIZATION_FAILURE";
            case 8: return "PERMISSION_CHANGE";
            case 9: return "EXCESSIVE_RESOURCE_USAGE";
            case 10: return "USER_REQUESTED";
            case 11: return "USER_STOPPED";
            case 12: return "DEPENDENCY_DIED";
            case 13: return "OTHER";
            case 14: return "FREEZER";
            case 15: return "PACKAGE_STATE_CHANGE";
            case 16: return "PACKAGE_UPDATED";
            default: return "UNKNOWN(" + reason + ")";
        }
    }
}
