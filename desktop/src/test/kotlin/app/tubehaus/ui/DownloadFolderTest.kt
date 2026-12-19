package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.JsonFile
import app.tubehaus.data.Store
import app.tubehaus.data.storeJson
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    private fun start(dir: File, first: AppState? = null) = ui { AppState(Computer(dir), first?.store ?: Store(dir.toOkioPath()), first).also { it.offline } }.also { it.pruned() }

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
    private fun old(people: Boolean = true): String {
        dir = tmp.newFolder(); mine = tmp.newFolder(); theirs = tmp.newFolder()
        File(mine, "Same.mp4").writeText("a"); File(theirs, "Same.mp4").writeText("bb")
        File(home, c).mkdirs(); File(home, "$c/C.mp4").writeText("ccc")
        fun saved(id: String, file: String) = id to SavedFile(18, "video/mp4", "avc1", height = 360, file = file, size = text.getValue(id).length.toLong()).let { SavedVideo(id, id, video = it, audio = it) }
        File(home, "index.json").writeText(storeJson.encodeToString(OfflineIndex.serializer(),
            OfflineIndex(mapOf(saved(a, "Same.mp4"), saved(b, "Same.mp4"), saved(c, "$c/C.mp4")) - (if (people) emptySet() else setOf(b)))))
        val s = Store(dir.toOkioPath())
        if (!people) { s.settings.update { it.copy(offlineDir = mine.absolutePath) }; s.flush(); return "" }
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
        old(people = false)
        val next = start(dir)
        ui { next.switchPerson(next.store.addPerson("Second")) }
        assertEquals(mine.absolutePath, next.offline.folder)
        next.pruned()
        assertEquals(text - b, next.played())
        // a file that is really gone still goes off it
        File(mine, "Same.mp4").delete()
        next.pruned()
        assertEquals(listOf(c), next.ids())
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

    /** the captions are in the video's own folder, also when the video is straight in the user's */
    @Test fun captionsComeAlong() {
        old()
        File(mine, a).mkdirs(); File(mine, "$a/captions.vtt").writeText("WEBVTT")
        val index = File(home, "index.json")
        val was = storeJson.decodeFromString(OfflineIndex.serializer(), index.readText())
        index.writeText(storeJson.encodeToString(OfflineIndex.serializer(), was.copy(items = was.items + (a to was.items.getValue(a).copy(caption = SavedCaption("en", "English", "$a/captions.vtt"))))))
        val app = start(dir)
        assertTrue(runBlocking { app.offline.moveTo(tmp.newFolder().absolutePath) })
        assertEquals(1, app.offline.stream(a)!!.captions.size)
        assertEquals(0, mine.list()!!.size)
    }

    /** a video's own folder picked: everything was moved into itself and gone */
    @Test fun aVideosOwnFolderIsRefused() {
        old()
        val app = start(dir)
        assertFalse(runBlocking { app.offline.moveTo(File(home, c).absolutePath) })
        assertEquals(text, app.played())
    }

    /** a folder that can't take one of them: all are back where they were */
    @Test fun aMoveThatFailsIsUndone() {
        old()
        val to = tmp.newFolder()
        val inTheWay = File(to, "$c/C.mp4").apply { mkdirs() }
        File(inTheWay, "x").writeText("")
        inTheWay.setWritable(false)
        Assume.assumeFalse(inTheWay.canWrite())      // (Windows, or root)
        val app = start(dir)
        assertFalse(runBlocking { app.offline.moveTo(to.absolutePath) })
        assertEquals(text, app.played())
        assertEquals(mine.absolutePath, app.offline.folder)
        app.pruned()
        assertEquals(listOf(a, b, c), app.ids())
        inTheWay.setWritable(true)
    }

    /** Downloads opened while files are on their way to another folder */
    @Test fun lookingWhileTheyMoveTakesNothingOff() {
        old()
        val app = start(dir)
        val other = start(dir, app)
        for (to in List(20) { tmp.newFolder() }) {
            val looks = List(20) { if (it % 2 == 0) app.offline.prune() else other.offline.prune() }
            assertTrue(runBlocking { app.offline.moveTo(to.absolutePath).also { looks.forEach { l -> l.join() } } })
            assertEquals(text, app.played())
        }
    }

    /** "Save as one file": one that is a file in the user's folder already stays, and nothing of theirs is written over */
    @Test fun savingAsOneFileDeletesNothing() {
        old()
        val app = start(dir)
        fun export(id: String) = LinkedBlockingQueue<String>().let { q -> app.offline.export(id) { q.put(it ?: "") }; q.poll(10, TimeUnit.SECONDS) }
        File(mine, "$c.mp4").writeText("the user's own")
        assertEquals(File(mine, "Same.mp4").absolutePath, export(a))
        assertEquals(File(mine, "$c (2).mp4").absolutePath, export(c))
        File(mine, "$c.mp4").renameTo(File(mine, "own.mp4")); File(mine, "$c (2).mp4").renameTo(File(mine, "$c.mp4"))
        assertEquals("no second copy", File(mine, "$c.mp4").absolutePath, export(c))
        // (Windows' rename doesn't write over a file: the copy goes first)
        File(mine, "$c.mp4").delete(); File(mine, "own.mp4").renameTo(File(mine, "$c.mp4"))
        assertEquals("the user's own", File(mine, "$c.mp4").readText())
        assertEquals(text, app.played())
    }

    /** deleted in a file app just before the folder is changed: the user's own file of that name isn't taken for it */
    @Test fun aDeletedOneIsNotSomeoneElsesFile() {
        old()
        File(mine, a).mkdirs(); File(mine, "$a/captions.vtt").writeText("WEBVTT")
        val app = start(dir)
        File(mine, "Same.mp4").delete()
        val to = tmp.newFolder()
        File(to, "Same.mp4").writeText("the user's own")
        assertTrue(runBlocking { app.offline.moveTo(to.absolutePath) })
        assertEquals(null, app.played()[a])
        app.pruned()
        assertEquals(listOf(b, c), app.ids())
        assertEquals("the user's own", File(to, "Same.mp4").readText())
    }

    /** a download stopped by hand doesn't start again with the next start of the app */
    @Test fun aStoppedDownloadStaysStopped() {
        old()
        val app = start(dir)
        @Suppress("UNCHECKED_CAST") fun <T> field(name: String) = Offline::class.java.getDeclaredField(name).apply { isAccessible = true }.get(app.offline) as T
        val files = field<Mutex>("files")
        val queue = field<JsonFile<DownloadQueue>>("queue")
        runBlocking { files.lock() }       // (it waits here, before anything is asked of YouTube)
        val v = Video("ddddddddddd", "D", "", "", 0)
        ui { app.offline.start(v, 360) }
        Thread.sleep(300)
        assertEquals(setOf(v.id), queue.value.items.keys)
        ui { app.offline.cancel(v.id) }
        val end = System.currentTimeMillis() + 5_000
        while (ui { app.offline.downloading(v.id) } && System.currentTimeMillis() < end) Thread.sleep(20)
        assertFalse(ui { app.offline.downloading(v.id) })
        assertEquals(emptySet<String>(), queue.value.items.keys)
        files.unlock()
    }
}
