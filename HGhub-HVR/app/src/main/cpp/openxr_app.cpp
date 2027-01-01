#include "openxr_app.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <unistd.h>

#include <android/log.h>

#ifndef EGL_OPENGL_ES3_BIT_KHR
#define EGL_OPENGL_ES3_BIT_KHR 0x0040
#endif

namespace {
constexpr const char* kTag = "HvrCastXr";

// VR 设置菜单：头前 1.35m、宽 1.02m、高 0.68m（约 48° × 32° 视场）。
constexpr HudPlane kMenuPlaneDef{1.35f, 0.0f, 1.02f, 0.68f};

// 与 HVRSDK 3.5 官方 Demo 一致的华为手柄交互配置：6DoF 与 3DoF 各一条 profile 路径，
// 分别建议绑定（xrSuggestInteractionProfileBindings 每次 只能针对一个 profile），
// Runtime 按当前连接的手柄自动激活对应 profile，实现单 APK 同时支持 3DoF / 6DoF。
constexpr const char* kHuawei6DofProfile = "/interaction_profiles/huawei/6dof_controller";
constexpr const char* kHuawei3DofProfile = "/interaction_profiles/huawei/controller";

std::string xrResultName(XrResult result) {
    return std::string("XrResult=") + std::to_string(static_cast<int>(result));
}

// 四元数乘法（a ∘ b：先 b 再 a），用于计算手柄相对头显/相对零点的转动。
XrQuaternionf quatMul(const XrQuaternionf& a, const XrQuaternionf& b) {
    return {a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
            a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z};
}

// 归一化线性插值（四元数球面插值近似）：把 3DoF 瞄准零点平滑拉向当前握姿。
XrQuaternionf quatNlerp(const XrQuaternionf& a, const XrQuaternionf& b, float t) {
    const float dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w;
    const float sign = dot < 0.0f ? -1.0f : 1.0f;
    XrQuaternionf out{a.x + (b.x * sign - a.x) * t, a.y + (b.y * sign - a.y) * t,
                      a.z + (b.z * sign - a.z) * t, a.w + (b.w * sign - a.w) * t};
    const float len = sqrtf(out.x * out.x + out.y * out.y + out.z * out.z + out.w * out.w);
    if (len > 1e-6f) {
        out.x /= len;
        out.y /= len;
        out.z /= len;
        out.w /= len;
    }
    return out;
}
}  // namespace

const HudPlane OpenXrApp::kMenuPlane = kMenuPlaneDef;

OpenXrApp::~OpenXrApp() {
    destroy();
}

void OpenXrApp::setAndroidContext(JavaVM* vm, jobject activity) {
    javaVm_ = vm;
    activity_ = activity;
}

void OpenXrApp::setCallbacks(PointerCallback pointer,
                             TextureReadyCallback textureReady,
                             UpdateTextureCallback updateTexture,
                             StatusCallback status) {
    pointerCallback_ = std::move(pointer);
    textureReadyCallback_ = std::move(textureReady);
    updateTextureCallback_ = std::move(updateTexture);
    statusCallback_ = std::move(status);
}

void OpenXrApp::setConfigCallback(ConfigChangedCallback configChanged) {
    configCallback_ = std::move(configChanged);
}

void OpenXrApp::setControlModeCallback(ControlModeChangedCallback controlModeChanged) {
    controlModeCallback_ = std::move(controlModeChanged);
}

void OpenXrApp::setOverlayCallbacks(OverlayPollCallback poll, MenuPointerCallback menuPointer,
                                    MenuStateCallback menuState) {
    overlayPollCallback_ = std::move(poll);
    menuPointerCallback_ = std::move(menuPointer);
    menuStateCallback_ = std::move(menuState);
}

void OpenXrApp::setScreenBarCallback(BarPointerCallback barPointer) {
    barPointerCallback_ = std::move(barPointer);
}

void OpenXrApp::setMenuOpen(bool open) {
    const bool changed = menuOpen_.exchange(open) != open;
    if (!open) {
        menuActiveHand_ = -1;
        menuGazeDown_ = false;
        menuGazeProgress_ = 0.0f;
        prevPressed_[0] = prevPressed_[1] = false;
    }
    if (changed && menuStateCallback_) menuStateCallback_(open);
}

void OpenXrApp::setHudPixels(int width, int height, const uint8_t* rgba) {
    if (width <= 0 || height <= 0 || rgba == nullptr) return;
    std::lock_guard<std::mutex> lock(hudMutex_);
    menuPixels_.width = width;
    menuPixels_.height = height;
    menuPixels_.rgba.assign(rgba, rgba + static_cast<size_t>(width) * height * 4);
    menuPixels_.dirty = true;
}

void OpenXrApp::uploadPendingHud() {
    HudPixels menuCopy;
    HudPixels uiCopy;
    HudPixels barCopy;
    {
        std::lock_guard<std::mutex> lock(hudMutex_);
        if (menuPixels_.dirty) {
            menuCopy = menuPixels_;
            menuPixels_.dirty = false;
        }
        if (uiPixels_.dirty) {
            // 交换而不是拷贝：界面帧 2~4MB，拷贝会持锁阻塞主线程上传（实测上传耗时从 31ms 降到几毫秒）。
            uiCopy.width = uiPixels_.width;
            uiCopy.height = uiPixels_.height;
            uiCopy.bgra = uiPixels_.bgra;
            uiCopy.rgba.swap(uiPixels_.rgba);
            uiPixels_.rgba.swap(uiSpare_);
            uiPixels_.dirty = false;
            uiCopy.dirty = true;
        }
        if (barPixels_.dirty) {
            barCopy = barPixels_;
            barPixels_.dirty = false;
        }
    }
    if (menuCopy.dirty) {
        renderer_.updateHudTexture(menuTexture_, menuCopy.width, menuCopy.height,
                                   menuCopy.rgba.data());
    }
    if (uiCopy.dirty) {
        if (uiCopy.bgra) {
            renderer_.updateUiTexture(uiTexture_, uiCopy.width, uiCopy.height,
                                      uiCopy.rgba.data());
        } else {
            renderer_.updateHudTexture(uiTexture_, uiCopy.width, uiCopy.height,
                                       uiCopy.rgba.data());
        }
    }
    if (barCopy.dirty) {
        renderer_.updateHudTexture(barTexture_, barCopy.width, barCopy.height,
                                   barCopy.rgba.data());
    }
}

void OpenXrApp::setScreenBarOpen(bool open) {
    screenBarOpen_.store(open);
}

void OpenXrApp::setScreenBarPixels(int width, int height, const uint8_t* rgba) {
    if (width <= 0 || height <= 0 || rgba == nullptr) return;
    screenBarAspect_.store(static_cast<float>(width) / static_cast<float>(height));
    std::lock_guard<std::mutex> lock(hudMutex_);
    barPixels_.width = width;
    barPixels_.height = height;
    barPixels_.rgba.assign(rgba, rgba + static_cast<size_t>(width) * height * 4);
    barPixels_.dirty = true;
}

void OpenXrApp::setUiMode(bool enabled) {
    uiMode_.store(enabled);
}

void OpenXrApp::setUiPixels(int width, int height, const uint8_t* rgba) {
    if (width <= 0 || height <= 0 || rgba == nullptr) return;
    std::lock_guard<std::mutex> lock(hudMutex_);
    uiPixels_.width = width;
    uiPixels_.height = height;
    uiPixels_.bgra = false;
    uiPixels_.rgba.assign(rgba, rgba + static_cast<size_t>(width) * height * 4);
    uiPixels_.dirty = true;
}

void OpenXrApp::setUiPixelsBgra(int width, int height, const uint8_t* bgra) {
    if (width <= 0 || height <= 0 || bgra == nullptr) return;
    const size_t n = static_cast<size_t>(width) * height;
    std::lock_guard<std::mutex> lock(hudMutex_);
    uiPixels_.width = width;
    uiPixels_.height = height;
    uiPixels_.bgra = false;
    // Bitmap 内存是 BGRA 顺序，这里就地换成 RGBA（C++ 里几毫秒），
    // 不依赖 GL_BGRA 扩展，比 Java 侧 getPixels 拷贝到 int[] 快得多。
    uiPixels_.rgba.resize(n * 4);
    auto* dst = uiPixels_.rgba.data();
    for (size_t i = 0; i < n; ++i) {
        dst[i * 4 + 0] = bgra[i * 4 + 2];
        dst[i * 4 + 1] = bgra[i * 4 + 1];
        dst[i * 4 + 2] = bgra[i * 4 + 0];
        dst[i * 4 + 3] = bgra[i * 4 + 3];
    }
    uiPixels_.dirty = true;
}

bool OpenXrApp::hitTestMenu(const PointerRay& ray, float* u, float* v,
                            XrVector3f* hitPoint) const {
    return hudHitTest(headRay_.origin, headOrientation_, kMenuPlane, ray, u, v, hitPoint);
}

void OpenXrApp::emitMenuPointer(int action, float u, float v) {
    if (menuPointerCallback_) menuPointerCallback_(action, u, v);
}

void OpenXrApp::handleMenuInput(XrTime now, const bool trigger[2], bool gazeMode, float dt) {
    menuGazeHover_ = false;
    menuGazeProgress_ = 0.0f;
    if (gazeMode) {
        // 注视模式：视线对准菜单项驻留 0.85 秒即点击（滑杆按命中位置设值）。
        float u = 0.0f, v = 0.0f;
        XrVector3f hit{};
        const bool hitMenu = hitTestMenu(headRay_, &u, &v, &hit);
        menuGazeHover_ = hitMenu;
        if (hitMenu) {
            menuGazeHitPoint_ = hit;
            if (!menuGazeDown_) {
                menuGazeDown_ = true;
                menuGazeDownTime_ = now;
            }
            const float elapsed = static_cast<float>(now - menuGazeDownTime_) / 1.0e9f;
            menuGazeProgress_ = std::clamp(elapsed / 0.85f, 0.0f, 1.0f);
            if (menuGazeProgress_ >= 1.0f) {
                emitMenuPointer(0, u, v);
                emitMenuPointer(2, u, v);
                menuGazeDown_ = false;
                menuGazeDownTime_ = 0;
                menuGazeProgress_ = 0.0f;
            }
        } else {
            menuGazeDown_ = false;
            menuGazeDownTime_ = 0;
        }
        prevPressed_[0] = prevPressed_[1] = false;
        return;
    }

    // 手柄模式：射线命中头前菜单平面时接管扳机事件，不透传给投屏窗口。
    float hitU = menuLastU_;
    float hitV = menuLastV_;
    int hitHand = -1;
    for (int hand = 1; hand >= 0; --hand) {
        float u = 0.0f, v = 0.0f;
        if (hitTestMenu(rays_[hand], &u, &v, nullptr)) {
            hitHand = hand;
            hitU = u;
            hitV = v;
            break;
        }
    }
    if (hitHand >= 0) {
        menuLastU_ = hitU;
        menuLastV_ = hitV;
    }
    for (int hand = 0; hand < 2; ++hand) {
        const bool pressed = trigger[hand];
        if (pressed && !prevPressed_[hand] && menuActiveHand_ < 0 && hitHand == hand) {
            menuActiveHand_ = hand;
            emitMenuPointer(0, hitU, hitV);
        } else if (pressed && menuActiveHand_ == hand) {
            emitMenuPointer(1, menuLastU_, menuLastV_);
        } else if (!pressed && prevPressed_[hand] && menuActiveHand_ == hand) {
            menuActiveHand_ = -1;
            emitMenuPointer(2, menuLastU_, menuLastV_);
        }
        prevPressed_[hand] = pressed;
    }
    (void)dt;
}

void OpenXrApp::setVideoParams(const VideoParams& params) {
    std::lock_guard<std::mutex> lock(videoMutex_);
    video_ = params;
}

void OpenXrApp::setControlMode(int mode) {
    std::lock_guard<std::mutex> lock(mutex_);
    controlMode_ = (mode == CONTROL_MODE_GAZE) ? CONTROL_MODE_GAZE : CONTROL_MODE_CONTROLLER;
}

void OpenXrApp::setScreenInteract(bool enabled) {
    std::lock_guard<std::mutex> lock(mutex_);
    screenInteract_ = enabled;
}

void OpenXrApp::report(const std::string& message) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s", message.c_str());
    if (statusCallback_) statusCallback_(message);
}

void OpenXrApp::setSourceSize(int width, int height) {
    std::lock_guard<std::mutex> lock(mutex_);
    sourceWidth_ = width;
    sourceHeight_ = height;
}

void OpenXrApp::setWindowLayout(float distanceMeters, float widthMeters) {
    std::lock_guard<std::mutex> lock(mutex_);
    distanceMeters_ = std::clamp(distanceMeters, 0.6f, 6.0f);
    widthMeters_ = std::clamp(widthMeters, 0.5f, 4.5f);
}

void OpenXrApp::setWindowParams(float distanceMeters, float widthMeters, float elevationDeg,
                                float curvature) {
    constexpr float kDegToRad = 3.14159265358979323846f / 180.0f;
    std::lock_guard<std::mutex> lock(mutex_);
    distanceMeters_ = std::clamp(distanceMeters, 0.6f, 6.0f);
    widthMeters_ = std::clamp(widthMeters, 0.5f, 4.5f);
    elevation_ = std::clamp(elevationDeg, -60.0f, 60.0f) * kDegToRad;
    curvature_ = std::clamp(curvature, 0.0f, 1.0f);
}

void OpenXrApp::setStereoMode(int mode) {
    std::lock_guard<std::mutex> lock(mutex_);
    stereoMode_ = std::clamp(mode, 0, 8);
}

void OpenXrApp::requestRecenter() {
    recenterRequested_.store(true);
}

void OpenXrApp::requestStop() {
    stopRequested_.store(true);
}

WindowLayout OpenXrApp::currentLayout() const {
    std::lock_guard<std::mutex> lock(mutex_);
    WindowLayout layout;
    layout.distance = distanceMeters_;
    layout.width = widthMeters_;
    layout.yaw = yaw_;
    layout.elevation = elevation_;
    layout.curvature = curvature_;
    layout.stereoMode = stereoMode_;
    if (sourceWidth_ > 0 && sourceHeight_ > 0) {
        // 与 PULSAR-Home 的 PhoneDisplayGeometry 一致：窗口比例按“单眼显示画面”计算。
        //  2D          -> 整幅宽高比
        //  HALF_SBS/OU -> 整幅宽高比（每眼半幅是压缩存储，显示时拉伸回整幅比例）
        //  FULL_SBS    -> 整幅宽高比 / 2（每眼已是正常比例的全宽画面）
        //  FULL_OU     -> 整幅宽高比 * 2
        //  VR180/360   -> 单眼取 SBS 的一半宽，单眼模式取整幅
        const float raw = static_cast<float>(sourceWidth_) / static_cast<float>(sourceHeight_);
        if (isPanoramaMode(stereoMode_)) {
            layout.aspect = isSbsMode(stereoMode_) ? raw * 0.5f : raw;
        } else if (stereoMode_ == STEREO_FULL_SBS) {
            layout.aspect = raw * 0.5f;
        } else if (stereoMode_ == STEREO_FULL_OU) {
            layout.aspect = raw * 2.0f;
        } else {
            layout.aspect = raw;
        }
    }
    layout.aspect = std::clamp(layout.aspect, 0.3f, 3.4f);
    return layout;
}

// ---------------------------------------------------------------------------
// 初始化
// ---------------------------------------------------------------------------

bool OpenXrApp::initXr() {
#ifdef HVR_STUB_LOADER
    report("本 APK 未打包 libxr_loader.so，仅用于界面/管线调试");
#endif
    uint32_t extCount = 0;
    if (XR_FAILED(xrEnumerateInstanceExtensionProperties(nullptr, 0, &extCount, nullptr))) {
        report("xrEnumerateInstanceExtensionProperties 失败");
        return false;
    }
    std::vector<XrExtensionProperties> extensions(extCount);
    for (auto& e : extensions) {
        e.type = XR_TYPE_EXTENSION_PROPERTIES;
        e.next = nullptr;
    }
    xrEnumerateInstanceExtensionProperties(nullptr, extCount, &extCount, extensions.data());

    bool hasAndroidCreate = false;
    bool hasGles = false;
    for (const auto& e : extensions) {
        if (std::strcmp(e.extensionName, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) == 0) {
            hasAndroidCreate = true;
        } else if (std::strcmp(e.extensionName, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME) == 0) {
            hasGles = true;
        }
    }
    report(std::string("OpenXR 扩展：android_create_instance=") + (hasAndroidCreate ? "有" : "无") +
           " opengl_es_enable=" + (hasGles ? "有" : "无"));
    if (javaVm_ == nullptr || activity_ == nullptr) {
        report("缺少 Android VM/Activity，无法创建 OpenXR 实例");
        return false;
    }

    // 与 ALVR 华为专版一致：Android 必需的扩展无条件启用（部分华为 Runtime 不完整上报）。
    const char* enabledExtensions[] = {
        XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
        XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
    };

    // Android 上必须链入 XrInstanceCreateInfoAndroidKHR，Runtime 需要它绑定 Activity。
    XrInstanceCreateInfoAndroidKHR androidInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidInfo.next = nullptr;
    androidInfo.applicationVM = javaVm_;
    androidInfo.applicationActivity = activity_;

    XrInstanceCreateInfo createInfo{XR_TYPE_INSTANCE_CREATE_INFO};
    createInfo.next = &androidInfo;
    createInfo.createFlags = 0;
    // 官方 OpenXR Demo 使用 1.0.3 + "HelloXR"；Huawei Runtime 对老版本路径更稳定。
    createInfo.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 3);
    std::strncpy(createInfo.applicationInfo.applicationName, "HelloXR",
                 XR_MAX_APPLICATION_NAME_SIZE - 1);
    createInfo.applicationInfo.applicationVersion = 0;
    createInfo.applicationInfo.engineName[0] = '\0';
    createInfo.applicationInfo.engineVersion = 0;
    createInfo.enabledApiLayerCount = 0;
    createInfo.enabledApiLayerNames = nullptr;
    createInfo.enabledExtensionCount = 2;
    createInfo.enabledExtensionNames = enabledExtensions;

    XrResult result = xrCreateInstance(&createInfo, &instance_);
    if (XR_FAILED(result)) {
        report("xrCreateInstance 失败: " + xrResultName(result));
        return false;
    }

    XrSystemGetInfo systemInfo{XR_TYPE_SYSTEM_GET_INFO};
    systemInfo.next = nullptr;
    systemInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    result = xrGetSystem(instance_, &systemInfo, &systemId_);
    if (XR_FAILED(result)) {
        report("xrGetSystem 失败（请确认 HUAWEI VR SDK Service 已安装并连接眼镜）: " +
               xrResultName(result));
        return false;
    }

    // 官方 Demo 在建 EGL 之前先查询 GLES 图形需求，老 Runtime 依赖这次调用准备图形路径。
    PFN_xrGetOpenGLESGraphicsRequirementsKHR getRequirements = nullptr;
    result = xrGetInstanceProcAddr(
        instance_, "xrGetOpenGLESGraphicsRequirementsKHR",
        reinterpret_cast<PFN_xrVoidFunction*>(&getRequirements));
    if (XR_FAILED(result) || getRequirements == nullptr) {
        report("无法取得 xrGetOpenGLESGraphicsRequirementsKHR");
        return false;
    }
    XrGraphicsRequirementsOpenGLESKHR requirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    requirements.next = nullptr;
    result = getRequirements(instance_, systemId_, &requirements);
    if (XR_FAILED(result)) {
        report("xrGetOpenGLESGraphicsRequirementsKHR 失败: " + xrResultName(result));
        return false;
    }

    uint32_t viewCount = 0;
    result = xrEnumerateViewConfigurationViews(
        instance_, systemId_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &viewCount, nullptr);
    if (XR_FAILED(result) || viewCount == 0) {
        report("xrEnumerateViewConfigurationViews 失败: " + xrResultName(result));
        return false;
    }
    viewConfigCount_ = std::min<uint32_t>(viewCount, 2);
    for (uint32_t i = 0; i < viewConfigCount_; ++i) {
        viewConfigs_[i].type = XR_TYPE_VIEW_CONFIGURATION_VIEW;
        viewConfigs_[i].next = nullptr;
    }
    result = xrEnumerateViewConfigurationViews(instance_, systemId_,
                                               XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                                               viewConfigCount_, &viewConfigCount_, viewConfigs_);
    if (XR_FAILED(result) || viewConfigCount_ < 2) {
        report("双目视图配置不可用: " + xrResultName(result));
        return false;
    }
    report("OpenXR 实例已创建，视图推荐分辨率 " +
           std::to_string(viewConfigs_[0].recommendedImageRectWidth) + "x" +
           std::to_string(viewConfigs_[0].recommendedImageRectHeight) + " /眼");
    return true;
}

bool OpenXrApp::initGraphics(ANativeWindow* window) {
    eglDisplay_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (eglDisplay_ == EGL_NO_DISPLAY) {
        report("eglGetDisplay 失败");
        return false;
    }
    if (!eglInitialize(eglDisplay_, nullptr, nullptr)) {
        report("eglInitialize 失败");
        return false;
    }

    EGLint configCount = 0;
    eglGetConfigs(eglDisplay_, nullptr, 0, &configCount);
    std::vector<EGLConfig> configs(static_cast<size_t>(std::max(configCount, 1)));
    eglGetConfigs(eglDisplay_, configs.data(), configCount, &configCount);

    // 与华为官方 egl_environment.cpp 保持一致：GLES3、RGB8、depth24、无多重采样、window|pbuffer。
    EGLConfig chosen = nullptr;
    for (EGLint i = 0; i < configCount; ++i) {
        EGLConfig cfg = configs[static_cast<size_t>(i)];
        EGLint renderable = 0, surfaceType = 0, red = 0, green = 0, blue = 0, depth = 0, samples = 0;
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_RENDERABLE_TYPE, &renderable);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_SURFACE_TYPE, &surfaceType);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_RED_SIZE, &red);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_GREEN_SIZE, &green);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_BLUE_SIZE, &blue);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_DEPTH_SIZE, &depth);
        eglGetConfigAttrib(eglDisplay_, cfg, EGL_SAMPLES, &samples);
        const bool gles3 = (renderable & EGL_OPENGL_ES3_BIT_KHR) != 0;
        const bool bothSurfaces =
            (surfaceType & (EGL_WINDOW_BIT | EGL_PBUFFER_BIT)) == (EGL_WINDOW_BIT | EGL_PBUFFER_BIT);
        if (gles3 && bothSurfaces && red == 8 && green == 8 && blue == 8 && depth == 24 &&
            samples == 0) {
            chosen = cfg;
            break;
        }
    }
    if (chosen == nullptr) {
        report("找不到华为 Runtime 兼容的 EGL 配置");
        return false;
    }
    eglConfig_ = chosen;

    const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    eglContext_ = eglCreateContext(eglDisplay_, eglConfig_, EGL_NO_CONTEXT, contextAttribs);
    if (eglContext_ == EGL_NO_CONTEXT) {
        report("eglCreateContext 失败");
        return false;
    }
    eglSurface_ = eglCreateWindowSurface(eglDisplay_, eglConfig_,
                                        reinterpret_cast<EGLNativeWindowType>(window), nullptr);
    if (eglSurface_ == EGL_NO_SURFACE) {
        report("eglCreateWindowSurface 失败");
        return false;
    }
    if (!eglMakeCurrent(eglDisplay_, eglSurface_, eglSurface_, eglContext_)) {
        report("eglMakeCurrent 失败");
        return false;
    }
    return true;
}

bool OpenXrApp::initSession() {
    XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    binding.next = nullptr;
    binding.display = eglDisplay_;
    binding.config = eglConfig_;
    binding.context = eglContext_;

    XrSessionCreateInfo sessionInfo{XR_TYPE_SESSION_CREATE_INFO};
    sessionInfo.next = &binding;
    sessionInfo.createFlags = 0;
    sessionInfo.systemId = systemId_;
    XrResult result = xrCreateSession(instance_, &sessionInfo, &session_);
    if (XR_FAILED(result)) {
        report("xrCreateSession 失败: " + xrResultName(result));
        return false;
    }

    XrReferenceSpaceCreateInfo spaceInfo{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    spaceInfo.next = nullptr;
    spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    spaceInfo.poseInReferenceSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    spaceInfo.poseInReferenceSpace.position = {0.0f, 0.0f, 0.0f};
    result = xrCreateReferenceSpace(session_, &spaceInfo, &localSpace_);
    if (XR_FAILED(result)) {
        report("xrCreateReferenceSpace 失败: " + xrResultName(result));
        return false;
    }
    // VIEW 参考空间：华为 3DoF 手柄只有 IMU 朝向（相对头部跟踪），
    // 手柄 aim 姿态需相对 VIEW 空间定位后再合成头部朝向，射线方向才随头动正确。
    spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
    if (XR_FAILED(xrCreateReferenceSpace(session_, &spaceInfo, &viewSpace_))) {
        report("VIEW 参考空间不可用，手柄射线退回 LOCAL 空间");
        viewSpace_ = XR_NULL_HANDLE;
    }
    return true;
}

bool OpenXrApp::initActions() {
    XrResult result = xrStringToPath(instance_, "/user/hand/left", &handLeft_);
    if (XR_FAILED(result)) return false;
    result = xrStringToPath(instance_, "/user/hand/right", &handRight_);
    if (XR_FAILED(result)) return false;

    XrActionSetCreateInfo setInfo{XR_TYPE_ACTION_SET_CREATE_INFO};
    setInfo.next = nullptr;
    std::strncpy(setInfo.actionSetName, "cast", XR_MAX_ACTION_SET_NAME_SIZE - 1);
    std::strncpy(setInfo.localizedActionSetName, "PULSAR Cast", XR_MAX_LOCALIZED_ACTION_SET_NAME_SIZE - 1);
    setInfo.priority = 0;
    result = xrCreateActionSet(instance_, &setInfo, &actionSet_);
    if (XR_FAILED(result)) {
        report("xrCreateActionSet 失败: " + xrResultName(result));
        return false;
    }

    auto createAction = [&](const char* name, const char* localized, XrActionType type,
                            XrPath subPath, XrAction* out) -> bool {
        XrActionCreateInfo info{XR_TYPE_ACTION_CREATE_INFO};
        info.next = nullptr;
        std::strncpy(info.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
        std::strncpy(info.localizedActionName, localized, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
        info.actionType = type;
        info.countSubactionPaths = 1;
        info.subactionPaths = &subPath;
        const XrResult r = xrCreateAction(actionSet_, &info, out);
        if (XR_FAILED(r)) {
            report(std::string("xrCreateAction 失败: ") + name + " " + xrResultName(r));
            return false;
        }
        return true;
    };

    // 华为 Runtime 对共享 action 的 subaction 绑定不稳定，沿用 ALVR 华为专版的做法：左右手分别建 action。
    if (!createAction("aim_left", "Aim Left", XR_ACTION_TYPE_POSE_INPUT, handLeft_, &aimLeft_) ||
        !createAction("aim_right", "Aim Right", XR_ACTION_TYPE_POSE_INPUT, handRight_, &aimRight_) ||
        !createAction("trigger_left", "Trigger Left", XR_ACTION_TYPE_BOOLEAN_INPUT, handLeft_, &triggerLeft_) ||
        !createAction("trigger_right", "Trigger Right", XR_ACTION_TYPE_BOOLEAN_INPUT, handRight_, &triggerRight_) ||
        !createAction("grip_left", "Grip Left", XR_ACTION_TYPE_BOOLEAN_INPUT, handLeft_, &gripLeft_) ||
        !createAction("grip_right", "Grip Right", XR_ACTION_TYPE_BOOLEAN_INPUT, handRight_, &gripRight_) ||
        !createAction("menu_right", "Menu Right", XR_ACTION_TYPE_BOOLEAN_INPUT, handRight_, &menuRight_) ||
        !createAction("stick_x_right", "Stick X Right", XR_ACTION_TYPE_FLOAT_INPUT, handRight_, &stickXRight_) ||
        !createAction("stick_y_right", "Stick Y Right", XR_ACTION_TYPE_FLOAT_INPUT, handRight_, &stickYRight_)) {
        return false;
    }

    std::vector<XrActionSuggestedBinding> bindings;
    auto bind = [&](std::vector<XrActionSuggestedBinding>& out, XrAction action, const char* path) {
        XrPath xrPath = XR_NULL_PATH;
        if (XR_SUCCEEDED(xrStringToPath(instance_, path, &xrPath))) {
            XrActionSuggestedBinding b{};
            b.action = action;
            b.binding = xrPath;
            out.push_back(b);
        }
    };

    auto suggest = [&](const char* profile, std::vector<XrActionSuggestedBinding>& out) -> bool {
        XrPath profilePath = XR_NULL_PATH;
        if (XR_FAILED(xrStringToPath(instance_, profile, &profilePath))) {
            report(std::string("无法解析交互配置路径: ") + profile);
            return false;
        }
        XrInteractionProfileSuggestedBinding suggested{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        suggested.next = nullptr;
        suggested.interactionProfile = profilePath;
        suggested.countSuggestedBindings = static_cast<uint32_t>(out.size());
        suggested.suggestedBindings = out.data();
        const XrResult r = xrSuggestInteractionProfileBindings(instance_, &suggested);
        if (XR_FAILED(r)) {
            // 运行时不认识该交互配置时只影响手柄输入，不阻止投屏画面显示。
            report(std::string("xrSuggestInteractionProfileBindings(") + profile + ") 返回 " +
                   xrResultName(r));
        }
        return XR_SUCCEEDED(r);
    };

    // 6DoF 手柄（华为 6dof_controller profile）：squeeze -> grip，system -> home，aim/pose 指向。
    bindings.clear();
    bind(bindings, aimLeft_, "/user/hand/left/input/aim/pose");
    bind(bindings, aimRight_, "/user/hand/right/input/aim/pose");
    bind(bindings, triggerLeft_, "/user/hand/left/input/trigger/click");
    bind(bindings, triggerRight_, "/user/hand/right/input/trigger/click");
    bind(bindings, gripLeft_, "/user/hand/left/input/grip/click");
    bind(bindings, gripRight_, "/user/hand/right/input/grip/click");
    bind(bindings, menuRight_, "/user/hand/right/input/home/click");
    bind(bindings, stickXRight_, "/user/hand/right/input/thumbstick/x");
    bind(bindings, stickYRight_, "/user/hand/right/input/thumbstick/y");

    // 3DoF 手柄（华为 controller profile，官方 Demo 同款绑定，全部在右手）：
    // aim/pose 射线、trigger 点击、home 菜单、trackpad 当摇杆（滚动/调节窗口），
    // trackpad 按下映射 grip（按住拖动窗口）。
    // 注意：华为 Runtime 的 libvrsdk.so!hxrFindProfileForDevice 在应用同时建议
    // 两条 Huawei profile 时会崩溃（ALVR 华为专版实测）。freeDegree 声明
    // "3dof|6dof" 时 Runtime 按 6DoF 会话运行（官方确认此时位置/朝向位均有效），
    // 因此默认只建议 6dof_controller；仅当 Runtime 拒绝该 profile 时才降级
    // 建议 controller——任何时刻最多只有一条 profile 生效。
    if (!suggest(kHuawei6DofProfile, bindings)) {
        report("6dof_controller 被拒绝，降级为 3dof controller profile");
        bindings.clear();
        bind(bindings, aimRight_, "/user/hand/right/input/aim/pose");
        bind(bindings, triggerRight_, "/user/hand/right/input/trigger/click");
        bind(bindings, menuRight_, "/user/hand/right/input/home/click");
        bind(bindings, stickXRight_, "/user/hand/right/input/trackpad/x");
        bind(bindings, stickYRight_, "/user/hand/right/input/trackpad/y");
        bind(bindings, gripRight_, "/user/hand/right/input/trackpad/click");
        suggest(kHuawei3DofProfile, bindings);
    }

    XrSessionActionSetsAttachInfo attachInfo{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attachInfo.next = nullptr;
    attachInfo.countActionSets = 1;
    attachInfo.actionSets = &actionSet_;
    result = xrAttachSessionActionSets(session_, &attachInfo);
    if (XR_FAILED(result)) {
        report("xrAttachSessionActionSets 失败: " + xrResultName(result));
        return false;
    }

    const XrActionSpaceCreateInfo leftSpaceInfo = [&]() {
        XrActionSpaceCreateInfo info{XR_TYPE_ACTION_SPACE_CREATE_INFO};
        info.next = nullptr;
        info.action = aimLeft_;
        info.subactionPath = handLeft_;
        info.poseInActionSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        info.poseInActionSpace.position = {0.0f, 0.0f, 0.0f};
        return info;
    }();
    XrActionSpaceCreateInfo rightSpaceInfo = leftSpaceInfo;
    rightSpaceInfo.action = aimRight_;
    rightSpaceInfo.subactionPath = handRight_;

    result = xrCreateActionSpace(session_, &leftSpaceInfo, &aimSpace_[0]);
    if (XR_FAILED(result)) return false;
    result = xrCreateActionSpace(session_, &rightSpaceInfo, &aimSpace_[1]);
    return XR_SUCCEEDED(result);
}

bool OpenXrApp::initSwapchains() {
    uint32_t formatCount = 0;
    XrResult result = xrEnumerateSwapchainFormats(session_, 0, &formatCount, nullptr);
    if (XR_FAILED(result) || formatCount == 0) {
        report("xrEnumerateSwapchainFormats 失败: " + xrResultName(result));
        return false;
    }
    std::vector<int64_t> formats(formatCount);
    result = xrEnumerateSwapchainFormats(session_, formatCount, &formatCount, formats.data());
    if (XR_FAILED(result)) return false;

    // 官方 Demo 使用 GL_RGBA8（华为合成器只认这个格式，sRGB 会被当作
    // "no frame unit" 丢弃）；优先 RGBA8，其次跟随运行时首个可用格式。
    bool found = false;
    for (int64_t format : formats) {
        if (format == GL_RGBA8) {
            swapchainFormat_ = format;
            found = true;
            break;
        }
    }
    if (!found) {
        swapchainFormat_ = formats[0];
        report("未找到 RGBA8 交换链格式，退回运行时首选格式");
    }

    for (int eye = 0; eye < 2; ++eye) {
        XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        info.next = nullptr;
        info.createFlags = 0;
        info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
        info.format = swapchainFormat_;
        info.sampleCount = 1;
        info.width = viewConfigs_[eye].recommendedImageRectWidth;
        info.height = viewConfigs_[eye].recommendedImageRectHeight;
        info.faceCount = 1;
        info.arraySize = 1;
        info.mipCount = 1;
        result = xrCreateSwapchain(session_, &info, &swapchains_[eye]);
        if (XR_FAILED(result)) {
            report("xrCreateSwapchain 失败: " + xrResultName(result));
            return false;
        }
        swapchainWidth_[eye] = info.width;
        swapchainHeight_[eye] = info.height;

        uint32_t imageCount = 0;
        result = xrEnumerateSwapchainImages(swapchains_[eye], 0, &imageCount, nullptr);
        if (XR_FAILED(result) || imageCount == 0) return false;
        swapchainImages_[eye].assign(imageCount, XrSwapchainImageOpenGLESKHR{});
        for (auto& image : swapchainImages_[eye]) {
            image.type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR;
            image.next = nullptr;
        }
        result = xrEnumerateSwapchainImages(
            swapchains_[eye], imageCount, &imageCount,
            reinterpret_cast<XrSwapchainImageBaseHeader*>(swapchainImages_[eye].data()));
        if (XR_FAILED(result)) return false;

        glGenFramebuffers(1, &fbo_[eye]);
        glGenRenderbuffers(1, &depthRbo_[eye]);
        glBindRenderbuffer(GL_RENDERBUFFER, depthRbo_[eye]);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24,
                              static_cast<GLsizei>(swapchainWidth_[eye]),
                              static_cast<GLsizei>(swapchainHeight_[eye]));
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_[eye]);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER,
                                  depthRbo_[eye]);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return true;
}

bool OpenXrApp::initTexture() {
    if (!renderer_.init()) {
        report("窗口着色器初始化失败");
        return false;
    }
    glGenTextures(1, &externalTexture_);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture_);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    return true;
}

// ---------------------------------------------------------------------------
// 事件与帧循环
// ---------------------------------------------------------------------------

void OpenXrApp::pollEvents() {
    XrEventDataBuffer event{};
    event.type = XR_TYPE_EVENT_DATA_BUFFER;
    event.next = nullptr;
    while (true) {
        XrResult result = xrPollEvent(instance_, &event);
        if (result == XR_EVENT_UNAVAILABLE) break;
        if (XR_FAILED(result)) break;

        if (event.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
            const auto* changed = reinterpret_cast<const XrEventDataSessionStateChanged*>(&event);
            sessionState_ = changed->state;
            switch (sessionState_) {
                case XR_SESSION_STATE_READY: {
                    XrSessionBeginInfo beginInfo{XR_TYPE_SESSION_BEGIN_INFO};
                    beginInfo.next = nullptr;
                    beginInfo.primaryViewConfigurationType =
                        XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    const XrResult r = xrBeginSession(session_, &beginInfo);
                    if (XR_FAILED(r)) {
                        report("xrBeginSession 失败: " + xrResultName(r));
                        exitRequested_ = true;
                    } else {
                        sessionRunning_ = true;
                        report("OpenXR 会话已开始");
                        // 华为 HXR 运行时在 xrBeginSession 后才通过 genFrame 分配真实
                        // GL 纹理；过早 xrEnumerateSwapchainImages 会得到 image=0 的
                        // 空纹理（画上去全无效 → 眼镜黑屏）。此处（渲染线程 EGL 上下文
                        // current）再创建 swapchain 并枚举图像。
                        if (!swapchainsReady_ && !initSwapchains()) {
                            report("会话开始后创建 swapchain 失败");
                            exitRequested_ = true;
                        } else {
                            swapchainsReady_ = true;
                        }
                    }
                    break;
                }
                case XR_SESSION_STATE_STOPPING: {
                    sessionRunning_ = false;
                    xrEndSession(session_);
                    report("OpenXR 会话已结束");
                    break;
                }
                case XR_SESSION_STATE_EXITING:
                case XR_SESSION_STATE_LOSS_PENDING:
                    exitRequested_ = true;
                    break;
                default:
                    report("会话状态变化: " + std::to_string(static_cast<int>(sessionState_)));
                    break;
            }
        } else if (event.type == XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING) {
            exitRequested_ = true;
        }

        event = XrEventDataBuffer{};
        event.type = XR_TYPE_EVENT_DATA_BUFFER;
        event.next = nullptr;
    }
}

bool OpenXrApp::readBoolAction(XrAction action, XrPath subPath, bool* value) const {
    XrActionStateGetInfo info{XR_TYPE_ACTION_STATE_GET_INFO};
    info.next = nullptr;
    info.action = action;
    info.subactionPath = subPath;
    XrActionStateBoolean state{XR_TYPE_ACTION_STATE_BOOLEAN};
    state.next = nullptr;
    if (XR_FAILED(xrGetActionStateBoolean(session_, &info, &state))) return false;
    *value = state.currentState == XR_TRUE;
    return state.isActive == XR_TRUE;
}

bool OpenXrApp::readFloatAction(XrAction action, XrPath subPath, float* value) const {
    XrActionStateGetInfo info{XR_TYPE_ACTION_STATE_GET_INFO};
    info.next = nullptr;
    info.action = action;
    info.subactionPath = subPath;
    XrActionStateFloat state{XR_TYPE_ACTION_STATE_FLOAT};
    state.next = nullptr;
    if (XR_FAILED(xrGetActionStateFloat(session_, &info, &state))) return false;
    *value = state.currentState;
    return state.isActive == XR_TRUE;
}

namespace {
// 世界向量 → 窗口局部：R_x(-elevation) * R_y(-yaw)。
inline void toWindowLocal(float yaw, float elevation, float x, float y, float z,
                          float* lx, float* ly, float* lz) {
    const float cy = cosf(yaw), sy = sinf(yaw);
    const float ce = cosf(elevation), se = sinf(elevation);
    const float x1 = cy * x - sy * z;
    const float z1 = sy * x + cy * z;
    *lx = x1;
    *ly = ce * y + se * z1;
    *lz = -se * y + ce * z1;
}
}  // namespace

bool OpenXrApp::hitTest(const PointerRay& ray, const WindowLayout& layout, float* u, float* v,
                        XrVector3f* hitPoint) const {
    if (!ray.valid) return false;
    if (isPanoramaMode(layout.stereoMode)) return false;

    float cx, cy, cz;
    windowCenter(layout, &cx, &cy, &cz);

    float ox, oy, oz, dx, dy, dz;
    toWindowLocal(layout.yaw, layout.elevation, ray.origin.x - cx, ray.origin.y - cy,
                  ray.origin.z - cz, &ox, &oy, &oz);
    toWindowLocal(layout.yaw, layout.elevation, ray.direction.x, ray.direction.y,
                  ray.direction.z, &dx, &dy, &dz);

    if (fabsf(dz) < 1e-4f) return false;
    const float t = -oz / dz;
    if (t <= 0.0f) return false;

    // 曲率模式下该平面是窗口中心切平面，边缘命中会有少量偏差（PULSAR 的曲面命中同理近似）。
    const float px = ox + dx * t;
    const float py = oy + dy * t;
    const float hx = layout.width * 0.5f;
    const float hy = hx / layout.aspect;
    if (fabsf(px) > hx || fabsf(py) > hy) return false;

    *u = px / layout.width + 0.5f;
    *v = py / (2.0f * hy) + 0.5f;  // v: 0 底部，1 顶部

    hitPoint->x = ray.origin.x + ray.direction.x * t;
    hitPoint->y = ray.origin.y + ray.direction.y * t;
    hitPoint->z = ray.origin.z + ray.direction.z * t;
    return true;
}

// 屏幕固定在头显前方：窗口布局（yaw / 仰角 / 距离）都在"头显局部"坐标系里，
// 因此命中判定前要先把世界射线换算到头显局部，命中点再换算回世界用于绘制。
PointerRay OpenXrApp::toHeadLocalRay(const PointerRay& ray) const {
    PointerRay out = ray;
    if (!headRay_.valid) return out;
    const XrQuaternionf inverse{-headOrientation_.x, -headOrientation_.y,
                                -headOrientation_.z, headOrientation_.w};
    const XrVector3f rel{ray.origin.x - headRay_.origin.x, ray.origin.y - headRay_.origin.y,
                         ray.origin.z - headRay_.origin.z};
    xrRotateVector(inverse, rel, &out.origin);
    xrRotateVector(inverse, ray.direction, &out.direction);
    return out;
}

XrVector3f OpenXrApp::headLocalToWorld(const XrVector3f& point) const {
    if (!headRay_.valid) return point;
    XrVector3f rotated{};
    xrRotateVector(headOrientation_, point, &rotated);
    rotated.x += headRay_.origin.x;
    rotated.y += headRay_.origin.y;
    rotated.z += headRay_.origin.z;
    return rotated;
}

bool OpenXrApp::hitTestScreenBar(const PointerRay& ray, const WindowLayout& layout, float* u,
                                 float* v) const {
    if (!ray.valid || !screenBarOpen_.load()) return false;
    if (isPanoramaMode(layout.stereoMode)) return false;

    float cx, cy, cz;
    windowCenter(layout, &cx, &cy, &cz);
    float ox, oy, oz, dx, dy, dz;
    toWindowLocal(layout.yaw, layout.elevation, ray.origin.x - cx, ray.origin.y - cy,
                  ray.origin.z - cz, &ox, &oy, &oz);
    toWindowLocal(layout.yaw, layout.elevation, ray.direction.x, ray.direction.y,
                  ray.direction.z, &dx, &dy, &dz);
    if (fabsf(dz) < 1e-4f) return false;
    const float t = -oz / dz;
    if (t <= 0.0f) return false;

    // 快捷条与窗口同平面（z=0），位于窗口下边缘下方 gap 处，几何与绘制保持一致。
    const ScreenBarLayout bar = screenBarLayout(layout, screenBarAspect_.load());
    const float px = ox + dx * t;
    const float py = oy + dy * t;
    const float windowH = layout.width / (layout.aspect > 0.01f ? layout.aspect : 1.0f);
    const float top = -(windowH * 0.5f + bar.gap);
    const float bottom = top - bar.height;
    if (fabsf(px) > bar.width * 0.5f || py > top || py < bottom) return false;

    if (u != nullptr) *u = px / bar.width + 0.5f;
    if (v != nullptr) *v = (top - py) / bar.height;  // v: 0 顶部，1 底部
    return true;
}

void OpenXrApp::emitBarPointer(int action, float u, float v) {
    if (barPointerCallback_) barPointerCallback_(action, u, v);
}

void OpenXrApp::emitPointer(int action, float u, float v) {
    if (pointerCallback_) pointerCallback_(action, u, v);
}

bool OpenXrApp::locateHeadRay(XrTime time) {
    XrViewLocateInfo locateInfo{XR_TYPE_VIEW_LOCATE_INFO};
    locateInfo.next = nullptr;
    locateInfo.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    locateInfo.displayTime = time;
    locateInfo.space = localSpace_;

    XrViewState viewState{XR_TYPE_VIEW_STATE};
    viewState.next = nullptr;
    XrView views[2];
    for (auto& view : views) {
        view.type = XR_TYPE_VIEW;
        view.next = nullptr;
    }
    uint32_t viewCount = 0;
    if (XR_FAILED(xrLocateViews(session_, &locateInfo, &viewState, 2, &viewCount, views)) ||
        viewCount < 2) {
        headRay_.valid = false;
        return false;
    }
    const bool posValid = (viewState.viewStateFlags & XR_VIEW_STATE_POSITION_VALID_BIT) != 0;
    const bool oriValid = (viewState.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0;
    if (!posValid || !oriValid) {
        headRay_.valid = false;
        return false;
    }
    // 头部中心 = 双眼位置中点；朝向取左眼姿态（与 PULSAR vr_engine 的 headP/headQ 等价）。
    const XrPosef& left = views[0].pose;
    const XrPosef& right = views[1].pose;
    headRay_.origin.x = (left.position.x + right.position.x) * 0.5f;
    headRay_.origin.y = (left.position.y + right.position.y) * 0.5f;
    headRay_.origin.z = (left.position.z + right.position.z) * 0.5f;
    headOrientation_ = left.orientation;
    const XrVector3f forward{0.0f, 0.0f, -1.0f};
    xrRotateVector(headOrientation_, forward, &headRay_.direction);
    headRay_.valid = true;
    return true;
}

void OpenXrApp::applyControlModeChange(int newMode) {
    newMode = (newMode == CONTROL_MODE_GAZE) ? CONTROL_MODE_GAZE : CONTROL_MODE_CONTROLLER;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        controlMode_ = newMode;
    }
    // 切换时收尾进行中的触摸/抓取，避免跨模式残留按下状态。
    if (activeHand_ >= 0) {
        emitPointer(2, lastU_, lastV_);
        activeHand_ = -1;
    }
    grabHand_ = -1;
    gazeHover_ = false;
    gazeDwellActive_ = false;
    gazeDwellFired_ = false;
    gazeDwellProgress_ = 0.0f;
    gazeReticleAlpha_ = 0.0f;
    headRay_.valid = false;
    report(newMode == CONTROL_MODE_GAZE
                   ? "已切换到注视操控：视线对准窗口，驻留 1 秒点击"
                   : "已切换到 6DoF 手柄操控");
    if (controlModeCallback_) controlModeCallback_(newMode);
}

void OpenXrApp::handleGazeInput(const XrFrameState& frameState, const WindowLayout& layout,
                                float dt, bool screenInteract) {
    // 全景（VR180/VR360）模式下注视操控不参与，与 PULSAR 影院锁定模式下隐藏内容光标一致。
    if (isPanoramaMode(layout.stereoMode)) {
        headRay_.valid = false;
        gazeHover_ = false;
        gazeDwellActive_ = false;
        gazeDwellFired_ = false;
        gazeDwellProgress_ = 0.0f;
        gazeReticleAlpha_ = 0.0f;
        return;
    }

    const bool headValid = locateHeadRay(frameState.predictedDisplayTime);
    if (!headValid) {
        gazeHover_ = false;
        gazeDwellActive_ = false;
        gazeDwellFired_ = false;
        gazeDwellProgress_ = 0.0f;
        gazeReticleAlpha_ = 0.0f;
        return;
    }

    // 可见光束从头部右下方“手位”发出（与 PULSAR vr_engine 的 beamOrig 偏移一致），
    // 而不是从眼睛正前方射出，避免光束与视线重合而看不清。
    const XrVector3f handOffset{0.13f, -0.17f, -0.40f};
    XrVector3f rotatedOffset{};
    xrRotateVector(headOrientation_, handOffset, &rotatedOffset);
    gazeBeamStart_.x = headRay_.origin.x + rotatedOffset.x;
    gazeBeamStart_.y = headRay_.origin.y + rotatedOffset.y;
    gazeBeamStart_.z = headRay_.origin.z + rotatedOffset.z;

    float u = 0.5f;
    float v = 0.5f;
    XrVector3f hit{};
    XrVector3f localHit{};
    const bool hover = hitTest(toHeadLocalRay(headRay_), layout, &u, &v, &localHit);
    if (hover) hit = headLocalToWorld(localHit);
    gazeHover_ = hover;
    if (hover) {
        // 命中点沿视线向观察者回退 1.2 cm 放准星，避免与窗口表面共面。
        gazeBeamEnd_.x = hit.x - headRay_.direction.x * 0.012f;
        gazeBeamEnd_.y = hit.y - headRay_.direction.y * 0.012f;
        gazeBeamEnd_.z = hit.z - headRay_.direction.z * 0.012f;
    } else if (headValid) {
        gazeBeamEnd_.x = headRay_.origin.x + headRay_.direction.x * 2.5f;
        gazeBeamEnd_.y = headRay_.origin.y + headRay_.direction.y * 2.5f;
        gazeBeamEnd_.z = headRay_.origin.z + headRay_.direction.z * 2.5f;
    }

    // 驻留点击（PULSAR VrHostService GAZE_DWELL：同一位置稳定 1 秒触发，
    // 视线 UV 移动超过 0.045 或离开窗口重新计时）。
    if (hover && screenInteract) {
        const float du = u - gazeDwellU_;
        const float dv = v - gazeDwellV_;
        if (!gazeDwellActive_ || (du * du + dv * dv) > 0.045f * 0.045f) {
            gazeDwellActive_ = true;
            gazeDwellU_ = u;
            gazeDwellV_ = v;
            gazeDwellStart_ = frameState.predictedDisplayTime;
            gazeDwellFired_ = false;
        }
        const double elapsed =
                static_cast<double>(frameState.predictedDisplayTime - gazeDwellStart_) / 1.0e9;
        if (!gazeDwellFired_ && elapsed >= 1.0) {
            gazeDwellFired_ = true;
            gazeDwellProgress_ = 0.0f;
            const float clickU = gazeDwellU_;
            const float clickV = 1.0f - gazeDwellV_;
            emitPointer(0, clickU, clickV);
            emitPointer(2, clickU, clickV);
        } else if (!gazeDwellFired_) {
            gazeDwellProgress_ = std::clamp(static_cast<float>(elapsed), 0.0f, 1.0f);
        } else {
            gazeDwellProgress_ = 0.0f;
        }
    } else {
        gazeDwellActive_ = false;
        gazeDwellFired_ = false;
        gazeDwellProgress_ = 0.0f;
    }

    // 准星淡入淡出（PULSAR contentReticleAlpha：淡入 10、淡出 3.2）。
    // “画面可点”关闭时只剩光束，不显示准星也不触发驻留（对应 PULSAR 仅菜单/纯净观影）。
    const float target = (hover && screenInteract) ? 1.0f : 0.0f;
    const float rate = target > gazeReticleAlpha_ ? 10.0f : 3.2f;
    gazeReticleAlpha_ += (target - gazeReticleAlpha_) * (1.0f - expf(-dt * rate));
    if (gazeReticleAlpha_ < 0.005f) gazeReticleAlpha_ = 0.0f;
}

void OpenXrApp::handleInput(const XrFrameState& frameState) {
    XrActiveActionSet activeSet{};
    activeSet.actionSet = actionSet_;
    activeSet.subactionPath = XR_NULL_PATH;
    XrActionsSyncInfo syncInfo{XR_TYPE_ACTIONS_SYNC_INFO};
    syncInfo.next = nullptr;
    syncInfo.countActiveActionSets = 1;
    syncInfo.activeActionSets = &activeSet;
    if (XR_FAILED(xrSyncActions(session_, &syncInfo))) return;

    const XrTime now = frameState.predictedDisplayTime;
    float dt = 1.0f / 60.0f;
    if (lastFrameTime_ != 0) {
        dt = std::clamp(static_cast<float>(now - lastFrameTime_) / 1.0e9f, 0.001f, 0.05f);
    }
    lastFrameTime_ = now;

    bool screenInteract = true;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        screenInteract = screenInteract_;
    }

    const XrPath subPaths[2] = {handLeft_, handRight_};
    const XrAction aimActions[2] = {aimLeft_, aimRight_};

    // 头部姿态先算：3DoF 手柄姿态相对头部，需要头部朝向合成世界方向。
    locateHeadRay(now);

    // 华为 Runtime 只有在 LOCAL 参考空间下定位 aim 空间才会返回有效 flags
    // （用 VIEW 空间定位会得到 locationFlags=0x0，射线就只剩头前合成的那一支）。
    // 与 PULSAR-Home 已验证可用的写法保持一致：优先 LOCAL，VIEW 仅作兜底。
    const XrSpace aimRefSpace =
            localSpace_ != XR_NULL_HANDLE ? localSpace_ : viewSpace_;
    for (int hand = 0; hand < 2; ++hand) {
        XrActionStateGetInfo getInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        getInfo.next = nullptr;
        getInfo.action = aimActions[hand];
        getInfo.subactionPath = subPaths[hand];
        XrActionStatePose poseState{XR_TYPE_ACTION_STATE_POSE};
        poseState.next = nullptr;
        xrGetActionStatePose(session_, &getInfo, &poseState);
        // 记录手柄在线时刻，供"找不到手柄时自动切换注视操控"判断。
        if (poseState.isActive == XR_TRUE) controllerActiveTime_ = now;

        // 诊断：每 2 秒打一次 aim 姿态状态，区分"运行时不活跃"与"定位无效"
        static XrTime lastAimLog[2] = {0, 0};
        const bool aimLog = now - lastAimLog[hand] > 2000000000LL;
        if (aimLog) {
            lastAimLog[hand] = now;
            __android_log_print(ANDROID_LOG_INFO, "HvrCastXr", "aim[%d] isActive=%d", hand,
                                poseState.isActive == XR_TRUE ? 1 : 0);
        }

        rays_[hand].valid = false;
        rays_[hand].visible = false;
        rays_[hand].stale = false;
        rays_[hand].synthetic = false;
        rays_[hand].useDrawOrigin = false;
        aimRelValid_[hand] = false;
        // 手柄休眠 / 丢追踪时仍给一束可见光标：优先沿用最近 20 s 的姿态（变暗），
        // 没有历史姿态就沿头部朝向前下方合成一支（也变暗），保证"手柄在线就有射线"。
        const auto keepLastPose = [&]() {
            if (rayLastSeenTime_[hand] != 0 && now - rayLastSeenTime_[hand] < 20000000000LL) {
                rays_[hand].valid = true;
                rays_[hand].visible = true;
                rays_[hand].stale = true;
                rays_[hand].useDrawOrigin = true;
                return;
            }
            if (!headRay_.valid) return;
            const XrVector3f handOffset{0.13f, -0.17f, -0.40f};
            XrVector3f handPos;
            xrRotateVector(headOrientation_, handOffset, &handPos);
            rays_[hand].origin.x = headRay_.origin.x + handPos.x;
            rays_[hand].origin.y = headRay_.origin.y + handPos.y;
            rays_[hand].origin.z = headRay_.origin.z + handPos.z;
            rays_[hand].drawOrigin = rays_[hand].origin;
            xrRotateVector(headOrientation_, XrVector3f{0.0f, 0.0f, -1.0f},
                           &rays_[hand].direction);
            rays_[hand].valid = true;
            rays_[hand].visible = true;
            rays_[hand].stale = true;
            rays_[hand].synthetic = true;
            rays_[hand].useDrawOrigin = true;
        };
        if (poseState.isActive != XR_TRUE) {
            keepLastPose();
            continue;
        }
        XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
        location.next = nullptr;
        if (XR_FAILED(xrLocateSpace(aimSpace_[hand], aimRefSpace, frameState.predictedDisplayTime,
                                    &location))) {
            keepLastPose();
            continue;
        }
        const bool posValid = (location.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) != 0;
        const bool oriValid = (location.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT) != 0;
        if (aimLog) {
            __android_log_print(ANDROID_LOG_INFO, "HvrCastXr",
                                "aim[%d] flags=0x%x pos=(%.3f,%.3f,%.3f) rot=(%.3f,%.3f,%.3f,%.3f)",
                                hand, static_cast<unsigned>(location.locationFlags),
                                location.pose.position.x, location.pose.position.y,
                                location.pose.position.z, location.pose.orientation.x,
                                location.pose.orientation.y, location.pose.orientation.z,
                                location.pose.orientation.w);
        }
        // 3DoF 手柄只有 orientation（华为 Runtime 在 3dof 声明下不上报位置）：
        // 此时射线起点取头部位置，仅用朝向定射线方向。
        if (!oriValid) {
            keepLastPose();
            continue;
        }
        const XrVector3f forward{0.0f, 0.0f, -1.0f};
        if (aimRefSpace == viewSpace_ && headRay_.valid) {
            // 手柄姿态相对头部（VIEW 空间）：世界方向 = 头部朝向 ∘ 手柄朝向。
            XrVector3f relDirection;
            xrRotateVector(location.pose.orientation, forward, &relDirection);
            xrRotateVector(headOrientation_, relDirection, &rays_[hand].direction);
            if (posValid) {
                XrVector3f offset;
                xrRotateVector(headOrientation_, location.pose.position, &offset);
                rays_[hand].origin.x = headRay_.origin.x + offset.x;
                rays_[hand].origin.y = headRay_.origin.y + offset.y;
                rays_[hand].origin.z = headRay_.origin.z + offset.z;
            } else {
                rays_[hand].origin = headRay_.origin;
            }
        } else if (!posValid || (fabsf(location.pose.position.x) < 0.02f &&
                                 fabsf(location.pose.position.y) < 0.02f &&
                                 fabsf(location.pose.position.z) < 0.02f)) {
            // 3DoF 手柄（上报位置恒为原点）：把手柄当前姿态记为零点，射线方向只随
            // "手柄相对零点的转动"变化，并表达在头显坐标系里。这样屏幕跟随头显时，
            // 转头不会把光标带离屏幕，短按主页键（回中）可重新对零点回屏幕中央。
            const XrQuaternionf headInv{-headOrientation_.x, -headOrientation_.y,
                                        -headOrientation_.z, headOrientation_.w};
            const XrQuaternionf rel = quatMul(headInv, location.pose.orientation);
            aimRel_[hand] = rel;
            aimRelValid_[hand] = true;
            if (!aimCalibValid_[hand]) {
                aimCalib_[hand] = rel;
                aimCalibValid_[hand] = true;
            }
            const XrQuaternionf delta =
                quatMul(rel, XrQuaternionf{-aimCalib_[hand].x, -aimCalib_[hand].y,
                                           -aimCalib_[hand].z, aimCalib_[hand].w});
            XrVector3f dirHead{};
            xrRotateVector(delta, forward, &dirHead);
            xrRotateVector(headOrientation_, dirHead, &rays_[hand].direction);
            rays_[hand].origin = headRay_.valid ? headRay_.origin : XrVector3f{0.0f, 0.0f, 0.0f};
        } else {
            xrRotateVector(location.pose.orientation, forward, &rays_[hand].direction);
            rays_[hand].origin = location.pose.position;
        }

        // 绘制起点：手柄没有真实位置时（3DoF）起点与眼睛重合，画出来只有一个点，
        // 因此把绘制起点挪到头前下方的"手位"；命中判定仍用上面的 origin。
        rays_[hand].drawOrigin = rays_[hand].origin;
        if (headRay_.valid) {
            const float rx = rays_[hand].origin.x - headRay_.origin.x;
            const float ry = rays_[hand].origin.y - headRay_.origin.y;
            const float rz = rays_[hand].origin.z - headRay_.origin.z;
            if (rx * rx + ry * ry + rz * rz < 0.12f * 0.12f) {
                const XrVector3f handOffset{0.13f, -0.17f, -0.40f};
                XrVector3f handPos;
                xrRotateVector(headOrientation_, handOffset, &handPos);
                rays_[hand].drawOrigin.x = headRay_.origin.x + handPos.x;
                rays_[hand].drawOrigin.y = headRay_.origin.y + handPos.y;
                rays_[hand].drawOrigin.z = headRay_.origin.z + handPos.z;
            }
        }
        rays_[hand].useDrawOrigin = true;
        rays_[hand].valid = true;
        rays_[hand].stale = false;
        rayLastSeenTime_[hand] = now;
    }

    // 射线常显：只要手柄在线（aim 姿态可用）就显示；单个手柄会被华为 Runtime 同时映射到
    // 左右两条 aim 路径，此时只画右手，避免出现两根射线。
    rays_[0].visible = rays_[0].valid && !rays_[1].valid;
    rays_[1].visible = rays_[1].valid;

    // 射线状态变化时打一条日志，便于排查"手柄离线 / 射线消失"。
    static int lastRayState = -1;
    const int rayState = (rays_[0].valid ? 1 : 0) | (rays_[1].valid ? 2 : 0) |
                         (screenBarOpen_.load() ? 4 : 0) | (menuOpen_.load() ? 8 : 0) |
                         (rays_[0].stale || rays_[1].stale ? 16 : 0) |
                         (rays_[0].synthetic || rays_[1].synthetic ? 32 : 0);
    if (rayState != lastRayState) {
        lastRayState = rayState;
        __android_log_print(ANDROID_LOG_INFO, "HvrCastXr",
                            "射线状态：左手=%d 右手=%d 休眠沿用=%d 头部合成=%d 快捷条=%d 菜单=%d",
                            rays_[0].valid ? 1 : 0, rays_[1].valid ? 1 : 0,
                            (rays_[0].stale || rays_[1].stale) ? 1 : 0,
                            (rays_[0].synthetic || rays_[1].synthetic) ? 1 : 0,
                            screenBarOpen_.load() ? 1 : 0, menuOpen_.load() ? 1 : 0);
    }

    // ---- Home 键：短按最近复位；长按 0.7 秒打开 / 关闭 VR 内设置菜单 ----
    bool menu = false;
    readBoolAction(menuRight_, handRight_, &menu);
    if (menu && !prevMenu_) {
        menuDownTime_ = now;
        menuLongFired_ = false;
    }
    if (menu && !menuLongFired_ && menuDownTime_ != 0 &&
        (now - menuDownTime_) >= 700'000'000LL) {
        menuLongFired_ = true;
        setMenuOpen(!menuOpen_.load());
    }
    if (!menu && prevMenu_) {
        if (!menuLongFired_) {
            // 与 PULSAR-Home 的“最近复位”一致：窗口回到正前方，保留距离/大小。
            recenterRequested_.store(true);
            std::lock_guard<std::mutex> lock(mutex_);
            elevation_ = 0.0f;
            configDirty_ = true;
        }
        menuDownTime_ = 0;
    }
    prevMenu_ = menu;

    // 操控方式：用户设置优先；没有手柄时自动降级到注视操控。
    if (firstInputTime_ == 0) firstInputTime_ = now;
    bool prefGaze = false;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        prefGaze = controlMode_ == CONTROL_MODE_GAZE;
    }
    const XrTime sinceSeen = controllerActiveTime_ != 0 ? now - controllerActiveTime_
                                                        : now - firstInputTime_;
    const bool autoGaze = !prefGaze && sinceSeen > 3'000'000'000LL;
    if (autoGaze != autoGazeActive_) {
        autoGazeActive_ = autoGaze;
        report(autoGaze ? "未检测到手柄，已自动切换为注视操控：视线对准窗口驻留 1 秒点击"
                        : "已检测到手柄，自动切回手柄操控");
    }
    const bool gazeMode = prefGaze || autoGaze;

    // 注视模式下抬头约 32° 持续 1.2 秒也可唤出菜单（无需手柄）。
    if (gazeMode && !menuOpen_.load() && headRay_.valid && headRay_.direction.y > 0.53f) {
        if (menuDownTime_ == 0) menuDownTime_ = now;
        else if ((now - menuDownTime_) >= 1'200'000'000LL) {
            menuDownTime_ = 0;
            menuLongFired_ = true;
            setMenuOpen(true);
        }
    } else if (!menu && menuLongFired_ && !menuOpen_.load()) {
        menuLongFired_ = false;
    }

    // 摇杆（华为摇杆原始值 0..1 居中 0.5，Y 轴向上为 0）。
    float rawX = 0.5f;
    float rawY = 0.5f;
    readFloatAction(stickXRight_, handRight_, &rawX);
    readFloatAction(stickYRight_, handRight_, &rawY);
    float stickX = std::clamp((rawX - 0.5f) * 2.0f, -1.0f, 1.0f);
    float stickY = std::clamp(-(rawY - 0.5f) * 2.0f, -1.0f, 1.0f);
    const float magnitude = sqrtf(stickX * stickX + stickY * stickY);
    constexpr float kDeadzone = 0.12f;
    if (magnitude <= kDeadzone) {
        stickX = 0.0f;
        stickY = 0.0f;
    } else {
        const float scaled = (magnitude - kDeadzone) / (1.0f - kDeadzone);
        stickX = stickX / magnitude * scaled;
        stickY = stickY / magnitude * scaled;
    }

    const WindowLayout layout = currentLayout();

    bool trigger[2] = {false, false};
    bool grip[2] = {false, false};
    readBoolAction(triggerLeft_, handLeft_, &trigger[0]);
    readBoolAction(triggerRight_, handRight_, &trigger[1]);
    readBoolAction(gripLeft_, handLeft_, &grip[0]);
    readBoolAction(gripRight_, handRight_, &grip[1]);

    if (menuOpen_.load()) {
        // 菜单打开时接管全部指针事件，避免误操作被投屏画面。
        rayHit_[0] = rayHit_[1] = false;
        if (activeHand_ >= 0) {
            emitPointer(2, lastU_, lastV_);
            activeHand_ = -1;
        }
        grabHand_ = -1;
        prevGrip_[0] = grip[0];
        prevGrip_[1] = grip[1];
        handleMenuInput(now, trigger, gazeMode, dt);
        return;
    }

    if (gazeMode) {
        // 注视操控与手柄操作互斥（与 PULSAR 四选一操控方式一致）：手柄只保留 Home 键。
        rayHit_[0] = false;
        rayHit_[1] = false;
        prevGrip_[0] = grip[0];
        prevGrip_[1] = grip[1];
        handleGazeInput(frameState, layout, dt, screenInteract);
        notifyConfigChanged();
        return;
    }

    // 非注视模式：清理注视状态并继续手柄操控（保留 headRay_ 供 HUD 菜单命中）。
    gazeHover_ = false;
    gazeDwellActive_ = false;
    gazeDwellFired_ = false;
    gazeDwellProgress_ = 0.0f;
    gazeReticleAlpha_ = 0.0f;

    float hitU[2] = {0.0f, 0.0f};
    float hitV[2] = {0.0f, 0.0f};
    for (int hand = 0; hand < 2; ++hand) {
        // 休眠沿用的合成射线只做视觉提示，不参与命中判定，避免"注视即点击"
        if (rays_[hand].stale) {
            rayHit_[hand] = false;
            continue;
        }
        const PointerRay localRay = toHeadLocalRay(rays_[hand]);
        XrVector3f localHit{};
        rayHit_[hand] = hitTest(localRay, layout, &hitU[hand], &hitV[hand], &localHit);
        if (rayHit_[hand]) hitPoints_[hand] = headLocalToWorld(localHit);
    }

    // 诊断：每 2 秒打一次命中情况（排查"射线点不到屏幕"）。
    static XrTime lastHitLog = 0;
    if (now - lastHitLog > 2'000'000'000LL) {
        lastHitLog = now;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "命中：右=%d(%.2f,%.2f) 窗口=%.2fm/%.2fm 头=(%.2f,%.2f,%.2f) "
                            "头q=(%.3f,%.3f,%.3f,%.3f) 右原点=(%.2f,%.2f,%.2f) "
                            "右方向=(%.3f,%.3f,%.3f)",
                            rayHit_[1] ? 1 : 0, hitU[1], hitV[1], layout.distance, layout.width,
                            headRay_.origin.x, headRay_.origin.y, headRay_.origin.z,
                            headOrientation_.x, headOrientation_.y, headOrientation_.z,
                            headOrientation_.w, rays_[1].origin.x, rays_[1].origin.y,
                            rays_[1].origin.z, rays_[1].direction.x, rays_[1].direction.y,
                            rays_[1].direction.z);
    }


    // 3DoF 瞄准零点自愈：手柄只有陀螺仪姿态，握姿和开机时的零点稍有偏差（或者漂移了），
    // 射线就会一直打不到屏幕、看起来"手柄失效"。这里在射线连续打空 0.6 秒后，把零点
    // 慢慢拉向当前握姿，光标自动回到屏幕中央，用户随时能重新点中界面。
    for (int hand = 0; hand < 2; ++hand) {
        if (!aimRelValid_[hand] || !aimCalibValid_[hand]) {
            aimMissSince_[hand] = 0;
            continue;
        }
        float barU = 0.0f;
        float barV = 0.0f;
        const bool onTarget = rayHit_[hand] ||
                              hitTestScreenBar(toHeadLocalRay(rays_[hand]), layout, &barU, &barV);
        if (onTarget) {
            aimMissSince_[hand] = 0;
            continue;
        }
        if (aimMissSince_[hand] == 0) {
            aimMissSince_[hand] = now;
            continue;
        }
        if (now - aimMissSince_[hand] < 600'000'000LL) continue;
        const XrQuaternionf before = aimCalib_[hand];
        aimCalib_[hand] = quatNlerp(aimCalib_[hand], aimRel_[hand], 0.08f);
        // 明显回正时打一条日志，方便实戴排查。
        if (fabsf(before.x - aimCalib_[hand].x) + fabsf(before.y - aimCalib_[hand].y) +
                    fabsf(before.z - aimCalib_[hand].z) >
            0.25f) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "手柄%d 射线长时间未命中，瞄准零点自动回正",
                                hand);
        }
    }

    // ---- 握持键：抓住窗口（转头方向拖动改变朝向/仰角，摇杆改变大小/距离）----
    for (int hand = 0; hand < 2; ++hand) {
        if (grip[hand] && !prevGrip_[hand] && grabHand_ < 0 && rays_[hand].valid &&
            !isPanoramaMode(layout.stereoMode)) {
            // 命中窗口或从窗口附近按下都可以抓取，抓取后移动更跟手。
            grabHand_ = hand;
            grabRayYaw_ = atan2f(-rays_[hand].direction.x, -rays_[hand].direction.z);
            grabRayPitch_ = asinf(std::clamp(rays_[hand].direction.y, -1.0f, 1.0f));
        }
        prevGrip_[hand] = grip[hand];
    }
    if (grabHand_ >= 0) {
        if (!grip[grabHand_]) {
            grabHand_ = -1;
        } else if (rays_[grabHand_].valid) {
            const float rayYaw =
                    atan2f(-rays_[grabHand_].direction.x, -rays_[grabHand_].direction.z);
            const float rayPitch =
                    asinf(std::clamp(rays_[grabHand_].direction.y, -1.0f, 1.0f));
            const float dYaw = rayYaw - grabRayYaw_;
            const float dPitch = rayPitch - grabRayPitch_;
            grabRayYaw_ = rayYaw;
            grabRayPitch_ = rayPitch;
            std::lock_guard<std::mutex> lock(mutex_);
            yaw_ = std::clamp(yaw_ + dYaw, -1.4f, 1.4f);
            elevation_ = std::clamp(elevation_ + dPitch, -1.05f, 1.05f);
            if (fabsf(stickX) > 0.05f) {
                widthMeters_ =
                        std::clamp(widthMeters_ * expf(stickX * dt * 1.1f), 0.5f, 4.5f);
            }
            if (fabsf(stickY) > 0.05f) {
                distanceMeters_ =
                        std::clamp(distanceMeters_ * expf(-stickY * dt * 1.4f), 0.6f, 6.0f);
            }
            configDirty_ = true;
        }
    }

    // ---- 观影模式快捷条：射线命中屏幕下方快捷条时接管扳机（优先于画面点击）----
    if (screenBarOpen_.load()) {
        int barHand = -1;
        for (int hand = 1; hand >= 0; --hand) {
            float u = 0.0f, v = 0.0f;
            if (hitTestScreenBar(toHeadLocalRay(rays_[hand]), layout, &u, &v)) {
                barHand = hand;
                barLastU_ = u;
                barLastV_ = v;
                break;
            }
        }
        for (int hand = 0; hand < 2; ++hand) {
            const bool onBar = (barHand == hand);
            if (onBar && trigger[hand] && !prevBarPressed_[hand] && barActiveHand_ < 0) {
                barActiveHand_ = hand;
                emitBarPointer(0, barLastU_, barLastV_);
            } else if (barActiveHand_ == hand) {
                if (trigger[hand]) {
                    emitBarPointer(1, barLastU_, barLastV_);
                } else {
                    emitBarPointer(2, barLastU_, barLastV_);
                    barActiveHand_ = -1;
                }
            }
            prevBarPressed_[hand] = onBar && trigger[hand];
        }
    } else if (barActiveHand_ >= 0) {
        emitBarPointer(2, barLastU_, barLastV_);
        barActiveHand_ = -1;
        prevBarPressed_[0] = prevBarPressed_[1] = false;
    }

    // ---- 扳机：投屏/影院内容的点击与拖动（与 PULSAR 触控板等效）----
    const bool pressed[2] = {trigger[0], trigger[1]};
    for (int hand = 0; hand < 2; ++hand) {
        if (pressed[hand] != prevPressed_[hand]) {
            // 诊断：扳机状态变化时记录是否命中窗口，用于排查"点不到屏幕"。
            __android_log_print(ANDROID_LOG_INFO, kTag,
                                "扳机 hand=%d 按下=%d 命中=%d u=%.3f v=%.3f 注视=%d 抓取=%d",
                                hand, pressed[hand] ? 1 : 0, rayHit_[hand] ? 1 : 0, hitU[hand],
                                hitV[hand], gazeMode ? 1 : 0, grabHand_);
        }
        if (barActiveHand_ == hand) {
            // 该手的扳机用于快捷条，不再透传给画面。
            prevPressed_[hand] = pressed[hand];
            continue;
        }
        if (pressed[hand] && !prevPressed_[hand] && activeHand_ < 0) {
            if (rayHit_[hand]) {
                activeHand_ = hand;
                lastU_ = hitU[hand];
                lastV_ = 1.0f - hitV[hand];
                emitPointer(0, lastU_, lastV_);
            }
        } else if (pressed[hand] && activeHand_ == hand) {
            if (rayHit_[hand]) {
                lastU_ = hitU[hand];
                lastV_ = 1.0f - hitV[hand];
            }
            emitPointer(1, lastU_, lastV_);
        } else if (!pressed[hand] && prevPressed_[hand] && activeHand_ == hand) {
            emitPointer(2, lastU_, lastV_);
            activeHand_ = -1;
        }
        prevPressed_[hand] = pressed[hand];
    }

    // ---- 右摇杆上下滚动（未抓取窗口时）----
    if (grabHand_ < 0 && fabsf(stickY) > 0.25f && (rayHit_[0] || rayHit_[1]) &&
        (now - lastScrollTime_) > 150'000'000LL) {
        lastScrollTime_ = now;
        emitPointer(3, 0.0f, stickY);
    }

    notifyConfigChanged();
}

void OpenXrApp::notifyConfigChanged() {
    if (!configDirty_ || !configCallback_) return;
    const XrTime now = lastFrameTime_;
    if (lastConfigNotifyTime_ != 0 && (now - lastConfigNotifyTime_) < 200'000'000LL) return;
    configDirty_ = false;
    lastConfigNotifyTime_ = now;
    float distance = 0.0f, width = 0.0f, elevationDeg = 0.0f, curvature = 0.0f;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        distance = distanceMeters_;
        width = widthMeters_;
        elevationDeg = elevation_ * 180.0f / 3.14159265358979323846f;
        curvature = curvature_;
    }
    configCallback_(distance, width, elevationDeg, curvature);
}

void OpenXrApp::renderFrame(const XrFrameState& frameState) {
    XrViewLocateInfo locateInfo{XR_TYPE_VIEW_LOCATE_INFO};
    locateInfo.next = nullptr;
    locateInfo.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    locateInfo.displayTime = frameState.predictedDisplayTime;
    locateInfo.space = localSpace_;

    XrViewState viewState{XR_TYPE_VIEW_STATE};
    viewState.next = nullptr;
    XrView views[2];
    for (auto& view : views) {
        view.type = XR_TYPE_VIEW;
        view.next = nullptr;
    }
    uint32_t viewCount = 0;
    if (XR_FAILED(xrLocateViews(session_, &locateInfo, &viewState, 2, &viewCount, views)) ||
        viewCount < 2) {
        XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
        endInfo.next = nullptr;
        endInfo.displayTime = frameState.predictedDisplayTime;
        endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
        endInfo.layerCount = 0;
        endInfo.layers = nullptr;
        xrEndFrame(session_, &endInfo);
        return;
    }

    if (recenterRequested_.exchange(false)) {
        // 让窗口正对当前头部朝向：forward = R_y(yaw) * (0,0,-1)
        XrVector3f forward;
        const XrVector3f base{0.0f, 0.0f, -1.0f};
        xrRotateVector(views[0].pose.orientation, base, &forward);
        yaw_ = atan2f(-forward.x, -forward.z);
        // 3DoF 手柄的瞄准零点也一起重置：回中后射线重新指向屏幕中央。
        aimCalibValid_[0] = false;
        aimCalibValid_[1] = false;
    }

    if (updateTextureCallback_) {
        if (updateTextureCallback_(texMatrix_)) {
            hasFrame_ = true;
        }
    }

    // HUD 菜单：每帧询问 Java 是否需要重绘并上传新像素。
    if (overlayPollCallback_) overlayPollCallback_();
    uploadPendingHud();

    WindowLayout layout = currentLayout();
    const GLuint texture = externalTexture_;
    {
        std::lock_guard<std::mutex> lock(videoMutex_);
        layout.aspect = renderer_.adjustAspect(layout.aspect);
        renderer_.setVideoParams(video_);
    }

    bool gazeMode = false;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        gazeMode = controlMode_ == CONTROL_MODE_GAZE;
    }
    // handleInput 里判定过"没有手柄"的自动降级，绘制侧要跟着走。
    gazeMode = gazeMode || autoGazeActive_;
    const bool menuOpen = menuOpen_.load();
    GazePointer gazePointer;
    if (gazeMode) {
        gazePointer.beamVisible = headRay_.valid;
        gazePointer.beamStart = gazeBeamStart_;
        gazePointer.beamEnd = gazeBeamEnd_;
        gazePointer.beamAlpha = 0.82f;
        if (menuOpen) {
            gazePointer.reticleVisible = menuGazeHover_;
            gazePointer.reticlePos = menuGazeHitPoint_;
            gazePointer.reticleAlpha = 0.95f;
            gazePointer.progress = menuGazeProgress_;
            gazePointer.beamEnd = menuGazeHitPoint_;
        } else {
            gazePointer.reticleVisible = gazeHover_ && gazeReticleAlpha_ > 0.004f;
            gazePointer.reticlePos = gazeBeamEnd_;
            gazePointer.reticleAlpha = gazeReticleAlpha_;
            gazePointer.progress = gazeDwellProgress_;
        }
    }
    const XrVector3f hudHeadPos = headRay_.valid ? headRay_.origin : views[0].pose.position;
    const XrQuaternionf hudHeadOri = headRay_.valid ? headOrientation_ : views[0].pose.orientation;
    // 屏幕固定在头显前方：窗口布局以头显为原点，渲染时把头显位姿作为父变换。
    XrPosef headPose{};
    headPose.orientation = hudHeadOri;
    headPose.position = hudHeadPos;
    const Mat4 headWorld = mat4FromPose(headPose);

    XrCompositionLayerProjectionView projectionViews[2];
    for (auto& pv : projectionViews) {
        std::memset(&pv, 0, sizeof(pv));
        pv.type = XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW;
    }

    for (int eye = 0; eye < 2; ++eye) {
        XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        acquireInfo.next = nullptr;
        uint32_t imageIndex = 0;
        if (XR_FAILED(xrAcquireSwapchainImage(swapchains_[eye], &acquireInfo, &imageIndex))) {
            continue;
        }
        // 华为 HXR 运行时按需分配 GL 纹理（首次使用对应 image 时才 genFrame），
        // 提前 xrEnumerateSwapchainImages 只会得到 image=0 的空条目。
        // 每次 acquire 后发现为 0 就重新枚举刷新，直到运行时填充真实纹理。
        if (imageIndex < swapchainImages_[eye].size() &&
            swapchainImages_[eye][imageIndex].image == 0) {
            uint32_t refreshCount = 0;
            if (XR_SUCCEEDED(xrEnumerateSwapchainImages(
                    swapchains_[eye], 0, &refreshCount, nullptr)) && refreshCount > 0) {
                std::vector<XrSwapchainImageOpenGLESKHR> refreshed(refreshCount);
                for (auto& im : refreshed) {
                    im.type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR;
                    im.next = nullptr;
                }
                if (XR_SUCCEEDED(xrEnumerateSwapchainImages(
                        swapchains_[eye], refreshCount, &refreshCount,
                        reinterpret_cast<XrSwapchainImageBaseHeader*>(refreshed.data())))) {
                    for (uint32_t i = 0;
                         i < refreshCount && i < swapchainImages_[eye].size(); ++i) {
                        if (refreshed[i].image != 0) {
                            swapchainImages_[eye][i].image = refreshed[i].image;
                        }
                    }
                }
            }
            static thread_local int refreshLogs = 0;
            if (refreshLogs++ < 6) {
                report("刷新 swapchain[" + std::to_string(eye) + "] img[" +
                       std::to_string(imageIndex) + "] tex=" +
                       std::to_string(swapchainImages_[eye][imageIndex].image));
            }
        }
        XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        waitInfo.next = nullptr;
        waitInfo.timeout = XR_INFINITE_DURATION;
        if (XR_FAILED(xrWaitSwapchainImage(swapchains_[eye], &waitInfo))) {
            XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
            releaseInfo.next = nullptr;
            xrReleaseSwapchainImage(swapchains_[eye], &releaseInfo);
            continue;
        }

        const uint32_t width = swapchainWidth_[eye];
        const uint32_t height = swapchainHeight_[eye];
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_[eye]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               swapchainImages_[eye][imageIndex].image, 0);
        {
            static thread_local int fboChecks = 0;
            if (fboChecks++ < 5) {
                const GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
                report("FBO[" + std::to_string(eye) + "] status=" + std::to_string(st) +
                       " tex=" + std::to_string(swapchainImages_[eye][imageIndex].image) +
                       (st == GL_FRAMEBUFFER_COMPLETE ? " (完整)" : " (不完整!)"));
            }
        }
        glViewport(0, 0, static_cast<GLsizei>(width), static_cast<GLsizei>(height));
        glClearColor(0.02f, 0.025f, 0.035f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

        const Mat4 view = mat4ViewFromPose(views[eye].pose);
        const Mat4 projection = mat4PerspectiveFov(views[eye].fov, 0.05f, 50.0f);
        const Mat4 viewProjection = mat4Multiply(projection, view);
        // 窗口/快捷条挂在头显前方，所以在视图矩阵后再乘头显位姿。
        const Mat4 windowViewProjection = mat4Multiply(viewProjection, headWorld);

        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDepthMask(GL_TRUE);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        if (uiMode_.load() && uiTexture_ != 0) {
            // 2D 界面虚拟大屏（原版 HGhub WebView 软件渲染帧）
            renderer_.drawUiWindow(windowViewProjection, layout, uiTexture_, hasFrame_);
        } else if (isPanoramaMode(layout.stereoMode)) {
            renderer_.drawPanorama(viewProjection, layout, eye, texture, texMatrix_, hasFrame_);
        } else {
            renderer_.drawWindow(windowViewProjection, layout, eye, texture, texMatrix_, hasFrame_);
        }
        // 观影模式：贴在屏幕下边缘的快捷操作条（拉近/拉远/缩放/回中/播放/菜单）。
        if (!menuOpen && screenBarOpen_.load() && barTexture_ != 0 &&
            !isPanoramaMode(layout.stereoMode)) {
            renderer_.drawScreenBar(windowViewProjection, layout,
                                    screenBarLayout(layout, screenBarAspect_.load()), barTexture_);
        }
        // 头前 VR 设置菜单（双眼共用同一平面与纹理）。
        if (menuOpen && menuTexture_ != 0) {
            renderer_.drawHud(viewProjection, hudHeadPos, hudHeadOri, kMenuPlane,
                              menuTexture_, 1.0f);
        }
        if (gazeMode) {
            renderer_.drawGazePointer(view, projection, gazePointer);
        } else {
            renderer_.drawRays(viewProjection, rays_, rayHit_, hitPoints_);
        }
        glDisable(GL_DEPTH_TEST);

        XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
        releaseInfo.next = nullptr;
        xrReleaseSwapchainImage(swapchains_[eye], &releaseInfo);

        projectionViews[eye].pose = views[eye].pose;
        projectionViews[eye].fov = views[eye].fov;
        projectionViews[eye].subImage.swapchain = swapchains_[eye];
        projectionViews[eye].subImage.imageRect.offset.x = 0;
        projectionViews[eye].subImage.imageRect.offset.y = 0;
        projectionViews[eye].subImage.imageRect.extent.width = static_cast<int32_t>(width);
        projectionViews[eye].subImage.imageRect.extent.height = static_cast<int32_t>(height);
        projectionViews[eye].subImage.imageArrayIndex = 0;
    }

    XrCompositionLayerProjection projectionLayer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    projectionLayer.next = nullptr;
    projectionLayer.layerFlags = 0;
    projectionLayer.space = localSpace_;
    projectionLayer.viewCount = 2;
    projectionLayer.views = projectionViews;

    const XrCompositionLayerBaseHeader* layers[1] = {
        reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projectionLayer)};

    XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
    endInfo.next = nullptr;
    endInfo.displayTime = frameState.predictedDisplayTime;
    endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    endInfo.layerCount = 1;
    endInfo.layers = layers;
    const XrResult endResult = xrEndFrame(session_, &endInfo);
    if (XR_FAILED(endResult)) {
        report("xrEndFrame 失败: " + xrResultName(endResult));
    }
}

void OpenXrApp::run(ANativeWindow* window) {
    if (!initXr() || !initGraphics(window) || !initSession() || !initActions() ||
        !initTexture()) {
        destroy();
        return;
    }

    // 此时渲染线程的 EGL 上下文已 current：通知 Java 侧用该纹理号创建 SurfaceTexture。
    if (textureReadyCallback_) {
        textureReadyCallback_(static_cast<int>(externalTexture_));
    }

    report("进入渲染循环");
    int beginFrameFailures = 0;
    while (!exitRequested_ && !stopRequested_.load()) {
        pollEvents();
        if (!sessionRunning_ || !swapchainsReady_) {
            usleep(5 * 1000);
            continue;
        }

        XrFrameState frameState{XR_TYPE_FRAME_STATE};
        frameState.next = nullptr;
        XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
        waitInfo.next = nullptr;
        const XrResult waitResult = xrWaitFrame(session_, &waitInfo, &frameState);
        if (XR_FAILED(waitResult)) {
            report("xrWaitFrame 失败: " + xrResultName(waitResult));
            break;
        }
        XrFrameBeginInfo frameBeginInfo{XR_TYPE_FRAME_BEGIN_INFO};
        frameBeginInfo.next = nullptr;
        const XrResult beginResult = xrBeginFrame(session_, &frameBeginInfo);
        if (XR_FAILED(beginResult)) {
            if (beginFrameFailures == 1 || beginFrameFailures % 60 == 0) {
                report("xrBeginFrame 失败(第" + std::to_string(beginFrameFailures) +
                       "次): " + xrResultName(beginResult));
            }
            // 华为 HXR 运行时在 xrBeginSession 后需要等 VISIBLE/FOCUSED 事件异步到达
            // 才接受 xrBeginFrame；过早调用返回 XR_ERROR_VALIDATION_FAILURE(-1)。
            // 属于时序问题而非致命错误：跳过本帧，下一轮 pollEvents 处理状态事件后重试。
            if (++beginFrameFailures > 600) {
                report("xrBeginFrame 连续失败过多，退出渲染循环: " + xrResultName(beginResult));
                break;
            }
            usleep(5 * 1000);
            continue;
        }
        beginFrameFailures = 0;

        handleInput(frameState);

        if (frameState.shouldRender) {
            renderFrame(frameState);
        } else {
            XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
            endInfo.next = nullptr;
            endInfo.displayTime = frameState.predictedDisplayTime;
            endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
            endInfo.layerCount = 0;
            endInfo.layers = nullptr;
            xrEndFrame(session_, &endInfo);
        }
    }

    if (sessionRunning_) {
        xrEndSession(session_);
        sessionRunning_ = false;
    }
    destroy();
}

void OpenXrApp::destroy() {
    if (eglContext_ != EGL_NO_CONTEXT) {
        if (externalTexture_ != 0) {
            glDeleteTextures(1, &externalTexture_);
        }
        if (menuTexture_ != 0) {
            glDeleteTextures(1, &menuTexture_);
        }
        if (uiTexture_ != 0) {
            glDeleteTextures(1, &uiTexture_);
        }
        if (barTexture_ != 0) {
            glDeleteTextures(1, &barTexture_);
        }
        renderer_.shutdown();
        for (int eye = 0; eye < 2; ++eye) {
            if (fbo_[eye] != 0) glDeleteFramebuffers(1, &fbo_[eye]);
            if (depthRbo_[eye] != 0) glDeleteRenderbuffers(1, &depthRbo_[eye]);
            fbo_[eye] = 0;
            depthRbo_[eye] = 0;
        }
    }
    externalTexture_ = 0;
    menuTexture_ = 0;
    uiTexture_ = 0;
    barTexture_ = 0;
    for (int eye = 0; eye < 2; ++eye) {
        if (swapchains_[eye] != XR_NULL_HANDLE && session_ != XR_NULL_HANDLE) {
            xrDestroySwapchain(swapchains_[eye]);
        }
        swapchains_[eye] = XR_NULL_HANDLE;
        swapchainImages_[eye].clear();
    }
    for (int hand = 0; hand < 2; ++hand) {
        if (aimSpace_[hand] != XR_NULL_HANDLE && session_ != XR_NULL_HANDLE) {
            xrDestroySpace(aimSpace_[hand]);
        }
        aimSpace_[hand] = XR_NULL_HANDLE;
    }
    if (localSpace_ != XR_NULL_HANDLE && session_ != XR_NULL_HANDLE) {
        xrDestroySpace(localSpace_);
    }
    localSpace_ = XR_NULL_HANDLE;
    if (viewSpace_ != XR_NULL_HANDLE && session_ != XR_NULL_HANDLE) {
        xrDestroySpace(viewSpace_);
    }
    viewSpace_ = XR_NULL_HANDLE;
    if (actionSet_ != XR_NULL_HANDLE && instance_ != XR_NULL_HANDLE) {
        xrDestroyActionSet(actionSet_);
    }
    actionSet_ = XR_NULL_HANDLE;
    if (session_ != XR_NULL_HANDLE) {
        xrDestroySession(session_);
        session_ = XR_NULL_HANDLE;
    }
    if (eglDisplay_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(eglDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (eglSurface_ != EGL_NO_SURFACE) eglDestroySurface(eglDisplay_, eglSurface_);
        if (eglContext_ != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay_, eglContext_);
        eglTerminate(eglDisplay_);
    }
    eglSurface_ = EGL_NO_SURFACE;
    eglContext_ = EGL_NO_CONTEXT;
    eglDisplay_ = EGL_NO_DISPLAY;
    if (instance_ != XR_NULL_HANDLE) {
        xrDestroyInstance(instance_);
        instance_ = XR_NULL_HANDLE;
    }
}
