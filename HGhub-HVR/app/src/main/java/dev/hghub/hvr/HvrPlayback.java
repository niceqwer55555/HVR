package dev.hghub.hvr;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * HGhub VR 播放请求、历史记录与播放控制状态。
 *
 * 手机 2D 端或 VR 内菜单提交播放地址后写入 {@link #pending}；VR Activity 在 OpenXR
 * 纹理就绪后读取并用 MediaPlayer 写入同一个 OES 纹理。VR 内 HUD 通过本类的静态
 * 方法控制播放（暂停/继续、快进快退、进度、音量）并读取播放状态。
 */
public final class HvrPlayback {
    public static final int MAX_HISTORY = 6;

    public static final class Request {
        public final String url;
        public final String title;
        public final int stereoMode;
        public final boolean loop;

        public Request(String url, String title, int stereoMode, boolean loop) {
            this.url = url;
            this.title = title;
            this.stereoMode = stereoMode;
            this.loop = loop;
        }
    }

    /** 最近播放条目（VR 内菜单列表用）。 */
    public static final class HistoryItem {
        public final String url;
        public final String title;

        HistoryItem(String url, String title) {
            this.url = url;
            this.title = title;
        }
    }

    private static volatile Request pending;
    private static volatile HvrVrActivity vrActivity;
    private static final String PREFS = "hghub_hvr";
    private static final String KEY_STEREO = "stereo_mode";
    private static final String KEY_CONTROL = "control_mode";
    private static final String KEY_VOLUME = "media_volume";
    private static final String KEY_HISTORY = "play_history";

    // ---- 播放状态（VR Activity 每 500ms 更新，HUD 在渲染线程读取）----
    static volatile int positionMs = 0;
    static volatile int durationMs = 0;
    static volatile boolean playing = false;
    static volatile boolean prepared = false;
    static volatile String nowTitle = "";

    private HvrPlayback() {}

    public static void submit(String url, String title, int stereoMode, boolean loop) {
        pending = new Request(url, title, stereoMode, loop);
    }

    public static Request take() {
        final Request request = pending;
        pending = null;
        return request;
    }

    public static void bind(HvrVrActivity activity) {
        vrActivity = activity;
    }

    public static void unbind(HvrVrActivity activity) {
        if (vrActivity == activity) vrActivity = null;
    }

    public static void togglePlayPause() {
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.togglePlayPause();
    }

    /** VR 菜单：快进/快退（毫秒）。 */
    public static void seekBy(int deltaMs) {
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.seekToMs(positionMs + deltaMs);
    }

    /** VR 菜单：跳转到指定毫秒。 */
    public static void seekTo(int ms) {
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.seekToMs(ms);
    }

    /** VR 菜单：设置播放音量 0..1。 */
    public static void setVolume(Context context, float volume) {
        final float v = Math.max(0f, Math.min(1f, volume));
        prefs(context).edit().putFloat(KEY_VOLUME, v).apply();
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.applyVolume(v);
    }

    public static float volume(Context context) {
        return Math.max(0f, Math.min(1f, prefs(context).getFloat(KEY_VOLUME, 1.0f)));
    }

    /** VR 菜单：播放指定地址（同时写入历史记录）。 */
    public static void play(Context context, String url, String title) {
        if (url == null || url.trim().isEmpty()) return;
        final String cleanUrl = url.trim();
        final String cleanTitle = (title == null || title.trim().isEmpty()) ? cleanUrl : title.trim();
        addHistory(context, cleanUrl, cleanTitle);
        submit(cleanUrl, cleanTitle, stereoMode(context), false);
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.playFromHud(cleanUrl, cleanTitle);
    }

    /** 退出 VR（菜单按钮）。 */
    public static void exitVr() {
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.exitVr();
    }

    public static void openHostUi() {
        final HvrVrActivity activity = vrActivity;
        if (activity != null) activity.openHostUi();
    }

    public static int stereoMode(Context context) {
        return prefs(context).getInt(KEY_STEREO, CastConfig.STEREO_2D);
    }

    public static void setStereoMode(Context context, int mode) {
        final int safe = Math.max(0, Math.min(CastConfig.STEREO_LABELS.length - 1, mode));
        prefs(context).edit().putInt(KEY_STEREO, safe).apply();
        final HvrVrActivity activity = vrActivity;
        if (activity != null) CastNative.nativeSetStereoMode(safe);
    }

    public static int controlMode(Context context) {
        return prefs(context).getInt(KEY_CONTROL, CastConfig.CONTROL_MODE_CONTROLLER);
    }

    public static void setControlMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_CONTROL,
                mode == CastConfig.CONTROL_MODE_GAZE ? CastConfig.CONTROL_MODE_GAZE
                        : CastConfig.CONTROL_MODE_CONTROLLER).apply();
    }

    // ---- 最近播放 ----

    public static List<HistoryItem> history(Context context) {
        final List<HistoryItem> out = new ArrayList<>();
        try {
            final JSONArray arr = new JSONArray(
                    prefs(context).getString(KEY_HISTORY, "[]"));
            for (int i = 0; i < arr.length() && out.size() < MAX_HISTORY; ++i) {
                final JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                final String url = o.optString("url", "");
                if (url.isEmpty()) continue;
                out.add(new HistoryItem(url, o.optString("title", url)));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static void addHistory(Context context, String url, String title) {
        final List<HistoryItem> items = history(context);
        items.removeIf(item -> item.url.equals(url));
        items.add(0, new HistoryItem(url, title == null ? url : title));
        while (items.size() > MAX_HISTORY) items.remove(items.size() - 1);
        final JSONArray arr = new JSONArray();
        for (HistoryItem item : items) {
            try {
                final JSONObject o = new JSONObject();
                o.put("url", item.url);
                o.put("title", item.title);
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        prefs(context).edit().putString(KEY_HISTORY, arr.toString()).apply();
    }

    public static void clearHistory(Context context) {
        prefs(context).edit().remove(KEY_HISTORY).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
