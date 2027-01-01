package dev.hghub.hvr;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 投屏窗口与采集参数。
 * 采集长边上限与 PULSAR-Home VrHostService.phoneCaptureSpec 保持一致（3200 像素）。
 * 窗口的 distance / width / elevation / curvature 与 PULSAR-Home SpatialWindow 同名参数对应，
 * 支持在 2D 启动页预设，也支持进 VR 后用手柄握持键 + 转头/摇杆调整（调整结果会写回这里持久化）。
 */
public final class CastConfig {
    public static final int DEFAULT_PORT = 8765;
    public static final int MAX_CAPTURE_EDGE = 3200;
    /** 默认距离 1.8m：横屏大窗更近更舒适（用户反馈 2.8m 太远）。 */
    public static final float DEFAULT_DISTANCE_METERS = 1.8f;
    public static final float DEFAULT_WIDTH_METERS = 1.6f;
    public static final float DEFAULT_ELEVATION_DEG = 0.0f;
    public static final float DEFAULT_CURVATURE = 0.0f;

    // 立体/投影模式，与 native window_renderer.h 的 StereoMode 一一对应。
    public static final int STEREO_2D = 0;
    public static final int STEREO_HALF_SBS = 1;
    public static final int STEREO_FULL_SBS = 2;
    public static final int STEREO_HALF_OU = 3;
    public static final int STEREO_FULL_OU = 4;
    public static final int STEREO_VR180_SBS = 5;
    public static final int STEREO_VR180_MONO = 6;
    public static final int STEREO_VR360_SBS = 7;
    public static final int STEREO_VR360_MONO = 8;

    // 操控方式，与 native openxr_app.h 的 CONTROL_MODE_* 一一对应。
    // PULSAR-Home 的“操控方式四选一”里，CF20（私有 BLE 手柄）与裸手手势（CV10 相机）
    // 没有对应硬件，这里保留可在华为 VR 上通用的两种：6DoF 手柄与注视操控。
    public static final int CONTROL_MODE_CONTROLLER = 0;
    public static final int CONTROL_MODE_GAZE = 1;
    public static final String[] CONTROL_MODE_LABELS = {
            "6DoF 手柄",
            "注视操控（无外设，头部视线）",
    };

    public static final String[] STEREO_LABELS = {
            "平面 2D",
            "左右 3D（半宽 SBS）",
            "左右 3D（全宽 SBS）",
            "上下 3D（半高 OU）",
            "上下 3D（全高 OU）",
            "VR180 左右 3D",
            "VR180 单眼 2D",
            "VR360 左右 3D",
            "VR360 单眼 2D",
    };

    private static final String PREFS = "hghub_hvr";
    private static final String KEY_PORT = "remote_port";
    private static final String KEY_DISTANCE = "window_distance";
    private static final String KEY_WIDTH = "window_width";
    private static final String KEY_ELEVATION = "window_elevation";
    private static final String KEY_CURVATURE = "window_curvature";
    private static final String KEY_SCREEN_INTERACT = "gaze_screen_interact";
    private static final String KEY_SWAP_EYES = "video_swap_eyes";
    private static final String KEY_FLIP_H = "video_flip_h";
    private static final String KEY_FLIP_V = "video_flip_v";
    private static final String KEY_ROTATE_Q = "video_rotate_q";
    private static final String KEY_CROP169 = "video_crop_169";
    private static final String KEY_BRIGHTNESS = "video_brightness";
    private static final String KEY_CONTRAST = "video_contrast";
    private static final String KEY_SATURATION = "video_saturation";
    private static final String KEY_COLOR_TEMP = "video_color_temp";
    /** 原版 2D 界面在 VR 大屏中的旋转（0/1/2/3 = 0/90/180/270°），默认 90°。 */
    private static final String KEY_UI_ROTATE = "ui_rotate_q_v2";
    /** 观影模式：虚拟大屏下边缘显示快捷操作条（拉近/拉远/缩放/回中/播放/菜单）。 */
    private static final String KEY_CINEMA = "cinema_mode";

    private CastConfig() {}

    public static int remotePort(Context context) {
        return prefs(context).getInt(KEY_PORT, DEFAULT_PORT);
    }

    public static void setRemotePort(Context context, int port) {
        prefs(context).edit().putInt(KEY_PORT, Math.max(1024, Math.min(65535, port))).apply();
    }

    // 立体/投影模式与操控方式与 HGhub 2D 端共享同一处持久化（HvrPlayback）。
    public static int stereoMode(Context context) {
        return HvrPlayback.stereoMode(context);
    }

    public static void setStereoMode(Context context, int mode) {
        HvrPlayback.setStereoMode(context, mode);
    }

    public static boolean isPanorama(int mode) {
        return mode >= STEREO_VR180_SBS && mode <= STEREO_VR360_MONO;
    }

    public static float distance(Context context) {
        return clamp(prefs(context).getFloat(KEY_DISTANCE, DEFAULT_DISTANCE_METERS), 0.6f, 6.0f);
    }

    public static float width(Context context) {
        return clamp(prefs(context).getFloat(KEY_WIDTH, DEFAULT_WIDTH_METERS), 0.5f, 4.5f);
    }

    public static float elevationDeg(Context context) {
        return clamp(prefs(context).getFloat(KEY_ELEVATION, DEFAULT_ELEVATION_DEG), -60.0f, 60.0f);
    }

    public static float curvature(Context context) {
        return clamp(prefs(context).getFloat(KEY_CURVATURE, DEFAULT_CURVATURE), 0.0f, 1.0f);
    }

    public static void setWindowParams(Context context, float distance, float width,
                                       float elevationDeg, float curvature) {
        prefs(context).edit()
                .putFloat(KEY_DISTANCE, clamp(distance, 0.6f, 6.0f))
                .putFloat(KEY_WIDTH, clamp(width, 0.5f, 4.5f))
                .putFloat(KEY_ELEVATION, clamp(elevationDeg, -60.0f, 60.0f))
                .putFloat(KEY_CURVATURE, clamp(curvature, 0.0f, 1.0f))
                .apply();
    }

    public static int controlMode(Context context) {
        return HvrPlayback.controlMode(context);
    }

    public static void setControlMode(Context context, int mode) {
        HvrPlayback.setControlMode(context, mode);
    }

    /**
     * 注视模式下是否允许驻留点击画面（对应 PULSAR 的“画面可点”开关）。
     * PULSAR 默认“仅菜单”因为它有独立 HUD；本应用没有 HUD，注视模式下默认开启可点，
     * 关闭后只显示光束与准星，不触发驻留点击（纯净观影）。
     */
    public static boolean gazeScreenInteract(Context context) {
        return prefs(context).getBoolean(KEY_SCREEN_INTERACT, true);
    }

    public static void setGazeScreenInteract(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SCREEN_INTERACT, enabled).apply();
    }

    // ---- 画面调节（交换眼 / 翻转 / 旋转 / 去黑边 / 亮度 / 对比 / 饱和 / 色温）----

    public static boolean swapEyes(Context context) {
        return prefs(context).getBoolean(KEY_SWAP_EYES, false);
    }

    public static void setSwapEyes(Context context, boolean v) {
        prefs(context).edit().putBoolean(KEY_SWAP_EYES, v).apply();
        applyVideoParams(context);
    }

    public static boolean flipH(Context context) {
        return prefs(context).getBoolean(KEY_FLIP_H, false);
    }

    public static void setFlipH(Context context, boolean v) {
        prefs(context).edit().putBoolean(KEY_FLIP_H, v).apply();
        applyVideoParams(context);
    }

    public static boolean flipV(Context context) {
        return prefs(context).getBoolean(KEY_FLIP_V, false);
    }

    public static void setFlipV(Context context, boolean v) {
        prefs(context).edit().putBoolean(KEY_FLIP_V, v).apply();
        applyVideoParams(context);
    }

    public static int rotateQ(Context context) {
        return prefs(context).getInt(KEY_ROTATE_Q, 0) & 3;
    }

    public static void setRotateQ(Context context, int v) {
        prefs(context).edit().putInt(KEY_ROTATE_Q, v & 3).apply();
        applyVideoParams(context);
    }

    public static boolean crop169(Context context) {
        return prefs(context).getBoolean(KEY_CROP169, false);
    }

    public static void setCrop169(Context context, boolean v) {
        prefs(context).edit().putBoolean(KEY_CROP169, v).apply();
        applyVideoParams(context);
    }

    public static float brightness(Context context) {
        return clamp(prefs(context).getFloat(KEY_BRIGHTNESS, 1.0f), 0.5f, 1.5f);
    }

    public static void setBrightness(Context context, float v) {
        prefs(context).edit().putFloat(KEY_BRIGHTNESS, clamp(v, 0.5f, 1.5f)).apply();
        applyVideoParams(context);
    }

    public static float contrast(Context context) {
        return clamp(prefs(context).getFloat(KEY_CONTRAST, 1.0f), 0.5f, 1.5f);
    }

    public static void setContrast(Context context, float v) {
        prefs(context).edit().putFloat(KEY_CONTRAST, clamp(v, 0.5f, 1.5f)).apply();
        applyVideoParams(context);
    }

    public static float saturation(Context context) {
        return clamp(prefs(context).getFloat(KEY_SATURATION, 1.0f), 0f, 2.0f);
    }

    public static void setSaturation(Context context, float v) {
        prefs(context).edit().putFloat(KEY_SATURATION, clamp(v, 0f, 2.0f)).apply();
        applyVideoParams(context);
    }

    public static float colorTemp(Context context) {
        return clamp(prefs(context).getFloat(KEY_COLOR_TEMP, 6500f), 2700f, 9000f);
    }

    public static void setColorTemp(Context context, float v) {
        prefs(context).edit().putFloat(KEY_COLOR_TEMP, clamp(v, 2700f, 9000f)).apply();
        applyVideoParams(context);
    }

    /** 把画面调节参数下发给原生渲染器（VR 运行时调用；无 native 时静默忽略）。 */
    public static void applyVideoParams(Context context) {
        try {
            CastNative.nativeSetVideoParams(swapEyes(context), flipH(context), flipV(context),
                    rotateQ(context), crop169(context), brightness(context), contrast(context),
                    saturation(context), colorTemp(context));
        } catch (Throwable ignored) {
        }
    }

    /** 原版界面虚拟大屏旋转：0/1/2/3 → 0/90/180/270°，默认 0°（横屏直出）。 */
    public static int uiRotateQ(Context context) {
        return prefs(context).getInt(KEY_UI_ROTATE, 0) & 3;
    }

    public static void setUiRotateQ(Context context, int q) {
        prefs(context).edit().putInt(KEY_UI_ROTATE, q & 3).apply();
    }

    // ---- 观影模式 ----

    public static boolean cinemaMode(Context context) {
        return prefs(context).getBoolean(KEY_CINEMA, true);
    }

    /** 开/关观影模式快捷条（同时下发给 native 渲染层）。 */
    public static void setCinemaMode(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_CINEMA, enabled).apply();
        try {
            CastNative.nativeSetScreenBarOpen(enabled);
        } catch (Throwable ignored) {
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
