package com.orbit;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.connect_screen.mirror.R;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 全 app 共用一条前台服务通知。
 *
 * <p>同一个进程里的多个前台服务（守护 / VPN / 投屏）过去各自挂一条通知，
 * 用户会看到多条常驻通知。现在统一引用同一条：每个服务 startForeground 时
 * 用同一个 id，通知内容汇总当前活跃的服务；最后一个服务退出时才真正移除。</p>
 *
 * <p>用法：服务启动时 {@code startForeground(OrbitNotificationCenter.NOTIFICATION_ID,
 * OrbitNotificationCenter.build(this, "后台守护"), type...)}；销毁时
 * {@code stopForeground(STOP_FOREGROUND_DETACH) + OrbitNotificationCenter.release(this, "后台守护")}。</p>
 *
 * <p>只合并常驻后台服务（守护/VPN）。串流状态单独一条通知（SunshineService），不走这里。</p>
 */
public final class OrbitNotificationCenter {

    public static final int NOTIFICATION_ID = 100;
    private static final String CHANNEL_ID = "orbit_running";
    private static final Set<String> active = new LinkedHashSet<>();

    private OrbitNotificationCenter() {
    }

    /** 服务启动时调用：登记自己并返回要交给 startForeground 的通知。 */
    public static Notification build(Context context, String tag) {
        synchronized (active) {
            active.add(tag);
        }
        return buildFromState(context);
    }

    /**
     * 服务销毁时调用（先 stopForeground(STOP_FOREGROUND_DETACH)）。
     * 还有别的服务在跑就只刷新文案；最后一个退出时移除通知。
     */
    public static void release(Context context, String tag) {
        boolean last;
        synchronized (active) {
            active.remove(tag);
            last = active.isEmpty();
        }
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        if (last) {
            nm.cancel(NOTIFICATION_ID);
        } else {
            nm.notify(NOTIFICATION_ID, buildFromState(context));
        }
    }

    private static Notification buildFromState(Context context) {
        ensureChannel(context);
        // 固定一句：解释为什么常驻 + 对用户的价值。投屏状态由系统"屏幕共享中"指示表达，这里不重复
        return new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_orbit)
                .setContentTitle("orbit运行中")
                .setContentText("保持后台运行，电脑可随时连接")
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .build();
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "后台运行状态", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }
    }
}
