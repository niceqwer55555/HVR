//! HPP 插件运行时（hghub-hpp）的 Android JNI 适配层。
//!
//! 华为 VR 外壳是原生 WebView Activity，没有 Tauri/Rust 后端；这里把与桌面端
//! 完全相同的 `hghub-hpp` 运行时编译成 `libhghub_hpp_android.so`，通过
//! `HppNative.nativeInit` / `HppNative.nativeDispatch` 暴露给 Java 桥，
//! 使插件导入、列表、初始化、调用与媒体准备在手机上真实可用。

use jni::objects::{JClass, JObject, JString};
use jni::sys::{jint, jstring, JNI_VERSION_1_6};
use jni::{JNIEnv, JavaVM};
use serde_json::{json, Value};
use std::ffi::c_void;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use hghub_hpp::{ipc, PluginError, PluginManager};

static VM: OnceLock<JavaVM> = OnceLock::new();
static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
static MANAGER: OnceLock<Arc<PluginManager>> = OnceLock::new();

#[no_mangle]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut c_void) -> jint {
    let _ = VM.set(vm);
    JNI_VERSION_1_6
}

fn read_string(env: &mut JNIEnv, value: &JString) -> String {
    if value.is_null() {
        return String::new();
    }
    match env.get_string(value) {
        Ok(text) => text.into(),
        Err(_) => String::new(),
    }
}

fn to_jstring(env: &mut JNIEnv, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn failure(error: impl ToString) -> Value {
    json!({
        "ok": false,
        "error": PluginError::internal(error.to_string()),
    })
}

/// 初始化运行时并打开插件目录。返回 `{"ok":true}` 或 `{"ok":false,"error":{...}}`。
///
/// `context` 必须是 Android `Context`（传 Application 以免泄漏 Activity），
/// `data_dir` 为应用私有数据目录（`Context.getFilesDir()` 的父级也可），
/// 插件与安全设置会写入 `data_dir/hpp` 与 `data_dir/security.json`。
#[no_mangle]
pub extern "system" fn Java_dev_hghub_hvr_HppNative_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    context: JObject,
    data_dir: JString,
) -> jstring {
    let result = (|| -> Result<Value, PluginError> {
        let dir = PathBuf::from(read_string(&mut env, &data_dir));
        if dir.as_os_str().is_empty() {
            return Err(PluginError::internal("数据目录为空"));
        }
        std::fs::create_dir_all(&dir)?;

        // ndk-context 是 hghub-hpp 在 Android 上读取系统代理（java.lang.System 属性）的桥。
        // 非 Android 目标（宿主自测）没有该桥，直接跳过。
        #[cfg(target_os = "android")]
        if let Some(vm) = VM.get() {
            if let Ok(global) = env.new_global_ref(&context) {
                // SAFETY: 传入的是 JNI_OnLoad 缓存的合法 JavaVM 指针与全局引用，
                // 全局引用有意泄漏以覆盖进程生命周期（与 Application Context 一致）。
                unsafe {
                    ndk_context::initialize_android_context(
                        vm.get_java_vm_pointer() as *mut c_void,
                        global.as_obj().as_raw() as *mut c_void,
                    );
                }
                std::mem::forget(global);
            }
        }
        #[cfg(not(target_os = "android"))]
        let _ = (&mut env, &context);

        hghub_hpp::network_policy::bind_security(&dir);
        hghub_hpp::proxy::bind(&dir);

        if MANAGER.get().is_none() {
            let runtime = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .map_err(|e| PluginError::internal(format!("无法创建异步运行时：{e}")))?;
            let manager = PluginManager::open(dir.join("hpp"))?;
            let _ = RUNTIME.set(runtime);
            let _ = MANAGER.set(Arc::new(manager));
        }
        Ok(json!({ "ok": true }))
    })();

    let payload = match result {
        Ok(value) => value,
        Err(error) => json!({ "ok": false, "error": error }),
    };
    to_jstring(&mut env, &payload.to_string())
}

/// 与桌面端 `hpp_manage(action, params)` 等价的同步分发入口。
/// 返回 `{"ok":true,"value":...}` 或 `{"ok":false,"error":{PluginError}}`。
#[no_mangle]
pub extern "system" fn Java_dev_hghub_hvr_HppNative_nativeDispatch(
    mut env: JNIEnv,
    _class: JClass,
    action: JString,
    params_json: JString,
) -> jstring {
    let action_text = read_string(&mut env, &action);
    let params_text = read_string(&mut env, &params_json);

    let payload = match (MANAGER.get(), RUNTIME.get()) {
        (Some(manager), Some(runtime)) => {
            let params: Result<Value, _> = if params_text.trim().is_empty() {
                Ok(json!({}))
            } else {
                serde_json::from_str(&params_text)
            };
            match params {
                Ok(params) => match runtime.block_on(ipc::dispatch(manager, action_text, params)) {
                    Ok(value) => json!({ "ok": true, "value": value }),
                    Err(error) => json!({ "ok": false, "error": error }),
                },
                Err(error) => failure(format!("参数不是有效 JSON：{error}")),
            }
        }
        _ => failure("插件运行时尚未初始化"),
    };
    to_jstring(&mut env, &payload.to_string())
}
