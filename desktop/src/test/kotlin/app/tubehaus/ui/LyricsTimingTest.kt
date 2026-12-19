package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/**
 * Settings → Music → Lyrics timing moves the lyrics clock that the full lyrics, the lyrics card and the
 * mini player's line all take (#562). This checks the clock, not the drawn lines.
 */
class LyricsTimingTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Still : VideoPlayer {
        override val state = MutableStateFlow(PlayerState(positionMs = 10_000))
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

    private class Desk(dir: File) : Platform {
        override val name = "desktop"
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Still()
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    /** where the lyrics clock stands with the song paused at 10 s: as set, then after the setting changes */
    @Test fun theClockFollowsTheSetting() {
        var out: Result<List<Long>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Desk(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            app.store.settings.update { it.copy(lyricsShift = 1500) }
            var clock: () -> Long = { -1 }
            val scene = ImageComposeScene(200, 100)
            fun frames() = repeat(3) { Snapshot.sendApplyNotifications(); scene.render(it * 20_000_000L) }
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { clock = rememberLyricsClock(app) } }
                frames()
                val first = clock()
                app.store.settings.update { it.copy(lyricsShift = -1000) }
                frames()
                val second = clock()
                app.store.settings.update { it.copy(lyricsShift = 0) }
                frames()
                listOf(first, second, clock())
            } finally { scene.close(); app.scope.cancel() }
        } }
        assertEquals(listOf(11_500L, 9_000L, 10_000L), out!!.getOrThrow())
    }
}
