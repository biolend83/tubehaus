package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.Settings
import app.tubehaus.data.Store
import app.tubehaus.data.storeJson
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Details
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** "Previous goes to the video before" (#544): where that video starts, and what is still to come after it;
 *  and where a video starts with Settings → Resume on and off (#589) */
class PreviousVideoTest {
    @get:Rule val tmp = TemporaryFolder()

    /** videos of 4 minutes, playing as soon as they are loaded; [loads]: each one with where it started */
    private class Player : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        val loads = mutableListOf<Pair<String, Long>>()
        /** whether the last one was to start by itself */
        var started = false
        override fun load(s: Stream, o: PlayOptions) { loads += s.id to o.startMs; started = o.autoplay; state.value = PlayerState(videoId = s.id, playing = true, positionMs = o.startMs, durationMs = 240_000) }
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
    private val list = (1..5).map { v("p$it") }
    private fun ids(l: List<Video>) = l.map { it.id }

    /** made-up videos, their links and watch pages already here: nothing is asked of YouTube */
    @Suppress("UNCHECKED_CAST")
    private fun known(ids: List<String>) {
        fun <T> kept(of: Any) = of.javaClass.getDeclaredField("done").apply { isAccessible = true }.get(null) as MutableMap<String, T>
        val later = System.currentTimeMillis() / 1000 + 6 * 3600
        for (id in ids) {
            kept<Stream>(Streams)[id] = Stream(id, "Video $id", "", "", 240, 0, "", emptyList(), false, null, emptyList(), emptyList(), emptyList(), later, "test")
            kept<Pair<Long, Details>>(Infos)[InnerTube.hl + " " + id] = System.currentTimeMillis() to Details()
        }
    }

    private class Watching(val app: AppState, val player: Player) {
        val pb get() = app.playback
        /** the page's own work after a video was opened (its links, the player) */
        suspend fun settle() = delay(150)
        suspend fun open(v: Video, queue: List<Video> = emptyList(), title: String? = null) { pb.open(v, queue, title = title); settle() }
        suspend fun at(ms: Long, ended: Boolean = false) { player.state.update { it.copy(positionMs = ms, playing = !ended, ended = ended) }; delay(50) }
        suspend fun previous() { pb.previous(); settle() }
    }

    private fun watching(resume: Boolean = true, body: suspend Watching.() -> Unit) = runBlocking(Dispatchers.Main) {
        known(listOf("a", "b") + (1..5).map { "p$it" } + listOf("q1", "q2"))
        val dir = tmp.newFolder()
        val pc = Computer(dir)
        val app = AppState(pc, Store(dir.toOkioPath()).also { s -> s.settings.update { it.copy(sponsor = false, prevVideo = true, resume = resume) } })
        try { Watching(app, pc.player).body() } finally { app.scope.cancel() }
    }

    @Test fun aVideoLeftInTheMiddleGoesOnThere() = watching {
        open(v("a")); at(60_000)
        open(v("b")); at(1_000)
        previous()
        assertEquals("a" to 60_000L, player.loads.last())
    }

    /** opened at its end, it ended again at once and the next one started over */
    @Test fun aVideoThatPlayedToItsEndStartsOver() = watching {
        open(v("a")); at(240_000, ended = true)
        open(v("b")); at(1_000)
        previous()
        assertEquals("a" to 0L, player.loads.last())
    }

    @Test fun aVideoLeftInItsLastSecondsStartsOver() = watching {
        open(v("a")); at(230_000)
        open(v("b")); at(1_000)
        previous()
        assertEquals("a" to 0L, player.loads.last())
    }

    /** the rest of the playlist was dropped: after the video before came a related one, not the playlist's next */
    @Test fun inAPlaylistTheRestOfItIsStillToCome() = watching {
        open(list[0], list.drop(1), "My list"); at(100_000)
        pb.skipNext(); settle(); at(1_000)
        assertEquals("p2", pb.video?.id)
        previous()
        assertEquals("p1" to 100_000L, player.loads.last())
        assertEquals("to come", listOf("p2", "p3", "p4", "p5"), ids(pb.queue))
        assertEquals("Next comes back to the video left", "p2", pb.next?.id)
        assertEquals("the list's box", ids(list), ids(pb.list))
        assertEquals("My list", pb.listTitle)
    }

    @Test fun twiceBackThroughAPlaylist() = watching {
        open(list[0], list.drop(1), "My list"); at(240_000, ended = true)
        pb.nextVideo(); settle(); at(240_000, ended = true)
        pb.nextVideo(); settle(); at(1_000)
        assertEquals("p3", pb.video?.id)
        previous(); at(1_000)
        assertEquals("p2" to 0L, player.loads.last())
        assertEquals(listOf("p3", "p4", "p5"), ids(pb.queue))
        previous()
        assertEquals("p1" to 0L, player.loads.last())
        assertEquals(listOf("p2", "p3", "p4", "p5"), ids(pb.queue))
    }

    /** a video picked from somewhere else, then back: the playlist is there again */
    @Test fun backFromAnotherVideoThePlaylistComesWithIt() = watching {
        open(list[0], list.drop(1), "My list"); at(100_000)
        open(v("a")); at(1_000)
        assertEquals(emptyList<String>(), ids(pb.queue))
        previous()
        assertEquals("p1" to 100_000L, player.loads.last())
        assertEquals(listOf("p2", "p3", "p4", "p5"), ids(pb.queue))
        assertEquals(ids(list), ids(pb.list))
    }

    /** (as before this change) */
    @Test fun aQueueMadeByHandStaysAsItIs() = watching {
        open(v("a")); at(60_000)
        pb.queueAdd(v("q1")); pb.queueAdd(v("q2"))
        pb.skipNext(); settle(); at(1_000)
        assertEquals("q1", pb.video?.id)
        previous()
        assertEquals("a" to 60_000L, player.loads.last())
        assertEquals(listOf("q2"), ids(pb.queue))
        assertEquals(true, pb.ownQueue)
    }

    /** Settings → Start new windows paused (#526): the window's first video waits, what is opened after it plays */
    @Test fun onlyTheFirstVideoOfANewWindowWaits() = watching {
        pb.holdNext = true
        open(v("a"))
        assertEquals("a" to false, player.loads.last().first to player.started)
        open(v("b"))
        assertEquals("b" to true, player.loads.last().first to player.started)
    }

    // ------------------------------------------------------------------ Settings → Resume (#589)
    private fun Watching.leftAt(id: String, sec: Long) = app.store.savePosition(v(id), sec, 240)

    @Test fun resumeOnStartsWhereItWasLeft() = watching(resume = true) {
        leftAt("a", 60)
        open(v("a"))
        assertEquals("a" to 60_000L, player.loads.last())
    }

    @Test fun resumeOffStartsFromTheBeginning() = watching(resume = false) {
        leftAt("a", 60)
        open(v("a"))
        assertEquals("a" to 0L, player.loads.last())
    }

    /** a link's t= (or a cast, a shared moment) says where, whichever way the switch is */
    @Test fun aTimeGivenStillWins() {
        for (on in listOf(true, false)) watching(resume = on) {
            leftAt("a", 60)
            pb.open(v("a"), startSec = 30); settle()
            assertEquals("resume $on", "a" to 30_000L, player.loads.last())
        }
    }

    @Test fun withResumeOffPreviousStillGoesBackWhereItWasLeft() = watching(resume = false) {
        open(v("a")); at(60_000)
        open(v("b")); at(1_000)
        previous()
        assertEquals("a" to 60_000L, player.loads.last())
    }

    /** Home's Continue is asked for by name: it goes on where the video stopped, as on the web */
    @Test fun withResumeOffContinueStillGoesOn() = watching(resume = false) {
        leftAt("a", 60)
        continueVideo(app, v("a")); settle()
        assertEquals("a" to 60_000L, player.loads.last())
    }

    /** settings kept from before the switch read it as on; off is kept */
    @Test fun resumeIsKept() {
        assertEquals(true, storeJson.decodeFromString(Settings.serializer(), "{}").resume)
        val off = storeJson.encodeToString(Settings.serializer(), Settings(resume = false))
        assertEquals(false, storeJson.decodeFromString(Settings.serializer(), off).resume)
    }
}
