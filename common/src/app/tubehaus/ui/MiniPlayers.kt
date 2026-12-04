package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The bar above the tabs while a video plays and you look at something else. */
/** The desktop's mini player: the playing video, small, over the page; a click goes back to it. */
@Composable
internal fun FloatingPlayer(app: AppState, move: (Offset, IntSize) -> Unit) {
    val v = app.playback.video ?: return
    val st by app.player.state.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    Surface(
        // drag it anywhere by the picture or the title; a click (no drag) still opens the video
        Modifier.width(360.dp).onSizeChanged { size = it }
            .pointerInput(Unit) { detectDragGestures { change, d -> change.consume(); move(d, size) } },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 8.dp,
    ) {
        Column {
            val song = app.playback.song
            val open = { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black).clickable { open() }) {
                if (song != null && !app.playback.withVideo) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SongCover(song, Modifier.fillMaxHeight(), round = 0)
                }
                else if (st.videoId == v.id) app.player.View(Modifier.fillMaxSize())
                else if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.fillMaxSize())
                if (st.durationMs > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                    Box(Modifier.fillMaxWidth((st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)).height(3.dp).background(Red))
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp).clickable { open() }) {
                    Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                if (song != null) IconButton(onClick = { app.playback.previous() }) { Icon(Sym.SkipPrevious.fill, tr("Previous")) }
                IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                    Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
                }
                if (song != null) IconButton(onClick = { app.playback.skipNext() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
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
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val slide = remember(v.id) { Animatable(0f) }
    var wide by remember { mutableStateOf(1f) }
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
        // a card floating over the tabs, as the video's mini player; a song's in its cover's colour
        .padding(start = 8.dp, end = 8.dp, bottom = 6.dp)
        .shadow(6.dp, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp))
        .background(if (song != null) tone else MaterialTheme.colorScheme.surfaceContainerHigh)) {
      CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides (if (song != null) Color.White else androidx.compose.material3.LocalContentColor.current)) {
        Row(
            Modifier.fillMaxWidth().tvClickable(RoundedCornerShape(0.dp)) { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }.padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (song != null) SongCover(song, Modifier.padding(8.dp).size(44.dp).clip(RoundedCornerShape(8.dp)))
            // the video itself keeps playing in the bar, as YouTube's (the thumbnail under it until the picture comes)
            else Box(Modifier.width(100.dp).aspectRatio(16f / 9f).background(Color.Black)) {
                if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.fillMaxSize())
                if (st.videoId == v.id) app.player.View(Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (song != null) MiniLyricLine(app, song, v.author, color = Color.White.copy(alpha = 0.72f))
                else Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (song != null) {
                val liked = app.store.lib.state.collectAsState().value.likes.any { it.id == song.id }
                IconButton(onClick = { toggleSongLike(app, song) }) {
                    Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else Color.White)
                }
            }
            IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
            }
            if (song == null) IconButton(onClick = { app.playback.close() }) { Icon(Sym.Close.fill, tr("Close")) }
        }
        // a song: a thin white line along the bottom inside the card; a video: the red one across it
        if (st.durationMs > 0) {
            val at = (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)
            if (song != null) Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 3.dp).fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp)).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxWidth(at).height(2.dp).background(Color.White))
            } else Box(Modifier.fillMaxWidth().height(2.dp).background(MaterialTheme.colorScheme.outline)) {
                Box(Modifier.fillMaxWidth(at).height(2.dp).background(Red))
            }
        }
      }
    }
}
