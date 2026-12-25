package app.tubehaus.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.unit.Density
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** a message goes away on its own after Material's time, a new one gets its full time, an Indefinite one stays (#648, #649) */
class ToastTimeoutTest {
    /** coroutine time that only moves when the test moves it, so the 4 s don't have to be waited for */
    @OptIn(InternalCoroutinesApi::class)
    private class Clock : CoroutineDispatcher(), Delay {
        private var now = 0L
        private val due = ArrayList<Pair<Long, CancellableContinuation<Unit>>>()
        override fun isDispatchNeeded(context: CoroutineContext) = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            due += now + timeMillis to continuation
        }
        fun advance(ms: Long) {
            now += ms
            due.removeAll { !it.second.isActive }
            val ready = due.filter { it.first <= now }.sortedBy { it.first }
            due.removeAll(ready.toSet())
            ready.forEach { (_, c) -> if (c.isActive) c.resume(Unit) }
        }
    }

    private object Silent : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        override fun load(s: Stream, o: PlayOptions) {}
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) {}
        override fun setSpeed(x: Float) {}
        override fun setHeight(h: Int) {}
        override fun setCaptions(c: Caption?, translateTo: String?) {}
        override fun setLoop(on: Boolean) {}
        override fun stop() {}
        @Composable override fun View(modifier: Modifier) {}
    }

    // the Undo button asks the platform whether it is a TV
    private object Computer : Platform {
        override val name = "desktop"
        override val dataDir = File(System.getProperty("java.io.tmpdir")).toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    /** the toast host on its own; [shown] says which message is up after each step */
    private fun host(test: (clock: Clock, state: SnackbarHostState, show: (String, SnackbarDuration, String?) -> Deferred<SnackbarResult>, shown: () -> String?) -> Unit) {
        val clock = Clock()
        val state = SnackbarHostState()
        val scope = CoroutineScope(clock)
        val scene = ImageComposeScene(400, 200, Density(1f), clock) {
            CompositionLocalProvider(LocalPlatform provides Computer) { TubeTheme(2) { ToastHost(state) } }
        }
        var t = 0L
        fun frames() = repeat(5) { t += 16_000_000; scene.render(t) }
        try {
            frames()
            test(clock, state, { msg, d, action -> scope.async { state.showSnackbar(msg, action, duration = d) }.also { frames() } }) {
                frames(); state.currentSnackbarData?.visuals?.message
            }
        } finally { scope.cancel(); scene.close() }
    }

    @Test fun aShortOneGoesAfterFourSeconds() = host { clock, _, show, shown ->
        show("one", SnackbarDuration.Short, null)
        show("two", SnackbarDuration.Short, null)
        clock.advance(3_900)
        assertEquals("one", shown())
        clock.advance(200)
        // the next one comes up and has its own 4 s, not what was left of the first's
        assertEquals("two", shown())
        clock.advance(3_800)
        assertEquals("two", shown())
        clock.advance(200)
        assertNull(shown())
    }

    @Test fun anIndefiniteOneStays() = host { clock, state, show, shown ->
        show("stays", SnackbarDuration.Indefinite, null)
        clock.advance(600_000)
        assertEquals("stays", shown())
        state.currentSnackbarData!!.dismiss()
        assertNull(shown())
    }

    // AppState.toast with Undo: up for 10 s, then gone as Dismissed, so the Undo doesn't run
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anUndoGoesAfterTenSecondsUnused() = host { clock, _, show, shown ->
        val r = show("deleted", SnackbarDuration.Long, "Undo")
        clock.advance(9_900)
        assertEquals("deleted", shown())
        clock.advance(200)
        assertNull(shown())
        assertEquals(SnackbarResult.Dismissed, r.getCompleted())
    }

    // as Material's bar: settings that ask for more time to read stretch it
    @Test fun accessibilityTimeIsKept() {
        val slow = object : AccessibilityManager {
            override fun calculateRecommendedTimeoutMillis(originalTimeoutMillis: Long, containsIcons: Boolean,
                containsText: Boolean, containsControls: Boolean) = originalTimeoutMillis * 3
        }
        assertEquals(12_000L, toastMillis(SnackbarDuration.Short, false, slow))
        assertEquals(10_000L, toastMillis(SnackbarDuration.Long, true, null))
        assertNull(toastMillis(SnackbarDuration.Indefinite, true, slow))
    }
}
