package app.tubehaus.engine

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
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
 * evening Telia's sn-uxv-3awl answered 503 only after 4.5 s, and each start waited for it). A server that failed, or
 * lost to its mirror, is remembered for a while, by its node (sn-uxv-8ov6: its rr1---, rr2--- ... are one cache, and
 * were down together), so the next requests to it (the same video's, or another video's on it) go to their own URL's
 * mirrors at once. Only the URL's own: a mirror holds the files of the URLs that name it,
 * and answers another video's with 400, which is why a mirror's error is no answer and the next one is asked.
 */
object Mirrors : Interceptor {
    private val HOST = Regex("^rr(\\d+)---(sn-[a-z0-9-]+)\\.googlevideo\\.com$")

    /** how long a server that failed is gone around (the URL's mirrors asked first) */
    private const val REMEMBER_MS = 10 * 60_000L

    /** how long a server may take to answer before the next one is asked beside it: a working one answers in
     *  0.05-0.5 s (one far away once took 2.1 s); Telia's sn-uxv-3awl took 4.5 s to answer 503 */
    private const val ASK_NEXT_MS = 2_000L

    /** servers that failed, by node (sn-uxv-8ov6), and when */
    private val dead = ConcurrentHashMap<String, Long>()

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
            ?.filter { it.isNotEmpty() && it != node }?.map { "rr$rr---$it.googlevideo.com" }.orEmpty()
        if (mirrors.isEmpty()) return chain.proceed(req)
        val gone = dead[node]?.let { System.currentTimeMillis() - it < REMEMBER_MS } == true
        // a server known to be down: this URL's mirrors first, the server itself last
        return race(chain, req, node, if (gone) mirrors + url.host else listOf(url.host) + mirrors, gone)
    }

    private class Ask(val host: String, val call: Call)

    /** asks the servers [order] in turn, the next one beside a slow one, and gives the first good answer */
    private fun race(chain: Interceptor.Chain, req: Request, node: String, order: List<String>, gone: Boolean): Response {
        val url = req.url
        val client = plainClient()
        val answers = LinkedBlockingQueue<Pair<Ask, Result<Response>>>()
        val asking = ArrayList<Ask>()
        var next = 0
        var nextAt = 0L
        fun askNext() {
            val host = order[next++]
            val call = client.newCall(if (host == url.host) req else req.newBuilder().url(url.newBuilder().host(host).build()).build())
            val ask = Ask(host, call)
            asking += ask
            nextAt = System.currentTimeMillis() + ASK_NEXT_MS
            threads.execute { answers.put(ask to runCatching { call.execute() }) }
        }
        var failed: IOException? = null
        try {
            askNext()
            while (true) {
                if (chain.call().isCanceled()) throw IOException("Canceled")
                val now = System.currentTimeMillis()
                // no answer yet, or a failure: the next server, beside the one still asked (two at most)
                if (next < order.size && asking.size < 2 && now >= nextAt) askNext()
                if (asking.isEmpty()) throw failed ?: IOException("no server answered")
                val wait = if (next < order.size && asking.size < 2) (nextAt - now).coerceIn(1, 200) else 200
                val (ask, result) = answers.poll(wait, TimeUnit.MILLISECONDS) ?: continue
                asking -= ask
                val named = ask.host == url.host
                val r = result.getOrElse { e ->
                    failed = e as? IOException ?: IOException(e)
                    null
                }
                // the named server's own answer counts unless it is a server error (a 403 is the address's, see
                // LocalProxy); a mirror counts only when it gives the file
                if (r != null && (if (named) r.code !in 500..599 else r.code in 200..399)) {
                    if (named) dead.remove(node)
                    else if (!gone) {
                        System.err.println("googlevideo: ${url.host} ${failed?.let { "failed (${it.message})" } ?: "gave no answer in ${ASK_NEXT_MS / 1000} s"}, its mirror ${ask.host} answered")
                        dead[node] = System.currentTimeMillis()
                    }
                    return r
                }
                if (r != null) { r.close(); failed = IOException("HTTP ${r.code} from ${ask.host}") }
                if (named) dead[node] = System.currentTimeMillis()
                nextAt = 0
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted")
        } finally {
            // the ones still asked: stopped, and an answer that comes anyway closed
            if (asking.isNotEmpty()) {
                asking.forEach { it.call.cancel() }
                val left = asking.size
                threads.execute { repeat(left) { answers.poll(60, TimeUnit.SECONDS)?.second?.getOrNull()?.close() } }
            }
        }
    }
}
