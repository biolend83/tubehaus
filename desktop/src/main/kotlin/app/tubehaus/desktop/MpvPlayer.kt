package app.tubehaus.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Dash
import app.tubehaus.engine.Format
import app.tubehaus.engine.Net
import app.tubehaus.engine.Sabr
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.PlayOptions
import app.tubehaus.ui.PlayerState
import app.tubehaus.ui.Streams
import app.tubehaus.ui.RecoverablePlayer
import app.tubehaus.ui.VideoPlayer
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.DoubleByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write
import kotlin.math.min
import kotlin.math.roundToInt

/** how long a playing video may stand still before it is opened again where it stopped, and how often in a row */
private const val STUCK_MS = 10_000L
private const val MAX_UNSTICK = 3

/** how far from where it was last opened again (played on, or a jump) a later stop gets its tries afresh */
private const val UNSTICK_AFRESH_S = 60.0

/** how long it may play on with one of its two streams ended early (no sound, or a still picture) before it is opened again */
private const val TRACK_GONE_MS = 5_000L

/** an end this far before the video's length is no end: its stream broke off part-way */
private const val EARLY_END_S = 5.0

/**
 * mpv (libmpv) as the desktop player. mpv plays YouTube's separate video and audio streams
 * together (the audio as an external track). Its render API draws the picture and subtitles
 * to a bitmap or a shared GL texture. Compose paints the result like any other image.
 * The controls, menus and mini player sit on top of the video exactly as on Android.
 *
 * YouTube gives one URL per quality, so changing quality reloads at the same position.
 */
class MpvPlayer internal constructor(
    initialLib: LibMpv?,
    private val fresh: FreshStreams,
    askCut: suspend (String) -> Stream = { YouTube.stream(it) },
    private val resolve: suspend CoroutineScope.(Stream, Stream?, Boolean) -> Stream? = CoroutineScope::replacementStream,
) : VideoPlayer, RecoverablePlayer {
    internal constructor(initialLib: LibMpv?) : this(initialLib, FreshStreams())
    constructor() : this(LibMpv.load())

    private val st = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = st

    /** null until there is a libmpv: on Linux without one it is downloaded once (MpvDownload) and loaded then */
    private var lib by mutableStateOf(initialLib)
    @Volatile private var h: Pointer? = null
    private val lock = Any()
    // Commands may run concurrently. A slow subtitle or screenshot must not
    // prevent the UI from sending stop. Only final destruction needs exclusivity.
    private val calls = java.util.concurrent.locks.ReentrantReadWriteLock()

    @Volatile private var stream: Stream? = null
    private var opts = PlayOptions()

    /** this player's answer to LocalProxy when YouTube refuses an address of its video: the same file's fresh one */
    private val renewer: (String, String) -> String? = { opened, refused ->
        stream?.let { s -> (s.video + s.audio).firstOrNull { it.url == opened }?.let { fresh.address(s.id, it, refused) } }
    }
    /** and when YouTube cut a stream of its video off part-way, where no fresh address helps (#651) */
    private val cuts = CutOffs(this, object : CutOffs.Player {
        override val stream get() = this@MpvPlayer.stream
        override fun forget(id: String) {
            st.update { it.copy(error = null, buffering = true, playing = !pausedIntent) }
            SwingUtilities.invokeLater { Streams.forget(id) }
        }
        override fun fail() {
            st.update { it.copy(error = CUT_OFF, playing = false, buffering = false) }
        }
        override fun openAnew(got: Stream) {
            val original = stream ?: return
            // The lookup belongs to CutOffs. Commit the answer on the same
            // UI thread as the watch page, only while this load still owns it.
            val sequence = loadSequence
            SwingUtilities.invokeLater {
                synchronized(this@MpvPlayer) {
                    if (closing || !refused || stream !== original || loadSequence != sequence) return@synchronized
                    applyReplacement(original, got, "", manual = false)
                }
            }
        }
        override fun openAgain(s: Stream) {
            // The failed pair has already been stopped. Expose a manual retry
            // instead of reopening the same refused ranges.
            st.update { it.copy(error = "Playback failed", playing = false, buffering = false) }
        }
    }, ask = askCut)
    init { LocalProxy.addRenewer(renewer) }

    private var pinned = 0
    internal var hoverPreview = false
    /** the audio language picked for this video; null = the original */
    private var audioLang: String? = null
    private var caption: Caption? = null
    private var translateTo: String? = null
    /** the subtitle track added to the file (shown or not): the captions button only flips its visibility */
    @Volatile private var loadedCaption: Caption? = null
    @Volatile private var loadedTranslate: String? = null
    /** the audio stream added to the video (null: none, as for a live stream), and whether it was added again after failing */
    @Volatile private var audioUrl: String? = null
    @Volatile private var audioRetried = false
    /** polls in a row that found the same sound problem (it must last a second before it's shown) */
    private var soundBad = 0

    // Bind only the current screen. Hover previews and speculative reads
    // must never replace a window's main video.
    private class Owner(
        val scope: CoroutineScope, val lookups: CoroutineScope, val preferredAudio: String, val replace: (Stream) -> Stream?,
    ) {
        var autoVideo: List<Format>? = null
    }
    private var owner: Owner? = null
    private var recovery: Job? = null
    private var loadSequence = 0L
    private var triedRecovery = false
    private var refused = false
    private var pausedIntent = false
    private var confirmedPosition: Long? = null
    private var checkPair = false
    private var missingSamples = 0

    @Synchronized override fun historyPosition(videoId: String): Long? {
        val state = st.value
        if (state.videoId != videoId) return null
        return if (state.ended) state.durationMs else confirmedPosition
    }

    @Synchronized override fun bindRecovery(scope: CoroutineScope, lookups: CoroutineScope, preferredAudio: String, replace: (Stream) -> Stream?) {
        if (closing || stream == null) return
        owner = Owner(scope, lookups, preferredAudio, replace)
        if (refused) retry(false)
    }

    private fun cancelRecovery() {
        recovery?.cancel()
        recovery = null
    }

    @Synchronized override fun retryPlayback() = retry(true)

    // One automatic attempt per controller load. A user action can explicitly
    // start a new attempt. Capture neither the position nor the controls before
    // the lookup: a seek, pause or caption change while waiting still applies.
    private fun retry(manual: Boolean) {
        val active = owner ?: return
        val original = stream ?: return
        if (closing || recovery != null || st.value.error == null) return
        val method = YouTube.force
        if (!manual && (triedRecovery || !refused || method.isNotEmpty() || original.live)) return
        triedRecovery = true
        val renewed = fresh.replacement(original.id)
        st.update { it.copy(error = null, buffering = true, playing = !pausedIntent, ended = false) }
        val job = active.scope.launch(start = CoroutineStart.LAZY) {
            val next = try {
                withTimeoutOrNull(30_000) {
                    withContext(Dispatchers.IO) { resolve(active.lookups, original, renewed, manual) }
                }
            } catch (_: CancellationException) {
                coroutineContext.ensureActive()
                null
            } catch (_: Exception) { null }
            synchronized(this@MpvPlayer) {
                if (closing || owner !== active || stream !== original || recovery !== coroutineContext[Job]) return@launch
                recovery = null
                applyReplacement(original, next, method, manual)
            }
        }
        recovery = job
        job.start()
    }

    private fun applyReplacement(original: Stream, next: Stream?, method: String, manual: Boolean) {
        try {
            if (next != null && method == YouTube.force && next.canReplace(original, manual) && SabrReaders.claim(this, next)) {
                val active = owner
                val accepted = if (active == null) next else active.replace(next)
                if (accepted != null) {
                    // A pin can be available only at 30 fps. Keep the filtered list for a return to Auto.
                    val pin = if (pinned > 0 && accepted.video.none { it.height == pinned })
                        next.video.filter { it.height == pinned } else emptyList()
                    active?.autoVideo = accepted.video.takeIf { pin.isNotEmpty() }
                    restore(if (pin.isEmpty()) accepted else accepted.copy(video = accepted.video + pin))
                    return
                }
            }
        } catch (_: Exception) {
            // A rejected handoff must leave the retry control available.
        }
        SabrReaders.playing(this, null)
        st.update { it.copy(error = "Playback failed", buffering = false, playing = false) }
    }

    // A failed load of unknown duration can display zero while its private start is still valid.
    private fun restartPosition() = pending?.start ?: st.value.run {
        if (positionMs == 0L && (durationMs <= 0L || confirmedPosition == null)) lastStart else positionMs
    }

    @Synchronized override fun resumePosition(videoId: String): Long? =
        if (st.value.videoId == videoId) restartPosition() else null

    private fun restore(next: Stream) {
        val at = restartPosition()
        val selected = caption?.onStream(next)
        val standby = loadedCaption?.onStream(next)
        cancelCaptions()
        stream = next
        unstuck = 0; lastPos = -1.0; movedAt = System.currentTimeMillis(); goneAt = 0
        // An explicit per-video selection wins. A preferred dub may only appear on this client.
        if (audioLang == null) audioLang = owner?.preferredAudio?.takeIf { it.isNotEmpty() } ?: st.value.audioTrack
        // Keep the user's choice if a limited alternative lacks that track.
        // A later manual retry can offer it again.
        if (selected != null) caption = selected
        loadedCaption = selected ?: standby
        if (selected != null) loadedTranslate = translateTo
        if (loadedCaption == null) loadedTranslate = null
        set("sub-visibility", if (selected != null) "yes" else "no")
        holdSince = System.currentTimeMillis()
        holdFrames = true
        clearPicture()
        st.update { it.copy(captions = selected, captionsTranslated = translateTo.takeIf { selected != null },
            bufferedMs = at, soundIssue = null, playing = !pausedIntent, buffering = true, error = null, ended = false) }
        open(at, pausedIntent)
    }

    /** A refused companion track may otherwise play the remaining seconds
     * alone. Stop both before reporting the failure or handing off to SABR. */
    private fun refusedRange(): Boolean {
        if (!proxied.any(LocalProxy::refused) && sabrReaders.none { it.failed }) return false
        failTracks(proxied.firstNotNullOfOrNull(LocalProxy::cutAddress))
        return true
    }

    private fun failTracks(cut: String? = null) {
        SabrReaders.playing(this, null)
        refused = true
        positionVersion++
        begun = false
        checkPair = false
        missingSamples = 0
        again = null
        releaseSources()
        cancelCaptions()
        runCatching { cmd("stop") }
        st.update { it.copy(playing = false, buffering = false, ended = false, error = "Playback failed") }
        if (cut != null && !triedRecovery && !hoverPreview) {
            // Use the existing #651 lookup for a known cut, never a second
            // automatic request for the same load.
            triedRecovery = true
            cuts.cut(cut, stopped = true)
        } else retry(false)
    }

    private fun needsPairCheck() = audioUrl != null && (triedRecovery || stream?.client == "WEB_SABR")

    // A replacement may lose a companion track without a refused proxy GET.
    // A native restart may still succeed with just the sound or just the
    // picture. Require an actual video output and a listed audio track.
    // Missing properties on older mpv builds are not evidence of failure.
    private fun missingTrack(l: LibMpv, p: Pointer): Boolean {
        if (!checkPair) return false
        val video = str(l, p, "vo-configured")
        val missing = when (video) {
            "no" -> num(l, p, "audio-pts") != null
            "yes" -> str(l, p, "current-tracks/audio/id") == null &&
                num(l, p, "track-list/count")?.toInt()?.let { count ->
                    count > 0 && (0 until count).all { str(l, p, "track-list/$it/type") in listOf("video", "sub") }
                } == true
            else -> false
        }
        if (!missing) {
            if (video == "yes") checkPair = false
            missingSamples = 0
            return false
        }
        if (++missingSamples >= 5) failTracks()
        return true
    }

    val available get() = lib != null

    // ------------------------------------------------------------------ the picture
    /** where mpv draws, at the current size */
    private class Target(val w: Int, val h: Int) {
        val bitmap = Bitmap().apply {
            allocPixels(ImageInfo(w, h, ColorType.RGB_888X, ColorAlphaType.OPAQUE), (w * 4 + 63) / 64 * 64)
        }
        val addr = Pointer(bitmap.peekPixels()!!.addr)
    }

    // A render context, including its creation and destruction, belongs to one worker.
    @Volatile private var renderer: Renderer? = null
    private var gpuAttempted = false // EDT only. Do not retry a real GPU failure on every tray restore.
    private val generation = AtomicLong()
    private val wake = Semaphore(0)
    // kept in a field: JNA must not lose the callback while mpv holds it
    private val onUpdate = LibMpv.UpdateCallback { if (wake.availablePermits() == 0) wake.release() }
    private val apiType = LibMpv.cString("sw")
    // R G B and a byte mpv leaves at 0: Skia's RGB_888X never reads that byte (as alpha it would make the picture see-through)
    private val pixelFormat = LibMpv.cString("rgb0")
    private val swSize = Memory(8)
    private val stride = Memory(8)
    private var target: Target? = null
    /**
     * The frame on screen: a copy made once per frame and freed by hand when the next one
     * replaces it. (Drawing the bitmap itself made Skia copy it on every repaint into native
     * memory the garbage collector barely sees, and after a few minutes the app ran out of it.)
     */
    @Volatile private var front: Image? = null
    /**
     * Frames replaced but not freed yet (they are freed on the UI thread). When the app is in the
     * background, macOS slows that thread down (App Nap) while mpv goes on at 30-60 frames a second,
     * each a few MB: they piled up until the computer ran out of memory. Past a few, frames are dropped.
     */
    private val unfreed = java.util.concurrent.atomic.AtomicInteger(0)
    /** this video's frames left out so, as the picture stood while the sound went on (#651): Stats for nerds counts them */
    private val notDrawn = java.util.concurrent.atomic.AtomicInteger(0)
    private val sampling = FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE)
    /** bumped for every new frame: the Canvas reads it, so Compose repaints (only repaints) */
    private val frames = mutableIntStateOf(0)
    @Volatile private var view = IntSize.Zero
    private var lastDrawn = 0L
    /**
     * Pictures a second, at most: the screen's refresh rate, but no more than 60. Each picture is a full-size image
     * the GPU takes in; on a 144 Hz screen at 3x that was ~150 a second, and every few seconds the graphics driver
     * held the window up for ~300 ms (the freezes at fast speeds). Videos are 60 fps at most, so nothing is lost.
     */
    private val screenHz: Int = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.maxOf { it.displayMode.refreshRate }
    }.getOrDefault(60).let { if (it in 30..500) minOf(it, 60) else 60 }
    private val frameGap: Long = 1000L / screenHz
    @Volatile private var views = 0
    /** each view's size: mpv draws for the biggest (a small floating player beside the big one made the picture blurry) */
    private val sizes = java.util.concurrent.ConcurrentHashMap<Any, IntSize>()
    private fun sized() { view = sizes.values.maxByOrNull { it.width.toLong() * it.height } ?: IntSize.Zero; redraw = true; wake.release() }
    @Volatile private var closing = false
    /** the threads that ask mpv for its events and its state: shutdown() lets them finish before mpv goes */
    @Volatile private var askers: List<Thread> = emptyList()
    /** the view changed size: draw the current frame again even when paused */
    @Volatile private var redraw = false
    /**
     * The window is minimized or in the tray: its frames are dropped as when no view is open, and mpv plays on (the
     * sound too). Painting a picture nobody sees kept the UI thread busy all the time. Back on screen, the current
     * frame is drawn at once, paused or not.
     */
    @Volatile var hidden = false
        set(v) { if (field == v) return; field = v; if (!v) { redraw = true; wake.release() } }

    private fun mpv(): Pointer? {
        synchronized(lock) {
            h?.let { return it }
            if (closing) return null
            val l = lib ?: return null
            LibMpv.cNumbers()
            val p = l.mpv_create() ?: run { LibMpv.wontStart = true; return null }
            fun o(k: String, v: String) = l.mpv_set_option_string(p, k, v)
            o("vo", "libmpv")
            o("framedrop", "decoder+vo")     // behind (fast speeds): frames are skipped, not shown late
            // mpv doesn't see the screen here: told its refresh rate, it spaces the frames it keeps evenly
            o("display-fps-override", screenHz.toString())
            if (o("hwdec", "auto-copy-safe") < 0) o("hwdec", "auto-copy")   // GPU decoding, frames copied back for us
            o("idle", "yes"); o("keep-open", "no"); o("ytdl", "no")
            o("volume-max", "200")   // the Boost button: up to twice the slider
            o("input-default-bindings", "no"); o("input-vo-keyboard", "no"); o("osc", "no")
            // read ahead (5 minutes, up to 150 MB, mpv's own limit) and keep the last 50 MB for seeking back.
            // It was 500 + 100 MB: all of it sits in memory, and the app took 1.5 GB on a long video (#87)
            o("cache", "yes"); o("cache-secs", "300"); o("demuxer-readahead-secs", "300")
            o("demuxer-max-bytes", "150MiB"); o("demuxer-max-back-bytes", "50MiB")
            // after a skip outside what is loaded: plays again once a quarter second is in, not a whole second (#337)
            o("cache-pause-wait", "0.25")
            o("sub-auto", "no"); o("sub-font-size", "42")
            // captions as on YouTube: white on one see-through black box behind the lines (background-box; a box per
            // line overlaps the next one where two lines meet), else a box per line (opaque-box), else an outline
            boxStyle = if (o("sub-border-style", "background-box") >= 0) "background-box" else "opaque-box"
            box = boxStyle == "background-box" || o("sub-border-style", "opaque-box") >= 0
            if (box) o("sub-shadow-offset", "0") else o("sub-border-size", "2.5")
            capOpts { k, v -> o(k, v) }
            o("audio-display", "no"); o("audio-client-name", "TubeHaus")
            o("audio-device", audioDevice.ifEmpty { "auto" })
            if (light) { o("sws-scaler", "fast-bilinear"); o("sws-allow-zimg", "no") }
            o("terminal", "no"); o("msg-level", "all=warn")
            if (l.mpv_initialize(p) < 0) { l.mpv_terminate_destroy(p); return null }
            h = p
            askers = listOf(thread(isDaemon = true, name = "mpv-events") { events(l, p) }, thread(isDaemon = true, name = "mpv-state") { poll(l, p) })
            return p
        }
    }

    /** Skiko creates its context at the first paint. Never wait for that paint on the UI thread. */
    internal suspend fun prepareGpu(window: java.awt.Window) {
        repeat(40) {
            kotlinx.coroutines.delay(50)
            if (closing || gpuAttempted) return
            try {
                if (connectGpu(window)) return
            } catch (e: Exception) {
                System.err.println("[mpv] GPU video unavailable, using software: " + e.message)
                return
            } catch (e: LinkageError) {
                System.err.println("[mpv] OpenGL unavailable, using software: " + e.message)
                return
            }
            if (window.isShowing) window.repaint()
        }
        System.err.println("[mpv] No compatible OpenGL window, using software")
    }

    @Synchronized private fun connectGpu(window: java.awt.Window): Boolean {
        val owner = GpuWindow.capture(window) ?: return false
        val p = mpv() ?: return false
        synchronized(lock) {
            if (closing || h != p || gpuAttempted) return true
            // A cached stream or a window hidden in the tray can start before the first
            // paint. Acquire the GL resources before disturbing working software playback.
            val old = renderer
            val output = owner.open()
            gpuAttempted = true
            if (old == null) renderer = Renderer(lib!!, p, output)
            else replaceRenderer(old, output)
        }
        return true
    }

    // Called with the player and core locks, in that order. Never restart a stopped
    // or completed video. Before the first frame mpv may not have a time-pos yet.
    private fun replaceRenderer(old: Renderer, output: GpuVideo?) {
        val state = st.value
        val request = pending
        val audio = stream?.let(::soundOnly) == true
        val resume = !audio && stream != null && !state.ended && !refused && recovery == null && (state.error == null || old.broken)
        val pos = request?.start ?: if (!begun) lastStart else
            num(old.api, old.handle, "time-pos")?.let { (it * 1000).toLong() } ?: state.positionMs.takeIf { it > 0 } ?: lastStart
        val paused = request?.paused ?: pausedNow()
        if (!audio) old.api.mpv_command(old.handle, arrayOf("stop", null))
        old.retire()
        renderer = Renderer(old.api, old.handle, output, old)
        clearPicture()
        if (resume) open(pos, paused)
    }

    private inner class Renderer(val api: LibMpv, val handle: Pointer, output: GpuVideo?, previous: Renderer? = null) {
        @Volatile var broken = false
        /** drawn on the GPU: up to 4K then, so a 4K stream is worth loading (see [videoCap]) */
        @Volatile var onGpu = output != null
        val ready = CompletableFuture<Boolean>()
        val failed = AtomicBoolean()
        @Volatile var stopping = false
        private val worker: Thread = thread(isDaemon = true, name = "mpv-render") {
            var gpu = output
            var ctx: Pointer? = null
            try {
                // A core can have only one render context. Wait on this worker, never
                // on the EDT or with either of the player's locks held.
                previous?.worker?.join()
                if (closing || stopping) return@thread
                if (gpu != null) {
                    try {
                        ctx = gpu.create(api, handle)
                    } catch (e: Throwable) {
                        System.err.println("[mpv] GPU initialization failed, using software: " + e.message)
                        gpu.close()
                        gpu = null
                        onGpu = false
                    }
                }
                if (ctx == null) {
                    val result = PointerByReference()
                    check(api.mpv_render_context_create(result, handle, LibMpv.params(LibMpv.RENDER_PARAM_API_TYPE to apiType)) >= 0)
                    ctx = checkNotNull(result.value)
                }
                api.mpv_render_context_set_update_callback(ctx, onUpdate, null)
                ready.complete(gpu != null)
                if (gpu != null) System.err.println("[mpv] GPU video renderer ready (OpenGL)")
                renderLoop(this, ctx, gpu)
            } catch (e: Throwable) {
                if (ready.isDone && gpu != null) {
                    recover(e)
                    // Stop the file before freeing its video output. Otherwise mpv
                    // can report a spurious end/error for a video without audio.
                    while (!closing && !stopping) wake.tryAcquire(250, TimeUnit.MILLISECONDS)
                } else {
                    broken = true
                    ready.completeExceptionally(e)
                    System.err.println("[mpv] Renderer failed: " + e.message)
                }
            } finally {
                try {
                    ctx?.let { api.mpv_render_context_free(it) }
                } finally {
                    gpu?.close()
                }
            }
        }

        // Never run player commands from the render worker. Serialize the restart with
        // load/stop, including a video change while a GPU frame was waiting for the UI.
        fun recover(error: Throwable) {
            if (closing || stopping || !failed.compareAndSet(false, true)) return
            System.err.println("[mpv] GPU presentation failed, switching to software: " + error.message)
            thread(isDaemon = true, name = "mpv-fallback") {
                synchronized(this@MpvPlayer) {
                    synchronized(lock) {
                        if (renderer !== this@Renderer || closing || h != handle) return@thread
                        replaceRenderer(this@Renderer, null)
                    }
                }
            }
        }

        fun retire() {
            stopping = true
            wake.release()
        }

        fun finish() {
            retire()
            worker.join()
        }
    }

    private fun renderLoop(owner: Renderer, ctx: Pointer, gpu: GpuVideo?) {
        val l = owner.api
        while (!closing && !owner.stopping) {
            wake.tryAcquire(250, TimeUnit.MILLISECONDS)
            // Normal speed GL frames are already paced by mpv. Waiting a second time
            // loses pictures. Keep the cap for fast playback and slow displays.
            if (limitVideoRate(gpu != null, st.value.speed, screenHz)) {
                val wait = frameGap - (System.nanoTime() - lastDrawn) / 1_000_000
                if (wait > 0) Thread.sleep(wait)
            }
            if (closing || owner.stopping) break
            val epoch = generation.get()
            val fresh = l.mpv_render_context_update(ctx) and LibMpv.RENDER_UPDATE_FRAME != 0L
            if (!fresh && !redraw) continue
            if (owner.failed.get()) continue
            if (stream == null || views == 0 || hidden || unfreed.get() > 2) {
                if (fresh && stream != null && views > 0 && !hidden) notDrawn.incrementAndGet()
                if (fresh) gpu?.skip(l, ctx)
                continue
            }
            // Consume even the outgoing video's last frame so mpv needn't wait for it.
            val hold = holdFrames && System.currentTimeMillis() - holdSince < 3_000
            if (!hold) holdFrames = false
            val (w, h) = videoTarget(view, gpu != null, light) ?: continue
            redraw = false
            lastDrawn = System.nanoTime()
            if (gpu != null) {
                gpu.draw(l, ctx, w, h, hold, { img ->
                    if (closing || owner.stopping || owner.failed.get() || generation.get() != epoch) img.close()
                    else show(img, gpu.window, epoch)
                }, owner::recover) {
                    if (!closing && !owner.stopping && !owner.failed.get()) { redraw = true; wake.release() }
                }
                continue
            }
            val t = target?.takeIf { it.w == w && it.h == h } ?: Target(w, h).also { target?.bitmap?.close(); target = it }
            swSize.setInt(0, w); swSize.setInt(4, h)
            stride.setLong(0, t.bitmap.rowBytes.toLong())
            val p = LibMpv.params(
                LibMpv.RENDER_PARAM_SW_SIZE to swSize,
                LibMpv.RENDER_PARAM_SW_FORMAT to pixelFormat,
                LibMpv.RENDER_PARAM_SW_STRIDE to stride,
                LibMpv.RENDER_PARAM_SW_POINTER to t.addr,
            )
            if (l.mpv_render_context_render(ctx, p) >= 0 && !hold && generation.get() == epoch) {
                t.bitmap.notifyPixelsChanged()
                show(Image.makeFromBitmap(t.bitmap), epoch = epoch)
            }
        }
    }

    /** the most mpv draws, whatever the window or the screen: see [videoBox] */
    private fun box() = videoBox(renderer?.onGpu == true, light)

    /** puts [img] on screen; the old frame is freed on the UI thread, after any repaint still using it */
    private var frontWindow: GpuWindow? = null
    private val pictureLock = Any()
    private fun show(img: Image?, window: GpuWindow? = null, epoch: Long = generation.get()) = synchronized(pictureLock) {
        // A final mpv update can arrive even after stop() cleared the last frame.
        if (img != null && (closing || stream == null || generation.get() != epoch)) {
            img.close()
            return@synchronized
        }
        val old = front
        val owner = frontWindow
        front = img
        frontWindow = window
        frames.intValue++
        if (old != null) {
            unfreed.incrementAndGet()
            SwingUtilities.invokeLater {
                try {
                    if (owner == null) old.close() else owner.release(old)
                } finally { unfreed.decrementAndGet() }
            }
        }
    }

    private fun clearPicture() {
        generation.incrementAndGet()
        show(null)
    }

    /**
     * A new video is loading: no frame is put on screen until it starts playing. Until mpv has let go of the
     * old file it can still draw a last frame of it, which showed the previous video for a moment.
     */
    @Volatile private var holdFrames = false
    // and at most this long, should the start never be told
    @Volatile private var holdSince = 0L

    // ------------------------------------------------------------------ mpv's side
    private fun cmd(vararg a: String): Int = calls.read {
        val p = mpv() ?: return -1
        lib!!.mpv_command(p, arrayOf(*a, null))
    }

    /** Settings → caption size, background and position (#54): (size %, box opacity %, 0 bottom / 1 higher / 2 top) */
    @Volatile private var capStyle = Triple(100, 75, 0)
    /** this mpv draws a box behind captions (0.38+) */
    @Volatile private var box = true
    @Volatile private var boxStyle = "opaque-box"

    private fun capOpts(o: (String, String) -> Unit) {
        val (size, bg, pos) = capStyle
        o("sub-scale", (size / 100.0).toString())
        if (box) {
            if (bg > 0) {
                val c = "#%02X080808".format(bg * 255 / 100)
                o("sub-border-style", boxStyle); o("sub-back-color", c)
                // background-box: the box is the back colour, the border an outline round the letters (none here)
                o("sub-border-color", if (boxStyle == "background-box") "#00000000" else c)
                // per line the padding stays under half the line gap, so neighbouring boxes don't overlap
                o("sub-border-size", if (boxStyle == "background-box") "6" else "3")
            }
            else { o("sub-border-style", "outline-and-shadow"); o("sub-border-color", "#FF000000"); o("sub-border-size", "2.5") }
        }
        o("sub-align-y", if (pos == 2) "top" else "bottom")
        // the controls are up: bottom captions step over them (mpv counts on a 720-high frame)
        o("sub-margin-y", if (pos == 1) "160" else if (pos != 2 && capLift) "120" else "40")
    }

    @Volatile private var capLift = false
    override fun setCaptionLift(up: Boolean) {
        if (up == capLift) return
        capLift = up
        if (h != null) capOpts { k, v -> set(k, v) }
    }

    override fun setCaptionStyle(size: Int, bg: Int, pos: Int) {
        capStyle = Triple(size, bg, pos)
        if (h != null) capOpts { k, v -> set(k, v) }
    }

    /** Settings → Read further ahead: 20 minutes and up to 2 GB instead of 5 minutes and 150 MB */
    override fun setReadAhead(long: Boolean) {
        longAhead = long
        set("cache-secs", if (long) "1200" else "300"); set("demuxer-readahead-secs", if (long) "1200" else "300")
        memory()
    }

    @Volatile private var longAhead = false
    @Volatile private var bufferMb = 0
    override val memoryLimit get() = true

    /** Settings → Memory for the video (#87): an exact number of MB, three quarters ahead and a quarter behind */
    override fun setBufferMb(mb: Int) {
        bufferMb = mb
        memory()
    }

    private fun memory() {
        if (bufferMb > 0) {
            set("demuxer-max-bytes", "${bufferMb * 3 / 4}MiB"); set("demuxer-max-back-bytes", "${maxOf(bufferMb / 4, 1)}MiB")
        } else {
            set("demuxer-max-bytes", if (longAhead) "2GiB" else "150MiB"); set("demuxer-max-back-bytes", "50MiB")
        }
    }

    /**
     * Settings → Lower processor use: every frame is scaled and turned into RGB on the processor here (the sw
     * render API), so even with the GPU decoding an older processor (i7-3770) ran at 80%. Drawn at most 720p with
     * swscale's quickest scaler instead.
     */
    @Volatile private var light = false
    override val canLightPicture get() = true
    override fun setLightPicture(on: Boolean) {
        if (on == light) return
        light = on
        if (h == null) return
        set("sws-scaler", if (on) "fast-bilinear" else "bicubic"); set("sws-allow-zimg", if (on) "no" else "yes")
        redraw = true; wake.release()
    }

    /** Settings → Sound output (#46): for example ALSA when PipeWire's default doesn't play */
    @Volatile private var audioDevice = ""

    @Synchronized override fun audioDevices(): List<Pair<String, String>> {
        val p = mpv() ?: return emptyList()
        val text = str(lib!!, p, "audio-device-list") ?: return emptyList()
        return runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(text).jsonArray.mapNotNull { e ->
                val o = e.jsonObject
                val name = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                name to (o["description"]?.jsonPrimitive?.content ?: "")
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized override fun setAudioDevice(name: String) {
        if (name == audioDevice) return
        audioDevice = name
        val p = h ?: return
        set("audio-device", name.ifEmpty { "auto" })
        // mpv dropped the sound when the last device wouldn't open: take it up again on this one
        val l = lib!!
        if (stream != null && str(l, p, "current-tracks/audio/id") == null) {
            val n = num(l, p, "track-list/count")?.toInt() ?: 0
            (0 until n).firstOrNull { str(l, p, "track-list/$it/type") == "audio" }
                ?.let { str(l, p, "track-list/$it/id") }?.let { set("aid", it) }
        }
    }

    // The core starts in copy mode. Only change the decoder when the rendering path
    // or an active CPU filter requires it, including a mid-stream software fallback.
    private var directDecode = false
    private fun decodeForVideo() {
        synchronized(lock) {
            val video = renderer ?: return
            if (closing || video.stopping || !video.ready.isDone || video.ready.isCompletedExceptionally) return
            val direct = video.ready.getNow(false) && vfNow.isEmpty()
            if (direct == directDecode) return
            if (direct) {
                directDecode = video.api.mpv_set_property_string(video.handle, "hwdec", "auto-safe") >= 0
            } else {
                if (video.api.mpv_set_property_string(video.handle, "hwdec", "auto-copy-safe") < 0) set("hwdec", "auto-copy")
                directDecode = false
            }
        }
    }

    private fun set(k: String, v: String) {
        calls.read {
            val p = mpv() ?: return
            lib!!.mpv_set_property_string(p, k, v)
        }
    }

    // Older mpv can queue an unidentified START and END before the new
    // START. Wait for a stable idle core before publishing such an end.
    private class UnidentifiedEnd(val reason: Int, var idle: Boolean = false)
    private var unidentifiedEnd: UnidentifiedEnd? = null

    private fun finishEntry(reason: Int) {
        begun = false
        SabrReaders.playing(this, null)
        when (reason) {
            LibMpv.END_FILE_REASON_EOF -> {
                if (missingSamples > 0) failTracks()
                else if (st.value.videoId != null && !endedEarly()) {
                    releaseSources()
                    st.update { it.copy(ended = true, playing = false, buffering = false) }
                }
            }
            LibMpv.END_FILE_REASON_ERROR -> {
                releaseSources()
                st.update { it.copy(error = "Playback failed", buffering = false, playing = false, ended = false) }
            }
        }
    }

    private fun events(l: LibMpv, p: Pointer) {
        // until shutdown(), which wakes the wait below at once
        while (!closing) {
            val e = l.mpv_wait_event(p, 1.0)
            when (e.getInt(0)) {
                LibMpv.EVENT_SHUTDOWN -> return
                LibMpv.EVENT_START_FILE -> synchronized(this) {
                    if (closing || stream == null || pending != null || refused || recovery != null || st.value.error != null) return@synchronized
                    // A previous file's START and END can both be queued behind a
                    // replacement. Match the playlist entry before retiring URLs.
                    val expected = proxyEntry
                    val actual = if (expected != null) e.getPointer(16)?.getLong(0) else null
                    if (actual == null) proxyEntry = null // no start-file data before libmpv 1.108
                    begun = actual == null || actual == expected
                    if (begun) {
                        unidentifiedEnd = null
                        positionVersion++
                    }
                }
                LibMpv.EVENT_END_FILE -> synchronized(this) {
                    if (closing || !begun || refusedRange()) return@synchronized
                    val reason = e.getPointer(16)?.getInt(0) ?: -1
                    if (reason != LibMpv.END_FILE_REASON_EOF && reason != LibMpv.END_FILE_REASON_ERROR) return@synchronized
                    if (proxyEntry == null) unidentifiedEnd = UnidentifiedEnd(reason)
                    else finishEntry(reason)
                }
                // the new video plays: its frames may show (and the first one at once)
                LibMpv.EVENT_PLAYBACK_RESTART -> synchronized(this) {
                    if (!begun || closing || recovery != null) return@synchronized
                    checkPair = needsPairCheck()
                    if (checkPair) missingTrack(l, p)
                    if (holdFrames) { holdFrames = false; redraw = true; wake.release() }
                }
                LibMpv.EVENT_FILE_LOADED -> {
                    val track = synchronized(this) {
                        // An old event can outlive a stop or a rejected replacement.
                        if (stream == null || pending != null || !begun || refused || recovery != null) return@synchronized null
                        checkPair = needsPairCheck()
                        st.update { it.copy(ended = false, error = null) }
                        set("network-timeout", readTimeout())
                        loadedCaption?.let { Triple(it, loadedTranslate, captionVersion.get()) }
                    }
                    track?.let { (c, to, epoch) -> addSubs(c, to, epoch) }
                }
            }
        }
    }

    private fun num(l: LibMpv, p: Pointer, name: String): Double? {
        val r = DoubleByReference()
        return if (l.mpv_get_property(p, name, LibMpv.FORMAT_DOUBLE, r) >= 0) r.value else null
    }

    private fun str(l: LibMpv, p: Pointer, name: String): String? {
        val r = l.mpv_get_property_string(p, name) ?: return null
        return try { r.getString(0, "UTF-8") } finally { l.mpv_free(r) }
    }

    /**
     * A video that stops moving while it should play (mpv waiting for data that never comes), plays on without its
     * sound or under a still picture, or ends well before its end (a stream that broke off: YouTube refused it
     * part-way, or the network was gone longer than LocalProxy waits) is opened again where it was, as going to
     * another video and back did by hand. At most [MAX_UNSTICK] times in a row: once it is a minute away from where
     * it was last opened again, the count starts over, so a long video that stops now and then is never left
     * standing because earlier stops used the tries up.
     */
    @Volatile private var lastPos = -1.0
    @Volatile private var movedAt = 0L
    @Volatile private var unstuck = 0
    @Volatile private var unstuckAt = 0.0
    private var goneAt = 0L

    /** an opening again on its way, and where: a seek meanwhile moves it, any other opening or a stop calls it off */
    private class Again(var atMs: Long)
    private var again: Again? = null

    /** opens [s] again at [pos], [why] it needs it; false when the tries are used up */
    @Synchronized private fun reopen(s: Stream, pos: Double, why: String): Boolean {
        // being asked for anew (a cut-off): that opens it, or this does once the ask fails
        if (stream !== s || again != null || cuts.replaces(s)) return true
        if (unstuck > 0 && kotlin.math.abs(pos - unstuckAt) > UNSTICK_AFRESH_S) unstuck = 0
        if (unstuck >= MAX_UNSTICK) return false
        unstuck++
        unstuckAt = pos
        movedAt = System.currentTimeMillis()
        System.err.println("mpv: ${s.id} $why at ${"%.1f".format(pos)} s, opening it again there ($unstuck)")
        val a = Again((pos * 1000).toLong()).also { again = it }
        thread(isDaemon = true, name = "mpv-unstick") {
            // playing or paused as it is by then: a video loaded paused that the user started since plays on
            synchronized(this@MpvPlayer) { if (again === a) open(a.atMs, paused = pausedNow()) }
        }
        return true
    }

    /** mpv is paused (by the user or a load that asked for it; waiting for data isn't a pause) */
    private fun pausedNow(): Boolean {
        val p = mpv() ?: return !opts.autoplay
        return str(lib!!, p, "pause") == "yes"
    }

    @Synchronized private fun watchStuck(s: Stream, pos: Double?, paused: Boolean) {
        val now = System.currentTimeMillis()
        val cur = st.value
        if (paused || pos == null || cur.ended || cur.error != null || pos != lastPos) { lastPos = pos ?: -1.0; movedAt = now; return }
        if (now - movedAt < STUCK_MS) return
        if (!reopen(s, pos, "stuck")) movedAt = now
    }

    /**
     * One of the two streams ran out well before the video's end (it broke off), and mpv plays on with the other:
     * - the sound: mpv still holds the track, but it has no sound position (audio-pts)
     * - the picture: what mpv holds of it ([cached], the time it reaches) ends behind the position, as the sound plays
     *   on under the last frame (a picture that's only late makes mpv wait instead, paused for the cache)
     */
    @Synchronized private fun watchTracks(l: LibMpv, p: Pointer, s: Stream, pos: Double?, dur: Double?, cached: Double?, playing: Boolean) {
        val gone = if (!playing || pos == null || s.live || (dur != null && pos >= dur - EARLY_END_S)) null
            else if (cached != null && cached < pos - 1) "ran out of picture"
            else if (audioUrl != null && str(l, p, "current-tracks/audio/id") != null && str(l, p, "audio-pts") == null) "lost its sound"
            else null
        val now = System.currentTimeMillis()
        if (gone == null) goneAt = 0
        else if (goneAt == 0L) goneAt = now
        else if (now - goneAt >= TRACK_GONE_MS) { goneAt = 0; reopen(s, pos!!, gone) }
    }

    /** mpv says the video ended, well before its length: the stream broke off, and it is opened again where it was
     *  (when tries are left), so the next video starts only at the real end */
    @Synchronized private fun endedEarly(): Boolean {
        val s = stream ?: return false
        val cur = st.value
        val pos = cur.positionMs / 1000.0
        val dur = cur.durationMs / 1000.0
        if (s.live || dur <= 0 || pos >= dur - EARLY_END_S) return false
        if (!reopen(s, pos, "ended early")) {
            releaseSources()
            st.update { it.copy(error = "Playback failed", playing = false, buffering = false, ended = false) }
        }
        return true
    }

    /** Stats for nerds' lines, read once a second by [poll] */
    @Volatile private var nerds: List<Pair<String, String>> = emptyList()
    override fun nerdStats() = nerds

    private fun poll(l: LibMpv, p: Pointer) {
        var round = 0
        while (!closing) {
            Thread.sleep(200)
            val sampled: Long
            val s = synchronized(this) {
                sampled = positionVersion
                if (begun && !closing && !refusedRange()) unidentifiedEnd?.let { end ->
                    val idle = str(l, p, "idle-active") != "no"
                    if (idle && end.idle) {
                        unidentifiedEnd = null
                        finishEntry(end.reason)
                    } else end.idle = idle
                }
                if (pending == null && !refused && recovery == null) stream else null
            }
            if (s == null) { StayAwake.set(this, false); continue }
            // where a picture stops while the sound goes on: GPU decoding or not, and who dropped frames (#651)
            if (round++ % 5 == 0) nerds = listOf(
                "Hardware decoding" to (str(l, p, "hwdec-current")?.takeIf { it.isNotEmpty() && it != "no" } ?: "Off"),
                "Dropped frames" to (num(l, p, "frame-drop-count")?.toLong() ?: 0L).toString(),
                "Dropped by the decoder" to (num(l, p, "decoder-frame-drop-count")?.toLong() ?: 0L).toString(),
                "Frames not drawn" to notDrawn.get().toString(),
            )
            val pos = num(l, p, "time-pos")
            val dur = num(l, p, "duration")
            val paused = str(l, p, "pause") == "yes"
            val idle = str(l, p, "idle-active") == "yes"
            val seeking = str(l, p, "seeking") == "yes"
            val waiting = seeking || str(l, p, "paused-for-cache") == "yes"
            val speed = num(l, p, "speed")
            val cached = num(l, p, "demuxer-cache-time")
            if (synchronized(this) {
                    stream !== s || sampled != positionVersion || !begun || st.value.error != null || st.value.ended ||
                        (pos != null && !idle && !waiting && missingTrack(l, p))
                }) {
                StayAwake.set(this, st.value.playing)
                continue
            }
            // audio-add can block in the native client. Do not hold the player
            // monitor while waiting for it.
            val sound = soundProblem(l, p, playing = pos != null && !paused && !idle)
            // A seek or replay can keep the same Stream while replacing its position.
            synchronized(this) {
                if (closing || stream !== s || sampled != positionVersion || !begun || st.value.error != null ||
                    st.value.ended || refusedRange()) return@synchronized
                // A slow seek can outlive the watchdog. Never reopen at
                // the old native time if the requested position is pending.
                val target = if (seeking && pos != null) lastStart / 1000.0 else pos
                watchStuck(s, target, paused || idle)
                watchTracks(l, p, s, pos, dur, cached, playing = !paused && !idle && !waiting)
                if (pos != null && !idle && !waiting) confirmedPosition = (pos * 1000).toLong()
                val playing = if (pos == null) !pausedIntent && (triedRecovery || (!paused && !idle)) else !paused && !idle
                st.update {
                    it.copy(
                        videoId = s.id,
                        playing = playing,
                        // from loadfile until the first frame there is no position yet
                        buffering = waiting || (playing && pos == null),
                        // mpv can still report the old time while seeking.
                        positionMs = if (pos == null || seeking) it.positionMs else (pos * 1000).toLong(),
                        durationMs = dur?.let { x -> (x * 1000).toLong() } ?: (s.lengthSec * 1000L),
                        speed = speed?.toFloat() ?: it.speed,
                        bufferedMs = cached?.let { x -> (x * 1000).toLong() } ?: 0,
                        soundIssue = sound,
                    )
                }
            }
            StayAwake.set(this, st.value.playing)       // the screen stays on while a video plays (#137)
        }
        StayAwake.set(this, false)
    }

    /**
     * mpv plays the picture on in silence when the sound can't play, and says so only in its log:
     * find out why, so the app can say it. Checked while playing, and shown once it lasts a second.
     */
    private fun soundProblem(l: LibMpv, p: Pointer, playing: Boolean): String? {
        if (!playing) return st.value.soundIssue
        val track = str(l, p, "current-tracks/audio/id")
        // a track that's there but not playing: mpv drops it when the sound device won't open
        val listed = (0 until (num(l, p, "track-list/count")?.toInt() ?: 0)).any { str(l, p, "track-list/$it/type") == "audio" }
        val problem = when {
            track == null && listed -> "No sound: the speaker or headphones wouldn't open. Pick one in Settings → Playback → Sound output."
            // the audio stream (a separate download) failed: add it once more
            track == null && audioUrl != null -> {
                if (!audioRetried && soundBad >= 5) { audioRetried = true; soundBad = 0; cmd("audio-add", audioUrl!!, "select"); return null }
                "The sound didn't load. Try playing the video again."
            }
            track == null -> null
            str(l, p, "current-ao").isNullOrEmpty() -> "No sound: the speaker or headphones wouldn't open. Pick one in Settings → Playback → Sound output."
            str(l, p, "ao-mute") == "yes" || num(l, p, "ao-volume")?.let { it <= 0.0 } == true -> "No sound: TubeHaus is muted or at 0 in the system's volume mixer."
            else -> null
        }
        if (problem == null) { soundBad = 0; return null }
        soundBad++
        return if (soundBad >= 5) problem else st.value.soundIssue
    }

    // ------------------------------------------------------------------ choosing streams
    /** the language you picked for this video, else the original track */
    private fun pickAudio(s: Stream): Format? {
        val main = audioLang?.let { lang ->
            s.audio.filter { it.audioLang == lang }.ifEmpty {
                s.audio.filter { it.audioLang?.substringBefore('-') == lang.substringBefore('-') }
            }
        }?.ifEmpty { null } ?: s.audio.filter { it.audioDefault }.ifEmpty { s.audio }
        return Dash.audioFor(main, opts.audioQuality).firstOrNull()
            ?: main.filter { it.codecFamily == "opus" }.maxByOrNull { it.bitrate } ?: main.maxByOrNull { it.bitrate }
    }

    private fun source(u: String): String = when {
        u.startsWith("file:") -> java.io.File(java.net.URI(u)).absolutePath
        u.startsWith("http://127.0.0.1:") -> Sabr.observe(u)?.also {
            it.preview = hoverPreview
            sabrReaders += it
        }?.url ?: u
        else -> LocalProxy.wrap(u).also { proxied += it }
    }

    /** mpv has begun what was opened last: an end it tells of before that is the one before's */
    private var begun = false

    /** LocalProxy's addresses of what is open: let go of once something else is, or nothing */
    private var proxied = emptyList<String>()
    private var sabrReaders = emptyList<Sabr.Reader>()
    // Let the loopback server report its 90-second stall and retire
    // the stalled run before mpv abandons the request.
    private fun readTimeout() = if (sabrReaders.isEmpty()) "60" else "105"
    private var proxyEntry: Long? = null

    private var positionVersion = 0L
    private var lastStart = 0L
    private class Pending(var start: Long, var paused: Boolean)
    private var pending: Pending? = null

    private fun soundOnly(s: Stream, options: PlayOptions = opts) = options.audioOnly && !s.live && s.video.isNotEmpty() && s.audio.isNotEmpty()

    // A cached stream can arrive while a render context is still being created.
    // Keep only the latest request and its controls. A stop invalidates it too.
    private fun awaitVideo(start: Long, paused: Boolean): Boolean {
        val video = synchronized(lock) {
            if (closing) return false
            val old = renderer
            if (old != null && !old.broken) old else {
                Renderer(lib!!, h ?: return false, null, old).also { renderer = it }
            }
        }
        if (video.ready.isDone && !video.ready.isCompletedExceptionally && !video.broken) return true
        val request = Pending(start, paused)
        pending = request
        video.ready.whenComplete { _, error ->
            SwingUtilities.invokeLater {
                synchronized(this) {
                    if (closing || pending !== request || renderer !== video) return@synchronized
                    pending = null
                    if (error == null && !video.broken) open(request.start, request.paused)
                    else setupFailed("Playback failed")
                }
            }
        }
        return false
    }

    private fun setupFailed(message: String) {
        SabrReaders.playing(this, null)
        st.update { it.copy(error = message, playing = false, buffering = false) }
    }

    /** opens the video at [startMs], [paused] or not (as its load asked, unless told) */
    @Synchronized private fun open(startMs: Long, paused: Boolean = !opts.autoplay) {
        cancelRecovery()
        cancelCaptions()
        SabrReaders.playing(this, stream)
        pausedIntent = paused
        refused = false
        checkPair = false
        missingSamples = 0
        positionVersion++
        again = null
        pending = null
        begun = false
        unidentifiedEnd = null
        val before = proxied
        proxied = emptyList()
        sabrReaders.forEach { it.close() }
        sabrReaders = emptyList()
        proxyEntry = null
        lastStart = startMs
        // A track change supersedes the failure. A stale Retry must not race the new load.
        if (st.value.error != null) st.update { it.copy(error = null, buffering = true, playing = !paused) }
        try {
            loadFile(startMs, paused)
        } catch (failure: Throwable) {
            // A partial handoff can leave the old file playing and one or both
            // new addresses registered. Retire both sets and preserve the error.
            try { failOpen() } catch (e: Throwable) { if (e !== failure) failure.addSuppressed(e) }
            throw failure
        } finally {
            // Only after mpv has been told to drop them, so an old file's end
            // cannot be treated as an early end of its replacement.
            before.forEach { LocalProxy.release(it) }
        }
    }

    private fun loadFile(startMs: Long, paused: Boolean) {
        val s = stream ?: return
        if (mpv() == null) {
            if (lib == null && MpvDownload.possible) {
                // no libmpv on this Linux: fetch it, then open this video again
                st.update { it.copy(error = null, buffering = true) }
                val request = Pending(startMs, paused)
                pending = request
                MpvDownload.start { ok ->
                    val loaded = if (ok) LibMpv.load() else null
                    synchronized(this) {
                        if (closing || lib != null) return@synchronized
                        // A stopped preview can use the library on its next hover,
                        // but no completion may consume a newer player's request.
                        if (pending == null) {
                            lib = loaded
                            return@synchronized
                        }
                        if (pending !== request) return@synchronized
                        pending = null
                        if (loaded == null) {
                            setupFailed(LibMpv.MISSING)
                            return@synchronized
                        }
                        lib = loaded
                        // These commands had no core to reach in load(). Apply the
                        // latest controls before opening even a silent hover preview.
                        val state = st.value
                        set("volume", (state.volume * 100 * boost).roundToInt().toString())
                        set("mute", if (state.muted) "yes" else "no")
                        set("sub-visibility", if (caption != null) "yes" else "no")
                        open(request.start, request.paused)
                    }
                }
                return
            }
            setupFailed(LibMpv.MISSING)
            return
        }
        if (!soundOnly(s)) {
            if (!awaitVideo(startMs, paused)) return
            decodeForVideo()
        }
        val heights = s.video.map { it.height }.distinct().sorted()
        val languages = s.audio.mapNotNull { f -> f.audioLang?.let { it to (f.audioTrackName ?: it) } }.distinctBy { it.first }
        val audioNow = if (s.live || s.video.isEmpty()) null else pickAudio(s)?.audioLang
        val height = if (pinned == 0 || pinned in heights) pinned else pickVideo(s.video, pinned, opts.codec, exact = true)?.height ?: 0
        st.update { it.copy(heights = heights, height = height, buffering = true, audioTracks = languages, audioTrack = audioNow) }
        val url: String
        cmd("change-list", "audio-files", "clr", "")
        audioUrl = null
        audioRetried = false
        soundBad = 0
        if (s.live || s.video.isEmpty()) {
            url = s.hls?.let { if (it.startsWith("file:")) source(it) else it } ?: return
        } else if (soundOnly(s)) {
            // music: the sound alone (the app shows the cover)
            val a = pickAudio(s) ?: return
            st.update { it.copy(videoItag = 0, audioItag = a.itag) }
            url = source(a.url)
        } else {
            val video = if (pinned == 0) owner?.autoVideo ?: s.video else s.video
            val v = pickVideo(video, videoCap(video), opts.codec, exact = pinned > 0) ?: return
            // through the local proxy, which fetches in 10 MB pieces (YouTube crawls on one long request);
            // a downloaded video is opened straight from its files
            url = source(v.url)
            val a = pickAudio(s)
            st.update { it.copy(videoItag = v.itag, audioItag = a?.itag ?: 0) }
            a?.let { audioUrl = source(it.url); cmd("change-list", "audio-files", "append", audioUrl!!) }
        }
        // through LocalProxy, mpv waits longer than it does; a live stream, or the app's own server: mpv's default
        set("network-timeout", if (proxied.isEmpty()) readTimeout() else LocalProxy.MPV_TIMEOUT_S.toString())
        // The previous subtitle fetch may have been cancelled before it
        // could turn visibility on. Keep standby-only captions hidden.
        set("sub-visibility", if (st.value.captions != null) "yes" else "no")
        set("start", if (startMs > 0) "+%.1f".format(java.util.Locale.ROOT, startMs / 1000.0) else "none")
        set("loop-file", if (opts.loop) "inf" else "no")
        set("speed", opts.speed.toString())
        set("pause", if (paused) "yes" else "no")
        set("force-media-title", opts.title.ifEmpty { s.title })
        // a live stream from the connected server is opened by mpv itself and needs the server's login
        // (and its extra headers) as a list: a comma would split a header, so one with a comma is left out
        val fields = Net.serverExtra(url).map { "${it.key}: ${it.value}" } + listOfNotNull(Net.serverAuth(url)?.let { "Authorization: $it" })
        set("http-header-fields", fields.filter { ',' !in it }.joinToString(","))
        // live: two segments behind the edge (FFmpeg starts three back)
        cmd("set", "demuxer-lavf-o", if (s.live) "live_start_index=-2" else "")
        if (cmd("loadfile", url, "replace") < 0) {
            // mpv rejected the command before taking ownership of the new file.
            failOpen()
        } else {
            // "replace" leaves exactly one entry. The event thread uses the
            // same monitor, so it cannot consume START until this is recorded.
            proxyEntry = h?.let { str(lib!!, it, "playlist/0/id") }?.toLongOrNull()
        }
    }

    // ------------------------------------------------------------------ VideoPlayer
    @Synchronized override fun load(s: Stream, o: PlayOptions) {
        if (hoverPreview && !SabrReaders.claim(this, s)) { stop(); return }
        cancelRecovery()
        owner = null
        loadSequence++
        triedRecovery = false
        confirmedPosition = null
        // a new video: the stuck-video watch starts over
        unstuck = 0; lastPos = -1.0; movedAt = System.currentTimeMillis(); goneAt = 0
        cuts.reset(); notDrawn.set(0)
        if (stream?.id != s.id) audioLang = null
        // The first video after a song may have to wait for a renderer. Do not
        // attribute the old song's audio or position to the incoming video.
        if (stream?.let { soundOnly(it) } == true && !soundOnly(s, o)) stop()
        cancelCaptions()
        stream = s
        opts = o
        pinned = 0
        caption = o.captions
        translateTo = if (o.captions != null && o.captionLang != null && o.captions.lang.substringBefore('-') != o.captionLang) o.captionLang else null
        loadedCaption = caption ?: o.standbyCaption
        loadedTranslate = if (caption != null) translateTo else o.standbyTranslate
        set("sub-visibility", if (caption != null) "yes" else "no")
        val muted = st.value.muted
        // Closing before the first poll must never save a resume point with zero
        // duration. Keep an unknown-length start private until mpv reports it.
        st.value = PlayerState(videoId = s.id, buffering = true, speed = o.speed,
            positionMs = if (s.lengthSec > 0) o.startMs else 0, durationMs = s.lengthSec.coerceAtLeast(0) * 1000L,
            captions = caption, captionsTranslated = translateTo, volume = o.volume, muted = muted)
        holdSince = System.currentTimeMillis()
        holdFrames = true
        clearPicture()
        set("volume", (o.volume * 100 * boost).roundToInt().toString())
        open(o.startMs)
    }

    @Synchronized override fun play() {
        pausedIntent = false
        if (recovery != null || (refused && st.value.buffering)) { st.update { it.copy(playing = true) }; return }
        if (st.value.error != null && owner != null) { retry(true); return }
        if (st.value.ended) { st.update { it.copy(ended = false, positionMs = 0) }; open(0, paused = false); return }
        pending?.paused = false
        set("pause", "no")
    }

    @Synchronized override fun pause() {
        pausedIntent = true
        if (recovery != null || (refused && st.value.buffering)) { st.update { it.copy(playing = false) }; return }
        pending?.paused = true
        set("pause", "yes")
    }
    @Synchronized override fun seekTo(ms: Long) {
        positionVersion++
        missingSamples = 0
        // an opening again on its way goes there, and the watches start over from there
        again?.atMs = ms
        pending?.start = ms
        lastStart = ms
        lastPos = -1.0; movedAt = System.currentTimeMillis(); goneAt = 0
        if (st.value.ended) { st.update { it.copy(ended = false, positionMs = ms) }; open(ms); return }
        st.update { it.copy(positionMs = ms) }
        if (recovery != null || refused || st.value.error != null) return
        proxied.forEach(LocalProxy::seek)
        sabrReaders.forEach { it.failed = false }
        cmd("seek", "%.1f".format(java.util.Locale.ROOT, ms / 1000.0), "absolute")
    }
    override fun setSpeed(x: Float) { opts = opts.copy(speed = x); set("speed", x.toString()); st.update { it.copy(speed = x) } }

    // mpv's pitch property (its own filter), kept from one file to the next
    override val canPitch get() = true
    override fun setPitch(semitones: Float) { set("pitch", Math.pow(2.0, semitones / 12.0).toString()) }

    @Synchronized override fun setHeight(h: Int) {
        pinned = h
        if (recovery != null || (refused && st.value.buffering)) { st.update { it.copy(height = h) }; return }
        open(restartPosition(), pausedIntent)
    }

    @Synchronized override fun setAudioTrack(lang: String) {
        audioLang = lang
        if (recovery != null || (refused && st.value.buffering)) { st.update { it.copy(audioTrack = lang) }; return }
        open(restartPosition(), pausedIntent)
    }

    @Synchronized override fun setCaptions(c: Caption?, translateTo: String?) {
        caption = c
        this.translateTo = translateTo
        st.update { it.copy(captions = c, captionsTranslated = translateTo.takeIf { c != null }) }
        if (c == null || (c == loadedCaption && translateTo == loadedTranslate)) {
            set("sub-visibility", if (c != null) "yes" else "no")
            return
        }
        cancelCaptions()
        val epoch = captionVersion.get()
        loadedCaption = c
        loadedTranslate = translateTo
        if (recovery != null || refused) return
        // another track: mpv downloads it, so not on the UI thread
        thread(isDaemon = true, name = "mpv-subs") {
            if (captionVersion.get() != epoch) return@thread
            cmd("sub-remove")
            addSubs(c, translateTo, epoch)
            if (captionVersion.get() == epoch && caption == c) set("sub-visibility", "yes")
        }
    }

    // The event thread may be reading a caption when a window closes. mpv_wakeup
    // only interrupts mpv_wait_event, so cancel the HTTP request before joining.
    private val captionCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val captionVersion = AtomicLong()
    private fun cancelCaptions() {
        captionVersion.incrementAndGet()
        for (call in captionCalls) call.cancel()
    }

    /** a caption track into mpv; YouTube often turns down its machine translations (HTTP 429), then the track as it is */
    private fun addSubs(c: Caption, to: String?, epoch: Long) {
        val u = YouTube.captionUrl(c, to)
        var request: okhttp3.Call? = null
        fun obsolete() = closing || stream == null || captionVersion.get() != epoch || loadedCaption != c
        if (obsolete()) return
        val f = try {
            Net.captionFile(u) { call ->
                request = call
                captionCalls.add(call)
                if (obsolete()) call.cancel()
            }
        } finally { request?.let { captionCalls.remove(it) } }
        if (obsolete() || request?.isCanceled() == true) return
        if (f == null && to != null) {
            loadedTranslate = null
            if (caption == c) { translateTo = null; st.update { it.copy(captionsTranslated = null) } }
            return addSubs(c, null, epoch)
        }
        cmd("sub-add", f ?: u, "select", c.name)
    }

    /** fill the window, the edges cut off: mpv's pan-and-scan */
    override fun setZoom(on: Boolean) { set("panscan", if (on) "1.0" else "0.0"); zoomed = on; refit() }
    override fun setStretch(on: Boolean) { set("keepaspect", if (on) "no" else "yes"); stretched = on; refit() }
    override fun setAspect(ratio: Float) { set("video-aspect-override", if (ratio > 0f) ratio.toString() else "-1"); aspect = ratio > 0f; refit() }

    /** the picture zoomed, stretched or at another shape: drawn larger than fitted into the box ([videoCap]) */
    @Volatile private var zoomed = false
    @Volatile private var stretched = false
    @Volatile private var aspect = false

    private fun videoCap(video: List<Format>) = videoCap(video, pinned, opts.maxHeight, box(), fill = zoomed || stretched || aspect)

    /** the picture zoomed (full screen's Fill, say) after it opened: a film or a Short then needs more lines than it has */
    @Synchronized private fun refit() {
        val s = stream ?: return
        if (s.live || opts.audioOnly || pinned > 0 || again != null || st.value.ended) return
        val now = s.video.firstOrNull { it.itag == st.value.videoItag } ?: return
        val video = owner?.autoVideo ?: s.video
        val v = pickVideo(video, videoCap(video), opts.codec) ?: return
        if (v.height > now.height && !refused && recovery == null && !cuts.replaces(s)) open(st.value.positionMs, paused = pausedNow())
    }

    override fun setTitle(title: String) {
        if (title.isEmpty() || title == opts.title) return
        opts = opts.copy(title = title)
        set("force-media-title", title)
    }

    override fun setLoop(on: Boolean) { opts = opts.copy(loop = on); set("loop-file", if (on) "inf" else "no") }

    /** loudness matching, the equalizer and effects: mpv's audio filters (FFmpeg's) */
    override val canSound get() = true
    private var afNow = ""
    override fun setSound(fx: app.tubehaus.ui.SoundFx) {
        val f = mutableListOf<String>()
        val eqOn = fx.eq.size == app.tubehaus.ui.SOUND_BANDS.size && fx.eq.any { it != 0f }
        val gain = fx.gainDb + if (eqOn) fx.headroomDb else 0f
        if (gain != 0f) f += "volume=%.2fdB".format(java.util.Locale.ROOT, gain)
        if (eqOn) app.tubehaus.ui.SOUND_BANDS.forEachIndexed { i, hz ->
            val g = fx.eq[i]
            if (g != 0f) f += when (i) {
                0 -> "lowshelf=f=$hz:g=%.1f".format(java.util.Locale.ROOT, g)
                app.tubehaus.ui.SOUND_BANDS.size - 1 -> "highshelf=f=$hz:g=%.1f".format(java.util.Locale.ROOT, g)
                else -> "equalizer=f=$hz:t=q:w=1.1:g=%.1f".format(java.util.Locale.ROOT, g)
            }
        }
        if (fx.width != 100 || fx.balance != 0) {
            val w = fx.width / 100.0
            val a = (1 + w) / 2; val b = (1 - w) / 2
            val bal = fx.balance / 100.0
            val gl = if (bal > 0) 1 - bal else 1.0
            val gr = if (bal < 0) 1 + bal else 1.0
            f += "pan=stereo|c0=%.3f*c0+%.3f*c1|c1=%.3f*c0+%.3f*c1".format(java.util.Locale.ROOT, a * gl, b * gl, b * gr, a * gr)
        }
        if (fx.night) f += "acompressor=threshold=-28dB:ratio=4:attack=5:release=250:makeup=7dB"
        val af = if (f.isEmpty()) "" else "lavfi=[" + f.joinToString(",") + "]"
        if (af == afNow) return
        afNow = af
        set("af", af)
    }

    override val hasVolume get() = true
    @Synchronized override fun setVolume(v: Float) {
        val x = v.coerceIn(0f, 1f)
        set("volume", (x * 100 * boost).roundToInt().toString())
        st.update { it.copy(volume = x) }
    }

    override val canScreenshot get() = true
    override val canBoost get() = true
    override val canPicture get() = true
    /** the Boost button: the slider's volume times this (mpv goes up to 200 %, volume-max) */
    @Volatile private var boost = 1f
    @Synchronized override fun setBoost(x: Float) {
        boost = x.coerceIn(1f, 2f)
        set("volume", (st.value.volume * 100 * boost).roundToInt().toString())
    }

    /** The Picture button uses FFmpeg filters. They need system-memory frames even
     * when GL draws the result. Restore direct decoding when the filters are cleared. */
    private var vfNow = ""
    override fun setPicture(fx: app.tubehaus.data.PictureFx) {
        val f = mutableListOf<String>()
        if (fx.brightness != 0 || fx.contrast != 0 || fx.saturation != 0 || fx.gamma != 0) {
            val l = java.util.Locale.ROOT
            f += "eq=brightness=%.3f:contrast=%.3f:saturation=%.3f:gamma=%.3f".format(l,
                fx.brightness / 100.0 * 0.3, 1 + fx.contrast / 100.0 * 0.6, 1 + fx.saturation / 100.0, Math.pow(2.0, fx.gamma / 100.0))
        }
        if (fx.sharpness > 0) f += "unsharp=5:5:%.2f".format(java.util.Locale.ROOT, fx.sharpness / 100.0 * 1.5)
        val vf = if (f.isEmpty()) "" else "lavfi=[" + f.joinToString(",") + "]"
        if (vf == vfNow) return
        val changedPath = vfNow.isEmpty() != vf.isEmpty()
        vfNow = vf
        if (changedPath && vf.isNotEmpty()) decodeForVideo()
        set("vf", vf)
        if (changedPath && vf.isEmpty()) decodeForVideo()
    }

    /** mpv's screenshot of the video alone (no captions), at its own size */
    override suspend fun screenshot(path: String): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (stream == null) return@withContext false
        java.io.File(path).parentFile?.mkdirs()
        calls.read {
            val p = h ?: return@withContext false
            if (closing || stream == null) return@withContext false
            lib!!.mpv_command(p, arrayOf("screenshot-to-file", path, "video", null)) >= 0
        } && java.io.File(path).length() > 0
    }

    // (frames shared with the window's OpenGL can't be read here: no glow with Settings' "GPU video" on Linux)
    override val canFrame: Boolean get() = renderer?.onGpu != true

    /** the frame on screen at 32×18, softened, for Ambient mode's glow */
    override suspend fun frame(): androidx.compose.ui.graphics.ImageBitmap? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        // under the lock the frame can't be replaced, so it isn't freed while it is read
        val px = synchronized(pictureLock) { front?.takeIf { frontWindow == null }?.let { tinyPicture(it) } }
        px?.let { tinyBitmap(app.tubehaus.ui.softened(it, TINY_W, TINY_H)) }
    }

    @Synchronized override fun setMuted(on: Boolean) {
        set("mute", if (on) "yes" else "no")
        st.update { it.copy(muted = on) }
    }

    @Synchronized override fun stop() {
        cancelRecovery()
        cuts.reset()
        owner = null
        refused = false
        confirmedPosition = null
        stopFile(PlayerState(volume = st.value.volume, muted = st.value.muted))
    }

    private fun failOpen() {
        // Preserve the intended position and duration for Retry and Previous.
        val state = st.value
        val failed = stream
        try {
            stopFile(state.copy(playing = false, buffering = false, error = "Playback failed",
                positionMs = if (state.durationMs > 0) lastStart else 0L))
        } finally {
            stream = failed
        }
    }

    private fun stopFile(next: PlayerState) {
        SabrReaders.playing(this, null)
        begun = false
        again = null
        pending = null
        stream = null
        try {
            cancelCaptions()
            // Closing an unused window must not create an mpv core just to stop it.
            if (h != null) cmd("stop")
        } finally {
            releaseSources()
            clearPicture()
            st.value = next
        }
    }

    @Composable
    override fun View(modifier: Modifier) {
        if (!available) {
            val downloading by MpvDownload.status.collectAsState()
            Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
                Text(downloading ?: LibMpv.MISSING, color = Color.White)
            }
            return
        }
        val me = remember { Any() }
        DisposableEffect(Unit) {
            views++
            redraw = true
            onDispose { views--; sizes.remove(me); sized() }
        }
        // transparent until the first frame, so a thumbnail underneath shows through
        Canvas(modifier.onSizeChanged { sizes[me] = it; sized() }) {
            frames.intValue          // repaint on every new frame
            val img = front ?: return@Canvas
            // a frame drawn for another size (the window just went full screen, or back): mpv drew it with its own black
            // bars for the old shape, so it is scaled evenly and centred, never stretched to the new shape, until the next
            // frame comes at this size. Stretched, the picture warped and jumped while the window changed.
            val s = min(size.width / img.width, size.height / img.height)
            val w = img.width * s
            val h = img.height * s
            val x = (size.width - w) / 2
            val y = (size.height - h) / 2
            if (w < size.width - 1 || h < size.height - 1) drawRect(Color.Black)
            drawIntoCanvas { c ->
                c.nativeCanvas.drawImageRect(
                    img, Rect.makeWH(img.width.toFloat(), img.height.toFloat()), Rect.makeXYWH(x, y, w, h), sampling, null, true,
                )
            }
        }
    }

    private fun releaseSources() {
        proxyEntry = null
        sabrReaders.forEach { it.close() }
        sabrReaders = emptyList()
        proxied.forEach { LocalProxy.release(it) }
        proxied = emptyList()
    }

    fun shutdown() {
        LocalProxy.removeRenewer(renewer)
        val p = synchronized(this) {
            closing = true
            cuts.reset()
            SabrReaders.playing(this, null)
            cancelRecovery()
            owner = null
            pending = null
            releaseSources()
            synchronized(lock) { h.also { h = null } }
        } ?: return
        // mpv goes only once nothing is asking it anything: the event thread is woken out of its wait and, with the
        // state thread, let finish. Destroyed under them, the app crashed on its way out now and then (SIGSEGV in
        // mpv_wait_event, or glibc's "corrupted size vs. prev_size"), mostly when closed soon after a video started
        cancelCaptions()
        lib?.mpv_wakeup(p)
        for (t in askers) if (t !== Thread.currentThread()) t.join()
        renderer?.finish()
        renderer = null
        clearPicture()
        target?.bitmap?.close()
        target = null
        calls.write { lib?.mpv_terminate_destroy(p) }
    }
}

/**
 * The picture to play under [cap] (a frame height): the highest there is, in the [codec] picked in Settings, else VP9,
 * else H.264 (Windows GPUs decode VP9 almost everywhere; AV1 only on recent ones, H.264 everywhere). A picked codec
 * takes the highest height that has it: H.264 stops at 1080p, and with 4K allowed it was VP9 at 4K all the same (#651).
 * A height picked in the player ([exact]) is that height, in the codec where it has it.
 */
internal fun pickVideo(video: List<Format>, cap: Int, codec: String, exact: Boolean = false): Format? {
    val ok = video.filter { it.height <= cap }.ifEmpty { video.sortedBy { it.height }.take(1) }
    if (codec.isNotEmpty() && !exact) ok.filter { it.codecFamily == codec }.maxByOrNull { it.height }?.let { return it }
    val best = ok.maxOfOrNull { it.height } ?: return null
    val at = ok.filter { it.height == best }
    if (codec.isNotEmpty()) at.firstOrNull { it.codecFamily == codec }?.let { return it }
    return at.firstOrNull { it.codecFamily == "vp9" } ?: at.firstOrNull { it.codecFamily == "h264" } ?: at.first()
}

/** the highest frame height to play: a height picked in the player ([pinned]) is that one; else Settings' [maxHeight], but no more than mpv draws in [box] */
internal fun videoCap(video: List<Format>, pinned: Int, maxHeight: Int, box: Pair<Int, Int>, fill: Boolean): Int =
    if (pinned > 0) pinned else minOf(maxHeight, drawCap(video, box.first, box.second, fill))

/**
 * The frame height worth fetching for a picture drawn at most [w]x[h]: the smallest of [video]'s that fills it at the
 * video's shape (a Short in the 1920x1080 box is 608x1080, so its 720x1280). Above that mpv only shrinks each frame on
 * the processor: a 4K stream for the 1080p picture took about a core more, and "Best available" picked it (#651).
 */
internal fun drawCap(video: List<Format>, w: Int, h: Int, fill: Boolean = false): Int {
    val top = video.filter { it.width > 0 && it.height > 0 }.maxByOrNull { it.height }
    // zoomed or stretched it covers the box instead (and another shape is drawn no larger than that): a film's full height
    val atShape = top?.let { w.toLong() * it.height / it.width }
    val drawn = if (atShape == null) h else if (fill) maxOf(h.toLong(), atShape).toInt() else minOf(h.toLong(), atShape).toInt()
    // a pixel or two short of the exact shape fills it too (YouTube rounds each height its own way)
    return video.map { it.height }.filter { it >= drawn - drawn / 32 }.minOrNull() ?: Int.MAX_VALUE
}

internal fun limitVideoRate(gpu: Boolean, speed: Float, hz: Int) = !gpu || speed > 1f || hz < 60

/** the largest picture mpv draws: on the processor 1080p (Compose stretches the last bit), with the GPU 4K */
internal fun videoBox(gpu: Boolean, light: Boolean): Pair<Int, Int> = when {
    light -> 1280 to 720
    gpu -> 3840 to 2160
    else -> 1920 to 1080
}

/** Cap the size of the intermediate picture, keeping the view's aspect ratio. */
internal fun videoTarget(view: IntSize, gpu: Boolean, light: Boolean): Pair<Int, Int>? {
    if (view.width < 2 || view.height < 2) return null
    val (mw, mh) = videoBox(gpu, light)
    val scale = min(1.0, min(mw.toDouble() / view.width, mh.toDouble() / view.height))
    return (view.width * scale).roundToInt().coerceAtLeast(2) to (view.height * scale).roundToInt().coerceAtLeast(2)
}
