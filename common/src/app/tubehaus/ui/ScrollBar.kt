package app.tubehaus.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** the strip at a list's right edge that [scrollBar] uses: the rows leave it free */
internal val BAR_ROOM = 14.dp

/** the bar's thumb, in px of the list's own height; null when the whole list fits */
internal class Bar(val top: Float, val h: Float, val view: Float, val ratio: Float)

/** where the thumb is: the rows' height is taken from the ones on screen, the ends from whether the list can still go */
private fun LazyListState.bar(height: Float, minThumb: Float): Bar? {
    val info = layoutInfo
    val vis = info.visibleItemsInfo
    if (vis.isEmpty() || info.totalItemsCount == 0 || height <= 0f) return null
    val avg = vis.sumOf { it.size }.toFloat() / vis.size
    val total = avg * info.totalItemsCount
    if (total <= height + 1f || !canScrollForward && !canScrollBackward) return null
    val maxScroll = total - height
    val h = (height * height / total).coerceIn(minOf(minThumb, height), height)
    val top = when {
        !canScrollBackward -> 0f
        !canScrollForward -> height - h
        else -> ((firstVisibleItemIndex * avg + firstVisibleItemScrollOffset) / maxScroll).coerceIn(0f, 1f) * (height - h)
    }
    return Bar(top, h, height, maxScroll / (height - h).coerceAtLeast(1f))
}

/**
 * A scroll bar at the list's right edge, as YouTube's list box has: where you are in the list and how much of it
 * shows. Drag the thumb, or click above or below it to go a screen up or down. Drawn here rather than with
 * Compose's VerticalScrollbar, which only the desktop has (this code is the phone's too). It sits on the list
 * itself, in the strip the rows leave free ([BAR_ROOM]), so the wheel over it still reaches the list.
 */
@Composable
internal fun Modifier.scrollBar(state: LazyListState): Modifier = scrollBar(state) { h, m -> state.bar(h, m) }

/** the same bar on a grid of cards (the lists of videos, #371): its rows' height taken from the ones on screen */
@Composable
internal fun Modifier.scrollBar(state: LazyGridState): Modifier = scrollBar(state) { h, m -> state.bar(h, m) }

private fun LazyGridState.bar(height: Float, minThumb: Float): Bar? {
    val info = layoutInfo
    val vis = info.visibleItemsInfo
    if (vis.isEmpty() || info.totalItemsCount == 0 || height <= 0f) return null
    val lines = vis.map { it.row }.distinct().size.coerceAtLeast(1)
    val perLine = vis.size.toFloat() / lines
    val span = (vis.maxOf { it.offset.y + it.size.height } - vis.minOf { it.offset.y }).toFloat()
    val avg = span / lines
    val total = avg * info.totalItemsCount / perLine
    if (total <= height + 1f || !canScrollForward && !canScrollBackward) return null
    val maxScroll = total - height
    val h = (height * height / total).coerceIn(minOf(minThumb, height), height)
    val top = when {
        !canScrollBackward -> 0f
        !canScrollForward -> height - h
        else -> ((firstVisibleItemIndex / perLine * avg + firstVisibleItemScrollOffset) / maxScroll).coerceIn(0f, 1f) * (height - h)
    }
    return Bar(top, h, height, maxScroll / (height - h).coerceAtLeast(1f))
}

/** the same bar on a column that scrolls whole (the menu down the left, #724): goes before its verticalScroll */
@Composable
internal fun Modifier.scrollBar(state: ScrollState): Modifier = scrollBar(state) { h, m -> state.bar(h, m) }

private fun ScrollState.bar(height: Float, minThumb: Float): Bar? {
    // maxValue is Int.MAX_VALUE until the column has been measured
    if (height <= 0f || maxValue <= 0 || maxValue == Int.MAX_VALUE) return null
    val h = (height * height / (height + maxValue)).coerceIn(minOf(minThumb, height), height)
    return Bar(value.toFloat() / maxValue * (height - h), h, height, maxValue / (height - h).coerceAtLeast(1f))
}

@Composable
private fun Modifier.scrollBar(state: ScrollableState, geo: (Float, Float) -> Bar?): Modifier {
    val c = MaterialTheme.colorScheme
    val scope = rememberQuietScope()
    var hover by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    return this
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val x = e.changes.firstOrNull()?.position?.x ?: continue
                    hover = e.type != PointerEventType.Exit && x >= size.width - BAR_ROOM.toPx()
                }
            }
        }
        .pointerInput(state) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.position.x < size.width - BAR_ROOM.toPx()) return@awaitEachGesture
                val b = geo(size.height.toFloat(), 32.dp.toPx()) ?: return@awaitEachGesture
                down.consume()
                val onThumb = down.position.y in b.top..(b.top + b.h)
                // beside the thumb: a screen toward the click
                if (!onThumb) scope.launch { state.scrollBy(if (down.position.y < b.top) -b.view * 0.9f else b.view * 0.9f) }
                dragging = onThumb
                var last = down.position.y
                while (true) {
                    val ch = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    ch.consume()
                    if (!ch.pressed) break
                    val dy = ch.position.y - last
                    last = ch.position.y
                    if (onThumb && dy != 0f) geo(size.height.toFloat(), 32.dp.toPx())?.let { state.dispatchRawDelta(dy * it.ratio) }
                }
                dragging = false
            }
        }
        .drawWithContent {
            drawContent()
            val b = geo(size.height, 32.dp.toPx()) ?: return@drawWithContent
            val wide = hover || dragging
            val w = (if (wide) 8.dp else 6.dp).toPx()
            drawRoundRect(c.onSurface.copy(alpha = if (wide) 0.5f else 0.3f),
                topLeft = Offset(size.width - w - 3.dp.toPx(), b.top), size = Size(w, b.h), cornerRadius = CornerRadius(w / 2))
        }
}
