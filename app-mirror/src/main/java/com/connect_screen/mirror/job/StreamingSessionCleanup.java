package com.connect_screen.mirror.job;

import android.content.Context;

import com.connect_screen.mirror.State;

/**
 * 一次 Moonlight 投屏会话结束后的清理逻辑。
 *
 * <p>以前的做法是直接杀掉整个进程，再靠 AlarmManager 把 App 拉起来，
 * 这样虽然状态一定能回到初始值，但每次断开投屏都会重启一次 App。
 * 现在保留进程和 Sunshine 服务，只清理与本次会话相关的状态，
 * 下一次客户端连接时可以重新申请 MediaProjection 并再次投屏。</p>
 */
public class StreamingSessionCleanup {

    /**
     * 必须在主线程调用。
     */
    public static void cleanupMoonlightSession() {
        Context context = State.getContext();
        State.log("停止 Moonlight 投屏，开始清理会话状态");

        // 0. 丢弃滞留的任务：会话已结束，任何 Yield 中的任务都不再有恢复的意义，
        //    否则它会永久占住 currentJob，让下一次连接静默失效。
        State.discardCurrentJob("投屏会话已结束");

        // 隐藏被控 OVERLAY 提示
        SessionNotice.hide();

        // 1. 先停止音频采集，再等待 native 侧的音频读取线程退出。
        //    restoreVolume() 里会把 AudioRecord stop/release 掉，这样阻塞中的 read 才能返回。
        try {
            SunshineAudio.restoreVolume(context);
        } catch (Throwable e) {
            State.log("恢复音量失败: " + e);
        }
        try {
            SunshineServer.stopAudioRecording();
        } catch (Throwable e) {
            State.log("停止音频录制失败: " + e);
        }

        // 2. 恢复分辨率、自动旋转/缩放相关的状态。
        //    注意：这里不再调用 powerOnScreen()——断开 Moonlight 时不改变屏幕电源，
        //    屏幕保持和断开前一模一样（原来会被强制关-开一次，造成黑闪）。
        CreateVirtualDisplay.stopScreenOffListenerOnly();
        CreateVirtualDisplay.restoreAspectRatio();
        if (SunshineMouse.autoRotateAndScaleForMoonlight != null) {
            try {
                SunshineMouse.autoRotateAndScaleForMoonlight.stop();
            } catch (Throwable e) {
                State.log("停止自动旋转/缩放失败: " + e);
            }
            SunshineMouse.autoRotateAndScaleForMoonlight = null;
        }

        // 3. 释放本次会话创建的虚拟显示器
        if (State.mirrorVirtualDisplay != null) {
            try {
                State.mirrorVirtualDisplay.release();
            } catch (Throwable e) {
                State.log("释放虚拟显示器失败: " + e);
            }
            State.mirrorVirtualDisplay = null;
        }

        // 4. 一次 MediaProjection 授权只能创建一次 VirtualDisplay，这里主动释放，
        //    下次投屏时重新向用户申请授权。如果刚拿到的新授权还在有效期，则不要动它。
        if (State.getMediaProjection() == null || !State.isMediaProjectionFresh()) {
            State.releaseUsedMediaProjection();
        }

        // 5. 清理输入/悬浮按钮等残留状态，避免下一次投屏出现卡住的触摸点或修饰键
        SunshineMouse.reset();
        SunshineKeyboard.reset();
        if (State.displaylinkState.getVirtualDisplay() == null && State.floatingButtonService != null) {
            try {
                State.floatingButtonService.stopSelf();
            } catch (Throwable e) {
                State.log("停止悬浮按钮失败: " + e);
            }
        }
        State.lastSingleAppDisplay = 0;

        State.log("投屏会话状态清理完成，等待下一次连接");
        State.refreshMainActivity();
    }
}
