package app.tubehaus.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Sabr
import app.tubehaus.engine.SabrHost
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** the pointer resting on a video that can't be played: no preview, and the window goes on drawing (#362, #516) */
class HoverPreviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Silent : VideoPlayer {
        @Volatile var loads = 0
        override val state = MutableStateFlow(PlayerState())
        override fun load(s: Stream, o: PlayOptions) { loads++ }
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
        override val player = Silent()
        private val preview = lazy { Silent() }
        override val previewPlayer get() = preview.value
        val previewCreated get() = preview.isInitialized()
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    /** YouTube's player answer, without YouTube: every video is asked for the SABR way, and this is its page */
    private class Answers(val json: String) : SabrHost {
        @Volatile var asked = 0
        override suspend fun prepare(id: String, hl: String, gl: String): String { asked++; return json }
        override suspend fun caption(id: String, url: String): String? = null
        override fun start(run: Int, id: String, index: Int, startMs: Long) {}
        override fun allow(run: Int, upTo: Long) {}
        override fun stop(run: Int) {}
    }

    private val before = Triple(YouTube.force, Sabr.host, Sabr.dir)
    @Before fun onlyTheAnswers() { YouTube.force = "SABR"; Sabr.dir = tmp.newFolder("sabr") }
    @After fun asItWas() { YouTube.force = before.first; Sabr.host = before.second; Sabr.dir = before.third }

    private fun <T> ui(f: () -> T): T {
        var r: Result<T>? = null
        SwingUtilities.invokeAndWait { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    @Test fun drawingCardsAndPassingOverThemDoNotCreateAPlayer() {
        val computer = Computer(tmp.newFolder())
        val app = ui { AppState(computer, Store(computer.dataDir)) }
        try {
            ui {
                for ((hovered, live, hidden) in listOf(
                    Triple(false, false, false), Triple(true, true, false),
                    Triple(true, false, true), Triple(true, false, false)
                )) {
                    app.store.settings.update { it.copy(hideThumbs = hidden) }
                    val scene = ImageComposeScene(200, 120, Density(1f), Dispatchers.Main) {
                        Box { HoverPreview(Video("hoverCold01", "t", live = live), app, hovered) }
                    }
                    try {
                        scene.render().close()
                    } finally { scene.close() }
                    assertTrue("Unexpected player for hovered=$hovered live=$live hidden=$hidden", !computer.previewCreated)
                }
            }
        } finally { app.scope.cancel() }
    }

    private fun staysAlive(id: String, status: String, reason: String) {
        val answers = Answers("""{"playabilityStatus":{"status":"$status","reason":"$reason"}}""")
        Sabr.host = answers
        val computer = Computer(tmp.newFolder(id))
        val app = ui { AppState(computer, Store(computer.dataDir)) }
        var tick by mutableIntStateOf(0)
        var drawn = -1
        val scene = ui {
            ImageComposeScene(200, 120, Density(1f), Dispatchers.Main) {
                val now = tick
                SideEffect { drawn = now }
                Box { HoverPreview(Video(id, "t"), app, hovered = true) }
            }
        }
        var t = 0L
        fun draw(atMost: Long, until: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + atMost
            while (System.currentTimeMillis() < end) {
                if (ui { t += 16_000_000; scene.render(t); until() }) return true
                Thread.sleep(16)
            }
            return false
        }
        try {
            assertTrue("$status: never asked for", draw(10_000) { answers.asked > 0 })
            draw(300) { false }   // the answer's way back
            ui { tick++ }
            assertTrue("$status: the window stopped drawing", draw(5_000) { drawn == 1 })
            assertEquals("$status: previewed", 0, computer.previewPlayer.loads)
        } finally { ui { runCatching { scene.close() }; app.scope.cancel() } }
    }

    @Test fun youTubeWantsASignIn() = staysAlive("hoverLogin1", "LOGIN_REQUIRED", "Sign in to confirm you're not a bot")
    @Test fun anUpcomingStream() = staysAlive("hoverSoon01", "LIVE_STREAM_OFFLINE", "This live event will begin in 2 hours.")
}
