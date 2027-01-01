# HGhub-HVR 开发流程与踩坑记录（AI 交接文档）

> 面向后续 AI/开发者的项目交接。记录华为 VR Glass（HVR SDK / OpenXR）上开发本项目的完整流程、
> 关键坑点与验证方法。改动前先通读本文，能避免 90% 的返工。
> 更新时间：2027-01-01（v0.1.16 / versionCode 14 已验证可启动，待戴镜复测射线与快捷条点击）

## 1. 项目概况

- **目标**：在华为 VR Glass（手机端 + 眼镜，adb over WiFi：`192.168.43.10:5555`）上运行 HGhub 原版
  Web 界面（WebView 虚拟大屏）与本地/在线 3D 视频。
- **形态**：单 APK `dev.hghub.hvr`
  - `HomeActivity`：手机 2D 控制台（不再做 VR 转发，转发链会被系统杀）。
  - `HvrVrActivity`：VR 入口，直接声明 `com.huawei.android.vr.action.MAIN` intent-filter
    （对齐 ALVR 协议，vr action 由 OpenXR Activity 直连，**不要中间转发页**）。
  - native 层 `app/src/main/cpp/openxr_app.cpp` + `window_renderer.cpp`：标准 OpenXR 渲染
    （大窗 / 全景 / HUD 菜单 / 手柄射线 / 凝视驻留）。
- **UI 方案**：VR 内显示原版 HGhub 界面 = 离屏 WebView（横屏 1920×1080 视口，软件渲染）
  → 缩放为 1280×720 位图 → 上传为 VR 大屏纹理；手柄射线注入触摸事件回 WebView。

## 2. 构建环境（本机实际路径，注意与旧日志里的 D: 盘不同）

```
adb     : F:/Tools/AndroidSDK/platform-tools/adb.exe   （RKDevTool 自带 adb 是 v40，会杀掉 v41 server，别用）
JDK     : F:/Tools/AndroidSDK/jdk17tmp/jdk  （注意：JAVA_HOME 要指到嵌套的 jdk 子目录）
SDK/NDK : F:/Tools/AndroidSDK
构建命令 : cd F:/PY/HGhub-HVR && JAVA_HOME="F:\Tools\AndroidSDK\jdk17tmp\jdk" ./gradlew assembleDebug
产物     : app/build/outputs/apk/debug/app-debug.apk
安装     : adb connect 192.168.43.10:5555 && adb -s 192.168.43.10:5555 install -r <apk>
启动     : adb shell am start -a com.huawei.android.vr.action.MAIN -n dev.hghub.hvr/.HvrVrActivity
```

- 每次改动必须 `versionCode+1`（build.gradle），否则 `install -r` 后无法区分新旧。
- 覆盖安装保留 SharedPreferences；若要改默认值且旧值可能已持久化，**换 prefs key 名**（例：
  `ui_rotate_q` → `ui_rotate_q_v2`）比卸载重装更稳。
- 设备为 debug 包时可用 `adb shell run-as dev.hghub.hvr cat shared_prefs/hghub_hvr.xml` 直接读配置。

## 3. 华为 VR 平台关键坑（按踩坑顺序，全部实测验证）

### 3.1 必须是 32 位（armeabi-v7a）
- 华为 VR 框架服务端 `hvrsdkserverapp` 是 32 位。64 位应用秒被杀：
  `App is 64 bit, but server is 32 bit` → `Init remote env failed`。
- `app/build.gradle`：`ndk { abiFilters 'armeabi-v7a' }`（与官方 Demo Application.mk 一致）。

### 3.2 不要做 Activity 转发链进 VR
- Glass Home/Pulsar 启动 2D Activity 后再转发 VR Activity，会被
  `HWMW_HwMagicStackManager` 以 `reason=request-affinity` 在 ~1.7 秒内强杀（finish 与否都一样）。
- 正确做法：`HvrVrActivity` 自己声明 `com.huawei.android.vr.action.MAIN` 并 `exported=true`，
  仿照 ALVR 的启动协议。

### 3.3 xrWaitFrame / xrBeginFrame 必须传初始化结构体
- 传 `nullptr` 会得到 `XR_ERROR_VALIDATION_FAILURE (-1)`。用 `XrFrameWaitInfo{} / XrFrameBeginInfo{}`。
- beginFrame 失败不要 break 退出渲染循环，等 SESSION_STATE 回到 VISIBLE/FOCUSED 再继续。

### 3.4 黑屏根因：swapchain GL 纹理是惰性分配的 ★最重要
- 华为 HXR 运行时在**首次使用对应 image 时**才 genFrame 分配 GL 纹理。
  提前 `xrEnumerateSwapchainImages` 拿到的 texture id 全是 0 → 画的全是空气 →
  合成器报 `no frame unit to draw` → 眼镜黑屏。
- 修复（openxr_app.cpp）：
  1. swapchain 创建移到 `xrBeginSession` 收到 `SESSION_STATE_READY` 之后；
  2. 每次 `xrAcquireSwapchainImage` 后检测 `image==0`，是则重新 `xrEnumerateSwapchainImages`
     刷新纹理 ID 再用。
- 其余配套：`environmentBlendMode = ALPHA_BLEND`；swapchain 格式优先 `GL_RGBA8`（对齐官方 Demo）；
  `xrEndFrame` 返回值检查 + 日志。

### 3.5 3DoF 手柄：姿态相对头部，不是世界
- 华为 3DoF 手柄只有 IMU 朝向（不上报位置，`POSITION_VALID` 位为 0），且**跟踪相对头部**。
- 正确做法：创建 `XR_REFERENCE_SPACE_TYPE_VIEW` 参考空间，`xrLocateSpace(aimSpace, viewSpace)`
  取得相对头部的姿态，再左乘头部朝向得到世界方向/位置：
  `dir_world = q_head * (q_ctrl * (0,0,-1))`。VIEW 空间创建失败时退回 LOCAL（代码里有 fallback）。
- 单个手柄会被 runtime 同时映射到左右两条 aim 路径（poseState.isActive 双真）→ 会画出两根射线，
  且其中一根姿态不对。现在的规则：**手柄在线（aim 姿态可用）即常显射线**，右手优先、只有左手的
  姿态有效时才画左手（`openxr_app.cpp` 控制器循环末尾写 `PointerRay.visible`）。
- 3DoF 射线起点与眼睛重合，按 eye 起点画出来只是一个点。绘制起点用 `PointerRay.drawOrigin`：
  起点离头部小于 12cm 时改到头前下方"手位"(0.13,-0.17,-0.40)，命中判定仍用 `origin`。

### 3.6 虚拟大屏方向：改视口，不要旋转画面
- 用户说"画面要转 90°"时，先截屏判断是"内容歪了"还是"窗口形状不对"。
- 竖屏内容硬转 90° 会让文字躺倒；正确做法是把 WebView 视口改成横屏 1920×1080 直接渲染
  （`HvrVrActivity` 的 WEB_W/H、SMALL_W/H 常量），旋转参数 `uiRotateQ` 仅作兜底，默认 0。

## 4. 调试工具箱（眼镜侧验证手段）

- **截眼镜画面（不是手机屏！）**：虚拟显示器 id 用 `adb shell dumpsys display | grep mDisplayId`
  找（本次为 15，HUAWEI VR Display 3200×1600）。截屏：
  `adb shell screencap -d 15 /sdcard/x.png` 然后 `adb pull /sdcard/x.png`。
  设备 adb 走无线：`adb connect 192.168.43.10:5555`；工具链在 `D:\Tools\AndroidSDK`
  （JAVA_HOME=`D:\Tools\AndroidSDK\jdk17tmp\jdk`，local.properties 的 sdk.dir 已指向它）。
- **纯 Python 分析截图**：设备无 PIL/pip（离线），可用 zlib+struct 手写 PNG 解码（见会话记录）
  逐像素算包围盒/主色，量化验证窗口比例、内容方向。
- **logcat 会被 VR 系统日志刷屏淹没**（VrParamsRequester 每秒数百条）：过滤用
  `adb shell "logcat -d | grep -a TagName"`；重要信息别只依赖 logcat，优先用截图 + run-as prefs 交叉验证。
- **对照物**（反编译/解包参考，F:/PY 下）：
  - 官方 OpenXR Demo：`hvrsdk-openxr-3.5.0.79.zip`（帧循环/格式/Manifest 的权威样板）
  - ALVR 客户端：`alvr_client_android.apk`（vr action 启动协议、纯标准 OpenXR 写法）
  - `hvrsdkserverapp`（libvrsdk.so，含 `no frame unit to draw` 等合成器报错字符串）
  - Pulsar Home dex（窗口参数命名：distance/width/elevation/curvature 对齐它的 SpatialWindow）

## 5. 与用户协作的约定（重要）

- **禁止截手机屏**；要看画面只能截眼镜虚拟显示器。
- 用户在眼镜里实测后口头反馈现象（如"黑屏""方向要转 90°""太远了"），AI 负责改代码 → 构建 →
  安装 → 让用户复测。每轮迭代一个主题，改完报版本号。
- 反馈含糊时先自己截眼镜屏/读 prefs 验证，再决定是否询问。

## 6. 版本历史

| 版本 | versionCode | 内容 |
|---|---|---|
| 0.1.13 | 11 | 黑屏修复（swapchain 延迟创建+惰性纹理刷新）、帧结构体、ALPHA_BLEND/GL_RGBA8、直连 vr action |
| 0.1.14 | 12 | UI 大屏改横屏直出（WebView 1920×1080→1280×720）、窗口拉近（1.8m/1.6m）、uiRotateQ 默认 0 |
| 0.1.15 | 13 | 手柄射线：默认隐藏/扳机显示、单手柄双手映射去重、VIEW 空间合成头部朝向修方向 |
| 0.1.16 | 14 | 射线改为手柄在线即常显（绘制起点移到手位，避免与视线重合只见一个点）；新增观影模式：大屏下边缘快捷条（拉近/拉远/缩小/放大/回中/播放暂停/设置菜单/原版界面/退出观影），快捷条走 `drawScreenBar` + `hitTestScreenBar`，像素由 VrHud 用 Canvas 绘制上传 |

## 7. 当前状态与待验证

- v0.1.16：构建、安装、启动通过；快捷条已在眼镜画面中确认正常显示在屏幕下边缘，
  "－ 拉近"模拟点击后标题距离由 1.80m → 1.62m 生效。
- 手柄射线：本次测试期间手柄姿态一直 inactive（ray diag 里 L/R valid=0，
  HvrFramework 报 `GetCtrlData failed arrayLen(0)`），说明手柄处于休眠/未连接；
  用假姿态验证过射线绘制链路正常（画面出现青蓝射线 + 命中光标）。
  需要戴镜唤醒手柄后确认常显效果与指向。
- 已观察到：UI 大屏内容为纯背景色（WebView 未画出内容，v0.1.14 的截图也如此），不是本次改动引入，
  待单独排查（`webView.draw` 是否加载完成 / 页面是否依赖网络）。
- 详细逐轮记录见 `.workbuddy/memory/2027-01-01.md`。
