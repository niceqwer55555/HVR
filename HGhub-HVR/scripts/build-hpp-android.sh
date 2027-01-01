#!/usr/bin/env bash
# 构建 HPP 插件运行时（libhghub_hpp_android.so）并复制到 app/src/main/jniLibs/<abi>/。
#
# 依赖：
#   rustup target add aarch64-linux-android armv7-linux-androideabi
#   Android NDK r26b（26.1.10909125）、libclang（rquickjs-sys 在 Android 上走 bindgen）
#   环境变量 ANDROID_HOME 指向 Android SDK（或直接设置 ANDROID_NDK_HOME）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
  SDK="$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties")"
fi
NDK="${ANDROID_NDK_HOME:-${SDK:-$HOME/Android/Sdk}/ndk/26.1.10909125}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -x "$TC/aarch64-linux-android29-clang" ]; then
  echo "未找到 NDK 工具链：$TC（请设置 ANDROID_HOME 或 ANDROID_NDK_HOME）" >&2
  exit 1
fi
export NDK_HOME="$NDK"
export ANDROID_NDK_HOME="$NDK"
export LIBCLANG_PATH="${LIBCLANG_PATH:-/usr/lib/llvm-18/lib}"

build_one() {
  local abi="$1" target="$2" cc="$3" suffix="$4"
  echo "[hpp-android] $abi ($target)"
  env \
    "CARGO_TARGET_${suffix}_LINKER=$TC/$cc" \
    "CC_$(echo "$suffix" | tr 'A-Z' 'a-z')=$TC/$cc" \
    "CXX_$(echo "$suffix" | tr 'A-Z' 'a-z')=$TC/${cc}++" \
    "AR_$(echo "$suffix" | tr 'A-Z' 'a-z')=$TC/llvm-ar" \
    cargo build --release --target "$target" --manifest-path "$ROOT/rust/hpp-android/Cargo.toml"
  cp "$ROOT/rust/hpp-android/target/$target/release/libhghub_hpp_android.so" \
     "$ROOT/app/src/main/jniLibs/$abi/libhghub_hpp_android.so"
}

build_one arm64-v8a aarch64-linux-android aarch64-linux-android29-clang AARCH64_LINUX_ANDROID
build_one armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi29-clang ARMV7_LINUX_ANDROIDEABI
echo "[hpp-android] 完成，重新执行 ./gradlew :app:assembleDebug 即可打包"
