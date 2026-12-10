package app.tubehaus.engine

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException

/**
 * The one HTTP client of the app on iOS (Apple's URLSession, through Ktor). The same two calls as
 * the OkHttp one in common/jvm: to YouTube from this device, or to the connected TubeHaus server.
 */
object Net {
    /** on iOS a private CA is trusted through the system (a profile with the CA, then Certificate Trust Settings): nothing to keep here */
    const val customCerts = false
    fun setCustomCerts(pems: List<String>, server: String) {}

    val client = HttpClient(Darwin) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 60_000
            socketTimeoutMillis = 30_000
        }
    }

    /**
     * Ktor's timeouts on iOS can end a request with a CancellationException ("StandaloneCoroutine was cancelled")
     * though nobody cancelled the caller: that is a failed connection, which the shared code tries again or names (#94).
     * Only a caller that really was cancelled gets the cancellation back.
     */
    private suspend fun timedOut(e: CancellationException): Nothing {
        if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) throw e
        throw okio.IOException("The connection timed out")
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val text = call(HttpMethod.Get, url, null, headers)
        // subtitles arrive cleaned (Vtt), as on the other platforms
        return if (Vtt.isCaption(url)) Vtt.clean(text) else text
    }

    /** waitSec: a longer wait than the usual minute (an AI's answer) */
    suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap(), waitSec: Long = 0): String =
        call(HttpMethod.Post, url, body, headers, waitSec)

    /**
     * For the JavaScript engine (Engine): any status comes back with its body, only a failed
     * connection throws. Its Content-Type header sets the body's type.
     */
    suspend fun raw(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
        val r: HttpResponse = try {
            client.request(url) {
                this.method = HttpMethod.parse(method.uppercase())
                headers.filterKeys { !it.equals("Content-Type", true) }.forEach { (k, v) -> header(k, v) }
                if (body != null) {
                    val type = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value ?: "application/json"
                    contentType(ContentType.parse(type)); setBody(body)
                }
            }
        } catch (e: CancellationException) {
            timedOut(e)
        } catch (e: Exception) {
            throw okio.IOException(e.message ?: "network error")
        }
        return r.status.value to r.bodyAsText()
    }

    /** a GET whose answer is bytes (a range of a video format): its status and body; only a failed connection throws */
    suspend fun bytes(url: String, headers: Map<String, String>): Pair<Int, ByteArray> {
        val r: HttpResponse = try {
            client.request(url) { this.method = HttpMethod.Get; headers.forEach { (k, v) -> header(k, v) } }
        } catch (e: CancellationException) {
            timedOut(e)
        } catch (e: Exception) {
            throw okio.IOException(e.message ?: "network error")
        }
        return r.status.value to r.body<ByteArray>()
    }

    private suspend fun call(method: HttpMethod, url: String, body: String?, headers: Map<String, String>, waitSec: Long = 0): String {
        val r: HttpResponse = try {
            client.request(url) {
                this.method = method
                if (waitSec > 0) timeout { requestTimeoutMillis = waitSec * 1000; socketTimeoutMillis = waitSec * 1000 }
                ServerVideo.authFor(url)?.takeIf { headers.keys.none { it.equals("Authorization", true) } }?.let { header("Authorization", it) }
                headers.filterValues { it.isNotEmpty() }.forEach { (k, v) -> header(k, v) }
                if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
            }
        } catch (e: CancellationException) {
            timedOut(e)
        } catch (e: Exception) {
            // the shared code catches okio's IOException for "no connection"; Ktor throws its own
            throw okio.IOException(e.message ?: "network error")
        }
        val text = try { r.bodyAsText() } catch (e: CancellationException) { timedOut(e) } catch (e: Exception) { throw okio.IOException(e.message ?: "network error") }
        if (r.status.value !in 200..299) throw HttpError(r.status.value, "HTTP ${r.status.value}")
        return text
    }
}
