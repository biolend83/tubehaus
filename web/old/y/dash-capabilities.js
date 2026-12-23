function createDecodingInfo(query, limit = 256) {
  const cache = /* @__PURE__ */ new Map();
  function track(config) {
    const key = JSON.stringify(config);
    if (cache.has(key)) return cache.get(key);
    const pending = Promise.resolve().then(() => query(config));
    cache.set(key, pending);
    if (cache.size > limit) cache.delete(cache.keys().next().value);
    pending.catch(() => {
      if (cache.get(key) === pending) cache.delete(key);
    });
    return pending;
  }
  return async (config) => {
    if (!config || config.type !== "media-source" || !config.audio || !config.video || Object.keys(config).some((k) => !["type", "audio", "video"].includes(k))) return query(config);
    const { audio, video, ...common } = config;
    const [a, v] = await Promise.all([
      track({ ...common, audio }),
      track({ ...common, video })
    ]);
    const supported = a.supported && v.supported;
    return {
      supported,
      smooth: supported && a.smooth && v.smooth,
      powerEfficient: supported && a.powerEfficient && v.powerEfficient,
      keySystemAccess: null,
      configuration: config
    };
  };
}
let installed = false;
function installDashCapabilities() {
  var _a;
  if (installed || !/Firefox\//.test(navigator.userAgent) || /Android/.test(navigator.userAgent) || !((_a = navigator.mediaCapabilities) == null ? void 0 : _a.decodingInfo)) return;
  const capabilities = navigator.mediaCapabilities;
  const query = capabilities.decodingInfo.bind(capabilities);
  try {
    capabilities.decodingInfo = createDecodingInfo(query);
    installed = true;
  } catch (e) {
  }
}
export {
  createDecodingInfo,
  installDashCapabilities
};
