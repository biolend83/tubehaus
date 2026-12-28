package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.launch

/**
 * Simple mode: three big tabs at the bottom (New, Search, Saved), one large card per video, and a plain
 * video page with a few large buttons. Settings, music, Shorts and menus stay out of the way until it's off.
 */
@Composable
fun SimpleApp(app: AppState) {
    val now = app.current
    if (now is Screen.Watch && app.playback.video != null) { SimpleWatch(app); return }
    var tab by remember { mutableStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Logo(app = app)
            Spacer(Modifier.weight(1f))
            IconButton({ leaving = true }) { Icon(Sym.Close.outline, tr("Exit simple mode"), Modifier.size(26.dp)) }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> SimpleNew(app)
                1 -> SimpleSearch(app)
                else -> SimpleSaved(app)
            }
        }
        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
            val tabs = listOf(
                Triple(tr("New"), Sym.Subscriptions.fill, Sym.Subscriptions.outline),
                Triple(tr("Search"), Sym.Search.fill, Sym.Search.outline),
                Triple(tr("Saved"), Sym.WatchLater.fill, Sym.WatchLater.outline),
            )
            for ((i, t) in tabs.withIndex()) NavigationBarItem(
                selected = tab == i, onClick = { tab = i },
                icon = { Icon(if (tab == i) t.second else t.third, null, Modifier.size(30.dp)) },
                label = { Text(t.first, fontSize = 17.sp, fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Medium) },
            )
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

/** a big friendly message in the middle of an empty tab */
@Composable
private fun SimpleEmpty(icon: ImageVector, text: String) {
    Column(Modifier.fillMaxSize().padding(40.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(88.dp).clip(Round(50)).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Text(text, fontSize = 20.sp, lineHeight = 28.sp, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 20.dp))
    }
}

// Hide Shorts and calm mode reach simple mode too: its lists leave Shorts out as the full app's do (#624)
internal fun simpleShown(items: List<Video>, noShorts: Boolean): List<Video> = if (noShorts) items.filter { !it.short } else items

@Composable
private fun SimpleList(app: AppState, videos: List<Video>, loading: Boolean, emptyIcon: ImageVector, empty: String) {
    when {
        videos.isEmpty() && loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        videos.isEmpty() -> SimpleEmpty(emptyIcon, empty)
        else -> LazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)) {
            items(videos, key = { it.id }) { v -> SimpleCard(app, v, videos) }
        }
    }
}

/** one video: a large rounded picture, then the channel's picture beside a big title and one grey line */
@Composable
private fun SimpleCard(app: AppState, v: Video, queue: List<Video>) {
    if (!app.kidsAllow(v.channelId)) return
    val calm = app.store.settings.value.calm
    Column(
        Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(Round(24.dp)).tvClickable(Round(24.dp)) { app.watch(v, queue) }.padding(4.dp),
    ) {
        Thumb(v, app, Modifier.fillMaxWidth(), rounded = 20)
        Row(Modifier.padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 6.dp)) {
            if (v.avatar.isNotEmpty()) { Avatar(v.avatar, 44); Spacer(Modifier.width(14.dp)) }
            Column(Modifier.weight(1f)) {
                Text(titleOf(v, app), fontSize = 21.sp, fontWeight = FontWeight.SemiBold, lineHeight = 27.sp,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(v.subline(calm), fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        }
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
    SimpleList(app, simpleShown(items, app.noShorts), loading, Sym.Subscriptions.outline,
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
            try { found = simpleShown(YouTube.search(q.trim()).items.filterIsInstance<Video>(), app.noShorts) } catch (_: Exception) {} finally { loading = false }
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        // one rounded search bar, as phones have it: the sign, the words, a cross to clear
        Row(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).height(64.dp)
                .clip(Round(32.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Sym.Search.outline, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                if (q.isEmpty()) Text(tr("Search YouTube"), fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                BasicTextField(
                    q, { q = it }, Modifier.fillMaxWidth(), singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontSize = 20.sp),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { go() }),
                )
            }
            if (q.isNotEmpty()) IconButton({ q = ""; asked = false; found = emptyList() }) {
                Icon(Sym.Close.outline, tr("Clear"), Modifier.size(26.dp))
            }
        }
        Box(Modifier.weight(1f)) {
            SimpleList(app, found, loading, Sym.Search.outline, if (asked) tr("Nothing found.") else tr("Type what you want to watch."))
        }
    }
}

@Composable
private fun SimpleSaved(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    SimpleList(app, lib.wl.map { it.video() }, false, Sym.WatchLater.outline,
        tr("Nothing saved yet. Videos you add to Watch later show up here."))
}

/**
 * A video in simple mode: the picture, a big title, the channel with one Subscribe button, two large
 * buttons side by side (Save, Share), and what plays next as large cards.
 */
@Composable
private fun SimpleWatch(app: AppState) {
    val v = app.playback.video ?: return
    val lib by app.store.lib.state.collectAsState()
    val saved = lib.wl.any { it.id == v.id }
    val subbed = v.channelId in lib.subs
    val calm = app.store.settings.value.calm
    val next = app.playback.queue.filter { it.id != v.id }.take(20)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
            VideoArea(app, Modifier.fillMaxSize(), fullscreen = false)
        }
        LazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ app.back() }) { Icon(Sym.ArrowBack.outline, tr("Back"), Modifier.size(30.dp)) }
                        Text(tr("Back"), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                    }
                    val shown = titleOf(v, app)
                    Text(shown, fontSize = 24.sp, fontWeight = FontWeight.Bold, lineHeight = 31.sp)
                    v.subline(calm, withAuthor = false).takeIf { it.isNotEmpty() }?.let {
                        Text(it, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (v.channelId.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(v.avatar, 52)
                        Text(v.author, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 14.dp))
                        if (subbed) FilledTonalButton({ app.store.subscribe(v.channelId, v.author, v.avatar, false) }, Modifier.height(52.dp)) {
                            Text(tr("Subscribed"), fontSize = 17.sp)
                        } else Button({ app.store.subscribe(v.channelId, v.author, v.avatar, true) }, Modifier.height(52.dp)) {
                            Text(tr("Subscribe"), fontSize = 17.sp)
                        }
                    }
                    // two joined buttons, the inner corners small
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val big = Modifier.weight(1f).height(64.dp)
                        FilledTonalButton({ app.store.setInList("wl", v, !saved) }, big,
                            shape = Round(topStart = 32.dp, bottomStart = 32.dp, topEnd = 8.dp, bottomEnd = 8.dp),
                            colors = if (saved) ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary) else ButtonDefaults.filledTonalButtonColors()) {
                            Icon(if (saved) Sym.Check.outline else Sym.WatchLater.outline, null, Modifier.size(24.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (saved) tr("Saved") else tr("Save"), fontSize = 19.sp)
                        }
                        FilledTonalButton({ app.share(shown, "https://youtu.be/${v.id}") }, big,
                            shape = Round(topStart = 8.dp, bottomStart = 8.dp, topEnd = 32.dp, bottomEnd = 32.dp)) {
                            Icon(Sym.Share.outline, null, Modifier.size(24.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(tr("Share"), fontSize = 19.sp)
                        }
                    }
                    if (next.isNotEmpty()) Text(tr("Up next"), fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                }
            }
            items(next, key = { "n" + it.id }) { n -> SimpleCard(app, n, app.playback.queue) }
        }
    }
}
