package app.tubehaus.android

import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadAlertsTest {
    private val now = 1_800_000_000L
    private val from = now - 2 * 86400

    private fun upload(id: String, ch: String = "UCa", at: Long = now - 3600, short: Boolean = false) =
        Video(id, "t$id", "a", ch, publishedAt = at, short = short)

    /** a 24/7 stream: its time is when this run first saw it live, so it always looks new */
    private fun stream(id: String, ch: String = "UClive") = Video(id, "live", "a", ch, publishedAt = now, live = true)

    /** 45 channels × 15 RSS uploads: more than the 600 remembered besides the feeds */
    private fun rss(round: Int): List<Video> = (0 until 45).flatMap { c ->
        (0 until 15).map { i -> upload("c${c}u${round + i}", "UC$c", at = now - 10 * 86400) }
    }

    @Test
    fun aStreamLiveForDaysIsToldOnce() {
        var seen: List<String> = emptyList()
        var told = 0
        for (round in 0 until 200) {
            // each look a few channels upload, so older uploads leave the feeds and new ones come
            val all = listOf(stream("live247")) + rss(round)
            val (fresh, keep) = UploadAlerts.step(seen, all, emptySet(), from)
            if (round > 0) told += fresh.count { it.id == "live247" }
            seen = keep
        }
        // the first look only learns what is there; after it the stream is never news again
        assertEquals(0, told)
        assertTrue(seen.size <= rss(0).size + 1 + 600)
    }

    @Test
    fun aStreamMissingFromSomeLooksIsNotToldAgain() {
        var seen: List<String> = emptyList()
        var told = 0
        for (round in 0 until 60) {
            // the Live tab is read for a few channels a refresh, so the stream is only there every third look
            val all = (if (round % 3 == 0) listOf(stream("live247")) else emptyList()) + rss(round)
            val (fresh, keep) = UploadAlerts.step(seen, all, emptySet(), from)
            if (round > 0) told += fresh.count { it.id == "live247" }
            seen = keep
        }
        assertEquals(0, told)
    }

    @Test
    fun newUploadsAreToldOnceAndTheRulesStay() {
        val seen = listOf("old")
        val all = listOf(
            upload("old"), upload("new"), upload("new"), upload("short", short = true),
            upload("muted", ch = "UCmuted"), upload("stale", at = from - 1), stream("live2"),
        )
        val (fresh, keep) = UploadAlerts.step(seen, all, setOf("UCmuted"), from)
        assertEquals(listOf("new", "live2"), fresh.map { it.id })
        assertEquals(listOf("old", "new", "short", "muted", "stale", "live2"), keep)
        val (again, _) = UploadAlerts.step(keep, all, setOf("UCmuted"), from)
        assertTrue(again.isEmpty())
    }

    @Test
    fun whatLeftTheFeedsGoesFirst() {
        val seen = (0 until 700).map { "gone$it" }
        val (_, keep) = UploadAlerts.step(seen, listOf(upload("here")), emptySet(), from)
        assertEquals(601, keep.size)
        assertEquals("here", keep.last())
        assertEquals("gone100", keep.first())
    }
}
