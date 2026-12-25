package app.tubehaus.rec

import app.tubehaus.data.Library
import app.tubehaus.data.Meta
import app.tubehaus.data.MusicData
import app.tubehaus.data.SongMeta
import app.tubehaus.data.Sub
import app.tubehaus.data.Taste
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings → Keep music apart: songs heard before it was turned on leave Home too (Discord) */
class SongsTest {
    private val music = MusicData(recent = listOf(SongMeta("song1", "Midnight Rain", "Velvet", "UCartist")),
        liked = listOf(SongMeta("song2", "Travel Lathe", "Velvet", "UCartist")))
    private val lib = Library(hist = listOf(
        Meta("song3", "Paper Moon", "Harbor - Topic", "UCtopic"),
        Meta("vid1", "Restoring a rusty lathe", "Workshop", "UCshop"),
    ))
    private val songs = Songs(music, lib, setOf("travel"))

    @Test fun whatSongsTaughtIsLeftOut() {
        val t = songs.outOf(Taste(
            ch = mapOf("UCartist" to 5.0, "UCtopic" to 3.0, "UCshop" to 2.0),
            names = mapOf("UCtopic" to "Harbor - Topic", "UCshop" to "Workshop"),
            kw = mapOf("midnight" to 2.0, "velvet" to 3.0, "harbor" to 1.0, "lathe" to 1.5, "travel" to 2.0, "rusty" to 1.0, "rain" to -1.0),
            kwTime = mapOf("wdm" to mapOf("velvet" to 1.0, "lathe" to 1.0)),
            related = mapOf("song1" to listOf(Meta("x")), "song3" to listOf(Meta("y")),
                "vid1" to listOf(Meta("vid2", authorId = "UCshop"), Meta("song9", authorId = "UCartist"))),
        ))
        assertEquals(mapOf("UCshop" to 2.0), t.ch)
        // a word a video has too, a starter topic and a dislike stay
        assertEquals(setOf("lathe", "travel", "rusty", "rain"), t.kw.keys)
        assertEquals(mapOf("wdm" to mapOf("lathe" to 1.0)), t.kwTime)
        assertEquals(mapOf("vid1" to listOf("vid2")), t.related.mapValues { (_, l) -> l.map { it.id } })
    }

    @Test fun aSubscribedArtistStays() {
        val t = Songs(music, lib.copy(subs = mapOf("UCartist" to Sub("Velvet", "", 0)))).outOf(Taste(ch = mapOf("UCartist" to 5.0)))
        assertEquals(mapOf("UCartist" to 5.0), t.ch)
    }

    @Test fun songsAreTold() {
        assertTrue(songs.has("song1", "", ""))
        assertTrue(songs.has("new", "UCartist", "Velvet"))
        assertTrue(songs.has("new", "UCother", "Someone - Topic"))
        assertFalse(songs.has("vid1", "UCshop", "Workshop"))
    }
}
