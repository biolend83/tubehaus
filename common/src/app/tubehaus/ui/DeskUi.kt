package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.rec.Learn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The computer's own pieces, laid out as YouTube's website rather than its phone app: the guide down the
 * left with names beside the icons and your channels in it, a search box in the top bar you type into
 * (its suggestions drop down under it), and Shorts in one row across the page.
 */

/** a computer with a mouse: not a touch screen, not a TV */
val AppState.desk: Boolean get() = !platform.touch && !platform.tv

/** the window is wide enough for the guide with its names (YouTube's website opens it from 1312 px) */
val GUIDE_MIN_WIDTH = 1100.dp
val GUIDE_WIDTH = 232.dp

/**
 * Searches for [q] as the search page does: a pasted link opens what it points to, the words go to the
 * recent searches, and the search page shows the results (the open one is replaced, not stacked).
 */
fun AppState.searchFor(q: String, scope: CoroutineScope) {
    val t = q.trim()
    if (t.isEmpty()) return
    if (t.startsWith("http") || t.startsWith("@") || t.contains("youtu")) {
        scope.launch {
            val r = runCatching { YouTube.resolve(t) }.getOrNull()
            when (r?.first) {
                "video" -> watch(Video(r.second, ""))
                "playlist" -> go(Screen.Playlist(r.second))
                "channel" -> go(Screen.Channel(r.second))
                else -> openSearch(t)
            }
        }
        return
    }
    if (!store.noHistory) {
        Learn.searched(store, t)
        store.settings.update { s -> s.copy(recentSearches = (listOf(t) + s.recentSearches.filter { !it.equals(t, true) }).take(30)) }
    }
    openSearch(t)
}

private fun AppState.openSearch(t: String) {
    searchRun++
    val cur = current
    if (!(cur is Screen.Search && cur.query == t)) searchMemos.remove(t)
    // other words than the page shows: a page of their own, so Back returns to the last results
    if (cur is Screen.Search && (cur.query.isEmpty() || cur.query == t)) { searchAgain = t to searchRun; stack[stack.size - 1] = Screen.Search(t) }
    else go(Screen.Search(t))
}

/**
 * The top bar's search box: typed into where it is, as on YouTube's website. Suggestions and your recent
 * searches drop down under it; Enter or the button searches; on the search page it shows what was searched.
 */
@Composable
fun DeskSearchBox(app: AppState, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val scope = rememberQuietScope()
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    // the search the open page came from: a video opened from the results keeps it in the box (the × clears it)
    val shownQuery = (app.stack.lastOrNull { it is Screen.Search } as? Screen.Search)?.query ?: ""
    val person = app.store.people.state.collectAsState().value.current
    var text by remember(shownQuery, person) { mutableStateOf(shownQuery) }
    var focused by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var picked by remember { mutableStateOf(-1) }
    val recent = app.store.settings.state.collectAsState().value.recentSearches
    LaunchedEffect(text, focused) {
        picked = -1
        if (!focused || text.isBlank()) { suggestions = emptyList(); return@LaunchedEffect }
        delay(160)
        suggestions = runCatching { YouTube.suggestions(text) }.getOrDefault(emptyList())
    }
    // the search page opened empty (Ctrl+K, "/" or a click): the box takes the typing
    LaunchedEffect(app.current) { if (app.current == Screen.Search()) runCatching { focus.requestFocus() } }
    val rows = remember(text, suggestions, recent) {
        val r = recent.filter { text.isBlank() || (it.startsWith(text.trim(), true) && !it.equals(text.trim(), true)) }.take(if (text.isBlank()) 12 else 3)
        r.map { it to true } + suggestions.filter { s -> r.none { it.equals(s, true) } }.take(12).map { it to false }
    }
    fun submit(q: String) {
        if (q.isBlank()) return
        text = q
        open = false
        focusManager.clearFocus(force = true)
        app.searchFor(q, scope)
    }
    Box(modifier) {
        Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                // the outline drawn as one smooth line: border() cuts a half-round shape out with a clip, whose edge
                // isn't smoothed, so the round end came out in steps and gaps
                Modifier.weight(1f).fillMaxHeight()
                    .let { m -> val line = if (focused) c.primary else c.outlineVariant; m.drawBehind {
                        val w = 1.dp.toPx(); val r = size.height / 2 - w / 2
                        val p = androidx.compose.ui.graphics.Path().apply {
                            addRoundRect(androidx.compose.ui.geometry.RoundRect(w / 2, w / 2, size.width - w / 2, size.height - w / 2,
                                topLeftCornerRadius = androidx.compose.ui.geometry.CornerRadius(r), bottomLeftCornerRadius = androidx.compose.ui.geometry.CornerRadius(r)))
                        }
                        drawPath(p, line, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
                    } }
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (focused) Icon(Sym.Search.outline, null, Modifier.padding(end = 10.dp).size(20.dp), tint = c.onSurfaceVariant)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) Text(tr("Search"), color = c.onSurfaceVariant, maxLines = 1, fontSize = 16.sp)
                    BasicTextField(
                        text, { text = it; open = true },
                        Modifier.fillMaxWidth().focusRequester(focus)
                            .onFocusChanged { focused = it.isFocused; if (it.isFocused) open = true }
                            .onPreviewKeyEvent { e ->
                                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (e.key) {
                                    Key.DirectionDown -> { if (rows.isNotEmpty()) { open = true; picked = (picked + 1) % rows.size }; true }
                                    Key.DirectionUp -> { if (rows.isNotEmpty()) picked = if (picked <= 0) rows.size - 1 else picked - 1; true }
                                    Key.Enter, Key.NumPadEnter -> { submit(rows.getOrNull(picked)?.first ?: text); true }
                                    Key.Escape -> { if (open && rows.isNotEmpty()) open = false else focusManager.clearFocus(force = true); true }
                                    else -> false
                                }
                            },
                        singleLine = true,
                        textStyle = TextStyle(color = c.onSurface, fontSize = 16.sp),
                        cursorBrush = SolidColor(c.onSurface),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submit(text) }),
                    )
                }
                if (text.isNotEmpty()) IconButton(onClick = { text = ""; runCatching { focus.requestFocus() } }, modifier = Modifier.size(32.dp)) {
                    Icon(Sym.Close.outline, tr("Clear"), Modifier.size(20.dp))
                }
            }
            Box(
                Modifier.width(64.dp).fillMaxHeight()
                    // the shape drawn by the background (smooth); the clip only bounds the click's ripple
                    .background(c.surfaceContainerHigh, Round(topEnd = 20.dp, bottomEnd = 20.dp))
                    .clip(Round(topEnd = 20.dp, bottomEnd = 20.dp))
                    .clickable { if (text.isBlank()) runCatching { focus.requestFocus() } else submit(text) },
                contentAlignment = Alignment.Center,
            ) { Icon(Sym.Search.outline, tr("Search"), Modifier.size(22.dp)) }
        }
        if (open && focused && rows.isNotEmpty()) {
            Popup(offset = androidx.compose.ui.unit.IntOffset(0, with(androidx.compose.ui.platform.LocalDensity.current) { 44.dp.roundToPx() }),
                onDismissRequest = { open = false }, properties = PopupProperties(focusable = false)) {
                Column(
                    Modifier.widthIn(min = 360.dp, max = 640.dp).clip(Round(12.dp))
                        .background(c.surfaceContainer).border(1.dp, c.outlineVariant, Round(12.dp))
                        .padding(vertical = 8.dp),
                ) {
                    rows.forEachIndexed { i, (s, isRecent) ->
                        Row(
                            Modifier.fillMaxWidth().background(if (i == picked) c.onSurface.copy(alpha = 0.08f) else c.surfaceContainer)
                                .clickable { submit(s) }.padding(start = 16.dp, end = 8.dp).height(34.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(if (isRecent) Sym.History.outline else Sym.Search.outline, null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
                            Text(s, Modifier.weight(1f).padding(start = 14.dp), fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isRecent) Text(tr("Remove"), color = c.primary, fontSize = 12.sp,
                                modifier = Modifier.clip(Round(6.dp)).clickable {
                                    app.store.settings.update { st -> st.copy(recentSearches = st.recentSearches - s) }
                                }.padding(horizontal = 6.dp, vertical = 4.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * The guide: YouTube's website's menu down the left, the names beside the icons. The main pages, then
 * yours (history, watch later, likes, downloads), then the channels you follow, then the settings.
 */
@Composable
internal fun DeskGuide(app: AppState, cur: Screen, root: Screen?, main: List<Tab>, modifier: Modifier = Modifier) {
    val lib by app.store.lib.state.collectAsState()
    val set by app.store.settings.state.collectAsState()
    val c = MaterialTheme.colorScheme
    var allSubs by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    Column(modifier.width(GUIDE_WIDTH).fillMaxHeight().let { if (!app.platform.touch) it.scrollBar(scroll) else it }.verticalScroll(scroll).padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp)) {
        // the library is "Your page" below, as on YouTube's website
        for (t in main.filter { it.screen != Screen.Library }) {
            val sel = when {
                root == null || app.stack.size > 1 -> cur == t.screen
                t.screen == Screen.Home -> root == Screen.Home || (root is Screen.Topic && root.key in TOP_TOPICS)
                else -> root == t.screen
            }
            GuideItem(if (sel) t.on else t.off, t.label, sel) { app.go(t.screen) }
        }
        // Music's own pages, which a phone opens up from its Music tab (subTabs): here always in reach, unless
        // the Music tab is switched off (Settings, or kids mode), as on a phone (#372)
        if (!set.hideMusicTab) {
            GuideLine()
            GuideHeading(tr("Music"), false) { app.go(Screen.Music) }
            GuideItem(if (cur == Screen.Music) Sym.Home.fill else Sym.Home.outline, tr("Music home"), cur == Screen.Music) { app.go(Screen.Music) }
            GuideItem(Sym.Search.outline, tr("Search music"), cur == Screen.MusicSearch) { app.go(Screen.MusicSearch) }
            GuideItem(if (cur == Screen.MusicLibrary) Sym.QueueMusic.fill else Sym.QueueMusic.outline, tr("Songs and playlists"), cur == Screen.MusicLibrary) { app.go(Screen.MusicLibrary) }
            if (app.playback.song != null) GuideItem(Sym.Album.outline, tr("Now playing"), cur == Screen.NowPlaying) { app.go(Screen.NowPlaying) }
        }
        GuideLine()
        GuideHeading(tr("Your page"), cur == Screen.Library) { app.go(Screen.Library) }
        GuideItem(Sym.History.outline, tr("History"), cur == Screen.History) { app.go(Screen.History) }
        GuideItem(Sym.PlaylistPlay.outline, tr("Playlists"), false) { app.go(Screen.Library) }
        GuideItem(Sym.WatchLater.outline, tr("Watch later"), cur == Screen.Local("wl")) { app.go(Screen.Local("wl")) }
        GuideItem(Sym.ThumbUp.outline, tr("Liked videos"), cur == Screen.Local("likes")) { app.go(Screen.Local("likes")) }
        GuideItem(Sym.Download.outline, tr("Downloads"), cur == Screen.Downloads) { app.go(Screen.Downloads) }
        GuideItem(Sym.BarChart.outline, tr("Watch time"), cur == Screen.Stats) { app.go(Screen.Stats) }
        if (lib.subs.isNotEmpty()) {
            GuideLine()
            GuideHeading(tr("Subscriptions"), cur == Screen.ManageSubs) { app.go(Screen.ManageSubs) }
            val subs = lib.subs.entries.sortedByDescending { it.value.at }
            val shown = if (allSubs || subs.size <= 8) subs else subs.take(7)
            for ((id, s) in shown) {
                val sel = cur is Screen.Channel && cur.id == id
                GuideRow(sel, { app.go(Screen.Channel(id, s.name)) }) {
                    Avatar(channelAvatar(app, id, s.thumb), 24)
                    Text(s.name.ifEmpty { id }, Modifier.padding(start = 24.dp).weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
                }
            }
            if (subs.size > 8) GuideItem(if (allSubs) Sym.KeyboardArrowUp.outline else Sym.KeyboardArrowDown.outline,
                if (allSubs) tr("Show less") else tr("Show {n} more").replace("{n}", "${subs.size - 7}"), false) { allSubs = !allSubs }
        }
        GuideLine()
        GuideItem(Sym.Settings.outline, tr("Settings"), cur == Screen.Settings || cur is Screen.SettingsPage) { app.go(Screen.Settings) }
        Text("TubeHaus $VERSION", fontSize = 12.sp, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, top = 16.dp))
    }
}

@Composable
private fun GuideRow(selected: Boolean, onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().height(40.dp).clip(Round(10.dp))
            .background(c.onSurface.copy(alpha = if (selected) 0.10f else if (hovered) 0.06f else 0f))
            .hoverable(hover).clickable(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, content = content,
    )
}

@Composable
private fun GuideItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    GuideRow(selected, onClick) {
        Icon(icon, null, Modifier.size(24.dp))
        Text(label, Modifier.padding(start = 24.dp).weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun GuideHeading(text: String, selected: Boolean, onClick: () -> Unit) {
    GuideRow(selected, onClick) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Icon(Sym.ChevronRight.outline, null, Modifier.padding(start = 4.dp).size(20.dp))
    }
}

@Composable
private fun GuideLine() = HorizontalDivider(Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)

/**
 * Shorts on a computer's Home as on YouTube's website: one row across the page, as many as fit, each
 * standing up with its title under it (not over the picture).
 */
@Composable
fun DeskShorts(app: AppState, edge: Dp) {
    val s = app.store.settings.value
    if (s.hideShorts || s.calm || s.kids) return
    val list = remember { mutableStateListOf<Video>() }
    LaunchedEffect(Unit) { if (list.isEmpty()) runCatching { app.rec.shorts(12) }.getOrNull()?.let { list.addAll(it) } }
    if (list.isEmpty()) return
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = edge, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Sym.Bolt.fill, null, Modifier.size(26.dp), tint = Red)
            Text("Shorts", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp).weight(1f))
            androidx.compose.material3.TextButton(onClick = { app.go(Screen.Shorts) }) { Text(tr("See all")) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val n = (maxWidth / 200.dp).toInt().coerceIn(2, 8).coerceAtMost(list.size)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for (v in list.take(n)) {
                    Column(Modifier.weight(1f).clip(Round(12.dp)).warmOnPress(app, v).tvClickable(Round(12.dp)) { app.watch(v) }) {
                        Box(Modifier.fillMaxWidth().aspectRatio(9f / 16f).clip(Round(12.dp)).background(c.surfaceContainer)) {
                            Img(v.thumb, Modifier.fillMaxSize())
                        }
                        Text(titleOf(v, app), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp, end = 4.dp))
                        if (v.viewsText.isNotEmpty()) Text(v.viewsText, fontSize = 13.sp, color = c.onSurfaceVariant, maxLines = 1,
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp))
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top = 20.dp, bottom = 8.dp), color = c.outlineVariant)
    }
}

/** a guide shown over the page (the video page, or a window too narrow for it beside the page) */
@Composable
internal fun GuideOverlay(app: AppState, cur: Screen, root: Screen?, main: List<Tab>, close: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.5f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close))
        Column(Modifier.fillMaxHeight().background(c.background)) {
            Row(Modifier.height(52.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = close) { Icon(Sym.Menu.fill, tr("Menu")) }
                // as in the top bar under it, so the button and the logo don't move when the menu opens or closes
                if (!app.store.settings.state.collectAsState().value.hideLogo) Logo(Modifier.clickable { close(); app.go(Screen.Home) })
            }
            Box(Modifier.heightIn(min = 0.dp).weight(1f)) {
                DeskGuide(app, cur, root, main)
            }
        }
    }
}
