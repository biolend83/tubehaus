package app.tubehaus.data

import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

/** An imported playlist holds each video once (the same link twice crashed the list, #499), and the next import of the same name goes into it (#497) */
class PlaylistImportTest {
    private val a = "dQw4w9WgXcQ"
    private val b = "9bZkp7q19f0"
    private val c = "aaaaaaaaaaa"

    private fun withStore(block: (Store) -> Unit) {
        val dir = Files.createTempDirectory("tubehaus-pl").toFile()
        try { block(Store(dir.toOkioPath())) } finally { dir.deleteRecursively() }
    }

    // a list with titles beside the links keeps every row, so the same link twice reaches the merge twice
    private fun csv(vararg ids: String) = "Title,URL\n" + ids.joinToString("") { "Song $it,https://www.youtube.com/watch?v=$it\n" }

    @Test
    fun theSameLinkTwiceOnce() = withStore { s ->
        val p = Transfer.parse(csv(a, b, a), "My Mix.csv")
        assertEquals("My Mix", p.playlists.single().first)
        val r = Transfer.merge(s, p)
        val pl = s.lib.value.playlists.values.single()
        assertEquals(listOf(a, b), pl.items.map { it.id })
        assertEquals(1, r.playlists)
        assertEquals(2, r.videos)
    }

    @Test
    fun theSameNameAgainGoesIntoIt() = withStore { s ->
        Transfer.merge(s, Transfer.parse(csv(a, b, a), "My Mix.csv"))
        // the next export of the same list: one more video and the others again
        val r = Transfer.merge(s, Transfer.parse("https://youtu.be/$b\nhttps://youtu.be/$c\nhttps://youtu.be/$a\n", "My Mix.txt"))
        val pl = s.lib.value.playlists.values.single()
        assertEquals("My Mix", pl.title)
        assertEquals(listOf(a, b, c), pl.items.map { it.id })
        assertEquals(0, r.playlists)
        assertEquals(1, r.videos)
        // a third time, with one of them twice, adds nothing
        Transfer.merge(s, Transfer.parse(csv(c, c, a), "My Mix.csv"))
        assertEquals(listOf(a, b, c), s.lib.value.playlists.values.single().items.map { it.id })
    }
}
