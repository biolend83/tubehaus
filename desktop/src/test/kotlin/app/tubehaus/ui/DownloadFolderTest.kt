package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.Store
import app.tubehaus.data.storeJson
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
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
import java.net.URI
import javax.swing.SwingUtilities

/** downloads are one list for everyone on the device, and so is their folder (#525) */
class DownloadFolderTest {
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

    private fun <T> ui(f: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun start(dir: File, first: AppState? = null) = ui { AppState(Computer(dir), first?.store ?: Store(dir.toOkioPath()), first).also { it.offline } }

    private val a = "aaaaaaaaaaa"
    private val b = "bbbbbbbbbbb"
    private val c = "ccccccccccc"
    /** what is in their files */
    private val text = mapOf(a to "a", b to "bb", c to "ccc")
    private lateinit var dir: File
    private lateinit var mine: File
    private lateinit var theirs: File
    private val home get() = File(dir, "offline")

    /** as 2.9.0 left it: the first person's [a] in their folder, the second one's [b] in another, [c] in the app's own */
    private fun old(): String {
        dir = tmp.newFolder(); mine = tmp.newFolder(); theirs = tmp.newFolder()
        File(mine, "Same.mp4").writeText("a"); File(theirs, "Same.mp4").writeText("bb")
        File(home, c).mkdirs(); File(home, "$c/C.mp4").writeText("ccc")
        fun saved(id: String, file: String) = id to SavedFile(18, "video/mp4", "avc1", height = 360, file = file, size = text.getValue(id).length.toLong()).let { SavedVideo(id, id, video = it, audio = it) }
        File(home, "index.json").writeText(storeJson.encodeToString(OfflineIndex.serializer(),
            OfflineIndex(mapOf(saved(a, "Same.mp4"), saved(b, "Same.mp4"), saved(c, "$c/C.mp4")))))
        val s = Store(dir.toOkioPath())
        val second = s.addPerson("Second")
        s.settings.update { it.copy(offlineDir = mine.absolutePath) }
        s.switchPerson(second)
        s.settings.update { it.copy(offlineDir = theirs.absolutePath) }
        s.switchPerson("")
        return second
    }

    private fun AppState.ids() = offline.saved.value.items.keys.sorted()
    /** what is in the file each one plays from */
    private fun AppState.played() = offline.saved.value.items.keys.associateWith { id -> offline.stream(id)?.hls?.let { File(URI(it)).readText() } }
    private fun AppState.pruned() = runBlocking { offline.prune().join() }

    @Test fun anotherPersonLeavesTheListAsItIs() {
        dir = tmp.newFolder(); mine = tmp.newFolder()
        val app = start(dir)
        assertTrue(runBlocking { app.offline.moveTo(mine.absolutePath) })
        File(mine, "A.mp4").writeText("a")
        val f = SavedFile(18, "video/mp4", "avc1", height = 360, file = "A.mp4")
        ui { app.store.flush() }
        val index = File(home, "index.json")
        index.writeText(storeJson.encodeToString(OfflineIndex.serializer(), storeJson.decodeFromString(OfflineIndex.serializer(), index.readText())
            .copy(items = mapOf(a to SavedVideo(a, a, video = f, audio = f)))))
        val next = start(dir)
        ui { next.switchPerson(next.store.addPerson("Second")) }
        assertEquals(mine.absolutePath, next.offline.folder)
        next.pruned()
        assertEquals(mapOf(a to "a"), next.played())
        // a file that is really gone still goes off it
        File(mine, "A.mp4").delete()
        next.pruned()
        assertEquals(emptyList<String>(), next.ids())
    }

    /** the first start after the update, whoever uses the app then */
    @Test fun everyonesDownloadsAreFound() {
        for (asSecond in listOf(false, true)) {
            val second = old()
            if (asSecond) Store(dir.toOkioPath()).switchPerson(second)
            val app = start(dir)
            assertEquals((if (asSecond) theirs else mine).absolutePath, app.offline.folder)
            app.pruned()
            assertEquals(text, app.played())
        }
    }

    /** a person who never picked a folder doesn't turn the one that was picked off */
    @Test fun theFolderSomeonePickedStays() {
        val second = old()
        Store(dir.toOkioPath()).let { s -> s.switchPerson(second); s.settings.update { it.copy(offlineDir = "") }; s.flush() }
        val app = start(dir)
        assertEquals(mine.absolutePath, app.offline.folder)
        app.pruned()
        assertEquals(listOf(a, b, c), app.ids())
    }

    @Test fun aFolderThatIsNotThereNowIsWaitedFor() {
        old()
        File(theirs, "Same.mp4").renameTo(File(theirs, "B.mp4"))
        val index = File(home, "index.json")
        index.writeText(index.readText().let { t -> t.substringBefore("\"$b\":") + "\"$b\":" + t.substringAfter("\"$b\":").replaceFirst("Same.mp4", "B.mp4").replaceFirst("Same.mp4", "B.mp4") })
        val away = File(theirs.parentFile, "away")
        assertTrue(theirs.renameTo(away))
        val app = start(dir)
        app.pruned()
        assertEquals(listOf(a, b, c), app.ids())
        assertEquals(text + (b to null), app.played())
        assertTrue(away.renameTo(theirs))
        app.pruned()
        assertEquals(text, app.played())
    }

    /** someone's settings are held at the start: nothing goes off the list until they can be read */
    @Test fun settingsThatCannotBeRead() {
        val second = old()
        val s = File(dir, "people/$second/settings.json")
        val away = File(dir, "away.json")
        assertTrue(s.renameTo(away)); s.mkdir()
        File(mine, "Same.mp4").delete()
        val app = start(dir)
        app.pruned()
        assertEquals(listOf(a, b, c), app.ids())
        assertFalse(runBlocking { app.offline.moveTo(tmp.newFolder().absolutePath) })
        s.delete(); assertTrue(away.renameTo(s))
        app.pruned()
        assertEquals("bb", app.played()[b])
    }

    /** picking a folder brings the ones in other folders along, and writes over nothing */
    @Test fun pickingAFolderGathersThem() {
        old()
        val app = start(dir)
        val to = tmp.newFolder()
        File(to, "Same.mp4").writeText("the user's own")
        assertTrue(runBlocking { app.offline.moveTo(to.absolutePath) })
        assertEquals(text, app.played())
        assertEquals("the user's own", File(to, "Same.mp4").readText())
        assertEquals(0, mine.list()!!.size + theirs.list()!!.size)
        // at once on disk, and back into the app's own
        val after = start(dir)
        assertEquals(to.absolutePath, after.offline.folder)
        assertEquals(text, after.played())
        assertTrue(runBlocking { after.offline.moveTo(home.absolutePath) })
        assertEquals(text, after.played())
        assertEquals(home.absolutePath, after.offline.folder)
        ui { after.offline.remove(b) }
        runBlocking { kotlinx.coroutines.delay(500) }
        assertEquals(text - b, after.played())
    }

    @Test fun windowsShareTheListAndTheFolder() {
        old()
        val app = start(dir)
        val other = start(dir, app)
        val to = tmp.newFolder()
        assertTrue(runBlocking { app.offline.moveTo(to.absolutePath) })
        assertEquals(to.absolutePath, other.offline.folder)
        ui { other.offline.remove(a) }
        assertEquals(listOf(b, c), app.ids())
    }
}
