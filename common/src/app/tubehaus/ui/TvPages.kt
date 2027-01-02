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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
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

// Channels have their own row. Apply Hide Shorts to the grid, including later pages.
internal fun tvSearchGridItems(results: List<Item>, noShorts: Boolean): List<Item> =
    results.filter { it !is Channel && !(noShorts && it is Video && it.short) }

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
    val firstWord = remember { FocusRequester() }
    val words = rememberLazyListState()
    fun firstShown() = sugg.isNotEmpty() && words.layoutInfo.visibleItemsInfo.firstOrNull()?.index == 0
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
    // the keyboard's Search: it closes, and the suggestions stay above the results, the remote on them. Fire TV's
    // keyboard covers that row while it is open, so they could never be picked (#685)
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    fun typed() {
        asked = q.trim()
        keyboard?.hide()
        // the first of them, not the one that happens to lie under the middle of the box
        if (firstShown() && runCatching { firstWord.requestFocus() }.isSuccess) return
        if (sugg.isNotEmpty()) focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
    }
    val chans = results.filterIsInstance<Channel>()
    val videos = tvSearchGridItems(results, app.noShorts)
    val boxSrc = remember { MutableInteractionSource() }
    val boxOn by boxSrc.collectIsFocusedAsState()
    Box(Modifier.fillMaxSize()) {
    ItemGrid(
        videos, app, loading = loading,
        onEnd = next?.let { tok -> suspend { runCatching { YouTube.searchMore(tok) }.getOrNull()?.let { p -> results = results + p.items; next = p.next }; Unit } },
        header = {
            Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
                // one rounded search bar: the sign, the words (the TV's keyboard or voice types into it)
                Row(
                    Modifier.fillMaxWidth(0.7f).height(68.dp).clip(Round(34.dp))
                        .background(if (boxOn) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Sym.Search.outline, null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(start = 16.dp), contentAlignment = Alignment.CenterStart) {
                        if (q.isEmpty()) Text(tr("Search YouTube"), fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        BasicTextField(
                            q, { q = it }, Modifier.fillMaxWidth().focusRequester(box)
                                .focusProperties { if (firstShown()) down = firstWord }.tvField(), singleLine = true,
                            interactionSource = boxSrc,
                            textStyle = MaterialTheme.typography.headlineSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { typed() }),
                        )
                    }
                }
                if (sugg.isNotEmpty()) TvPinned {
                    LazyRow(state = words, horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
                        itemsIndexed(sugg) { i, s -> TvWordPill(s, modifier = if (i == 0) Modifier.focusRequester(firstWord) else Modifier) { go(s) } }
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
    // Fire TV's keyboard lies over the box and the row under it: while typing, the same words in sight at the bottom.
    // Only to read; the keyboard's Next puts the remote on the row above (#685)
    if (app.platform.keyboardOnTop && boxOn && sugg.isNotEmpty()) Row(
        Modifier.align(Alignment.BottomStart).fillMaxWidth().background(MaterialTheme.colorScheme.background.copy(alpha = 0.92f))
            .clipToBounds().padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (s in sugg) Text(s, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.clip(Round(22.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 20.dp, vertical = 10.dp))
    }
    }
}

/** a word to pick on a TV page: grey, white when the remote is on it; [strong] is the page's main action, in colour */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvWordPill(label: String, icon: ImageVector? = null, strong: Boolean = false, shape: androidx.compose.ui.graphics.Shape? = null,
                        height: Dp = 44.dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val bg = when { focused -> Color.White; strong -> MaterialTheme.colorScheme.primary; else -> MaterialTheme.colorScheme.surfaceVariant }
    val fg = when { focused -> Color.Black; strong -> MaterialTheme.colorScheme.onPrimary; else -> MaterialTheme.colorScheme.onSurface }
    val sh = shape ?: Round(height / 2)
    Row(
        modifier.height(height).clip(sh).background(bg)
            .combinedClickable(src, indication = null, onClick = onClick).padding(horizontal = if (icon != null) 22.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, Modifier.size(height * 0.45f), tint = fg); Spacer(Modifier.width(10.dp)) }
        Text(label, fontSize = if (height > 48.dp) 18.sp else 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, color = fg)
    }
}

/** Play all and Shuffle as one joined pair: rounded on the outside, small corners where they meet */
@Composable
private fun TvPlayPair(onPlay: () -> Unit, onShuffle: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TvWordPill(tr("Play all"), Sym.PlayArrow.fill, strong = true, height = 56.dp,
            shape = Round(topStart = 28.dp, bottomStart = 28.dp, topEnd = 8.dp, bottomEnd = 8.dp), onClick = onPlay)
        TvWordPill(tr("Shuffle"), Sym.Shuffle.outline, height = 56.dp,
            shape = Round(topStart = 8.dp, bottomStart = 8.dp, topEnd = 28.dp, bottomEnd = 28.dp), onClick = onShuffle)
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
    val calm = app.store.settings.value.calm
    ItemGrid(
        items.filter { it is Video }, app,
        onEnd = next?.let { tok -> suspend { runCatching { YouTube.browseMore(tok) }.getOrNull()?.let { m -> items = items + m.items; next = m.next }; Unit } },
        header = {
            Column(Modifier.fillMaxWidth()) {
                // the banner, inset and rounded, fading into the page at the bottom
                if (p.banner.isNotEmpty()) Box(Modifier.fillMaxWidth().aspectRatio(6.2f).clip(Round(24.dp))) {
                    AsyncImage(p.banner, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                        0.5f to Color.Transparent, 1f to MaterialTheme.colorScheme.background.copy(alpha = 0.55f))))
                }
                Row(Modifier.padding(top = 22.dp, bottom = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(p.avatar, 104)
                    Column(Modifier.padding(start = 24.dp).weight(1f, fill = false)) {
                        Text(p.name.ifEmpty { name }, fontSize = 34.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOf(p.handle, if (calm) "" else p.subsText, p.videoCountText).filter { it.isNotEmpty() }.joinToString("   ·   "),
                            fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                    }
                    Spacer(Modifier.width(32.dp))
                    TvWordPill(if (subbed) tr("Subscribed") else tr("Subscribe"), if (subbed) Sym.Check.outline else Sym.Add.outline,
                        strong = !subbed, height = 56.dp) { app.store.subscribe(id, p.name, p.avatar, !subbed) }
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
            // the first video's picture as the cover, large, beside the title, who made it and the two buttons
            Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                if (videos.isNotEmpty()) Box(Modifier.width(400.dp).aspectRatio(16f / 9f).clip(Round(24.dp))) {
                    Thumb(videos[0], app, Modifier.fillMaxSize(), rounded = 24)
                }
                Column(Modifier.padding(start = if (videos.isNotEmpty()) 32.dp else 0.dp).weight(1f)) {
                    Text(p.title.ifEmpty { title }, fontSize = 34.sp, fontWeight = FontWeight.Bold, lineHeight = 40.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOf(p.author, p.countText).filter { it.isNotEmpty() }.joinToString("   ·   "),
                        fontSize = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, bottom = 22.dp))
                    if (videos.isNotEmpty()) TvPlayPair(
                        onPlay = { app.watch(videos[0], videos.drop(1), title = p.title) },
                        onShuffle = { val s = videos.shuffled(); app.watch(s[0], s.drop(1), title = p.title) },
                    )
                }
            }
        },
    )
}
