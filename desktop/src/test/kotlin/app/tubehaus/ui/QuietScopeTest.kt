package app.tubehaus.ui

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** background work of a composable that fails: only that work ends, and the window goes on drawing (#516) */
class QuietScopeTest {
    /** a window with a composable that has a scope; [body] gets the scope, how to draw once, and what was drawn last */
    private fun window(body: (CoroutineScope, show: (Int) -> Unit, drawn: () -> Int) -> Unit) {
        var tick by mutableIntStateOf(0)
        var drawn = 0
        lateinit var scope: CoroutineScope
        val scene = ImageComposeScene(40, 40)
        // the change is made outside a snapshot: send it on, or render() may not see it
        fun show(n: Int) { tick = n; Snapshot.sendApplyNotifications(); scene.render() }
        try {
            scene.setContent {
                val now = tick
                // -1: it leaves the screen
                if (now >= 0) scope = rememberQuietScope()
                SideEffect { drawn = now }
            }
            scene.render()
            body(scope, ::show) { drawn }
        } finally { scene.close() }
    }

    @Test fun aFailedLaunchEndsOnlyItself() = window { scope, show, drawn ->
        val other = scope.launch { awaitCancellation() }
        scope.launch { error("launch") }
        show(1)
        assertEquals(1, drawn())
        assertTrue(other.isActive)
        var ran = false
        scope.launch { ran = true }
        show(2)
        assertTrue(ran)
    }

    @Test fun aFailedAsyncEndsOnlyItself() = window { scope, show, drawn ->
        val d = scope.async { error("async") }
        show(1); show(2)
        assertTrue(d.isCancelled)
        assertEquals(2, drawn())
        assertTrue(scope.isActive)
    }

    @Test fun theWorkEndsWithTheComposable() = window { scope, show, _ ->
        val work = scope.launch { awaitCancellation() }
        show(1)
        assertTrue(work.isActive)
        show(-1)
        assertFalse(work.isActive)
        assertFalse(scope.isActive)
    }
}
