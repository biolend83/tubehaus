package app.tubehaus.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * Signing in the way a YouTube TV app does: a code shown here, typed in at youtube.com/activate on a phone.
 * Only the TV client's requests carry the account; the tokens stay on this device.
 */
object TvAccount {
    private const val UA = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
    private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"
    // the TV app's own public ids, read from its script when it can be fetched
    private const val FALLBACK_ID = "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com"
    private const val FALLBACK_SECRET = "SboVhoG9s0rNafixCSGGKXAT"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Saved(val id: String, val secret: String, val refresh: String, val access: String = "", val until: Long = 0)

    data class Code(val user: String, val url: String, internal val device: String, val intervalMs: Long, val untilMs: Long)

    var file: File? = null
    private var saved: Saved? = null
    private var ids: Pair<String, String>? = null
    private val lock = Mutex()

    val signedIn: Boolean get() = saved != null
    const val supported = true

    fun load(path: String) = load(File(path))

    fun load(f: File) {
        file = f
        saved = runCatching { json.decodeFromString(Saved.serializer(), f.readText()) }.getOrNull()
    }

    private fun store(s: Saved?) {
        saved = s
        val f = file ?: return
        runCatching { if (s == null) f.delete() else f.writeText(json.encodeToString(Saved.serializer(), s)) }
    }

    fun signOut() = store(null)

    private suspend fun post(url: String, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", UA)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        // the token endpoint answers "still waiting" with an error status: read the body either way
        Net.client.newCall(req).execute().use { r -> json.parseToJsonElement(r.body?.string().orEmpty()) as JsonObject }
    }

    private suspend fun clientIds(): Pair<String, String> {
        ids?.let { return it }
        val found = runCatching {
            withContext(Dispatchers.IO) {
                fun get(u: String) = Net.client.newCall(Request.Builder().url(u).header("User-Agent", UA).build()).execute().use { it.body?.string().orEmpty() }
                val page = get("https://www.youtube.com/tv")
                val src = Regex("""<script id="base-js" src="([^"]+)"""").find(page)?.groupValues?.get(1) ?: return@withContext null
                val js = get(if (src.startsWith("http")) src else "https://www.youtube.com$src")
                Regex("""clientId:"([^"]+)",[^"]*?:"([^"]+)"""").find(js)?.let { it.groupValues[1] to it.groupValues[2] }
            }
        }.getOrNull()
        return (found ?: (FALLBACK_ID to FALLBACK_SECRET)).also { ids = it }
    }

    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.l(k: String) = this[k]?.jsonPrimitive?.longOrNull

    /** step 1: a code to type in at [Code.url] */
    suspend fun start(): Code {
        val (id, _) = clientIds()
        val r = post("https://www.youtube.com/o/oauth2/device/code", buildJsonObject {
            put("client_id", id); put("scope", SCOPE)
            put("device_id", java.util.UUID.randomUUID().toString().replace("-", "")); put("device_model", "ytlr::")
        })
        val user = r.s("user_code") ?: throw YtError(r.s("error_description") ?: r.s("error") ?: "No code", YtError.Kind.OTHER)
        return Code(user, r.s("verification_url") ?: "https://www.youtube.com/activate", r.s("device_code")!!,
            (r.l("interval") ?: 5) * 1000, Sys.nowMs() + (r.l("expires_in") ?: 1800) * 1000)
    }

    /** step 2, now and then: true once the code was accepted, false while it waits; an error when it was refused or ran out */
    suspend fun poll(c: Code): Boolean {
        val (id, secret) = clientIds()
        val r = post("https://www.youtube.com/o/oauth2/token", buildJsonObject {
            put("client_id", id); put("client_secret", secret); put("code", c.device)
            put("grant_type", "http://oauth.net/grant_type/device/1.0")
        })
        when (r.s("error")) {
            null -> {}
            "authorization_pending", "slow_down" -> return false
            "expired_token" -> throw YtError("The code ran out. Get a new one.", YtError.Kind.OTHER)
            "access_denied" -> throw YtError("Sign-in was declined.", YtError.Kind.OTHER)
            else -> throw YtError(r.s("error_description") ?: r.s("error")!!, YtError.Kind.OTHER)
        }
        val refresh = r.s("refresh_token") ?: return false
        store(Saved(id, secret, refresh, r.s("access_token").orEmpty(), Sys.nowMs() + ((r.l("expires_in") ?: 3600) - 120) * 1000))
        return true
    }

    /** the Authorization header for the TV client, refreshed when it ran out; null when not signed in or it can't be */
    suspend fun bearer(): String? = lock.withLock {
        val s = saved ?: return null
        if (s.access.isNotEmpty() && Sys.nowMs() < s.until) return "Bearer ${s.access}"
        val r = runCatching {
            post("https://www.youtube.com/o/oauth2/token", buildJsonObject {
                put("client_id", s.id); put("client_secret", s.secret); put("refresh_token", s.refresh); put("grant_type", "refresh_token")
            })
        }.getOrNull() ?: return null
        // the account took the app's access away: signed out here too
        if (r.s("error") == "invalid_grant") { store(null); return null }
        val access = r.s("access_token") ?: return null
        store(s.copy(access = access, until = Sys.nowMs() + ((r.l("expires_in") ?: 3600) - 120) * 1000))
        "Bearer $access"
    }
}
