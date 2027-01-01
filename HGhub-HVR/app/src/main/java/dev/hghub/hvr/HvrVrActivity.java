package dev.hghub.hvr;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;

/**
 * 华为 VR 主入口：默认把 HGhub 原版界面（assets/hghub 的 WebView 前端）直接渲染到
 * OpenXR 空间大屏上，用手柄射线点击/拖动操作，支持界面旋转（默认 90°）、拉远与窗口调节。
 *
 * 实现要点：
 *  - WebView 以典型手机尺寸（1080x1920）在屏幕外布局，软件层（LAYER_TYPE_SOFTWARE）渲染，
 *    定时/交互时用 Canvas 缩放到 720x1280 并按界面旋转角（默认 90°，横屏 1280x720）绘制，
 *    像素上传为 2D 纹理给 OpenXR 大屏（nativeSetUiPixels）。
 *  - 手柄射线/扳机事件由 native 回调（CastNative.onPointerEvent），按同一旋转矩阵逆变换后注入
 *    WebView 触摸（dispatchTouchEvent）；右摇杆上下（action=3）通过 JS 滚动页面滚动容器。
 *  - 点击原版界面中的视频项时，JS 桥（HvrBridge.invoke("hvr.play") / HGhubHVR.play）切换为
 *    MediaPlayer → OES 视频模式；长按 Home 打开 VR 菜单，可切回原版界面或调参数。
 */
public final class HvrVrActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "HvrVrActivity";

    /** 影院模式：本地视频 Uri（SAF，video/*）。不带则显示原版界面或投屏帧源。 */
    public static final String EXTRA_VIDEO_URI = "dev.hghub.hvr.VIDEO_URI";

    private static final String HUB_HOST = "hghub.local";
    private static final String HUB_URL = "https://" + HUB_HOST + "/index.html";
    private static final String EMPTY_UPDATE_STATE =
            "{\"policy\":{\"checkOnStartup\":false,\"autoInstall\":false},"
                    + "\"subscriptions\":[],\"items\":[],\"checks\":[],"
                    + "\"checking\":false,\"changed\":false}";

    /** WebView 以横屏 16:9 视口布局（原版界面按桌面布局渲染），缩放到 1280x720 横屏大窗输出。 */
    private static final int WEB_W = 1920;
    private static final int WEB_H = 1080;
    private static final int SMALL_W = 1280;
    private static final int SMALL_H = 720;
    private static final float UI_SCALE = (float) SMALL_W / (float) WEB_W;

    /**
     * VR 大屏适配：WebView 里的 &lt;video&gt; 用的是独立视频层，View.draw() 截不到，
     * 上传给 OpenXR 的纹理里就是一块黑色，首页「为你推荐」自动播放看起来像没内容。
     * 这里在 VR 内隐藏 &lt;video&gt;、把封面背景层还原成清晰封面；同时监听页面视频，
     * 一旦首页推荐流真的播起来，就把真正可播的地址（本地代理 /hpp/ 地址）交给原生
     * OES 播放器接管，VR 里才有画面。
     */
    private static final String VR_ADAPT_JS =
            "(function(){if(window.__hvrAdapt)return;window.__hvrAdapt=1;"
                    + "var s=document.createElement('style');s.id='hvr-adapt';"
                    + "s.textContent='video{visibility:hidden!important}"
                    + "[class*=\"blur-3xl\"]{filter:blur(10px) brightness(1.2)!important;"
                    + "transform:none!important;opacity:1!important}';"
                    + "document.head.appendChild(s);"
                    // 页面用 blob(MSE) 播视频，原生播不了，所以要记下 media.prepare 返回的
                    // 代理播放地址（http://127.0.0.1:<port>/hpp/<session>/<n>）。
                    + "var mediaUrl='',manualAt=0,handed=false;"
                    + "window.__hvrLog=function(m){try{"
                    + "window.__TAURI_INTERNALS__.invoke('debug_log',{msg:'[HVR] '+m})}catch(e){}};"
                    + "function pick(v){var out=[];(function walk(x,d){"
                    + "if(!x||d>4)return;"
                    + "if(typeof x==='string'){if(x.indexOf('/hpp/')>0)out.push(x);return;}"
                    + "if(Object.prototype.toString.call(x)==='[object Array]'){"
                    + "for(var i=0;i<x.length;i++)walk(x[i],d+1);return;}"
                    + "if(typeof x==='object'){for(var k in x)"
                    + "if(Object.prototype.hasOwnProperty.call(x,k))walk(x[k],d+1);}})(v,0);return out;}"
                    + "var br=window.HGhubHVRBridge;"
                    + "if(br&&!br.__hvrWrapped){br.__hvrWrapped=1;var orig=br.play;"
                    + "br.play=function(){manualAt=Date.now();return orig.apply(br,arguments);};}"
                    + "var ti=window.__TAURI_INTERNALS__;"
                    + "if(ti&&ti.invoke&&!ti.__hvrWrapped){var oi=ti.invoke;ti.__hvrWrapped=1;"
                    + "ti.invoke=function(cmd,args){var r=oi(cmd,args);try{"
                    + "if(cmd==='hpp_manage'&&args&&/^(media|live)\\.prepare$/.test(args.action||'')){"
                    + "r.then(function(res){var u=pick(res);if(u.length)mediaUrl=u[0];});"
                    + "}}catch(e){}return r;};}"
                    // 兜底：直接抓响应地址。页面用 HLS(MSE) 播放，视频本身是 blob，
                    // 原生只能播得到 m3u8 播放列表（MediaPlayer 支持 HLS）或整段视频。
                    + "var playlist='',at=0;"
                    + "var of=window.fetch;"
                    + "if(of&&!window.__hvrFetch){window.__hvrFetch=1;"
                    + "window.fetch=function(u){var p=of.apply(this,arguments);try{"
                    + "p.then(function(r){var ct=(r.headers&&r.headers.get('content-type'))||'';"
                    + "var ru=r.url||'';if(ru.indexOf('/hpp/')<0)return;"
                    + "if(/mpegurl/i.test(ct)){playlist=ru;at=Date.now();window.__hvrPlaylist=ru;}"
                    + "else if(ct.indexOf('video/')===0&&ct.indexOf('mp2t')<0)"
                    + "{mediaUrl=ru;window.__hvrMedia=ru;}});"
                    + "}catch(e){}return p;};}"
                    // hls.js 多数用 XHR 取流，这里也挂上，才能抓到 m3u8/整段视频地址。
                    + "function note(ct,ru){if(!ru||ru.indexOf('/hpp/')<0)return;"
                    + "if(/mpegurl/i.test(ct)){playlist=ru;at=Date.now();window.__hvrPlaylist=ru;"
                    + "if(window.__hvrLog)window.__hvrLog('录制到播放列表 '+ru);}"
                    + "else if(ct.indexOf('video/')===0&&ct.indexOf('mp2t')<0)"
                    + "{mediaUrl=ru;window.__hvrMedia=ru;}}"
                    + "var XO=XMLHttpRequest.prototype.open;"
                    + "if(!window.__hvrXhr){window.__hvrXhr=1;"
                    + "XMLHttpRequest.prototype.open=function(){"
                    + "var self=this;self.addEventListener('load',function(){try{"
                    + "note(self.getResponseHeader('content-type')||'',self.responseURL||'');"
                    + "}catch(e){}});return XO.apply(self,arguments);};}"
                    + "setInterval(function(){"
                    + "if(handed)return;"
                    + "if(!window.HGhubHVRBridge)return;"
                    + "if(Date.now()-manualAt<2500)return;"
                    + "var vs=document.querySelectorAll('video'),url='';"
                    + "for(var i=0;i<vs.length;i++){var v=vs[i];"
                    + "if(v.readyState<2||v.paused||v.currentTime<0.2)continue;"
                    + "var r=v.getBoundingClientRect();"
                    + "if(r.width*r.height<innerWidth*innerHeight*0.4)continue;"
                    + "var src=v.currentSrc||v.src||'';"
                    + "url=src.indexOf('http')===0?src:mediaUrl;break;}"
                    + "if(Date.now()-at<30000&&playlist)url=playlist;"
                    + "if(!url)return;"
                    + "handed=true;"
                    + "if(window.__hvrLog)window.__hvrLog('首页视频交给原生播放 '+url);"
                    + "var t=(document.title||'').replace('HGhub · ','');"
                    + "try{window.HGhubHVRBridge.autoPlay(url,t||'HGhub')}catch(e){}"
                    + "},1000);})()";

    /** 当前由 VR 界面模式（原版 WebView 虚拟大屏）显示，VrHud 用。 */
    static volatile boolean uiModeActive = true;

    private static volatile HvrVrActivity instance;

    private boolean nativeLoaded;
    private boolean nativeStarted;
    private boolean nativeStopping;
    private boolean rendering;
    private boolean keepProcessOnStop;

    private SurfaceView surfaceView;
    private TextView statusView;
    private WebView webView;
    private Surface inputSurface;

    // ---- UI 虚拟大屏帧 ----
    private boolean uiMode = true;
    private Bitmap uiBitmap;
    private Canvas uiCanvas;
    private int[] uiPixels;
    private int uiBitmapW;
    private int uiBitmapH;
    private int appliedRotateQ = -1;
    private volatile boolean uiDirty = true;
    private long uiHotUntil = 0L;
    private long lastUiFrameAt = 0L;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean tickRunning;
    private boolean webViewReady;

    // ---- 视频模式 ----
    private Uri videoUri;
    private String videoUrl;
    private String videoTitle;
    /** 本地化后的 HLS 播放列表路径（为空则直接播原始地址）。 */
    private volatile String localizedSource;
    private MediaPlayer mediaPlayer;
    private boolean playing;
    /** 本次播放是否由首页推荐流自动交接而来（失败时自动退回界面）。 */
    private volatile boolean autoHandoff;

    // ---- 触摸注入状态（主线程）----
    private long touchDownTime;
    private boolean touchActive;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        // VR 里看不到系统音量条，音量键必须落在媒体流上，否则调的是铃声/通话音。
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        final String uriText = getIntent() != null ? getIntent().getStringExtra(EXTRA_VIDEO_URI) : null;
        HvrPlayback.Request pending = null;
        if (uriText != null && !uriText.isEmpty()) {
            videoUri = Uri.parse(uriText);
            videoTitle = "本地视频";
            uiMode = false;
        } else {
            pending = HvrPlayback.take();
            if (pending != null) {
                videoUrl = pending.url;
                videoTitle = pending.title;
                uiMode = false;
            }
        }
        uiModeActive = uiMode;
        HvrPlayback.bind(this);
        VrHud.attach(this);

        final FrameLayout root = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 原版界面 WebView：按手机竖屏尺寸布局在屏幕外，软件渲染后取像素上传 VR 大屏。
        webView = buildWebView();
        final FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(WEB_W, WEB_H);
        wlp.leftMargin = 4000;
        root.addView(webView, wlp);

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
        surfaceView.getHolder().addCallback(this);

        CastNative.configListener = (distance, width, elevationDeg, curvature) ->
                CastConfig.setWindowParams(this, distance, width, elevationDeg, curvature);
        CastNative.surfaceListener = surface -> {
            inputSurface = surface;
            if (!uiMode && (videoUri != null || videoUrl != null)) startVideo();
        };
        CastNative.controlModeListener = mode -> HvrPlayback.setControlMode(this, mode);
        CastNative.overlayPollListener = VrHud::poll;
        CastNative.menuPointerListener = VrHud::onPointer;
        CastNative.barPointerListener = VrHud::onBarPointer;
        CastNative.uiPointerListener = this::onUiPointerEvent;
        CastNative.statusListener = message -> runOnUiThread(() -> {
            if ("进入渲染循环".equals(message)) {
                rendering = true;
                maybeHideStatus();
                return;
            }
            showStatus(message);
        });

        runHuaweiRuntimeUpdate();
        try {
            System.loadLibrary("hghub_hvr");
            nativeLoaded = true;
        } catch (Throwable t) {
            Log.e(TAG, "加载 hghub_hvr 失败", t);
            showStatus("native 库加载失败: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // 原版界面 WebView
    // ---------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private WebView buildWebView() {
        final WebView view = new WebView(this);
        // 开启 WebView 远程调试（chrome://inspect / DevTools 协议），便于排查插件页面问题。
        WebView.setWebContentsDebuggingEnabled(true);
        final WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        view.setBackgroundColor(0xFF101216);
        view.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        view.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                final Uri uri = request.getUrl();
                if (!HUB_HOST.equals(uri.getHost())) return null;
                String path = uri.getPath();
                if (path == null || "/".equals(path)) path = "/index.html";
                final String asset = "hghub" + path;
                if (asset.contains("..")) return notFound();
                try {
                    return new WebResourceResponse(mimeOf(asset), null, getAssets().open(asset));
                } catch (IOException e) {
                    return notFound();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                final Uri uri = request.getUrl();
                if (HUB_HOST.equals(uri.getHost())) return false;
                if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                    final String last = uri.getLastPathSegment();
                    if (last != null && last.endsWith(".m3u8")) {
                        playFromBridge(uri.toString(), last, HvrPlayback.stereoMode(HvrVrActivity.this));
                        return true;
                    }
                }
                return true; // VR 内不跳外部浏览器
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(VR_ADAPT_JS, null);
                markUiHot(2500);
            }
        });
        view.addJavascriptInterface(new UiBridge(), "HGhubHVR");
        HppNative.init(this);
        view.loadUrl(HUB_URL);
        return view;
    }

    private void reloadWebView() {
        if (webView != null) {
            webView.reload();
            markUiHot(2500);
        }
    }

    private void markUiHot(long durationMs) {
        uiHotUntil = SystemClock.uptimeMillis() + durationMs;
        uiDirty = true;
    }

    /** UI 帧定时循环：交互热期内约 8fps，空闲时约 1fps 兜底刷新。 */
    private void startUiTicker() {
        if (tickRunning) return;
        tickRunning = true;
        uiHandler.post(this::tickUi);
    }

    private void tickUi() {
        if (isFinishing() || isDestroyed()) {
            tickRunning = false;
            return;
        }
        if (nativeStarted && uiMode) {
            final long now = SystemClock.uptimeMillis();
            final boolean hot = now < uiHotUntil;
            if (uiDirty || hot) {
                if (uiDirty || now - lastUiFrameAt >= 120) {
                    renderUiFrame();
                    lastUiFrameAt = now;
                    uiDirty = false;
                }
            } else if (now - lastUiFrameAt >= 900) {
                renderUiFrame();
                lastUiFrameAt = now;
            }
        }
        uiHandler.postDelayed(this::tickUi, uiMode ? 80 : 400);
    }

    private void ensureUiTarget(int rotateQ) {
        final boolean rotated = (rotateQ & 1) == 1;
        final int outW = rotated ? SMALL_H : SMALL_W;
        final int outH = rotated ? SMALL_W : SMALL_H;
        if (uiBitmap != null && uiBitmapW == outW && uiBitmapH == outH) return;
        uiBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        uiCanvas = new Canvas(uiBitmap);
        uiPixels = new int[outW * outH];
        uiBitmapW = outW;
        uiBitmapH = outH;
        appliedRotateQ = rotateQ & 3;
    }

    /** 把 WebView 当前内容按界面旋转角画到输出 Bitmap 并上传为 VR 大屏纹理。 */
    private void renderUiFrame() {
        if (webView == null || !webViewReady) return;
        final int q = CastConfig.uiRotateQ(this) & 3;
        final int prevQ = appliedRotateQ;
        ensureUiTarget(q);
        if (prevQ != q && nativeStarted) {
            // 旋转变化后窗口宽高比跟着变（90/270 为横屏，0/180 为竖屏）。
            CastNative.nativeSetSourceSize(uiBitmapW, uiBitmapH);
            markUiHot(1500);
        }
        try {
            uiCanvas.save();
            uiCanvas.drawColor(0xFF101216);
            switch (q) {
                case 1:
                    uiCanvas.translate(SMALL_H, 0);
                    uiCanvas.rotate(90);
                    break;
                case 2:
                    uiCanvas.translate(SMALL_W, SMALL_H);
                    uiCanvas.rotate(180);
                    break;
                case 3:
                    uiCanvas.translate(0, SMALL_W);
                    uiCanvas.rotate(270);
                    break;
                default:
                    break;
            }
            uiCanvas.scale(UI_SCALE, UI_SCALE);
            webView.draw(uiCanvas);
            uiCanvas.restore();
            uiBitmap.getPixels(uiPixels, 0, uiBitmapW, 0, 0, uiBitmapW, uiBitmapH);
            CastNative.nativeSetUiPixels(uiBitmapW, uiBitmapH, uiPixels);
        } catch (Throwable t) {
            Log.w(TAG, "渲染 UI 帧失败", t);
        }
    }

    // ---------------------------------------------------------------------
    // 手柄 → WebView 触摸
    // ---------------------------------------------------------------------

    /** 渲染线程回调：action 0=DOWN,1=MOVE,2=UP,3=SCROLL(v=stickY)。 */
    private void onUiPointerEvent(int action, float u, float v) {
        if (!uiMode) return;
        uiHandler.post(() -> handleUiPointer(action, u, v));
    }

    private void handleUiPointer(int action, float u, float v) {
        if (!uiMode || webView == null) return;
        markUiHot(1600);
        if (action == 3) {
            // 右摇杆上下：滚动原版界面的滚动容器。
            final int dy = Math.round(-v * 220f);
            if (dy != 0) scrollWebView(dy);
            return;
        }
        final int q = CastConfig.uiRotateQ(this) & 3;
        ensureUiTarget(q);
        final float[] p = mapUiToWeb(u, v, q);
        final long now = SystemClock.uptimeMillis();
        final int masked;
        if (action == 0) {
            touchDownTime = now;
            touchActive = true;
            masked = MotionEvent.ACTION_DOWN;
        } else if (action == 1) {
            if (!touchActive) return;
            masked = MotionEvent.ACTION_MOVE;
        } else {
            if (!touchActive) return;
            masked = MotionEvent.ACTION_UP;
            touchActive = false;
        }
        try {
            final MotionEvent ev = MotionEvent.obtain(touchDownTime, now, masked, p[0], p[1], 0);
            webView.dispatchTouchEvent(ev);
            ev.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "注入触摸失败", t);
        }
    }

    /** 大屏 uv（u 左→右，v 上→下）→ WebView 本地像素坐标（按当前旋转角逆变换）。 */
    private float[] mapUiToWeb(float u, float v, int q) {
        final float tx = u * uiBitmapW;
        final float ty = v * uiBitmapH;
        float sx, sy; // 未旋转的小图坐标（720x1280）
        switch (q & 3) {
            case 1:
                sx = ty;
                sy = SMALL_H - tx;
                break;
            case 2:
                sx = SMALL_W - tx;
                sy = SMALL_H - ty;
                break;
            case 3:
                sx = SMALL_W - ty;
                sy = tx;
                break;
            default:
                sx = tx;
                sy = ty;
                break;
        }
        return new float[]{sx / UI_SCALE, sy / UI_SCALE};
    }

    private void scrollWebView(int dy) {
        try {
            final String js = "(function(){var dy=" + dy + ";"
                    + "var el=document.elementFromPoint(innerWidth/2,innerHeight/2);"
                    + "while(el&&el!==document.body){var s=getComputedStyle(el);"
                    + "if(el.scrollHeight>el.clientHeight+4&&(s.overflowY==='auto'||s.overflowY==='scroll'))"
                    + "{el.scrollTop+=dy;return;}el=el.parentElement;}"
                    + "var se=document.scrollingElement||document.documentElement;"
                    + "if(se)se.scrollTop+=dy;})()";
            webView.evaluateJavascript(js, null);
        } catch (Throwable t) {
            Log.w(TAG, "滚动界面失败", t);
        }
    }

    // ---------------------------------------------------------------------
    // 模式切换 / 播放控制
    // ---------------------------------------------------------------------

    /** 切回原版界面虚拟大屏模式（菜单按钮或视频停止时）。 */
    void enterUiMode() {
        if (uiMode) return;
        uiMode = true;
        uiModeActive = true;
        autoHandoff = false;
        releaseMediaPlayer();
        HvrPlayback.prepared = false;
        HvrPlayback.playing = false;
        CastNative.uiPointerListener = this::onUiPointerEvent;
        CastNative.nativeSetUiMode(true);
        if (nativeStarted) {
            final int q = CastConfig.uiRotateQ(this) & 3;
            ensureUiTarget(q);
            CastNative.nativeSetSourceSize(uiBitmapW, uiBitmapH);
            CastNative.nativeSetWindowParams(CastConfig.distance(this), CastConfig.width(this),
                    CastConfig.elevationDeg(this), CastConfig.curvature(this));
        }
        markUiHot(2000);
    }

    /** 切到视频模式并播放指定地址（HUD 历史/键盘、JS 桥、本地 Uri 共用）。 */
    void playFromHud(String url, String title) {
        runOnUiThread(() -> {
            videoUri = null;
            videoUrl = url;
            videoTitle = title == null || title.isEmpty() ? url : title;
            enterVideoMode();
        });
    }

    private void playFromBridge(String url, String title, int stereoMode) {
        if (url == null || url.trim().isEmpty()) return;
        autoHandoff = false;
        videoUri = null;
        videoUrl = url.trim();
        videoTitle = title == null ? "" : title;
        HvrPlayback.setStereoMode(this, stereoMode);
        HvrPlayback.submit(videoUrl, videoTitle, stereoMode, false);
        // 以 pending 为准，保证与 HvrPlayback 状态一致
        enterVideoMode();
    }

    private void enterVideoMode() {
        uiMode = false;
        uiModeActive = false;
        VrHud.close();
        CastNative.uiPointerListener = null;
        CastNative.nativeSetUiMode(false);
        if (nativeStarted) {
            CastNative.nativeSetStereoMode(HvrPlayback.stereoMode(this));
        }
        if (inputSurface != null) {
            startVideo();
        } else {
            showStatus("等待 OpenXR 纹理就绪后播放视频…");
        }
    }

    /**
     * 把 HLS 播放列表落成本地 .m3u8：MediaPlayer 靠后缀/内容判断 HLS，插件的代理地址
     * 形如 http://127.0.0.1:port/hpp/&lt;session&gt;/0?v=0，没有后缀会报 what=1；
     * 同时把相对分片地址补全成绝对地址，MediaPlayer 才能自己取流。
     *
     * @return 本地播放列表路径；不是 m3u8 或下载失败返回 null（回落到原始地址）。
     */
    private String localizePlaylist(String url) {
        if (url == null || !url.startsWith("http")) return null;
        java.net.HttpURLConnection conn = null;
        try {
            final java.net.URL u = new java.net.URL(url);
            conn = (java.net.HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            final String ct = conn.getContentType();
            if (ct == null || !ct.toLowerCase().contains("mpegurl")) return null;
            final java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
            final StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                final String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    text.append(line).append('\n');
                } else {
                    text.append(new java.net.URL(u, trimmed)).append('\n');
                }
            }
            reader.close();
            final java.io.File file = new java.io.File(getCacheDir(), "hvr_playlist.m3u8");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(text.toString().getBytes("UTF-8"));
            }
            Log.i(TAG, "播放列表已保存 " + file + " 长度 " + text.length());
            return file.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "播放列表本地化失败: " + url, t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 渲染线程已创建好 OES 纹理并给出 Surface：用 MediaPlayer 播放视频。 */
    /**
     * 开始播放：http 地址先在线程里把 HLS 播放列表落成本地 .m3u8（网络请求不能放主线程），
     * 再切回主线程创建 MediaPlayer。
     */
    private void startVideo() {
        final String url = videoUrl;
        if (url == null || videoUri != null || !url.startsWith("http")) {
            startVideoInner();
            return;
        }
        showStatus("正在准备视频…");
        new Thread(() -> {
            localizedSource = localizePlaylist(url);
            runOnUiThread(this::startVideoInner);
        }, "hvr-playlist").start();
    }

    private void startVideoInner() {        releaseMediaPlayer();
        HvrPlayback.prepared = false;
        HvrPlayback.playing = false;
        HvrPlayback.positionMs = 0;
        HvrPlayback.durationMs = 0;
        final String url = videoUrl;
        final Uri uri = videoUri;
        if (url == null && uri == null) return;
        HvrPlayback.nowTitle = videoTitle == null ? "" : videoTitle;
        playing = false;
        try {
            final MediaPlayer player = new MediaPlayer();
            if (uri != null) {
                player.setDataSource(this, uri);
            } else {
                // 页面播的是 HLS(m3u8)，代理地址没有 .m3u8 后缀，MediaPlayer 认不出来
                // （what=1），所以优先播本地化后的播放列表。
                player.setDataSource(localizedSource != null ? localizedSource : url);
            }
            if (inputSurface != null) player.setSurface(inputSurface);
            player.setLooping(false);
            if (url != null) showStatus("正在打开视频: " + (videoTitle == null ? url : videoTitle));
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                Log.i(TAG, "视频尺寸 " + w + "x" + h);
                CastNative.nativeSetSourceSize(w, h);
            });
            player.setOnPreparedListener(mp -> {
                Log.i(TAG, "视频准备完成 " + mp.getVideoWidth() + "x" + mp.getVideoHeight());
                CastNative.nativeSetSourceSize(mp.getVideoWidth(), mp.getVideoHeight());
                mp.start();
                playing = true;
                HvrPlayback.prepared = true;
                HvrPlayback.playing = true;
                HvrPlayback.durationMs = Math.max(0, mp.getDuration());
                applyVolume(HvrPlayback.volume(this));
                showStatus("已开始播放 " + mp.getVideoWidth() + "x" + mp.getVideoHeight());
                maybeHideStatus();
            });
            player.setOnCompletionListener(mp -> {
                playing = false;
                HvrPlayback.playing = false;
                HvrPlayback.positionMs = HvrPlayback.durationMs;
                showStatus("播放结束");
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "MediaPlayer 错误 what=" + what + " extra=" + extra);
                final String detail = "视频播放失败（what=" + what + " extra=" + extra + "）";
                runOnUiThread(() -> showStatus(detail));
                if (autoHandoff) {
                    // 自动交接的地址播不了（多为代理取流失败）：退回界面，别停在黑屏。
                    autoHandoff = false;
                    Log.w(TAG, "自动交接播放失败，退回原版界面: " + videoUrl);
                    uiHandler.postDelayed(this::enterUiMode, 2500);
                }
                return true;
            });
            player.prepareAsync();
            mediaPlayer = player;
            uiHandler.post(mediaPoller);
        } catch (Throwable t) {
            Log.e(TAG, "打开视频失败", t);
            showStatus("打开视频失败: " + t.getMessage());
        }
    }

    private final Runnable mediaPoller = new Runnable() {
        @Override
        public void run() {
            final MediaPlayer p = mediaPlayer;
            if (p == null) return;
            try {
                if (HvrPlayback.prepared) {
                    HvrPlayback.positionMs = Math.max(0, p.getCurrentPosition());
                    final int d = p.getDuration();
                    if (d > 0) HvrPlayback.durationMs = d;
                }
                HvrPlayback.playing = playing;
            } catch (Throwable ignored) {
            }
            uiHandler.postDelayed(this, 500);
        }
    };

    void togglePlayPause() {
        runOnUiThread(() -> {
            final MediaPlayer p = mediaPlayer;
            if (p == null) return;
            try {
                if (p.isPlaying()) {
                    p.pause();
                    playing = false;
                } else {
                    p.start();
                    playing = true;
                }
                HvrPlayback.playing = playing;
            } catch (IllegalStateException e) {
                Log.w(TAG, "播放状态切换失败", e);
            }
        });
    }

    void seekToMs(int ms) {
        runOnUiThread(() -> {
            final MediaPlayer p = mediaPlayer;
            if (p == null || !HvrPlayback.prepared) return;
            final int target = Math.max(0, Math.min(Math.max(0, HvrPlayback.durationMs), ms));
            try {
                p.seekTo(target);
                HvrPlayback.positionMs = target;
            } catch (Throwable t) {
                Log.w(TAG, "seek 失败", t);
            }
        });
    }

    void applyVolume(float volume) {
        final MediaPlayer p = mediaPlayer;
        if (p == null) return;
        try {
            p.setVolume(volume, volume);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 音量键：VR 里调系统媒体音量会让华为 VR 弹出 2D 音量层（在眼镜里就是整屏黑一下），
     * 所以这里只调应用内播放增益（与系统音量乘算），并打日志便于确认按键已生效。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        final int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (event.getRepeatCount() == 0 || event.getRepeatCount() % 4 == 0)) {
                stepVolume(key == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void stepVolume(int delta) {
        final float cur = HvrPlayback.volume(this);
        final float next = Math.max(0f, Math.min(1f, cur + delta * 0.1f));
        HvrPlayback.setVolume(this, next);
        Log.i(TAG, "音量键：播放音量 " + Math.round(cur * 100) + "% → "
                + Math.round(next * 100) + "%");
    }

    void exitVr() {
        runOnUiThread(() -> {
            finish();
            // onStop 负责停止 native 并退出进程
        });
    }

    void openHostUi() {
        runOnUiThread(() -> {
            keepProcessOnStop = true;
            stopNativeIfNeeded();
            HvrPlayback.unbind(this);
            try {
                startActivity(new Intent(this, HGhubActivity.class));
            } catch (Throwable t) {
                Log.w(TAG, "打开 2D 宿主失败", t);
            }
            finish();
        });
    }

    /** 供 VrHud 静态调用：重新加载原版界面。 */
    static void requestReloadUi() {
        final HvrVrActivity a = instance;
        if (a != null) a.runOnUiThread(a::reloadWebView);
    }

    /** 供 VrHud 静态调用：切回原版界面模式。 */
    static void requestEnterUiMode() {
        final HvrVrActivity a = instance;
        if (a != null) a.runOnUiThread(a::enterUiMode);
    }

    // ---------------------------------------------------------------------
    // 生命周期 / 渲染
    // ---------------------------------------------------------------------

    /** 屏幕底部状态条：只在不活跃时显示错误与提示。 */
    private void showStatus(String message) {
        if (statusView == null || isFinishing()) return;
        statusView.setText(message);
        statusView.setVisibility(View.VISIBLE);
    }

    private void maybeHideStatus() {
        if (statusView == null) return;
        if (!rendering) return;
        statusView.postDelayed(() -> {
            if (!isFinishing() && rendering && statusView != null) {
                statusView.setVisibility(View.GONE);
            }
        }, 2500);
    }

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

    @Override
    protected void onResume() {
        super.onResume();
        instance = this;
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
        CastNative.nativeStart(holder.getSurface(), width, height, this);
        CastNative.nativeSetWindowParams(CastConfig.distance(this), CastConfig.width(this),
                CastConfig.elevationDeg(this), CastConfig.curvature(this));
        CastNative.nativeSetControlMode(HvrPlayback.controlMode(this));
        CastNative.nativeSetScreenInteract(CastConfig.gazeScreenInteract(this));
        CastConfig.applyVideoParams(this);
        // 观影模式：屏幕下边缘快捷操作条（拉近/拉远/缩放/回中/播放/菜单）。
        CastNative.nativeSetScreenBarOpen(CastConfig.cinemaMode(this));
        // 初始为原版界面虚拟大屏（旋转角决定横竖与宽高比）
        if (uiMode) {
            final int q = CastConfig.uiRotateQ(this) & 3;
            ensureUiTarget(q);
            CastNative.nativeSetSourceSize(uiBitmapW, uiBitmapH);
            CastNative.nativeSetUiMode(true);
        } else {
            CastNative.nativeSetUiMode(false);
            final int stereo = HvrPlayback.stereoMode(this);
            CastNative.nativeSetStereoMode(stereo);
        }
        webViewReady = true;
        markUiHot(3000);
        startUiTicker();
        if (!uiMode && (videoUri != null || videoUrl != null) && inputSurface == null) {
            // surface 回调通常早于 surfaceChanged；此处兜底。
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        webViewReady = false;
    }

    private void releaseMediaPlayer() {
        uiHandler.removeCallbacks(mediaPoller);
        final MediaPlayer p = mediaPlayer;
        mediaPlayer = null;
        if (p == null) return;
        try {
            if (p.isPlaying()) p.stop();
        } catch (Throwable ignored) {
        }
        try {
            p.release();
        } catch (Throwable ignored) {
        }
    }

    private void stopNativeIfNeeded() {
        if (nativeLoaded && nativeStarted && !nativeStopping) {
            nativeStopping = true;
            Log.i(TAG, "停止 OpenXR 渲染");
            releaseMediaPlayer();
            CastNative.nativeStop();
            nativeStarted = false;
        } else {
            releaseMediaPlayer();
        }
    }

    @Override
    protected void onStop() {
        stopNativeIfNeeded();
        HvrPlayback.unbind(this);
        CastNative.configListener = null;
        CastNative.controlModeListener = null;
        CastNative.overlayPollListener = null;
        CastNative.menuPointerListener = null;
        CastNative.barPointerListener = null;
        CastNative.uiPointerListener = null;
        CastNative.statusListener = null;
        VrHud.close();
        if (webView != null) {
            webView.stopLoading();
        }
        if (keepProcessOnStop) {
            super.onStop();
            finish();
            return;
        }
        super.onStop();
        finishAndRemoveTask();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    protected void onDestroy() {
        instance = null;
        uiHandler.removeCallbacksAndMessages(null);
        webViewReady = false;
        if (webView != null) {
            try {
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
        stopNativeIfNeeded();
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // WebView JS 桥（与 HGhubActivity.HvrBridge 同契约，播放改走 VR 视频模式）
    // ---------------------------------------------------------------------

    public final class UiBridge {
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
                        runOnUiThread(() -> playFromBridge(url, "", HvrPlayback.stereoMode(HvrVrActivity.this)));
                        return "null";
                    }
                    return error("拒绝打开非 http(s) 链接");
                }
                case "hvr.play": {
                    final String url = args.optString("url", "");
                    final int mode = args.optInt("stereoMode", HvrPlayback.stereoMode(HvrVrActivity.this));
                    final String title = args.optString("title", "");
                    runOnUiThread(() -> playFromBridge(url, title, mode));
                    return "null";
                }
                case "open_external_media": {
                    final String url = args.optString("url", "");
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        return error("仅支持 http(s) 视频地址");
                    }
                    runOnUiThread(() -> playFromBridge(url, "",
                            HvrPlayback.stereoMode(HvrVrActivity.this)));
                    return "null";
                }
                default:
                    if (cmd.startsWith("plugin:")) return "null";
                    return error("HVR 宿主未实现命令: " + cmd);
            }
        }

        @JavascriptInterface
        public void play(String url, String title, int stereoMode) {
            runOnUiThread(() -> playFromBridge(url, title == null ? "" : title, stereoMode));
        }

        /** 页面首页推荐流自动播放交接：原生播放失败时自动退回界面，用户不会卡在黑屏。 */
        @JavascriptInterface
        public void autoPlay(String url, String title) {
            runOnUiThread(() -> {
                playFromBridge(url, title == null ? "" : title,
                        HvrPlayback.stereoMode(HvrVrActivity.this));
                autoHandoff = true;
            });
        }

        @JavascriptInterface
        public void setStereoMode(int mode) {
            HvrPlayback.setStereoMode(HvrVrActivity.this, mode);
        }

        @JavascriptInterface
        public void setControlMode(int mode) {
            HvrPlayback.setControlMode(HvrVrActivity.this, mode);
        }

        @JavascriptInterface
        public void recenter() {
            try {
                CastNative.nativeRecenter();
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void openCastSettings() {
            runOnUiThread(() -> {
                keepProcessOnStop = true;
                stopNativeIfNeeded();
                try {
                    startActivity(new Intent(HvrVrActivity.this, CastLauncherActivity.class));
                } catch (Throwable ignored) {
                }
                finish();
            });
        }

        @JavascriptInterface
        public String getState() {
            final JSONObject state = new JSONObject();
            try {
                state.put("host", "hvr-openxr-3.5");
                state.put("stereoMode", HvrPlayback.stereoMode(HvrVrActivity.this));
                state.put("controlMode", HvrPlayback.controlMode(HvrVrActivity.this));
                state.put("stereoLabels", new JSONArray(CastConfig.STEREO_LABELS));
            } catch (JSONException ignored) {
            }
            return state.toString();
        }

        /** 文件选择在 VR 内不可用：立即回调失败，避免前端一直等待。 */
        @JavascriptInterface
        public void startPick(final String cmd, final String callbackId) {
            runOnUiThread(() -> {
                if (webView == null) return;
                final String js = "window.__hvrPickDone && window.__hvrPickDone('" + callbackId
                        + "', '{\"ok\":false,\"error\":{\"code\":\"UNSUPPORTED\","
                        + "\"message\":\"VR 内不支持文件选择，请在手机端宿主界面操作\"}}')";
                webView.evaluateJavascript(js, null);
            });
        }

        private String error(String message) {
            try {
                return new JSONObject().put("__hvr_error", message == null ? "未知错误" : message).toString();
            } catch (JSONException e) {
                return "{\"__hvr_error\":\"未知错误\"}";
            }
        }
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
}
