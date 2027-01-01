# jniLibs 放置说明

本工程已从 `hvrsdk-openxr-3.5.0.79.zip` 内置两个 ABI 的真实 `libxr_loader.so`。如需升级 SDK，按下列路径替换：

```
app/src/main/jniLibs/armeabi-v7a/libxr_loader.so
app/src/main/jniLibs/arm64-v8a/libxr_loader.so
```

来源（以 SDK 压缩包内实际路径为准）：

```
sdkDemo/HVRSDK_XrDemo/jni/<abi>/libxr_loader.so
```

CMake 会在 `app/src/main/jniLibs/${ANDROID_ABI}/` 下查找 `libxr_loader.so`；找不到时会退回 `openxr_loader_stub.cpp`（占位实现，所有 `xr*` 返回 `XR_ERROR_RUNTIME_UNAVAILABLE`），APK 仍可编译安装并用于调试 2D 入口/视频解码，但进不了 VR。
华为官方 Demo 与手机上的 HUAWEI VR SDK Service 以 `armeabi-v7a` 为生产 ABI；`arm64-v8a` 仅在 SDK 提供时使用。

`libxr_loader.so` 属于华为 SDK 的再分发受限文件，不要提交到公开仓库。
