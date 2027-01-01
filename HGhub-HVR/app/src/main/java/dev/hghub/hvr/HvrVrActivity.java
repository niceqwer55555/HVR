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
    /** 页面有视频在连续取帧时，界面输出降到 75%（960x540），像素处理量约减 44%。 */
    private static final float LIVE_SCALE = 0.75f;
    /** 视频连续取帧时 WebView 视口缩到 1280x720：软件光栅化像素量减半，这是卡不卡的关键。 */
    private static final int LIVE_WEB_W = 1280;
    private static final int LIVE_WEB_H = 720;

    /**
     * VR 大屏适配：WebView 里的 &lt;video&gt; 是独立视频层，View.draw() 拿不到画面，
     * 上传给 OpenXR 的纹理里只有静态封面。这里做两件事：
     * 1. 嗅探 hls.js 拉的插件代理清单地址，页面视频一开始播就交给原生播放器硬解
     *    （4K/8K 片源、色彩由解码器直出，VR 里不再靠 WebView 逐帧抓图）；
     * 2. 交接失败或拿不到清单时，退回把视频逐帧画进 &lt;canvas&gt; 镜像的兜底方案。
     */
    private static final String VR_ADAPT_JS = """
            (function(){
              if(window.__hvrAdapt)return;window.__hvrAdapt=1;
              var s=document.createElement('style');s.id='hvr-adapt';
              // 软件光栅化时毛玻璃最贵，去掉它；其余滤镜/阴影保持页面原样，避免界面偏色。
              s.textContent='video{visibility:hidden!important}'
                +'*{backdrop-filter:none!important;-webkit-backdrop-filter:none!important}';
              (document.head||document.documentElement).appendChild(s);
              // hls.js 用 XHR 取 m3u8：记下 mpegurl 响应的地址，交给原生 HLS 引擎。
              if(!window.__hvrXhr){
                window.__hvrXhr=1;
                var rawOpen=XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open=function(){
                  try{
                    var u=arguments[1],x=this;
                    if(typeof u==='string'&&u.indexOf('/hpp/')>=0){
                      x.addEventListener('loadend',function(){
                        try{
                          var ct=x.getResponseHeader('content-type')||'';
                          var t=x.responseText||'';
                          if(ct.indexOf('mpegurl')>=0&&t.indexOf('#EXTM3U')===0){
                            window.__hvrHls=u;window.__hvrHlsAt=Date.now();
                          }
                        }catch(e){}
                      });
                    }
                  }catch(e){}
                  return rawOpen.apply(this,arguments);
                };
              }
              var br=window.HGhubHVRBridge,canvas=null,video=null,last=0,live=false,handed='',handAt=0;
              function stopMirror(){
                if(canvas){canvas.remove();canvas=null;}
                video=null;
                if(live&&br){live=false;try{br.live(false)}catch(e){}}
              }
              function tick(){
                if(!canvas||!video)return;
                var t=performance.now();
                if(t-last<40){requestAnimationFrame(tick);return;}
                last=t;
                // 视频没真正出帧（暂停/缓冲）时藏起镜像画布，否则整块黑会盖住网页内容。
                if(video.paused||video.readyState<2||!(video.videoWidth>0)){
                  canvas.style.display='none';
                  requestAnimationFrame(tick);
                  return;
                }
                canvas.style.display='block';
                var r=video.getBoundingClientRect();
                if(r.width<40||r.height<40){requestAnimationFrame(tick);return;}
                canvas.style.left=r.left+'px';canvas.style.top=r.top+'px';
                canvas.style.width=r.width+'px';canvas.style.height=r.height+'px';
                var w=Math.min(960,Math.round(r.width));
                var h=Math.max(1,Math.round(w*r.height/Math.max(1,r.width)));
                if(canvas.width!==w||canvas.height!==h){canvas.width=w;canvas.height=h;}
                var vw=video.videoWidth||0,vh=video.videoHeight||0;
                if(vw&&vh){
                  var ctx=canvas.getContext('2d');
                  var k=Math.max(w/vw,h/vh),dw=vw*k,dh=vh*k;
                  try{ctx.drawImage(video,(w-dw)/2,(h-dh)/2,dw,dh);}catch(e){window.__hvrDrawErr=e.message;}
                }
                requestAnimationFrame(tick);
              }
              function startMirror(v){
                video=v;
                canvas=document.createElement('canvas');
                canvas.id='hvr-mirror';
                canvas.style.cssText='position:fixed;left:0;top:0;pointer-events:none;z-index:2147483000;background:#000';
                document.body.appendChild(canvas);
                if(!live&&br){live=true;try{br.live(true)}catch(e){}}
                requestAnimationFrame(tick);
              }
              // 把页面视频交给原生播放器硬解：暂停页面播放（避免双份解码与双声道），
              // 宿主播放失败会自动退回界面并调用 __hvrResumeVideo 恢复页面播放。
              function handoff(v){
                var url=window.__hvrHls;
                if(!br||!v||!url)return false;
                if(url===handed)return false;
                if(Date.now()-(window.__hvrHlsAt||0)>120000)return false;
                handed=url;handAt=Date.now();window.__hvrHold=1;
                window.__hvrLastVideo=v;
                try{v.muted=true;v.pause();}catch(e){}
                if(canvas)stopMirror();
                try{br.autoPlay(url,document.title||'');}catch(e){}
                return true;
              }
              setInterval(function(){
                if(window.__hvrHold)return;
                var vs=document.querySelectorAll('video'),picked=null,big=null,bigA=0;
                for(var i=0;i<vs.length;i++){
                  var v=vs[i];
                  var r=v.getBoundingClientRect();
                  var a=r.width*r.height;
                  var inView=r.bottom>0&&r.top<innerHeight&&r.right>0&&r.left<innerWidth;
                  if(inView&&a>bigA){bigA=a;big=v;}
                  // 详情页/短剧页的播放器常常停在那里等一次点击，VR 里没人去点，所以暂停态也算候选。
                  if(!inView||v.readyState<2)continue;
                  if(a<innerWidth*innerHeight*0.3)continue;
                  picked=v;break;
                }
                if(picked&&picked.paused){
                  try{picked.muted=true;var pp=picked.play();if(pp&&pp.catch)pp.catch(function(){});}catch(e){}
                }
                // 页面视频就绪/在播：优先交接给原生硬解（4K/8K）。
                if(picked&&Date.now()-handAt>4000&&handoff(picked))return;
                // 首页推荐流有时会停在首帧（暂停态），VR 里就是一张静态图：主动拉起播放。
                if(!picked&&big&&bigA>innerWidth*innerHeight*0.3&&big.paused){
                  try{big.muted=false;var pr=big.play();if(pr&&pr.catch)pr.catch(function(){});}catch(e){}
                }
                if(!picked){if(canvas)stopMirror();return;}
                if(picked!==video){if(canvas)stopMirror();startMirror(picked);}
              },1000);
              // 原生播放结束/失败退回界面时恢复页面播放。
              window.__hvrResumeVideo=function(){
                window.__hvrHold=0;
                try{
                  var v=window.__hvrLastVideo;
                  if(v){v.muted=false;var p=v.play();if(p&&p.catch)p.catch(function(){});}
                }catch(e){}
              };
              window.__hvrMirror=function(){
                return {has:!!canvas,w:canvas?canvas.width:0,err:window.__hvrDrawErr||''};
              };
            })()
            """;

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
    private int uiBitmapW;
    private int uiBitmapH;
    private int appliedRotateQ = -1;
    private volatile boolean uiDirty = true;
    /** 页面里有视频在播（画到 canvas 镜像）：UI 帧需要连续刷新，否则 VR 里只有静态一帧。 */
    private volatile boolean liveUi;
    /** WebView 当前是否已按视频播放状态缩到 1280x720 视口。 */
    private boolean webLiveSized;
    private long uiHotUntil = 0L;
    private long lastUiFrameAt = 0L;
    /** 视频取帧耗时统计（每 60 帧打一次日志），用于确认卡顿是否出现在取帧环节。 */
    private long uiCostSum;
    private long uiDrawSum;
    private long uiPixSum;
    private long uiJniSum;
    private int uiCostN;
    private int uiDebugFrames;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean tickRunning;
    private boolean webViewReady;

    // ---- 视频模式 ----
    private Uri videoUri;
    private String videoUrl;
    private String videoTitle;
    /** HLS 本地中转：清单经它交给系统 HLS 引擎（原生硬解，4K/8K）。 */
    private HlsRelay hlsRelay;
    /** 实际交给 MediaPlayer 的地址（HLS 为本地中转地址，其它为原始地址）。 */
    private volatile String playSource;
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

        logDecoderCaps();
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

    /** 退回界面时恢复页面视频播放（交接原生播放时页面视频被暂停了）。 */
    private void resumePageVideo() {
        if (webView == null) return;
        try {
            webView.evaluateJavascript("window.__hvrResumeVideo&&window.__hvrResumeVideo()", null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 记录硬解器的分辨率上限：8K（7680x4320）能否播放完全取决于它，
     * 日志用于解释为什么某个变体被降档。
     */
    private void logDecoderCaps() {
        try {
            final android.media.MediaCodecList list =
                    new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder() || info.getName().contains("secure")) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!"video/avc".equals(type) && !"video/hevc".equals(type)) continue;
                    final android.media.MediaCodecInfo.VideoCapabilities caps =
                            info.getCapabilitiesForType(type).getVideoCapabilities();
                    Log.i(TAG, "硬解 " + info.getName() + " " + type
                            + " 宽 " + caps.getSupportedWidths()
                            + " 高 " + caps.getSupportedHeights()
                            + " 4K=" + supported(caps, 3840, 2160)
                            + " 8K=" + supported(caps, 7680, 4320));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "查询解码能力失败", t);
        }
    }

    private static String supported(android.media.MediaCodecInfo.VideoCapabilities caps, int w, int h) {
        try {
            return String.valueOf(caps.isSizeSupported(w, h));
        } catch (Throwable t) {
            return "查询失败";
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
            applyWebViewLiveSize(liveUi);
            final long now = SystemClock.uptimeMillis();
            final boolean hot = now < uiHotUntil;
            if (liveUi) {
                // 页面有视频在播（画到 canvas 镜像里）：按 ~25fps 连续取帧，VR 里才是动态画面。
                if (now - lastUiFrameAt >= 40) {
                    renderUiFrame();
                    lastUiFrameAt = now;
                    uiDirty = false;
                }
            } else if (uiDirty || hot) {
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
        uiHandler.postDelayed(this::tickUi, liveUi ? 40 : (uiMode ? 80 : 400));
    }

    /**
     * 视频播放时把 WebView 视口缩到 1280x720、停止后恢复 1920x1080。
     * WebView 是软件渲染，视口像素量直接决定每帧光栅化耗时，是"卡不卡"的主因。
     */
    private void applyWebViewLiveSize(boolean live) {
        if (webView == null || webLiveSized == live) return;
        final int w = live ? LIVE_WEB_W : WEB_W;
        final int h = live ? LIVE_WEB_H : WEB_H;
        final FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) webView.getLayoutParams();
        if (lp == null) return;
        webLiveSized = live;
        lp.width = w;
        lp.height = h;
        webView.setLayoutParams(lp);
        Log.i(TAG, "WebView 视口切换为 " + w + "x" + h + (live ? "（视频播放）" : "（界面）"));
    }

    private void ensureUiTarget(int rotateQ) {        final boolean rotated = (rotateQ & 1) == 1;
        // 视频连续取帧时降到 75%（像素量约减 44%），整条取帧+上传链路都快得多，观影看不太出差异。
        final float k = liveUi ? LIVE_SCALE : 1.0f;
        final int outW = Math.round((rotated ? SMALL_H : SMALL_W) * k);
        final int outH = Math.round((rotated ? SMALL_W : SMALL_H) * k);
        if (uiBitmap != null && uiBitmapW == outW && uiBitmapH == outH) return;
        uiBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        uiCanvas = new Canvas(uiBitmap);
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
            final long t0 = SystemClock.uptimeMillis();
            uiCanvas.save();
            uiCanvas.drawColor(0xFF101216);
            switch (q) {
                case 1:
                    uiCanvas.translate(uiBitmapW, 0);
                    uiCanvas.rotate(90);
                    break;
                case 2:
                    uiCanvas.translate(uiBitmapW, uiBitmapH);
                    uiCanvas.rotate(180);
                    break;
                case 3:
                    uiCanvas.translate(0, uiBitmapH);
                    uiCanvas.rotate(270);
                    break;
                default:
                    break;
            }
            // 输出尺寸可能被降采样，缩放系数按输出长边推算，保证画面比例与铺满方式不变。
            final int webW = webLiveSized ? LIVE_WEB_W : WEB_W;
            final float scale = (float) Math.max(uiBitmapW, uiBitmapH) / (float) webW;
            uiCanvas.scale(scale, scale);
            webView.draw(uiCanvas);
            uiCanvas.restore();
            final long tDraw = SystemClock.uptimeMillis();
            CastNative.nativeSetUiBitmap(uiBitmap);
            final long tJni = SystemClock.uptimeMillis();
            final long tPix = tDraw;
            if (uiDebugFrames < 3) {
                ++uiDebugFrames;
                Log.i(TAG, "UI 帧 " + uiBitmapW + "x" + uiBitmapH + " q=" + q
                        + " ready=" + webViewReady + " web=" + webView.getWidth() + "x"
                        + webView.getHeight() + " 中心色=#"
                        + Integer.toHexString(uiBitmap.getPixel(uiBitmapW / 2, uiBitmapH / 2)));
            }
            if (liveUi) {
                uiCostSum += tJni - t0;
                uiDrawSum += tDraw - t0;
                uiPixSum += tPix - tDraw;
                uiJniSum += tJni - tPix;
                if (++uiCostN >= 60) {
                    Log.i(TAG, "取帧耗时 " + String.format("%.1f", uiCostSum / (double) uiCostN)
                            + "ms/帧 @" + uiBitmapW + "x" + uiBitmapH
                            + "（绘制 " + String.format("%.1f", uiDrawSum / (double) uiCostN)
                            + " / 取像素 " + String.format("%.1f", uiPixSum / (double) uiCostN)
                            + " / 上传 " + String.format("%.1f", uiJniSum / (double) uiCostN) + "）");
                    uiCostSum = 0;
                    uiDrawSum = 0;
                    uiPixSum = 0;
                    uiJniSum = 0;
                    uiCostN = 0;
                }
            }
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
        return new float[]{sx * uiScaleToWeb(), sy * uiScaleToWeb()};
    }

    /**
     * 逻辑屏（1280x720）→ WebView 视口坐标的换算系数。
     * 视频播放时 WebView 视口会缩到 1280x720，软件光栅化像素量降到约 44%，直接决定卡不卡。
     */
    private float uiScaleToWeb() {
        return webLiveSized ? ((float) LIVE_WEB_W / (float) SMALL_W)
                : ((float) WEB_W / (float) SMALL_W);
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
        stopHlsRelay();
        playSource = null;
        resumePageVideo();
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
     * 开始播放：http 地址先在线程里解析播放列表（网络请求不能放主线程）。
     *
     * <p>HLS 清单交给 {@link HlsRelay}：只保留最高分辨率的一路（4K/8K），以
     * {@code http://127.0.0.1:port/stream.m3u8} 交给系统 MediaPlayer 的 HLS 引擎，
     * 由平台完成解封装 + MediaCodec 硬解 + OES 纹理，WebView 不再参与取帧。
     */
    private void startVideo() {
        final String url = videoUrl;
        if (url == null || videoUri != null || !url.startsWith("http")) {
            startVideoInner();
            return;
        }
        showStatus("正在准备视频…");
        new Thread(() -> {
            prepareSource(url);
            runOnUiThread(this::startVideoInner);
        }, "hvr-hls").start();
    }

    /** 抓清单并起本地中转；不是 HLS 的地址保持原样直连。 */
    private void prepareSource(String url) {
        HlsRelay relay = null;
        try {
            relay = HlsRelay.open(url);
        } catch (Throwable t) {
            Log.w(TAG, "抓取播放列表失败: " + url, t);
        }
        synchronized (this) {
            stopHlsRelay();
            hlsRelay = relay;
            playSource = relay != null ? relay.localUrl() : url;
        }
        if (relay != null) {
            final StringBuilder sb = new StringBuilder();
            for (HlsRelay.Variant v : relay.variants()) {
                if (sb.length() > 0) sb.append(" / ");
                sb.append(v);
            }
            Log.i(TAG, "HLS 变体（按分辨率降序）: " + sb);
        } else {
            Log.i(TAG, "非 HLS 地址，直接播放: " + url);
        }
    }

    private synchronized void stopHlsRelay() {
        if (hlsRelay != null) {
            hlsRelay.stop();
            hlsRelay = null;
        }
    }

    /** 分辨率超出硬解能力时的逐级降档；降无可降再退回界面。 */
    private void onPlaybackFailed(String detail) {
        final HlsRelay relay = hlsRelay;
        if (relay != null && relay.hasNext()) {
            relay.selectNext();
            Log.w(TAG, "硬解失败，降档重试: " + relay.selectedVariant());
            showStatus("当前分辨率硬解失败，改用 " + relay.selectedVariant() + " 重试…");
            releaseMediaPlayer();
            startVideoInner();
            return;
        }
        showStatus(detail);
        if (autoHandoff) {
            autoHandoff = false;
            Log.w(TAG, "自动交接播放失败，退回原版界面: " + videoUrl);
            uiHandler.postDelayed(this::enterUiMode, 2500);
        }
    }

    /** 打开超时：8K 等超出解码能力的片源常常一直停在 prepared 之前。 */
    private final Runnable prepareTimeout = () -> {
        if (mediaPlayer != null && !HvrPlayback.prepared) {
            Log.w(TAG, "打开视频超时，当前变体可能超出解码能力");
            onPlaybackFailed("视频打开超时（分辨率可能超出设备解码能力）");
        }
    };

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
                // HLS 走本地中转地址（带 .m3u8，系统 HLS 引擎才认），其它地址直连。
                final String source = playSource != null ? playSource : url;
                player.setDataSource(source);
                Log.i(TAG, "播放地址 " + source);
            }
            if (inputSurface != null) player.setSurface(inputSurface);
            player.setLooping(false);
            if (url != null) showStatus("正在打开视频: " + (videoTitle == null ? url : videoTitle));
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                Log.i(TAG, "视频尺寸 " + w + "x" + h);
                CastNative.nativeSetSourceSize(w, h);
            });
            player.setOnPreparedListener(mp -> {
                uiHandler.removeCallbacks(prepareTimeout);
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
                if (autoHandoff) {
                    // 首页推荐流/短剧播完自动回到原版界面，方便继续浏览。
                    autoHandoff = false;
                    uiHandler.postDelayed(this::enterUiMode, 1200);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "MediaPlayer 错误 what=" + what + " extra=" + extra);
                final String detail = "视频播放失败（what=" + what + " extra=" + extra + "）";
                runOnUiThread(() -> onPlaybackFailed(detail));
                return true;
            });
            player.prepareAsync();
            mediaPlayer = player;
            uiHandler.post(mediaPoller);
            uiHandler.postDelayed(prepareTimeout, 9000);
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
        uiHandler.removeCallbacks(prepareTimeout);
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
            stopHlsRelay();
            CastNative.nativeStop();
            nativeStarted = false;
        } else {
            releaseMediaPlayer();
            stopHlsRelay();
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

        /** 页面视频镜像开关：开启后 UI 帧按 ~18fps 连续刷新。 */
        @JavascriptInterface
        public void live(boolean on) {
            runOnUiThread(() -> {
                if (liveUi != on) Log.i(TAG, "页面视频镜像 " + (on ? "开启（连续取帧）" : "关闭"));
                liveUi = on;
                markUiHot(on ? 4000 : 800);
            });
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
