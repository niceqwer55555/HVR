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
#include <android/asset_manager.h>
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

#include "depth3d.h"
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
    // VR 内摇杆左右拨动旋转投屏画面时回调（q = 0..3，每格 90°），供 Java 持久化
    using RotateChangedCallback = std::function<void(int q)>;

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
    void setRotateCallback(RotateChangedCallback rotateChanged);

    // 操控方式：CONTROL_MODE_CONTROLLER / CONTROL_MODE_GAZE
    void setControlMode(int mode);
    // 注视模式下是否允许驻留点击画面（PULSAR 的“画面可点”开关；关闭后仅显示光束，不触发点击）
    void setScreenInteract(bool enabled);

    // OpenXR 在 Android 上要求实例创建时链入 XrInstanceCreateInfoAndroidKHR
    void setAndroidContext(JavaVM* vm, jobject activity);
    // 深度模型从 APK assets 读取（models/depth_da2s.mnn）
    void setAssetManager(AAssetManager* assets) { assetManager_ = assets; }
    // 2D 转 3D：enabled 开关，strength 0..1
    void setDepth3d(bool enabled, float strength);
    // 画面调节参数（交换左右眼、翻转/旋转、去黑边、亮度/对比/饱和/色温、收敛面）
    void setVideoParams(const VideoParams& params);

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
    void refreshSwapchainImages(int eye);
    void destroy();
    void report(const std::string& message);

    bool hitTest(const PointerRay& ray, const WindowLayout& layout, float* u, float* v,
                 XrVector3f* hitPoint) const;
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
    RotateChangedCallback rotateCallback_;

    // ---- OpenXR ----
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId systemId_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace localSpace_ = XR_NULL_HANDLE;
    // VIEW 参考空间：华为 3DoF 手柄姿态相对头部跟踪，aim 姿态需相对 VIEW 空间定位
    // 后再合成头部朝向，射线方向才随头动正确（失败时退回 LOCAL，见 initSession）。
    XrSpace viewSpace_ = XR_NULL_HANDLE;
    XrSessionState sessionState_ = XR_SESSION_STATE_UNKNOWN;
    bool loggedGateWait_ = false;
    bool loggedFirstLocate_ = false;
    bool loggedFirstSubmit_ = false;
    bool loggedFirstPixels_ = false;
    bool loggedTexMatrix_ = false;
    bool loggedFirstWait_ = false;
    bool loggedFirstBegin_ = false;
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
    bool swapchainsReady_ = false;
    int64_t swapchainFormat_ = 0;
    uint32_t swapchainWidth_[2] = {0, 0};
    uint32_t swapchainHeight_[2] = {0, 0};
    std::vector<XrSwapchainImageOpenGLESKHR> swapchainImages_[2];
    bool allSwapchainImagesResolved_ = false;
    int refreshLogCount_ = 0;
    GLuint fbo_[2] = {0, 0};
    GLuint depthRbo_[2] = {0, 0};
    GLuint externalTexture_ = 0;
    bool hasFrame_ = false;
    WindowRenderer renderer_;
    Depth3d depth3d_;
    AAssetManager* assetManager_ = nullptr;
    std::atomic<bool> depth3dEnabled_{false};
    std::atomic<float> depth3dStrength_{0.6f};
    mutable std::mutex videoMutex_;
    VideoParams video_;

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
    bool rayHit_[2] = {false, false};
    XrVector3f hitPoints_[2]{};
    bool prevPressed_[2] = {false, false};
    bool prevGrip_[2] = {false, false};
    bool prevMenu_ = false;
    int activeHand_ = -1;
    float lastU_ = 0.0f;
    float lastV_ = 0.0f;
    XrTime lastScrollTime_ = 0;
    XrTime lastRotateTime_ = 0;
    int stickLogCount_ = 0;
    XrTime lastLayoutLog_ = 0;
    bool loggedViewFov_ = false;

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
    XrTime menuDownTime_ = 0;
    bool menuLongFired_ = false;

    // ---- 与 Java 线程共享 ----
    mutable std::mutex mutex_;
    int sourceWidth_ = 0;
    int sourceHeight_ = 0;
    float distanceMeters_ = 3.0f;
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
