package app.tubehaus.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A plain .txt list of video links, one per line (#482): a playlist named after the file */
class LinkListTest {
    private val a = "dQw4w9WgXcQ"
    private val b = "9bZkp7q19f0"
    private val c = "aaaaaaaaaaa"
    private val d = "bb-bbbbb_bb"
    private val ch = "UC" + "a".repeat(22)

    @Test
    fun noHeader() {
        val p = Transfer.parse("https://www.youtube.com/watch?v=$a\nhttps://www.youtube.com/watch?v=$b\n", "My Mix.txt")
        assertEquals("video-list", p.format)
        assertEquals("My Mix", p.playlists.single().first)
        assertEquals(listOf(a, b), p.playlists.single().second.map { it.id })
        assertTrue(p.subs.isEmpty() && p.hist.isEmpty() && p.likes.isEmpty() && p.wl.isEmpty())
    }

    @Test
    fun linkForms() {
        val text = listOf(
            "https://youtu.be/$a?si=Xy12_ab-CD",
            "https://www.youtube.com/shorts/$b",
            "https://youtube.com/live/$c?feature=share",
            "https://music.youtube.com/watch?v=$d&list=RDAMVM$d",
            "https://m.youtube.com/watch?feature=shared&v=$a#t=10",
            "https://www.youtube.com/embed/$b",
            "www.youtube.com/watch?v=$c",
            "youtu.be/$d",
            "http://youtube.com/watch?v=$a",
        ).joinToString("\n")
        val p = Transfer.parse(text, "/sdcard/Download/Road trip.txt")
        assertEquals("Road trip", p.playlists.single().first)
        // in the file's order, each video once (a list screen can't show one video twice)
        assertEquals(listOf(a, b, c, d), p.playlists.single().second.map { it.id })
    }

    @Test
    fun oneLink() {
        // one link without https:// is also a bare JSON word; still a list of one video
        for (l in listOf("youtu.be/$a", "www.youtube.com/watch?v=$a", "music.youtube.com/watch?v=$a", "youtube.com/shorts/$a", "https://youtu.be/$a")) {
            assertEquals(l, listOf("One" to listOf(a)), Transfer.parse("$l\n", "One.txt").playlists.map { it.first to it.second.map { m -> m.id } })
        }
    }

    @Test
    fun crlfBomAndComments() {
        val text = "﻿# made with yt-dlp\r\n\r\nhttps://youtu.be/$a\r\n; skipped\r\n] skipped too\r\n   https://www.youtube.com/watch?v=$b   \r\n"
        val p = Transfer.parse(text, "Mix.txt")
        assertEquals(listOf(a, b), p.playlists.single().second.map { it.id })
    }

    @Test
    fun likedAndWatchLater() {
        val text = "https://youtu.be/$a\nhttps://youtu.be/$b\n"
        assertEquals(listOf(a, b), Transfer.parse(text, "Liked videos.txt").likes.map { it.id })
        assertEquals(listOf(a, b), Transfer.parse(text, "my_likes.txt").likes.map { it.id })
        assertEquals(listOf(a, b), Transfer.parse(text, "Watch later.txt").wl.map { it.id })
        assertTrue(Transfer.parse(text, "Watch later.txt").playlists.isEmpty())
    }

    @Test
    fun likedAndWatchLaterByTheWholeName() {
        // the name is read before Takeout's "-videos" comes off: "Mag ich-Videos" is German for Liked videos, not a playlist "Mag ich"
        val text = "https://youtu.be/$a\nhttps://youtu.be/$b\n"
        val csv = "Title,URL\nSong one,https://www.youtube.com/watch?v=$a\nSong two,https://www.youtube.com/watch?v=$b\n"
        for (t in listOf(text, csv)) {
            for (n in listOf("Mag ich-Videos.txt", "Mag ich-Videos-videos.csv", "mag_ich_videos.txt", "Liked videos-videos.txt", "Liked videos.txt", "my_likes.txt")) {
                val p = Transfer.parse(t, n)
                assertEquals(n, listOf(a, b), p.likes.map { it.id })
                assertTrue(n, p.playlists.isEmpty() && p.wl.isEmpty())
            }
            for (n in listOf("Später ansehen.txt", "Später ansehen-videos.txt", "Watch later-videos.txt", "watch_later.csv")) {
                val p = Transfer.parse(t, n)
                assertEquals(n, listOf(a, b), p.wl.map { it.id })
                assertTrue(n, p.playlists.isEmpty() && p.likes.isEmpty())
            }
            // other names: a playlist, named without Takeout's "-videos"
            for ((n, title) in listOf("Cats-videos.txt" to "Cats", "Unlikely.txt" to "Unlikely", "Mag ich.txt" to "Mag ich", "Later.txt" to "Later")) {
                val p = Transfer.parse(t, n)
                assertEquals(n, title, p.playlists.single().first)
                assertTrue(n, p.likes.isEmpty() && p.wl.isEmpty())
            }
        }
    }

    @Test
    fun atMost5000() {
        val text = (0 until 6000).joinToString("\n") { "https://youtu.be/" + it.toString().padStart(11, '0') }
        assertEquals(5000, Transfer.parse(text, "Big.txt").playlists.single().second.size)
    }

    @Test
    fun notOnlyLinks() {
        // a line of plain text: not a plain list, read as before (nothing here)
        assertNull(Transfer.parse("My favourites\nhttps://youtu.be/$a\nhttps://youtu.be/$b\n", "Fav.txt").format)
        assertNull(Transfer.parse("https://youtu.be/$a and more\n", "Fav.txt").format)
        // a channel's or a playlist's link isn't a video's
        assertNull(Transfer.parse("https://youtu.be/$a\nhttps://www.youtube.com/playlist?list=PLabc\n", "Fav.txt").format)
        // a playlist's embed is not a video called "videoseries"
        assertNull(Transfer.parse("https://www.youtube.com/embed/videoseries?list=PLabc\n", "Fav.txt").format)
        // a v= after "#" is part of the fragment, not the video (the same on the server)
        assertNull(Transfer.parse("https://www.youtube.com/watch?feature=x#y&v=$a\n", "Fav.txt").format)
        // a first line that isn't a link is a header, as before: the watch links below it, the playlist named after the file
        val p = Transfer.parse("My favourites\nhttps://www.youtube.com/watch?v=$a\nhttps://www.youtube.com/watch?v=$b\n", "Fav.txt")
        assertEquals("Fav" to listOf(a, b), p.playlists.single().let { it.first to it.second.map { m -> m.id } })
    }

    @Test
    fun csvAsBefore() {
        // with a header and titles: the titles kept, as before
        val p = Transfer.parse("Title,URL\nSong one,https://www.youtube.com/watch?v=$a\nSong two,https://www.youtube.com/watch?v=$b\n", "My Mix.csv")
        assertEquals("video-list", p.format)
        assertEquals("My Mix", p.playlists.single().first)
        assertEquals(listOf("Song one", "Song two"), p.playlists.single().second.map { it.title })
        // a watch history (dates) is still history
        val h = Transfer.parse("Time,Title,URL\n\"Dec 1, 2026\",One,https://www.youtube.com/watch?v=$a\n\"Dec 2, 2026\",Two,https://www.youtube.com/watch?v=$b\n", "history.csv")
        assertEquals("takeout-history", h.format)
        assertEquals(listOf(a, b), h.hist.map { it.id })
        // Takeout's playlist CSV
        val t = Transfer.parse("Video ID,Playlist Video Creation Timestamp\n$a,2024-01-02T03:04:05+00:00\n", "Cats-videos.csv")
        assertEquals("takeout-playlist", t.format)
        assertEquals("Cats", t.playlists.single().first)
    }

    @Test
    fun neverSubsOrHistory() {
        // a list of channel links stays what it was (subscriptions), never a list of videos
        val chans = Transfer.parse("https://www.youtube.com/channel/$ch\n", "channels.txt")
        assertEquals("csv", chans.format)
        assertEquals(setOf(ch), chans.subs.keys)
        // picked as Takeout's history or subscriptions, a plain list is neither
        val list = "https://youtu.be/$a\nhttps://www.youtube.com/shorts/$b\n"
        assertNull(Transfer.takeout("history", list, "list.txt").format)
        val subs = Transfer.takeout("subs", "https://youtu.be/$b\nhttps://www.youtube.com/channel/$ch\n", "list.txt")
        assertTrue(subs.subs.isEmpty() && subs.videosNotSubs)
    }

    @Test
    fun commentLinesHoldAnything() {
        // a comment line is left out, even one holding a Takeout history cell or an OPML outline (the same on the server)
        val cell = "# <div class=\"content-cell mdl-cell body-1\">Watched <a href=\"https://www.youtube.com/watch?v=$b\">x</a></div>"
        val p = Transfer.parse("$cell\nhttps://youtu.be/$a\n", "Mix.txt")
        assertEquals("video-list", p.format)
        assertEquals(listOf(a), p.playlists.single().second.map { it.id })
        val o = Transfer.parse("# <outline text=\"x\" xmlUrl=\"https://www.youtube.com/feeds/videos.xml?channel_id=UC${"a".repeat(22)}\"/>\nhttps://youtu.be/$a\n", "Mix.txt")
        assertEquals("video-list", o.format)
        assertEquals(0, o.subs.size)
    }

}
