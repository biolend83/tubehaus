package app.tubehaus.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val TINY_W = 32
internal const val TINY_H = 18
private val info = ImageInfo(TINY_W, TINY_H, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)

/** [img] at 32×18, as ARGB */
internal fun tinyPicture(img: Image): IntArray? {
    val b = Bitmap()
    try {
        if (!b.allocPixels(info)) return null
        val c = Canvas(b)
        c.drawImageRect(img, Rect.makeWH(img.width.toFloat(), img.height.toFloat()), Rect.makeWH(TINY_W.toFloat(), TINY_H.toFloat()),
            FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE), null, true)
        c.close()
        val bytes = b.readPixels(info, TINY_W * 4) ?: return null
        // B G R A in memory is A R G B as a little-endian number
        return IntArray(TINY_W * TINY_H).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(it) }
    } finally { b.close() }
}

internal fun tinyBitmap(px: IntArray): ImageBitmap {
    val bytes = ByteBuffer.allocate(px.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asIntBuffer().put(px) }.array()
    return Bitmap().apply { installPixels(info, bytes, TINY_W * 4); setImmutable() }.asComposeImageBitmap()
}
