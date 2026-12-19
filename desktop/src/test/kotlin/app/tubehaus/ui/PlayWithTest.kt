package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Details
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Song
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** another playback method (the player's menu, the error's "Playback method: Auto", Settings → Quality, #563):
 *  the video goes on from its own place, as it was (playing or paused), and a song stays a song */
class PlayWithTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Load(val id: String, val startMs: Long, val autoplay: Boolean)

    /** videos of 4 minutes; [loads]: each one with where it started and whether it played */
    private class Player : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        val loads = mutableListOf<Load>()
        override fun load(s: Stream, o: PlayOptions) {
            loads += Load(s.id, o.startMs, o.autoplay)
            state.value = PlayerState(videoId = s.id, playing = o.autoplay, positionMs = o.startMs, durationMs = 240_000)
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) = state.update { it.copy(positionMs = ms, ended = false) }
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
        override val player = Player()
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    private fun v(id: String) = Video(id, "Video $id", lengthSec = 240)
    private val ids = listOf("a", "b", "s1")

    /** made-up videos, their links and watch pages already here: nothing is asked of YouTube */
    @Suppress("UNCHECKED_CAST")
    private fun known() {
        fun <T> kept(of: Any) = of.javaClass.getDeclaredField("done").apply { isAccessible = true }.get(null) as MutableMap<String, T>
        val later = System.currentTimeMillis() / 1000 + 6 * 3600
        for (id in ids) {
            kept<Stream>(Streams)[id] = Stream(id, "Video $id", "", "", 240, 0, "", emptyList(), false, null, emptyList(), emptyList(), emptyList(), later, "test")
            kept<Pair<Long, Details>>(Infos)[InnerTube.hl + " " + id] = System.currentTimeMillis() to Details()
        }
    }

    private class Watching(val app: AppState, val player: Player, val known: () -> Unit) {
        val pb get() = app.playback
        suspend fun settle() = delay(150)
        suspend fun open(v: Video) { pb.open(v); settle() }
        /** the player's own report, which reaches the app a moment later */
        suspend fun now(f: (PlayerState) -> PlayerState) { player.state.update(f); delay(50) }
        /** the video loaded again for [method]: that load */
        suspend fun playWith(method: String): Load {
            val n = player.loads.size
            // another method forgets the links it has; the made-up ones are put back before the video asks again
            pb.playWith(method); known(); settle()
            assertEquals("loaded again once (error: ${pb.error})", n + 1, player.loads.size)
            return player.loads.last()
        }
    }

    private fun watching(body: suspend Watching.() -> Unit) = runBlocking(Dispatchers.Main) {
        known()
        val dir = tmp.newFolder()
        val pc = Computer(dir)
        val app = AppState(pc, Store(dir.toOkioPath()).also { s -> s.settings.update { it.copy(sponsor = false) } })
        try { Watching(app, pc.player) { known() }.body() } finally { YouTube.force = ""; app.scope.cancel() }  // the method is the engine's own, for every test after this
    }

    @Test fun aPlayingVideoGoesOnFromItsPlace() = watching {
        open(v("a")); now { it.copy(positionMs = 60_000) }
        val l = playWith("TV")
        assertEquals("a", l.id); assertEquals(60_000L, l.startMs); assertTrue(l.autoplay)
    }

    /** Settings → Quality can change the method while the video waits paused in the mini player */
    @Test fun aPausedVideoStaysPaused() = watching {
        open(v("a")); now { it.copy(positionMs = 60_000, playing = false) }
        val l = playWith("TV")
        assertEquals("a", l.id); assertEquals(60_000L, l.startMs); assertEquals(false, l.autoplay)
    }

    /** a video that didn't load leaves the last one in the player: it starts at its own place, not that one's */
    @Test fun aVideoThatDidntLoadStartsAtItsOwnPlace() = watching {
        app.store.savePosition(v("b"), 30, 240)
        open(v("b"))
        // as when b failed: the player still holds a, 10 minutes in
        now { PlayerState(videoId = "a", playing = false, positionMs = 600_000, durationMs = 900_000) }
        val l = playWith("")
        assertEquals("b", l.id); assertEquals(30_000L, l.startMs); assertTrue(l.autoplay)
    }

    @Test fun aSongStaysASong() = watching {
        pb.playSongs(listOf(Song("s1", "Song", "Artist")), 0); settle()
        now { it.copy(positionMs = 20_000) }
        val l = playWith("TV")
        assertTrue("it went on as a video", pb.music)
        assertEquals(listOf("s1"), pb.songs.map { it.id })
        assertEquals("s1", l.id); assertEquals(20_000L, l.startMs)
    }
}
