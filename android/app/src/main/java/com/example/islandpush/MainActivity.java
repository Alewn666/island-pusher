package com.example.islandpush;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_NOTIF = 100;
    private EditText edServer, edToken, edInterval;
    private TextView tvStatus, tvAbility, tvVersion;
    private Button btnUpdate;
    private Spinner spIslandMode;
    private ExecutorService worker = Executors.newSingleThreadExecutor();

    private OtaClient.Info pendingUpdate;   // 服务端检测到的新版本
    private File pendingApk;                // 已下载待安装的 APK
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        edServer = findViewById(R.id.edServer);
        edToken = findViewById(R.id.edToken);
        edInterval = findViewById(R.id.edInterval);
        tvStatus = findViewById(R.id.tvStatus);
        tvAbility = findViewById(R.id.tvAbility);
        tvVersion = findViewById(R.id.tvVersion);
        btnUpdate = findViewById(R.id.btnUpdate);
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        spIslandMode = findViewById(R.id.spIslandMode);
        spIslandMode.setSelection(IslandNotification.MODE_FOCUS.equals(
                sp.getString("island_mode", IslandNotification.MODE_MEDIA)) ? 1 : 0);
        spIslandMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                String v = pos == 1 ? IslandNotification.MODE_FOCUS : IslandNotification.MODE_MEDIA;
                getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("island_mode", v).apply();
                refreshAbility();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        String token = sp.getString("token", "");
        if (token.isEmpty()) {
            token = "dev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            sp.edit().putString("token", token).apply();
        }
        edServer.setText(sp.getString("server", "http://192.168.1.100:18080"));
        edToken.setText(token);
        edInterval.setText(String.valueOf(sp.getLong("interval", 30)));

        tvVersion.setText("当前版本 v" + OtaClient.currentVersionName(this)
                + "（" + OtaClient.currentVersionCode(this) + "）");
        refreshAbility();
        refreshStatus();

        findViewById(R.id.btnSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { save(); }
        });
        findViewById(R.id.btnTest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { testIsland(); }
        });
        findViewById(R.id.btnPerm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openNotificationSettings(); }
        });
        btnUpdate.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onUpdateClick(); }
        });

        askNotificationPermission();
        checkUpdate(false);
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                try {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshAbility();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAbility();
        refreshStatus();
        // 从“允许安装未知应用”页面返回后，若 APK 已下载好则继续安装
        if (pendingApk != null && pendingApk.isFile() && OtaClient.canInstall(this)) {
            File apk = pendingApk;
            pendingApk = null;
            installApk(apk);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
    }

    private void refreshAbility() {
        boolean island = IslandNotification.isSupportIsland(this);
        int ver = IslandNotification.focusProtocol(this);
        boolean perm = IslandNotification.hasFocusPermission(this);
        String s = "系统：Android " + Build.VERSION.RELEASE + " / " + Build.MODEL + "\n"
                + "岛能力： " + (IslandNotification.isSupportIsland(this) ? "✅ 支持" : "❌ 未检测到") + "\n"
                + "焦点协议： v" + ver + (ver >= 3 ? "（OS3+ 超级岛）" : "") + "\n"
                + "上岛方式： " + ("focus".equals(getSharedPreferences("cfg", MODE_PRIVATE)
                        .getString("island_mode", "media")) ? "官方焦点通知" : "媒体岛（推荐）") + "\n"
                + "焦点通知权限： " + (perm ? "✅ 已开启" : "❌ 未开启（点下方按钮开启）") + "\n"
                + "小米 APP_ID： " + (IslandNotification.hasXmsAppId(this)
                        ? "✅ 已配置" : "❌ 未配置（官方焦点通知模式会被系统拦截）");
        tvAbility.setText(s);
    }

    private void refreshStatus() {
        boolean running = PollService.isRunning();
        tvStatus.setText(running ? "● 服务运行中" : "○ 服务未运行");
        tvStatus.setTextColor(running ? 0xFF3FB950 : 0xFFE3B341);
    }

    // ---------------- OTA ----------------
    private void checkUpdate(final boolean userTriggered) {
        if (busy) return;
        if (userTriggered) {
            btnUpdate.setText("正在检查更新…");
            btnUpdate.setEnabled(false);
        }
        worker.execute(new Runnable() {
            @Override public void run() {
                final OtaClient.Info info = OtaClient.check(MainActivity.this);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        pendingUpdate = info;
                        btnUpdate.setEnabled(true);
                        if (info != null) {
                            btnUpdate.setText("发现新版本 v" + info.versionName + "，点击更新");
                            if (userTriggered) {
                                Toast.makeText(MainActivity.this,
                                        "发现新版本 v" + info.versionName + (info.notes.isEmpty() ? "" : "：" + info.notes),
                                        Toast.LENGTH_LONG).show();
                            }
                        } else {
                            btnUpdate.setText("检查更新");
                            if (userTriggered) {
                                Toast.makeText(MainActivity.this, "已是最新版本", Toast.LENGTH_SHORT).show();
                            }
                        }
                    }
                });
            }
        });
    }

    private void onUpdateClick() {
        if (busy) return;
        if (pendingUpdate == null) {
            checkUpdate(true);
            return;
        }
        startDownloadAndInstall(pendingUpdate);
    }

    private void startDownloadAndInstall(final OtaClient.Info info) {
        busy = true;
        btnUpdate.setEnabled(false);
        btnUpdate.setText("正在下载 v" + info.versionName + "…");
        worker.execute(new Runnable() {
            @Override public void run() {
                final File apk = OtaClient.download(MainActivity.this, info, new OtaClient.Progress() {
                    @Override public void onProgress(final long done, final long total) {
                        if (total <= 0) return;
                        final int pct = (int) Math.min(100, done * 100 / total);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                btnUpdate.setText("正在下载 v" + info.versionName + "… " + pct + "%");
                            }
                        });
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        busy = false;
                        btnUpdate.setEnabled(true);
                        if (isFinishing() || isDestroyed()) return;
                        if (apk == null) {
                            btnUpdate.setText("发现新版本 v" + info.versionName + "，点击更新");
                            Toast.makeText(MainActivity.this, "下载失败或校验未通过，请重试", Toast.LENGTH_LONG).show();
                            return;
                        }
                        btnUpdate.setText("正在安装 v" + info.versionName + "…");
                        if (!OtaClient.canInstall(MainActivity.this)) {
                            pendingApk = apk;
                            Toast.makeText(MainActivity.this, "请开启“允许安装未知应用”，返回后自动继续安装", Toast.LENGTH_LONG).show();
                            OtaClient.openInstallPermission(MainActivity.this);
                            return;
                        }
                        installApk(apk);
                    }
                });
            }
        });
    }

    private void installApk(File apk) {
        if (OtaClient.install(this, apk)) {
            Toast.makeText(this, "已调起系统安装器", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "无法调起安装器", Toast.LENGTH_SHORT).show();
        }
    }

    private void save() {
        String server = edServer.getText().toString().trim();
        String token = edToken.getText().toString().trim();
        long interval;
        try { interval = Long.parseLong(edInterval.getText().toString().trim()); }
        catch (Exception e) { interval = 30; }
        if (!server.startsWith("http://") && !server.startsWith("https://")) {
            Toast.makeText(this, "地址需以 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show();
            return;
        }
        if (token.length() < 6) {
            Toast.makeText(this, "token 至少 6 位", Toast.LENGTH_SHORT).show();
            return;
        }
        if (interval < 10) interval = 10;
        // 同步提交，保证服务启动时读到的是新配置
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("server", server)
                .putString("token", token)
                .putLong("interval", interval)
                .commit();

        askNotificationPermission();
        requestIgnoreBatteryOpt();

        boolean started = false;
        try {
            try { stopService(new Intent(this, PollService.class)); } catch (Throwable ignored) {}
            Intent i = new Intent(this, PollService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
            else startService(i);
            started = true;
        } catch (Throwable t) {
            Toast.makeText(this, "启动失败：" + t.getClass().getSimpleName() + " " + t.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
        if (started) Toast.makeText(this, "已保存，正在启动服务…", Toast.LENGTH_SHORT).show();
        tvStatus.postDelayed(new Runnable() {
            @Override public void run() { refreshStatus(); }
        }, 600);
        refreshStatus();
        checkUpdate(false);
    }

    private void requestIgnoreBatteryOpt() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void testIsland() {
        try {
            IslandNotification.show(this, 2999, "🏝️ 上岛测试",
                    "如果你看到这条以岛/焦点通知形式显示，说明配置成功。", 1, 30, R.drawable.ic_stat_island);
            Toast.makeText(this, "已发送测试消息", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "发送失败：" + t, Toast.LENGTH_SHORT).show();
        }
    }

    private void openNotificationSettings() {
        try {
            Intent i = new Intent();
            i.setAction("android.settings.APP_NOTIFICATION_SETTINGS");
            i.putExtra("android.provider.extra.APP_PACKAGE", getPackageName());
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
    }
}
