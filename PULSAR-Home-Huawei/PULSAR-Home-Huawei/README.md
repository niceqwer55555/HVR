# PULSAR Home · 华为 VR 框架版（投屏 + 网络媒体 + 2D 转 3D）

以 [PULSAR-Home](../PULSAR-Home/) 为蓝本，改造成运行在**华为 VR 框架**
（HUAWEI VR SDK 3.5 For OpenXR + 手机侧 `com.huawei.hvrsdkserverapp`）上的
Home / 投屏 / 网络媒体应用。原 PULSAR-Home 直接驱动 CV10 外屏并自带镜片畸变校正，
这里改为由华为 VR 系统完成双目合成与手柄输入（操控与显示交给华为框架）；
功能上保留投屏、局域网/云盘媒体浏览与播放、2D 转 3D，裁掉影院专属 UI、
空间桌面、追踪与外屏调参等与华为框架重叠或不适用的部分。

## 保留的功能（只保留投屏）

| 功能 | 说明 |
| --- | --- |
| 本机屏幕投屏 | `MediaProjection → VirtualDisplay → SurfaceTexture`，长边上限 3200（与 PULSAR `phoneCaptureSpec` 一致），屏幕旋转自动 `resize` |
| 局域网投屏 | TCP 接收 `HVRC` 头 + Annex-B H.264，`MediaCodec` 硬件解码到同一纹理；电脑/另一台手机运行 [`tools/pulsar_cast_sender.py`](tools/pulsar_cast_sender.py) 推流 |
| 空间大屏 | 距离 0.6–6.0 m、宽度 0.5–4.5 m、仰角 ±60°、曲率 0–1；2D 控制台预设 + VR 内握持键拖动/摇杆调整，自动持久化 |
| 立体 / 投影 | 平面 2D、半宽/全宽 SBS、半高/全高 OU、VR180（SBS/单眼）、VR360（SBS/单眼）；单眼画面宽高比与 PULSAR `PhoneDisplayGeometry` 一致 |
| 6DoF / 3DoF 手柄 | 扳机点击/拖动画面对应位置；握持+转头移动窗口；握持+摇杆缩放/推远；摇杆上下滚动；Home 短按复位、长按 0.7 s 切换操控方式 |
| 注视操控 | 头部视线 + 1 秒驻留点击（可在 2D 控制台关闭驻留点击，只保留光束/准星） |
| 射线操作被投屏应用 | 本机投屏时把射线点击/拖动/滚动经 `VrAccessibilityService`（来自 PULSAR-Home）注入为系统触摸；局域网投屏时把 `DOWN/MOVE/UP/SCROLL` 文本行回传发送端 |
| 局域网媒体浏览 | SMB / WebDAV / FTP / DLNA（`LanBrowserUi` + `LanMediaHub` + `LanStreamProxy`，移植自 PULSAR-Home）：扫描设备、浏览目录、文件名自动识别 3D/VR 排列，经本地 Range 代理转成 `http://127.0.0.1` 由 `MediaPlayer` 在空间大屏播放 |
| 云盘 | 115 / 夸克 / 阿里云盘 / 百度网盘 / 123pan / OneDrive / PikPak / 迅雷 / 光鸭（`CloudBrowserUi` + `CloudDriveClient` + `GuangyaSession`）：账号登录（二维码/网页）、目录浏览、播放地址解析后走同一播放通路 |
| 网络串流 | 手动输入 `http(s)://`、`rtsp://`、`.m3u8` 地址直接播放；VR 内扳机单击 = 播放/暂停，摇杆上下 = ±10 s 快进快退 |
| 2D 转 3D | MNN + Depth Anything V2 Small（`assets/models/depth_da2s.mnn`，48 MB fp16）：平面 2D 窗口实时深度估计，左右眼按深度做视差偏移（强度/收敛可调，`CastNative.nativeSetDepth3d`），模型缺失或非平面窗口自动降级 |
| 2D 控制台 | 未连接眼镜时可见：投屏授权、端口/本机 IP、窗口与立体参数、2D 转 3D 开关与强度、操控方式、无障碍开关、局域网/云盘浏览卡片、播放状态与暂停/停止、自检 |

## 裁掉的功能

立体影院专属 UI（播放记录/字幕叠加 UI、mpv 播放器、FSR/局部 AI 超分、播放历史界面）、
空间桌面/应用墙、空间环境（GLB/全景）、PULSAR 追踪与 6DoF 手柄/CF20 手环/裸手手势、
USB CV10 驱动与镜片畸变校正、PULSAR 自带的触控板 UI、外挂字幕叠加（华为版已裁，
播放记录 `CinemaPlaylistStore` 与字幕解析 `CinemaSubtitleHelper` 已随移植保留备用）。
工程里也没有引入任何 HGhub 网页前端或 Rust 插件运行时。

## 架构

```
2D 控制台 MainActivity（投屏授权 / 参数 / 无障碍开关 / 自检）
   │ MediaProjection 授权 或 局域网端口
   ▼
CastService（前台服务） ── 本机 VirtualDisplay ─┐
                         ├─ 局域网 H.264/MediaCodec ─┤
                         └─ 网络媒体 MediaPlayer（局域网/云盘/串流）─┴─► SurfaceTexture(OES)
                                                                        │
VrActivity（SurfaceView）→ CastNative(JNI) ─────────────────────────────┤
   │ libpulsar_home_hvr.so（OpenXR 会话 + 空间大屏 + 手柄/注视）         │
   │ libMNN.so：Depth Anything V2 Small → 深度纹理（2D 转 3D 视差）      │
   ▼                                                                  ▼
华为 VR 框架（libxr_loader.so → com.huawei.hvrsdkserverapp）      华为 VR Glass 双目显示

射线事件（OpenXR aim pose → 命中窗口的 u,v）
   ├─ 本机投屏 → VrAccessibilityService.dispatchGesture → 系统触摸
   └─ 局域网投屏 → TCP 控制行回传发送端
```

- 原生 OpenXR 层建立在已跑通的 HUAWEI VR SDK 3.5 OpenXR 宿主上（实例→系统→GLES 需求→EGL→会话、
  双 swapchain、华为 6DoF/3DoF 交互配置、外部 OES 纹理 + 等距柱状球幕着色器、曲率大屏网格）。
- 触摸注入服务 `VrAccessibilityService` 直接移植自 [PULSAR-Home](../PULSAR-Home/)，
  坐标映射与 `PhoneDisplayGeometry` 的立体裁剪规则一致（SBS/OU 取左侧/上部半幅）。

## 构建

```bash
# 依赖：Android SDK 34、NDK（26.1+）、CMake 3.22.1、JDK 17
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

需要的外部二进制文件（不在上游公开仓库内，需自行放入）：

| 文件 | 来源 |
| --- | --- |
| `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libxr_loader.so` | `hvrsdk-openxr-3.5.0.79/sdkDemo/HVRSDK_XrDemo/jni/<abi>/libxr_loader.so`（或 `sdkDemo/openXRsdk/jni/<abi>/`） |
| `app/libs/hvrbridge.jar` | `hvr_sdk_for_unity_xr_plugin_main.zip` → `Runtime/Android/`；提供 `com.huawei.hvr.LibUpdateClient`，`VrActivity` 以反射调用 |
| `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libMNN.so` | [MNN 3.6.2](https://github.com/alibaba/MNN/releases/tag/3.6.2) Android 官方包（cpu+opencl+vulkan）；2D 转 3D 推理 |
| `app/src/main/assets/models/depth_da2s.mnn` | Depth Anything V2 Small fp16 ONNX（`onnx-community/depth-anything-v2-small`）经 `mnnconvert -f ONNX --fp16` 转出，48 MB；缺失时 2D 转 3D 自动降级 |

`libxr_loader.so` 与 `hvrbridge.jar` 属华为 SDK 再分发受限文件，本仓库未提交，但当前
`/workspace/PULSAR/PULSAR-Home-Huawei` 的构建环境里已放好（来自资料库的两个 SDK 包）。
`app/src/main/cpp/include/openxr/` 为 OpenXR 标准头，MIT 许可。

## 使用

1. 安装 `app-debug.apk`（包名 `dev.pulsar.home.huawei`，应用名 **PULSAR Home VR**）。
2. 首次使用：在手机桌面打开应用（未插眼镜时的 2D 控制台）：
   - 点「打开系统无障碍设置」→ 开启 **PULSAR Home 射线手势**（用于本机投屏的射线点击/滑动）。
   - 按需要设置空间大屏、立体/投影模式、操控方式。
3. 投屏：
   - **本机屏幕**：点「投屏本机屏幕并进入 VR」→ 系统录屏授权 → 进入 VR 空间大屏。
     （华为 `vr_only` 模式下手机屏幕本身就是 VR 输出，镜像本机会自捕获；该路径主要用于调试/非 vr_only 设备。）
   - **电脑桌面 / 另一台手机**：点「接收局域网投屏并进入 VR」，然后在电脑运行：
     ```bash
     python3 tools/pulsar_cast_sender.py <手机IP> <端口>
     # 例：python3 tools/pulsar_cast_sender.py 192.168.1.20 8765
     # 支持 --input demo.mp4 联调；需要本机有带 libx264 的 ffmpeg
     ```
4. **局域网 / 云盘播放**：在 2D 控制台「局域网与云盘」卡片添加服务器（SMB/WebDAV/FTP/DLNA
   地址与凭据）或登录云盘账号 → 浏览选片 → 文件名含 SBS/OU/VR180/360 等标记时自动切换立体模式
   → 进入 VR 在空间大屏播放。也可在「网络串流」直接粘贴视频地址。
5. **2D 转 3D**：在 2D 控制台勾选「2D 转 3D」并调强度（默认 0.6）；对平面 2D 片源生效，
   VR 内近景会有视差浮出感；开启后每帧约多一次轻量推理（392×392 输入）。
6. 从眼镜里的 Glass Home 点击本应用时，会直接进入 VR 并自动开启局域网投屏接收
   （端口为 2D 控制台保存的端口，默认 8765），等待发送端连接。
5. VR 内：
   - 扳机（扳机/点击）点按或拖动画面对应位置；摇杆上下滚动画面/列表。
   - 握持键按住 + 转头 = 移动窗口朝向/仰角；握持 + 摇杆左右 = 窗口大小，摇杆上下 = 距离。
   - Home 短按：窗口回到正前方；长按 0.7 s：在 6DoF 手柄与注视操控间切换。
   - 退出 VR（返回 Glass Home）时投屏服务同步结束，释放 MediaProjection / 解码器。

## 参数调节对照（与原 PULSAR-Home）

全部参数在 2D 控制台可调并持久化到 `SharedPreferences`，VR 运行时改参数实时下发到 OpenXR 渲染器（`CastNative.nativeSetVideoParams` / `nativeSetWindowParams`）。

| 类别 | 参数 | 状态 |
| --- | --- | --- |
| 空间大屏 | 观看距离 0.6–6 m、屏幕宽度 0.5–4.5 m、屏幕仰角 ±60°、屏幕曲率 0–1（VR 内还可握持拖动/摇杆调节） | 已实现 |
| 立体投影 | 9 种模式（2D、半宽/全宽 SBS、半高/全高 OU、VR180/360 SBS/单眼）+ 文件名自动识别 | 已实现 |
| 画面调节 | **交换左右眼**、**水平/垂直翻转**、**90° 旋转（0/90/180/270）**、**16:9 去黑边**、**亮度 0.5–1.5**、**对比度 0.5–1.5**、**饱和度 0–2**、**色温 2700–9000 K** | 本轮补齐 |
| 2D 转 3D | 开关、视差强度 0–1、**收敛面 0–1**（对应原版 `depthPosition`）；深度推理 392×392、时间平滑 | 已实现（原版 `depthMode`/`depthForeground`/`depthFlatEdges`/`depthSteadyEdges`/`depthInterpMode`/`depthFillMode` 等精细深度后处理未移植，见下） |
| 操控 | 6DoF 手柄 / 注视操控切换、注视驻留点击开关、VR 内复位 | 已实现 |
| 投屏 | 局域网接收端口、无障碍手势授权 | 已实现 |
| 原版精细深度后处理 | `depthMode`（深度源）、前景阈值、边缘平坦/稳定、插值/填充模式 | 未移植（当前用 MNN 单目估深 + 收敛面/强度两参数） |
| 原版画面/显示项 | IPD 瞳距、锐度、FSR/局部 AI 超分、90 Hz 刷新率、硬件 Mipmap、畸变校正、预测超前、稳定、手动边距裁剪 | 不适用：由华为 VR 框架与系统合成器接管，或属 CV10 外屏直驱专属 |
| 原版影院/空间项 | 字幕弹出/眼模式、环境 GLB/全景、空间桌面、CF20 手环、裸手手势 | 不适用/已裁 |

## 真机验证记录（Mate 20 Pro NOH-AN00 + VR Glass，2027-01-01）

已在 `192.168.43.10:5555`（Android 12 / SDK 31，`com.huawei.hvrsdkserverapp` 已装）上跑通：

- 从华为 VR 桌面启动 → `MainActivity` 路由到 `VrActivity` → OpenXR 会话 FOCUSED → 双目合成正常，
  无投屏信号时显示内置待机画面（网格 + 边框 + 顶部亮条，可辨别朝向）。
- 局域网投屏可用：`tools/pulsar_cast_sender.py` 推 1280×720 H.264 → `MediaCodec` 解码到 OES 纹理
  → 空间大屏实时显示（`logcat -s PulsarHomeXr` 里 `画面参数:` 行会每 5 s 打印一次当前参数）。
- 本轮修掉的三个真机问题（`versionCode 9 / 0.1.8-huawei`）：
  1. **射线从未绘制**：`PointerRay.visible` 之前只在按扳机时才置位，实际没有任何地方赋值成 true，
     手柄在线也看不到射线。现在 `valid`（被运行时追踪）即显示，右手有效时隐藏左手（单只 3DoF 手
     柄会被华为运行时同时映射到左右两条 aim 路径，避免两束射线重叠）；3DoF 没有位置信息、射线起点
     正好在眼睛处会退化成一个点，改为沿射线方向前移 0.28 m 起画（走向与命中点不变）。
  2. **摇杆“幻影推杆”**：手柄休眠/离线时 Runtime 仍回 `isActive=1` 但原始值是 `-1.0f` 之类的脏值，
     按 0.5 居中换算后变成满量程推杆——表现为画面自己旋转、局域网发送端每 150 ms 收到一条 `SCROLL`。
     现在只接受 `isActive` 且原始值落在 0.05–0.95 的读数，否则按松开处理（并打印一次诊断日志）。
  3. **首帧诊断清屏**：之前为了方便回读像素，首帧把画面清成红色再画，用户会看到一次红闪且丢掉首帧内容，
     已改为只打日志不清屏。

仍待实戴确认的项：画面在大屏里的**朝向与大小**是否与预期一致（若方向不对，VR 内左右拨动摇杆
每次旋转 90°，参数会持久化）、以及 6DoF 手柄实机下的点击/拖动/滚动精度。

## 已知限制

- 已完成真机验证的机型：Mate 20 Pro（NOH-AN00，Android 12）+ VR Glass；其他华为机型未验证。
  `libxr_loader.so` 与 `hvrbridge.jar` 与 HGhub-HVR 使用的是同一份 SDK。
- 立体/投影模式、曲率等参数在 2D 控制台设置；VR 内只支持手势调整距离/宽度/仰角/朝向
  （与 HGhub-HVR 一致，没有 VR 内设置菜单）。
- 网络媒体用系统 `MediaPlayer` 播放：MP4/HLS/RTSP 可用，DASH 与 DRM 不支持；
  云盘播放依赖 `LanStreamProxy` 本地 Range 代理，个别网盘直链有防盗链时效。
- 2D 转 3D 是单目深度估计的近似立体：视差由强度/收敛参数决定，非物理精确 3D；
  大幅度画面切换或快速运动时深度可能有 1–2 帧滞后（已做时间平滑）。
- 云盘账号登录页依赖网络与各网盘 API 现状，接口变更可能导致个别账号无法登录（原版同样风险）。
- 本机投屏的射线注入依赖系统无障碍服务开启；未开启时只显示画面，点击不会作用于手机。
- 局域网投屏的点击/滚动回传是文本行（`DOWN u v` 等），发送端示例脚本只打印控制指令，
  如需控制电脑鼠标需在发送端按该协议自行实现。
- 本机投屏模式下旋转屏幕时，`VirtualDisplay` 通过 `DisplayManager.DisplayListener` 与
  `MediaProjection.Callback.onCapturedContentResize` 自动跟随尺寸；画面立即切换可能有一帧延迟。
- 无障碍服务在 `vr_only` 应用里仍需用户在手机（未插眼镜）时手动授权一次。
