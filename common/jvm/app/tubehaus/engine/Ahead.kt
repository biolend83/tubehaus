package app.tubehaus.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.buffer
import okio.source
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The start of a video fetched before it is opened (the next Short): the first seconds of the formats the player
 * will ask for, kept in memory by address. When the player asks for a range that starts inside them, the kept bytes
 * go first and only the rest comes from the network, so the video starts at once.
 */
object Ahead {
    private val kept = ConcurrentHashMap<String, ByteArray>()
    private val order = ConcurrentLinkedQueue<String>()
    private const val MAX = 16

    /** the first [seconds] of each of [formats] (its whole start: the header and index come first in the file) */
    suspend fun fetch(formats: List<Format>, seconds: Int = 10) = withContext(Dispatchers.IO) {
        for (f in formats) {
            if (f.url.isEmpty() || kept.containsKey(f.url) || "/sabr?" in f.url) continue
            val index = f.indexRange?.last ?: 0L
            // the bitrate covers the seconds; a little more, and never less than the header and index
            val n = (maxOf(index + 1, f.bitrate.toLong() * seconds / 8 * 5 / 4)).coerceIn(64_000L, 8_000_000L)
            runCatching {
                val req = Request.Builder().url(f.url).header("Range", "bytes=0-${n - 1}").header(SKIP, "1").build()
                Net.client.newCall(req).execute().use { r ->
                    if (r.code != 206) return@use
                    val b = r.body?.bytes() ?: return@use
                    if (b.isEmpty()) return@use
                    if (kept.put(f.url, b) == null) order += f.url
                }
            }
        }
        while (order.size > MAX) order.poll()?.let { kept.remove(it) }
    }

    /** marks our own fetch, which goes past [serve] */
    private const val SKIP = "x-th-ahead"

    /** for the app's HTTP client: a range starting inside kept bytes, answered from them (and the network for the rest) */
    /** whether the start of [url] is kept here */
    fun holds(url: String) = kept.containsKey(url)

    fun serve(chain: Interceptor.Chain): Response? {
        val req = chain.request()
        if (req.header(SKIP) != null) return chain.proceed(req.newBuilder().removeHeader(SKIP).build())
        if (kept.isEmpty() || req.method != "GET") return null
        val url = req.url.toString()
        val b = kept[url] ?: return null
        val m = Regex("bytes=(\\d+)-(\\d*)").find(req.header("Range") ?: return null) ?: return null
        val from = m.groupValues[1].toLong()
        val to = m.groupValues[2].toLongOrNull()
        if (from >= b.size) return null
        val haveEnd = b.size.toLong() - 1
        // wholly inside: from memory
        if (to != null && to <= haveEnd) {
            val part = b.copyOfRange(from.toInt(), (to + 1).toInt())
            return partial(req, part.size.toLong(), "bytes $from-$to/*", Buffer().write(part))
        }
        // the kept start, then the network from where it ends
        val rest = chain.proceed(req.newBuilder().header("Range", "bytes=${haveEnd + 1}-${to ?: ""}").build())
        if (rest.code != 206) { rest.close(); return null }
        val restLen = rest.body?.contentLength() ?: -1L
        val total = rest.header("Content-Range")?.substringAfter('/', "*") ?: "*"
        val head = b.copyOfRange(from.toInt(), b.size)
        val body = java.io.SequenceInputStream(head.inputStream(), rest.body!!.byteStream())
        val len = if (restLen >= 0) head.size + restLen else -1L
        val end = to ?: if (restLen >= 0) haveEnd + restLen else null
        return partial(req, len, "bytes $from-${end ?: ""}/$total", body.source().buffer())
    }

    private fun partial(req: Request, len: Long, range: String, src: okio.BufferedSource): Response {
        val body = object : ResponseBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = len
            override fun source() = src
        }
        return Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(206).message("Partial Content")
            .header("Content-Range", range).apply { if (len >= 0) header("Content-Length", len.toString()) }
            .body(body).build()
    }
}
