package app.tubehaus.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Music in this video" (#491): the songs YouTube names in a video's description. The cards are YouTube's own ("next"
 * answers for 6uLPKdGU-xo, PeonBmeFR8o and 9A3HjZGbu38, December 2026), cut down to what is read, as in the server's tests.
 */
class VideoMusicTest {
    private val cover = "https://yt3.googleusercontent.com/"
    private val vlog = listOf(
        VideoSong("Parallax", "Luwaks", "Reversed Beginning", cover + "oLtXBc5c", "cJbYtOJoNYs"),
        VideoSong("Around and Around", "Sun Chime", "Summaries", cover + "giHohldd", "PI3DRycVynQ"),
        VideoSong("Amanecer", "El Neón", "Serpiente", cover + "ZuSrzn61", "psRTVtON2U4"),
        VideoSong("Vegas", "Onda Norte", "Summer Feelings", cover + "FrvUtJ0I", "m5LCsHOLCQg"),
    )
    private val holdUp = VideoSong("Hold Up", "Beyoncé", "Lemonade", cover + "CAhOO7wX")

    private fun card(s: VideoSong): JsonElement = buildJsonObject {
        put("videoAttributeViewModel", buildJsonObject {
            put("image", Json.parseToJsonElement("""{"sources":[{"url":"${s.cover}"}]}"""))
            put("imageStyle", "VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE")
            put("title", s.song)
            put("subtitle", s.artist)
            put("secondarySubtitle", buildJsonObject { put("content", s.album) })
            put("overflowMenuOnTap", Json.parseToJsonElement("""{"innertubeCommand":{"confirmDialogEndpoint":{}}}"""))
            s.videoId?.let { put("onTap", Json.parseToJsonElement("""{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=$it"}},"watchEndpoint":{"videoId":"$it"}}}""")) }
        })
    }

    private fun section(cards: JsonElement, icon: String = "MUSIC", title: String = "Music") = Json.parseToJsonElement(
        """{"horizontalCardListRenderer":{"cards":$cards,"header":{"richListHeaderRenderer":{"title":{"simpleText":"$title"}}},
           "footerButton":{"buttonViewModel":{"iconName":"$icon","titleFormatted":{"content":"$title"}}}}}""")

    private fun cards(vararg s: VideoSong) = JsonArray(s.map(::card))

    /** a watch page's answer with these parts in its description panel, which stands among other panels */
    private fun answer(vararg items: JsonElement) = Json.parseToJsonElement(
        """{"engagementPanels":[{"engagementPanelSectionListRenderer":{"content":{"adsEngagementPanelContentRenderer":{"hack":true}}}},
           {"engagementPanelSectionListRenderer":{"content":{"structuredDescriptionContentRenderer":{"items":[
             {"videoDescriptionHeaderRenderer":{}},{"expandableVideoDescriptionBodyRenderer":{}},
             ${items.joinToString(",")}${if (items.isEmpty()) "" else ","}{"videoDescriptionInfocardsSectionRenderer":{}}]}}}}]}""")

    @Test fun everySongOfAVideo() {
        assertEquals(vlog, Music.videoMusic(answer(section(cards(*vlog.toTypedArray())))))
    }

    @Test fun aSongWithoutAVideoInAnyLanguage() {
        for (title in listOf("Music", "Musik", "음악")) {
            val m = Music.videoMusic(answer(section(cards(holdUp), title = title)))
            assertEquals(listOf(holdUp), m)
            assertNull(m[0].videoId)
        }
    }

    @Test fun theListWithoutItsButton() {
        // as YouTube sends it to some requests (December 2026): no footerButton, the cards alone tell it
        val bare = Json.parseToJsonElement("""{"horizontalCardListRenderer":{"cards":${cards(*vlog.toTypedArray())},
            "header":{"richListHeaderRenderer":{"title":{"simpleText":"Music"}}},"style":{"type":"HORIZONTAL_CARD_LIST_STYLE_TYPE_ENGAGEMENT_PANEL_SECTION"}}}""")
        assertEquals(vlog, Music.videoMusic(answer(bare)))
        // round pictures (people), or a card of another kind among them: not songs
        val round = Json.parseToJsonElement(bare.toString().replace("VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE", "VIDEO_ATTRIBUTE_IMAGE_STYLE_CIRCLE"))
        assertEquals(emptyList<VideoSong>(), Music.videoMusic(answer(round)))
        val mixed = Json.parseToJsonElement(bare.toString().replaceFirst("""{"videoAttributeViewModel"""", """{"macroMarkersListItemRenderer":{}},{"videoAttributeViewModel""""))
        assertEquals(emptyList<VideoSong>(), Music.videoMusic(answer(mixed)))
    }

    @Test fun peopleAndChaptersAreNoSongs() {
        val people = Json.parseToJsonElement("""{"videoAttributesSectionViewModel":{"headerTitle":"People mentioned","videoAttributeViewModels":[
            {"videoAttributeViewModel":{"title":"Mack Geiger","subtitle":"Australian country musician"}}]}}""")
        val chapters = Json.parseToJsonElement("""{"horizontalCardListRenderer":{"cards":[{"macroMarkersListItemRenderer":{"title":{"simpleText":"Intro"}}}]}}""")
        assertEquals(emptyList<VideoSong>(), Music.videoMusic(answer(people, chapters)))
        assertEquals(emptyList<VideoSong>(), Music.videoMusic(answer(section(cards(holdUp), icon = "PERSON"))))
        assertEquals(1, Music.videoMusic(answer(people, chapters, section(cards(holdUp)))).size)
    }

    @Test fun oddAnswers() {
        val odd = listOf("{}", "null", """{"engagementPanels":null}""", """{"engagementPanels":[null,"x"]}""")
            .map { Json.parseToJsonElement(it) } + answer(section(JsonPrimitive("x"))) +
            answer(section(Json.parseToJsonElement("""[null,{},{"videoAttributeViewModel":null},{"videoAttributeViewModel":{"subtitle":"no title"}},{"videoAttributeViewModel":{"title":"  "}}]""")))
        for (nx in odd) assertEquals(nx.toString(), emptyList<VideoSong>(), Music.videoMusic(nx))
        assertEquals(emptyList<VideoSong>(), Music.videoMusic(null))
        val bare = Json.parseToJsonElement("""[{"videoAttributeViewModel":{"title":"Song"}}]""")
        assertEquals(listOf(VideoSong("Song", "", "", "", null)), Music.videoMusic(answer(section(bare))))
    }

    @Test fun onlyYouTubesPicturesAndIds() {
        for (url in listOf("https://example.org/a.jpg", "http://yt3.googleusercontent.com/a", "https://yt3.googleusercontent.com.evil.org/a", "https://[x")) {
            val bad = card(vlog[0].copy(cover = url, videoId = "../etc/pass"))
            assertEquals(listOf(vlog[0].copy(cover = "", videoId = null)), Music.videoMusic(answer(section(JsonArray(listOf(bad))))))
        }
    }

    @Test fun theServersAnswerToo() {
        val list = Json.parseToJsonElement("""[
            {"song":"Parallax","artist":"Luwaks","album":"Reversed Beginning","cover":"${vlog[0].cover}","videoId":"cJbYtOJoNYs"},
            {"song":"Hold Up","artist":"Beyoncé","album":"Lemonade","cover":"${holdUp.cover}"},
            {"song":"","artist":"no song"}, null, "x",
            {"song":"Odd","videoId":"../etc/pass","cover":"https://example.org/a.jpg"}]""")
        assertEquals(listOf(vlog[0], holdUp, VideoSong("Odd", "", "", "", null)), Music.serverMusic(list))
        assertEquals(emptyList<VideoSong>(), Music.serverMusic(null))
        assertEquals(emptyList<VideoSong>(), Music.serverMusic(JsonObject(emptyMap())))
    }

    @Test fun aSongWithoutAVideoIsItsAlbumsTrackByItsArtist() {
        assertTrue(Music.byArtist("Album • Beyoncé • 2016", "Beyoncé"))
        assertTrue(Music.byArtist("EP • RESCENE • 2024", "RESCENE (리센느)"))
        assertTrue(Music.byArtist("Single • Luwaks & Sun Chime • 2025", "Sun Chime"))
        assertTrue(Music.byArtist("Album • IU • 2019", "IU, Suga"))
        // a karaoke or tribute single named after the song
        assertFalse(Music.byArtist("Single • Karaoke Hits • 2016", "Beyoncé"))
        assertFalse(Music.byArtist("Album • Beyoncé • 2016", ""))

        val lemonade = listOf(Song("a1", "Pray You Catch Me", "Beyoncé", lengthSec = 196), Song("a2", "Hold Up", "Beyoncé", lengthSec = 221),
            Song("a3", "Hold Up (Live)", "Beyoncé", lengthSec = 0))
        assertEquals("a2", Music.trackOf(lemonade, "Hold Up")?.id)
        assertEquals("a2", Music.trackOf(lemonade, "hold up!")?.id)
        // the song of a music video is no longer than the video, a few seconds of rounding aside
        assertEquals("a2", Music.trackOf(lemonade, "Hold Up", maxSec = 219)?.id)
        assertNull(Music.trackOf(lemonade, "Hold Up", maxSec = 200))
        assertNull(Music.trackOf(lemonade, "Sorry"))
        assertEquals("b1", Music.trackOf(listOf(Song("b1", "좋은 날", "IU", lengthSec = 230)), "Good day (좋은 날)")?.id)
    }

    @Test fun anotherVersionIsNotTheAlbumsRecording() {
        // live, a remix...: not looked up at all (no request), as on the server; the video itself or the search instead
        kotlinx.coroutines.runBlocking {
            for (title in listOf("Hold Up (Live)", "Butter (Hotter Remix)", "Hold Up - Acoustic Version")) assertNull(title, Music.songOf(title, "Beyoncé"))
        }
        // what is in brackets is another name of the song, not a guest or where it is from
        val album = listOf(Song("c1", "Featuring", "X", lengthSec = 200), Song("c2", "From", "X", lengthSec = 200), Song("c3", "Butter", "X", lengthSec = 164))
        assertNull(Music.trackOf(album, "Sorry (feat. Featuring)"))
        assertNull(Music.trackOf(album, "Sorry (From)"))
        assertEquals("c3", Music.trackOf(album, "Butter (feat. Megan)")?.id)
        // a word that only begins like one is a name: "(Without You)"
        assertEquals("d1", Music.trackOf(listOf(Song("d1", "Without You", "X", lengthSec = 200)), "Lied (Without You)")?.id)
    }
}
