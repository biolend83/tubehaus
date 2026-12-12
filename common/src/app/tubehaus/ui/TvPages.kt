package app.tubehaus.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Item
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay

/**
 * Search on a TV: a large box (the TV's own keyboard or voice types into it), what YouTube suggests as a
 * row of words to pick with the remote, then channels as circles and the videos as a grid of large cards.
 */
@Composable
fun TvSearch(app: AppState, start: String) {
    var q by remember { mutableStateOf(start) }
    var asked by remember { mutableStateOf(start) }
    var sugg by remember { mutableStateOf<List<String>>(emptyList()) }
    var results by remember { mutableStateOf<List<Item>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val box = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (start.isEmpty()) runCatching { box.requestFocus() } }
    LaunchedEffect(q) {
        if (q.isBlank() || q == asked) { sugg = emptyList(); return@LaunchedEffect }
        delay(250)
        sugg = runCatching { YouTube.suggestions(q) }.getOrDefault(emptyList()).take(8)
    }
    LaunchedEffect(asked) {
        if (asked.isBlank()) return@LaunchedEffect
        loading = true; results = emptyList(); next = null
        try { val p = YouTube.search(asked); results = p.items; next = p.next } catch (_: Exception) {} finally { loading = false }
    }
    fun go(t: String) { q = t; asked = t.trim(); sugg = emptyList() }
    val chans = results.filterIsInstance<Channel>()
    val videos = results.filter { it !is Channel }
    ItemGrid(
        videos, app, loading = loading,
        onEnd = next?.let { tok -> suspend { runCatching { YouTube.searchMore(tok) }.getOrNull()?.let { p -> results = results + p.items; next = p.next }; Unit } },
        header = {
            Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
                OutlinedTextField(
                    q, { q = it }, Modifier.fillMaxWidth(0.7f).focusRequester(box), singleLine = true,
                    textStyle = MaterialTheme.typography.headlineSmall,
                    placeholder = { Text(tr("Search YouTube"), fontSize = 22.sp) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { go(q) }),
                )
                if (sugg.isNotEmpty()) TvPinned {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
                        items(sugg) { s -> TvWordPill(s) { go(s) } }
                    }
                }
                if (chans.isNotEmpty()) TvPinned {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 14.dp, horizontal = 4.dp)) {
                        items(chans, key = { it.id }) { c -> TvChannelBubble(c.name, c.avatar) { app.go(Screen.Channel(c.id, c.name)) } }
                    }
                }
                if (asked.isEmpty()) Text(tr("Type or say what you want to watch."), fontSize = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 24.dp))
            }
        },
    )
}

/** a word to pick on a TV page: grey, white when the remote is on it */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvWordPill(label: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Box(
        Modifier.height(44.dp).clip(Round(22.dp)).background(if (focused) Color.White else MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(src, indication = null, onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            color = if (focused) Color.Black else MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * A channel on a TV: its banner across the top with the picture, name, subscribers and Subscribe,
 * then its videos as a grid of large cards that loads more toward the end.
 */
@Composable
fun TvChannel(app: AppState, id: String, name: String) {
    var page by remember { mutableStateOf<app.tubehaus.engine.ChannelPage?>(null) }
    var items by remember { mutableStateOf<List<Item>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    val lib by app.store.lib.state.collectAsState()
    LaunchedEffect(id) {
        try { val p = YouTube.channel(id); page = p; items = p.items.items; next = p.items.next } catch (_: Exception) { failed = true }
    }
    val p = page
    if (p == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) Text(tr("Couldn't load this channel."), fontSize = 18.sp) else CircularProgressIndicator()
        }
        return
    }
    val subbed = id in lib.subs
    ItemGrid(
        items.filter { it is Video }, app,
        onEnd = next?.let { tok -> suspend { runCatching { YouTube.browseMore(tok) }.getOrNull()?.let { m -> items = items + m.items; next = m.next }; Unit } },
        header = {
            Column(Modifier.fillMaxWidth()) {
                if (p.banner.isNotEmpty()) AsyncImage(p.banner, null, Modifier.fillMaxWidth().height(150.dp).clip(Round(16.dp)), contentScale = ContentScale.Crop)
                Row(Modifier.padding(top = 18.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(p.avatar, 88)
                    Column(Modifier.padding(start = 20.dp).weight(1f, fill = false)) {
                        Text(p.name.ifEmpty { name }, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOf(p.handle, p.subsText, p.videoCountText).filter { it.isNotEmpty() }.joinToString(" · "),
                            fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                    Spacer(Modifier.width(28.dp))
                    TvWordPill(if (subbed) tr("Subscribed") else tr("Subscribe")) { app.store.subscribe(id, p.name, p.avatar, !subbed) }
                }
            }
        },
    )
}

/** A playlist on a TV: its title, who made it and how many, "Play all", and its videos as a grid */
@Composable
fun TvPlaylist(app: AppState, id: String, title: String, seed: String) {
    var page by remember { mutableStateOf<app.tubehaus.engine.PlaylistPage?>(null) }
    var items by remember { mutableStateOf<List<Item>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        try { val p = YouTube.playlist(id, seed); page = p; items = p.items.items; next = p.items.next } catch (_: Exception) { failed = true }
    }
    val p = page
    if (p == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) Text(tr("Couldn't load this playlist."), fontSize = 18.sp) else CircularProgressIndicator()
        }
        return
    }
    val videos = items.filterIsInstance<Video>()
    ItemGrid(
        videos, app,
        onEnd = next?.let { tok -> suspend { runCatching { YouTube.browseMore(tok) }.getOrNull()?.let { m -> items = items + m.items; next = m.next }; Unit } },
        header = {
            Column(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 16.dp)) {
                Text(p.title.ifEmpty { title }, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOf(p.author, p.countText).filter { it.isNotEmpty() }.joinToString(" · "),
                    fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                if (videos.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvWordPill(tr("Play all")) { app.watch(videos[0], videos.drop(1), title = p.title) }
                    TvWordPill(tr("Shuffle")) { val s = videos.shuffled(); app.watch(s[0], s.drop(1), title = p.title) }
                }
            }
        },
    )
}
