package com.example.islandpush;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 前台服务：定时轮询服务端，收到消息就上岛。 */
public class PollService extends Service {
    private static final String TAG = "IslandPush";
    private static final String FG_CHANNEL = "island_push_fg";
    private static final int FG_ID = 1001;

    /** 进程内真实运行标记，供界面判断服务状态。 */
    private static volatile boolean RUNNING = false;

    private ScheduledExecutorService scheduler;
    private volatile boolean registered = false;
    private boolean foregroundOk = false;
    private long lastOtaCheck = 0;

    public static boolean isRunning() {
        return RUNNING;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createFgChannel();
        try {
            Notification n = fgNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(FG_ID, n);
            }
            foregroundOk = true;
            RUNNING = true;
            Log.i(TAG, "foreground started");
        } catch (Throwable t) {
            // 任何原因（权限、系统限制）都不能让应用闪退
            Log.e(TAG, "startForeground failed", t);
            foregroundOk = false;
            RUNNING = false;
            setPref(false);
        }
    }

    private void setPref(boolean on) {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            sp.edit().putBoolean("service_on", on).commit();
        } catch (Throwable ignored) {
        }
    }

    private void createFgChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(FG_CHANNEL, "后台轮询",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("IslandPusher 后台保活");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification fgNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) b = new Notification.Builder(this, FG_CHANNEL);
        else b = new Notification.Builder(this);
        return b.setContentTitle("IslandPusher 运行中")
                .setContentText("正在接收定时上岛消息")
                .setSmallIcon(R.drawable.ic_stat_island)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foregroundOk) {
            // 前台化失败就不要空跑，避免被系统反复拉起
            setPref(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        setPref(true);
        if (scheduler != null) return START_STICKY;
        scheduler = Executors.newSingleThreadScheduledExecutor();
        long interval = getSharedPreferences("cfg", MODE_PRIVATE).getLong("interval", 30);
        if (interval < 10) interval = 10;
        final long iv = interval;
        Log.i(TAG, "poll interval=" + iv + "s");
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() { poll(); }
        }, 1, iv, TimeUnit.SECONDS);
        return START_STICKY;
    }

    private void poll() {
        try {
            if (!registered) {
                registered = ApiClient.register(this);
                Log.i(TAG, "register=" + registered);
            }
            ApiClient.Result r = ApiClient.pull(this);
            if (!r.ok) {
                Log.w(TAG, "pull failed: " + r.error);
                return;
            }
            List<Integer> acked = new ArrayList<>();
            int n = 0;
            for (ApiClient.Msg m : r.messages) {
                // 岛通知 id 用任务 id，同一任务多次触发会更新同一条
                int nid = 2000 + (m.taskId > 0 ? m.taskId : m.id);
                IslandNotification.show(this, nid, m.title, m.content,
                        m.timeout, m.islandTimeout, R.drawable.ic_stat_island);
                acked.add(m.id);
                n++;
            }
            if (!acked.isEmpty()) ApiClient.ack(this, acked);
            if (n > 0) Log.i(TAG, "delivered " + n + " island message(s)");
        } catch (Throwable t) {
            Log.e(TAG, "poll error", t);
        }
        maybeCheckOta();
    }

    /** 每 3 小时检查一次新版本，提醒一次后不再重复打扰。 */
    private void maybeCheckOta() {
        try {
            long now = System.currentTimeMillis();
            if (lastOtaCheck != 0 && now - lastOtaCheck < 3L * 3600L * 1000L) return;
            lastOtaCheck = now;
            OtaClient.Info info = OtaClient.check(this);
            if (info == null) return;
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (info.versionName.equals(sp.getString("ota_notified", ""))) return;
            sp.edit().putString("ota_notified", info.versionName).apply();
            String content = (info.notes == null || info.notes.isEmpty())
                    ? "发现新版本 v" + info.versionName + "，打开 IslandPusher 点击更新即可升级。"
                    : "发现新版本 v" + info.versionName + "：" + info.notes;
            IslandNotification.show(this, 2998, "🏝️ IslandPusher 新版本 v" + info.versionName,
                    content, 1, 30, R.drawable.ic_stat_island);
        } catch (Throwable t) {
            Log.w(TAG, "ota check failed: " + t);
        }
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        setPref(false);
        if (scheduler != null) scheduler.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划掉任务卡片不退出服务
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
