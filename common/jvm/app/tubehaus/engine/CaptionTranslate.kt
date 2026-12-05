package app.tubehaus.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.Request

/**
 * Captions translated on this device. YouTube turns down its own machine translations (tlang) from apps
 * now (HTTP 429, it wants a token only its web player makes), while the track itself still comes. So the
 * track is fetched as it is and its lines translated by Google Translate's public page endpoint (no key),
 * a few thousand characters a request; a line that can't be translated stays as it was.
 */
object CaptionTranslate {
    private const val CHUNK = 3500
    private val cache = object : LinkedHashMap<String, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 12
    }

    /** [vtt] with each cue's words in [to] */
    fun vtt(vtt: String, to: String): String {
        val key = to + "\u0000" + vtt.hashCode() + ":" + vtt.length
        synchronized(cache) { cache[key]?.let { return it } }
        val lines = vtt.replace("\r\n", "\n").split("\n")
        // the cue text lines: after a "-->" line, up to the blank line
        val at = ArrayList<IntRange>()
        var i = 0
        while (i < lines.size) {
            if ("-->" in lines[i]) {
                val start = i + 1
                var end = start
                while (end < lines.size && lines[end].isNotBlank()) end++
                if (end > start) at += start until end
                i = end
            } else i++
        }
        val texts = at.map { r -> r.joinToString(" ") { plain(lines[it]) }.trim() }
        val out = texts.toMutableList()
        // in chunks, one cue a line
        var from = 0
        while (from < texts.size) {
            var to2 = from
            var len = 0
            while (to2 < texts.size && (to2 == from || len + texts[to2].length + 1 <= CHUNK)) { len += texts[to2].length + 1; to2++ }
            val part = texts.subList(from, to2)
            val got = runCatching { translate(part.joinToString("\n") { it.ifEmpty { "." } }, to) }.getOrNull()?.split("\n")
            if (got != null && got.size == part.size) for (k in part.indices) if (part[k].isNotEmpty()) out[from + k] = got[k].trim()
            from = to2
        }
        val result = ArrayList<String>(lines.size)
        var cue = 0
        i = 0
        while (i < lines.size) {
            val r = at.getOrNull(cue)
            if (r != null && i == r.first) { result += out[cue]; cue++; i = r.last + 1 } else { result += lines[i]; i++ }
        }
        return result.joinToString("\n").also { t -> synchronized(cache) { cache[key] = t } }
    }

    /** [texts] each in [to] (a song's lyrics), in as few requests as fit; null when it couldn't be done */
    fun lines(texts: List<String>, to: String): List<String>? {
        val out = texts.toMutableList()
        var from = 0
        while (from < texts.size) {
            var end = from
            var len = 0
            while (end < texts.size && (end == from || len + texts[end].length + 1 <= CHUNK)) { len += texts[end].length + 1; end++ }
            val part = texts.subList(from, end)
            val got = runCatching { translate(part.joinToString("\n") { it.ifEmpty { "." } }, to) }.getOrNull()?.split("\n") ?: return null
            if (got.size == part.size) for (k in part.indices) if (part[k].isNotEmpty()) out[from + k] = got[k].trim()
            from = end
        }
        return out
    }

    /** a cue line without its tags (YouTube's word timings <00:00:01.000><c>…</c>) and entities */
    private fun plain(s: String) = s.replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&#39;", "'").replace("&quot;", "\"")

    private fun translate(text: String, to: String): String {
        val body = FormBody.Builder().add("q", text).build()
        val req = Request.Builder()
            .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl=" + java.net.URLEncoder.encode(to, "UTF-8"))
            .header("User-Agent", "Mozilla/5.0").post(body).build()
        Net.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("translate ${r.code}")
            val j = Json.parseToJsonElement(r.body?.string() ?: "").jsonArray
            return (j[0] as JsonArray).joinToString("") { p -> (p.jsonArray.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: "" }
        }
    }
}
