package app.tubehaus.ui

import androidx.compose.material3.ModalBottomSheet
import app.tubehaus.engine.Details
import app.tubehaus.engine.Sys
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleOut
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.YtError
import app.tubehaus.engine.shownTitle
import app.tubehaus.rec.Learn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shorts, one after another. The Shorts engine learns from every one: swiping away early,
 * watching to the end, watching it loop, liking - and picks the next ones from your
 * subscriptions, channels and words you like, and a share of popular ones to find new things.
 *
 * The streams of the next two (and the last one) are fetched ahead, so a swipe plays at once.
 * Touch: swipe, tap to pause, double-tap to like. Mouse and keyboard: the wheel, the arrow
 * buttons or the up/down keys move between them.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ShortsScreen(app: AppState) {
    val list = remember { mutableStateListOf<Video>() }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberQuietScope()
    val player = app.player
    // the Shorts watched to the end or liked, newest first: what YouTube's Shorts list goes on from
    val seeds = remember { mutableStateListOf<String>() }
    // Autoplay off: a Short opened from a list, a channel or a link is shown alone, no others after it (#433);
    // the Shorts tab itself still lists them
    var only by remember { mutableStateOf(false) }
    suspend fun more() {
        if (loading || only) return
        loading = true
        try {
            val got = app.rec.shorts(10, list.map { it.id }.toSet(), seeds.toList())
            // each Short once: the list keys its pages by id, and the same key twice ends the app
            val have = list.mapTo(HashSet()) { it.id }
            list.addAll(got.filter { it.id.isNotEmpty() && have.add(it.id) })
            error = if (list.isEmpty()) tr("No Shorts found") else null
        } catch (e: Exception) {
            if (list.isEmpty()) error = e.message
        } finally { loading = false }
    }
    LaunchedEffect(Unit) {
        app.shortFirst?.let { list.add(it); seeds.add(it.id); app.shortFirst = null
            if (!app.store.settings.value.autoplay) { only = true; app.shortsNext = emptyList() } }
        // opened on a channel: its next Shorts, then the usual mix
        val have = list.mapTo(HashSet()) { it.id }
        list.addAll(app.shortsNext.filter { it.id.isNotEmpty() && have.add(it.id) }); app.shortsNext = emptyList()
        if (list.size < 5) more()
    }
    // a list that stops at each Short, not Compose's VerticalPager: its pages added while it scrolls ended the app
    // after a few Shorts on every platform (arraycopy: length -1 in createPagesAfterList, #312, #318)
    val lazy = rememberLazyListState()
    val pager = remember(lazy) { Pages(lazy) { list.size } }
    val streams = remember { mutableStateMapOf<String, Stream>() }
    val fetching = remember { HashMap<String, Deferred<Result<Stream>>>() }
    var current by remember { mutableStateOf<Video?>(null) }
    var watchStart by remember { mutableStateOf(0L) }
    val person = remember { app.store.people.value.current }

    /** one fetch per Short, shared by whoever asks first */
    suspend fun streamOf(id: String): Stream {
        streams[id]?.let { return it }
        // a failed fetch comes back as a Result: it must not cancel the screen's other work
        val d = fetching.getOrPut(id) { scope.async { runCatching { YouTube.stream(id) } } }
        return try { d.await().getOrThrow().also { streams[id] = it } } finally { fetching.remove(id) }
    }

    val preloaded = remember { HashSet<String>() }
    fun ahead(page: Int) {
        for (p in listOf(page + 1, page + 2, page - 1)) {
            val n = list.getOrNull(p) ?: continue
            scope.launch {
                val s = runCatching { streamOf(n.id) }.getOrNull() ?: return@launch
                // the next one's first 10 seconds come too: swiped to, it plays at once
                if (p == page + 1 && preloaded.add(n.id)) {
                    val set = app.store.settings.value
                    player.preload(s, PlayOptions(maxHeight = heightCap(s, set.maxHeight), codec = set.codec), 10)
                }
            }
        }
    }

    fun learnFrom(v: Video) {
        // the page closes because someone else was picked: what played isn't what they like
        if (app.store.people.value.current != person) return
        val s = streams[v.id] ?: return
        val st = player.state.value
        if (st.videoId != v.id) return
        // time actually spent on it, which counts the loops
        val spent = (Sys.nowMs() - watchStart) / 1000.0
        val liked = app.store.inList("likes", v.id)
        // (one from YouTube's Shorts list comes without its title: the stream has it)
        Learn.learn(
            app.store, v.copy(title = v.title.ifEmpty { s.title }, channelId = s.channelId, author = s.author), s.keywords, spent, s.lengthSec.toDouble().coerceAtLeast(1.0),
            liked = liked, disliked = app.store.inList("dislikes", v.id), short = true,
        )
        if (liked || spent >= 0.8 * s.lengthSec) { seeds.remove(v.id); seeds.add(0, v.id) }
    }

    // a Short played to its end is in the history, and its channel's new-upload ring goes, as with a video (#733)
    LaunchedEffect(Unit) {
        var at = 0L
        var id: String? = null
        var kept: String? = null
        player.state.collect { st ->
            if (st.videoId != id) { id = st.videoId; at = 0L; kept = null }
            val v = current?.takeIf { it.id == st.videoId } ?: return@collect
            val before = at
            at = st.positionMs
            if (kept == v.id || !shortEnded(before, at, st.durationMs) || app.store.people.value.current != person) return@collect
            val s = streams[v.id] ?: return@collect
            kept = v.id
            val len = (st.durationMs / 1000).coerceAtLeast(1)
            app.store.savePosition(v.copy(title = v.title.ifEmpty { s.title }, channelId = s.channelId.ifEmpty { v.channelId },
                author = s.author.ifEmpty { v.author }, lengthSec = v.lengthSec.takeIf { it > 0 } ?: len.toInt()), len, len)
        }
    }

    fun go(by: Int) {
        val to = (pager.currentPage + by).coerceIn(0, maxOf(0, list.size - 1))
        if (to != pager.currentPage) scope.launch { pager.animateScrollToPage(to) }
    }

    val shortsHaptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    LaunchedEffect(pager) {
        // the page and the Short on it: the first Short arrives after the pager exists
        snapshotFlow { pager.currentPage to list.getOrNull(pager.currentPage) }.collect { (page, got) ->
            val v = got ?: return@collect
            if (current?.id == v.id) return@collect
            current?.let { runCatching { learnFrom(it) } }
            // a light tick as each new Short settles, so the swipe feels it land
            if (current != null) shortsHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick)
            current = v
            if (page >= list.size - 4) scope.launch { more() }
            ahead(page)
            try {
                val s = streamOf(v.id)
                if (current?.id != v.id) return@collect
                watchStart = Sys.nowMs()
                val set = app.store.settings.value
                player.load(s, PlayOptions(maxHeight = heightCap(s, set.maxHeight), codec = set.codec, loop = true, volume = app.store.settings.value.volume, title = shownTitle(null, v.title, s.title), artist = s.author, artwork = v.thumb))
                val local = player.local as? RecoverablePlayer
                if (local != null && player.target.value === local) {
                    local.bindRecovery(scope, app.streamScope) { replacement ->
                        if (current?.id != v.id || player.target.value !== local ||
                            (replacement.client == "WEB_SABR" && app.offline.downloading(v.id)) ||
                            app.store.people.value.current != person || app.kidsTimeUp() ||
                            !app.kidsAllow(replacement.channelId.ifEmpty { v.channelId })) null
                        else replacement.also { streams[v.id] = it }
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) { if (current?.id == v.id) current = null; throw e }
                app.toast(if ((e as? YtError)?.kind == YtError.Kind.LOGIN) tr(BOT_CHECK) else e.message ?: tr("This video can't be played"))
                // one that can't be played is skipped
                if ((e as? YtError)?.kind != YtError.Kind.LOGIN) {
                    delay(1200)
                    if (current?.id == v.id) go(1)
                }
            }
        }
    }
    DisposableEffect(Unit) {
        app.shortsKeys = { key ->
            when (key) {
                Key.DirectionDown, Key.PageDown -> { go(1); true }
                Key.DirectionUp, Key.PageUp -> { go(-1); true }
                else -> playerKey(app, key)
            }
        }
        onDispose {
            app.shortsKeys = null
            current?.let { runCatching { learnFrom(it) } }
            player.stop()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).wheelPages(pager, scope)) {
        when {
            list.isEmpty() && error != null -> Problem(error!!) { scope.launch { more() } }
            list.isEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            // the one player view sits behind the list, moved along with its Short's page: inside the list's
            // items it crashed the app when a page was prefetched or reused (arraycopy -1 in LayoutNode.insertAt)
            else -> { Box(Modifier.fillMaxSize().graphicsLayer {
                val i = list.indexOfFirst { it.id == current?.id }
                val at = lazy.layoutInfo.visibleItemsInfo.firstOrNull { it.index == i }
                translationY = at?.offset?.toFloat() ?: size.height * 2
            }) { player.View(Modifier.fillMaxSize()) }
            LazyColumn(Modifier.fillMaxSize(), state = lazy, userScrollEnabled = app.platform.touch,
                flingBehavior = rememberSnapFlingBehavior(remember(lazy) { onePage(lazy) })) {
                itemsIndexed(list, key = { _, v -> v.id }) { _, v ->
                    Box(Modifier.fillParentMaxSize()) { ShortPage(app, v, streams[v.id], active = current?.id == v.id) }
                }
            } }
        }
        // opened from another page (a Short in search results, a channel): a way back besides Esc
        if (app.stack.size > 1) Box(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp)) {
            IconButton(onClick = { app.back() }, modifier = Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(Color(0x66000000))) {
                Icon(Sym.ArrowBack.fill, tr("Back"), tint = Color.White)
            }
        }
        // the desktop's way through them, beside the Short
        if (!app.platform.touch && list.isNotEmpty()) {
            Column(Modifier.align(Alignment.CenterEnd).padding(end = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                RoundAction(Sym.KeyboardArrowUp.fill, tr("Previous")) { go(-1) }
                RoundAction(Sym.KeyboardArrowDown.fill, tr("Next")) { go(1) }
            }
        }
    }
}

/**
 * A Short reached its end: played on to nearly there, or started over since [before] (they play in a loop), in ms.
 * A place that doesn't move doesn't count: the player may still report the last one's for a moment.
 */
internal fun shortEnded(before: Long, now: Long, length: Long): Boolean =
    length > 0 && (before in 1 until now && now >= length * 0.93 || before >= length * 0.75 && now < length * 0.25)

/** a swipe moves one Short on (or back), however fast: no run on through several */
private fun onePage(lazy: LazyListState): SnapLayoutInfoProvider {
    val base = SnapLayoutInfoProvider(lazy, SnapPosition.Start)
    return object : SnapLayoutInfoProvider {
        override fun calculateApproachOffset(velocity: Float, decayOffset: Float) = 0f
        override fun calculateSnapOffset(velocity: Float) = base.calculateSnapOffset(velocity)
    }
}

/** the Shorts list as pages: the one that fills most of the screen is the current one */
private class Pages(val lazy: LazyListState, val count: () -> Int) {
    val currentPage: Int by androidx.compose.runtime.derivedStateOf {
        val i = lazy.firstVisibleItemIndex
        val h = lazy.layoutInfo.viewportSize.height
        if (h > 0 && lazy.firstVisibleItemScrollOffset > h / 2) i + 1 else i
    }
    val pageCount get() = count()
    val isScrollInProgress get() = lazy.isScrollInProgress
    suspend fun animateScrollToPage(page: Int) = lazy.animateScrollToItem(page.coerceIn(0, maxOf(0, count() - 1)))
}

/** One wheel notch is one Short (a free-scrolling list would stop between two). */
private fun Modifier.wheelPages(pager: Pages, scope: CoroutineScope): Modifier = pointerInput(pager) {
    var last = 0L
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            if (e.type != PointerEventType.Scroll) continue
            val dy = e.changes.sumOf { it.scrollDelta.y.toDouble() }
            e.changes.forEach { it.consume() }
            val now = Sys.nowMs()
            if (dy == 0.0 || now - last < 350 || pager.isScrollInProgress) continue
            last = now
            val to = (pager.currentPage + if (dy > 0) 1 else -1).coerceIn(0, maxOf(0, pager.pageCount - 1))
            scope.launch { pager.animateScrollToPage(to) }
        }
    }
}

@Composable
private fun ShortTrack(player: VideoPlayer, modifier: Modifier) {
    val st by player.state.collectAsState()
    Track(
        value = if (st.durationMs > 0) (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f, color = Red,
        onDrag = {}, onDone = { f -> player.seekTo((f * st.durationMs).toLong()) },
        modifier = modifier,
        label = tr("Seek bar"), state = tr("{a} of {b}").replace("{a}", durationMs(st.positionMs)).replace("{b}", durationMs(st.durationMs)),
    )
}

@Composable
private fun ShortPage(app: AppState, v: Video, s: Stream?, active: Boolean) {
    val player = app.player
    val st by player.state.calmState()
    val begun by player.state.atPosition { it > 0 }
    val lib by app.store.lib.state.collectAsState()
    val full = s?.asVideo() ?: v
    val liked = lib.likes.any { it.id == v.id }
    val disliked = v.id in lib.dislikes
    // a double tap's hearts, each where the finger was (a quick run of taps sends one each)
    val hearts = remember { mutableStateListOf<Pair<Int, Offset>>() }
    var heartNo by remember { mutableIntStateOf(0) }
    // held down: twice the speed until let go
    var fast by remember { mutableStateOf(false) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val mine = active && st.videoId == v.id
    // the comments come with the watch page's details, asked for when the button is pressed
    var comments by remember { mutableStateOf(false) }
    var info by remember(v.id) { mutableStateOf<Details?>(null) }
    LaunchedEffect(comments, active) { if ((comments || active) && info == null) info = runCatching { YouTube.details(v.id) }.getOrNull() ?: Details() }
    // a phone: a Short standing up fills the screen edge to edge, as YouTube's (a little of its top and
    // bottom cut off); one lying down stays whole in the middle
    val phone = LocalCompact.current
    val tall = s?.video?.firstOrNull { it.width > 0 && it.height > 0 }?.let { it.height > it.width } ?: true
    if (mine && phone) DisposableEffect(tall) { player.setZoom(tall); onDispose { player.setZoom(false) } }
    var menu by remember { mutableStateOf(false) }
    var more by remember(v.id) { mutableStateOf(false) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            // a phone: the whole screen, as YouTube (9:16 by the height was wider than a phone and cut off
            // the buttons and the title); wider screens: 9:16 in the middle
            (if (LocalCompact.current) Modifier.fillMaxSize() else Modifier.fillMaxHeight().aspectRatio(9f / 16f, matchHeightConstraintsFirst = true))
                .pointerInput(v.id) {
                    // YouTube's double-tap like: it only ever likes, never unlikes; taps right after
                    // it send more hearts
                    var runUntil = 0L
                    fun like(at: Offset, t: Long) {
                        if (!app.store.inList("likes", v.id)) app.store.setInList("likes", full, true)
                        hearts.add(heartNo++ to at)
                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                        runUntil = t + 600
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (down.uptimeMillis < runUntil) {
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            up.consume(); like(up.position, up.uptimeMillis)
                            return@awaitEachGesture
                        }
                        var moved = false
                        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            waitForUpOrCancellation().also { if (it == null) moved = true }
                        }
                        if (moved) return@awaitEachGesture
                        if (up == null) {
                            val before = player.state.value.speed
                            if (!player.state.value.playing || before >= 2f) return@awaitEachGesture
                            player.setSpeed(2f); fast = true
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                            try {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    e.changes.forEach { if (it.pressed) it.consume() }
                                    if (e.changes.none { it.pressed }) break
                                }
                            } finally { player.setSpeed(before); fast = false }
                            return@awaitEachGesture
                        }
                        up.consume()
                        val second = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) { awaitFirstDown() }
                        if (second == null) { if (player.state.value.playing) player.pause() else player.play(); return@awaitEachGesture }
                        like(second.position, second.uptimeMillis)
                        waitForUpOrCancellation()?.consume()
                    }
                },
        ) {
            // the video plays behind the page (ShortsScreen): its picture only until it starts
            // it fades away as the video starts under it, rather than vanishing in one frame
            AnimatedVisibility(!app.store.settings.value.hideThumbs && !(mine && (player.advancing(st) || begun)), Modifier.fillMaxSize(),
                enter = fadeIn(tween(0)), exit = fadeOut(tween(260))) { Img(v.thumb, Modifier.fillMaxSize()) }
            // paused: a play sign that pops in (and shrinks away when it plays again)
            AnimatedVisibility(mine && !st.playing && !st.buffering, Modifier.align(Alignment.Center),
                enter = fadeIn(tween(Motion.SHORT)) + scaleIn(spring(dampingRatio = 0.55f, stiffness = 600f), initialScale = 1.4f),
                exit = fadeOut(tween(Motion.SHORT)) + scaleOut(tween(Motion.SHORT), targetScale = 0.8f)) {
                Box(Modifier.size(84.dp).background(Color(0x55000000), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Sym.PlayArrow.fill, null, tint = Color.White, modifier = Modifier.size(56.dp))
                }
            }
            // waiting: nothing for the first half second (most starts are quicker), then a soft spinner fades in
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(active && st.buffering) { slow = false; if (active && st.buffering) { kotlinx.coroutines.delay(500); slow = true } }
            AnimatedVisibility(active && st.buffering && slow, Modifier.align(Alignment.Center), enter = fadeIn(tween(Motion.MEDIUM)) + scaleIn(initialScale = 0.7f), exit = fadeOut(tween(Motion.SHORT))) {
                CircularProgressIndicator(Modifier.size(40.dp), color = Color.White, strokeWidth = 3.dp)
            }
            for ((n, at) in hearts.toList()) androidx.compose.runtime.key(n) { Heart(at, n) { hearts.removeAll { it.first == n } } }
            AnimatedVisibility(fast, Modifier.align(Alignment.TopCenter).padding(top = 56.dp), enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.SHORT))) {
                Text("2x  ▸▸", color = Color.White, fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(Color(0x99000000), Round(50)).padding(horizontal = 14.dp, vertical = 6.dp))
            }
            // a soft shade at the top and the bottom, as YouTube's, so the white words and buttons read on any picture
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(120.dp)
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0x66000000), Color.Transparent))))
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.4f)
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xA6000000)))))
            val author = s?.author?.ifEmpty { null } ?: info?.author?.ifEmpty { null } ?: v.author
            val cid = s?.channelId?.ifEmpty { null } ?: info?.channelId?.ifEmpty { null } ?: v.channelId
            // channelAvatar on every pass: called on one side of ?: only, its group came and went with the details,
            // and a page the list took back for another Short then ended the app (#312)
            val avatar = channelAvatar(app, cid, info?.avatar?.ifEmpty { null } ?: v.avatar)
            // the top: search and the menu at the right, as YouTube's
            Row(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 4.dp, end = 4.dp)) {
                IconButton(onClick = { app.go(Screen.Search()) }) { Icon(Sym.Search.outline, tr("Search"), tint = Color.White, modifier = Modifier.size(26.dp)) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Sym.MoreVert.fill, tr("More"), tint = Color.White, modifier = Modifier.size(26.dp)) }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        val inWl = app.store.inList("wl", v.id)
                        DropdownMenuItem(text = { Text(tr(if (inWl) "Remove from Watch later" else "Save to Watch later")) }, onClick = { menu = false; app.store.setInList("wl", full, !inWl) })
                        if (!app.offline.has(v.id) && app.platform.canDownload) DropdownMenuItem(text = { Text(tr("Download")) }, onClick = { menu = false; app.offline.asking = full })
                        DropdownMenuItem(text = { Text(tr("Not interested")) }, onClick = {
                            menu = false; Learn.notInterested(app.store, full, channel = false); app.toast(tr("Got it. You'll see less like this"))
                        })
                        if (cid.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Don't recommend this channel")) }, onClick = {
                            menu = false; Learn.notInterested(app.store, full.copy(channelId = cid, author = author), channel = true); app.toast(tr("This channel won't be recommended"))
                        })
                    }
                }
            }
            // the bottom left: the channel with its Subscribe button, then the title (tap for all of it)
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 12.dp, end = 76.dp, bottom = 18.dp)) {
                if (author.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.clip(Round(50)).clickable { if (cid.isNotEmpty()) app.go(Screen.Channel(cid, author)) }
                        .padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (avatar.isNotEmpty()) Avatar(avatar, 32) else Box(Modifier.size(32.dp).background(Color(0x55FFFFFF), CircleShape))
                        Text("@" + author.removePrefix("@"), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp).widthIn(max = 180.dp))
                    }
                    if (cid.isNotEmpty()) {
                        val subbed = cid in lib.subs
                        Text(tr(if (subbed) "Subscribed" else "Subscribe"), color = if (subbed) Color.White else Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            // one line in every language: German "Abonniert" broke into "Abonnie" / "rt" on a TV (#638)
                            maxLines = 1, softWrap = false,
                            modifier = Modifier.padding(start = 4.dp).clip(Round(50))
                                .background(if (subbed) Color(0x40FFFFFF) else Color.White)
                                .clickable {
                                    haptic.performHapticFeedback(if (subbed) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                                    app.store.subscribe(cid, author, avatar, !subbed)
                                }
                                .padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
                Text(shownTitle(info?.title, v.title, s?.title ?: ""), color = Color.White, fontSize = 15.sp, lineHeight = 20.sp,
                    maxLines = if (more) 6 else 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 10.dp).clickable(interactionSource = null, indication = null) { more = !more })
                val views = info?.viewsText?.ifEmpty { null } ?: v.viewsText
                if (more && views.isNotEmpty()) Text(views, color = Color(0xCCFFFFFF), fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            }
            // the buttons down the right, each with its count or word under it, as on YouTube
            Column(Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                RoundAction(if (liked) Sym.ThumbUp.fill else Sym.ThumbUp.outline, tr("Like"), info?.likesText?.ifEmpty { null }, on = liked) { app.store.setInList("likes", full, !liked) }
                RoundAction(if (disliked) Sym.ThumbDown.fill else Sym.ThumbDown.outline, tr("Dislike"), on = disliked) { app.store.setInList("dislikes", full, !disliked) }
                if (!app.store.settings.value.hideComments) RoundAction(Sym.Comment.outline, tr("Comments"), info?.commentsCount?.ifEmpty { null }) { comments = true }
                RoundAction(Sym.Share.outline, tr("Share")) { app.share(v.title, app.shortsLink(v.id)) }
                // the channel's picture last, a rounded square, as YouTube puts the sound's there
                if (avatar.isNotEmpty()) Box(Modifier.padding(top = 2.dp).size(40.dp).clip(Round(10.dp))
                    .background(Color(0x33FFFFFF)).clickable { if (cid.isNotEmpty()) app.go(Screen.Channel(cid, author)) }) {
                    Img(avatar, Modifier.fillMaxSize())
                }
            }
            // a thin bar along the very bottom for how far it has played; it thickens under a finger
            if (mine && st.durationMs > 0) ShortTrack(player, Modifier.align(Alignment.BottomCenter).fillMaxWidth().offset(y = 10.dp))
        }
    }
    if (comments) Sheet(onDismissRequest = { comments = false }) {
        val d = info
        val token = d?.commentsToken
        Box(Modifier.fillMaxWidth().fillMaxHeight(0.7f)) {
            when {
                d == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                token == null -> Text(tr("No comments"), Modifier.align(Alignment.Center))
                else -> CommentsPanel(app, token, d) { comments = false }
            }
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, count: String? = null, on: Boolean = false, onClick: () -> Unit) {
    // turned on: the button gives a little bounce, as YouTube's like does
    val pop = remember { Animatable(1f) }
    var was by remember { mutableStateOf(on) }
    LaunchedEffect(on) {
        if (on && !was) { pop.snapTo(0.7f); pop.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = 500f)) }
        was = on
    }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = { haptic.performHapticFeedback(if (on) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn); onClick() }, modifier = Modifier.size(48.dp).burst(on, Color.White, reach = 0.9f).graphicsLayer { scaleX = pop.value; scaleY = pop.value }.background(Color(0x33000000), CircleShape)) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(28.dp))
        }
        Text(count ?: label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            style = androidx.compose.ui.text.TextStyle(shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), blurRadius = 6f)),
            modifier = Modifier.padding(top = 2.dp))
    }
}

/** one heart of a double-tap like: pops up where the finger was, tilted a little, then floats up and fades */
@Composable
private fun Heart(at: Offset, n: Int, done: () -> Unit) {
    val t = remember { Animatable(0f) }
    val tilt = remember { listOf(-18f, 12f, -8f, 20f, -14f, 6f)[n % 6] }
    LaunchedEffect(Unit) { t.animateTo(1f, tween(800, easing = androidx.compose.animation.core.LinearEasing)); done() }
    val d = LocalDensity.current
    val half = with(d) { 48.dp.toPx() }
    Icon(Sym.Favorite.fill, null, tint = Red, modifier = Modifier.size(96.dp).graphicsLayer {
        val p = t.value
        // in: a spring-like overshoot in the first quarter; out: up and away
        val grow = if (p < 0.25f) { val q = p / 0.25f; 0.4f + 0.8f * q - 0.2f * q * q } else 1f + (p - 0.25f) * 0.25f
        scaleX = grow; scaleY = grow
        rotationZ = tilt
        translationX = at.x - half
        translationY = at.y - half - (if (p > 0.35f) (p - 0.35f) * 260f else 0f)
        alpha = if (p < 0.6f) 1f else (1f - (p - 0.6f) / 0.4f).coerceIn(0f, 1f)
    })
}
