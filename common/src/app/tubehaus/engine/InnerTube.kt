package app.tubehaus.engine

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * InnerTube is the JSON API YouTube's own apps talk to. Each request names a "client"
 * (the web site, a TV, the Vision Pro app...) and YouTube answers in that client's format.
 *
 * - Lists (search, related videos, channels, playlists, comments) come from the WEB client.
 * - Video streams come from clients whose player response carries plain, ready-to-play URLs
 *   with no PO token and no JavaScript challenge: VISIONOS first (whole video), ANDROID_VR as
 *   a last resort (YouTube cuts its streams off about a minute in).
 *   (Checked October 2026. Client versions drift; when YouTube stops answering one, the
 *   versions here are the first thing to update.)
 *
 * Every request carries a visitor identity ("visitorData", what a browser keeps in a cookie).
 * Without one YouTube answers most player requests with "Sign in to confirm you're not a bot",
 * even from a home connection. Its bot wall is tied to the visitor, so when every client is
 * walled the identity is replaced once and the request retried.
 */
data class Client(
    val name: String,
    val version: String,
    val id: Int,
    val userAgent: String,
    val extra: Map<String, Any> = emptyMap(),
    /** the site it belongs to: YouTube Music answers on its own (music.youtube.com) */
    val host: String = "www.youtube.com",
)

/**
 * What Chrome and YouTube's web site send today (checked December 2026): one set, as they change together.
 * clients.json's "web" part replaces it without a new release ([Remote]).
 */
object Web {
    @Volatile var chrome = "160"
    @Volatile var year = "2026"
    @Volatile var version = "2.20261210.10.00"
    @Volatile var pageCl = "1041723927"
    @Volatile var pageLabel = "youtube.desktop.web_20261210_10_RC00"
    val ua: String get() = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome.0.0.0 Safari/537.36"
    fun isChrome(c: Client) = c.userAgent.contains("Chrome/")
}

object Clients {
    @Volatile var WEB = Client("WEB", Web.version, 1, Web.ua)
    val VISIONOS = Client(
        "VISIONOS", "1.02", 101,
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        mapOf("deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471"),
    )
    val ANDROID_VR = Client(
        "ANDROID_VR", "1.65.10", 28,
        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        mapOf("deviceMake" to "Oculus", "deviceModel" to "Quest 3", "androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12L"),
    )
    /**
     * YouTube Studio's iPhone app: plain links like [VISIONOS], H.264 and AAC only (up to 1080p), whole videos.
     * After VISIONOS when it can't play a video, before ANDROID_VR (cut off a minute in). Added in yt-dlp 2026-11
     */
    val IOS_PRODUCER = Client(
        "IOS_PRODUCER", "0.147.945", 92,
        "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone", "osVersion" to "18.3.2.22D82"),
    )
    /** YouTube Music's web site: albums and artists (its songs and charts are Premium-only in some countries) */
    @Volatile var MUSIC = Client(
        "WEB_REMIX", "1.20261104.00.00", 67,
        Web.ua,
        host = "music.youtube.com",
    )
    /**
     * YouTube Music's Android app: the only client its lyrics come with times for (the web site gets
     * the same lyrics as plain text). Asked for lyrics only, never for a video. No sign-in: lyrics
     * come to signed-out requests in the countries where YouTube Music is free (not from Korea)
     */
    val MUSIC_ANDROID = Client(
        "ANDROID_MUSIC", "7.21.50", 21,
        "com.google.android.apps.youtube.music/7.21.50 (Linux; U; Android 14) gzip",
        mapOf("osName" to "Android", "osVersion" to "14", "androidSdkVersion" to 34),
        host = "music.youtube.com",
    )
    /**
     * A Samsung TV's YouTube: its links come locked (signature and n, solved by [Cipher]), but it
     * still serves what the others call "not available" (videos made for kids, some labels)
     */
    val TV = Client(
        "TVHTML5", "5.20260707", 7,
        "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
        mapOf("osName" to "Tizen", "osVersion" to "2.4.0", "deviceMake" to "Samsung", "deviceModel" to "UKS9800"),
    )
    /**
     * YouTube Kids for Android: it serves only what YouTube Kids allows, but those with plain links
     * (no signature to solve, no start ad to wait out), up to 2160p. The first try for what the others
     * call "not available" (videos made for kids), before [TV]; the only one where there is no solver
     */
    val KIDS = Client(
        "ANDROID_KIDS", "7.36.1", 18,
        "com.google.android.apps.youtube.kids/7.36.1 (Linux; U; Android 11) gzip",
        mapOf("androidSdkVersion" to 30, "osName" to "Android", "osVersion" to "11"),
    )
    /** YouTube's web player through [Sabr]: never called on InnerTube from here, the name marks streams it played */
    val WEB_SABR = Client("WEB_SABR", "2.20261119.01.00", 1, "")
    /** in the order the player tries them; replaced by the list on GitHub when there is a newer one (Remote) */
    @Volatile var PLAYERS = listOf(VISIONOS, IOS_PRODUCER)

    /**
     * The app a video link was made for (its c= part) as that app's User-Agent: the video servers are asked as that
     * app would ask them, as yt-dlp and NewPipe do. Null for anything else (the web player's links, other sites).
     */
    fun mediaAgent(url: String): String? {
        if (!url.contains(".googlevideo.com/")) return null
        val c = Regex("[?&]c=([A-Z_0-9]+)").find(url)?.groupValues?.get(1) ?: return null
        return (PLAYERS + listOf(VISIONOS, IOS_PRODUCER, KIDS, TV, MUSIC_ANDROID)).firstOrNull { it.name == c }?.userAgent?.ifEmpty { null }
    }
}

object InnerTube {
    /** interface language and content region of the requests; set from the app settings */
    @Volatile var hl = "en"
    @Volatile var gl = "US"
    /** the device's time zone ("Asia/Seoul") and its offset from UTC in minutes, sent like the web site does */
    @Volatile var timeZone = "UTC"
    @Volatile var utcOffset = 0

    /** the content regions YouTube serves (its Location menu); any other gl, e.g. MM, gets empty pages */
    val REGIONS = ("AE AM AR AT AU AZ BA BD BE BG BH BO BR BY CA CH CL CO CR CY CZ DE DK DO DZ EC EE EG ES FI FR GB GE GH GR GT " +
        "HK HN HR HU ID IE IL IN IQ IS IT JM JO JP KE KH KR KW KZ LA LB LI LK LT LU LV LY MA MD ME MK MT MX MY NG NI NL NO NP NZ " +
        "OM PA PE PG PH PK PL PR PT PY QA RO RS RU SA SE SG SI SK SN SV TH TN TR TW TZ UA UG US UY VE VN YE ZA ZW").split(" ").toSet()

    /** a region YouTube serves: the code itself, or US for one it doesn't */
    fun region(code: String): String = code.uppercase().let { if (it in REGIONS) it else "US" }

    /** where the visitor identity is kept between starts; set by the app */
    @Volatile var identityFile: okio.Path? = null
    @Volatile private var visitorData: String? = null
    @Volatile private var visitorGl = ""
    private val visitorLock = Mutex()
    private val rerolls = ArrayList<Long>()
    private const val VISITOR_MAX_AGE = 7 * 86400L
    private const val REROLL_LIMIT = 2
    private const val REROLL_WINDOW = 6 * 3600L

    private fun now() = Sys.nowMs() / 1000

    @Volatile private var visitorUntil = 0L

    /**
     * How long an identity is used: a week; a short one (the bare visitor_id call's, when the home page failed) an
     * hour, then the home page again — on 2026-12-13 such a one sat in one of YouTube's trials that cut token-free
     * streams off a megabyte in.
     */
    private fun keep(v: String) = if (v.length >= 200) VISITOR_MAX_AGE else SHORT_MAX_AGE
    private const val SHORT_MAX_AGE = 3600L

    /** The visitor identity in use: the saved one while it is young enough (see [keep]), else a new one. */
    suspend fun visitor(): String? {
        // the identity carries the region it was made in (#438): another region set, another identity
        visitorData?.takeIf { visitorGl == gl && now() < visitorUntil }?.let { return it }
        return visitorLock.withLock {
            val v = visitorData
            if (v != null && visitorGl == gl) {
                if (now() < visitorUntil) return@withLock v
                // its time is up (a short one): the home page again; kept when that fails, asked again in 10 minutes
                val nv = pageVisitor()
                if (nv != null) { visitorData = nv; visitorUntil = now() + keep(nv); return@withLock nv }
                visitorUntil = now() + 600
                return@withLock v
            }
            val saved = restore()
            (saved?.first ?: fetchVisitor())?.also {
                visitorData = it; visitorGl = gl
                visitorUntil = (saved?.second ?: now()) + keep(it)
            }
        }
    }

    /** the saved identity and when it was made, while it is young enough */
    private fun restore(): Pair<String, Long>? = try {
        val o = identityFile?.readTextOrNull()?.let(::parse)
        val v = o.at("visitorData").str
        val at = o.at("at").long ?: 0
        // one saved before the region was kept with it counts as made here
        val made = o.at("gl").str ?: gl
        v?.takeIf { it.isNotBlank() && now() - at in 0 until keep(it) && made == gl }?.let { it to at }
    } catch (e: Exception) { null }

    private fun save(v: String) {
        val f = identityFile ?: return
        runCatching {
            f.writeText(buildJsonObject { put("visitorData", v); put("at", now()); put("gl", gl) }.toString())
        }
    }

    /**
     * A new identity, from YouTube's home page as a browser gets it: that one carries a signed part (some 450
     * characters in all) the bare visitor_id call leaves out (under 50). The call stays as the fallback.
     */
    private suspend fun fetchVisitor(): String? = pageVisitor() ?: apiVisitor()

    private suspend fun pageVisitor(): String? = try {
        val html = Net.get("https://www.youtube.com/?hl=$hl&gl=$gl&persist_gl=1&persist_hl=1",
            mapOf("User-Agent" to Web.ua, "Accept-Language" to hl, "X-Browser-Channel" to "stable", "X-Browser-Year" to Web.year))
        Regex(""""VISITOR_DATA":"([^"]{20,})"""").find(html)?.groupValues?.get(1)?.also(::save)
    } catch (e: Exception) { null }

    private suspend fun apiVisitor(): String? = try {
        val body = buildJsonObject { put("context", context(Clients.WEB, null)) }
        val d = parse(Net.post("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false", body.toString(), headers(Clients.WEB, null)))
        d.at("responseContext.visitorData").str?.takeIf { it.isNotBlank() }?.also(::save)
    } catch (e: Exception) { null }

    /** Replaces a walled visitor identity. At most twice in six hours, so a walled network can't loop. */
    suspend fun reroll(): Boolean = visitorLock.withLock {
        val t = now()
        rerolls.removeAll { t - it >= REROLL_WINDOW }
        if (rerolls.size >= REROLL_LIMIT) return@withLock false
        val fresh = fetchVisitor() ?: return@withLock false
        rerolls += t
        visitorData = fresh; visitorGl = gl; visitorUntil = t + keep(fresh)
        true
    }

    private fun headers(c: Client, visitor: String?, lang: String = hl) = buildMap {
        put("User-Agent", c.userAgent)
        put("X-YouTube-Client-Name", c.id.toString())
        put("X-YouTube-Client-Version", c.version)
        put("X-Goog-Api-Format-Version", "1")
        put("Origin", "https://${c.host}")
        put("Referer", "https://${c.host}/")
        put("Accept-Language", lang)
        if (visitor != null) put("X-Goog-Visitor-Id", visitor)
        if (Web.isChrome(c)) {
            put("X-Browser-Channel", "stable"); put("X-Browser-Year", Web.year)
            put("X-YouTube-Device", "cbr=Chrome&cbrver=${Web.chrome}.0.0.0&ceng=WebKit&cengver=537.36&cos=Windows&cosver=10.0&cplatform=DESKTOP")
            put("X-YouTube-Time-Zone", timeZone); put("X-YouTube-Utc-Offset", utcOffset.toString())
        }
        if (c.name == "WEB") { put("X-YouTube-Page-Cl", Web.pageCl); put("X-YouTube-Page-Label", Web.pageLabel) }
    }

    private fun context(c: Client, visitor: String?, lang: String = hl): JsonObject = buildJsonObject {
        put("client", buildJsonObject {
            put("clientName", c.name)
            put("clientVersion", c.version)
            put("hl", lang)
            put("gl", gl)
            put("userAgent", c.userAgent)
            if (visitor != null) put("visitorData", visitor)
            for ((k, v) in c.extra) when (v) {
                is Int -> put(k, v)
                else -> put(k, v.toString())
            }
        })
    }

    private fun payload(body: Map<String, Any?>, client: Client, visitor: String?, lang: String = hl) = buildJsonObject {
        put("context", context(client, visitor, lang))
        for ((k, v) in body) when (v) {
            null -> {}
            is JsonElement -> put(k, v)
            is Boolean -> put(k, v)
            is Number -> put(k, v)
            else -> put(k, JsonPrimitive(v.toString()))
        }
    }

    /** the body and headers [call] would send, for a request carried another way (the fast start) */
    suspend fun prepared(body: Map<String, Any?>, client: Client): Pair<String, Map<String, String>> {
        val visitor = visitor()
        return payload(body, client, visitor).toString() to headers(client, visitor)
    }

    /** [lang]: the language YouTube answers in, the app's own unless a caller must read the words itself */
    suspend fun call(endpoint: String, body: Map<String, Any?>, client: Client = Clients.WEB, lang: String = hl): JsonElement {
        val visitor = visitor()
        val payload = payload(body, client, visitor, lang)
        // signed in the TV way: only the TV client carries the account
        val headers = headers(client, visitor, lang).let { h -> if (client === Clients.TV) TvAccount.bearer()?.let { h + ("Authorization" to it) } ?: h else h }
        // an answer now and then arrives cut off (unreadable JSON): asked once more, then an error the callers
        // handle (the player tries its next client) instead of the parser's message on the screen
        for (attempt in 0..1) {
            val text = try {
                Backoff.retry { Net.post("https://${client.host}/youtubei/v1/$endpoint?prettyPrint=false", payload.toString(), headers) }
            } catch (e: HttpError) {
                throw YtError("YouTube answered ${e.code}", YtError.Kind.NETWORK)
            } catch (e: okio.IOException) {
                throw YtError("No connection to YouTube", YtError.Kind.NETWORK)
            }
            // YouTube's answers run to hundreds of kilobytes: read them off the main thread, or a slow TV box
            // freezes on every page (and Android closes the app as not responding)
            try {
                return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { parse(text) }
            } catch (e: kotlinx.serialization.SerializationException) {
                if (attempt == 1) throw YtError("YouTube's answer arrived cut off", YtError.Kind.OTHER)
            }
        }
        throw YtError("YouTube's answer arrived cut off", YtError.Kind.OTHER)
    }
}
