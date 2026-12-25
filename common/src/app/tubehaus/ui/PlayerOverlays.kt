package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import app.tubehaus.engine.Video
import androidx.compose.ui.input.key.key
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** the half-moon of a double-tap jump over one side of the video ([w] the video's width) */
@Composable
internal fun BoxScope.JumpRipple(side: Int, secs: Int, at: Offset, tick: Int, w: Float) {
    val grow = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(tick) {
        grow.snapTo(0f)
        grow.animateTo(1f, tween(500, easing = Motion.out))
    }
    val shade = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { shade.animateTo(1f, tween(Motion.SHORT)) }
    Box(
        Modifier.fillMaxHeight().fillMaxWidth(0.42f).align(if (side < 0) Alignment.CenterStart else Alignment.CenterEnd)
            .clipToBounds()
            .drawBehind {
                // the half-moon: an oval much taller than the video, cut by its edge
                val oval = Path().apply {
                    addOval(androidx.compose.ui.geometry.Rect(
                        if (side < 0) -size.width else 0f, -size.height * 0.35f,
                        if (side < 0) size.width else size.width * 2f, size.height * 1.35f,
                    ))
                }
                drawPath(oval, Color.White.copy(alpha = 0.16f * shade.value))
                val local = if (side < 0) at else Offset(at.x - (w - size.width), at.y)
                clipPath(oval) {
                    drawCircle(Color.White.copy(alpha = 0.22f * (1f - grow.value)), radius = size.maxDimension * (0.15f + grow.value), center = local)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Arrows(side, Modifier.size(width = 36.dp, height = 16.dp), running = true)
            Text(tr("{n} seconds").replace("{n}", "$secs"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 6.dp))
        }
    }
}

private fun Modifier.clipToBounds() = this.then(Modifier.clipToBounds())

/** three small triangles pointing the way of [dir]; [running]: lit one after another, as YouTube's */
@Composable
internal fun Arrows(dir: Int, modifier: Modifier, running: Boolean = false) {
    val t = if (running) {
        val inf = androidx.compose.animation.core.rememberInfiniteTransition()
        inf.animateFloat(0f, 3f, androidx.compose.animation.core.infiniteRepeatable(tween(750, easing = androidx.compose.animation.core.LinearEasing))).value
    } else -1f
    Canvas(modifier) {
        val cw = size.width / 3f
        for (i in 0 until 3) {
            // the arrow nearest the jump's way lights last
            val order = if (dir > 0) i else 2 - i
            val a = if (t < 0f) 1f else (1f - (((t - order) % 3f + 3f) % 3f).coerceAtMost(1f)).coerceIn(0.3f, 1f)
            val x0 = i * cw
            val tri = Path().apply {
                if (dir > 0) { moveTo(x0 + cw * 0.15f, 0f); lineTo(x0 + cw * 0.95f, size.height / 2); lineTo(x0 + cw * 0.15f, size.height) }
                else { moveTo(x0 + cw * 0.85f, 0f); lineTo(x0 + cw * 0.05f, size.height / 2); lineTo(x0 + cw * 0.85f, size.height) }
                close()
            }
            drawPath(tri, Color.White.copy(alpha = a))
        }
    }
}

/**
 * The countdown on a finished video, as YouTube's: the next one's picture with a ring
 * that fills over five seconds, its title, and Cancel / Play now. Taps elsewhere are swallowed.
 */
@Composable
internal fun UpNextCard(app: AppState, n: Video, fullscreen: Boolean) {
    val ring = remember(n.id) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(n.id) { ring.animateTo(1f, tween(UP_NEXT_MS.toInt(), easing = androidx.compose.animation.core.LinearEasing)) }
    val left = ((1f - ring.value) * UP_NEXT_MS / 1000f).let { kotlin.math.ceil(it).toInt() }.coerceAtLeast(0)
    Box(
        Modifier.fillMaxSize().background(Color(0xB3000000))
            .pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.padding(horizontal = 20.dp).widthIn(max = 460.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tr("Up next") + " · $left", color = Color(0xCCFFFFFF), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(if (fullscreen) 168.dp else 112.dp).aspectRatio(16f / 9f)) {
                    Thumb(n, app, Modifier.fillMaxSize(), rounded = 10)
                    // the ring: a red line round the picture's edge, filling clockwise
                    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                        val r = 10.dp.toPx()
                        val path = androidx.compose.ui.graphics.Path().apply {
                            addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, androidx.compose.ui.geometry.CornerRadius(r)))
                        }
                        val m = androidx.compose.ui.graphics.PathMeasure().apply { setPath(path, false) }
                        val part = androidx.compose.ui.graphics.Path()
                        m.getSegment(0f, m.length * ring.value, part, true)
                        drawPath(part, Red, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(n.title, color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (n.author.isNotEmpty()) Text(n.author, color = Color(0xB3FFFFFF), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                androidx.compose.material3.OutlinedButton(
                    onClick = { app.playback.cancelUpNext() },
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0x66FFFFFF)),
                    colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                ) { Text(tr("Cancel")) }
                androidx.compose.material3.Button(
                    onClick = { app.playback.playUpNext() },
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                ) { Text(tr("Play now")) }
            }
        }
    }
}

/** the video's right-click menu (desktop): loop, links, a screenshot, a small window, the keyboard */
@Composable
internal fun PlayerRightClickMenu(app: AppState, at: Offset?, close: () -> Unit, keys: () -> Unit) {
    val pb = app.playback
    val player = app.player
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberQuietScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    var last by remember { mutableStateOf(Offset.Zero) }
    if (at != null) last = at
    val id = pb.video?.id
    fun copy(url: String, note: String) {
        clip.setText(androidx.compose.ui.text.AnnotatedString(url))
        app.toast(tr(note))
        close()
    }
    Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(last.x.toInt(), last.y.toInt()) }.size(1.dp)) {
        // at the pointer (placed left to right with the video); its rows in the app's direction (#390)
        AppDirection { DropdownMenu(at != null, onDismissRequest = close, offset = androidx.compose.ui.unit.DpOffset.Zero) {
            @Composable
            fun row(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, check: Boolean? = null, key: String = "", go: () -> Unit) =
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Icon(icon, null, modifier = Modifier.size(20.dp)) },
                    trailingIcon = when {
                        check == true -> { { Icon(Sym.Check.outline, null, modifier = Modifier.size(18.dp)) } }
                        key.isNotEmpty() -> { { Text(key, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                        else -> null
                    },
                    onClick = go,
                )
            if (!pb.music) row(Sym.Replay.outline, tr("Loop video"), check = pb.loop) { pb.loopVideo(!pb.loop); close() }
            if (id != null && !id.startsWith("local:")) {
                row(Sym.Link.outline, tr("Copy video URL")) { copy("https://www.youtube.com/watch?v=$id", "Link copied") }
                if (pb.video?.live != true) {
                    val sec = player.state.value.positionMs / 1000
                    row(Sym.Link.outline, tr("Copy video URL at current time")) { copy("https://www.youtube.com/watch?v=$id&t=${sec}s", "Link copied") }
                }
            }
            if (player.canScreenshot && !pb.music) row(Sym.PhotoCamera.outline, tr("Screenshot")) { close(); scope.launch { takeScreenshot(app) } }
            if (app.platform.canPip && !app.platform.inPip && app.casting.link == null) row(Sym.Pip.outline, tr("Picture in picture")) { close(); app.platform.startPip() }
            androidx.compose.material3.HorizontalDivider()
            row(Sym.Tune.outline, tr("Keyboard shortcuts"), key = "?") { close(); keys() }
        } }
    }
}

/** the player's keys, as YouTube's website lists them (Shift + / or the right-click menu) */
@Composable
internal fun KeysDialog(close: () -> Unit) {
    // the same words as Settings → Keyboard shortcuts
    val keys = listOf(
        "Space / K" to "Play / pause", "J / L" to "Back / forward 10 s", "← / →" to "Back / forward 5 s",
        "↑ / ↓" to "Volume", "M" to "Mute", "F" to "Full screen", "T" to "Theater mode", "C" to "Captions",
        "< / >" to "Slower / faster", "N / P" to "Next / previous video", "Ctrl+→ / ←" to "Next / previous chapter", "0–9" to "Jump to 0–90%", "F11" to "Full screen window",
    )
    androidx.compose.material3.AlertDialog(
        onDismissRequest = close,
        confirmButton = { androidx.compose.material3.TextButton(onClick = close) { Text(tr("Close")) } },
        title = { Text(tr("Keyboard shortcuts")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((k, what) in keys) Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(k, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                        modifier = Modifier.width(110.dp).clip(Round(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 8.dp, vertical = 3.dp))
                    Text(tr(what), modifier = Modifier.padding(start = 14.dp))
                }
            }
        },
    )
}
