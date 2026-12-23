package com.orbit;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;

import androidx.annotation.NonNull;

import com.connect_screen.mirror.job.ExitAll;
import com.connect_screen.mirror.job.SunshineServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.pivovarit.function.ThrowingRunnable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

import aar.Aar;
import aar.PrivNetworkProvider;
import fi.iki.elonen.NanoHTTPD;

public class OrbitApplication  extends Application {

    private boolean isInitialized;
    public static Reference<Activity> activity;
    /** 最近一次 resumed 的 Activity（stopped/destroyed 时清空），用于判断 App 是否在前台。 */
    private static volatile Activity visibleActivity;
    private static AndroidClipboardProvider clipboardProvider;

    /** App 当前是否有处于前台（resumed）的 Activity。 */
    public static boolean hasVisibleActivity() {
        return visibleActivity != null;
    }

    @Override
    public void onCreate() {
        Log.i("LIFECYCLE", "OrbitApplication.onCreate");
        super.onCreate();
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                OrbitApplication.activity = new WeakReference<>(activity);
                Log.i("OrbitApplication", "onActivityCreated: " + activity);
                if (!isInitialized) {
                    isInitialized = true;
                }
            }

            @Override
            public void onActivityStarted(@NonNull Activity activity) {
                Log.i("OrbitApplication", "onActivityStarted: " + activity);
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
                Log.i("OrbitApplication", "onActivityResumed: " + activity);
                visibleActivity = activity;
            }

            @Override
            public void onActivityPaused(@NonNull Activity activity) {
                Log.i("OrbitApplication", "onActivityPaused: " + activity);
            }

            @Override
            public void onActivityStopped(@NonNull Activity activity) {
                Log.i("OrbitApplication", "onActivityStopped: " + activity);
                if (visibleActivity == activity) {
                    visibleActivity = null;
                }
            }

            @Override
            public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle bundle) {
                Log.i("OrbitApplication", "onActivitySaveInstanceState: " + activity);
            }

            @Override
            public void onActivityDestroyed(@NonNull Activity activity) {
                Log.i("OrbitApplication", "onActivityDestroyed: " + activity);
                if (visibleActivity == activity) {
                    visibleActivity = null;
                }
            }
        });


        // 给 State.getContext() 一个进程级兜底（后台、无 Activity、无 SunshineService 时）
        com.connect_screen.mirror.State.setAppContext(this);

        // 1. 注册驱动 (驱动持有 ApplicationContext 是安全的)
        Aar.registerWebViewDriver(new AndroidWebViewProvider(this));
        Aar.registerSunshineProvider(new AndroidSunshineProvider(this));
        Aar.registerDeviceInfoProvider(new AndroidDeviceInfoProvider(this));
        Aar.registerFSProvider(new AndroidWebdavProvider(this));
        Aar.registerPathProvider(new AndroidPathProvider(this));
        Aar.registerFileTransferProvider(new AndroidFileTransferProvider(this));
        Aar.registerStreamerProvider(new AndroidStreamerProvider(this));
        Aar.registerDisplayTopologyProvider(new AndroidDisplayTopologyProvider(this));
        Aar.registerClipboardProvider(clipboardProvider = new AndroidClipboardProvider(this));
        Aar.registerFileLauncherProvider(new AndroidFileLauncherProvider(this));
        startKeepAliveService();
    }

    /**
     * 转屏上报分辨率的等比缩放：客户端（Moonlight/19 的 VAAPI）解码器实测上限 2048，
     * 且建连时请求的流就是 864x1920（长边 1920）。手机物理分辨率（如 3200x1440）
     * 直接上报会让客户端解码失败 → 黑屏 + 无限 IDR 风暴。
     * 两边乘同一个系数等比缩（保比例），长边压到 ≤1920，再向下 16 对齐（编码器要求）。
     *
     * @return {width, height}
     */
    private static int[] scaledToClientLimit(int w, int h) {
        int longSide = Math.max(w, h);
        if (longSide > 1920) {
            float scale = 1920f / longSide;
            w = Math.round(w * scale);
            h = Math.round(h * scale);
        }
        // 16 对齐（向下取整，且不把边长对到 0）
        w = Math.max(16, w / 16 * 16);
        h = Math.max(16, h / 16 * 16);
        return new int[]{w, h};
    }

    public static void test(Context context, String id) {        clipboardProvider.watch0();
        Aar.registerTunProvider(ExceptionProxyUtils.wrapWithStackMessageException(PrivNetworkProvider.class, new AndroidPrivNetworkProvider(context)));

        new Thread(ThrowingRunnable.sneaky(() -> {
            NanoHTTPD httpd = new NanoHTTPD(59723) {
                @Override
                public Response serve(IHTTPSession session) {
                    // 获取 URL 路径，例如 /trigger
                    String uri = session.getUri();
                    if ("/api/terminate".equalsIgnoreCase(uri) && session.getMethod() == Method.POST) {
                        ExitAll.execute(context, true);
                        return NanoHTTPD.newFixedLengthResponse(  Response.Status.NO_CONTENT,   "text/plain","")  ;
                    } else if(uri.toLowerCase().startsWith("/api/orientation/") && session.getMethod() == Method.POST) {
                        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
                        Display defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY);
                        android.graphics.Point size = new android.graphics.Point();
                        defaultDisplay.getRealSize(size);
                        String orientation = uri.substring("/api/orientation/".length());
                        int[] target;
                        // 语义：横竖屏 = "客户端想用什么姿势看"，不是"命令手机旋转"。
                        // 手机当前横竖无关紧要（getRealSize 只取屏幕长宽比），
                        // 画布方向完全由请求决定：LANDSCAPE 恒横、PORTRAIT 恒竖。
                        boolean wantLandscape = "LANDSCAPE".equalsIgnoreCase(orientation);
                        boolean wantPortrait = "PORTRAIT".equalsIgnoreCase(orientation);
                        if (!wantLandscape && !wantPortrait) {
                            return NanoHTTPD.newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "");
                        }
                        int longSide = Math.max(size.x, size.y);
                        int shortSide = Math.min(size.x, size.y);
                        target = scaledToClientLimit(
                                wantLandscape ? longSide : shortSide,
                                wantLandscape ? shortSide : longSide);
                        Log.i("OrbitApplication", "orientation " + orientation + " 上报 " + target[0] + "x" + target[1]
                                + "（手机物理 " + size.x + "x" + size.y + "，客户端解码上限 1920）");
                        SunshineServer.raiseResolutionChange(target[0], target[1]);
                        return NanoHTTPD.newFixedLengthResponse(  Response.Status.NO_CONTENT,   "text/plain","")  ;
                    }
                    return NanoHTTPD.newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "");
                }
            };
            httpd.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            Log.d("TestServer", "Server 已启动，监听端口 9723");

            File writableDir = new File(context.getFilesDir(), "streamer/static");
            if (writableDir.exists()) {
                writableDir.delete();
            }
            AssetsUtils.copyAssetsFolder(context, "streamer/static", writableDir);
        })).start();

        // 2. 在子线程中启动 Go 逻辑，避免阻塞主线程（UI 线程）
        new Thread(ThrowingRunnable.sneaky(() -> {
            Map<String, Object> requireModified = new HashMap<>();
            String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
            requireModified.put("streamer.path", new File(nativeLibraryDir, "libweb-server.so").getAbsoluteFile());
            requireModified.put("streamer.workspace", new File(context.getFilesDir(), "streamer").getAbsoluteFile());
            requireModified.put("npc.path", new File(nativeLibraryDir, "libnpc.so").getAbsoluteFile());
            // 读取配置文件
            InputStream is = context.getAssets().open("daemon.yml");
            byte[] data = OrbitApplication.updateConfig(is, requireModified);
            is.close();
            Log.i("OrbitApplication", "Aar.runDaemon(data)");
            Aar.runDaemon(data);
        })).start();
    }

    private void startKeepAliveService() {
        Intent serviceIntent = new Intent(this, KeepAliveService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
    }

    /**
     * 修改任意层次的配置
     * @param in 输入流（可以是 JSON 或 YAML）
     * @param values 修改项，key 支持点号分隔层级，如 "server.port"
     * @return 修改后的 YAML 字符串
     */
    public static byte[] updateConfig(InputStream in, Map<String, Object> values) throws IOException {
        ObjectMapper yamlMapper = new YAMLMapper();

        // 1. 解析为 JsonNode 树
        JsonNode root = yamlMapper.readTree(in);

        // 2. 遍历 values 进行批量修改
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            updateHierarchicalValue(yamlMapper, root, entry.getKey(), entry.getValue());
        }

        // 3. 写回字符串
        return yamlMapper.writeValueAsBytes(root);
    }

    /**
     * 递归或循环查找并修改节点
     */
    private static void updateHierarchicalValue(ObjectMapper yamlMapper, JsonNode root, String path, Object newValue) {
        String[] keys = path.split("\\.");
        JsonNode currentNode = root;

        // 遍历路径，直到找到最后一个 key 的父节点
        for (int i = 0; i < keys.length - 1; i++) {
            // 检查当前节点
            currentNode = currentNode.path(keys[i]);

            // 如果当前节点是 MissingNode 或者 不是 ObjectNode 类型，就创建新的 ObjectNode
            if (currentNode.isMissingNode()) {
                ObjectNode newObjectNode = yamlMapper.createObjectNode();
                ((ObjectNode) root).set(keys[i], newObjectNode);  // 在父节点上设置新节点
                currentNode = newObjectNode;  // 更新 currentNode 为新创建的节点
            } else if (!currentNode.isObject()) {
                // 如果当前节点存在但不是 ObjectNode 类型，则抛出异常
                throw new RuntimeException("路径节点不是对象结构: " + keys[i]);
            }
        }

        // 找到最后一个节点所在的 ObjectNode
        if (currentNode instanceof ObjectNode) {
            ObjectNode parentNode = (ObjectNode) currentNode;
            String lastKey = keys[keys.length - 1];

            // 使用 valueToTree 自动处理各种数据类型 (String, Integer, Boolean, List, Map 等)
            parentNode.set(lastKey, yamlMapper.valueToTree(newValue));
        } else {
            // 如果最后的节点不是 ObjectNode，则抛出异常
            throw new RuntimeException("路径的最后一个节点不是对象结构: " + keys[keys.length - 1]);
        }
    }
}