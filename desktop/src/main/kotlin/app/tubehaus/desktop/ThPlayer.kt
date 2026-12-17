package app.tubehaus.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Dash
import app.tubehaus.engine.Format
import app.tubehaus.engine.Net
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Vtt
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.PlayOptions
import app.tubehaus.ui.PlayerState
import app.tubehaus.ui.VideoPlayer
import com.sun.jna.Pointer
import com.sun.jna.ptr.FloatByReference
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** how long a playing video may stand still before it is opened again where it stopped, and how often */
private const val STUCK_MS = 10_000L
private const val MAX_UNSTICK = 3

/**
 * The desktop player, on the app's own library (thplay, player/thplay): YouTube's separate picture and sound
 * played together, decoded on the graphics card where it can, each picture handed over in memory at the size it
 * is shown and painted by Compose like any image. The controls, menus, captions and the mini player sit on top.
 *
 * YouTube gives one URL per quality, so changing quality reloads at the same position.
 */
class ThPlayer : VideoPlayer {
    private val st = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = st

    private val lib = LibThp.lib
    private val lock = Any()
    private var h: Pointer? = null

    private var stream: Stream? = null
    private var opts = PlayOptions()
    private var pinned = 0
    /** the audio language picked for this video; null = the original */
    private var audioLang: String? = null
    private var caption: Caption? = null
    private var translateTo: String? = null
    /** the audio stream opened with the video (null: none, as for a live stream), and whether it was tried again */
    @Volatile private var audioUrl: String? = null
    @Volatile private var audioRetried = false
    private var soundBad = 0

    val available get() = lib != null

    private fun thp(): Pointer? {
        synchronized(lock) {
            h?.let { return it }
            if (closing) return null
            val l = lib ?: return null
            val p = l.thp_new() ?: return null
            l.thp_set_light(p, if (light) 1 else 0)
            if (audioDevice.isNotEmpty()) l.thp_set_audio_device(p, audioDevice)
            h = p
            memory()
            askers = listOf(thread(isDaemon = true, name = "thp-render") { renderLoop(l, p) }, thread(isDaemon = true, name = "thp-state") { poll(l, p) })
            return p
        }
    }

    private inline fun withThp(f: (LibThp, Pointer) -> Unit) { val p = thp() ?: return; f(lib!!, p) }

    // ------------------------------------------------------------------ the picture
    /** where the library draws, at the current size */
    private class Target(val w: Int, val h: Int) {
        val bitmap = Bitmap().apply {
            allocPixels(ImageInfo(w, h, ColorType.RGB_888X, ColorAlphaType.OPAQUE), (w * 4 + 63) / 64 * 64)
        }
        val addr = Pointer(bitmap.peekPixels()!!.addr)
    }

    private var target: Target? = null
    /**
     * The frame on screen: a copy made once per frame and freed by hand when the next one replaces it (drawing the
     * bitmap itself made Skia copy it on every repaint into native memory the garbage collector barely sees).
     */
    @Volatile private var front: Image? = null
    /** frames replaced but not freed yet (freed on the UI thread, which macOS slows down in the background): past a few, frames are dropped */
    private val unfreed = java.util.concurrent.atomic.AtomicInteger(0)
    private val sampling = FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE)
    /** bumped for every new frame: the Canvas reads it, so Compose repaints (only repaints) */
    private val frames = mutableIntStateOf(0)
    @Volatile private var view = IntSize.Zero
    /** pictures a second at most: the screen's refresh rate, but no more than 60 (videos are 60 fps at most) */
    private val screenHz: Int = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.maxOf { it.displayMode.refreshRate }
    }.getOrDefault(60).let { if (it in 30..500) minOf(it, 60) else 60 }
    private val frameGap: Long = 1000L / screenHz
    @Volatile private var views = 0
    /** each view's size: drawn for the biggest (a small floating player beside the big one made the picture blurry) */
    private val sizes = java.util.concurrent.ConcurrentHashMap<Any, IntSize>()
    private fun sized() { view = sizes.values.maxByOrNull { it.width.toLong() * it.height } ?: IntSize.Zero; redraw = true; wake.release() }
    @Volatile private var closing = false
    @Volatile private var askers: List<Thread> = emptyList()
    @Volatile private var redraw = false
    private val wake = Semaphore(0)
    /** the window is minimized or in the tray: no frames are painted, the video plays on (the sound too) */
    @Volatile var hidden = false
        set(v) { if (field == v) return; field = v; if (!v) { redraw = true; wake.release() } }

    /** the picture's shape on screen (width / height) as the video says, until [aspect] says otherwise */
    @Volatile private var dar = 16f / 9f
    @Volatile private var zoom = false
    @Volatile private var stretch = false
    @Volatile private var aspect = 0f
    private val w0 = IntByReference()
    private val h0 = IntByReference()
    private val d0 = FloatByReference()

    /** where the picture goes in a view of [v]: fitted (black bars), filling it (cut), or stretched over it */
    private fun place(v: IntSize): Rect {
        val a = if (aspect > 0f) aspect else dar
        val vw = v.width.toFloat(); val vh = v.height.toFloat()
        if (stretch || a <= 0f) return Rect.makeWH(vw, vh)
        val fit = if (vw / vh > a) (vh * a) to vh else vw to (vw / a)
        val (w, h) = if (zoom) { val s = max(vw / fit.first, vh / fit.second); fit.first * s to fit.second * s } else fit
        return Rect.makeXYWH((vw - w) / 2, (vh - h) / 2, w, h)
    }

    /** the size drawn at: the picture's place on screen, at most 1920x1080 (720p to spare the processor); Compose stretches the rest */
    private fun drawSize(): Pair<Int, Int>? {
        val v = view
        if (v.width < 2 || v.height < 2) return null
        val r = place(v)
        val (mw, mh) = if (light) 1280.0 to 720.0 else 1920.0 to 1080.0
        val s = min(1.0, min(mw / r.width, mh / r.height))
        return (r.width * s).roundToInt().coerceAtLeast(2) to (r.height * s).roundToInt().coerceAtLeast(2)
    }

    private val tick = ThpState()

    private fun renderLoop(l: LibThp, p: Pointer) {
        var lastDrawn = 0L
        while (!closing) {
            // a picture is due at most every frameGap; when nothing plays, a nudge (a new size, back on screen) or a quarter second
            val playing = stream != null && st.value.let { it.playing || it.buffering }
            if (playing) Thread.sleep(maxOf(1L, frameGap - (System.nanoTime() - lastDrawn) / 1_000_000)) else wake.tryAcquire(250, TimeUnit.MILLISECONDS)
            if (closing) return
            if (stream == null) continue
            caption()
            if (views == 0 || hidden || unfreed.get() > 2) continue
            l.thp_video_size(p, w0, h0, d0)
            if (d0.value > 0f) dar = d0.value
            val (w, h) = drawSize() ?: continue
            val resized = target?.let { it.w == w && it.h == h } != true
            val force = redraw || resized
            val t = if (resized) Target(w, h).also { target?.bitmap?.close(); target = it } else target!!
            if (l.thp_render(p, t.addr, w, h, t.bitmap.rowBytes, if (force) 1 else 0) == 1) {
                redraw = false
                lastDrawn = System.nanoTime()
                t.bitmap.notifyPixelsChanged()
                show(Image.makeFromBitmap(t.bitmap))      // a copy: the library can draw the next one meanwhile
            } else if (force) redraw = false
        }
    }

    /** puts [img] on screen; the old frame is freed on the UI thread, after any repaint still using it */
    private fun show(img: Image?) {
        val old = front
        front = img
        frames.intValue++
        if (old != null) {
            unfreed.incrementAndGet()
            SwingUtilities.invokeLater { old.close(); unfreed.decrementAndGet() }
        }
    }

    // ------------------------------------------------------------------ captions
    private class Cue(val start: Long, val end: Long, val text: String)

    @Volatile private var cues: List<Cue> = emptyList()
    @Volatile private var capShown = false
    private var capText by mutableStateOf("")
    /** Settings → caption size, background and position (#54): (size %, box opacity %, 0 bottom / 1 higher / 2 top) */
    private var capStyle by mutableStateOf(Triple(100, 75, 0))
    private var capLift by mutableStateOf(false)
    @Volatile private var loadedCaption: Caption? = null
    @Volatile private var loadedTranslate: String? = null

    private fun caption() {
        val p = h ?: return
        val text = if (!capShown) "" else {
            lib!!.thp_state(p, tick)
            val t = tick.pos_ms
            val list = cues
            // the last cue started by now
            var lo = 0; var hi = list.size - 1; var at = -1
            while (lo <= hi) { val m = (lo + hi) / 2; if (list[m].start <= t) { at = m; lo = m + 1 } else hi = m - 1 }
            list.getOrNull(at)?.takeIf { t < it.end }?.text ?: ""
        }
        if (text != capText) SwingUtilities.invokeLater { capText = text }
    }

    private fun parseVtt(src: String): List<Cue> {
        fun ms(s: String): Long {
            val p = s.trim().replace(',', '.').split(':')
            val (hh, mm, ss) = if (p.size == 3) Triple(p[0].toLong(), p[1].toLong(), p[2]) else Triple(0L, p[0].toLong(), p[1])
            return (hh * 3600 + mm * 60) * 1000 + (ss.toDouble() * 1000).toLong()
        }
        val rows = Vtt.clean(src).split('\n')
        val out = ArrayList<Cue>()
        var i = 0
        while (i < rows.size) {
            if ("-->" !in rows[i]) { i++; continue }
            val (a, b) = rows[i].split("-->").let { it[0].trim() to it[1].trim().substringBefore(' ') }
            i++
            val lines = ArrayList<String>()
            while (i < rows.size && rows[i].isNotBlank()) { lines += rows[i].trim(); i++ }
            runCatching { if (lines.isNotEmpty()) out += Cue(ms(a), ms(b), lines.joinToString("\n")) }
        }
        return out.sortedBy { it.start }
    }

    /** a caption track, fetched; YouTube often turns down its machine translations (HTTP 429), then the track as it is */
    private fun loadCaptions(c: Caption, to: String?) {
        val f = Net.captionFile(YouTube.captionUrl(c, to))
        if (f == null && to != null) {
            loadedTranslate = null
            if (caption == c) { translateTo = null; st.update { it.copy(captionsTranslated = null) } }
            return loadCaptions(c, null)
        }
        if (loadedCaption != c) return
        cues = f?.let { runCatching { parseVtt(java.io.File(it).readText()) }.getOrNull() } ?: emptyList()
    }

    override fun setCaptionLift(up: Boolean) { SwingUtilities.invokeLater { capLift = up } }
    override fun setCaptionStyle(size: Int, bg: Int, pos: Int) { SwingUtilities.invokeLater { capStyle = Triple(size, bg, pos) } }

    // ------------------------------------------------------------------ settings
    /** Settings → Read further ahead: 20 minutes and up to 2 GB instead of 5 minutes and 150 MB */
    override fun setReadAhead(long: Boolean) { longAhead = long; memory() }
    @Volatile private var longAhead = false
    @Volatile private var bufferMb = 0
    override val memoryLimit get() = true
    /** Settings → Memory for the video (#87): an exact number of MB */
    override fun setBufferMb(mb: Int) { bufferMb = mb; memory() }

    private fun memory() {
        val p = h ?: return
        val secs = if (longAhead) 1200.0 else 300.0
        val bytes = if (bufferMb > 0) bufferMb * 3L / 4 shl 20 else if (longAhead) 2048L shl 20 else 150L shl 20
        lib!!.thp_set_buffer(p, secs, bytes)
    }

    /** Settings → Lower processor use: drawn at most 720p with the quickest scaling */
    @Volatile private var light = false
    override val canLightPicture get() = true
    override fun setLightPicture(on: Boolean) {
        if (on == light) return
        light = on
        h?.let { lib!!.thp_set_light(it, if (on) 1 else 0) }
        redraw = true; wake.release()
    }

    /** Settings → Sound output (#46) */
    @Volatile private var audioDevice = ""

    override fun audioDevices(): List<Pair<String, String>> {
        val l = lib ?: return emptyList()
        val text = LibThp.string(l, l.thp_audio_devices()) ?: return emptyList()
        return runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(text).jsonArray.mapNotNull { e ->
                val name = e.jsonObject["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                name to name
            }
        }.getOrDefault(emptyList())
    }

    override fun setAudioDevice(name: String) {
        if (name == audioDevice) return
        audioDevice = name
        h?.let { lib!!.thp_set_audio_device(it, name.ifEmpty { null }) }
    }

    // ------------------------------------------------------------------ watching it play
    private var lastPos = -1L
    private var movedAt = 0L
    private var unstuck = 0

    /** a video that stops moving while it should play is opened again where it stopped, at most [MAX_UNSTICK] times */
    private fun watchStuck(s: Stream, pos: Long, waiting: Boolean) {
        val now = System.currentTimeMillis()
        val cur = st.value
        if (!waiting || cur.ended || cur.error != null || pos != lastPos) { lastPos = pos; movedAt = now; return }
        if (now - movedAt < STUCK_MS || unstuck >= MAX_UNSTICK) return
        unstuck++
        movedAt = now
        System.err.println("thplay: ${s.id} stuck at ${pos / 1000} s, opening it again there ($unstuck)")
        thread(isDaemon = true, name = "thp-unstick") { if (stream === s) open(pos) }
    }

    private fun poll(l: LibThp, p: Pointer) {
        val x = ThpState()
        while (!closing) {
            Thread.sleep(200)
            val s = stream
            if (s == null) { StayAwake.set(this, false); continue }
            l.thp_state(p, x)
            val err = if (x.error != 0) (LibThp.string(l, l.thp_error(p)) ?: "").let { e ->
                System.err.println("thplay: ${s.id}: $e")
                "Playback failed"
            } else null
            val sound = soundProblem(x, playing = x.playing != 0 && x.paused == 0 && x.ended == 0 && x.first_frame != 0)
            watchStuck(s, x.pos_ms, x.playing != 0 && x.paused == 0 && x.ended == 0)
            report(s, x)
            st.update {
                if (it.videoId != s.id) return@update it
                it.copy(
                    playing = x.playing != 0 && x.paused == 0 && x.ended == 0,
                    buffering = x.ended == 0 && err == null && x.buffering != 0,
                    ended = x.ended != 0,
                    error = err ?: it.error,
                    positionMs = x.pos_ms,
                    durationMs = if (x.dur_ms > 0) x.dur_ms else s.lengthSec * 1000L,
                    bufferedMs = x.buffered_ms,
                    soundIssue = sound,
                )
            }
            StayAwake.set(this, st.value.playing)       // the screen stays on while a video plays (#137)
        }
        StayAwake.set(this, false)
    }

    private var reported: Stream? = null
    private var reportedEnd: Stream? = null

    /** a line in the log per video: how it was decoded, and at the end how many pictures were dropped */
    private fun report(s: Stream, x: ThpState) {
        if (x.first_frame != 0 && reported !== s) {
            reported = s
            System.err.println("thplay: ${s.id} decoded by the ${if (x.hw_decoding != 0) "graphics card" else "processor"}")
        }
        if (x.ended != 0 && reportedEnd !== s) {
            reportedEnd = s
            if (x.late_frames + x.passed_frames > 0) System.err.println("thplay: ${s.id} dropped ${x.late_frames} late and ${x.passed_frames} passed-over pictures")
        }
    }

    /** the picture plays on in silence when the sound can't: find out why, so the app can say it (once it lasts a second) */
    private fun soundProblem(x: ThpState, playing: Boolean): String? {
        if (!playing) return st.value.soundIssue
        val problem = when {
            x.has_audio != 0 && x.audio_failed != 0 -> "No sound: the speaker or headphones wouldn't open. Pick one in Settings → Playback → Sound output."
            // the audio stream (a separate download) failed: opened once more
            x.has_audio == 0 && audioUrl != null -> {
                if (!audioRetried && soundBad >= 5) {
                    audioRetried = true; soundBad = 0
                    val s = stream
                    thread(isDaemon = true, name = "thp-sound") { if (stream === s) open(x.pos_ms, keepRetry = true) }
                    return null
                }
                "The sound didn't load. Try playing the video again."
            }
            else -> null
        }
        if (problem == null) { soundBad = 0; return null }
        soundBad++
        return if (soundBad >= 5) problem else st.value.soundIssue
    }

    // ------------------------------------------------------------------ choosing streams
    /** HDR only when chosen in Settings: thplay tone maps it for an ordinary screen */
    override val canHdr get() = true
    override fun plays(f: Format): Boolean = opts.hdr || !isHdr(f)
    private fun isHdr(f: Format) = f.qualityLabel.contains("HDR", ignoreCase = true)

    private fun pickVideo(s: Stream, cap: Int): Format? {
        val all = s.video.filter { plays(it) }.ifEmpty { s.video }
        val ok = all.filter { it.height <= cap }.ifEmpty { all.sortedBy { it.height }.take(1) }
        val best = ok.maxOfOrNull { it.height } ?: return null
        val at = ok.filter { it.height == best }
        opts.codec.takeIf { it.isNotEmpty() }?.let { c -> at.firstOrNull { it.codecFamily == c }?.let { return it } }
        // with HDR on, its version of the same size comes first
        val pref = if (opts.hdr) at.sortedByDescending { isHdr(it) } else at
        return pref.firstOrNull { it.codecFamily == "vp9" } ?: pref.firstOrNull { it.codecFamily == "av1" } ?: pref.firstOrNull { it.codecFamily == "h264" } ?: pref.first()
    }

    /** the language you picked for this video, else the original track */
    private fun pickAudio(s: Stream): Format? {
        val main = audioLang?.let { l -> s.audio.filter { it.audioLang == l } }?.ifEmpty { null }
            ?: s.audio.filter { it.audioDefault }.ifEmpty { s.audio }
        return Dash.audioFor(main, opts.audioQuality).firstOrNull()
            ?: main.filter { it.codecFamily == "opus" }.maxByOrNull { it.bitrate } ?: main.maxByOrNull { it.bitrate }
    }

    /** a downloaded video is opened straight from its files; the library reads the network in pieces by itself */
    private fun source(u: String) = if (u.startsWith("file:")) java.io.File(java.net.URI(u)).absolutePath else u

    private fun open(startMs: Long, keepRetry: Boolean = false) {
        val s = stream ?: return
        val p = thp() ?: run { st.update { it.copy(error = LibThp.MISSING, buffering = false) }; return }
        val l = lib!!
        val heights = s.video.filter { plays(it) }.map { it.height }.distinct().sorted()
        val languages = s.audio.mapNotNull { f -> f.audioLang?.let { it to (f.audioTrackName ?: it) } }.distinctBy { it.first }
        val audioNow = if (s.live || s.video.isEmpty()) null else pickAudio(s)?.audioLang
        st.update { it.copy(heights = heights, height = pinned, buffering = true, audioTracks = languages, audioTrack = audioNow, ended = false, error = null) }
        audioUrl = null
        if (!keepRetry) audioRetried = false
        soundBad = 0
        val url: String
        var audio: String? = null
        if (s.live || s.video.isEmpty()) {
            url = s.hls?.let { source(it) } ?: return
        } else if (opts.audioOnly && s.audio.isNotEmpty()) {
            // music: the sound alone (the app shows the cover)
            val a = pickAudio(s) ?: return
            st.update { it.copy(videoItag = 0, audioItag = a.itag) }
            url = source(a.url)
        } else {
            val cap = if (pinned > 0) pinned else opts.maxHeight
            val v = pickVideo(s, cap) ?: return
            url = source(v.url)
            val a = pickAudio(s)
            st.update { it.copy(videoItag = v.itag, audioItag = a?.itag ?: 0) }
            audio = a?.let { source(it.url) }
            audioUrl = audio
        }
        // the connected server's login (and its extra headers) for what comes from it
        val headers = (Net.serverExtra(url).map { "${it.key}: ${it.value}" } + listOfNotNull(Net.serverAuth(url)?.let { "Authorization: $it" }))
            .joinToString("\n")
        l.thp_set_speed(p, opts.speed.toDouble())
        var flags = 0
        if (s.live) flags = flags or LibThp.LIVE
        if (!opts.autoplay) flags = flags or LibThp.PAUSED
        if (opts.loop) flags = flags or LibThp.LOOP
        l.thp_load(p, url, audio, headers, startMs, flags)
        redraw = true; wake.release()
    }

    // ------------------------------------------------------------------ VideoPlayer
    override fun load(s: Stream, o: PlayOptions) {
        unstuck = 0; lastPos = -1; movedAt = System.currentTimeMillis()
        if (stream?.id != s.id) audioLang = null
        stream = s
        opts = o
        pinned = 0
        caption = o.captions
        translateTo = if (o.captions != null && o.captionLang != null && o.captions.lang.substringBefore('-') != o.captionLang) o.captionLang else null
        val c = caption ?: o.standbyCaption
        val tr = if (caption != null) translateTo else o.standbyTranslate
        loadedCaption = c
        loadedTranslate = tr
        cues = emptyList()
        capShown = caption != null
        if (c != null) thread(isDaemon = true, name = "thp-subs") { loadCaptions(c, tr) }
        val muted = st.value.muted
        st.value = PlayerState(videoId = s.id, buffering = true, speed = o.speed, captions = caption, captionsTranslated = translateTo, volume = o.volume, muted = muted)
        show(null)
        withThp { l, p -> l.thp_set_volume(p, (o.volume * boost).toDouble()) }
        open(o.startMs)
    }

    override fun play() {
        if (st.value.ended) { st.update { it.copy(ended = false) }; seekTo(0) }
        withThp { l, p -> l.thp_play(p) }
        st.update { it.copy(playing = true) }
        wake.release()
    }

    override fun pause() { withThp { l, p -> l.thp_pause(p) }; st.update { it.copy(playing = false) } }

    override fun seekTo(ms: Long) {
        st.update { it.copy(positionMs = ms, ended = false) }
        withThp { l, p -> l.thp_seek(p, ms) }
        redraw = true; wake.release()
    }

    override fun setSpeed(x: Float) { opts = opts.copy(speed = x); withThp { l, p -> l.thp_set_speed(p, x.toDouble()) }; st.update { it.copy(speed = x) } }

    override val canPitch get() = true
    override fun setPitch(semitones: Float) { withThp { l, p -> l.thp_set_pitch(p, semitones.toDouble()) } }

    override fun setHeight(h: Int) { pinned = h; open(st.value.positionMs) }

    override fun setAudioTrack(lang: String) { audioLang = lang; open(st.value.positionMs) }

    override fun setCaptions(c: Caption?, translateTo: String?) {
        caption = c
        this.translateTo = translateTo
        st.update { it.copy(captions = c, captionsTranslated = translateTo.takeIf { c != null }) }
        capShown = c != null
        if (c == null || (c == loadedCaption && translateTo == loadedTranslate)) return
        loadedCaption = c
        loadedTranslate = translateTo
        cues = emptyList()
        thread(isDaemon = true, name = "thp-subs") { loadCaptions(c, translateTo) }
    }

    /** fill the window, the edges cut off */
    override fun setZoom(on: Boolean) { zoom = on; redraw = true; wake.release() }
    override fun setStretch(on: Boolean) { stretch = on; redraw = true; wake.release() }
    override fun setAspect(ratio: Float) { aspect = if (ratio > 0f) ratio else 0f; redraw = true; wake.release() }
    override fun setTitle(title: String) { if (title.isNotEmpty()) opts = opts.copy(title = title) }

    override fun setLoop(on: Boolean) { opts = opts.copy(loop = on); withThp { l, p -> l.thp_set_loop(p, if (on) 1 else 0) } }

    /** loudness matching, the equalizer and effects, done by the library as FFmpeg's filters did */
    override val canSound get() = true
    override fun setSound(fx: app.tubehaus.ui.SoundFx) {
        val eqOn = fx.eq.size == app.tubehaus.ui.SOUND_BANDS.size && fx.eq.any { it != 0f }
        val gain = fx.gainDb + if (eqOn) fx.headroomDb else 0f
        withThp { l, p -> l.thp_set_sound(p, gain.toDouble(), if (eqOn) fx.eq.toFloatArray() else null, fx.width, fx.balance, if (fx.night) 1 else 0) }
    }

    override val hasVolume get() = true
    override fun setVolume(v: Float) {
        val x = v.coerceIn(0f, 1f)
        withThp { l, p -> l.thp_set_volume(p, (x * boost).toDouble()) }
        st.update { it.copy(volume = x) }
    }

    override val canScreenshot get() = true
    override val canBoost get() = true
    override val canPicture get() = true
    /** the Boost button: the slider's volume times this (up to twice) */
    @Volatile private var boost = 1f
    override fun setBoost(x: Float) {
        boost = x.coerceIn(1f, 2f)
        withThp { l, p -> l.thp_set_volume(p, (st.value.volume * boost).toDouble()) }
    }

    /** the Picture button: brightness, contrast, saturation, gamma and sharpness, done by the library */
    override fun setPicture(fx: app.tubehaus.data.PictureFx) {
        withThp { l, p -> l.thp_set_picture(p, fx.brightness, fx.contrast, fx.saturation, fx.gamma, fx.sharpness) }
        redraw = true; wake.release()
    }

    /** the video alone (no captions), at its own size */
    override suspend fun screenshot(path: String): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val p = h ?: return@withContext false
        if (stream == null) return@withContext false
        val l = lib!!
        val w = IntByReference(); val hh = IntByReference(); val d = FloatByReference()
        l.thp_video_size(p, w, hh, d)
        if (w.value < 2 || hh.value < 2) return@withContext false
        // the picture's own shape: wider pixels are drawn wider
        val pw = if (d.value > 0f) (hh.value * d.value).roundToInt() else w.value
        val b = Bitmap()
        try {
            b.allocPixels(ImageInfo(pw, hh.value, ColorType.RGB_888X, ColorAlphaType.OPAQUE), (pw * 4 + 63) / 64 * 64)
            if (l.thp_snapshot(p, Pointer(b.peekPixels()!!.addr), pw, hh.value, b.rowBytes) != 1) return@withContext false
            b.notifyPixelsChanged()
            val data = Image.makeFromBitmap(b).use { it.encodeToData(EncodedImageFormat.PNG) } ?: return@withContext false
            java.io.File(path).parentFile?.mkdirs()
            java.io.File(path).writeBytes(data.bytes)
            true
        } finally { b.close() }
    }

    override fun setMuted(on: Boolean) {
        withThp { l, p -> l.thp_set_muted(p, if (on) 1 else 0) }
        st.update { it.copy(muted = on) }
    }

    override fun stop() {
        stream = null
        cues = emptyList(); capShown = false
        withThp { l, p -> l.thp_stop(p) }
        show(null)
        st.value = PlayerState(volume = st.value.volume, muted = st.value.muted)
    }

    @Composable
    override fun View(modifier: Modifier) {
        if (!available) {
            Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) { Text(LibThp.MISSING, color = Color.White) }
            return
        }
        val me = remember { Any() }
        DisposableEffect(Unit) {
            views++
            redraw = true; wake.release()
            onDispose { views--; sizes.remove(me); sized() }
        }
        BoxWithConstraints(modifier.clipToBounds()) {
            // transparent until the first frame, so a thumbnail underneath shows through
            Canvas(Modifier.fillMaxSize().onSizeChanged { sizes[me] = it; sized() }) {
                frames.intValue          // repaint on every new frame
                val img = front ?: return@Canvas
                val r = place(IntSize(size.width.roundToInt(), size.height.roundToInt()))
                if (r.left > 0.5f || r.top > 0.5f) drawRect(Color.Black)
                drawIntoCanvas { c ->
                    c.nativeCanvas.drawImageRect(img, Rect.makeWH(img.width.toFloat(), img.height.toFloat()), r, sampling, null, true)
                }
            }
            val text = capText
            if (text.isNotEmpty()) {
                val (size, bg, pos) = capStyle
                val d = LocalDensity.current
                // as before: sizes and margins counted on a 720-high picture
                val unit = maxHeight / 720f
                val fontPx = with(d) { (unit * 42f * (size / 100f)).toPx() }
                val margin = unit * (if (pos == 1) 160f else if (pos != 2 && capLift) 120f else 40f)
                Box(Modifier.fillMaxSize().padding(top = if (pos == 2) unit * 40f else 0.dp, bottom = if (pos == 2) 0.dp else margin),
                    contentAlignment = if (pos == 2) Alignment.TopCenter else Alignment.BottomCenter) {
                    Text(
                        text,
                        modifier = Modifier
                            .then(if (bg > 0) Modifier.background(Color(0f, 0f, 0f, bg / 100f)) else Modifier)
                            .padding(horizontal = unit * 8f, vertical = unit * 2f),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            fontSize = with(d) { fontPx.toSp() },
                            fontWeight = FontWeight.Medium,
                            shadow = if (bg > 0) null else Shadow(Color.Black, blurRadius = fontPx / 10f),
                        ),
                    )
                }
            }
        }
    }

    fun shutdown() {
        closing = true
        wake.release()
        val p = synchronized(lock) { h.also { h = null } } ?: return
        for (t in askers) if (t !== Thread.currentThread()) t.join(2_000)
        lib?.thp_free(p)
    }
}
