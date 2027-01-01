package dev.hghub.hvr;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * HGhub VR 版手机侧 2D 入口。
 *
 * 加载随 APK 打包的 HGhub 前端（assets/hghub），通过 {@link HvrBridge} 提供两类能力：
 *  1. Tauri 宿主命令：插件管理全部转发给 {@link HppNative}（与桌面端同一份 hghub-hpp
 *     运行时，libhghub_hpp_android.so），并补齐文件选择、外链与系统栏等宿主命令；
 *  2. HVR 播放桥：把流地址提交给 {@link HvrPlayback}，由 {@link HvrVrActivity} 在
 *     华为 VR 框架 OpenXR 空间大屏中渲染。
 */
public final class HGhubActivity extends Activity {
    private static final String TAG = "HGhubActivity";
    private static final String HUB_HOST = "hghub.local";
    private static final String HUB_URL = "https://" + HUB_HOST + "/index.html";
    private static final String EMPTY_UPDATE_STATE =
            "{\"policy\":{\"checkOnStartup\":false,\"autoInstall\":false},"
                    + "\"subscriptions\":[],\"items\":[],\"checks\":[],"
                    + "\"checking\":false,\"changed\":false}";

    private static final int REQ_PICK_PLUGIN_FILES = 4101;
    private static final int REQ_PICK_PLUGIN_DIR = 4102;

    private WebView webView;
    private String pendingPickId;
    private String pendingPickCmd;

    @Override
    @SuppressLint("SetJavaScriptEnabled")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        HppNative.init(this);

        final FrameLayout root = new FrameLayout(this);
        webView = new WebView(this);
        // 开启 WebView 远程调试，便于排查插件页面问题。
        WebView.setWebContentsDebuggingEnabled(true);
        final WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                final Uri uri = request.getUrl();
                if (!HUB_HOST.equals(uri.getHost())) return null;
                String path = uri.getPath();
                if (path == null || "/".equals(path)) path = "/index.html";
                // 只映射 assets/hghub 内的相对路径，拒绝 ".." 穿越。
                final String asset = "hghub" + path;
                if (asset.contains("..")) return notFound();
                try {
                    // 流由 WebView 读取完毕后自行关闭，不能在此提前关闭。
                    return new WebResourceResponse(mimeOf(asset), null, getAssets().open(asset));
                } catch (IOException e) {
                    return notFound();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                final Uri uri = request.getUrl();
                if (HUB_HOST.equals(uri.getHost())) return false;
                if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                    final String last = uri.getLastPathSegment();
                    if (last != null && last.endsWith(".m3u8")) {
                        playInVr(uri.toString(), last, HvrPlayback.stereoMode(HGhubActivity.this));
                        return true;
                    }
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    return true;
                }
                return false;
            }
        });
        webView.addJavascriptInterface(new HvrBridge(), "HGhubHVR");
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final Button vrButton = new Button(this);
        vrButton.setText("VR");
        vrButton.setTextSize(14);
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        lp.topMargin = dp(16);
        lp.rightMargin = dp(16);
        vrButton.setOnClickListener(v -> showVrDialog());
        root.addView(vrButton, lp);

        // 原生自检控制台入口（渲染库 / 华为 VR 服务 / 插件运行时诊断）。
        final Button diagButton = new Button(this);
        diagButton.setText("诊断");
        diagButton.setTextSize(12);
        diagButton.setOnClickListener(v -> startActivity(
                new Intent(HGhubActivity.this, HomeActivity.class)
                        .putExtra(HomeActivity.EXTRA_CONSOLE, true)));
        final FrameLayout.LayoutParams diagLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        diagLp.topMargin = dp(64);
        diagLp.rightMargin = dp(16);
        root.addView(diagButton, diagLp);

        // 空片库提示 + VR 观影入口说明。
        final android.widget.TextView hint = new android.widget.TextView(this);
        hint.setText(HppNative.isReady()
                ? "在「设置 → 插件」导入内容源；点右上角 VR 输入视频流地址观影"
                : "插件运行时初始化失败；仍可点右上角 VR 输入视频流地址观影");
        hint.setTextSize(11);
        hint.setTextColor(0xFFE8E8E8);
        hint.setBackgroundColor(0x99000000);
        hint.setPadding(dp(10), dp(6), dp(10), dp(6));
        final FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hintLp.bottomMargin = dp(64);
        root.addView(hint, hintLp);

        setContentView(root);
        webView.loadUrl(HUB_URL);
    }

    /** 2D 工具条：输入流地址直接进 VR，或调整立体/操控方式与投屏帧源。 */
    private void showVrDialog() {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(8));

        final EditText urlEdit = new EditText(this);
        urlEdit.setHint("视频流地址（MP4 / HLS m3u8）");
        urlEdit.setSingleLine(true);
        box.addView(urlEdit);

        final EditText titleEdit = new EditText(this);
        titleEdit.setHint("标题（可选）");
        titleEdit.setSingleLine(true);
        box.addView(titleEdit);

        final Spinner stereo = new Spinner(this);
        stereo.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, CastConfig.STEREO_LABELS));
        stereo.setSelection(HvrPlayback.stereoMode(this));
        box.addView(stereo);

        final Spinner control = new Spinner(this);
        control.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, CastConfig.CONTROL_MODE_LABELS));
        control.setSelection(HvrPlayback.controlMode(this));
        box.addView(control);

        new AlertDialog.Builder(this)
                .setTitle("HGhub VR 播放")
                .setView(box)
                .setPositiveButton("进入 VR 播放", (d, w) -> {
                    final String url = urlEdit.getText().toString().trim();
                    if (url.isEmpty()) {
                        Toast.makeText(this, "请输入视频流地址", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final int mode = stereo.getSelectedItemPosition();
                    HvrPlayback.setStereoMode(this, mode);
                    HvrPlayback.setControlMode(this, control.getSelectedItemPosition());
                    playInVr(url, titleEdit.getText().toString().trim(), mode);
                })
                .setNeutralButton("投屏 / 本地影院", (d, w) ->
                        startActivity(new Intent(this, CastLauncherActivity.class)))
                .setNegativeButton("取消", null)
                .show();
    }

    private void playInVr(String url, String title, int stereoMode) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "仅支持 http(s) 视频流；本地文件请使用投屏/本地影院", Toast.LENGTH_LONG).show();
            return;
        }
        HvrPlayback.submit(url, title, stereoMode, false);
        startActivity(new Intent(this, HvrVrActivity.class));
    }

    /** JS 桥：选择插件文件 / 插件列表目录（结果通过 window.__hvrPickDone 回调）。 */
    @JavascriptInterface
    public void startPick(final String cmd, final String callbackId) {
        runOnUiThread(() -> {
            if (pendingPickId != null) {
                finishPick(callbackId, false, "已有文件选择窗口正在打开", null);
                return;
            }
            pendingPickId = callbackId;
            pendingPickCmd = cmd;
            try {
                final boolean directory = "pick_plugin_directory".equals(cmd);
                final Intent intent = new Intent(directory
                        ? Intent.ACTION_OPEN_DOCUMENT_TREE : Intent.ACTION_OPEN_DOCUMENT);
                if (!directory) {
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "application/javascript", "text/javascript", "application/json", "text/plain", "*/*"});
                }
                startActivityForResult(intent, directory ? REQ_PICK_PLUGIN_DIR : REQ_PICK_PLUGIN_FILES);
            } catch (Throwable t) {
                pendingPickId = null;
                finishPick(callbackId, false, "无法打开系统文件选择器: " + t.getMessage(), null);
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_PLUGIN_FILES && requestCode != REQ_PICK_PLUGIN_DIR) return;
        final String id = pendingPickId;
        final String cmd = pendingPickCmd;
        pendingPickId = null;
        pendingPickCmd = null;
        if (id == null) return;
        if (resultCode != RESULT_OK || data == null) {
            finishPick(id, true, null, "{\"ok\":true,\"value\":[]}");
            return;
        }
        final int req = requestCode;
        new Thread(() -> {
            try {
                final JSONArray value = new JSONArray();
                if (req == REQ_PICK_PLUGIN_FILES) {
                    final File dir = new File(getCacheDir(), "hpp-import");
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    final java.util.List<Uri> uris = new java.util.ArrayList<>();
                    if (data.getClipData() != null) {
                        for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                            uris.add(data.getClipData().getItemAt(i).getUri());
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                    for (Uri uri : uris) {
                        value.put(copyUriToDir(uri, dir, displayName(uri)));
                    }
                } else if (data.getData() != null && "pick_plugin_directory".equals(cmd)) {
                    final File dir = new File(getCacheDir(), "hpp-dir-" + System.currentTimeMillis());
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    copyTree(data.getData(), DocumentsContract.getTreeDocumentId(data.getData()), dir, 0, value);
                }
                final JSONObject payload = new JSONObject();
                payload.put("ok", true);
                payload.put("value", value);
                finishPick(id, true, null, payload.toString());
            } catch (Throwable t) {
                finishPick(id, false, "读取所选文件失败: " + t.getMessage(), null);
            }
        }).start();
    }

    private void finishPick(final String callbackId, boolean ok, String message, String payload) {
        final String body = ok ? payload : HppNative.errorResult(message);
        final String js = "window.__hvrPickDone(" + JSONObject.quote(callbackId) + ","
                + JSONObject.quote(body) + ")";
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                final String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Throwable ignored) {
        }
        final String last = uri.getLastPathSegment();
        return last == null ? "plugin.js" : last.replace('/', '_');
    }

    private static String safeName(String name) {
        final String cleaned = name.replaceAll("[^A-Za-z0-9._\\-\u4e00-\u9fa5]", "_");
        return cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..") ? "plugin" : cleaned;
    }

    private String copyUriToDir(Uri uri, File dir, String name) throws IOException {
        File target = new File(dir, safeName(name));
        int index = 1;
        while (target.exists()) target = new File(dir, index++ + "-" + safeName(name));
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(target)) {
            if (in == null) throw new IOException("无法打开 " + uri);
            final byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > 16L * 1024 * 1024) throw new IOException("文件超过 16MB 限制: " + name);
                out.write(buffer, 0, read);
            }
        }
        return target.getAbsolutePath();
    }

    private void copyTree(Uri treeUri, String documentId, File destDir, int depth, JSONArray rootJson)
            throws IOException, JSONException {
        if (depth > 4) return;
        final Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId);
        try (Cursor cursor = getContentResolver().query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                final String id = cursor.getString(0);
                final String name = cursor.getString(1) == null ? "file" : cursor.getString(1);
                final String mime = cursor.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    final File sub = new File(destDir, safeName(name));
                    //noinspection ResultOfMethodCallIgnored
                    sub.mkdirs();
                    copyTree(treeUri, id, sub, depth + 1, rootJson);
                } else {
                    final Uri uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    final String path = copyUriToDir(uri, destDir, name);
                    if (depth == 0 && name.toLowerCase(java.util.Locale.ROOT).endsWith(".json")) {
                        rootJson.put(new JSONObject().put("name", name).put("location", path));
                    }
                }
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null);
    }

    private static String mimeOf(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    /** WebView JS 桥：Tauri 兼容命令 + HVR 播放控制。 */
    public final class HvrBridge {
        @JavascriptInterface
        public String invoke(String cmd, String argsJson) {
            try {
                final JSONObject args = argsJson == null ? new JSONObject() : new JSONObject(argsJson);
                return handle(cmd, args);
            } catch (JSONException e) {
                return error("参数 JSON 无效: " + e.getMessage());
            } catch (Throwable t) {
                Log.e(TAG, "invoke " + cmd + " 失败", t);
                return error(t.getMessage() == null ? t.toString() : t.getMessage());
            }
        }

        private String handle(String cmd, JSONObject args) {
            switch (cmd) {
                case "app_boot":
                    return "{\"strict_security\":true}";
                case "security_set":
                    return String.valueOf(args.optBoolean("strict", true));
                case "list":
                case "library.list":
                    return "[]";
                case "updates.state":
                case "updates.startup":
                    return EMPTY_UPDATE_STATE;
                case "hpp_manage": {
                    // 与桌面端同一个 hghub-hpp 运行时：返回 {"ok":true,"value":...}
                    // 或 {"ok":false,"error":{code,message,...}}，由 hvr-bridge.js 解包。
                    final String action = args.optString("action", "");
                    final JSONObject params = args.optJSONObject("params");
                    return HppNative.dispatch(action, params == null ? "{}" : params.toString());
                }
                case "debug_log":
                    Log.d("HGhubWeb", args.optString("msg", ""));
                    return "null";
                case "set_immersive":
                case "set_orientation":
                case "set_system_bar_color":
                case "plugin:app|exit":
                    return "null";
                case "open_url": {
                    final String url = args.optString("url", "");
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        runOnUiThread(() -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))));
                        return "null";
                    }
                    return error("拒绝打开非 http(s) 链接");
                }
                case "hvr.play": {
                    final String url = args.optString("url", "");
                    final int mode = args.optInt("stereoMode", HvrPlayback.stereoMode(HGhubActivity.this));
                    final String title = args.optString("title", "");
                    runOnUiThread(() -> playInVr(url, title, mode));
                    return "null";
                }
                case "open_external_media": {
                    final String url = args.optString("url", "");
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        return error("仅支持 http(s) 视频地址");
                    }
                    runOnUiThread(() -> playInVr(url, "", HvrPlayback.stereoMode(HGhubActivity.this)));
                    return "null";
                }
                default:
                    // Tauri 事件/窗口插件命令在 WebView 壳里没有对应实现；返回 null 让前端的
                    // listen()/窗口查询安静降级，不把宿主卡在错误态。
                    if (cmd.startsWith("plugin:")) return "null";
                    return error("HVR 宿主未实现命令: " + cmd);
            }
        }

        @JavascriptInterface
        public void play(String url, String title, int stereoMode) {
            playInVr(url, title == null ? "" : title, stereoMode);
        }

        @JavascriptInterface
        public void setStereoMode(int mode) {
            HvrPlayback.setStereoMode(HGhubActivity.this, mode);
        }

        @JavascriptInterface
        public void setControlMode(int mode) {
            HvrPlayback.setControlMode(HGhubActivity.this, mode);
        }

        @JavascriptInterface
        public void recenter() {
            try {
                CastNative.nativeRecenter();
            } catch (Throwable t) {
                Log.w(TAG, "recenter 失败（native 未加载）", t);
            }
        }

        @JavascriptInterface
        public void openCastSettings() {
            runOnUiThread(() -> startActivity(new Intent(HGhubActivity.this, CastLauncherActivity.class)));
        }

        @JavascriptInterface
        public String getState() {
            final JSONObject state = new JSONObject();
            try {
                state.put("host", "hvr-openxr-3.5");
                state.put("stereoMode", HvrPlayback.stereoMode(HGhubActivity.this));
                state.put("controlMode", HvrPlayback.controlMode(HGhubActivity.this));
                state.put("stereoLabels", new org.json.JSONArray(CastConfig.STEREO_LABELS));
            } catch (JSONException ignored) {
            }
            return state.toString();
        }

        private String error(String message) {
            try {
                return new JSONObject().put("__hvr_error", message == null ? "未知错误" : message).toString();
            } catch (JSONException e) {
                return "{\"__hvr_error\":\"未知错误\"}";
            }
        }
    }
}
