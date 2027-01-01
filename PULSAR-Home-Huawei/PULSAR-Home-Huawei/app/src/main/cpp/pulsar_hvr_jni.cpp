#include <jni.h>

#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <atomic>
#include <memory>
#include <thread>

#include "openxr_app.h"

namespace {
constexpr const char* kTag = "PulsarHvrJni";

JavaVM* gVm = nullptr;
jclass gCastNativeClass = nullptr;
jmethodID gOnTextureReady = nullptr;
jmethodID gOnPointerEvent = nullptr;
jmethodID gOnStatus = nullptr;
jmethodID gUpdateTexture = nullptr;
jmethodID gOnWindowParams = nullptr;
jmethodID gOnControlModeChanged = nullptr;
jmethodID gOnRotateChanged = nullptr;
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
    gOnRotateChanged = nullptr;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeStart(JNIEnv* env, jclass clazz, jobject surface,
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
    gOnRotateChanged = env->GetStaticMethodID(clazz, "onRotateChanged", "(I)V");
    const jfieldID matrixField = env->GetStaticFieldID(clazz, "TEX_MATRIX", "[F");
    if (gOnTextureReady == nullptr || gOnPointerEvent == nullptr || gOnStatus == nullptr ||
        gUpdateTexture == nullptr || gOnWindowParams == nullptr ||
        gOnControlModeChanged == nullptr || gOnRotateChanged == nullptr || matrixField == nullptr) {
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

    // 取 AssetManager 供 2D 转 3D 深度模型读取（assets/models/depth_da2s.mnn）。
    AAssetManager* assetManager = nullptr;
    {
        jclass activityCls = env->GetObjectClass(activity);
        if (activityCls != nullptr) {
            jmethodID getAssets = env->GetMethodID(activityCls, "getAssets",
                                                   "()Landroid/content/res/AssetManager;");
            if (getAssets != nullptr) {
                jobject am = env->CallObjectMethod(activity, getAssets);
                if (am != nullptr && !env->ExceptionCheck()) {
                    assetManager = AAssetManager_fromJava(env, am);
                    env->DeleteLocalRef(am);
                } else {
                    env->ExceptionClear();
                }
            }
            env->DeleteLocalRef(activityCls);
        }
    }

    gApp = std::make_unique<OpenXrApp>();
    gApp->setAndroidContext(gVm, gActivity);
    gApp->setAssetManager(assetManager);
    gApp->setWindowLayout(3.0f, 1.6f);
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
    gApp->setRotateCallback([](int q) {
        JNIEnv* e = attachEnv();
        if (e == nullptr || gCastNativeClass == nullptr || gOnRotateChanged == nullptr) return;
        e->CallStaticVoidMethod(gCastNativeClass, gOnRotateChanged, q);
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
Java_dev_pulsar_home_huawei_CastNative_nativeStop(JNIEnv* env, jclass) {
    if (gApp) gApp->requestStop();
    if (gRenderThread.joinable()) gRenderThread.join();
    gApp.reset();
    clearCallbacks(env);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetSourceSize(JNIEnv*, jclass, jint width, jint height) {
    if (gApp) gApp->setSourceSize(width, height);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetWindowLayout(JNIEnv*, jclass, jfloat distanceMeters,
                                                     jfloat widthMeters) {
    if (gApp) gApp->setWindowLayout(distanceMeters, widthMeters);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetWindowParams(JNIEnv*, jclass, jfloat distanceMeters,
                                                    jfloat widthMeters, jfloat elevationDeg,
                                                    jfloat curvature) {
    if (gApp) gApp->setWindowParams(distanceMeters, widthMeters, elevationDeg, curvature);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetStereoMode(JNIEnv*, jclass, jint mode) {
    if (gApp) gApp->setStereoMode(mode);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetControlMode(JNIEnv*, jclass, jint mode) {
    if (gApp) gApp->setControlMode(mode);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetScreenInteract(JNIEnv*, jclass, jboolean enabled) {
    if (gApp) gApp->setScreenInteract(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetDepth3d(JNIEnv*, jclass, jboolean enabled,
                                                        jfloat strength) {
    if (gApp) gApp->setDepth3d(enabled == JNI_TRUE, strength);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeSetVideoParams(
        JNIEnv*, jclass, jboolean swapEyes, jboolean flipH, jboolean flipV, jint rotateQ,
        jboolean crop169, jfloat brightness, jfloat contrast, jfloat saturation,
        jfloat colorTemp, jfloat depthConvergence) {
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
    p.depthConvergence = depthConvergence;
    gApp->setVideoParams(p);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_huawei_CastNative_nativeRecenter(JNIEnv*, jclass) {
    if (gApp) gApp->requestRecenter();
}
