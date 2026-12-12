package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class RhythmTest {
    // 2026-12-07 was a Monday; 00:00 UTC
    private val mon = 1_796_601_600L
    private val day = 86_400L

    @Before fun english() { L.lang = "en" }

    @Test fun keepsToDaysAndAnHour() {
        // Tuesdays and Fridays at 18:xx UTC, four weeks
        val t = (0 until 4).flatMap { w -> listOf(mon + (w * 7 + 1) * day + 18 * 3600 + 120, mon + (w * 7 + 4) * day + 18 * 3600 + 600) }
        assertEquals("Usually uploads on Tue, Fri · around 18:00", Rhythm.line(t, 0))
    }

    @Test fun theZoneMovesTheHour() {
        val t = (0 until 6).map { mon + it * 3 * day + 10 * 3600 }
        assertEquals("Uploads about every 3 days · around 19:00", Rhythm.line(t, 9 * 3600))
    }

    @Test fun tooFewSaysNothing() {
        assertNull(Rhythm.line(listOf(mon, mon + day), 0))
    }
}
