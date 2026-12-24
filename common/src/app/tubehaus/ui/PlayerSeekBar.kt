package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import app.tubehaus.engine.SponsorBlock
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.layout.requiredHeight
import kotlin.math.abs
import coil3.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** the seek bar: gaps between chapters, and while dragging the picture, chapter and time at that point */
@Composable
internal fun SeekBar(app: AppState, st: PlayerState, dragging: Float?, onDrag: (Float) -> Unit, onDone: (Float) -> Unit) {
    if (st.durationMs <= 0) { Spacer(Modifier.height(24.dp)); return }
    val chapters = app.playback.chapters
    val board = app.playback.storyboard
    val live = app.playback.video?.live == true
    val heat = app.playback.details?.heat?.takeIf { app.store.settings.value.heatmap && !live }
    val moments = app.playback.moments.takeIf { it.first == app.playback.video?.id && app.store.settings.value.commentMoments && !live }
        ?.second?.filter { it.ms < st.durationMs } ?: emptyList()
    Track(
        // live at the edge (the player stays a few seconds behind it): at the right end, not wandering with the buffer
        value = dragging ?: if (live && st.durationMs - st.positionMs < 30_000) 1f else (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f),
        buffered = if (live && st.durationMs - st.positionMs < 30_000) 1f else (st.bufferedMs.toFloat() / st.durationMs).coerceIn(0f, 1f),
        color = Red, onDrag = onDrag, onDone = onDone,
        modifier = Modifier.fillMaxWidth(),
        marks = chapters.drop(1).map { it.startMs.toFloat() / st.durationMs },
        heat = heat?.points ?: emptyList(),
        dots = moments.map { it.ms.toFloat() / st.durationMs },
        spans = if (live || !app.store.settings.value.sponsor) emptyList() else app.playback.segments.map { s ->
            (s.startMs.toFloat() / st.durationMs)..(s.endMs.toFloat() / st.durationMs) to Color(SponsorBlock.color(s.category))
        },
        heatSpan = (heat?.spanMs ?: 0L).toFloat() / st.durationMs,
        label = tr("Seek bar"), state = tr("{a} of {b}").replace("{a}", durationMs(st.positionMs)).replace("{b}", durationMs(st.durationMs)),
        above = if (live) null else { f ->
            val ms = (f * st.durationMs).toLong()
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (board != null && !app.store.settings.value.hideThumbs) {
                    val fr = board.frame(ms, st.durationMs)
                    val w = 160.dp
                    val h = w * board.height / maxOf(1, board.width)
                    Box(Modifier.size(w, h).clip(Round(6.dp)).border(2.dp, Color.White, Round(6.dp))) {
                        AsyncImage(
                            fr.url, null, contentScale = ContentScale.FillBounds,
                            modifier = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                                .requiredSize(w * board.cols, h * board.rows).offset(-w * fr.col, -h * fr.row),
                        )
                    }
                }
                // near the top of the wave: YouTube's own label for it
                val peak = heat?.peakMs
                val hot = peak != null && abs(ms - peak) <= maxOf(2000L, st.durationMs * 12 / 1000)
                val title = if (hot) tr("Most replayed") else chapters.lastOrNull { it.startMs <= ms }?.title ?: ""
                if (title.isNotEmpty()) Text(title, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 220.dp).padding(top = 4.dp).background(Color(0x99000000), Round(4.dp)).padding(horizontal = 6.dp))
                // a time the top comments mention: what was said there
                Moments.near(moments, ms, st.durationMs)?.let { m ->
                    Text("\u201C${m.text}\u201D" + if (m.count > 1) "  +${m.count - 1}" else "", color = Color.White, fontSize = 12.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 240.dp).padding(top = 4.dp).background(Color(0xCC1F1F1F), Round(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp))
                }
                Text(durationMs(ms), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 2.dp).background(Color(0x99000000), Round(4.dp)).padding(horizontal = 6.dp))
            }
        },
    )
}

/** the app's own direction (right to left in Arabic) inside [TimeLtr], for what the player's controls open; null outside it */
internal val LocalAppDirection = androidx.compose.runtime.compositionLocalOf<androidx.compose.ui.unit.LayoutDirection?> { null }

/**
 * Time and the buttons that move through it run left to right in every language, as on YouTube: progress fills
 * from the left, the time reads "1:23 / 14:28", previous sits left of next; in Arabic or Hebrew they turned round
 * (#390, as the seek bar did in #283). Words in there still read their own way: a text goes by its first letter
 * (Arabic right to left, so "10 ثانية" keeps its number on the right; a time has no letters and stays left to right).
 * That comes with LocalTextStyle: a Text given its own style (style = MaterialTheme.typography…) needs
 * .copy(textDirection = TextDirection.Content), or its words line up left to right.
 * A menu or dialog opened from inside goes back to the app's direction with [AppDirection].
 */
@Composable
internal fun TimeLtr(content: @Composable () -> Unit) = androidx.compose.runtime.CompositionLocalProvider(
    LocalAppDirection provides (LocalAppDirection.current ?: androidx.compose.ui.platform.LocalLayoutDirection.current),
    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
    androidx.compose.material3.LocalTextStyle provides androidx.compose.material3.LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content),
    content = content,
)

/** a menu, sheet or dialog opened from inside [TimeLtr]: in the app's direction again, its rows and arrows as everywhere else (#390) */
@Composable
internal fun AppDirection(content: @Composable () -> Unit) = androidx.compose.runtime.CompositionLocalProvider(
    androidx.compose.ui.platform.LocalLayoutDirection provides (LocalAppDirection.current ?: androidx.compose.ui.platform.LocalLayoutDirection.current),
    androidx.compose.material3.LocalTextStyle provides androidx.compose.material3.LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Unspecified),
    content = content,
)

/**
 * A thin bar with a round handle, YouTube's: press or drag anywhere on it. The bar thickens and
 * the handle grows while the pointer is over it or a finger holds it.
 */
@Composable
internal fun Track(
    value: Float, color: Color, onDrag: (Float) -> Unit, onDone: (Float) -> Unit,
    modifier: Modifier = Modifier, buffered: Float = 0f,
    /** where chapters begin (0..1): small gaps in the bar */
    marks: List<Float> = emptyList(),
    /** drawn above the handle while it is held (the seek bar's preview) */
    above: (@Composable (Float) -> Unit)? = null,
    /** "Most replayed": 0..1 for equal slices of the first [heatSpan] of the bar */
    heat: List<Float> = emptyList(),
    heatSpan: Float = 1f,
    /** times the top comments mention (0..1): small dots over the bar while it is touched or pointed at */
    dots: List<Float> = emptyList(),
    /** parts drawn in a colour of their own (SponsorBlock's); a single point shows as a short mark */
    spans: List<Pair<ClosedFloatingPointRange<Float>, Color>> = emptyList(),
    /** for screen readers: what the bar is ("Seek bar") and where it is now ("1:23 of 14:28") */
    label: String = "",
    state: String = "",
    /** the bar under the played part; rounded ends (the music player's) */
    rail: Color = Color(0x44FFFFFF),
    rounded: Boolean = false,
) = androidx.compose.runtime.CompositionLocalProvider(
    // time runs left to right in every language: in Arabic or Hebrew the bar would otherwise turn round (#283)
    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
) {
    // the gesture below starts once and outlives a song: with the callbacks it started with, a drag on the next song
    // landed by the first one's length
    val dragNow by rememberUpdatedState(onDrag)
    val doneNow by rememberUpdatedState(onDone)
    var hover by remember { mutableStateOf(false) }
    // where a mouse pointer rests on the bar (0..1): the preview shows there without a press, as on YouTube's website
    var mouseAt by remember { mutableStateOf<Float?>(null) }
    var held by remember { mutableStateOf<Float?>(null) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val active = hover || held != null
    val shown = held ?: value
    BoxWithConstraints(
        modifier.height(24.dp)
            .semantics {
                if (label.isNotEmpty()) contentDescription = label
                if (state.isNotEmpty()) stateDescription = state
                progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(0f, 1f), 0f..1f)
                setProgress { v -> val f = v.coerceIn(0f, 1f); onDrag(f); onDone(f); true }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = e.changes.firstOrNull()
                        val mouse = ch?.type == androidx.compose.ui.input.pointer.PointerType.Mouse
                        when (e.type) {
                            PointerEventType.Enter -> { hover = true; if (mouse) mouseAt = (ch!!.position.x / size.width).coerceIn(0f, 1f) }
                            PointerEventType.Move -> if (mouse) mouseAt = (ch!!.position.x / size.width).coerceIn(0f, 1f)
                            PointerEventType.Exit -> { hover = false; mouseAt = null }
                        }
                    }
                }
            }
            .pointerInput(Unit) {
                fun at(x: Float) = (x / size.width).coerceIn(0f, 1f)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var f = at(down.position.x)
                    held = f; dragNow(f)
                    if (down.type == androidx.compose.ui.input.pointer.PointerType.Touch) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        c.consume()
                        f = at(c.position.x)
                        held = f; dragNow(f)
                    }
                    held = null
                    doneNow(f)
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val thick by androidx.compose.animation.core.animateDpAsState(if (active) 5.dp else 3.dp, androidx.compose.animation.core.spring(stiffness = 600f))
        val wide = maxWidth
        // "Most replayed": YouTube's wave standing on the bar while the pointer is on it or a finger drags
        if (heat.size >= 2) {
            val grow by animateFloatAsState(if (active) 1f else 0f, tween(180))
            if (grow > 0f) Canvas(
                Modifier.fillMaxWidth(heatSpan.coerceIn(0.05f, 1f)).requiredHeight(HEAT_H).offset(y = -(HEAT_H / 2 + thick / 2))
                    .graphicsLayer { alpha = grow; scaleY = 0.3f + 0.7f * grow; transformOrigin = TransformOrigin(0.5f, 1f) },
            ) { drawPath(heatPath(heat, size), Color(0x47FFFFFF)) }
        }
        Box(Modifier.fillMaxWidth().height(thick).let { if (rounded) it.clip(Round(50)) else it }.background(rail)) {
            if (buffered > 0f) Box(Modifier.fillMaxWidth(buffered).height(thick).background(Color(0x77FFFFFF)))
            Box(Modifier.fillMaxWidth(shown).height(thick).background(color))
            for ((r, c) in spans) {
                val a = r.start.coerceIn(0f, 1f)
                Box(Modifier.offset(x = wide * a).width(maxOf(3.dp, wide * (r.endInclusive.coerceIn(a, 1f) - a))).height(thick).background(c))
            }
            for (m in marks) if (m in 0.01f..0.99f) Box(Modifier.offset(x = wide * m - 1.dp).width(2.dp).height(thick).background(Color(0xCC000000)))
        }
        if (active) for (d in dots) if (d in 0f..1f) Box(Modifier.offset(x = wide * d - 2.dp, y = -(thick / 2 + 5.dp)).size(4.dp).background(Color(0xFFFFD54F), CircleShape))
        val full = constraints.maxWidth
        val h = held ?: mouseAt
        if (above != null && h != null) Box(Modifier.layout { m, _ ->
            val p = m.measure(Constraints())
            layout(0, 0) { p.place((full * h - p.width / 2f).toInt().coerceIn(0, maxOf(0, full - p.width)), -p.height - 16.dp.roundToPx()) }
        }) { above(h) }
        // the handle: 12dp, 20dp while dragging (YouTube's sizes)
        val knob by androidx.compose.animation.core.animateDpAsState(if (held != null) 20.dp else if (active) 14.dp else 12.dp, androidx.compose.animation.core.spring(dampingRatio = 0.6f, stiffness = 700f))
        Box(Modifier.offset(x = maxWidth * shown - knob / 2).size(knob).background(color, CircleShape))
    }
}

/** SponsorBlock on the video: "Skip sponsor" (or "Jump to the highlight"), and "Sponsor skipped · Undo" after one went by itself */
@Composable
internal fun BoxScope.SponsorPill(app: AppState, lifted: Boolean) {
    val pb = app.playback
    val done = pb.justSkipped
    val seg = done ?: pb.skippable ?: return
    val name = tr(SponsorBlock.cat(seg.category)?.label ?: "Sponsor")
    // placed by the player (bottom right on its left-to-right picture); read in the app's direction, so in Arabic the
    // message comes first and Undo after it (#390)
    Box(Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = if (lifted) 76.dp else 16.dp)) { AppDirection { Row(
        Modifier.clip(Round(18.dp)).background(Color(0xD91F1F1F)).border(1.dp, Color(0x33FFFFFF), Round(18.dp))
            .clickable { if (done != null) pb.undoSkip() else pb.skipSegment() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(Color(SponsorBlock.color(seg.category)), CircleShape))
        Spacer(Modifier.width(8.dp))
        val text = when {
            done != null -> tr("{n} skipped").replace("{n}", name)
            seg.category == SponsorBlock.HIGHLIGHT -> tr("Jump to the highlight")
            else -> tr("Skip {n}").replace("{n}", name)
        }
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        if (done != null) Text("   " + tr("Undo"), color = Color(0xFF3EA6FF), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        else Icon(Sym.SkipNext.fill, null, tint = Color.White, modifier = Modifier.padding(start = 4.dp).size(18.dp))
    } } }
}

private val HEAT_H = 36.dp

/** the wave through the slices' middles: flat curves between them, as YouTube draws it */
private fun heatPath(pts: List<Float>, s: Size): Path = Path().apply {
    val n = pts.size
    fun x(i: Int) = s.width * (i + 0.5f) / n
    fun y(i: Int) = s.height * (1f - maxOf(0.04f, pts[i]) * 0.92f)
    moveTo(0f, s.height)
    lineTo(0f, y(0))
    lineTo(x(0), y(0))
    for (i in 1 until n) {
        val mx = (x(i - 1) + x(i)) / 2
        cubicTo(mx, y(i - 1), mx, y(i), x(i), y(i))
    }
    lineTo(s.width, y(n - 1))
    lineTo(s.width, s.height)
    close()
}
