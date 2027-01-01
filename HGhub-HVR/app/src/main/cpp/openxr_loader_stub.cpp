// OpenXR loader 占位实现（仅在缺少 libxr_loader.so 时参与链接）。
//
// 本工程真正运行需要 HUAWEI VR SDK 3.5 For OpenXR 附带的 libxr_loader.so；
// 该库随 SDK 分发、不随本仓库提供。为了在没有 SDK 的环境里也能产出可安装的 APK，
// CMake 在找不到 libxr_loader.so 时改为编译本文件：所有入口统一返回
// XR_ERROR_RUNTIME_UNAVAILABLE，App 启动后会在屏幕与 logcat 上给出
// “OpenXR 运行时不可用”的提示，而不是崩溃。
//
// 把 sdkDemo/HVRSDK_XrDemo/jni/<abi>/libxr_loader.so 放进
// app/src/main/jniLibs/<abi>/ 之后，CMake 会自动改用真实 loader，本文件不再参与编译。

#define XR_USE_PLATFORM_ANDROID 1
#define XR_USE_GRAPHICS_API_OPENGL_ES 1
#include <jni.h>
#include <EGL/egl.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#define HVR_STUB_LOADER 1

namespace {
constexpr XrResult kUnavailable = XR_ERROR_RUNTIME_UNAVAILABLE;
}

extern "C" {

XrResult xrEnumerateInstanceExtensionProperties(const char* layerName,
                                               uint32_t propertyCapacityInput,
                                               uint32_t* propertyCountOutput,
                                               XrExtensionProperties* properties) {
    (void)layerName;
    (void)propertyCapacityInput;
    (void)properties;
    if (propertyCountOutput != nullptr) *propertyCountOutput = 0;
    return kUnavailable;
}

XrResult xrCreateInstance(const XrInstanceCreateInfo* createInfo, XrInstance* instance) {
    (void)createInfo;
    if (instance != nullptr) *instance = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrDestroyInstance(XrInstance instance) {
    (void)instance;
    return kUnavailable;
}

XrResult xrGetInstanceProcAddr(XrInstance instance, const char* name,
                               PFN_xrVoidFunction* function) {
    (void)instance;
    (void)name;
    if (function != nullptr) *function = nullptr;
    return kUnavailable;
}

XrResult xrGetSystem(XrInstance instance, const XrSystemGetInfo* getInfo, XrSystemId* systemId) {
    (void)instance;
    (void)getInfo;
    if (systemId != nullptr) *systemId = XR_NULL_SYSTEM_ID;
    return kUnavailable;
}

XrResult xrGetOpenGLESGraphicsRequirementsKHR(XrInstance instance, XrSystemId systemId,
                                              XrGraphicsRequirementsOpenGLESKHR* requirements) {
    (void)instance;
    (void)systemId;
    (void)requirements;
    return kUnavailable;
}

XrResult xrEnumerateViewConfigurationViews(XrInstance instance, XrSystemId systemId,
                                           XrViewConfigurationType viewConfigurationType,
                                           uint32_t viewCapacityInput, uint32_t* viewCountOutput,
                                           XrViewConfigurationView* views) {
    (void)instance;
    (void)systemId;
    (void)viewConfigurationType;
    (void)viewCapacityInput;
    (void)views;
    if (viewCountOutput != nullptr) *viewCountOutput = 0;
    return kUnavailable;
}

XrResult xrCreateSession(XrInstance instance, const XrSessionCreateInfo* createInfo,
                         XrSession* session) {
    (void)instance;
    (void)createInfo;
    if (session != nullptr) *session = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrDestroySession(XrSession session) {
    (void)session;
    return kUnavailable;
}

XrResult xrBeginSession(XrSession session, const XrSessionBeginInfo* beginInfo) {
    (void)session;
    (void)beginInfo;
    return kUnavailable;
}

XrResult xrEndSession(XrSession session) {
    (void)session;
    return kUnavailable;
}

XrResult xrCreateReferenceSpace(XrSession session, const XrReferenceSpaceCreateInfo* createInfo,
                                XrSpace* space) {
    (void)session;
    (void)createInfo;
    if (space != nullptr) *space = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrDestroySpace(XrSpace space) {
    (void)space;
    return kUnavailable;
}

XrResult xrCreateActionSet(XrInstance instance, const XrActionSetCreateInfo* createInfo,
                           XrActionSet* actionSet) {
    (void)instance;
    (void)createInfo;
    if (actionSet != nullptr) *actionSet = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrDestroyActionSet(XrActionSet actionSet) {
    (void)actionSet;
    return kUnavailable;
}

XrResult xrCreateAction(XrActionSet actionSet, const XrActionCreateInfo* createInfo,
                        XrAction* action) {
    (void)actionSet;
    (void)createInfo;
    if (action != nullptr) *action = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrCreateActionSpace(XrSession session, const XrActionSpaceCreateInfo* createInfo,
                             XrSpace* space) {
    (void)session;
    (void)createInfo;
    if (space != nullptr) *space = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrStringToPath(XrInstance instance, const char* pathString, XrPath* path) {
    (void)instance;
    (void)pathString;
    if (path != nullptr) *path = XR_NULL_PATH;
    return kUnavailable;
}

XrResult xrSuggestInteractionProfileBindings(
        XrInstance instance, const XrInteractionProfileSuggestedBinding* suggestedBindings) {
    (void)instance;
    (void)suggestedBindings;
    return kUnavailable;
}

XrResult xrAttachSessionActionSets(XrSession session,
                                   const XrSessionActionSetsAttachInfo* attachInfo) {
    (void)session;
    (void)attachInfo;
    return kUnavailable;
}

XrResult xrSyncActions(XrSession session, const XrActionsSyncInfo* syncInfo) {
    (void)session;
    (void)syncInfo;
    return kUnavailable;
}

XrResult xrGetActionStateBoolean(XrSession session, const XrActionStateGetInfo* getInfo,
                                 XrActionStateBoolean* state) {
    (void)session;
    (void)getInfo;
    (void)state;
    return kUnavailable;
}

XrResult xrGetActionStateFloat(XrSession session, const XrActionStateGetInfo* getInfo,
                               XrActionStateFloat* state) {
    (void)session;
    (void)getInfo;
    (void)state;
    return kUnavailable;
}

XrResult xrGetActionStatePose(XrSession session, const XrActionStateGetInfo* getInfo,
                              XrActionStatePose* state) {
    (void)session;
    (void)getInfo;
    (void)state;
    return kUnavailable;
}

XrResult xrLocateSpace(XrSpace space, XrSpace baseSpace, XrTime time, XrSpaceLocation* location) {
    (void)space;
    (void)baseSpace;
    (void)time;
    (void)location;
    return kUnavailable;
}

XrResult xrLocateViews(XrSession session, const XrViewLocateInfo* viewLocateInfo,
                       XrViewState* viewState, uint32_t viewCapacityInput,
                       uint32_t* viewCountOutput, XrView* views) {
    (void)session;
    (void)viewLocateInfo;
    (void)viewState;
    (void)viewCapacityInput;
    (void)views;
    if (viewCountOutput != nullptr) *viewCountOutput = 0;
    return kUnavailable;
}

XrResult xrPollEvent(XrInstance instance, XrEventDataBuffer* eventData) {
    (void)instance;
    (void)eventData;
    return kUnavailable;
}

XrResult xrWaitFrame(XrSession session, const XrFrameWaitInfo* frameWaitInfo,
                     XrFrameState* frameState) {
    (void)session;
    (void)frameWaitInfo;
    (void)frameState;
    return kUnavailable;
}

XrResult xrBeginFrame(XrSession session, const XrFrameBeginInfo* frameBeginInfo) {
    (void)session;
    (void)frameBeginInfo;
    return kUnavailable;
}

XrResult xrEndFrame(XrSession session, const XrFrameEndInfo* frameEndInfo) {
    (void)session;
    (void)frameEndInfo;
    return kUnavailable;
}

XrResult xrCreateSwapchain(XrSession session, const XrSwapchainCreateInfo* createInfo,
                           XrSwapchain* swapchain) {
    (void)session;
    (void)createInfo;
    if (swapchain != nullptr) *swapchain = XR_NULL_HANDLE;
    return kUnavailable;
}

XrResult xrDestroySwapchain(XrSwapchain swapchain) {
    (void)swapchain;
    return kUnavailable;
}

XrResult xrEnumerateSwapchainFormats(XrSession session, uint32_t formatCapacityInput,
                                     uint32_t* formatCountOutput, int64_t* formats) {
    (void)session;
    (void)formatCapacityInput;
    (void)formats;
    if (formatCountOutput != nullptr) *formatCountOutput = 0;
    return kUnavailable;
}

XrResult xrEnumerateSwapchainImages(XrSwapchain swapchain, uint32_t imageCapacityInput,
                                    uint32_t* imageCountOutput,
                                    XrSwapchainImageBaseHeader* images) {
    (void)swapchain;
    (void)imageCapacityInput;
    (void)images;
    if (imageCountOutput != nullptr) *imageCountOutput = 0;
    return kUnavailable;
}

XrResult xrAcquireSwapchainImage(XrSwapchain swapchain,
                                 const XrSwapchainImageAcquireInfo* acquireInfo, uint32_t* index) {
    (void)swapchain;
    (void)acquireInfo;
    if (index != nullptr) *index = 0;
    return kUnavailable;
}

XrResult xrWaitSwapchainImage(XrSwapchain swapchain, const XrSwapchainImageWaitInfo* waitInfo) {
    (void)swapchain;
    (void)waitInfo;
    return kUnavailable;
}

XrResult xrReleaseSwapchainImage(XrSwapchain swapchain,
                                 const XrSwapchainImageReleaseInfo* releaseInfo) {
    (void)swapchain;
    (void)releaseInfo;
    return kUnavailable;
}

}  // extern "C"
