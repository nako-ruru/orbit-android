package com.connect_screen.mirror;

import static android.app.Activity.RESULT_OK;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.media.MediaCodecInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;

import com.connect_screen.mirror.job.MirrorDisplayMonitor;
import com.connect_screen.mirror.job.MirrorDisplaylinkMonitor;
import com.connect_screen.mirror.job.SunshineServer;
import com.connect_screen.mirror.shizuku.PermissionManager;
import com.connect_screen.mirror.shizuku.ShizukuUtils;
import com.orbit.CertificateGenerator;

import org.bouncycastle.operator.OperatorCreationException;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.security.InvalidAlgorithmParameterException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class SunshineService extends Service {
    public static final String ACTION_USB_PERMISSION = "com.connect_screen.mirror.USB_PERMISSION";
    public static SunshineService instance;
    private static final String TAG = "SunshineService";

    private final BroadcastReceiver usbPermissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            android.util.Log.d("SunshineService", "received action: " + intent.getAction());
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                State.resumeJob();
            }
        }
    };

    private int currentTimeout;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        // 串流状态不单独发通知：前台保护挂到全 app 唯一的共享通知上（见 OrbitNotificationCenter），
        // "屏幕共享中"由系统指示，无需我们重复表达
        startForeground(com.orbit.OrbitNotificationCenter.NOTIFICATION_ID,
                com.orbit.OrbitNotificationCenter.build(this, "投屏"));
    }

    @Override
    public void onDestroy() {
        instance = null;
        releaseWakeLock();
        try {
            unregisterReceiver(usbPermissionReceiver);
        } catch (Exception e) {
            // ignore
        }
        State.unbindUserService();
        stopForeground(STOP_FOREGROUND_DETACH);
        com.orbit.OrbitNotificationCenter.release(this, "投屏");
        super.onDestroy();
    }

    public void releaseWakeLock() {
        if (currentTimeout > 0) {
            Settings.System.putInt(this.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, currentTimeout);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.hasExtra("data")) {
            MediaProjectionManager mediaProjectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            Intent data = intent.getParcelableExtra("data");
            State.setMediaProjection(mediaProjectionManager.getMediaProjection(RESULT_OK, data));
            State.getMediaProjection().registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    super.onStop();
                    State.log("MediaProjection onStop 回调");
                }
            }, null);
            State.resumeJob();
        } else {
            State.log("SunshineService 收到错误的授权数据");
            State.resumeJob();
        }
        // onDestroy 会 unbindUserService（重协商的 stopService 会让它常规化）——
        // 每次 service 启动把它接回去，与 KeepAlive 的 bind 配对；
        // 接好之前到达的剪贴板事件由 AndroidClipboardProvider 的 null 守卫兜底
        if (ShizukuUtils.hasPermission() && State.userService == null) {
            State.log("try start shizuku user service (rebind)");
            State.bindUserService();
        }
        if (Pref.getPreventAutoLock()) {
            preventAutoLock();
        }
        // Sunshine 服务端常驻在 KeepAliveService 里启动（不依赖投屏授权），
        // 这里只兜底确保它已启动。
        startSunshineServer(this);

        // 注册 USB 权限广播接收器
        IntentFilter permissionFilter = new IntentFilter(ACTION_USB_PERMISSION);
        registerReceiver(usbPermissionReceiver, permissionFilter, null, null, Context.RECEIVER_EXPORTED);

        // 监听显示器变化
        DisplayManager displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        MirrorDisplayMonitor.init(displayManager);
        MirrorDisplaylinkMonitor.init(this);
        State.refreshMainActivity();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.i("SunshineService", "检测到划掉卡片，主动自杀");

        // 1. 脱离前台（DETACH：只解除本服务的前台绑定，不撤销共享通知，onDestroy 里 release）
        stopForeground(STOP_FOREGROUND_DETACH);

        // 2. 停止服务自身
        stopSelf();

        super.onTaskRemoved(rootIntent);
    }


    private void preventAutoLock() {
        if (!ShizukuUtils.hasPermission()) {
            return;
        }
        if (PermissionManager.grant("android.permission.WRITE_SECURE_SETTINGS")) {
            // 读取当前的屏幕超时设置
            currentTimeout = Settings.System.getInt(this.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, 0);
            Log.i("SunshineService", "当前屏幕超时设置: " + currentTimeout + "ms");
            if (currentTimeout >= 4 * 60 * 60 * 1000) {
                currentTimeout = 15 * 1000;
            }
            Settings.System.putInt(this.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, 4 * 60 * 60 * 1000);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * 启动常驻的 Sunshine 服务端（握手/控制/视频服务均在这里，不依赖 MediaProjection）。
     * 由 KeepAliveService 在 app 启动时调用；SunshineService 里再调用只是兜底。
     * 投屏授权只用于创建虚拟屏，不再决定服务端端口是否监听。
     */
    public static void startSunshineServer(Context context) {
        String sunshineName = Build.MANUFACTURER + "-" + Build.MODEL;
        SunshineServer.setSunshineName(sunshineName);
        probeH265();

        new Thread(() -> {
            try {
                SunshineServer.setFileStatePath(context.getFilesDir().getAbsolutePath() + "/sunshine_state.json");
                writeCertAndKey(context);
                Log.i("SunshineService", "startSunshineServer: 2");
                new Thread(() -> {
                    try {
                        SunshineServer.startOnce();
                        Log.i("SunshineService", "startSunshineServer: 3");
                    } catch (Throwable e) {
                        Log.e("SunshineService", "sunshine server thread quit", e);
                    }
                }).start();
            } catch (Exception e) {
                Log.e("SunshineService", "初始化网络服务失败", e);
            }
        }).start();
    }

    private static boolean probeH265() {
        try {
            // 检查设备是否支持 H.265/HEVC 编码
            android.media.MediaCodecList codecList = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo codecInfo : codecList.getCodecInfos()) {
                if (!codecInfo.isHardwareAccelerated()) {
                    continue;
                }
                if (!codecInfo.isEncoder()) {
                    continue;
                }
                if (!isSupported(codecInfo, "video/hevc")) {
                    continue;
                }
                SunshineServer.enableH265();
                return true;
            }
            State.log("设备不支持 H.265/HEVC 编码");
            return false;
        } catch (Exception e) {
            State.log("检查 H.265 编码支持时出错: " + e.getMessage());
            return false;
        }
    }

    private static boolean isSupported(MediaCodecInfo codecInfo, String mime) {
        String[] types = codecInfo.getSupportedTypes();
        for (String type : types) {
            if (type.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }

    public static Set<String> getAllWifiIpAddresses(Context context) {
        Set<String> ipAddresses = new HashSet<>();

        // 获取WiFi IP地址
        WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null && wifiManager.isWifiEnabled()) {
            int ipAddress = wifiManager.getConnectionInfo().getIpAddress();
            if (ipAddress != 0) {
                // Convert little-endian to big-endian if needed
                byte[] bytes = new byte[4];
                bytes[0] = (byte) (ipAddress & 0xFF);
                bytes[1] = (byte) ((ipAddress >> 8) & 0xFF);
                bytes[2] = (byte) ((ipAddress >> 16) & 0xFF);
                bytes[3] = (byte) ((ipAddress >> 24) & 0xFF);

                try {
                    String ip = InetAddress.getByAddress(bytes).getHostAddress();
                    ipAddresses.add(ip);
                } catch (UnknownHostException e) {
                    Log.e(TAG, "获取WiFi IP地址失败", e);
                }
            }
        }

        // 获取所有网络接口的IP地址
        try {
            Enumeration<NetworkInterface> networkInterfaces = NetworkInterface.getNetworkInterfaces();
            while (networkInterfaces.hasMoreElements()) {
                NetworkInterface ni = networkInterfaces.nextElement();
                if (ni.isUp() && !ni.isLoopback()) {
                    List<InterfaceAddress> interfaceAddresses = ni.getInterfaceAddresses();
                    for (InterfaceAddress interfaceAddress : interfaceAddresses) {
                        if (interfaceAddress.getAddress() != null) {
                            String ip = interfaceAddress.getAddress().getHostAddress();
                            if (ip != null && ip.startsWith("192.168")) {
                                ipAddresses.add(ip);
                            }
                        }
                    }
                }
            }
        } catch (SocketException e) {
            Log.e(TAG, "获取网络接口IP地址失败", e);
        }

        return ipAddresses;
    }

    public static void writeCertAndKey(Context context) throws CertificateException, NoSuchAlgorithmException, IOException, OperatorCreationException, InvalidAlgorithmParameterException {
        String absolutePath = context.getFilesDir().getAbsolutePath();
        File certFile = new File(absolutePath, "cacert.pem");
        File keyFile = new File(absolutePath, "cakey.pem");

        boolean needsGeneration = false;

        // 1. 首先判断文件是否存在
        if (!certFile.exists() || !keyFile.exists()) {
            needsGeneration = true;
        } else {
            try {
                // 1. 校验公钥 (证书)
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                cf.generateCertificate(new FileInputStream(certFile));

                // 2. 深度校验私钥 (PKCS#8 格式校验)
                String keyContent = new String(Files.readAllBytes(keyFile.toPath()));

                // 清理 PEM 标签和换行符，提取纯 Base64 字符串
                String privateKeyPEM = keyContent
                        .replace("-----BEGIN PRIVATE KEY-----", "")
                        .replace("-----END PRIVATE KEY-----", "")
                        .replace("-----BEGIN RSA PRIVATE KEY-----", "") // 兼容 RSA 格式
                        .replace("-----END RSA PRIVATE KEY-----", "")
                        .replaceAll("\\s+", ""); // 移除所有空白符

                byte[] encoded = Base64.decode(privateKeyPEM, Base64.DEFAULT);

                // 尝试用 PKCS8 规范解析 (这是 generateSelfSignedCertificate 常用的输出格式)
                PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(encoded);
                KeyFactory kf = KeyFactory.getInstance("RSA"); // 如果你用的是 EC，这里换成 "EC"
                kf.generatePrivate(keySpec); // 如果格式错误或数据损坏，这里会抛出 InvalidKeySpecException

            } catch (Exception e) {
                Log.e("CertCheck", "证书或私钥非法，准备重新生成: " + e.getMessage());
                needsGeneration = true;
            }
        }

        // 3. 如果不存在或不合法，重新生成
        if (needsGeneration) {
            CertificateGenerator.generateSelfSignedCertificate(
                    certFile.getAbsolutePath(),
                    keyFile.getAbsolutePath()
            );
        }

        // 最后设置路径
        SunshineServer.setCertPath(certFile.getAbsolutePath());
        SunshineServer.setPkeyPath(keyFile.getAbsolutePath());
    }
}