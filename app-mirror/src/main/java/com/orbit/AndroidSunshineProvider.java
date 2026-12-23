package com.orbit;

import android.content.Context;
import android.content.Intent;

import com.connect_screen.mirror.State;
import com.connect_screen.mirror.SunshineService;
import com.connect_screen.mirror.job.SessionNotice;
import com.connect_screen.mirror.job.SunshineServer;

import aar.StreamerProvider;

public class AndroidSunshineProvider implements StreamerProvider {
    private final Context context;

    public AndroidSunshineProvider(Context context) {
        this.context = context;
    }

    // ===== 端口状态机（Android 侧整套协商逻辑，与 desktop Start() 三问同构）=====
    //   RUNNING   : 协商端口在监听 → 稳态复用（延迟绑定 UDP 被占则重协商）
    //   PENDING   : 端口已交出、还没监听（授权/native 启动在途）→ 复用在途端口，
    //               控制端 TestNetwork 并行等待，被控端不等
    //   HALF-DEAD : 交出超时仍未监听 → 先清场再重新协商
    // 端口的唯一可信源是 native config::sunshine.port（协商时 setHttpPort 写入、
    // startOnce/network.cpp 实际绑定时读取），本类只读不缓存；handedAt 仅是
    // "何时交出"的时序戳（区分 PENDING/HALF-DEAD），不是端口数据。
    // service 直接读 config 启动（本机镜像首次走默认 47989，与 4ffc5a1 一致）；
    // 换端口的决定权只在本状态机手里。失败恢复不靠看门狗：每次连接重跑 start()。
    /** 最近一次端口决策的时刻（0=本进程从未协商过），区分 PENDING / HALF-DEAD。 */
    private static volatile long handedAt = 0L;
    /** PENDING 窗口：Shizuku 自动确认 + service 冷启 + native bind 通常几秒内完成。 */
    private static final long PENDING_MS = 15_000;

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
        // 严格探测（不设 SO_REUSEADDR）：与 native RTSP/HTTP 的 bind 标准一致。
        // 若用 reuse 探测，TIME_WAIT/被占端口会误判为空闲，native 随后 bind
        // 失败（"Couldn't bind RTSP ... Already open"）。
        for (int p : new int[]{base - 5, base, base + 21}) {
            try (java.net.ServerSocket s = new java.net.ServerSocket()) {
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

    /** 延迟绑定的 UDP 衍生端口（视频/控制/音频，会话时才绑）是否空闲——稳态判断用。 */
    private static boolean udpPortsFree(int base) {
        for (int p : new int[]{base + 9, base + 10, base + 11}) {
            if (p < 1024 || p > 65535) {
                return false;
            }
            try {
                new java.net.DatagramSocket(p).close();
            } catch (java.io.IOException e) {
                return false;
            }
        }
        return true;
    }

    /** 端口组的三个 TCP（https base-5 / http base / RTSP base+21）是否都在监听。 */
    public static boolean isGroupListening(int base) {
        if (base <= 0) {
            return false;
        }
        return isTcpListening(base - 5) && isTcpListening(base) && isTcpListening(base + 21);
    }

    private static boolean isTcpListening(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** 协商端口：随机探测空闲端口组并写入 native config（对可信源的唯一写点）。 */
    private static synchronized int negotiateFreshPort() {
        int p = findFreeBasePort();
        // pin timeout 根因：setHttpPort 必须在 native start 之前——协商点先写 config，
        // 后续授权链 → startOnce → native 只读它来 bind
        SunshineServer.setHttpPort(p);
        handedAt = System.currentTimeMillis();
        State.log("negotiateFreshPort: 端口组 base=" + p);
        return p;
    }

    /** 状态机三选一（按动作命名，取代"四态"诊断名）：复用 / 等待 / 重建。 */
    private enum Decision { REUSE, WAIT, REBUILD }

    /**
     * 问一次现实（config 端口 + 监听探测 + 决策时间），三选一。
     * 三条契约决定它不可再简化：上报值=绑定值、重试不得掐死在途启动、每连刷新投屏授权。
     */
    private static Decision decide(int cur) {
        if (isGroupListening(cur)) {
            // 在监听：健康（延迟绑定 UDP 没被占，或会话中占着的是自己）→ 复用；否则挪窝
            if (SunshineServer.isSessionActive() || udpPortsFree(cur)) {
                return Decision.REUSE;
            }
            State.log("start: RUNNING 但延迟绑定 UDP 端口被占，重新协商（原 " + cur + "）");
            return Decision.REBUILD;
        }
        if (handedAt > 0) {
            if (System.currentTimeMillis() - handedAt < PENDING_MS) {
                return Decision.WAIT;   // 刚决策、链路在飞：等它兑现，别重发链
            }
            State.log("start: HALF-DEAD，端口 " + cur + " 超时未监听，重新协商");
            return Decision.REBUILD;
        }
        return Decision.REBUILD;        // IDLE：从没决策过
    }

    @Override
    public long start() {
        // 被控提示（OVERLAY，带忽略/断开按钮，不抢前台输入）
        SessionNotice.show();
        synchronized (AndroidSunshineProvider.class) {
            // 单一可信源：native config（协商时写入；从未协商过 = 默认 47989）
            int cur = SunshineServer.getHttpPort();
            Decision d = decide(cur);

            if (d == Decision.REUSE) {
                // 已在监听且健康：复用端口，发链刷新投屏授权
                State.log("start: RUNNING，复用已监听端口 " + cur);
                launchChain();
                return cur;
            }
            if (d == Decision.WAIT) {
                // 刚决策（<15s）且链路在途：原端口干等——不重发链、不换端口，
                // 等待由控制端 TestNetwork 并行做
                State.log("start: PENDING，复用在途端口 " + cur + "（授权/启动并行中）");
                return cur;
            }

            // REBUILD：从未决策 / 决策超时未兑现 / UDP 被占 → 拆干净重建（唯一协商点）
            final int p = negotiateFreshPort();
            State.log("start: 协商端口 " + p);
            // stop 只 raise、stopService 拆壳，均瞬时返回；授权链只提交——三者并行，
            // "授权成功 且 旧的已完全退出"的汇合点在 startOnce
            SunshineServer.stopSunshine();
            context.stopService(new Intent(context, SunshineService.class));
            launchChain();
            return p;   // 上报值 = 绑定值
        }
    }

    /** 拉起授权链。端口不走 Intent——service 直接读 native config（唯一可信源）。 */
    private void launchChain() {
     // 启动策略（Shizuku/前台/通知）统一收在 requestProjection 里，避免两处逻辑不一致。
        ProjectionPermissionActivity.requestProjection(context);
    }

    @Override
    public boolean inputPin(String pin, String name) throws Exception {
        SunshineServer.submitPin(pin);
        return true;
    }

}
