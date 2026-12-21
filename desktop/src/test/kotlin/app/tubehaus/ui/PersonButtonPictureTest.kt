package app.tubehaus.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import app.tubehaus.data.Store
import app.tubehaus.desktop.squareJpeg
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.math.abs

/** #655: the person button shows the picture chosen, and the letter when there is none or its file is gone */
class PersonButtonPictureTest {
    @get:Rule val tmp = TemporaryFolder()

    private object Silent : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        override fun load(s: Stream, o: PlayOptions) {}
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) {}
        override fun setSpeed(x: Float) {}
        override fun setHeight(h: Int) {}
        override fun setCaptions(c: Caption?, translateTo: String?) {}
        override fun setLoop(on: Boolean) {}
        override fun stop() {}
        @Composable override fun View(modifier: Modifier) {}
    }

    private class Computer(dir: File) : Platform {
        override val name = "desktop"
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    private fun close(a: Int, b: Int) = (0..2).all { abs((a shr (it * 8) and 255) - (b shr (it * 8) and 255)) <= 24 }

    /** the colour inside the button's circle, left of the middle (where a built-in picture's symbol isn't); and the primary colour */
    private fun buttonColour(picture: String?, file: ByteArray? = null): Pair<Int, Int> {
        var out: Result<Pair<Int, Int>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val app = AppState(Computer(dir), Store(dir.toOkioPath()))
            app.store.addPerson("Second")
            if (file != null) app.store.setPictureFile("", file)
            if (picture != null) app.store.setPicture("", picture)
            var primary = 0
            val scene = ImageComposeScene(80, 40)
            try {
                scene.setContent { primary = MaterialTheme.colorScheme.primary.toArgb(); PersonButton(app) }
                scene.render()
                // a picture from a file comes a moment later (read away from the window's thread)
                if (file != null || picture?.startsWith("f:") == true) for (n in 1..40) {
                    Thread.sleep(25)
                    scene.render()
                }
                // the button sits 6 px in, 32 px round: (11, 16) is inside it, clear of the symbol in the middle
                val px = scene.render().toComposeImageBitmapPixel(11, 16)
                px to primary
            } finally { scene.close(); app.scope.cancel() }
        } }
        return out!!.getOrThrow()
    }

    private fun org.jetbrains.skia.Image.toComposeImageBitmapPixel(x: Int, y: Int): Int {
        val bmp = org.jetbrains.skia.Bitmap.makeFromImage(this)
        return bmp.getColor(x, y)
    }

    @Test fun theLetterWhenThereIsNoPicture() {
        val (px, primary) = buttonColour(null)
        assertTrue("%08x".format(px), close(px, primary))
    }

    @Test fun aBuiltInPicture() {
        for (i in listOf(0, 7)) {
            val (px, _) = buttonColour("b:$i")
            assertTrue("$i: %08x".format(px), close(px, BUILT_IN_PICTURES[i].second.toArgb()))
        }
    }

    /** a key a newer version wrote, or a file that's gone: the letter */
    @Test fun theLetterForWhatCannotBeShown() {
        val (px, primary) = buttonColour("b:99")
        assertTrue("%08x".format(px), close(px, primary))
    }

    @Test fun aPictureFromAFile() {
        val red = BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB).apply { for (x in 0 until 50) for (y in 0 until 50) setRGB(x, y, 0xFFE00000.toInt()) }
        val (px, _) = buttonColour(null, squareJpeg(red, 256))
        assertTrue("%08x".format(px), close(px, 0xFFE00000.toInt()))
        val (gone, primary) = buttonColour("f:gone")
        assertTrue("%08x".format(gone), close(gone, primary))
    }

    /** "Who's watching?" with a picture and a letter, and the choices, drawn; and drawn again after another is chosen */
    @Test fun whoIsWatchingAndTheChoices() = SwingUtilities.invokeAndWait {
        val dir = tmp.newFolder()
        val app = AppState(Computer(dir), Store(dir.toOkioPath()))
        val scene = ImageComposeScene(900, 600)
        try {
            val id = app.store.addPerson("Second")
            app.store.setPicture(id, "b:2")
            // the tile's circle is the picture's colour, not the letter on grey (a 110 dp circle: thousands of pixels)
            val who = ImageComposeScene(900, 600)
            try {
                who.setContent { WhoIsWatching(app, app.store.people.value) }
                val bmp = org.jetbrains.skia.Bitmap.makeFromImage(who.render())
                val want = BUILT_IN_PICTURES[2].second.toArgb()
                val n = (0 until 900 step 2).sumOf { x -> (0 until 600 step 2).count { y -> close(bmp.getColor(x, y), want) } }
                assertTrue("$n", n > 500)
            } finally { who.close() }
            scene.setContent { WhoIsWatching(app, app.store.people.value); PictureDialog(app, id) {} }
            scene.render()
            app.store.setPicture(id, "b:1")
            assertEquals("b:1", app.store.people.value.pictures[id])
            scene.render()
        } finally { scene.close(); app.scope.cancel() }
    }

    /** a photo, wider than tall and with a see-through part: its middle square, small, white where it was see-through */
    @Test fun aPictureFromAFileIsCutSquare() {
        val img = BufferedImage(900, 300, BufferedImage.TYPE_INT_ARGB)
        for (x in 0 until 900) for (y in 0 until 300) img.setRGB(x, y, when {
            x < 300 -> 0xFFFF0000.toInt()
            x < 600 -> if (y < 150) 0xFF0000FF.toInt() else 0x00000000
            else -> 0xFF00FF00.toInt()
        })
        val jpeg = squareJpeg(img, 256)
        val out = ImageIO.read(jpeg.inputStream())
        assertEquals(256 to 256, out.width to out.height)
        assertTrue("blue on top", close(out.getRGB(128, 40), 0xFF0000FF.toInt()))
        assertTrue("white below", close(out.getRGB(128, 220), 0xFFFFFFFF.toInt()))
        // nothing of the sides
        assertTrue(close(out.getRGB(3, 40), 0xFF0000FF.toInt()) && close(out.getRGB(252, 40), 0xFF0000FF.toInt()))
        // a small one stays as big as it is
        assertEquals(40, ImageIO.read(squareJpeg(BufferedImage(40, 90, BufferedImage.TYPE_INT_RGB), 256).inputStream()).width)
        // a big photo from a file, read smaller first (2400 x 1200: a quarter): still its middle square at 256 px
        val big = BufferedImage(2400, 1200, BufferedImage.TYPE_INT_ARGB)
        for (x in 0 until 2400) for (y in 0 until 1200) big.setRGB(x, y, img.getRGB(x * 900 / 2400, y * 300 / 1200))
        val file = tmp.newFile("big.png").also { ImageIO.write(big, "png", it) }
        val fromFile = ImageIO.read(squareJpeg(file, 256).inputStream())
        assertEquals(256 to 256, fromFile.width to fromFile.height)
        assertTrue("blue on top", close(fromFile.getRGB(128, 40), 0xFF0000FF.toInt()))
        assertTrue("white below", close(fromFile.getRGB(128, 220), 0xFFFFFFFF.toInt()))
        // not a picture at all
        val text = tmp.newFile("x.jpg").apply { writeText("hello") }
        assertTrue(runCatching { squareJpeg(text, 256) }.isFailure)
    }
}
