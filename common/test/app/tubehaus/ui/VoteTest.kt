package app.tubehaus.ui

import app.tubehaus.data.Store
import app.tubehaus.engine.Video
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** like and dislike, as the buttons under the video and over it in full screen press them (#329) */
class VoteTest {
    private fun withStore(block: (Store) -> Unit) {
        val dir = Files.createTempDirectory("tubehaus-vote-test").toFile()
        try { block(Store(dir.toOkioPath())) } finally { dir.deleteRecursively() }
    }

    private val ch = "UC" + "v".repeat(22)
    private val v = Video("vvvvvvvvvvv", "Vote Vid", "Channel V", ch, lengthSec = 60)

    @Test
    fun oneCancelsTheOtherAndASecondPressTakesItBack() = withStore { store ->
        assertTrue(vote(store, v, like = true))
        assertTrue(store.inList("likes", v.id))
        assertEquals(1.0, store.taste.value.ch[ch]!!, 1e-9)

        assertTrue(vote(store, v, like = false))
        assertTrue(store.inList("dislikes", v.id))
        assertFalse(store.inList("likes", v.id))
        assertEquals(-0.5, store.taste.value.ch[ch]!!, 1e-9)

        // taken back: off the list, and the channel's taste stays as it was
        assertFalse(vote(store, v, like = false))
        assertFalse(store.inList("dislikes", v.id))
        assertFalse(store.inList("likes", v.id))
        assertEquals(-0.5, store.taste.value.ch[ch]!!, 1e-9)
    }
}
