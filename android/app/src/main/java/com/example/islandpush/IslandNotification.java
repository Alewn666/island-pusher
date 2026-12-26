package com.example.islandpush;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;

import org.json.JSONObject;

/**
 * 上岛入口：默认走媒体岛（无需小米白名单）；也可切换到官方焦点通知协议（需 APP_ID / 白名单）。
 */
public final class IslandNotification {

    public static final String CHANNEL_ID = "island_push";
    public static final String MODE_MEDIA = "media";
    public static final String MODE_FOCUS = "focus";

    public static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "超级岛推送",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("IslandPusher 定时上岛消息");
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    /** 统一入口：根据 App 设置选择上岛方式。 */
    public static void show(Context c, int id, String title, String content,
                            int timeout, int islandTimeout, int smallIcon) {
        String mode = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
                .getString("island_mode", MODE_MEDIA);
        if (MODE_FOCUS.equals(mode)) {
            postFocus(c, id, title, content, timeout, islandTimeout, smallIcon);
        } else {
            MediaIsland.post(c, id, title, content, islandTimeout);
        }
    }

    /**
     * 官方焦点通知（HyperOS 超级岛）载荷，按开发指南 pId=2131 / 模板库结构构造。
     * 注意：国行 OS4 上还需要小米开放平台 APP_ID + 超级岛 scope + 焦点权限，否则会被 XMS 鉴权拦截。
     */
    public static void postFocus(Context c, int id, String title, String content,
                                 int timeout, int islandTimeout, int smallIcon) {
        ensureChannel(c);
        try {
            String picKey = "miui.focus.pic_island";
            JSONObject picInfo = new JSONObject();
            picInfo.put("type", 1);
            picInfo.put("pic", picKey);

            JSONObject leftText = new JSONObject();
            leftText.put("frontTitle", "IslandPusher");
            leftText.put("title", clip(title, 4));       // A 区大字，≤4 汉字
            leftText.put("content", clip(content, 8));
            JSONObject imageTextLeft = new JSONObject();
            imageTextLeft.put("type", 1);
            imageTextLeft.put("picInfo", picInfo);
            imageTextLeft.put("textInfo", leftText);

            JSONObject rightText = new JSONObject();
            rightText.put("title", "提醒");               // B 区大字
            rightText.put("content", clip(content, 8));
            rightText.put("showHighlightColor", true);

            JSONObject big = new JSONObject();
            big.put("imageTextInfoLeft", imageTextLeft);
            big.put("textInfo", rightText);
            JSONObject small = new JSONObject();
            small.put("picInfo", picInfo);

            JSONObject island = new JSONObject();
            island.put("islandProperty", 1);
            island.put("islandOrder", true);
            island.put("islandTimeout", Math.max(10, islandTimeout));
            island.put("highlightColor", "#FF6900");
            island.put("bigIslandArea", big);
            island.put("smallIslandArea", small);

            JSONObject base = new JSONObject();
            base.put("type", 1);
            base.put("title", title);
            base.put("content", content);
            base.put("showDivider", true);

            JSONObject v2 = new JSONObject();
            v2.put("protocol", 1);
            v2.put("business", "islandpusher");
            v2.put("updatable", true);
            v2.put("enableFloat", false);
            v2.put("islandFirstFloat", true);
            v2.put("filterWhenNoPermission", false);     // 无权限时退化为普通通知
            v2.put("timeout", Math.max(1, timeout));     // 分钟
            v2.put("ticker", title);
            v2.put("aodTitle", title);
            v2.put("param_island", island);
            v2.put("baseInfo", base);

            JSONObject root = new JSONObject();
            root.put("param_v2", v2);
            String json = root.toString();
            if (json.getBytes("UTF-8").length > 3072) {
                // 官方限制 3072 字节，超了就不注入坏参数
                json = "";
            }

            Notification.Builder b = newBuilder(c)
                    .setContentTitle(title)
                    .setContentText(content)
                    .setSmallIcon(smallIcon)
                    .setOngoing(false)
                    .setAutoCancel(true);

            Bundle extras = new Bundle();
            if (!json.isEmpty()) extras.putString("miui.focus.param", json);
            Bundle pics = new Bundle();
            pics.putParcelable(picKey, Icon.createWithResource(c.getPackageName(), smallIcon));
            extras.putBundle("miui.focus.pics", pics);
            b.addExtras(extras);

            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, b.build());
        } catch (Throwable t) {
            Notification.Builder b = newBuilder(c)
                    .setContentTitle(title).setContentText(content)
                    .setSmallIcon(smallIcon);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, b.build());
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static Notification.Builder newBuilder(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return new Notification.Builder(c, CHANNEL_ID);
        }
        return new Notification.Builder(c);
    }

    public static void cancel(Context c, int id) {
        MediaIsland.cancel(c, id);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(id);
    }

    /** 系统是否支持岛。 */
    public static boolean isSupportIsland(Context c) {
        try {
            Class<?> clazz = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method m = clazz.getDeclaredMethod("getBoolean", String.class, boolean.class);
            Object o = m.invoke(null, "persist.sys.feature.island", false);
            return o instanceof Boolean && (Boolean) o;
        } catch (Exception e) {
            return false;
        }
    }

    /** 焦点协议版本：1=OS1 2=OS2 3=OS3+（超级岛）。 */
    public static int focusProtocol(Context c) {
        try {
            return android.provider.Settings.System.getInt(c.getContentResolver(),
                    "notification_focus_protocol", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 本应用焦点通知权限是否开启。 */
    public static boolean hasFocusPermission(Context c) {
        try {
            android.net.Uri uri = android.net.Uri.parse("content://miui.statusbar.notification.public");
            Bundle extras = new Bundle();
            extras.putString("package", c.getPackageName());
            Bundle r = c.getContentResolver().call(uri, "canShowFocus", null, extras);
            return r != null && r.getBoolean("canShowFocus", false);
        } catch (Exception e) {
            return false;
        }
    }

    /** 是否配置了小米开放平台 APP_ID（官方焦点通知模式必需）。 */
    public static boolean hasXmsAppId(Context c) {
        try {
            android.content.pm.ApplicationInfo ai = c.getPackageManager().getApplicationInfo(
                    c.getPackageName(), android.content.pm.PackageManager.GET_META_DATA);
            return ai.metaData != null && ai.metaData.getString("com.xiaomi.xms.APP_ID") != null;
        } catch (Exception e) {
            return false;
        }
    }
}
