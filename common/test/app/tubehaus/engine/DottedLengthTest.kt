package app.tubehaus.engine

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** In Indonesian YouTube writes a length "15.59", not "15:59": on channel pages, in search and in YouTube Music */
class DottedLengthTest {
    @Test fun bothWaysOfWritingALength() {
        assertEquals(245, secondsOf("4:05"))
        assertEquals(3723, secondsOf("1:02:03"))
        assertEquals(245, secondsOf("4.05"))
        assertEquals(959, secondsOf("15.59"))
        assertEquals(3723, secondsOf("1.02.03"))
        assertEquals(959, secondsOf(" 15.59 "))
    }

    @Test fun otherNumbersAreNoLength() {
        for (s in listOf("4.5", "1.234", "1.2.3", "4K", "New", "Baru", "")) {
            assertEquals(s, 0, secondsOf(s))
            assertFalse(s, isLength(s))
        }
        // a band's name is no length (a plain number still reads as seconds, as before)
        assertFalse(isLength("1975"))
        assertTrue(isLength("3.38"))
        assertTrue(isLength("3:38"))
    }

    /** a video on a channel's Videos tab, as it came in Indonesian (UCsXVk37bltHxD1rDPwtNM8Q, hl=id, 2026-12-19), cut down */
    @Test fun aChannelPageInIndonesian() {
        val page = """{"contents":[{"lockupViewModel":{"contentId":"h_eoe--f5Jk","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
            "contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[
                {"thumbnailBadgeViewModel":{"text":"Baru","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}},
                {"thumbnailBadgeViewModel":{"text":"15.59","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}]}},
            "metadata":{"lockupMetadataViewModel":{"title":{"content":"Video"},
                "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"1,2 rb x ditonton"}},{"text":{"content":"3 hari yang lalu"}}]}]}}}}}}]}"""
        val v = parseItems(Json.parseToJsonElement(page).at("contents")).filterIsInstance<Video>().single()
        assertEquals(959, v.lengthSec)
    }
}
