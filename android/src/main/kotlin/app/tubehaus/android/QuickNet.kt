package app.tubehaus.android

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cronet.CronetDataSource
import app.tubehaus.engine.Ahead
import app.tubehaus.engine.Onesie
import org.chromium.net.CronetEngine
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The video's bytes over Chrome's own network stack (Cronet: QUIC / HTTP/3, as YouTube's servers prefer), which starts
 * and seeks faster than OkHttp on most networks. Only YouTube's video servers go this way: everything that needs the
 * app's OkHttp (the TubeHaus server's login and certificates, captions cleaned on the way, the fast-start bytes kept in
 * memory by [Onesie] and [Ahead]) stays on it. A network where QUIC stalls or fails gets OkHttp for a while.
 */
@UnstableApi
object QuickNet {
    /** Settings → Player → Fast video connection */
    @Volatile var on = true
    /** until when Cronet is set aside: it couldn't connect here (a network that blocks or stalls QUIC) */
    @Volatile private var restUntil = 0L
    private const val REST_MS = 2 * 60_000L

    @Volatile private var engine: CronetEngine? = null
    @Volatile private var tried = false
    private val exec by lazy { Executors.newFixedThreadPool(4) { r -> Thread(r, "quicknet").apply { isDaemon = true } } }

    private fun engine(ctx: Context): CronetEngine? {
        if (tried) return engine
        synchronized(this) {
            if (!tried) {
                engine = runCatching {
                    CronetEngine.Builder(ctx.applicationContext).enableQuic(true).enableHttp2(true).enableBrotli(true).build()
                }.getOrNull()
                tried = true
            }
        }
        return engine
    }

    /** start Cronet early (its first use loads a library), so the first video doesn't wait for it */
    fun warm(ctx: Context) { if (on) exec.execute { engine(ctx) } }

    internal fun rest() { restUntil = System.currentTimeMillis() + REST_MS }

    private fun wanted(spec: DataSpec): Boolean {
        if (!on || app.tubehaus.engine.Net.v4 || System.currentTimeMillis() < restUntil || spec.httpMethod != DataSpec.HTTP_METHOD_GET) return false
        val host = spec.uri.host ?: return false
        if (spec.uri.scheme != "https" || !host.endsWith(".googlevideo.com")) return false
        val url = spec.uri.toString()
        return !Onesie.holds(url) && !Ahead.holds(url)
    }

    /** OkHttp's factory, with YouTube's video servers reached through Cronet when it is there */
    fun factory(ctx: Context, ok: DataSource.Factory): DataSource.Factory = DataSource.Factory {
        Routed(ok.createDataSource()) {
            engine(ctx)?.let { e -> CronetDataSource.Factory(e, exec).setConnectionTimeoutMs(8_000).setReadTimeoutMs(15_000).createDataSource() }
        }
    }

    private class Routed(private val ok: DataSource, makeQuick: () -> DataSource?) : DataSource {
        private val quick: DataSource? by lazy { runCatching(makeQuick).getOrNull()?.also { q -> listeners.forEach(q::addTransferListener) } }
        private val listeners = ArrayList<TransferListener>()
        private var cur: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
            ok.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val q = if (wanted(dataSpec)) quick else null
            if (q != null) {
                try {
                    cur = q
                    val ua = app.tubehaus.engine.Clients.mediaAgent(dataSpec.uri.toString())
                    return q.open(if (ua == null || dataSpec.httpRequestHeaders.keys.any { it.equals("User-Agent", true) }) dataSpec
                        else dataSpec.withAdditionalHeaders(mapOf("User-Agent" to ua)))
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    throw e   // the server answered (403, 404...): OkHttp would hear the same, the player deals with it
                } catch (e: IOException) {
                    runCatching { q.close() }
                    rest()   // couldn't connect over QUIC here: OkHttp for this request and the next minutes
                }
            }
            cur = ok
            return ok.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val c = cur ?: throw IOException("Not open")
            try {
                return c.read(buffer, offset, length)
            } catch (e: IOException) {
                if (c === quick) rest()   // stalled mid-video: the player opens again, then on OkHttp
                throw e
            }
        }

        override fun getUri(): Uri? = cur?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()
        override fun close() { try { cur?.close() } finally { cur = null } }
    }
}
