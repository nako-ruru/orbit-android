package com.orbit; // 请务必修改为你自己的包名

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

import com.connect_screen.mirror.State;
import com.connect_screen.mirror.shizuku.ShizukuUtils;

public class KeepAliveService extends Service {
    private PowerManager.WakeLock wakeLock = null;
    @Override
    public void onCreate() {
        super.onCreate();

        // 1. 获取电源管理器
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);

        // 2. 创建 WakeLock
        // 标签 "Orbit:MyWakeLock" 方便你在调试时追踪是谁在耗电
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Orbit:MyWakeLock");

        // 3. 锁定！这时候即使关屏，CPU 也会为你转动
        // 建议加上超时或者在 onDestroy 中手动释放
        wakeLock.acquire();

        // 【关键】启动为前台服务（通知与其他前台服务共用一条，见 OrbitNotificationCenter）
        // 这一步能让你的 Go 协程在后台不被冷冻
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                    OrbitNotificationCenter.NOTIFICATION_ID,
                    OrbitNotificationCenter.build(this, "后台守护"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            );
        } else {
            startForeground(OrbitNotificationCenter.NOTIFICATION_ID,
                    OrbitNotificationCenter.build(this, "后台守护"));
        }

        OrbitApplication.test(this, "1");

        // Sunshine 服务端常驻启动：握手/控制端口与投屏授权解耦，
        // 否则授权一丢，端口就死，客户端连预检都过不去（死锁）。
        com.connect_screen.mirror.SunshineService.startSunshineServer(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Handler handler = new Handler();
        handler.post(() -> {
            if (ShizukuUtils.hasPermission() && State.userService == null) {
                State.log("try start shizuku user service");
                State.bindUserService();
            }
        });
        return START_STICKY; // 被杀后尝试自动拉起
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划掉任务时不停止保活服务：否则后台会彻底失联（连接请求进不来）。
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        // 4. 服务销毁时一定要记得释放，否则用户手机会一直耗电！
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            wakeLock = null;
        }
        stopForeground(STOP_FOREGROUND_DETACH);
        OrbitNotificationCenter.release(this, "后台守护");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}