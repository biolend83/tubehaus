package app.tubehaus.engine

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** what the app gives for HTTP: (ctx, method, url, headers as a JSON object, body, body length, timeout ms) */
typealias HttpFn = CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<UByteVar>?, Long, Long) -> Unit>>

/**
 * HTTP for the C library: the app that loads it makes the requests (its own TLS, proxy and connection pool) through
 * the function it gives thn_init, and answers each with thn_http_done(ctx, status, body, length), at once or later
 * from any thread; status -1 is a failed connection, with the reason as the body. The request's text is valid only
 * during the call. Same calls as the OkHttp Net in common/jvm.
 */
object Net {
    /** a private CA is trusted through the app's own HTTP: nothing to keep here */
    const val customCerts = false
    fun setCustomCerts(pems: List<String>, server: String) {}

    var http: HttpFn? = null

    fun serverAuth(url: String): String? = ServerVideo.authFor(url)
    fun serverExtra(url: String): Map<String, String> = ServerVideo.extraFor(url)

    /** the answer the app gave, for thn_http_done */
    internal fun done(ctx: COpaquePointer?, status: Int, body: ByteArray) {
        val ref = ctx?.asStableRef<CompletableDeferred<Pair<Int, ByteArray>>>() ?: return
        ref.get().complete(status to body)
        ref.dispose()
    }

    private suspend fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, waitSec: Long = 0): Pair<Int, ByteArray> {
        val fn = http ?: throw okio.IOException("no network")
        val all = LinkedHashMap<String, String>()
        serverExtra(url).forEach { (k, v) -> all[k] = v }
        if (headers.keys.none { it.equals("Authorization", true) }) serverAuth(url)?.let { all["Authorization"] = it }
        headers.filterValues { it.isNotEmpty() }.forEach { (k, v) -> all.keys.firstOrNull { it.equals(k, true) }?.let(all::remove); all[k] = v }
        if (body != null && all.keys.none { it.equals("Content-Type", true) }) all["Content-Type"] = "application/json"
        val head = JsonObject(all.mapValues { JsonPrimitive(it.value) }).toString()
        val answer = CompletableDeferred<Pair<Int, ByteArray>>()
        val ctx = StableRef.create(answer).asCPointer()
        withContext(Sys.IO) {
            memScoped {
                val b = body ?: ByteArray(0)
                b.usePinned { p ->
                    fn(ctx, method.cstr.ptr, url.cstr.ptr, head.cstr.ptr, if (b.isEmpty()) null else p.addressOf(0).reinterpret(), b.size.toLong(),
                        if (waitSec > 0) waitSec * 1000 else 60_000L)
                }
            }
        }
        val (status, bytes) = answer.await()
        if (status < 0) throw okio.IOException(bytes.decodeToString().ifEmpty { "network error" })
        return status to bytes
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val (status, b) = send("GET", url, headers, null)
        if (status !in 200..299) throw HttpError(status, "HTTP $status")
        val t = b.decodeToString()
        // subtitles arrive cleaned (Vtt), as on the other platforms
        return if (Vtt.isCaption(url)) Vtt.clean(t) else t
    }

    /** [waitSec]: how long the answer may take, for one that's worked out first (an AI's) */
    suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap(), waitSec: Long = 0): String {
        val (status, b) = send("POST", url, headers, body.encodeToByteArray(), waitSec)
        if (status !in 200..299) throw HttpError(status, "HTTP $status")
        return b.decodeToString()
    }

    /** any status comes back with its body, only a failed connection throws; its Content-Type header sets the body's type */
    suspend fun raw(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String> =
        send(method.uppercase(), url, headers, body?.encodeToByteArray()).let { it.first to it.second.decodeToString() }

    /** a GET whose answer is bytes: its status and body; only a failed connection throws */
    suspend fun bytes(url: String, headers: Map<String, String>): Pair<Int, ByteArray> = send("GET", url, headers, null)

    /** whether [url] answers with success */
    suspend fun ok(url: String): Boolean = runCatching { send("GET", url, emptyMap(), null).first in 200..299 }.getOrDefault(false)
}
