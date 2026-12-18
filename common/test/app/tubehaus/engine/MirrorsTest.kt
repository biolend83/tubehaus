package app.tubehaus.engine

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mirrors against a fake googlevideo: one local server plays every rrN---sn-….googlevideo.com host (told apart by the
 * Host header), and each host's name says what it does: answers at once, answers 503 after 4.5 s like Telia's
 * sn-uxv-3awl did, hangs, ... A plain socket server, as in ServerSyncWatchedTest, so that it runs in the Android
 * unit tests too (they have no com.sun.net.httpserver).
 */
class MirrorsTest {
    companion object {
        private lateinit var server: ServerSocket
        private val threads = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        private lateinit var client: OkHttpClient
        private var port = 0
        /** how many requests each fake server got */
        private val asked = ConcurrentHashMap<String, AtomicInteger>()

        /** what a fake server does, by its name: wait so long, then answer this code (0: hang up without an answer) */
        private fun behaviour(node: String): Pair<Long, Int> = when {
            node.startsWith("sn-ok") || node.startsWith("sn-fast") -> 0L to 200
            node.startsWith("sn-slow503") -> 4_500L to 503
            node.startsWith("sn-now503") -> 0L to 503
            node.startsWith("sn-slowok") -> 2_600L to 200
            node.startsWith("sn-slower") -> 5_000L to 200
            node.startsWith("sn-hang") -> 10_000L to 200
            node.startsWith("sn-refuse") -> 0L to 403
            node.startsWith("sn-drop") -> 0L to 0            // can't be reached
            node.startsWith("sn-lost") -> 2_500L to 0        // the connection lost while it was asked
            node.startsWith("sn-recover") -> 0L to if (asked(node) == 1) 503 else 200
            node.startsWith("sn-die") -> if (asked(node) == 1) 0L to 503 else 10_000L to 200
            node.startsWith("sn-once") -> (if (asked(node) == 1) 2_600L else 0L) to 200
            else -> 0L to 404
        }

        private fun asked(node: String) = asked[node]?.get() ?: 0

        @BeforeClass @JvmStatic fun start() {
            server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
            threads.execute {
                while (true) {
                    val c = try { server.accept() } catch (_: IOException) { break }
                    threads.execute { serve(c) }
                }
            }
            port = server.localPort
            val dns = Dns { host -> if (host.endsWith(".googlevideo.com")) listOf(InetAddress.getLoopbackAddress()) else Dns.SYSTEM.lookup(host) }
            Mirrors.plain = OkHttpClient.Builder().dns(dns).readTimeout(6, TimeUnit.SECONDS).build()
            client = OkHttpClient.Builder().dns(dns).addInterceptor(Mirrors).build()
        }

        @AfterClass @JvmStatic fun stop() {
            server.close()
            Mirrors.plain = null
        }

        /** one connection's requests, one after another (OkHttp keeps connections): the Host header names the fake
         *  server, which waits as it does, then answers with its own name. The client hanging up ends it. */
        private fun serve(c: Socket) = try {
            c.use {
                val inp = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val out = c.getOutputStream()
                while (true) {
                    if (inp.readLine().isNullOrEmpty()) break
                    var host = ""
                    while (true) {
                        val h = inp.readLine() ?: return@use
                        if (h.isEmpty()) break
                        if (h.startsWith("Host:", ignoreCase = true)) host = h.substringAfter(':').trim()
                    }
                    val node = host.substringAfter("---").substringBefore('.')
                    asked.getOrPut(node) { AtomicInteger() }.incrementAndGet()
                    val (wait, code) = behaviour(node)
                    Thread.sleep(wait)
                    if (code == 0) return@use
                    val body = node.toByteArray()
                    out.write("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                    out.write(body)
                    out.flush()
                }
            }
        } catch (_: Exception) {}
    }

    private fun url(node: String, vararg mirrors: String, rr: Int = 1) =
        "http://rr$rr---$node.googlevideo.com:$port/videoplayback?id=1&mn=${(listOf(node) + mirrors).joinToString(",")}"

    /** fetches [u]: which server's file came (the fake ones send their name) and the seconds it took */
    private fun get(u: String): Pair<String, Double> {
        val t = System.nanoTime()
        client.newCall(Request.Builder().url(u).build()).execute().use { r ->
            assertEquals(200, r.code)
            return r.body.string() to (System.nanoTime() - t) / 1e9
        }
    }

    @Test fun aWorkingServerIsAskedAlone() {
        val (from, s) = get(url("sn-ok1", "sn-fast1"))
        assertEquals("sn-ok1", from)
        assertTrue("took $s s", s < 1.0)
        assertNull("its mirror was asked too", asked["sn-fast1"])
    }

    @Test fun aSlow503GetsItsMirrorAskedAfterTwoSecondsAndIsRemembered() {
        val (from, s) = get(url("sn-slow503a", "sn-fast2"))
        assertEquals("sn-fast2", from)
        assertTrue("took $s s", s in 1.9..3.0)
        // the next request to that server: its mirror at once, the server itself not asked again
        val (again, s2) = get(url("sn-slow503a", "sn-fast2"))
        assertEquals("sn-fast2", again)
        assertTrue("took $s2 s", s2 < 1.0)
        assertEquals(1, asked["sn-slow503a"]?.get())
    }

    @Test fun theOtherServersOfADeadNodeGoToTheirMirrorsAtOnce() {
        assertEquals("sn-fast5", get(url("sn-slow503c", "sn-fast5")).first)
        // rr2 of the same node: its own mirror at once, the node not asked again
        val (from, s) = get(url("sn-slow503c", "sn-fast5", rr = 2))
        assertEquals("sn-fast5", from)
        assertTrue("took $s s", s < 1.0)
        assertEquals(1, asked["sn-slow503c"]?.get())
    }

    @Test fun anImmediate503GoesToTheMirrorAtOnce() {
        val (from, s) = get(url("sn-now503a", "sn-fast3"))
        assertEquals("sn-fast3", from)
        assertTrue("took $s s", s < 1.0)
    }

    @Test fun aSlowButWorkingServerStillWinsOverASlowerMirror() {
        val (from, s) = get(url("sn-slowok1", "sn-slower1"))
        assertEquals("sn-slowok1", from)
        assertTrue("took $s s", s in 2.5..3.5)
        assertEquals("the mirror was asked beside it", 1, asked["sn-slower1"]?.get())
    }

    @Test fun aServerThatHangsLosesToItsMirror() {
        val (from, s) = get(url("sn-hang1", "sn-fast4"))
        assertEquals("sn-fast4", from)
        assertTrue("took $s s", s in 1.9..3.0)
    }

    @Test fun aCanceledRequestStopsAtOnce() {
        val call = client.newCall(Request.Builder().url(url("sn-hang2", "sn-hang3")).build())
        Thread { Thread.sleep(500); call.cancel() }.start()
        val t = System.nanoTime()
        try {
            call.execute().close()
            fail("no exception")
        } catch (_: IOException) {
        }
        assertTrue("took ${(System.nanoTime() - t) / 1e9} s", (System.nanoTime() - t) / 1e9 < 1.5)
    }

    @Test fun whenAllFailTheLastErrorComesBack() {
        try {
            client.newCall(Request.Builder().url(url("sn-now503b", "sn-gone1")).build()).execute().close()
            fail("no exception")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("404"))
        }
    }

    private fun code(u: String) = client.newCall(Request.Builder().url(u).build()).execute().use { it.code }

    /** a server that lost to its mirror is gone around only for a second, not a minute */
    private fun slowFor(ms: Long, test: () -> Unit) {
        Mirrors.slowMs = ms
        try { test() } finally { Mirrors.slowMs = 60_000 }
    }

    @Test fun aMirrorRefusingTheAddressIsTheAnswerWhenNobodyGivesTheFile() {
        // expired, or made for another network address: what asked can then get a fresh one
        assertEquals(403, code(url("sn-now503c", "sn-refuse1")))
        assertEquals("another mirror takes it", "sn-fast6", get(url("sn-now503d", "sn-refuse2", "sn-fast6")).first)
    }

    @Test fun aMirrorsRefusalDoesNotSpeakForASlowServer() {
        assertEquals("sn-slowok2", get(url("sn-slowok2", "sn-refuse3")).first)
        // nor when it lost to its mirror a moment ago, and the mirrors are asked first
        assertEquals("sn-fast7", get(url("sn-slowok3", "sn-fast7")).first)
        assertEquals("sn-slowok3", get(url("sn-slowok3", "sn-refuse4")).first)
    }

    @Test fun aRefusalWaitsTwoSecondsForAServerThatIsDownNotForItsTimeLimits() {
        assertEquals("sn-fast8", get(url("sn-die1", "sn-fast8")).first)
        val t = System.nanoTime()
        assertEquals(403, code(url("sn-die1", "sn-refuse5")))
        assertTrue((System.nanoTime() - t) / 1e9 in 1.9..3.0)
    }

    @Test fun aServerThatWasDownAndIsBackGivesWhatItsMirrorHasNot() {
        assertEquals("sn-fast9", get(url("sn-recover1", "sn-fast9")).first)
        assertEquals("sn-recover1", get(url("sn-recover1", "sn-gone2")).first)
    }

    @Test fun aServerThatTakesNoRequestCostsItsTwoSecondsOnce() {
        // a video's start is several requests one after the other
        assertTrue(get(url("sn-hang4", "sn-fast10")).second in 1.9..3.0)
        repeat(3) { assertTrue(get(url("sn-hang4", "sn-fast10")).second < 1.0) }
        assertEquals(1, asked("sn-hang4"))
    }

    @Test fun andIsDownOnceItsTimeIsUp() = slowFor(1_000) {
        get(url("sn-hang5", "sn-fast11"))
        Thread.sleep(4_500)
        assertTrue(get(url("sn-hang5", "sn-fast11")).second < 1.0)
        assertEquals(1, asked("sn-hang5"))
    }

    @Test fun oneThatWasOnlySlowOrLostWithTheNetworkIsAskedFirstAgain() = slowFor(1_000) {
        for (node in listOf("sn-slowok4", "sn-lost1")) {
            get(url(node, "sn-fast12"))
            Thread.sleep(1_500)
            get(url(node, "sn-fast12"))
            assertEquals(node, 2, asked(node))
        }
    }

    @Test fun oneThatIsQuickAgainIsNoLongerGoneAround() {
        assertEquals("sn-fast13", get(url("sn-once1", "sn-fast13")).first)
        assertEquals("sn-once1", get(url("sn-once1", "sn-hang6")).first)
        assertTrue(get(url("sn-once1", "sn-hang6")).second < 1.0)
    }

    @Test fun aServerThatCantBeReachedIsDownOnlyIfItsMirrorCan() {
        // the device offline: nothing can be reached, and nothing is remembered of it
        assertTrue(runCatching { code(url("sn-drop1", "sn-drop2")) }.isFailure)
        val n = asked("sn-drop1")
        assertEquals("sn-fast14", get(url("sn-drop1", "sn-fast14")).first)
        val m = asked("sn-drop1")
        assertTrue("asked first again", m > n)
        assertEquals("sn-fast14", get(url("sn-drop1", "sn-fast14")).first)
        assertEquals("but not once its mirror answered", m, asked("sn-drop1"))
    }

    @Test fun whatIsNoNodeInTheListOfMirrorsIsLeftOut() {
        assertEquals("sn-fast15", get(url("sn-now503e", "not%20a%20node", "sn-fast15")).first)
    }

    @Test fun aUrlWithoutMirrorsIsLeftAlone() {
        val (from, s) = get("http://rr1---sn-ok2.googlevideo.com:$port/videoplayback?id=1")
        assertEquals("sn-ok2", from)
        assertTrue("took $s s", s < 1.0)
    }
}
