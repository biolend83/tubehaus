package app.tubehaus.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class UpNextWaitTest {
    /** the countdown only where someone can see and stop it: a locked phone in a car goes straight on (#752) */
    @Test fun countsDownOnlyInSight() {
        assertEquals(UP_NEXT_MS, upNextWait(inList = false, tv = false, inSight = true))
        assertEquals(800L, upNextWait(inList = false, tv = false, inSight = false))
        assertEquals(800L, upNextWait(inList = true, tv = false, inSight = true))
        assertEquals(800L, upNextWait(inList = false, tv = true, inSight = true))
    }
}
