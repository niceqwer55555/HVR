# PULSAR → 华为 VR 框架 移植对照

## 1. 源码映射

| PULSAR 原实现 | 本工程 | 说明 |
| --- | --- | --- |
| `PULSAR-Home/src/dev/pulsar/home/VrHostService.java`：`startPhoneProjection` / `MediaProjection.Callback` / `reattachPhoneVirtualDisplaySurface` / `resizePhoneVirtualDisplayIfNeeded` / `phoneCaptureSpec` | `CastService.java`（MODE_LOCAL） | 保留"一次授权只 `createVirtualDisplay` 一次"、重附着替换 `Surface`、`onCapturedContentResize` 自适应、长边上限 3200、dpi 等比缩放 |
| `VrHostService` 中 `winTextures[SLOT_PHONE_APP]` + GL 线程 `updateTexImage()` / `getTransformMatrix()` | `CastNative.onOesTextureReady` / `updateCastTexture` | 纹理改由渲染线程创建，`SurfaceTexture` 在渲染线程（EGL 上下文 current）构造，每帧更新并取变换矩阵 |
| `vr_engine.cpp` 的 `setWindowTexMatrix` + OES 着色器裁剪 | `window_renderer.cpp` 的 `uTexMatrix * vUv` | 采样坐标处理方式一致（裁剪、旋转、纵向翻转由 SurfaceTexture 矩阵给出） |
| `vr_engine.cpp` 空间窗口（`configureWindow` 的 distance / width / aspect） | `WindowLayout` + `windowModelMatrix`（`T(center)·R_y(yaw)·R_x(elevation)`） | 保留距离、宽度、宽高比，补齐仰角 `elevation` 与曲率 `curvature`（横向 48 段圆柱网格） |
| `SpatialWindow` 立体模式（`StereoMode`：SBS/OU/VR180/VR360） | `window_renderer.h` 的 `StereoMode` + 片段着色器分眼裁剪 + 全景球面 | 9 档：平面 2D、半宽/全宽 SBS、半高/全高 OU、VR180 左右/单眼、VR360 左右/单眼；鱼眼、EAC 未移植 |
| `VrHostService` 窗口手势（触控板 / 手柄拖动、缩放、距离） | `OpenXrApp::handleInput` 握持键手势 | 握持+转头改偏航/仰角，握持+摇杆改大小/距离；Home 键 recenter |
| `CinemaPlayer`（本地视频播放） | `HvrVrActivity` + `MediaPlayer` → 同一 OES 纹理 | 走系统 MediaPlayer；libmpv 不引入；SAF 选片 |
| `VrHudOverlay`（眼镜内设置抽屉 + HUD） | 2D 启动页设置 + 持久化 | 眼镜内 HUD 未移植 |
| `VrEngineNative` JNI + `PULSAR` 的 OpenXR 运行时（`PULSAR-OpenXR`） | `openxr_app.cpp` | 用 HUAWEI VR SDK 3.5 OpenXR 替换自研运行时与 CV10 外屏合成 |
| 射线拾取（窗口 UV → 真实屏幕坐标） | `OpenXrApp::hitTest` + `CastService.onPointerEvent` | 拾取数学保留；输出从无障碍注入改为 TCP 回传发送端 |
| `VrAccessibilityService`（无障碍注入） | 未移植（见 §2.3） | 华为 VR 下默认屏是 VR 输出，注入本机手势无意义 |
| `VrHostService` 前台服务 / 通知 | `CastService.startForegroundInternal` | `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`（API 34+ 同时带 `SPECIAL_USE`） |
| `PULSAR-Home` 的 PC H.264 接收（仓库未含发送端） | `CastService`（MODE_REMOTE）+ `tools/hghub_hvr_sender.py` | 自定义简化协议：`HVRC` 16 字节头 + Annex-B H.264；MediaCodec surface 模式解码 |

## 2. 关键差异

### 2.1 华为 Runtime 的 OpenXR 初始化

按官方 Demo 与 ALVR 华为专版的实测结论实现：

1. `xrCreateInstance` 使用 API **1.0.3**、应用名 `HelloXR`、引擎名为空，并链入 `XrInstanceCreateInfoAndroidKHR`（VM + Activity）。
2. 建 EGL 前必须先调用 `xrGetOpenGLESGraphicsRequirementsKHR`（老 Runtime 依赖它准备图形路径）。
3. EGL 配置按官方 `egl_environment.cpp`：GLES3、RGB8、depth24、samples=0、同时支持 window 与 pbuffer。
4. 交换链格式优先 `GL_SRGB8_ALPHA8`，退回 `GL_RGBA8`；分辨率取 `recommendedImageRectWidth/Height`（真机常见 1552×1552/眼、70 Hz）。
5. 进入 OpenXR 前调用 `hvrbridge` 的 `LibUpdateClient.runUpdate()`（本工程用反射，缺 jar 不阻断编译）。
6. 启动加载器直接链接 `libxr_loader.so`，不调用 `xrInitializeLoaderKHR`（与 ALVR 华为路径一致）。

### 2.2 手柄输入

- 交互配置 `/interaction_profiles/huawei/6dof`。
- 华为 Runtime 对共享 action 的 subaction 绑定不稳定：左右手分别创建 action（`aim_left` / `aim_right` 等）。
- 路径改写：`/input/squeeze/* → /input/grip/*`、`/input/system/click → /input/home/click`、手部位姿绑定 `input/aim/pose`。
- 摇杆原始值 0..1、中心 0.5、Y 轴反向，径向死区 0.12（`normalize_thumbstick` 的 C++ 版本）。
- 映射（Milestone 1 起）：扳机 = 内容点击/拖动；握持 + 转头 = 拖动窗口（偏航/仰角）；握持 + 摇杆左右 = 缩放、上下 = 距离；未握持时右摇杆上下 = 滚动；短按 Home = recenter；长按 Home 0.7 秒 = 切换 6DoF 手柄 / 注视操控。
- 注视操控（对齐 PULSAR-Home `CTRL_GAZE` + `VrHostService` 的 `GAZE_DWELL` 逻辑）：
  - 射线：`xrLocateViews` 取双眼位置中点作原点、左眼朝向作方向（等价 `headP/headQ`），与手柄射线共用 `hitTest` 得到窗口 UV；
  - 光束：从 `headP + headQ·(0.13, -0.17, -0.40)` 的右下手位发出，不是从眼睛正前方射出；
  - 驻留：同一 UV 稳定 1 秒后 `DOWN`+`UP`，视线 UV 欧氏距离 > 0.045 或离开窗口重置，触发后需移开才可再次触发；
  - 准星：`window_renderer.cpp` 的视空间公告板着色器绘制外环 + 中心点 + 顺时针进度弧（薄荷青），淡入 10 / 淡出 3.2；
  - 画面可点：关闭后隐藏准星、不触发驻留，仅保留光束（对应 PULSAR「仅菜单 / 纯净观影」，本应用没有 HUD，故默认开启）；
  - 全景：VR180 / VR360 下不参与（对应 PULSAR 影院锁定时隐藏内容光标）。

### 2.3 为什么去掉无障碍注入

PULSAR 把手机默认屏上的普通应用投到 CV10 外屏，所以 `VrAccessibilityService.dispatchGesture` 作用在手机默认屏上就是作用在被投屏应用。
华为 VR 的 `vr_only` 应用运行在手机默认屏（VR 输出即默认屏画面），因此：

- 本机 MediaProjection 镜像到 VR 会形成自捕获递归；
- 向默认屏注入手势会打到 VR 应用自身。

所以本工程在华为 VR 上的实际投屏路径是**接收第二台设备的画面**，射线事件经同一 TCP 连接回传：

```
DOWN u v
MOVE u v
UP u v
SCROLL 0 dy
```

发送端可据此实现远端鼠标/触控（示例脚本只打印）。如果目标是继续支持本机投屏 + 注入，需要系统级能力（`INTERNAL_SYSTEM_WINDOW` /
在虚拟屏上启动第三方 Activity 的 `ACTIVITY_EMBEDDING` 权限），普通应用不可行。

## 3. PULSAR-Home 能力对照（移植进度）

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 窗口大小 / 距离 / 仰角 / 曲率 | ✅ 已移植 | `WindowLayout` + 圆柱网格；2D 启动页滑杆 + VR 内握持手势，参数持久化 |
| 窗口拖动 / 最近复位 | ✅ 已移植 | 握持键 + 转头拖动；Home 键 recenter |
| 本地 2D / 左右 3D / 上下 3D 播放 | ✅ 已移植 | `CinemaPlayer` → `MediaPlayer` → OES 纹理 |
| VR180 / VR360 全景 | ✅ 已移植（等距柱状） | 内视球面 + equirect 采样，支持左右 SBS 与单眼；鱼眼 180、EAC 3x2 未移植 |
| 投屏 / 影院共用窗口 | ✅ 已移植 | 两条帧源写同一个 `SurfaceTexture` |
| 操控方式（注视 / CF20 / 手势 / 6DoF 手柄） | ✅ 部分移植 | 注视操控 + 6DoF 手柄可切换（启动页选择或长按 Home）；CF20（私有 BLE 手柄）与裸手手势（CV10 相机）没有对应硬件 |
| 注视操控（头部视线 + 1 秒驻留点击） | ✅ 已移植 | 命中 UV 驻留 1 秒点击、0.045 屏幅容差、薄荷青准星与进度弧、画面可点开关、2.5 秒级淡入淡出；未移植 PULSAR 的 HUD 驻留（本应用无 HUD） |
| FSR 1.0 锐度 / 局部 AI 超分 / 静态子像素 | ⏳ 待做（Milestone 2） | 需要增加双眼后处理通道；`fsr1.h`、`local_sr.h` 可直接参考 |
| 2D→3D 估深 | ⏳ 待做 | 依赖 MNN 3.6.2 + ZipDepth 模型，需单独引入 |
| 眼镜内 HUD / 设置抽屉 | ⏳ 待做（Milestone 2） | 目前用 2D 启动页 + 手势替代 |
| 字幕 / 播放列表 / SMB·WebDAV·FTP·DLNA·云盘浏览 | ⏳ 待做 | 独立模块，与投屏无关 |
| libmpv 后端（DTS/TrueHD、HDR、蓝光 ISO、PGS 字幕） | ❌ 不引入 | 需要 9 个额外 .so 与许可证文件，当前用系统 MediaPlayer |
| CV10 镜片畸变 / 色差 / IPD（`cv10_optics.h`） | ❌ 不移植 | 由华为 VR Runtime 完成光学补偿 |
| CV10 USB 驱动、CF20 BLE、PULSAR 姿态客户端 | ❌ 不移植 | 依赖 CV10 / CF20 硬件与私有协议 |
| 无障碍手势注入（`VrAccessibilityService`） | ❌ 不移植 | 华为 `vr_only` 下注入打到 VR 自身，改为 TCP 回传发送端 |

## 4. 真机联调清单

1. 按 `app/src/main/jniLibs/README.md` 与根 README「依赖放置」补齐 `libxr_loader.so`、OpenXR 头文件、`hvrbridge.jar`、`hvrprompt.aar`。
2. `./gradlew :app:assembleDebug` 确认 NDK 链接通过（缺 `libxr_loader.so` 时 CMake 会退回占位 loader 并给出 WARNING）。
3. 手机安装 HUAWEI VR SDK Service 并连接 VR Glass；先跑「局域网投屏」验证链路：`logcat -s HvrCastXr HGhubHvrJni HvrCastService`。
4. 关注日志顺序：`OpenXR 实例已创建` → `OpenXR 会话已开始` → `进入渲染循环` → `发送端已连接`。
5. 若出现 `xrCreateInstance 失败`：确认 `LibUpdateClient.runUpdate()` 返回 true、`libxr_loader.so` 与 SDK Service 版本匹配（3.5.0.79）。
6. 若手柄无输入：确认 manifest 的 `freeDegree=6dof`、`queries` 中的 `com.huawei.vrhandle`，以及 Runtime 是否接受 `huawei/6dof` 配置（日志会打印 `xrSuggestInteractionProfileBindings` 返回值）。
