package app.tubehaus.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tubehaus.engine.Net
import app.tubehaus.engine.Vtt
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Voice-over (Discord): a video in another language with its captions, translated where needed, read aloud by the
 * device's own voice over the quieter original sound. Nothing leaves the device but the captions' request.
 */
class VoiceOver(private val app: AppState) {
    var on by mutableStateOf(false)
        private set
    private var job: Job? = null

    /** the language it speaks */
    fun lang(): String = app.store.settings.value.let { s -> s.voiceLang.ifEmpty { s.lang.ifEmpty { "en" } } }

    fun toggle() = if (on) stop() else start()

    fun stop() {
        if (!on) return
        on = false
        job?.cancel()
        app.platform.stopSpeaking()
        app.player.setDuck(false)
    }

    private fun start() {
        if (!app.platform.canSpeak) return
        on = true
        job = app.scope.launch {
            var id: String? = null
            var said: List<Vtt.Line> = emptyList()
            var last = 0L
            while (true) {
                val s = app.playback.stream
                if (s != null && s.id != id) {
                    // the next video too, as long as it stays on
                    id = s.id
                    app.platform.stopSpeaking()
                    val to = lang()
                    val c = app.playback.pickCaption(s.captions, to)
                    val url = c?.let { YouTube.captionUrl(it, to.takeIf { l -> c.lang.substringBefore('-') != l && s.client != "offline" }) }
                    said = url?.let { u -> runCatching { sentences(Vtt.lines(Net.get(u))) }.getOrNull() }.orEmpty()
                    if (said.isEmpty()) app.toast(tr("This video has no captions to read"))
                    last = app.player.state.value.positionMs
                }
                val st = app.player.state.value
                app.player.setDuck(said.isNotEmpty() && st.playing)
                val at = st.positionMs
                if (!st.playing || at < last || at - last > 3000) {
                    // paused, or moved elsewhere: what was being said there stops
                    if (at != last) app.platform.stopSpeaking()
                } else for (l in said) if (l.startMs in (last + 1)..at) app.platform.speak(l.text, lang(), pace(l, st.speed))
                last = at
                delay(150)
            }
        }
    }

    companion object {
        /** caption lines put together as they are said: up to the end of a sentence, a pause, or seven seconds */
        internal fun sentences(lines: List<Vtt.Line>): List<Vtt.Line> {
            val out = ArrayList<Vtt.Line>()
            for (l in lines) {
                // "[Music]" and the like are not said
                val t = l.text.replace(Regex("\\[[^\\]]*]|\\([^)]*\\)|♪"), " ").replace(Regex("\\s+"), " ").trim()
                if (t.isEmpty()) continue
                val p = out.lastOrNull()
                if (p != null && l.startMs - p.endMs < 600 && l.endMs - p.startMs < 7000 && p.text.last() !in ".!?。！？…") out[out.size - 1] = Vtt.Line(p.startMs, l.endMs, p.text + " " + t)
                else out += Vtt.Line(l.startMs, l.endMs, t)
            }
            return out
        }

        /** how fast a line is read so it ends about when it should: a voice says some 14 letters a second (6 in Korean, Japanese, Chinese) */
        internal fun pace(l: Vtt.Line, speed: Float): Float {
            val sec = ((l.endMs - l.startMs) / 1000f / speed).coerceAtLeast(0.5f)
            val need = l.text.sumOf { c -> if (c.code >= 0x2E80) 1.0 / 6 else 1.0 / 14 }.toFloat()
            return (need / sec).coerceIn(1f, 2.2f)
        }
    }
}
