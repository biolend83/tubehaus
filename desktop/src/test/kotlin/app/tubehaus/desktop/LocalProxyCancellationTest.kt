package app.tubehaus.desktop

import app.tubehaus.engine.Mirrors
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Keep the origin silent. Only cancellation, not a later read/write or timeout, can close it. */
class LocalProxyCancellationTest {
    private val loop = InetAddress.getByName("127.0.0.1")
    private val origin = ServerSocket(0, 8, loop).apply { soTimeout = 5_000 }
    private val addresses = mutableListOf<String>()
    private val sockets = mutableListOf<Socket>()
    private val url = "http://127.0.0.1:${origin.localPort}/video"

    @After fun close() {
        addresses.forEach { LocalProxy.release(it) }
        sockets.forEach { it.close() }
        origin.close()
    }

    private fun wrap(source: String = url) = LocalProxy.wrap(source).also { addresses += it }

    private fun request(address: String, from: Int = 0, method: String = "GET"): Socket {
        val uri = URI(address)
        val socket = Socket(loop, uri.port).apply { soTimeout = 5_000 }
        sockets += socket
        socket.send("$method ${uri.path} HTTP/1.1\r\nHost: ${uri.authority}\r\nRange: bytes=$from-\r\nConnection: close\r\n\r\n")
        return socket
    }

    private fun Socket.send(s: String) {
        getOutputStream().write(s.toByteArray(Charsets.US_ASCII))
        getOutputStream().flush()
    }

    private fun accept(from: Int = 0): Socket {
        val socket = origin.accept().apply { soTimeout = 5_000 }
        sockets += socket
        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        assertTrue(input.readLine().startsWith("GET "))
        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        assertTrue(headers.any { it.startsWith("Range: bytes=$from-", ignoreCase = true) })
        return socket
    }

    private fun Socket.respond(from: Int, bytes: String) {
        send("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-4095/4096\r\n" +
            "Content-Length: ${4096 - from}\r\nConnection: close\r\n\r\n$bytes")
    }

    private fun Socket.reader() = getInputStream().bufferedReader(Charsets.US_ASCII).apply {
        assertTrue(readLine().startsWith("HTTP/1.1 206"))
        while (!readLine().isNullOrEmpty()) {}
    }

    private fun stalledBody(down: Socket): Socket {
        val up = accept()
        up.respond(0, "x")
        assertEquals('x'.code, down.reader().read())
        return up
    }

    private fun assertCancelled(up: Socket, since: Long = System.nanoTime()) {
        val left = 1_500 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)
        assertTrue("Cancellation already took 1.5 s", left > 0)
        up.soTimeout = left.toInt()
        try {
            assertEquals(-1, up.getInputStream().read())
        } catch (_: SocketTimeoutException) {
            fail("Origin still connected after 1.5 s")
        } catch (_: SocketException) {
            // A reset is also a disconnect.
        }
    }

    @Test fun releaseCancelsBeforeHeadersAndRejectsLateRequests() {
        val address = wrap()
        request(address)
        val up = accept()
        val start = System.nanoTime()
        LocalProxy.release(address)
        LocalProxy.release(address)
        assertCancelled(up, start)
        assertTrue(request(address).getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 404"))
    }

    @Test fun releasingAPreviewMidBodyLeavesThePlayerOnTheSameUrlAlone() {
        val preview = wrap()
        val player = wrap()
        val old = stalledBody(request(preview))
        val current = request(player)
        val live = accept()
        val start = System.nanoTime()
        LocalProxy.release(preview)
        assertCancelled(old, start)
        val bytes = "a".repeat(4096)
        live.respond(0, bytes)
        assertEquals(bytes, current.reader().readText())
    }

    @Test fun seekCancelsAnUnansweredRequestAndKeepsTheNewRange() {
        val address = wrap()
        request(address)
        val old = accept()
        val start = System.nanoTime()
        val next = request(address, 4092)
        val live = accept(4092)
        assertCancelled(old, start)
        live.respond(4092, "seek")
        assertEquals("seek", next.reader().readText())
    }

    @Test fun seekCancelsABlockedBodyAndReleaseCancelsTheNewRequest() {
        val address = wrap()
        val old = stalledBody(request(address))
        val start = System.nanoTime()
        request(address, 512)
        val next = accept(512)
        assertCancelled(old, start)
        val release = System.nanoTime()
        LocalProxy.release(address)
        assertCancelled(next, release)
    }

    @Test fun aHeadProbeDoesNotSupersedePlayback() {
        val address = wrap()
        val playing = request(address)
        val active = accept()
        val head = request(address, method = "HEAD")
        accept().respond(0, "")
        assertEquals("", head.reader().readText())
        val bytes = "b".repeat(4096)
        active.respond(0, bytes)
        assertEquals(bytes, playing.reader().readText())
    }

    @Test fun unsupportedMethodsCannotInterruptAPlayer() {
        val address = wrap()
        val playing = request(address)
        val active = accept()
        val probe = request(address, method = "OPTIONS")
        assertTrue(probe.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 405"))
        val bytes = "c".repeat(4096)
        active.respond(0, bytes)
        assertEquals(bytes, playing.reader().readText())
    }

    @Test fun aFailureBeforeTheBodyLoopClosesTheInitialResponse() {
        val address = wrap()
        val down = request(address)
        val upstream = accept()
        // Reset the downstream socket while the origin still holds the headers.
        down.setSoLinger(true, 0)
        down.close()
        upstream.respond(0, "x")
        assertCancelled(upstream)
    }

    @Test fun aCancelledReaderStopsWaitingForAddressRenewal() {
        val address = wrap()
        val waiting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val renew: (String, String) -> String? = { opened, _ ->
            if (opened == url) {
                waiting.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
            null
        }
        LocalProxy.addRenewer(renew)
        try {
            val down = request(address)
            accept().send("HTTP/1.1 403 Expired\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            val start = System.nanoTime()
            LocalProxy.release(address)
            assertCancelled(down, start)
        } finally {
            finish.countDown()
            LocalProxy.removeRenewer(renew)
        }
    }

    private fun withMirror(block: (String) -> Unit) {
        val previous = Mirrors.plain
        try {
            Mirrors.plain = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(Dns { listOf(loop) }).build()
            val node = "sn-proxy${origin.localPort}"
            block(wrap("http://rr2---$node.googlevideo.com:${origin.localPort}/videoplayback?mn=$node,sn-spare"))
        } finally {
            Mirrors.plain = previous
        }
    }

    @Test fun releaseCancelsTheBodyOwnedByAMirrorCall() = withMirror { address ->
        val down = request(address)
        accept().send("HTTP/1.1 503 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        val winner = stalledBody(down)
        val start = System.nanoTime()
        LocalProxy.release(address)
        assertCancelled(winner, start)
    }

    @Test fun releaseLeavesTheNamedServerHealthCheckToMirrors() = withMirror { address ->
        val down = request(address)
        val slow = accept()
        val winner = stalledBody(down)
        LocalProxy.release(address)
        assertCancelled(winner)
        // The slow server's answer still informs other players. The mirror has
        // won and the original request is now a separate health check.
        slow.soTimeout = 300
        try {
            slow.getInputStream().read()
            fail("cancelled the health check")
        } catch (_: SocketTimeoutException) {
            slow.send("HTTP/1.1 503 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        }
    }
}
