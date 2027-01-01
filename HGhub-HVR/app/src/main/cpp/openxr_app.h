#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include <jni.h>

#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/native_window.h>
#include <openxr/openxr.h>

// 使用 Android 平台与 OpenGL ES 图形绑定（XR_KHR_android_create_instance / XR_KHR_opengl_es_enable）
#ifndef XR_USE_PLATFORM_ANDROID
#define XR_USE_PLATFORM_ANDROID 1
#endif
#ifndef XR_USE_GRAPHICS_API_OPENGL_ES
#define XR_USE_GRAPHICS_API_OPENGL_ES 1
#endif
#include <openxr/openxr_platform.h>

#include "math_util.h"
#include "window_renderer.h"

// 华为 VR SDK 3.5 (OpenXR) 渲染宿主：
// - 用官方 Demo 的初始化顺序（实例 → 系统 → GLES 需求 → 自建 EGL → 会话）
// - 每帧把 Java 侧 SurfaceTexture 的外部纹理画到空间窗口，并提交双目投影层
// - 用 Huawei 6DoF 手柄交互配置（/interaction_profiles/huawei/6dof）做射线与点击
class OpenXrApp {
public:
    // action: 0=DOWN, 1=MOVE, 2=UP, 3=SCROLL；u/v 为归一化屏幕坐标（v 向下）
    using PointerCallback = std::function<void(int action, float u, float v)>;
    using TextureReadyCallback = std::function<void(int textureId)>;
    using UpdateTextureCallback = std::function<bool(float matrix[16])>;
    using StatusCallback = std::function<void(const std::string& message)>;
    // 窗口参数被 VR 手势改变时回调（distance 米 / width 米 / elevation 度 / curvature 0..1）
    using ConfigChangedCallback = std::function<void(float distance, float width,
                                                     float elevationDeg, float curvature)>;
    // VR 内长按 Home 键切换操控方式时回调（0=6DoF 手柄，1=注视操控），供 Java 持久化
    using ControlModeChangedCallback = std::function<void(int mode)>;
    // 渲染线程每帧轮询 HUD（VR 菜单）内容是否需要重绘并上传
    using OverlayPollCallback = std::function<void()>;
    // VR 设置菜单上的指针事件（action 0=DOWN,1=MOVE,2=UP；u/v 为菜单左上角原点归一化坐标）
    using MenuPointerCallback = std::function<void(int action, float u, float v)>;
    // 观影模式（屏幕下边缘快捷条）上的指针事件，坐标原点为快捷条左上角
    using BarPointerCallback = std::function<void(int action, float u, float v)>;
    // 菜单开合状态变化（native 长按 Home 也会切换），通知 Java 同步状态
    using MenuStateCallback = std::function<void(bool open)>;

    // 操控方式，与 Java 侧 CastConfig.CONTROL_MODE_* 一一对应。
    // PULSAR-Home 的“操控方式四选一”（注视 / CF20 / 手势 / 6DoF 手柄）里，
    // CF20 与裸手手势依赖 PULSAR 自带的 BLE 手柄与 CV10 双目相机，华为 VR 无对应硬件，
    // 因此这里移植通用的两种：6DoF 手柄与注视操控（头部视线 + 驻留点击）。
    static constexpr int CONTROL_MODE_CONTROLLER = 0;
    static constexpr int CONTROL_MODE_GAZE = 1;

    OpenXrApp() = default;
    ~OpenXrApp();

    void setCallbacks(PointerCallback pointer,
                      TextureReadyCallback textureReady,
                      UpdateTextureCallback updateTexture,
                      StatusCallback status);

    void setConfigCallback(ConfigChangedCallback configChanged);
    void setControlModeCallback(ControlModeChangedCallback controlModeChanged);
    void setOverlayCallbacks(OverlayPollCallback poll, MenuPointerCallback menuPointer,
                             MenuStateCallback menuState);
    void setScreenBarCallback(BarPointerCallback barPointer);

    // 画面调节参数（交换左右眼、翻转/旋转、去黑边、亮度/对比/饱和/色温）
    void setVideoParams(const VideoParams& params);
    // VR 内设置菜单开关 / Java Canvas 绘制的菜单像素（RGBA8，左上角原点）
    void setMenuOpen(bool open);
    void setHudPixels(int width, int height, const uint8_t* rgba);
    // 观影模式：屏幕下边缘快捷操作条的开关与像素（RGBA8，左上角原点）
    void setScreenBarOpen(bool open);
    void setScreenBarPixels(int width, int height, const uint8_t* rgba);
    // 2D 界面虚拟大屏：显示原版 HGhub WebView 的软件渲染帧（RGBA8，左上角原点）
    void setUiMode(bool enabled);
    void setUiPixels(int width, int height, const uint8_t* rgba);
    // 高频路径：Bitmap 原始 BGRA 字节直接上传（免一次逐像素转换），供视频连续取帧使用。
    void setUiPixelsBgra(int width, int height, const uint8_t* bgra);

    // 操控方式：CONTROL_MODE_CONTROLLER / CONTROL_MODE_GAZE
    void setControlMode(int mode);
    // 注视模式下是否允许驻留点击画面（PULSAR 的“画面可点”开关；关闭后仅显示光束，不触发点击）
    void setScreenInteract(bool enabled);

    // OpenXR 在 Android 上要求实例创建时链入 XrInstanceCreateInfoAndroidKHR
    void setAndroidContext(JavaVM* vm, jobject activity);

    // 以下方法可从任意线程调用（Java 主线程）
    void setSourceSize(int width, int height);
    void setWindowLayout(float distanceMeters, float widthMeters);
    // 与 setWindowLayout 等价的完整窗口参数：仰角（度）与曲率（0..1）
    void setWindowParams(float distanceMeters, float widthMeters, float elevationDeg,
                         float curvature);
    // 立体/投影模式：WindowRenderer.h 中的 StereoMode
    void setStereoMode(int mode);
    void requestRecenter();
    void requestStop();

    // 在渲染线程调用：初始化 → 通知 Java 创建 SurfaceTexture → 帧循环 → 清理
    void run(ANativeWindow* window);

private:
    bool initXr();
    bool initGraphics(ANativeWindow* window);
    bool initSession();
    bool initActions();
    bool initSwapchains();
    bool initTexture();

    void pollEvents();
    void handleInput(const XrFrameState& frameState);
    void renderFrame(const XrFrameState& frameState);
    void destroy();
    void report(const std::string& message);

    bool hitTest(const PointerRay& ray, const WindowLayout& layout, float* u, float* v,
                 XrVector3f* hitPoint) const;
    bool hitTestMenu(const PointerRay& ray, float* u, float* v, XrVector3f* hitPoint) const;
    // 射线与窗口下边缘的快捷条求交（u/v 为快捷条左上角原点归一化坐标，v 向下）
    bool hitTestScreenBar(const PointerRay& ray, const WindowLayout& layout, float* u,
                          float* v) const;
    // 屏幕固定在头显前方：窗口布局用的是"头显局部"坐标，命中判定前要把世界射线
    // 换到这个坐标系，命中点再换算回世界坐标用于绘制。
    PointerRay toHeadLocalRay(const PointerRay& ray) const;
    XrVector3f headLocalToWorld(const XrVector3f& point) const;
    void emitMenuPointer(int action, float u, float v);
    void emitBarPointer(int action, float u, float v);
    void handleMenuInput(XrTime now, const bool trigger[2], bool gazeMode, float dt);
    void uploadPendingHud();
    WindowLayout currentLayout() const;
    bool readBoolAction(XrAction action, XrPath subPath, bool* value) const;
    bool readFloatAction(XrAction action, XrPath subPath, float* value) const;
    void emitPointer(int action, float u, float v);
    void notifyConfigChanged();

    // 注视操控：用头部姿态构造视线射线（origin 取双眼位置中点，direction 取头部正前方）。
    bool locateHeadRay(XrTime time);
    void handleGazeInput(const XrFrameState& frameState, const WindowLayout& layout, float dt,
                         bool screenInteract);
    void applyControlModeChange(int newMode);

    JavaVM* javaVm_ = nullptr;
    jobject activity_ = nullptr;

    PointerCallback pointerCallback_;
    TextureReadyCallback textureReadyCallback_;
    UpdateTextureCallback updateTextureCallback_;
    StatusCallback statusCallback_;
    ConfigChangedCallback configCallback_;
    ControlModeChangedCallback controlModeCallback_;
    OverlayPollCallback overlayPollCallback_;
    MenuPointerCallback menuPointerCallback_;
    MenuStateCallback menuStateCallback_;
    BarPointerCallback barPointerCallback_;

    // ---- OpenXR ----
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId systemId_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace localSpace_ = XR_NULL_HANDLE;
    XrSpace viewSpace_ = XR_NULL_HANDLE;   // VIEW 参考空间：3DoF 手柄姿态相对头部
    XrSessionState sessionState_ = XR_SESSION_STATE_UNKNOWN;
    bool sessionRunning_ = false;
    bool exitRequested_ = false;
    XrViewConfigurationView viewConfigs_[2]{};
    uint32_t viewConfigCount_ = 0;

    // ---- EGL / GLES ----
    EGLDisplay eglDisplay_ = EGL_NO_DISPLAY;
    EGLConfig eglConfig_ = nullptr;
    EGLContext eglContext_ = EGL_NO_CONTEXT;
    EGLSurface eglSurface_ = EGL_NO_SURFACE;

    XrSwapchain swapchains_[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    int64_t swapchainFormat_ = 0;
    uint32_t swapchainWidth_[2] = {0, 0};
    uint32_t swapchainHeight_[2] = {0, 0};
    std::vector<XrSwapchainImageOpenGLESKHR> swapchainImages_[2];
    bool swapchainsReady_ = false;  // 华为运行时在 xrBeginSession 后才分配纹理，
                                    // swapchain 必须等 STATE_READY 后再创建/枚举
    GLuint fbo_[2] = {0, 0};
    GLuint depthRbo_[2] = {0, 0};
    GLuint externalTexture_ = 0;
    bool hasFrame_ = false;
    // VR 内 HUD：头前固定菜单（1.35m 处 1.02m x 0.68m）
    static const HudPlane kMenuPlane;
    GLuint menuTexture_ = 0;
    std::mutex hudMutex_;
    struct HudPixels {
        int width = 0;
        int height = 0;
        std::vector<uint8_t> rgba;
        bool dirty = false;
        // 字节序是否为 BGRА（视频连续取帧的高频路径）。
        bool bgra = false;
    } menuPixels_, uiPixels_;
    // 界面帧的备用缓冲：与 uiPixels_ 交换使用，避免每帧数兆字节的拷贝与分配拖慢上传。
    std::vector<uint8_t> uiSpare_;
    GLuint uiTexture_ = 0;
    // 观影模式快捷条（屏幕下边缘）
    std::atomic<bool> screenBarOpen_{false};
    std::atomic<float> screenBarAspect_{6.0f};
    GLuint barTexture_ = 0;
    HudPixels barPixels_;
    int barActiveHand_ = -1;
    bool prevBarPressed_[2] = {false, false};
    float barLastU_ = 0.5f;
    float barLastV_ = 0.5f;
    std::atomic<bool> uiMode_{false};
    std::atomic<bool> menuOpen_{false};
    mutable std::mutex videoMutex_;
    VideoParams video_;
    WindowRenderer renderer_;

    // ---- 输入 ----
    XrActionSet actionSet_ = XR_NULL_HANDLE;
    XrAction aimLeft_ = XR_NULL_HANDLE;
    XrAction aimRight_ = XR_NULL_HANDLE;
    XrAction triggerLeft_ = XR_NULL_HANDLE;
    XrAction triggerRight_ = XR_NULL_HANDLE;
    XrAction gripLeft_ = XR_NULL_HANDLE;
    XrAction gripRight_ = XR_NULL_HANDLE;
    XrAction menuRight_ = XR_NULL_HANDLE;
    XrAction stickXRight_ = XR_NULL_HANDLE;
    XrAction stickYRight_ = XR_NULL_HANDLE;
    XrPath handLeft_ = XR_NULL_PATH;
    XrPath handRight_ = XR_NULL_PATH;
    XrSpace aimSpace_[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};

    PointerRay rays_[2];
    // 3DoF 手柄的瞄准零点（手柄相对头显的姿态）：射线方向按相对转动计算，
    // 回中（短按主页键）时重新对零点，光标回到屏幕中央。
    XrQuaternionf aimCalib_[2] = {{0.0f, 0.0f, 0.0f, 1.0f}, {0.0f, 0.0f, 0.0f, 1.0f}};
    bool aimCalibValid_[2] = {false, false};
    // 当帧手柄相对头显的姿态（3DoF 瞄准零点自愈用）以及"射线连续打空"的起始时间。
    XrQuaternionf aimRel_[2] = {{0.0f, 0.0f, 0.0f, 1.0f}, {0.0f, 0.0f, 0.0f, 1.0f}};
    bool aimRelValid_[2] = {false, false};
    XrTime aimMissSince_[2] = {0, 0};
    // 手柄最近一次上报 aim 姿态的时间（纳秒）；休眠/短时丢追踪时用它保留射线常显
    XrTime rayLastSeenTime_[2] = {0, 0};
    bool rayHit_[2] = {false, false};
    XrVector3f hitPoints_[2]{};
    bool prevPressed_[2] = {false, false};
    bool prevGrip_[2] = {false, false};
    bool prevMenu_ = false;
    int activeHand_ = -1;
    float lastU_ = 0.0f;
    float lastV_ = 0.0f;
    XrTime lastScrollTime_ = 0;

    // ---- 窗口手势（PULSAR-Home 的拖动 / 缩放 / 距离 / 仰角）----
    int grabHand_ = -1;
    float grabRayYaw_ = 0.0f;
    float grabRayPitch_ = 0.0f;
    XrTime lastFrameTime_ = 0;
    XrTime lastConfigNotifyTime_ = 0;
    bool configDirty_ = false;

    // ---- 注视操控（PULSAR-Home CTRL_GAZE：头部视线准星 + 1 秒驻留点击）----
    // 以下运行态仅渲染线程读写；controlMode_ / screenInteract_ 受 mutex_ 保护。
    PointerRay headRay_;
    XrQuaternionf headOrientation_{0.0f, 0.0f, 0.0f, 1.0f};
    XrVector3f gazeBeamStart_{0.0f, 0.0f, 0.0f};
    XrVector3f gazeBeamEnd_{0.0f, 0.0f, -1.0f};
    bool gazeHover_ = false;
    float gazeReticleAlpha_ = 0.0f;
    float gazeDwellU_ = 0.5f;
    float gazeDwellV_ = 0.5f;
    bool gazeDwellActive_ = false;
    bool gazeDwellFired_ = false;
    XrTime gazeDwellStart_ = 0;
    float gazeDwellProgress_ = 0.0f;
    // 找不到手柄时的自动降级：aim 动作连续 3 秒不活跃即视为没有手柄，自动改用注视操控。
    // 自动模式不写用户偏好，手柄一回来立刻切回用户设置的操控方式。
    XrTime controllerActiveTime_ = 0;
    XrTime firstInputTime_ = 0;
    bool autoGazeActive_ = false;
    XrTime menuDownTime_ = 0;
    bool menuLongFired_ = false;
    // VR 设置菜单输入状态（仅渲染线程读写）
    int menuActiveHand_ = -1;
    float menuLastU_ = 0.0f;
    float menuLastV_ = 0.0f;
    bool menuGazeDown_ = false;
    XrTime menuGazeDownTime_ = 0;
    float menuGazeProgress_ = 0.0f;
    bool menuGazeHover_ = false;
    XrVector3f menuGazeHitPoint_{};

    // ---- 与 Java 线程共享 ----
    mutable std::mutex mutex_;
    int sourceWidth_ = 0;
    int sourceHeight_ = 0;
    float distanceMeters_ = 2.0f;
    float widthMeters_ = 1.6f;
    float elevation_ = 0.0f;
    float curvature_ = 0.0f;
    int stereoMode_ = 0;
    int controlMode_ = CONTROL_MODE_CONTROLLER;
    bool screenInteract_ = true;
    float yaw_ = 0.0f;
    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> recenterRequested_{false};
    float texMatrix_[16] = {1, 0, 0, 0,
                            0, 1, 0, 0,
                            0, 0, 1, 0,
                            0, 0, 0, 1};
};
