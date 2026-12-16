package app.tubehaus.desktop

import app.tubehaus.engine.Net
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * A tiny HTTP server on 127.0.0.1 between mpv and YouTube. mpv asks for a stream from where it
 * is to the end in one request, and YouTube serves requests like that at a crawl (a second of
 * video took ten); asked in 10 MB ranges it sends at full speed. So mpv talks to this, and this
 * fetches the stream in 10 MB pieces and hands them on as one response. Seeking is just a new
 * request with another start, as mpv already does it.
 */
object LocalProxy {
    private const val CHUNK = 10L shl 20

    /**
     * How long a stream may go without a byte from YouTube before this gives up on it: about what mpv holds ahead
     * (cache-secs 300), so a network that's gone for less is never noticed while watching.
     */
    private const val PATIENCE_MS = 300_000L

    /** an answer asking again won't change: 403 (an expired address), 404, 416 */
    private class Refused(code: Int) : IOException("HTTP $code")

    /** writing to mpv failed: mpv went away (a seek, another quality, the next video) */
    private class MpvGone(cause: IOException) : IOException(cause)

    private val urls = ConcurrentHashMap<String, String>()

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
            createContext("/") { x -> handle(x) }
            executor = Executors.newCachedThreadPool { r -> Thread(r, "stream-proxy").apply { isDaemon = true } }
            start()
        }
    }

    /** the address mpv should open instead of [url] */
    fun wrap(url: String): String {
        val key = Integer.toHexString(url.hashCode()) + Integer.toHexString(url.length)
        urls[key] = url
        return "http://127.0.0.1:${server.address.port}/$key"
    }

    private fun fetch(url: String, from: Long, to: Long): Response {
        var last: IOException? = null
        repeat(3) {
            try {
                val r = Net.client.newCall(Request.Builder().url(url).header("Range", "bytes=$from-$to").build()).execute()
                if (r.code == 206 || r.code == 200) return r
                r.close()
                last = if (r.code == 403 || r.code == 404 || r.code == 416) Refused(r.code) else IOException("HTTP ${r.code}")
            } catch (e: IOException) { last = e }
        }
        throw last ?: IOException("fetch failed")
    }

    /**
     * Whatever goes wrong is thrown on, out of the handler, so that the server closes mpv's connection: mpv then
     * knows, and asks again from the byte it got to. A fixed-length answer cut short and simply returned from was
     * left open by the server and sent nothing more, and mpv waited on it for good.
     */
    private fun handle(x: HttpExchange) {
        try {
            val url = urls[x.requestURI.path.trimStart('/')] ?: return x.sendResponseHeaders(404, -1)
            // "bytes=a-" or "bytes=a-b"; none means the whole stream
            val range = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
            val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
            val wantTo = range?.getOrNull(1)?.toLongOrNull()

            val first = fetch(url, from, from + CHUNK - 1)
            // the piece being sent; null once it is used up, then the next one is asked for (again after a failure)
            var piece: Response? = first
            val total = first.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: first.body!!.contentLength().takeIf { it >= 0 }?.plus(from)
            val end = min(wantTo ?: Long.MAX_VALUE, (total ?: Long.MAX_VALUE) - 1)
            x.responseHeaders.add("Content-Type", first.header("Content-Type") ?: "application/octet-stream")
            x.responseHeaders.add("Accept-Ranges", "bytes")
            if (range != null && total != null) x.responseHeaders.add("Content-Range", "bytes $from-$end/$total")
            val length = if (total != null) end - from + 1 else 0L      // 0: length unknown, chunked
            if (x.requestMethod == "HEAD") { first.close(); x.sendResponseHeaders(if (range != null) 206 else 200, -1); return }
            x.sendResponseHeaders(if (range != null) 206 else 200, length)

            x.responseBody.use { out ->
                fun send(b: ByteArray, off: Int, n: Int) = try { out.write(b, off, n) } catch (e: IOException) { throw MpvGone(e) }
                var pos = from
                val buf = ByteArray(256 * 1024)
                var heard = System.currentTimeMillis()     // when YouTube last sent something
                var tries = 0                              // failures since
                while (pos <= end) {
                    val at = pos
                    try {
                        val p = piece ?: fetch(url, pos, min(pos + CHUNK - 1, end))
                        piece = null
                        p.use {
                            p.body!!.byteStream().use { inp ->
                                while (pos <= end) {
                                    val n = inp.read(buf, 0, min(buf.size.toLong(), end - pos + 1).toInt())
                                    if (n < 0) break
                                    send(buf, 0, n)
                                    pos += n
                                }
                            }
                        }
                        if (total == null) break               // a stream of unknown length: one piece, to its end
                        if (pos == at) throw IOException("no data")
                        heard = System.currentTimeMillis(); tries = 0
                    } catch (e: IOException) {
                        if (e is MpvGone || e is Refused || total == null) throw e
                        // YouTube or the network dropped the piece's connection (one that sat still while mpv's cache
                        // was full, or a network gone for a while): ask again from the next byte, at once, then
                        // waiting longer each time, while mpv plays on from what it holds
                        val now = System.currentTimeMillis()
                        if (pos > at) { heard = now; tries = 0 }
                        if (now - heard > PATIENCE_MS) throw e
                        System.err.println("stream-proxy: ${e.message ?: e.javaClass.simpleName} at byte $pos of $total, asking again (${tries + 1})")
                        Thread.sleep(if (tries == 0) 0L else min(15_000L, 1000L shl (tries - 1)))
                        tries++
                    }
                }
            }
        } finally {
            x.close()
        }
    }
}
