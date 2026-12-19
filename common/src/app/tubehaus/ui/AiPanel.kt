package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.AiAssist
import app.tubehaus.engine.Vtt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** a video's conversations with the AI, kept while the app runs: going back to the transcript and returning keeps it */
private val talks = HashMap<String, MutableList<AiAssist.Turn>>()
/** another person uses the app now: what was asked stays with the one who asked */
internal fun forgetTalks() = talks.clear()

/**
 * Ask AI (#314): questions about the video, answered by the user's own AI from the transcript ([lines]).
 * The times an answer gives are links: one tapped plays the video from there.
 */
@Composable
fun AiPanel(app: AppState, videoId: String, title: String, lines: List<Vtt.Line>) {
    val set = app.store.settings.value
    val c = MaterialTheme.colorScheme
    val turns = remember(videoId) { mutableStateListOf<AiAssist.Turn>().apply { addAll(talks[videoId].orEmpty()) } }
    var busy by remember(videoId) { mutableStateOf(false) }
    var q by remember(videoId) { mutableStateOf("") }
    val scope = rememberQuietScope()
    val list = rememberLazyListState()
    LaunchedEffect(turns.size, busy) { if (turns.isNotEmpty()) list.animateScrollToItem(turns.size - 1 + if (busy) 1 else 0) }
    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || busy) return
        turns += AiAssist.Turn(true, t)
        q = ""
        busy = true
        scope.launch {
            val answer = try {
                AiAssist.ask(set.aiUrl, set.aiKey, set.aiModel, title, lines, L.lang, turns.toList())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                tr("Couldn't get an answer: {e}").replace("{e}", e.message ?: e::class.simpleName ?: "?")
            }
            turns += AiAssist.Turn(false, answer)
            talks[videoId] = turns.toMutableList()
            busy = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (turns.isEmpty()) item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(false, onClick = { send(tr("Summarize this video in a few short points, each with its time.")) }, label = tr("Summarize"))
                    Chip(false, onClick = { send(tr("What are the key moments? List them with their times.")) }, label = tr("Key moments"))
                }
            }
            items(turns.size) { i ->
                val t = turns[i]
                if (t.user) Text(t.text, Modifier.fillMaxWidth().padding(start = 40.dp).background(c.secondaryContainer, Round(12.dp)).padding(10.dp),
                    style = MaterialTheme.typography.bodyMedium, color = c.onSecondaryContainer)
                else Answer(app, t.text)
            }
            if (busy) item { Busy(Modifier.fillMaxWidth().padding(16.dp)) }
        }
        OutlinedTextField(
            q, { q = it.take(2000) }, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).tvField(),
            singleLine = true, shape = Round(24.dp), enabled = !busy,
            placeholder = { Text(tr("Ask about this video")) },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Send),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSend = { send(q) }),
            trailingIcon = { IconButton(onClick = { send(q) }, enabled = q.isNotBlank() && !busy) { Icon(Sym.Send.fill, tr("Send")) } },
        )
    }
}

/** an answer, its [m:ss] times as links into the video */
@Composable
private fun Answer(app: AppState, text: String) {
    val c = MaterialTheme.colorScheme
    val times = remember(text) { AiAssist.times(text) }
    val shown = remember(text, c.primary) {
        buildAnnotatedString {
            var at = 0
            for ((range, label, ms) in times) {
                append(text.substring(at, range.first))
                pushStringAnnotation("t", ms.toString())
                withStyle(SpanStyle(color = c.primary, fontWeight = FontWeight.Medium)) { append(label) }
                pop()
                at = range.last + 1
            }
            append(text.substring(at))
        }
    }
    @Suppress("DEPRECATION")
    ClickableText(shown, Modifier.fillMaxWidth().padding(end = 24.dp), style = MaterialTheme.typography.bodyMedium.copy(color = c.onSurface)) { off ->
        shown.getStringAnnotations("t", off, off).firstOrNull()?.let { app.player.seekTo(it.item.toLong()); app.player.play() }
    }
}
