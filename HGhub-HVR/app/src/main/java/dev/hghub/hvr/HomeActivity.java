package dev.hghub.hvr;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * HGhub VR 主入口（纯原生界面，不依赖 WebView）。
 *
 * 背景：华为 vr_only 框架接管启动后，WebView 页面可能根本不会被合成到任何屏幕，
 * 造成「打开后纯黑、无任何提示」。本页用普通 Android View 保证任何情况下都有可见 UI：
 *  - 自检区：native 库、hvrbridge、华为 VR 服务、启动方式等逐项显示；
 *  - 直链播放：输入 http(s) 视频地址直接进 VR（诊断条会显示每一步结果）；
 *  - 网页界面：需要完整 HGhub 前端时再进入 WebView 版。
 *
 * 本页只作为 2D 控制台（LAUNCHER 入口）。华为 VR 桌面的 vr action 由
 * {@link HvrVrActivity} 直接处理（对照 ALVR / 官方 Demo 协议）：经本页转发
 * 会触发华为 MagicStackManager 的 request-affinity 强制清理，因此不做任何转发。
 */
public final class HomeActivity extends Activity {
    private static final String TAG = "HomeActivity";

    /** 带此 extra 启动时才显示原生自检控制台，否则直接进入 HGhub 原版界面。 */
    public static final String EXTRA_CONSOLE = "dev.hghub.hvr.CONSOLE";

    private TextView diagView;
    private EditText urlInput;
    private final StringBuilder diag = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (route(getIntent())) return;

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 20, 34));
        root.setPadding(dp(18), dp(14), dp(18), dp(14));

        final TextView title = new TextView(this);
        title.setText("HGhub VR");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        final TextView sub = new TextView(this);
        sub.setText("华为 VR 框架版 · 控制台");
        sub.setTextSize(12);
        sub.setTextColor(Color.rgb(150, 165, 200));
        root.addView(sub);

        // 自检信息区（滚动）
        diagView = new TextView(this);
        diagView.setTextSize(11);
        diagView.setTextColor(Color.rgb(190, 200, 220));
        diagView.setPadding(dp(10), dp(8), dp(10), dp(8));
        diagView.setBackgroundColor(Color.rgb(28, 32, 52));
        final ScrollView scroll = new ScrollView(this);
        scroll.addView(diagView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        urlInput = new EditText(this);
        urlInput.setHint("视频直链 http(s)://…/xxx.mp4 或 .m3u8");
        urlInput.setTextSize(13);
        urlInput.setSingleLine(true);
        root.addView(urlInput);

        final Button play = new Button(this);
        play.setText("▶  进入 VR 播放");
        play.setOnClickListener(v -> startVrPlayback());
        root.addView(play);

        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final Button web = new Button(this);
        web.setText("HGhub 网页界面");
        web.setOnClickListener(v -> startActivity(new Intent(this, HGhubActivity.class)));
        row.addView(web, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final Button cast = new Button(this);
        cast.setText("投屏 / 影院设置");
        cast.setOnClickListener(v -> startActivity(new Intent(this, CastLauncherActivity.class)));
        row.addView(cast, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);

        final Button copy = new Button(this);
        copy.setText("复制诊断信息（发回排查）");
        copy.setOnClickListener(v -> copyDiag());
        root.addView(copy);

        setContentView(root);
        runSelfChecks(getIntent());
    }

    /**
     * 启动路由：
     *  1. 默认（桌面图标 / 华为 VR 桌面）直接进入 VR 模式（{@link HvrVrActivity}），
     *     VR 空间大屏里显示原版 HGhub 界面，手柄射线可点击操作；
     *  2. 显式带 {@link #EXTRA_CONSOLE} 时才显示本原生自检控制台（诊断入口，
     *     由 HGhub 界面右上角「诊断」按钮进入）。
     */
    private boolean route(Intent intent) {
        // 始终显示控制台，不再转发（转发 + finish 会触发 request-affinity 强杀）。
        // 带视频直链 extra 时仅回填到输入框，由用户点击按钮进入 VR。
        if (intent != null) {
            final String uri = intent.getStringExtra(HvrVrActivity.EXTRA_VIDEO_URI);
            if (uri != null && urlInput != null) {
                urlInput.setText(uri);
            }
        }
        return false;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTask 复用时收到 Glass Home 的 vr action：转发进 VR；
        // 收到诊断入口的 EXTRA_CONSOLE 时刷新自检信息并保留控制台。
        if (isFinishing()) return;
        if (route(intent)) return;
        runSelfChecks(intent);
    }

    /** 逐项自检并显示。任何一项失败都不影响其它项。 */
    private void runSelfChecks(Intent intent) {
        diag.setLength(0);
        line("设备: " + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE);
        line("版本: " + versionName());
        if (intent != null) {
            line("启动 action: " + intent.getAction());
            final Bundle ext = intent.getExtras();
            line("启动 extras: " + (ext != null && !ext.isEmpty() ? ext.toString() : "(无)"));
        }
        line("——— 自检 ———");

        // 1. native 渲染库（libhghub_hvr.so + 华为 libxr_loader.so）
        try {
            System.loadLibrary("hghub_hvr");
            line("✓ native 渲染库 libhghub_hvr.so 加载成功");
        } catch (Throwable t) {
            line("✗ native 渲染库加载失败: " + t.getMessage());
        }

        // 2. hvrbridge.jar（华为运行时更新客户端）
        try {
            Class.forName("com.huawei.hvr.LibUpdateClient");
            line("✓ hvrbridge 已打包（LibUpdateClient 可用）");
        } catch (Throwable t) {
            line("✗ hvrbridge 缺失: " + t.getMessage());
        }

        // 3. 华为 VR 服务与手柄服务
        checkPackage("com.huawei.hvrsdkserverapp", "华为 VR SDK 服务");
        checkPackage("com.huawei.vrhandle", "华为手柄服务");

        // 4. 前端资源
        try {
            getAssets().open("hghub/index.html").close();
            line("✓ HGhub 前端资源已打包");
        } catch (Throwable t) {
            line("✗ HGhub 前端资源缺失: " + t.getMessage());
        }

        line("——— 使用方法（华为官方流程）———");
        line("· 本应用为 vr_only 应用：插上眼镜后手机屏幕不显示 2D 内容，");
        line("  需从眼镜里的 Glass Home（华为 VR 桌面）进入本应用（vr action 自动进 VR）。");
        line("· 未插眼镜调试：本控制台仅在手机未连接头盔时可见；");
        line("  也可 root 后执行 adb shell setprop hvr.imm.mobile enable 打开手机调试显示。");
        line("· VR 观影：输入视频直链点「进入 VR 播放」→ 插上眼镜 → 按提示完成空间确认。");
        line("· 进入 VR 后屏幕底部状态条会写明每一步结果，渲染就绪后自动消失。");
        diagView.setText(diag.toString());
    }

    private void checkPackage(String pkg, String label) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            line("✓ " + label + "（" + pkg + "）已安装");
        } catch (PackageManager.NameNotFoundException e) {
            line("△ " + label + "（" + pkg + "）未安装");
        } catch (Throwable t) {
            line("△ " + label + "查询失败: " + t.getMessage());
        }
    }

    private void line(String text) {
        diag.append(text).append('\n');
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private void startVrPlayback() {
        final String url = urlInput.getText() != null
                ? urlInput.getText().toString().trim() : "";
        if (TextUtils.isEmpty(url)) {
            Toast.makeText(this, "请先输入视频直链", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "仅支持 http(s) 直链；本地文件请用「投屏 / 影院设置」", Toast.LENGTH_LONG).show();
            return;
        }
        HvrPlayback.submit(url, "VR 播放", HvrPlayback.stereoMode(this), false);
        startActivity(new Intent(this, HvrVrActivity.class));
    }

    private void copyDiag() {
        try {
            final ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("hghub_diag", diag.toString()));
            Toast.makeText(this, "诊断信息已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            Toast.makeText(this, "复制失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
