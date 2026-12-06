package app.tubehaus.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Item
import app.tubehaus.engine.Net
import app.tubehaus.engine.Video
import app.tubehaus.engine.Vtt
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * "Ask" on the search page, without an AI: the question's words are looked for in what is said in the
 * first few videos found (their captions), and the places where most of them are said come up with their
 * time; one tapped plays that video from there.
 */
object Ask {
    data class Moment(val v: Video, val sec: Long, val text: String, val score: Int)

    private val SMALL = setOf(
        "the", "a", "an", "is", "are", "was", "how", "what", "why", "when", "where", "who", "which", "do", "does", "did",
        "to", "of", "in", "on", "for", "and", "or", "it", "i", "you", "can", "should", "with", "my", "your", "be", "this", "that",
    )

    fun words(q: String): List<String> =
        q.lowercase().split(' ', ',', '.', '?', '!', ':', ';', '"', '\'', '(', ')', '/', '-').map { it.trim() }
            .filter { it.length >= 2 && it !in SMALL }.distinct()

    /** a word said: the same word, or one that starts the same (a plural, "-ing") */
    private fun has(text: String, w: String): Boolean {
        var i = text.indexOf(w)
        while (i >= 0) {
            if (i == 0 || !text[i - 1].isLetterOrDigit()) return true
            i = text.indexOf(w, i + 1)
        }
        return false
    }

    fun moments(v: Video, lines: List<Vtt.Line>, ws: List<String>): List<Moment> {
        if (ws.isEmpty() || lines.isEmpty()) return emptyList()
        val out = ArrayList<Moment>()
        var i = 0
        // a window of three lines (a sentence or so), scored by how many of the words are in it
        while (i < lines.size) {
            val win = lines.subList(i, minOf(lines.size, i + 3))
            val t = win.joinToString(" ") { it.text }.replace('\n', ' ')
            val low = t.lowercase()
            val n = ws.count { has(low, it) }
            if (n > 0 && (n >= 2 || ws.size == 1)) {
                out += Moment(v, maxOf(0L, lines[i].startMs / 1000 - 2), t, n)
                i += 3
            } else i++
        }
        return out.sortedByDescending { it.score }.take(4)
    }

    suspend fun run(app: AppState, q: String, found: List<Item>, step: (Int) -> Unit): List<Moment> = coroutineScope {
        val ws = words(q)
        val vids = found.filterIsInstance<Video>().filter { !it.short && !it.live }.take(5)
        var done = 0
        vids.map { v ->
            async {
                runCatching {
                    val s = Streams.get(app.scope, v.id)
                    val (cap, to) = app.playback.captionChoice(s) ?: return@runCatching emptyList()
                    val url = YouTube.captionUrl(cap, to)
                    val lines = transcripts[url] ?: Vtt.lines(Net.get(url)).also { transcripts[url] = it }
                    moments(v, lines, ws)
                }.getOrDefault(emptyList()).also { step(++done) }
            }
        }.awaitAll().flatten().sortedByDescending { it.score }.take(12)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskSheet(app: AppState, q: String, found: List<Item>, close: () -> Unit) {
    val list = remember { mutableStateListOf<Ask.Moment>() }
    var progress by remember { mutableStateOf(0) }
    var finished by remember { mutableStateOf(false) }
    val total = found.filterIsInstance<Video>().count { !it.short && !it.live }.coerceAtMost(5)
    LaunchedEffect(q) {
        list.clear(); finished = false
        list.addAll(Ask.run(app, q, found) { progress = it })
        finished = true
    }
    val c = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(tr("Answers in the videos"), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleMedium)
            Text(tr("Where the first videos found talk about \"{q}\", from their captions").replace("{q}", q),
                Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            if (!finished) LinearProgressIndicator(
                progress = { if (total == 0) 0f else progress.toFloat() / total },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            )
            if (finished && list.isEmpty()) Text(tr("None of the first videos say these words in their captions."),
                Modifier.padding(20.dp), color = c.onSurfaceVariant)
            LazyColumn {
                items(list) { m ->
                    Column(Modifier.fillMaxWidth().clickable {
                        close()
                        app.playback.open(m.v, startSec = m.sec)
                        app.go(Screen.Watch(m.v.id))
                    }.padding(horizontal = 20.dp, vertical = 10.dp)) {
                        Row {
                            Text(duration(m.sec.toInt()), style = MaterialTheme.typography.labelLarge, color = c.primary)
                            Text(m.v.title, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text("“" + m.text.trim() + "”", style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
