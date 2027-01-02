package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Song
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** Settings → Keep music apart: liked songs and liked videos have nothing to do with each other (Discord) */
class SongLikesTest {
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

    private fun with(test: (AppState) -> Unit) {
        var out: Result<Unit>? = null
        SwingUtilities.invokeAndWait {
            val dir = tmp.newFolder()
            val app = AppState(Computer(dir), Store(dir.toOkioPath()))
            out = runCatching { test(app) }
            app.scope.cancel()
        }
        out!!.getOrThrow()
    }

    private val song = Song("abcdefghijk", "Title", "Artist")

    @Test fun usuallyALikedSongIsALikedVideo() = with { app ->
        toggleSongLike(app, song)
        assertTrue(app.store.inList("likes", song.id))
        assertTrue(songLiked(app, song.id))
        toggleSongLike(app, song)
        assertFalse(app.store.inList("likes", song.id))
    }

    @Test fun apartTheyAreTwoLists() = with { app ->
        app.store.settings.update { it.copy(musicApart = true) }
        toggleSongLike(app, song)
        assertTrue(songLiked(app, song.id))
        assertFalse(app.store.inList("likes", song.id))
        // liked as a video: that says nothing about the song, and the song's heart leaves it alone
        app.store.setInList("likes", Video(song.id, "Title"), true)
        toggleSongLike(app, song)
        assertFalse(songLiked(app, song.id))
        assertTrue(app.store.inList("likes", song.id))
        assertEquals(0, app.store.music.value.liked.size)
    }
}
