package app.tubehaus.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * YouTube's fast start ("ONESIE", what its TV apps use): one POST to the video server carries the player
 * request, sealed with a key from the TV page, and the answer brings the player response together with the
 * start of one video and one audio format. The player then opens with those bytes already here, instead of
 * asking for the player response and then for the first pieces.
 *
 * Only the VISIONOS client answers this way without a token. Any failure (no config, a refusal, a cut answer)
 * returns null and the usual request goes ahead, so this can only make a start faster, never break one.
 */
object Onesie {
    /** the video and audio formats to bring along (YouTube's itags): what the player starts with */
    @Volatile var videoItag = 243
    @Volatile var audioItag = 251

    /** the TV page's key and the nearest video server, fetched ahead (a few seconds after start) so the first video doesn't wait */
    fun prewarm() { runCatching { hotConfig(); edgeHost() } }

    /** Settings → Playback: on by default */
    @Volatile var enabled = true

    private const val COBALT = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
    private const val PLAYER = "https://youtubei.googleapis.com/youtubei/v1/player?key=AIzaSyDCU8hByM-4DrUqRUYnGn-3llEO78bcxq8"

    private class Hot(val key: ByteArray, val encKey: ByteArray, val ustreamer: ByteArray, val base: String, val at: Long)
    @Volatile private var hot: Hot? = null
    @Volatile private var edge: String? = null
    @Volatile private var edgeAt = 0L
    /** after a failure: not asked again for a while (a network that refuses it would only slow every start) */
    @Volatile private var coolUntil = 0L
    /** why the last fast start didn't happen, for the engine check */
    @Volatile var lastError: String? = null

    /** bytes that came with an answer, by format address (as the player will ask for it) */
    private class Piece(val start: Long, val bytes: ByteArray)
    private val pieces = ConcurrentHashMap<String, List<Piece>>()
    private val order = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private val rnd = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    /** the player response for [id] through the video server, its first media kept for [serve]; null when it can't */
    suspend fun player(id: String, payload: String, headers: Map<String, String>): JsonElement? {
        if (!enabled || Sys.nowMs() < coolUntil) return null
        return try {
            withContext(Dispatchers.IO) { ask(id, payload, headers) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            lastError = e.toString()
            coolUntil = Sys.nowMs() + 10 * 60_000L
            null
        }
    }

    private fun hotConfig(): Hot {
        hot?.takeIf { Sys.nowMs() - it.at < 6 * 3_600_000L }?.let { return it }
        val text = get("https://www.youtube.com/tv_config?action_get_config=true&client=lb4&theme=cl", COBALT)
        val j = json.parseToJsonElement(text.substring(text.indexOf('{')))
        val h = j.at("webPlayerContextConfig.WEB_PLAYER_CONTEXT_CONFIG_ID_LIVING_ROOM_WATCH.onesieHotConfig")
        fun b64(k: String) = java.util.Base64.getDecoder().decode(h.at(k).str ?: error("no $k"))
        return Hot(b64("clientKey"), b64("encryptedClientKey"), b64("onesieUstreamerConfig"), h.at("baseUrl").str ?: error("no baseUrl"), Sys.nowMs())
            .also { hot = it }
    }

    private fun edgeHost(): String {
        edge?.takeIf { Sys.nowMs() - edgeAt < 30 * 60_000L }?.let { return it }
        val r = get("https://redirector.googlevideo.com/initplayback?source=youtube&itag=0&pvi=0&pai=0&owc=yes&cmo:sensitive_content=yes&alr=yes&id=${rnd.nextInt(100_000)}", null)
        val e = r.trim().substringBefore("/initplayback")
        require(e.startsWith("https://")) { "no edge" }
        edge = e; edgeAt = Sys.nowMs()
        return e
    }

    private fun get(url: String, ua: String?): String {
        val b = Request.Builder().url(url)
        if (ua != null) b.header("User-Agent", ua)
        Net.client.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            return r.body.string()
        }
    }

    private fun ask(id: String, payload: String, headers: Map<String, String>): JsonElement? {
        val h = hotConfig()
        val inner = Proto().apply {
            str(1, PLAYER)
            // the headers the TV apps send with it (the page's Origin and the like are refused)
            val keep = setOf("user-agent", "x-youtube-client-name", "x-youtube-client-version", "x-goog-visitor-id")
            for ((k, v) in headers.filterKeys { it.lowercase() in keep } + ("Content-Type" to "application/json")) msg(2, Proto().str(1, k).str(2, v))
            str(3, payload)
            bool(4, true)
            bool(6, true)
        }.bytes()
        val iv = ByteArray(16).also { rnd.nextBytes(it) }
        val enc = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(h.key.copyOfRange(0, 16), "AES"), IvParameterSpec(iv)); doFinal(inner)
        }
        val mac = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(h.key.copyOfRange(16, 32), "HmacSHA256")); doFinal(enc + iv) }
        val body = Proto().apply {
            msg(3, Proto().bytes(2, enc).bytes(5, h.encKey).bytes(6, iv).bytes(7, mac).bool(10, true).bool(14, true))
            bytes(4, h.ustreamer)
            msg(10, Proto().msg(1, Proto().int(16, Clients.VISIONOS.id.toLong()).str(17, Clients.VISIONOS.version)))
        }.bytes()
        val hex = java.util.Base64.getUrlDecoder().decode(id).joinToString("") { "%02x".format(it) }
        // the formats whose start should come along: the player's usual first picks
        val url = edgeHost() + h.base + "&id=$hex&cmo:sensitive_content=yes&opr=1&osts=0&por=1&rn=0" +
            (if (videoItag > 0) "&pvi=$videoItag" else "") + (if (audioItag > 0) "&pai=$audioItag" else "")
        val raw = Net.client.newCall(
            Request.Builder().url(url).header("Referer", "https://www.youtube.com/")
                .post(body.toRequestBody("application/octet-stream".toMediaType())).build()
        ).execute().use { r -> if (!r.isSuccessful) error("HTTP ${r.code}"); r.body.bytes() }

        // the answer: UMP parts. ONESIE_HEADER (10) then ONESIE_DATA (11) for the player response;
        // MEDIA_HEADER (20) / MEDIA (21) for the bytes of the formats it chose
        var lastType = -1
        var compressed = false
        var player: ByteArray? = null
        class Track(val itag: Int, val start: Long, val out: ByteArrayOutputStream = ByteArrayOutputStream())
        val tracks = HashMap<Int, Track>()
        val got = ArrayList<Track>()
        val u = Ump(raw)
        while (true) {
            val (type, data) = u.next() ?: break
            when (type) {
                10 -> {
                    val f = ProtoRead(data).all()
                    lastType = (f[1]?.firstOrNull() as? Long)?.toInt() ?: 0
                    compressed = (f[4]?.firstOrNull() as? ByteArray)?.let { cp -> (ProtoRead(cp).all()[6]?.firstOrNull() as? Long) == 1L } == true
                }
                11 -> { if (lastType == 0 && player == null) player = if (compressed) gunzip(data) else data; lastType = -1 }
                20 -> {
                    val f = ProtoRead(data).all()
                    val hid = (f[1]?.firstOrNull() as? Long)?.toInt() ?: 0
                    val itag = (f[3]?.firstOrNull() as? Long)?.toInt() ?: continue
                    val start = (f[6]?.firstOrNull() as? Long) ?: 0L
                    tracks[hid] = Track(itag, start).also { got += it }
                }
                21 -> if (data.isNotEmpty()) tracks[data[0].toInt() and 0xff]?.out?.write(data, 1, data.size - 1)
            }
        }
        val pr = player ?: error("no player response in ${raw.size} bytes")
        // OnesieInnertubeResponse: 2 http status, 4 body (the player response JSON)
        val resp = ProtoRead(pr).all()
        val status = (resp[2]?.firstOrNull() as? Long) ?: 200L
        if (status != 200L) error("inner HTTP $status")
        val text = (resp[4]?.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8) ?: error("no body")
        val d = json.parseToJsonElement(text)
        // the formats' own addresses, so the player's later requests find these bytes
        val formats = d.at("streamingData.adaptiveFormats").arr
        for (t in got) {
            val bytes = t.out.toByteArray()
            if (bytes.isEmpty()) continue
            val addr = formats.firstOrNull { it.at("itag").long?.toInt() == t.itag }?.at("url").str ?: continue
            // the start and the first piece come one after the other: joined, a range across both is answered too
            val list = ArrayList<Piece>()
            for (p in ((pieces[addr] ?: emptyList()) + Piece(t.start, bytes)).sortedBy { it.start }) {
                val last = list.lastOrNull()
                if (last != null && last.start + last.bytes.size == p.start) list[list.size - 1] = Piece(last.start, last.bytes + p.bytes)
                else list += p
            }
            if (pieces.put(addr, list) == null) order += addr
        }
        while (order.size > 24) order.poll()?.let { pieces.remove(it) }
        return d
    }

    private fun gunzip(b: ByteArray) = java.util.zip.GZIPInputStream(b.inputStream()).readBytes()

    /**
     * For the app's HTTP client: a range of a format that came with the fast start, answered from memory.
     * Only a range wholly inside what came; anything else goes to the network as usual.
     */
    /** whether some of [url] is kept here (the player's network must ask through [serve] then) */
    fun holds(url: String) = pieces.containsKey(url)

    fun serve(req: Request): Response? {
        if (pieces.isEmpty() || req.method != "GET") return null
        val url = req.url.toString()
        val list = pieces[url] ?: return null
        val range = req.header("Range") ?: return null
        val m = Regex("bytes=(\\d+)-(\\d*)").find(range) ?: return null
        val from = m.groupValues[1].toLong()
        val to = m.groupValues[2].toLongOrNull() ?: return null
        for (p in list) {
            if (from >= p.start && to < p.start + p.bytes.size) {
                val part = p.bytes.copyOfRange((from - p.start).toInt(), (to - p.start + 1).toInt())
                return Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
                    .header("Content-Range", "bytes $from-$to/*").header("Content-Length", part.size.toString())
                    .body(part.toResponseBody("application/octet-stream".toMediaType())).build()
            }
        }
        return null
    }

    /** UMP: a part is a type and a size (each in UMP's own variable-length form), then the bytes */
    private class Ump(val b: ByteArray) {
        var i = 0
        private fun v(): Long? {
            if (i >= b.size) return null
            val f = b[i].toInt() and 0xff
            val n = when { f < 0x80 -> 1; f < 0xc0 -> 2; f < 0xe0 -> 3; f < 0xf0 -> 4; else -> 5 }
            if (i + n > b.size) return null
            fun at(k: Int) = (b[i + k].toLong() and 0xff)
            val r = when (n) {
                1 -> f.toLong()
                2 -> (f and 0x3f).toLong() + at(1) * 64
                3 -> (f and 0x1f).toLong() + (at(1) + at(2) * 256) * 32
                4 -> (f and 0x0f).toLong() + (at(1) + at(2) * 256 + at(3) * 65536) * 16
                else -> at(1) + at(2) * 256 + at(3) * 65536 + at(4) * 16777216
            }
            i += n
            return r
        }
        fun next(): Pair<Int, ByteArray>? {
            val t = v() ?: return null
            val s = v() ?: return null
            if (i + s > b.size) return null
            val d = b.copyOfRange(i, (i + s).toInt())
            i += s.toInt()
            return t.toInt() to d
        }
    }

    /** a small protobuf writer: the few fields asked for here */
    private class Proto {
        private val o = ByteArrayOutputStream()
        private fun vint(x: Long) { var v = x; while (v and 0x7fL.inv() != 0L) { o.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }; o.write(v.toInt()) }
        private fun key(f: Int, w: Int) = vint(((f shl 3) or w).toLong())
        fun int(f: Int, x: Long) = apply { key(f, 0); vint(x) }
        fun bool(f: Int, x: Boolean) = int(f, if (x) 1 else 0)
        fun bytes(f: Int, b: ByteArray) = apply { key(f, 2); vint(b.size.toLong()); o.write(b) }
        fun str(f: Int, s: String) = bytes(f, s.toByteArray(Charsets.UTF_8))
        fun msg(f: Int, p: Proto) = bytes(f, p.bytes())
        fun bytes(): ByteArray = o.toByteArray()
    }

    /** a small protobuf reader: every field as numbers (varints) or bytes, by field number */
    private class ProtoRead(val b: ByteArray) {
        var i = 0
        private fun vint(): Long { var r = 0L; var sh = 0; while (true) { val x = b[i++].toLong() and 0xff; r = r or ((x and 0x7f) shl sh); if (x < 0x80) return r; sh += 7 } }
        fun all(): Map<Int, List<Any>> {
            val out = HashMap<Int, MutableList<Any>>()
            try {
                while (i < b.size) {
                    val k = vint(); val f = (k ushr 3).toInt()
                    val v: Any = when ((k and 7).toInt()) {
                        0 -> vint()
                        1 -> { i += 8; 0L }
                        2 -> { val n = vint().toInt(); b.copyOfRange(i, i + n).also { i += n } }
                        5 -> { i += 4; 0L }
                        else -> return out
                    }
                    out.getOrPut(f) { ArrayList() } += v
                }
            } catch (_: IndexOutOfBoundsException) {}
            return out
        }
    }
}
