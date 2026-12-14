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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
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
