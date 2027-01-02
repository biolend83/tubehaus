package app.tubehaus.ui

import app.tubehaus.data.Settings

// Ambient mode: in the dark theme the video's colours glow around it (drawn by WatchScreen's ambientGlow)

/** on or off for this kind of device: a computer has a setting of its own, off until it's switched on */
internal fun Settings.ambientOn(app: AppState): Boolean = if (app.platform.name == "android") ambient else ambientPc

internal fun Settings.withAmbient(app: AppState, on: Boolean): Settings =
    if (app.platform.name == "android") copy(ambient = on) else copy(ambientPc = on)

/** a tiny picture (ARGB) blurred: scaled up it is a soft wash of colour */
fun softened(px: IntArray, w: Int, h: Int): IntArray {
    var p = px
    repeat(3) { p = boxBlur(p, w, h, true); p = boxBlur(p, w, h, false) }
    return p
}

/** one pass of a box blur, across or down */
private fun boxBlur(src: IntArray, w: Int, h: Int, across: Boolean, r: Int = 2): IntArray {
    val out = IntArray(src.size)
    for (y in 0 until h) for (x in 0 until w) {
        var red = 0; var green = 0; var blue = 0
        for (d in -r..r) {
            val p = if (across) src[y * w + (x + d).coerceIn(0, w - 1)] else src[(y + d).coerceIn(0, h - 1) * w + x]
            red += p shr 16 and 0xff; green += p shr 8 and 0xff; blue += p and 0xff
        }
        val n = 2 * r + 1
        out[y * w + x] = (0xff shl 24) or (red / n shl 16) or (green / n shl 8) or (blue / n)
    }
    return out
}
