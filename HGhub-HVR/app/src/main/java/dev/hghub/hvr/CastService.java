package dev.hghub.hvr;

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
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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
import java.util.List;
import java.util.Locale;

/**
 * 投屏帧源服务，从 PULSAR-Home 的 VrHostService 投屏管线拆分而来。
 *
 * 两种帧源共用同一个 SurfaceTexture（由渲染线程创建并交给本服务）：
 *  - 本机屏幕：MediaProjection -> VirtualDisplay，逻辑与 PULSAR 的 startPhoneProjection /
 *    reattachPhoneVirtualDisplaySurface / resizePhoneVirtualDisplayIfNeeded 一致：
 *    每次授权只 createVirtualDisplay 一次，重新附着时替换 Surface，内容尺寸变化时 resize，
 *    采集长边上限 3200。
 *  - 局域网投屏：TCP 接收 "HVRC" 头 + Annex-B H.264，MediaCodec 硬件解码到同一 Surface。
 *    华为 VR 的 vr_only 模式下手机屏幕本身就是 VR 画面，镜像本机屏幕会自捕获，
 *    因此实际投屏（电脑/另一台手机 → VR 大屏）走这一路。
 */
public final class CastService extends Service {
    private static final String TAG = "HvrCastService";
    private static final String CHANNEL_ID = "hghub_hvr";
    private static final int NOTIFICATION_ID = 2001;

    public static final String ACTION_START_LOCAL = "dev.hghub.hvr.action.START_LOCAL";
    public static final String ACTION_START_REMOTE = "dev.hghub.hvr.action.START_REMOTE";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_PORT = "port";

    private static final int MODE_NONE = 0;
    private static final int MODE_LOCAL = 1;
    private static final int MODE_REMOTE = 2;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private int mode = MODE_NONE;

    // 本机屏幕投屏
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private int captureWidth;
    private int captureHeight;
    private int captureDpi;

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

    @Override
    public void onCreate() {
        super.onCreate();
        CastNative.castService = this;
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
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopLocalProjection();
        stopRemoteServer();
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
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // 前台通知
    // ---------------------------------------------------------------------

    private void startForegroundInternal(boolean withMediaProjection) {
        final NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            final NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "HGhub VR", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        final Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("HGhub VR运行中")
                .setContentText(mode == MODE_REMOTE ? "等待局域网投屏发送端" : "正在采集本机屏幕")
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

        if (texture != null) {
            attachVirtualDisplay();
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
        final DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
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
                    "PulsarHvrCast", captureWidth, captureHeight, captureDpi,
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
        mode = MODE_REMOTE;
        remoteRunning = true;
        try {
            serverSocket = new ServerSocket(port);
        } catch (IOException e) {
            report("端口 " + port + " 监听失败：" + e.getMessage());
            mode = MODE_NONE;
            return;
        }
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
        }, "HvrCastAccept");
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
    // 射线控制回传（可选：发送端读取后可用于控制远端鼠标/触控）
    // ---------------------------------------------------------------------

    void onPointerEvent(int action, float u, float v) {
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
