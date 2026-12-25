package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Details
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Song
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** Settings → Music → Skip silence (#491): kept, for songs only, and offered only where the player can do it (Android) */
class SkipSilenceTest {
    @get:Rule val tmp = TemporaryFolder()

    /** [skips]: each time the app asked to skip silence or not */
    private class Player(override val canSkipSilence: Boolean) : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        val skips = mutableListOf<Boolean>()
        override fun setSkipSilence(on: Boolean) { skips += on }
        override fun load(s: Stream, o: PlayOptions) { state.value = PlayerState(videoId = s.id, playing = o.autoplay, durationMs = 240_000) }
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

    private class Computer(dir: File, can: Boolean) : Platform {
        override val name = "desktop"
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Player(can)
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    /** made-up videos with their links and watch pages already here, as in PlayWithTest: nothing is asked of YouTube */
    @Suppress("UNCHECKED_CAST")
    private fun known() {
        fun <T> kept(of: Any) = of.javaClass.getDeclaredField("done").apply { isAccessible = true }.get(null) as MutableMap<String, T>
        val later = System.currentTimeMillis() / 1000 + 6 * 3600
        for (id in listOf("v1", "s1")) {
            kept<Stream>(Streams)[id] = Stream(id, "Video $id", "", "", 240, 0, "", emptyList(), false, null, emptyList(), emptyList(), emptyList(), later, "test")
            kept<Pair<Long, Details>>(Infos)[InnerTube.hl + " " + id] = System.currentTimeMillis() to Details()
        }
    }

    @Test fun theSettingIsKept() {
        val dir = tmp.newFolder().toOkioPath()
        Store(dir).settings.apply { update { it.copy(skipSilence = true) }; flushNow() }
        assertTrue(Store(dir).settings.value.skipSilence)
    }

    /** a song skips silence when it is on, a video never does, and turning it off works on the song playing now */
    @Test fun onlySongsSkipSilence() = runBlocking(Dispatchers.Main) {
        known()
        val dir = tmp.newFolder()
        val pc = Computer(dir, true)
        val app = AppState(pc, Store(dir.toOkioPath()).also { s -> s.settings.update { it.copy(sponsor = false, skipSilence = true) } })
        val pb = app.playback
        val skips = pc.player.skips
        try {
            pb.playSongs(listOf(Song("s1", "Song", "Artist")), 0); delay(150)
            assertTrue("a song", skips.last())
            pb.open(Video("v1", "Video v1", lengthSec = 240)); delay(150)
            assertFalse("a video after it", skips.last())
            pb.playSongs(listOf(Song("s1", "Song", "Artist")), 0); delay(150)
            assertTrue("a song again", skips.last())
            app.store.settings.update { it.copy(skipSilence = false) }; delay(150)
            assertFalse("turned off while the song plays", skips.last())
            app.store.settings.update { it.copy(skipSilence = true) }; delay(150)
            assertTrue("on again", skips.last())
            pb.close(); delay(150)
            assertFalse("closed: a Short loads straight on the player", skips.last())
        } finally { app.scope.cancel() }
    }

    /** the texts on screen, from the scene's semantics: ImageComposeScene has no test API of its own */
    private fun texts(scene: ImageComposeScene): List<String> {
        fun Any.field(name: String): Any = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        val owner = scene.field("scene").field("mainOwner")
        val sem = owner.javaClass.getMethod("getSemanticsOwner").invoke(owner) as SemanticsOwner
        return sem.getAllSemanticsNodes(mergingEnabled = false).flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    }

    /** Settings → Music as drawn for a player that [can] skip silence, or not */
    private fun musicSettings(can: Boolean): List<String> {
        var out: Result<List<String>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Computer(dir, can)
            val app = AppState(platform, Store(dir.toOkioPath()))
            val scene = ImageComposeScene(800, 3000)
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { SettingsPageScreen(app, "music") } }
                repeat(5) { Snapshot.sendApplyNotifications(); scene.render(it * 20_000_000L) }
                texts(scene)
            } finally { scene.close(); app.scope.cancel() }
        } }
        return out!!.getOrThrow()
    }

    @Test fun theSwitchIsOnlyWhereThePlayerCanSkip() {
        val with = musicSettings(true)
        assertTrue("the music settings drawn", "Sound only for music" in with)
        assertTrue("Skip silence", "Skip silence" in with)
        val without = musicSettings(false)
        assertTrue("the music settings drawn", "Sound only for music" in without)
        assertFalse("Skip silence where the player can't", "Skip silence" in without)
        // the player the app drives asks this device's own
        val scope = kotlinx.coroutines.MainScope()
        try {
            assertTrue(SwitchPlayer(Player(true), scope).canSkipSilence)
            assertFalse(SwitchPlayer(Player(false), scope).canSkipSilence)
        } finally { scope.cancel() }
    }
}
