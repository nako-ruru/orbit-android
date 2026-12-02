package com.connect_screen.mirror.job;

import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.opengl.EGLSurface;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;

import android.opengl.EGL14;
import android.opengl.EGLDisplay;
import android.opengl.GLES20;

import com.connect_screen.mirror.FloatingButtonService;
import com.connect_screen.mirror.Pref;
import com.connect_screen.mirror.State;
import com.connect_screen.mirror.SunshineService;

public class AutoRotateAndScaleForMoonlight {

    private static AutoRotateAndScaleForMoonlight instance;
    private final VirtualDisplayArgs virtualDisplayArgs;
    private int portraitInputTextureId = -1;
    private SurfaceTexture portraitInputSurfaceTexture = null;
    private Surface portraitInputSurface = null;
    private Handler renderHandler;
    private HandlerThread renderThread;

    private EGLDisplay eglDisplay;
    private android.opengl.EGLSurface eglOutputSurface;
    private android.opengl.EGLContext eglContext;
    private android.opengl.EGLConfig eglConfig;
    private PortraitRenderer portraitRenderer;

    private int landscapeInputTextureId = -1;
    private SurfaceTexture landscapeInputSurfaceTexture = null;
    private Surface landscapeInputSurface = null;
    private LandscapeRenderer landscapeRenderer;

    private boolean autoRotate;
    private boolean autoScale;
    private OrientationChangeCallback orientationChangeCallback;
    private boolean isLandscape;

    public AutoRotateAndScaleForMoonlight(VirtualDisplayArgs virtualDisplayArgs) {
        this.virtualDisplayArgs = virtualDisplayArgs;
    }

    public static void stopVirtualDisplay() {
        if (State.mirrorVirtualDisplay == null) {
            return;
        }
        State.mirrorVirtualDisplay.release();
        State.mirrorVirtualDisplay = null;
    }

    public static AutoRotateAndScaleForMoonlight getInstance() {
        return instance;
    }

    public void exitScale() {
        renderHandler.post(() -> {
           landscapeRenderer.landscapeAutoScaler.exitScale();
        });
    }

    private class OrientationChangeCallback implements DisplayManager.DisplayListener {
        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                checkRotation();
                new Handler().postDelayed(this::checkRotation, 2000);
            }
        }

        private void checkRotation() {
            Context context = SunshineService.instance;
            if (context == null) {
                android.util.Log.d("AutoRotateAndScaleForMoonlight", "context is null");
                return;
            }
            boolean isLandscape = context.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
            Surface targetSurface = isLandscape ? landscapeInputSurface : portraitInputSurface;

            android.util.Log.d("AutoRotateAndScaleForMoonlight", "main display changed, isLandscape: " + isLandscape + ", current isLandscape: " + AutoRotateAndScaleForMoonlight.this.isLandscape);
            AutoRotateAndScaleForMoonlight.this.isLandscape = isLandscape;

            if (State.mirrorVirtualDisplay != null) {
                if (isLandscape) {
                    android.util.Log.d("AutoRotateAndScaleForMoonlight", "change to landscape");
                    State.mirrorVirtualDisplay.resize(virtualDisplayArgs.width, virtualDisplayArgs.height, 160);
                } else {
                    android.util.Log.d("AutoRotateAndScaleForMoonlight", "change to portrait");
                    State.mirrorVirtualDisplay.resize(virtualDisplayArgs.height, virtualDisplayArgs.width, 160);
                }
                State.mirrorVirtualDisplay.setSurface(targetSurface);
            }
        }
    }

    public void start(Surface outputSurface) {
        instance = this;

        Context context = State.getContext();
        if (context == null) {
            return;
        }
        // 读取设置
        autoRotate = Pref.getAutoRotate();
        autoScale = Pref.getAutoScale();

        // 获取手机主屏的完整显示信息
        DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        DisplayMetrics displayMetrics = new DisplayMetrics();
        Display display = displayManager.getDisplay(0);
        display.getRealMetrics(displayMetrics); // 使用getRealMetrics获取包含系统装饰(如状态栏、导航栏)的真实尺寸
        int defaultDisplayWidth = displayMetrics.widthPixels;  // 获取实际屏幕宽度
        int defaultDisplayHeight = displayMetrics.heightPixels; // 获取实际屏幕高度
        if (defaultDisplayHeight < defaultDisplayWidth) {
            // 如果主屏幕是横屏,交换宽高
            int temp = defaultDisplayWidth;
            defaultDisplayWidth = defaultDisplayHeight;
            defaultDisplayHeight = temp;
        }

        // 记录屏幕尺寸信息到日志
        android.util.Log.d("AutoRotateAndScaleForMoonlight", "主屏幕实际尺寸: " + defaultDisplayWidth + " x " + defaultDisplayHeight);
        android.util.Log.d("AutoRotateAndScaleForMoonlight", "外接显示器尺寸: " + virtualDisplayArgs.width + " x " + virtualDisplayArgs.height);

        // 创建专用的渲染线程
        renderThread = new HandlerThread("MirrorActivityRenderThread");
        renderThread.start();
        renderHandler = new Handler(renderThread.getLooper());

        // 只在autoRotate为true时注册屏幕方向变化监听
        if (autoRotate) {
            orientationChangeCallback = new OrientationChangeCallback();
            displayManager.registerDisplayListener(orientationChangeCallback, renderHandler);
        }

        // 在渲染线程中初始化OpenGL
        renderHandler.post(() -> {
            // 初始化 EGL
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw new RuntimeException("无法获取 EGL 显示连接");
            }

            int[] version = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw new RuntimeException("无法初始化 EGL");
            }

            // 配置 EGL
            int[] configAttribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
            };

            android.opengl.EGLConfig[] configs = new android.opengl.EGLConfig[1];
            int[] numConfigs = new int[1];
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0);
            eglConfig = configs[0];

            // 创建 EGL 上下文
            int[] contextAttribs = {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE
            };
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);

            // 创建 EGL Surface
            eglOutputSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, outputSurface, null, 0);

            // 设置当前 EGL 环境
            EGL14.eglMakeCurrent(eglDisplay, eglOutputSurface, eglOutputSurface, eglContext);
            GLES20.glViewport(0, 0, virtualDisplayArgs.width, virtualDisplayArgs.height);

            // 一次性创建两个输入纹理
            int[] textures = new int[2];
            GLES20.glGenTextures(2, textures, 0);
            portraitInputTextureId = textures[0];
            landscapeInputTextureId = textures[1];

            portraitRenderer = new PortraitRenderer(portraitInputTextureId, eglDisplay, eglOutputSurface);
            landscapeRenderer = new LandscapeRenderer(landscapeInputTextureId, eglDisplay, eglOutputSurface, virtualDisplayArgs.width, virtualDisplayArgs.height, autoScale);

            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, portraitInputTextureId);

            // 设置纹理参数
            GLES20.glTexParameterf(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameterf(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, landscapeInputTextureId);
            GLES20.glTexParameterf(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameterf(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);


            // 创建SurfaceTexture和Surface
            portraitInputSurfaceTexture = new SurfaceTexture(portraitInputTextureId);
            portraitInputSurfaceTexture.setDefaultBufferSize(virtualDisplayArgs.height, virtualDisplayArgs.width);
            portraitInputSurfaceTexture.setOnFrameAvailableListener(portraitRenderer);
            portraitInputSurface = new Surface(portraitInputSurfaceTexture);

            landscapeInputSurfaceTexture = new SurfaceTexture(landscapeInputTextureId);
            landscapeInputSurfaceTexture.setDefaultBufferSize(virtualDisplayArgs.width, virtualDisplayArgs.height);
            landscapeInputSurfaceTexture.setOnFrameAvailableListener(landscapeRenderer);
            landscapeInputSurface = new Surface(landscapeInputSurfaceTexture);

            // 使用inputSurface创建虚拟显示器
            if (State.mirrorVirtualDisplay != null) {
                android.util.Log.i("AutoRotateAndScaleForMoonlight", "🔄 [转屏复用] 检测到状态变更，准备执行：竖屏 -> 横屏 视口重校准...");

                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);

                // 1. 重新捕获手机当前的真实物理方向
                isLandscape = metrics.widthPixels > metrics.heightPixels;
                if (!autoRotate) {
                    isLandscape = true;
                }

                // 2. 严密计算对应的系统外壳尺寸
                int finalWidth = isLandscape ? virtualDisplayArgs.width : virtualDisplayArgs.height;
                int finalHeight = isLandscape ? virtualDisplayArgs.height : virtualDisplayArgs.width;
                Surface targetSurface = isLandscape ? landscapeInputSurface : portraitInputSurface;

                try {
                    // 3. 动态调整 Android 系统虚拟显示器的物理分辨率壳
                    State.mirrorVirtualDisplay.resize(finalWidth, finalHeight, virtualDisplayArgs.dpi);
                    State.mirrorVirtualDisplay.setSurface(targetSurface);

                    // 4. 🔥【核心拨乱反正】：根据手机实际方向，向 OpenGL 线程投喂完全匹配的物理尺寸！
                    renderHandler.post(() -> {
                        android.util.Log.i("AutoRotateAndScaleForMoonlight", "🎮 OpenGL 线程执行拉伸。当前物理横屏状态 IsLandscape = " + isLandscape);

                        if (isLandscape) {
                            // 🚀 当手机转为横屏时：视口和离屏纹理必须彻底放开，扩容到完整的 1280 x 576 宽屏空间！
                            GLES20.glViewport(0, 0, virtualDisplayArgs.width, virtualDisplayArgs.height);
                            if (landscapeRenderer != null) {
                                landscapeRenderer.updateSize(virtualDisplayArgs.width, virtualDisplayArgs.height, true);
                            }
                        } else {
                            // 📱 当手机处于竖屏时：限制视口和渲染器为倒转的 576 x 1280 窄屏空间
                            GLES20.glViewport(0, 0, virtualDisplayArgs.height, virtualDisplayArgs.width);
                            if (landscapeRenderer != null) {
                                landscapeRenderer.updateSize(virtualDisplayArgs.height, virtualDisplayArgs.width, true);
                            }
                        }
                    });

                    android.util.Log.i("AutoRotateAndScaleForMoonlight", "🎉 全链路【竖转横】物理视口扩容同步成功！");
                } catch (Exception e) {
                    android.util.Log.e("AutoRotateAndScaleForMoonlight", "复用通道异常: " + e.getMessage());
                }
            } else if (State.mirrorVirtualDisplay == null && State.getMediaProjection() != null) {
                stopVirtualDisplay();
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                isLandscape = metrics.widthPixels > metrics.heightPixels;
                if (!autoRotate) {
                    isLandscape = true;
                }
                android.util.Log.i("AutoRotateAndScaleForMoonlight", "isLandscape: " + isLandscape);
                Surface targetSurface = isLandscape ? landscapeInputSurface : portraitInputSurface;
                try {
                    State.mirrorVirtualDisplay = State.getMediaProjection().createVirtualDisplay(
                            virtualDisplayArgs.virtualDisplayName,
                            isLandscape ? virtualDisplayArgs.width : virtualDisplayArgs.height,
                            isLandscape ? virtualDisplayArgs.height : virtualDisplayArgs.width,
                            virtualDisplayArgs.dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                            targetSurface,
                            null,
                            null);
                    State.setMediaProjection(null);
                    FloatingButtonService.startForMirror();
                } catch (SecurityException e) {
                    // 授权令牌已被使用或超时（进程复用后常见），不能再拿它创建 VirtualDisplay。
                    // 这里兜底释放并记录，避免整个 App 因未捕获异常直接崩溃。
                    State.log("创建虚拟显示器失败（MediaProjection 失效）: " + e.getMessage());
                    State.releaseUsedMediaProjection();
                }
            }

        });

        State.log("AutoRotateAndScaleForMoonlight 启动，autoRotate=" + autoRotate + ", autoScale=" + autoScale);
    }


    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // 可以在这里处理尺寸变化
    }

    private void surfaceDestroyed() {
        renderHandler.post(() -> {
            // 清理OpenGL资源
            if (portraitRenderer != null) {
                portraitRenderer.release();
            }
            if (portraitInputTextureId != -1) {
                int[] textures = new int[]{portraitInputTextureId};
                GLES20.glDeleteTextures(1, textures, 0);
                portraitInputTextureId = -1;
            }

            if (landscapeRenderer != null) {
                landscapeRenderer.release();
            }
            if (landscapeInputTextureId != -1) {
                int[] textures = new int[]{landscapeInputTextureId};
                GLES20.glDeleteTextures(1, textures, 0);
                landscapeInputTextureId = -1;
            }

            // 原有的清理代码
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglOutputSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglOutputSurface);
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext);
                }
                EGL14.eglTerminate(eglDisplay);
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            eglContext = EGL14.EGL_NO_CONTEXT;
            eglOutputSurface = EGL14.EGL_NO_SURFACE;
        });

        // 清理线程
        if (renderThread != null) {
            renderThread.quitSafely();
            renderThread = null;
        }
        if (portraitInputSurface != null) {
            portraitInputSurface.release();
            portraitInputSurface = null;
        }
        if (portraitInputSurfaceTexture != null) {
            portraitInputSurfaceTexture.release();
            portraitInputSurfaceTexture = null;
        }
        if (landscapeInputSurface != null) {
            landscapeInputSurface.release();
            landscapeInputSurface = null;
        }
        if (landscapeInputSurfaceTexture != null) {
            landscapeInputSurfaceTexture.release();
            landscapeInputSurfaceTexture = null;
        }
    }

    public void stop() {
        surfaceDestroyed();
        instance = null;
        Context context = State.getContext();
        if (orientationChangeCallback != null && context != null) {
            DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            displayManager.unregisterDisplayListener(orientationChangeCallback);
        }
    }

    private static class PortraitRenderer implements SurfaceTexture.OnFrameAvailableListener {

        protected float[] portraitMvpMatrix;
        protected final ExternalTextureRenderer externalTextureRenderer;
        protected final EGLDisplay eglDisplay;
        protected final EGLSurface eglOutputSurface;

        public PortraitRenderer(int inputTextureId, EGLDisplay eglDisplay, EGLSurface eglOutputSurface) {
            this.externalTextureRenderer = new ExternalTextureRenderer(inputTextureId);
            this.eglDisplay = eglDisplay;
            this.eglOutputSurface = eglOutputSurface;
            portraitMvpMatrix = new float[16];
            android.opengl.Matrix.setIdentityM(portraitMvpMatrix, 0);
            android.opengl.Matrix.scaleM(portraitMvpMatrix, 0, 1, 1, 1.0f);
            android.opengl.Matrix.setRotateM(portraitMvpMatrix, 0, 90, 0, 0, 1.0f);
        }

        @Override
        public void onFrameAvailable(SurfaceTexture surfaceTexture) {
            surfaceTexture.updateTexImage();
            externalTextureRenderer.renderFrame(portraitMvpMatrix);
            EGL14.eglSwapBuffers(eglDisplay, eglOutputSurface);
        }

        // 添加清理方法
        public void release() {
            externalTextureRenderer.release();
        }
    }

    private static class LandscapeRenderer implements SurfaceTexture.OnFrameAvailableListener {
        private final EGLDisplay eglDisplay;
        private final EGLSurface eglOutputSurface;
        private final boolean autoScale;
        private final ExternalTextureRenderer externalTextureRenderer;
        private final LandscapeAutoScaler landscapeAutoScaler;
        private int[] fbo = new int[1];
        private int[] tempTexture = new int[1];

        // ✨ 新增：缓存当前实际工作的宽高
        private int currentWidth;
        private int currentHeight;

        public LandscapeRenderer(int inputTextureId, EGLDisplay eglDisplay, EGLSurface eglOutputSurface, int width, int height, boolean autoScale) {
            this.externalTextureRenderer = new ExternalTextureRenderer(inputTextureId);
            this.eglDisplay = eglDisplay;
            this.eglOutputSurface = eglOutputSurface;
            this.autoScale = autoScale;
            this.currentWidth = width;
            this.currentHeight = height;

            // 创建临时纹理
            GLES20.glGenTextures(1, tempTexture, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tempTexture[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            // 创建并设置FBO
            GLES20.glGenFramebuffers(1, fbo, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tempTexture[0], 0);

            int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                android.util.Log.e("AutoRotateAndScaleForMoonlight", "FBO创建失败，状态: " + status);
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            this.landscapeAutoScaler = new LandscapeAutoScaler(externalTextureRenderer, width, height, fbo[0]);
        }

        // ✨ 在 LandscapeRenderer 的 updateSize 方法中追加通知：
        public void updateSize(int newWidth, int newHeight, boolean force) {
            if (!force && this.currentWidth == newWidth && this.currentHeight == newHeight) {
                return;
            }
            android.util.Log.d("AutoRotateAndScaleForMoonlight", "📐 确认执行热扩容重算! 尺寸: " + newWidth + "x" + newHeight + ", force=" + force);

            this.currentWidth = newWidth;
            this.currentHeight = newHeight;

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tempTexture[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, newWidth, newHeight, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);

            if (this.landscapeAutoScaler != null) {
                // 让裁切器也强行重置内部的 frameCounter = 0
                this.landscapeAutoScaler.updateSize(newWidth, newHeight, force);
            }
        }

        public void onFrameAvailable(SurfaceTexture surfaceTexture) {
            surfaceTexture.updateTexImage();

            // 🚨 修正核心：绘制前强行修正 Viewport 视口为当前的最新真实宽高，拒绝写死旧参数
            GLES20.glViewport(0, 0, currentWidth, currentHeight);

            externalTextureRenderer.renderFrame(landscapeAutoScaler.landscapeMvpMatrix);
            EGL14.eglSwapBuffers(eglDisplay, eglOutputSurface);
            if (autoScale) {
                landscapeAutoScaler.onFrame();
            }
        }

        public void release() {
            this.externalTextureRenderer.release();
            GLES20.glDeleteFramebuffers(1, fbo, 0);
            GLES20.glDeleteTextures(1, tempTexture, 0);
        }
    }
}