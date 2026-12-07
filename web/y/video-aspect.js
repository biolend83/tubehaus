// The shape of the watch page's video box (#327). It follows the video, but is never taller than 16:9, as on
// YouTube on a computer: a wide film fills it without black bars above and below, an upright or 4:3 video keeps
// 16:9 with bars at the sides. No imports and no DOM, so Node can test it.
export const WIDE = 16 / 9;

/** Width / height of the box: from the first video format with a size ("1920x800"), at least 16:9. 16:9 when
 *  no format has one (not loaded yet, or a live stream without formats). */
export function videoAspect(info) {
  for (const f of [...(info?.adaptiveFormats || []), ...(info?.formatStreams || [])]) {
    const m = String(f?.size || "").match(/^(\d+)x(\d+)$/);
    if (m && +m[1] > 0 && +m[2] > 0) return Math.max(WIDE, m[1] / m[2]);
  }
  return WIDE;
}
