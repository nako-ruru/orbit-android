package com.orbit;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.connect_screen.mirror.R;
import com.connect_screen.mirror.State;
import com.connect_screen.mirror.SunshineService;
import com.connect_screen.mirror.job.ExitAll;
import com.connect_screen.mirror.job.SunshineServer;
import com.connect_screen.mirror.shizuku.ServiceUtils;
import com.connect_screen.mirror.shizuku.ShizukuUtils;

public class ProjectionPermissionActivity extends AppCompatActivity {
    /**
     * 在没有前台 Activity（例如已经结束过一次投屏、但进程仍然存活）时，
     * 用这个透明 Activity 从后台拉起系统的投屏授权弹窗。
     */
    public static void requestProjection(Context context) {
        if (context == null) {
            return;
        }
        // 授权链必须走 ProjectionPermissionActivity：ActivityResultLauncher 触发系统投屏
        // 授权弹窗（Shizuku 自动确认），授权后启动 SunshineService（带 projection data），
        // native sunshine 才会 bind 协商端口——删掉它会断掉整条链（native 不起 → pair timeout）。
        // activity 是透明顶部条（FLAG_NOT_FOCUSABLE），授权完成立即 finish()，
        // 对用户只是顶部条闪现，主界面不会前置。
        Intent intent = new Intent(context, ProjectionPermissionActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        // 永远先试直启（原版路径）：起来就弹系统授权框、无障碍自动点——用户零点击。
        // MIUI 可能静默吞掉后台启动（不抛异常），所以延迟确认没起来才降级到 Shizuku。
        try {
            context.startActivity(intent);
        } catch (Throwable t) {
            State.log("直启授权页失败: " + t);
        }
        confirmDirectStart(new Runnable() {
            @Override
            public void run() {
                degrade(context, intent);
            }
        });
    }

    /** 直启疑似被系统吞掉时的降级：Shizuku 再试一次，失败就记日志（不弹任何通知）。 */
    private static void degrade(final Context context, final Intent intent) {
        if (ShizukuUtils.hasPermission()) {
            try {
                if (ServiceUtils.startActivity(intent, ActivityOptions.makeBasic()) >= 0) {
                    return;
                }
            } catch (Throwable t) {
                State.log("Shizuku 启动授权页失败: " + t);
            }
        }
        State.log("直启和 Shizuku 都没能拉起授权页，本次请求放弃");
    }

    /**
     * 直启可能被 MIUI 静默吞掉（不抛异常、Activity 压根没起）。
     * 延迟确认：起来了就什么都不用做，一直没起来才走 degrade。
     */
    private static void confirmDirectStart(final Runnable onNotStarted) {
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            private int checks;
            @Override
            public void run() {
                if (OrbitApplication.hasVisibleActivity()) {
                    return;
                }
                if (++checks < 5) {
                    new Handler(Looper.getMainLooper()).postDelayed(this, 400);
                } else {
                    onNotStarted.run();
                }
            }
        }, 600);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_notification);

        // 1. 强行把原本全屏的窗口砍成顶部悬浮条
        Window window = getWindow();
        if (window != null) {
            // 🛡️ 移除 FLAG_WATCH_OUTSIDE_TOUCH。现在用户乱点屏幕别的地方，悬浮条绝对不会被误隐藏！
            // ⚠️ 不能加 FLAG_NOT_FOCUSABLE：本 Activity 是 topResumed（系统会把它记为
            // mFocusedApp），窗口一旦不可获焦就会形成"有焦点应用、无焦点窗口"状态，
            // 此后任何按键事件 5 秒无人接收 → ANR → 进程被杀 → 串流中断。
            // 保留 FLAG_NOT_TOUCH_MODAL：触摸悬浮条以外的区域仍会穿透到下层窗口。
            window.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL |
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            );

            window.setGravity(Gravity.TOP);
            window.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
            );
        }

        // 2. 点击卡片自身周围的透明 Margin 区域，允许隐藏（属于有意图的局部点击）
        View rootLayout = findViewById(R.id.root_layout);
        if (rootLayout != null) {
            rootLayout.setOnClickListener(v -> {
                State.log("用户点击了提示条自身的透明边缘，隐藏悬浮条");
                finish();
            });
        }

        // 3. 【新增】绑定显式的“忽略”按钮
        View btnIgnore = findViewById(R.id.btn_ignore);
        if (btnIgnore != null) {
            btnIgnore.setOnClickListener(v -> {
                State.log("用户点击了明确的忽略按钮，隐藏悬浮条");
                finish(); // 仅仅关闭当前通知UI，后台投屏依然在安全运行
            });
        }

        // 4. 绑定“断开”按钮（点击此按钮才会真正彻底杀死投屏服务）
        View btnDisconnect = findViewById(R.id.btn_disconnect);
        if (btnDisconnect != null) {
            btnDisconnect.setOnClickListener(v -> {
                State.log("用户点击断开按钮，彻底释放资源...");
                ExitAll.execute(this, true);
            });
        }

        // 5. 注册并启动权限申请
        ActivityResultLauncher<Intent> launcher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    int resultCode = result.getResultCode();
                    Intent data = result.getData();
                    if (resultCode == RESULT_OK && data != null) {
                        State.log("用户授予了投屏权限");
                        if (SunshineService.instance == null) {
                            Intent sunshineServiceIntent = new Intent(this, SunshineService.class);
                            sunshineServiceIntent.putExtra("data", data);
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                startForegroundService(sunshineServiceIntent);
                            } else {
                                startService(sunshineServiceIntent);
                            }
                            State.log("启动 SunshineService 服务");
                        } else {
                            MediaProjectionManager mediaProjectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                            State.setMediaProjection(mediaProjectionManager.getMediaProjection(RESULT_OK, data));
                            State.getMediaProjection().registerCallback(new MediaProjection.Callback() {
                                @Override
                                public void onStop() {
                                    super.onStop();
                                    State.log("MediaProjection onStop 回调");
                                    finish();
                                }
                            }, null);
                            State.resumeJob();
                        }
                        // 授权完成即 finish：提示由 OVERLAY（SessionNotice，带忽略/断开
                        // 按钮）常驻承担——Activity 若常驻会占据 topResumed，输入事件全进
                        // 它的 task，用户在前台的浏览器收不到输入。
                        finish();
                    } else {
                        State.log("用户拒绝了投屏权限");
                        State.resumeJob();
                        finish();
                    }
                }
        );

        // 6. 触发系统投屏授权弹窗
        MediaProjectionManager mm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        Intent captureIntent;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            MediaProjectionConfig config = MediaProjectionConfig.createConfigForDefaultDisplay();
            captureIntent = mm.createScreenCaptureIntent(config);
        } else {
            captureIntent = mm.createScreenCaptureIntent();
        }
        launcher.launch(captureIntent);
    }
}