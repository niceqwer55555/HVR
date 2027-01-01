package dev.hghub.hvr;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

/**
 * HPP 插件运行时的 JNI 入口（libhghub_hpp_android.so）。
 *
 * 与桌面端 Tauri 后端使用同一份 Rust crate（hghub-hpp：QuickJS 沙箱、网络策略、
 * 媒体会话与本地代理），因此插件导入、启用、调用与播放地址准备在手机侧保持同等语义。
 */
public final class HppNative {
    private static final String TAG = "HppNative";
    private static volatile boolean ready;
    private static volatile String lastError = "插件运行时尚未初始化";

    static {
        try {
            System.loadLibrary("hghub_hpp_android");
        } catch (Throwable t) {
            lastError = "加载 libhghub_hpp_android.so 失败: " + t.getMessage();
            Log.e(TAG, lastError, t);
        }
    }

    private HppNative() {}

    /** 初始化插件目录与异步运行时；重复调用直接返回当前状态。 */
    public static synchronized boolean init(Context context) {
        if (ready) return true;
        try {
            final Context app = context.getApplicationContext();
            final String dataDir = app.getFilesDir().getParentFile().getAbsolutePath();
            final String result = nativeInit(app, dataDir);
            final JSONObject payload = new JSONObject(result == null ? "{}" : result);
            if (payload.optBoolean("ok", false)) {
                ready = true;
                lastError = "";
            } else {
                final JSONObject error = payload.optJSONObject("error");
                lastError = error != null ? error.optString("message", result) : String.valueOf(result);
            }
        } catch (Throwable t) {
            lastError = t.toString();
        }
        Log.i(TAG, "init ready=" + ready + (ready ? "" : " error=" + lastError));
        return ready;
    }

    public static boolean isReady() {
        return ready;
    }

    public static String errorResult(String message) {
        try {
            final JSONObject error = new JSONObject();
            error.put("code", "INTERNAL");
            error.put("message", message == null ? "插件运行时不可用" : message);
            final JSONObject root = new JSONObject();
            root.put("ok", false);
            root.put("error", error);
            return root.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":{\"code\":\"INTERNAL\",\"message\":\"插件运行时不可用\"}}";
        }
    }

    /** 分发一条 hpp_manage 动作；返回 {"ok":true,"value":...} 或 {"ok":false,"error":{...}}。 */
    public static String dispatch(String action, String paramsJson) {
        if (!ready) {
            Log.w(TAG, "dispatch " + action + " 未就绪: " + lastError);
            return errorResult(lastError);
        }
        final long start = System.currentTimeMillis();
        try {
            final String result = nativeDispatch(action == null ? "" : action,
                    paramsJson == null || paramsJson.isEmpty() ? "{}" : paramsJson);
            // 诊断：记录动作、耗时与结果预览，用于定位"插件没内容"。
            final String preview = result == null
                    ? "null"
                    : (result.length() > 200 ? result.substring(0, 200) + "…" : result);
            Log.i(TAG, "dispatch " + action + " " + (System.currentTimeMillis() - start) + "ms "
                    + preview);
            return result == null ? errorResult("插件运行时未返回结果") : result;
        } catch (Throwable t) {
            Log.e(TAG, "dispatch " + action + " 失败", t);
            return errorResult(t.toString());
        }
    }

    private static native String nativeInit(Context context, String dataDir);

    private static native String nativeDispatch(String action, String paramsJson);
}
