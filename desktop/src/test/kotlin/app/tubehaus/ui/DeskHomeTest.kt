package app.tubehaus.ui

import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Item
import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Test

/** a computer's Home: it draws the list Home holds now, and its Shorts come after two whole rows */
class DeskHomeTest {
    private fun video(id: String, short: Boolean = false) = Video(id, "Video $id", short = short)

    @Test fun itFollowsHomesList() {
        val home = mutableStateListOf<Item>(video("a"), video("s1", short = true), video("b"))
        var drawn = emptyList<String>()
        val scene = ImageComposeScene(100, 100)
        fun after(change: () -> Unit): List<String> {
            change()
            // the change is made outside a snapshot: send it on, or render() may not see it
            Snapshot.sendApplyNotifications()
            scene.render()
            return drawn
        }
        try {
            scene.setContent { drawn = withoutShorts(home).map { it.id } }
            assertEquals("the first page", listOf("a", "b"), after { })
            assertEquals("more came", listOf("a", "b", "c", "d"), after { home += listOf(video("c"), video("s2", short = true), video("d")) })
            assertEquals("a fresh Home, as long as the last one", listOf("e", "f", "g", "h"), after { home.clear(); home += listOf("e", "f", "g", "h").map { video(it) } })
        } finally { scene.close() }
    }

    // the Shorts go in after twice as many cards as fit in a row: counted as the grid counts them, at every width
    @Test fun itCountsTheCardsAsTheGridDoes() {
        for (width in 400..4000 step 4) {
            val grid = with(GridCells.Adaptive(320.dp)) { Density(1f).calculateCrossAxisCellSizes(width - 48, 16) }.size
            assertEquals("$width dp wide", grid, deskColumns(width.dp))
        }
    }
}
