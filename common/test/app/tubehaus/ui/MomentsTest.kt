package app.tubehaus.ui

import app.tubehaus.engine.Comment
import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsTest {
    private fun c(text: String) = Comment("i", "a", "", text, "", 0, "", "", null)

    @Test fun timesInCommentsBecomeMoments() {
        val m = Moments.of(listOf(c("2:31 this part"), c("lol at 2:33"), c("no time here"), c("1:02:05 the ending")))
        assertEquals(listOf(151_000L, 3_725_000L), m.map { it.ms })
        assertEquals(2, m[0].count)
        assertEquals("2:31 this part", m[0].text)
    }

    @Test fun aListOfTimesIsChaptersNotMoments() {
        val list = c("0:00 Intro\n1:10 Setup\n5:00 Build\n9:30 Test")
        assertTrue(Moments.of(listOf(list)).isEmpty())
        assertEquals(listOf("Intro", "Setup", "Build", "Test"), Moments.chapters(listOf(list)).map { it.title })
    }

    @Test fun aListWithoutTheStartGetsOne() {
        val ch = Moments.chapters(listOf(c("Timestamps\n0:45 First\n3:00 Second\n6:20 Third")))
        assertEquals(listOf(0L, 45_000L, 180_000L, 380_000L), ch.map { it.startMs })
    }

    @Test fun nearFindsTheClosest() {
        val m = Moments.of(listOf(c("1:00 a"), c("5:00 b")))
        assertEquals(60_000L, Moments.near(m, 61_000, 600_000)?.ms)
        assertNull(Moments.near(m, 200_000, 600_000))
    }

    @Test fun fitTakesWhatFitsFromWhereItWasLeft() {
        val a = Video("a", "", lengthSec = 600)
        val b = Video("b", "", lengthSec = 1800)
        val c = Video("c", "", lengthSec = 900)
        val d = Video("d", "", lengthSec = 300, live = true)
        val at = mapOf("c" to 600)
        val picked = fitIn(listOf(a, b, c, d), 20 * 60) { at[it.id] ?: 0 }
        assertEquals(listOf("a", "c"), picked.map { it.id })
    }
}
