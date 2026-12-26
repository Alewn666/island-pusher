package com.example.islandpush;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** OTA 客户端：检查版本、下载 APK、校验 SHA256、调起系统安装。全部同步方法，需在工作线程调用。 */
public final class OtaClient {

    public static final class Info {
        public int versionCode;
        public String versionName = "";
        public String filename = "";
        public String url = "";
        public String sha256 = "";
        public long size;
        public String notes = "";
    }

    public interface Progress {
        void onProgress(long done, long total);
    }

    private static String serverBase(Context c) {
        SharedPreferences sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        String u = sp.getString("server", "").trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    public static int currentVersionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    public static String currentVersionName(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** 查询服务端最新版本。返回 null 表示无更新或请求失败。 */
    public static Info check(Context c) {
        String base = serverBase(c);
        if (base.isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/api/device/ota/latest").openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject root = new JSONObject(sb.toString());
            JSONObject o = root.optJSONObject("latest");
            if (o == null) return null;
            Info info = new Info();
            info.versionCode = o.optInt("version_code", 0);
            info.versionName = o.optString("version_name", "");
            info.filename = o.optString("filename", "");
            info.url = o.optString("url", "");
            info.sha256 = o.optString("sha256", "");
            info.size = o.optLong("size", 0);
            info.notes = o.optString("notes", "");
            if (info.versionCode <= currentVersionCode(c) || info.url.isEmpty()) return null;
            if (info.filename.isEmpty()) info.filename = "update-" + info.versionCode + ".apk";
            return info;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 下载 APK 到 cache/ota/，校验 SHA256；成功后返回文件，失败返回 null。 */
    public static File download(Context c, Info info, Progress cb) {
        File dir = new File(c.getCacheDir(), "ota");
        if (!dir.exists()) dir.mkdirs();
        File dst = new File(dir, info.filename);
        // 已下载过且校验通过则直接复用
        if (dst.isFile() && !info.sha256.isEmpty() && info.sha256.equalsIgnoreCase(sha256(dst))) return dst;
        HttpURLConnection conn = null;
        File tmp = new File(dir, info.filename + ".part");
        try {
            conn = (HttpURLConnection) new URL(info.url).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != 200) return null;
            long total = conn.getContentLengthLong();
            if (total <= 0) total = info.size;
            try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16 * 1024];
                long done = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (cb != null) cb.onProgress(done, total);
                }
            }
            if (!info.sha256.isEmpty()) {
                String got = sha256(tmp);
                if (!info.sha256.equalsIgnoreCase(got)) {
                    tmp.delete();
                    return null;
                }
            }
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) return null;
            return dst;
        } catch (Exception e) {
            try { tmp.delete(); } catch (Throwable ignored) {}
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static boolean canInstall(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return c.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    /** 打开系统“允许安装未知应用”设置页。 */
    public static void openInstallPermission(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            i.setData(Uri.parse("package:" + c.getPackageName()));
            if (!(c instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_SECURITY_SETTINGS);
                if (!(c instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Throwable ignored) {}
        }
    }

    /** 调起系统安装器。 */
    public static boolean install(Context c, File apk) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(ApkProvider.uriFor(apk), ApkProvider.MIME_APK);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String sha256(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
