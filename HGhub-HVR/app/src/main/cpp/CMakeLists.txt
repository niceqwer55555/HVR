cmake_minimum_required(VERSION 3.22.1)

project(hghub_hvr LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 依赖放置（来自 HUAWEI VR SDK 3.5 For OpenXR，hvrsdk-openxr-3.5.0.79）：
#   app/src/main/cpp/include/openxr/*.h          OpenXR 标准头文件
#   app/src/main/jniLibs/<abi>/libxr_loader.so   sdkDemo/HVRSDK_XrDemo/jni/<abi>/libxr_loader.so
set(HVR_OPENXR_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/include")

add_library(hghub_hvr SHARED
        hghub_hvr_jni.cpp
        openxr_app.cpp
        window_renderer.cpp)

target_include_directories(hghub_hvr PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${HVR_OPENXR_INCLUDE_DIR})

target_compile_options(hghub_hvr PRIVATE -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers)

# Android NDK 工具链默认把 find_library 限制在 sysroot 内，
# 因此这里直接按 ABI 检查 jniLibs 中的真实华为 OpenXR loader。
set(XR_LOADER_PATH "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libxr_loader.so")

if (EXISTS "${XR_LOADER_PATH}")
    message(STATUS "使用真实 OpenXR loader: ${XR_LOADER_PATH}")
    add_library(xr_loader SHARED IMPORTED)
    set_target_properties(xr_loader PROPERTIES IMPORTED_LOCATION "${XR_LOADER_PATH}")
    set(XR_LOADER_LIB xr_loader)
    set(XR_LOADER_SOURCES "")
else()
    # 没有 SDK 附带的 libxr_loader.so 时退回占位实现：APK 仍可编译安装，
    # 启动后提示“OpenXR 运行时不可用”，便于先验证 UI/权限/投屏管线。
    message(WARNING
            "未找到 libxr_loader.so（app/src/main/jniLibs/${ANDROID_ABI}/），"
            "本次使用占位 loader 编译；要真机运行请从 HVRSDK OpenXR Demo 复制该库后重新构建。")
    set(XR_LOADER_LIB "")
    set(XR_LOADER_SOURCES openxr_loader_stub.cpp)
    add_compile_definitions(HVR_STUB_LOADER=1)
endif()

target_sources(hghub_hvr PRIVATE ${XR_LOADER_SOURCES})

target_link_libraries(hghub_hvr PRIVATE
        ${XR_LOADER_LIB}
        android
        jnigraphics
        log
        EGL
        GLESv3)
