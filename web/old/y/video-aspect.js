const WIDE = 16 / 9;
function videoAspect(info) {
  for (const f of [...(info == null ? void 0 : info.adaptiveFormats) || [], ...(info == null ? void 0 : info.formatStreams) || []]) {
    const m = String((f == null ? void 0 : f.size) || "").match(/^(\d+)x(\d+)$/);
    if (m && +m[1] > 0 && +m[2] > 0) return Math.max(WIDE, m[1] / m[2]);
  }
  return WIDE;
}
export {
  WIDE,
  videoAspect
};
