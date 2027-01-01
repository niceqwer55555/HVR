#pragma once

#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/asset_manager.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

// 2D 转 3D：MNN 深度估计（CPU 推理）-> 深度纹理，供窗口着色器做单眼视差偏移。
//
// 流程（与 PULSAR-Home 的 ScreenDepth 精简等价）：
//   1. 渲染线程每 ~220ms 把当前单眼画面（OES 外部纹理）采样到 518x518 FBO，glReadPixels 读回；
//   2. 推理线程用 MNN 跑 Depth Anything V2 Small（518x518 输入，输出相对逆深度），
//      逐帧分位归一化 + 时序指数平滑，得到 0..1（1=最近）的 8 位深度图；
//   3. 渲染线程上传为 R8 纹理，窗口片段着色器按 (depth - convergence) 偏移每只眼的采样坐标。
//
// 只在平面窗口（2D / SBS / OU）启用；VR180 / VR360 球幕与模型缺失时自动不生效。
class Depth3d {
public:
    static constexpr int kModelSize = 392;

    Depth3d() = default;
    ~Depth3d();

    // 渲染线程调用（GL 上下文已 current）。只创建 GL 资源并启动推理线程；
    // 模型读取与 MNN 初始化在推理线程里完成，不阻塞首帧。
    bool init(AAssetManager* assets, const char* assetPath);
    void shutdown();

    // 任意线程可调
    void setEnabled(bool on) { enabled_.store(on); }
    bool enabled() const { return enabled_.load(); }
    // strength 0..1
    void setStrength(float s);

    // 渲染线程每帧调用：按间隔捕获新画面，并把推理结果上传为深度纹理。
    // stereoMode 与 window_renderer.h 的 StereoMode 一致；全景模式不捕获。
    void update(GLuint oesTexture, const float texMatrix[16], int stereoMode, bool hasFrame,
                uint64_t nowNs);

    // 当前深度纹理（0 表示暂无）。上传后一直有效，直到 shutdown。
    GLuint depthTexture() const { return depthTexture_; }
    // 当前每眼最大视差偏移（占单眼画面宽度的比例）
    float shift() const { return shift_.load(); }
    float convergence() const { return 0.5f; }
    bool modelReady() const { return modelReady_.load(); }

private:
    bool initGl();
    void releaseGl();
    void capture(GLuint oesTexture, const float texMatrix[16], int stereoMode);
    void uploadIfReady();
    void workerLoop(AAssetManager* assets, std::string assetPath);

    std::atomic<bool> enabled_{false};
    std::atomic<float> strength_{0.5f};
    std::atomic<float> shift_{0.008f};
    std::atomic<bool> modelReady_{false};
    std::atomic<bool> stop_{false};

    // ---- GL 资源（仅渲染线程）----
    GLuint program_ = 0;
    GLuint fbo_ = 0;
    GLuint colorTex_ = 0;
    GLuint vao_ = 0;
    GLuint depthTexture_ = 0;
    GLint uTex_ = -1;
    GLint uTexMatrix_ = -1;
    GLint uStereo_ = -1;
    uint64_t lastCaptureNs_ = 0;
    bool glReady_ = false;

    // ---- 渲染线程 -> 推理线程 ----
    std::mutex inMu_;
    std::condition_variable inCv_;
    std::vector<uint8_t> inRgba_;
    bool inFresh_ = false;

    // ---- 推理线程 -> 渲染线程 ----
    std::mutex outMu_;
    std::vector<uint8_t> outDepth_;
    bool outFresh_ = false;

    std::thread worker_;
    bool workerStarted_ = false;
    std::vector<uint8_t> modelBuffer_;
};
