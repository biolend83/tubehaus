package app.tubehaus.ui

import app.tubehaus.data.Meta
import app.tubehaus.data.Settings
import app.tubehaus.data.Store
import app.tubehaus.engine.Net
import app.tubehaus.engine.Play
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Video
import app.tubehaus.engine.Vtt
import app.tubehaus.engine.YtError
import app.tubehaus.rec.Learn
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.file.Files

/** what was asked for on Discord in December 2026 */
class DiscordRequestsTest {
    private val now = 1_800_000_000L
    private fun v(id: String, ch: String = "UC1", daysAgo: Int = 0) = Video(id, id, channelId = ch, publishedAt = now - daysAgo * 86400L)
    private fun pick(s: Settings, list: List<Video>, feed: List<Video>, watched: Set<String> = emptySet()) =
        smartPick(s, list, feed, watched, { false }, now).map { it.id }

    @Test fun smartDownloadsAsBefore() {
        val s = Settings(smartCount = 3)
        assertEquals(listOf("w1", "f1", "f3"), pick(s, listOf(v("w1")), listOf(v("f1"), v("f2", daysAgo = 9), v("f3"), v("f4"))))
        assertEquals(listOf("f3"), pick(s, emptyList(), listOf(v("f1").copy(live = true), v("f2").copy(short = true), v("f3"), v("f4")), setOf("f4")))
    }

    @Test fun smartDownloadsWithCountsOfTheirOwn() {
        val feed = listOf(v("a1", "UCa"), v("a2", "UCa"), v("b1", "UCb"), v("c1", "UCc", 10))
        assertEquals(listOf("w1", "a1", "a2"), pick(Settings(smartCount = 1, smartNew = 2), listOf(v("w1"), v("w2")), feed))
        assertEquals(listOf("w1"), pick(Settings(smartCount = 1, smartNew = 0), listOf(v("w1")), feed))
        assertEquals(listOf("a1", "b1"), pick(Settings(smartCount = 9, smartPerChannel = 1), emptyList(), feed))
        assertEquals(listOf("a1", "a2", "b1", "c1"), pick(Settings(smartCount = 9, smartDays = 14), emptyList(), feed))
    }

    @Test fun whenSmartDownloadsGo() {
        val saved = now - 5 * 86400L
        assertTrue(smartGoes(Settings(), false, false, saved, now))
        assertFalse(smartGoes(Settings(smartDelete = 7), false, false, saved, now))
        assertTrue(smartGoes(Settings(smartDelete = 3), false, false, saved, now))
        assertFalse(smartGoes(Settings(smartDelete = -1), false, false, saved, now))
        assertTrue(smartGoes(Settings(smartDelete = -1), true, false, saved, now))
        assertFalse(smartGoes(Settings(), false, true, saved, now))
        assertTrue(smartGoes(Settings(), false, true, now - 8 * 86400L, now))
    }

    @Test fun datesOfTheFeed() {
        assertTrue(inDates(0, null))
        assertFalse(inDates(0, 5L to null))
        assertTrue(inDates(5, 5L to 9L))
        assertFalse(inDates(9, 5L to 9L))
        assertTrue(inDates(99, 5L to null))
        // the first second of a day is that day, and the one before it the day before
        val day = dayOf(dayStart(20_000))
        assertEquals("2024-10-04", day)
        assertEquals("2024-10-03", dayOf(dayStart(20_000) - 1))
    }

    @Test fun defaultAudio() {
        val s = Settings(audioLang = "de", channelAudio = mapOf("UC1" to "fr"))
        assertEquals("de", wantedAudio(s.copy(audioDefault = ""), "UC1"))
        assertEquals("fr", wantedAudio(s.copy(audioDefault = "channel"), "UC1"))
        assertEquals("", wantedAudio(s.copy(audioDefault = "channel"), "UC2"))
        assertEquals("", wantedAudio(s.copy(audioDefault = "original"), "UC1"))
        assertEquals("ja", wantedAudio(s.copy(audioDefault = "ja"), "UC1"))
    }

    @Test fun aRefusalByYouTubeIsNotAWrongPassword() {
        assertEquals(YtError.Kind.LOGIN, ServerVideo.refusal(403, """{"error":"Sign in to confirm you're not a bot"}""")?.kind)
        assertEquals(YtError.Kind.AGE, ServerVideo.refusal(403, """{"error":"Sign in to confirm your age"}""")?.kind)
        assertNull(ServerVideo.refusal(403, "<html>Forbidden</html>"))
        assertNull(ServerVideo.refusal(403, ""))
        assertNull(ServerVideo.refusal(401, """{"error":"Please sign in"}"""))
    }

    @Test fun aClientRefusedTwiceIsLeftOut() {
        val t = 1_000_000L
        Play.refuse("vid00000001", "A", "l1", t)
        Play.refuse("vid00000001", "A", "l1", t)
        assertEquals(emptySet<String>(), Play.refusedFor("vid00000001", t))
        Play.refuse("vid00000001", "A", "l2", t)
        assertEquals(setOf("A"), Play.refusedFor("vid00000001", t + 1))
        assertEquals(emptySet<String>(), Play.refusedFor("vid00000002", t + 1))
        assertEquals(emptySet<String>(), Play.refusedFor("vid00000001", t + 2 * 3600_000L))
    }

    @Test fun onlyIpv4WhenAskedFor() {
        val four = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))
        val six = InetAddress.getByAddress(ByteArray(16) { (it + 1).toByte() })
        assertEquals(listOf(six, four), Net.pickAddresses(listOf(six, four), false))
        assertEquals(listOf(four), Net.pickAddresses(listOf(six, four), true))
        assertEquals(listOf(six), Net.pickAddresses(listOf(six), true))
    }

    @Test fun captionLinesAsTheyAreSaid() {
        val l = listOf(Vtt.Line(0, 1000, "Hello there"), Vtt.Line(1000, 2000, "my friend."), Vtt.Line(2100, 3000, "[Music]"), Vtt.Line(3000, 4000, "Next (laughs) one"), Vtt.Line(9000, 9500, "Late"))
        assertEquals(listOf("Hello there my friend.", "Next one", "Late"), VoiceOver.sentences(l).map { it.text })
        assertEquals(1f, VoiceOver.pace(Vtt.Line(0, 5000, "short"), 1f), 0.001f)
        assertTrue(VoiceOver.pace(Vtt.Line(0, 1000, "a much longer line than that"), 1f) > 1.5f)
    }

    @Test fun theChapterBefore() {
        val ch = listOf(0L, 60_000L, 120_000L).map { app.tubehaus.engine.Chapter("c", it) }
        assertEquals(60_000L, chapterBefore(ch, 70_000, 3000))
        assertEquals(0L, chapterBefore(ch, 61_000, 3000))
        assertEquals(0L, chapterBefore(ch, 1_000, 3000))
        assertEquals(120_000L, chapterBefore(ch, 500_000, 3000))
    }

    @Test fun historyTeachesTaste() {
        val hist = (1..6).map { Meta("v$it", "Sourdough bread at home", "Baker", "UCbaker") } + Meta("x", "Something else", "Once", "UConce")
        val (ch, kw) = Learn.historyTaste(hist)
        assertEquals(setOf("UCbaker"), ch.keys)
        assertTrue(kw.keys.any { it.contains("sourdough") })
        assertFalse(kw.keys.any { it.contains("something") })
    }

    @Test fun peopleRenamedAndPutTogether() {
        val dir = Files.createTempDirectory("tubehaus-people").toFile()
        try {
            val s = Store(dir.toOkioPath())
            s.lib.update { it.copy(hist = listOf(Meta("mine", "Mine"))) }
            val kid = s.addPerson("Kid")
            s.switchPerson(kid)
            s.lib.update { it.copy(hist = listOf(Meta("theirs", "Theirs")), wl = listOf(Meta("later", "Later"))) }
            s.renamePerson(kid, "  Teen ")
            assertTrue(s.people.value.names.any { it.endsWith(":Teen") })
            s.switchPerson("")
            assertNotNull(s.bringTogether(kid))
            assertEquals(setOf("mine", "theirs"), s.lib.value.hist.map { it.id }.toSet())
            assertEquals(listOf("later"), s.lib.value.wl.map { it.id })
            s.switchPerson(kid)
            assertEquals(listOf("theirs"), s.lib.value.hist.map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }
}
