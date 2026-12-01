package com.orbit;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;

import com.connect_screen.mirror.State;
import com.connect_screen.mirror.job.SunshineServer;

import aar.StreamerProvider;

public class AndroidSunshineProvider implements StreamerProvider {
    private final Context context;

    public AndroidSunshineProvider(Context context) {
        this.context = context;
    }

    // 同步选定端口并写入 native config::sunshine.port，触发 SunshineService 启动，
    // 返回选定端口；调用者（Go）用 TestNetwork 等待端口真正可用。
    // 粘性：只探测一次，避免运行中重复探测拿到不同端口导致上报值≠绑定值。
    private static volatile int probedPort = 0;

    // 探测一个空闲的 sunshine base port：在整个可用端口空间真随机选 base，
    // 验证全套衍生端口 (TCP: base-5/base/base+21, UDP: base+9/+10/+11) 都可绑定。
    private static int findFreeBasePort() {
        final int MIN = 1029;   // base-5 >= 1024
        final int MAX = 65514;  // base+21 <= 65535
        java.util.Random rnd = new java.util.Random();
        for (int attempt = 0; attempt < 80; attempt++) {
            int randomBase = MIN + rnd.nextInt(MAX - MIN + 1);
            if (portsFree(randomBase)) {
                return randomBase;
            }
        }
        throw new IllegalStateException("no free sunshine base port");
    }

    private static boolean portsFree(int base) {
        int[] ports = {base - 5, base, base + 21, base + 9, base + 10, base + 11};
        for (int p : ports) {
            if (p < 1024 || p > 65535) {
                return false;
            }
        }
        for (int p : new int[]{base - 5, base, base + 21}) {
            try (java.net.ServerSocket s = new java.net.ServerSocket()) {
                s.setReuseAddress(true);
                s.bind(new java.net.InetSocketAddress(p));
            } catch (java.io.IOException e) {
                return false;
            }
        }
        for (int p : new int[]{base + 9, base + 10, base + 11}) {
            try {
                new java.net.DatagramSocket(p).close();
            } catch (java.io.IOException e) {
                return false;
            }
        }
        return true;
    }

    @Override
    public long start() {
        int cached = probedPort;
        if (cached == 0) {
            cached = findFreeBasePort();
            SunshineServer.setHttpPort(cached);
            probedPort = cached;
        }

        MediaProjection mediaProjection = State.getMediaProjection();
        if(mediaProjection == null) {
            Intent intent = new Intent(context, ProjectionPermissionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        }
        return cached;
    }

    @Override
    public boolean inputPin(String pin, String name) throws Exception {
        SunshineServer.submitPin(pin);
        return true;
    }

}
