package app.tubehaus.data

import app.tubehaus.engine.Video
import app.tubehaus.ui.L
import app.tubehaus.ui.seenToEnd
import app.tubehaus.ui.shouldSavePlaybackPosition
import app.tubehaus.ui.tr
import app.tubehaus.ui.watchedMenuLabel
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WatchedTest {
    private fun withTempStore(block: (Store, okio.Path) -> Unit) {
        val dir = Files.createTempDirectory("tubehaus-watched-test").toFile()
        val okioDir = dir.toOkioPath()
        try {
            block(Store(okioDir), okioDir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun markWatchedAndNotWatchedPersistAndPreserveUnrelatedLibrary() = withTempStore { store, dir ->
        val ch = "UC" + "w".repeat(22)
        val wlVideo = Video("wwwwwwwwwww", "WL Vid", "Channel A", ch, lengthSec = 600, publishedAt = 1_700_000_000L, views = 5400L)
        val likedVideo = Video("lllllllllll", "Liked Vid", "Channel A", ch, lengthSec = 300)
        val plVideo = Video("ppppppppppp", "Playlist Vid", "Channel A", ch, lengthSec = 120)
        val dislikedVideo = Video("ddddddddddd", "Disliked Vid", "Channel A", ch, lengthSec = 90)

        store.subscribe(ch, "Test Chan", "https://example.com/a.jpg", true)
        store.newGroup("Tech")
        store.setInGroup("Tech", ch, true)
        store.setInList("wl", wlVideo, true)
        store.setInList("likes", likedVideo, true)
        store.setInList("dislikes", dislikedVideo, true)
        val pid = store.newPlaylist("Saved Pl", plVideo)
        store.flush()

        assertFalse(store.isWatched(wlVideo.id))

        store.applyWatchedLocal(wlVideo, true)
        assertTrue(store.isWatched(wlVideo.id))
        assertEquals(listOf(600L, 600L), store.lib.value.pos[wlVideo.id]?.take(2))
        assertEquals(600, store.lib.value.hist.first().len)
        assertNull(store.position(wlVideo.id))
        assertEquals(1f, Watched.progressFraction(store.lib.value.pos[wlVideo.id])!!, 0.001f)

        val reloadedAfterMark = Store(dir)
        assertTrue(reloadedAfterMark.isWatched(wlVideo.id))
        assertEquals(listOf(600L, 600L), reloadedAfterMark.lib.value.pos[wlVideo.id]?.take(2))
        assertEquals(setOf(ch), reloadedAfterMark.lib.value.subs.keys)
        assertEquals(listOf(wlVideo.id), reloadedAfterMark.lib.value.wl.map { it.id })
        assertEquals(listOf(likedVideo.id), reloadedAfterMark.lib.value.likes.map { it.id })
        assertEquals(listOf(dislikedVideo.id), reloadedAfterMark.lib.value.dislikes)
        assertEquals(listOf(plVideo.id), reloadedAfterMark.lib.value.playlists[pid]?.items?.map { it.id })
        assertEquals(listOf(SubGroup("Tech", listOf(ch))), reloadedAfterMark.lib.value.groups)

        reloadedAfterMark.applyWatchedLocal(wlVideo, false)
        assertFalse(reloadedAfterMark.isWatched(wlVideo.id))
        assertFalse(wlVideo.id in reloadedAfterMark.lib.value.pos)
        assertTrue(reloadedAfterMark.lib.value.hist.none { it.id == wlVideo.id })

        val reloadedAfterUnmark = Store(dir)
        assertFalse(reloadedAfterUnmark.isWatched(wlVideo.id))
        assertFalse(wlVideo.id in reloadedAfterUnmark.lib.value.pos)
        assertTrue(reloadedAfterUnmark.lib.value.hist.isEmpty())
        assertEquals(setOf(ch), reloadedAfterUnmark.lib.value.subs.keys)
        assertEquals(listOf(wlVideo.id), reloadedAfterUnmark.lib.value.wl.map { it.id })
        assertEquals(listOf(likedVideo.id), reloadedAfterUnmark.lib.value.likes.map { it.id })
        assertEquals(listOf(dislikedVideo.id), reloadedAfterUnmark.lib.value.dislikes)
        assertEquals(listOf(plVideo.id), reloadedAfterUnmark.lib.value.playlists[pid]?.items?.map { it.id })
        assertEquals(listOf(SubGroup("Tech", listOf(ch))), reloadedAfterUnmark.lib.value.groups)
    }

    @Test
    fun unknownLengthPartialNearEndHistoryOnlyAndInvalidIds() = withTempStore { store, _ ->
        // 1) Unknown length uses [1, 1] in pos while keeping len=0 in hist
        val unknown = Video("sssssssssss", "Short", lengthSec = 0)
        store.applyWatchedLocal(unknown, true)
        assertTrue(store.isWatched(unknown.id))
        assertEquals(listOf(1L, 1L), store.lib.value.pos[unknown.id]?.take(2))
        assertEquals(0, store.lib.value.hist.first { it.id == unknown.id }.len)
        assertNull(store.position(unknown.id))
        store.applyWatchedLocal(unknown, false)
        assertFalse(store.isWatched(unknown.id))
        assertNull(store.lib.value.pos[unknown.id])

        // 2) Partially watched (< 93%) stays unwatched until explicitly marked, preserving metadata
        val partial = Video("mmmmmmmmmmm", "Part Vid", "Author M", "UC" + "m".repeat(22), lengthSec = 600, views = 9000L)
        store.savePosition(partial, 120, 600)
        assertFalse(store.isWatched(partial.id))
        assertEquals(120L, store.position(partial.id))
        assertEquals(0.2f, Watched.progressFraction(store.lib.value.pos[partial.id])!!, 0.001f)

        store.applyWatchedLocal(Video(partial.id, ""), true)
        assertTrue(store.isWatched(partial.id))
        assertEquals(listOf(600L, 600L), store.lib.value.pos[partial.id]?.take(2))
        val mergedHist = store.lib.value.hist.first { it.id == partial.id }
        assertEquals("Part Vid", mergedHist.title)
        assertEquals("Author M", mergedHist.author)
        assertEquals(600, mergedHist.len)
        assertEquals(9000L, mergedHist.views)

        // 3) Near-end (>= 93%) counts as watched and keeps exact pos bar ratio; unmarking clears both hist and pos
        val nearEnd = Video("nnnnnnnnnnn", "Near End", lengthSec = 600)
        store.savePosition(nearEnd, 560, 600)
        assertTrue(store.isWatched(nearEnd.id))
        assertEquals(560f / 600f, Watched.progressFraction(store.lib.value.pos[nearEnd.id])!!, 0.001f)
        store.applyWatchedLocal(nearEnd, false)
        assertFalse(store.isWatched(nearEnd.id))
        assertNull(store.lib.value.pos[nearEnd.id])
        assertTrue(store.lib.value.hist.none { it.id == nearEnd.id })

        // 4) History-only imported entry (in hist without pos) counts as watched for the menu and clears cleanly
        val imported = Meta("iiiiiiiiiii", "Imported", len = 0, at = 100L)
        store.lib.update { it.copy(hist = listOf(imported) + it.hist) }
        assertTrue(store.isWatched(imported.id))
        assertNull(Watched.progressFraction(store.lib.value.pos[imported.id]))
        store.applyWatchedLocal(Video(imported.id, ""), false)
        assertFalse(store.isWatched(imported.id))
        assertTrue(store.lib.value.hist.none { it.id == imported.id })

        // 5) Invalid ID is rejected cleanly without modifying library
        val before = store.lib.value
        assertFalse(Watched.isValidVideoId("../escape"))
        assertEquals(before, Watched.applyWatched(before, Video("../escape", "Bad"), true, 123L))
    }

    @Test
    fun playbackGuardPreventsOverwriteAndResurrection() {
        assertTrue(shouldSavePlaybackPosition(watchedLocked = false, unwatchedAtSec = null, posSec = 42, closing = false))
        assertTrue(shouldSavePlaybackPosition(watchedLocked = false, unwatchedAtSec = null, posSec = 42, closing = true))

        assertFalse(shouldSavePlaybackPosition(watchedLocked = true, unwatchedAtSec = null, posSec = 42, closing = false))
        assertFalse(shouldSavePlaybackPosition(watchedLocked = true, unwatchedAtSec = null, posSec = 42, closing = true))

        assertFalse(shouldSavePlaybackPosition(watchedLocked = false, unwatchedAtSec = 45, posSec = 45, closing = true))
        assertFalse(shouldSavePlaybackPosition(watchedLocked = false, unwatchedAtSec = 45, posSec = 47, closing = false))
        assertTrue(shouldSavePlaybackPosition(watchedLocked = false, unwatchedAtSec = 45, posSec = 48, closing = false))
    }

    @Test
    fun existingWatchedPoliciesAndThresholdsUnchanged() = withTempStore { store, _ ->
        // Upstream thresholds: seenToEnd is t >= len - 30 (hideWatched), list removal/downloads is t > len - 15,
        // and subs dimming/groups inspect lib.hist directly. A 1h video at 94% (216s left) must NOT satisfy seenToEnd
        // or the 15s threshold even though explicit Watched.isWatched is true.
        val longVid = Video("longvid0001", "Long Talk", lengthSec = 3600)
        store.savePosition(longVid, 3384, 3600)
        val longPos = store.lib.value.pos[longVid.id]!!
        assertTrue(Watched.isWatched(store.lib.value, longVid.id))
        assertFalse(seenToEnd(longPos))
        assertFalse(longPos[1] > 0 && longPos[0] > longPos[1] - 15)

        // History-only video (no pos) keeps seenToEnd == false and null progressFraction, while staying in lib.hist
        store.lib.update { it.copy(hist = listOf(Meta("histonly001", "Imported", len = 0, at = 100L)) + it.hist) }
        assertNull(store.lib.value.pos["histonly001"])
        assertFalse(seenToEnd(store.lib.value.pos["histonly001"]))
        assertNull(Watched.progressFraction(store.lib.value.pos["histonly001"]))
        assertTrue(store.lib.value.hist.any { it.id == "histonly001" })

        // Partially watched video stays in lib.hist (dimWatched) and offers "Mark as watched"
        val partial = Video("partvid0001", "Partial", lengthSec = 600)
        store.savePosition(partial, 120, 600)
        assertFalse(Watched.isWatched(store.lib.value, partial.id))
        assertTrue(store.lib.value.hist.any { it.id == partial.id })
        assertFalse(seenToEnd(store.lib.value.pos[partial.id]))
        assertEquals(0.2f, Watched.progressFraction(store.lib.value.pos[partial.id])!!, 0.001f)

        // Explicit mark watched sets [len, len] so both upstream end checks and progress bar become true/1f
        store.applyWatchedLocal(partial, true)
        val markedPos = store.lib.value.pos[partial.id]!!
        assertTrue(Watched.isWatched(store.lib.value, partial.id))
        assertTrue(store.lib.value.hist.any { it.id == partial.id })
        assertTrue(seenToEnd(markedPos))
        assertTrue(markedPos[1] > 0 && markedPos[0] > markedPos[1] - 15)
        assertEquals(1f, Watched.progressFraction(markedPos)!!, 0.001f)

        // Explicit mark not watched clears both hist and pos
        store.applyWatchedLocal(partial, false)
        assertFalse(Watched.isWatched(store.lib.value, partial.id))
        assertTrue(store.lib.value.hist.none { it.id == partial.id })
        assertFalse(seenToEnd(store.lib.value.pos[partial.id]))
        assertNull(Watched.progressFraction(store.lib.value.pos[partial.id]))
    }

    @Test
    fun menuLabelsAndTranslationsMatchContract() {
        val prev = L.lang
        try {
            L.lang = "en"
            assertEquals("Mark as watched", watchedMenuLabel(false))
            assertEquals("Mark as not watched", watchedMenuLabel(true))
            assertEquals("Watched", tr("Watched"))

            L.lang = "ko"
            assertEquals("시청함으로 표시", watchedMenuLabel(false))
            assertEquals("시청하지 않음으로 표시", watchedMenuLabel(true))
            assertEquals("시청함", tr("Watched"))

            L.lang = "hi"
            assertEquals("देखे गए के रूप में चिह्नित करें", watchedMenuLabel(false))
            assertEquals("नहीं देखे गए के रूप में चिह्नित करें", watchedMenuLabel(true))
            assertEquals("देखा गया", tr("Marked as watched").let {
                assertEquals("देखे गए के रूप में चिह्नित किया गया", it)
                assertEquals("नहीं देखे गए के रूप में चिह्नित किया गया", tr("Marked as not watched"))
                tr("Watched")
            })

            L.lang = "bn"
            assertEquals("দেখা হয়েছে বলে চিহ্নিত করুন", watchedMenuLabel(false))
            assertEquals("দেখা হয়নি বলে চিহ্নিত করুন", watchedMenuLabel(true))
            assertEquals("দেখা হয়েছে বলে চিহ্নিত করা হলো", tr("Marked as watched"))
            assertEquals("দেখা হয়নি বলে চিহ্নিত করা হলো", tr("Marked as not watched"))
            assertEquals("দেখা হয়েছে", tr("Watched"))

            L.lang = "ru"
            assertEquals("Отметить как непросмотренное", watchedMenuLabel(true))
            assertEquals("Отмечено как непросмотренное", tr("Marked as not watched"))

            val keys = listOf("Mark as watched", "Mark as not watched", "Marked as watched", "Marked as not watched", "Watched")
            for (lang in listOf("ko", "es", "ja", "de", "zh", "pt", "fr", "ru", "hi", "id", "tr", "bn", "uk", "pl")) {
                L.lang = lang
                for (key in keys) {
                    val localized = tr(key)
                    assertTrue("Missing $lang translation for $key", localized.isNotBlank() && localized != key)
                }
            }
        } finally {
            L.lang = prev
        }
    }
}
