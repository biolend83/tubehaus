package app.tubehaus.native

import app.tubehaus.engine.Diag
import app.tubehaus.engine.Sys
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.YtError
import app.tubehaus.ui.L
import app.tubehaus.ui.tr
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.get
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.encodeToString
import platform.posix.free
import platform.posix.malloc
import kotlin.experimental.ExperimentalNativeApi

/*
 * The C side of the library, for the Rust desktop app. Three calls:
 *   thn_init(config, http)  once, before the others: config {"lang","region","os","arch","countries":{code:name},"languages":{code:name}};
 *                           http makes the requests (see Net): http(ctx, method, url, headers JSON, body, length, timeout ms)
 *   thn_http_done(ctx, status, body, length)   its answer (status -1: no connection, body = why)
 *   thn_call(method, args)  any engine call, blocking (call it off the UI thread); args and the answer are JSON:
 *                           {"ok": value} or {"error": text, "kind": "UNAVAILABLE"|"AGE"|"LOGIN"|"NETWORK"|"OTHER"}
 *   thn_free(text)          every answer is freed with this
 * Strings are UTF-8 and end with a zero byte.
 */

private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

private fun out(s: String): CPointer<ByteVar>? {
    val b = s.encodeToByteArray()
    val p = malloc((b.size + 1).toULong())?.reinterpret<ByteVar>() ?: return null
    for (i in b.indices) p[i] = b[i]
    p[b.size] = 0
    return p
}

@OptIn(ExperimentalNativeApi::class)
@CName("thn_free")
fun thnFree(p: CPointer<ByteVar>?) { if (p != null) free(p) }

@OptIn(ExperimentalNativeApi::class)
@CName("thn_init")
fun thnInit(config: CPointer<ByteVar>?, http: app.tubehaus.engine.HttpFn?): Int = runCatching {
    app.tubehaus.engine.Net.http = http
    val c = json.parseToJsonElement(config?.toKString() ?: "{}").jsonObject
    fun s(k: String) = (c[k] as? JsonPrimitive)?.contentOrNull
    s("lang")?.let { Sys.language = it.substringBefore('-'); L.lang = it }
    s("region")?.let { Sys.region = it }
    s("os")?.let { Sys.os = it }
    s("arch")?.let { Sys.arch = it }
    (c["countries"] as? JsonObject)?.forEach { (k, v) -> Sys.countryNames[k] = v.jsonPrimitive.content }
    (c["languages"] as? JsonObject)?.forEach { (k, v) -> Sys.languageNames[k] = v.jsonPrimitive.content }
    1
}.getOrDefault(0)

@OptIn(ExperimentalNativeApi::class)
@CName("thn_http_done")
fun thnHttpDone(ctx: kotlinx.cinterop.COpaquePointer?, status: Int, body: CPointer<kotlinx.cinterop.UByteVar>?, length: Long) {
    runCatching { app.tubehaus.engine.Net.done(ctx, status, body?.readBytes(length.toInt()) ?: ByteArray(0)) }
}

@OptIn(ExperimentalNativeApi::class)
@CName("thn_call")
fun thnCall(method: CPointer<ByteVar>?, args: CPointer<ByteVar>?): CPointer<ByteVar>? {
    val answer = try {
        val m = method?.toKString() ?: ""
        val a = json.parseToJsonElement(args?.toKString()?.ifEmpty { null } ?: "{}").jsonObject
        "{\"ok\":" + runBlocking { call(m, a) } + "}"
    } catch (e: YtError) {
        error(e.message, e.kind.name)
    } catch (e: Throwable) {
        Diag.note("thn_call", e)
        error(e.message, if (e is okio.IOException) "NETWORK" else "OTHER")
    }
    return out(answer)
}

private fun error(text: String?, kind: String) = buildJsonObject { put("error", text ?: "failed"); put("kind", kind) }.toString()

private inline fun <reified T> enc(v: T): String = json.encodeToString(v)

/** every engine call the app makes, by name */
private suspend fun call(m: String, a: JsonObject): String {
    fun s(k: String) = (a[k] as? JsonPrimitive)?.contentOrNull
    fun need(k: String) = s(k) ?: throw IllegalArgumentException("$m needs \"$k\"")
    return when (m) {
        "search" -> enc(YouTube.search(need("q"), s("filter")?.let { YouTube.Filter.valueOf(it) } ?: YouTube.Filter.ALL))
        "searchMore" -> enc(YouTube.searchMore(need("token")))
        "suggestions" -> enc(YouTube.suggestions(need("q")))
        "stream" -> enc(YouTube.stream(need("id")))
        "details" -> enc(YouTube.details(need("id")))
        "relatedMore" -> enc(YouTube.relatedMore(need("token")))
        "comments" -> enc(YouTube.comments(need("token")))
        "shortsAfter" -> enc(YouTube.shortsAfter(need("seed"), s("cont")))
        "channel" -> enc(YouTube.channel(need("id"), if (a["params"] is JsonNull) null else s("params") ?: YouTube.Tab.VIDEOS.params))
        "channelSearch" -> enc(YouTube.channelSearch(need("id"), need("q")))
        "channelAbout" -> enc(YouTube.channelAbout(need("token")))
        "shelvesMore" -> enc(YouTube.shelvesMore(need("token"), need("channelId")))
        "postsMore" -> enc(YouTube.postsMore(need("token")))
        "browseMore" -> enc(YouTube.browseMore(need("token")))
        "playlist" -> enc(YouTube.playlist(need("id"), s("seed") ?: ""))
        "resolve" -> enc(YouTube.resolve(need("url"))?.let { listOf(it.first, it.second) })
        "feed" -> enc(YouTube.feed(need("channelId")))
        "tr" -> enc(tr(need("s")))
        // the app's own short forms: "3.2M", "3 days ago" (ui/Format.kt)
        "compact" -> enc(app.tubehaus.ui.compact(need("n").toLong()))
        "ago" -> enc(app.tubehaus.ui.ago(need("epoch").toLong()))
        "setLang" -> { L.lang = need("lang"); "true" }
        "diag" -> enc(Diag.text())
        // a plain GET, to see the way out (a proxy) works
        "fetch" -> enc(app.tubehaus.engine.Net.get(need("url")))
        else -> Core.call(m, a) ?: throw IllegalArgumentException("no call \"$m\"")
    }
}
