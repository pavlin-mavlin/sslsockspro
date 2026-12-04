/*
 * Modified by WOMAN-LIFE-FREEDOM
 * (First release: 2017-2021 comp500)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 *
 * Additional permission under GNU GPL version 3 section 7:
 * If you modify this Program, or any covered work, by linking or combining
 * it with OpenSSL (or a modified version of that library), containing parts
 * covered by the terms of the OpenSSL License, the licensors of this Program
 * grant you additional permission to convey the resulting work.
 */

package link.infra.sslsockspro.service;

import static link.infra.sslsockspro.Constants.APP_LOG;
import static link.infra.sslsockspro.Constants.CONFIG;
import static link.infra.sslsockspro.Constants.DUMMY_CONF;
import static link.infra.sslsockspro.Constants.OVPN_PROFILE;
import static link.infra.sslsockspro.Constants.OVPN_RUN;
import static link.infra.sslsockspro.Constants.PROFILES_DIR;
import static link.infra.sslsockspro.Constants.SERVICE_DIR;
import static link.infra.sslsockspro.Constants.SSLSOCKS_REMARK;
import static link.infra.sslsockspro.Constants.TUNNEL;
import static link.infra.sslsockspro.database.StunnelKeys.KEY_ST_OVPN_PROFILE;
import static link.infra.sslsockspro.database.StunnelKeys.KEY_ST_OVPN_RUN;
import static link.infra.sslsockspro.database.StunnelKeys.KEY_ST_REMARK;

import android.app.IntentService;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.TaskStackBuilder;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import androidx.preference.PreferenceManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.regex.Pattern;

import link.infra.sslsockspro.BuildConfig;
import link.infra.sslsockspro.database.CryptoManager;
import link.infra.sslsockspro.database.ProfileDB;
import link.infra.sslsockspro.R;
import link.infra.sslsockspro.gui.activities.MainActivity;
import link.infra.sslsockspro.gui.fragments.LogFragment;
import okio.BufferedSink;
import okio.BufferedSource;
import okio.Okio;

public class StunnelService extends Service {
    private static final String ACTION_STARTNOVPN = "link.infra.sslsockspro.service.action.STARTNOVPN";
    private static final String ACTION_RESUMEACTIVITY = "link.infra.sslsockspro.service.action.RESUMEACTIVITY";

    private static final String TAG = StunnelService.class.getSimpleName();

    private static final int NOTIFICATION_ID = 1;
    private static final String ACTION_STOP = "link.infra.sslsockspro.service.action.STOP";

    private static final MutableLiveData<Boolean> privateIsRunning = new MutableLiveData<>();
    public static final LiveData<Boolean> isRunning = privateIsRunning;

    private static boolean stunnelThreadCreated = false;
    private static boolean runningBool = false;
    private String configFullPath;

    private static boolean serviceStartedBool = false;

    private static final MutableLiveData<String> logDataPrivate = new MutableLiveData<>();
    public static final LiveData<String> logData = logDataPrivate;
    // Log lines kept in memory for the Log tab. Previously the whole stunnel log was
    // accumulated in one ever-growing String, which after days of heavy traffic exhausted
    // memory and killed the process. Keep only the last MAX_LOG_LINES lines.
    private static final int MAX_LOG_LINES = 2000;
    // the stunnel log file is truncated when it grows beyond this size
    private static final long MAX_LOG_FILE_SIZE = 1024 * 1024;
    private static final long LOG_POST_INTERVAL_MS = 300;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private boolean logDirty = false;

    // periodic memory / resource snapshot while the tunnel is running
    private static final long MEM_STATS_INTERVAL_MS = 10 * 60 * 1000;
    private Timer memStatsTimer;
    private long tunnelStartTime;
    private long lastLogPost = 0;

    private static final long STREAM_READER_DELAY = 200;

    public native static int beginStunnel(String profile);
    public native static void endStunnel();
    public native static void reloadStunnel();
    static { System.loadLibrary("stunnel"); }

    @Override
    public void onCreate() {
        privateIsRunning.postValue(false);
        runningBool = false;
        Context context = getApplicationContext();
        DiagLog.log(context, DiagLog.NOTICE, "service onCreate (stunnel thread "
                + (stunnelThreadCreated ? "already running" : "starting") + ")");
        createDummyConfig(context);
        setupDummyConfig(context);
        configFullPath = context.getFilesDir().getAbsolutePath() + "/" + SERVICE_DIR + "/" + CONFIG;
        if (!stunnelThreadCreated) {
            Thread stunnelThread = new Thread() {
                public void run() {
                    beginStunnel(configFullPath);
                }
            };
            stunnelThreadCreated = true;
            stunnelThread.start();
        }
        super.onCreate();
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, StunnelService.class);
        intent.setAction(ACTION_STARTNOVPN);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            final String action = intent.getAction();
            if (ACTION_STARTNOVPN.equals(action)) {
                TimerTask task = new TimerTask() {
                    public void run() {
                        handleStart();
                    }
                };
                Timer timer = new Timer();
                timer.schedule(task, 100);
            }
        }
        return START_NOT_STICKY;
    }

    /**
     * Handle start action in the provided background thread with the provided
     * parameters.
     */
    private void handleStart() {
        Context context = getApplicationContext();
        if (ProfileDB.getEncrypted()){
            setupEncryptedConfigFile(context);
        } else {
            setupConfigFile(context);
        }
        reloadStunnel();
        privateIsRunning.postValue(true);
        runningBool = true;
        Log.d(TAG, "Stunnel started");

        showNotification();
        Log.d(TAG, "Service started");

        String logFullPath = context.getFilesDir().getAbsoluteFile() + "/" + APP_LOG;
        File log = new File(logFullPath);
        clearLog();
        DiagLog.log(context, DiagLog.NOTICE, "tunnel started, profile #" + ProfileDB.getPosition()
                + ", log level " + DiagLog.getLevel(context));
        // show recent lifecycle history (previous starts, stops, process kills) in the Log tab
        for (String line : DiagLog.tail(context, 50).split("\n")) {
            if (!line.isEmpty() && isLineLoggable(line, DiagLog.getLevel(context))) {
                appendLog(line);
            }
        }
        flushLog();
        startMemStats();
        // the reader also keeps the log file size bounded, so it runs for encrypted profiles
        // too; their log lines are not shown, as before
        final boolean showLog = !ProfileDB.getEncrypted();
        TimerTask task = new TimerTask() {
            public void run() {
                readLogFile(StunnelService.this, log, showLog);
            }
        };
        Timer timer = new Timer();
        timer.schedule(task, STREAM_READER_DELAY);
        if (!showLog) {
            setupDummyConfig(context);
        }
    }

    @Override
    public void onTrimMemory(int level) {
        // UI_HIDDEN is sent every time the user leaves the app, it is not memory pressure
        if (level != TRIM_MEMORY_UI_HIDDEN) {
            int logLevel = (level == TRIM_MEMORY_RUNNING_CRITICAL || level == TRIM_MEMORY_COMPLETE)
                    ? DiagLog.WARNING : DiagLog.NOTICE;
            DiagLog.log(getApplicationContext(), logLevel, "onTrimMemory level=" + level
                    + " javaHeapUsed=" + usedHeapKb() + "kB");
        }
        super.onTrimMemory(level);
    }

    @Override
    public void onLowMemory() {
        DiagLog.log(getApplicationContext(), DiagLog.WARNING, "onLowMemory javaHeapUsed=" + usedHeapKb() + "kB");
        super.onLowMemory();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        DiagLog.log(getApplicationContext(), DiagLog.NOTICE, "task removed from recents, service keeps running");
        super.onTaskRemoved(rootIntent);
    }

    private static long usedHeapKb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / 1024;
    }

    private synchronized void startMemStats() {
        stopMemStats();
        tunnelStartTime = System.currentTimeMillis();
        logMemStats();
        memStatsTimer = new Timer("mem-stats", true);
        memStatsTimer.schedule(new TimerTask() {
            public void run() {
                logMemStats();
            }
        }, MEM_STATS_INTERVAL_MS, MEM_STATS_INTERVAL_MS);
    }

    private synchronized void stopMemStats() {
        if (memStatsTimer != null) {
            memStatsTimer.cancel();
            memStatsTimer = null;
        }
    }

    /**
     * Logs a resource snapshot: Java heap (app UI/log buffers), native heap and RSS/PSS
     * (stunnel + OpenSSL), threads and open file descriptors (leaked connections), and the
     * size of the stunnel log file. Shown live in the Log tab and stored in diag.log.
     */
    private void logMemStats() {
        // the timer keeps running so that raising the log level takes effect without restart
        if (!DiagLog.isLoggable(getApplicationContext(), DiagLog.INFO)) {
            return;
        }
        try {
            Runtime rt = Runtime.getRuntime();
            long javaUsed = (rt.totalMemory() - rt.freeMemory()) / 1024;
            long javaMax = rt.maxMemory() / 1024;
            long nativeAlloc = android.os.Debug.getNativeHeapAllocatedSize() / 1024;
            long pss = android.os.Debug.getPss();
            String rss = "?";
            String threads = "?";
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/self/status"))) {
                String l;
                while ((l = r.readLine()) != null) {
                    if (l.startsWith("VmRSS:")) {
                        rss = l.substring(6).trim().replace(" kB", "");
                    } else if (l.startsWith("Threads:")) {
                        threads = l.substring(8).trim();
                    }
                }
            } catch (IOException ignored) {
            }
            String[] fds = new File("/proc/self/fd").list();
            long logFileKb = new File(getFilesDir(), APP_LOG).length() / 1024;
            long uptimeMin = (System.currentTimeMillis() - tunnelStartTime) / 60000;
            int lines;
            synchronized (this) {
                lines = logLines.size();
            }
            String msg = "mem: uptime=" + uptimeMin + "min"
                    + " javaHeap=" + javaUsed / 1024 + "/" + javaMax / 1024 + "MB"
                    + " nativeHeap=" + nativeAlloc / 1024 + "MB"
                    + " pss=" + pss / 1024 + "MB"
                    + " rss=" + (rss.equals("?") ? "?" : (Long.parseLong(rss) / 1024) + "MB")
                    + " threads=" + threads
                    + " fds=" + (fds != null ? fds.length : -1)
                    + " stunnelLogFile=" + logFileKb + "kB"
                    + " logLines=" + lines;
            String line = DiagLog.log(getApplicationContext(), DiagLog.INFO, msg);
            if (line != null) {
                appendLog(line);
                flushLog();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to collect memory stats", e);
        }
    }

    public void onDestroy() {
        stopMemStats();
        DiagLog.log(getApplicationContext(), DiagLog.NOTICE, "service onDestroy (tunnel stopped)");
        setupDummyConfig(getApplicationContext());
        reloadStunnel();
        privateIsRunning.postValue(false);
        runningBool = false;
        serviceStartedBool = false;

        Log.d(TAG, "Stunnel ended");
        removeNotification();
        Log.d(TAG, "Service ended");
        super.onDestroy();
    }

    public static boolean isRunningBool() {
        return runningBool;
    }

    public static boolean isServiceStartedBool() {
        return serviceStartedBool;
    }

    public static void checkStatus(Context context) {
        Intent localIntent = new Intent(ACTION_RESUMEACTIVITY);
        // Broadcasts the Intent to receivers in this app.
        LocalBroadcastManager.getInstance(context).sendBroadcast(localIntent);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * Follows the stunnel log file, publishing new lines to the Log tab (if showLog), and
     * keeps the file below MAX_LOG_FILE_SIZE: once everything has been read and the file is
     * larger than the limit, it is truncated to zero. stunnel writes the tunnel log with
     * O_APPEND, so its next lines go to the start of the truncated file.
     */
    void readLogFile(final StunnelService context, final File file, final boolean showLog) {
        Thread streamReader = new Thread(){
            public void run() {
                String line;
                try (FileInputStream fis = new FileInputStream(file);
                     BufferedSource in = Okio.buffer(Okio.source(fis))) {
                    FileChannel channel = fis.getChannel();
                    while (runningBool) {
                        if ((line = in.readUtf8Line()) != null) {
                            if (showLog) {
                                context.appendLog(line);
                            }
                        } else {
                            // at EOF the Okio buffer is empty, so the channel position is
                            // exactly the amount of the file consumed so far
                            limitLogFileSize(file, channel);
                            context.flushLog();
                            Thread.sleep(20);
                        }
                    }
                    while ((line = in.readUtf8Line()) != null) {
                        if (showLog) {
                            context.appendLog(line);
                        }
                    }
                    context.flushLog();
                } catch (InterruptedException | IOException e) {
                    if (e instanceof InterruptedIOException) {
                        // This is fine, it quit
                        return;
                    }
                    Log.e(TAG, "Error reading stunnel log file: ", e);
                }
            }
        };
        streamReader.start();
    }

    private static void limitLogFileSize(File file, FileChannel channel) throws IOException {
        long size = channel.size();
        long pos = channel.position();
        if (size < pos) {
            // truncated by someone else (e.g. stunnel reopened it with "log = overwrite")
            channel.position(0);
        } else if (size > MAX_LOG_FILE_SIZE && size == pos) {
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                raf.setLength(0);
            }
            channel.position(0);
        }
    }

    private static final Pattern LOG_LEVEL_PATTERN = Pattern.compile(" LOG([0-7])\\[");

    /** @return false for stunnel-format lines whose level is above maxLevel */
    static boolean isLineLoggable(String line, int maxLevel) {
        java.util.regex.Matcher m = LOG_LEVEL_PATTERN.matcher(line);
        return !m.find() || Integer.parseInt(m.group(1)) <= maxLevel;
    }

    /**
     * Saves the log level chosen in the Log tab and, if the tunnel is running, applies it to
     * stunnel immediately by rewriting the configuration and reloading it (existing
     * connections are kept). For encrypted profiles the level applies at the next connect,
     * because the decrypted configuration is not kept on disk.
     */
    public static void applyLogLevel(Context context, int level) {
        if (level == DiagLog.getLevel(context)) {
            return;
        }
        DiagLog.setLevel(context, level);
        new Thread(() -> {
            if (runningBool && !ProfileDB.getEncrypted()) {
                if (setupConfigFile(context)) {
                    reloadStunnel();
                }
            } else {
                // the idle (dummy) config is regenerated with the new level; the next
                // connect rewrites the real config and reloads stunnel anyway
                createDummyConfig(context);
            }
        }).start();
    }

    public synchronized void appendLog(String value) {
        logLines.addLast(value);
        while (logLines.size() > MAX_LOG_LINES) {
            logLines.removeFirst();
        }
        logDirty = true;
        if (System.currentTimeMillis() - lastLogPost >= LOG_POST_INTERVAL_MS) {
            flushLog();
        }
    }

    /** Publishes the buffered log lines to the UI if anything changed since the last post. */
    public synchronized void flushLog() {
        if (!logDirty) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : logLines) {
            sb.append(line).append('\n');
        }
        logDataPrivate.postValue(sb.toString());
        logDirty = false;
        lastLogPost = System.currentTimeMillis();
    }

    public synchronized void clearLog() {
        logLines.clear();
        logDirty = false;
        lastLogPost = System.currentTimeMillis();
        logDataPrivate.postValue("");
    }

    /**
     * reads the initial configuration file and removes the content that stunnel does not need
     * @param context: Application context
     * @return true on success, false on failure
     */
    static boolean setupEncryptedConfigFile(Context context) {
        CryptoManager cm = new CryptoManager();
        byte[] fileContentsByte;
        try {
        fileContentsByte = cm.decrypt(new FileInputStream(context.getFilesDir().getPath() + "/" + PROFILES_DIR + "/" + ProfileDB.getFile()));
        String fileContents = new String(fileContentsByte);
        File config = new File(context.getFilesDir().getAbsolutePath() + "/" + SERVICE_DIR + "/" + CONFIG);
        BufferedSink out = Okio.buffer(Okio.sink(config));
        String logConfig =
                "debug = " + DiagLog.getLevel(context) + "\n" +
                        "log = append" + "\n" +
                        "output = " + context.getFilesDir().getPath() + "/" + APP_LOG + "\n";
        out.writeUtf8(logConfig + fileContents);
        out.close();
        return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    static boolean setupConfigFile(Context context) {
        String profileName = ProfileDB.getFile();
        File profile = new File(context.getFilesDir().getAbsolutePath() + "/" + PROFILES_DIR + "/" + profileName);
        File config = new File(context.getFilesDir().getAbsolutePath() + "/" + SERVICE_DIR + "/" + CONFIG);
        try {
            final BufferedSource in = Okio.buffer(Okio.source(profile));
            BufferedSink out = Okio.buffer(Okio.sink(config));
            String fileContents = in.readUtf8();
            // remove openvpn part
            // remove sslsocks specific keys
            String stunnelConfig = fileContents.replaceAll("<openvpn>[\\s\\S]*</openvpn>","")
                    .replaceAll("[\\s]*" + KEY_ST_REMARK + "[\\s]*=[\\s]*([a-zA-Z0-9_-]+)[\\s]*","")
                    .replaceAll("[\\s]*" + KEY_ST_OVPN_PROFILE + "[\\s]*=[\\s]*([a-zA-Z0-9_-]+)[\\s]*","")
                    .replaceAll("[\\s]*" + KEY_ST_OVPN_RUN + "[\\s]*=[\\s]*([a-zA-Z0-9_-]+)[\\s]*","");
            // add lines related to writing the log file
            String logConfig =
                    // level chosen in the Log tab (default 4: errors and warnings only).
                    // 5 adds a few lines per successful connection, 7 (debug) dozens.
                    "debug = " + DiagLog.getLevel(context) + "\n" +
                    "log = append" + "\n" +
                    "output = " + context.getFilesDir().getPath() + "/" + APP_LOG + "\n";
            out.writeUtf8(logConfig + stunnelConfig);
            out.close();
            return true;
        } catch (IOException e) {
            Log.d(TAG, "Failed config file setup");
            return false;
        }
    }

    static boolean setupDummyConfig(Context context) {
        String dummyConfigFullPath = context.getFilesDir().getAbsoluteFile() + "/" +SERVICE_DIR + "/" + DUMMY_CONF;
        File dummyConfig = new File(dummyConfigFullPath);
        String configFullPath = context.getFilesDir().getAbsolutePath() + "/" + SERVICE_DIR + "/" + CONFIG;
        File config = new File(configFullPath);
        try {
            final BufferedSource in = Okio.buffer(Okio.source(dummyConfig));
            BufferedSink out = Okio.buffer(Okio.sink(config));
            String dummyConfigContents = in.readUtf8();
            out.writeUtf8(dummyConfigContents);
            out.close();
            return true;
        } catch (IOException e) {
            Log.d(TAG, "Failed dummy config file setup");
            return false;
        }
    }

    public static boolean createDummyConfig(Context context) {
        File dummyConf = new File(context.getFilesDir().getAbsoluteFile() + "/" +SERVICE_DIR + "/" + DUMMY_CONF);
        String logPolicy;
        if (LogFragment.clearLogsOnNewConnect) {
            logPolicy = "overwrite";
        } else {
            logPolicy = "append";
        }
        try (BufferedSink out = Okio.buffer(Okio.sink(dummyConf))) {
            out.writeUtf8(
                    "output =" + context.getFilesDir().getPath() + "/" + APP_LOG + "\n" +
                            "log = " + logPolicy + "\n" +
                            "debug = " + DiagLog.getLevel(context) + "\n" +
                            "foreground = yes\n" +
                            "client = yes\n" +
                            "[offline_proxy_tunnel]\n" +
                            "connect = \n" +
                            "accept = 127.0.0.1:54321\n"
            );
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed dummy config file creation: ", e);
            return false;
        }
    }

    private static boolean hasBeenUpdated(Context context) {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context);
        int versionCode = sharedPreferences.getInt("VERSION_CODE", 0);

        if (versionCode != BuildConfig.VERSION_CODE) {
            sharedPreferences.edit().putInt("VERSION_CODE", BuildConfig.VERSION_CODE).apply();
            return true;
        }
        return false;
    }

    private void showNotification() {
        NotificationCompat.Builder mBuilder =
                new NotificationCompat.Builder(this, MainActivity.CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_service_running)
                        .setContentTitle(getString(R.string.app_name_full))
                        .setContentText(getString(R.string.notification_desc))
                        .setCategory(NotificationCompat.CATEGORY_SERVICE)
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                        .setSilent(true)
                        .setOngoing(true);
        // Creates an explicit intent for an Activity in your app
        Intent resultIntent = new Intent(this, MainActivity.class);
        // The stack builder object will contain an artificial back stack for the
        // started Activity.
        // This ensures that navigating backward from the Activity leads out of
        // your application to the Home screen.
        TaskStackBuilder stackBuilder = TaskStackBuilder.create(this);
        // Adds the back stack for the Intent (but not the Intent itself)
        stackBuilder.addParentStack(MainActivity.class);
        // Adds the Intent that starts the Activity to the top of the stack
        stackBuilder.addNextIntent(resultIntent);

        PendingIntent resultPendingIntent;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            resultPendingIntent = stackBuilder.getPendingIntent(0,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE );
        }
        else {
            resultPendingIntent = stackBuilder.getPendingIntent(0, PendingIntent.FLAG_UPDATE_CURRENT );
        }
        mBuilder.setContentIntent(resultPendingIntent);

        Intent serviceStopIntent = new Intent(this, ServiceStopReceiver.class);
        serviceStopIntent.setAction(ACTION_STOP);
        PendingIntent serviceStopIntentPending;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            serviceStopIntentPending = PendingIntent.getBroadcast(this, 1, serviceStopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        else {
            serviceStopIntentPending = PendingIntent.getBroadcast(this, 1, serviceStopIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        }
        mBuilder.addAction(R.drawable.ic_stop, "Stop", serviceStopIntentPending);

        // Ensure that the service is a foreground service
        startForeground(NOTIFICATION_ID, mBuilder.build());
        serviceStartedBool = true;
//        privateServiceStarted.postValue(true);
        Log.d(TAG, "Service started");
    }

    private void removeNotification() {
        NotificationManager mNotificationManager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (mNotificationManager != null) {
            mNotificationManager.cancel(NOTIFICATION_ID);
        }
    }

/*
END OF STUNNEL SERVICE
 */
}
