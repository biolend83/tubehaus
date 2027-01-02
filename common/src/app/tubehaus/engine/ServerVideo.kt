package app.tubehaus.engine

import app.tubehaus.ui.L
import app.tubehaus.ui.tr
import kotlinx.serialization.json.JsonElement
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Videos through the connected TubeHaus server. With a server set in Settings the player's
 * streams come from it, not from YouTube on this device: the server asks YouTube from its own
 * address (WARP on the GitHub version) and passes the video through its Invidious, so a device
 * whose network YouTube wants a sign-in on (a VPN, a data-centre address) still plays.
 *
 * It reads the same /api/v1/videos the web player uses (and its cache), and points every
 * stream at the server's proxy, the one the web's DASH manifest uses too. The
 * server's password goes only to the server: [authFor] answers for its own addresses.
 */
object ServerVideo {
    private data class Connection(val base: String, val auth: String?, val extra: Map<String, String> = emptyMap())
    @Volatile private var connection = Connection("", null)
    private val base get() = connection.base

    val on get() = base.isNotEmpty()
    /** Settings → TubeHaus server → Play videos through the server; off, videos come from YouTube on this device (#206) */
    @Volatile var playVia = true
    /** the player's videos come from the server */
    val plays get() = on && playVia

    /** from Settings: the server's address and its login (empty when it has none) */
    @OptIn(ExperimentalEncodingApi::class)
    fun set(server: String, user: String, pass: String, token: String = "", extra: Map<String, String> = emptyMap()) {
        val auth = if (token.isNotEmpty()) "Bearer $token"
            else if (user.isNotEmpty()) "Basic " + Base64.encode("$user:$pass".encodeToByteArray()) else null
        connection = Connection(server.trim().trimEnd('/'), auth, extra)
    }

    /**
     * Settings → TubeHaus server → Extra headers: one "Name: value" a line, sent with every request
     * to the server (a proxy in front of it may want its own, as Cloudflare Access's service tokens).
     * Lines without a valid name are left out, and so are headers the connection itself sets.
     */
    fun parseHeaders(text: String): Map<String, String> = buildMap {
        for (line in text.lines()) {
            val i = line.indexOf(':')
            if (i <= 0) continue
            val name = line.substring(0, i).trim()
            val value = line.substring(i + 1).trim()
            if (name.isEmpty() || !name.all { it.isLetterOrDigit() && it.code < 128 || it in "-_.!#$%&'*+^`|~" }) continue
            if (value.any { it == '\r' || it == '\n' || it.code < 32 && it != '\t' }) continue
            if (name.lowercase() in setOf("host", "content-length", "transfer-encoding", "connection", "accept", "content-type", "range")) continue
            put(name, value)
        }
    }

    /** The extra headers for [url] when it is on this server (with the login, if any). */
    fun extraFor(url: String): Map<String, String> = extraFor(url) { it }

    internal fun extraFor(url: String, wireBase: (String) -> String?): Map<String, String> {
        val server = connection
        if (server.extra.isEmpty() || !owns(server.base, url, wireBase)) return emptyMap()
        return server.extra
    }

    /** The login for [url] when it is on this server. */
    fun authFor(url: String): String? = authFor(url) { it }

    /** An HTTP client supplies its wire spelling of the saved base. */
    internal fun authFor(url: String, wireBase: (String) -> String?): String? {
        val server = connection
        val login = server.auth ?: return null
        return login.takeIf { owns(server.base, url, wireBase) }
    }

    private fun owns(saved: String, url: String, wireBase: (String) -> String?): Boolean {
        if (saved.isEmpty()) return false
        val base = wireBase(saved)?.trimEnd('/') ?: return false
        if (url.length < base.length) return false
        if (url.length > base.length && url[base.length] != '/' && url[base.length] != '?') return false
        return url.startsWith(base) || scopeKey(url.take(base.length)) == scopeKey(base)
    }

    private val escapedByte = Regex("%[0-9a-fA-F]{2}")
    private fun scopeKey(prefix: String): String {
        val path = prefix.indexOfAny(charArrayOf('/', '?', '#'), startIndex = prefix.indexOf("://") + 3)
        if (path < 0) return prefix.lowercase()
        // Fold only the hex spelling of escapes. An encoded slash stays within its path segment.
        return prefix.substring(0, path).lowercase() + escapedByte.replace(prefix.substring(path)) { it.value.uppercase() }
    }

    private fun headers() = buildMap {
        putAll(connection.extra)
        put("Accept", "application/json")
        connection.auth?.let { put("Authorization", it) }
    }

    /** a phone between Wi-Fi and mobile data, or the server getting a fresh WARP address, can drop one
     *  request: a failed connection is tried twice more before "The server didn't answer" (#94) */
    private suspend fun fetchVideo(url: String): String {
        var last: Exception? = null
        for (wait in listOf(0L, 1500L, 3000L)) {
            if (wait > 0) kotlinx.coroutines.delay(wait)
            try {
                return Net.get(url, headers())
            } catch (e: HttpError) {
                // the server answered: 502/503/504 are its way to YouTube, worth another go; the rest aren't
                if (e.code !in 502..504) throw e
                last = e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // an HTTP client's own timeout can arrive as a cancellation of a job that isn't ours (#94):
                // a dropped request like any other, unless this open itself was cancelled
                if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) throw e
                last = e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("no answer")
    }

    /** the videos the server keeps (#126), read once a minute: id -> its file's name ("<id>.mp4" or "<id>.webm") */
    @Volatile private var kept: Map<String, String> = emptyMap()
    @Volatile private var keptAt = 0L
    @Volatile private var keptBase = ""

    private suspend fun keptFile(id: String): String? {
        val b = base
        if (b != keptBase || Sys.nowMs() - keptAt > 60_000) {
            keptBase = b
            keptAt = Sys.nowMs()
            kept = runCatching {
                parse(Net.get("$b/api/p/yt/saved", headers())).at("items").arr.mapNotNull { x ->
                    val k = x.at("id").str ?: return@mapNotNull null
                    k to (x.at("file").str ?: "$k.mp4")
                }.toMap()
            }.getOrDefault(emptyMap())
        }
        return kept[id]
    }

    /**
     * Keeps [v] on the server (#126): the server saves it once, picture and sound in one file (H.264 up to
     * [height] where it has it, else AV1, else VP9), and from then on every device plays that file. Waits until
     * it's done; the error is the reason to show.
     */
    suspend fun keep(v: Video, height: Int) {
        val b = base.ifEmpty { throw YtError("No server") }
        val s = streamFromServer(v.id)
        if (s.live) throw YtError("A live stream can't be kept")
        val fit = s.video.filter { it.height in 1..height }.ifEmpty { s.video }
        fun best(family: String) = fit.filter { it.codecs.startsWith(family) }
            .maxWithOrNull(compareBy<Format>({ it.height }, { it.fps }, { it.bitrate }))
        val pic = best("avc1") ?: best("av01") ?: best("vp") ?: throw YtError("No playable streams")
        val webm = pic.mime.endsWith("webm")
        val original = s.audio.filter { it.audioDefault }.ifEmpty { s.audio }
        val snd = original.filter { it.mime.endsWith(if (webm) "webm" else "mp4") }.maxByOrNull { it.bitrate }
            ?: throw YtError("No playable streams")
        val body = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(v.id))
            put("v", kotlinx.serialization.json.JsonPrimitive(pic.itag.toString()))
            put("a", kotlinx.serialization.json.JsonPrimitive(snd.itag.toString()))
            put("ext", kotlinx.serialization.json.JsonPrimitive(if (webm) "webm" else "mp4"))
            put("name", kotlinx.serialization.json.JsonPrimitive(shownTitle(null, v.title, s.title).ifEmpty { v.id }.take(120)))
            put("keep", kotlinx.serialization.json.JsonPrimitive(true))
            put("meta", kotlinx.serialization.json.buildJsonObject {
                put("title", kotlinx.serialization.json.JsonPrimitive(shownTitle(null, v.title, s.title)))
                put("author", kotlinx.serialization.json.JsonPrimitive(s.author))
                put("authorId", kotlinx.serialization.json.JsonPrimitive(s.channelId))
                put("len", kotlinx.serialization.json.JsonPrimitive(s.lengthSec))
                put("height", kotlinx.serialization.json.JsonPrimitive(pic.height))
            })
        }
        val job = try {
            parse(Net.post("$b/api/p/yt/dl", body.toString(), headers())).at("job").str ?: throw YtError("The server sent something unreadable")
        } catch (e: HttpError) {
            throw YtError(when (e.code) {
                507 -> "The server has no room for more kept videos"
                429 -> "The server is busy saving other videos. Try again when they finish"
                401, 403 -> "This server doesn't keep videos (or didn't accept the login)"
                else -> serverError(e.code)
            })
        }
        while (true) {
            kotlinx.coroutines.delay(2000)
            val st = runCatching { parse(Net.get("$b/api/p/yt/dl?job=$job", headers())) }.getOrNull() ?: continue
            when (st.at("status").str) {
                "done" -> { keptAt = 0L; st.at("warn").str?.let { throw YtError(it) }; return }
                "error" -> throw YtError(st.at("err").str ?: "The server couldn't save it")
            }
        }
    }

    /** a server-kept file's address: one file with picture and sound, the way a downloaded video plays */
    fun isKept(url: String?) = url != null && url.startsWith(base) && url.contains("/api/p/yt/saved/file?")

    suspend fun stream(id: String): Stream {
        val s = streamFromServer(id)
        // kept on the server (#126): that file, as long as the server still has it
        val f = (if (s.live) null else runCatching { keptFile(id) }.getOrNull()) ?: return s
        return s.copy(hls = "$base/api/p/yt/saved/file?id=$id", video = emptyList(), audio = emptyList(),
            client = if (f.endsWith(".webm")) "server-kept-webm" else "server-kept")
    }

    /** YouTube's refusal as the server passed it on; null when the answer is about the login (or says nothing) */
    internal fun refusal(code: Int, body: String): YtError? {
        if (code != 403) return null
        val why = runCatching { parse(body).at("error").str }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return YtError(why, if (why.contains("age", true) && why.contains("confirm", true) && !why.contains("bot", true)) YtError.Kind.AGE else YtError.Kind.LOGIN)
    }

    private suspend fun streamFromServer(id: String): Stream {
        val b = base.ifEmpty { throw YtError("No server") }
        val text = try {
            fetchVideo("$b/api/v1/videos/$id")
        } catch (e: HttpError) {
            // 403 with a reason is YouTube refusing the server (it wants that network signed in), not the login:
            // that sent people to look for a wrong password (Discord)
            refusal(e.code, e.body)?.let { throw it }
            throw YtError(serverError(e.code), if (e.code == 404) YtError.Kind.UNAVAILABLE else YtError.Kind.NETWORK)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) throw e
            throw YtError("The server didn't answer", YtError.Kind.NETWORK)
        } catch (e: Exception) {
            throw YtError("The server didn't answer", YtError.Kind.NETWORK)
        }
        val d = runCatching { parse(text) }.getOrNull() ?: throw YtError("The server sent something unreadable", YtError.Kind.NETWORK)
        d.at("error").str?.let { throw YtError(it, YtError.Kind.UNAVAILABLE) }
        val live = d.at("liveNow").bool
        val hls = d.at("hlsUrl").str?.let { local(b, it) }
        val formats = d.at("adaptiveFormats").arr.mapNotNull { format(b, it) }.filter { !it.drc }
        if (formats.isEmpty() && hls == null) throw YtError("No playable streams", YtError.Kind.UNAVAILABLE)
        // an ended live stream YouTube hasn't finished processing: its formats are live segments without an index,
        // which the DASH manifest drops, and the server has no playlist for it; this device plays its HLS (#454)
        if (d.at("isPostLiveDvr").bool && hls == null && formats.none { it.indexRange != null })
            throw YtError("No playable streams", YtError.Kind.UNAVAILABLE)
        val expire = formats.firstNotNullOfOrNull { Regex("[?&]expire=(\\d+)").find(it.url)?.groupValues?.get(1)?.toLongOrNull() }
        return Stream(
            id = id,
            title = d.at("title").str ?: "",
            author = d.at("author").str ?: "",
            channelId = d.at("authorId").str ?: "",
            lengthSec = d.at("lengthSeconds").int ?: 0,
            views = d.at("viewCount").long ?: 0,
            description = d.at("description").str ?: "",
            keywords = d.at("keywords").arr.mapNotNull { it.str },
            live = live,
            hls = hls,
            video = formats.filter { it.isVideo },
            audio = originalFirst(formats.filter { !it.isVideo }),
            captions = d.at("captions").arr.mapNotNull { c ->
                val url = c.at("url").str ?: return@mapNotNull null
                val label = c.at("label").str ?: ""
                Caption(c.at("language_code").str ?: c.at("languageCode").str ?: "", label, captions(b, url), label.contains("auto-generated", true))
            },
            expiresAt = expire ?: (Sys.nowMs() / 1000 + 18000),
            client = "server",
            latency = latencyClass(d.at("latencyClass").str),
            loudnessDb = d.at("loudnessDb").str?.toDoubleOrNull()?.toFloat(),
            music = Music.serverMusic(d.at("music")),
        )
    }

    /**
     * For Apple's player, which plays HLS only: the stream with the server's HLS list of it
     * (/api/p/hls, made from the same MP4 streams). A server without that list (older than
     * the app) counts as failing, so the video comes from the device instead.
     */
    suspend fun streamHls(id: String): Stream {
        val s = stream(id)
        if (s.live || s.client == "server-kept") return s
        if (s.client == "server-kept-webm") return streamHlsOf(id, streamFromServer(id))
        return streamHlsOf(id, s)
    }

    private suspend fun streamHlsOf(id: String, s: Stream): Stream {
        val b = base
        val url = "$b/api/p/hls/$id.m3u8"
        val ok = runCatching { Net.get(url, headers()).startsWith("#EXTM3U") }.getOrDefault(false)
        if (!ok) throw YtError("The server has no HLS for this video", YtError.Kind.NETWORK)
        return s.copy(hls = url)
    }

    /** the request headers Apple's player sends for [url]: the server's login on its own addresses */
    fun headersFor(url: String): Map<String, String>? =
        (extraFor(url) + (authFor(url)?.let { mapOf("Authorization" to it) } ?: emptyMap())).ifEmpty { null }

    private fun serverError(code: Int) = when (code) {
        401, 403 -> "The server didn't accept the login (Settings → Server)"
        429 -> "The server says too many requests. Try again in a little while"
        503 -> "The server is busy right now. Try again in a few minutes"
        404 -> "This video is unavailable"
        else -> "The server answered HTTP $code"
    }

    /**
     * A caption track from the companion, which fetches it through WARP; Invidious' own
     * /api/v1/captions asks YouTube from the server's address and comes back empty.
     */
    private fun captions(b: String, url: String): String {
        val path = url.replace(Regex("^https?://[^/]+"), "")
        return b + if (path.startsWith("/api/v1/captions/")) "/companion$path" else path
    }

    /**
     * The address of [c] for the player when it is one of the server's, else null. The
     * companion doesn't translate, so a translation comes from the server's own
     * (/api/p/sub, the one the web uses).
     */
    fun captionUrl(c: Caption, to: String?): String? {
        val b = base
        if (b.isEmpty() || !c.url.startsWith("$b/")) return null
        val lang = to?.takeIf { it != c.lang.substringBefore('-') } ?: return c.url
        val id = Regex("/captions/([A-Za-z0-9_-]{11})").find(c.url)?.groupValues?.get(1) ?: return c.url
        return "$b/api/p/sub/$id.vtt?tl=$lang"
    }

    /** a path on the server ("/api/...", or a full address of the server's own) as an address the app can open */
    private fun local(b: String, url: String) = b + url.replace(Regex("^https?://[^/]+"), "")

    /**
     * YouTube's address of a stream turned into the server's proxy for it, the link the web's
     * DASH manifest has: /companion/videoplayback?<the same query>&host=<YouTube's host>. The
     * companion fetches it through WARP, the address YouTube gave the stream to (a stream is
     * locked to the address that asked for it).
     */
    private fun proxied(b: String, url: String): String {
        if (url.startsWith("/")) return b + url
        val host = url.substringAfter("://").substringBefore('/')
        if (!host.endsWith(".googlevideo.com")) return local(b, url)
        val query = url.substringAfter('?', "")
        return "$b/companion/videoplayback?$query&host=$host"
    }

    private fun range(s: String?): LongRange? {
        val (a, z) = s?.split('-')?.takeIf { it.size == 2 } ?: return null
        return (a.toLongOrNull() ?: return null)..(z.toLongOrNull() ?: return null)
    }

    /** the stream URL's xtags ("acont=original:lang=en-US", percent-encoded) as a map */
    private fun xtags(url: String): Map<String, String> =
        url.substringAfter("xtags=", "").substringBefore('&').replace("%3D", "=", true).replace("%3A", ":", true)
            .split(':').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()

    private fun format(b: String, f: JsonElement): Format? {
        val url = f.at("url").str ?: return null
        val type = f.at("type").str ?: return null
        val mime = type.substringBefore(';').trim()
        val size = f.at("size").str?.split('x')
        // Invidious leaves out which language an audio stream is, so a dubbed video's 30-odd tracks
        // came as one and the player picked any of them: the language is in the stream URL too
        val tags = if (mime.startsWith("audio")) xtags(url) else emptyMap()
        val lang = tags["lang"]
        val original = tags["acont"] == "original"
        return Format(
            itag = f.at("itag").int ?: 0,
            url = proxied(b, url),
            mime = mime,
            codecs = type.substringAfter("codecs=\"", "").substringBefore('"'),
            width = size?.getOrNull(0)?.toIntOrNull() ?: 0,
            height = size?.getOrNull(1)?.toIntOrNull() ?: 0,
            fps = f.at("fps").int ?: 0,
            bitrate = f.at("bitrate").int ?: 0,
            contentLength = f.at("clen").long ?: 0,
            initRange = range(f.at("init").str),
            indexRange = range(f.at("index").str),
            qualityLabel = f.at("qualityLabel").str ?: "",
            sampleRate = f.at("audioSampleRate").int ?: 0,
            channels = f.at("audioChannels").int ?: 2,
            audioTrack = f.at("audioTrack.id").str ?: lang?.let { "$it.${if (original) 4 else 3}" },
            audioTrackName = f.at("audioTrack.displayName").str
                ?: lang?.let { Sys.languageName(it, L.lang) + if (original) " " + tr("(original)") else "" },
            audioDefault = f.at("audioTrack.isDefault").str?.let { it == "true" } ?: true,
            drc = "drc" in tags || "vb" in tags,
        )
    }
}
