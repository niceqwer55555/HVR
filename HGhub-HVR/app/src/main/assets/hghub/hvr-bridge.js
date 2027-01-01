/* HGhub VR 宿主桥：把 @tauri-apps/api/core 的最小 IPC 契约映射到 Android HvrBridge。
 * 插件管理（hpp_manage）由原生 libhghub_hpp_android.so 里的同一份 hghub-hpp 运行时处理；
 * 文件选择通过 Android 系统选择器完成；其余宿主命令（外链、系统栏、退出等）由壳实现。 */
(function () {
  const native = window.HGhubHVR;
  if (!native) return;

  const callbacks = new Map();
  let nextCallbackId = 1;
  const pickWaiters = new Map();
  let nextPickId = 1;

  function pluginError(error) {
    const info = error && typeof error === 'object' ? error : { message: String(error || '插件操作失败') };
    const failure = new Error(info.message || '插件操作失败');
    if (info.code) failure.code = info.code;
    if (info.details) failure.details = info.details;
    if (info.pluginId) failure.pluginId = info.pluginId;
    if (info.retryAfterSec !== undefined) failure.retryAfterSec = info.retryAfterSec;
    if (info.retryable !== undefined) failure.retryable = info.retryable;
    if (info.playbackChoices !== undefined) failure.playbackChoices = info.playbackChoices;
    return failure;
  }

  window.__hvrPickDone = (id, payloadText) => {
    const waiter = pickWaiters.get(id);
    if (!waiter) return;
    pickWaiters.delete(id);
    let payload;
    try {
      payload = JSON.parse(payloadText);
    } catch (_) {
      payload = { ok: false, error: { code: 'INTERNAL', message: '文件选择结果无效' } };
    }
    if (payload && payload.ok) waiter.resolve(payload.value);
    else waiter.reject(pluginError(payload && payload.error));
  };

  window.isTauri = true;
  window.__TAURI_INTERNALS__ = {
    invoke: async (cmd, args) => {
      if (cmd === 'pick_plugin_files' || cmd === 'pick_plugin_directory') {
        return await new Promise((resolve, reject) => {
          const id = 'pick' + nextPickId++;
          pickWaiters.set(id, { resolve, reject });
          try {
            native.startPick(cmd, id);
          } catch (error) {
            pickWaiters.delete(id);
            reject(error);
          }
        });
      }
      const raw = native.invoke(cmd, JSON.stringify(args || {}));
      const value = JSON.parse(raw);
      if (value && typeof value === 'object' && '__hvr_error' in value) {
        throw new Error(value.__hvr_error);
      }
      if (cmd === 'hpp_manage') {
        // 原生把 hghub-hpp 的 Ok/Err 包成 {ok:true,value} / {ok:false,error}，这里还原成
        // Tauri 的返回/抛错语义，并保留 code/pluginId 等结构化字段。
        if (!value || value.ok !== true) throw pluginError(value && value.error);
        return value.value === null ? undefined : value.value;
      }
      return value === null ? undefined : value;
    },
    transformCallback: (callback, once) => {
      const id = nextCallbackId++;
      callbacks.set(id, { callback, once: Boolean(once) });
      return id;
    },
    unregisterCallback: (id) => callbacks.delete(id),
    convertFileSrc: (filePath) => filePath,
  };

  window.HGhubHVRBridge = {
    play: (url, title, stereoMode) => native.play(url, title || '',
      stereoMode ?? JSON.parse(native.getState()).stereoMode),
    // 页面自动播放（首页推荐流）交接给原生播放器：失败时宿主会自动退回界面。
    autoPlay: (url, title) => native.autoPlay(url, title || ''),
    // 页面有视频在播（canvas 镜像）：让宿主提高取帧频率，VR 里才是动态画面。
    live: (on) => native.live(!!on),
    setStereoMode: (mode) => native.setStereoMode(mode),
    setControlMode: (mode) => native.setControlMode(mode),
    recenter: () => native.recenter(),
    openCastSettings: () => native.openCastSettings(),
    getState: () => JSON.parse(native.getState()),
  };
})();
