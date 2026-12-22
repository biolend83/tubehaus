package app.tubehaus.desktop

import app.tubehaus.engine.Format
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YtError
import app.tubehaus.ui.L
import app.tubehaus.ui.LANGS
import app.tubehaus.ui.tr
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** what the desktop player does once YouTube cut a stream of its video off part-way (#651), with a YouTube of its own */
class CutOffsTest {
    private fun stream(id: String, n: Int) =
        Stream(id = id, title = "", author = "", channelId = "", lengthSec = 600, views = 0, description = "", keywords = emptyList(),
            live = false, hls = null, video = listOf(Format(itag = 248, url = "$id/248/$n", mime = "video/webm", codecs = "vp9")),
            audio = listOf(Format(itag = 251, url = "$id/251/$n", mime = "audio/webm", codecs = "opus")),
            captions = emptyList(), expiresAt = 0, client = if (n == 1) "VISIONOS" else "SABR")

    /** the player's side: what it was told to do */
    private class Player(override var stream: Stream?) : CutOffs.Player {
        val forgot = mutableListOf<String>()
        var failed = 0
        val anew = mutableListOf<Stream>()
        val again = mutableListOf<Stream>()
        override fun forget(id: String) { forgot += id }
        override fun fail() { failed++ }
        override fun openAnew(got: Stream) { anew += got; stream = got }
        override fun openAgain(s: Stream) { again += s }
    }

    private val first = stream("v", 1)
    private val player = Player(first)
    private val asked = AtomicInteger()
    private val answer = CompletableDeferred<Stream>()
    private var threads = mutableListOf<Thread>()
    private var force = ""

    private fun cuts(askMs: Long = 5_000) = CutOffs(this, player, ask = { asked.incrementAndGet(); answer.await() },
        force = { force }, askMs = askMs, background = { b -> threads += Thread(b).also { it.start() } })

    private fun answered() = threads.forEach { it.join(5_000) }

    @Test
    fun withoutAPickedMethodTheVideoIsAskedForAnewAndOpenedWhereItIs() {
        val c = cuts()
        c.cut(first.video[0].url)
        assertEquals(listOf("v"), player.forgot)
        val got = stream("v", 2)
        answer.complete(got)
        answered()
        assertEquals(1, asked.get())
        assertEquals(listOf(got), player.anew)
        assertTrue(player.again.isEmpty())
    }

    @Test
    fun meanwhileThePlayerOpensNothingAndACutOnceMoreIsLeftAlone() {
        val c = cuts()
        c.cut(first.audio[0].url)
        // mpv ran into the cut and ended (or stood still): opening the dead stream waits for the ask
        assertTrue(c.replaces(first))
        c.cut(first.video[0].url)
        answer.complete(stream("v", 2))
        answered()
        assertEquals(1, asked.get())
        assertTrue(player.again.isEmpty())
        // the new stream cut off as well: no second ask this load, it is opened again as any stream that broke off
        assertFalse(c.replaces(player.stream!!))
        c.cut(player.stream!!.video[0].url)
        answered()
        assertEquals(1, asked.get())
        // another load: asked anew again
        c.reset()
        c.cut(player.stream!!.video[0].url)
        answered()
        assertEquals(2, asked.get())
    }

    @Test
    fun aFailedAskAfterTheVideoEndedOpensItAgainWhereItWas() {
        val c = cuts()
        c.cut(first.video[0].url)
        assertTrue(c.replaces(first))
        answer.completeExceptionally(YtError("Sign in", YtError.Kind.LOGIN))
        answered()
        assertEquals(listOf(first), player.again)
        assertTrue(player.anew.isEmpty())
        // and from now on the player opens it itself
        assertFalse(c.replaces(first))
    }

    @Test
    fun anAskThatHangsGivesUpAndOpensItAgain() {
        val c = cuts(askMs = 200)
        c.cut(first.video[0].url)
        assertTrue(c.replaces(first))
        answered()
        assertEquals(listOf(first), player.again)
        assertFalse(c.replaces(first))
    }

    @Test
    fun aFailedAskWhileItStillPlaysLeavesItToThePlayer() {
        val c = cuts()
        c.cut(first.video[0].url)
        answer.completeExceptionally(YtError("No connection to YouTube", YtError.Kind.NETWORK))
        answered()
        // mpv plays on what it holds; when that runs out, it is opened again as any stream that broke off
        assertTrue(player.again.isEmpty())
        assertTrue(player.anew.isEmpty())
    }

    @Test
    fun anotherVideoMeanwhileKeepsItsOwnStream() {
        val c = cuts()
        c.cut(first.video[0].url)
        val other = stream("w", 1)
        player.stream = other
        c.reset()
        answer.complete(stream("v", 2))
        answered()
        assertSame(other, player.stream)
        assertTrue(player.anew.isEmpty() && player.again.isEmpty())
        // and a late cut of the last video's stream is no cut of this one
        c.cut(first.video[0].url)
        answered()
        assertEquals(1, asked.get())
    }

    @Test
    fun withAPickedMethodItSaysSoInsteadOfABlackPicture() {
        force = "VISIONOS"
        val c = cuts()
        c.cut(first.video[0].url)
        assertEquals(1, player.failed)
        assertEquals(0, asked.get())
        assertTrue(player.forgot.isEmpty())
        assertEquals(AfterCut.FAIL, afterCut("TV", askedAgain = true))
    }

    @Test
    fun theMessageIsInEveryLanguage() {
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") {
                L.lang = lang
                assertTrue("Missing $lang translation", tr(CUT_OFF).let { it.isNotBlank() && it != CUT_OFF })
            }
        } finally {
            L.lang = prev
        }
    }
}
