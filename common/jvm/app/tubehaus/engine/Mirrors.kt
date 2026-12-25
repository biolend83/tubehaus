package app.tubehaus.engine

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A video's bytes from another of YouTube's servers when the one its URL names can't give them. A googlevideo URL
 * names one server (rr2---sn-uxv-30oz.googlevideo.com, often a cache inside the network provider's own network) and,
 * in its "mn", the mirrors that hold the same file. YouTube's own players go on to a mirror when the named one is
 * down; TubeHaus kept asking the dead one (2026-12-08: Telia's sn-uxv-30oz and sn-uxv-8ov6 took no connections over
 * IPv4 and answered 503 over IPv6, and their videos didn't start, or stopped part-way). Now a request that the named
 * server can't be reached for, or that it answers 5xx, goes to the URL's own mirrors in turn. A server that is slow
 * to answer at all gets the next mirror asked beside it after [ASK_NEXT_MS], and the first good answer wins (the same
 * evening Telia's sn-uxv-3awl answered 503 only after 4.5 s, and each start waited for it).
 *
 * A server that is down is remembered for a while, by its node (sn-uxv-8ov6: its rr1---, rr2--- ... are one cache, and
 * were down together), so the next requests to it (the same video's, or another video's on it) go to their own URL's
 * mirrors at once. Down is one that answers 5xx, or can't be reached while its mirror can (not when the device is
 * offline). One that lost to its mirror may only be slow: it is gone around for a minute, as a video's start is several
 * requests one after the other, and its own answer, still awaited, tells whether it is down.
 *
 * Only the URL's own mirrors: a mirror holds the files of the URLs that name it, and answers another video's with 400,
 * which is why a mirror's error is no answer and the next one is asked. Only when no server gives the file and a mirror
 * refused the address (403, 410: expired, or for another network address), that is the answer: what asked may then get
 * a fresh one.
 */
object Mirrors : Interceptor {
    private val HOST = Regex("^rr(\\d+)---(sn-[a-z0-9-]+)\\.googlevideo\\.com$")

    /** a mirror's node, as "mn" lists them; anything else there is left out */
    private val NODE = Regex("sn-[a-z0-9-]+")

    /** how long a server that is down is gone around (the URL's mirrors asked first) */
    private const val REMEMBER_MS = 10 * 60_000L

    /** how long a server may take to answer before the next one is asked beside it: a working one answers in
     *  0.05-0.5 s (one far away once took 2.1 s); Telia's sn-uxv-3awl took 4.5 s to answer 503 */
    private const val ASK_NEXT_MS = 2_000L

    /** servers that are down, by node (sn-uxv-8ov6), and since when */
    private val dead = ConcurrentHashMap<String, Long>()

    /** servers that lost to their mirror, by node, and when; gone around for [slowMs]. A test sets its own */
    private val slow = ConcurrentHashMap<String, Long>()
    @Volatile internal var slowMs = 60_000L

    private fun isDown(node: String) = dead[node]?.let { System.currentTimeMillis() - it < REMEMBER_MS } == true

    private fun down(node: String, why: String) {
        val now = System.currentTimeMillis()
        val since = dead.put(node, now)
        if (since == null || now - since >= REMEMBER_MS) System.err.println("googlevideo: $node is down ($why), its videos ask their mirrors first for ${REMEMBER_MS / 60_000} min")
    }

    /** the client the servers are asked with: the app's without this interceptor. Each server is asked in a call
     *  of its own, so that two can be asked at once; they share the app's connections. A test sets its own. */
    @Volatile internal var plain: OkHttpClient? = null

    private fun plainClient(): OkHttpClient =
        plain ?: Net.client.newBuilder().apply { interceptors().removeAll { it === Mirrors } }.build().also { plain = it }

    private val threads = Executors.newCachedThreadPool { r -> Thread(r, "googlevideo-mirrors").apply { isDaemon = true } }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val url = req.url
        val own = HOST.matchEntire(url.host)
        if (own == null || req.method != "GET" || url.encodedPath != "/videoplayback") return chain.proceed(req)
        val (rr, node) = own.destructured
        val mirrors = url.queryParameter("mn")?.split(',')?.map { it.trim() }
            ?.filter { NODE.matches(it) && it != node }?.map { "rr$rr---$it.googlevideo.com" }.orEmpty()
        if (mirrors.isEmpty()) return chain.proceed(req)
        val gone = isDown(node) || slow[node]?.let { System.currentTimeMillis() - it < slowMs } == true
        // a server that is down, or likely: this URL's mirrors first, the server itself last
        return race(chain, req, node, if (gone) mirrors + url.host else listOf(url.host) + mirrors, gone)
    }

    /** Optional owner of a streaming request. The inner calls have independent
     * sockets, including the one whose response body the caller will read. */
    internal interface CallOwner {
        fun track(call: Call)
        fun detach(call: Call)
    }

    private class Ask(val host: String, val call: Call)

    private fun timedOut(e: Throwable): Boolean = e is SocketTimeoutException || e.suppressed.any(::timedOut) || e.cause?.let(::timedOut) == true

    /** asks the servers [order] in turn, the next one beside a slow one, and gives the first good answer */
    private fun race(chain: Interceptor.Chain, req: Request, node: String, order: List<String>, gone: Boolean): Response {
        val url = req.url
        val client = plainClient()
        val owner = req.tag(CallOwner::class.java)
        val answers = LinkedBlockingQueue<Pair<Ask, Result<Response>>>()
        val asking = ArrayList<Ask>()
        var next = 0
        var nextAt = 0L
        var askedAt = 0L
        fun askNext() {
            val host = order[next++]
            val call = client.newCall(if (host == url.host) req else req.newBuilder().url(url.newBuilder().host(host).build()).build())
            owner?.track(call)
            val ask = Ask(host, call)
            asking += ask
            askedAt = System.currentTimeMillis()
            nextAt = askedAt + ASK_NEXT_MS
            threads.execute { answers.put(ask to runCatching { call.execute() }) }
        }
        var failed: IOException? = null
        var unreached: String? = null           // why the named server couldn't be reached
        var refusal: Response? = null           // a mirror's 403 or 410, should no server give the file
        var awaited: Ask? = null                // the named server, when its mirror answered first
        /** gives a mirror's answer: so the network works, and a named server that couldn't be reached is down */
        fun mirror(r: Response): Response {
            unreached?.let { down(node, it) }
            if (r === refusal) refusal = null
            return r
        }
        try {
            askNext()
            while (true) {
                if (chain.call().isCanceled()) throw IOException("Canceled")
                val now = System.currentTimeMillis()
                // no answer yet, or a failure: the next server, beside the one still asked (two at most)
                if (next < order.size && asking.size < 2 && now >= nextAt) askNext()
                if (asking.isEmpty()) return refusal?.let(::mirror) ?: throw failed ?: IOException("no server answered")
                // refused, and only a server that is down still to answer: its 2 s, not its time limits
                refusal?.let { if (next == order.size && now >= askedAt + ASK_NEXT_MS && isDown(node)) return mirror(it) }
                val wait = if (next < order.size && asking.size < 2) (nextAt - now).coerceIn(1, 200) else 200
                val (ask, result) = answers.poll(wait, TimeUnit.MILLISECONDS) ?: continue
                asking -= ask
                val named = ask.host == url.host
                val r = result.getOrElse { e ->
                    failed = e as? IOException ?: IOException(e)
                    if (named) unreached = "${e.message}"
                    null
                }
                // the named server's own answer counts unless it is a server error (a 403 is the address's, see
                // LocalProxy); a mirror counts when it gives the file
                if (r != null && named && r.code !in 500..599) { dead.remove(node); slow.remove(node); return r }
                if (r != null && !named && (r.code == 200 || r.code == 206)) {
                    awaited = asking.firstOrNull { it.host == url.host }
                    awaited?.let {
                        // This is now a health check for the shared node cache. A
                        // player abandoning the winning body must leave it alone.
                        owner?.detach(it.call)
                        slow[node] = now
                    }
                    if (!gone) System.err.println("googlevideo: ${url.host} ${if (awaited != null) "gave no answer in ${ASK_NEXT_MS / 1000} s" else "failed"}, its mirror ${ask.host} answered")
                    return mirror(r)
                }
                if (r != null && !named && (r.code == 403 || r.code == 410) && refusal == null) refusal = r
                else if (r != null) {
                    r.close()
                    failed = IOException("HTTP ${r.code} from ${ask.host}")
                    if (named) down(node, "HTTP ${r.code}")
                }
                nextAt = 0
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted")
        } finally {
            refusal?.close()
            // the ones still asked: stopped, and an answer that comes anyway closed. The named server isn't stopped when
            // its mirror answered first: its answer, or its time limits, tell whether it is down
            if (asking.isNotEmpty()) {
                val left = asking.size
                val own = awaited
                asking.forEach { if (it !== own) it.call.cancel() }
                threads.execute {
                    repeat(left) {
                        val (ask, result) = answers.take()
                        val r = result.getOrNull()
                        if (ask === own) {
                            // (a connection lost otherwise may be the device's own: from Wi-Fi to mobile data)
                            if (r == null) result.exceptionOrNull()?.let { if (timedOut(it)) down(node, "${it.message}") }
                            else if (r.code in 500..599) down(node, "HTTP ${r.code}")
                            else dead.remove(node)
                        }
                        r?.close()
                    }
                }
            }
        }
    }
}
