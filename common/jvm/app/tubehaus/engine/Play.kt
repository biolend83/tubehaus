package app.tubehaus.engine

import app.tubehaus.ui.Quiet
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlin.concurrent.Volatile

/**
 * The way to a video's streams: the connected TubeHaus server or this device; on this device the token-free
 * clients asked side by side (the fast start first), then YouTube Kids, the web player's SABR and the TV client.
 * [YouTube] hands its player calls here.
 */
internal object Play {
    /**
     * The streams of one video: through the connected TubeHaus server when there is one
     * (see [ServerVideo]), and from this device when there isn't or the server can't.
     */
    /**
     * The way to play videos picked in the player (Settings → Playback method): "" the usual order, else one of
     * [methods]. A picked one is asked straight from this device, nothing else tried, so a video it can't play says so.
     */
    @Volatile var force: String = ""

    /** the ways this device can play a video, for the player's menu */
    val methods: List<String> get() = listOfNotNull("VISIONOS", "IOS_PRODUCER", "KIDS",
        if (Sabr.available) "SABR" else null, if (Cipher.available) "TV" else null,
        if (ServerVideo.on) "SERVER" else null)

    suspend fun stream(id: String): Stream {
        // YouTube cut this video's plain streams off a while ago (no token, past the start): SABR straight away
        if (force == "" && !ServerVideo.plays && Sabr.available && isCut(id)) {
            try { return sabr(id) } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
        return streamAny(id).also { remember(it) }
    }

    // ---- streams cut off: since 2026-12-13 YouTube answers a token-free client's stream with 403 a megabyte or so
    // in (seen with VISIONOS, many videos); playing or saving one, the refusal is told here and the video goes the
    // web player's way (SABR) for a while — the same as the TubeHaus server's gv_cut_off
    private val gvIds = object : LinkedHashMap<String, Pair<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<String, String>>?) = size > 300
    }
    private val cutUntil = HashMap<String, Long>()
    private const val CUT_MS = 3600_000L

    private fun gvId(url: String) = Regex("[?&]id=([^&]+)").find(url)?.groupValues?.get(1)

    /** the video and the client of each googlevideo file id ("id=" in its address) */
    private fun remember(s: Stream) {
        if (s.client == Clients.WEB_SABR.name) return
        synchronized(gvIds) { for (f in s.video + s.audio) gvId(f.url)?.let { gvIds[it] = s.id to s.client } }
    }

    private fun isCut(id: String) = synchronized(gvIds) {
        val until = cutUntil[id] ?: return false
        if (until < System.currentTimeMillis()) { cutUntil.remove(id); false } else true
    }

    // ---- links refused from their first byte: usually they only expired, and fresh ones play. The same client's fresh
    // links refused as well (Discord: endless loading, helped only by picking another playback method by hand): that
    // client is left out for this video for an hour, and the next one is asked
    private class Refusals(var links: Set<String>, var until: Long)
    private val refusals = HashMap<String, Refusals>()

    /** [link]: what tells one set of links from the next, so the picture and the sound of one set count once */
    internal fun refuse(id: String, client: String, link: String, now: Long = System.currentTimeMillis()) = synchronized(gvIds) {
        if (refusals.size > 500) refusals.clear()
        val r = refusals.getOrPut("$id $client") { Refusals(emptySet(), 0) }
        if (r.until < now) r.links = emptySet()
        r.links = r.links + link
        r.until = now + CUT_MS
    }

    /** the clients whose links for [id] were refused twice */
    internal fun refusedFor(id: String, now: Long = System.currentTimeMillis()): Set<String> = synchronized(gvIds) {
        refusals.filter { (k, r) -> k.startsWith("$id ") && r.until > now && r.links.size > 1 }.keys.mapTo(HashSet()) { it.substringAfter(' ') }
    }

    private fun refusedAtStart(url: String) {
        // an address past its time says nothing about the client
        val expire = Regex("[?&]expire=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
        if (expire != null && expire * 1000 < System.currentTimeMillis()) return
        val (id, client) = synchronized(gvIds) { gvId(url)?.let { gvIds[it] } } ?: return
        val before = client in refusedFor(id)
        refuse(id, client, (expire ?: 0L).toString() + (Regex("[?&]ei=([^&]+)").find(url)?.groupValues?.get(1) ?: ""))
        if (!before && client in refusedFor(id)) Diag.note("stream $id", "$client's links are refused: another way from now on")
    }

    /** marks [id] cut off for the next hour; true when it wasn't already (each of its requests is refused in turn) */
    internal fun markCut(id: String, now: Long = System.currentTimeMillis()): Boolean = synchronized(gvIds) {
        val new = (cutUntil[id] ?: 0L) < now
        cutUntil[id] = now + CUT_MS
        if (cutUntil.size > 500) cutUntil.clear()
        new
    }

    /** the error log's line for a cut-off: SABR follows only when no method is picked (see [stream]) */
    internal fun cutNote(from: Long, itag: String?, client: String, force: String) =
        "cut off at $from (itag ${itag ?: "?"}, $client): " + if (force == "") "SABR from now on" else "the method $force is picked, no SABR"

    /**
     * A stream address answered 403 at byte [from]: past the start, it was cut off — its video plays the SABR way
     * from the next ask on, unless a method is picked (true); at the very start it only expired (false, fresh links do)
     */
    fun cut(url: String, from: Long): Boolean {
        if (!url.contains("googlevideo.com")) return false
        if (from <= 0 || !Sabr.available) { refusedAtStart(url); return false }
        val (id, client) = synchronized(gvIds) { gvId(url)?.let { gvIds[it] } } ?: return false
        // told once a video: mpv asking again, the picture and the sound each brought the same line (six of them, #651)
        if (!markCut(id)) return true
        Diag.note("stream $id", cutNote(from, Regex("[?&]itag=(\\d+)").find(url)?.groupValues?.get(1), client, force))
        // the cut-off came with the visitor identity (2026-12-13: an identity in one of YouTube's trials, a fresh one
        // streams whole): a new identity for the next videos (at most twice in six hours, see InnerTube.reroll)
        warmScope.launch { runCatching { InnerTube.reroll() } }
        return true
    }

    private suspend fun streamAny(id: String): Stream {
        when (force) {
            "VISIONOS" -> return player(id, Clients.VISIONOS)
            "IOS_PRODUCER" -> return player(id, Clients.IOS_PRODUCER)
            "KIDS" -> return player(id, Clients.KIDS)
            "SABR" -> if (Sabr.available) return sabr(id)
            "TV" -> if (Cipher.available) return tv(id)
            // the connected TubeHaus server only, whatever Play videos through the server says; with none connected, the usual order
            "SERVER" -> if (ServerVideo.on) return liveOr(id, ServerVideo.stream(id))
        }
        // a test build that plays everything the SABR way (TUBEHAUS_SABR_ONLY / -PsabrOnly): no other client, no server
        if (Sabr.only && Sabr.available) return sabr(id)
        if (!ServerVideo.plays) return try {
            liveOr(id, device(id))
        } catch (e: YtError) {
            // walled here (a VPN's or a data center's address YouTube wants signed in): your own TubeHaus server,
            // when one is connected, asks from its network instead (Discord: "can't watch videos with my VPN on")
            if (e.kind != YtError.Kind.LOGIN || !ServerVideo.on) throw e
            try { liveOr(id, ServerVideo.stream(id)) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x; throw e }
        }
        return serverFirst({ liveOr(id, ServerVideo.stream(id)) }, { liveOr(id, device(id)) })
    }

    /**
     * [server]'s streams, else [device]'s: the server is down, YouTube refused it or it has nothing that plays,
     * and this device may still get through; when it can't either, the server's reason is the one worth showing
     */
    internal suspend fun serverFirst(server: suspend () -> Stream, device: suspend () -> Stream): Stream = try {
        server()
    } catch (e: YtError) {
        try { device() } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x; throw e }
    }

    @Volatile private var warming = false
    @Volatile private var onesieWarm = false
    /** a video always there, asked once to see the page answer well */
    private const val WARM_ID = "jNQXAC9IVRw"
    private val warmScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + Quiet)

    /** opens the front door in the background (at start, a few seconds in, so the first video is fast too) */
    fun prewarm(delayMs: Long = 0) {
        if (Onesie.enabled && !onesieWarm) { onesieWarm = true; warmScope.launch { kotlinx.coroutines.delay(delayMs); Onesie.prewarm() } }
        if (!Sabr.first || Sabr.warm || warming) return
        val h = Sabr.host ?: return
        warming = true
        warmScope.launch { try { if (delayMs > 0) kotlinx.coroutines.delay(delayMs); if (Sabr.available) { h.warm(); runCatching { Sabr.prepare(WARM_ID) } } } finally { warming = false } }
    }

    /** From this device. Tries each player client until one gives playable URLs. */
    private suspend fun device(id: String): Stream {
        // the front door first: the web player's own way (SABR, a real browser's token) once its page is up; it
        // starts in the background after the first video, so that one never waits for it
        var sabrAsked = false
        if (Sabr.first && Sabr.warm) {
            sabrAsked = true
            // not a live stream: the usual clients' live playlists go back hours, live SABR keeps only the last minute
            try { sabr(id).let { if (!it.live) return it } } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e; if (e.kind == YtError.Kind.OTHER || e.kind == YtError.Kind.LOGIN) Sabr.cool() }  // a video that isn't there (ended live, removed, private) says nothing about the page
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; Sabr.cool() }
        } else prewarm()
        var first: YtError? = null
        // the token-free clients were walled here a moment ago, even with a new identity: straight to the other ways
        val skipWhole = System.currentTimeMillis() < wallUntil
        for (attempt in 0..1) {
            var walled = !skipWhole || attempt > 0
            // never Android VR: its streams stop about a minute in, a video cut short is worse than one that says it can't play
            val refused = refusedFor(id)
            val whole = if (skipWhole && attempt == 0) emptyList() else Clients.PLAYERS.filter { it.name != "ANDROID_VR" && it.name !in refused }
            val errs = ArrayList<YtError>()
            race(id, whole, errs)?.let { if (attempt > 0) wallUntil = 0; return it }
            // walled over IPv6: the same clients over IPv4, before anything slower
            if (errs.isNotEmpty() && errs.all { it.kind == YtError.Kind.LOGIN } && Net.toV4()) {
                Diag.note("stream $id", "asked to sign in over IPv6: IPv4 from now on")
                val again = ArrayList<YtError>()
                race(id, whole, again)?.let { wallUntil = 0; return it }
                if (again.any { it.kind == YtError.Kind.LOGIN }) Net.undoV4()
            }
            for (e in errs) {
                if (first == null || first.kind == YtError.Kind.LOGIN) first = e
                if (e.kind != YtError.Kind.LOGIN) walled = false
            }
            // every client says the video is removed, private or not there: the other ways would say so too
            if (errs.isNotEmpty() && errs.size == whole.size && errs.all { it.gone } && !TvAccount.signedIn) throw errs.first()
            // all walled: the next videos go straight to the other ways for a while (cleared when a new identity gets through)
            if (attempt == 0 && walled && errs.isNotEmpty()) wallUntil = System.currentTimeMillis() + WALL_MS
            // the token-free clients said "not available" (made for kids, some labels) or are walled:
            // YouTube Kids serves the ones made for kids as they are, SABR or the TV client (links unlocked) the rest
            // the SABR host (a hidden browser on a computer) starts while YouTube Kids is asked, so it is
            // ready if Kids refuses too; a video the usual clients play never starts it
            if (attempt == 0 && TvAccount.signedIn && Cipher.available) {
                try { return tv(id) } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            }
            if (attempt == 0 && first?.kind != YtError.Kind.AGE) Sabr.host?.let { h -> if (Sabr.available) warmScope.launch { runCatching { h.warm() } } }
            if (attempt == 0 && first?.kind != YtError.Kind.AGE) {
                try { return player(id, Clients.KIDS) } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e }
            }
            // then SABR, YouTube's web player way with its own web token, before the TV client (whose links wait behind an ad);
            // an age check too: on a video other sites may show, the page asks as the embedded player (yt-dlp's web_embedded)
            if (attempt == 0 && Sabr.available && (first?.kind != YtError.Kind.AGE || !sabrAsked)) {
                try { return sabr(id) } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            }
            if (attempt == 0 && first?.kind != YtError.Kind.AGE && Cipher.available) {
                try { return tv(id) } catch (e: YtError) { if (e.kind == YtError.Kind.NETWORK) throw e } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            }
            // every client asked to sign in: the wall is on this visitor identity, so try a new one
            if (!walled || attempt == 1 || !InnerTube.reroll()) break
            first = null
        }
        // the other ways failed too: next time the usual clients are asked again
        if (skipWhole) wallUntil = 0
        throw first ?: YtError("This video can't be played")
    }

    /** until when the token-free clients are skipped: they all asked to sign in, a new identity too */
    @Volatile private var wallUntil = 0L
    private const val WALL_MS = 10 * 60_000L

    /** how long one client may take before the next one is asked as well (an answer usually comes in 200-300 ms) */
    private const val HEDGE_MS = 700L

    /**
     * The clients in order, each next one started early when the one before is slow or as soon as it fails;
     * the first playable answer wins and the rest are cancelled. Their refusals go to [errors] in client order.
     * A network failure ends it at once (no client would get through).
     */
    private suspend fun race(id: String, cs: List<Client>, errors: MutableList<YtError>): Stream? = kotlinx.coroutines.coroutineScope {
        if (cs.isEmpty()) return@coroutineScope null
        val results = kotlinx.coroutines.channels.Channel<Pair<Int, Result<Stream>>>(cs.size)
        val jobs = ArrayList<kotlinx.coroutines.Job>()
        val errs = arrayOfNulls<YtError>(cs.size)
        var started = 0
        var done = 0
        fun start() { val i = started++; jobs += launch { results.send(i to runCatching { player(id, cs[i]) }) } }
        var win: Stream? = null
        try {
            start()
            while (done < started) {
                val r = if (started < cs.size) kotlinx.coroutines.withTimeoutOrNull(HEDGE_MS) { results.receive() } else results.receive()
                if (r == null) { start(); continue }
                done++
                val e = r.second.exceptionOrNull()
                if (e == null) { win = r.second.getOrNull(); break }
                if (e is kotlinx.coroutines.CancellationException) continue
                if (e !is YtError) throw e
                if (e.kind == YtError.Kind.NETWORK) throw e
                errs[r.first] = e
                if (done == started && started < cs.size) start()
            }
        } finally { jobs.forEach { it.cancel() } }
        errs.forEach { if (it != null) errors += it }
        win
    }

    /** the TV client's answer, its locked links opened by [Cipher] */
    private suspend fun tv(id: String): Stream {
        val sts = Cipher.ready() ?: throw YtError("No player script", YtError.Kind.UNAVAILABLE)
        val ctx = kotlinx.serialization.json.buildJsonObject {
            put("contentPlaybackContext", kotlinx.serialization.json.buildJsonObject { put("signatureTimestamp", kotlinx.serialization.json.JsonPrimitive(sts)) })
        }
        val d = InnerTube.call("player", mapOf("videoId" to id, "contentCheckOk" to true, "racyCheckOk" to true, "playbackContext" to ctx), Clients.TV)
        val answeredAt = Sys.nowMs()
        val raw = d.at("streamingData.adaptiveFormats").arr
        val urls = Cipher.urls(raw)
        val s = parse(id, d, Clients.TV) { i -> urls[i] }
        if (s.video.isEmpty() || s.audio.isEmpty()) throw YtError("No playable streams", YtError.Kind.UNAVAILABLE)
        // YouTube holds the links back behind the start ad it placed (up to 0.8 of its skip offset), but they
        // often open sooner: ask for one byte every half second instead of waiting it all out
        val until = answeredAt + Cipher.prerollMs(d)
        // the sound too: the player needs both, and one open does not always mean the other is
        val probes = listOf(s.video.first().url, s.audio.first().url)
        while (Sys.nowMs() < until) {
            val open = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                probes.all { probe ->
                    runCatching {
                        Net.client.newCall(okhttp3.Request.Builder().url("$probe&range=0-0").build()).execute().use { it.isSuccessful }
                    }.getOrDefault(false)
                }
            }
            if (open) break
            kotlinx.coroutines.delay(500)
        }
        return s
    }

    /** a live stream that came without a playlist: the web player's way, its own live playlist on this device */
    private suspend fun liveOr(id: String, s: Stream): Stream {
        // a live playlist: served on this device with hours more of the stream in front, to go back as on YouTube
        if (s.live && s.hls != null) return LiveDvr.master(s.hls)?.let { s.copy(hls = it) } ?: s
        if (!s.live || s.hls != null || !Sabr.available || Sabr.host?.live != true) return s
        return try { sabr(id) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; s }
    }

    /** the web player's answer, its formats served by [Sabr] on this device (a live stream: as a live playlist) */
    internal suspend fun sabr(id: String): Stream {
        val d = Sabr.prepare(id) ?: throw YtError("No SABR", YtError.Kind.UNAVAILABLE)
        val s0 = parse(id, d, Clients.WEB_SABR) { i -> Sabr.url(id, i) }
        val s = if (!s0.live) s0 else s0.copy(hls = SabrLive.master(id) ?: throw YtError("No live SABR here", YtError.Kind.UNAVAILABLE))
        if (s.video.isEmpty() || s.audio.isEmpty()) throw YtError("No playable streams", YtError.Kind.UNAVAILABLE)
        return s.copy(captions = s.captions.map { it.copy(url = Sabr.captionUrl(id, it.url)) })
    }

    /** one client's answer for a video, as it is: for the engine check and repair tools (the app goes through [stream]) */
    suspend fun playerWith(id: String, c: Client): Stream = player(id, c)

    private suspend fun player(id: String, c: Client): Stream {
        val body = mapOf("videoId" to id, "contentCheckOk" to true, "racyCheckOk" to true)
        // the fast start: the player response and the first media in one request (see [Onesie]); any trouble, the usual way
        if (c === Clients.VISIONOS && Onesie.enabled) {
            val (payload, headers) = InnerTube.prepared(body, c)
            Onesie.player(id, payload, headers)?.let { d -> runCatching { return parse(id, d, c) { null } }.onFailure { if (it is YtError && it.kind != YtError.Kind.NETWORK) throw it } }
        }
        val d = InnerTube.call("player", body, c)
        return parse(id, d, c) { null }
    }

    /** a player answer as a Stream; [unlocked] gives a format's URL by its index when it came locked */
    private fun parse(id: String, d: JsonElement, c: Client, unlocked: (Int) -> String?): Stream {
        val ps = d.at("playabilityStatus")
        val status = ps.at("status").str ?: "ERROR"
        if (status != "OK") {
            val reason = ps.at("reason").str ?: ps.at("errorScreen")?.findFirst("reason").text ?: "This video is unavailable"
            val kind = when {
                status == "LOGIN_REQUIRED" && reason.contains("age", true) -> YtError.Kind.AGE
                status == "LOGIN_REQUIRED" -> YtError.Kind.LOGIN
                else -> YtError.Kind.UNAVAILABLE
            }
            val gone = status == "ERROR" || Regex("private|removed|terminated|does not exist|no longer available", RegexOption.IGNORE_CASE).let { r ->
                r.containsMatchIn(reason) || ps.at("messages").arr.any { m -> m.str?.let(r::containsMatchIn) == true } }   // "private" can be in messages only
            throw YtError(reason, if (gone && kind == YtError.Kind.LOGIN) YtError.Kind.UNAVAILABLE else kind, gone)
        }
        val vd = d.at("videoDetails")
        // now and then the answer is for another video (yt-dlp checks this too): the next client is asked instead
        vd.at("videoId").str?.let { if (it != id) throw YtError("The answer was for another video", YtError.Kind.UNAVAILABLE) }
        val sd = d.at("streamingData")
        val hls = sd.at("hlsManifestUrl").str
        // an ended live stream YouTube hasn't finished processing (isPostLiveDvr): its formats are live segments
        // without an index, which the DASH manifest can't use; its HLS playlist is whole (it ends), so play that (#454)
        val postLive = vd.at("isPostLiveDvr").bool && hls != null
        val formats = if (postLive) emptyList()
            else sd.at("adaptiveFormats").arr.mapIndexedNotNull { i, f -> format(f, unlocked(i)) }.filter { !it.drc }
        if (formats.isEmpty() && hls == null) throw YtError("No playable streams", YtError.Kind.UNAVAILABLE)
        val caps = d.at("captions.playerCaptionsTracklistRenderer.captionTracks").arr.mapNotNull { t ->
            val url = t.at("baseUrl").str ?: return@mapNotNull null
            Caption(t.at("languageCode").str ?: "", t.at("name").text ?: "", url, t.at("kind").str == "asr")
        }
        return Stream(
            id = id,
            title = vd.at("title").str ?: "",
            author = vd.at("author").str ?: "",
            channelId = vd.at("channelId").str ?: "",
            lengthSec = vd.at("lengthSeconds").int ?: 0,
            views = vd.at("viewCount").long ?: 0,
            description = vd.at("shortDescription").str ?: "",
            keywords = vd.at("keywords").arr.mapNotNull { it.str },
            live = vd.at("isLive").bool,
            hls = hls,
            video = formats.filter { it.isVideo },
            audio = originalFirst(formats.filter { !it.isVideo }),
            captions = caps,
            expiresAt = Sys.nowMs() / 1000 + (sd.at("expiresInSeconds").long ?: 18000),
            client = c.name,
            storyboard = d.at("storyboards.playerStoryboardSpecRenderer.spec").str,
            latency = latencyClass(vd.at("latencyClass").str),
            loudnessDb = loudnessIn(d),
        )
    }

    private fun range(e: JsonElement?): LongRange? {
        val s = e.at("start").long ?: return null
        val t = e.at("end").long ?: return null
        return s..t
    }

    private fun format(f: JsonElement, unlocked: String? = null): Format? {
        val url = unlocked ?: f.at("url").str ?: return null     // a locked one only when Cipher opened it
        val mimeFull = f.at("mimeType").str ?: return null
        val mime = mimeFull.substringBefore(';').trim()
        val codecs = mimeFull.substringAfter("codecs=\"", "").substringBefore('"')
        return Format(
            itag = f.at("itag").int ?: 0,
            url = url,
            mime = mime,
            codecs = codecs,
            width = f.at("width").int ?: 0,
            height = f.at("height").int ?: 0,
            fps = f.at("fps").int ?: 0,
            bitrate = f.at("bitrate").int ?: 0,
            contentLength = f.at("contentLength").long ?: 0,
            initRange = range(f.at("initRange")),
            indexRange = range(f.at("indexRange")),
            qualityLabel = f.at("qualityLabel").str ?: "",
            sampleRate = f.at("audioSampleRate").int ?: 0,
            channels = f.at("audioChannels").int ?: 2,
            audioTrack = f.at("audioTrack.id").str,
            audioTrackName = f.at("audioTrack.displayName").str,
            audioDefault = f.at("audioTrack.audioIsDefault").str?.let { it == "true" } ?: true,
            drc = f.at("isDrc").bool || f.at("isVb").bool,     // steady volume and voice boost: neither is the plain sound
            xtags = f.at("xtags").str?.let(::xtags),
        )
    }

    /** the format's "xtags" (url-safe base64 of key/value pairs) as "acont=original:lang=en-US"; null when unreadable */
    private fun xtags(b64: String): String? = runCatching {
        val b = java.util.Base64.getUrlDecoder().decode(b64.trimEnd('='))
        var i = 0
        fun varint(): Int { var r = 0; var sh = 0; while (true) { val x = b[i++].toInt() and 0xff; r = r or ((x and 0x7f) shl sh); if (x < 0x80) return r; sh += 7 } }
        fun str(end: Int): Map<Int, String> {
            val m = HashMap<Int, String>()
            while (i < end) { val tag = varint(); if (tag and 7 != 2) return m; val n = varint(); m[tag shr 3] = String(b, i, n, Charsets.UTF_8); i += n }
            return m
        }
        val out = ArrayList<String>()
        while (i < b.size) {
            val tag = varint(); if (tag and 7 != 2) break
            val n = varint(); val end = i + n
            val kv = str(end); i = end
            if (tag shr 3 == 1 && kv[1] != null) out += kv[1] + "=" + (kv[2] ?: "")
        }
        out.joinToString(":").ifEmpty { null }
    }.getOrNull()

}
