// Firefox checks clear audio and video independently, then ANDs their results:
// dom/media/mediacapabilities/MediaCapabilities.cpp, CreateNonWebRTCDecodingInfo.
// Shaka asks about every audio/video pairing. Reuse each exact track's result
// instead of constructing the same video decoder for every dubbed audio track.
// Keep all formats/languages. DRM, file playback and other browsers are untouched.

export function createDecodingInfo(query, limit = 256) {
  const cache = new Map();
  function track(config) {
    const key = JSON.stringify(config);
    if (cache.has(key)) return cache.get(key);
    const pending = Promise.resolve().then(() => query(config));
    cache.set(key, pending);
    if (cache.size > limit) cache.delete(cache.keys().next().value);
    pending.catch(() => { if (cache.get(key) === pending) cache.delete(key); });
    return pending;
  }
  return async (config) => {
    // Only the documented clear MediaSource audio/video configurations. Unknown
    // top-level options must go to Firefox together, without guessing semantics.
    if (!config || config.type !== "media-source" || !config.audio || !config.video ||
        Object.keys(config).some((k) => !["type", "audio", "video"].includes(k))) return query(config);
    const { audio, video, ...common } = config;
    const [a, v] = await Promise.all([
      track({ ...common, audio }), track({ ...common, video }),
    ]);
    const supported = a.supported && v.supported;
    return {
      supported,
      smooth: supported && a.smooth && v.smooth,
      powerEfficient: supported && a.powerEfficient && v.powerEfficient,
      keySystemAccess: null,
      configuration: config,
    };
  };
}

let installed = false;
export function installDashCapabilities() {
  if (installed || !/Firefox\//.test(navigator.userAgent) || /Android/.test(navigator.userAgent) ||
      !navigator.mediaCapabilities?.decodingInfo) return;
  const capabilities = navigator.mediaCapabilities;
  const query = capabilities.decodingInfo.bind(capabilities);
  try {
    capabilities.decodingInfo = createDecodingInfo(query);
    installed = true;
  } catch { /* A browser that forbids wrapping the method keeps its own path. */ }
}
