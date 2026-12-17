package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** the hour of "… around HH:00" on a channel's page ([Rhythm.line]) */
class RhythmHourTest {
    // 2026-12-07 was a Monday; 00:00 UTC
    private val mon = 1_796_601_600L
    private val day = 86_400L

    @Before fun english() { L.lang = "en" }

    @Test fun allInOneHourIsThatHour() {
        // every other day at 18:05 UTC: 18:00, not 17:00 (the window round 17 holds them as well)
        val t = (0 until 8).map { mon + it * 2 * day + 18 * 3600 + 300 }
        assertEquals("Uploads about every 2 days · around 18:00", Rhythm.line(t, 0))
    }

    @Test fun twoHoursTheBusierOne() {
        // 3 at 18:50, 5 at 19:05: the windows round 18 and 19 hold all 8; 19 has more of its own
        val t = (0 until 3).map { mon + it * 2 * day + 18 * 3600 + 3000 } + (3 until 8).map { mon + it * 2 * day + 19 * 3600 + 300 }
        assertEquals("Uploads about every 2 days · around 19:00", Rhythm.line(t, 0))
    }

    @Test fun inTheUsersZone() {
        // 18:05 UTC, two hours ahead (Vilnius in winter): 20:00
        val t = (0 until 8).map { mon + it * 2 * day + 18 * 3600 + 300 }
        assertEquals("Uploads about every 2 days · around 20:00", Rhythm.line(t, 2 * 3600))
    }
}
