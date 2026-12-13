package app.tubehaus.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.ChatMessage
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.delay

/** at most this many lines kept on screen (a busy stream sends hundreds a minute) */
private const val KEEP = 200

/**
 * A live stream's chat under the video, folded until opened: live, the newest lines as they come; the replay of one
 * that ended, each line when the video reaches the moment it was said. Nothing is asked of YouTube while it is folded.
 */
@Composable
internal fun LiveChat(app: AppState, token: String, replay: Boolean) {
    var open by remember(token) { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    val shape = Round(12.dp)
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).border(1.dp, c.outlineVariant, shape)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (replay) tr("Chat replay") else tr("Live chat"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(if (open) tr("Hide") else tr("Show"), style = MaterialTheme.typography.labelLarge, color = c.primary)
        }
        if (open) ChatList(app, token, replay)
    }
}

@Composable
private fun ChatList(app: AppState, token: String, replay: Boolean) {
    val shown = remember(token) { mutableStateListOf<ChatMessage>() }
    var failed by remember(token) { mutableStateOf(false) }
    val list = rememberLazyListState()
    val pos by app.player.state.collectAsState()
    if (replay) {
        // a replay: pieces asked ahead of the video, lines let out as it reaches them; a jump back or far ahead starts again there
        val ahead = remember(token) { ArrayList<ChatMessage>() }
        LaunchedEffect(token) {
            var next: String? = token
            var askedAt = -1L
            while (true) {
                val now = app.player.state.value.positionMs
                val last = ahead.lastOrNull()?.offsetMs ?: shown.lastOrNull()?.offsetMs ?: -1L
                val jumped = askedAt >= 0 && (now < (shown.firstOrNull()?.offsetMs ?: 0) - 5_000 || now > last + 60_000)
                if (jumped) { shown.clear(); ahead.clear(); next = token; askedAt = -1 }
                if (next != null && (askedAt < 0 || last < now + 15_000)) {
                    val p = runCatching { YouTube.chat(next!!, true, now) }.getOrNull()
                    failed = p == null
                    if (p != null) {
                        askedAt = now
                        val seen = (shown.map { it.id } + ahead.map { it.id }).toHashSet()
                        ahead += p.items.filter { it.id !in seen }
                        ahead.sortBy { it.offsetMs }
                        next = p.next
                    }
                }
                val at = app.player.state.value.positionMs
                while (ahead.isNotEmpty() && ahead.first().offsetMs <= at) shown += ahead.removeAt(0)
                while (shown.size > KEEP) shown.removeAt(0)
                delay(if (failed) 5_000 else 500)
            }
        }
    } else {
        LaunchedEffect(token) {
            var next: String? = token
            while (next != null) {
                val p = runCatching { YouTube.chat(next!!, false) }.getOrNull()
                failed = p == null
                if (p != null) {
                    val seen = shown.map { it.id }.toHashSet()
                    shown += p.items.filter { it.id !in seen }
                    while (shown.size > KEEP) shown.removeAt(0)
                    next = p.next
                }
                delay(p?.waitMs ?: 5_000)
            }
        }
    }
    // the newest line in sight, unless the list was scrolled up to read
    LaunchedEffect(shown.size) {
        if (shown.isNotEmpty() && (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= shown.size - 4) list.scrollToItem(shown.size - 1)
    }
    if (shown.isEmpty()) {
        Text(if (failed) tr("The chat couldn't be loaded") else if (replay && pos.positionMs < 1000) tr("Lines appear as the video plays") else tr("Loading…"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        return
    }
    LazyColumn(Modifier.fillMaxWidth().height(320.dp), state = list, verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        items(shown, key = { it.id.ifEmpty { it.hashCode().toString() } }) { m -> Line(m) }
    }
}

@Composable
private fun Line(m: ChatMessage) {
    val c = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        if (m.photo.isNotEmpty()) Avatar(m.photo, 24) else Spacer(Modifier.width(24.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(m.author, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (m.paid.isNotEmpty()) Text("  " + m.paid, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = c.tertiary)
            }
            if (m.text.isNotEmpty()) Text(m.text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
