package app.tubehaus.ui

import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import app.tubehaus.rec.Learn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.SearchOptions
import app.tubehaus.engine.SearchRefine
import app.tubehaus.engine.Sys
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.FlowRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** a search as it was left: Back from a result comes to it again, not to a fresh search */
internal class SearchMemo(val query: String, val filter: SearchOptions, val refine: SearchRefine, val pager: Pager<app.tubehaus.engine.Item>,
                          val index: Int, val offset: Int, val run: Int = 0)

@Composable
fun SearchScreen(app: AppState, initial: String) {
    // the same search as the one left (Back from a result): its filters, results and place come back
    val memo = remember { app.searchMemos[initial]?.takeIf { initial.isNotEmpty() } }
    // this page's own search: the same words searched again here start fresh
    var myRun by remember { mutableStateOf(memo?.run ?: app.searchRun) }
    var text by remember { mutableStateOf(initial) }
    var query by remember { mutableStateOf(initial) }
    LaunchedEffect(app.searchAgain) { app.searchAgain?.let { (q, r) -> if (r > myRun && (q == query || query.isEmpty())) { query = q; text = q; myRun = r } } }
    var filter by remember { mutableStateOf(memo?.filter ?: SearchOptions()) }
    var refine by remember { mutableStateOf(memo?.refine ?: SearchRefine()) }
    var filters by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    val focus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope { Quiet }
    // read as state, so switching list/grid or moving the box redraws at once
    val prefs by app.store.settings.state.collectAsState()

    fun submit(q: String) {
        val t = q.trim()
        if (t.isEmpty()) return
        suggestions = emptyList()
        // the box lets go of the keyboard before this screen is replaced: on the iPhone and iPad the keyboard
        // otherwise stays tied to the old box, and nothing typed from the second search on arrived
        keyboard?.hide()
        focusManager.clearFocus(force = true)
        // a pasted link opens what it points to
        if (t.startsWith("http") || t.startsWith("@") || t.contains("youtu")) {
            scope.launch {
                val r = runCatching { YouTube.resolve(t) }.getOrNull()
                when (r?.first) {
                    "video" -> app.watch(Video(r.second, ""))
                    "playlist" -> app.go(Screen.Playlist(r.second))
                    "channel" -> app.go(Screen.Channel(r.second))
                    else -> { query = t }
                }
            }
            return
        }
        app.searchRun++
        // searched now: fresh results, not ones left from the same words before
        if (t != query) app.searchMemos.remove(t)
        if (query.isNotEmpty() && t != query) {
            // other words: a page of their own, this one waits under it for Back
            text = query
            app.go(Screen.Search(t))
        } else {
            query = t
            myRun = app.searchRun
            app.stack[app.stack.size - 1] = Screen.Search(t)
        }
        // what you search for is a light signal for Home (not with history off)
        if (!app.store.noHistory) Learn.searched(app.store, t)
        if (!app.store.noHistory) app.store.settings.update { s ->
            s.copy(recentSearches = (listOf(t) + s.recentSearches.filter { !it.equals(t, true) }).take(30))
        }
    }

    fun forget(q: String) = app.store.settings.update { s -> s.copy(recentSearches = s.recentSearches - q) }

    LaunchedEffect(text) {
        if (text == query || text.isBlank()) { suggestions = emptyList(); return@LaunchedEffect }
        delay(200)
        suggestions = runCatching { YouTube.suggestions(text) }.getOrDefault(emptyList())
    }
    LaunchedEffect(Unit) { if (initial.isEmpty()) runCatching { focus.requestFocus() } }

    @Composable
    fun SearchBox(modifier: Modifier = Modifier) {
        Row(modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { app.back() }) { Icon(Sym.ArrowBack.fill, tr("Back")) }
            // a round, filled field (Material 3's search bar), not a boxed outline
            // empty, the hint takes turns with what you looked for lately, each sliding up in place of the last
            val past = app.store.settings.value.recentSearches.take(4)
            var turn by remember { mutableStateOf(0) }
            LaunchedEffect(past.size, text.isEmpty()) {
                while (text.isEmpty() && past.isNotEmpty()) { kotlinx.coroutines.delay(3200); turn = (turn + 1) % (past.size + 1) }
            }
            val hint = if (turn == 0 || turn > past.size) tr("Search YouTube") else "\u201C" + past[turn - 1] + "\u201D"
            SearchField(text, { text = it; if (it.isEmpty()) runCatching { focus.requestFocus() } }, hint,
                Modifier.weight(1f).padding(end = 8.dp).focusRequester(focus), onSearch = { submit(text) })
        }
    }

    val bottom = prefs.searchAtBottom && app.platform.touch
    Column(Modifier.fillMaxSize()) {
        // a computer types into the top bar's box (DeskSearchBox); this page shows what it found
        if (!bottom && !app.desk) SearchBox()
        // the suggestions or the results; with the box at the bottom it sits under them
        Column(Modifier.weight(1f).fillMaxWidth()) {
        // recent searches: all of them in an empty box, the ones that match above the suggestions while typing
        val recent = prefs.recentSearches.filter { text.isBlank() || (it.startsWith(text.trim(), true) && !it.equals(text.trim(), true)) }
            .take(if (text.isBlank()) 30 else 3)
        val typing = text.isNotBlank() && text != query
        if (suggestions.isNotEmpty() || (recent.isNotEmpty() && (text.isBlank() || typing))) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (text.isBlank()) item {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Recent searches"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { app.store.settings.update { it.copy(recentSearches = emptyList()) } }) { Text(tr("Clear all")) }
                    }
                }
                items(recent, key = { "r$it" }) { s ->
                    // a removed search slides out and the rest close up; new suggestions settle into place as you type
                    Row(Modifier.animateItem().fillMaxWidth().clickable { text = s; submit(s) }.padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        WordIcon(Sym.History)
                        Text(s, Modifier.weight(1f).padding(start = 14.dp, top = 12.dp, bottom = 12.dp), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { forget(s) }) { Icon(Sym.Close.outline, tr("Remove")) }
                    }
                }
                items(suggestions.filter { s -> recent.none { it.equals(s, true) } }, key = { "s$it" }) { s ->
                    Row(Modifier.animateItem().fillMaxWidth().clickable { text = s; submit(s) }.padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        WordIcon(Sym.Search)
                        // the words typed so far plain, the rest in bold: what the suggestion adds stands out
                        val typed = text.trim()
                        val shown = if (typed.isNotEmpty() && s.startsWith(typed, true)) buildAnnotatedString {
                            append(s.substring(0, typed.length))
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(s.substring(typed.length)) }
                        } else AnnotatedString(s)
                        Text(shown, Modifier.weight(1f).padding(start = 14.dp, top = 12.dp, bottom = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // put the words in the box to add more, without searching yet
                        IconButton(onClick = { text = "$s " }) {
                            Icon(Sym.ArrowBack.outline, tr("Edit"), Modifier.rotate(45f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            return@Column
        }
        if (query.isEmpty()) return@Column
        val compact = LocalCompact.current
        val grid = prefs.searchGrid
        Row(verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // the kind of result, then the rest of YouTube's filters in a panel
                item {
                    val n = filter.count + refine.count
                    Chip(n > 0, onClick = { filters = true }, label = tr("Filters") + if (n > 0) " ($n)" else "")
                }
                // "Ask": where the first videos found say the words searched for (their captions)
                item { Chip(false, onClick = { asking = true }, label = tr("Ask"), icon = Sym.Comment.outline) }
                // Shorts: YouTube's own type for them (9), not "under 4 minutes"; not offered with Shorts hidden
                val kinds = listOfNotNull(0 to "All", 1 to "Videos", if (app.noShorts) null else 9 to "Shorts", 2 to "Channels", 3 to "Playlists", 4 to "Movies")
                items(kinds) { (t, label) ->
                    Chip(filter.type == t, onClick = { filter = filter.copy(type = t) }, label = tr(label))
                }
            }
            // phones always show one card per row; wider screens can pick a list or a grid
            if (!compact && !app.platform.tv) IconButton(onClick = { app.store.settings.update { it.copy(searchGrid = !grid) } }) {
                if (grid) Icon(Sym.ViewList.outline, tr("Show as a list"))
                else Icon(Sym.GridView.outline, tr("Show as a grid"))
            }
        }
        if (filters) SearchFilters(filter, { filter = it }, refine, { refine = it }) { filters = false }
        val run = myRun
        val pager = remember(query, filter, run) {
            memo?.pager?.takeIf { memo.query == query && memo.filter == filter && memo.run == run } ?: Pager({ YouTube.search(query, filter) }, { YouTube.searchMore(it) })
        }
        LaunchedEffect(pager) { if (!pager.started) pager.load() }
        val gridState = remember(pager) {
            if (pager === memo?.pager) gridState(memo.index, memo.offset) else gridState()
        }
        // kept as it scrolls, not only when the page goes: when opening a result rebuilds this page in the same frame
        // (a phone's watch sheet coming up), the new page reads the memo before the old one is gone, and the
        // results loaded again from the top (KK, Discord)
        val keep by androidx.compose.runtime.rememberUpdatedState(Triple(query, filter, refine))
        fun memo() { val (q, f, r) = keep; if (q.isNotEmpty()) app.searchMemos[q] = SearchMemo(q, f, r, pager, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset, run) }
        LaunchedEffect(pager) {
            androidx.compose.runtime.snapshotFlow { Triple(gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset, keep) }.collect { memo() }
        }
        androidx.compose.runtime.DisposableEffect(pager) { onDispose { memo() } }
        // channels hidden with "Don't recommend this channel" stay out of the results too
        val hidden = app.store.taste.state.collectAsState().value.hiddenChannels.toSet()
        val loaded = pager.items.filter {
            !(app.noShorts && it is Video && it.short) && !(it is Video && it.channelId in hidden) &&
                !(it is app.tubehaus.engine.Channel && it.id in hidden)
        }
        // refined: only within what is loaded, so more is loaded on request, not on reaching the end
        val refined = if (refine.active) refine.apply(loaded, Sys.nowMs() / 1000) else loaded
        // "All": YouTube sends a shelf of Shorts with each page (about half of it); as on its site they go in one row,
        // after the first results, and the list stays the videos you searched for
        val shelfShorts = if (filter.type == 0 && !refine.active) refined.filter { it is Video && it.short }.map { it as Video } else emptyList()
        // YouTube's own suggestion shelves ("People also watched"...) apart from the results, under their titles, or
        // left out (#409); what YouTube doesn't mark as such stays where it was
        val suggested = refined.filter { it is Video && it.section.isNotEmpty() && !it.short }.map { it as Video }
        val hideSuggested = prefs.searchHideSuggested
        val shown = refined.filter { !(shelfShorts.isNotEmpty() && it is Video && it.short) && !(it is Video && it.section.isNotEmpty() && !it.short) }
        val shelfOn = shelfShorts.isNotEmpty() || suggested.isNotEmpty()
        if (asking) AskSheet(app, query, loaded) { asking = false }
        when {
            pager.items.isEmpty() && pager.loading -> Skeleton(rows = !compact && !grid && !app.platform.tv, wide = true)
            pager.items.isEmpty() && pager.error != null -> Problem(pager.error!!) { scope.launch { pager.load() } }
            pager.items.isEmpty() && pager.started -> Empty(tr("No results"))
            else -> ItemGrid(
                shown, app,
                state = gridState,
                shelf = if (!shelfOn) null else ({
                    Column {
                        if (shelfShorts.isNotEmpty()) SearchShorts(app, shelfShorts)
                        if (suggested.isNotEmpty()) SearchSuggested(app, suggested, hideSuggested) { h -> app.store.settings.update { it.copy(searchHideSuggested = h) } }
                    }
                }),
                shelfAt = if (shown.isEmpty()) 0 else 4,
                loading = pager.loading, onEnd = if (refine.active) null else ({ pager.loadMore() }),
                rows = !compact && !grid && !app.platform.tv, wideRows = true,
                header = if (!refine.active) null else ({
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        val videos = loaded.count { it is Video }
                        Text(if (shown.isEmpty()) tr("No matching videos in the loaded results")
                            else tr("{m} of {n} loaded videos match. This order and view range only apply to the results loaded so far.")
                                .replace("{n}", "$videos").replace("{m}", "${shown.size}"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (pager.next != null) TextButton(onClick = { scope.launch { pager.loadMore() } }, enabled = !pager.loading) { Text(tr("Load more results")) }
                        else Text(tr("No more results to load."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }),
            )
        }
        }
        if (bottom) SearchBox(Modifier.imePadding())
    }
}

/**
 * YouTube's Filters panel: upload date, length, features and the order of the results; and what
 * YouTube doesn't offer, done here on the loaded results: fewest views, oldest first, a view range.
 */
@Composable
private fun SearchFilters(o: SearchOptions, set: (SearchOptions) -> Unit, r: SearchRefine, setR: (SearchRefine) -> Unit, close: () -> Unit) {
    Sheet(onDismissRequest = close, title = tr("Filters")) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            @Composable
            fun group(title: String, options: List<Pair<Int, String>>, now: Int, pick: (Int) -> Unit) {
                Text(tr(title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((v, label) in options) FilterChip(now == v, onClick = { pick(v) }, label = { Text(tr(label)) })
                }
            }
            group("Upload date", listOf(0 to "Any time", 1 to "Last hour", 2 to "Today", 3 to "This week", 4 to "This month", 5 to "This year"), o.date) { set(o.copy(date = it)) }
            group("Duration", listOf(0 to "Any length", 1 to "Under 4 minutes", 3 to "4 - 20 minutes", 2 to "Over 20 minutes"), o.duration) { set(o.copy(duration = it)) }
            group("Features", listOf(0 to "Any", 1 to "Live", 4 to "HD", 5 to "Captions", 14 to "4K"), if (o.live) 1 else o.feature) { set(o.copy(live = it == 1, feature = if (it > 1) it else 0)) }
            // the last two are done here: a "most viewed" list turned around would never reach the little-watched videos,
            // so YouTube is asked by relevance
            group("Sort by", listOf(0 to "Relevance", 2 to "Upload date", 3 to "View count", 1 to "Rating", 11 to "Fewest views", 12 to "Oldest first"),
                if (r.sort != 0) 10 + r.sort else o.sort) {
                if (it > 10) { setR(r.copy(sort = it - 10)); set(o.copy(sort = 0)) } else { setR(r.copy(sort = 0)); set(o.copy(sort = it)) }
            }
            Text(tr("View count range"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                @Composable
                fun limit(label: String, now: Long?, pick: (Long?) -> Unit, m: Modifier) {
                    var t by remember(now == null) { mutableStateOf(now?.toString() ?: "") }
                    OutlinedTextField(t, { x -> t = x.filter { it.isDigit() }.take(15); pick(t.toLongOrNull()) }, m,
                        label = { Text(tr(label)) }, placeholder = { Text(tr("No limit")) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                limit("Minimum views", r.minViews, { setR(r.copy(minViews = it)) }, Modifier.weight(1f))
                limit("Maximum views", r.maxViews, { setR(r.copy(maxViews = it)) }, Modifier.weight(1f))
            }
            if (r.minViews != null && r.maxViews != null && r.maxViews < r.minViews)
                Text(tr("Maximum views must be at least the minimum"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { set(SearchOptions(type = o.type)); setR(SearchRefine()) }) { Text(tr("Reset")) }
                TextButton(onClick = close) { Text(tr("Done")) }
            }
        }
    }
}

/** the Shorts among the results, standing up in one row (one opens in the Shorts player) */
/**
 * YouTube's own suggestions sent with a search (#409), each shelf under the title YouTube gave it and said to be
 * from YouTube, in a row of their own; or, hidden, one line saying so with the way to show them again.
 */
@Composable
private fun SearchSuggested(app: AppState, list: List<Video>, hidden: Boolean, setHidden: (Boolean) -> Unit) {
    val edge = if (LocalCompact.current) 12.dp else 24.dp
    val c = MaterialTheme.colorScheme
    if (hidden) {
        Row(Modifier.fillMaxWidth().padding(start = edge, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("{n} suggestions from YouTube hidden").replace("{n}", "${list.size}"), Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            TextButton(onClick = { setHidden(false) }) { Text(tr("Show")) }
        }
        return
    }
    for ((title, vs) in list.groupBy { it.section }) Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = edge, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tr("Suggested by YouTube, not results for your words"), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            TextButton(onClick = { setHidden(true) }) { Text(tr("Hide")) }
        }
        LazyRow(Modifier.padding(top = 8.dp), contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(vs, key = { "s:" + it.id }) { v -> androidx.compose.foundation.layout.Box(Modifier.width(if (LocalCompact.current) 240.dp else 280.dp)) { VideoCard(v, app) } }
        }
    }
}

@Composable
private fun SearchShorts(app: AppState, list: List<Video>) {
    val edge = if (LocalCompact.current) 12.dp else 24.dp
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("Shorts", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = edge, bottom = 10.dp))
        LazyRow(contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(list, key = { it.id }) { v ->
                val shape = Round(14.dp)
                androidx.compose.foundation.layout.Box(
                    Modifier.arrive(v.id, list.indexOf(v), Arrivals.of("search-shorts")).width(if (LocalCompact.current) 140.dp else 170.dp).aspectRatio(9f / 16f).clip(shape).clickable { app.watch(v) },
                ) {
                    Img(v.thumb, Modifier.fillMaxSize())
                    androidx.compose.foundation.layout.Box(Modifier.matchParentSize().background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(0.55f to androidx.compose.ui.graphics.Color.Transparent, 1f to androidx.compose.ui.graphics.Color(0xD9000000))))
                    Text(v.title, color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 3,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.BottomStart).padding(10.dp))
                }
            }
        }
    }
}

/** a suggestion's icon in a soft circle */
@Composable
private fun WordIcon(icon: Symbol) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Icon(icon.outline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
