package com.connect_screen.mirror.job;

import android.os.Handler;
import android.os.Looper;
import android.app.AlertDialog;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Log;
import android.view.Surface;
import android.widget.EditText;
import android.widget.Toast;

import com.connect_screen.mirror.Pref;
import com.connect_screen.mirror.State;
import com.orbit.AndroidSunshineProvider;

// 代码拷贝自 v2025.122.141614
public class SunshineServer {
    public static String suppressPin;
    public static String pinCandidate;

    // 是否有一次 Moonlight 会话正在占用 Java 侧的虚拟显示器/音频等资源。
    // native 线程和主线程都会访问，使用 volatile 保证可见性。
    private static volatile boolean sessionActive = false;

    static {
        System.loadLibrary("sunshine");
    }

    public static native void start();

    public static native void setSunshineName(String sunshineName);
    public static native void setPkeyPath(String path);
    public static native void setCertPath(String path);
    public static native void setFileStatePath(String path);
    public static native void setHttpPort(int port);

    /** 读回协商端口（config::sunshine.port，唯一可信源；协商时写入，实际绑定时读取）。 */
    public static native int getHttpPort();

    // 添加新的回调方法，当需要 PIN 码时被 C++ 代码调用
    public static void onPinRequested() {
        // 使用 Handler 将回调切换到主线程
        new Handler(Looper.getMainLooper()).post(() -> {
            Context context = State.getContext();
            if (context == null) {
                return;
            }

            // pin 弹窗：优先依赖 inputPin 自动提交（实测无需人工，零前置）；
            // 若自动路径未命中，AlertDialog 仍会弹出供人工输入。
            // 不再前置 orbit——被连提示统一走 SessionNotice.show()。

            // 创建一个输入框
            final EditText input = new EditText(context);
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setText(pinCandidate);
            // 限制输入长度为4位
            InputFilter[] filters = new InputFilter[1];
            filters[0] = new InputFilter.LengthFilter(4);
            input.setFilters(filters);
            
            // 创建对话框
            if (suppressPin != null) {
                submitPin(suppressPin);
            } else {
                AlertDialog.Builder builder = new AlertDialog.Builder(context);
                builder.setTitle("请输入PIN码")
                        .setMessage("请输入4位数字PIN码")
                        .setView(input)
                        .setPositiveButton("确定", (dialog, which) -> {
                            String pin = input.getText().toString();
                            if (pin.length() == 4) {
                                // 这里添加处理PIN码的逻辑
                                // 例如：调用native方法将PIN码传递给C++代码
                                submitPin(pin);
                            } else {
                                Toast.makeText(context, "请输入4位数字PIN码", Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNegativeButton("取消", (dialog, which) -> dialog.cancel())
                        .show();
            }
        });
    }
    
    // 添加提交PIN码的native方法
    public static native void submitPin(String pin);
    
    
    // surface created by MediaCodec
    // width always > height, as it is a landscape mode

    public static void createVirtualDisplay(int width, int height, int frameRate, int packetDuration, Surface surface, boolean shouldMute) {
        suppressPin = null;
        sessionActive = true;
        Context context = State.getContext();
        Log.i("SunshineServer", "createVirtualDisplay " + width + "x" + height + " context=" + (context != null));
        if (context == null) {
            return;
        }

        // 建虚拟屏前显示被控提示（OVERLAY，orbit 保持后台不打断用户）
        SessionNotice.show();

        SunshineMouse.initialize(width, height);
        SunshineKeyboard.initialize();
        
        new Handler(Looper.getMainLooper()).post(() -> {
            State.startNewJob(new ProjectViaMoonlight(width, height, frameRate, packetDuration, surface, shouldMute));
        });
    }


    public static void stopVirtualDisplay() {
        if (!sessionActive) {
            Log.i("SunshineServer", "stopVirtualDisplay 被重复调用，忽略");
            return;
        }
        sessionActive = false;
        new Handler(Looper.getMainLooper()).post(() -> {
            // 如果在清理任务执行前客户端又发起了新的会话，则不要清掉新会话的状态
            if (sessionActive) {
                return;
            }
            StreamingSessionCleanup.cleanupMoonlightSession();
        });
    }

    public static void resizeVirtualDisplay(int width, int height, Surface surface) {
        Log.i("SunshineServer", "resizeVirtualDisplay " + width + "x" + height + " mirror=" + (State.mirrorVirtualDisplay != null));
        // 1. 动态重新初始化鼠标边界
        SunshineMouse.initialize(width, height);

        // 2. 切回主线程安全修改底层 VirtualDisplay 属性
        new Handler(Looper.getMainLooper()).post(() -> {
            Log.i("Finder", "resizeVirtualDisplay 触发，全新分辨率: " + width + "x" + height);

            if (State.mirrorVirtualDisplay != null) {
                // Android 官方标准热重构接口：
                // 调整虚拟画布的物理宽高尺寸，160 为标准的 DENSITY_MEDIUM (可根据项目实际替换)
                State.mirrorVirtualDisplay.resize(width, height, 160);

                // 将新分辨率下的 MediaCodec 编码输入源 Surface 替换给现有的虚拟显示器
                if (surface != null) {
                    State.mirrorVirtualDisplay.setSurface(surface);
                }
                State.log("虚拟显示器分辨率及输入 Surface 已就地平滑更新");
            } else {
                Log.e("Finder", "State.mirrorVirtualDisplay 为 null，热更新失败！");
            }
        });
    }

    // 添加新方法用于启动音频录制
    public static native void startAudioRecording(Object audioRecord, int framesPerPacket);

    // 停止 native 侧的音频读取线程（进程复用时必须调用，否则音频线程会一直活着）
    public static native void stopAudioRecording();

    public static native void enableH265();

    // 添加显示编码器错误的方法
    public static void showEncoderError(String errorMessage) {
        new Handler(Looper.getMainLooper()).post(() -> {
            Context context = State.getContext();
            if (context == null) {
                return;
            }
            
            new AlertDialog.Builder(context)
                .setTitle("无法配置编码器")
                .setMessage(errorMessage)
                .setPositiveButton("确定", (dialog, which) -> {
                    // 关闭对话框后停止虚拟显示
                    stopVirtualDisplay();
                })
                .setCancelable(false)
                .show();
        });
    }

    public static void onConnectScreenClientDiscovered(String connectScreenClient) {
        if (State.discoveredConnectScreenClients.contains(connectScreenClient)) {
            return;
        }
        State.discoveredConnectScreenClients.add(connectScreenClient);
    }

    public static void setConnectScreenServerUuid(String uuid) {
        State.serverUuid = uuid;
        if (!Pref.doNotAutoStartMoonlight) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (Pref.getAutoConnectClient() && !Pref.getSelectedClient().isEmpty()) {
                    ConnectToClient.connect((int)(Math.random() * 9000) + 1000);
                }
            }, 1000);
        }
    }

    public static native boolean exitServer();

    // stopServer: raise 全局 mail::shutdown —— native 的 nvhttp::start 与 rtpThread（RTSP）
    // 都监听该事件，raise 后 HTTP/HTTPS/RTSP 全部退出、端口释放。
    // 与 exitServer 的区别：exitServer 只 raise broadcast_shutdown（停视频会话），
    // nvhttp/RTSP 不监听它，端口不会释放——不能用于 stop/restart。
    public static native boolean stopServer();

    /**
     * 请求停止 sunshine：只 raise native shutdown（stopServer 立即返回），
     * nvhttp/RTSP 线程随后自行退出并释放端口。
     * "旧 start 返回后才能起新的"不在这等——由 {@link #startOnce()} 在新 start
     * 之前等待保证（等待放在依赖发生的地方）。
     */
    public static synchronized void stopSunshine() {
        stopServer();
        State.log("stopSunshine: 已请求停止（native 线程异步退出）");
    }

    // ===== native start 的唯一入口 =====
    // start() 阻塞到 shutdown（sunshine.cpp httpThread.join），并发进入会二次
    // ThreadPool::start → SIGABRT；这里保证同一时刻只有一个 start 在跑，且只在
    // "当前决策端口未监听"时启动——重协商竞态下迟到的启动方会自己退出。
    private static final Object startLock = new Object();

    /** 是否有正在进行的 Moonlight 会话（稳态判断：会话中占着延迟绑定 UDP 的是自己）。 */
    public static boolean isSessionActive() {
        return sessionActive;
    }

    // ===== startOnce 前置时序（重协商场景） =====
    // 状态机判定重协商 → stopSunshine() raise shutdown → 之后才发授权链；
    // 旧 start() 卡在 httpThread.join，收到 raise 才退出。
    // 授权链几百 ms~2s，与旧线程退出【并行】——链路到达时通常已退完。

    public static void startOnce() {
        // ① 无锁快路径：健康服务秒过（重复触发不排队、不等任何人）
        int probing = getHttpPort();
        if (AndroidSunshineProvider.isGroupListening(probing)) {
            State.log("startOnce: 端口 " + probing + " 已在监听，跳过");
            return;
        }
        startExclusive();
    }

    /**
     * 串行启动：锁横跨整个阻塞的 {@link #start()}——上一个 start() 返回（= 旧会话
     * 退场）才放行第二个调用者，锁本身同时承担互斥、等退场、单飞三件事。
     *
     * <p>必须锁在专用 {@link #startLock} 上：{@code stopSunshine} 是 static
     * synchronized（类锁），健康会话的 start 若持类锁数小时，重协商的 stop 会
     * 永远拿不到锁 → 死锁。</p>
     */
    private static void startExclusive() {
        synchronized (startLock) {
            // 锁内复查：拿到锁 = 上一场已结束，可能已被别人起好
            int port = getHttpPort();
            if (AndroidSunshineProvider.isGroupListening(port)) {
                State.log("startOnce: 端口 " + port + " 已在监听，跳过");
                return;
            }
            State.log("startOnce: native start on port " + port);
            try {
                start();   // 阻塞整场会话；锁随返回/异常自动释放
            } catch (Throwable e) {
                Log.e("SunshineServer", "startOnce: native start failed", e);
            }
        }
    }

    public static native void raiseResolutionChange(int width, int height);
}
