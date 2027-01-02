package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.text.AnnotatedString
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.SearchOptions
import app.tubehaus.engine.SearchRefine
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

/** on a TV, a page opened over one of its own kind is a page of its own: not the last one's words, header or place */
class TvPageTest {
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

    private class Tv(dir: File) : Platform {
        override val name = "desktop"
        override val tv = true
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

    /** #797: the words typed on the TV live in the page, not in Screen.Search(). */
    @Test fun backFromAVideoKeepsTheWordsTypedOnTheTv() {
        SwingUtilities.invokeAndWait {
            val dir = tmp.newFolder()
            val platform = Tv(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            app.whoAsked = true
            app.go(Screen.Search())
            val scene = ImageComposeScene(1280, 720)
            var t = 0L
            fun frames() = repeat(5) { Snapshot.sendApplyNotifications(); scene.render(t++ * 20_000_000L) }
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { TubeTheme(2) { TvApp(app) } } }
                frames()
                // Read the real field as in SkipSilenceTest. Stay on the UI thread so no suggestions are fetched.
                fun Any.field(name: String): Any = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
                val root = scene.field("scene").field("mainOwner")
                val owner = root.javaClass.getMethod("getSemanticsOwner").invoke(root) as SemanticsOwner
                fun field() = owner.getAllSemanticsNodes(mergingEnabled = true).single { SemanticsActions.SetText in it.config }.config
                field()[SemanticsActions.SetText].action!!(AnnotatedString("trains"))
                frames()
                app.go(Screen.Watch("one")); frames()
                app.go(Screen.Watch("two")); frames()
                app.back(hooks = false); frames()
                assertEquals(Screen.Search(), app.current)
                assertEquals("trains", field()[SemanticsProperties.EditableText].text)
            } finally { scene.close(); app.scope.cancel() }
        }
    }

    /** a second search with other words, then Back: which searches were asked for (their results are kept, so nothing goes to YouTube) */
    // 3.0's TV search page asks YouTube itself, not through the search memos this counts; key(cur) in TvApp keeps each page its own
    @org.junit.Ignore("3.0: TvSearch has its own state, not SearchMemo")
    @Test fun aSecondSearchShowsItsOwnResults() {
        var out: Result<List<String>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Tv(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            val asked = mutableListOf<String>()
            for (q in listOf("cats", "dogs")) {
                val pager = Pager<Item>({ asked += q; Page(emptyList(), null) }, { Page(emptyList(), null) })
                app.searchMemos[q] = SearchMemo(q, SearchOptions(), SearchRefine(), pager, 0, 0, app.searchRun)
            }
            app.stack.clear(); app.stack.add(Screen.Search("cats"))
            val scene = ImageComposeScene(1280, 720)
            fun frames() = repeat(5) { Snapshot.sendApplyNotifications(); scene.render(it * 20_000_000L) }
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { TvApp(app) } }
                frames()
                app.go(Screen.Search("dogs")); frames()
                app.back(); frames()
                asked.toList()
            } finally { scene.close(); app.scope.cancel() }
        } }
        // before: the second search's page went on with the first one's words, and "dogs" was never asked for
        assertEquals(listOf("cats", "dogs"), out!!.getOrThrow())
    }

    private fun drawn(people: Int, name: String, use: (AppState, ImageComposeScene, () -> Unit) -> Unit) {
        var out: Result<Unit>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Tv(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            app.whoAsked = true
            if (people > 1) { app.store.people.update { it.copy(firstName = "Anna") }; app.store.addPerson("Ben") }
            val scene = ImageComposeScene(1280, 720)
            var t = 0L
            fun frames() = repeat(20) { Snapshot.sendApplyNotifications(); scene.render(t++ * 20_000_000L) }
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { TubeTheme(2) {
                    if (app.whoAgain) WhoIsWatching(app, app.store.people.value)
                    else androidx.compose.foundation.layout.Row { for (o in listOf(true, false)) TvRail(app, Screen.Home, androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }, o, {}, {}) }
                } } }
                frames()
                File("build/shots").mkdirs()
                File("build/shots/$name.png").writeBytes(scene.render(t++ * 20_000_000L).encodeToData()!!.bytes)
                use(app, scene, ::frames)
            } finally { scene.close(); app.scope.cancel() }
        } }
        out!!.getOrThrow()
    }

    private fun ImageComposeScene.click(x: Float, y: Float) {
        val at = androidx.compose.ui.geometry.Offset(x, y)
        sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, at, buttons = androidx.compose.ui.input.pointer.PointerButtons(isPrimaryPressed = true), button = androidx.compose.ui.input.pointer.PointerButton.Primary)
        sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, at, button = androidx.compose.ui.input.pointer.PointerButton.Primary)
    }

    /** the menu says who uses the TV, at its top, and asks "Who's watching?" again from there (#671) */
    @Test fun theMenuSwitchesPeople() = drawn(2, "rail2") { app, scene, frames ->
        scene.click(120f, 108f); frames()
        assertEquals(true, app.whoAgain)
        File("build/shots/who.png").writeBytes(scene.render(9_000_000_000L).encodeToData()!!.bytes)
    }

    @Test fun withOnePersonTheMenuIsAsBefore() = drawn(1, "rail1") { app, scene, frames ->
        scene.click(120f, 108f); frames()
        assertEquals(false, app.whoAgain)
    }

    /** Back from there changes nothing */
    @Test fun backFromTheQuestionStays() {
        var out: Result<Pair<Boolean, String>>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val dir = tmp.newFolder()
            val platform = Tv(dir)
            val app = AppState(platform, Store(dir.toOkioPath()))
            app.store.addPerson("Ben")
            app.whoAsked = true; app.whoAgain = true
            val scene = ImageComposeScene(1280, 720)
            try {
                scene.setContent { CompositionLocalProvider(LocalPlatform provides platform) { TvApp(app) } }
                repeat(3) { Snapshot.sendApplyNotifications(); scene.render(it * 20_000_000L) }
                assertEquals("Back is taken", true, app.back())
                app.whoAgain to app.store.people.value.current
            } finally { scene.close(); app.scope.cancel() }
        } }
        assertEquals(false to "", out!!.getOrThrow())
    }

    /** the menu's Search with a search open goes back to it, as Home goes back to Home: the words and results stay */
    @Test fun theMenusSearchKeepsTheSearch() {
        assertEquals(Screen.Search("cats"), railTarget(Screen.Search(), Screen.Search("cats")))
        assertEquals(Screen.Search(), railTarget(Screen.Search(), Screen.Home))
        assertEquals(Screen.Home, railTarget(Screen.Home, Screen.Search("cats")))
    }
}
