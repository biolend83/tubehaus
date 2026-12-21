package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #646: "Quality on mobile data" is there wherever the 480p cap can apply, the iPhone too, not on Android only */
class MobileDataQualityTest {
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

    private class Device(override val name: String, override val touch: Boolean, override val tv: Boolean = false) : Platform {
        override val dataDir = File(System.getProperty("java.io.tmpdir")).toOkioPath()
        override val cacheDir = dataDir
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    @Test fun phonesAndTabletsHaveIt() {
        assertTrue(Device("android", touch = true).canBeMetered)
        assertTrue(Device("ios", touch = true).canBeMetered)
    }

    @Test fun computersAndTvsDont() {
        assertFalse(Device("desktop", touch = false).canBeMetered)
        assertFalse(Device("android", touch = false, tv = true).canBeMetered)
        assertFalse(Device("desktop", touch = false, tv = true).canBeMetered)
    }
}
