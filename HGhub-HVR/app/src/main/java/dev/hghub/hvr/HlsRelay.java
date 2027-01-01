package dev.hghub.hvr;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 本机 HLS 中转。
 *
 * <p>插件代理给出的播放列表地址形如 {@code http://127.0.0.1:port/hpp/<session>/0?v=0}，
 * 没有 .m3u8 后缀，系统 MediaPlayer 的 HLS 引擎认不出来（实测 what=1 extra=-2147483648）。
 * 这里把清单抓下来，只保留一路最高分辨率变体（4K/8K），再以
 * {@code http://127.0.0.1:port/stream.m3u8} 的形式交给 MediaPlayer：
 * 之后解封装、MediaCodec 硬解、OES 纹理贴屏全部由系统完成，不再依赖 WebView 逐帧抓图。
 *
 * <p>清单里所有子资源地址都已被插件代理改写成 {@code /hpp/...} 绝对地址，因此分片由
 * MediaPlayer 直接向插件代理取，本中转只负责清单本身。
 */
final class HlsRelay {
    private static final String TAG = "HvrHlsRelay";
    /** 直播清单会被 MediaPlayer 反复请求，短缓存避免把插件代理打爆。 */
    private static final long CACHE_MS = 800;

    /** 一路可播变体。 */
    static final class Variant {
        final String url;
        final long bandwidth;
        final int width;
        final int height;
        /** 在原始清单里的块序号（裁剪清单时用，排序后不会变）。 */
        final int masterIndex;

        Variant(String url, long bandwidth, int width, int height, int masterIndex) {
            this.url = url;
            this.bandwidth = bandwidth;
            this.width = width;
            this.height = height;
            this.masterIndex = masterIndex;
        }

        @Override
        public String toString() {
            return (width > 0 ? width + "x" + height : "未知分辨率")
                    + "@" + Math.round(bandwidth / 1000.0) + "kbps";
        }
    }

    private final List<Variant> variants;
    private final String masterText;
    private volatile int selected;
    private volatile String cachedText;
    private volatile long cachedAt;

    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running;

    private HlsRelay(String masterText, List<Variant> variants, int selected) {
        this.masterText = masterText;
        this.variants = variants;
        this.selected = selected;
    }

    /**
     * 抓取清单并按分辨率从高到低排出候选。返回的实例已启动本地中转，可直接交给 MediaPlayer。
     *
     * @param url 插件代理给出的清单地址
     */
    static HlsRelay open(String url) throws IOException {
        final String text = fetchText(url);
        if (text == null || !text.trim().startsWith("#EXTM3U")) return null;
        final List<Variant> all = new ArrayList<>();
        if (text.contains("#EXT-X-STREAM-INF")) {
            all.addAll(parseMaster(text, url));
            all.sort((a, b) -> {
                final long pa = (long) a.width * a.height;
                final long pb = (long) b.width * b.height;
                if (pa != pb) return Long.compare(pb, pa);
                return Long.compare(b.bandwidth, a.bandwidth);
            });
        }
        if (all.isEmpty()) {
            // 已经是媒体清单，直接把它（及分片地址）转给 MediaPlayer。
            all.add(new Variant(url, 0, 0, 0, 0));
        }
        // 直接从硬解器支持的最高一路开始：本机 8K 超限时不会先黑屏等超时。
        int start = 0;
        for (int i = 0; i < all.size(); ++i) {
            if (decodable(all.get(i))) {
                start = i;
                break;
            }
        }
        final HlsRelay relay = new HlsRelay(text, all, start);
        relay.startServer();
        return relay;
    }

    List<Variant> variants() {
        return Collections.unmodifiableList(variants);
    }

    int selectedIndex() {
        return selected;
    }

    Variant selectedVariant() {
        return variants.get(selected);
    }

    boolean hasNext() {
        return nextDecodable(selected + 1) >= 0;
    }

    /** 切到下一路（当前分辨率硬解不了时逐级降档）。 */
    void selectNext() {
        final int next = nextDecodable(selected + 1);
        if (next < 0) return;
        selected = next;
        cachedText = null;
        cachedAt = 0;
        Log.i(TAG, "切换到下一路变体 " + selectedVariant());
    }

    private int nextDecodable(int from) {
        for (int i = from; i < variants.size(); ++i) {
            if (decodable(variants.get(i))) return i;
        }
        return -1;
    }

    /** 该变体是否落在本机硬解器支持的分辨率内（未知分辨率按可播处理）。 */
    private static boolean decodable(Variant v) {
        if (v.width <= 0 || v.height <= 0) return true;
        try {
            final android.media.MediaCodecList list =
                    new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder() || info.getName().contains("secure")) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!"video/avc".equals(type) && !"video/hevc".equals(type)) continue;
                    try {
                        if (info.getCapabilitiesForType(type).getVideoCapabilities()
                                .isSizeSupported(v.width, v.height)) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    String localUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/stream.m3u8";
    }

    void stop() {
        running = false;
        final ServerSocket s = server;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // 本地 HTTP 服务
    // ------------------------------------------------------------------

    private void startServer() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        running = true;
        acceptThread = new Thread(this::acceptLoop, "hvr-hls-relay");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "HLS 中转已启动 " + localUrl() + " 变体数 " + variants.size());
    }

    private void acceptLoop() {
        while (running) {
            final Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept 失败", e);
                break;
            }
            final Thread worker = new Thread(() -> handle(socket), "hvr-hls-conn");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(8000);
            final InputStream in = s.getInputStream();
            final String requestLine = readLine(in);
            if (requestLine == null) return;
            boolean head = requestLine.startsWith("HEAD ");
            // 丢掉请求头（我们只用路径，不关心其它字段）。
            String line;
            do {
                line = readLine(in);
            } while (line != null && !line.isEmpty());

            final byte[] body;
            final String contentType;
            final int status;
            if (requestLine.contains("/stream.m3u8")) {
                body = playlistBytes();
                contentType = "application/vnd.apple.mpegurl";
                status = 200;
            } else {
                body = new byte[0];
                contentType = "text/plain; charset=utf-8";
                status = 404;
            }
            final OutputStream out = s.getOutputStream();
            final String header = "HTTP/1.1 " + (status == 200 ? "200 OK" : "404 Not Found") + "\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(header.getBytes("UTF-8"));
            if (!head) out.write(body);
            out.flush();
        } catch (Throwable t) {
            Log.w(TAG, "响应清单失败", t);
        }
    }

    private byte[] playlistBytes() {
        String text = null;
        final long now = System.currentTimeMillis();
        if (cachedText != null && now - cachedAt < CACHE_MS) text = cachedText;
        if (text == null) {
            try {
                text = buildPlaylist();
            } catch (Throwable t) {
                Log.w(TAG, "刷新清单失败，沿用上次内容", t);
                text = cachedText;
            }
            if (text == null) text = "#EXTM3U\n";
            cachedText = text;
            cachedAt = now;
        }
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String buildPlaylist() throws IOException {
        final Variant v = selectedVariant();
        if (masterText != null && masterText.contains("#EXT-X-STREAM-INF")) {
            // 只保留选中的那一路：MediaPlayer 就不会自己切到低清，4K/8K 片源能保持原分辨率。
            return filterMaster(masterText, v.masterIndex);
        }
        final String text = fetchText(v.url);
        return absolutize(text, v.url);
    }

    // ------------------------------------------------------------------
    // 清单解析
    // ------------------------------------------------------------------

    private static List<Variant> parseMaster(String text, String baseUrl) {
        final List<Variant> out = new ArrayList<>();
        final String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; ++i) {
            final String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
            int width = 0;
            int height = 0;
            long bandwidth = 0;
            for (String part : line.substring("#EXT-X-STREAM-INF:".length()).split(",")) {
                final String[] kv = part.split("=", 2);
                if (kv.length != 2) continue;
                final String key = kv[0].trim().toUpperCase(Locale.ROOT);
                final String value = kv[1].trim().replace("\"", "");
                if ("RESOLUTION".equals(key)) {
                    final String[] wh = value.toLowerCase(Locale.ROOT).split("x");
                    if (wh.length == 2) {
                        try {
                            width = Integer.parseInt(wh[0].trim());
                            height = Integer.parseInt(wh[1].trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } else if ("BANDWIDTH".equals(key)) {
                    try {
                        bandwidth = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            // 下一行非注释行是该变体的清单地址。
            for (int j = i + 1; j < lines.length; ++j) {
                final String uri = lines[j].trim();
                if (uri.isEmpty() || uri.startsWith("#")) continue;
                out.add(new Variant(uri, bandwidth, width, height, out.size()));
                i = j;
                break;
            }
        }
        return out;
    }

    /** 只保留第 keep 路变体，其它块整段丢掉（保留 #EXT-X-MEDIA 等音轨/字幕声明）。 */
    private static String filterMaster(String text, int keep) {
        final StringBuilder out = new StringBuilder(text.length() / 4 + 64);
        final String[] lines = text.split("\n");
        int index = -1;
        boolean skip = false;
        for (String raw : lines) {
            final String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                ++index;
                skip = index != keep;
                if (!skip) out.append(raw).append('\n');
                continue;
            }
            if (skip) {
                if (line.isEmpty()) continue;
                if (line.startsWith("#")) continue;
                skip = false;
                continue;
            }
            if (line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) continue;
            out.append(raw).append('\n');
        }
        return out.toString();
    }

    /** 把相对地址补成绝对地址（正常情况插件代理已改写，这里只是兜底）。 */
    private static String absolutize(String text, String baseUrl) {
        if (text == null) return "#EXTM3U\n";
        final StringBuilder out = new StringBuilder(text.length() + 256);
        for (String raw : text.split("\n")) {
            final String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                out.append(raw).append('\n');
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                out.append(line).append('\n');
            } else {
                out.append(resolve(baseUrl, line)).append('\n');
            }
        }
        return out.toString();
    }

    private static String resolve(String baseUrl, String relative) {
        try {
            return new URL(new URL(baseUrl), relative).toString();
        } catch (IOException e) {
            return relative;
        }
    }

    // ------------------------------------------------------------------
    // 抓取
    // ------------------------------------------------------------------

    private static String fetchText(String url) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "*/*");
            final int code = conn.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);
            final InputStream in = conn.getInputStream();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream(16384);
            final byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            return buf.toString("UTF-8");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readLine(InputStream in) throws IOException {
        final StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return sb.length() == 0 && c < 0 ? null : sb.toString();
    }
}
