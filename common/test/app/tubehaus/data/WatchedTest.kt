package app.tubehaus.data

import app.tubehaus.engine.Video
import app.tubehaus.ui.L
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
        assertEquals(listOf(wlVideo.id), Watched.watchedIds(store.lib.value))
        assertEquals(listOf(600L, 600L), store.lib.value.pos[wlVideo.id]?.take(2))
        assertEquals(600, store.lib.value.hist.first().len)
        assertNull(store.position(wlVideo.id))
        assertEquals(1f, Watched.progressFraction(store.lib.value.pos[wlVideo.id], true), 0.001f)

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
        assertEquals(0.2f, Watched.progressFraction(store.lib.value.pos[partial.id], false), 0.001f)

        store.applyWatchedLocal(Video(partial.id, ""), true)
        assertTrue(store.isWatched(partial.id))
        assertEquals(listOf(600L, 600L), store.lib.value.pos[partial.id]?.take(2))
        val mergedHist = store.lib.value.hist.first { it.id == partial.id }
        assertEquals("Part Vid", mergedHist.title)
        assertEquals("Author M", mergedHist.author)
        assertEquals(600, mergedHist.len)
        assertEquals(9000L, mergedHist.views)

        // 3) Near-end (>= 93%) counts as watched and unmarking clears both hist and pos
        val nearEnd = Video("nnnnnnnnnnn", "Near End", lengthSec = 600)
        store.savePosition(nearEnd, 560, 600)
        assertTrue(store.isWatched(nearEnd.id))
        assertEquals(1f, Watched.progressFraction(store.lib.value.pos[nearEnd.id], false), 0.001f)
        store.applyWatchedLocal(nearEnd, false)
        assertFalse(store.isWatched(nearEnd.id))
        assertNull(store.lib.value.pos[nearEnd.id])
        assertTrue(store.lib.value.hist.none { it.id == nearEnd.id })

        // 4) History-only imported entry (in hist without pos) counts as watched and clears cleanly
        val imported = Meta("iiiiiiiiiii", "Imported", len = 0, at = 100L)
        store.lib.update { it.copy(hist = listOf(imported) + it.hist) }
        assertTrue(store.isWatched(imported.id))
        assertTrue(imported.id in Watched.watchedIds(store.lib.value))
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
    fun reconcileServerWatchedPreservesPartialProgressAndSyncsRemovals() {
        val lib = Library(
            hist = listOf(
                Meta("partvid0001", "Partial", len = 600, at = 10),
                Meta("stalevid001", "Stale", len = 300, at = 10),
            ),
            pos = mapOf(
                "partvid0001" to listOf(120L, 600L, 10L),
                "stalevid001" to listOf(300L, 300L, 10L),
            ),
            wl = listOf(Meta("wlvid000001", "WL", len = 420)),
        )
        val merged = Watched.reconcileServerWatched(lib, setOf("srvnew00001", "wlvid000001"), nowSec = 999L)
        assertFalse(Watched.isWatched(merged, "stalevid001"))
        assertTrue(merged.hist.none { it.id == "stalevid001" })
        assertNull(merged.pos["stalevid0001"])
        assertEquals(listOf(120L, 600L, 10L), merged.pos["partvid0001"])
        assertFalse(Watched.isWatched(merged, "partvid0001"))
        assertTrue(Watched.isWatched(merged, "srvnew00001"))
        assertTrue(Watched.isWatched(merged, "wlvid000001"))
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
        } finally {
            L.lang = prev
        }
    }
}
