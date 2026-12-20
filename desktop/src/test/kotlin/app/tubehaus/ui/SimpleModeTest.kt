package app.tubehaus.ui

import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Test

/** simple mode's New and Search leave Shorts out while Hide Shorts or calm mode is on (#624) */
class SimpleModeTest {
    private fun video(id: String, short: Boolean = false) = Video(id, "Video $id", short = short)
    private val mixed = listOf(video("a"), video("s1", short = true), video("b"), video("s2", short = true), video("c"))

    @Test fun shortsGoWhenTheyAreHidden() {
        assertEquals(listOf("a", "b", "c"), simpleShown(mixed, noShorts = true).map { it.id })
    }

    @Test fun shortsStayWhenTheyAreNot() {
        assertEquals(listOf("a", "s1", "b", "s2", "c"), simpleShown(mixed, noShorts = false).map { it.id })
    }

    // the order is the list's own (newest first in New, YouTube's in Search), not changed by the filter
    @Test fun theOrderStays() {
        val list = listOf(video("z"), video("s", short = true), video("m"), video("a"))
        assertEquals(listOf("z", "m", "a"), simpleShown(list, noShorts = true).map { it.id })
    }

    @Test fun onlyShortsLeavesNothing() {
        assertEquals(emptyList<String>(), simpleShown(listOf(video("s1", short = true), video("s2", short = true)), noShorts = true).map { it.id })
    }
}
