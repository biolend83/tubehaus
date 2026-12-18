package app.tubehaus.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * The keys that move a page on a computer, as in a browser: Page Up and Down, the arrows, Space (with Shift
 * up), Home and End (#442). Every list going down the page is here while it is on screen; a key moves the one
 * under the pointer, else the largest, so a page goes down without a wheel or a touchpad that reaches the app.
 * With a dialog, a sheet or a menu open, only the lists in it: each is a layer of its own over the page, and the
 * newest layer is the one in front. One per window; the window's keys come here after the page had its turn ([key]).
 */
class KeyScroll {
    internal class Entry(
        val state: ScrollableState,
        val scope: CoroutineScope,
        val reverse: Boolean,
        val top: suspend () -> Unit,
        val end: suspend () -> Unit,
    ) {
        var bounds = Rect.Zero
        /** the layer it is in: the page's, or a dialog's, a sheet's or a menu's over it */
        var root: Any? = null
        /** when it came, to know the newest layer */
        var order = 0L
        var step = 0f
        var hovered = false
        var job: Job? = null
        /** what a key asked for and the list hasn't gone yet: the next key adds to it, nothing is lost to a repeat */
        var left = 0f
    }

    private val entries = ArrayList<Entry>()
    private var added = 0L

    internal fun add(e: Entry) { e.order = ++added; entries += e }
    internal fun remove(e: Entry) { e.job?.cancel(); entries -= e }

    /** the list a key toward the end ([forward]) or the start moves: the smallest under the pointer that can go, else the largest */
    private fun target(forward: Boolean): Entry? {
        fun Entry.can() = if (forward != reverse) state.canScrollForward else state.canScrollBackward
        val shown = entries.filter { it.bounds.width > 0f && it.bounds.height > 0f && it.root != null }
        // the layer in front: the one whose list came last (a dialog opened over the page)
        val front = shown.maxByOrNull { it.order }?.root ?: return null
        val live = shown.filter { it.root === front && it.can() }
        return live.filter { it.hovered }.minByOrNull { it.bounds.width * it.bounds.height }
            ?: live.maxByOrNull { it.bounds.width * it.bounds.height }
    }

    /** a key pressed on the page: true when a list moved for it */
    fun key(key: Key, shift: Boolean): Boolean {
        val page = when (key) {
            Key.PageDown -> 1
            Key.PageUp -> -1
            Key.Spacebar -> if (shift) -1 else 1
            else -> 0
        }
        val line = when (key) { Key.DirectionDown -> 1; Key.DirectionUp -> -1; else -> 0 }
        val home = key == Key.MoveHome || key == Key.Home
        val end = key == Key.MoveEnd
        val down = page > 0 || line > 0 || end
        if (page == 0 && line == 0 && !home && !end) return false
        val e = target(down) ?: return false
        if (home || end) {
            e.job?.cancel(); e.left = 0f
            // the top of the page is the start of the list, except in a list laid out from the bottom
            e.job = e.scope.launch { if (end != e.reverse) e.end() else e.top() }
        } else {
            // a screen less a little, so the last line stays in sight, as a browser does
            val by = if (page != 0) page * e.bounds.height * 0.9f else line * e.step
            move(e, if (e.reverse) -by else by)
        }
        return true
    }

    /** glides [e] on by [by] px; a key while it glides adds to what is left */
    private fun move(e: Entry, by: Float) {
        // what is left goes on with this key; the glide it came from is no longer [Entry.job] when it stops
        // (its stop can run right here, in cancel), so it doesn't wipe that out
        val total = e.left + by
        val before = e.job
        e.job = null
        before?.cancel()
        e.left = total
        // started only once it is [Entry.job]: a scroll that ends at once (another one holds the list) still finds itself there
        val job = e.scope.launch(start = CoroutineStart.LAZY) {
            var done = 0f
            try {
                e.state.scroll {
                    animate(0f, total, animationSpec = tween(KEY_MS, easing = Motion.out)) { v, _ ->
                        done += scrollBy(v - done)
                        e.left = total - done
                    }
                }
            } finally {
                // done, or stopped by the wheel, the scroll bar or a jump to the top: nothing is left for the next key.
                // Stopped by the next key, that one has taken what was left already
                if (e.job === coroutineContext[Job]) e.left = 0f
            }
        }
        e.job = job
        job.start()
    }

    private companion object { const val KEY_MS = 160 }
}

/** the window's [KeyScroll]; none on a phone or a tablet, whose lists move otherwise */
val LocalKeyScroll = staticCompositionLocalOf<KeyScroll?> { null }

@Composable
internal fun Modifier.keyScroll(state: LazyListState, reverse: Boolean, enabled: Boolean): Modifier = if (!enabled) this else keyScroll(state, reverse,
    top = { if (state.firstVisibleItemIndex > 6) state.scrollToItem(6); state.animateScrollToItem(0) },
    end = { state.layoutInfo.totalItemsCount.let { if (it > 0) state.scrollToItem(it - 1) }; state.scrollBy(100_000f) })

@Composable
internal fun Modifier.keyScroll(state: LazyGridState, reverse: Boolean, enabled: Boolean): Modifier = if (!enabled) this else keyScroll(state, reverse,
    top = { if (state.firstVisibleItemIndex > 8) state.scrollToItem(8); state.animateScrollToItem(0) },
    end = { state.layoutInfo.totalItemsCount.let { if (it > 0) state.scrollToItem(it - 1) }; state.scrollBy(100_000f) })

@Composable
private fun Modifier.keyScroll(state: ScrollableState, reverse: Boolean, top: suspend () -> Unit, end: suspend () -> Unit): Modifier {
    val keys = LocalKeyScroll.current ?: return this
    val scope = rememberCoroutineScope()
    val e = remember(state, reverse) { KeyScroll.Entry(state, scope, reverse, top, end) }
    e.step = with(LocalDensity.current) { 48.dp.toPx() }
    DisposableEffect(keys, e) { keys.add(e); onDispose { keys.remove(e) } }
    return this
        .onGloballyPositioned { e.bounds = it.boundsInWindow(); e.root = it.findRootCoordinates() }
        // looks, takes nothing: the list and what is in it get the pointer as before
        .pointerInput(e) {
            awaitPointerEventScope {
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    e.hovered = ev.type != PointerEventType.Exit
                }
            }
        }
}
