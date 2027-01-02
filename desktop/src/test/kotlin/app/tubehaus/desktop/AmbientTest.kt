package app.tubehaus.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.tubehaus.ui.ambientGlow
import app.tubehaus.ui.softened
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.swing.SwingUtilities
import kotlin.math.abs

/** Ambient mode on the desktop (#742) */
class AmbientTest {
    /** a frame as mpv draws it: red on the left, blue on the right */
    private fun picture(): Image = Surface.makeRasterN32Premul(1920, 1080).run {
        canvas.drawRect(Rect.makeXYWH(0f, 0f, 960f, 1080f), Paint().apply { color = 0xFFE02010.toInt() })
        canvas.drawRect(Rect.makeXYWH(960f, 0f, 960f, 1080f), Paint().apply { color = 0xFF1030E0.toInt() })
        makeImageSnapshot()
    }

    @Test fun theTinyPictureKeepsItsColoursInPlace() {
        val px = tinyPicture(picture())!!
        assertEquals(0xFFE02010.toInt(), px[9 * TINY_W + 2])
        assertEquals(0xFF1030E0.toInt(), px[9 * TINY_W + 29])
        val soft = softened(px, TINY_W, TINY_H)
        assertEquals(0xFFE02010.toInt(), soft[9 * TINY_W + 1])       // far from the other colour nothing changes
        val mid = soft[9 * TINY_W + 16]
        assertTrue(Integer.toHexString(mid), (mid shr 16 and 0xff) in 40..200 && (mid and 0xff) in 40..200)
    }

    /** the watch page's list on a computer: the glow fades out before the list cuts it off */
    @Test fun theGlowHasNoHardEdges() {
        var error: Throwable? = null
        SwingUtilities.invokeAndWait { runCatching {
            val glow = tinyBitmap(softened(tinyPicture(picture())!!, TINY_W, TINY_H))
            val back = Color(0xFF0F0F0F)
            val scene = ImageComposeScene(1000, 900)
            try {
                scene.setContent {
                    Box(Modifier.fillMaxSize().background(back)) {
                        LazyColumn(Modifier.fillMaxWidth(0.9f), contentPadding = PaddingValues(start = 60.dp, end = 60.dp, top = 16.dp)) {
                            item { Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).ambientGlow(glow, 44.dp, 16.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black)) }
                            item { Box(Modifier.height(600.dp)) }
                        }
                    }
                }
                var shot: Image? = null
                for (i in 0..100) { Snapshot.sendApplyNotifications(); shot = scene.render(i * 20_000_000L); Thread.sleep(2) }
                File("build").mkdirs()
                File("build/ambient.png").writeBytes(shot!!.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                val b = Bitmap().apply { allocN32Pixels(1000, 900) }
                assertTrue(shot.readPixels(b, 0, 0))
                fun lum(x: Int, y: Int) = b.getColor(x, y).let { (it shr 16 and 0xff) + (it shr 8 and 0xff) + (it and 0xff) }
                val plain = lum(2, 200)
                assertTrue("glows beside the video", lum(48, 200) > plain + 12)
                assertTrue("glows under it", lum(300, 520) > plain + 40)
                // no jump from one pixel to the next anywhere in the glow (beside the video: x 60 to 840, y 16 to 454)
                for (x in 1 until 58) assertTrue("x $x", abs(lum(x, 200) - lum(x - 1, 200)) <= 12)
                for (x in 843 until 1000) assertTrue("x $x", abs(lum(x, 200) - lum(x - 1, 200)) <= 12)
                for (y in 1 until 14) assertTrue("y $y", abs(lum(300, y) - lum(300, y - 1)) <= 30)
                for (y in 457 until 900) assertTrue("y $y", abs(lum(300, y) - lum(300, y - 1)) <= 12)
            } finally { scene.close() }
        }.onFailure { error = it } }
        error?.let { throw it }
    }
}
