package app.tubehaus.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.alpha
import app.tubehaus.engine.YouTube
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.map
import androidx.compose.ui.input.key.key
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Shape
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
fun Busy(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp)) }
}

@Composable
fun Problem(msg: String, retry: (() -> Unit)? = null) {
    // a calm card, not a line of grey text: what happened, in words, and the way out right under it
    val c = MaterialTheme.colorScheme
    // the card comes in on a spring; the button turns its arrow round once while it asks again
    val inn = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { inn.animateTo(1f, androidx.compose.animation.core.spring(0.7f, 320f)) }
    val spin = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = rememberQuietScope()
    var tries by remember { mutableStateOf(0) }
    Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 28.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.graphicsLayer { alpha = inn.value; val k = 0.92f + 0.08f * inn.value; scaleX = k; scaleY = k }.shake(tries)
                .widthIn(max = 420.dp).fillMaxWidth().clip(Round(28.dp)).background(c.surfaceContainer).padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(64.dp).breathe(0.75f, 1600).clip(CircleShape).background(c.errorContainer), contentAlignment = Alignment.Center) {
                Icon(Sym.Info.outline, null, Modifier.size(32.dp), tint = c.onErrorContainer)
            }
            Text(tr("Couldn't load this"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 16.dp))
            Text(msg, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
                maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            if (retry != null) Button(onClick = {
                tries++
                scope.launch { spin.snapTo(0f); spin.animateTo(360f, androidx.compose.animation.core.spring(0.8f, 200f)) }
                retry()
            }, modifier = Modifier.padding(top = 20.dp).height(48.dp), shape = CircleShape) {
                Icon(Sym.Refresh.fill, null, Modifier.size(20.dp).graphicsLayer { rotationZ = spin.value })
                Text(tr("Try again"), Modifier.padding(start = 8.dp), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun Empty(msg: String) {
    // nothing here yet: a soft picture over the words, so an empty page looks finished rather than broken
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // the picture floats gently up and down, the outer ring a beat behind the inner one
        val bob by androidx.compose.animation.core.rememberInfiniteTransition(label = "bob").animateFloat(0f, 1f,
            androidx.compose.animation.core.infiniteRepeatable(tween(2400, easing = androidx.compose.animation.core.FastOutSlowInEasing), RepeatMode.Reverse), label = "b")
        val calm = LocalPlatform.current.tv
        Box(Modifier.graphicsLayer { if (!calm) { val k = 1f + 0.04f * bob; scaleX = k; scaleY = k } }
            .size(88.dp).clip(CircleShape).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
            Box(Modifier.graphicsLayer { if (!calm) translationY = (bob - 0.5f) * 6.dp.toPx() }
                .size(56.dp).clip(CircleShape).background(c.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(Sym.VideoLibrary.outline, null, Modifier.size(28.dp), tint = c.onSecondaryContainer)
            }
        }
        Text(msg, style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 18.dp).widthIn(max = 360.dp))
    }
}

private fun idOf(x: Any?): Any? = (x as? Item)?.id ?: (x as? app.tubehaus.engine.Comment)?.id ?: x

/** Loads a first page, then more pages as the end of the list comes into view. */
class Pager<T>(private val first: suspend () -> Page<T>, private val more: suspend (String) -> Page<T>) {
    val items = androidx.compose.runtime.mutableStateListOf<T>()
    var next by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var started = false
    private var empty = 0
    private val starting = Mutex()

    /** loads the first page unless it's here. A page that had this list may just be letting go of it, its request
     *  cancelled: waited for, then asked for anew */
    suspend fun start() = starting.withLock { if (!started) load() }

    suspend fun load() {
        if (loading) return
        loading = true; error = null
        try {
            val p = first()
            items.clear(); items.addAll(p.items); next = p.next
            started = true
        } catch (e: CancellationException) {
            // the page was left before it came: asked for anew on the way back, not "Nothing here". A "Try again"
            // that was left too (it had started, and failed): with nothing to show, it starts over
            if (items.isEmpty()) started = false
            throw e
        } catch (e: Exception) {
            error = e.message ?: tr("Something went wrong")
            started = true
        } finally { loading = false }
    }

    suspend fun loadMore() {
        val t = next ?: return
        if (loading) return
        loading = true
        try {
            val p = more(t)
            val have = items.map(::idOf).toHashSet()
            items.addAll(p.items.filter { idOf(it) !in have })
            // a page with nothing on it but the way on (YouTube's comments do this now and then) doesn't end the
            // list; three in a row do, so a list that only ever answers with empty pages can't go round forever
            empty = if (p.items.isEmpty()) empty + 1 else 0
            next = p.next.takeIf { it != t && empty < 3 }
        } catch (e: CancellationException) {
            throw e     // left meanwhile: the list goes on from here on the way back
        } catch (e: Exception) {
            // the list ends here, but the page can be asked for again ([retry])
            failed = t; next = null
        } finally { loading = false }
    }

    /** the next page's token when asking for it failed: a list can offer to try again */
    var failed by mutableStateOf<String?>(null)
        private set

    fun retry() { failed?.let { next = it; failed = null } }
}

@Composable
fun <T> rememberPager(key: Any?, first: suspend () -> Page<T>, more: suspend (String) -> Page<T>): Pager<T> {
    val p = remember(key) { Pager(first, more) }
    LaunchedEffect(key) { p.start() }
    return p
}

/** [rememberPager], kept in [kept] past the page: Back to it shows what was loaded, not a new first page */
@Composable
fun <T> rememberKeptPager(kept: MutableMap<Any, Any>, key: Any, first: suspend () -> Page<T>, more: suspend (String) -> Page<T>): Pager<T> {
    @Suppress("UNCHECKED_CAST")
    val p = remember(key) { (kept[key] as? Pager<T>) ?: Pager(first, more).also { kept[key] = it } }
    LaunchedEffect(key) { p.start() }
    return p
}

/** a grid's scroll kept in [kept] under [key] (as [rememberKeptPager]) */
@Composable
fun rememberKeptGridState(kept: MutableMap<Any, Any>, key: Any): LazyGridState {
    val at = kept["scroll" to key] as? Pair<*, *>
    val st = remember(key) { LazyGridState((at?.first as? Int) ?: 0, (at?.second as? Int) ?: 0) }
    DisposableEffect(st) { onDispose { kept["scroll" to key] = st.firstVisibleItemIndex to st.firstVisibleItemScrollOffset } }
    return st
}

/** A responsive list of items: one column on a phone, a grid of cards on a wide window. */
@Composable
fun ItemGrid(
    items: List<Item>,
    app: AppState,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    loading: Boolean = false,
    onEnd: (suspend () -> Unit)? = null,
    rows: Boolean = false,
    header: (@Composable () -> Unit)? = null,
    /** with rows: one column of large rows down the middle, as YouTube lists search results on a computer */
    wideRows: Boolean = false,
    /** the cards look on Home: the first video large */
    hero: Boolean = false,
    /** pulled down (touch), or its tab tapped again at the top: a fresh list */
    refresh: (suspend () -> Unit)? = null,
    /** a full-width row (a shelf) after the first [shelfAt] items */
    shelf: (@Composable () -> Unit)? = null,
    shelfAt: Int = 4,
    /** a playlist's page: a video opened plays on through the ones after it */
    playsOn: Boolean = false,
    /** with [playsOn]: the list's name, shown over it in the watch page's box */
    listName: String? = null,
    /** the list has no more pages: a small "that's all" mark closes it, so the end reads as an end */
    ended: Boolean = false,
) {
    val look = LocalLook.current
    // Settings → Compact list (#342): a phone's lists of cards become rows
    val rows = rows || LocalCompact.current && app.platform.touch && !app.platform.tv &&
        app.store.settings.state.collectAsState().value.compactList
    val scope = rememberQuietScope()
    if (onEnd != null) {
        // the next page is asked for 4 rows before the end, so a wide grid doesn't stop at its last row (#546),
        // and at most one page ahead: the early ask waits until the newest page has come into view
        val askedAt = remember(state) { intArrayOf(0) }
        LaunchedEffect(state, items.size) {
            snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
                val info = state.layoutInfo
                val total = info.totalItemsCount
                val lastRow = info.visibleItemsInfo.lastOrNull()?.row ?: 0
                val cols = info.visibleItemsInfo.count { it.row == lastRow }.coerceAtLeast(1)
                val early = last >= total - maxOf(4, cols * 4) && last >= askedAt[0]
                if (early || last >= total - 4) { askedAt[0] = total; scope.launch { onEnd() } }
            }
        }
    }
    val dismissed = app.store.taste.state.collectAsState().value.hiddenVideos.toSet()
    val own = app.ownList()
    val hideWatched = app.store.settings.state.collectAsState().value.hideWatched
    val pos = if (hideWatched && !own) app.store.lib.state.collectAsState().value.pos else emptyMap()
    val noMembers = app.store.settings.state.collectAsState().value.hideMembers
    val words = app.store.settings.state.collectAsState().value.blockWords
    val slop = aiSlopSet(app)
    val list = items.distinctBy { it.id }.filter { own || !(it is Video && (it.id in dismissed || hideWatched && seenToEnd(pos[it.id]) || noMembers && it.members || blockedBy(words, it) || it.channelId in slop)) }
    // TV: the first card takes the remote's focus when the list arrives, so the arrows work at once
    val tv = LocalPlatform.current.tv
    val first = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    if (tv) LaunchedEffect(list.isNotEmpty()) {
        if (list.isNotEmpty() && !focused) { delay(150); focused = runCatching { first.requestFocus() }.isSuccess }
    }
    val big = rows && wideRows
    // the cards already shown: those arrive once, not again each time they scroll back into view
    val seen = remember { HashSet<Any>() }
    if (list.isEmpty() && loading && header == null) { Skeleton(rows, wideRows); return }
    Refreshable(app, refresh, atTop = { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0 }, toTop = {
        if (state.firstVisibleItemIndex > 8) state.scrollToItem(8)
        state.animateScrollToItem(0)
    }) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    // the large rows' picture shrinks with the window, so a narrow one still leaves room for the title
    val bigThumb = when { maxWidth > 900.dp -> 360.dp; maxWidth > 640.dp -> 246.dp; else -> 168.dp }
    LazyVerticalGrid(
        columns = if (big) GridCells.Fixed(1) else if (rows) GridCells.Adaptive(560.dp) else if (tv) GridCells.Fixed(4)
            else if (look == 3 && !app.desk) GridCells.Adaptive(330.dp) else if (LocalMid.current) GridCells.Adaptive(280.dp) else GridCells.Adaptive(320.dp),
        state = state,
        modifier = Modifier.let { if (big) it.widthIn(max = 1120.dp) else it }.fillMaxSize().let {
            when {
                tv -> it.focusRestorer()
                !app.platform.touch -> it.scrollBar(state) // a computer: a scroll bar to drag (#371)
                else -> it
            }
        },
        horizontalArrangement = Arrangement.spacedBy(if (app.desk && !rows) 16.dp else if (LocalCompact.current || look == 3) 0.dp else if (tv) 22.dp else 20.dp),
        contentPadding = PaddingValues(horizontal = if (LocalCompact.current) 0.dp else if (tv) TV_EDGE else 24.dp, vertical = if (tv) 16.dp else 8.dp),
    ) {
        if (header != null) item(span = { GridItemSpan(maxLineSpan) }) { header() }
        // with a shelf: the first items, the shelf across, the rest
        val cut = if (shelf != null) minOf(shelfAt, list.size) else list.size
        val cell: @Composable (Int, Item) -> Unit = { i, it ->
            Box((if (tv && it.id == list[0].id) Modifier.focusRequester(first) else Modifier).arrive(it.id, i, seen).let { m -> if (it is Video && watchedDim(app, it)) m.alpha(0.45f) else m }) {
                when (it) {
                    is Video -> if (rows) VideoRow(it, app, queue = if (playsOn) after(list, i) else emptyList(), thumbWidth = if (big) bigThumb else 168.dp, big = big,
                        // all of the list in the watch page's box, the videos before this one too, under its name
                        onClick = if (playsOn) ({ app.watch(it, after(list, i), listName, before = before(list, i)) }) else null)
                        // TV: the big-screen card, which grows in a white frame when chosen
                        else if (tv) TvCard(it, app, Modifier.fillMaxWidth().padding(bottom = 30.dp))
                        else if (hero && i == 0) HeroCard(it, app)
                        // a computer: YouTube's website's card (no box), whatever the design
                        else if (look == 3 && !app.desk) BigCard(it, app)
                        else VideoCard(it, app, queue = if (playsOn) after(list, i) else emptyList(), earlier = if (playsOn) before(list, i) else emptyList())
                    is Channel -> ChannelRow(it, app)
                    is Playlist -> PlaylistRow(it, app)
                }
            }
        }
        itemsIndexed(list.take(cut), key = { _, it -> it.id }, contentType = { _, it -> kindOf(it) }, span = { i, it -> if (it is Video && !rows && !(hero && i == 0)) GridItemSpan(1) else GridItemSpan(maxLineSpan) }) { i, it -> cell(i, it) }
        if (shelf != null && (list.isNotEmpty() || shelfAt == 0)) item(key = "shelf", span = { GridItemSpan(maxLineSpan) }) { shelf() }
        itemsIndexed(list.drop(cut), key = { _, it -> it.id }, contentType = { _, it -> kindOf(it) }, span = { i, it -> if (it is Video && !rows && !(hero && i + cut == 0)) GridItemSpan(1) else GridItemSpan(maxLineSpan) }) { i, it -> cell(i + cut, it) }
        if (loading) item(span = { GridItemSpan(maxLineSpan) }, contentType = "busy") { Busy() }
        else if (ended && list.size > 6 && !tv) item(key = "end", span = { GridItemSpan(maxLineSpan) }, contentType = "end") { ListEnd() }
    }
    }
    }
}

/**
 * A list that can be made fresh, as YouTube's: pulled down from the top on a touch screen it reloads
 * (a spinner comes down with the finger); its tab tapped again glides it back to the top, or reloads
 * it when it is already there.
 */
@Composable
fun Refreshable(app: AppState, refresh: (suspend () -> Unit)?, atTop: () -> Boolean, toTop: suspend () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberQuietScope()
    var busy by remember { mutableStateOf(false) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val again: () -> Unit = {
        if (refresh != null && !busy) {
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
            scope.launch { busy = true; try { refresh() } finally { busy = false } }
        }
    }
    val tick = app.reselect
    val start = remember { tick }
    LaunchedEffect(tick) { if (tick != start) { if (atTop()) again() else toTop() } }
    // a long way down and turning back up: a round arrow comes down at the top that takes you all the way there
    // (it goes again as you scroll on down, or once you're at the top)
    var upward by remember { mutableStateOf(0f) }
    val back = remember {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset {
                upward = if (available.y > 0) (upward + available.y).coerceAtMost(4000f) else 0f
                return Offset.Zero
            }
        }
    }
    val far by remember { derivedStateOf { !atTop() } }
    val wanted = far && upward > 600f && app.platform.touch && !app.platform.tv
    Box(Modifier.fillMaxSize().nestedScroll(back)) {
        RefreshBody(app, refresh, busy, again, content)
        androidx.compose.animation.AnimatedVisibility(wanted, Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
            enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(0.6f, 400f)) { -it * 2 } + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.slideOutVertically(tween(Motion.SHORT)) { -it * 2 } + androidx.compose.animation.fadeOut(tween(Motion.SHORT)),
        ) {
            val c = MaterialTheme.colorScheme
            Box(Modifier.shadow(8.dp, CircleShape).clip(CircleShape).background(c.primaryContainer)
                .tvClickable(CircleShape) { upward = 0f; scope.launch { toTop() } }.size(44.dp), contentAlignment = Alignment.Center) {
                Icon(Sym.ArrowBack.outline, tr("Top"), Modifier.size(22.dp).graphicsLayer { rotationZ = 90f }, tint = c.onPrimaryContainer)
            }
        }
    }
}

@Composable
private fun RefreshBody(app: AppState, refresh: (suspend () -> Unit)?, busy: Boolean, again: () -> Unit, content: @Composable () -> Unit) {
    if (refresh != null && app.platform.touch && !app.platform.tv) {
        val pull = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(busy, again, Modifier.fillMaxSize(), state = pull,
            indicator = { PullBall(pull, busy, Modifier.align(Alignment.TopCenter)) }) { content() }
    } else content()
}

/**
 * What the web app shows while a page loads: soft grey shapes where the pictures and the lines of text
 * will be, a light sweeping across them, instead of a spinner. rows: the list form (a picture on the
 * left); wide: the one large column of search results on a computer.
 */
@Composable
fun Skeleton(rows: Boolean = false, wide: Boolean = false) {
    val phone = LocalCompact.current
    val sweep by rememberInfiniteTransition().animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart),
    )
    val grey = MaterialTheme.colorScheme.surfaceContainer
    val light = MaterialTheme.colorScheme.surfaceContainerHighest
    fun Modifier.bone(shape: Shape = Round(6.dp)) = this.clip(shape).background(grey).drawBehind {
        val w = size.width
        val x = -0.5f * w + sweep * 2f * w
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, light, Color.Transparent), startX = x - w * 0.3f, endX = x + w * 0.3f))
    }
    // a page that loads quickly never shows its stand-ins: they fade in only after a moment, so a fast answer
    // goes straight from nothing to the cards with no grey flash between
    val inn = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(160); inn.animateTo(1f, tween(Motion.MEDIUM)) }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer { alpha = inn.value }, contentAlignment = Alignment.TopCenter) {
        val big = rows && wide
        val thumb = when { !big -> 168.dp; maxWidth > 900.dp -> 360.dp; maxWidth > 640.dp -> 246.dp; else -> 168.dp }
        LazyVerticalGrid(
            columns = if (big) GridCells.Fixed(1) else if (rows) GridCells.Adaptive(560.dp) else GridCells.Adaptive(320.dp),
            modifier = Modifier.let { if (big) it.widthIn(max = 1120.dp) else it }.fillMaxSize(),
            userScrollEnabled = false,
            horizontalArrangement = Arrangement.spacedBy(if (phone) 0.dp else 20.dp),
            contentPadding = PaddingValues(horizontal = if (phone) 0.dp else 24.dp, vertical = 8.dp),
        ) {
            items(12) {
                if (rows) Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Box(Modifier.width(thumb).aspectRatio(16f / 9f).bone(Round(if (big) 18.dp else 12.dp)))
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                        Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                        Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.5f).height(12.dp).bone())
                    }
                } else Column(Modifier.padding(horizontal = if (phone) 12.dp else 0.dp).padding(bottom = if (phone) 22.dp else 32.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).bone(Round(16.dp)))
                    Row(Modifier.padding(top = 12.dp, end = 12.dp)) {
                        Box(Modifier.size(36.dp).bone(CircleShape))
                        Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                            Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.6f).height(12.dp).bone())
                        }
                    }
                }
            }
        }
    }
}

/** a grey stand-in with a light sweeping across it, for what is still loading (see [Skeleton]) */
@Composable
fun Modifier.bone(shape: Shape = Round(6.dp)): Modifier {
    val sweep by rememberInfiniteTransition().animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart),
    )
    val grey = MaterialTheme.colorScheme.surfaceContainer
    val light = MaterialTheme.colorScheme.surfaceContainerHighest
    return this.clip(shape).background(grey).drawBehind {
        val w = size.width
        val x = -0.5f * w + sweep * 2f * w
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, light, Color.Transparent), startX = x - w * 0.3f, endX = x + w * 0.3f))
    }
}

/** a video still loading: a full-width card ([big], phones) or a row with a picture on the left */
@Composable
fun BoneVideo(big: Boolean, thumb: Dp = 168.dp) {
    if (big) Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).bone(Round(0.dp)))
        Row(Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp)) {
            Box(Modifier.size(36.dp).bone(CircleShape))
            Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.6f).height(12.dp).bone())
            }
        }
    } else Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Box(Modifier.width(thumb).aspectRatio(16f / 9f).bone(Round(12.dp)))
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
            Box(Modifier.fillMaxWidth(0.9f).height(14.dp).bone())
            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.5f).height(11.dp).bone())
        }
    }
}

/** a comment still loading */
@Composable
fun BoneComment() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Box(Modifier.size(32.dp).bone(CircleShape))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Box(Modifier.fillMaxWidth(0.35f).height(11.dp).bone())
            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.95f).height(13.dp).bone())
            Box(Modifier.padding(top = 6.dp).fillMaxWidth(0.7f).height(13.dp).bone())
        }
    }
}

/** the videos after the [i]th in a list, what plays on from it */
private fun after(list: List<Item>, i: Int): List<Video> = list.drop(i + 1).filterIsInstance<Video>().filter { !it.live }

/** the videos before the [i]th in a list: in the watch page's box too, as already played */
private fun before(list: List<Item>, i: Int): List<Video> = list.take(i).filterIsInstance<Video>().filter { !it.live }


/**
 * The ball that comes down with the finger when a list is pulled: an arc fills round it as you pull and the
 * arrow inside turns with it; past the point where letting go reloads, it gives a little bounce and goes
 * the app's colour; while loading, the arc runs round.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun PullBall(state: androidx.compose.material3.pulltorefresh.PullToRefreshState, busy: Boolean, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    val f = state.distanceFraction
    val armed = f >= 1f
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    LaunchedEffect(armed) { if (armed && !busy) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
    val pop by androidx.compose.animation.core.animateFloatAsState(if (armed || busy) 1f else 0.85f,
        androidx.compose.animation.core.spring(0.45f, androidx.compose.animation.core.Spring.StiffnessMedium), label = "pop")
    val tint by androidx.compose.animation.animateColorAsState(if (armed || busy) c.primary else c.onSurfaceVariant, label = "tint")
    val spin by androidx.compose.animation.core.rememberInfiniteTransition(label = "spin").animateFloat(0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(tween(900, easing = LinearEasing)), label = "a")
    val shown = if (busy) 1f else f.coerceIn(0f, 1.4f)
    if (shown <= 0.01f) return
    Box(modifier.graphicsLayer {
        translationY = (if (busy) 1f else f.coerceAtMost(1.6f)) * 72.dp.toPx() - 44.dp.toPx()
        alpha = shown.coerceAtMost(1f)
        scaleX = pop * (0.6f + 0.4f * shown.coerceAtMost(1f)); scaleY = scaleX
    }.size(44.dp).shadow(6.dp, CircleShape).clip(CircleShape).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Box(Modifier.size(28.dp).drawBehind {
            val w = 3.dp.toPx()
            val sweep = if (busy) 270f else 300f * f.coerceIn(0f, 1f)
            val start = if (busy) spin else -90f
            drawArc(tint, start, sweep, false, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w))
        })
        if (!busy) Icon(Sym.ArrowBack.outline, null, Modifier.size(14.dp).graphicsLayer { rotationZ = -90f + 180f * f.coerceIn(0f, 1f) }, tint = tint)
    }
}


/**
 * The bottom of a list that has nothing more: a check in a circle that draws itself as it comes into view,
 * between two short lines, and a few quiet words. An end that looks finished rather than stuck.
 */
@Composable
private fun ListEnd() {
    val c = MaterialTheme.colorScheme
    val draw = remember { androidx.compose.animation.core.Animatable(if (Moving.extras) 0f else 1f) }
    LaunchedEffect(Unit) { draw.animateTo(1f, androidx.compose.animation.core.tween(700, easing = Motion.out)) }
    Column(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(56.dp * draw.value).height(1.dp).background(c.outlineVariant))
            Box(Modifier.padding(horizontal = 14.dp).size(36.dp).drawBehind {
                val w = 2.dp.toPx()
                drawArc(c.primary, -90f, 360f * draw.value, false, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                    topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w))
                // the tick: its two strokes drawn one after the other in the last part
                val k = ((draw.value - 0.45f) / 0.55f).coerceIn(0f, 1f)
                val a = Offset(size.width * 0.3f, size.height * 0.52f)
                val b = Offset(size.width * 0.45f, size.height * 0.66f)
                val e = Offset(size.width * 0.72f, size.height * 0.38f)
                val first = (k * 2f).coerceAtMost(1f); val second = ((k - 0.5f) * 2f).coerceIn(0f, 1f)
                if (first > 0f) drawLine(c.primary, a, a + (b - a) * first, w, androidx.compose.ui.graphics.StrokeCap.Round)
                if (second > 0f) drawLine(c.primary, b, b + (e - b) * second, w, androidx.compose.ui.graphics.StrokeCap.Round)
            })
            Box(Modifier.width(56.dp * draw.value).height(1.dp).background(c.outlineVariant))
        }
        Text(tr("You're all caught up"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            color = c.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp).graphicsLayer { alpha = draw.value })
    }
}
