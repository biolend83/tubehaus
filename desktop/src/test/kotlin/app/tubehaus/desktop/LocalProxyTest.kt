package app.tubehaus.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * LocalProxy against a stand-in for YouTube's video server on 127.0.0.1, whose answers break off, refuse, ignore
 * the range or fail, as mpv would read through it.
 */
class LocalProxyTest {
    /** a little more than one of LocalProxy's 10 MB pieces */
    private val file = Random(7).nextBytes(11_000_000)
    private val asked = AtomicInteger()
    @Volatile private var answer: (HttpExchange) -> Unit = { ranged(it) }

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
        createContext("/") { x -> asked.incrementAndGet(); try { answer(x) } finally { x.close() } }
        executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        start()
    }

    /** reads as mpv does, without asking again by itself */
    private val mpv = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(20, TimeUnit.SECONDS).build()

    @After fun stop() {
        server.stop(0)
        LocalProxy.patienceMs = 300_000L
    }

    /** a stream's address on the stand-in */
    private fun address() = "http://127.0.0.1:${server.address.port}/videoplayback?id=${System.nanoTime()}"

    /** the bytes asked for, as a 206, of which only [cut] are sent before the connection breaks */
    private fun ranged(x: HttpExchange, cut: Int = Int.MAX_VALUE) {
        val (a, b) = x.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map { it.toInt() }
        val to = minOf(b, file.size - 1)
        x.responseHeaders.add("Content-Range", "bytes $a-$to/${file.size}")
        x.sendResponseHeaders(206, (to - a + 1).toLong())
        val n = minOf(to - a + 1, cut)
        x.responseBody.write(file, a, n)
        x.responseBody.flush()
        if (n < to - a + 1) throw IOException("cut")      // out of the handler: the server drops the connection
    }

    private val gone: (HttpExchange) -> Unit = { x -> x.sendResponseHeaders(503, -1) }

    private fun read(wrapped: String, from: Int = 0): ByteArray =
        mpv.newCall(Request.Builder().url(wrapped).apply { if (from > 0) header("Range", "bytes=$from-") }.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body!!.bytes()
        }

    private fun fails(wrapped: String, from: Int = 0) = runCatching { read(wrapped, from) }.isFailure

    /** a read in the background */
    private fun reading(wrapped: String, from: Int = 0) = CompletableFuture.supplyAsync { fails(wrapped, from) }

    private fun tail(from: Int) = file.copyOfRange(from, file.size)

    @Test
    fun anAnswerThatBreaksOffGoesOnFromTheByteReached() {
        answer = { ranged(it, cut = 1_500_000) }
        val s = LocalProxy.wrap(address())
        assertArrayEquals(file, read(s))
        assertTrue("asked again after each break: ${asked.get()}", asked.get() >= 8)
        assertArrayEquals(tail(1_234_567), read(s, from = 1_234_567))
    }

    @Test
    fun aRefusalIsNotAskedAgainEvenIfTheConnectionBreaksNext() {
        // 403, then (were it asked again) a broken connection: the refusal must not get lost behind it
        answer = { x -> if (asked.get() == 1) x.sendResponseHeaders(403, -1) else throw IOException("reset") }
        assertTrue(fails(LocalProxy.wrap(address())))
        assertEquals(1, asked.get())
    }

    @Test
    fun theWholeFileForAPieceFromTheMiddleIsNotPassedOn() {
        // a server that ignores the range: its answer is right only from the start
        answer = { x -> x.sendResponseHeaders(200, file.size.toLong()); x.responseBody.write(file) }
        val s = LocalProxy.wrap(address())
        assertTrue(fails(s, from = 1_000_000))
        assertEquals(1, asked.get())
        assertArrayEquals(file, read(s))
    }

    @Test
    fun aStreamThatNeverAnsweredFailsAtOnce() {
        // a video just opened: its error is worth more than five minutes of waiting
        answer = gone
        val t = System.currentTimeMillis()
        assertTrue(fails(LocalProxy.wrap(address())))
        assertTrue(System.currentTimeMillis() - t < 2_000)
    }

    @Test
    fun oneThatPlayedWaitsForTheNetworkAlsoWhenMpvAsksAgainOrItIsOpenedAgain() {
        val url = address()
        val s = LocalProxy.wrap(url)
        read(s, from = 10_900_000)
        val back = System.currentTimeMillis() + 2_500
        answer = { x -> if (System.currentTimeMillis() < back) gone(x) else ranged(x) }
        val again = CompletableFuture.supplyAsync { read(s, from = 9_000_000) }
        assertArrayEquals(file, read(LocalProxy.wrap(url)))
        assertArrayEquals(tail(9_000_000), again.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun thePatienceIsTheStreamsNotEachRequests() {
        LocalProxy.patienceMs = 1_500
        val s = LocalProxy.wrap(address())
        read(s, from = 10_900_000)
        answer = gone
        assertTrue(fails(s))
        // mpv asks again as soon as a connection ends: the same network is still gone, and nothing starts over
        val t = System.currentTimeMillis()
        assertTrue(fails(s))
        assertTrue(System.currentTimeMillis() - t < 1_000)
        answer = { ranged(it) }
        assertArrayEquals(file, read(s))
    }

    @Test
    fun anOutageItWasClosedInIsOverWhenItIsOpenedAgain() {
        LocalProxy.patienceMs = 1_500
        val url = address()
        val s = LocalProxy.wrap(url)
        read(s, from = 10_900_000)
        answer = gone
        val read = reading(s)
        Thread.sleep(300)
        LocalProxy.release(s)
        read.get(1, TimeUnit.SECONDS)
        Thread.sleep(1_500)
        // opened again later, as the connection hiccups
        val back = System.currentTimeMillis() + 700
        answer = { x -> if (System.currentTimeMillis() < back) gone(x) else ranged(x) }
        assertArrayEquals(file, read(LocalProxy.wrap(url)))
    }

    @Test
    fun aStreamThePlayerLetGoOfStopsAskingAtOnce() {
        answer = { x -> if (asked.get() == 1) ranged(x, cut = 100_000) else gone(x) }
        val s = LocalProxy.wrap(address())
        val read = reading(s)
        Thread.sleep(1_500)
        assertFalse("still waiting for the server", read.isDone)
        LocalProxy.release(s)
        read.get(1, TimeUnit.SECONDS)
        val n = asked.get()
        Thread.sleep(2_500)
        assertEquals("asked after it was let go", n, asked.get())
    }

    @Test
    fun anOlderRequestStopsAskingOnceMpvAsksAgain() {
        answer = { x -> if (asked.get() == 1) ranged(x, cut = 100_000) else gone(x) }
        val s = LocalProxy.wrap(address())
        val older = reading(s)
        Thread.sleep(1_500)
        val newer = reading(s, from = 5_000_000)            // a seek, or a connection mpv gave up on
        older.get(1, TimeUnit.SECONDS)
        assertFalse("the newer one still waits", newer.isDone)
        LocalProxy.release(s)
        newer.get(1, TimeUnit.SECONDS)
    }

    @Test
    fun onePlayerStoppingIsNothingToTheOther() {
        // the hover preview and the player its click opens have the same sound open; then the preview stops
        val sound = address()
        val preview = LocalProxy.wrap(sound)
        val player = LocalProxy.wrap(sound)
        mpv.newCall(Request.Builder().url(player).build()).execute().use { r ->
            val inp = r.body!!.byteStream()
            val first = inp.readNBytes(1_000_000)
            read(preview, from = 10_900_000)
            LocalProxy.release(preview)
            assertArrayEquals(file, first + inp.readAllBytes())
        }
        assertEquals("one connection: two pieces, and the preview's", 3, asked.get())
    }

    @Test
    fun aStreamStillOpenIsNotForgotten() {
        // paused overnight, and other videos opened in the morning
        val s = LocalProxy.wrap(address())
        read(s, from = 10_900_000)
        LocalProxy.forget(Long.MAX_VALUE)
        assertArrayEquals(file, read(s))
    }
}
