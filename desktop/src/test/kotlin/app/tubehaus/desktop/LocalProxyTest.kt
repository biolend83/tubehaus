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
import java.util.concurrent.ConcurrentHashMap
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
    /** how often each of the stand-in's paths was asked for */
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private fun hits(path: String) = hits[path]?.get() ?: 0
    private val renewers = ArrayList<(String, String) -> String?>()
    @Volatile private var answer: (HttpExchange) -> Unit = { ranged(it) }

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
        createContext("/") { x ->
            asked.incrementAndGet(); hits.getOrPut(x.requestURI.path) { AtomicInteger() }.incrementAndGet()
            try { answer(x) } finally { x.close() }
        }
        executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        start()
    }

    /** reads as mpv does, without asking again by itself */
    private val mpv = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(20, TimeUnit.SECONDS).build()


    @After fun stop() {
        server.stop(0)
        LocalProxy.patienceMs = 300_000L
        LocalProxy.isCut = { url, from -> app.tubehaus.engine.YouTube.streamCut(url, from) }
        LocalProxy.methodPicked = { app.tubehaus.engine.YouTube.force != "" }
        renewers.forEach { LocalProxy.removeRenewer(it) }
    }

    /** a stream's address on the stand-in */
    private fun address(path: String = "/videoplayback") = "http://127.0.0.1:${server.address.port}$path?id=${System.nanoTime()}"

    /** the bytes of [data] asked for, as a 206, of which only [cut] are sent before the connection breaks */
    private fun ranged(x: HttpExchange, cut: Int = Int.MAX_VALUE, data: ByteArray = file) {
        val (a, b) = x.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map { it.toInt() }
        val to = minOf(b, data.size - 1)
        x.responseHeaders.add("Content-Range", "bytes $a-$to/${data.size}")
        x.sendResponseHeaders(206, (to - a + 1).toLong())
        val n = minOf(to - a + 1, cut)
        x.responseBody.write(data, a, n)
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

    /** a player's answer when the stream opened at [opened] is refused: [give] gets the refused address; returns how often it was asked */
    private fun renews(opened: String, give: (String) -> String?): AtomicInteger {
        val calls = AtomicInteger()
        val f: (String, String) -> String? = { o, refused -> if (o != opened) null else { calls.incrementAndGet(); give(refused) } }
        renewers += f
        LocalProxy.addRenewer(f)
        return calls
    }

    /** what YouTube does after a new public address: /old breaks off after 100 KB and is refused from then on; [then] answers the others */
    private fun refusedPartWay(then: (HttpExchange) -> Unit = { ranged(it) }) {
        answer = { x -> if (x.requestURI.path != "/old") then(x) else if (hits("/old") == 1) ranged(x, cut = 100_000) else x.sendResponseHeaders(403, -1) }
    }

    @Test
    fun aRefusedAddressGoesOnAtAFreshOneForTheSameFile() {
        refusedPartWay()
        val old = address("/old"); val new = address("/new")
        renews(old) { new }
        assertArrayEquals(file, read(LocalProxy.wrap(old)))
        assertEquals(2, hits("/old"))
        // and it stays: opened again (from the app's kept answers) it isn't asked for at the old one
        assertArrayEquals(file, read(LocalProxy.wrap(old)))
        assertEquals(2, hits("/old"))
    }

    @Test
    fun aFreshAddressThatFailsForAMomentIsAskedAgain() {
        refusedPartWay { x -> if (hits("/new") <= 3) gone(x) else ranged(x) }
        val old = address("/old"); val new = address("/new")
        renews(old) { new }
        assertArrayEquals(file, read(LocalProxy.wrap(old)))
        assertEquals(2, hits("/old"))
    }

    @Test
    fun whenYouTubeCantBeAskedJustNowItIsALittleLater() {
        // the connection that came back with a new address still settling
        refusedPartWay()
        val old = address("/old"); val new = address("/new")
        val back = System.currentTimeMillis() + 2_000
        renews(old) { if (System.currentTimeMillis() < back) throw IOException("no connection") else new }
        assertArrayEquals(file, read(LocalProxy.wrap(old)))
    }

    @Test
    fun aFreshAddressRefusedInItsTurnIsRenewedAgain() {
        // the public address changes twice: /new works for a while, then only /newer does
        refusedPartWay { x -> if (x.requestURI.path == "/newer") ranged(x) else if (hits("/new") == 1) ranged(x, cut = 100_000) else x.sendResponseHeaders(403, -1) }
        val old = address("/old"); val new = address("/new"); val newer = address("/newer")
        renews(old) { refused -> if (refused == new) newer else new }
        assertArrayEquals(file, read(LocalProxy.wrap(old)))
        assertEquals(2, hits("/new"))
        assertTrue(hits("/newer") >= 1)
    }

    @Test
    fun anotherFileUnderTheSameFormatIsNotPassedOnButPlaysOpenedAnew() {
        // YouTube made the file anew (a stream that has just ended): mpv has the old one's first bytes
        val remade = Random(8).nextBytes(10_500_000)
        refusedPartWay { ranged(it, data = remade) }
        val old = address("/old"); val new = address("/new")
        renews(old) { new }
        val s = LocalProxy.wrap(old)
        assertTrue(fails(s))
        assertTrue("unusable renewal must reach the player", LocalProxy.refused(s))
        assertTrue("nor when mpv asks again", fails(s, from = 100_000))
        assertArrayEquals(remade, read(LocalProxy.wrap(old)))
    }

    @Test fun failedRenewalAtARequiredOffsetDiffersFromAPastEndProbe() {
        refusedPartWay { x -> x.sendResponseHeaders(416, -1) }
        val old = address("/old")
        renews(old) { address("/new") }
        val required = LocalProxy.wrap(old)
        try {
            assertTrue(fails(required))
            assertTrue("the 403 at byte 100000 still matters", LocalProxy.refused(required))
        } finally { LocalProxy.release(required) }

        val probe = LocalProxy.wrap(address("/probe"))
        try {
            answer = { ranged(it) }
            assertArrayEquals(file, read(probe))
            answer = { it.sendResponseHeaders(416, -1) }
            assertTrue(fails(probe, file.size))
            assertFalse("a probe at the end is normal", LocalProxy.refused(probe))
        } finally { LocalProxy.release(probe) }
    }

    @Test fun aBufferedSeekKeepsTheCurrentGetAccountableUntilItIsReplaced() {
        val started = CompletableFuture<Unit>()
        val release = CompletableFuture<Unit>()
        answer = { x ->
            started.complete(Unit)
            release.get(4, TimeUnit.SECONDS)
            x.sendResponseHeaders(410, -1)
        }
        val address = LocalProxy.wrap(address())
        try {
            val pending = reading(address, 100)
            started.get(4, TimeUnit.SECONDS)
            LocalProxy.seek(address)
            release.complete(Unit)
            assertTrue(pending.get(4, TimeUnit.SECONDS))
            assertTrue(LocalProxy.refused(address))
            answer = { ranged(it) }
            assertArrayEquals(tail(200), read(address, 200))
            assertTrue("unrelated range did not supply byte 100", LocalProxy.refused(address))
            assertArrayEquals(tail(100), read(address, 100))
            assertFalse(LocalProxy.refused(address))
        } finally {
            release.complete(Unit)
            LocalProxy.release(address)
        }
    }

    @Test
    fun aFileThatIsGoneGetsNoFreshAddress() {
        answer = { x -> x.sendResponseHeaders(404, -1) }
        val old = address("/old")
        val calls = renews(old) { address("/new") }
        assertTrue(fails(LocalProxy.wrap(old)))
        assertEquals(0, calls.get())
    }

    @Test
    fun aSlowRenewalHoldsUpNoOtherStream() {
        answer = { x -> if (x.requestURI.path.startsWith("/old")) x.sendResponseHeaders(403, -1) else ranged(x) }
        val a = address("/oldA"); val b = address("/oldB"); val new = address("/new")
        renews(a) { Thread.sleep(3_000); new }
        renews(b) { new }
        val slow = reading(LocalProxy.wrap(a))
        Thread.sleep(300)
        val t = System.currentTimeMillis()
        assertArrayEquals(file, read(LocalProxy.wrap(b)))
        assertTrue(System.currentTimeMillis() - t < 1_500)
        assertFalse(slow.isDone)
        assertFalse("and gets there itself", slow.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun aStreamCutOffIsNotRenewedAndItsPlayerIsTold() {
        // YouTube's cut-off of a token-free stream (#651), with no method picked: the next ask is SABR, which has no
        // fresh address for the same file. The player is told, and asks for the video anew
        refusedPartWay()
        LocalProxy.isCut = { _, from -> from > 0 }
        LocalProxy.methodPicked = { false }
        val old = address("/old")
        val calls = renews(old) { address("/new") }
        val sibling = LocalProxy.wrap(old)
        val opened = LocalProxy.wrap(old)
        assertTrue(fails(opened))
        assertEquals(0, calls.get())
        assertEquals(0, hits("/new"))
        assertFalse(LocalProxy.refused(sibling))
        assertEquals(null, LocalProxy.cutAddress(sibling))
        assertEquals(old, LocalProxy.cutAddress(opened))
    }

    @Test
    fun withAMethodPickedAFreshAddressIsTriedAndRefusedInTurnTellsThePlayer() {
        // the picked client's fresh address is cut off too: no playing on at a dead one, the player says why
        answer = { x -> if (x.requestURI.path == "/old" && hits("/old") == 1) ranged(x, cut = 100_000) else x.sendResponseHeaders(403, -1) }
        LocalProxy.isCut = { _, from -> from > 0 }
        LocalProxy.methodPicked = { true }
        val old = address("/old")
        val calls = renews(old) { address("/new") }
        val opened = LocalProxy.wrap(old)
        assertTrue(fails(opened))
        assertEquals(1, calls.get())
        assertEquals(1, hits("/new"))
        assertEquals(old, LocalProxy.cutAddress(opened))
    }

    @Test
    fun withAMethodPickedANewPublicAddressStillPlaysOnAtAFreshOne() {
        // refused part-way as a cut-off is, after the network's address changed: the fresh address plays
        refusedPartWay()
        LocalProxy.isCut = { _, from -> from > 0 }
        LocalProxy.methodPicked = { true }
        val old = address("/old"); val new = address("/new")
        renews(old) { new }
        val opened = LocalProxy.wrap(old)
        assertArrayEquals(file, read(opened))
        assertEquals(null, LocalProxy.cutAddress(opened))
    }

    @Test
    fun aRefusalAtTheStartIsNoCutOffAndIsRenewed() {
        // an address whose time is up (refused at byte 0): a fresh one for the same file, nobody told of a cut
        answer = { x -> if (x.requestURI.path == "/old") x.sendResponseHeaders(403, -1) else ranged(x) }
        LocalProxy.isCut = { _, from -> from > 0 }
        LocalProxy.methodPicked = { false }
        val old = address("/old"); val new = address("/new")
        val calls = renews(old) { new }
        val opened = LocalProxy.wrap(old)
        assertArrayEquals(file, read(opened))
        assertEquals(1, calls.get())
        assertEquals(null, LocalProxy.cutAddress(opened))
    }
}
