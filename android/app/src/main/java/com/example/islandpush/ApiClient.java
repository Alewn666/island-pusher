package com.example.islandpush;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 与服务端 HTTP 通信：注册设备、拉取消息、ACK。全部同步调用，放在工作线程。 */
public final class ApiClient {

    public static final class Msg {
        public int id;
        public int taskId;
        public String title;
        public String content;
        public String icon;
        public int timeout;
        public int islandTimeout;
        public String taskName;
    }

    public static final class Result {
        public List<Msg> messages = new ArrayList<>();
        public boolean ok;
        public String error;
    }

    private static String base(Context c) {
        SharedPreferences sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        String u = sp.getString("server", "http://192.168.1.100:18080").trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static String token(Context c) {
        return c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("token", "").trim();
    }

    private static String request(String url, String method, String body, String token, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            if (token != null && !token.isEmpty()) conn.setRequestProperty("X-Device-Token", token);
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                OutputStream os = conn.getOutputStream();
                os.write(bytes); os.flush(); os.close();
            }
            int code = conn.getResponseCode();
            java.io.InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 注册设备，上报岛能力。 */
    public static boolean register(Context c) {
        String tok = token(c);
        if (tok.isEmpty()) return false;
        try {
            JSONObject d = new JSONObject();
            d.put("token", tok);
            d.put("name", android.os.Build.MODEL);
            d.put("model", android.os.Build.BRAND + " " + android.os.Build.MODEL
                    + " Android " + android.os.Build.VERSION.RELEASE);
            d.put("island", IslandNotification.isSupportIsland(c) ? 1 : 0);
            d.put("focus_ver", IslandNotification.focusProtocol(c));
            String r = request(base(c) + "/api/device/register", "POST", d.toString(), null, 8000);
            if (r == null) return false;
            return new JSONObject(r).optBoolean("ok", false);
        } catch (Exception e) {
            return false;
        }
    }

    /** 拉取待投递消息。 */
    public static Result pull(Context c) {
        Result res = new Result();
        String r = request(base(c) + "/api/device/pull", "GET", null, token(c), 8000);
        if (r == null) { res.error = "无法连接服务端"; return res; }
        try {
            JSONObject j = new JSONObject(r);
            res.ok = j.optBoolean("ok", false);
            JSONArray arr = j.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Msg m = new Msg();
                    m.id = o.optInt("id");
                    m.taskId = o.optInt("task_id");
                    m.title = o.optString("title", "");
                    m.content = o.optString("content", "");
                    m.icon = o.optString("icon", "");
                    m.timeout = o.optInt("timeout", 60);
                    m.islandTimeout = o.optInt("island_timeout", 60);
                    m.taskName = o.optString("task_name", "");
                    res.messages.add(m);
                }
            }
        } catch (Exception e) {
            res.error = "解析失败: " + e.getMessage();
        }
        return res;
    }

    /** 确认收到。 */
    public static void ack(Context c, List<Integer> ids) {
        if (ids.isEmpty()) return;
        try {
            JSONArray a = new JSONArray();
            for (int id : ids) a.put(id);
            JSONObject d = new JSONObject(); d.put("ids", a);
            request(base(c) + "/api/device/ack", "POST", d.toString(), token(c), 8000);
        } catch (Exception ignored) {
        }
    }
}
