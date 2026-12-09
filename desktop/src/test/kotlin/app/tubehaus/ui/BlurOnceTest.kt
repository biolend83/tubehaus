package app.tubehaus.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** the desktop's backdrop picture, blurred once (blurOnce): solid up to every edge, and soft where colours meet */
class BlurOnceTest {
    /** a 32×24 picture: [left] on the left half, [right] on the right */
    private fun picture(left: Color, right: Color) = ImageBitmap(32, 24).also {
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(it), Size(32f, 24f)) {
            drawRect(left, size = Size(16f, 24f))
            drawRect(right, topLeft = Offset(16f, 0f), size = Size(16f, 24f))
        }
    }

    @Test
    fun edgesStaySolid() {
        val c = Color(0xFF3366CC)
        val out = blurOnce(BitmapPainter(picture(c, c)))!!
        assertEquals(256, out.width); assertEquals(192, out.height)
        val px = out.toPixelMap()
        // 22 copies blended in 8 bits round a little darker; it stays within a few steps of 255
        val mid = px[out.width / 2, out.height / 2]
        assertEquals(c.red, mid.red, 0.04f); assertEquals(c.green, mid.green, 0.04f); assertEquals(c.blue, mid.blue, 0.04f)
        // every pixel of the border: opaque and the same colour as the middle (no fade towards an edge)
        val border = (0 until out.width).flatMap { listOf(it to 0, it to out.height - 1) } +
            (0 until out.height).flatMap { listOf(0 to it, out.width - 1 to it) }
        for ((x, y) in border) {
            val p = px[x, y]
            assertEquals("alpha at $x,$y", 1f, p.alpha, 0.005f)
            assertEquals("red at $x,$y", mid.red, p.red, 0.005f); assertEquals("blue at $x,$y", mid.blue, p.blue, 0.005f)
        }
    }

    @Test
    fun softWhereColoursMeet() {
        val px = blurOnce(BitmapPainter(picture(Color.Black, Color.White)))!!.toPixelMap()
        val y = 96
        assertEquals(0f, px[0, y].red, 0.02f); assertEquals(1f, px[255, y].red, 0.02f)
        // the edge between the halves (x = 128) is spread over several pixels, evenly on both sides
        val l = px[124, y].red; val r = px[131, y].red
        assertTrue("left of the edge: $l", l in 0.1f..0.45f); assertTrue("right of the edge: $r", r in 0.55f..0.9f)
        assertEquals(1f, l + r, 0.05f)
    }

    @Test
    fun aBiggerPictureFromTheCacheGetsTheSameSizeAndSoftness() {
        // a thumbnail Coil already holds for the address (320×240, 1280×720) instead of the 32×24 asked for
        fun wide(w: Int, h: Int) = ImageBitmap(w, h).also {
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(it), Size(w.toFloat(), h.toFloat())) {
                drawRect(Color.Black, size = Size(w / 2f, h.toFloat()))
                drawRect(Color.White, topLeft = Offset(w / 2f, 0f), size = Size(w / 2f, h.toFloat()))
            }
        }
        val big = blurOnce(BitmapPainter(wide(320, 240)))!!
        assertEquals(256, big.width); assertEquals(192, big.height)
        val hd = blurOnce(BitmapPainter(wide(1280, 720)))!!
        assertEquals(344, hd.width); assertEquals(192, hd.height)
        // as soft as the 32×24 one: the same spread around the edge between the halves
        val small = blurOnce(BitmapPainter(picture(Color.Black, Color.White)))!!.toPixelMap()
        val px = big.toPixelMap()
        for (x in 120..136) assertEquals("x=$x", small[x, 96].red, px[x, 96].red, 0.03f)
    }

    @Test
    fun noSizeNoBlur() = assertNull(blurOnce(ColorPainter(Color.Red)))
}
