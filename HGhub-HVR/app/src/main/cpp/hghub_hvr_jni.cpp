#include <jni.h>

#include <android/log.h>
#include <android/bitmap.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <thread>
#include <vector>

#include "openxr_app.h"

namespace {
constexpr const char* kTag = "HGhubHvrJni";

JavaVM* gVm = nullptr;
jclass gCastNativeClass = nullptr;
jmethodID gOnTextureReady = nullptr;
jmethodID gOnPointerEvent = nullptr;
jmethodID gOnStatus = nullptr;
jmethodID gUpdateTexture = nullptr;
jmethodID gOnWindowParams = nullptr;
jmethodID gOnControlModeChanged = nullptr;
jmethodID gOnOverlayPoll = nullptr;
jmethodID gOnMenuPointer = nullptr;
jmethodID gOnMenuStateChanged = nullptr;
jmethodID gOnBarPointer = nullptr;
jfloatArray gTexMatrixArray = nullptr;
jobject gActivity = nullptr;

std::unique_ptr<OpenXrApp> gApp;
std::thread gRenderThread;
std::atomic<bool> gThreadRunning{false};

// 渲染线程是原生线程，需要先附加到 JVM 才能回调 Java。
JNIEnv* attachEnv() {
    if (gVm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    const jint status = gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
#if defined(__ANDROID__)
        if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
#else
        if (gVm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return nullptr;
#endif
    } else if (status != JNI_OK) {
        return nullptr;
    }
    return env;
}

void clearCallbacks(JNIEnv* env) {
    if (env == nullptr) return;
    if (gCastNativeClass != nullptr) env->DeleteGlobalRef(gCastNativeClass);
    if (gTexMatrixArray != nullptr) env->DeleteGlobalRef(gTexMatrixArray);
    if (gActivity != nullptr) env->DeleteGlobalRef(gActivity);
    gCastNativeClass = nullptr;
    gTexMatrixArray = nullptr;
    gActivity = nullptr;
    gOnTextureReady = nullptr;
    gOnPointerEvent = nullptr;
    gOnStatus = nullptr;
    gUpdateTexture = nullptr;
    gOnWindowParams = nullptr;
    gOnControlModeChanged = nullptr;
    gOnOverlayPoll = nullptr;
    gOnMenuPointer = nullptr;
    gOnMenuStateChanged = nullptr;
    gOnBarPointer = nullptr;
}

// Java Bitmap.getPixels() 返回 0xAARRGGBB，转成 OpenGL 所需的 RGBA8 字节流。
std::vector<uint8_t> argbToRgba(JNIEnv* env, jintArray pixels, jint width, jint height) {
    std::vector<uint8_t> rgba(static_cast<size_t>(width) * height * 4);
    if (pixels == nullptr) return rgba;
    std::vector<jint> argb(static_cast<size_t>(width) * height);
    env->GetIntArrayRegion(pixels, 0, static_cast<jsize>(argb.size()), argb.data());
    for (size_t i = 0; i < argb.size(); ++i) {
        const uint32_t p = static_cast<uint32_t>(argb[i]);
        rgba[i * 4 + 0] = static_cast<uint8_t>((p >> 16) & 0xff);
        rgba[i * 4 + 1] = static_cast<uint8_t>((p >> 8) & 0xff);
        rgba[i * 4 + 2] = static_cast<uint8_t>(p & 0xff);
        rgba[i * 4 + 3] = static_cast<uint8_t>((p >> 24) & 0xff);
    }
    return rgba;
}

// 高频路径（页面视频连续取帧，约 30fps）：Bitmap 的 ARGB_8888 内存在小端下就是 BGRA 字节序，
// 直接整块复制即可交给 GL_BGRA 上传，省掉逐像素转换（实测上传耗时 22ms → 3ms）。
void argbToBgraInto(JNIEnv* env, jintArray pixels, jint width, jint height,
                    std::vector<uint8_t>& bgra) {
    const size_t bytes = static_cast<size_t>(width) * height * 4;
    bgra.resize(bytes);
    if (pixels == nullptr) return;
    auto* src = static_cast<jint*>(env->GetPrimitiveArrayCritical(pixels, nullptr));
    if (src == nullptr) return;
    std::memcpy(bgra.data(), src, bytes);
    env->ReleasePrimitiveArrayCritical(pixels, src, JNI_ABORT);
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeStart(JNIEnv* env, jclass clazz, jobject surface,
                                           jint width, jint height, jobject activity) {
    if (gThreadRunning.load()) return;
    if (surface == nullptr || activity == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeStart: surface/activity 为空");
        return;
    }
    gActivity = env->NewGlobalRef(activity);

    gCastNativeClass = static_cast<jclass>(env->NewGlobalRef(clazz));
    gOnTextureReady = env->GetStaticMethodID(clazz, "onOesTextureReady", "(I)V");
    gOnPointerEvent = env->GetStaticMethodID(clazz, "onPointerEvent", "(IFF)V");
    gOnStatus = env->GetStaticMethodID(clazz, "onStatus", "(Ljava/lang/String;)V");
    gUpdateTexture = env->GetStaticMethodID(clazz, "updateCastTexture", "()Z");
    gOnWindowParams = env->GetStaticMethodID(clazz, "onWindowParamsChanged", "(FFFF)V");
    gOnControlModeChanged = env->GetStaticMethodID(clazz, "onControlModeChanged", "(I)V");
    gOnOverlayPoll = env->GetStaticMethodID(clazz, "onOverlayPoll", "()V");
    gOnMenuPointer = env->GetStaticMethodID(clazz, "onMenuPointer", "(IFF)V");
    gOnMenuStateChanged = env->GetStaticMethodID(clazz, "onMenuStateChanged", "(Z)V");
    gOnBarPointer = env->GetStaticMethodID(clazz, "onBarPointer", "(IFF)V");
    const jfieldID matrixField = env->GetStaticFieldID(clazz, "TEX_MATRIX", "[F");
    if (gOnTextureReady == nullptr || gOnPointerEvent == nullptr || gOnStatus == nullptr ||
        gUpdateTexture == nullptr || gOnWindowParams == nullptr ||
        gOnControlModeChanged == nullptr || gOnOverlayPoll == nullptr ||
        gOnMenuPointer == nullptr || gOnMenuStateChanged == nullptr ||
        gOnBarPointer == nullptr || matrixField == nullptr) {
        env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, kTag, "CastNative 方法签名不匹配");
        clearCallbacks(env);
        return;
    }
    jfloatArray localMatrix = static_cast<jfloatArray>(env->GetStaticObjectField(clazz, matrixField));
    gTexMatrixArray = static_cast<jfloatArray>(env->NewGlobalRef(localMatrix));
    if (localMatrix != nullptr) env->DeleteLocalRef(localMatrix);

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeStart: 无法取得 ANativeWindow");
        clearCallbacks(env);
        return;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "nativeStart: surface %dx%d", width, height);

    gApp = std::make_unique<OpenXrApp>();
    gApp->setAndroidContext(gVm, gActivity);
    gApp->setWindowLayout(2.0f, 1.6f);
    gApp->setConfigCallback([](float distance, float width, float elevationDeg, float curvature) {
        JNIEnv* e = attachEnv();
        if (e == nullptr || gCastNativeClass == nullptr || gOnWindowParams == nullptr) return;
        e->CallStaticVoidMethod(gCastNativeClass, gOnWindowParams, distance, width, elevationDeg,
                                curvature);
        if (e->ExceptionCheck()) e->ExceptionClear();
    });
    gApp->setControlModeCallback([](int mode) {
        JNIEnv* e = attachEnv();
        if (e == nullptr || gCastNativeClass == nullptr || gOnControlModeChanged == nullptr) return;
        e->CallStaticVoidMethod(gCastNativeClass, gOnControlModeChanged, mode);
        if (e->ExceptionCheck()) e->ExceptionClear();
    });
    gApp->setOverlayCallbacks(
        []() {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr || gOnOverlayPoll == nullptr) return;
            e->CallStaticVoidMethod(gCastNativeClass, gOnOverlayPoll);
            if (e->ExceptionCheck()) e->ExceptionClear();
        },
        [](int action, float u, float v) {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr || gOnMenuPointer == nullptr) return;
            e->CallStaticVoidMethod(gCastNativeClass, gOnMenuPointer, action, u, v);
            if (e->ExceptionCheck()) e->ExceptionClear();
        },
        [](bool open) {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr || gOnMenuStateChanged == nullptr) return;
            e->CallStaticVoidMethod(gCastNativeClass, gOnMenuStateChanged, open ? JNI_TRUE : JNI_FALSE);
            if (e->ExceptionCheck()) e->ExceptionClear();
        });
    gApp->setScreenBarCallback([](int action, float u, float v) {
        JNIEnv* e = attachEnv();
        if (e == nullptr || gCastNativeClass == nullptr || gOnBarPointer == nullptr) return;
        e->CallStaticVoidMethod(gCastNativeClass, gOnBarPointer, action, u, v);
        if (e->ExceptionCheck()) e->ExceptionClear();
    });
    gApp->setCallbacks(
        [](int action, float u, float v) {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr) return;
            e->CallStaticVoidMethod(gCastNativeClass, gOnPointerEvent, action, u, v);
            if (e->ExceptionCheck()) e->ExceptionClear();
        },
        [](int textureId) {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr) return;
            e->CallStaticVoidMethod(gCastNativeClass, gOnTextureReady, textureId);
            if (e->ExceptionCheck()) e->ExceptionClear();
        },
        [](float matrix[16]) -> bool {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr || gUpdateTexture == nullptr) return false;
            const jboolean fresh = e->CallStaticBooleanMethod(gCastNativeClass, gUpdateTexture);
            if (e->ExceptionCheck()) {
                e->ExceptionClear();
                return false;
            }
            if (fresh == JNI_TRUE && gTexMatrixArray != nullptr) {
                e->GetFloatArrayRegion(gTexMatrixArray, 0, 16, matrix);
                if (e->ExceptionCheck()) {
                    e->ExceptionClear();
                    return false;
                }
                return true;
            }
            return false;
        },
        [](const std::string& message) {
            JNIEnv* e = attachEnv();
            if (e == nullptr || gCastNativeClass == nullptr) return;
            jstring jmsg = e->NewStringUTF(message.c_str());
            if (jmsg == nullptr) {
                e->ExceptionClear();
                return;
            }
            e->CallStaticVoidMethod(gCastNativeClass, gOnStatus, jmsg);
            if (e->ExceptionCheck()) e->ExceptionClear();
            e->DeleteLocalRef(jmsg);
        });

    gThreadRunning.store(true);
    OpenXrApp* app = gApp.get();
    gRenderThread = std::thread([app, window]() {
        JNIEnv* threadEnv = attachEnv();
        (void)threadEnv;
        app->run(window);
        ANativeWindow_release(window);
        if (gVm != nullptr) {
            // 线程即将退出，避免 JVM 悬挂线程引用。
            gVm->DetachCurrentThread();
        }
        gThreadRunning.store(false);
    });
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeStop(JNIEnv* env, jclass) {
    if (gApp) gApp->requestStop();
    if (gRenderThread.joinable()) gRenderThread.join();
    gApp.reset();
    clearCallbacks(env);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetSourceSize(JNIEnv*, jclass, jint width, jint height) {
    if (gApp) gApp->setSourceSize(width, height);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetWindowLayout(JNIEnv*, jclass, jfloat distanceMeters,
                                                     jfloat widthMeters) {
    if (gApp) gApp->setWindowLayout(distanceMeters, widthMeters);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetWindowParams(JNIEnv*, jclass, jfloat distanceMeters,
                                                    jfloat widthMeters, jfloat elevationDeg,
                                                    jfloat curvature) {
    if (gApp) gApp->setWindowParams(distanceMeters, widthMeters, elevationDeg, curvature);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetStereoMode(JNIEnv*, jclass, jint mode) {
    if (gApp) gApp->setStereoMode(mode);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetControlMode(JNIEnv*, jclass, jint mode) {
    if (gApp) gApp->setControlMode(mode);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetScreenInteract(JNIEnv*, jclass, jboolean enabled) {
    if (gApp) gApp->setScreenInteract(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeRecenter(JNIEnv*, jclass) {
    if (gApp) gApp->requestRecenter();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetVideoParams(
        JNIEnv*, jclass, jboolean swapEyes, jboolean flipH, jboolean flipV, jint rotateQ,
        jboolean crop169, jfloat brightness, jfloat contrast, jfloat saturation,
        jfloat colorTemp) {
    if (!gApp) return;
    VideoParams p;
    p.swapEyes = swapEyes == JNI_TRUE;
    p.flipH = flipH == JNI_TRUE;
    p.flipV = flipV == JNI_TRUE;
    p.rotateQ = rotateQ & 3;
    p.crop169 = crop169 == JNI_TRUE;
    p.brightness = brightness;
    p.contrast = contrast;
    p.saturation = saturation;
    p.colorTemp = colorTemp;
    gApp->setVideoParams(p);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetMenuOpen(JNIEnv*, jclass, jboolean open) {
    if (gApp) gApp->setMenuOpen(open == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetMenuPixels(JNIEnv* env, jclass, jint width, jint height,
                                                   jintArray pixels) {
    if (!gApp || env->ExceptionCheck()) return;
    const auto rgba = argbToRgba(env, pixels, width, height);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    gApp->setHudPixels(width, height, rgba.data());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetScreenBarOpen(JNIEnv*, jclass, jboolean open) {
    if (gApp) gApp->setScreenBarOpen(open == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetScreenBarPixels(JNIEnv* env, jclass, jint width,
                                                       jint height, jintArray pixels) {
    if (!gApp || env->ExceptionCheck()) return;
    const auto rgba = argbToRgba(env, pixels, width, height);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    gApp->setScreenBarPixels(width, height, rgba.data());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetUiMode(JNIEnv*, jclass, jboolean enabled) {
    if (gApp) gApp->setUiMode(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetUiBitmap(JNIEnv* env, jclass, jobject bitmap) {
    if (!gApp || bitmap == nullptr) return;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        return;
    }
    const auto* src = static_cast<const uint8_t*>(pixels);
    if (info.stride == info.width * 4) {
        gApp->setUiPixelsBgra(static_cast<int>(info.width), static_cast<int>(info.height), src);
    } else {
        // 行跨度不等于紧凑宽度时按行复制，保证上传的纹理不错行。
        static thread_local std::vector<uint8_t> packed;
        const size_t row = static_cast<size_t>(info.width) * 4;
        packed.resize(row * info.height);
        for (uint32_t y = 0; y < info.height; ++y) {
            std::memcpy(packed.data() + row * y, src + static_cast<size_t>(info.stride) * y, row);
        }
        gApp->setUiPixelsBgra(static_cast<int>(info.width), static_cast<int>(info.height),
                              packed.data());
    }
    AndroidBitmap_unlockPixels(env, bitmap);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_hghub_hvr_CastNative_nativeSetUiPixels(JNIEnv* env, jclass, jint width, jint height,
                                                 jintArray pixels) {
    if (!gApp || env->ExceptionCheck()) return;
    static thread_local std::vector<uint8_t> bgra;
    argbToBgraInto(env, pixels, width, height, bgra);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    gApp->setUiPixelsBgra(width, height, bgra.data());
}
