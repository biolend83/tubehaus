package app.tubehaus.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import javax.swing.SwingUtilities

/** the music player's seek bar stays on screen from one song to the next: a drag lands by the length of the song playing */
class SeekBarNextSongTest {
    private fun <T> ui(f: () -> T): T {
        var r: Result<T>? = null
        SwingUtilities.invokeAndWait { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    @Test fun aDragOnTheNextSongLandsByItsOwnLength() {
        var length by mutableLongStateOf(100_000L)
        val sought = mutableListOf<Long>()
        val scene = ui {
            ImageComposeScene(200, 24, Density(1f), Dispatchers.Main) {
                val dur = length
                Track(value = 0f, color = Color.White, onDrag = {}, onDone = { sought += (it * dur).toLong() }, modifier = Modifier.fillMaxWidth())
            }
        }
        var t = 0L
        fun draw() = repeat(5) { ui { t += 16_000_000; scene.render(t).close() }; Thread.sleep(16) }
        fun dragToTheMiddle() {
            for ((type, x) in listOf(PointerEventType.Move to 20f, PointerEventType.Press to 20f, PointerEventType.Move to 100f, PointerEventType.Release to 100f)) {
                ui { scene.sendPointerEvent(type, Offset(x, 12f)) }
                draw()
            }
        }
        try {
            draw()
            dragToTheMiddle()
            ui { length = 200_000L }
            draw()
            dragToTheMiddle()
            assertEquals(listOf(50_000L, 100_000L), sought)
        } finally { ui { scene.close() } }
    }
}
