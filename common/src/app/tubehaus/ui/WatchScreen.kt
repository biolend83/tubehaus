package app.tubehaus.ui

import androidx.compose.animation.togetherWith
import app.tubehaus.engine.Dislikes
import app.tubehaus.engine.Details
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.TextButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.data.Store
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Stream
import app.tubehaus.rec.Learn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
fun WatchScreen(app: AppState) {
    val pb = app.playback
    val v = pb.video
    if (v == null) {
        Empty(tr("Nothing is playing"))
        return
    }
    val set = app.store.settings.value
    val token = pb.details?.commentsToken?.takeIf { !set.hideComments }
    val hasRelated = !set.hideRelated || pb.queue.isNotEmpty()
    // the comments open beside (wide) or under (phone) the video, which keeps playing
    var side by remember(v.id) { mutableStateOf(if (hasRelated && set.sideTab != "comments") "next" else "comments") }
    var commentsOpen by remember(v.id) { mutableStateOf(false) }
    // the transcript: a tab beside the video (wide) or a panel over the space under it (phone)
    var transcriptOpen by remember(v.id) { mutableStateOf(false) }
    var descOpen by remember(v.id) { mutableStateOf(false) }
    val hasCaptions = !pb.stream?.captions.isNullOrEmpty()
    // TV: the video plays on this page, beside what's next; OK on the video fills the screen
    // and Back comes back here (it used to fill the screen by itself, which got in the way)
    // which list the mouse wheel moves: the list box or the page (WheelLatch)
    val latch = remember { WheelLatch() }
    androidx.compose.runtime.CompositionLocalProvider(LocalWheelLatch provides latch) {
    BoxWithConstraints(Modifier.fillMaxSize().wheelLatch(latch)) {
        // the 2.0 design: the video's colours, soft, behind the top of the page
        if (LocalLook.current == 3 && !app.platform.tv) Backdrop(v.thumb, Modifier.fillMaxWidth().height(560.dp))
        val tablet = app.platform.touch
        // a tablet held upright stacks like a phone (the video across the top, everything under it);
        // side by side would leave the video small in the middle of a tall screen
        val wide = maxWidth > 840.dp && !(tablet && maxHeight > maxWidth)
        val narrow = maxWidth < 600.dp
        // tablets and TVs: a narrower panel, so the video gets most of the width
        val sideWidth = if (tablet || app.platform.tv) minOf(380.dp, maxWidth * 0.32f) else minOf(420.dp, maxWidth * 0.4f)
        // a tablet held sideways: with room left under the video its details go there, as on the website; without, they
        // are a tab beside it. By 16:9, the tallest the video gets, so nothing moves once its real shape is known (#754)
        val roomUnder = tablet && maxHeight - (maxWidth - sideWidth - 24.dp) * 9f / 16f >= 200.dp
        // a computer: the comments go under the video (the side keeps up next); with up next hidden they stay beside it,
        // and with Settings' "Beside the video: Comments" they're a tab there, shown first (Discord: it did nothing here)
        val focus = set.watchFocus && !tablet && !app.platform.tv
        val deskComments = !tablet && !app.platform.tv && token != null && (focus || (hasRelated && set.sideTab != "comments"))
        // "Only the video" (#434): the comments come when asked for
        var commentsShown by remember(v.id) { mutableStateOf(false) }
        LaunchedEffect(pb.transcriptAsked) {
            if (!pb.transcriptAsked) return@LaunchedEffect
            pb.transcriptAsked = false
            if (wide) { side = "transcript"; transcriptOpen = true } else { commentsOpen = false; transcriptOpen = true }
        }
        if (wide) {
            // theater mode (the desktop, T): the video across the window on black, all the rest under it (#119)
            // followed as state (only this one setting), so the button and T switch it at once
            val theaterOn by remember { app.store.settings.state.map { it.theater }.distinctUntilChanged() }.collectAsState(set.theater)
            val theater = theaterOn && !tablet
            val tallest = maxHeight * 0.78f
            Column(Modifier.fillMaxSize()) {
            // the video's own shape (never taller than 16:9): a wide film fills the width without black bars (#327)
            val ratio = streamRatio(pb.stream)
            // the video fits the height first, narrower with black at the sides in a wide window: at the full
            // width it stood out of this box above and below, and the row under it took the clicks meant
            // for the lower half of the player's buttons
            if (theater) Box(Modifier.fillMaxWidth().heightIn(max = tallest).background(Color.Black), contentAlignment = Alignment.Center) {
                PlayerBox(app, size = Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = true), glowTop = 0.dp)
            }
            // tablets and the desktop: the video and its details on the left; up next or the comments on the right
            Row(Modifier.fillMaxWidth().weight(1f)) {
                if (roomUnder) {
                    // the video stays at the top, and what is under it scrolls
                    Column(Modifier.weight(1f).fillMaxHeight().padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
                        PlayerBox(app, sideGestures = true, round = 12.dp, glowTop = 12.dp)
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 16.dp)) { under(app, v, flush = true) }
                    }
                } else if (tablet) {
                    // tablets: the video as large as the screen allows, with only its title under it;
                    // the description, buttons and channel move into the panel (Details)
                    Column(Modifier.weight(1f).fillMaxHeight().padding(12.dp), verticalArrangement = Arrangement.Center) {
                        PlayerBox(app, sideGestures = true)
                        if (set.underVideo != 2) Text(titleOf(v, app), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 10.dp))
                    }
                } else {
                    // a computer, as YouTube's website: the comments under the video and its details, up next beside
                    val sorts = pb.details?.takeIf { it.commentsToken == token }?.commentSorts ?: emptyList()
                    var sorted by remember(token) { mutableStateOf(token) }
                    val cp = if (deskComments && (!focus || commentsShown)) rememberPager(sorted, { YouTube.comments(sorted ?: "") }, { YouTube.comments(it) }) else null
                    // a scroll bar on each of the two columns (#371)
                    val mainList = androidx.compose.foundation.lazy.rememberLazyListState()
                    // a window wider than the video can be tall: the column no wider than the video, beside up next, so
                    // the video, its details and the comments line up instead of the video leaving a gap (#508)
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopEnd) {
                    LazyColumn((if (theater) Modifier.fillMaxWidth() else Modifier.widthIn(max = tallest * ratio + 40.dp).fillMaxWidth())
                        .let { if (!app.platform.touch) it.scrollBar(mainList) else it }, state = mainList,
                        contentPadding = PaddingValues(start = 24.dp, end = 16.dp, top = 16.dp, bottom = 24.dp)) {
                        // no taller than theater mode's: in a very wide window the full width at 16:9 was taller than the window,
                        // with the player's buttons below the bottom edge (#327)
                        // (the glow stays inside the list's padding and the 30 dp a list lets things stand out at its sides)
                        if (!theater) item { PlayerBox(app, size = Modifier.widthIn(max = tallest * ratio).fillMaxWidth().aspectRatio(ratio), round = 12.dp, glowSide = 44.dp, glowTop = 16.dp) }
                        under(app, v, flush = true)
                        if (deskComments && token != null && focus && !commentsShown) item("cshow") {
                            Box(Modifier.fillMaxWidth().padding(top = 16.dp)) { TextButton(onClick = { commentsShown = true }) { Text(tr("Show comments")) } }
                        } else if (cp != null && token != null) {
                            item("chead") {
                                Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val n = pb.details?.takeIf { it.commentsToken == token }?.commentsCount.orEmpty().takeIf { !set.calm }.orEmpty()
                                    Text(if (n.isEmpty()) tr("Comments") else tr("Comments") + " " + n, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(20.dp))
                                    sorts.forEachIndexed { i, (title, t) ->
                                        val on = if (sorted == token) i == 0 else sorted == t
                                        Chip(on, onClick = { sorted = if (i == 0) token else t }, label = title)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                }
                            }
                            if (cp.items.isEmpty() && cp.loading) items(4) { BoneComment() }
                            if (cp.items.isEmpty() && cp.started && !cp.loading) item { Empty(tr("No comments")) }
                            items(cp.items, key = { "c" + it.id }) { CommentView(app, it) }
                            // keyed on the token too: a page that brought nothing new still asks for the one after (Discord: the
                            // comments stopped early); a page that failed offers to try again instead of ending them
                            if (cp.next != null) item("cmore") {
                                LaunchedEffect(cp.items.size, cp.next) { cp.loadMore() }
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
                            } else if (cp.failed != null) item("cretry") {
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    TextButton(onClick = { cp.retry() }) { Text(tr("Try again")) }
                                }
                            }
                        }
                    }
                    }
                }
                val tabs = buildList {
                    if (hasRelated && !focus) add("next" to tr("Up next"))
                    // with the count, as the phone's panel has it (Discord: a tablet never showed it)
                    if (token != null && !deskComments) add("comments" to (pb.details?.takeIf { it.commentsToken == token }?.commentsCount.orEmpty()
                        .takeIf { it.isNotEmpty() && !set.calm }?.let { tr("Comments") + " " + it } ?: tr("Comments")))
                    if (tablet && !roomUnder && set.underVideo != 2) add("details" to tr("Details"))
                    // the transcript as a tab next to the others; alone (up next and comments hidden) only
                    // when asked for, or it would fill the side of every video with no way to close it
                    if (hasCaptions && (isNotEmpty() || transcriptOpen)) add("transcript" to tr("Transcript"))
                }
                if (tabs.isNotEmpty()) {
                    val shown = side.takeIf { s -> tabs.any { it.first == s } } ?: tabs.first().first
                    Column(Modifier.width(sideWidth).padding(top = 8.dp, end = 8.dp).riseIn(v.id)) {
                        if (tabs.size > 1) {
                            Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((k, label) in tabs) Chip(shown == k, onClick = { side = k }, label = label)
                            }
                        }
                        when {
                            shown == "comments" && token != null -> Comments(app, token)
                            shown == "details" -> LazyColumn(Modifier.fillMaxSize()) { item { Info(app, v) } }
                            shown == "transcript" -> TranscriptPanel(app, if (tabs.size == 1) ({ transcriptOpen = false }) else null)
                            else -> {
                                val sideList = androidx.compose.foundation.lazy.rememberLazyListState()
                                val bar = !app.platform.touch
                                LazyColumn(Modifier.fillMaxSize().let { if (bar) it.scrollBar(sideList) else it }, state = sideList,
                                    contentPadding = PaddingValues(end = if (bar) BAR_ROOM else 0.dp)) { related(app, big = false, thumb = if (sideWidth < 340.dp) 128.dp else 200.dp) }
                            }
                        }
                    }
                }
            }
            }
        } else {
            // phones: pull the video down and the whole page follows the finger, shrinking toward the
            // corner as it goes, as YouTube's page folds into its mini player; let go past a quarter
            // of the screen (or with a flick) and it drops into the mini player, otherwise it springs back
            val scope = rememberQuietScope()
            val pull = remember(v.id) { Animatable(0f) }
            val tall = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            Column(Modifier.fillMaxSize().graphicsLayer {
                val f = (pull.value / tall).coerceIn(0f, 1f)
                translationY = pull.value * 0.85f
                val k = 1f - 0.45f * f
                scaleX = k; scaleY = k
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.95f, 0f)
                alpha = 1f - 0.7f * f
            }) {
                PlayerBox(app,
                    onPull = { dy -> scope.launch { pull.snapTo((pull.value + dy).coerceAtLeast(0f)) } },
                    onPullEnd = { speed ->
                        scope.launch {
                            if (pull.value > tall * 0.25f || (speed > 1200f && pull.value > 24f)) {
                                pull.animateTo(tall, tween(Motion.SHORT + 40, easing = Motion.emphasizedOut))
                                app.back()
                            } else pull.animateTo(0f, androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 500f))
                        }
                    })
                Box(Modifier.fillMaxSize().riseIn(v.id)) {
                    LazyColumn(Modifier.fillMaxSize()) {
                        under(app, v, openDescription = { commentsOpen = false; transcriptOpen = false; descOpen = true })
                        if (token != null) item { CommentsTeaser(token, app.playback.details?.commentsCount.orEmpty().takeIf { !app.store.settings.value.calm }.orEmpty()) { commentsOpen = true } }
                        // phones: full-width cards; an upright tablet: rows with a larger picture
                        if (narrow) related(app, big = true) else related(app, big = false, thumb = 240.dp)
                    }
                    // the comments slide up over the space under the video, as on YouTube, and back
                    // down when closed; the video keeps playing above
                    androidx.compose.animation.AnimatedVisibility(
                        commentsOpen && token != null,
                        enter = androidx.compose.animation.slideInVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { it } +
                            androidx.compose.animation.fadeIn(tween(Motion.SHORT)),
                        exit = androidx.compose.animation.slideOutVertically(tween(Motion.SHORT + 50, easing = Motion.emphasizedOut)) { it } +
                            androidx.compose.animation.fadeOut(tween(Motion.SHORT + 50)),
                    ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            if (token != null) CommentsPanel(app, token) { commentsOpen = false }
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        transcriptOpen && hasCaptions,
                        enter = androidx.compose.animation.slideInVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { it } +
                            androidx.compose.animation.fadeIn(tween(Motion.SHORT)),
                        exit = androidx.compose.animation.slideOutVertically(tween(Motion.SHORT + 50, easing = Motion.emphasizedOut)) { it } +
                            androidx.compose.animation.fadeOut(tween(Motion.SHORT + 50)),
                    ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            TranscriptPanel(app) { transcriptOpen = false }
                        }
                    }
                    // the description as on a phone: over the space under the video, which stays in sight
                    androidx.compose.animation.AnimatedVisibility(
                        descOpen,
                        enter = androidx.compose.animation.slideInVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { it } +
                            androidx.compose.animation.fadeIn(tween(Motion.SHORT)),
                        exit = androidx.compose.animation.slideOutVertically(tween(Motion.SHORT + 50, easing = Motion.emphasizedOut)) { it } +
                            androidx.compose.animation.fadeOut(tween(Motion.SHORT + 50)),
                    ) {
                        PullDown({ descOpen = false }) { grip -> DescriptionPanel(app, v, grip) { descOpen = false } }
                    }
                }
            }
        }
    }
    }
}

/**
 * The player's shape on the watch page (#327): the video's own width to height, but never taller than 16:9.
 * A film at 2.39:1 fills the width without black bars above and below, as on YouTube's website; 4:3 and
 * upright videos keep 16:9 with black at the sides, as there. 16:9 until the stream's size is known.
 */
internal fun videoRatio(w: Int, h: Int): Float = if (w > 0 && h > 0) maxOf(16f / 9f, w.toFloat() / h) else 16f / 9f

/** [videoRatio] of the stream playing (its first format that has a size); 16:9 without one */
internal fun streamRatio(s: Stream?): Float = s?.video?.firstOrNull { it.width > 0 && it.height > 0 }.let { videoRatio(it?.width ?: 0, it?.height ?: 0) }

@Composable
internal fun PlayerBox(
    app: AppState, sideGestures: Boolean = false, onPull: ((Float) -> Unit)? = null, onPullEnd: ((Float) -> Unit)? = null,
    // in the phone's watch sheet: the sheet sizes the box (it shrinks into the mini player) and moves it
    sheet: Modifier? = null, controls: Boolean = true,
    // the box's size in place of the full width at the video's shape (theater mode fits it to a height)
    size: Modifier? = null,
    // its corners, and how far Ambient mode's glow may reach beside and above it before something cuts it off
    round: androidx.compose.ui.unit.Dp = 0.dp, glowSide: androidx.compose.ui.unit.Dp? = null, glowTop: androidx.compose.ui.unit.Dp? = null,
) {
    val pb = app.playback
    val st by app.player.state.calmState()
    val touch = app.platform.touch
    // Ambient mode: in the dark theme the video's colours glow around it, a fresh frame each second
    val showing = pb.error == null && !pb.loading && st.videoId == pb.playingId
    val ambient = app.store.settings.state.collectAsState().value.ambientOn(app) && MaterialTheme.colorScheme.background.luminance() < 0.3f
    var glow by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(ambient && showing, st.videoId) {
        glow = null
        if (!ambient || !showing) return@LaunchedEffect
        while (true) {
            app.player.frame()?.let { glow = it }
            // paused: the picture only changes when you seek
            delay(if (app.player.state.value.playing) 1000 else 2500)
        }
    }
    Box(
        (sheet ?: size ?: Modifier.fillMaxWidth().aspectRatio(streamRatio(pb.stream))).ambientGlow(glow, glowSide, glowTop)
            .let { if (round > 0.dp) it.clip(Round(round)) else it }.background(Color.Black)
            // touch screens: swipe the video down to keep it playing in the mini player and go back,
            // up to watch it full screen (#64)
            .pointerInput(touch, sheet != null) {
                if (!touch || sheet != null) return@pointerInput
                var pulled = 0f
                // how fast the finger was moving when it let go (pixels a second), for a flick
                var speed = 0f
                var last = 0L
                detectVerticalDragGestures(
                    onDragStart = { pulled = 0f; speed = 0f; last = 0L },
                    onVerticalDrag = { change, dy ->
                        change.consume()
                        val t = change.uptimeMillis
                        if (last != 0L && t > last) speed = 0.6f * speed + 0.4f * (dy * 1000f / (t - last))
                        last = t
                        pulled += dy
                        // the page follows the finger down (not up: up is full screen)
                        if (onPull != null && (pulled > 0f || dy < 0f)) onPull(if (pulled > 0f) dy else 0f)
                    },
                    onDragCancel = { onPullEnd?.invoke(0f) },
                    onDragEnd = {
                        when {
                            pulled < -60.dp.toPx() -> { onPull?.invoke(-10_000f); app.setFull(true) }
                            onPullEnd != null -> onPullEnd(speed)
                            pulled > 80.dp.toPx() -> app.back()
                        }
                    },
                )
            },
    ) {
        val v = pb.video
        when {
            pb.error != null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(pb.error!!, color = Color.White, textAlign = TextAlign.Center)
                if (pb.errorAge) Button(onClick = { app.platform.openExternal("https://www.youtube.com/watch?v=" + (v?.id ?: "")) },
                    modifier = Modifier.padding(top = 12.dp)) { Text(tr("Open on YouTube")) }
                else Button(onClick = { pb.retry() }, modifier = Modifier.padding(top = 12.dp)) { Text(tr("Try again")) }
                // a playback method picked by hand that fails here: no controls to change it back from, so here too (#563)
                if (app.store.settings.value.playMethod.isNotEmpty()) androidx.compose.material3.TextButton(onClick = { pb.playWith("") }) {
                    Text(tr("Playback method") + ": " + tr("Auto"), color = Color.White)
                }
                // a VPN YouTube walls off: leave TubeHaus out of it (most VPN apps can), or play through your own server
                if (pb.errorWall) {
                    Text(tr("Most VPN apps can leave chosen apps out (split tunnelling): leave TubeHaus out and it plays while the VPN stays on. With your own TubeHaus server connected, it plays through the server instead."),
                        color = Color.White.copy(alpha = 0.75f), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                    if (app.platform.canVpnSettings) androidx.compose.material3.TextButton(onClick = { app.platform.openVpnSettings() }) { Text(tr("VPN settings"), color = Color.White) }
                    if (!ServerVideo.on) androidx.compose.material3.TextButton(onClick = { app.go(Screen.Settings) }) { Text(tr("Connect a TubeHaus server"), color = Color.White) }
                }
            }
            !showing -> {
                if (v != null && !app.store.settings.value.hideThumbs) Img(v.thumbHigh, Modifier.fillMaxSize())
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }
            else -> VideoArea(app, Modifier.fillMaxSize(), sideGestures = sideGestures, controls = controls)
        }
        // while loading there are no controls yet: keep a way back
        if (controls && !showing) {
            IconButton(onClick = { app.back() }, modifier = Modifier.align(Alignment.TopStart)) {
                Icon(Sym.ArrowBack.fill, tr("Back"), tint = Color.White)
            }
        }
    }
    if (sheet == null) PlayerNotes(app)
}

/** what the player has to say under the video: an error, or no sound */
@Composable
internal fun PlayerNotes(app: AppState) {
    val st by app.player.state.calmState()
    if (app.playback.playerError(st) == null) st.error?.let {
        Text(tr(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
    }
    st.soundIssue?.let { Text(tr(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
}

/**
 * Draws [frame] (a small blurred picture of the video) stretched past the edges of what follows,
 * fading out a little way above and to the sides ([top], [side]: no further than that) and further below; each new
 * frame fades in over the last one.
 */
@Composable
internal fun Modifier.ambientGlow(frame: ImageBitmap?, side: androidx.compose.ui.unit.Dp? = null, top: androidx.compose.ui.unit.Dp? = null): Modifier {
    var last by remember { mutableStateOf<ImageBitmap?>(null) }
    var now by remember { mutableStateOf<ImageBitmap?>(null) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(frame) {
        if (frame === now) return@LaunchedEffect
        last = now
        now = frame
        fade.snapTo(0f)
        fade.animateTo(1f, tween(900))
    }
    if (last == null && now == null) return this
    return drawBehind {
        val w = size.width
        val h = size.height
        val dx = minOf(w * 0.12f, side?.toPx() ?: Float.MAX_VALUE)
        val area = Rect(-dx, -minOf(h * 0.3f, top?.toPx() ?: Float.MAX_VALUE), w + dx, h * 1.8f)
        val p = fade.value
        drawIntoCanvas { c ->
            c.saveLayer(area, Paint())
            fun img(b: ImageBitmap?, alpha: Float) {
                if (b == null || alpha <= 0f) return
                drawImage(b, IntOffset.Zero, IntSize(b.width, b.height), IntOffset(area.left.toInt(), area.top.toInt()),
                    IntSize(area.width.toInt(), area.height.toInt()), alpha = alpha * 0.6f, filterQuality = FilterQuality.Low)
            }
            img(last, 1f - p)
            img(now, p)
            // fade toward the edges: down, then across
            drawRect(
                Brush.verticalGradient(
                    0f to Color.Transparent, (-area.top / area.height) to Color.Black,
                    ((h - area.top) / area.height) to Color.Black, 1f to Color.Transparent,
                    startY = area.top, endY = area.bottom,
                ),
                area.topLeft, area.size, blendMode = BlendMode.DstIn,
            )
            drawRect(
                Brush.horizontalGradient(
                    0f to Color.Transparent, (-area.left / area.width) to Color.Black,
                    ((w - area.left) / area.width) to Color.Black, 1f to Color.Transparent,
                    startX = area.left, endX = area.right,
                ),
                area.topLeft, area.size, blendMode = BlendMode.DstIn,
            )
            c.restore()
        }
    }
}

@Composable
private fun Info(app: AppState, v: Video, flush: Boolean = false, openDescription: (() -> Unit)? = null) {
    val pb = app.playback
    val d = pb.details
    val lib by app.store.lib.state.collectAsState()
    val calm = app.store.settings.value.calm
    val hidden = app.store.settings.state.collectAsState().value.hideUnder
    fun has(part: String) = part !in hidden
    var sheet by remember(v.id) { mutableStateOf(false) }
    var open by remember(v.id) { mutableStateOf(false) }
    val viewsText = d?.viewsText?.takeIf { it.isNotEmpty() } ?: v.views.takeIf { it > 0 }?.let { tr("{n} views").replace("{n}", compact(it)) } ?: ""
    val line = listOfNotNull(
        viewsText.takeIf { !calm && has("views") },
        d?.publishedText?.takeIf { has("date") },
    ).filter { it.isNotEmpty() }.joinToString("  ")
    val desc = pb.stream?.description?.takeIf { has("description") } ?: ""
    // a computer (not a phone or a tablet) lays it out as YouTube's website does: a larger title, a
    // larger channel line, and the views, date and the start of the description in a grey box below
    // flush: beside the up-next panel, where the page's margin already lines it up with the video
    val desk = !LocalCompact.current && !app.platform.touch
    Column(Modifier.padding(horizontal = if (flush) 0.dp else 12.dp, vertical = 10.dp)) {
        if (desk) {
            if (has("title")) SelectionContainer {
                Text(titleOf(v, app), fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        } else {
            // the title and one quiet line under it; either opens the description
            Column(Modifier.fillMaxWidth().clip(Round(8.dp)).clickable { if (openDescription != null) openDescription() else sheet = true }) {
                // the next video's title comes up in place of the last one's (autoplay, a related video opened)
                if (has("title")) androidx.compose.animation.AnimatedContent(v.id to titleOf(v, app), transitionSpec = {
                    (androidx.compose.animation.fadeIn(tween(Motion.MEDIUM)) + androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(0.85f, 300f)) { it / 3 })
                        .togetherWith(androidx.compose.animation.fadeOut(tween(Motion.SHORT)))
                        .using(androidx.compose.animation.SizeTransform(clip = false))
                }, contentKey = { it.first }, label = "title") { (_, t) ->
                    Text(t, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, lineHeight = 28.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    // always there (the description may still be loading, or be empty: the page still has the date,
                    // the chapters and the links)
                    Text(tr("...more"), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
        // the channel and its subscribe button side by side, then the buttons
        val showSub = v.channelId.isNotEmpty() && has("subscribe")
        if (has("channel") || showSub) Row(Modifier.fillMaxWidth().padding(top = 14.dp).clip(Round(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (has("channel")) {
                val open = { if (v.channelId.isNotEmpty()) app.go(Screen.Channel(v.channelId, v.author)) }
                Avatar(d?.avatar?.ifEmpty { null } ?: v.avatar.ifEmpty { null } ?: lib.subs[v.channelId]?.thumb ?: "", if (desk) 44 else 42, Modifier.clickable { open() })
                Column(Modifier.weight(1f, fill = !desk).padding(start = if (desk) 12.dp else 10.dp).clickable { open() }) {
                    Text(v.author, style = if (desk) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!calm && has("subscribers") && !d?.subsText.isNullOrEmpty())
                        Text(d!!.subsText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                Spacer(Modifier.width(if (desk) 24.dp else 12.dp))
            }
            if (showSub) SubscribeButton(v.channelId, v.author, d?.avatar?.ifEmpty { null } ?: v.avatar, app)
        }
        Actions(app, v, ::has)
        // a phone with chapters: the one playing in a row of its own, as YouTube's app; a tap opens the list
        if (!desk && app.playback.chapters.isNotEmpty()) {
            val chs = app.playback.chapters
            val i by app.player.state.atPosition(chs) { pos -> chs.indexOfLast { it.startMs <= pos }.coerceAtLeast(0) }
            val ch = chs[i]
            Row(Modifier.fillMaxWidth().padding(top = 12.dp).clip(Round(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable { if (openDescription != null) openDescription() else sheet = true }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (ch.thumb.isNotEmpty()) Img(ch.thumb, Modifier.width(64.dp).aspectRatio(16f / 9f).clip(Round(8.dp)))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(tr("Chapter") + " ${i + 1}/${chs.size} · " + durationMs(ch.startMs), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    Text(ch.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Sym.ChevronRight.outline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // a phone: the numbers and the start of the description in a soft card; a tap opens all of it
        if (!desk && desc.isNotEmpty()) Column(
            Modifier.fillMaxWidth().padding(top = 12.dp).clip(Round(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable { if (openDescription != null) openDescription() else sheet = true }.padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            Text(tr("...more"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
        }
        // a computer opens the description in place, as YouTube's website does (a sheet from the bottom
        // in the middle of a wide window looked like a phone's); "Show less" folds it back
        if (desk && (line.isNotEmpty() || desc.isNotEmpty())) Column(
            Modifier.fillMaxWidth().padding(top = 14.dp).clip(Round(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .let { if (open) it else it.clickable { open = true } }
                .animateContentSize(tween(Motion.MEDIUM, easing = Motion.standard))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, maxLines = 1)
            if (desc.isNotEmpty()) {
                if (!open) {
                    // its links already marked, as on YouTube's website; a click beside them opens the rest
                    LinkedText(desc, app, maxLines = 3, onTime = { s -> app.player.seekTo(s * 1000L) })
                    Text(tr("...more"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp))
                } else {
                    SelectionContainer {
                        LinkedText(desc, app, Modifier.fillMaxWidth().padding(top = 2.dp), onTime = { s -> app.player.seekTo(s * 1000L) })
                    }
                    ChapterCards(app, Modifier.padding(top = 20.dp)) {}
                    MusicCards(app, Modifier.padding(top = 20.dp)) {}
                    Text(tr("Show less"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 16.dp).clip(Round(6.dp)).clickable { open = false }.padding(vertical = 2.dp))
                }
            }
        }
    }
    if (sheet) DescriptionSheet(app, v, viewsText) { sheet = false }
}

/** The description in a sheet from the bottom: the title, the channel, likes, views and date, then the full text. */
@Composable
private fun DescriptionSheet(app: AppState, v: Video, viewsText: String, onClose: () -> Unit) {
    // open all the way at once, as the player's settings sheet does
    Sheet(onDismissRequest = onClose) {
        DescriptionBody(app, v, viewsText, onClose)
    }
}

/** The description over the space under the video on a phone, as the comments: the video keeps playing above. */
@Composable
internal fun DescriptionPanel(app: AppState, v: Video, handle: Modifier, onClose: () -> Unit) {
    val d = app.playback.details
    val viewsText = d?.viewsText?.takeIf { it.isNotEmpty() } ?: v.views.takeIf { it > 0 }?.let { tr("{n} views").replace("{n}", compact(it)) } ?: ""
    Column(Modifier.fillMaxSize()) {
        // the same small grip as the comments' panel; the header drags it down
        Box(Modifier.fillMaxWidth().then(handle).padding(top = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).clip(Round(2.dp)).background(MaterialTheme.colorScheme.outline))
        }
        Row(Modifier.fillMaxWidth().then(handle).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Description"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose) { Icon(Sym.Close.fill, tr("Close")) }
        }
        HorizontalDivider()
        // the time links jump in the video and leave the panel open, the video being in sight
        DescriptionBody(app, v, viewsText, onClose, Modifier.padding(top = 12.dp), closeOnTime = false)
    }
}

@Composable
private fun DescriptionBody(app: AppState, v: Video, viewsText: String, onClose: () -> Unit, modifier: Modifier = Modifier, closeOnTime: Boolean = true) {
    val d = app.playback.details
    val calm = app.store.settings.value.calm
    val desc = app.playback.stream?.description ?: ""
    run {
        LazyColumn(Modifier.fillMaxWidth().then(modifier).padding(horizontal = 16.dp)) {
            item {
                // the title can be copied too, as the description under it (#72)
                SelectableInSheet(app) { Text(v.title, style = MaterialTheme.typography.titleLarge) }
                if (v.author.isNotEmpty()) Row(
                    Modifier.padding(vertical = 12.dp).clip(Round(8.dp))
                        .clickable { onClose(); if (v.channelId.isNotEmpty()) app.go(Screen.Channel(v.channelId, v.author)) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(d?.avatar?.ifEmpty { null } ?: v.avatar.ifEmpty { null } ?: app.store.lib.value.subs[v.channelId]?.thumb ?: "", 28)
                    Text(v.author, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 10.dp))
                }
                // likes, views and the date side by side, the numbers large
                val stats = listOfNotNull(
                    d?.likesText?.takeIf { it.isNotEmpty() && !calm }?.let { it to tr("Likes") },
                    (if (v.views > 0) compact(v.views) else viewsText).takeIf { it.isNotEmpty() && !calm }?.let { it to tr("Views") },
                    d?.publishedText?.takeIf { it.isNotEmpty() }?.let { it to tr("Uploaded") },
                )
                // each in a card of its own, side by side as one segmented group
                if (stats.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(IntrinsicSize.Min).clip(Round(20.dp)),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for ((big, small) in stats) Column(
                        Modifier.weight(1f).fillMaxHeight().clip(Round(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 8.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                    ) {
                        Text(big, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(small, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1)
                    }
                }
                // links open, #tags search, and a time like 3:25 jumps there in the video
                if (desc.isNotEmpty()) SelectableInSheet(app) {
                    LinkedText(desc, app,
                        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 32.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, Round(20.dp)).padding(16.dp),
                        onTime = { s -> app.player.seekTo(s * 1000L); if (closeOnTime) onClose() })
                }
            }
            // the chapters as cards in a row, as under YouTube's description; a tap jumps there
            if (app.playback.chapters.isNotEmpty()) item { ChapterCards(app, Modifier.padding(bottom = 32.dp)) { if (closeOnTime) onClose() } }
            // the songs YouTube names in it (#491); a tap plays them as music
            if (app.playback.videoMusic.isNotEmpty()) item { MusicCards(app, Modifier.padding(bottom = 32.dp)) { if (closeOnTime) onClose() } }
        }
    }
}

/** The chapters as cards in a row, as under YouTube's description; a click jumps there. */
@Composable
private fun ChapterCards(app: AppState, modifier: Modifier, after: () -> Unit) {
    val chapters = app.playback.chapters
    if (chapters.isEmpty()) return
    Column(modifier) {
        Text(tr("Chapters"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
        LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(chapters) { c ->
                // the chapter playing now framed in the accent colour; the start time on the picture, as YouTube
                val now by app.player.state.atPosition(chapters, c) { pos -> chapters.lastOrNull { it.startMs <= pos } === c }
                Column(Modifier.width(168.dp).clip(Round(16.dp))
                    .background(if (now) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { app.player.seekTo(c.startMs); after() }.padding(if (now) 6.dp else 0.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(Round(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                        if (c.thumb.isNotEmpty()) Img(c.thumb, Modifier.fillMaxSize())
                        Text(durationMs(c.startMs), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(Alignment.BottomStart).padding(6.dp).background(Color(0xCC000000), Round(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                    Text(c.title, style = MaterialTheme.typography.bodyMedium, fontWeight = if (now) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp))
                }
            }
        }
    }
}

/**
 * Like ([like]) or dislike a video, or take it back when it already is: one cancels the other, and
 * the first press tells the recommendations about the channel. Under the video and over it in full
 * screen. true when it is now liked or disliked.
 */
fun vote(store: Store, v: Video, like: Boolean): Boolean {
    val list = if (like) "likes" else "dislikes"
    val on = !store.inList(list, v.id)
    store.setInList(list, v, on)
    if (on) Learn.nudgeChannel(store, v.channelId, v.author, if (like) 1.0 else -1.5)
    return on
}

/**
 * The buttons under the video: like (with its count) and dislike in one pill, then watch later,
 * save, share, download and next, whichever Settings → Under the video keeps.
 */
@Composable
private fun Actions(app: AppState, v: Video, has: (String) -> Boolean) {
    val pb = app.playback
    val lib by app.store.lib.state.collectAsState()
    val liked = lib.likes.any { it.id == v.id }
    val disliked = v.id in lib.dislikes
    val saved = lib.wl.any { it.id == v.id }
    var pick by remember { mutableStateOf(false) }
    val calm = app.store.settings.value.calm
    // the dislike count YouTube hides: Return YouTube Dislike's estimate
    var votes by remember(v.id) { mutableStateOf<Dislikes.Votes?>(null) }
    val showVotes = app.store.settings.value.showDislikes && !calm
    if (showVotes) LaunchedEffect(v.id) { votes = Dislikes.votes(v.id) }
    // the thumb pops when you press it, as on YouTube: squeezed, then springing past its size and back
    val scope = rememberQuietScope()
    val upPop = remember { Animatable(1f) }
    val downPop = remember { Animatable(1f) }
    fun pop(a: Animatable<Float, androidx.compose.animation.core.AnimationVector1D>) = scope.launch {
        a.animateTo(0.7f, tween(80))
        a.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.35f, stiffness = 500f))
    }
    LazyRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (has("likes")) item {
          // a like sends a small burst out round the pill
          Box(Modifier.burst(liked, MaterialTheme.colorScheme.primary, count = 12, reach = 1.4f).clip(Round(22.dp))) {
            val lc = MaterialTheme.colorScheme
            Row(Modifier.height(44.dp).background(if (liked) lc.primary else lc.secondaryContainer),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.fillMaxHeight().tvClickable(Round(20.dp), sink = 0.94f) {
                    if (vote(app.store, v, like = true)) pop(upPop)
                }.padding(start = 12.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (liked) Sym.ThumbUp.fill else Sym.ThumbUp.outline, tr("Like"), tint = if (liked) lc.onPrimary else lc.onSecondaryContainer, modifier = Modifier.size(20.dp).graphicsLayer { scaleX = upPop.value; scaleY = upPop.value; rotationZ = (1f - upPop.value) * -40f })
                    // YouTube's count; where the channel hides it, the estimate
                    val n = pb.details?.likesText?.takeIf { !calm && it.any(Char::isDigit) }
                        ?: votes?.likes?.takeIf { showVotes && it > 0 }?.let(::compact) ?: pb.details?.likesText?.takeIf { !calm } ?: ""
                    // the count rolls over when your like adds to it, as a counter
                    if (n.isNotEmpty()) RollingText(n, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = if (liked) lc.onPrimary else lc.onSecondaryContainer, modifier = Modifier.padding(start = 6.dp))
                }
                Box(Modifier.width(1.dp).height(20.dp).background((if (liked) lc.onPrimary else lc.onSecondaryContainer).copy(alpha = 0.3f)))
                Box(Modifier.fillMaxHeight().tvClickable(Round(20.dp), sink = 0.94f) {
                    if (vote(app.store, v, like = false)) pop(downPop)
                }.padding(start = 10.dp, end = 12.dp), contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (disliked) Sym.ThumbDown.fill else Sym.ThumbDown.outline, tr("Dislike"), tint = if (liked) lc.onPrimary else lc.onSecondaryContainer, modifier = Modifier.size(20.dp).graphicsLayer { scaleX = downPop.value; scaleY = downPop.value })
                        val d = votes?.dislikes?.takeIf { showVotes }
                        if (d != null) Text(compact(d), style = MaterialTheme.typography.labelLarge, color = if (liked) lc.onPrimary else lc.onSecondaryContainer, modifier = Modifier.padding(start = 6.dp))
                    }
                }
            }
          }
        }
        if (has("later")) item { ActionChip(if (saved) Sym.WatchLater.fill else Sym.WatchLater.outline, tr("Watch later"), on = saved) { app.store.setInList("wl", v, !saved) } }
        if (has("save")) item { ActionChip(Sym.LibraryAdd.outline, tr("Save")) { pick = true } }
        if (has("share")) item { ActionChip(Sym.Share.outline, tr("Share")) { app.share(v.title, app.videoLink(v.id)) } }
        // nearby devices: carry on with this video on the TV or the computer
        if (app.store.settings.value.nearby && app.near.available) item {
            var open by remember { mutableStateOf(false) }
            ActionChip(Sym.Cast.outline, tr("Other device")) { open = true }
            if (open) SendToDialog(app, v) { open = false }
        }
        if (has("download") && !v.live && app.platform.canDownload) item { DownloadChip(app, v) }
        if (!pb.stream?.captions.isNullOrEmpty() && !app.platform.tv) item { ActionChip(Sym.Transcript.outline, tr("Transcript")) { pb.transcriptAsked = true } }
    }
    if (pick) PlaylistPicker(v, app) { pick = false }
}

/** Download → the percentage while it saves → Downloaded (it plays without internet) */
@Composable
private fun DownloadChip(app: AppState, v: Video) {
    val saved by app.offline.saved.collectAsState()
    val p = app.offline.progress[v.id]
    when {
        v.id in saved.items -> ActionChip(Sym.DownloadDone.fill, tr("Downloaded"), on = true) { app.go(Screen.Downloads) }
        p != null -> ActionChip(Sym.Downloading.outline, "${(p * 100).toInt()}%") { app.go(Screen.Downloads) }
        else -> ActionChip(Sym.Download.outline, tr("Download")) { app.offline.asking = v }
    }
}

/** A grey pill, 36dp tall: an icon and a short label */
@Composable
private fun ActionChip(icon: ImageVector, label: String, on: Boolean = false, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.height(44.dp).tvClickable(Round(22.dp), sink = 0.94f, onClick = onClick).clip(Round(22.dp))
            .background(if (on) c.primary else c.secondaryContainer).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (on) c.onPrimary else c.onSecondaryContainer
        Icon(icon, null, Modifier.size(20.dp), tint = fg)
        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
    }
}

/** What sits under the video, by Settings → Under the video: everything, only the title, or nothing. */
internal fun LazyListScope.under(app: AppState, v: Video, flush: Boolean = false, openDescription: (() -> Unit)? = null) {
    when (app.store.settings.value.underVideo) {
        0 -> { item { Info(app, v, flush, openDescription) } }
        1 -> item {
            Text(titleOf(v, app), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
        }
    }
    // a live stream's chat (or its replay), folded under the details
    app.playback.details?.takeIf { it.chatToken != null && !app.store.settings.value.hideComments }?.let { d ->
        item(key = "chat" + d.chatToken) { LiveChat(app, d.chatToken!!, d.chatReplay) }
    }
}
