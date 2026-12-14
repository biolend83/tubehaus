package app.tubehaus.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A whole Takeout folder picked at once: each file known by the folder it sits in, the rest left out */
class TakeoutFolderTest {
    private val top = "Takeout/YouTube and YouTube Music"
    private val ch = "UC" + "a".repeat(22)
    private val v1 = "aaaaaaaaaaa"
    private val v2 = "bbbbbbbbbbb"
    private val list = "Video ID,Playlist Video Creation Timestamp\n$v1,2024-01-02T03:04:05+00:00\n$v2,2024-01-03T03:04:05+00:00\n"

    @Test
    fun subscriptions() {
        val r = Transfer.takeoutFile("$top/subscriptions/subscriptions.csv", "Channel Id,Channel Url,Channel Title\n$ch,http://www.youtube.com/channel/$ch,Some channel\n")
        assertEquals(setOf(ch), r.subs.keys)
    }

    @Test
    fun playlistsLikedAndLater() {
        val p = Transfer.takeoutFile("$top/playlists/My Mix-videos.csv", list)
        assertEquals("My Mix", p.playlists.single().first)
        assertEquals(listOf(v1, v2), p.playlists.single().second.map { it.id })
        assertEquals(2, Transfer.takeoutFile("$top/playlists/Liked videos-videos.csv", list).likes.size)
        assertEquals(2, Transfer.takeoutFile("$top/playlists/Watch later-videos.csv", list).wl.size)
        // Korean folders and names
        assertEquals(2, Transfer.takeoutFile("Takeout/YouTube 및 YouTube Music/재생목록/나중에 볼 동영상-동영상.csv", list).wl.size)
        // German: the liked list's own name has a hyphen ("Mag ich-Videos")
        val de = "Takeout/YouTube und YouTube Music/Playlists"
        assertEquals(2, Transfer.takeoutFile("$de/Mag ich-Videos-videos.csv", list).likes.size)
        assertEquals(2, Transfer.takeoutFile("$de/Später ansehen-videos.csv", list).wl.size)
        assertEquals("Mag ich", Transfer.takeoutFile("$de/Mag ich-videos.csv", list).playlists.single().first)
    }

    @Test
    fun leftOut() {
        // the folder's own list of playlist names, comments, searches, a music folder's other files
        assertNull(Transfer.takeoutFile("$top/playlists/playlists.csv", "Playlist ID,Title\nPLx,Mine\n").format)
        assertNull(Transfer.takeoutFile("$top/comments/comments.csv", "Comment ID,Channel ID,Video ID\nx,$ch,$v1\n").format)
        assertNull(Transfer.takeoutFile("$top/history/search-history.html", "<html></html>").format)
        assertNull(Transfer.takeoutFile("$top/video metadata/videos.csv", "Video ID,Title\n$v1,Mine\n").format)
        assertNull(Transfer.takeoutFile("$top/subscriptions/notes.txt", "x").format)
    }
}
