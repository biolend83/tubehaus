package app.tubehaus.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import javax.swing.SwingUtilities

// a video playing doesn't have the screen worked out anew with every report of its position
class PlayerMomentsTest {
    @Test fun onlyWhatChangedIsReadAgain() {
        var out: Result<Unit>? = null
        SwingUtilities.invokeAndWait { out = runCatching {
            val state = MutableStateFlow(PlayerState(videoId = "a", playing = true, durationMs = 100_000))
            var calm = 0; var chapter = 0; var at = -1; var playing = false
            var t = 0L
            val scene = ImageComposeScene(100, 100)
            fun frames() = repeat(3) { Thread.sleep(5); Snapshot.sendApplyNotifications(); t += 20_000_000L; scene.render(t) }
            try {
                scene.setContent {
                    androidx.compose.foundation.layout.Box { }
                    Calm(state) { calm++; playing = it }
                    Chapter(state) { chapter++; at = it }
                }
                frames()
                assertEquals(1, calm); assertEquals(1, chapter); assertEquals(0, at)
                for (ms in 200L..5000L step 200) { state.value = state.value.copy(positionMs = ms, bufferedMs = ms + 9000); frames() }
                assertEquals("read again for the position", 1, calm); assertEquals(1, chapter)
                state.value = state.value.copy(positionMs = 30_500); frames()
                assertEquals(1, calm); assertEquals(2, chapter); assertEquals(3, at)
                state.value = state.value.copy(playing = false); frames()
                assertEquals(2, calm); assertEquals(false, playing)
            } finally { scene.close() }
        } }
        out!!.getOrThrow()
    }

    @androidx.compose.runtime.Composable
    private fun Calm(state: MutableStateFlow<PlayerState>, seen: (Boolean) -> Unit) { val st by state.calmState(); seen(st.playing) }

    @androidx.compose.runtime.Composable
    private fun Chapter(state: MutableStateFlow<PlayerState>, seen: (Int) -> Unit) { val i by state.atPosition { (it / 10_000).toInt() }; seen(i) }
}
