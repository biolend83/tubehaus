package app.tubehaus.engine

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A playlist past its first 100 videos: the page after them comes from the videos' own "load more". */
class PlaylistPagesTest {
    @Test fun theNextPageIsTheVideosOwn() {
        val contents = Json.parseToJsonElement(page(LIST)).at("contents")
        assertEquals(listOf("lPCc78REQpU", "qyuXsZpRKIQ"), parseItems(contents).filterIsInstance<Video>().map { it.id })
        assertEquals(LIST, playlistContinuationOf(contents))
    }

    @Test fun noMoreVideosNoNextPage() {
        // the section after the videos still has its token: it mustn't pass for a page of videos
        assertNull(playlistContinuationOf(Json.parseToJsonElement(page(null)).at("contents")))
    }

    @Test fun anOlderListKeepsItsToken() {
        val old = """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
            {"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":[
                {"playlistVideoRenderer":{"videoId":"lPCc78REQpU","title":{"runs":[{"text":"Stan"}]}}},
                {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"OLD-2"}}}}]}}]}}]}}}}]}}}"""
        assertEquals("OLD-2", playlistContinuationOf(Json.parseToJsonElement(old).at("contents")))
    }

    private companion object {
        /** the videos' token and the section's after them on page 1 of PL6fhs6TSspZv0F0YgsG-p7Mn189CU2XKS (321 videos, browse, en/US, 2026-12-11) */
        const val LIST = "4qmFsgKBARIkVkxQTDZmaHM2VFNzcFp2MEYwWWdzRy1wN01uMTg5Q1UyWEtTGjRDQUY2SGxCVU9rTkhjMmxGUlZFMFRsUkplazFxUVRKT1JFNUVUbXRhUTA1cVVRJTNEJTNEmgIiUEw2ZmhzNlRTc3BadjBGMFlnc0ctcDdNbjE4OUNVMlhLUw%3D%3D"
        const val SECTION = "4qmFsgJbEiRWTFBMNmZoczZUU3NwWnYwRjBZZ3NHLXA3TW4xODlDVTJYS1MaDGtnRURDT01JNEFzQpoCJFZMUEw2ZmhzNlRTc3BadjBGMFlnc0ctcDdNbjE4OUNVMlhLUw%3D%3D"

        fun video(id: String, title: String) = """{"lockupViewModel":{"contentId":"$id","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"$title"},
            "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Lofi Fruits Music"}}]}]}}}}}}"""

        fun more(token: String) = """{"continuationItemViewModel":{"trigger":"CONTINUATION_TRIGGER_ON_ITEM_SHOWN","continuationCommand":{"innertubeCommand":{"continuationCommand":{"token":"$token","request":"CONTINUATION_REQUEST_TYPE_BROWSE"}}}}}"""

        /** that page cut down to its first and 100th video: the videos' section, then a section that is only a token */
        fun page(list: String?) = """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
            {"itemSectionRenderer":{"contents":[${video("lPCc78REQpU", "Stan")},${video("qyuXsZpRKIQ", "Anyone Got Mic")}${list?.let { "," + more(it) } ?: ""}]}},
            ${more(SECTION)}]}}}}]}}}"""
    }
}
