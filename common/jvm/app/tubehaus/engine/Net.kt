package app.tubehaus.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The one HTTP client of the app: to YouTube from this device, or to the connected TubeHaus server. */
object Net {
    /** the system's default trust manager, used for the public internet (YouTube, ...) */
    private val defaultTrustManager: X509TrustManager = run {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /** extra certificates (PEM) the user added for a self-hosted TubeHaus server with its own CA, and that server's host:
     *  they vouch for that host only, never for YouTube or any other site */
    private class Custom(val tm: X509TrustManager, val host: String)
    @Volatile private var custom: Custom? = null

    /** whether this platform keeps its own certificates for the server (iOS uses the system's instead) */
    const val customCerts = true

    /** the certificates trusted, besides the system's, for the server at [server] (its address as in the settings) */
    fun setCustomCerts(pems: List<String>, server: String) {
        val host = server.toHttpUrlOrNull()?.host
        val cf = CertificateFactory.getInstance("X.509")
        val certs = pems.flatMap { pem ->
            runCatching { cf.generateCertificates(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))).filterIsInstance<X509Certificate>() }.getOrDefault(emptyList())
        }
        custom = if (certs.isEmpty() || host.isNullOrEmpty()) null else runCatching {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            certs.forEachIndexed { i, c -> ks.setCertificateEntry("custom$i", c) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()?.let { Custom(it, host) }
        }.getOrNull()
    }

    // DNS subjectAltNames spell wildcards in ASCII. Literal peers and names use the transport's IDN and IPv6 spelling.
    private fun tlsHost(name: String): String? = if (name.startsWith("*.")) name.lowercase() else {
        runCatching { HttpUrl.Builder().scheme("https").host(name).build().host }.getOrNull()
    }

    /** whether [leaf] is a certificate for [c]'s host (its names), and the connection ([peer]) goes there when known */
    private fun forServer(c: Custom, leaf: X509Certificate?, peer: String?): Boolean {
        if (leaf == null) return false
        if (peer != null && tlsHost(peer) != c.host) return false
        val names = runCatching { leaf.subjectAlternativeNames?.mapNotNull { (it.getOrNull(1) as? String)?.let(::tlsHost) } }.getOrNull().orEmpty()
        return names.any { n -> n == c.host || (n.startsWith("*.") && c.host.endsWith(n.substring(1)) && c.host.count { it == '.' } == n.count { it == '.' }) }
    }

    /** the system's answer first; when it refuses, the user's certificates, for the server's own host only */
    private inline fun server(chain: Array<out X509Certificate>, authType: String, peer: String?, system: () -> Unit) {
        try { system() } catch (e: java.security.cert.CertificateException) {
            val c = custom
            if (c == null || !forServer(c, chain.firstOrNull(), peer)) throw e
            c.tm.checkServerTrusted(chain, authType)
        }
    }

    /**
     * The system's trust plus the user's certificates. An extended trust manager that hands the system's the
     * connection too: Android's, with a network security config that names a domain (ours: 127.0.0.1), refuses
     * every check that comes without the host name.
     */
    private val trustManager = object : javax.net.ssl.X509ExtendedTrustManager() {
        private val ext = defaultTrustManager as? javax.net.ssl.X509ExtendedTrustManager
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = defaultTrustManager.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: java.net.Socket?) =
            ext?.checkClientTrusted(chain, authType, socket) ?: defaultTrustManager.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: javax.net.ssl.SSLEngine?) =
            ext?.checkClientTrusted(chain, authType, engine) ?: defaultTrustManager.checkClientTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
            server(chain, authType, null) { defaultTrustManager.checkServerTrusted(chain, authType) }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: java.net.Socket?) =
            server(chain, authType, (socket as? javax.net.ssl.SSLSocket)?.handshakeSession?.peerHost) {
                ext?.checkServerTrusted(chain, authType, socket) ?: defaultTrustManager.checkServerTrusted(chain, authType)
            }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: javax.net.ssl.SSLEngine?) =
            server(chain, authType, engine?.peerHost) {
                ext?.checkServerTrusted(chain, authType, engine) ?: defaultTrustManager.checkServerTrusted(chain, authType)
            }
        override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTrustManager.acceptedIssuers + (custom?.tm?.acceptedIssuers ?: emptyArray())
    }

    private val sslSocketFactory = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), null)
    }.socketFactory

    private fun serverAuth(url: HttpUrl): String? =
        ServerVideo.authFor(url.toString()) { it.toHttpUrlOrNull()?.toString() }

    /** The desktop player uses the same origin and path checks as the HTTP client. */
    fun serverAuth(url: String): String? = url.toHttpUrlOrNull()?.let(::serverAuth)

    /** the server's extra headers (Settings → TubeHaus server) for [url], when it is on the server */
    fun serverExtra(url: String): Map<String, String> =
        url.toHttpUrlOrNull()?.let { u -> ServerVideo.extraFor(u.toString()) { it.toHttpUrlOrNull()?.toString() } } ?: emptyMap()

    /**
     * YouTube's hosts over IPv4 only, until then: it asked this network to sign in while IPv6 was used, and often
     * doesn't over the same connection's IPv4 (Discord: a home line whose IPv6 range is walled). The stream links are
     * made for the address that asked, so the video servers are reached the same way.
     */
    @Volatile private var v4Until = 0L
    val v4: Boolean get() = System.currentTimeMillis() < v4Until
    @Volatile private var sawV6 = false
    private const val V4_MS = 6 * 3600_000L

    private fun youtubeHost(h: String) = h.endsWith("youtube.com") || h.endsWith("googlevideo.com") || h.endsWith("googleapis.com")

    internal fun pickAddresses(all: List<java.net.InetAddress>, v4Only: Boolean): List<java.net.InetAddress> =
        if (!v4Only) all else all.filterIsInstance<java.net.Inet4Address>().ifEmpty { all }

    private val dns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            val all = okhttp3.Dns.SYSTEM.lookup(hostname)
            if (!youtubeHost(hostname)) return all
            if (all.any { it is java.net.Inet6Address } && all.any { it is java.net.Inet4Address }) sawV6 = true
            return pickAddresses(all, v4)
        }
    }

    /** from now on IPv4 for YouTube; false when that changes nothing (already so, or it has no IPv6 address here) */
    fun toV4(): Boolean {
        if (v4 || !sawV6) return false
        v4Until = System.currentTimeMillis() + V4_MS
        runCatching { client.connectionPool.evictAll() }
        return true
    }

    /** IPv4 is walled too: both again */
    fun undoV4() { v4Until = 0L; runCatching { client.connectionPool.evictAll() } }

    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .sslSocketFactory(sslSocketFactory, trustManager)
        // the connected TubeHaus server's login, on requests to the server only (its streams, captions)
        .addInterceptor { chain ->
            val req = chain.request()
            val extra = serverExtra(req.url.toString()).filterKeys { req.header(it) == null }
            val auth = if (req.header("Authorization") != null) null else serverAuth(req.url)
            if (auth == null && extra.isEmpty()) return@addInterceptor chain.proceed(req)
            val b = req.newBuilder()
            extra.forEach { (k, v) -> b.header(k, v) }
            if (auth != null) b.header("Authorization", auth)
            chain.proceed(b.build())
        }
        // a video link asked for as the app it was made for (Clients.mediaAgent)
        .addInterceptor { chain ->
            val req = chain.request()
            val ua = if (req.header("User-Agent") == null) Clients.mediaAgent(req.url.toString()) else null
            chain.proceed(if (ua == null) req else req.newBuilder().header("User-Agent", ua).build())
        }
        // subtitles arrive cleaned (Vtt): the player never sees YouTube's repeated lines
        // the first bytes of a video that came with its fast start (see [Onesie]) are answered from memory
        .addInterceptor { chain -> Onesie.serve(chain.request()) ?: chain.proceed(chain.request()) }
        // the next Short's first seconds, fetched ahead (see [Ahead])
        .addInterceptor { chain -> Ahead.serve(chain) ?: chain.proceed(chain.request()) }
        .addInterceptor { chain ->
            val r = chain.proceed(chain.request())
            if (!r.isSuccessful || !Vtt.isCaption(chain.request().url.toString())) return@addInterceptor r
            val text = r.body?.string() ?: ""
            r.newBuilder().body(Vtt.clean(text).toResponseBody("text/vtt".toMediaType())).build()
        }
        // a video server that is down: its mirrors (see Mirrors)
        .addInterceptor(Mirrors)
        .build()

    /** a subtitle track, cleaned, as a file the desktop player can open; null when it can't be fetched */
    fun captionFile(url: String, onCall: (okhttp3.Call) -> Unit = {}): String? = runCatching {
        if (url.startsWith("file:")) return java.io.File(java.net.URI(url)).takeIf { it.isFile }?.absolutePath
        client.newCall(Request.Builder().url(url).build()).also(onCall).execute().use { r ->
            if (!r.isSuccessful) return null
            val f = java.io.File.createTempFile("tubehaus-subs", ".vtt")
            f.deleteOnExit()
            // the cue settings after the times (YouTube's "align:start position:0%") pin captions where the player's
            // own placement (margin, top or bottom, above the controls) can't move them: the player places them
            f.writeText((r.body?.string() ?: "").replace(Regex("""(?m)^(\S+ --> \S+)[ \t]+.*$"""), "$1"))
            f.absolutePath
        }
    }.getOrNull()

    private val JSON = "application/json".toMediaType()

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String = withContext(Dispatchers.IO) {
        // a file saved with a download (its captions)
        if (url.startsWith("file:")) return@withContext java.io.File(java.net.URI(url)).readText()
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val body = r.body?.string() ?: ""
            if (!r.isSuccessful) throw HttpError(r.code, "HTTP ${r.code}", body.take(2000))
            body
        }
    }

    /** [waitSec]: how long the answer may take to start, for one that's worked out first (an AI's, #314) */
    suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap(), waitSec: Long = 0): String = withContext(Dispatchers.IO) {
        val b = Request.Builder().url(url).post(body.toRequestBody(JSON))
        headers.forEach { (k, v) -> b.header(k, v) }
        val c = if (waitSec > 0) client.newBuilder().readTimeout(waitSec, TimeUnit.SECONDS).build() else client
        c.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (!r.isSuccessful) throw HttpError(r.code, "HTTP ${r.code}", text.take(2000))
            text
        }
    }
}
