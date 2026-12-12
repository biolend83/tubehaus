package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.launch

/**
 * Simple mode: three big tabs (New, Search, Saved), one big card per video, and a plain video page with
 * large buttons. Everything else (settings, music, Shorts, menus) stays out of the way until it's turned off.
 */
@Composable
fun SimpleApp(app: AppState) {
    val now = app.current
    if (now is Screen.Watch && app.playback.video != null) { SimpleWatch(app); return }
    var tab by remember { mutableStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Logo()
            Spacer(Modifier.weight(1f))
            OutlinedButton({ leaving = true }) { Text(tr("Exit simple mode"), fontSize = 16.sp) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((i, name) in listOf(tr("New"), tr("Search"), tr("Saved")).withIndex()) {
                val on = tab == i
                Box(
                    Modifier.weight(1f).clip(Round(16.dp))
                        .background(if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .tvClickable(Round(16.dp)) { tab = i }.padding(vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(name, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> SimpleNew(app)
                1 -> SimpleSearch(app)
                else -> SimpleSaved(app)
            }
        }
    }
    if (leaving) androidx.compose.material3.AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text(tr("Exit simple mode?")) },
        text = { Text(tr("The full TubeHaus comes back. Simple mode can be turned on again in Settings → Display & theme.")) },
        confirmButton = { Button({ leaving = false; app.store.settings.update { it.copy(simple = false) } }) { Text(tr("Exit")) } },
        dismissButton = { OutlinedButton({ leaving = false }) { Text(tr("Stay")) } },
    )
}

@Composable
private fun SimpleList(app: AppState, videos: List<Video>, loading: Boolean, empty: String) {
    when {
        videos.isEmpty() && loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        videos.isEmpty() -> Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Text(empty, fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> LazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            items(videos, key = { it.id }) { v -> SimpleCard(app, v, videos) }
        }
    }
}

@Composable
private fun SimpleCard(app: AppState, v: Video, queue: List<Video>) {
    if (!app.kidsAllow(v.channelId)) return
    Column(
        Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(Round(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(Round(20.dp)) { app.watch(v, queue) }.padding(10.dp),
    ) {
        Thumb(v, app, Modifier.fillMaxWidth(), rounded = 14)
        Text(titleOf(v, app), fontSize = 22.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp, start = 4.dp, end = 4.dp))
        Text(v.author, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp))
    }
}

@Composable
private fun SimpleNew(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    var items by remember { mutableStateOf(app.feed.cached().filter { it.channelId in lib.subs }) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(lib.subs.size) {
        loading = true
        try { items = app.feed.all(false) } catch (_: Exception) {} finally { loading = false }
    }
    SimpleList(app, items, loading,
        if (lib.subs.isEmpty()) tr("No channels yet. Search for one and open it to subscribe.") else tr("Nothing new right now."))
}

@Composable
private fun SimpleSearch(app: AppState) {
    var q by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<Video>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope { Quiet }
    fun go() {
        if (q.isBlank()) return
        asked = true; loading = true; found = emptyList()
        scope.launch {
            try { found = YouTube.search(q.trim()).items.filterIsInstance<Video>() } catch (_: Exception) {} finally { loading = false }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(q, { q = it }, Modifier.weight(1f), singleLine = true,
                textStyle = MaterialTheme.typography.titleLarge,
                placeholder = { Text(tr("Search YouTube"), fontSize = 20.sp) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { go() }))
            Spacer(Modifier.padding(4.dp))
            Button({ go() }, Modifier.height(56.dp)) { Text(tr("Search"), fontSize = 18.sp) }
        }
        Box(Modifier.weight(1f)) {
            SimpleList(app, found, loading, if (asked) tr("Nothing found.") else tr("Type what you want to watch."))
        }
    }
}

@Composable
private fun SimpleSaved(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    SimpleList(app, lib.wl.map { it.video() }, false, tr("Nothing saved yet. Videos you add to Watch later show up here."))
}

@Composable
private fun SimpleWatch(app: AppState) {
    val v = app.playback.video ?: return
    val lib by app.store.lib.state.collectAsState()
    val saved = lib.wl.any { it.id == v.id }
    val subbed = v.channelId in lib.subs
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(androidx.compose.ui.graphics.Color.Black)) {
            VideoArea(app, Modifier.fillMaxSize(), fullscreen = false)
        }
        Column(
            Modifier.fillMaxWidth().widthIn(max = 720.dp).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(titleOf(v, app), fontSize = 24.sp, fontWeight = FontWeight.Bold, lineHeight = 30.sp)
            Text(v.author, fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button({ app.back() }, Modifier.weight(1f).height(64.dp)) { Text(tr("Back"), fontSize = 20.sp) }
                OutlinedButton({ app.store.setInList("wl", v, !saved) }, Modifier.weight(1f).height(64.dp)) {
                    Text(if (saved) tr("Saved") else tr("Save"), fontSize = 20.sp)
                }
            }
            if (v.channelId.isNotEmpty()) OutlinedButton(
                { app.store.subscribe(v.channelId, v.author, v.avatar, !subbed) },
                Modifier.fillMaxWidth().height(64.dp),
            ) { Text(if (subbed) tr("Subscribed") else tr("Subscribe to {name}").replace("{name}", v.author), fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}
