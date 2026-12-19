package app.tubehaus.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** the page keys on a computer move the page's list, as in a browser (#442) */
class KeyScrollTest {
    private val rows = (0 until 200).toList()

    /** a page: a narrow list on the left (a side menu) and a wide one beside it, 50 px rows, 500 px high */
    private class Page(val keys: KeyScroll?, val side: LazyListState, val main: LazyListState, val scene: ImageComposeScene) {
        var t = 0L
        /** a few frames, so a glide gets where it goes */
        fun frames(n: Int = 30) { repeat(n) { t += 16_000_000; scene.render(t) } }
        fun press(k: Key, shift: Boolean = false): Boolean = keys!!.key(k, shift).also { frames() }
        /** the wheel lets go of the list when real time has passed, not frames: a key before that doesn't move it, so wait */
        fun wheelLetGo() {
            val end = System.nanoTime() + 5_000_000_000L
            while (main.isScrollInProgress && System.nanoTime() < end) { frames(1); Thread.sleep(5) }
            assertFalse("the wheel still holds the list", main.isScrollInProgress)
        }
        val mainY get() = main.firstVisibleItemIndex * 50 + main.firstVisibleItemScrollOffset
        val sideY get() = side.firstVisibleItemIndex * 50 + side.firstVisibleItemScrollOffset
    }

    private fun page(keys: KeyScroll? = KeyScroll(), sideRows: Int = 200, test: Page.() -> Unit) {
        val side = listState()
        val main = listState()
        val scene = ImageComposeScene(800, 500, Density(1f))
        try {
            scene.setContent {
                CompositionLocalProvider(LocalKeyScroll provides keys) {
                    Row {
                        LazyColumn(Modifier.width(200.dp).fillMaxHeight(), state = side) { items(rows.take(sideRows)) { Box(Modifier.height(50.dp)) } }
                        LazyColumn(Modifier.width(600.dp).fillMaxHeight(), state = main) { items(rows) { Box(Modifier.height(50.dp)) } }
                    }
                }
            }
            Page(keys, side, main, scene).apply { frames(2) }.test()
        } finally { scene.close() }
    }

    @Test fun pageDownGoesAScreenLessALittle() = page {
        assertTrue(press(Key.PageDown))
        assertEquals(450, mainY)
        assertEquals("the side menu stays", 0, sideY)
        assertTrue(press(Key.PageUp))
        assertEquals(0, mainY)
    }

    @Test fun spaceAsInABrowser() = page {
        press(Key.Spacebar); press(Key.Spacebar)
        assertEquals(900, mainY)
        press(Key.Spacebar, shift = true)
        assertEquals(450, mainY)
    }

    @Test fun theArrowsGoALine() = page {
        press(Key.DirectionDown); press(Key.DirectionDown)
        assertEquals(96, mainY)
        press(Key.DirectionUp)
        assertEquals(48, mainY)
    }

    /** a key held down repeats before the glide is over: every press counts */
    @Test fun repeatsAddUp() = page {
        repeat(4) { keys!!.key(Key.PageDown, false); frames(2) }
        frames()
        assertEquals(1800, mainY)
    }

    @Test fun endAndHome() = page {
        assertTrue(press(Key.MoveEnd))
        assertFalse(main.canScrollForward)
        assertEquals(200 * 50 - 500, mainY)
        assertTrue(press(Key.MoveHome))
        assertEquals(0, mainY)
    }

    /** at the top, Up and Home have nothing to do: the key is left to the window */
    @Test fun nothingToDoAtTheTop() = page {
        assertFalse(press(Key.PageUp))
        assertFalse(press(Key.MoveHome))
        assertFalse("a key the page doesn't take", press(Key.A))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun theListUnderThePointer() = page {
        scene.sendPointerEvent(PointerEventType.Enter, Offset(100f, 200f))
        scene.sendPointerEvent(PointerEventType.Move, Offset(100f, 200f))
        press(Key.PageDown)
        assertEquals(450, sideY)
        assertEquals(0, mainY)
        scene.sendPointerEvent(PointerEventType.Move, Offset(500f, 200f))
        press(Key.PageDown)
        assertEquals(450, sideY)
        assertEquals(450, mainY)
    }

    /** under the pointer is a list that is all on screen already: the page's list goes instead */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aListThatCantGoLeavesItToThePage() = page(sideRows = 3) {
        scene.sendPointerEvent(PointerEventType.Enter, Offset(100f, 50f))
        scene.sendPointerEvent(PointerEventType.Move, Offset(100f, 50f))
        assertTrue(press(Key.PageDown))
        assertEquals(450, mainY)
    }

    @Test fun aGridToo() {
        val keys = KeyScroll()
        val grid = gridState()
        val scene = ImageComposeScene(800, 500, Density(1f))
        try {
            scene.setContent {
                CompositionLocalProvider(LocalKeyScroll provides keys) {
                    LazyVerticalGrid(GridCells.Fixed(4), state = grid) { items(rows) { Box(Modifier.height(100.dp)) } }
                }
            }
            var t = 0L
            fun frames() = repeat(30) { t += 16_000_000; scene.render(t) }
            frames()
            assertTrue(keys.key(Key.PageDown, false)); frames()
            assertEquals(450, grid.firstVisibleItemIndex / 4 * 100 + grid.firstVisibleItemScrollOffset)
            assertTrue(keys.key(Key.MoveEnd, false)); frames()
            assertFalse(grid.canScrollForward)
        } finally { scene.close() }
    }

    /** the lists only look at the pointer: the wheel still scrolls them */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun theWheelStillScrolls() = page {
        scene.sendPointerEvent(PointerEventType.Enter, Offset(500f, 200f))
        scene.sendPointerEvent(PointerEventType.Scroll, Offset(500f, 200f), scrollDelta = Offset(0f, 3f))
        frames(60)
        assertTrue("the wheel didn't scroll", mainY > 0)
    }

    /** a glide the wheel stops leaves nothing behind: the next key goes its own way, from where the list is */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aGlideTheWheelStopsLeavesNothing() = page {
        keys!!.key(Key.PageDown, false); frames(2)
        scene.sendPointerEvent(PointerEventType.Enter, Offset(500f, 200f))
        scene.sendPointerEvent(PointerEventType.Scroll, Offset(500f, 200f), scrollDelta = Offset(0f, 1f))
        frames(60)
        wheelLetGo()
        val at = mainY
        assertTrue(press(Key.DirectionUp))
        assertEquals(at - 48, mainY)
    }

    /** a list the hand can't scroll (the grey cards while a page loads) doesn't take the keys */
    @Test fun aListTheHandCantScroll() {
        val keys = KeyScroll()
        val scene = ImageComposeScene(800, 500, Density(1f))
        try {
            scene.setContent {
                CompositionLocalProvider(LocalKeyScroll provides keys) {
                    LazyColumn(Modifier.fillMaxSize(), userScrollEnabled = false) { items(rows) { Box(Modifier.height(50.dp)) } }
                }
            }
            scene.render()
            assertFalse(keys.key(Key.PageDown, false))
        } finally { scene.close() }
    }

    /** a dialog over the page: its list goes, the page behind it stays; closed, the page goes again */
    @Test fun aDialogInFront() {
        val keys = KeyScroll()
        val page = listState()
        val inDialog = listState()
        var open by mutableStateOf(true)
        val scene = ImageComposeScene(800, 500, Density(1f))
        var t = 0L
        fun frames() = repeat(30) { t += 16_000_000; scene.render(t) }
        try {
            scene.setContent {
                CompositionLocalProvider(LocalKeyScroll provides keys) {
                    LazyColumn(Modifier.fillMaxSize(), state = page) { items(rows) { Box(Modifier.height(50.dp)) } }
                    if (open) androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                        LazyColumn(Modifier.width(300.dp).height(200.dp), state = inDialog) { items(rows) { Box(Modifier.height(50.dp)) } }
                    }
                }
            }
            frames()
            assertTrue(keys.key(Key.PageDown, false)); frames()
            assertEquals(0, page.firstVisibleItemIndex)
            assertEquals(180, inDialog.firstVisibleItemIndex * 50 + inDialog.firstVisibleItemScrollOffset)
            open = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            frames()
            assertTrue(keys.key(Key.PageDown, false)); frames()
            assertEquals(450, page.firstVisibleItemIndex * 50 + page.firstVisibleItemScrollOffset)
        } finally { scene.close() }
    }

    @Test fun aListThatLeavesIsForgotten() {
        val keys = KeyScroll()
        var shown by mutableStateOf(true)
        val list = listState()
        val scene = ImageComposeScene(800, 500, Density(1f))
        try {
            scene.setContent {
                CompositionLocalProvider(LocalKeyScroll provides keys) {
                    if (shown) LazyColumn(Modifier.fillMaxSize(), state = list) { items(rows) { Box(Modifier.height(50.dp)) } }
                }
            }
            scene.render(0); scene.render(16_000_000)
            assertTrue("the list on screen", keys.key(Key.PageDown, false))
            shown = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            scene.render(32_000_000)
            assertFalse("the list gone", keys.key(Key.PageDown, false))
        } finally { scene.close() }
    }
}
