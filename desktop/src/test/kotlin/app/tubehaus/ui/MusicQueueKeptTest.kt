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
import app.tubehaus.engine.YtError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** the music queue is kept across restarts (#491): it comes back where it was left, unloaded until Play, each person's their own */
class MusicQueueKeptTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Load(val id: String, val startMs: Long, val autoplay: Boolean)

    private class Player : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        val loads = mutableListOf<Load>()
        override fun load(s: Stream, o: PlayOptions) {
            loads += Load(s.id, o.startMs, o.autoplay)
            state.value = PlayerState(videoId = s.id, playing = o.autoplay, positionMs = o.startMs, durationMs = 240_000)
        }
        var playCalls = 0
        override fun play() { playCalls++ }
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

    private val ids = listOf("s1", "s2", "s3", "v1", "mv2")
    private fun song(id: String) = Song(id, "Song $id", "Artist")

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(of: Any, name: String = "done") = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(null) as MutableMap<String, T>
    private fun <T> kept(of: Any) = field<T>(of)

    /** [id]'s link isn't here: asking for it waits for the answer the test gives (a bot check, no internet) */
    private fun failing(id: String): CompletableDeferred<Stream> {
        kept<Stream>(Streams).remove(id)
        return CompletableDeferred<Stream>().also { field<Deferred<Stream>>(Streams, "going")[id] = it }
    }

    /** made-up songs, their links and watch pages already here: nothing is asked of YouTube */
    private fun known() {
        val later = System.currentTimeMillis() / 1000 + 6 * 3600
        for (id in ids) {
            kept<Stream>(Streams)[id] = Stream(id, "Song $id", "", "", 240, 0, "", emptyList(), false, null, emptyList(), emptyList(), emptyList(), later, "test")
            kept<Pair<Long, Details>>(Infos)[InnerTube.hl + " " + id] = System.currentTimeMillis() to Details()
        }
    }

    private class Started(val app: AppState, val player: Player) {
        val pb get() = app.playback
        val queue get() = app.store.music.value.queue
        suspend fun settle() = delay(150)
        /** the player's own report, which reaches the app a moment later */
        suspend fun now(f: (PlayerState) -> PlayerState) { player.state.update(f); delay(50) }
    }

    /** the app started on [dir] (a second time: what the first one kept is read from its files) */
    private fun started(dir: File, body: suspend Started.() -> Unit) = runBlocking(Dispatchers.Main) {
        known()
        val pc = Computer(dir)
        val app = AppState(pc, Store(dir.toOkioPath()).also { s -> s.settings.update { it.copy(sponsor = false) } })
        try { Started(app, pc.player).body() } finally { YouTube.force = ""; app.store.music.flushNow(); app.scope.cancel() }
    }

    /** s1 and s2 played, the one at [at] paused [ms] in, and the app quit */
    private fun keptAt(dir: File, at: Int, ms: Long) = started(dir) {
        pb.playSongs(listOf(song("s1"), song("s2")), at); settle()
        now { it.copy(positionMs = ms, playing = false) }
        pb.close(keep = true)
    }

    @Test fun theQueueComesBackPausedWhereItWasLeft() {
        val dir = tmp.newFolder()
        started(dir) {
            pb.playSongs(listOf(song("s1"), song("s2"), song("s3")), 1); settle()
            pb.repeat = 1
            // paused 42 s into the second song: its place is kept then
            now { it.copy(positionMs = 42_000, playing = false) }
            val q = queue!!
            assertEquals(listOf("s1", "s2", "s3"), q.songs.map { it.id })
            assertEquals(1, q.at); assertEquals(42L, q.pos); assertEquals(1, q.repeat)
            // the app quits
            pb.close(keep = true)
        }
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            assertTrue(pb.music)
            assertEquals(listOf("s1", "s2", "s3"), pb.songs.map { it.id })
            assertEquals(1, pb.songAt); assertEquals(1, pb.repeat)
            // shown (the mini player and Now playing), but nothing loaded or asked for until Play
            assertEquals("s2", pb.video?.id); assertEquals("s2", pb.song?.id)
            assertTrue("it was loaded", player.loads.isEmpty())
            assertNull(pb.stream); assertFalse(pb.loading)
            // Now playing shows its place, not the empty player's 0:00; the car's Play doesn't skip it (it opens)
            assertEquals(42_000L, pb.waitingAtMs()); assertTrue(pb.opening())
            // what stays and quits again keeps its place
            pb.keepQueue()
            assertEquals(42L, queue!!.pos)
            // Play: from there
            app.player.play(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(42_000L, l.startMs); assertTrue(l.autoplay)
            assertNull(pb.waitingAtMs()); assertFalse(pb.opening())
        }
    }

    /** "Start radio" on the song that is on doesn't start it over (#687); on another song it plays that one */
    @Test fun theRadioOfTheSongPlayingGoesOnWithIt() = started(tmp.newFolder()) {
        pb.playSongs(listOf(song("s1"), song("s2"), song("s3")), 1); settle()
        now { it.copy(positionMs = 42_000) }
        assertEquals(1, player.loads.size)
        pb.playRadio(song("s2")); settle()
        assertEquals("the song was loaded again", 1, player.loads.size)
        assertEquals(42_000L, player.state.value.positionMs)
        assertEquals(0, pb.songAt); assertEquals("s2", pb.songs.first().id); assertFalse(pb.shuffle)
        assertFalse("the old queue stayed", pb.songs.getOrNull(1)?.id == "s3" && pb.songs.size == 2)
        pb.playRadio(song("s3")); settle()
        assertEquals(listOf("s2", "s3"), player.loads.map { it.id })
    }

    @Test fun shuffleAndAnotherSongAreKept() {
        val dir = tmp.newFolder()
        started(dir) {
            pb.playSongs(listOf(song("s1"), song("s2"), song("s3")), 0, shuffled = true); settle()
            pb.skipNext(); settle()
            val q = queue!!
            assertTrue(q.shuffle)
            assertEquals(1, q.at); assertEquals(pb.songs.map { it.id }, q.songs.map { it.id }); assertEquals(0L, q.pos)
        }
    }

    @Test fun stoppingTheMusicOrAVideoEndsIt() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1"), song("s2")), 0); settle()
            assertEquals("s1", queue?.songs?.first()?.id)
            pb.close(); settle()
            assertNull(queue)
            pb.playSongs(listOf(song("s1"), song("s2")), 0); settle()
            pb.open(Video("v1", "Video v1", lengthSec = 240)); settle()
            assertNull(queue)
            assertFalse(pb.resumeQueue())
        }
    }

    @Test fun nothingIsKeptInIncognitoOrWithHistoryOff() {
        started(tmp.newFolder()) {
            app.store.incognito.value = true
            pb.playSongs(listOf(song("s1")), 0); settle()
            assertNull(queue)
        }
        started(tmp.newFolder()) {
            app.store.settings.update { it.copy(historyOff = true) }
            pb.playSongs(listOf(song("s1")), 0); settle()
            assertNull(queue)
        }
        // the one kept before stays as it was: music or a video in incognito neither replaces nor ends it
        val dir = tmp.newFolder()
        started(dir) {
            pb.playSongs(listOf(song("s1"), song("s2")), 1); settle()
            pb.close(keep = true)
        }
        started(dir) {
            app.store.incognito.value = true
            // nor does it come back while history is off
            assertFalse(pb.resumeQueue())
            pb.playSongs(listOf(song("s3")), 0); settle()
            pb.open(Video("v1", "Video v1", lengthSec = 240)); settle()
            pb.close()
            assertEquals(listOf("s1", "s2"), queue?.songs?.map { it.id })
            app.store.incognito.value = false
            assertTrue(pb.resumeQueue())
            assertEquals("s2", pb.song?.id)
        }
    }

    @Test fun clearHistoryClearsIt() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1"), song("s2")), 0); settle()
            assertEquals("s1", queue?.songs?.first()?.id)
            app.store.clearHistory()
            assertNull(queue)
            // the music playing on isn't kept again: not when it pauses, goes on or the app quits
            now { it.copy(positionMs = 20_000, playing = false) }
            pb.skipNext(); settle()
            pb.close(keep = true)
            assertNull(queue)
            // a new queue is
            pb.playSongs(listOf(song("s3")), 0); settle()
            assertEquals("s3", queue?.songs?.single()?.id)
        }
    }

    @Test fun aLongRadioKeepsTheSongsAroundTheOnePlaying() {
        started(tmp.newFolder()) {
            pb.playSongs((0 until 400).map { if (it == 150) song("s1") else song("x$it") }, 150); settle()
            val q = queue!!
            assertEquals(300, q.songs.size); assertEquals(100, q.at); assertEquals("s1", q.songs[q.at].id)
        }
    }

    @Test fun retryInIncognitoDoesNotBorrowAStoredSongsPosition() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 70_000)
        started(dir) {
            app.store.incognito.value = true
            val answer = failing("s2")
            pb.playSongs(listOf(song("s2"))); settle()
            answer.completeExceptionally(java.io.IOException("offline")); settle()
            assertEquals(0L, pb.waitingAtMs())
            known()
            app.player.play(); settle()
            assertEquals(0L, player.loads.single().startMs)
            assertEquals(70L, queue!!.pos)
        }
    }

    @Test fun aFailedMethodSwitchKeepsThePlayingSongsLatestTime() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1"))); settle()
            now { it.copy(positionMs = 80_000, playing = true) }
            pb.playWith("ios")
            val answer = failing("s1")
            settle()
            answer.completeExceptionally(java.io.IOException("offline")); settle()
            assertNotNull(pb.error)
            now { it.copy(positionMs = 105_000, playing = false) }
            assertEquals(105L, queue!!.pos)
            known()
            pb.musicVideoOf = { "mv2" }
            pb.showVideo(); settle()
            assertEquals("mv2", player.loads.last().id)
            assertEquals(105_000L, player.loads.last().startMs)
            pb.close(keep = true)
            assertEquals(105L, queue!!.pos)
        }
    }

    @Test fun restartingTheSameSongAfterItsEndWaitsAtTheBeginning() {
        val dir = tmp.newFolder()
        started(dir) {
            pb.playSongs(listOf(song("s1"))); settle()
            now { it.copy(positionMs = 42_000, playing = false) }
            assertEquals(42L, queue!!.pos)
            now { it.copy(playing = true) }
            now { it.copy(positionMs = 240_000, playing = false, ended = true) }
            val answer = failing("s1")
            try {
                pb.playSongAt(0); settle()
                pb.close(keep = true)
                assertEquals(0L, queue!!.pos)
            } finally { answer.cancel() }
        }
        started(dir) {
            assertTrue(pb.resumeQueue(true)); settle()
            assertEquals(0L, player.loads.single().startMs)
        }
    }

    @Test fun aCancelledVideoLookupCannotDismissItsSuccessfulRetry() = started(tmp.newFolder()) {
        pb.playSongs(listOf(song("s2"))); settle()
        pb.playWith("ios")
        val song = failing("s2")
        settle()
        song.completeExceptionally(java.io.IOException("offline")); settle()
        assertNotNull(pb.error)
        known()
        val previous = CompletableDeferred<Unit>()
        val retry = CompletableDeferred<String?>()
        try {
            pb.musicVideoOf = {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { previous.await() }
                null
            }
            pb.showVideo(); settle()
            pb.hideVideo()
            pb.musicVideoOf = { retry.await() }
            pb.showVideo(); settle()
            previous.complete(Unit); settle()
            retry.complete("mv2"); settle()
            assertTrue(pb.withVideo)
            assertEquals("mv2", player.loads.last().id)
        } finally { previous.complete(Unit); retry.cancel() }
    }

    @Test fun anEndBeforeTheRequestDoesNotBlockAnExplicitPairedVideo() = started(tmp.newFolder()) {
        pb.playSongs(listOf(song("s2"))); settle()
        now { it.copy(positionMs = 240_000, playing = false, ended = true) }
        val answer = failing("s2")
        pb.playSongAt(0); settle()
        answer.completeExceptionally(java.io.IOException("offline")); settle()
        pb.musicVideoOf = { null }
        pb.showVideo(); settle()
        assertFalse(pb.withVideo)
        assertEquals(1, player.loads.size)
        known()
        pb.musicVideoOf = { "mv2" }
        pb.showVideo(); settle()
        assertTrue(pb.withVideo)
        assertEquals("mv2", player.loads.last().id)
        assertEquals(0L, player.loads.last().startMs)
    }

    @Test fun aNewEndOfTheSameSongTakesPrecedenceOverADelayedLookup() = started(tmp.newFolder()) {
        pb.playSongs(listOf(song("s2"))); settle()
        val stream = pb.stream!!
        now { it.copy(positionMs = 240_000, playing = false, ended = true) }
        val answer = failing("s2")
        pb.playSongAt(0); settle()
        val gate = CompletableDeferred<Unit>()
        pb.musicVideoOf = {
            gate.await()
            // The native player has ended but the state collector has not run yet.
            player.state.update { it.copy(positionMs = 240_000, playing = false, ended = true) }
            "mv2"
        }
        pb.showVideo(); settle()
        answer.complete(stream); settle()
        assertTrue(player.state.value.playing)
        pb.sleep(-1)
        gate.complete(Unit); settle()
        assertEquals(listOf("s2", "s2"), player.loads.map { it.id })
        assertTrue(player.state.value.ended)
        assertEquals(0L, pb.sleepAt)
    }

    @Test fun aLateMusicVideoCannotRestartAFinishedSong() = lateVideo(false)
    @Test fun aLateVideoAfterAFailedMethodChangeCannotRestartAFinishedSong() = lateVideo(true)

    private fun lateVideo(switchMethod: Boolean) = started(tmp.newFolder()) {
        val lookup = CompletableDeferred<String?>()
        pb.playSongs(listOf(song("s2"))); settle()
        if (switchMethod) {
            now { it.copy(positionMs = 80_000) }
            pb.playWith("ios")
            val answer = failing("s2")
            settle()
            answer.completeExceptionally(java.io.IOException("offline")); settle()
            assertNotNull(pb.error)
            known()
        }
        now { it.copy(positionMs = 239_000) }
        pb.musicVideoOf = { lookup.await() }
        pb.sleep(-1)
        pb.showVideo(); settle()
        now { it.copy(positionMs = 240_000, playing = false, ended = true) }
        assertEquals(0L, pb.sleepAt)
        lookup.complete("mv2"); settle()
        assertEquals(listOf("s2"), player.loads.map { it.id })
        assertTrue(player.state.value.ended)
    }

    @Test fun previousDuringPairLookupIsHonoredWhenTheVideoArrives() = started(tmp.newFolder()) {
        val lookup = CompletableDeferred<String?>()
        val answer = failing("s2")
        pb.playSongs(listOf(song("s2")), startSec = 70); settle()
        pb.musicVideoOf = { lookup.await() }
        pb.showVideo(); settle()
        answer.completeExceptionally(java.io.IOException("offline")); settle()
        pb.previous()
        lookup.complete("mv2"); settle()
        assertEquals("mv2", player.loads.single().id)
        assertEquals(0L, player.loads.single().startMs)
    }

    @Test fun aFailedVideoWithoutAPlayableSessionRetriesTheSong() = started(tmp.newFolder()) {
        val answer = failing("s2")
        pb.playSongs(listOf(song("s2"))); settle()
        pb.musicVideoOf = { "mv2" }
        pb.showVideo(); settle()
        now { it.copy(playing = false, error = "Load failed") }
        answer.completeExceptionally(java.io.IOException("offline")); settle()
        known()
        app.player.play(); settle()
        assertEquals(listOf("mv2", "s2"), player.loads.map { it.id })
    }

    @Test fun aPairedVideoUsesTheWaitingSongsStartAndKeepsControlAfterFailure() {
        started(tmp.newFolder()) {
            val answer = failing("s2")
            pb.playSongs(listOf(song("s2")), startSec = 70); settle()
            pb.musicVideoOf = { "mv2" }
            pb.showVideo(); settle()
            assertEquals(70_000L, player.loads.single().startMs)
            now { it.copy(positionMs = 85_000, playing = false) }
            answer.completeExceptionally(java.io.IOException("offline")); settle()
            assertFalse(pb.opening())
            val before = player.playCalls
            app.player.play(); settle()
            assertEquals(before + 1, player.playCalls)
            assertTrue(pb.withVideo)
            assertEquals("mv2", player.loads.single().id)
            assertEquals(85L, queue!!.pos)
            pb.previous(); settle()
            assertEquals(0L, player.state.value.positionMs)
            pb.hideVideo()
            known()
            app.player.play(); settle()
            assertEquals("s2", player.loads.last().id)
            assertEquals(0L, player.loads.last().startMs)
        }
    }

    @Test fun aPlayingMusicVideoKeepsItsOwnTimeWhileTheSongStillLoads() = pairedVideo(false)

    @Test fun restartingTheSongFromItsPairedVideoStartsAtZero() = pairedVideo(true)

    @Test fun pairedVideoProgressSurvivesTwoFailedSongLoads() = pairedVideo(false, retryFirst = true)

    private fun pairedVideo(restart: Boolean, retryFirst: Boolean = false) {
        started(tmp.newFolder()) {
            if (retryFirst) {
                val first = failing("s2")
                pb.playSongs(listOf(song("s2"))); settle()
                first.completeExceptionally(java.io.IOException("offline")); settle()
            }
            val answer = failing("s2")
            try {
                if (retryFirst) app.player.play() else pb.playSongs(listOf(song("s2")))
                settle()
                pb.musicVideoOf = { "mv2" }
                pb.showVideo(); settle()
                assertEquals("mv2", player.loads.single().id)
                now { it.copy(positionMs = 55_000, playing = false) }
                assertEquals(55L, queue!!.pos)
                if (restart) pb.playSongAt(0) else {
                    pb.hideVideo()
                    answer.completeExceptionally(java.io.IOException("offline")); settle()
                    assertEquals(55L, queue!!.pos)
                    if (retryFirst) {
                        known()
                        app.player.play(); settle()
                        assertEquals(55_000L, player.loads.last().startMs)
                    } else {
                        val retry = failing("s2")
                        try { app.player.play(); settle(); assertEquals(55L, queue!!.pos) } finally { retry.cancel() }
                    }
                }
                pb.close(keep = true)
                assertEquals(if (restart) 0L else 55L, queue!!.pos)
            } finally { answer.cancel() }
        }
    }

    @Test fun aSongPlayedToItsEndComesBackFromItsStart() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1")), 0); settle()
            now { it.copy(positionMs = 240_000, playing = false, ended = true) }
            pb.close(keep = true)
            assertEquals(0L, queue!!.pos)
        }
    }

    @Test fun aSongBroughtBackIsNotListenedToUntilItPlays() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 150_000)
        started(dir) {
            val count = app.store.settings.value.watchedCount
            // (the video's watch page notes what it suggests as it loads: that isn't learning)
            fun learned() = app.store.taste.value.copy(related = app.store.taste.value.related - "v1")
            val taste = learned()
            val recent = app.store.music.value.recent
            assertTrue(pb.resumeQueue()); settle()
            // a video opened before Play: the song waiting there wasn't heard, nor its watch page asked for
            pb.open(Video("v1", "Video v1", lengthSec = 240)); settle()
            assertEquals(count, app.store.settings.value.watchedCount)
            assertEquals(taste, learned())
            assertFalse(app.store.taste.value.related.containsKey("s2"))
            assertEquals(recent, app.store.music.value.recent)
        }
        started(dir) {
            pb.playSongs(listOf(song("s1"), song("s2")), 1, startSec = 150); settle()
            pb.close(keep = true)
        }
        started(dir) {
            val count = app.store.settings.value.watchedCount
            val taste = app.store.taste.value.kw
            assertTrue(pb.resumeQueue()); settle()
            app.player.play(); settle()
            assertEquals(150_000L, player.loads.single().startMs)
            // played on from there, it counts
            now { it.copy(positionMs = 160_000, playing = true) }
            pb.open(Video("v1", "Video v1", lengthSec = 240)); settle()
            assertEquals(count + 1, app.store.settings.value.watchedCount)
            assertNotEquals(taste, app.store.taste.value.kw)
        }
    }

    @Test fun notInSimpleMode() {
        val dir = tmp.newFolder()
        started(dir) {
            pb.playSongs(listOf(song("s1")), 0); settle()
            pb.close(keep = true)
        }
        started(dir) {
            app.store.settings.update { it.copy(simple = true) }
            assertFalse(pb.resumeQueue())
            assertNull(pb.video)
            // the car's Play still has it
            assertTrue(pb.resumeQueue(autoplay = true))
        }
    }

    @Test fun eachPersonHasTheirOwn() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1"), song("s2")), 1); settle()
            now { it.copy(positionMs = 30_000, playing = false) }
            val second = app.store.addPerson("Second")
            assertTrue(app.switchPerson(second)); settle()
            // nothing of the first person's plays for the second
            assertNull(queue); assertNull(pb.video)
            pb.playSongs(listOf(song("s3")), 0); settle()
            assertTrue(app.switchPerson("")); settle()
            // back: theirs, waiting where they left it
            assertEquals(listOf("s1", "s2"), pb.songs.map { it.id })
            assertEquals("s3", player.loads.last().id)
            app.player.play(); settle()
            val l = player.loads.last()
            assertEquals("s2", l.id); assertEquals(30_000L, l.startMs); assertTrue(l.autoplay)
            assertTrue(app.switchPerson(second)); settle()
            assertEquals(listOf("s3"), pb.songs.map { it.id })
        }
    }

    @Test fun playLoadsASongThatCouldNotLoad() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 70_000)
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            // Play with no internet (or a bot check): it says so, and nothing is in the player
            val answer = failing("s2")
            app.player.play(); settle()
            answer.completeExceptionally(YtError("Sign in to confirm you're not a bot", YtError.Kind.LOGIN)); settle()
            assertNotNull(pb.error); assertNull(pb.stream)
            assertTrue(player.loads.isEmpty())
            assertEquals("s2", pb.song?.id); assertEquals(70L, queue!!.pos)
            // Play again tries again, from the same place, instead of doing nothing
            known()
            app.player.play(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(70_000L, l.startMs); assertTrue(l.autoplay)
            assertNull(pb.error)
            // once loaded, Play is the player's own again
            now { it.copy(playing = false) }
            app.player.play(); settle()
            assertEquals(1, player.loads.size)
        }
    }

    @Test fun nowPlayingKeepsThePlaceWhileTheSongLoadsAndAfterItFailed() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 124_000)
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            assertEquals(124_000L, pb.waitingAtMs())
            // Play with no internet: while it asks (a few tries), Now playing still shows 2:04, not the empty player's 0:00
            val answer = failing("s2")
            app.player.play(); settle()
            assertTrue(pb.loading); assertNull(pb.songFailed())
            assertEquals(124_000L, pb.waitingAtMs())
            // it fails: still 2:04, and Now playing and the mini player say why
            answer.completeExceptionally(java.io.IOException("Unable to resolve host")); settle()
            assertNotNull(pb.error); assertFalse(pb.loading)
            assertEquals(124_000L, pb.waitingAtMs()); assertEquals("Unable to resolve host", pb.songFailed())
            // the next song while it loads: from its start, not the place of the one before
            known()
            app.player.play(); settle()
            now { it.copy(positionMs = 130_000) }
            assertNull(pb.waitingAtMs()); assertNull(pb.songFailed())
            pb.addToQueue(song("s3")); failing("s3")
            pb.skipNext(); settle()
            assertEquals("s3", pb.song?.id); assertTrue(pb.loading)
            assertEquals(0L, pb.waitingAtMs())
        }
    }

    @Test fun anotherPlaybackMethodAfterAFailedLoadKeepsThePlace() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 70_000)
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            val answer = failing("s2")
            app.player.play(); settle()
            answer.completeExceptionally(YtError("Sign in to confirm you're not a bot", YtError.Kind.LOGIN)); settle()
            assertNotNull(pb.error); assertTrue(player.loads.isEmpty())
            // the next step after a bot check: another way to play. It plays from where the song was, not from 0:00
            pb.playWith("ios"); known(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(70_000L, l.startMs); assertTrue(l.autoplay)
        }
    }

    @Test fun watchVideoOnASongWaitingLoadsItFromItsPlace() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 42_000)
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            pb.musicVideoOf = { if (it == "s2") "mv2" else null }
            // Watch video before Play: the song loads from its place, then its music video takes over from there
            pb.showVideo(); settle()
            assertEquals(listOf("s2", "mv2"), player.loads.map { it.id })
            assertEquals(42_000L, player.loads[0].startMs)
            assertTrue(player.loads[1].startMs >= 42_000L); assertTrue(player.loads[1].autoplay)
            assertEquals("s2", pb.stream?.id); assertTrue(pb.withVideo)
            // a pause while the music video plays keeps its place
            now { it.copy(positionMs = 55_000, playing = false) }
            assertEquals(55L, queue!!.pos)
            // and Play is the player's own: the song isn't loaded again from the old place
            app.player.play(); settle()
            assertEquals(2, player.loads.size)
        }
        started(dir) {
            // without a music video: the song with its own picture, from its place, once
            assertTrue(pb.resumeQueue()); settle()
            pb.musicVideoOf = { null }
            pb.showVideo(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(55_000L, l.startMs); assertTrue(pb.withVideo)
        }
    }

    @Test fun watchVideoOnASongThatCannotLoadWaitsAgain() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 42_000)
        started(dir) {
            assertTrue(pb.resumeQueue()); settle()
            pb.musicVideoOf = { "mv2" }
            val answer = failing("s2")
            pb.showVideo(); settle()
            answer.completeExceptionally(YtError("Sign in to confirm you're not a bot", YtError.Kind.LOGIN)); settle()
            // no music video in place of a song that didn't load: it waits, and Play tries again from its place
            assertTrue(player.loads.isEmpty()); assertFalse(pb.withVideo)
            known()
            app.player.play(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(42_000L, l.startMs)
        }
    }

    @Test fun previousOnASongWaitingStartsItOver() {
        val dir = tmp.newFolder()
        keptAt(dir, 0, 90_000)
        started(dir) {
            // the first song, 90 s in: back to its start, still waiting for Play
            assertTrue(pb.resumeQueue()); settle()
            pb.previous(); settle()
            assertTrue(player.loads.isEmpty()); assertEquals(0L, queue!!.pos); assertEquals(0L, pb.waitingAtMs())
            app.player.play(); settle()
            assertEquals(0L, player.loads.single().startMs)
        }
        keptAt(dir, 1, 90_000)
        started(dir) {
            // the second song, 90 s in: it starts over too, not the one before
            assertTrue(pb.resumeQueue()); settle()
            pb.previous(); settle()
            assertEquals("s2", pb.song?.id); assertTrue(player.loads.isEmpty())
            app.player.play(); settle()
            val l = player.loads.single()
            assertEquals("s2", l.id); assertEquals(0L, l.startMs)
        }
    }

    @Test fun aPausedReloadAfterPlayingIsNotAStop() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1")), 0); settle()
            now { it.copy(positionMs = 80_000, playing = false) }
            assertEquals(80L, queue!!.pos)
            // played on (on a TV), then casting stops: back on this device, paused, and the computer's player says
            // 0 until it has opened the file. The place stays
            now { it.copy(positionMs = 85_000, playing = true) }
            pb.replay(85_000, autoplay = false)
            now { it.copy(positionMs = 0, buffering = true, playing = false) }
            now { it.copy(positionMs = 0, buffering = false, playing = false) }
            assertEquals(80L, queue!!.pos)
        }
    }

    @Test fun anotherPlaybackMethodWhileItWaitsDoesNotPlayIt() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 50_000)
        started(dir) {
            val count = app.store.settings.value.watchedCount
            val recent = app.store.music.value.recent
            assertTrue(pb.resumeQueue()); settle()
            pb.playWith("ios"); known(); settle()
            assertTrue("it was loaded", player.loads.isEmpty())
            assertEquals("ios", app.store.settings.value.playMethod)
            // a video opened then: the song wasn't heard
            pb.open(Video("v1", "Video v1", lengthSec = 240)); settle()
            assertEquals(count, app.store.settings.value.watchedCount)
            assertEquals(recent, app.store.music.value.recent)
        }
    }

    @Test fun aSongLoadedPausedKeepsItsPlaceUntilThePlayerKnowsIt() {
        started(tmp.newFolder()) {
            pb.playSongs(listOf(song("s1"), song("s2")), 1); settle()
            now { it.copy(positionMs = 42_000, playing = false) }
            assertEquals(42L, queue!!.pos)
            // another way to play while paused: the computer's player reports no place until it has opened the file
            pb.playWith("ios"); known(); settle()
            assertFalse(player.loads.last().autoplay)
            now { it.copy(positionMs = 0, buffering = true) }
            now { it.copy(positionMs = 0, buffering = false, playing = false) }
            assertEquals(42L, queue!!.pos)
            // a real pause after playing still keeps its place
            now { it.copy(positionMs = 42_000, playing = true) }
            now { it.copy(positionMs = 61_000, playing = false) }
            assertEquals(61L, queue!!.pos)
        }
    }

    @Test fun anOlderFileHasNoQueue() {
        val dir = tmp.newFolder()
        File(dir, "music.json").writeText("""{"recent":[{"id":"s1","title":"Song s1"}],"lastWasMusic":true}""")
        started(dir) {
            assertNull(queue)
            assertEquals("s1", app.store.music.value.recent.single().id)
            assertFalse(pb.resumeQueue())
            assertNull(pb.video)
        }
    }

    /** Android's: its player is made on first use and asks the app state for a setting then */
    private class AsksBack(dir: File) : Platform by Computer(dir) {
        var made = 0
        val state: AppState by lazy {
            check(++made == 1) { "the app state was made again while it was being made" }
            AppState(this, Store(dataDir))
        }
        val own = Player()
        override val player: VideoPlayer get() { state; return own }
    }

    /** the app's state never asks for the player while it is being made: on Android that made it again, endlessly (every start crashed) */
    @Test fun theAppStartsWhenItsPlayerAsksForTheAppState() {
        val dir = tmp.newFolder()
        keptAt(dir, 1, 63_000)
        runBlocking(Dispatchers.Main) {
            known()
            val pc = AsksBack(dir)
            val app = pc.state
            try {
                assertEquals(1, pc.made)
                // and Play still loads the song waiting, from its place
                assertTrue(app.playback.resumeQueue())
                app.player.play(); delay(150)
                assertEquals(63_000L, pc.own.loads.single().startMs)
            } finally { YouTube.force = ""; app.store.music.flushNow(); app.scope.cancel() }
        }
    }
}
