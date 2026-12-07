package app.tubehaus.ui

import app.tubehaus.engine.CaptionTranslate
import app.tubehaus.engine.Lyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A song's lyrics with each line's translation under it (Discord: "lyrics in a different language, auto translate").
 * Lines already in [to] (the translation is the same text) stay single. Kept per song and language while the app runs.
 */
object LyricsTranslate {
    private val cache = HashMap<String, List<Lyrics.Line>>()

    suspend fun of(id: String, lines: List<Lyrics.Line>, to: String): List<Lyrics.Line>? {
        val key = "$id/$to"
        synchronized(cache) { cache[key]?.let { return it } }
        val texts = lines.map { it.text.trim() }
        val got = withContext(Dispatchers.IO) { CaptionTranslate.lines(texts, to) } ?: return null
        val out = lines.mapIndexed { i, l ->
            val t = got.getOrNull(i)?.trim().orEmpty()
            if (t.isEmpty() || l.text.isBlank() || t.equals(l.text.trim(), ignoreCase = true)) l else l.copy(text = l.text.trim() + "\n" + t)
        }
        synchronized(cache) { if (cache.size > 40) cache.clear(); cache[key] = out }
        return out
    }
}
