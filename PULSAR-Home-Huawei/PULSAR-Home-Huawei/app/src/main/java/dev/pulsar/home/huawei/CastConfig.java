package dev.pulsar.home.huawei;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * PULSAR Home（华为 VR 框架版）的投屏与空间窗口配置。
 *
 * 参数命名与 PULSAR-Home 的 SpatialWindow / VrHostService 保持一致：
 *  - 空间窗口：distance（米）、width（米）、elevation（度）、curvature（0..1）
 *  - 立体/投影：与 native window_renderer.h 的 StereoMode 一一对应
 *  - 操控方式：华为 VR 可用的两种（6DoF 手柄 / 注视操控）
 */
public final class CastConfig {
    public static final int DEFAULT_PORT = 8765;
    /** 与 PULSAR-Home VrHostService.phoneCaptureSpec 一致的采集长边上限。 */
    public static final int MAX_CAPTURE_EDGE = 3200;

    // 默认观感参考华为投屏：整屏略远，避免眼镜 FOV 塞满导致边缘看不清。
    public static final float DEFAULT_DISTANCE_METERS = 3.0f;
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

    // 操控方式，与 native openxr_app.h 的 CONTROL_MODE_* 一一对应。
    // PULSAR-Home 的“操控方式四选一”里，CF20（私有 BLE 手环）与裸手手势（CV10 相机）
    // 没有对应硬件；华为 VR 上保留通用的两种：6DoF 手柄与注视操控。
    public static final int CONTROL_MODE_CONTROLLER = 0;
    public static final int CONTROL_MODE_GAZE = 1;
    public static final String[] CONTROL_MODE_LABELS = {
            "6DoF 手柄",
            "注视操控（头部视线）",
    };

    private static final String PREFS = "pulsar_home_vr";
    private static final String KEY_PORT = "remote_port";
    private static final String KEY_STEREO = "stereo_mode";
    private static final String KEY_CONTROL = "control_mode";
    private static final String KEY_DISTANCE = "window_distance";
    private static final String KEY_WIDTH = "window_width";
    private static final String KEY_ELEVATION = "window_elevation";
    private static final String KEY_CURVATURE = "window_curvature";
    private static final String KEY_SCREEN_INTERACT = "gaze_screen_interact";
    private static final String KEY_DEPTH3D_ENABLED = "depth3d_enabled";
    private static final String KEY_DEPTH3D_STRENGTH = "depth3d_strength";
    private static final String KEY_SWAP_EYES = "swap_eyes";
    private static final String KEY_FLIP_H = "flip_h";
    private static final String KEY_FLIP_V = "flip_v";
    private static final String KEY_ROTATE_Q = "rotate_q";
    /** 眼镜屏（display != 0）上 2D 控制台的预旋转角（0/90/180/270），默认 90。 */
    private static final String KEY_CONSOLE_ROTATION = "console_rotation";
    private static final String KEY_CROP_169 = "crop_169";
    private static final String KEY_BRIGHTNESS = "brightness";
    private static final String KEY_CONTRAST = "contrast";
    private static final String KEY_SATURATION = "saturation";
    private static final String KEY_COLOR_TEMP = "color_temp";
    private static final String KEY_DEPTH_CONV = "depth_convergence";

    /** VR 渲染线程是否在运行（2D 控制台调参时只在运行期下发到原生）。 */
    public static volatile boolean vrRunning = false;

    public static int consoleRotation(Context c) {
        return Math.max(0, Math.min(3, prefs(c).getInt(KEY_CONSOLE_ROTATION, 1)));
    }

    public static void setConsoleRotation(Context c, int v) {
        prefs(c).edit().putInt(KEY_CONSOLE_ROTATION, Math.max(0, Math.min(3, v))).apply();
    }

    private CastConfig() {}

    public static int remotePort(Context context) {
        return prefs(context).getInt(KEY_PORT, DEFAULT_PORT);
    }

    public static void setRemotePort(Context context, int port) {
        prefs(context).edit().putInt(KEY_PORT, Math.max(1024, Math.min(65535, port))).apply();
    }

    public static int stereoMode(Context context) {
        return prefs(context).getInt(KEY_STEREO, STEREO_2D);
    }

    public static void setStereoMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_STEREO,
                Math.max(0, Math.min(STEREO_LABELS.length - 1, mode))).apply();
    }

    public static boolean isPanorama(int mode) {
        return mode >= STEREO_VR180_SBS && mode <= STEREO_VR360_MONO;
    }

    public static boolean isSbs(int mode) {
        return mode == STEREO_HALF_SBS || mode == STEREO_FULL_SBS
                || mode == STEREO_VR180_SBS || mode == STEREO_VR360_SBS;
    }

    public static boolean isOu(int mode) {
        return mode == STEREO_HALF_OU || mode == STEREO_FULL_OU;
    }

    public static int controlMode(Context context) {
        return prefs(context).getInt(KEY_CONTROL, CONTROL_MODE_CONTROLLER);
    }

    public static void setControlMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_CONTROL,
                mode == CONTROL_MODE_GAZE ? CONTROL_MODE_GAZE : CONTROL_MODE_CONTROLLER).apply();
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

    /** 2D 转 3D（实时深度估计，只对平面 2D 窗口生效）。默认关闭。 */
    public static boolean depth3dEnabled(Context context) {
        return prefs(context).getBoolean(KEY_DEPTH3D_ENABLED, false);
    }

    public static void setDepth3dEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_DEPTH3D_ENABLED, enabled).apply();
    }

    public static float depth3dStrength(Context context) {
        return clamp(prefs(context).getFloat(KEY_DEPTH3D_STRENGTH, 0.6f), 0.0f, 1.0f);
    }

    public static void setDepth3dStrength(Context context, float strength) {
        prefs(context).edit().putFloat(KEY_DEPTH3D_STRENGTH, clamp(strength, 0.0f, 1.0f)).apply();
    }

    // ---- 画面调节参数（对应原 PULSAR-Home HomePrefs 的画面/投屏参数组）----
    public static boolean swapEyes(Context c) { return prefs(c).getBoolean(KEY_SWAP_EYES, false); }
    public static void setSwapEyes(Context c, boolean v) { prefs(c).edit().putBoolean(KEY_SWAP_EYES, v).apply(); applyVideoParams(c); }
    public static boolean flipH(Context c) { return prefs(c).getBoolean(KEY_FLIP_H, false); }
    public static void setFlipH(Context c, boolean v) { prefs(c).edit().putBoolean(KEY_FLIP_H, v).apply(); applyVideoParams(c); }
    public static boolean flipV(Context c) { return prefs(c).getBoolean(KEY_FLIP_V, false); }
    public static void setFlipV(Context c, boolean v) { prefs(c).edit().putBoolean(KEY_FLIP_V, v).apply(); applyVideoParams(c); }
    public static int rotateQ(Context c) { return Math.max(0, Math.min(3, prefs(c).getInt(KEY_ROTATE_Q, 0))); }
    public static void setRotateQ(Context c, int v) { prefs(c).edit().putInt(KEY_ROTATE_Q, Math.max(0, Math.min(3, v))).apply(); applyVideoParams(c); }
    /** VR 内摇杆旋转后只持久化，不再回灌 native（渲染线程已改过 video_，避免回环）。 */
    public static void persistRotateQ(Context c, int v) {
        prefs(c).edit().putInt(KEY_ROTATE_Q, Math.max(0, Math.min(3, v))).apply();
    }
    public static boolean crop169(Context c) { return prefs(c).getBoolean(KEY_CROP_169, false); }
    public static void setCrop169(Context c, boolean v) { prefs(c).edit().putBoolean(KEY_CROP_169, v).apply(); applyVideoParams(c); }
    public static float brightness(Context c) { return clamp(prefs(c).getFloat(KEY_BRIGHTNESS, 1f), 0.5f, 1.5f); }
    public static void setBrightness(Context c, float v) { prefs(c).edit().putFloat(KEY_BRIGHTNESS, clamp(v, 0.5f, 1.5f)).apply(); applyVideoParams(c); }
    public static float contrast(Context c) { return clamp(prefs(c).getFloat(KEY_CONTRAST, 1f), 0.5f, 1.5f); }
    public static void setContrast(Context c, float v) { prefs(c).edit().putFloat(KEY_CONTRAST, clamp(v, 0.5f, 1.5f)).apply(); applyVideoParams(c); }
    public static float saturation(Context c) { return clamp(prefs(c).getFloat(KEY_SATURATION, 1f), 0f, 2f); }
    public static void setSaturation(Context c, float v) { prefs(c).edit().putFloat(KEY_SATURATION, clamp(v, 0f, 2f)).apply(); applyVideoParams(c); }
    public static float colorTemp(Context c) { return clamp(prefs(c).getFloat(KEY_COLOR_TEMP, 6500f), 2700f, 9000f); }
    public static void setColorTemp(Context c, float v) { prefs(c).edit().putFloat(KEY_COLOR_TEMP, clamp(v, 2700f, 9000f)).apply(); applyVideoParams(c); }
    public static float depthConvergence(Context c) { return clamp(prefs(c).getFloat(KEY_DEPTH_CONV, 0.5f), 0f, 1f); }
    public static void setDepthConvergence(Context c, float v) { prefs(c).edit().putFloat(KEY_DEPTH_CONV, clamp(v, 0f, 1f)).apply(); applyVideoParams(c); }

    /** 把所有画面调节参数一次性下发到 OpenXR 渲染器。 */
    public static void applyVideoParams(Context c) {
        if (!vrRunning) return;
        CastNative.nativeSetVideoParams(swapEyes(c), flipH(c), flipV(c), rotateQ(c),
                crop169(c), brightness(c), contrast(c), saturation(c),
                colorTemp(c), depthConvergence(c));
    }

    /**
     * 注视模式下是否允许驻留点击画面（对应 PULSAR 的“画面可点”开关）。
     * 关闭后只显示光束与准星，不触发驻留点击（纯净观影）。
     */
    public static boolean gazeScreenInteract(Context context) {
        return prefs(context).getBoolean(KEY_SCREEN_INTERACT, true);
    }

    public static void setGazeScreenInteract(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SCREEN_INTERACT, enabled).apply();
    }

    /**
     * 从文件名推断立体/投影模式（移植自 PULSAR-Home CinemaPlayer.detectStereoModeFromName）。
     * 返回 0..8 对应 STEREO_*；无法判断返回 -1。
     * 原版还有鱼眼 180 / EAC 360 / cubemap 等模式，华为渲染器只有 9 种模式：
     * 鱼眼归入 VR180，EAC/cubemap 返回 -1（需用户手动选择）。
     */
    public static int detectStereoModeFromName(String name) {
        if (name == null || name.isEmpty()) return -1;
        final String s = name.toLowerCase(Locale.ROOT);
        final boolean ou = tag(s, "(?:half[ _-]?|full[ _-]?|h|f)?(?:ou|tb)|tab|over[ _-]under")
                || s.contains("上下") || s.contains("全高") || s.contains("半高");
        final boolean sbs = tag(s, "(?:half[ _-]?|full[ _-]?|h|f)?sbs|sxs|lr")
                || s.contains("左右") || s.contains("全宽") || s.contains("半宽");
        final boolean mono = tag(s, "mono|2d");
        if (tag(s, "fisheye(?:180)?|mkx") || s.contains("鱼眼")) {
            if (ou) return -1;
            return mono ? STEREO_VR180_MONO : STEREO_VR180_SBS;
        }
        if (tag(s, "eac(?:360)?") || tag(s, "cubemap")) return -1;
        if (tag(s, "(?:vr)?360") || s.contains("360°") || s.contains("360度")) {
            return sbs ? STEREO_VR360_SBS : STEREO_VR360_MONO;
        }
        if (tag(s, "(?:vr)?180|180x180") || s.contains("180°") || s.contains("180度")) {
            if (ou) return -1;
            return mono ? STEREO_VR180_MONO : STEREO_VR180_SBS;
        }
        if (mono) return STEREO_2D;
        if (sbs) {
            return tag(s, "(?:full[ _-]?|f)sbs") || s.contains("全宽")
                    ? STEREO_FULL_SBS : STEREO_HALF_SBS;
        }
        if (ou) {
            return tag(s, "(?:full[ _-]?|f)(?:ou|tb)") || s.contains("全高")
                    ? STEREO_FULL_OU : STEREO_HALF_OU;
        }
        return -1;
    }

    private static boolean tag(String name, String codes) {
        return Pattern.compile("(?<![a-z0-9])(?:" + codes + ")(?![a-z0-9])").matcher(name).find();
    }

    /** 上次在「网络串流」输入的地址（MainActivity 保存）。 */
    public static String savedStreamUrl(Context context) {
        return prefs(context).getString("saved_stream_url", "");
    }

    public static void setSavedStreamUrl(Context context, String url) {
        prefs(context).edit().putString("saved_stream_url", url == null ? "" : url).apply();
    }

    /**
     * 把 OpenXR 窗口命中坐标（u,v 为单眼画面内的归一化坐标，v 向下）换算为整幅
     * 投屏纹理上的归一化坐标，再交给无障碍手势注入。
     *
     * 平面模式下就是 (u,v)；左右排列取左半幅；上下排列取上半幅。
     * VR180 / VR360 球幕不参与平面命中（native 不会发出指针事件），保持不变。
     */
    public static float[] mapPointerToSource(int stereoMode, float u, float v) {
        float su = clamp(u, 0.0f, 1.0f);
        float sv = clamp(v, 0.0f, 1.0f);
        if (isSbs(stereoMode)) su *= 0.5f;
        if (isOu(stereoMode)) sv *= 0.5f;
        return new float[]{su, sv};
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
