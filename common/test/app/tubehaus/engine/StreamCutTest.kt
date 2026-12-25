package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** a stream cut off part-way is told once a video, and says what comes next (#651) */
class StreamCutTest {
    @Test
    fun aCutIsNewOncePerVideoUntilItsHourIsUp() {
        val id = "cut-" + System.nanoTime()
        val t = 1_000_000L
        assertTrue(Play.markCut(id, t))
        // the picture's and the sound's requests, and mpv asking again: the same cut
        assertFalse(Play.markCut(id, t + 1_000))
        assertFalse(Play.markCut(id, t + 2_000))
        assertTrue("another video", Play.markCut("$id-b", t))
        assertTrue("an hour on", Play.markCut(id, t + 2_000 + 3_600_001))
    }

    @Test
    fun theLineSaysSabrOnlyWithoutAPickedMethod() {
        assertEquals("cut off at 3126434184 (itag 313, VISIONOS): SABR from now on", Play.cutNote(3126434184, "313", "VISIONOS", ""))
        val picked = Play.cutNote(3126434184, "313", "VISIONOS", "VISIONOS")
        assertFalse(picked, "SABR from now on" in picked)
        assertTrue(picked, "VISIONOS is picked" in picked)
    }
}
