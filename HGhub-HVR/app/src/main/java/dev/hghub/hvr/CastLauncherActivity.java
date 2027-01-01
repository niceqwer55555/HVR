package dev.hghub.hvr;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * 手机侧 2D 入口：选择帧源（本机投屏 / 局域网接收 / 本地视频影院），
 * 调整空间窗口与立体投影设置，然后进入华为 VR 的 2D 提示页 / VR Activity。
 */
public final class CastLauncherActivity extends Activity {
    private static final String TAG = "HGhubHvrLauncher";
    private static final int REQUEST_CAPTURE = 1001;
    private static final int REQUEST_VIDEO = 1002;

    private TextView statusView;
    private EditText portEdit;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private View buildUi() {
        final ScrollView scroll = new ScrollView(this);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(32), dp(24), dp(24));
        scroll.addView(root);

        final TextView title = new TextView(this);
        title.setText("HGhub VR · 华为 VR");
        title.setTextSize(24);
        title.setGravity(Gravity.START);
        root.addView(title);

        final TextView subtitle = new TextView(this);
        subtitle.setText("把手机屏幕、电脑画面或本地视频，投到华为 VR Glass 的空间大屏 / 全景影院。");
        subtitle.setTextSize(14);
        subtitle.setPadding(0, dp(8), 0, dp(16));
        root.addView(subtitle);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setPadding(0, 0, 0, dp(16));
        root.addView(statusView);

        // ---- 影院：本地视频 ----
        final TextView cinemaTitle = new TextView(this);
        cinemaTitle.setText("影院：播放本地视频（支持 3D / VR180 / VR360）");
        cinemaTitle.setTextSize(16);
        root.addView(cinemaTitle);

        final Button videoButton = new Button(this);
        videoButton.setText("选择视频文件并进入 VR");
        videoButton.setOnClickListener(v -> pickVideo());
        root.addView(videoButton);

        final TextView cinemaHint = new TextView(this);
        cinemaHint.setText("在下面的“立体 / 投影”里选择片源排列；VR 内握持键拖动窗口、摇杆调大小与距离。");
        cinemaHint.setTextSize(12);
        cinemaHint.setPadding(0, dp(4), 0, dp(20));
        root.addView(cinemaHint);

        // ---- 本机投屏 ----
        final Button localButton = new Button(this);
        localButton.setText("投屏本机屏幕并进入 VR");
        localButton.setOnClickListener(v -> requestCapturePermission());
        root.addView(localButton);

        final TextView localHint = new TextView(this);
        localHint.setText("MediaProjection 采集原路径。注意：华为 VR 的 vr_only 模式下手机屏幕本身就是 VR 输出，"
                + "镜像本机会看到自捕获画面；此路径用于非 vr_only 场景或验证渲染管线。");
        localHint.setTextSize(12);
        localHint.setPadding(0, dp(4), 0, dp(20));
        root.addView(localHint);

        // ---- 局域网投屏 ----
        final TextView remoteTitle = new TextView(this);
        remoteTitle.setText("局域网投屏（推荐用于华为 VR）");
        remoteTitle.setTextSize(16);
        root.addView(remoteTitle);

        portEdit = new EditText(this);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setHint("监听端口");
        portEdit.setText(String.valueOf(CastConfig.remotePort(this)));
        root.addView(portEdit);

        final Button remoteButton = new Button(this);
        remoteButton.setText("接收局域网投屏并进入 VR");
        remoteButton.setOnClickListener(v -> startRemoteCast());
        root.addView(remoteButton);

        final TextView remoteHint = new TextView(this);
        remoteHint.setText("电脑或另一台设备运行 tools/hvr_cast_sender.py，填写上面显示的手机 IP 与端口即可把画面投过来。");
        remoteHint.setTextSize(12);
        remoteHint.setPadding(0, dp(4), 0, dp(20));
        root.addView(remoteHint);

        // ---- 空间窗口 / 立体设置 ----
        final TextView settingsTitle = new TextView(this);
        settingsTitle.setText("空间窗口与立体投影");
        settingsTitle.setTextSize(16);
        root.addView(settingsTitle);

        final TextView stereoLabel = new TextView(this);
        stereoLabel.setText("立体 / 投影模式（对应片源排列，投屏与影院共用）");
        stereoLabel.setTextSize(12);
        stereoLabel.setPadding(0, dp(8), 0, 0);
        root.addView(stereoLabel);

        final Spinner stereoSpinner = new Spinner(this);
        final ArrayAdapter<String> stereoAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CastConfig.STEREO_LABELS);
        stereoAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        stereoSpinner.setAdapter(stereoAdapter);
        stereoSpinner.setSelection(CastConfig.stereoMode(this));
        stereoSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                CastConfig.setStereoMode(CastLauncherActivity.this, position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(stereoSpinner);

        root.addView(buildSlider("视距（窗口到眼睛的距离）", 0.6f, 6.0f, CastConfig.distance(this),
                "%.2f m", value -> CastConfig.setWindowParams(this, value, CastConfig.width(this),
                        CastConfig.elevationDeg(this), CastConfig.curvature(this))));
        root.addView(buildSlider("窗口宽度", 0.5f, 4.5f, CastConfig.width(this),
                "%.2f m", value -> CastConfig.setWindowParams(this, CastConfig.distance(this),
                        value, CastConfig.elevationDeg(this), CastConfig.curvature(this))));
        root.addView(buildSlider("仰角", -30.0f, 30.0f, CastConfig.elevationDeg(this),
                "%.0f°", value -> CastConfig.setWindowParams(this, CastConfig.distance(this),
                        CastConfig.width(this), value, CastConfig.curvature(this))));
        root.addView(buildSlider("曲率（0 平面，1 半圆柱）", 0.0f, 1.0f, CastConfig.curvature(this),
                "%.2f", value -> CastConfig.setWindowParams(this, CastConfig.distance(this),
                        CastConfig.width(this), CastConfig.elevationDeg(this), value)));

        // ---- 操控方式（对应 PULSAR-Home 的“操控方式四选一”）----
        final TextView controlTitle = new TextView(this);
        controlTitle.setText("操控方式");
        controlTitle.setTextSize(16);
        controlTitle.setPadding(0, dp(18), 0, 0);
        root.addView(controlTitle);

        final Spinner controlSpinner = new Spinner(this);
        final ArrayAdapter<String> controlAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CastConfig.CONTROL_MODE_LABELS);
        controlAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        controlSpinner.setAdapter(controlAdapter);
        controlSpinner.setSelection(CastConfig.controlMode(this));
        controlSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                CastConfig.setControlMode(CastLauncherActivity.this, position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(controlSpinner);

        final CheckBox gazeInteract = new CheckBox(this);
        gazeInteract.setText("注视驻留点击画面（盯住 1 秒自动点击）");
        gazeInteract.setChecked(CastConfig.gazeScreenInteract(this));
        gazeInteract.setOnCheckedChangeListener((buttonView, isChecked) ->
                CastConfig.setGazeScreenInteract(CastLauncherActivity.this, isChecked));
        root.addView(gazeInteract);

        final TextView controlHint = new TextView(this);
        controlHint.setText("华为 VR 支持的操控方式：\n"
                + "· 注视操控：用头部视线当准星，对准窗口后准星圆环从正上方顺时针填充，满 1 秒触发一次点击；"
                + "视线移动超过 0.045 屏幅或离开窗口会重新计时。VR180 / VR360 全景下不参与。\n"
                + "· 6DoF 手柄：原有的射线点击与窗口手势。\n"
                + "· VR 内长按 Home 键 0.7 秒可在两种方式间切换，选择会自动记住。\n"
                + "· 华为 VR Glass 无 CF20 手柄与 CV10 相机，对应手势未移植。");
        controlHint.setTextSize(12);
        controlHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(controlHint);

        final TextView inputHint = new TextView(this);
        inputHint.setText("VR 内操作：\n"
                + "· 6DoF 手柄：扳机键点击 / 拖动内容（回传发送端）；握持键按住 + 转头拖动窗口；"
                + "握持 + 右摇杆调大小 / 距离；未握持时右摇杆上下滚动\n"
                + "· 注视操控：视线对准窗口，圆环填满 1 秒即点击；关闭“注视驻留点击”后只显示光束与准星（纯净观影）\n"
                + "· Home 键短按：窗口回到正前方（最近复位）；长按 0.7 秒：切换操控方式");
        inputHint.setTextSize(12);
        inputHint.setPadding(0, dp(16), 0, 0);
        root.addView(inputHint);

        return scroll;
    }

    private interface FloatConsumer {
        void accept(float value);
    }

    private View buildSlider(String label, final float min, final float max, float value,
                             final String format, final FloatConsumer onChange) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, 0);

        final TextView title = new TextView(this);
        title.setTextSize(13);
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

    private void refreshStatus() {
        final String ip = localIpAddress();
        statusView.setText(String.format(Locale.ROOT,
                "本机 IP：%s\n局域网投屏端口：%d\n（需与发送端处于同一局域网）",
                ip, CastConfig.remotePort(this)));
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

    private void requestCapturePermission() {
        final MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            toast("系统不支持 MediaProjection");
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CAPTURE);
    }

    private void pickVideo() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        try {
            startActivityForResult(intent, REQUEST_VIDEO);
        } catch (Throwable t) {
            toast("没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CAPTURE) {
            if (resultCode != RESULT_OK || data == null) {
                toast("未授权投屏");
                return;
            }
            final Intent service = new Intent(this, CastService.class);
            service.setAction(CastService.ACTION_START_LOCAL);
            service.putExtra(CastService.EXTRA_RESULT_CODE, resultCode);
            service.putExtra(CastService.EXTRA_RESULT_DATA, data);
            startForegroundService(service);
            launchVr(null);
            return;
        }
        if (requestCode == REQUEST_VIDEO) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                return;
            }
            final Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable t) {
                Log.w(TAG, "takePersistableUriPermission 失败", t);
            }
            // 影院模式不经过 CastService，先停掉可能残留的投屏前台服务。
            stopService(new Intent(this, CastService.class));
            launchVr(uri.toString());
        }
    }

    private void startRemoteCast() {
        final int port = parsePort();
        CastConfig.setRemotePort(this, port);
        final Intent service = new Intent(this, CastService.class);
        service.setAction(CastService.ACTION_START_REMOTE);
        service.putExtra(CastService.EXTRA_PORT, port);
        startForegroundService(service);
        launchVr(null);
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

    /** 优先走华为官方 2D 连接提示页（hvrprompt.aar 提供的 com.huawei.vrlab.HVRModeActivity）。 */
    private void launchVr(String videoUri) {
        final Intent prompt = new Intent("com.huawei.android.vr.PROMPT");
        prompt.setPackage(getPackageName());
        if (videoUri != null) prompt.putExtra(HvrVrActivity.EXTRA_VIDEO_URI, videoUri);
        if (prompt.resolveActivity(getPackageManager()) != null) {
            startActivity(prompt);
        } else {
            final Intent vr = new Intent(this, HvrVrActivity.class);
            if (videoUri != null) vr.putExtra(HvrVrActivity.EXTRA_VIDEO_URI, videoUri);
            startActivity(vr);
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
