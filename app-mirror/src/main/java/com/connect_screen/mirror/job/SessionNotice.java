package com.connect_screen.mirror.job;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;

import com.connect_screen.mirror.R;
import com.connect_screen.mirror.State;

/**
 * 被连时的悬浮提示条（"忽略/断开"）。
 *
 * <p>机制是 TYPE_APPLICATION_OVERLAY，而不是 Activity：Activity 会占据 topResumed，
 * 输入事件全进它的 task，用户前台的浏览器/其他 app 就收不到输入；OVERLAY 不占
 * activity 生命周期，topResumed 保持在用户当前 app，提示条浮在其上。
 * 外观复用原设计布局 {@code activity_notification}。</p>
 *
 * <p>本类只管自己的 View，不参与任何会话逻辑：
 * 会话开始调 {@link #show()}，会话结束调 {@link #hide()}。</p>
 */
public final class SessionNotice {

    /** 仅本类持有，外部不需要感知 View 的存在。 */
    private static View view;
    private static WindowManager windowManager;

    private SessionNotice() {
    }

    public static void show() {
        Context context = State.getContext();
        if (context == null) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (view != null) {
                    return;
                }
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                if (wm == null) {
                    return;
                }

                View v = LayoutInflater.from(context).inflate(R.layout.activity_notification, null);

                Button btnIgnore = v.findViewById(R.id.btn_ignore);
                if (btnIgnore != null) {
                    btnIgnore.setOnClickListener(x -> {
                        State.log("用户点击了悬浮提示的忽略按钮");
                        hide();
                    });
                }
                Button btnDisconnect = v.findViewById(R.id.btn_disconnect);
                if (btnDisconnect != null) {
                    btnDisconnect.setOnClickListener(x -> {
                        State.log("用户点击了悬浮提示的断开按钮，彻底释放资源...");
                        hide();
                        ExitAll.execute(context, true);
                    });
                }

                WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        // NOT_TOUCH_MODAL 必须有：默认窗口是模态的，边界外的触摸不透给
                        // 下层——全宽提示条会把整屏触摸吞掉（按钮能点、屏幕点不动）。
                        // NOT_FOCUSABLE 只管键盘焦点（保持 topResumed 在前台 app）。
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.TOP;
                wm.addView(v, params);
                view = v;
                windowManager = wm;
                State.log("SessionNotice: 已显示被控提示（OVERLAY，原布局外观）");
            } catch (Throwable e) {
                State.log("SessionNotice show failed: " + e);
            }
        });
    }

    public static void hide() {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (view == null) {
                    return;
                }
                if (windowManager != null) {
                    windowManager.removeView(view);
                }
                view = null;
                windowManager = null;
                State.log("SessionNotice: 已隐藏被控提示");
            } catch (Throwable e) {
                State.log("SessionNotice hide failed: " + e);
            }
        });
    }
}
