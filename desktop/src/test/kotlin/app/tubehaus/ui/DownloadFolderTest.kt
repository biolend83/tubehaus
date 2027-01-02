package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.data.JsonFile
import app.tubehaus.data.Store
import app.tubehaus.data.storeJson
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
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

    /** the ones kept with a video saved by itself stay with the app: they show only once captions are on, and go with it */
    @Test fun captionsKeptByThemselves() {
        old()
        val vtt = File(home, "captions/$a.vtt").apply { parentFile.mkdirs(); writeText("WEBVTT") }
        val index = File(home, "index.json")
        val was = storeJson.decodeFromString(OfflineIndex.serializer(), index.readText())
        index.writeText(storeJson.encodeToString(OfflineIndex.serializer(), was.copy(items = was.items + (a to was.items.getValue(a).copy(ownCaption = SavedCaption("en", "English", "captions/$a.vtt"))))))
        val app = start(dir)
        assertTrue(runBlocking { app.offline.moveTo(tmp.newFolder().absolutePath) })
        assertTrue(app.offline.stream(a)!!.captions.single().quiet)
        ui { app.offline.remove(a) }
        val end = System.currentTimeMillis() + 5_000
        while (vtt.exists() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertFalse(vtt.exists())
    }

    /** a video's own folder picked: everything was moved into itself and gone */
    @Test fun aVideosOwnFolderIsRefused() {
        old()
        val app = start(dir)
        assertFalse(runBlocking { app.offline.moveTo(File(home, c).absolutePath) })
        assertEquals(text, app.played())
    }

    @Test fun missingCaptionsDoNotClaimAFolderInAnotherDestination() {
        old()
        val index = File(home, "index.json")
        val was = storeJson.decodeFromString(OfflineIndex.serializer(), index.readText())
        val item = was.items.getValue(a).copy(caption = SavedCaption("en", "English", "$a/captions.vtt"))
        index.writeText(storeJson.encodeToString(OfflineIndex.serializer(), was.copy(items = was.items + (a to item))))
        val app = start(dir)
        try {
            val to = tmp.newFolder()
            val sentinel = File(File(to, a).apply { mkdir() }, "user.txt").apply { writeText("keep") }
            assertFalse(runBlocking { app.offline.moveTo(to.absolutePath) })
            assertEquals("keep", sentinel.readText())
            assertEquals(text, app.played())
        } finally {
            ui { app.gone() }
        }
    }

    @Test fun aMoveDoesNotMergeIntoAnUnrelatedDirectory() {
        old()
        val to = tmp.newFolder()
        val folder = File(to, c).apply { mkdir() }
        val sentinel = File(folder, "user.txt").apply { writeText("keep") }
        val app = start(dir)
        try {
            assertFalse(runBlocking { app.offline.moveTo(to.absolutePath) })
            assertEquals("keep", sentinel.readText())
            assertEquals(text, app.played())
            assertEquals(mine.absolutePath, app.offline.folder)
        } finally {
            ui { app.gone() }
        }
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

    @Suppress("UNCHECKED_CAST")
    private fun <T> Offline.field(name: String) =
        Offline::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    @Test fun childDownloadSurvivesItsWindowAndCanBeCancelledFromTheMainWindow() = runBlocking {
        val folder = tmp.newFolder()
        val root = start(folder)
        val child = start(folder, root)
        val v = Video(a, "Synthetic")
        val files = root.offline.field<Mutex>("files")
        val jobs = root.offline.field<Map<String, Job>>("jobs")
        val queue = root.offline.field<JsonFile<DownloadQueue>>("queue")
        files.lock() // hold the download before the network lookup
        try {
            val job = ui {
                child.offline.start(v, 360)
                jobs.getValue(v.id)
            }
            ui {
                child.playback.close()
                child.gone()
                assertFalse(child.scope.isActive)
                assertTrue(job.isActive)
                assertTrue(root.offline.downloading(v.id))
                assertEquals(v, root.offline.pending[v.id])
                assertEquals(360, queue.value.items.getValue(v.id).height)
                root.offline.cancel(v.id)
            }
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
            assertFalse(ui { root.offline.downloading(v.id) })
            assertFalse(v.id in queue.value.items)
        } finally {
            val job = ui { jobs[v.id]?.also { root.offline.cancel(v.id) } }
            files.unlock()
            withTimeout(5_000) { job?.join() }
            ui { child.gone(); root.gone() }
        }
    }

    @Test fun childCloseStopsOnlyItsOwnDiscoveryAndCastConnection() = runBlocking {
        val folder = tmp.newFolder()
        val root = start(folder)
        val device = CastDevice("id", "TV", "model", "", 0)
        var connections = 0
        var listeners = 0
        val link = object : CastLink, VideoPlayer by Silent {
            override val device = device
            override val lost = MutableStateFlow<String?>(null)
            override fun disconnect() { connections-- }
        }
        val computer = object : Platform by Computer(folder) {
            override val nearby = object : Nearby {
                override val devices = MutableStateFlow(emptyList<NearDevice>())
                override fun start(id: String, name: String, kind: String, message: (String, String, Map<String, String>) -> Unit) { listeners++ }
                override fun stop() { listeners-- }
                override fun announce(now: NearNow?) {}
                override fun send(to: NearDevice, msg: Map<String, String>) {}
            }
            override val caster = object : Caster {
                override val devices = MutableStateFlow(listOf(device))
                override val scanning = MutableStateFlow(false)
                override fun scan() {}
                override suspend fun connect(d: CastDevice): CastLink { connections++; return link }
            }
        }
        val child = ui { AppState(computer, root.store, root) }
        try {
            ui {
                child.near.sync(true)
                child.casting.connect(device)
            }
            ui {
                assertEquals(1, listeners)
                assertEquals(1, connections)
                child.playback.close()
                child.gone()
                child.near.sync(true) // a final setting change before the window is disposed
                child.gone()
                assertEquals(0, listeners)
                assertEquals(0, connections)
                assertTrue(root.scope.isActive)
            }
        } finally {
            ui { child.gone(); root.gone() }
        }
    }

    @Test fun aRetryInACustomFolderProtectsUnrelatedFiles() {
        val root = start(tmp.newFolder())
        val folder = tmp.newFolder()
        assertTrue(runBlocking { root.offline.moveTo(folder.absolutePath) })
        val stale = File(folder, a).apply { mkdir() }
        val sentinel = File(stale, "user.txt").apply { writeText("keep") }
        File(stale, "video.mp4.part").writeText("partial")
        try {
            val create = Offline::class.java.getDeclaredMethod("workFolder", String::class.java).apply { isAccessible = true }
            val work = create.invoke(root.offline, a) as File
            assertTrue(work.isDirectory && work != stale)
            assertEquals(folder, work.parentFile)
            assertEquals("keep", sentinel.readText())
        } finally {
            ui { root.gone() }
        }
    }

    @Test fun cancellingImmediatelyDoesNotLeaveAQueuedDownload() = runBlocking {
        val root = start(tmp.newFolder())
        val folder = tmp.newFolder()
        assertTrue(root.offline.moveTo(folder.absolutePath))
        val sentinel = File(File(folder, a).apply { mkdir() }, "unrelated.txt").apply { writeText("keep") }
        val files = root.offline.field<Mutex>("files")
        val queue = root.offline.field<JsonFile<DownloadQueue>>("queue")
        files.lock()
        try {
            val job = ui {
                root.offline.start(Video(a, "Synthetic"), 360)
                val job = root.offline.field<Map<String, Job>>("jobs").getValue(a)
                root.offline.cancel(a)
                job
            }
            withTimeout(5_000) { job.join() }
            assertFalse(ui { root.offline.downloading(a) })
            assertFalse(a in queue.value.items)
            assertTrue(sentinel.isFile)
        } finally {
            files.unlock()
            ui { root.gone() }
        }
    }

    @Test fun closingTheWindowDoesNotCancelAWatchedChange() = runBlocking {
        val folder = tmp.newFolder()
        val root = start(folder)
        val child = start(folder, root)
        val v = Video(a, "Synthetic", lengthSec = 120)
        try {
            ui {
                child.setWatched(v, true)
                child.playback.close()
                child.gone()
            }
            withTimeout(5_000) { root.store.lib.state.first { root.store.isWatched(v.id) } }
            assertTrue(root.store.isWatched(v.id))
        } finally {
            ui { child.gone(); root.gone() }
        }
    }

    /** a download stopped by hand doesn't start again with the next start of the app */
    @Test fun aStoppedDownloadStaysStopped() {
        old()
        val app = start(dir)
        val files = app.offline.field<Mutex>("files")
        val queue = app.offline.field<JsonFile<DownloadQueue>>("queue")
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
