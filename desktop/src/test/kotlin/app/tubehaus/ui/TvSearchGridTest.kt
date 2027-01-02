package app.tubehaus.ui

import app.tubehaus.engine.Channel
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Test

class TvSearchGridTest {
    private val video = Video("v", "A short regular video", lengthSec = 15)
    private val short = Video("s", "A Short", short = true)
    private val playlist = Playlist("p", "Playlist")
    private val results = listOf(Channel("c", "Channel"), video, short, playlist)

    @Test fun hiddenShortsLeaveRegularVideosAndPlaylistsInOrder() {
        assertEquals(listOf(video, playlist), tvSearchGridItems(results, noShorts = true))
    }

    @Test fun channelsStayInTheirOwnRowWhenShortsAreShown() {
        assertEquals(listOf(video, short, playlist), tvSearchGridItems(results, noShorts = false))
    }

    @Test fun laterPagesRespectTheSameSetting() {
        val more = listOf(short.copy(id = "s2"), video.copy(id = "v2"))
        assertEquals(listOf("v", "p", "v2"), tvSearchGridItems(results + more, noShorts = true).map { it.id })
    }
}
