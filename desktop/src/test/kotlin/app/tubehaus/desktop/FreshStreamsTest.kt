package app.tubehaus.desktop

import app.tubehaus.engine.Format
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YtError
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/** a player's fresh addresses for refused ones, with a YouTube of its own */
class FreshStreamsTest {
    private val asked = AtomicInteger()

    private fun format(itag: Int, url: String, length: Long = 1000, xtags: String? = null, drc: Boolean = false) =
        Format(itag = itag, url = url, mime = if (itag == 251) "audio/webm" else "video/webm", codecs = "", contentLength = length, xtags = xtags, drc = drc)

    /** the [n]th answer for the video: new addresses for the same files */
    private fun stream(id: String, n: Int, host: String = "https://rr1---sn-a.googlevideo.com") =
        Stream(id = id, title = "", author = "", channelId = "", lengthSec = 60, views = 0, description = "", keywords = emptyList(),
            live = false, hls = null, video = listOf(format(248, "$host/$id/248/$n")), audio = listOf(format(251, "$host/$id/251/$n")),
            captions = emptyList(), expiresAt = 0, client = "test")

    private val picture = format(248, "old-picture")
    private val sound = format(251, "old-sound")

    private fun throwsIo(f: () -> Unit) = assertTrue(runCatching(f).exceptionOrNull() is IOException)

    @Test
    fun theyAreAskedForOnceForPictureAndSound() {
        val fresh = FreshStreams { delay(300); stream(it, asked.incrementAndGet()) }
        val p = CompletableFuture.supplyAsync { fresh.address("v", picture, picture.url) }
        val s = CompletableFuture.supplyAsync { fresh.address("v", sound, sound.url) }
        assertTrue(p.get()!!.endsWith("/v/248/1"))
        assertTrue(s.get()!!.endsWith("/v/251/1"))
        // and a minute long for mpv asking again
        assertTrue(fresh.address("v", sound, sound.url)!!.endsWith("/v/251/1"))
        assertEquals(1, asked.get())
    }

    @Test
    fun aFreshOneRefusedInItsTurnIsAskedForAgain() {
        val fresh = FreshStreams { stream(it, asked.incrementAndGet()) }
        val first = fresh.address("v", picture, picture.url)!!
        assertTrue(fresh.address("v", picture, first)!!.endsWith("/v/248/2"))
        // its sound, refused with it, takes the same second answer
        assertTrue(fresh.address("v", sound, first.replace("248", "251"))!!.endsWith("/v/251/2"))
        assertEquals(2, asked.get())
    }

    @Test
    fun noConnectionIsAFailureThatMayPassAndIsNotAskedAgainAtOnce() {
        val fresh = FreshStreams(failedMs = 400) { if (asked.incrementAndGet() == 1) throw YtError("No connection to YouTube", YtError.Kind.NETWORK) else stream(it, 2) }
        throwsIo { fresh.address("v", picture, picture.url) }
        throwsIo { fresh.address("v", sound, sound.url) }
        assertEquals(1, asked.get())
        throwsIo { FreshStreams { throw YtError("YouTube's answer arrived cut off") }.address("v", picture, picture.url) }
        Thread.sleep(500)
        assertTrue(fresh.address("v", picture, picture.url)!!.endsWith("/2"))
    }

    @Test
    fun aVideoThatIsWalledOrGoneHasNoFreshOne() {
        assertNull(FreshStreams { throw YtError("Sign in", YtError.Kind.LOGIN) }.address("v", picture, picture.url))
        assertNull(FreshStreams { throw YtError("Private", YtError.Kind.UNAVAILABLE) }.address("v", picture, picture.url))
    }

    @Test
    fun aSlowAnswerIsWaitedForOnlySoLongAndStillUsedWhenItComes() {
        val fresh = FreshStreams(waitMs = 200) { delay(600); stream(it, asked.incrementAndGet()) }
        throwsIo { fresh.address("v", picture, picture.url) }
        throwsIo { fresh.address("v", sound, sound.url) }       // on its way still: not asked for a second time
        Thread.sleep(400)
        assertTrue(fresh.address("v", picture, picture.url)!!.endsWith("/1"))
        assertEquals(1, asked.get())
    }

    @Test
    fun aSlowFailureStandsFromWhenItCame() {
        val fresh = FreshStreams(failedMs = 500) { delay(600); asked.incrementAndGet(); throw IOException("timeout") }
        throwsIo { fresh.address("v", picture, picture.url) }
        throwsIo { fresh.address("v", sound, sound.url) }
        assertEquals(1, asked.get())
    }

    @Test
    fun anotherVideoDoesNotWaitForASlowOne() {
        val fresh = FreshStreams { if (it == "slow") delay(3_000); stream(it, 1) }
        val slow = CompletableFuture.supplyAsync { fresh.address("slow", picture, picture.url) }
        Thread.sleep(200)
        val t = System.currentTimeMillis()
        assertTrue(fresh.address("next", picture, picture.url)!!.endsWith("/next/248/1"))
        assertTrue(System.currentTimeMillis() - t < 1_000)
        assertTrue(slow.get()!!.endsWith("/slow/248/1"))
    }

    @Test
    fun aServersAddressIsRenewedButNotByTheAppsOwnServer() {
        // videos through a TubeHaus server: its addresses; SABR: the app's own server, which mpv opens itself
        assertTrue(FreshStreams { stream(it, 1, "http://my-server:8080/companion") }.address("v", picture, picture.url)!!.startsWith("http://my-server"))
        assertNull(FreshStreams { stream(it, 1, "http://127.0.0.1:40000/sabr") }.address("v", picture, picture.url))
    }

    @Test
    fun onlyTheVerySameFileWillDo() {
        val f = format(251, "a", length = 1000)
        assertTrue(f.sameFile(format(251, "b", length = 1000)))
        assertTrue("a length not known", f.sameFile(format(251, "b", length = 0)))
        assertTrue(!f.sameFile(format(251, "b", length = 1001)))
        assertTrue("the steady-volume sound", !f.sameFile(format(251, "b", drc = true)))
        assertTrue("a dub", !f.sameFile(format(251, "b", length = 0, xtags = "acont=dubbed-auto:lang=de")))
        assertTrue(!f.sameFile(format(250, "b")))
    }
}
