package dev.pulsar.home.huawei;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 华为 VR 专用渲染 Activity（PULSAR Home 投屏版）。
 * 生命周期与 HVRSDK 3.5 OpenXR Demo / ALVR 华为专版保持一致：
 *  - 启动 OpenXR 前先调用 hvrbridge 的 LibUpdateClient.runUpdate()
 *  - SurfaceView 就绪后 nativeStart(surface)，渲染线程自己建 EGL 上下文
 *  - 同一个 OES 纹理由 {@link CastService} 写入投屏帧（MediaProjection 虚拟屏或局域网 H.264 解码），
 *    渲染线程每帧 updateTexImage 后画到空间大屏
 *  - 屏幕上叠加一条状态条：OpenXR 初始化失败、投屏状态等直接可见，渲染进入循环且首帧就绪后自动隐藏
 *  - 退出 VR（onStop）时停止 native 与投屏服务并结束进程，释放外屏与采集/解码资源。
 */
public final class VrActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "PulsarHomeVr";

    private boolean nativeLoaded;
    private boolean nativeStarted;
    private boolean nativeStopping;
    private boolean rendering;
    private boolean hasFrame;
    private TextView statusView;
    private String latestStatus = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);

        final SurfaceView view = new SurfaceView(this);
        final FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        statusView = new TextView(this);
        statusView.setTextSize(12);
        statusView.setTextColor(0xFFFFFFFF);
        statusView.setBackgroundColor(0xCC000000);
        statusView.setPadding(28, 16, 28, 16);
        statusView.setText("正在初始化 OpenXR 渲染…");
        root.addView(statusView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));
        setContentView(root);
        view.getHolder().addCallback(this);

        CastNative.configListener = (distance, width, elevationDeg, curvature) ->
                CastConfig.setWindowParams(this, distance, width, elevationDeg, curvature);
        CastNative.controlModeListener = mode -> CastConfig.setControlMode(this, mode);
        CastNative.rotateListener = q -> CastConfig.persistRotateQ(this, q);
        CastNative.statusListener = message -> runOnUiThread(() -> {
            latestStatus = message;
            if ("进入渲染循环".equals(message)) {
                rendering = true;
                maybeHideStatus();
                return;
            }
            showStatus(message);
        });

        runHuaweiRuntimeUpdate();
        try {
            System.loadLibrary("pulsar_home_hvr");
            nativeLoaded = true;
        } catch (Throwable t) {
            Log.e(TAG, "加载 pulsar_home_hvr 失败（检查 libxr_loader.so 是否已放入 jniLibs）", t);
            showStatus("native 库加载失败: " + t.getMessage());
        }
    }

    /** 屏幕底部状态条：常驻显示最近的错误/进度，渲染与投屏首帧就绪后自动隐藏。 */
    private void showStatus(String message) {
        if (statusView == null || isFinishing()) return;
        statusView.setText(message);
        statusView.setVisibility(View.VISIBLE);
    }

    private void maybeHideStatus() {
        if (statusView == null) return;
        if (!rendering || !hasFrame) return;
        statusView.postDelayed(() -> {
            if (!isFinishing() && rendering && hasFrame && statusView != null) {
                statusView.setVisibility(View.GONE);
            }
        }, 1800);
    }

    /** 华为运行时要求：进入 OpenXR 前由手机上的 HUAWEI VR SDK Service 加载配套 Runtime/IPC。 */
    private void runHuaweiRuntimeUpdate() {
        try {
            final Class<?> cls = Class.forName("com.huawei.hvr.LibUpdateClient");
            final Object client = cls.getConstructor(Context.class).newInstance(this);
            final Object ok = cls.getMethod("runUpdate").invoke(client);
            Log.i(TAG, "LibUpdateClient.runUpdate() -> " + ok);
        } catch (Throwable t) {
            Log.w(TAG, "hvrbridge 不可用，继续尝试直接启动 OpenXR", t);
        }
    }

    private void refreshIdleHint() {
        if (CastService.active) return;
        final String base = "尚未开始投屏：返回 2D 控制台选择「本机屏幕投屏」或「局域网投屏」";
        final String detail = CastService.lastStatus;
        showStatus(detail == null || detail.isEmpty() ? base : base + "\n" + detail);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hasFrame = false;
        if (!rendering) refreshIdleHint();
        else if (CastService.active) maybeHideStatus();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "surfaceChanged " + width + "x" + height);
        if (!nativeLoaded) {
            showStatus("native 库未加载，无法进入 VR 渲染");
            return;
        }
        if (nativeStarted) return;
        nativeStarted = true;
        nativeStopping = false;
        if (!CastService.active) refreshIdleHint();
        CastNative.nativeStart(holder.getSurface(), width, height, this);
        // nativeStart 已同步创建 OpenXrApp，这里把持久化的窗口参数与立体/操控设置灌进去。
        CastNative.nativeSetWindowParams(CastConfig.distance(this), CastConfig.width(this),
                CastConfig.elevationDeg(this), CastConfig.curvature(this));
        CastNative.nativeSetStereoMode(CastConfig.stereoMode(this));
        CastNative.nativeSetControlMode(CastConfig.controlMode(this));
        CastNative.nativeSetScreenInteract(CastConfig.gazeScreenInteract(this));
        CastNative.nativeSetDepth3d(CastConfig.depth3dEnabled(this),
                CastConfig.depth3dStrength(this));
        CastConfig.vrRunning = true;
        CastConfig.applyVideoParams(this);
        // 纹理就绪后 CastService 会回调，说明第一帧即将到来。
        statusView.postDelayed(() -> {
            if (!CastService.active) return;
            hasFrame = true;
            if (rendering) maybeHideStatus();
        }, 1200);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
    }

    private void stopNativeIfNeeded() {
        CastConfig.vrRunning = false;
        if (nativeLoaded && nativeStarted && !nativeStopping) {
            nativeStopping = true;
            Log.i(TAG, "停止 OpenXR 渲染");
            CastNative.nativeStop();
            nativeStarted = false;
        }
    }

    @Override
    protected void onStop() {
        stopNativeIfNeeded();
        CastNative.configListener = null;
        CastNative.controlModeListener = null;
        CastNative.rotateListener = null;
        CastNative.statusListener = null;
        // 退出 VR 即结束投屏，释放 MediaProjection / 解码器与前台通知。
        stopService(new Intent(this, CastService.class));
        super.onStop();
        // 回到 Glass Home 后不保留后台进程，避免外屏/解码器被占用。
        finishAndRemoveTask();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    protected void onDestroy() {
        stopNativeIfNeeded();
        super.onDestroy();
    }
}
