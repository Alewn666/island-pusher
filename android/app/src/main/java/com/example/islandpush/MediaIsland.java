package com.example.islandpush;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.MediaMetadata;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;

import org.json.JSONObject;

/**
 * 媒体岛模式：利用 HyperOS 对 MediaStyle 媒体通知的自动上岛适配。
 * 不需要小米开放平台 APP_ID / 白名单，适合第三方应用做提醒类上岛。
 */
public final class MediaIsland {
    private static final String CHANNEL = "island_media";
    private static final String EXTRA = "miui.focus.param.media";
    private static final SparseArray<Session> ACTIVE = new SparseArray<>();

    private static final class Session {
        MediaSession mediaSession;
        Handler handler;
        Session(MediaSession s, Handler h) { mediaSession = s; handler = h; }
    }

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "上岛提醒",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("HyperOS 媒体通知自动上岛");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    /** 发一条媒体岛；islandTimeout 秒后自动移除。 */
    public static void post(Context c, int id, String title, String content, int islandTimeout) {
        ensureChannel(c);
        cancel(c, id);
        try {
            MediaSession session = new MediaSession(c, "island_" + id);
            session.setActive(true);
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, content)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "IslandPusher")
                    .build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f, SystemClock.elapsedRealtime())
                    .setActions(PlaybackState.ACTION_PAUSE)
                    .build());

            JSONObject share = new JSONObject();
            share.put("title", title);
            share.put("content", content);
            share.put("shareContent", "");
            JSONObject island = new JSONObject();
            island.put("shareData", share);
            JSONObject v2 = new JSONObject();
            v2.put("protocol", 1);
            v2.put("business", "islandpusher");
            v2.put("param_island", island);
            JSONObject root = new JSONObject();
            root.put("param_v2", v2);

            Bundle extras = new Bundle();
            extras.putString(EXTRA, root.toString());

            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) b = new Notification.Builder(c, CHANNEL);
            else b = new Notification.Builder(c);
            b.setContentTitle(title)
                    .setContentText(content)
                    .setSmallIcon(R.drawable.ic_stat_island)
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setOngoing(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setStyle(new Notification.MediaStyle()
                            .setMediaSession(session.getSessionToken())
                            .setShowActionsInCompactView())
                    .addExtras(extras);

            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, b.build());

            Handler h = new Handler(Looper.getMainLooper());
            int secs = Math.max(5, islandTimeout);
            h.postDelayed(new Runnable() {
                @Override public void run() { cancel(c, id); }
            }, secs * 1000L);
            ACTIVE.put(id, new Session(session, h));
        } catch (Throwable t) {
            // 媒体岛失败时退化为普通通知，至少用户能看到提醒
            try {
                IslandNotification.postFocus(c, id, title, content, 1, islandTimeout, R.drawable.ic_stat_island);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void cancel(Context c, int id) {
        Session s = ACTIVE.get(id);
        if (s != null) {
            if (s.handler != null) s.handler.removeCallbacksAndMessages(null);
            if (s.mediaSession != null) {
                s.mediaSession.setActive(false);
                s.mediaSession.release();
            }
            ACTIVE.remove(id);
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(id);
    }
}
