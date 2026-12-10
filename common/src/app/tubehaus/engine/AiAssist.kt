package app.tubehaus.engine

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Ask about a video with your own AI (#314): its transcript and the question go to the chat address set in
 * Settings → Integrations, one that speaks OpenAI's chat completions (OpenAI, Gemini's OpenAI address, OpenRouter,
 * Ollama or LM Studio on your own computer...), with your own key. Nothing is sent anywhere until you ask.
 */
object AiAssist {
    /** a transcript longer than this is cut (about 25,000 words: well inside today's models, and what a small local one can take is up to you) */
    private const val MAX_CHARS = 150_000

    /** the address the chat goes to: a base ending in /v1 (or Gemini's /openai) gets /chat/completions added */
    fun endpoint(base: String): String {
        val b = base.trim().trimEnd('/')
        return if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
    }

    /** the transcript as the AI reads it: each line after its time, [m:ss] */
    fun transcript(lines: List<Vtt.Line>): String {
        val sb = StringBuilder()
        for (l in lines) {
            val t = l.text.replace('\n', ' ').trim()
            if (t.isEmpty()) continue
            val s = l.startMs / 1000
            val stamp = if (s >= 3600) "${s / 3600}:${(s / 60 % 60).toString().padStart(2, '0')}:${(s % 60).toString().padStart(2, '0')}"
                else "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
            sb.append('[').append(stamp).append("] ").append(t).append('\n')
            if (sb.length > MAX_CHARS) { sb.append("[…the rest of the transcript is cut]\n"); break }
        }
        return sb.toString()
    }

    data class Turn(val user: Boolean, val text: String)

    /** the AI's answer to the last of [turns], with the video's title and transcript before the conversation */
    suspend fun ask(base: String, key: String, model: String, title: String, lines: List<Vtt.Line>, language: String, turns: List<Turn>): String {
        val system = "You help someone watching a YouTube video. Answer only from the video's transcript below; if it doesn't say, say so. " +
            "When you refer to a moment, give its time in square brackets exactly as in the transcript, like [12:34], so it can be tapped. " +
            "Keep answers short and plain. Answer in the language whose code is \"$language\" unless the question is in another language.\n\n" +
            "Title: $title\n\nTranscript:\n" + transcript(lines)
        val body = buildJsonObject {
            put("model", model.trim().ifEmpty { "gpt-4o-mini" })
            put("stream", false)
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", system) }
                for (t in turns) addJsonObject { put("role", if (t.user) "user" else "assistant"); put("content", t.text) }
            }
        }.toString()
        val headers = buildMap {
            if (key.isNotBlank()) put("Authorization", "Bearer ${key.trim()}")
        }
        val r = parse(Net.post(endpoint(base), body, headers, waitSec = 300))
        return r.at("choices.0.message.content").str?.trim()?.ifEmpty { null }
            ?: r.at("error.message").str?.let { throw IllegalStateException(it) }
            ?: throw IllegalStateException("no answer")
    }

    private val TIME = Regex("""\[(\d{1,2}(?::\d{2}){1,2})]""")

    /** the times an answer gives, [m:ss] or [h:mm:ss], with where they sit in it and the place in the video (ms) */
    fun times(answer: String): List<Triple<IntRange, String, Long>> = TIME.findAll(answer).map { m ->
        val parts = m.groupValues[1].split(':').map { it.toLong() }
        val sec = parts.fold(0L) { a, p -> a * 60 + p }
        Triple(m.range, m.groupValues[1], sec * 1000)
    }.toList()
}
