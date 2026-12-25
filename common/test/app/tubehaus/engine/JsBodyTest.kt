package app.tubehaus.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import kotlin.random.Random

// the page takes a body in few large pieces, as it came, without waiting long for more (#651)
class JsBodyTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun stop() = scope.cancel()

    /** a body that comes as the test sends it, 8 KB a read at most as from a socket; an empty piece ends it */
    private class Network : Source {
        val pieces = LinkedBlockingQueue<ByteArray>()
        private var left = Buffer()
        private var end = false
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (left.size == 0L) {
                if (end) return -1
                val p = pieces.take()
                if (p.isEmpty()) { end = true; return -1 }
                left.write(p)
            }
            return left.read(sink, minOf(byteCount, 8192L, left.size))
        }
        override fun timeout() = Timeout.NONE
        override fun close() { pieces.add(ByteArray(0)) }
    }

    private fun body(n: Network) = JsBody(Response.Builder().request(Request.Builder().url("https://example.com/").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(n.buffer().asResponseBody(null, -1)).build(), scope)

    @Test fun aBodyThatCameIsTakenInLargePieces() = runBlocking {
        val video = Random(3).nextBytes(1 shl 20)
        val n = Network().apply { for (i in 0 until video.size step 8192) pieces.add(video.copyOfRange(i, i + 8192)); pieces.add(ByteArray(0)) }
        val b = body(n)
        val got = generateSequence { runBlocking { b.take() } }.toList()
        assertArrayEquals(video, got.fold(ByteArray(0)) { a, p -> a + p })
        assertTrue("${got.size} pieces", got.size <= 8)
    }

    @Test fun whatCameBeforeAPauseIsNotHeldBack() = runBlocking {
        val n = Network().apply { pieces.add(ByteArray(1000) { 1 }) }
        val b = body(n)
        val t = System.nanoTime()
        assertArrayEquals(ByteArray(1000) { 1 }, b.take())
        assertTrue((System.nanoTime() - t) / 1_000_000 < 1000)
        n.pieces.add(ByteArray(500) { 2 }); n.pieces.add(ByteArray(0))
        assertArrayEquals(ByteArray(500) { 2 }, b.take())
        assertNull(b.take())
    }

    @Test fun theFirstPieceGoesOnAtOnce() = runBlocking {
        val n = Network().apply { pieces.add(ByteArray(1000)) }
        val b = body(n)
        kotlinx.coroutines.delay(300)   // it is there
        val t = System.nanoTime()
        assertTrue(b.take()!!.size == 1000)
        val ms = (System.nanoTime() - t) / 1_000_000
        assertTrue("$ms ms", ms < JsBody.GATHER_MS)
        n.close()
    }

    @Test fun aClosedBodyEnds() = runBlocking {
        // many times: closed before its reader got a turn, some never ended
        repeat(300) {
            val b = body(Network())
            b.close()
            withTimeout(5_000) { assertNull(b.take()) }
        }
    }
}
