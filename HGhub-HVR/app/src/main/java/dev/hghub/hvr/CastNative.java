package dev.hghub.hvr;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * JNI 桥：把 OpenXR 渲染线程与 Java 侧的投屏采集/输入连接起来。
 *
 * 纹理所有权：渲染线程在它的 EGL 上下文里创建 OES 纹理，然后回调 {@link #onOesTextureReady(int)}，
 * 由该线程（此时上下文 current）用纹理号构造 SurfaceTexture；采集端（MediaProjection 或
 * MediaCodec）或影院 MediaPlayer 向 SurfaceTexture 的 Surface 写入画面，渲染线程每帧
 * updateTexImage 后绘制。这条路径与 PULSAR-Home 中 VrHostService 的
 * winTextures[SLOT_PHONE_APP] 等价。
 */
public final class CastNative {
    private static final String TAG = "HGhubHvrNative";

    static {
        System.loadLibrary("hghub_hvr");
    }

    /** SurfaceTexture 变换矩阵（列主序 4x4），渲染线程每帧读取。 */
    static final float[] TEX_MATRIX = new float[16];

    private static volatile SurfaceTexture castTexture;
    private static volatile Surface inputSurface;
    private static final AtomicInteger FRAME_COUNT = new AtomicInteger();
    private static int consumedFrames;
    private static Handler mainHandler;

    static volatile CastService castService;

    /** 输入 Surface 就绪回调（主线程）：影院模式用它给 MediaPlayer.setSurface。 */
    interface SurfaceReadyListener {
        void onInputSurfaceReady(Surface surface);
    }

    static volatile SurfaceReadyListener surfaceListener;

    /** VR 手势改动窗口参数后的回调（渲染线程），由 Activity 持久化。 */
    interface WindowConfigListener {
        void onWindowParamsChanged(float distance, float width, float elevationDeg, float curvature);
    }

    static volatile WindowConfigListener configListener;

    /** VR 内长按 Home 切换操控方式后的回调（渲染线程），由 Activity 持久化。 */
    interface ControlModeListener {
        void onControlModeChanged(int mode);
    }

    static volatile ControlModeListener controlModeListener;

    /** OpenXR 生命周期/错误信息回调（渲染线程），供 Activity 在屏幕上展示诊断信息。 */
    interface StatusListener {
        void onStatus(String message);
    }

    static volatile StatusListener statusListener;

    /** 渲染线程每帧轮询 VR 菜单 HUD 是否需要重绘。 */
    interface OverlayPollListener {
        void onOverlayPoll();
    }

    static volatile OverlayPollListener overlayPollListener;

    /** VR 菜单上的指针事件（action 0=DOWN,1=MOVE,2=UP；u/v 为菜单左上角原点 0..1）。 */
    interface MenuPointerListener {
        void onMenuPointer(int action, float u, float v);
    }

    static volatile MenuPointerListener menuPointerListener;

    /** 观影模式快捷条（虚拟大屏下边缘）上的指针事件，u/v 为快捷条左上角原点 0..1。 */
    interface BarPointerListener {
        void onBarPointer(int action, float u, float v);
    }

    static volatile BarPointerListener barPointerListener;

    /** 2D 界面虚拟大屏模式下的指针事件（渲染线程）：转成 WebView 触摸。 */
    interface UiPointerListener {
        void onUiPointer(int action, float u, float v);
    }

    static volatile UiPointerListener uiPointerListener;

    private CastNative() {}

    /** 渲染线程回调：轮询 VR 菜单 HUD。 */
    static void onOverlayPoll() {
        OverlayPollListener listener = overlayPollListener;
        if (listener != null) listener.onOverlayPoll();
    }

    /** 渲染线程回调：VR 菜单点击/拖动。 */
    static void onMenuPointer(int action, float u, float v) {
        MenuPointerListener listener = menuPointerListener;
        if (listener != null) listener.onMenuPointer(action, u, v);
    }

    /** 渲染线程回调：菜单开合状态变化（手柄长按 Home / 注视抬头触发），同步给 VrHud。 */
    static void onMenuStateChanged(boolean open) {
        VrHud.syncMenuState(open);
    }

    /** 渲染线程回调：观影模式快捷条点击/拖动。 */
    static void onBarPointer(int action, float u, float v) {
        BarPointerListener listener = barPointerListener;
        if (listener != null) listener.onBarPointer(action, u, v);
    }

    /** 渲染线程回调（EGL 上下文已 current）。 */
    static void onOesTextureReady(int textureId) {
        try {
            SurfaceTexture texture = new SurfaceTexture(textureId);
            texture.setOnFrameAvailableListener(t -> FRAME_COUNT.incrementAndGet());
            castTexture = texture;
            consumedFrames = 0;
            if (inputSurface != null) {
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
            inputSurface = new Surface(texture);
            final Surface surface = inputSurface;
            if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
            final SurfaceReadyListener listener = surfaceListener;
            if (listener != null) {
                mainHandler.post(() -> listener.onInputSurfaceReady(surface));
            }
            CastService service = castService;
            if (service != null) {
                service.attachSurfaceTexture(texture);
            }
        } catch (Throwable t) {
            Log.e(TAG, "创建 SurfaceTexture 失败", t);
        }
    }

    /** 渲染线程回调：手柄射线在投屏窗口上的按下/移动/抬起/滚动。 */
    static void onPointerEvent(int action, float u, float v) {
        // 2D 界面虚拟大屏模式优先把手柄事件注入 WebView 触摸。
        UiPointerListener ui = uiPointerListener;
        if (ui != null) {
            ui.onUiPointer(action, u, v);
            return;
        }
        CastService service = castService;
        if (service != null) service.onPointerEvent(action, u, v);
        // HGhub 播放模式下，射线/注视按下窗口即切换播放与暂停。
        if (action == 0) HvrPlayback.togglePlayPause();
    }

    /** 渲染线程回调：OpenXR 生命周期与错误信息。 */
    static void onStatus(String message) {
        Log.i(TAG, message);
        CastService service = castService;
        if (service != null) service.onEngineStatus(message);
        StatusListener listener = statusListener;
        if (listener != null) listener.onStatus(message);
    }

    /** 渲染线程回调：握持键拖动/摇杆调整后的窗口参数。 */
    static void onWindowParamsChanged(float distance, float width, float elevationDeg,
                                      float curvature) {
        WindowConfigListener listener = configListener;
        if (listener != null) listener.onWindowParamsChanged(distance, width, elevationDeg, curvature);
    }

    /** 渲染线程回调：长按 Home 在 6DoF 手柄 / 注视操控间切换。 */
    static void onControlModeChanged(int mode) {
        ControlModeListener listener = controlModeListener;
        if (listener != null) listener.onControlModeChanged(mode);
    }

    /** 渲染线程每帧调用；有新帧时更新纹理并写入 TEX_MATRIX，返回 true。 */
    static boolean updateCastTexture() {
        SurfaceTexture texture = castTexture;
        if (texture == null) return false;
        final int current = FRAME_COUNT.get();
        if (current == consumedFrames) return false;
        consumedFrames = current;
        try {
            texture.updateTexImage();
            texture.getTransformMatrix(TEX_MATRIX);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "updateTexImage 失败", t);
            return false;
        }
    }

    static void resetTexture() {
        castTexture = null;
        consumedFrames = 0;
    }

    public static native void nativeStart(Surface surface, int width, int height, Activity activity);

    public static native void nativeStop();

    public static native void nativeSetSourceSize(int width, int height);

    public static native void nativeSetWindowLayout(float distanceMeters, float widthMeters);

    public static native void nativeSetWindowParams(float distanceMeters, float widthMeters,
                                                    float elevationDeg, float curvature);

    public static native void nativeSetStereoMode(int mode);

    public static native void nativeSetControlMode(int mode);

    public static native void nativeSetScreenInteract(boolean enabled);

    public static native void nativeRecenter();

    /** 画面调节参数：交换眼 / 水平翻转 / 垂直翻转 / 旋转 90° 次数 / 16:9 去黑边 / 亮度 / 对比 / 饱和 / 色温。 */
    public static native void nativeSetVideoParams(boolean swapEyes, boolean flipH, boolean flipV,
                                                   int rotateQ, boolean crop169, float brightness,
                                                   float contrast, float saturation, float colorTemp);

    /** 打开/关闭 VR 内设置菜单。 */
    public static native void nativeSetMenuOpen(boolean open);

    /** 上传 VR 菜单纹理（ARGB 像素，左上角原点）。 */
    public static native void nativeSetMenuPixels(int width, int height, int[] argbPixels);

    /** 观影模式：虚拟大屏下边缘快捷操作条的显示开关。 */
    public static native void nativeSetScreenBarOpen(boolean open);

    /** 上传快捷条纹理（ARGB 像素，左上角原点）。 */
    public static native void nativeSetScreenBarPixels(int width, int height, int[] argbPixels);

    /** 切换 2D 界面虚拟大屏模式（true=显示 WebView 界面帧，false=显示视频/投屏 OES 帧）。 */
    public static native void nativeSetUiMode(boolean enabled);

    /** 上传 2D 界面帧纹理（ARGB 像素，左上角原点，已按界面旋转方向转正）。 */
    public static native void nativeSetUiPixels(int width, int height, int[] argbPixels);

    /**
     * 直接上传界面帧 Bitmap：native 侧锁像素内存零拷贝取帧，
     * 省掉 Bitmap.getPixels 的整帧拷贝（实测每帧省 10ms 以上，视频播放时帧率明显更稳）。
     */
    public static native void nativeSetUiBitmap(Bitmap bitmap);
}
