package app.tubehaus.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** a Short played to its end goes into the history (#733), one swiped away doesn't */
class ShortEndedTest {
    @Test fun nearlyThere() {
        assertTrue(shortEnded(27_500, 28_000, 30_000))
        assertFalse(shortEnded(14_500, 15_000, 30_000))
    }

    @Test fun startedOver() {
        assertTrue(shortEnded(4_500, 100, 5_000))
        assertFalse("jumped back in the middle", shortEnded(15_000, 1_000, 30_000))
    }

    @Test fun nothingPlayedYet() {
        assertFalse(shortEnded(0, 0, 0))
        assertFalse("the last one's place, on the first look", shortEnded(0, 28_000, 29_000))
        assertFalse("and still the same on the second", shortEnded(28_000, 28_000, 29_000))
    }
}
