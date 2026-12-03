package app.tubehaus.data

import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Library sync between two devices (#242): each side's export merged into the other leaves both with everything */
class LibrarySyncTest {
    private fun store(name: String): Store = Store(Files.createTempDirectory("tubehaus-sync-$name").toFile().toOkioPath())

    @Test
    fun bothEndUpWithEverything() {
        val a = store("a"); val b = store("b")
        val chA = "UC" + "a".repeat(22); val chB = "UC" + "b".repeat(22)
        a.lib.update { it.copy(subs = mapOf(chA to Sub("A")), hist = listOf(Meta("aaaaaaaaaaa", at = 100)), pos = mapOf("aaaaaaaaaaa" to listOf(30L, 600L, 100L)),
            playlists = mapOf("HPa" to PlaylistData("Mine", listOf(Meta("ppppppppppp")), 1))) }
        b.lib.update { it.copy(subs = mapOf(chB to Sub("B")), hist = listOf(Meta("bbbbbbbbbbb", at = 200)), likes = listOf(Meta("lllllllllll"))) }
        val fromA = Transfer.exportFile(a.lib.value, "tubehaus").second.decodeToString()
        val fromB = Transfer.exportFile(b.lib.value, "tubehaus").second.decodeToString()
        Transfer.merge(b, Transfer.parse(fromA))
        Transfer.merge(a, Transfer.parse(fromB))
        for (s in listOf(a, b)) {
            val l = s.lib.value
            assertEquals(setOf(chA, chB), l.subs.keys)
            assertEquals(listOf("bbbbbbbbbbb", "aaaaaaaaaaa"), l.hist.map { it.id })
            assertEquals(30L, l.pos["aaaaaaaaaaa"]?.get(0))
            assertTrue(l.playlists.values.any { it.title == "Mine" })
            assertEquals(listOf("lllllllllll"), l.likes.map { it.id })
        }
        // a second sync adds nothing twice
        Transfer.merge(b, Transfer.parse(fromA))
        assertEquals(1, b.lib.value.playlists.size)
        assertEquals(2, b.lib.value.hist.size)
    }
}
