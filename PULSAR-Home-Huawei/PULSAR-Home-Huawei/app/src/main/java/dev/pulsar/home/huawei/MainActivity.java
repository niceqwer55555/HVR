package dev.pulsar.home.huawei;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PULSAR Home（华为 VR 框架版）2D 控制台。
 *
 * 只保留投屏功能：本机屏幕投屏（MediaProjection）、局域网投屏（电脑桌面 / 另一台手机
 * 通过 tools/pulsar_cast_sender.py 推送 H.264），以及在 VR 内用射线操作投屏画面。
 * 影院/本地视频/空间桌面/6DoF 追踪/超分等其它 PULSAR-Home 功能均已裁掉。
 *
 * 华为 vr_only 应用插入眼镜后手机屏幕不显示 2D 内容：从 Glass Home 点击图标
 * （com.huawei.android.vr.action.MAIN）进入时直接进入 VR 并自动开启局域网投屏接收，
 * 等待发送端推流；未连接眼镜时启动本页可做投屏授权与参数预设。
 */
public final class MainActivity extends Activity {
    private static final String TAG = "PulsarHomeMain";
    private static final int REQUEST_CAPTURE = 1001;

    /**
     * 运行在眼镜外接屏（HUAWEI VR Display，3200x1600）时为 true。
     * 眼镜面板物理上竖装，横屏帧缓冲内容在眼镜里会整体转 90°；
     * 因此控制台按竖版手机面板布局，在帧缓冲里预旋转 90° 后居中显示，
     * 并放大密度（dp），使文字像“拉远了看手机”一样大小合适。
     */
    private boolean vrConsole;
    /** 眼镜屏上控制台的密度缩放（160dpi 外接屏 → 手机级可读密度）。 */
    private static final float VR_UI_SCALE = 2.8f;
    /** 竖版面板设计尺寸（dp，乘 VR_UI_SCALE 后为像素）。 */
    private static final int VR_PANEL_W_DP = 380;
    private static final int VR_PANEL_H_DP = 800;

    private ScrollView consoleScroll;
    private TextView diagView;
    private TextView statusView;
    private TextView playbackView;
    private EditText portEdit;
    private LanBrowserUi lanBrowserUi;
    private CloudBrowserUi cloudBrowserUi;
    private final StringBuilder diag = new StringBuilder();

    /** 局域网浏览（SMB / WebDAV / DLNA / FTP + 网络串流）回调。 */
    private final LanBrowserUi.HostCallback lanCallback = new LanBrowserUi.HostCallback() {
        @Override
        public void onPlayLanItem(LanServerConfig server, LanServerConfig.MediaItem item,
                                  List<LanServerConfig.MediaItem> siblings) {
            toast("正在解析局域网地址：" + item.name);
            new Thread(() -> {
                try {
                    final String url = LanMediaHub.resolvePlayableUrl(
                            CastService.streamProxy(), server, item);
                    runOnUiThread(() -> startNetworkPlayback(url, null, item.name, item.name));
                } catch (Throwable t) {
                    runOnUiThread(() -> toast("无法播放：" + t.getMessage()));
                }
            }, "PulsarLanPlay").start();
        }

        @Override
        public void onLoadLanSubtitle(LanServerConfig server, LanServerConfig.MediaItem subItem) {
            toast("华为 VR 版暂未启用外挂字幕叠加");
        }

        @Override
        public void onPlayStreamUrl(String url) {
            CastConfig.setSavedStreamUrl(MainActivity.this, url);
            startNetworkPlayback(url, null, url, null);
        }
    };

    /** 云盘浏览回调。 */
    private final CloudBrowserUi.HostCallback cloudCallback = new CloudBrowserUi.HostCallback() {
        @Override
        public void onPlayCloudItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                                    List<LanServerConfig.MediaItem> siblings) {
            toast("正在解析云盘地址：" + item.name);
            new Thread(() -> {
                try {
                    final String url = CloudDriveClient.resolvePlayableUrl(
                            CastService.streamProxy(), account, item);
                    runOnUiThread(() -> startNetworkPlayback(url, null, item.name, item.name));
                } catch (Throwable t) {
                    runOnUiThread(() -> toast("无法播放：" + t.getMessage()));
                }
            }, "PulsarCloudPlay").start();
        }

        @Override
        public void onLoadCloudSubtitle(CloudAccountConfig account, LanServerConfig.MediaItem subItem) {
            toast("华为 VR 版暂未启用外挂字幕叠加");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        vrConsole = detectVrConsoleDisplay();
        if (routeVrIntent(getIntent())) return;
        setContentView(buildUi());
        enableKeyFocus(findViewById(android.R.id.content));
    }

    /** 眼镜以 3200x1600 外接屏接入（layerStack 8）：非主屏即眼镜屏。 */
    private boolean detectVrConsoleDisplay() {
        try {
            final android.view.Display display = getWindowManager().getDefaultDisplay();
            return display != null && display.getDisplayId() != android.view.Display.DEFAULT_DISPLAY;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 眼镜屏密度只有 160dpi，整体放大到手机级可读密度（sp/dp 一起缩放）。 */
    @Override
    public android.content.res.Resources getResources() {
        final android.content.res.Resources res = super.getResources();
        if (vrConsole && res != null) {
            final android.util.DisplayMetrics dm = res.getDisplayMetrics();
            if (dm != null && Math.abs(dm.density - VR_UI_SCALE) > 0.01f) {
                dm.density = VR_UI_SCALE;
                dm.densityDpi = Math.round(160f * VR_UI_SCALE);
                dm.scaledDensity = VR_UI_SCALE;
            }
        }
        return res;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!isFinishing() && routeVrIntent(intent)) finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (diagView != null) {
            refreshSelfCheck();
            refreshPlaybackState();
        }
    }

    /**
     * 华为 VR 桌面（Glass Home）以 com.huawei.android.vr.action.MAIN 拉起时直接进 VR。
     * 没有正在运行的投屏源时，自动进入局域网投屏接收（无需系统授权，等待电脑/手机发送端连接）。
     */
    private boolean routeVrIntent(Intent intent) {
        final String action = intent != null ? intent.getAction() : null;
        if (!"com.huawei.android.vr.action.MAIN".equals(action)) return false;
        if (!CastService.active) {
            final Intent service = new Intent(this, CastService.class);
            service.setAction(CastService.ACTION_START_REMOTE);
            service.putExtra(CastService.EXTRA_PORT, CastConfig.remotePort(this));
            startForegroundService(service);
        }
        startActivity(new Intent(this, VrActivity.class));
        finish();
        return true;
    }

    private View buildUi() {
        final ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(10, 13, 22));
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(24));
        scroll.addView(root);

        final TextView title = new TextView(this);
        title.setText("PULSAR Home VR");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        // 眼镜屏专用：控制台朝向旋转（面板物理竖装，帧缓冲内预旋转后正对双眼）。
        if (vrConsole) {
            final Button consoleRotateBtn = new Button(this);
            consoleRotateBtn.setText("控制台旋转：" + (CastConfig.consoleRotation(this) * 90)
                    + "°（看反了就点它）");
            consoleRotateBtn.setOnClickListener(v -> {
                final int q = (CastConfig.consoleRotation(this) + 1) & 3;
                CastConfig.setConsoleRotation(this, q);
                consoleScroll.setRotation(q * 90f);
                consoleRotateBtn.setText("控制台旋转：" + (q * 90) + "°（看反了就点它）");
            });
            root.addView(consoleRotateBtn);
        }

        final TextView subtitle = new TextView(this);
        subtitle.setText("华为 VR 框架 · 投屏与网络媒体版（本机屏幕 / 局域网投屏 / 局域网浏览 / 云盘 / 2D 转 3D）");
        subtitle.setTextSize(12);
        subtitle.setTextColor(Color.rgb(150, 165, 200));
        root.addView(subtitle);

        // ---- 自检与状态 ----
        diagView = new TextView(this);
        diagView.setTextSize(11);
        diagView.setTextColor(Color.rgb(190, 200, 220));
        diagView.setPadding(dp(10), dp(8), dp(10), dp(8));
        diagView.setBackgroundColor(Color.rgb(26, 31, 50));
        root.addView(diagView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        statusView = new TextView(this);
        statusView.setTextSize(12);
        statusView.setTextColor(Color.rgb(255, 214, 120));
        statusView.setPadding(0, dp(8), 0, 0);
        root.addView(statusView);

        // ---- 投屏源 ----
        addSection(root, "投屏源");

        final Button captureBtn = new Button(this);
        captureBtn.setText("① 投屏本机屏幕并进入 VR");
        captureBtn.setOnClickListener(v -> requestCapturePermission());
        root.addView(captureBtn);

        final TextView captureHint = new TextView(this);
        captureHint.setText("系统会弹出录屏授权。授权后手机主屏内容会显示在 VR 空间大屏里，"
                + "可用手柄射线点击/滑动屏幕上的应用。\n"
                + "提示：华为 vr_only 模式下手机屏幕本身就是 VR 输出，镜像本机屏幕可能自捕获，"
                + "常用场景是连电脑时用下面的局域网投屏。");
        captureHint.setTextSize(11);
        captureHint.setTextColor(Color.rgb(140, 150, 175));
        root.addView(captureHint);

        final TextView remoteTitle = new TextView(this);
        remoteTitle.setText("局域网投屏（电脑桌面 / 另一台手机 → VR 大屏）");
        remoteTitle.setTextSize(14);
        remoteTitle.setTextColor(Color.WHITE);
        remoteTitle.setPadding(0, dp(14), 0, 0);
        root.addView(remoteTitle);

        final LinearLayout portRow = new LinearLayout(this);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView portLabel = new TextView(this);
        portLabel.setText("端口");
        portLabel.setTextColor(Color.rgb(190, 200, 220));
        portRow.addView(portLabel);
        portEdit = new EditText(this);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(String.valueOf(CastConfig.remotePort(this)));
        portEdit.setTextColor(Color.WHITE);
        portRow.addView(portEdit, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(portRow);

        final Button remoteBtn = new Button(this);
        remoteBtn.setText("② 接收局域网投屏并进入 VR");
        remoteBtn.setOnClickListener(v -> {
            final int port = parsePort();
            CastConfig.setRemotePort(this, port);
            final Intent service = new Intent(this, CastService.class);
            service.setAction(CastService.ACTION_START_REMOTE);
            service.putExtra(CastService.EXTRA_PORT, port);
            startForegroundService(service);
            launchVr();
        });
        root.addView(remoteBtn);

        final TextView remoteHint = new TextView(this);
        remoteHint.setText("电脑或另一台设备运行 tools/pulsar_cast_sender.py <本机IP> <端口> 即可推流；"
                + "VR 内扳机点击/拖动和摇杆滚动会回传给发送端。");
        remoteHint.setTextSize(11);
        remoteHint.setTextColor(Color.rgb(140, 150, 175));
        root.addView(remoteHint);

        final Button enterBtn = new Button(this);
        enterBtn.setText("重新进入 VR（沿用当前投屏）");
        enterBtn.setOnClickListener(v -> launchVr());
        root.addView(enterBtn);

        // ---- 网络媒体播放控制 ----
        addSection(root, "网络媒体播放");
        playbackView = new TextView(this);
        playbackView.setTextSize(12);
        playbackView.setTextColor(Color.rgb(190, 200, 220));
        playbackView.setPadding(dp(10), dp(8), dp(10), dp(8));
        playbackView.setBackgroundColor(Color.rgb(26, 31, 50));
        root.addView(playbackView);
        final LinearLayout playCtrlRow = new LinearLayout(this);
        playCtrlRow.setOrientation(LinearLayout.HORIZONTAL);
        final Button togglePauseBtn = new Button(this);
        togglePauseBtn.setText("暂停 / 继续");
        togglePauseBtn.setOnClickListener(v -> {
            final Intent service = new Intent(this, CastService.class);
            service.setAction(CastService.ACTION_MEDIA_TOGGLE);
            startService(service);
            playbackView.postDelayed(this::refreshPlaybackState, 200);
        });
        playCtrlRow.addView(togglePauseBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final Button stopMediaBtn = new Button(this);
        stopMediaBtn.setText("停止播放");
        stopMediaBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CastService.class));
            playbackView.postDelayed(this::refreshPlaybackState, 200);
        });
        playCtrlRow.addView(stopMediaBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(playCtrlRow);

        // ---- 局域网 / 云盘 ----
        addSection(root, "局域网与云盘（在 VR 大屏播放）");
        lanBrowserUi = new LanBrowserUi(this, lanCallback);
        root.addView(lanBrowserUi.buildLanCard());
        cloudBrowserUi = new CloudBrowserUi(this, cloudCallback);
        root.addView(cloudBrowserUi.buildCloudCard());

        // ---- 大屏与立体 ----
        addSection(root, "空间大屏与立体投影");

        root.addView(buildSlider("观看距离", 0.6f, 6.0f, CastConfig.distance(this), "%.2f m",
                v -> CastConfig.setWindowParams(this, v, CastConfig.width(this),
                        CastConfig.elevationDeg(this), CastConfig.curvature(this))));
        root.addView(buildSlider("屏幕宽度", 0.5f, 4.5f, CastConfig.width(this), "%.2f m",
                v -> CastConfig.setWindowParams(this, CastConfig.distance(this), v,
                        CastConfig.elevationDeg(this), CastConfig.curvature(this))));
        root.addView(buildSlider("屏幕仰角", -60.0f, 60.0f, CastConfig.elevationDeg(this), "%.1f°",
                v -> CastConfig.setWindowParams(this, CastConfig.distance(this), CastConfig.width(this),
                        v, CastConfig.curvature(this))));
        root.addView(buildSlider("屏幕曲率", 0.0f, 1.0f, CastConfig.curvature(this), "%.2f",
                v -> CastConfig.setWindowParams(this, CastConfig.distance(this), CastConfig.width(this),
                        CastConfig.elevationDeg(this), v)));

        final TextView stereoLabel = new TextView(this);
        stereoLabel.setText("立体 / 投影模式（对应投屏片源排列）");
        stereoLabel.setTextSize(12);
        stereoLabel.setTextColor(Color.rgb(190, 200, 220));
        stereoLabel.setPadding(0, dp(10), 0, 0);
        root.addView(stereoLabel);
        final Spinner stereoSpinner = new Spinner(this);
        final ArrayAdapter<String> stereoAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CastConfig.STEREO_LABELS);
        stereoAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        stereoSpinner.setAdapter(stereoAdapter);
        stereoSpinner.setSelection(CastConfig.stereoMode(this), false);
        stereoSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                CastConfig.setStereoMode(MainActivity.this, position);
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(stereoSpinner);

        // ---- 2D 转 3D ----
        final CheckBox depth3d = new CheckBox(this);
        depth3d.setText("2D 转 3D（MNN 实时深度估计，只对平面 2D 窗口生效）");
        depth3d.setChecked(CastConfig.depth3dEnabled(this));
        depth3d.setOnCheckedChangeListener((buttonView, isChecked) ->
                CastConfig.setDepth3dEnabled(this, isChecked));
        root.addView(depth3d);
        root.addView(buildSlider("2D 转 3D 强度", 0f, 1f, CastConfig.depth3dStrength(this), "%.2f",
                v -> CastConfig.setDepth3dStrength(this, v)));
        root.addView(buildSlider("2D 转 3D 收敛面（近↔远）", 0f, 1f,
                CastConfig.depthConvergence(this), "%.2f",
                v -> CastConfig.setDepthConvergence(this, v)));

        // ---- 画面调节 ----
        addSection(root, "画面调节（交换眼 / 翻转 / 旋转 / 去黑边 / 调色）");
        final CheckBox swapEyes = new CheckBox(this);
        swapEyes.setText("交换左右眼（3D 片源左右反了时勾选）");
        swapEyes.setChecked(CastConfig.swapEyes(this));
        swapEyes.setOnCheckedChangeListener((b, v) -> CastConfig.setSwapEyes(this, v));
        root.addView(swapEyes);

        final CheckBox flipH = new CheckBox(this);
        flipH.setText("水平翻转画面");
        flipH.setChecked(CastConfig.flipH(this));
        flipH.setOnCheckedChangeListener((b, v) -> CastConfig.setFlipH(this, v));
        root.addView(flipH);

        final CheckBox flipV = new CheckBox(this);
        flipV.setText("垂直翻转画面");
        flipV.setChecked(CastConfig.flipV(this));
        flipV.setOnCheckedChangeListener((b, v) -> CastConfig.setFlipV(this, v));
        root.addView(flipV);

        final CheckBox crop169 = new CheckBox(this);
        crop169.setText("16:9 去黑边（裁掉投屏画面上下/左右黑边）");
        crop169.setChecked(CastConfig.crop169(this));
        crop169.setOnCheckedChangeListener((b, v) -> CastConfig.setCrop169(this, v));
        root.addView(crop169);

        final Button rotateBtn = new Button(this);
        rotateBtn.setText("画面旋转：" + (CastConfig.rotateQ(this) * 90) + "°（点击切换）");
        rotateBtn.setOnClickListener(v -> {
            final int q = (CastConfig.rotateQ(this) + 1) & 3;
            CastConfig.setRotateQ(this, q);
            rotateBtn.setText("画面旋转：" + (q * 90) + "°（点击切换）");
        });
        root.addView(rotateBtn);

        root.addView(buildSlider("亮度", 0.5f, 1.5f, CastConfig.brightness(this), "%.2f",
                v -> CastConfig.setBrightness(this, v)));
        root.addView(buildSlider("对比度", 0.5f, 1.5f, CastConfig.contrast(this), "%.2f",
                v -> CastConfig.setContrast(this, v)));
        root.addView(buildSlider("饱和度", 0f, 2f, CastConfig.saturation(this), "%.2f",
                v -> CastConfig.setSaturation(this, v)));
        root.addView(buildSlider("色温（暖 ↔ 冷 K）", 2700f, 9000f, CastConfig.colorTemp(this), "%.0f K",
                v -> CastConfig.setColorTemp(this, v)));

        // ---- 操控 ----
        addSection(root, "操控方式");
        final Spinner controlSpinner = new Spinner(this);
        final ArrayAdapter<String> controlAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CastConfig.CONTROL_MODE_LABELS);
        controlAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        controlSpinner.setAdapter(controlAdapter);
        controlSpinner.setSelection(CastConfig.controlMode(this), false);
        controlSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                CastConfig.setControlMode(MainActivity.this, position);
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(controlSpinner);

        final CheckBox gazeInteract = new CheckBox(this);
        gazeInteract.setText("注视驻留点击画面（盯住 1 秒自动点击）");
        gazeInteract.setChecked(CastConfig.gazeScreenInteract(this));
        gazeInteract.setOnCheckedChangeListener((buttonView, isChecked) ->
                CastConfig.setGazeScreenInteract(MainActivity.this, isChecked));
        root.addView(gazeInteract);

        // ---- 无障碍手势 ----
        addSection(root, "射线操作投屏画面（无障碍手势）");
        final TextView accessHint = new TextView(this);
        accessHint.setTextSize(11);
        accessHint.setTextColor(Color.rgb(140, 150, 175));
        accessHint.setText("华为 VR 手柄射线在投屏画面上的点击/拖动，需要通过系统「无障碍手势服务」"
                + "注入成触摸事件，才能操作被投屏的手机应用。首次使用请点下面的按钮开启。");
        root.addView(accessHint);
        final Button accessBtn = new Button(this);
        accessBtn.setText("打开系统无障碍设置");
        accessBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Throwable t) {
                toast("无法打开无障碍设置：" + t.getMessage());
            }
        });
        root.addView(accessBtn);

        // ---- 操作说明 ----
        final TextView inputHint = new TextView(this);
        inputHint.setText("VR 内操作：\n"
                + "· 摇杆左右拨动：旋转投屏画面（每拨一下 90°，画面朝向不对时用）\n"
                + "· 6DoF 手柄：扳机键点击 / 拖动画面对应位置（本机投屏注入触摸，局域网投屏回传发送端）；"
                + "握持键按住 + 转头拖动窗口；握持 + 右摇杆调大小 / 距离；未握持时右摇杆上下滚动\n"
                + "· 注视操控：视线对准窗口，圆环填满 1 秒即点击；关闭「注视驻留点击」后只显示光束与准星\n"
                + "· Home 键短按：窗口回到正前方；长按 0.7 秒：切换操控方式\n"
                + "· 退出 VR：返回 Glass Home，投屏同时结束");
        inputHint.setTextSize(12);
        inputHint.setTextColor(Color.rgb(180, 190, 215));
        inputHint.setPadding(0, dp(16), 0, 0);
        root.addView(inputHint);

        if (vrConsole) {
            // 竖版面板：在 3200x1600 帧缓冲里预旋转 90° 居中，占视野约 2/3（“拉远”观感）。
            consoleScroll = scroll;
            scroll.setRotation(CastConfig.consoleRotation(this) * 90f);
            final FrameLayout stage = new FrameLayout(this);
            stage.setBackgroundColor(Color.rgb(4, 6, 12));
            stage.setClipChildren(false);
            stage.setClipToPadding(false);
            stage.addView(scroll, new FrameLayout.LayoutParams(
                    dp(VR_PANEL_W_DP), dp(VR_PANEL_H_DP), Gravity.CENTER));
            return stage;
        }
        return scroll;
    }

    private void addSection(LinearLayout root, String text) {
        final TextView header = new TextView(this);
        header.setText(text);
        header.setTextSize(15);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setTextColor(Color.rgb(130, 180, 255));
        header.setPadding(0, dp(18), 0, dp(4));
        root.addView(header);
    }

    private interface FloatConsumer {
        void accept(float value);
    }

    private View buildSlider(String label, final float min, final float max, float value,
                             final String format, final FloatConsumer onChange) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, 0);

        final TextView title = new TextView(this);
        title.setTextSize(13);
        title.setTextColor(Color.rgb(210, 220, 240));
        title.setText(String.format(Locale.ROOT, "%s：" + format, label, value));
        box.addView(title);

        final SeekBar bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgress(toProgress(value, min, max));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                final float v = fromProgress(progress, min, max);
                title.setText(String.format(Locale.ROOT, "%s：" + format, label, v));
                if (fromUser) onChange.accept(v);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(bar);
        return box;
    }

    private static int toProgress(float value, float min, float max) {
        return Math.round((value - min) / (max - min) * 1000.0f);
    }

    private static float fromProgress(int progress, float min, float max) {
        return min + (max - min) * (progress / 1000.0f);
    }

    private void refreshSelfCheck() {
        diag.setLength(0);
        line("设备: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE);
        line("——— 自检 ———");
        try {
            System.loadLibrary("pulsar_home_hvr");
            line("✓ native 渲染库 libpulsar_home_hvr.so 加载成功");
        } catch (Throwable t) {
            line("✗ native 渲染库加载失败: " + t.getMessage());
        }
        try {
            Class.forName("com.huawei.hvr.LibUpdateClient");
            line("✓ hvrbridge 已打包（LibUpdateClient 可用）");
        } catch (Throwable t) {
            line("✗ hvrbridge 缺失: " + t.getMessage());
        }
        checkPackage("com.huawei.hvrsdkserverapp", "华为 VR SDK 服务");
        checkPackage("com.huawei.vrhandle", "华为手柄服务");
        line((isAccessibilityEnabled() ? "✓" : "△") + " 无障碍手势服务"
                + (isAccessibilityEnabled() ? "已开启（射线可操作手机画面）" : "未开启（射线只能回传发送端）"));
        line("本机 IP: " + localIpAddress() + "  局域网投屏端口: " + CastConfig.remotePort(this));
        diagView.setText(diag.toString());

        final String serviceStatus = CastService.active
                ? "投屏服务运行中：" + (CastService.lastStatus.isEmpty() ? "等待画面" : CastService.lastStatus)
                : "投屏服务未运行";
        statusView.setText(serviceStatus);
    }

    private boolean isAccessibilityEnabled() {
        if (VrAccessibilityService.isConnected()) return true;
        try {
            final ComponentName name = new ComponentName(this, VrAccessibilityService.class);
            final String enabled = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            return enabled.contains(name.flattenToString())
                    || enabled.contains(name.flattenToShortString());
        } catch (Throwable t) {
            return false;
        }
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

    private String localIpAddress() {
        try {
            final WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                final int address = wm.getConnectionInfo().getIpAddress();
                if (address != 0) {
                    return String.format(Locale.ROOT, "%d.%d.%d.%d",
                            address & 0xff, (address >> 8) & 0xff,
                            (address >> 16) & 0xff, (address >> 24) & 0xff);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 WLAN 地址失败", t);
        }
        return "未连接 WLAN";
    }

    private void refreshPlaybackState() {
        if (playbackView == null) return;
        final String title = CastService.mediaTitle;
        if (!CastService.active || title == null || title.isEmpty()) {
            playbackView.setText("当前没有正在播放的网络媒体");
            return;
        }
        final String state = !CastService.mediaPrepared ? "准备中"
                : CastService.mediaPlaying ? "播放中" : "已暂停";
        playbackView.setText(state + "：" + title
                + (CastService.lastStatus.isEmpty() ? "" : "\n" + CastService.lastStatus));
    }

    /**
     * 用系统 MediaPlayer 在 VR 空间大屏中播放网络媒体（局域网 / 云盘直链 / 网络串流）。
     * 文件名能识别出 3D/VR 排列时自动切换立体模式，否则沿用当前设置。
     */
    private void startNetworkPlayback(String url, Map<String, String> headers,
                                      String title, String detectName) {
        if (url == null || url.trim().isEmpty()) return;
        final int detected = CastConfig.detectStereoModeFromName(
                detectName == null || detectName.isEmpty() ? title : detectName);
        if (detected >= 0) {
            CastConfig.setStereoMode(this, detected);
        }
        final Intent service = new Intent(this, CastService.class);
        service.setAction(CastService.ACTION_START_MEDIA);
        service.putExtra(CastService.EXTRA_MEDIA_URL, url.trim());
        service.putExtra(CastService.EXTRA_MEDIA_TITLE, title == null ? "" : title);
        if (headers != null && !headers.isEmpty()) {
            service.putExtra(CastService.EXTRA_MEDIA_HEADERS, new HashMap<>(headers));
        }
        startForegroundService(service);
        playbackView.postDelayed(this::refreshPlaybackState, 300);
        launchVr();
    }

    private void requestCapturePermission() {
        final MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            toast("系统不支持 MediaProjection");
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            toast("未授权投屏");
            return;
        }
        final Intent service = new Intent(this, CastService.class);
        service.setAction(CastService.ACTION_START_LOCAL);
        service.putExtra(CastService.EXTRA_RESULT_CODE, resultCode);
        service.putExtra(CastService.EXTRA_RESULT_DATA, data);
        startForegroundService(service);
        launchVr();
    }

    private int parsePort() {
        try {
            final String text = portEdit.getText().toString().trim();
            final int port = Integer.parseInt(text);
            if (port >= 1024 && port <= 65535) return port;
        } catch (Throwable ignored) {
        }
        toast("端口无效，使用默认端口 " + CastConfig.DEFAULT_PORT);
        return CastConfig.DEFAULT_PORT;
    }

    private void launchVr() {
        startActivity(new Intent(this, VrActivity.class));
    }

    /**
     * 眼镜手柄（蓝牙 HID）没有触屏，只有方向键/确认键形态的按键：
     * 把可点击控件设为可聚焦，DPAD/确认键走系统焦点导航即可操作控制台。
     */
    private void enableKeyFocus(View view) {
        if (view == null) return;
        if (view instanceof ViewGroup) {
            final ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); ++i) {
                enableKeyFocus(group.getChildAt(i));
            }
        }
        if (view instanceof ViewGroup && !(view instanceof Spinner)) return;  // 容器本身不聚焦
        final boolean clickable = view.isClickable() || view instanceof EditText
                || view instanceof SeekBar;
        if (clickable) {
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
        }
    }

    /** 焦点导航兜底：没有可聚焦控件时，上下键直接滚动页面。 */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            final View focus = getCurrentFocus();
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (focus == null && consoleScroll != null) {
                        consoleScroll.scrollBy(0,
                                event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP ? -dp(120) : dp(120));
                        return true;
                    }
                    break;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
