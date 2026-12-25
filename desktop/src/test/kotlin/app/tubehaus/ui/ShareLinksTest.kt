package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** the address Share gives with a server connected: the server's, or YouTube's own when that is chosen (#714) */
class ShareLinksTest {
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

    private fun AppState.links() = listOf(videoLink("aaaaaaaaaaa"), shortsLink("aaaaaaaaaaa"), channelLink("UC1", "@one"), playlistLink("PL1", null))

    @Test fun theServersOrYouTubes() {
        val youtube = listOf("https://youtu.be/aaaaaaaaaaa", "https://youtube.com/shorts/aaaaaaaaaaa",
            "https://www.youtube.com/@one", "https://www.youtube.com/playlist?list=PL1")
        val dir = tmp.newFolder()
        SwingUtilities.invokeAndWait {
            val app = AppState(Computer(dir), Store(dir.toOkioPath()))
            assertEquals(youtube, app.links())
            app.store.settings.update { it.copy(server = "http://home.test:3001/") }
            assertEquals(listOf("watch?v=aaaaaaaaaaa", "shorts/aaaaaaaaaaa", "channel/UC1", "playlist?list=PL1").map { "http://home.test:3001/$it" }, app.links())
            app.store.settings.update { it.copy(shareYouTube = true) }
            assertEquals(youtube, app.links())
        }
    }
}
