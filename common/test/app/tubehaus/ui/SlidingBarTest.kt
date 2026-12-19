package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #451: the top bar that slides away with the scroll never gets a negative height (Size(1080 x -116) crashed) */
class SlidingBarTest {
    @Test fun aShorterBarWithTheOldOffsetIsZero() {
        // a channel page's bar with tabs (252) scrolled away, then a page with the shorter bar (137)
        assertEquals(0, slidingBarHeight(137, -252f))
        assertEquals(0, slidingBarHeight(137, -137f))
    }

    @Test fun partlyScrolledAway() {
        assertEquals(137, slidingBarHeight(137, 0f))
        assertEquals(87, slidingBarHeight(137, -50f))
        assertEquals(87, slidingBarHeight(137, -49.6f))
    }

    @Test fun neverOutsideTheBar() {
        for (offset in listOf(-1000f, -252f, -137.4f, -1f, -0.4f, 0f, 0.6f, 40f)) {
            val h = slidingBarHeight(137, offset)
            assertTrue("$offset gave $h", h in 0..137)
        }
        assertEquals(0, slidingBarHeight(0, -50f))
    }
}
