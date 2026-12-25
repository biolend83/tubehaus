package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** another person picked: theirs comes out; when this one's things can't be put away, they stay and the window lives on */
class PersonSwitchTest {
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

    /** picks a second person; returns what came back ("done" or "cancel") and whether they use the app now */
    private fun pick(before: (File) -> Unit): Pair<String, Boolean> {
        var out: Result<Pair<String, Boolean>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val app = AppState(Computer(dir), Store(dir.toOkioPath()))
            val id = app.store.addPerson("Second")
            before(dir)
            var tick by mutableIntStateOf(0)
            var drawn = 0
            var said = ""
            val scene = ImageComposeScene(400, 300)
            try {
                scene.setContent {
                    val now = tick
                    SideEffect { drawn = now }
                    PersonSwitch(app, id, cancel = { said += "cancel" }) { said += "done" }
                }
                scene.render()
                for (n in 1..3) { tick = n; Snapshot.sendApplyNotifications(); scene.render() }
                assertEquals("the window stopped drawing", 3, drawn)
                said to (app.store.people.value.current == id)
            } finally { scene.close(); app.scope.cancel() }
        } }
        return out!!.getOrThrow()
    }

    /** Home, the pages left and the searches were the last person's, whose PIN keeps them from others */
    @Test fun nothingOfTheLastPersonIsLeftToSee() = SwingUtilities.invokeAndWait {
        val app = tmp.newFolder().let { AppState(Computer(it), Store(it.toOkioPath())) }
        try {
            val v = Video("aaaaaaaaaaa", "Seen by the first")
            val second = app.store.addPerson("Second")
            runBlocking { app.saveHomeSnap(listOf(v)) }
            HomeCache.items.add(v); HomeCache.at = 1; TvHomeCache.rec.add(v); TvHomeCache.at = 1
            app.ahead.add(Screen.Search("first")); app.keptPages["first"] = v; app.channelTabs["first"] = "videos"; app.discover = true
            val built = app.reload.value
            assertTrue(app.switchPerson(second))
            assertEquals(0, HomeCache.items.size + TvHomeCache.rec.size + app.ahead.size + app.keptPages.size + app.channelTabs.size)
            assertEquals(0L to 0L, HomeCache.at to TvHomeCache.at)
            assertFalse(app.discover)
            assertTrue("the page open stays as it was", app.reload.value > built)
            // the Home kept on disk is shown to the one it was made for
            assertEquals(emptyList<Video>(), runBlocking { app.readHomeSnap() })
            app.switchPerson("")
            assertEquals(listOf(v.id), runBlocking { app.readHomeSnap() }.map { it.id })
            // one kept before it said whose it is: anyone's, so nobody's
            okio.FileSystem.SYSTEM.write(app.platform.cacheDir / "home.json") { writeUtf8("""{"videos":[{"id":"${v.id}"}]}""") }
            assertEquals(emptyList<Video>(), runBlocking { app.readHomeSnap() })
        } finally { app.scope.cancel(); forgetHome(); forgetTvHome() }
    }

    /** leaving the bell's page marks it read: for whoever had it open, not for the next person */
    @Test fun theNextPersonsBellIsNotRead() = SwingUtilities.invokeAndWait {
        for (switch in listOf(false, true)) {
            val app = tmp.newFolder().let { AppState(Computer(it), Store(it.toOkioPath())) }
            val second = app.store.addPerson("Second")
            val scene = ImageComposeScene(400, 300)
            try {
                scene.setContent { NotificationsScreen(app) }
                scene.render()
                if (switch) app.switchPerson(second)
            } finally { scene.close(); app.scope.cancel() }
            assertEquals(!switch, app.store.settings.value.notifSeen > 0)
        }
    }

    @Test fun closedWindowsReleaseTheirSettingsCollectors() = runBlocking {
        val dir = tmp.newFolder()
        val app = withContext(Dispatchers.Main) { AppState(Computer(dir), Store(dir.toOkioPath())) }
        val subscribers = (app.store.settings.state as MutableStateFlow<*>).subscriptionCount
        val children = mutableListOf<AppState>()
        try {
            // The store's persistence job and the primary playback collector.
            withTimeout(5_000) { subscribers.first { it == 2 } }
            withContext(Dispatchers.Main) {
                repeat(20) { children += AppState(Computer(dir), app.store, app) }
            }
            withTimeout(5_000) { subscribers.first { it == 22 } }
            withContext(Dispatchers.Main) {
                children.forEach { it.playback.close(); it.gone() }
            }
            assertTrue(children.none { it.scope.isActive })
            withTimeout(5_000) { subscribers.first { it == 2 } }
            assertTrue(app.scope.isActive)
        } finally {
            children.forEach { it.scope.cancel() }
            app.scope.cancel()
        }
    }

    /** a video playing in another window would go into the next person's history */
    @Test fun everyWindowLeavesItsVideo() = SwingUtilities.invokeAndWait {
        val dir = tmp.newFolder()
        val app = AppState(Computer(dir), Store(dir.toOkioPath()))
        val other = AppState(Computer(dir), app.store, app)
        val closed = AppState(Computer(dir), app.store, app).also { it.gone() }
        try {
            for (w in listOf(app, other, closed)) w.stack.add(Screen.Watch("aaaaaaaaaaa"))
            other.switchPerson(app.store.addPerson("Second"))
            assertEquals(listOf(1, 1, 2), listOf(app, other, closed).map { it.stack.size })
        } finally { for (w in listOf(app, other, closed)) w.scope.cancel() }
    }

    @Test fun theOtherPersonComesOut() = assertEquals("done" to true, pick { })

    // a file where the first person's folder should go: nothing can be written into it
    @Test fun thisPersonStaysWhenTheirThingsCannotBePutAway() =
        assertEquals("cancel" to false, pick { File(it, "people").apply { mkdirs() }.resolve("_first").writeText("") })
}
