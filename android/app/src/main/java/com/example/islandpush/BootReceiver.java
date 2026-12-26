package com.example.islandpush;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String a = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                    || "android.intent.action.MY_PACKAGE_REPLACED".equals(a)
                    || Intent.ACTION_PACKAGE_REPLACED.equals(a)) {
                SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                if (!sp.getBoolean("service_on", false)) return;
                Intent i = new Intent(context, PollService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i);
                else context.startService(i);
            }
        } catch (Throwable ignored) {
            // 系统限制后台启动时静默失败，不影响设备
        }
    }
}
