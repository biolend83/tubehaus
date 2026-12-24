package app.tubehaus.desktop

import app.tubehaus.engine.Net
import app.tubehaus.engine.Mirrors
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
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
     * (cache-secs 300), so a network that's gone for less is never noticed while watching. A test sets its own.
     */
    @Volatile internal var patienceMs = 300_000L

    /**
     * How long mpv may wait for an answer from here (its network-timeout, in seconds): longer than [patienceMs], so
     * that it doesn't give up first, as its default of 60 s did where it reads http through FFmpeg.
     */
    const val MPV_TIMEOUT_S = 330

    /** a stream nobody opened for this long is forgotten (YouTube's addresses last 6 hours) */
    private const val FORGET_MS = 6 * 3_600_000L

    /** an answer asking again won't change (an expired address, a file that's gone), or one that isn't the bytes asked for */
    private open class Refused(val code: Int, why: String = "HTTP $code") : IOException(why)

    /** refused past the start: YouTube cut the stream off (see Play.cut), and a fresh address of the same file is too */
    private class CutOff : Refused(403, "cut off")

    /** whether a 403 at a byte was a cut-off (YouTube.streamCut), and whether a playback method is picked; a test has its own */
    @Volatile internal var isCut: (String, Long) -> Boolean = { url, from -> app.tubehaus.engine.YouTube.streamCut(url, from) }
    @Volatile internal var methodPicked: () -> Boolean = { app.tubehaus.engine.YouTube.force != "" }

    /** writing to mpv failed: mpv went away (a seek, another quality, the next video) */
    private class MpvGone(cause: IOException) : IOException(cause)

    /** the request failed, and nobody waits for it any more */
    private class Dropped : IOException("not wanted any more")

    /** a stream, by its address: the same one for every player that opens it, and when it is opened again */
    private class Source(val url: String) {
        /** the address to ask: a fresh one that has brought the same file, once YouTube refused [url] ([renewed]) */
        @Volatile var address = url
        /** YouTube has answered for it, so a failure now is likely the network's, and is waited out */
        @Volatile var answered = false
        /** since when asking for it has only failed; 0: it hasn't */
        @Volatile var failing = 0L
        @Volatile var openedAt = System.currentTimeMillis()
    }

    /**
     * One player's opening of a [Source] ([wrap]), until the player lets go of it ([release]). Each has an address of
     * its own: the hover preview and the player a click then opens have the same sound, and one of them stopping is
     * nothing to the other.
     */
    private class Opening(val source: Source) {
        /** the file's length, by the first answer; -1: not known. An answer of another length is of another file */
        @Volatile var length = -1L
        private var released = false
        private val active = mutableMapOf<Boolean, Transfer>()
        // A refusal belongs to this player's current byte range. Keep it through
        // mpv's retries until the missing range delivers data or the user seeks.
        @Volatile var refusedAt: Long? = null
            private set
        @Volatile var cut = false
            private set
        @Synchronized fun refused(t: Transfer, at: Long, cutoff: Boolean = false) {
            // mpv can probe the byte just past the known end of a file.
            if (active[false] === t && !released && (length < 0 || at < length)) {
                cut = cutoff
                refusedAt = at
            }
        }

        @Synchronized fun received(t: Transfer, start: Long, end: Long) {
            if (active[false] === t && (refusedAt ?: return) in start until end) refusedAt = null
        }

        @Synchronized fun seek() {
            // A buffered seek may keep the existing GET. It still owns later failures.
            refusedAt = null
        }

        // mpv replaces its GET on a seek. A HEAD probe must not replace the GET.
        fun begin(head: Boolean): Transfer? {
            val next = Transfer(this, head)
            val previous = synchronized(this) {
                if (released) return null
                active.put(head, next)
            }
            previous?.cancel()
            return next
        }

        @Synchronized fun finish(transfer: Transfer) {
            active.remove(transfer.head, transfer)
        }

        fun release() {
            val pending = synchronized(this) {
                released = true
                active.values.toList().also { active.clear() }
            }
            pending.forEach { it.cancel() }
        }
    }

    /** One downstream request owns only the calls for its current range. The same
     * source can be playing in other windows or in the shared preload cache. */
    private class Transfer(val opening: Opening, val head: Boolean) : Mirrors.CallOwner {
        @Volatile private var cancelled = false
        private val calls = mutableListOf<Call>()
        private var waiting: Thread? = null

        fun checkActive() { if (cancelled) throw Dropped() }

        fun execute(call: Call): Response {
            synchronized(this) {
                checkActive()
                // Fetches are sequential. The previous response is closed by now.
                calls.clear()
                calls.add(call)
            }
            return call.execute()
        }

        // Mirrors races its own calls. The winner still owns the socket after
        // execute() has returned the headers, until its body is consumed.
        override fun track(call: Call) {
            synchronized(this) {
                if (!cancelled) { calls.add(call); return }
            }
            call.cancel()
        }

        @Synchronized override fun detach(call: Call) {
            calls.remove(call)
        }

        // Interrupt only this handler's local waits and downstream socket writes.
        // Never interrupt shared preload or renewal work, or an OkHttp worker.
        inline fun <T> interruptible(block: () -> T): T {
            synchronized(this) {
                checkActive()
                waiting = Thread.currentThread()
            }
            try {
                return block()
            } catch (_: InterruptedException) {
                throw Dropped()
            } finally {
                synchronized(this) {
                    waiting = null
                    // The server can reuse this thread for the next request.
                    if (cancelled) Thread.interrupted()
                }
            }
        }

        fun cancel() {
            val pending = synchronized(this) {
                cancelled = true
                waiting?.interrupt()
                calls.toList().also { calls.clear() }
            }
            pending.forEach { it.cancel() }
        }
    }

    private val sources = ConcurrentHashMap<String, Source>()
    private val openings = ConcurrentHashMap<String, Opening>()
    private val ids = AtomicInteger()

    /**
     * Who gives a fresh address for a file whose address YouTube refused ([FreshStreams] says why it does). Each
     * player answers for its own video, asked with the address the stream was opened with and the refused one (that
     * one, or a fresh one whose time is up too). An IOException: not now, but maybe in a while.
     */
    private val renewers = java.util.concurrent.CopyOnWriteArrayList<(String, String) -> String?>()

    fun addRenewer(f: (String, String) -> String?) { renewers += f }
    fun removeRenewer(f: (String, String) -> String?) { renewers -= f }

    /** a fresh address for [source]'s file, YouTube having refused [dead]: one another request got meanwhile, or a player's */
    private fun renewed(source: Source, dead: String): String? {
        source.address.takeIf { it != dead }?.let { return it }
        val fresh = renewers.firstNotNullOfOrNull { it(source.url, dead) }?.takeIf { it != dead }
        System.err.println("stream-proxy: YouTube refused the address, " + if (fresh != null) "asking a fresh one" else "and there's no fresh one")
        return fresh
    }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
            createContext("/") { x -> handle(x) }
            executor = Executors.newCachedThreadPool { r -> Thread(r, "stream-proxy").apply { isDaemon = true } }
            start()
        }
    }

    /** the address mpv should open instead of [url], until the player lets go of it ([release]) */
    fun wrap(url: String): String {
        val now = System.currentTimeMillis()
        forget(now - FORGET_MS)
        val source = sources.computeIfAbsent(url) { Source(it) }
        source.openedAt = now
        // closed while the network was gone, and opened again some time later: that is over
        if (openings.values.none { it.source === source }) source.failing = 0L
        val id = ids.incrementAndGet().toString()
        openings[id] = Opening(source)
        return "http://127.0.0.1:${server.address.port}/$id"
    }

    /** the player has no more use for [address], from [wrap] (another video, or none): nothing is asked again for it */
    fun release(address: String) {
        openings.remove(address.substringAfterLast('/'))?.release()
    }

    internal fun refused(address: String) = openings[address.substringAfterLast('/')]?.refusedAt != null
    internal fun cutAddress(address: String): String? =
        openings[address.substringAfterLast('/')]?.takeIf { it.refusedAt != null && it.cut }?.source?.url
    internal fun seek(address: String) { openings[address.substringAfterLast('/')]?.seek() }

    /** forgets the streams last opened before [time]; one a player still has open (paused overnight) goes on as it was */
    internal fun forget(time: Long) { sources.values.removeIf { it.openedAt < time } }

    /** an answer that asking again won't change: 403 (an expired address), 404, 410, 416 ...; not "timed out" or "too many requests" */
    private fun refuses(code: Int) = code in 400..499 && code != 408 && code != 429

    /**
     * A piece of [url], from byte [from] to [to]: asked for up to 3 times at once while it fails for a reason that may
     * pass while [transfer] still wants them, never again when [Refused]. Only the bytes asked for are taken: a
     * server may ignore the range and answer with the whole file (200), which is right only from the start.
     */
    private fun fetch(url: String, from: Long, to: Long, transfer: Transfer): Response {
        var last: IOException? = null
        val request = Request.Builder().url(url).header("Range", "bytes=$from-$to").apply {
            tag(Mirrors.CallOwner::class.java, transfer)
        }.build()
        repeat(3) {
            transfer.checkActive()
            val call = Net.client.newCall(request)
            val r = try {
                transfer.execute(call)
            } catch (e: IOException) { last = e; return@repeat }
            if (r.code == 206 && startOf(r) == from || r.code == 200 && from == 0L) return r
            r.close()
            transfer.checkActive()
            // refused past the start: cut off (the player then gets the video the SABR way)
            if (r.code == 403 && isCut(url, from)) throw CutOff()
            if (refuses(r.code)) throw Refused(r.code)
            if (r.isSuccessful) throw Refused(r.code, "HTTP ${r.code}, not from byte $from")
            last = IOException("HTTP ${r.code}")
        }
        throw last ?: IOException("fetch failed")
    }

    /** where a 206 answer's bytes start, by its Content-Range ("bytes 1000-1999/5000") */
    private fun startOf(r: Response) = r.header("Content-Range")?.substringAfter("bytes ", "")?.substringBefore('-')?.trim()?.toLongOrNull()

    /** the length of the whole file [r] is from, if it says */
    private fun lengthOf(r: Response) = if (r.code == 206) r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
        else r.body?.contentLength()?.takeIf { it >= 0 }

    /**
     * Whatever goes wrong is thrown on, out of the handler, so that the server closes mpv's connection: mpv then
     * knows, and asks again from the byte it got to. A fixed-length answer cut short and simply returned from was
     * left open by the server and sent nothing more, and mpv waited on it for good.
     */
    private fun handle(x: HttpExchange) {
        var current: Transfer? = null
        var piece: Response? = null
        try {
            val key = x.requestURI.path.trimStart('/')
            val opening = openings[key] ?: return x.sendResponseHeaders(404, -1)
            if (x.requestMethod != "GET" && x.requestMethod != "HEAD") {
                x.responseHeaders.add("Allow", "GET, HEAD")
                return x.sendResponseHeaders(405, -1)
            }
            val source = opening.source
            val transfer = opening.begin(x.requestMethod == "HEAD") ?: return x.sendResponseHeaders(404, -1)
            current = transfer
            // "bytes=a-" or "bytes=a-b"; none means the whole stream
            val range = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
            val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
            val wantTo = range?.getOrNull(1)?.toLongOrNull()

            // YouTube or the network dropped the connection (one that sat still while mpv's cache was full, or a
            // network gone for a while): asked again from the byte reached, at once, then waiting longer each time,
            // while mpv plays on from what it holds. The patience is the stream's, not the request's: mpv asking
            // again doesn't start it over. A stream that never answered has nothing to wait for: its error is shown
            var tries = 0                              // failures since YouTube last sent something
            var renewing = false
            fun again(e: IOException, at: Long, of: Long?) {
                transfer.checkActive()
                if (e is MpvGone || e is Refused || e is Dropped) throw e
                val now = System.currentTimeMillis()
                if (!source.answered || (source.failing != 0L && now - source.failing > patienceMs)) {
                    // A refresh timeout does not erase the refusal which led to
                    // it. Report only when this reader has exhausted its retries.
                    if (renewing) opening.refused(transfer, at)
                    throw e
                }
                if (source.failing == 0L) source.failing = now
                System.err.println("stream-proxy: ${e.message ?: e.javaClass.simpleName} at byte $at${of?.let { " of $it" } ?: ""}, asking again (${tries + 1})")
                if (tries > 0) transfer.interruptible { Thread.sleep(min(15_000L, 1000L shl (tries - 1))) }
                tries++
            }

            // a piece of the file mpv has the rest of, and of no other (YouTube may have made it anew meanwhile)
            fun checked(r: Response): Response {
                val n = lengthOf(r) ?: return r
                if (opening.length < 0) opening.length = n
                if (opening.length == n) return r
                r.close()
                throw Refused(r.code, "another file: $n bytes, not ${opening.length}")
            }
            // An address YouTube refuses (403, 410) is swapped for a fresh one for the same file (once, until bytes
            // come again), and the same bytes asked for there: mpv never knows. The stream keeps it once it brought them
            var url = source.address
            var swapped = false
            var unproven = false
            fun renewedRange(a: Long, b: Long): Response {
                val r = try { checked(fetch(url, a, b, transfer)) } catch (e: Refused) {
                    // cut off (#651): with no method picked the next ask brings SABR, which has no fresh address of
                    // this file, so the player is told at once and asks for the video anew. With one picked, a fresh
                    // address is tried first (after a new public address YouTube refuses part-way too, and the fresh
                    // one plays on); a cut-off refuses that one in turn
                    if (e is CutOff && (swapped || !methodPicked())) throw e
                    if (swapped || e.code != 403 && e.code != 410) throw e
                    renewing = true
                    url = transfer.interruptible { renewed(source, url) } ?: throw e
                    swapped = true; unproven = true
                    transfer.checkActive()
                    checked(fetch(url, a, b, transfer))
                }
                if (unproven) {
                    unproven = false
                    source.address = url
                    System.err.println("stream-proxy: carrying on with a fresh one, the same file")
                }
                return r
            }

            // Report only a definitive failure after same-file renewal, before
            // closing the exchange can make the native player announce EOF.
            fun get(a: Long, b: Long): Response = try {
                renewedRange(a, b)
            } catch (e: Refused) {
                // A new address can reject a required byte with a different
                // status (including 416 when a remade file is shorter).
                if (e.code != 416 || renewing || opening.length >= 0) opening.refused(transfer, a, e is CutOff)
                throw e
            }

            // the first piece, for the headers: mpv may be asking again from where it got to, or the video was opened
            // again there, while the network is still gone
            fun firstPiece(): Response {
                while (true) {
                    try { return get(from, from + CHUNK - 1) } catch (e: IOException) { again(e, from, null) }
                }
            }
            val first = firstPiece()
            piece = first
            transfer.checkActive()
            source.answered = true
            val total = first.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: first.body!!.contentLength().takeIf { it >= 0 }?.plus(from)
            val end = min(wantTo ?: Long.MAX_VALUE, (total ?: Long.MAX_VALUE) - 1)
            x.responseHeaders.add("Content-Type", first.header("Content-Type") ?: "application/octet-stream")
            x.responseHeaders.add("Accept-Ranges", "bytes")
            if (range != null && total != null) x.responseHeaders.add("Content-Range", "bytes $from-$end/$total")
            val length = if (total != null) end - from + 1 else 0L      // 0: length unknown, chunked
            transfer.interruptible {
                x.sendResponseHeaders(if (range != null) 206 else 200, if (transfer.head) -1 else length)
            }
            if (transfer.head) return

            x.responseBody.use { out ->
                fun send(b: ByteArray, off: Int, n: Int) {
                    try {
                        transfer.interruptible { out.write(b, off, n) }
                    } catch (e: IOException) {
                        throw MpvGone(e)
                    }
                }
                var pos = from
                val buf = ByteArray(256 * 1024)
                while (pos <= end) {
                    val at = pos
                    try {
                        val p = piece ?: get(pos, min(pos + CHUNK - 1, end))
                        piece = null
                        p.use {
                            p.body!!.byteStream().use { inp ->
                                while (pos <= end) {
                                    transfer.checkActive()
                                    val n = inp.read(buf, 0, min(buf.size.toLong(), end - pos + 1).toInt())
                                    if (n < 0) break
                                    send(buf, 0, n)
                                    renewing = false
                                    if (opening.refusedAt != null) opening.received(transfer, pos, pos + n)
                                    pos += n
                                }
                            }
                        }
                        if (total == null) break               // a stream of unknown length: one piece, to its end
                        if (pos == at) throw IOException("no data")
                        source.failing = 0L; tries = 0; swapped = false
                    } catch (e: IOException) {
                        transfer.checkActive()
                        if (total == null) throw e
                        if (pos > at) { source.failing = 0L; tries = 0; swapped = false }
                        again(e, pos, total)
                    }
                }
            }
        } finally {
            current?.let { it.opening.finish(it) }
            // The first piece belongs to this handler until the body loop takes
            // it. HEAD, cancellation or a failed local header write can exit earlier.
            try { piece?.close() } finally { x.close() }
        }
    }
}
