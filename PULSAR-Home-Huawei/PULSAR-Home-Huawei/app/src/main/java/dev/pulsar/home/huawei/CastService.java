package dev.pulsar.home.huawei;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 投屏帧源服务，由 PULSAR-Home 的 VrHostService 投屏管线拆分而来，只保留投屏功能。
 *
 * 两种帧源共用同一个 SurfaceTexture（由 OpenXR 渲染线程创建并交给本服务）：
 *  - 本机屏幕：MediaProjection -> VirtualDisplay，与 PULSAR 的 startPhoneProjection /
 *    reattachPhoneVirtualDisplaySurface / resizePhoneVirtualDisplayIfNeeded 一致：
 *    每次授权只 createVirtualDisplay 一次，重新附着时替换 Surface，内容/屏幕尺寸变化时 resize，
 *    采集长边上限 3200。
 *  - 局域网投屏：TCP 接收 "HVRC" 头 + Annex-B H.264，MediaCodec 硬件解码到同一 Surface。
 *    华为 VR 的 vr_only 模式下手机屏幕本身就是 VR 画面，镜像本机屏幕会自捕获，
 *    因此实际投屏（电脑/另一台手机 → VR 大屏）走这一路。
 *
 * 射线交互：
 *  - 本机投屏：OpenXR 射线点击/拖动/摇杆滚动经无障碍服务注入系统（操作被投屏的应用）。
 *  - 局域网投屏：把 DOWN/MOVE/UP/SCROLL 文本行回传给发送端（控制电脑鼠标/触控）。
 */
public final class CastService extends Service {
    private static final String TAG = "PulsarHomeCast";
    private static final String CHANNEL_ID = "pulsar_home_vr";
    private static final int NOTIFICATION_ID = 2001;

    public static final String ACTION_START_LOCAL = "dev.pulsar.home.huawei.action.START_LOCAL";
    public static final String ACTION_START_REMOTE = "dev.pulsar.home.huawei.action.START_REMOTE";
    public static final String ACTION_START_MEDIA = "dev.pulsar.home.huawei.action.START_MEDIA";
    public static final String ACTION_MEDIA_TOGGLE = "dev.pulsar.home.huawei.action.MEDIA_TOGGLE";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_MEDIA_URL = "mediaUrl";
    public static final String EXTRA_MEDIA_TITLE = "mediaTitle";
    public static final String EXTRA_MEDIA_HEADERS = "mediaHeaders";

    private static final int MODE_NONE = 0;
    private static final int MODE_LOCAL = 1;
    private static final int MODE_REMOTE = 2;
    private static final int MODE_MEDIA = 3;

    /** 最近一条投屏状态，供 VR Activity 状态条显示。 */
    static volatile String lastStatus = "";
    /** 当前是否有投屏/播放源在运行（供 2D 控制台直接进入 VR）。 */
    static volatile boolean active = false;
    /** 局域网/云盘媒体播放状态（供 2D 控制台显示与控制）。 */
    static volatile String mediaTitle = "";
    static volatile boolean mediaPlaying = false;
    static volatile boolean mediaPrepared = false;
    static volatile int mediaDurationMs = 0;

    /** 本地回环 Range 代理：把 SMB / WebDAV / FTP / 云盘文件转成 MediaPlayer 可播的 http://127.0.0.1 URL。 */
    private static LanStreamProxy streamProxy;

    static synchronized LanStreamProxy streamProxy() throws IOException {
        if (streamProxy == null) streamProxy = new LanStreamProxy();
        streamProxy.ensureStarted();
        return streamProxy;
    }

    private static synchronized void stopStreamProxy() {
        if (streamProxy != null) {
            try {
                streamProxy.stop();
            } catch (Throwable ignored) {
            }
            streamProxy = null;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;

    private volatile int mode = MODE_NONE;

    // 本机屏幕投屏
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private int captureWidth;
    private int captureHeight;
    private int captureDpi;

    // 屏幕旋转/尺寸变化时同步调整虚拟显示（与 PULSAR PhoneProjectionSession 一致）
    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}

                @Override public void onDisplayRemoved(int displayId) {}

                @Override public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY && mode == MODE_LOCAL
                            && projection != null) {
                        final int[] spec = defaultCaptureSpec();
                        resizeVirtualDisplay(spec[0], spec[1]);
                    }
                }
            };

    // 共享纹理表面
    private SurfaceTexture texture;
    private volatile Surface surface;

    // 局域网投屏
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean remoteRunning;
    private volatile Socket clientSocket;
    private volatile MediaCodec decoder;
    private volatile int remoteWidth;
    private volatile int remoteHeight;

    // 局域网 / 云盘媒体播放（MediaPlayer -> 同一 SurfaceTexture，走 OpenXR 空间大屏）
    private MediaPlayer player;
    private String mediaUrl;
    private Map<String, String> mediaHeaders;
    private int mediaSourceWidth;
    private int mediaSourceHeight;
    private boolean mediaPointerDown;
    private float mediaDownU;
    private float mediaDownV;
    private float mediaLastU;
    private float mediaLastV;
    private long mediaDownTimeMs;

    // 本机投屏的射线指针状态（全部在主线程处理，保证 DOWN/MOVE/UP 顺序）
    private boolean pointerDown;
    private float pointerDownU, pointerDownV;
    private float pointerLastU, pointerLastV;
    private long pointerDownTimeMs;

    @Override
    public void onCreate() {
        super.onCreate();
        CastNative.castService = this;
        displayManager = getSystemService(DisplayManager.class);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = intent != null ? intent.getAction() : null;
        if (ACTION_START_LOCAL.equals(action)) {
            startForegroundInternal(true);
            final int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            @SuppressWarnings("deprecation")
            final Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            startLocalProjection(resultCode, data);
        } else if (ACTION_START_REMOTE.equals(action)) {
            startForegroundInternal(false);
            startRemoteServer(intent.getIntExtra(EXTRA_PORT, CastConfig.remotePort(this)));
        } else if (ACTION_START_MEDIA.equals(action)) {
            startForegroundInternal(false);
            Map<String, String> headers = null;
            final Object raw = intent.getSerializableExtra(EXTRA_MEDIA_HEADERS);
            if (raw instanceof HashMap) {
                //noinspection unchecked
                headers = (Map<String, String>) raw;
            }
            startMedia(intent.getStringExtra(EXTRA_MEDIA_URL),
                    headers, intent.getStringExtra(EXTRA_MEDIA_TITLE));
        } else if (ACTION_MEDIA_TOGGLE.equals(action)) {
            togglePause();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        stopLocalProjection();
        stopRemoteServer();
        stopMedia();
        stopStreamProxy();
        if (surface != null) {
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
            surface = null;
        }
        texture = null;
        CastNative.resetTexture();
        if (CastNative.castService == this) CastNative.castService = null;
        active = false;
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // 前台通知
    // ---------------------------------------------------------------------

    private void startForegroundInternal(boolean withMediaProjection) {
        final NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            final NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "PULSAR Home VR", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        final Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("PULSAR Home VR 投屏中")
                .setContentText(mode == MODE_REMOTE ? "等待局域网投屏发送端"
                        : mode == MODE_MEDIA ? "正在播放：" + (mediaTitle.isEmpty() ? mediaUrl : mediaTitle)
                        : "正在采集本机屏幕")
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 34) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (withMediaProjection) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            }
            startForeground(NOTIFICATION_ID, notification, type);
        } else if (withMediaProjection) {
            try {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } catch (Throwable t) {
                Log.w(TAG, "startForeground(MEDIA_PROJECTION) 失败，退回普通前台服务", t);
                startForeground(NOTIFICATION_ID, notification);
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    // ---------------------------------------------------------------------
    // 本机屏幕投屏（PULSAR VrHostService 移植）
    // ---------------------------------------------------------------------

    private void startLocalProjection(int resultCode, Intent data) {
        stopRemoteServer();
        stopMedia();
        stopLocalProjection();
        mode = MODE_LOCAL;

        final MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null || data == null) {
            report("缺少投屏授权数据，无法开启本机投屏");
            return;
        }
        final MediaProjection mp = mpm.getMediaProjection(resultCode, data);
        if (mp == null) {
            report("无法取得 MediaProjection（请重新授权）");
            return;
        }
        projection = mp;
        mp.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (projection == mp) {
                    stopLocalProjection();
                    report("系统已结束本机投屏");
                }
            }

            @Override
            public void onCapturedContentResize(int width, int height) {
                // 与 PULSAR 一致：延迟到达的回调不能覆盖更新的旋转尺寸，统一按当前内容尺寸换算。
                if (projection == mp && virtualDisplay != null) {
                    resizeVirtualDisplay(width, height);
                }
            }
        }, mainHandler);

        active = true;
        if (texture != null) {
            attachVirtualDisplay();
        } else {
            report("投屏已授权，等待 OpenXR 渲染线程创建纹理");
        }
    }

    private int[] captureSpec(int width, int height) {
        final int dpi = getResources().getConfiguration().densityDpi;
        final int maxEdge = Math.max(width, height);
        if (maxEdge <= CastConfig.MAX_CAPTURE_EDGE) {
            return new int[]{width, height, dpi};
        }
        final float scale = (float) CastConfig.MAX_CAPTURE_EDGE / maxEdge;
        return new int[]{
                Math.round(width * scale),
                Math.round(height * scale),
                Math.max(160, Math.round(dpi * scale))
        };
    }

    private int[] defaultCaptureSpec() {
        final DisplayManager dm = getSystemService(DisplayManager.class);
        final Point size = new Point();
        if (dm != null) {
            final Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) display.getRealSize(size);
        }
        if (size.x <= 0 || size.y <= 0) {
            size.set(1920, 1080);
        }
        return captureSpec(size.x, size.y);
    }

    /** 渲染线程创建好 SurfaceTexture 后调用（主线程执行）。 */
    void attachSurfaceTexture(SurfaceTexture st) {
        mainHandler.post(() -> {
            texture = st;
            if (surface != null) {
                try {
                    surface.release();
                } catch (Throwable ignored) {
                }
            }
            surface = new Surface(st);
            if (mode == MODE_LOCAL) {
                attachVirtualDisplay();
            } else if (mode == MODE_REMOTE) {
                // Surface 换了：结束当前连接，让发送端重新连入并在新 Surface 上重建解码器。
                closeClient();
            } else if (mode == MODE_MEDIA) {
                // Surface 换了：MediaPlayer 需要重新绑定新 Surface。
                prepareMediaPlayer();
            }
        });
    }

    private void attachVirtualDisplay() {
        if (projection == null || surface == null || texture == null) return;
        try {
            // 每次授权只能 createVirtualDisplay 一次；重新附着时只替换 Surface。
            if (virtualDisplay != null) {
                texture.setDefaultBufferSize(captureWidth, captureHeight);
                virtualDisplay.setSurface(surface);
                return;
            }
            final int[] spec = defaultCaptureSpec();
            captureWidth = spec[0];
            captureHeight = spec[1];
            captureDpi = spec[2];
            texture.setDefaultBufferSize(captureWidth, captureHeight);
            virtualDisplay = projection.createVirtualDisplay(
                    "PulsarHomeCast", captureWidth, captureHeight, captureDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, mainHandler);
            if (virtualDisplay == null) {
                throw new IllegalStateException("createVirtualDisplay 返回空");
            }
            report(String.format(Locale.ROOT, "本机投屏已开启 %dx%d @%ddpi",
                    captureWidth, captureHeight, captureDpi));
            CastNative.nativeSetSourceSize(captureWidth, captureHeight);
        } catch (RuntimeException e) {
            report("创建投屏显示失败：" + e.getMessage());
            stopLocalProjection();
        }
    }

    private void resizeVirtualDisplay(int width, int height) {
        if (virtualDisplay == null) return;
        final int[] spec = captureSpec(width, height);
        if (spec[0] == captureWidth && spec[1] == captureHeight) return;
        try {
            if (texture != null) texture.setDefaultBufferSize(spec[0], spec[1]);
            virtualDisplay.resize(spec[0], spec[1], spec[2]);
            captureWidth = spec[0];
            captureHeight = spec[1];
            captureDpi = spec[2];
            report(String.format(Locale.ROOT, "投屏尺寸更新为 %dx%d @%ddpi",
                    captureWidth, captureHeight, captureDpi));
            CastNative.nativeSetSourceSize(captureWidth, captureHeight);
        } catch (RuntimeException e) {
            report("调整投屏尺寸失败：" + e.getMessage());
            stopLocalProjection();
        }
    }

    private void stopLocalProjection() {
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Throwable ignored) {
            }
            virtualDisplay = null;
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
            projection = null;
        }
        captureWidth = 0;
        captureHeight = 0;
        if (mode == MODE_LOCAL) mode = MODE_NONE;
    }

    // ---------------------------------------------------------------------
    // 局域网投屏接收：HVRC 头 + Annex-B H.264 -> MediaCodec -> Surface
    // ---------------------------------------------------------------------

    private void startRemoteServer(int port) {
        stopLocalProjection();
        stopRemoteServer();
        stopMedia();
        mode = MODE_REMOTE;
        remoteRunning = true;
        try {
            serverSocket = new ServerSocket(port);
        } catch (IOException e) {
            report("端口 " + port + " 监听失败：" + e.getMessage());
            mode = MODE_NONE;
            return;
        }
        active = true;
        report("局域网投屏服务已启动，端口 " + port + "，等待发送端连接");
        acceptThread = new Thread(() -> {
            while (remoteRunning) {
                try {
                    final Socket socket = serverSocket.accept();
                    socket.setTcpNoDelay(true);
                    handleRemoteClient(socket);
                } catch (IOException e) {
                    if (remoteRunning) Log.w(TAG, "accept 结束", e);
                    break;
                }
            }
        }, "PulsarCastAccept");
        acceptThread.start();
    }

    private void handleRemoteClient(Socket socket) {
        try {
            final DataInputStream in = new DataInputStream(
                    new BufferedInputStream(socket.getInputStream(), 256 * 1024));
            final byte[] magic = new byte[4];
            in.readFully(magic);
            if (magic[0] != 'H' || magic[1] != 'V' || magic[2] != 'R' || magic[3] != 'C') {
                report("发送端协议不匹配（需要 HVRC 头）");
                socket.close();
                return;
            }
            final int width = in.readInt();
            final int height = in.readInt();
            in.readInt();  // reserved
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                report("发送端分辨率非法：" + width + "x" + height);
                socket.close();
                return;
            }
            clientSocket = socket;
            remoteWidth = width;
            remoteHeight = height;
            report("发送端已连接 " + socket.getRemoteSocketAddress() + " " + width + "x" + height);

            while (remoteRunning && surface == null) {
                Thread.sleep(20);
            }
            if (surface == null || !remoteRunning) return;
            CastNative.nativeSetSourceSize(width, height);
            runDecoder(socket, in, width, height);
        } catch (Exception e) {
            if (remoteRunning) report("远端投屏连接结束：" + e.getMessage());
        } finally {
            closeClient();
        }
    }

    private void runDecoder(Socket socket, InputStream in, int width, int height) throws IOException {
        final MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        final MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        codec.configure(format, surface, null, 0);
        codec.start();
        decoder = codec;

        final AnnexBFeeder feeder = new AnnexBFeeder();
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        final byte[] readBuffer = new byte[256 * 1024];
        long ptsUs = 0;

        try {
            while (remoteRunning) {
                final int n = in.read(readBuffer);
                if (n < 0) break;
                if (n == 0) continue;
                feeder.append(readBuffer, 0, n);

                final List<byte[]> nals = feeder.takeCompleteNals();
                for (byte[] nal : nals) {
                    if (!remoteRunning) break;
                    int inIndex = codec.dequeueInputBuffer(20_000);
                    if (inIndex < 0) {
                        drainDecoder(codec, info);
                        inIndex = codec.dequeueInputBuffer(20_000);
                    }
                    if (inIndex < 0) continue;  // 解码器忙，丢弃这一帧
                    final ByteBuffer input = codec.getInputBuffer(inIndex);
                    if (input == null) continue;
                    input.clear();
                    input.put(nal);
                    codec.queueInputBuffer(inIndex, 0, nal.length, ptsUs, 0);
                    ptsUs += 16_667;
                }
                drainDecoder(codec, info);
            }
        } finally {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
            if (decoder == codec) decoder = null;
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void drainDecoder(MediaCodec codec, MediaCodec.BufferInfo info) {
        while (true) {
            final int outIndex = codec.dequeueOutputBuffer(info, 0);
            if (outIndex >= 0) {
                // surface 模式：releaseOutputBuffer(true) 即渲染到 SurfaceTexture
                codec.releaseOutputBuffer(outIndex, true);
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                final MediaFormat outFormat = codec.getOutputFormat();
                final int outWidth = outFormat.getInteger(MediaFormat.KEY_WIDTH);
                final int outHeight = outFormat.getInteger(MediaFormat.KEY_HEIGHT);
                if (outWidth > 0 && outHeight > 0 &&
                        (outWidth != remoteWidth || outHeight != remoteHeight)) {
                    remoteWidth = outWidth;
                    remoteHeight = outHeight;
                    CastNative.nativeSetSourceSize(outWidth, outHeight);
                    report("解码分辨率 " + outWidth + "x" + outHeight);
                }
            } else {
                // INFO_TRY_AGAIN_LATER / INFO_OUTPUT_BUFFERS_CHANGED
                break;
            }
        }
    }

    private void closeClient() {
        final MediaCodec codec = decoder;
        decoder = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        final Socket socket = clientSocket;
        clientSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopRemoteServer() {
        remoteRunning = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        closeClient();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (mode == MODE_REMOTE) mode = MODE_NONE;
    }

    // ---------------------------------------------------------------------
    // 局域网 / 云盘媒体播放：MediaPlayer -> 同一 SurfaceTexture (OES)
    // ---------------------------------------------------------------------

    private void startMedia(String url, Map<String, String> headers, String title) {
        stopLocalProjection();
        stopRemoteServer();
        stopMedia();
        if (url == null || url.trim().isEmpty()) {
            report("播放地址为空");
            mode = MODE_NONE;
            active = false;
            return;
        }
        mode = MODE_MEDIA;
        mediaUrl = url.trim();
        mediaHeaders = headers;
        mediaTitle = title == null ? "" : title;
        active = true;
        report("正在打开：" + (mediaTitle.isEmpty() ? mediaUrl : mediaTitle));
        if (surface != null) {
            prepareMediaPlayer();
        }
    }

    /** 释放当前 MediaPlayer，但不改变 mode/mediaUrl（Surface 重新附着时可重建）。 */
    private void releasePlayer() {
        final MediaPlayer p = player;
        player = null;
        mediaPrepared = false;
        mediaPlaying = false;
        mediaDurationMs = 0;
        if (p != null) {
            try {
                p.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                p.stop();
            } catch (Throwable ignored) {
            }
            try {
                p.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void prepareMediaPlayer() {
        if (mode != MODE_MEDIA || surface == null || mediaUrl == null) return;
        releasePlayer();
        final MediaPlayer p = new MediaPlayer();
        player = p;
        try {
            p.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build());
            p.setSurface(surface);
            final Uri uri = Uri.parse(mediaUrl);
            if (mediaHeaders != null && !mediaHeaders.isEmpty()) {
                p.setDataSource(this, uri, mediaHeaders);
            } else {
                p.setDataSource(this, uri);
            }
            p.setOnPreparedListener(mp -> {
                if (player != mp) return;
                mediaPrepared = true;
                mediaDurationMs = Math.max(0, mp.getDuration());
                final int w = mp.getVideoWidth();
                final int h = mp.getVideoHeight();
                if (w > 0 && h > 0) {
                    mediaSourceWidth = w;
                    mediaSourceHeight = h;
                    CastNative.nativeSetSourceSize(w, h);
                }
                mp.start();
                mediaPlaying = true;
                report(String.format(Locale.ROOT, "开始播放 %dx%d", w, h));
            });
            p.setOnVideoSizeChangedListener((mp, w, h) -> {
                if (player != mp || w <= 0 || h <= 0) return;
                mediaSourceWidth = w;
                mediaSourceHeight = h;
                CastNative.nativeSetSourceSize(w, h);
            });
            p.setOnCompletionListener(mp -> {
                if (player == mp) {
                    mediaPlaying = false;
                    report("播放结束");
                }
            });
            p.setOnErrorListener((mp, what, extra) -> {
                if (player == mp) {
                    mediaPlaying = false;
                    report("播放错误 " + what + "/" + extra + "（" + mediaUrl + "）");
                }
                return true;
            });
            p.setOnBufferingUpdateListener((mp, percent) -> {
                if (percent > 0 && percent < 100) report("缓冲中 " + percent + "%");
            });
            p.prepareAsync();
        } catch (Throwable t) {
            report("打开视频失败：" + t.getMessage());
            releasePlayer();
        }
    }

    /** 停止局域网/云盘媒体播放并释放播放器。 */
    private void stopMedia() {
        releasePlayer();
        mediaUrl = null;
        mediaHeaders = null;
        mediaTitle = "";
        mediaSourceWidth = 0;
        mediaSourceHeight = 0;
        if (mode == MODE_MEDIA) mode = MODE_NONE;
        if (mode == MODE_NONE) active = false;
    }

    /** 2D 控制台 / VR 射线点击：切换播放与暂停。 */
    void togglePause() {
        final MediaPlayer p = player;
        if (p == null || mode != MODE_MEDIA) return;
        try {
            if (p.isPlaying()) {
                p.pause();
                mediaPlaying = false;
                report("已暂停：" + mediaTitle);
            } else if (mediaPrepared) {
                p.start();
                mediaPlaying = true;
                report("继续播放：" + mediaTitle);
            }
        } catch (Throwable t) {
            Log.w(TAG, "切换播放/暂停失败", t);
        }
    }

    private void seekMediaBy(int deltaMs) {
        final MediaPlayer p = player;
        if (p == null || mode != MODE_MEDIA || !mediaPrepared) return;
        try {
            final int duration = p.getDuration();
            int target = p.getCurrentPosition() + deltaMs;
            if (target < 0) target = 0;
            if (duration > 0 && target > duration - 500) target = Math.max(0, duration - 500);
            p.seekTo(target);
            report(String.format(Locale.ROOT, "定位到 %d:%02d", target / 60000, (target / 1000) % 60));
        } catch (Throwable t) {
            Log.w(TAG, "定位失败", t);
        }
    }

    private void handleMediaPointer(int action, float u, float v) {
        if (action == 3) {
            // 摇杆上下：快退 / 快进 10 秒
            if (Math.abs(v) > 0.25f) seekMediaBy(v < 0 ? 10000 : -10000);
            return;
        }
        if (action == 0) {
            mediaPointerDown = true;
            mediaDownU = u;
            mediaDownV = v;
            mediaLastU = u;
            mediaLastV = v;
            mediaDownTimeMs = SystemClock.uptimeMillis();
            return;
        }
        if (action == 1) {
            if (mediaPointerDown) {
                mediaLastU = u;
                mediaLastV = v;
            }
            return;
        }
        if (action == 2 && mediaPointerDown) {
            mediaPointerDown = false;
            final float dist = (float) Math.hypot(mediaLastU - mediaDownU, mediaLastV - mediaDownV);
            final long holdMs = SystemClock.uptimeMillis() - mediaDownTimeMs;
            if (dist < 0.04f && holdMs < 700L) {
                // 射线单击画面：切换播放/暂停（与 HVR 投屏版的扳机语义一致）
                togglePause();
            }
        }
    }

    // ---------------------------------------------------------------------
    // 射线交互：本机投屏 -> 无障碍手势注入；局域网投屏 -> 回传发送端
    // ---------------------------------------------------------------------

    /**
     * @param action 0=DOWN, 1=MOVE, 2=UP, 3=SCROLL
     * @param u      单眼画面内归一化 x（0..1）
     * @param v      单眼画面内归一化 y（0..1，向下）
     */
    void onPointerEvent(final int action, final float u, final float v) {
        if (mode == MODE_LOCAL) {
            mainHandler.post(() -> handleLocalPointer(action, u, v));
        } else if (mode == MODE_REMOTE) {
            sendRemotePointer(action, u, v);
        } else if (mode == MODE_MEDIA) {
            mainHandler.post(() -> handleMediaPointer(action, u, v));
        }
    }

    private void handleLocalPointer(int action, float u, float v) {
        if (mode != MODE_LOCAL) return;
        final VrAccessibilityService acc = VrAccessibilityService.getInstance();
        final int stereo = CastConfig.stereoMode(this);

        if (action == 3) {
            // 摇杆上下滚动：转为屏幕上的垂直滑动手势（与 PULSAR swipeFeedNext 等效）
            if (acc == null) return;
            final float amp = Math.max(0.18f, Math.min(0.45f, Math.abs(v) * 0.45f));
            if (v > 0.0f) {
                acc.swipeNormalized(0.5f, 0.5f + amp * 0.5f, 0.5f, 0.5f - amp * 0.5f, 190L);
            } else {
                acc.swipeNormalized(0.5f, 0.5f - amp * 0.5f, 0.5f, 0.5f + amp * 0.5f, 190L);
            }
            return;
        }

        final float[] p = CastConfig.mapPointerToSource(stereo, u, v);
        if (action == 0) {
            pointerDown = true;
            pointerDownU = p[0];
            pointerDownV = p[1];
            pointerLastU = p[0];
            pointerLastV = p[1];
            pointerDownTimeMs = SystemClock.uptimeMillis();
            return;
        }
        if (action == 1) {
            if (pointerDown) {
                pointerLastU = p[0];
                pointerLastV = p[1];
            }
            return;
        }
        if (action == 2) {
            if (!pointerDown) return;
            pointerDown = false;
            final float du = pointerLastU - pointerDownU;
            final float dv = pointerLastV - pointerDownV;
            final float dist = (float) Math.hypot(du, dv);
            final long holdMs = SystemClock.uptimeMillis() - pointerDownTimeMs;
            if (acc == null) return;
            if (dist < 0.035f) {
                acc.tapNormalizedDetailed(pointerDownU, pointerDownV);
            } else {
                final long dur = Math.max(110L, Math.min(600L, holdMs > 0L ? holdMs : 220L));
                acc.swipeNormalized(pointerDownU, pointerDownV, pointerLastU, pointerLastV, dur);
            }
        }
    }

    private void sendRemotePointer(int action, float u, float v) {
        final Socket socket = clientSocket;
        if (mode != MODE_REMOTE || socket == null) return;
        try {
            final OutputStream out = socket.getOutputStream();
            final String line;
            switch (action) {
                case 0:
                    line = String.format(Locale.ROOT, "DOWN %.4f %.4f\n", u, v);
                    break;
                case 1:
                    line = String.format(Locale.ROOT, "MOVE %.4f %.4f\n", u, v);
                    break;
                case 2:
                    line = String.format(Locale.ROOT, "UP %.4f %.4f\n", u, v);
                    break;
                default:
                    line = String.format(Locale.ROOT, "SCROLL 0 %.4f\n", v);
                    break;
            }
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "回传控制指令失败", e);
        }
    }

    void onEngineStatus(String message) {
        Log.i(TAG, "引擎状态：" + message);
    }

    private void report(String message) {
        Log.i(TAG, message);
        lastStatus = message;
    }

    /** 把 Annex-B 字节流切成完整 NAL 单元（每个单元保留自己的起始码）。 */
    private static final class AnnexBFeeder {
        private byte[] buffer = new byte[512 * 1024];
        private int length = 0;

        void append(byte[] data, int offset, int count) {
            if (length + count > buffer.length) {
                int newSize = Math.max(buffer.length * 2, length + count);
                if (newSize > 8 * 1024 * 1024) newSize = 8 * 1024 * 1024;
                buffer = Arrays.copyOf(buffer, newSize);
            }
            int copy = Math.min(count, buffer.length - length);
            if (copy > 0) {
                System.arraycopy(data, offset, buffer, length, copy);
                length += copy;
            }
            if (length == buffer.length) {
                // 异常数据：长期没有起始码，丢弃避免卡死
                length = 0;
            }
        }

        List<byte[]> takeCompleteNals() {
            final List<byte[]> result = new ArrayList<>();
            int first = findStartCode(buffer, 0, length);
            if (first < 0) {
                if (length > 4) {
                    buffer[0] = buffer[length - 3];
                    buffer[1] = buffer[length - 2];
                    buffer[2] = buffer[length - 1];
                    length = 3;
                }
                return result;
            }
            if (first > 0) {
                System.arraycopy(buffer, first, buffer, 0, length - first);
                length -= first;
            }
            while (true) {
                final int next = findStartCode(buffer, 3, length);
                if (next < 0) break;
                result.add(Arrays.copyOfRange(buffer, 0, next));
                System.arraycopy(buffer, next, buffer, 0, length - next);
                length -= next;
            }
            return result;
        }

        private static int findStartCode(byte[] data, int from, int to) {
            for (int i = from; i + 2 < to; i++) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return i;
            }
            return -1;
        }
    }
}
