package app.tubehaus.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** the video's bar: a button that comes or goes leaves the others as they were (the settings menu stays open on its page) */
class OverflowRowTest {
    /** for each button, what it remembered (stands for the gear's open page); the speed pill comes, goes and comes again */
    private fun kept(width: Int): Map<String, Set<Any>> {
        var pill by mutableStateOf(false)
        val kept = mutableMapOf<String, MutableSet<Any>>()
        fun item(key: String) = BarItem(key) {
            kept.getOrPut(key) { mutableSetOf() } += remember { Any() }
            Box(Modifier.size(40.dp))
        }
        val scene = ImageComposeScene(width, 60)
        try {
            scene.setContent {
                val items = buildList {
                    if (pill) add(item("speedPill"))
                    add(item("cast")); add(item("settings")); add(item("fullscreen"))
                }
                Row { OverflowRow(items, Modifier.weight(1f)) }
            }
            scene.render()
            // the change is made outside a snapshot: send it on, or render() may not see it
            for (on in listOf(true, false, true)) { pill = on; Snapshot.sendApplyNotifications(); scene.render() }
        } finally { scene.close() }
        return kept
    }

    /** the buttons that stay keep one and the same thing all along (the pill itself may start anew when it comes back) */
    private fun assertStayed(kept: Map<String, Set<Any>>) {
        assertTrue("the pill was never shown", kept["speedPill"].orEmpty().isNotEmpty())
        for (key in listOf("cast", "settings", "fullscreen")) assertEquals(key, 1, kept.getValue(key).size)
    }

    @Test fun wideBar() = assertStayed(kept(400))

    // room for two and the ⋮ once the pill is there: the leftmost go into the menu, the others stay as they were
    @Test fun narrowBar() = assertStayed(kept(130))
}
