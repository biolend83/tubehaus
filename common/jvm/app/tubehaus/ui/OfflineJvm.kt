package app.tubehaus.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tubehaus.data.JsonFile
import app.tubehaus.data.meta
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Format
import app.tubehaus.engine.Vtt
import app.tubehaus.engine.Net
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.shownTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import kotlin.coroutines.coroutineContext

// The downloader, Java's way (Android and the desktop): files and ranged requests through OkHttp.
// iOS plays HLS and has no downloads; its Offline is in common/ios.

/** the same format, pointing at the file: the players play it exactly as they play YouTube's */
fun SavedFile.format(f: File) = Format(
    itag = itag, url = f.toURI().toString(), mime = mime, codecs = codecs, width = width, height = height, fps = fps,
    bitrate = bitrate, contentLength = size, initRange = init?.let { it[0]..it[1] }, indexRange = index?.let { it[0]..it[1] },
    sampleRate = sampleRate, channels = channels,
)

/**
 * Videos saved on this device to watch without internet. The video and the audio are kept as
 * YouTube serves them (two files with their index), so no conversion is needed: Android's player
 * reads them through the same DASH description it uses online, the desktop's mpv opens them directly.
 */
class Offline(private val app: AppState) {
    /** the app's own folder: the list of saved videos always stays here */
    private val home = File(app.platform.dataDir.toString(), "offline")
    /** where new downloads go: the folder picked in Downloads, or the app's own. The same for everyone, like the list:
     *  while each person had their own, one's videos went off the list when another opened it (#525) */
    private val dir: File get() = at(index.value.dir ?: app.store.settings.value.offlineDir)
    private fun at(d: String) = if (d.isEmpty()) home else File(d)
    /** where [s]'s files are */
    private fun place(s: SavedVideo) = s.dir?.let(::at) ?: dir
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO + Quiet)
    /** another window's: the list and the folder are kept once, or one window would write its own over the other's */
    private val main: Offline? = app.first.takeIf { it !== app }?.offline
    private val index: JsonFile<OfflineIndex> = main?.index ?: JsonFile(File(home, "index.json").toOkioPath(), OfflineIndex.serializer(), OfflineIndex(), io)
    val folder: String get() = dir.absolutePath
    /** the downloads under way, so the ones the app was closed during start again (discussion #455) */
    private val queue: JsonFile<DownloadQueue> = main?.queue ?: JsonFile(File(home, "queue.json").toOkioPath(), DownloadQueue.serializer(), DownloadQueue(), io)
    /** held while files are moved or looked for: one on its way to another folder isn't a deleted one */
    private val files: Mutex = main?.files ?: Mutex()

    /** a folder of the user's own (not the app's): the files go straight into it under their titles, where a
     *  gallery shows them (Discord: they were in folders named with the video's id) */
    private val own get() = dir != home

    // The user's directory can already contain a folder named after this video.
    // Use a fresh folder in that case, even when resuming after a crash. Saved
    // paths already record which folder belongs to the video or its captions.
    private fun workFolder(id: String): File {
        val dst = dir
        val folder = File(dst, id)
        require(id.isNotBlank() && id != "." && id != ".." && folder.name == id && folder.parentFile == dst)
        if (!own && folder.exists() && folder.canonicalFile == File(dst.canonicalFile, id)) folder.deleteRecursively()
        val work = if (folder.exists()) File(dst, "$id-${java.util.UUID.randomUUID()}") else folder
        check(work.mkdirs()) { "Could not create download folder" }
        return work
    }

    private fun SavedVideo.subfolder(): String? {
        val path = caption?.file ?: video.file
        return path.substringBefore('/').takeIf { '/' in path && (it == id || it.startsWith("$id-")) }
    }

    /** a saved file moved from its video's folder to the top of [dir], under a name not taken there yet */
    // All four transfer slots now run on this one Offline. Two titles can be
    // identical, so choosing the free name and renaming must be one operation.
    @Synchronized private fun flatten(name: String): String {
        if (!own) return name
        val f = File(dir, name)
        val out = free(dir, f.name)
        if (!f.renameTo(out)) return name
        app.platform.mediaChanged(out.absolutePath)
        return out.name
    }

    /** [name] in [folder], or "name (2)" when that's taken */
    private fun free(folder: File, name: String): File {
        val f = File(folder, name)
        val base = f.nameWithoutExtension; val ext = f.extension
        var out = f; var n = 2
        while (out.exists()) out = File(folder, "$base ($n).$ext").also { n++ }
        return out
    }

    /** the folder, up to 2.9.0 in each person's settings, for the device: the one this person picked, or another one
     *  did. Videos in someone's other folder stay there, and the list says so */
    private fun takeFolder() {
        if (index.value.dir != null) return
        // (someone's settings can't be read: the next start, and until then nothing goes off the list)
        val others = try { app.store.othersSettings() } catch (e: okio.IOException) { return }
        val all = (listOf(app.store.settings.value) + others).map { it.offlineDir }.distinct()
        val picked = all.filter { it.isNotEmpty() }
        val now = picked.firstOrNull { File(it).isDirectory } ?: picked.firstOrNull() ?: ""
        // (asked once each: a network folder can take long to say no)
        val (here, away) = (listOf(now) + all + "").distinct().partition { it.isEmpty() || File(it).isDirectory }
        index.update { x -> if (x.dir != null) x else x.copy(dir = now, items = x.items.mapValues { (_, s) ->
            // (two folders can have a file of the same name: the one of the right size.) In none of them: in one that
            // isn't there now (a card taken out), or deleted
            val has = here.filter { File(at(it), s.video.file).isFile }
            val d = has.firstOrNull { File(at(it), s.video.file).length() == s.video.size } ?: has.firstOrNull() ?: away.firstOrNull() ?: now
            if (d == now) s else s.copy(dir = d)
        }) }
    }

    /** a video deleted in the gallery or a file app goes from the list too (Discord); not while the folder itself is
     *  missing (a card taken out), when nothing is known */
    fun prune() = io.launch { files.withLock {
        takeFolder()
        if (index.value.dir == null) return@withLock
        val gone = index.value.items.values.filter { s -> s.id !in progress && place(s).let { it.isDirectory && !File(it, s.video.file).isFile } }.map { it.id }
        for (id in gone) index.value.items[id]?.ownCaption?.let { File(home, it.file).delete() }
        if (gone.isNotEmpty()) index.update { it.copy(items = it.items - gone.toSet()) }
    } }

    init {
        if (main == null) io.launch { files.withLock { takeFolder() } }
        // the downloads the app was closed during go on (without captions picked for them: those were asked again)
        if (main == null) app.scope.launch {
            kotlinx.coroutines.delay(5_000)
            for (q in queue.value.items.values.toList()) {
                if (has(q.v.id)) { queue.update { it.copy(items = it.items - q.v.id) }; continue }
                start(q.v.video(), q.height, q.track, null, q.audioOnly, q.h264, q.kbps, q.byItself)
            }
        }
        // saved videos from before the index (MuxIndex) are given one, once each, a little after start
        if (main == null) io.launch {
            // what a part being saved left when the app was closed
            home.listFiles()?.forEach { if (it.name.startsWith("clip-") && it.lastModified() < System.currentTimeMillis() - 86_400_000) it.deleteRecursively() }
            kotlinx.coroutines.delay(15_000)
            prune()
            for (s in index.value.items.values.toList()) {
                if (s.video.file != s.audio.file || s.id in progress) continue
                val mark = s.subfolder()?.let { File(place(s), "$it/.seekable") }
                if (mark?.exists() == true) continue
                if (MuxIndex.ensure(File(place(s), s.video.file))) runCatching { mark?.createNewFile() }
            }
        }
    }

    /**
     * Moves the saved videos to [path] and keeps new ones there. Waits for no download: false
     * while one is under way, or when the folder can't be written; then nothing has moved.
     */
    suspend fun moveTo(path: String): Boolean = withContext(Dispatchers.IO) { files.withLock {
        if (progress.isNotEmpty()) return@withLock false
        takeFolder()
        val before = index.value
        if (before.dir == null) return@withLock false
        val to = File(path)
        val real = try { to.canonicalFile } catch (_: java.io.IOException) { return@withLock false }
        // (a path that can't be resolved is taken as it's written)
        fun File.sure() = try { canonicalFile } catch (_: java.io.IOException) { absoluteFile }
        fun there(f: File) = f.sure().path == real.path
        if (there(dir) && before.items.values.all { there(place(it)) }) return@withLock true
        // one of the videos' own folders: it would be moved into itself, and be gone
        if (before.items.values.any { s -> real.startsWith(File(place(s), s.subfolder() ?: s.id).sure()) }) return@withLock false
        if (!to.isDirectory && !to.mkdirs() || !to.canWrite()) return@withLock false
        // Even a missing captions folder has a saved path. Do not let it
        // claim another directory on the destination drive.
        if (before.items.values.any { s ->
                !there(place(s)) && s.subfolder()?.let { File(to, it).exists() } == true
            }) return@withLock false
        val now = if (there(home)) "" else to.absolutePath
        val moved = ArrayList<Pair<File, File>>()      // from, to
        // (one that can't be deleted after it was copied stays behind; half a copy doesn't)
        fun move(a: File, b: File): Boolean {
            // A pre-existing directory may contain the user's own files. Do not
            // merge, overwrite or roll it back as part of this transfer.
            if (b.exists()) return false
            if (a.renameTo(b)) return true
            return runCatching { a.copyRecursively(b) }.getOrDefault(false).also {
                if (it) a.deleteRecursively() else b.deleteRecursively()
            }
        }
        for (s in before.items.values) {
            if (there(place(s))) continue
            // a file at the top of the folder (one saved straight into the user's): moved by its name, under another one
            // when that's taken (two folders can have the same, and so can the user's own); its captions are in its folder
            val top = if (s.video.file.contains('/')) null else File(place(s), s.video.file)
            if (top?.exists() == false) continue
            val name = top?.let { free(to, it.name) }
            val sub = s.subfolder()?.let { File(place(s), it) to File(to, it) }
            val parts = listOfNotNull(name?.let { top to it }, sub).filter { it.first.exists() }
            if (parts.isEmpty()) continue
            val went = parts.takeWhile { (a, b) -> move(a, b) }
            // removed from the list meanwhile
            if (s.id !in index.value.items) { went.forEach { it.second.deleteRecursively() }; continue }
            moved += went
            if (went.size < parts.size) {
                // put back what already went; one that can't go back (the drive was pulled out) is still where it went
                for ((was, new) in moved) if (new.exists()) move(new, was)
                index.update { x -> x.copy(items = x.items.mapValues { (id, v) ->
                    before.items[id]?.takeIf { File(place(it), it.video.file).isFile } ?: v
                }) }
                index.flushNow()
                return@withLock false
            }
            // on disk at once: the app may be closed before the last one is there
            index.update { x -> x.copy(items = x.items.mapValues { (id, v) ->
                if (id != s.id) v else if (name == null) v.copy(dir = now)
                else v.copy(dir = now, video = v.video.copy(file = name.name), audio = v.audio.copy(file = name.name))
            }) }
            index.flushNow()
        }
        index.update { x -> x.copy(dir = now, items = x.items.mapValues { (_, s) ->
            val d = s.dir ?: x.dir
            s.copy(dir = d.takeIf { it != now })
        }) }
        index.flushNow()
        true
    } }
    val saved: StateFlow<OfflineIndex> get() = index.state

    /** downloads under way: video id → done 0..1 */
    val progress: MutableMap<String, Float> = main?.progress ?: mutableStateMapOf()
    /** what the downloads under way are (for the Downloads page) */
    val pending: MutableMap<String, Video> = main?.pending ?: mutableStateMapOf()
    /** the quality question is open for this video */
    var asking by mutableStateOf<Video?>(null)
    /** the download dialog can offer the audio tracks and captions */
    val pickTracks = true

    private val jobs: HashMap<String, Job> = main?.jobs ?: HashMap()
    // four at a time, the rest wait their turn: more would only split the same connection, and many
    // parallel streams from one address is what makes YouTube ask for a sign-in
    private val slots: Semaphore = main?.slots ?: Semaphore(4)

    fun has(id: String) = id in index.value.items
    fun downloading(id: String) = id in progress

    /** a saved video as a stream for the player; null when it isn't saved (or its files are gone) */
    fun stream(id: String): Stream? {
        val s = index.value.items[id] ?: return null
        val dir = place(s)
        val vf = File(dir, s.video.file)
        val af = File(dir, s.audio.file)
        if (!vf.isFile || !af.isFile) return null
        val caps = s.caption?.let { c -> File(dir, c.file).takeIf { it.isFile }?.let { listOf(Caption(c.lang, c.name, it.toURI().toString(), false)) } }
            ?: s.ownCaption?.let { c -> File(home, c.file).takeIf { it.isFile }?.let { listOf(Caption(c.lang, c.name, it.toURI().toString(), false, quiet = true)) } }
            ?: emptyList()
        // one file with the picture and the sound (every download since 1.8.1): the players open it as it is
        if (s.video.file == s.audio.file) return Stream(
            id = s.id, title = s.title, author = s.author, channelId = s.channelId, lengthSec = s.lengthSec, views = 0,
            description = "", keywords = emptyList(), live = false, hls = vf.toURI().toString(),
            video = emptyList(), audio = emptyList(), captions = caps, expiresAt = Long.MAX_VALUE, client = "offline",
        )
        return Stream(
            id = s.id, title = s.title, author = s.author, channelId = s.channelId, lengthSec = s.lengthSec, views = 0,
            description = "", keywords = emptyList(), live = false, hls = null,
            video = listOf(s.video.format(vf)), audio = listOf(s.audio.format(af)),
            captions = caps,
            expiresAt = Long.MAX_VALUE, client = "offline",
        )
    }

    /** [track] = an audio track other than the original; [caption] = captions to keep with it */
    /** [audioOnly] a song: only its sound, one small .m4a (the music player's save button) */
    /** [byItself] nobody was asked about captions: the ones the captions button would show are kept with it (Discord) */
    fun start(v: Video, maxHeight: Int, track: String? = null, caption: Caption? = null, audioOnly: Boolean = false, h264: Boolean = app.store.settings.value.offlineH264,
              audioKbps: Int = app.store.settings.value.offlineAudioKbps, byItself: Boolean = false) {
        if (has(v.id) || downloading(v.id)) return
        app.toast(tr("Downloading: {t}").replace("{t}", v.title))
        // Only the dialog belongs to this window. Run the transfer and its progress reports
        // on the owner of the queue, without keeping the initiating window alive.
        (main ?: this).enqueue(WeakReference(app), v, maxHeight, track, caption, audioOnly, h264, audioKbps, byItself)
    }

    private fun enqueue(origin: WeakReference<AppState>, v: Video, maxHeight: Int, track: String?, caption: Caption?, audioOnly: Boolean, h264: Boolean, audioKbps: Int, byItself: Boolean) {
        fun feedback(message: String) = (origin.get()?.takeIf { it.scope.isActive } ?: app).toast(message)
        progress[v.id] = 0f
        pending[v.id] = v
        app.platform.downloading(progress.size)
        queue.update { it.copy(items = it.items + (v.id to QueuedDownload(v.meta(), maxHeight, track, audioOnly, h264, audioKbps, byItself))) }
        // Enter the cancellation handler before the caller can cancel in the same UI event.
        jobs[v.id] = app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var work: File? = null
            var moved: File? = null
            try {
                // (its folder stays the same from here on: it isn't changed while one is under way)
                withContext(Dispatchers.IO) { files.withLock { takeFolder() } }
                val got = slots.withPermit { withContext(Dispatchers.IO) {
                    val folder = workFolder(v.id)
                    work = folder
                    val s = if (audioOnly) downloadSound(folder, v, audioKbps)
                        else download(folder, v, maxHeight, track, caption, h264, audioKbps, byItself)
                    val name = flatten(s.video.file)
                    if (name != s.video.file) {
                        // its folder only stays for the captions
                        moved = File(dir, name)
                        if (folder.list()?.isEmpty() == true) folder.delete()
                        s.copy(video = s.video.copy(file = name), audio = s.audio.copy(file = name))
                    } else s
                } }
                index.update { it.copy(items = it.items + (v.id to got)) }
                queue.update { it.copy(items = it.items - v.id) }
                feedback(if (caption != null && got.caption == null) tr("The captions couldn't be added, the video was saved without them")
                    else tr("Saved for offline: {t}").replace("{t}", got.title))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) {
                    queue.update { it.copy(items = it.items - v.id) }
                    feedback(tr("Couldn't download: {e}").replace("{e}", e.message ?: e.toString()))
                }
            } finally {
                // A queued job may never have created anything. Only remove this
                // attempt's files, including a move interrupted before indexing.
                try {
                    if (!has(v.id) && work != null) withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                        moved?.delete()
                        work?.deleteRecursively()
                        File(home, "captions/${v.id}.vtt").delete()
                    }
                } finally {
                    progress.remove(v.id); pending.remove(v.id); jobs.remove(v.id)
                    app.platform.downloading(progress.size)
                }
            }
        }
    }

    fun cancel(id: String) {
        // Remove an explicit cancellation before waiting for a blocked transfer.
        // On quit, scope cancellation alone keeps the entry for the next start.
        queue.update { it.copy(items = it.items - id) }
        jobs[id]?.cancel()
        io.launch { queue.flushNow() }
    }

    /**
     * A part of a video as one MP4 file (#650), apart from the saved videos: only the pieces of the picture and sound
     * around [from]..[to] seconds are fetched, so a minute of a three-hour video is quick. H.264 and AAC, which any
     * app and site takes. [done] gets where it was put, or null.
     */
    fun clip(v: Video, maxHeight: Int, from: Double, to: Double, done: (String?) -> Unit) {
        app.toast(tr("Saving the part: {t}").replace("{t}", v.title))
        app.scope.launch {
            // its own folder: a second part of the same video, saved meanwhile, took this one's files away
            val tmp = File(home, "clip-" + v.id + "-" + System.nanoTime().toString(36)).apply { mkdirs() }
            val got = try { runCatching { withContext(Dispatchers.IO) {
                val s = YouTube.stream(v.id)
                if (s.live) error(tr("Live streams can't be downloaded"))
                val mp4 = s.video.filter { it.mime.endsWith("mp4") }
                val video = pickVideo(mp4, maxHeight, h264 = true) ?: error(tr("This video can't be downloaded"))
                val audio = pickAudio(s.audio, video) ?: error(tr("This video can't be downloaded"))
                suspend fun part(f: Format, name: String): File {
                    val idx = f.indexRange ?: error(tr("This video can't be downloaded"))
                    val headFile = File(tmp, "$name.head")
                    runBlockingFetch(v.id, f, headFile, 0, idx.last)
                    val head = headFile.readBytes()
                    val all = pieces(head, idx.first.toInt())
                    // the pieces that overlap the part
                    val first = all.indexOfLast { it.first <= from }.coerceAtLeast(0)
                    val last = all.indexOfFirst { it.first >= to }.let { if (it < 0) all.lastIndex else maxOf(first, it - 1) }
                    val body = File(tmp, "$name.body")
                    runBlockingFetch(v.id, f, body, all[first].second, all[last].second + all[last].third - 1)
                    val out = File(tmp, "$name.mp4")
                    out.outputStream().use { o -> o.write(head); body.inputStream().use { it.copyTo(o) } }
                    headFile.delete(); body.delete()
                    return out
                }
                val vf = part(video, "video")
                val af = part(audio, "audio")
                val name = fileName(shownTitle(null, v.title, s.title), v.id) + " (" + clock(from) + "-" + clock(to) + ").mp4"
                val out = free(dir, name.replace(':', '.'))
                out.parentFile?.mkdirs()
                Mux.clip(vf, af, out, from, to)
                app.platform.keepClip(out.absolutePath)
            } } } finally { tmp.deleteRecursively() }
            got.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            got.onFailure { app.toast(tr("Couldn't download: {e}").replace("{e}", it.message ?: it.toString())) }
            done(got.getOrNull())
        }
    }

    private fun clock(s: Double): String { val t = s.toLong(); return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60) }

    private suspend fun runBlockingFetch(id: String, f: Format, out: File, start: Long, end: Long) = fetch(id, f, out, start, end) {}
    private fun pieces(head: ByteArray, at: Int) = Mux.pieces(head, at)

    /** the picture and the sound put together into one file next to the downloads; [done] gets its path, or null */
    fun export(id: String, done: (String?) -> Unit) {
        val s = index.value.items[id] ?: return done(null)
        io.launch {
            done(runCatching {
                // one straight in the user's folder is that file already (copied onto itself, it was deleted)
                if (!s.video.file.contains('/')) return@runCatching File(place(s), s.video.file).takeIf { it.isFile }?.absolutePath
                val name = fileName(s.title, id) + "." + s.video.file.substringAfterLast('.')
                // (saved that way before)
                File(dir, name).takeIf { s.video.file == s.audio.file && it.isFile && it.length() == File(place(s), s.video.file).length() }?.let { return@runCatching it.absolutePath }
                val out = free(dir, name)
                if (s.video.file == s.audio.file) File(place(s), s.video.file).copyTo(out)
                else Mux.join(File(place(s), s.video.file), File(place(s), s.audio.file), out)
                out.absolutePath
            }.getOrNull())
        }
    }

    /** a file named after the video (Discord: "the title as the filename instead of random characters") */
    private fun fileName(title: String, id: String) =
        title.replace(Regex("[\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').take(120).ifEmpty { id }

    fun remove(id: String) {
        val s = index.value.items[id]
        val dir = s?.let(::place) ?: dir
        index.update { it.copy(items = it.items - id) }
        io.launch {
            s?.subfolder()?.let { File(dir, it).deleteRecursively() }
            s?.ownCaption?.let { File(home, it.file).delete() }
            // one put straight in the user's folder
            if (s != null && !s.video.file.contains('/')) File(dir, s.video.file).let { f -> if (f.delete()) app.platform.mediaChanged(f.absolutePath) }
        }
    }

    // ------------------------------------------------------------------ downloading

    private suspend fun download(folder: File, v: Video, maxHeight: Int, track: String?, caption: Caption?, h264: Boolean = false, audioKbps: Int = 0, byItself: Boolean = false): SavedVideo {
        val s = YouTube.stream(v.id)
        if (s.live) error(tr("Live streams can't be downloaded"))
        val video = pickVideo(s.video, maxHeight, h264) ?: error(tr("This video can't be downloaded"))
        val audio = pickAudio(s.audio, video, track, audioKbps) ?: error(tr("This video can't be downloaded"))
        // the captions, cleaned as the player shows them; without them the video is still saved
        val cap = caption?.let { want ->
            runCatching {
                val c = s.captions.firstOrNull { it.lang == want.lang && it.name == want.name } ?: want
                val text = Vtt.clean(Net.get(YouTube.captionUrl(c)))
                require("-->" in text)
                val name = "${folder.name}/captions.vtt"
                File(dir, name).writeText(text)
                SavedCaption(c.lang, c.name, name)
            }.getOrNull()
        }
        val own = if (byItself && caption == null) runCatching {
            val c = app.playback.captionChoice(s)?.first ?: return@runCatching null
            val text = Vtt.clean(Net.get(YouTube.captionUrl(c)))
            require("-->" in text)
            val name = "captions/${v.id}.vtt"
            File(home, name).apply { parentFile?.mkdirs() }.writeText(text)
            SavedCaption(c.lang, c.name, name)
        }.getOrNull() else null
        val vName = "${folder.name}/video.${ext(video)}"
        val aName = "${folder.name}/audio.${ext(audio)}"
        val total = (video.contentLength + audio.contentLength).coerceAtLeast(1)
        var before = 0L
        val vSize = fetch(v.id, video, File(dir, vName)) { got -> report(v.id, (before + got).toFloat() / total) }
        before = vSize
        val aSize = fetch(v.id, audio, File(dir, aName)) { got -> report(v.id, (before + got).toFloat() / total) }
        if (!folder.isDirectory) error("folder gone")
        // always one file: the picture and the sound put together, the two parts removed
        val oneName = "${folder.name}/${fileName(shownTitle(null, v.title, s.title), v.id)}.${ext(video)}"
        Mux.join(File(dir, vName), File(dir, aName), File(dir, oneName))
        File(dir, vName).delete(); File(dir, aName).delete()
        val size = File(dir, oneName).length()
        return SavedVideo(
            id = v.id, title = shownTitle(null, v.title, s.title), author = s.author.ifEmpty { v.author },
            channelId = s.channelId.ifEmpty { v.channelId }, lengthSec = s.lengthSec.takeIf { it > 0 } ?: v.lengthSec,
            video = saved(video, size, oneName).copy(init = null, index = null), audio = saved(audio, size, oneName).copy(init = null, index = null), at = System.currentTimeMillis() / 1000,
            audioName = if (track != null && audio.audioTrack == track) audio.audioTrackName ?: audio.audioLang ?: "" else "",
            caption = cap, ownCaption = own,
        )
    }

    /** the video's picture as JPEG bytes for a song's cover: the large one, else the one every video has */
    private fun cover(id: String): ByteArray? = listOf("maxresdefault", "hqdefault").firstNotNullOfOrNull { n ->
        runCatching {
            Net.client.newCall(okhttp3.Request.Builder().url("https://i.ytimg.com/vi/$id/$n.jpg").build()).execute().use { r ->
                if (r.isSuccessful) r.body?.bytes()?.takeIf { it.size in 1000..2_000_000 } else null
            }
        }.getOrNull()
    }

    /** a song's sound alone: the best mp4 (AAC) track, which every player opens, saved as one file */
    private suspend fun downloadSound(folder: File, v: Video, audioKbps: Int = 0): SavedVideo {
        val s = YouTube.stream(v.id)
        if (s.live) error(tr("Live streams can't be downloaded"))
        val usable = s.audio.filter { it.indexRange != null && !it.drc }
        val main = usable.filter { it.audioDefault }.ifEmpty { usable }
        val audio = near(lc(main.filter { it.mime.endsWith("mp4") }.ifEmpty { main }), audioKbps) ?: error(tr("This video can't be downloaded"))
        val name = "${folder.name}/${fileName(shownTitle(null, v.title, s.title), v.id)}.${ext(audio)}"
        val total = audio.contentLength.coerceAtLeast(1)
        val raw = File(dir, "${folder.name}/audio.raw.${ext(audio)}")
        fetch(v.id, audio, raw) { got -> report(v.id, got.toFloat() / total) }
        if (!folder.isDirectory) error("folder gone")
        // an ordinary .m4a, not YouTube's pieces: phones' music and file apps played those crackling (Discord)
        // with the song's name, artist and cover inside, so music apps list it properly (#506)
        val tags = Mux.Tags(shownTitle(null, v.title, s.title), s.author.ifEmpty { v.author }, cover(v.id))
        if (ext(audio) == "m4a") runCatching { Mux.single(raw, File(dir, name), tags) }.onFailure { raw.copyTo(File(dir, name), overwrite = true) }
        else raw.copyTo(File(dir, name), overwrite = true)
        raw.delete()
        val size = File(dir, name).length()
        val f = saved(audio, size, name).copy(init = null, index = null)
        return SavedVideo(
            id = v.id, title = shownTitle(null, v.title, s.title), author = s.author.ifEmpty { v.author },
            channelId = s.channelId.ifEmpty { v.channelId }, lengthSec = s.lengthSec.takeIf { it > 0 } ?: v.lengthSec,
            video = f, audio = f, at = System.currentTimeMillis() / 1000,
        )
    }

    private var lastReport = 0L
    private fun report(id: String, f: Float) {
        val now = System.currentTimeMillis()
        if (now - lastReport < 250 && f < 1f) return
        lastReport = now
        app.scope.launch { if (id in progress) progress[id] = f.coerceIn(0f, 1f) }
    }

    /**
     * Downloads one stream file in 10 MB pieces (one long request is slowed down by YouTube).
     * When the link expires or is refused part way, a fresh one is asked for and it carries on
     * where it stopped. Returns the size.
     */
    private suspend fun fetch(id: String, f: Format, out: File, start: Long = 0, end: Long = -1, progress: (Long) -> Unit): Long {
        val part = File(out.path + ".part")
        part.delete()
        var url = f.url
        // [start]..[end] (both included): only that part of the file (a clip's pieces, #650)
        var len = if (end >= start && end >= 0) end - start + 1 else f.contentLength
        var have = 0L
        var renewed = 0
        FileOutputStream(part).use { sink ->
            while (len <= 0 || have < len) {
                coroutineContext.ensureActive()
                val to = if (len > 0) minOf(len - 1, have + CHUNK - 1) else have + CHUNK - 1
                val r = Net.client.newCall(Request.Builder().url(url).header("Range", "bytes=${start + have}-${start + to}").build()).execute()
                val code = r.code
                if (code == 403 || code == 410) {
                    r.close()
                    if (renewed++ >= 3) error("HTTP $code")
                    // the very same file: dubs and the steady-volume sound share an itag, and their bytes carried on in
                    // the middle of another's left the sound crackling (Discord)
                    // refused past its start, or again at once on a fresh link: YouTube cuts this client's streams off
                    // without a token (12-13, a megabyte in) — the same file the web player's way, SABR, from here on
                    if (have > 0 || renewed > 1) YouTube.streamCut(url, maxOf(start + have, 1))
                    url = YouTube.stream(id).let { s -> (s.video + s.audio).firstOrNull { it.sameFile(f) }?.url } ?: error("HTTP $code")
                    continue
                }
                var got = 0L
                r.use {
                    if (code != 200 && code != 206) error("HTTP $code")
                    if (len <= 0) len = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?: r.body?.contentLength()?.takeIf { code == 200 && it > 0 } ?: 0
                    val input = r.body?.byteStream() ?: error("empty")
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        got += n
                        progress(have + got)
                    }
                }
                have += got
                // a whole file in one answer, or nothing more to come: done
                if (code == 200 || got == 0L) break
            }
        }
        if (len > 0 && have < len) error(tr("The download stopped early"))
        if (!part.renameTo(out)) { out.delete(); part.renameTo(out) }
        return have
    }

    private fun saved(f: Format, size: Long, name: String) = SavedFile(
        itag = f.itag, mime = f.mime, codecs = f.codecs, width = f.width, height = f.height, fps = f.fps, bitrate = f.bitrate,
        size = size, init = f.initRange?.let { listOf(it.first, it.last) }, index = f.indexRange?.let { listOf(it.first, it.last) },
        sampleRate = f.sampleRate, channels = f.channels, file = name,
    )

    private fun ext(f: Format) = if (f.mime.endsWith("webm")) "webm" else if (f.isVideo) "mp4" else "m4a"

    companion object {
        private const val CHUNK = 10L shl 20

        /** the highest height up to [maxHeight]; at that height H.264 first (plays everywhere), then VP9, AV1 */
        fun pickVideo(list: List<Format>, maxHeight: Int, h264: Boolean = false): Format? {
            val all = list.filter { it.indexRange != null && it.height > 0 }
            // "plays everywhere": H.264 only (up to 1080p on YouTube), which any phone, gallery and player
            // decodes in hardware; VP9 or AV1 above that stuttered in some galleries and in VLC on a phone
            val usable = if (h264) all.filter { it.codecFamily == "h264" }.ifEmpty { all } else all
            val fit = usable.filter { it.height <= maxHeight }.ifEmpty { usable.sortedBy { it.height }.take(1) }
            val top = fit.maxOfOrNull { it.height } ?: return null
            val rank = mapOf("h264" to 0, "vp9" to 1, "av1" to 2)
            return fit.filter { it.height == top }
                .sortedWith(compareBy<Format>({ rank[it.codecFamily] ?: 3 }, { -it.fps }, { -it.bitrate })).firstOrNull()
        }

        /**
         * the original-language audio (or the [track] asked for: a dub, audio description), in the
         * container that goes with the video (AAC with MP4, Opus with WebM)
         */
        /** the best of [list], or with [kbps] the best not much above it (the smallest when all are) */
        fun near(list: List<Format>, kbps: Int): Format? =
            if (kbps <= 0) list.maxByOrNull { it.bitrate }
            else list.filter { it.bitrate <= kbps * 1250 }.maxByOrNull { it.bitrate } ?: list.minByOrNull { it.bitrate }

        fun pickAudio(list: List<Format>, video: Format, track: String? = null, kbps: Int = 0): Format? {
            val usable = list.filter { it.indexRange != null && !it.drc }
            val main = usable.filter { track != null && it.audioTrack == track }
                .ifEmpty { usable.filter { it.audioDefault } }.ifEmpty { usable }
            val want = if (video.mime.endsWith("webm")) "webm" else "mp4"
            return near(lc(main.filter { it.mime.endsWith(want) }.ifEmpty { main }), kbps)
        }

        /** plain AAC before HE-AAC (YouTube's smallest): some phones' players sound HE-AAC out of a file distorted */
        fun lc(list: List<Format>): List<Format> = list.filter { !it.codecs.contains("40.5") && !it.codecs.contains("40.29") }.ifEmpty { list }
    }
}

