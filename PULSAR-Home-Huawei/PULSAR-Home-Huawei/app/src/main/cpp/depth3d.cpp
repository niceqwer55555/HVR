#include "depth3d.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>

#include <android/log.h>

#include <MNN/Interpreter.hpp>
#include <MNN/Tensor.hpp>

namespace {
constexpr const char* kTag = "PulsarHomeDepth";

const int kS = Depth3d::kModelSize;
constexpr uint64_t kCaptureIntervalNs = 220ULL * 1000ULL * 1000ULL;  // 约 4.5 次/秒
constexpr float kDepthShiftMax = 0.035f;  // 强度 1.0 时每眼最大 ±1.75% 画面宽度

const char* kCaptureVertex = R"(#version 300 es
out vec2 vUv;
void main() {
    // 全屏三角形（不依赖顶点缓冲）
    vec2 p = vec2(float((gl_VertexID & 1) << 2) - 1.0, float((gl_VertexID & 2) << 1) - 1.0);
    vUv = p * 0.5 + 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
}
)";

// 采样当前单眼画面：与窗口渲染的立体分幅一致（SBS 取左半，OU 取上半），拉伸填满模型输入。
const char* kCaptureFragment = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform int uStereo;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec2 uv = vUv;
    if (uStereo == 1 || uStereo == 2) {
        uv.x *= 0.5;
    } else if (uStereo == 3 || uStereo == 4) {
        uv.y = uv.y * 0.5 + 0.5;
    }
    vec3 c = texture(uTex, (uTexMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
    outColor = vec4(c, 1.0);
}
)";

bool isPanoramaMode(int mode) { return mode >= 5 && mode <= 8; }

GLuint compileShader(GLenum type, const char* src) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &src, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[512] = {0};
        glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "shader compile failed: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

}  // namespace

Depth3d::~Depth3d() {
    // GL 资源需要渲染线程上下文，这里只保证线程停止；releaseGl 由 shutdown 在渲染线程调用。
    stop_.store(true);
    inCv_.notify_all();
    if (worker_.joinable()) worker_.join();
}

void Depth3d::setStrength(float s) {
    const float clamped = std::max(0.0f, std::min(1.0f, s));
    strength_.store(clamped);
    shift_.store(kDepthShiftMax * clamped);
}

bool Depth3d::initGl() {
    GLuint vs = compileShader(GL_VERTEX_SHADER, kCaptureVertex);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, kCaptureFragment);
    if (vs == 0 || fs == 0) {
        if (vs != 0) glDeleteShader(vs);
        if (fs != 0) glDeleteShader(fs);
        return false;
    }
    program_ = glCreateProgram();
    glAttachShader(program_, vs);
    glAttachShader(program_, fs);
    glLinkProgram(program_);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = GL_FALSE;
    glGetProgramiv(program_, GL_LINK_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[512] = {0};
        glGetProgramInfoLog(program_, sizeof(log), nullptr, log);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "program link failed: %s", log);
        glDeleteProgram(program_);
        program_ = 0;
        return false;
    }
    uTex_ = glGetUniformLocation(program_, "uTex");
    uTexMatrix_ = glGetUniformLocation(program_, "uTexMatrix");
    uStereo_ = glGetUniformLocation(program_, "uStereo");

    glGenVertexArrays(1, &vao_);
    glGenTextures(1, &colorTex_);
    glBindTexture(GL_TEXTURE_2D, colorTex_);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, kS, kS, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glBindTexture(GL_TEXTURE_2D, 0);

    glGenFramebuffers(1, &fbo_);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTex_, 0);
    const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (status != GL_FRAMEBUFFER_COMPLETE) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "capture FBO incomplete: 0x%x", status);
        releaseGl();
        return false;
    }
    return true;
}

void Depth3d::releaseGl() {
    if (program_ != 0) glDeleteProgram(program_);
    if (fbo_ != 0) glDeleteFramebuffers(1, &fbo_);
    if (colorTex_ != 0) glDeleteTextures(1, &colorTex_);
    if (vao_ != 0) glDeleteVertexArrays(1, &vao_);
    if (depthTexture_ != 0) glDeleteTextures(1, &depthTexture_);
    program_ = fbo_ = colorTex_ = vao_ = depthTexture_ = 0;
}

bool Depth3d::init(AAssetManager* assets, const char* assetPath) {
    if (glReady_) return true;
    if (!initGl()) return false;
    glReady_ = true;
    lastCaptureNs_ = 0;
    stop_.store(false);
    outFresh_ = false;
    inFresh_ = false;
    inRgba_.assign(static_cast<size_t>(kS) * kS * 4, 0);
    worker_ = std::thread([this, assets, path = std::string(assetPath ? assetPath : "")]() {
        workerLoop(assets, path);
    });
    workerStarted_ = true;
    return true;
}

void Depth3d::shutdown() {
    stop_.store(true);
    inCv_.notify_all();
    if (worker_.joinable()) worker_.join();
    workerStarted_ = false;
    modelReady_.store(false);
    if (glReady_) {
        releaseGl();
        glReady_ = false;
    }
    {
        std::lock_guard<std::mutex> lk(inMu_);
        inFresh_ = false;
        inRgba_.clear();
    }
    {
        std::lock_guard<std::mutex> lk(outMu_);
        outFresh_ = false;
        outDepth_.clear();
    }
}

void Depth3d::capture(GLuint oesTexture, const float texMatrix[16], int stereoMode) {
    glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
    glViewport(0, 0, kS, kS);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_CULL_FACE);
    glDisable(GL_SCISSOR_TEST);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);

    glUseProgram(program_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexture);
    glUniform1i(uTex_, 0);
    glUniformMatrix4fv(uTexMatrix_, 1, GL_FALSE, texMatrix);
    glUniform1i(uStereo_, stereoMode);
    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glUseProgram(0);

    std::vector<uint8_t> readback(static_cast<size_t>(kS) * kS * 4);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    glReadPixels(0, 0, kS, kS, GL_RGBA, GL_UNSIGNED_BYTE, readback.data());
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    {
        std::lock_guard<std::mutex> lk(inMu_);
        inRgba_.swap(readback);
        inFresh_ = true;
    }
    inCv_.notify_one();
}

void Depth3d::uploadIfReady() {
    std::vector<uint8_t> data;
    {
        std::lock_guard<std::mutex> lk(outMu_);
        if (!outFresh_) return;
        data.swap(outDepth_);
        outFresh_ = false;
    }
    if (data.size() != static_cast<size_t>(kS) * kS) return;
    if (depthTexture_ == 0) {
        glGenTextures(1, &depthTexture_);
        glBindTexture(GL_TEXTURE_2D, depthTexture_);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, depthTexture_);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, kS, kS, 0, GL_RED, GL_UNSIGNED_BYTE, data.data());
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glBindTexture(GL_TEXTURE_2D, 0);
}

void Depth3d::update(GLuint oesTexture, const float texMatrix[16], int stereoMode, bool hasFrame,
                     uint64_t nowNs) {
    if (!glReady_) return;
    if (hasFrame && enabled_.load() && oesTexture != 0 && !isPanoramaMode(stereoMode) &&
        modelReady_.load()) {
        if (lastCaptureNs_ == 0 || nowNs - lastCaptureNs_ >= kCaptureIntervalNs) {
            capture(oesTexture, texMatrix, stereoMode);
            lastCaptureNs_ = nowNs;
        }
    }
    uploadIfReady();
}

void Depth3d::workerLoop(AAssetManager* assets, std::string assetPath) {
    // ---- 读取模型（APK assets 内）----
    if (assets != nullptr && !assetPath.empty()) {
        AAsset* asset = AAssetManager_open(assets, assetPath.c_str(), AASSET_MODE_BUFFER);
        if (asset != nullptr) {
            const off_t len = AAsset_getLength(asset);
            if (len > 0) {
                modelBuffer_.resize(static_cast<size_t>(len));
                int64_t total = 0;
                while (total < len) {
                    const int n = AAsset_read(asset, modelBuffer_.data() + total,
                                              static_cast<size_t>(len - total));
                    if (n <= 0) break;
                    total += n;
                }
                if (total != len) modelBuffer_.clear();
            }
            AAsset_close(asset);
        }
    }
    if (modelBuffer_.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "深度模型不可用: %s", assetPath.c_str());
        return;
    }

    MNN::Interpreter* net = MNN::Interpreter::createFromBuffer(
            modelBuffer_.data(), modelBuffer_.size());
    MNN::Session* session = nullptr;
    MNN::Tensor* input = nullptr;
    MNN::Tensor* output = nullptr;
    if (net != nullptr) {
        MNN::ScheduleConfig cfg;
        cfg.type = MNN_FORWARD_CPU;
        cfg.numThread = 4;
        MNN::BackendConfig backend;
        backend.precision = MNN::BackendConfig::Precision_Normal;
        backend.power = MNN::BackendConfig::Power_High;
        cfg.backendConfig = &backend;
        session = net->createSession(cfg);
        if (session != nullptr) {
            input = net->getSessionInput(session, nullptr);
            if (input != nullptr) {
                // ONNX 输入是动态 H/W（1,3,-1,-1）：固定为推理分辨率后重建会话。
                // 392 = 28x14（ViT patch 14），约为 518 输入的一半耗时。
                net->resizeTensor(input, {1, 3, kS, kS});
                net->resizeSession(session);
            }
            input = net->getSessionInput(session, nullptr);
            output = net->getSessionOutput(session, nullptr);
        }
    }
    if (net == nullptr || session == nullptr || input == nullptr || output == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "MNN 深度模型加载失败");
        if (net != nullptr) delete net;
        return;
    }
    const std::vector<int> inShape = input->shape();
    const bool nhwc = inShape.size() == 4 && inShape[3] == 3 && inShape[1] != 3;
    __android_log_print(ANDROID_LOG_INFO, kTag, "深度模型就绪: %d x %d x %d x %d (%s)",
                        inShape.size() > 0 ? inShape[0] : 0,
                        inShape.size() > 1 ? inShape[1] : 0,
                        inShape.size() > 2 ? inShape[2] : 0,
                        inShape.size() > 3 ? inShape[3] : 0,
                        nhwc ? "NHWC" : "NCHW");
    modelReady_.store(true);

    // ---- 推理循环 ----
    std::vector<uint8_t> frame;
    std::vector<uint8_t> prevDepth;
    std::vector<uint8_t> prevLuma(16 * 16, 0);
    std::vector<uint8_t> curDepth(static_cast<size_t>(kS) * kS);
    std::vector<float> samples;
    samples.reserve(64 * 64);
    bool hasPrev = false;
    bool hasStats = false;
    float loSm = 0.0f, hiSm = 1.0f;

    while (!stop_.load()) {
        {
            std::unique_lock<std::mutex> lk(inMu_);
            inCv_.wait(lk, [this]() { return stop_.load() || inFresh_; });
            if (stop_.load()) break;
            frame.swap(inRgba_);
            inFresh_ = false;
        }
        if (frame.size() != static_cast<size_t>(kS) * kS * 4) continue;

        // ---- MNN 输入：RGB 归一化（ImageNet mean/std），行翻转（GL 底部在前 → 图像顶部在前）----
        static const float kMean[3] = {0.485f, 0.456f, 0.406f};
        static const float kStd[3] = {0.229f, 0.224f, 0.225f};
        std::unique_ptr<MNN::Tensor> hostIn(
                MNN::Tensor::create<float>(inShape, nullptr, MNN::Tensor::CAFFE));
        float* dst = hostIn->host<float>();
        const size_t plane = static_cast<size_t>(kS) * kS;
        if (!nhwc) {
            for (int y = 0; y < kS; ++y) {
                const int srcY = kS - 1 - y;  // GL 行 0 在底部，模型输入行 0 在顶部
                const uint8_t* row = frame.data() + static_cast<size_t>(srcY) * kS * 4;
                for (int x = 0; x < kS; ++x) {
                    const float r = row[x * 4 + 0] * (1.0f / 255.0f);
                    const float g = row[x * 4 + 1] * (1.0f / 255.0f);
                    const float b = row[x * 4 + 2] * (1.0f / 255.0f);
                    const size_t idx = static_cast<size_t>(y) * kS + x;
                    dst[0 * plane + idx] = (r - kMean[0]) / kStd[0];
                    dst[1 * plane + idx] = (g - kMean[1]) / kStd[1];
                    dst[2 * plane + idx] = (b - kMean[2]) / kStd[2];
                }
            }
        } else {
            for (int y = 0; y < kS; ++y) {
                const int srcY = kS - 1 - y;
                const uint8_t* row = frame.data() + static_cast<size_t>(srcY) * kS * 4;
                for (int x = 0; x < kS; ++x) {
                    const size_t idx = (static_cast<size_t>(y) * kS + x) * 3;
                    dst[idx + 0] = (row[x * 4 + 0] * (1.0f / 255.0f) - kMean[0]) / kStd[0];
                    dst[idx + 1] = (row[x * 4 + 1] * (1.0f / 255.0f) - kMean[1]) / kStd[1];
                    dst[idx + 2] = (row[x * 4 + 2] * (1.0f / 255.0f) - kMean[2]) / kStd[2];
                }
            }
        }
        input->copyFromHostTensor(hostIn.get());
        net->runSession(session);

        // ---- 取输出（相对逆深度，越大越近）----
        std::unique_ptr<MNN::Tensor> hostOut(
                new MNN::Tensor(output, MNN::Tensor::CAFFE));
        output->copyToHostTensor(hostOut.get());
        const int outCount = hostOut->elementSize();
        if (outCount < kS * kS) continue;
        const float* d = hostOut->host<float>();

        // ---- 分位归一化（3% / 97%），跨帧平滑避免阈值跳动 ----
        samples.clear();
        for (int y = 0; y < kS; y += 8) {
            for (int x = 0; x < kS; x += 8) {
                samples.push_back(d[static_cast<size_t>(y) * kS + x]);
            }
        }
        const size_t n = samples.size();
        const size_t loIdx = n * 3 / 100;
        const size_t hiIdx = std::min(n - 1, n * 97 / 100);
        std::nth_element(samples.begin(), samples.begin() + loIdx, samples.end());
        const float lo = samples[loIdx];
        std::nth_element(samples.begin(), samples.begin() + hiIdx, samples.end());
        float hi = samples[hiIdx];
        if (hi - lo < 1e-4f) hi = lo + 1e-4f;
        if (!hasStats) {
            loSm = lo;
            hiSm = hi;
            hasStats = true;
        } else {
            loSm = loSm * 0.88f + lo * 0.12f;
            hiSm = hiSm * 0.88f + hi * 0.12f;
            if (hiSm - loSm < 1e-4f) hiSm = loSm + 1e-4f;
        }
        const float invRange = 1.0f / (hiSm - loSm);

        // ---- 场景变化检测（16x16 亮度网格）----
        float diff = 0.0f;
        for (int gy = 0; gy < 16; ++gy) {
            for (int gx = 0; gx < 16; ++gx) {
                const int px = gx * (kS / 16) + kS / 32;
                const int py = gy * (kS / 16) + kS / 32;
                const int srcY = kS - 1 - py;
                const uint8_t* p = frame.data() + (static_cast<size_t>(srcY) * kS + px) * 4;
                const uint8_t luma = static_cast<uint8_t>(
                        (p[0] * 77 + p[1] * 150 + p[2] * 29) >> 8);
                if (hasPrev) {
                    diff += std::abs(static_cast<int>(luma) - prevLuma[gy * 16 + gx]);
                }
                prevLuma[gy * 16 + gx] = luma;
            }
        }
        diff /= 256.0f;
        const float alpha = (!hasPrev || diff > 14.0f) ? 0.85f : 0.30f;

        // ---- 生成 0..1 深度（1 = 最近），翻转回 GL 行序（行 0 = 底部）----
        // 注意：Depth Anything V2 的输出在 3.6.2 ONNX 导出中「越大越远」（已实测），
        // 因此用 (hi - d) 归一化，使近处得到较高的深度值。
        for (int y = 0; y < kS; ++y) {
            const int modelY = kS - 1 - y;
            const float* srcRow = d + static_cast<size_t>(modelY) * kS;
            uint8_t* outRow = curDepth.data() + static_cast<size_t>(y) * kS;
            const uint8_t* prevRow = hasPrev ? prevDepth.data() + static_cast<size_t>(y) * kS : nullptr;
            for (int x = 0; x < kS; ++x) {
                float v = (hiSm - srcRow[x]) * invRange;
                v = v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
                const float cur = v * 255.0f;
                const float out = hasPrev ? (prevRow[x] * (1.0f - alpha) + cur * alpha) : cur;
                outRow[x] = static_cast<uint8_t>(out + 0.5f);
            }
        }
        prevDepth = curDepth;
        hasPrev = true;

        {
            std::lock_guard<std::mutex> lk(outMu_);
            outDepth_ = curDepth;
            outFresh_ = true;
        }
    }

    modelReady_.store(false);
    if (net != nullptr) {
        if (session != nullptr) net->releaseSession(session);
        delete net;
    }
}
