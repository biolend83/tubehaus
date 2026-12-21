package app.tubehaus.desktop

import app.tubehaus.data.Store
import app.tubehaus.engine.Video
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Platform
import app.tubehaus.ui.PlayerState
import app.tubehaus.ui.VideoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toOkioPath
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.swing.SwingUtilities

class WindowCloseTest {
    @get:Rule val tmp = TemporaryFolder()

    // Keep the real desktop player ownership and use a local state for playback.
    // No native window, decoder or network connection is needed.
    private inner class Window(parent: AppState? = null) {
        val desktop = DesktopPlatform()
        val position = MutableStateFlow(PlayerState())
        var stops = 0
        val platform = object : Platform by desktop {
            override val dataDir = tmp.newFolder().toOkioPath()
            override val cacheDir = dataDir
            override val player = object : VideoPlayer by desktop.mpv {
                override val state = position
                override fun stop() { stops++; position.value = PlayerState() }
            }
        }
        val state = AppState(platform, parent?.store ?: Store(platform.dataDir), parent)
        fun close(after: () -> Unit = {}) = desktop.closeWindow(state, after)
    }

    private fun renewers() = (LocalProxy::class.java.getDeclaredField("renewers")
        .apply { isAccessible = true }.get(null) as List<*>).size

    private fun await(worker: Thread) {
        worker.join(5_000)
        assertFalse("window shutdown hung", worker.isAlive)
    }

    @Test fun closeAndQuitShareOneShutdownAndRemoveBothPlayers() = runBlocking {
        val baseline = renewers()
        val root = Window()
        val child = Window(root.state)
        var callbacks = 0
        try {
            val worker = withContext(Dispatchers.Main) {
                assertEquals(!child.desktop.tv, child.desktop.previewPlayer != null)
                assertEquals(baseline + if (child.desktop.tv) 2 else 3, renewers())
                child.close {
                    assertTrue(SwingUtilities.isEventDispatchThread())
                    callbacks++
                }.also {
                    assertNotSame(Thread.currentThread(), it)
                    assertSame(it, child.close())
                    assertNull(child.desktop.previewPlayer)
                }
            }
            await(worker)
            withContext(Dispatchers.Main) {
                assertSame(worker, child.close())
                assertEquals(1, callbacks)
                assertEquals(1, child.stops)
                assertFalse(child.state.scope.isActive)
                assertTrue(root.state.scope.isActive)
                assertEquals(baseline + 1, renewers())
                assertEquals(!root.desktop.tv, root.desktop.previewPlayer != null)
            }
        } finally {
            await(withContext(Dispatchers.Main) { child.close() })
            await(withContext(Dispatchers.Main) { root.close() })
        }
        assertEquals(baseline, renewers())
    }

    @Test fun finalPositionIsSavedBeforeCancellationAndTheStoreStaysLive() = runBlocking {
        val root = Window()
        val child = Window(root.state)
        val video = Video("localWindow", "Synthetic", lengthSec = 240)
        val store = root.state.store
        try {
            assertSame(root.state.scope, child.state.streamScope)
            assertNotSame(root.state.scope, child.state.scope)
            child.position.value = PlayerState(videoId = video.id, positionMs = 91_000, durationMs = 240_000)
            withTimeout(5_000) { child.state.player.state.first { it.positionMs == 91_000L } }
            await(withContext(Dispatchers.Main) {
                // Close in the same event, before the queued network lookup can run.
                child.state.playback.open(video)
                child.close()
            })
            assertEquals(91L, store.position(video.id))
            val updated = root.state.scope.async { store.settings.state.first { it.hideThumbs } }
            store.settings.update { it.copy(hideThumbs = true) }
            assertTrue(withTimeout(5_000) { updated.await() }.hideThumbs)
            assertEquals(0, root.stops)
        } finally {
            await(withContext(Dispatchers.Main) { child.close() })
            await(withContext(Dispatchers.Main) { root.close() })
        }
    }
}
