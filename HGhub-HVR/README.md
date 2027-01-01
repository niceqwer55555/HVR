# HGhub VR（华为 VR 框架版）

把 [HGhub](https://github.com/Minireel/HGhub) 的插件化播放器前端接入 **华为 VR 框架（HUAWEI VR SDK 3.5 For OpenXR）**，以 OpenXR 空间大屏播放 HGhub 选择的视频流，支持 6DoF 手柄与注视操控、2D / 3D SBS / OU / VR180 / VR360 投影，以及窗口距离、宽度、仰角、曲率调节。

底座来自 `hvr-cast v0.3.0`（PULSAR 投屏管线的华为 VR OpenXR 移植），渲染、追踪与输入已全部换成 HVR SDK OpenXR 链路。

## 架构

```
手机（华为 VR Glass 主机）
├─ HGhubActivity（2D 主入口）
│   ├─ WebView 加载 assets/hghub（HGhub 前端 dist，相对路径构建）
│   ├─ hvr-bridge.js + @JavascriptInterface HGhubHVR
│   │   ├─ Tauri IPC：基础宿主命令 + hpp_manage → HppNative → libhghub_hpp_android.so
│   │   │     （与桌面端同一份 hghub-hpp：QuickJS 插件运行时、媒体会话、本地代理）
│   │   └─ HVR 播放桥（play / setStereoMode / setControlMode / recenter）
│   └─ 右上角 "VR" 工具条：流地址、标题、立体/操控方式、投屏设置入口
│                       │ HvrPlayback.submit(url, title, stereoMode)
│                       ▼
└─ HvrVrActivity（VR 入口，com.huawei.android.vr.action.MAIN）
    ├─ 反射调用 com.huawei.hvr.LibUpdateClient.runUpdate()
    ├─ 原版界面模式（默认）：HGhub WebView 软件渲染 → Canvas 按 90° 旋转缩放
    │   → nativeSetUiPixels → OpenXR 空间大屏；手柄射线 → WebView 触摸注入，
    │   右摇杆上下滚动页面（交互热期 ~8fps，空闲 ~1fps 兜底）
    ├─ 视频模式：MediaPlayer → SurfaceTexture(OES)，同一纹理服务 HGhub 流、本地影院与投屏
    ├─ libhghub_hvr.so：OpenXrApp（EGL + OpenXR 会话/交换链/动作/帧循环）
    │   └─ WindowRenderer：空间窗口、9 种立体/投影模式、射线与注视准星
    └─ Home 键：短按复位；长按 0.7 秒切换 6DoF 手柄 / 注视操控
```

## 目录

```
HGhub-HVR/
├─ app/src/main/AndroidManifest.xml         华为 VR 清单（vr_only / 3dof|6dof / VR action / queries）
├─ app/src/main/java/dev/hghub/hvr/
│   ├─ HGhubActivity.java                   2D 主入口 + WebView + JS 桥 + 文件选择
│   ├─ HppNative.java                       HPP 插件运行时 JNI 桥（init / dispatch）
│   ├─ HvrPlayback.java                     播放请求与立体/操控方式持久化
│   ├─ HvrVrActivity.java                   VR 入口：hvrbridge + MediaPlayer + native 生命周期
│   ├─ CastNative.java                      JNI 回调桥（OES 纹理、窗口参数、输入事件）
│   ├─ CastConfig.java                      窗口与投屏参数（模式持久化委托 HvrPlayback）
│   ├─ CastService.java                     投屏帧源（MediaProjection / 局域网 H.264）
│   └─ CastLauncherActivity.java            投屏 / 本地影院高级设置
├─ app/src/main/cpp/
│   ├─ openxr_app.{h,cpp}                   OpenXR 实例/会话/交换链/手柄/注视/帧循环
│   ├─ window_renderer.{h,cpp}              OES 空间窗口与 9 种立体投影着色器
│   ├─ hghub_hvr_jni.cpp                    JNI 入口
│   └─ include/openxr/*.h                   Khronos OpenXR 1.0 标准头
├─ app/src/main/assets/hghub/               HGhub 前端 dist + hvr-bridge.js
├─ app/libs/hvrbridge.jar                   华为 LibUpdateClient（来自 Unity XR 插件包）
├─ app/src/main/jniLibs/<abi>/libxr_loader.so  华为 OpenXR 加载器（双 ABI）
├─ app/src/main/jniLibs/<abi>/libhghub_hpp_android.so  HPP 插件运行时（双 ABI，由 rust/ 构建）
├─ rust/                                    hghub-hpp 源码副本 + hpp-android JNI 适配层
├─ scripts/build-hpp-android.sh             构建插件运行时并复制到 jniLibs
└─ tools/hvr_cast_sender.py                 局域网投屏发送端
```

## 华为 SDK 依赖（已内置）

来自你提供的两个 SDK 包，均为本次改造的实际依赖：

| 文件 | 来源 | 用途 |
|---|---|---|
| `app/src/main/jniLibs/armeabi-v7a/libxr_loader.so` | `hvrsdk-openxr-3.5.0.79.zip` → `sdkDemo/HVRSDK_XrDemo/jni/armeabi-v7a/` | 32 位 OpenXR loader（生产 ABI） |
| `app/src/main/jniLibs/arm64-v8a/libxr_loader.so` | 同上 `jni/arm64-v8a/` | 64 位 OpenXR loader |
| `app/libs/hvrbridge.jar` | `hvr_sdk_for_unity_xr_plugin_main.zip` → `com.unity.xr.hvrsdk/Runtime/Android/` | `com.huawei.hvr.LibUpdateClient` |
| `app/src/main/cpp/include/openxr/*.h` | `hvrsdk-openxr-3.5.0.79.zip` → `sdkDemo/HVRSDK_XrDemo/jni/openxr/` | OpenXR + `openxr_hw.h` 华为扩展头 |

`libvrsdk.so` 由华为手机上的 `com.huawei.hvrsdkserverapp` 提供，不在 SDK 包内，无法随 APK 分发。`libxr_loader.so` 与 `hvrbridge.jar` 属华为 SDK 再分发受限文件，仅用于本地构建，不要提交到公开仓库。

## 构建

需要 Android SDK（compileSdk 34 / build-tools 34）、NDK r26b（26.1.10909125）、CMake 3.22.1、JDK 17：

```bash
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

CMake 直接以 `IMPORTED` 方式链接 `app/src/main/jniLibs/${ANDROID_ABI}/libxr_loader.so`（已通过 `readelf -d` 确认两个 ABI 的 `libhghub_hvr.so` 均 `NEEDED libxr_loader.so`，且不含占位符号）；缺失时才退回 `openxr_loader_stub.cpp`。

插件运行时的 `.so` 已随仓库放在 `app/src/main/jniLibs/<abi>/`，一般无需重编。改了 `rust/hpp` 后可用下面的脚本重新生成（需要 Rust 1.90+、`rustup target add aarch64-linux-android armv7-linux-androideabi`、NDK r26b 与 libclang）：

```bash
ANDROID_HOME=/path/to/Android/Sdk ./scripts/build-hpp-android.sh
./gradlew :app:assembleDebug
```

Release 构建产出未签名包，需用自有 keystore 签名：

```bash
./gradlew :app:assembleRelease
$ANDROID_HOME/build-tools/34.0.0/apksigner sign --ks my.jks \
  --out HGhub-HVR-release.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk
```

## 使用（华为官方启动流程，务必照做）

> **vr_only 应用在插上眼镜后，手机屏幕不再显示 2D 内容**（华为官方 FAQ 问题六：
> 华为 VR 应用不支持在手机上运行，桌面图标默认隐藏）。从手机桌面点图标看不到画面是正常现象。

1. **拔下眼镜安装 APK**，在手机屏幕上授予存储等权限。
2. **未插眼镜**时打开「HGhub VR」：默认进入 HGhub 原版网页界面（与桌面版同一套前端），
   可正常点播视频并提交到 VR；带 `EXTRA_CONSOLE`（或从投屏设置页进入）才显示原生自检控制台。
   - 若界面不出现，可 root 后执行 `adb shell setprop hvr.imm.mobile enable` 打开手机调试显示（华为 FAQ 问题四）。
3. 在网页界面点播视频后**插上眼镜**，按华为 VR Launcher 提示完成空间确认。
4. **正式入口：戴上眼镜，从 Glass Home（华为 VR 桌面）点开 HGhub VR** —— 框架以
   `com.huawei.android.vr.action.MAIN` 拉起入口，直接进入 VR 模式并在空间大屏上显示
   **HGhub 原版界面**（默认旋转 90°、距离 2.8m、宽 2.2m，均可在 VR 内 Home 菜单调整），
   用手柄射线直接浏览选片；点播后自动切到视频大屏，停止/返回可切回界面大屏。
   不要用 adb 强制启动 VR Activity（ALVR 华为专版实测会把手机 2D 界面投到眼镜）。
5. VR 内操控（界面大屏与视频大屏通用）：
   - **6DoF 手柄**：扳机点击界面大屏即向 WebView 注入触摸（选片/按钮/输入）；视频大屏扳机暂停/播放；握持键按住 + 转头拖动窗口；握持键 + 右摇杆缩放/拉近推远；未握持时右摇杆上下滚动；Home 键短按复位、长按 0.7 秒切换操控方式。
   - **3DoF 手柄**：扳机点击界面大屏注入触摸；触控板滑动滚动页面/调节窗口；触控板按下拖动窗口；Home 键同 6DoF。射线起点为头部位置（3DoF 手柄无位置追踪）。
   - **注视操控**：头部视线准星对准窗口驻留 1 秒触发暂停/播放。

## 3DoF / 6DoF 双手柄兼容（华为官方方案）

- Manifest 声明 `com.huawei.vr.application.freeDegree = "3dof|6dof"`（华为开发者文档支持的写法，
  官方答复确认：单 APK 同时支持两类手柄，App 用 `XrSpaceLocationFlags` 实时区分手柄类型）。
- 绑定策略（防崩溃）：
  - 华为 Runtime 的 `libvrsdk.so!hxrFindProfileForDevice` 在应用**同时建议两条** Huawei profile 时会崩溃
    （LHT02/HuaweiVRGlass-ALVR 实测记录）。
  - 本工程默认只建议 6DoF 的 `/interaction_profiles/huawei/6dof_controller`（声明 `3dof|6dof` 时
    Runtime 按 6DoF 会话运行，官方确认此时位置/朝向位均有效）；仅当 Runtime 拒绝该 profile 时
    才降级建议 3DoF 的 `/interaction_profiles/huawei/controller`——任何时刻最多一条 profile 生效。
- 输入循环只要求 orientation 有效，position 无效（3DoF）时以头部位置作射线起点；
  注视操控始终可用作 3DoF 无手柄兜底。

## 闪退修复记录（v0.1.1）
1. 入口 Activity `HGhubActivity` 依据官方 Demo 补上 `com.huawei.android.vr.action.MAIN` + `DEFAULT` intent-filter——`vr_only` 应用点开图标时华为 VR 框架以此 action 接管启动，缺失会导致打开即崩溃。
2. `freeDegree` 由 `6dof` 改为 `3dof|6dof`：在 3DoF 设备（VR Glass 标准版）上声明 6dof 会被框架拒绝。
3. 删除 `android.hardware.vr.headtracking` required=true 的 uses-feature（官方 Demo 无此声明，3DoF 头显不满足会被兼容性检查拦下）。
4. 补齐官方 Demo 同款权限 `ACCESS_NETWORK_STATE`、`MODIFY_AUDIO_SETTINGS`。

## 没画面排查修复（v0.1.2）

1. **VR 端加屏幕可见状态条**（`HvrVrActivity` 底部 TextView）：
   - OpenXR 初始化/错误消息（`CastNative.onStatus` → `statusListener`）直接显示在屏幕上，不再只写 logcat；
   - 视频流打开失败、MediaPlayer 错误码（what/extra）、播放分辨率都会显示；
   - 渲染进入循环且视频就绪 2 秒后自动隐藏，不影响正常观影。
   - 若状态条停留在某条错误上，把该文字（或截图）发给开发即可定位。
2. **2D 端补 `hpp_manage` 命令**：HGhub 前端启动时会先 `invoke("hpp_manage", {action:"host.media.configure"})` 再拉 `list()`，此前桥里没有该命令导致整条链路报"宿主未实现命令"、片库停在错误态；现对 `host.media.configure/host.boot/list/library.list/library.put/media.release/updates.*` 返回真实空结果，页面正常渲染空态。
3. **2D 端加引导提示条**：说明片库插件未移植、点右上角 VR 输入视频流地址观影。
4. 修复 `HGHUB` 桥 `recenter()` 在 native 未加载时可能抛 `UnsatisfiedLinkError` 的问题。
5. `HvrVrActivity` 在 native 库未加载 / 无视频源时给出明确屏幕提示。

## VR 影院前端（assets/hghub）

`assets/hghub` 由当前 HGhub 前端以 `--base ./` 构建后部署，包含 `src/vr/` 的 VR 影院模块：

- **大屏模式**：WebGL2 弧形/平面影院大屏，支持尺寸（60–600 英寸）、观看距离、屏幕高度、曲率、画面缩放/亮度、观影环境（影院/星空/纯黑）；预设「影院大屏 / 巨幕 IMAX / VR 视频自动」。
- **VR 视频设置**：投影自动/平面/180°/360°，3D 格式自动/2D/左右/上下，交换左右眼；可在网页设置页调整，也可在 VR 预览中按 `P`（或手柄握把键）呼出射线交互的设置面板。
- **WebXR 头显与 2D 预览**：支持 `immersive-vr` 的浏览器/头显直接进入；普通屏幕可点「VR 预览」拖动环视。
- **华为 VR 原生桥**：Android WebView 没有 WebXR 时，播放页「更多 → 进入 VR（华为眼镜）」会把当前 VR 设置推断成投影/立体模式（surface 映射到 `CastConfig.STEREO_*` 0/2/4/5/6/7/8），调用 `HGhubHVRBridge.play(url, title, mode)` 交给原生 OpenXR 空间大屏渲染。

## 前端桥契约（assets/hghub/hvr-bridge.js）

| 接口 | 说明 |
|---|---|
| `window.__TAURI_INTERNALS__.invoke(cmd, args)` | 将 `@tauri-apps/api/core` 命令映射到 `HGhubHVR.invoke`；`hpp_manage` 解包 `{ok,value/error}` 并保留 `code/pluginId` 等错误字段 |
| `pick_plugin_files` / `pick_plugin_directory` | 通过系统文件选择器（SAF）选择插件文件或列表目录，复制到应用缓存后交给 Rust 运行时读取；结果经 `window.__hvrPickDone` 回传 |
| `window.HGhubHVRBridge.play(url, title, stereoMode)` | 提交流地址并拉起 VR Activity |
| `setStereoMode(mode)` / `setControlMode(mode)` / `recenter()` / `openCastSettings()` | VR 参数与设置入口 |
| `getState()` | 返回 `{host, stereoMode, controlMode, stereoLabels}` |
| 原生 `window.HGhubHVR.play(url, title, stereoMode)` | `@JavascriptInterface` 直调 |

## HPP 插件运行时（已接入）

Android 壳原来只返回空插件列表；现在把与桌面端**完全相同的 `hghub-hpp` crate**编译为 `libhghub_hpp_android.so`（源码见 `rust/`），由 `HppNative` 通过 JNI 调用：

- `nativeInit(applicationContext, dataDir)`：初始化 `ndk-context`（供 hghub-hpp 读取系统代理）、绑定 `security.json` / 代理配置，在 `dataDir/hpp` 打开 `PluginManager`，并创建 2 线程 Tokio 运行时。
- `nativeDispatch(action, paramsJson)`：直接调用 `hghub_hpp::ipc::dispatch`，覆盖 `list`、`import`、`distribution.preview/apply`、`enable/disable/remove`、`call`、`settings.*`、`endpoint.*`、`media.prepare/release`、`live.prepare`、`library.*`、`updates.*`、`subscriptions.*`、`proxy.*` 等全部动作；返回值包成 `{ok:true,value}` / `{ok:false,error}`。
- **已可用**：插件中心导入（HTTPS 地址 / 粘贴代码 / 选择本地 `.js`/`.json` 文件 / 选择列表目录）、启用与初始化、列表、插件首页信息流、详情、分集、播放地址解析与本地媒体代理、插件设置页、更新检查与订阅、片库。
- **未接入的原生回调**：`WebLoginProvider`（插件账号的网页登录窗口，`auth.login` 会报错，需要后续把 `LoginWebViewActivity` 移植过来）；`DocumentReader`（插件自行选文件/SAF 目录的能力）。这两项不影响导入与常见内容源播放。
- 插件导出的外链由 `open_url` 交给系统浏览器；`open_external_media` 转为在当前立体模式下用 VR 播放器打开。
- 安全：沿用 hghub-hpp 的严格安全模式（`app_boot` 返回 `strict_security:true`，设置页可切换；`security_set` 目前仍是壳的占位实现，切换后不会落盘到 Rust 的 `security.json`——需要时可在 `HppNative` 增加一个 `security.set` 动作）。

## 验证状态（构建机，无真机）

- HGhub 前端：`pnpm exec vite build --base ./` 成功，`dist` 完整打入 `assets/hghub`。
- Java：`javac -source 17 -target 17 -cp android-34.jar` 全部 7 个类编译通过（0 错误）。
- C++：`g++ -std=c++17 -fsyntax-only` 对 `openxr_app.cpp`、`window_renderer.cpp`、`hghub_hvr_jni.cpp` 全部通过（0 警告）。
- JNI：9 个 native 方法与 `Java_dev_hghub_hvr_CastNative_*` 符号逐一匹配；manifest 中 4 个 Activity/Service 类均存在；`hvr-bridge.js` 通过 `node --check`。
- APK：`./gradlew :app:assembleDebug :app:assembleRelease` 成功（Gradle 8.7 / AGP 8.5.2 / NDK 26.1.10909125 / CMake 3.22.1 / JDK 20）；debug 与 release 均通过 `apksigner verify`，`aapt dump badging` 确认包名 `dev.hghub.hvr`、应用名 `HGhub VR`、ABI `arm64-v8a`/`armeabi-v7a`、入口 `dev.hghub.hvr.HGhubActivity`、`minSdk 29`/`targetSdk 34`。
- 插件运行时（本轮新增）：Rust 交叉编译 `aarch64-linux-android` + `armv7-linux-androideabi` 成功（`libhghub_hpp_android.so` 6.9 MB / 5.0 MB，导出 `JNI_OnLoad`、`nativeInit`、`nativeDispatch`，仅依赖 `libc/libm/libdl`）；同一份源码在宿主 JVM 上实测：`init` → `host.media.configure` → `import`（插件 `status:"ready"`、`methods:["media.getDetail","media.resolvePlayback","feed.list"]`）→ `list` → `call feed.list` 返回 `{"items":[{"id":"a","title":"hello"}],"next":null}`，错误插件能正确返回带 `message/stack` 的 `PluginError`。
- 新 APK：`./gradlew :app:assembleDebug` 成功，产物 `app-debug.apk` 9.2 MB（debug 签名），含 `libhghub_hpp_android.so`、`libhghub_hvr.so`、`libxr_loader.so`（双 ABI）与更新后的 `hvr-bridge.js`；`aapt2 dump badging` 与 `apksigner verify` 通过。
- 前端：用模拟桥在 Chromium 中加载 `assets/hghub` 成功（无运行时错误，启动时按序调用 `hpp_manage host.media.configure` → `list` → `library.list`）；`hvr-bridge.js` 在 Node 中验证 `hpp_manage` 成功/错误解包、`pick_plugin_files` / `pick_plugin_directory` 回调与旧命令透传。
- 真机运行仍需 HUAWEI VR Glass + `com.huawei.hvrsdkserverapp` 实测（本机无 KVM/模拟器、无真机）。

## 已知限制

1. **流格式**：播放走 Android `MediaPlayer`，支持 MP4、部分 HLS；需要自定义请求头（Referer/UA）、DASH 或 DRM 的流需换用 ExoPlayer/Media3。
2. **未做真机验证**：`libvrsdk.so` 与手柄交互需设备侧运行；logcat 判据见 `docs/PORTING.md` 与 `quest2openxr` 的 `deploy_hvr.py`。
3. **插件账号登录**：插件走 `auth.login` 时依赖原生网页登录窗口（`WebLoginProvider`），当前 APK 未接入，会返回插件错误；不需要登录的内容源不受影响。
4. **`vr_only` 自捕获**：本机 MediaProjection 投屏在 `vr_only` 下会看到自捕获递归，应优先使用流播放或局域网投屏。
5. **签名**：交付的 `HGhub-HVR-debug.apk` 使用 Android debug 签名，`HGhub-HVR-release.apk` 使用本地自签测试证书；两者签名不同，互相覆盖安装前需先卸载；正式分发请换用自己的 keystore 重新签名。
6. **许可证**：HGhub 源码为 PolyForm Noncommercial 1.0.0（禁止商业用途）；华为 SDK 文件按其原许可使用。
