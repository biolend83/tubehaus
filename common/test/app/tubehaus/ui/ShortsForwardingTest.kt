package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Only count calls to the selected player. No network, decoder or Android device required. */
class ShortsForwardingTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val local = Recorder()
    private val player = SwitchPlayer(local, scope)
    private val stream = Stream("synthetic01", "Short", "Test", "", 36, 0, "", emptyList(), false,
        null, emptyList(), emptyList(), emptyList(), Long.MAX_VALUE, "test")
    private val options = PlayOptions(maxHeight = 720, codec = "h264")

    @After fun close() { scope.cancel() }

    @Test fun directPreloadReachesPlayer() {
        local.preload(stream, options, 10)
        assertEquals(1, local.preloads)
    }

    @Test fun normalLoadReachesPlayer() {
        player.load(stream, options)
        assertEquals(1, local.loads)
    }

    @Test fun nextShortReachesPlayer() {
        player.preload(stream, options, 10)
        assertEquals("preload calls received", 1, local.preloads)
        assertEquals("synthetic01", local.id)
        assertEquals(options, local.options)
        assertEquals(10, local.seconds)
        assertEquals("preloading must not start playback", 0, local.loads)
    }

    @Test fun changingPlayersRoutesToTheActiveOne() {
        val other = Recorder()
        player.target.value = other
        player.preload(stream, options, 7)
        assertEquals(0, local.preloads)
        assertEquals("preload calls received after switching", 1, other.preloads)
        assertEquals(7, other.seconds)
    }

    // Stats for nerds reads the app's player, this one: the desktop's lines come from mpv's (#651)
    @Test fun nerdStatsComeFromThePlayerPlaying() {
        local.stats = listOf("Dropped frames" to "3")
        assertEquals(listOf("Dropped frames" to "3"), player.nerdStats())
        // casting: the TV's player has none
        player.target.value = Recorder()
        assertEquals(emptyList<Pair<String, String>>(), player.nerdStats())
    }

    private class Recorder : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        var stats = emptyList<Pair<String, String>>()
        var loads = 0
        var preloads = 0
        var id = ""
        var options: PlayOptions? = null
        var seconds = 0

        override fun load(s: Stream, o: PlayOptions) { loads++ }
        override fun preload(s: Stream, o: PlayOptions, seconds: Int) {
            preloads++
            id = s.id
            options = o
            this.seconds = seconds
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) {}
        override fun setSpeed(x: Float) {}
        override fun setHeight(h: Int) {}
        override fun setCaptions(c: Caption?, translateTo: String?) {}
        override fun setLoop(on: Boolean) {}
        override fun stop() {}
        override fun nerdStats() = stats
        @Composable override fun View(modifier: Modifier) {}
    }
}
