package app.tubehaus.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When YouTube's RSS feeds count as down. */
class RssStateTest {
    private val hour = 3_600_000L

    @Test fun oneFailureDoesNotStopTheOthers() {
        val s = RssState()
        s.failed(0)
        assertFalse(s.down(1))
    }

    @Test fun eightFailuresInARowDoForAnHour() {
        val s = RssState()
        repeat(7) { s.failed(0) }
        assertFalse(s.down(1))
        s.failed(0)
        assertTrue(s.down(hour - 1))
        assertFalse(s.down(hour))
    }

    @Test fun lateAnswersDoNotCountForTheNextHour() {
        val s = RssState()
        repeat(15) { s.failed(0) }
        s.failed(hour)
        assertFalse(s.down(hour + 1))
    }

    @Test fun aFeedThatAnswersStartsTheCountAgain() {
        val s = RssState()
        repeat(7) { s.failed(0) }
        s.ok()
        repeat(7) { s.failed(0) }
        assertFalse(s.down(1))
    }
}
