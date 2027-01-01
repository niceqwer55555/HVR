package dev.pulsar.home.huawei;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * JNI 桥：把华为 OpenXR 渲染线程与 Java 侧的投屏采集/输入连接起来。
 *
 * 纹理所有权：渲染线程在它的 EGL 上下文里创建 OES 纹理，然后回调 {@link #onOesTextureReady(int)}，
 * 由该线程用纹理号构造 SurfaceTexture；{@link CastService} 把 MediaProjection 的
 * VirtualDisplay 或 MediaCodec 解码输出接到它的 Surface 上，渲染线程每帧 updateTexImage
 * 后绘制到空间大屏。与 PULSAR-Home 中 VrHostService 的 winTextures[SLOT_PHONE_APP] 等价。
 */
public final class CastNative {
    private static final String TAG = "PulsarHomeNative";

    static {
        System.loadLibrary("pulsar_home_hvr");
    }

    /** SurfaceTexture 变换矩阵（列主序 4x4），渲染线程每帧读取。 */
    static final float[] TEX_MATRIX = new float[16];

    private static volatile SurfaceTexture castTexture;
    private static final AtomicInteger FRAME_COUNT = new AtomicInteger();
    private static int consumedFrames;
    private static Handler mainHandler;

    static volatile CastService castService;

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

    /** VR 内摇杆左右拨动旋转画面后的回调（渲染线程），由 Activity 持久化。 */
    interface RotateListener {
        void onRotateChanged(int q);
    }

    static volatile RotateListener rotateListener;

    /** OpenXR 生命周期/错误信息回调（渲染线程），供 Activity 在屏幕上展示诊断信息。 */
    interface StatusListener {
        void onStatus(String message);
    }

    static volatile StatusListener statusListener;

    private CastNative() {}

    /** 渲染线程回调（EGL 上下文已 current）。 */
    static void onOesTextureReady(int textureId) {
        try {
            SurfaceTexture texture = new SurfaceTexture(textureId);
            texture.setOnFrameAvailableListener(t -> FRAME_COUNT.incrementAndGet());
            castTexture = texture;
            consumedFrames = 0;
            CastService service = castService;
            if (service != null) service.attachSurfaceTexture(texture);
        } catch (Throwable t) {
            Log.e(TAG, "创建 SurfaceTexture 失败", t);
        }
    }

    /** 渲染线程回调：手柄射线在投屏窗口上的按下/移动/抬起/滚动。 */
    static void onPointerEvent(int action, float u, float v) {
        CastService service = castService;
        if (service != null) service.onPointerEvent(action, u, v);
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

    /** 渲染线程回调：摇杆拨动把画面旋转了 q*90 度。 */
    static void onRotateChanged(int q) {
        RotateListener listener = rotateListener;
        if (listener != null) listener.onRotateChanged(q);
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

    public static native void nativeSetDepth3d(boolean enabled, float strength);

    public static native void nativeSetVideoParams(boolean swapEyes, boolean flipH, boolean flipV,
                                                   int rotateQ, boolean crop169,
                                                   float brightness, float contrast,
                                                   float saturation, float colorTemp,
                                                   float depthConvergence);

    public static native void nativeRecenter();
}
