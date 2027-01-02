package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** Home's Shorts row draws on a tablet, whose grid leaves it no margin of its own, and on a phone (#812) */
class ShortsRowTest {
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

    private class Touch(dir: File) : Platform {
        override val name = "android"
        override val tv = false
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = true
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    private fun drawn(width: Int, phone: Boolean, edge: Int) {
        var out: Result<Unit>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Touch(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            val scene = ImageComposeScene(width, 500)
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform, LocalCompact provides phone) { TubeTheme(2) {
                    ShortsRow(app, listOf(Video(id = "aaaaaaaaaaa", title = "A Short")), edge.dp)
                } } }
                repeat(5) { Snapshot.sendApplyNotifications(); scene.render(it * 20_000_000L).close() }
            } finally { scene.close(); app.scope.cancel() }
        } }
        out!!.getOrThrow()
    }

    @Test fun onATablet() = drawn(1280, phone = false, edge = 0)

    @Test fun onAPhone() = drawn(400, phone = true, edge = 12)
}
