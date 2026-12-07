package app.tubehaus.ui

import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #328: the watch page's related list goes on past its first page, as Playback.related loads it. */
class RelatedPagesTest {
    private val first = listOf<Item>(Video("aaaaaaaaaaa", "A"), Video("bbbbbbbbbbb", "B"))

    private fun pager(pages: Map<String, Page<Item>>, asked: MutableList<String> = ArrayList()) =
        Pager({ Page(first, "t1") }, { t -> asked += t; pages[t] ?: error("no page $t") })

    @Test fun laterPagesAddTheirMixesAndPlaylists() = runBlocking {
        val asked = ArrayList<String>()
        val p = pager(mapOf(
            // a video already in the list comes again: it stays where it was
            "t1" to Page(listOf(Video("bbbbbbbbbbb", "B"), Playlist("RDaaaaaaaaaaa", "Mix", seed = "aaaaaaaaaaa", kind = Playlist.Kind.MIX)), "t2"),
            "t2" to Page(listOf(Playlist("OLAK5uy_x", "Album", kind = Playlist.Kind.ALBUM), Video("ccccccccccc", "C")), null),
        ), asked)
        p.load()
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb"), p.items.map { it.id })
        assertEquals("t1", p.next)
        p.loadMore()
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb", "RDaaaaaaaaaaa"), p.items.map { it.id })
        assertEquals("t2", p.next)
        p.loadMore()
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb", "RDaaaaaaaaaaa", "OLAK5uy_x", "ccccccccccc"), p.items.map { it.id })
        assertNull(p.next)
        p.loadMore()        // the end: nothing more is asked for
        assertEquals(listOf("t1", "t2"), asked)
    }

    @Test fun aPageThatFailsOrRepeatsEndsTheList() = runBlocking {
        val p = pager(mapOf("t1" to Page(listOf(Video("ccccccccccc", "C")), "t1")))
        p.load(); p.loadMore()
        assertEquals(3, p.items.size)
        assertNull(p.next)
        val q = pager(emptyMap())
        q.load(); q.loadMore()
        assertEquals(2, q.items.size)
        assertNull(q.next)
    }
}
