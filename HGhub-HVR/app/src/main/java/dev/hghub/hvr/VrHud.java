package dev.hghub.hvr;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * VR 内 HUD：头前固定的设置/播放/内容菜单。手柄射线 + 扳机点击，摇杆与握持键照常调窗口；
 * 长按 Home 开关菜单；注视操控下抬头 1.2 秒或凝视菜单项 0.85 秒驻留点击。
 *
 * 页面：
 *  0 界面    原版界面旋转（默认 90°）、重新加载、距离/宽度/仰角/曲率、复位、退出
 *  1 画面    立体模式、交换眼/翻转/旋转/去黑边、亮度/对比/饱和/色温
 *  2 播放    播放/暂停、快退快进、进度与音量
 *  3 内容    最近播放、输入地址（VR 键盘）
 *  4 输入地址（键盘页，点字符拼 URL）
 *
 * 渲染线程每帧通过 {@link CastNative#onOverlayPoll()} 轮询本类，内容变化时才重绘并上传像素。
 */
public final class VrHud {
    private static final String TAG = "HGhubVrHud";

    static final int MENU_W = 1024;
    static final int MENU_H = 680;

    private static final int TOP_H = 84;
    private static final int ROW_H = 50;
    private static final int BOTTOM_H = 96;
    private static final int MAX_ROWS = (MENU_H - TOP_H - BOTTOM_H) / ROW_H; // 10
    private static final int PAGE_UI = 0;
    private static final int PAGE_VIDEO = 1;
    private static final int PAGE_PLAY = 2;
    private static final int PAGE_CONTENT = 3;
    private static final int PAGE_KEYBOARD = 4;
    private static final int MENU_PAGES = 4;

    private static final String KEYBOARD_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789.:/_-?=&";
    private static final int KB_COLS = 11;
    private static final int KB_TOP = TOP_H + 70;
    private static final int KB_ROWH = 72;
    private static final int KB_MARGIN = 24;

    private static final VrHud INSTANCE = new VrHud();

    // ---- 观影模式快捷条：贴在虚拟大屏下边缘，手柄射线直接点 ----
    static final int BAR_W = 1080;
    static final int BAR_H = 190;
    private static final int BAR_TITLE_H = 52;
    private static final String[] BAR_LABELS = {
            "－ 拉近", "＋ 拉远", "缩小", "放大", "回中", "播放/暂停", "设置菜单", "原版界面", "退出观影"};

    private final Bitmap menuBitmap = Bitmap.createBitmap(MENU_W, MENU_H, Bitmap.Config.ARGB_8888);
    private final int[] menuPixels = new int[MENU_W * MENU_H];
    private final Bitmap barBitmap = Bitmap.createBitmap(BAR_W, BAR_H, Bitmap.Config.ARGB_8888);
    private final int[] barPixels = new int[BAR_W * BAR_H];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Context appContext;
    private volatile boolean menuOpen;
    private volatile boolean menuDirty = true;
    private volatile int page = PAGE_UI;
    private volatile String urlInput = "";
    private volatile boolean barOpen = true;
    private volatile boolean barDirty = true;

    // 菜单输入状态（渲染线程单线程读写）
    private int downRow = -1;
    private int activeSliderRow = -1;
    private int downNav = -1;
    private int downKey = -1;
    private int barDown = -1;

    private long lastAutoRefreshMs = 0L;
    private long lastBarRefreshMs = 0L;

    private VrHud() {}

    public static VrHud getInstance() {
        return INSTANCE;
    }

    public static void attach(Context context) {
        INSTANCE.appContext = context.getApplicationContext();
        if (INSTANCE.urlInput.isEmpty()) {
            INSTANCE.urlInput = context.getApplicationContext()
                    .getSharedPreferences("hghub_hvr", Context.MODE_PRIVATE)
                    .getString("last_url_input", "");
        }
        INSTANCE.menuDirty = true;
        INSTANCE.barDirty = true;
    }

    public static boolean isMenuOpen() {
        return INSTANCE.menuOpen;
    }

    public static int currentPage() {
        return INSTANCE.page;
    }

    /** 打开菜单（默认界面页）。 */
    public static void open(Context context) {
        attach(context);
        INSTANCE.page = PAGE_UI;
        openInternal();
    }

    /** 打开菜单并跳到指定页。 */
    public static void openToPage(Context context, int targetPage) {
        attach(context);
        INSTANCE.page = Math.max(0, Math.min(PAGE_KEYBOARD, targetPage));
        openInternal();
    }

    private static void openInternal() {
        INSTANCE.menuOpen = true;
        INSTANCE.menuDirty = true;
        INSTANCE.downRow = -1;
        INSTANCE.activeSliderRow = -1;
        INSTANCE.downNav = -1;
        INSTANCE.downKey = -1;
        CastNative.nativeSetMenuOpen(true);
    }

    public static void close() {
        if (INSTANCE.menuOpen) {
            INSTANCE.menuOpen = false;
            INSTANCE.downRow = -1;
            INSTANCE.activeSliderRow = -1;
            INSTANCE.downNav = -1;
            INSTANCE.downKey = -1;
            INSTANCE.menuDirty = true;
            CastNative.nativeSetMenuOpen(false);
        }
    }

    /** native 侧开合状态变化（长按 Home / 注视抬头）后同步 Java 状态。 */
    public static void syncMenuState(boolean open) {
        final VrHud h = INSTANCE;
        h.menuOpen = open;
        h.menuDirty = true;
        h.downRow = -1;
        h.activeSliderRow = -1;
        h.downNav = -1;
        h.downKey = -1;
    }

    public static void markMenuDirty() {
        INSTANCE.menuDirty = true;
    }

    /** 渲染线程每帧调用：按需重绘菜单纹理。 */
    public static void poll() {
        final VrHud h = INSTANCE;
        if (h.appContext == null) return;
        h.pollMenu();
        h.pollBar();
    }

    private void pollMenu() {
        // 播放页与内容页随时间变化，每 400ms 自动刷新一次；其余只在脏标记时重绘。
        if (menuOpen && (page == PAGE_PLAY || page == PAGE_CONTENT)) {
            final long now = android.os.SystemClock.uptimeMillis();
            if (now - lastAutoRefreshMs >= 400L) {
                lastAutoRefreshMs = now;
                menuDirty = true;
            }
        }
        if (!menuDirty) return;
        menuDirty = false;
        drawMenu();
        menuBitmap.getPixels(menuPixels, 0, MENU_W, 0, 0, MENU_W, MENU_H);
        CastNative.nativeSetMenuPixels(MENU_W, MENU_H, menuPixels);
    }

    // ---------------------------------------------------------------------
    // 观影模式快捷条（贴在虚拟大屏下边缘）
    // ---------------------------------------------------------------------

    /** 快捷条开关跟随 CastConfig；显示时约 400ms 刷新一次（距离/宽度数值变化）。 */
    private void pollBar() {
        final boolean wanted = CastConfig.cinemaMode(appContext);
        if (wanted != barOpen) {
            barOpen = wanted;
            barDirty = true;
            CastNative.nativeSetScreenBarOpen(wanted);
        }
        if (!barOpen) return;
        if (!barDirty) {
            final long now = android.os.SystemClock.uptimeMillis();
            if (now - lastBarRefreshMs < 400L) return;
            lastBarRefreshMs = now;
        }
        barDirty = false;
        drawBar();
        barBitmap.getPixels(barPixels, 0, BAR_W, 0, 0, BAR_W, BAR_H);
        CastNative.nativeSetScreenBarPixels(BAR_W, BAR_H, barPixels);
    }

    /** 快捷条指针事件（渲染线程回调，u/v 为快捷条左上角原点）。 */
    public static void onBarPointer(int action, float u, float v) {
        final VrHud h = INSTANCE;
        if (h.appContext == null || !h.barOpen) return;
        final int index = barIndexAt(u);
        if (action == 0) {
            h.barDown = index;
            h.barDirty = true;
        } else if (action == 1) {
            if (h.barDown >= 0 && index != h.barDown) {
                h.barDown = -1;
                h.barDirty = true;
            }
        } else {
            if (h.barDown >= 0 && index == h.barDown) h.handleBar(index);
            h.barDown = -1;
            h.barDirty = true;
        }
    }

    private static int barIndexAt(float u) {
        final float clamped = Math.max(0f, Math.min(0.9999f, u));
        return (int) (clamped * BAR_LABELS.length);
    }

    private void handleBar(int index) {
        final Context c = appContext;
        final float distance = CastConfig.distance(c);
        final float width = CastConfig.width(c);
        final float elevation = CastConfig.elevationDeg(c);
        final float curvature = CastConfig.curvature(c);
        switch (index) {
            case 0:
                applyWindow(c, Math.max(0.6f, distance * 0.9f), width, elevation, curvature);
                break;
            case 1:
                applyWindow(c, Math.min(6.0f, distance * 1.1f), width, elevation, curvature);
                break;
            case 2:
                applyWindow(c, distance, Math.max(0.5f, width * 0.9f), elevation, curvature);
                break;
            case 3:
                applyWindow(c, distance, Math.min(4.5f, width * 1.1f), elevation, curvature);
                break;
            case 4:
                // 回中：窗口正对当前头部朝向，仰角归零（保留距离/宽度）。
                applyWindow(c, distance, width, 0f, curvature);
                CastNative.nativeRecenter();
                break;
            case 5:
                HvrPlayback.togglePlayPause();
                break;
            case 6:
                open(c);
                break;
            case 7:
                HvrVrActivity.requestEnterUiMode();
                break;
            default:
                CastConfig.setCinemaMode(c, false);
                break;
        }
        barDirty = true;
    }

    private void drawBar() {
        final Canvas c = new Canvas(barBitmap);
        c.drawColor(Color.TRANSPARENT);
        paint.setStyle(Paint.Style.FILL);
        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(0xE60E1524);
        roundedRect(c, 0, 0, BAR_W, BAR_H, 18, paint);

        paint.setColor(0xFF8CC4FF);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(28);
        c.drawText(String.format(Locale.ROOT, "观影模式 · 距离 %.2fm · 宽度 %.2fm",
                CastConfig.distance(appContext), CastConfig.width(appContext)), 24, 38, paint);
        paint.setTypeface(Typeface.DEFAULT);

        final float cellW = BAR_W / (float) BAR_LABELS.length;
        paint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < BAR_LABELS.length; ++i) {
            final float l = i * cellW + 6;
            final float t = BAR_TITLE_H + 8;
            final float r = l + cellW - 12;
            final float b = BAR_H - 12;
            paint.setColor(i == barDown ? 0xFF2E7BFF : 0xFF1A2740);
            roundedRect(c, l, t, r, b, 12, paint);
            paint.setColor(0xFFDCE8FF);
            // 按按钮宽度自适应字号，避免"播放/暂停"这类四五个字挤在一起。
            final String label = BAR_LABELS[i];
            float textSize = 26f;
            final float maxTextWidth = cellW - 20f;
            if (label.length() * textSize > maxTextWidth) {
                textSize = Math.max(16f, maxTextWidth / label.length());
            }
            paint.setTextSize(textSize);
            c.drawText(label, (l + r) * 0.5f, (t + b) * 0.5f + textSize * 0.36f, paint);
        }
        paint.setTextAlign(Paint.Align.LEFT);
    }

    // ---------------------------------------------------------------------
    // 指针事件
    // ---------------------------------------------------------------------

    public static void onPointer(int action, float u, float v) {
        final VrHud h = INSTANCE;
        if (!h.menuOpen || h.appContext == null) return;
        final float x = u * MENU_W;
        final float y = v * MENU_H;
        if (h.page == PAGE_KEYBOARD) {
            h.onKeyboardPointer(action, x, y);
            return;
        }
        if (action == 0) {
            h.downRow = -1;
            h.activeSliderRow = -1;
            h.downNav = -1;
            if (y >= MENU_H - BOTTOM_H) {
                h.downNav = navIndexAt(x);
            } else if (y >= TOP_H) {
                final int row = (int) ((y - TOP_H) / ROW_H);
                if (row >= 0 && row < MAX_ROWS) {
                    h.downRow = row;
                    final List<MenuItem> items = h.buildPage(h.page);
                    if (row < items.size() && items.get(row).kind == MenuItem.SLIDER) {
                        h.activeSliderRow = row;
                        items.get(row).applySliderX(x);
                        h.menuDirty = true;
                    }
                }
            }
        } else if (action == 1) {
            if (h.activeSliderRow >= 0) {
                final List<MenuItem> items = h.buildPage(h.page);
                if (h.activeSliderRow < items.size()) {
                    items.get(h.activeSliderRow).applySliderX(x);
                    h.menuDirty = true;
                }
            } else if (h.downNav >= 0) {
                h.downNav = (navIndexAt(x) == h.downNav) ? h.downNav : -1;
            } else if (h.downRow >= 0 && y >= TOP_H) {
                final int row = (int) ((y - TOP_H) / ROW_H);
                if (row != h.downRow) h.downRow = -1;
            }
        } else if (action == 2) {
            if (h.downNav >= 0 && navIndexAt(x) == h.downNav) {
                h.handleNav(h.downNav);
            } else if (h.downRow >= 0 && h.activeSliderRow < 0) {
                final List<MenuItem> items = h.buildPage(h.page);
                if (h.downRow < items.size()) {
                    items.get(h.downRow).onClick.run();
                }
            }
            h.downRow = -1;
            h.activeSliderRow = -1;
            h.downNav = -1;
            h.menuDirty = true;
        }
    }

    private void handleNav(int nav) {
        if (page == PAGE_KEYBOARD) {
            if (nav == 0) {
                page = PAGE_CONTENT;
            } else if (nav == 1) {
                confirmUrl();
            } else {
                close();
            }
            return;
        }
        if (nav == 0) page = (page + MENU_PAGES - 1) % MENU_PAGES;
        else if (nav == 1) page = (page + 1) % MENU_PAGES;
        else close();
    }

    private void confirmUrl() {
        final String url = urlInput == null ? "" : urlInput.trim();
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("rtsp://")
                || url.startsWith("content://")) {
            getPrefs().edit().putString("last_url_input", url).apply();
            HvrPlayback.play(appContext, url, "");
            page = PAGE_PLAY;
            close();
        } else {
            page = PAGE_KEYBOARD;
            menuDirty = true;
        }
    }

    private SharedPreferences getPrefs() {
        return appContext.getSharedPreferences("hghub_hvr", Context.MODE_PRIVATE);
    }

    private static int navIndexAt(float x) {
        if (x < MENU_W * 0.34f) return 0;
        if (x < MENU_W * 0.68f) return 1;
        return 2;
    }

    // ---------------------------------------------------------------------
    // 键盘页指针
    // ---------------------------------------------------------------------

    private void onKeyboardPointer(int action, float x, float y) {
        if (action == 0) {
            downKey = -1;
            downNav = -1;
            if (y >= MENU_H - BOTTOM_H) {
                downNav = navIndexAt(x);
            } else if (y >= KB_TOP && y < KB_TOP + KB_ROWH * 4) {
                final float cellW = (MENU_W - KB_MARGIN * 2) / (float) KB_COLS;
                final int col = (int) ((x - KB_MARGIN) / cellW);
                final int row = (int) ((y - KB_TOP) / KB_ROWH);
                if (col >= 0 && col < KB_COLS && row >= 0 && row < 4) {
                    final int idx = row * KB_COLS + col;
                    if (idx < KEYBOARD_CHARS.length()) downKey = idx;
                }
            } else if (y >= KB_TOP + KB_ROWH * 4 + 10 && y < KB_TOP + KB_ROWH * 4 + 66) {
                // 功能行：退格 / 清空
                final float btnW = (MENU_W - KB_MARGIN * 2 - 20) * 0.5f;
                if (x >= KB_MARGIN && x <= KB_MARGIN + btnW) {
                    downKey = -2; // 退格
                } else if (x >= MENU_W - KB_MARGIN - btnW && x <= MENU_W - KB_MARGIN) {
                    downKey = -3; // 清空
                }
            }
        } else if (action == 1) {
            if (downKey >= 0 && downKey < KEYBOARD_CHARS.length()) {
                final float cellW = (MENU_W - KB_MARGIN * 2) / (float) KB_COLS;
                final int col = (int) ((x - KB_MARGIN) / cellW);
                final int row = (int) ((y - KB_TOP) / KB_ROWH);
                if (row < 0 || row >= 4 || col < 0 || col >= KB_COLS
                        || row * KB_COLS + col != downKey) {
                    downKey = -1;
                }
            } else if (downKey == -2 || downKey == -3) {
                if (y < KB_TOP + KB_ROWH * 4 + 10 || y > KB_TOP + KB_ROWH * 4 + 66) downKey = -1;
            }
            if (downNav >= 0 && navIndexAt(x) != downNav) downNav = -1;
        } else if (action == 2) {
            if (downKey >= 0 && downKey < KEYBOARD_CHARS.length()) {
                if (urlInput.length() < 240) urlInput += KEYBOARD_CHARS.charAt(downKey);
                menuDirty = true;
            } else if (downKey == -2) {
                if (!urlInput.isEmpty()) urlInput = urlInput.substring(0, urlInput.length() - 1);
                menuDirty = true;
            } else if (downKey == -3) {
                urlInput = "";
                menuDirty = true;
            } else if (downNav >= 0 && navIndexAt(x) == downNav) {
                handleNav(downNav);
            }
            downKey = -1;
            downNav = -1;
        }
    }

    // ---------------------------------------------------------------------
    // 绘制
    // ---------------------------------------------------------------------

    private void drawMenu() {
        final Canvas c = new Canvas(menuBitmap);
        c.drawColor(Color.TRANSPARENT);
        paint.setTypeface(Typeface.DEFAULT);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.LEFT);

        paint.setColor(0xF0101624);
        roundedRect(c, 0, 0, MENU_W, MENU_H, 22, paint);
        paint.setColor(0xFF1A2740);
        roundedRect(c, 8, 8, MENU_W - 16, TOP_H - 16, 14, paint);

        final String[] pageNames = {"界面与窗口", "画面与立体", "播放", "内容与地址", "输入视频地址"};
        paint.setColor(0xFF8CC4FF);
        paint.setTextSize(32);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        c.drawText("HGhub VR · " + pageNames[page], 28, 54, paint);
        paint.setColor(0xFFB8C8E0);
        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(24);
        if (page != PAGE_KEYBOARD) {
            c.drawText(String.format(Locale.ROOT, "%d / %d", page + 1, MENU_PAGES),
                    MENU_W - 110, 54, paint);
        } else {
            c.drawText("键盘", MENU_W - 110, 54, paint);
        }

        if (page == PAGE_KEYBOARD) {
            drawKeyboard(c);
        } else {
            drawRows(c);
        }
        drawBottomNav(c);
    }

    private void drawRows(Canvas c) {
        final List<MenuItem> items = buildPage(page);
        for (int i = 0; i < items.size() && i < MAX_ROWS; ++i) {
            final MenuItem item = items.get(i);
            final float top = TOP_H + i * ROW_H;
            if ((i & 1) == 1) {
                paint.setColor(0x0CFFFFFF);
                c.drawRect(12, top, MENU_W - 12, top + ROW_H, paint);
            }
            if (i == downRow || i == activeSliderRow) {
                paint.setColor(0x222E7BFF);
                c.drawRect(12, top, MENU_W - 12, top + ROW_H, paint);
            }
            paint.setColor(item.kind == MenuItem.READONLY ? 0xFF8FA4C4 : 0xFFE4ECF8);
            paint.setTextSize(25);
            c.drawText(item.label, 28, top + 32, paint);

            if (item.kind == MenuItem.SLIDER) {
                final float barX = MENU_W * 0.46f;
                final float barW = MENU_W * 0.38f;
                final float barY = top + 20;
                paint.setColor(0xFF2A3552);
                roundedRect(c, barX, barY, barX + barW, barY + 12, 6, paint);
                paint.setColor(0xFF58A6FF);
                roundedRect(c, barX, barY, barX + barW * item.fraction(), barY + 12, 6, paint);
                paint.setColor(0xFF8CC4FF);
                paint.setTextSize(23);
                c.drawText(item.valueText, barX + barW + 14, top + 32, paint);
            } else {
                paint.setColor(item.kind == MenuItem.READONLY ? 0xFF8FA4C4 : 0xFF7CE0C8);
                paint.setTextSize(25);
                c.drawText(item.valueText, MENU_W * 0.46f, top + 32, paint);
            }
        }
    }

    private void drawKeyboard(Canvas c) {
        final float boxTop = TOP_H + 8;
        paint.setColor(0xFF0A101C);
        roundedRect(c, KB_MARGIN, boxTop, MENU_W - KB_MARGIN, boxTop + 54, 10, paint);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(26);
        String shown = urlInput == null ? "" : urlInput;
        if (shown.isEmpty()) {
            paint.setColor(0xFF7A8CA8);
            c.drawText("点下方字符输入地址（http:// 或 content://…）", KB_MARGIN + 14, boxTop + 36, paint);
        } else {
            if (shown.length() > 42) shown = "…" + shown.substring(shown.length() - 41);
            paint.setColor(0xFFDCE8FF);
            c.drawText(shown, KB_MARGIN + 14, boxTop + 36, paint);
        }

        final float cellW = (MENU_W - KB_MARGIN * 2) / (float) KB_COLS;
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < KEYBOARD_CHARS.length(); ++i) {
            final int col = i % KB_COLS;
            final int row = i / KB_COLS;
            final float l = KB_MARGIN + col * cellW + 4;
            final float t = KB_TOP + row * KB_ROWH + 6;
            final float r = l + cellW - 8;
            final float b = t + KB_ROWH - 12;
            paint.setColor(i == downKey ? 0xFF2E7BFF : 0xFF1A2740);
            roundedRect(c, l, t, r, b, 10, paint);
            paint.setColor(0xFFDCE8FF);
            paint.setTextSize(30);
            c.drawText(String.valueOf(KEYBOARD_CHARS.charAt(i)), (l + r) * 0.5f, t + 46, paint);
        }

        final float fnTop = KB_TOP + KB_ROWH * 4 + 10;
        final float btnW = (MENU_W - KB_MARGIN * 2 - 20) * 0.5f;
        drawButton(c, KB_MARGIN, fnTop, KB_MARGIN + btnW, fnTop + 56, "⌫ 退格");
        drawButton(c, MENU_W - KB_MARGIN - btnW, fnTop, MENU_W - KB_MARGIN, fnTop + 56, "清空");
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setTypeface(Typeface.DEFAULT);
    }

    private void drawButton(Canvas c, float l, float t, float r, float b, String text) {
        paint.setColor(0xFF1A2740);
        roundedRect(c, l, t, r, b, 10, paint);
        paint.setColor(0xFFDCE8FF);
        paint.setTextSize(26);
        c.drawText(text, (l + r) * 0.5f, t + 38, paint);
    }

    private void drawBottomNav(Canvas c) {
        paint.setColor(0xFF1A2740);
        roundedRect(c, 8, MENU_H - BOTTOM_H + 6, MENU_W - 8, MENU_H - 8, 14, paint);
        paint.setColor(0xFFDCE8FF);
        paint.setTextSize(27);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.LEFT);
        if (page == PAGE_KEYBOARD) {
            c.drawText("取消", 150, MENU_H - 38, paint);
            c.drawText("打开地址 ▶", MENU_W * 0.34f, MENU_H - 38, paint);
            paint.setColor(0xFFFFB4A8);
            c.drawText("关闭菜单 ✕", MENU_W * 0.70f, MENU_H - 38, paint);
        } else {
            c.drawText("◀ 上一页", 48, MENU_H - 38, paint);
            c.drawText("下一页 ▶", MENU_W * 0.38f, MENU_H - 38, paint);
            paint.setColor(0xFFFFB4A8);
            c.drawText("关闭菜单 ✕", MENU_W * 0.72f, MENU_H - 38, paint);
        }
        paint.setTypeface(Typeface.DEFAULT);
    }

    private static void roundedRect(Canvas c, float l, float t, float r, float b,
                                    float radius, Paint p) {
        c.drawRoundRect(new RectF(l, t, r, b), radius, radius, p);
    }

    // ---------------------------------------------------------------------
    // 菜单项定义
    // ---------------------------------------------------------------------

    private static final class MenuItem {
        static final int ACTION = 0;
        static final int SLIDER = 1;
        static final int TOGGLE = 2;
        static final int BUTTON = 3;
        static final int READONLY = 4;

        final String label;
        final int kind;
        final Runnable onClick;
        final float min, max;
        final FloatConsumer onSlider;

        String valueText;
        float value;

        MenuItem(String label, String valueText, int kind, Runnable onClick) {
            this(label, valueText, kind, onClick, 0f, 1f, null);
        }

        MenuItem(String label, int kind, float value, float min, float max,
                 FloatConsumer onSlider, java.util.function.Function<Float, String> formatter) {
            this(label, formatter.apply(value), kind, null, min, max, onSlider);
            this.value = value;
        }

        MenuItem(String label, String valueText, int kind, Runnable onClick,
                 float min, float max, FloatConsumer onSlider) {
            this.label = label;
            this.valueText = valueText;
            this.kind = kind;
            this.onClick = onClick;
            this.min = min;
            this.max = max;
            this.onSlider = onSlider;
        }

        float fraction() {
            return max > min ? Math.max(0f, Math.min(1f, (value - min) / (max - min))) : 0f;
        }

        void applySliderX(float canvasX) {
            if (onSlider == null) return;
            final float barX = MENU_W * 0.46f;
            final float barW = MENU_W * 0.38f;
            final float frac = Math.max(0f, Math.min(1f, (canvasX - barX) / barW));
            value = min + (max - min) * frac;
            onSlider.accept(value);
        }
    }

    private interface BoolConsumer {
        void accept(Context c, boolean v);
    }

    private interface FloatConsumer {
        void accept(float value);
    }

    private static MenuItem toggle(String label, Context c, boolean current, BoolConsumer setter) {
        return new MenuItem(label, current ? "开启" : "关闭", MenuItem.TOGGLE,
                () -> setter.accept(c, !current));
    }

    private static void applyWindow(Context c, float distance, float width, float elevationDeg,
                                    float curvature) {
        CastConfig.setWindowParams(c, distance, width, elevationDeg, curvature);
        CastNative.nativeSetWindowParams(distance, width, elevationDeg, curvature);
    }

    private List<MenuItem> buildPage(int p) {
        final Context c = appContext;
        final List<MenuItem> items = new ArrayList<>();
        final java.util.function.Function<Float, String> f2 = v -> String.format(Locale.ROOT, "%.2f", v);
        final java.util.function.Function<Float, String> f0 = v -> String.format(Locale.ROOT, "%.0f", v);
        final java.util.function.Function<Float, String> fm =
                v -> String.format(Locale.ROOT, "%d:%02d", (Math.round(v) / 60000),
                        (Math.round(v) / 1000) % 60);

        if (p == PAGE_UI) {
            items.add(new MenuItem("界面旋转", (CastConfig.uiRotateQ(c) * 90) + "°", MenuItem.ACTION,
                    () -> CastConfig.setUiRotateQ(c, (CastConfig.uiRotateQ(c) + 1) & 3)));
            items.add(new MenuItem("重新加载界面", "刷新", MenuItem.BUTTON,
                    HvrVrActivity::requestReloadUi));
            items.add(new MenuItem("观看距离", MenuItem.SLIDER, CastConfig.distance(c), 0.6f, 6.0f,
                    v -> applyWindow(c, v, CastConfig.width(c), CastConfig.elevationDeg(c),
                            CastConfig.curvature(c)), f2));
            items.add(new MenuItem("屏幕宽度", MenuItem.SLIDER, CastConfig.width(c), 0.5f, 4.5f,
                    v -> applyWindow(c, CastConfig.distance(c), v, CastConfig.elevationDeg(c),
                            CastConfig.curvature(c)), f2));
            items.add(new MenuItem("屏幕仰角", MenuItem.SLIDER, CastConfig.elevationDeg(c),
                    -60f, 60f, v -> applyWindow(c, CastConfig.distance(c), CastConfig.width(c),
                    v, CastConfig.curvature(c)), f0));
            items.add(new MenuItem("屏幕曲率", MenuItem.SLIDER, CastConfig.curvature(c), 0f, 1f,
                    v -> applyWindow(c, CastConfig.distance(c), CastConfig.width(c),
                            CastConfig.elevationDeg(c), v), f2));
            items.add(new MenuItem("窗口回到正前方", "执行", MenuItem.BUTTON,
                    CastNative::nativeRecenter));
            items.add(new MenuItem("回到原版界面", "界面模式", MenuItem.BUTTON,
                    HvrVrActivity::requestEnterUiMode));
            items.add(new MenuItem("退出 VR", "返回 Glass Home", MenuItem.BUTTON,
                    HvrPlayback::exitVr));
            items.add(new MenuItem("返回手机端界面", "投屏 / 网页宿主", MenuItem.BUTTON,
                    HvrPlayback::openHostUi));
        } else if (p == PAGE_VIDEO) {
            items.add(new MenuItem("立体 / 投影模式",
                    CastConfig.STEREO_LABELS[CastConfig.stereoMode(c)], MenuItem.ACTION,
                    () -> HvrPlayback.setStereoMode(c,
                            (CastConfig.stereoMode(c) + 1) % CastConfig.STEREO_LABELS.length)));
            items.add(toggle("交换左右眼", c, CastConfig.swapEyes(c), CastConfig::setSwapEyes));
            items.add(toggle("水平翻转", c, CastConfig.flipH(c), CastConfig::setFlipH));
            items.add(toggle("垂直翻转", c, CastConfig.flipV(c), CastConfig::setFlipV));
            items.add(new MenuItem("画面旋转", (CastConfig.rotateQ(c) * 90) + "°", MenuItem.ACTION,
                    () -> CastConfig.setRotateQ(c, (CastConfig.rotateQ(c) + 1) & 3)));
            items.add(toggle("16:9 去黑边", c, CastConfig.crop169(c), CastConfig::setCrop169));
            items.add(new MenuItem("亮度", MenuItem.SLIDER, CastConfig.brightness(c), 0.5f, 1.5f,
                    v -> CastConfig.setBrightness(c, v), f2));
            items.add(new MenuItem("对比度", MenuItem.SLIDER, CastConfig.contrast(c), 0.5f, 1.5f,
                    v -> CastConfig.setContrast(c, v), f2));
            items.add(new MenuItem("饱和度", MenuItem.SLIDER, CastConfig.saturation(c), 0f, 2f,
                    v -> CastConfig.setSaturation(c, v), f2));
            items.add(new MenuItem("色温", MenuItem.SLIDER, CastConfig.colorTemp(c), 2700f, 9000f,
                    v -> CastConfig.setColorTemp(c, v), f0));
        } else if (p == PAGE_PLAY) {
            final String playingText;
            if (HvrPlayback.nowTitle == null || HvrPlayback.nowTitle.isEmpty()) {
                playingText = "未播放（去「内容」页选片）";
            } else if (!HvrPlayback.prepared) {
                playingText = "准备中：" + HvrPlayback.nowTitle;
            } else {
                playingText = (HvrPlayback.playing ? "播放中：" : "已暂停：") + HvrPlayback.nowTitle;
            }
            items.add(new MenuItem("当前状态", playingText, MenuItem.READONLY, () -> {}));
            items.add(new MenuItem("播放 / 暂停", HvrPlayback.playing ? "暂停" : "播放",
                    MenuItem.BUTTON, HvrPlayback::togglePlayPause));
            items.add(new MenuItem("快退 10 秒", "◀◀", MenuItem.BUTTON,
                    () -> HvrPlayback.seekBy(-10000)));
            items.add(new MenuItem("快进 10 秒", "▶▶", MenuItem.BUTTON,
                    () -> HvrPlayback.seekBy(10000)));
            final int duration = HvrPlayback.durationMs;
            final int pos = duration > 0 ? Math.min(duration, Math.max(0, HvrPlayback.positionMs)) : 0;
            items.add(new MenuItem("播放进度", MenuItem.SLIDER, pos, 0f,
                    duration > 0 ? duration : 1f, v -> HvrPlayback.seekTo(Math.round(v)), fm));
            items.add(new MenuItem("播放音量", MenuItem.SLIDER, HvrPlayback.volume(c), 0f, 1f,
                    v -> HvrPlayback.setVolume(c, v),
                    v -> String.format(Locale.ROOT, "%d%%", Math.round(v * 100))));
            final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                final int sysMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                final int sysCur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                items.add(new MenuItem("系统音量", sysCur + "/" + sysMax + "（手机音量键调节）",
                        MenuItem.READONLY, () -> {}));
            }
            items.add(new MenuItem("内容与地址", "打开 ▶", MenuItem.BUTTON,
                    () -> { INSTANCE.page = PAGE_CONTENT; INSTANCE.menuDirty = true; }));
            items.add(new MenuItem("回到原版界面", "界面模式", MenuItem.BUTTON,
                    HvrVrActivity::requestEnterUiMode));
            items.add(toggle("观影模式（屏幕下方快捷条）", c, CastConfig.cinemaMode(c),
                    CastConfig::setCinemaMode));
        } else if (p == PAGE_CONTENT) {
            final List<HvrPlayback.HistoryItem> history = HvrPlayback.history(c);
            for (int i = 0; i < 6; ++i) {
                if (i < history.size()) {
                    final HvrPlayback.HistoryItem item = history.get(i);
                    String title = item.title == null ? item.url : item.title;
                    if (title.length() > 28) title = title.substring(0, 27) + "…";
                    items.add(new MenuItem("最近 " + (i + 1), title, MenuItem.BUTTON, () -> {
                        HvrPlayback.play(c, item.url, item.title);
                        INSTANCE.page = PAGE_PLAY;
                        close();
                    }));
                } else {
                    items.add(new MenuItem("最近 " + (i + 1), "（空）", MenuItem.READONLY, () -> {}));
                }
            }
            items.add(new MenuItem("输入视频地址", "VR 键盘 ▶", MenuItem.BUTTON, () -> {
                INSTANCE.page = PAGE_KEYBOARD;
                INSTANCE.menuDirty = true;
            }));
            items.add(new MenuItem("清除最近播放", "清空", MenuItem.BUTTON, () -> {
                HvrPlayback.clearHistory(c);
                INSTANCE.menuDirty = true;
            }));
            items.add(new MenuItem("回到原版界面", "界面模式", MenuItem.BUTTON,
                    HvrVrActivity::requestEnterUiMode));
            items.add(new MenuItem("退出 VR", "返回 Glass Home", MenuItem.BUTTON,
                    HvrPlayback::exitVr));
        }
        return items;
    }
}
