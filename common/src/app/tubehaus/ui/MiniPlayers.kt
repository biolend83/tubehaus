package app.tubehaus.ui

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTransformGestures
import app.tubehaus.engine.YouTube
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The bar above the tabs while a video plays and you look at something else. */
/** The desktop's mini player: the playing video, small, over the page; a click goes back to it. */
@Composable
internal fun FloatingPlayer(
    app: AppState, move: (Offset, IntSize) -> Unit,
    /** let go after a drag: where it settles (tucked at a side, closed when pulled down); null keeps it where it is */
    release: ((IntSize) -> Unit)? = null, docked: Boolean = false, undock: (IntSize) -> Unit = {},
) {
    val v = app.playback.video ?: return
    val st by app.player.state.collectAsState()
    val set by app.store.settings.state.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    val touch = app.platform.touch
    // its width: pulled by the corner handle or pinched (Discord: "resizable, as YouTube's"), kept for next time
    val usual = if (touch) 220 else 360
    var widthDp by remember { mutableStateOf((if (set.miniWidth > 0) set.miniWidth else usual).toFloat()) }
    val minW = if (touch) 160f else 240f
    val maxW = if (touch) 400f else 720f
    fun keep() { val w = widthDp.toInt(); if (w != app.store.settings.value.miniWidth) app.store.settings.update { it.copy(miniWidth = w) } }
    // the video alone: its buttons show on a tap, over the picture
    val bare = !set.miniDetails
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(shown, st.playing) { if (shown && st.playing) { kotlinx.coroutines.delay(3000); shown = false } }
    val dens = androidx.compose.ui.platform.LocalDensity.current
    var moved by remember { mutableStateOf(false) }
    Surface(
        // drag it anywhere by the picture or the title; a click (no drag) still opens the video; two fingers resize it
        Modifier.width(widthDp.dp).onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) widthDp = (widthDp * zoom).coerceIn(minW, maxW)
                    if (pan != Offset.Zero) { moved = true; move(pan, size) }
                }
            }
            .pointerInput(release) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false); moved = false
                    do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed })
                    keep()
                    if (moved) release?.invoke(size)
                }
            }
            .graphicsLayer { alpha = if (docked) 0.85f else 1f },
        shape = Round(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 8.dp,
    ) {
        Column {
            val song = app.playback.song
            val open = { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }
            // the video's shape as on the watch page: a wide film without black bars above and below (#327)
            Box(Modifier.fillMaxWidth().aspectRatio(streamRatio(app.playback.stream)).background(Color.Black)) {
                if (song != null && !app.playback.withVideo) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SongCover(song, Modifier.fillMaxHeight(), round = 0)
                }
                else if (st.videoId == v.id) app.player.View(Modifier.fillMaxSize())
                else if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.fillMaxSize())
                // a clear layer over the picture: the phone's video view took the touches itself, so the small
                // window couldn't be dragged by it; here a drag moves it and a tap opens or shows its buttons
                Box(Modifier.fillMaxSize().clickable(interactionSource = null, indication = null) { if (docked) undock(size) else if (bare && !shown) shown = true else open() })
                // the line fills from the left and previous sits left of next in every language, as on the player (#390)
                if (st.durationMs > 0) TimeLtr { Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                    Box(Modifier.fillMaxWidth((st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)).height(3.dp).background(Red))
                } }
                if (bare && shown) Box(Modifier.fillMaxSize().background(Color(0x66000000))) {
                    CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides Color.White) {
                        IconButton(onClick = { app.playback.close() }, modifier = Modifier.align(Alignment.TopEnd)) { Icon(Sym.Close.fill, tr("Close")) }
                        TimeLtr { Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                            if (song != null) IconButton(onClick = { app.playback.previous() }) { Icon(Sym.SkipPrevious.fill, tr("Previous")) }
                            IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                                Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"), Modifier.size(36.dp))
                            }
                            if (song != null) IconButton(onClick = { app.playback.skipNext() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
                        } }
                    }
                }
                // the corner to pull: up and left grows it (it sits in the bottom right corner)
                Box(Modifier.align(Alignment.TopStart).size(28.dp).pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { keep() }) { c, d ->
                        c.consume()
                        widthDp = (widthDp - with(dens) { d.x.toDp().value }).coerceIn(minW, maxW)
                    }
                }) {
                    Box(Modifier.padding(5.dp).size(10.dp).background(Color(0x99FFFFFF), Round(topStart = 10.dp)))
                }
            }
            if (!bare) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp).clickable { open() }) {
                    Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                TimeLtr { Row(verticalAlignment = Alignment.CenterVertically) {
                    if (song != null && widthDp >= 300f) IconButton(onClick = { app.playback.previous() }) { Icon(Sym.SkipPrevious.fill, tr("Previous")) }
                    IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                        Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
                    }
                    if (song != null && widthDp >= 300f) IconButton(onClick = { app.playback.skipNext() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
                } }
                IconButton(onClick = { app.playback.close() }) { Icon(Sym.Close.fill, tr("Close")) }
            }
        }
    }
}

/** the TubeHaus Discord server (Settings → About has it too) */
const val DISCORD = "https://discord.gg/GX88xUZMgm"

@Composable
internal fun MiniPlayer(app: AppState) {
    val v = app.playback.video ?: return
    val song = app.playback.song
    val st by app.player.state.collectAsState()
    val tone = rememberCoverTone(song)
    // as YouTube's: swipe it up to open it, sideways to close it (a song too); it follows the finger and
    // fades as it goes, and let go early it slides back
    val scope = rememberQuietScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val slide = remember(v.id) { Animatable(0f) }
    var wide by remember { mutableStateOf(1f) }
    // flat only on YouTube's flat tab bar: a floating card stays on the floating bar
    val barPick = app.store.settings.state.collectAsState().value.phoneBar
    val ytMini = !app.platform.tv && (barPick == "yt" || (barPick == "" && LocalLook.current == 4))
    Column(Modifier.fillMaxWidth().onSizeChanged { wide = it.width.toFloat().coerceAtLeast(1f) }
        .graphicsLayer { translationX = slide.value; alpha = 1f - (kotlin.math.abs(slide.value) / wide).coerceIn(0f, 1f) * 0.9f }
        .pointerInput(v.id) {
            var up = 0f
            detectDragGestures(
                onDragStart = { up = 0f },
                onDrag = { change, d ->
                    change.consume()
                    up += d.y
                    scope.launch { slide.snapTo(slide.value + d.x) }
                },
                onDragCancel = { scope.launch { slide.animateTo(0f, tween(Motion.SHORT)) } },
                onDragEnd = {
                    scope.launch {
                        when {
                            kotlin.math.abs(slide.value) > wide * 0.35f -> {
                                val dir = if (slide.value > 0) 1f else -1f
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
                                slide.animateTo(dir * wide, tween(Motion.SHORT, easing = Motion.emphasizedOut))
                                // a song as a video: sideways closes it (the next one is in the bar's player)
                                app.playback.close()
                            }
                            up < -40.dp.toPx() && kotlin.math.abs(slide.value) < 48.dp.toPx() -> {
                                slide.snapTo(0f)
                                if (app.playback.song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id))
                            }
                            else -> slide.animateTo(0f, androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 600f))
                        }
                    }
                },
            )
        }
        // a card floating over the tabs, as the video's mini player; a song's in its cover's colour.
        // The YouTube design: flat and full width, resting on the tab bar as in YouTube's app
        .let { m -> if (ytMini) m else m.padding(start = 8.dp, end = 8.dp, bottom = 6.dp).shadow(8.dp, Round(20.dp)).clip(Round(20.dp)) }
        .background(if (song != null) tone else if (ytMini) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHigh)) {
      CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides (if (song != null) Color.White else androidx.compose.material3.LocalContentColor.current)) {
        Row(
            Modifier.fillMaxWidth().tvClickable(Round(0.dp)) { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }.padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (song != null) SongCover(song, Modifier.padding(8.dp).size(44.dp).clip(Round(8.dp)))
            // the video itself keeps playing in the bar, as YouTube's (the thumbnail under it until the picture comes)
            else Box(Modifier.padding(6.dp).width(104.dp).aspectRatio(16f / 9f).clip(Round(14.dp)).background(Color.Black)) {
                if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.fillMaxSize())
                if (st.videoId == v.id) app.player.View(Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // a song that couldn't load says why there (#491); Play tries again
                val failed = if (song != null) app.playback.songFailed() else null
                if (failed != null) Text(failed, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                else if (song != null) MiniLyricLine(app, song, v.author, color = Color.White.copy(alpha = 0.72f))
                else Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (song != null) {
                // a song liked on the web is only a liked song: its heart is red here too (#560)
                val liked = rememberSongLiked(app, song.id)
                IconButton(onClick = { toggleSongLike(app, song) }) {
                    Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else Color.White)
                }
            }
            // play / pause in a filled circle: the button the thumb looks for
            Box(Modifier.padding(horizontal = 2.dp).size(42.dp).clip(CircleShape)
                .background(if (song != null) Color.White.copy(alpha = 0.22f) else MaterialTheme.colorScheme.primaryContainer)
                .tvClickable(CircleShape) { if (st.playing) app.player.pause() else app.player.play() }, contentAlignment = Alignment.Center) {
                // a song still being asked for (#491): a spinner, so Play is seen to do something
                if (song != null && app.playback.loading && !st.playing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                else Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"),
                    tint = if (song != null) Color.White else MaterialTheme.colorScheme.onPrimaryContainer)
            }
            if (song == null && app.playback.next != null) IconButton(onClick = { app.playback.nextVideo() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
            if (song == null) IconButton(onClick = { app.playback.close() }) { Icon(Sym.Close.fill, tr("Close")) }
        }
        // a song: a thin white line along the bottom inside the card; a video: the red one across it
        // filling from the left in every language, as the seek bar (#390)
        if (st.durationMs > 0) TimeLtr {
            val at = (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)
            if (song != null) Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 3.dp).fillMaxWidth().height(2.dp).clip(Round(1.dp)).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxWidth(at).height(2.dp).background(Color.White))
            } else Box(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 4.dp).fillMaxWidth().height(3.dp).clip(Round(2.dp)).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))) {
                Box(Modifier.fillMaxWidth(at).height(3.dp).clip(Round(2.dp)).background(Red))
            }
        }
      }
    }
}
