package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities
import kotlin.math.abs

/** links in a description stand out from its text: YouTube's blue in every look, light and dark (#579) */
class LinkedTextTest {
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
        val opened = ArrayList<String>()
        override val name = "desktop"
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) { opened += url }
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    private fun <T> ui(f: () -> T): T {
        var r: Result<T>? = null
        SwingUtilities.invokeAndWait { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    private val text = "Read https://example.com/page now"
    private val link = 5 until 29

    private class Drawn(val pixels: androidx.compose.ui.graphics.PixelMap, val layout: TextLayoutResult) {
        fun box(r: IntRange): Rect = r.map { layout.getBoundingBox(it) }.reduce { a, b -> a.copy(left = minOf(a.left, b.left), right = maxOf(a.right, b.right)) }
        /** how many pixels inside [r] are drawn in [c] */
        fun count(r: IntRange, c: Color): Int {
            val b = box(r); var n = 0
            for (x in b.left.toInt() until b.right.toInt()) for (y in b.top.toInt() until b.bottom.toInt()) {
                val p = pixels[x, y]
                if (abs(p.red - c.red) < 0.02f && abs(p.green - c.green) < 0.02f && abs(p.blue - c.blue) < 0.02f) n++
            }
            return n
        }
    }

    private fun draw(mode: Int, look: Int): Drawn = ui {
        val app = AppState(Computer(tmp.newFolder()), Store(tmp.newFolder().toOkioPath()))
        var layout: TextLayoutResult? = null
        val scene = ImageComposeScene(900, 100, Density(1f)) {
            TubeTheme(mode, look = look) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    LinkedText(text, app, style = TextStyle(fontSize = 40.sp, fontWeight = FontWeight.Black), onTextLayout = { layout = it })
                }
            }
        }
        try { Drawn(scene.render().toComposeImageBitmap().toPixelMap(), layout!!) } finally { scene.close() }
    }

    private fun blueIn(mode: Int, look: Int, blue: Color) {
        val d = draw(mode, look)
        assertTrue("mode $mode look $look: the link isn't blue", d.count(link, blue) > 50)
        assertEquals("mode $mode look $look: the plain text is blue", 0, d.count(0 until 4, blue))
    }

    @Test fun lightPages() { for (look in listOf(0, 3, 4)) blueIn(1, look, Color(0xFF065FD4)) }
    @Test fun darkPages() { for (look in listOf(0, 3, 4)) blueIn(2, look, Color(0xFF3EA6FF)) }
    @Test fun blackPages() { for (look in listOf(0, 3, 4)) blueIn(3, look, Color(0xFF3EA6FF)) }

    /** the collapsed description under a video on a computer: the link opens, a click beside it opens the description */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aClickBesideTheLinkGoesToWhatHoldsTheText() = ui {
        val computer = Computer(tmp.newFolder())
        val app = AppState(computer, Store(tmp.newFolder().toOkioPath()))
        var layout: TextLayoutResult? = null
        var opened = 0
        val scene = ImageComposeScene(900, 100, Density(1f)) {
            TubeTheme(2) {
                Box(Modifier.fillMaxSize().clickable { opened++ }) {
                    LinkedText(text, app, style = TextStyle(fontSize = 40.sp), maxLines = 3, onTextLayout = { layout = it })
                }
            }
        }
        try {
            scene.render()
            fun click(at: Offset) {
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
                scene.render()
            }
            val d = layout!!
            click(d.getBoundingBox(1).center)
            assertEquals(1, opened)
            assertEquals(emptyList<String>(), computer.opened)
            click(d.getBoundingBox(12).center)
            assertEquals(1, opened)
            assertEquals(listOf("https://example.com/page"), computer.opened)
        } finally { scene.close() }
    }
}
