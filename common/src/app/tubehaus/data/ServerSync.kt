package app.tubehaus.data

import app.tubehaus.engine.HttpError
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Video
import app.tubehaus.engine.at
import app.tubehaus.engine.bool
import app.tubehaus.engine.long
import app.tubehaus.engine.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.tubehaus.engine.Sys
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Requests of [ServerSync.forThisPerson]: one that fails after the person changed ends like one that works (a
 * CancellationException), so that nothing goes on from the failure with the next person's things.
 */
internal object PersonNet {
    suspend fun get(url: String, headers: Map<String, String>) = still { Net.get(url, headers) }
    suspend fun post(url: String, body: String, headers: Map<String, String>) = still { Net.post(url, body, headers) }
    private suspend fun still(ask: suspend () -> String) = try { ask() } finally { currentCoroutineContext().ensureActive() }
}

/** the videos of the server's /yt/home; one it can't read is left out, not all of them */
internal fun homeVideos(text: String): List<Video> =
    ((storeJson.parseToJsonElement(text) as? JsonObject)?.get("items") as? JsonArray).orEmpty().mapNotNull { e ->
        val o = (e as? JsonObject)?.filterValues { it != JsonNull } ?: return@mapNotNull null
        runCatching { storeJson.decodeFromJsonElement(Meta.serializer(), JsonObject(o)).video() }.getOrNull()
            ?.takeIf { Watched.isValidVideoId(it.id) }
    }.distinctBy { it.id }

/**
 * Optional: keeps the library in step with a TubeHaus server (the self-hosted web version), so
 * the phone, the TV, the computer and the web share subscriptions, history and playlists.
 *
 * The server is the source of truth. A change made here goes to it within seconds (and waits in
 * a queue while offline, see [Store.queue]); the server's library is fetched each time the app
 * opens and every five minutes, which also brings over what other devices changed or removed.
 * Nothing here runs unless the user connects a server in Settings. With Personal recommendations on for the
 * account, what the recommenders learn is shared with it too (RecSync).
 */
class ServerSync(private val store: Store, private val scope: CoroutineScope,
                 /** where the server's library is read and merged, away from the main thread (a test gives its own) */
                 private val work: CoroutineDispatcher = Dispatchers.Default) {
    /** what Settings shows: null while not connected, "" when the last sync worked, else why it didn't */
    val problem = MutableStateFlow<String?>(null)
    /** when the server's library last arrived, epoch ms */
    val syncedAt = MutableStateFlow(0L)

    private var mutex = Mutex()
    private val kick = Channel<Unit>(Channel.CONFLATED)

    /** a server that keeps this device's library; a public instance only plays the videos ([Settings.serverPublic]) */
    val connected get() = normalize(store.settings.value.server) != null && !store.settings.value.serverPublic

    private var person = Job()

    /**
     * [work] with the server for whoever uses the app now: it ends (a CancellationException) when someone else takes
     * over ([personLeaves]). An answer still on its way then went into the next person's library, in place of theirs.
     */
    internal suspend fun <T> forThisPerson(work: suspend () -> T): T = coroutineScope {
        val me = coroutineContext.job
        val left = person.invokeOnCompletion { me.cancel() }
        try { work() } finally { left.dispose() }
    }

    /** before another person's things come out ([Store.switchPerson]) */
    fun personLeaves() {
        person.cancel()
        person = Job()
        // its last sync may still wait on the server; with no server for the next person syncNow leaves this alone
        soon = null
        // (a request to a server that doesn't answer holds the old one for up to half a minute)
        mutex = Mutex()
    }

    init {
        store.onQueued = { kick.trySend(Unit) }
        useSettings(store.settings.value)
        scope.launch { store.settings.state.collect(::useSettings) }
        scope.launch {
            while (true) {
                // a change: send it a little later, so a burst (a playing video saves its position
                // every few seconds) goes together; with nothing to send, look at the server every 5 minutes
                val changed = withTimeoutOrNull(300_000) { kick.receive(); delay(15_000) } != null
                if (connected) runCatching { sync(pull = !changed) }
            }
        }
    }

    private fun savedBase(s: Settings): String? = videoBase(s)?.takeUnless { s.serverPublic }

    /** where the videos come from: a public instance too */
    private fun videoBase(s: Settings): String? {
        val base = normalize(s.server)
        if (base == null && s.server.isNotEmpty()) problem.value = "address"
        return base
    }

    private fun useSettings(s: Settings) {
        val base = videoBase(s).orEmpty()
        ServerVideo.set(base, s.serverUser, s.serverPass, s.serverToken, ServerVideo.parseHeaders(s.serverHeaders))
        ServerVideo.playVia = s.serverPlayback
        Net.setCustomCerts(s.serverCerts, base)
    }

    /** the last of [syncNow]'s */
    @Volatile private var soon: Job? = null

    /** now, in the background, whatever ran just before: "Sync now", another person, the account's switches changed */
    fun syncNow() {
        if (connected) soon = scope.launch { runCatching { sync() } }
    }

    /**
     * When the app comes to the front: [syncNow], but not while one runs or just ended. At a cold start the activity
     * and the window both ask, and the second one read the whole library from the server again (#626).
     */
    fun refreshSoon() {
        if (soon?.isActive == true || Sys.nowMs() - syncedAt.value < 10_000) return
        syncNow()
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun basic(userPass: String) = Base64.encode(userPass.encodeToByteArray())

    private fun headers(s: Settings = store.settings.value): Map<String, String> = buildMap {
        putAll(ServerVideo.parseHeaders(s.serverHeaders))
        put("Accept", "application/json")
        if (s.serverToken.isNotEmpty()) {
            put("Authorization", "Bearer ${s.serverToken}")
        } else if (s.serverUser.isNotEmpty()) {
            put("Authorization", "Basic " + basic("${s.serverUser}:${s.serverPass}"))
        }
    }

    /** the server's address and this device's sign-in to it, for its other calls (send to TV); null while not connected */
    fun endpoint(): Pair<String, Map<String, String>>? {
        val s = store.settings.value
        val base = normalize(s.server) ?: return null
        return base to headers(s)
    }

    /** sends the changes that are waiting, then (if [pull]) takes the server's library */
    suspend fun sync(pull: Boolean = true) = forThisPerson { mutex.withLock {
        val base = savedBase(store.settings.value) ?: return@withLock
        try {
            flush(base)
            if (pull) pull(base)
            problem.value = ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem.value = reason(e)
            throw e
        }
    } }

    private suspend fun flush(base: String) {
        while (true) {
            val op = store.queue.value.firstOrNull() ?: return
            val answer = try {
                PersonNet.post("$base/api/p${op.path}", op.body.toString(), headers())
            } catch (e: HttpError) {
                // the server refused this one change (a playlist deleted elsewhere, an old server without
                // that endpoint): drop it rather than block everything after it; a login or server problem stops here
                // (a recommendation signal a server can't take, a public one's 403 too; a reset waits on a 403 like the library)
                if (e.code !in 400..499 || e.code == 401 || e.code == 429 || e.code == 403 && op.path != RecSync.SIG) throw e
                null
            }
            if (op.path == RecSync.RESET && answer != null) RecSync.resetSent(store)
            if (op.path == "/yt/pl/new" && answer != null) {
                // older servers choose the playlist ID themselves: follow theirs
                val mine = op.body["id"].str
                val theirs = runCatching { storeJson.parseToJsonElement(answer).at("id").str }.getOrNull()
                if (mine != null && theirs != null && theirs != mine) store.renamePlaylistId(mine, theirs)
            }
            store.queue.update { q -> q - op }
        }
    }

    /**
     * Marks [v] as [watched] or not watched.
     * On a connected server (main profile), waits for server confirmation via `POST /api/p/yt/watched`
     * (falling back to `/api/p/yt/pos` or `/api/p/yt/hist/del` only on 404 from an older server) before
     * updating local state and clearing queued watch ops for [v.id], preventing false success or sync
     * resurrection. Returns null on success, or an error code on failure.
     */
    suspend fun setWatched(v: Video, watched: Boolean): String? = forThisPerson { setWatchedNow(v, watched) }

    /**
     * The account's Home, as the server puts it together for its web page (GET /yt/home, #622): its regular videos, in
     * its order. Null when it has none: an older server, Personal recommendations off, or no answer.
     */
    suspend fun home(): List<Video>? = forThisPerson {
        val (base, h) = endpoint() ?: return@forThisPerson null
        try {
            val text = PersonNet.get("$base/api/p/yt/home?n=200&region=${InnerTube.gl}&hl=${InnerTube.hl}", h)
            withContext(work) { homeVideos(text) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun setWatchedNow(v: Video, watched: Boolean): String? {
        if (!Watched.isValidVideoId(v.id)) return "badId"
        if (!connected || store.settings.value.profile.isNotEmpty()) {
            store.applyWatchedLocal(v, watched)
            return null
        }
        return mutex.withLock {
            val base = savedBase(store.settings.value)
            if (base == null || store.settings.value.profile.isNotEmpty()) {
                store.applyWatchedLocal(v, watched)
                return@withLock null
            }
            val curLib = store.lib.value
            val oldHist = curLib.hist.firstOrNull { it.id == v.id }
            val oldPos = curLib.pos[v.id]
            val (resolvedLen, posLen) = Watched.resolveLength(v.meta(), oldHist, oldPos)
            val mergedMeta = Watched.mergeHistoryMeta(oldHist, v.meta(), v.id, 0L)
                .let { if (resolvedLen > 0 && it.len <= 0) it.copy(len = resolvedLen) else it }
            val metaJson by lazy { storeJson.encodeToJsonElement(Meta.serializer(), mergedMeta) }
            val body = buildJsonObject {
                put("id", v.id)
                put("watched", watched)
                if (watched) put("meta", metaJson)
            }
            try {
                val answer = PersonNet.post("$base/api/p/yt/watched", body.toString(), headers())
                val obj = runCatching { storeJson.parseToJsonElement(answer) as? JsonObject }.getOrNull()
                if (obj == null || obj["watched"] != JsonPrimitive(watched)) {
                    problem.value = "notTubeHaus"
                    return@withLock "notTubeHaus"
                }
                val serverPos = if (watched) {
                    val arr = obj["pos"] as? JsonArray
                    val t = arr?.getOrNull(0)?.long
                    val len = arr?.getOrNull(1)?.long
                    if (t != null && len != null && len > 0L) t to len else null
                } else null
                store.dropQueuedWatchOps(v.id)
                store.applyWatchedLocal(v, watched, serverPos)
                problem.value = ""
                null
            } catch (e: HttpError) {
                if (e.code != 404) {
                    val r = reason(e)
                    problem.value = r
                    return@withLock r
                }
                setWatchedLegacy(base, v, watched, posLen, metaJson)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val r = reason(e)
                problem.value = r
                r
            }
        }
    }

    private suspend fun setWatchedLegacy(
        base: String,
        v: Video,
        watched: Boolean,
        posLen: Long,
        metaJson: kotlinx.serialization.json.JsonElement,
    ): String? {
        val (endpoint, payload) = if (watched) {
            "/api/p/yt/pos" to buildJsonObject {
                put("id", v.id)
                put("t", posLen)
                put("len", posLen)
                put("meta", metaJson)
            }
        } else {
            "/api/p/yt/hist/del" to buildJsonObject { put("id", v.id) }
        }
        return try {
            val answer = PersonNet.post("$base$endpoint", payload.toString(), headers())
            val obj = runCatching { storeJson.parseToJsonElement(answer) as? JsonObject }.getOrNull()
            if (obj == null || obj["ok"] != JsonPrimitive(true)) {
                problem.value = "notTubeHaus"
                return "notTubeHaus"
            }
            store.dropQueuedWatchOps(v.id)
            store.applyWatchedLocal(v, watched, if (watched) posLen to posLen else null)
            problem.value = ""
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val r = reason(e)
            problem.value = r
            r
        }
    }

    /** the server's own name and logo, as its website shows them (#753): asked for with the library, once in a while */
    private suspend fun looks(base: String) {
        if (Sys.nowMs() - looksAt < 600_000 && looksOf == base) return
        val h = try {
            storeJson.parseToJsonElement(PersonNet.get("$base/api/p/health", headers())) as? JsonObject ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        looksAt = Sys.nowMs(); looksOf = base
        val name = h.at("name").str.orEmpty().trim().take(60)
        val logo = logoUrl(base, h.at("logo").str.orEmpty())
        store.settings.update { if (it.serverName == name && it.serverLogo == logo) it else it.copy(serverName = name, serverLogo = logo) }
    }
    private var looksAt = 0L
    private var looksOf = ""

    private suspend fun pull(base: String) {
        looks(base)
        val asOf = RecSync.answers()
        val text = PersonNet.get("$base/api/p/yt/export?format=tubehaus", headers())
        // a library with years of history is megabytes: on a weak TV (a Fire TV stick) reading it took long enough on
        // the main thread for Android to call the app frozen (#626). Taking it in stays on the caller's thread, as before:
        // what changed meanwhile (a position saved, another profile) is looked at again there.
        val (lib, sh) = withContext(work) { storeJson.decodeFromString(Library.serializer(), text) to RecSync.shorts(text) }
        // a change made while it was on its way goes first; the next sync brings it back
        val own = store.settings.value.profile.isNotEmpty()
        if (store.queue.value.isEmpty()) {
            val was = store.lib.value
            val made = withContext(work) { fromServer(lib, was, own) }
            if (store.queue.value.isEmpty()) {
                var kept = false
                // another profile meanwhile has its own history, or not: the main profile's must not go into it
                val ownNow = store.settings.value.profile.isNotEmpty()
                // (changed meanwhile, a subscription's picture filled in say: worked out again here, only what changed)
                val before = if (ownNow == own) was to made.first else null
                store.lib.update { cur -> (if (cur === was && before != null) made else fromServer(lib, cur, ownNow, before)).let { (l, k) -> kept = k; l } }
                withContext(Sys.IO) { store.lib.flushNow() }
                if (kept) try { pushAll(base, store.settings.value) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                // (read away from the main thread too, as the library is: it is the same megabytes, #626)
                val lists = withContext(work) { runCatching { storeJson.decodeFromString(Hidden.serializer(), text) }.getOrNull() }
                takeBlocked(base, lists?.blocked as? JsonObject, lib)
                takeHidden(base, lists?.hidden as? JsonArray, lib)
            }
        }
        // this device's taste just went to the account: read it again at once, to take what the server made of it
        if (RecSync.pulled(store, base, headers(), sh, asOf)) return pull(base)
        // whose account it is, once (connected before the app knew to ask), so that signing in again keeps its state
        if (store.settings.value.recHome && store.settings.value.recAccount == null)
            account(base, store.settings.value)?.let { a -> store.settings.update { it.copy(recAccount = a) } }
        pullMusic(base)
        syncedAt.value = Sys.nowMs()
    }

    /**
     * The server's library [lib] in place of [cur], and whether something of [cur] was kept to send up. A list that came
     * back as it is here stays the one here, so that the library's StateFlow tells them apart at once (on the main thread).
     * [before] is a library and what this made of it already: a list still the very one there is taken from that.
     */
    private fun fromServer(lib: Library, cur: Library, own: Boolean, before: Pair<Library, Library>? = null): Pair<Library, Boolean> {
        // a list the server has nothing of while this device has some (a new account on the server, a server set up
        // again) is kept here and sent up, never emptied: replacing it lost people's subscriptions and playlists (#311)
        var kept = false
        fun <T> keep(server: T, mine: T, empty: (T) -> Boolean): T = if (empty(server) && !empty(mine)) { kept = true; mine } else server
        // the subscription groups are the server's too (#431): kept here only while it has none
        // another profile than the main one keeps its own history: the server's is the main profile's
        val n = lib.copy(groups = keep(lib.groups, cur.groups) { it.isEmpty() }, hist = if (own) cur.hist else lib.hist, pos = if (own) cur.pos else lib.pos,
            subs = keep(lib.subs, cur.subs) { it.isEmpty() },
            playlists = keep(mergeServerPlaylists(lib.playlists, cur.playlists), cur.playlists) { it.isEmpty() },
            wl = keep(lib.wl, cur.wl) { it.isEmpty() }, likes = keep(lib.likes, cur.likes) { it.isEmpty() })
        // (a list still the very one it was is not compared again: years of history took long on the main thread)
        fun <T> same(next: T, mine: T, f: (Library) -> T) =
            if (before != null && f(before.first) === mine) f(before.second) else if (next == mine) mine else next
        val next = n.copy(subs = same(n.subs, cur.subs) { it.subs }, hist = same(n.hist, cur.hist) { it.hist }, pos = same(n.pos, cur.pos) { it.pos },
            wl = same(n.wl, cur.wl) { it.wl }, likes = same(n.likes, cur.likes) { it.likes }, dislikes = same(n.dislikes, cur.dislikes) { it.dislikes },
            playlists = same(n.playlists, cur.playlists) { it.playlists }, groups = same(n.groups, cur.groups) { it.groups })
        return (if (next == cur) cur else next) to kept
    }

    /** the music tab's lists: this device's go up once (the server keeps its own first), then the server's come down;
     *  an older server without them is left alone, and so are the lists here while it doesn't take them */
    private suspend fun pullMusic(base: String) {
        suspend fun theirs() = storeJson.parseToJsonElement(PersonNet.get("$base/api/p/yt/mstate", headers())) as? JsonObject
        // a change made here goes first; the next sync brings the lists
        fun waiting() = store.queue.value.any { it.path == "/yt/mstate" }
        try {
            var lists = theirs() ?: return
            if (waiting()) return
            val m = store.music.value
            fun ids(l: JsonElement?) = (l as? JsonArray).orEmpty().mapNotNullTo(HashSet()) { x -> (x as? JsonObject)?.get("id") }
            val more = (store.musicLists()["lists"] as JsonObject).any { (k, l) -> !ids(lists[k]).containsAll(ids(l)) }
            // (nothing at all there: a server set up again, which must not empty them here, #311)
            if (more && (m.sentTo != base || lists.values.all { (it as? JsonArray).isNullOrEmpty() })) {
                PersonNet.post("$base/api/p/yt/mstate", store.musicLists().toString(), headers())
                lists = theirs() ?: return
            }
            // songs imported while the server was answering go up with the next sync
            if (store.music.value.liked !== m.liked) return
            store.music.update { it.copy(sentTo = base) }
            if (!waiting()) store.takeServerMusic(lists)
        } catch (e: HttpError) {
            if (e.code == 401 || e.code == 403) throw e
        }
    }

    /**
     * What an export hides on every device, which the Library leaves out: channels (id -> name; none from a server before 2.6)
     * and videos marked "Not interested" (ids, oldest first; none from a server before its /yt/hide)
     */
    @Serializable
    private class Hidden(val blocked: JsonElement? = null, val hidden: JsonElement? = null)

    /** nothing at all in the account's library: with an empty list too, a server set up again (#311) */
    private fun bare(lib: Library) = lib.subs.isEmpty() && lib.playlists.isEmpty() && lib.wl.isEmpty() && lib.likes.isEmpty() && lib.hist.isEmpty()

    /**
     * The channels hidden on every device (#622), as the web takes them: the server's list wins, and what was hidden here
     * goes up once to each server (again to one set up again, with nothing at all, as with the library, #311). A server
     * without the list leaves this device's alone.
     */
    private fun takeBlocked(base: String, theirs: JsonObject?, lib: Library) {
        if (theirs == null) return
        // one hidden or shown again here while the library went up goes first; the next sync brings the list
        if (store.queue.value.any { it.path == "/yt/block" }) return
        val server = LinkedHashMap<String, String>()
        for ((cid, name) in theirs) if (Store.blockable(cid))
            server[cid] = ((name as? JsonPrimitive)?.takeIf { it.isString }?.content ?: cid).take(100)
        val mine = store.taste.value
        // an empty list alone is the last ones shown again elsewhere; with the whole library empty too, the server was set up again
        val fresh = server.isEmpty() && bare(lib)
        val up = if (store.settings.value.blockedSentTo == base && !fresh) emptyList()
            else mine.hiddenChannels.filter { it !in server && Store.blockable(it) }.takeLast((Store.MAX_BLOCKED - server.size).coerceAtLeast(0))
        for (cid in up) store.pushBlock(cid, mine.names[cid] ?: cid, true)
        val keep = server.keys + up
        // shown again on another device: as "Show again" here; one the server can't take (not a channel id) stays here,
        // and so does one hidden here just now (not in what was read above)
        val gone = mine.hiddenChannels.filter { it !in keep && Store.blockable(it) }.toSet()
        store.taste.update { t ->
            val hidden = t.hiddenChannels.filter { it !in gone } + server.keys.filter { it !in t.hiddenChannels }
            t.copy(hiddenChannels = hidden.takeLast(Store.MAX_BLOCKED), ch = t.ch - gone,
                names = t.names + server.filter { (cid, name) -> name != cid && cid !in t.names })
        }
        // (nothing here nor there: nothing to note yet)
        if (store.settings.value.blockedSentTo != base && (server.isNotEmpty() || mine.hiddenChannels.isNotEmpty()))
            store.settings.update { it.copy(blockedSentTo = base) }
    }

    /**
     * The videos marked "Not interested" on every device (#622), as the hidden channels: the server's list wins, and what
     * was hidden here goes up once to each server, in one go. A server without the list leaves this device's alone.
     */
    private fun takeHidden(base: String, theirs: JsonArray?, lib: Library) {
        if (theirs == null) return
        // one hidden or brought back here while the library went up goes first; the next sync brings the list
        if (store.queue.value.any { it.path == "/yt/hide" }) return
        val server = LinkedHashSet<String>()
        for (x in theirs) (x as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { if (Watched.isValidVideoId(it)) server += it }
        val sent = store.settings.value.hiddenSentTo
        // noted first: one hidden here from now on goes up by itself (Store.pushHide), and isn't missed by what is read below
        if (sent != base) store.settings.update { it.copy(hiddenSentTo = base) }
        val mine = store.taste.value.hiddenVideos
        val up = if (sent == base && !(server.isEmpty() && bare(lib))) emptyList()
            else mine.filter { it !in server && Watched.isValidVideoId(it) }.takeLast((Store.MAX_HIDDEN - server.size).coerceAtLeast(0))
        store.pushHidden(up)
        val keep = server + up
        // brought back on another device: as an Undo here; one hidden here just now (not in what was read above) stays
        val gone = mine.filter { it !in keep && Watched.isValidVideoId(it) }.toSet()
        store.taste.update { t ->
            val here = t.hiddenVideos.toSet()
            val hidden = t.hiddenVideos.filter { it !in gone } + server.filter { it !in here }
            if (hidden == t.hiddenVideos) t else t.copy(hiddenVideos = hidden.takeLast(Store.MAX_HIDDEN))
        }
    }

    /** the whole library to the server, which merges it with its own (adds, never removes) */
    private suspend fun pushAll(base: String, s: Settings) {
        val l = store.lib.value
        if (l.subs.isEmpty() && l.hist.isEmpty() && l.wl.isEmpty() && l.likes.isEmpty() && l.playlists.isEmpty()) return
        val text = Transfer.exportFile(l, "tubehaus").second.decodeToString()
        val body = buildJsonObject { put("text", text) }
        try {
            PersonNet.post("$base/api/p/yt/import", body.toString(), headers(s))
        } catch (e: HttpError) {
            if (e.code != 400) throw e     // 400: nothing the server didn't have already
        }
    }

    /** after importing a file here: send it all over, then take the merged library back */
    fun importedLocally() {
        if (!connected) return
        scope.launch {
            runCatching { forThisPerson {
                mutex.withLock {
                    val s = store.settings.value
                    savedBase(s)?.let { pushAll(it, s) }
                }
                sync()
            } }
        }
    }

    /**
     * Checks the server, merges this device's library into it, then takes the merged library.
     * Returns null when it worked, or a short reason: "address", "login", "public", "notTubeHaus", "cert", "network: <why>".
     */
    suspend fun connect(address: String, user: String, pass: String, extra: String = store.settings.value.serverHeaders): String? =
        forThisPerson { connectNow(address, user, pass, extra) }

    private suspend fun connectNow(address: String, user: String, pass: String, extra: String): String? {
        val base = normalize(address) ?: return "address"
        // the certificates the user added vouch for this address from the first request on (not only once it is saved)
        Net.setCustomCerts(store.settings.value.serverCerts, base)
        return connectAs(base, store.settings.value.copy(server = base, serverUser = user.trim(), serverPass = pass, serverToken = "", serverHeaders = extra))
    }

    /**
     * Signing in on the server's own page in the browser, for single sign-on (Authentik, ...): the
     * server gives a code, [show] opens its page (and shows the code to check), someone signed in
     * there presses Allow, and this device gets a sign-in of its own. Ten minutes at most.
     */
    suspend fun connectInBrowser(address: String, name: String, extra: String = store.settings.value.serverHeaders,
                                 show: (url: String, code: String) -> Unit): String? = forThisPerson { inBrowserNow(address, name, extra, show) }

    private suspend fun inBrowserNow(address: String, name: String, extra: String, show: (url: String, code: String) -> Unit): String? {
        val base = normalize(address) ?: return "address"
        Net.setCustomCerts(store.settings.value.serverCerts, base)
        val proxy = ServerVideo.parseHeaders(extra)
        val h = try {
            storeJson.parseToJsonElement(PersonNet.get("$base/api/p/health", proxy + mapOf("Accept" to "application/json"))) as JsonObject
        } catch (e: Exception) {
            return reason(e)
        }
        if (h["ok"] != JsonPrimitive(true)) return "notTubeHaus"
        if (!h.at("app_sign_in").bool) return "noBrowserSignIn"
        val start = try {
            storeJson.parseToJsonElement(PersonNet.post("$base/api/p/auth/app/start", buildJsonObject { put("name", name) }.toString(),
                proxy + mapOf("Accept" to "application/json", "Content-Type" to "application/json"))) as JsonObject
        } catch (e: Exception) {
            return if (e is HttpError && e.code == 404) "noBrowserSignIn" else reason(e)
        }
        val code = start.at("code").str.orEmpty()
        show(base + start.at("path").str.orEmpty(), code.take(4) + "-" + code.drop(4))
        val token = withTimeoutOrNull(600_000) {
            var t = ""
            while (t.isEmpty()) {
                delay(2500)
                val r = try {
                    storeJson.parseToJsonElement(PersonNet.get("$base/api/p/auth/app/poll?c=$code", proxy + mapOf("Accept" to "application/json"))) as JsonObject
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is HttpError && e.code == 404) return@withTimeoutOrNull ""
                    continue
                }
                t = r.at("token").str.orEmpty()
            }
            t
        }
        if (token.isNullOrEmpty()) return "expired"
        return connectAs(base, store.settings.value.copy(server = base, serverUser = "", serverPass = "", serverToken = token, serverHeaders = extra))
    }

    private suspend fun connectAs(base: String, s: Settings): String? {
        val health = try {
            PersonNet.get("$base/api/p/health", headers(s))
        } catch (e: Exception) {
            return reason(e)
        }
        val h = runCatching { storeJson.parseToJsonElement(health) as JsonObject }.getOrNull()
            // a web page instead of JSON: not TubeHaus, or a login page the app can't fill in
            ?: return "notTubeHaus"
        if (h["ok"] != JsonPrimitive(true)) return "notTubeHaus"
        // a public instance that keeps no libraries (older than 3.1, or without accounts): its account (made on its
        // website) only lets the videos through, and the library stays on this device; one that keeps its accounts'
        // libraries syncs as any other server
        if (h.at("public").bool && !h.at("library_on_server").bool) {
            if (s.serverToken.isEmpty() && s.serverUser.isEmpty()) return "publicLogin"
            val who = try {
                (storeJson.parseToJsonElement(PersonNet.get("$base/api/p/auth/me", headers(s))) as JsonObject)["user"]
            } catch (e: Exception) {
                return reason(e)
            }
            if (who !is JsonPrimitive || !who.isString) return "login"
            store.queue.update { emptyList() }
            store.settings.update { s.copy(serverPublic = true, recHome = false, recLearn = true, recMerged = false, recAccount = null) }
            RecSync.restore(store)
            problem.value = ""
            return null
        }
        return mutex.withLock {
            try {
                val who = account(base, s)
                // the same account again (its sign-in ran out, a new password): what waits for it (a "Start over",
                // viewings, songs liked, channels and videos hidden meanwhile) still goes, and its recommendation state stays; nothing of another server's or account's
                val same = who != null && who == store.settings.value.recAccount && normalize(store.settings.value.server) == base
                pushAll(base, s)
                // (account() and an empty library can get here without a request that says the person changed)
                currentCoroutineContext().ensureActive()
                if (!same) store.music.update { it.copy(sentTo = "") }
                store.queue.update { q -> if (same) q.filter { it.path.startsWith("/yt/rec") || it.path == "/yt/mstate" || it.path == "/yt/block" || it.path == "/yt/hide" } else emptyList() }
                store.settings.update { if (same) s.copy(serverPublic = false) else s.copy(serverPublic = false, recHome = false, recLearn = true, recMerged = false, recAccount = who, blockedSentTo = "", hiddenSentTo = "") }
                if (!same) RecSync.restore(store)
                // (one the server can't take now waits, and the account's taste with it: RecSync.pulled)
                runCatching { flush(base) }
                pull(base)
                problem.value = ""
                null
            } catch (e: Exception) {
                reason(e)
            }
        }
    }

    /** the account [s] signs in to, as the server's /api/p/auth/me names it: "" on a server without accounts; null when it can't tell */
    private suspend fun account(base: String, s: Settings): String? = runCatching {
        val o = storeJson.parseToJsonElement(PersonNet.get("$base/api/p/auth/me", headers(s))) as JsonObject
        if (o["accounts"] == JsonPrimitive(false)) "" else (o["user"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }.getOrNull()

    /** another person on this device: their server (or none), nothing of the last one's sync state */
    fun personChanged() {
        val s = store.settings.value
        problem.value = if (s.server.isEmpty()) null else ""
        useSettings(s)
        looksAt = 0L
        syncedAt.value = 0
    }

    /** this device keeps its copy of the library and goes back to being on its own */
    fun disconnect() {
        store.settings.update { it.copy(server = "", serverUser = "", serverPass = "", serverToken = "", serverHeaders = "", serverPublic = false, recHome = false, recLearn = true, recMerged = false, recAccount = null, blockedSentTo = "", hiddenSentTo = "", serverName = "", serverLogo = "") }
        looksAt = 0L
        RecSync.restore(store)
        store.queue.update { emptyList() }
        problem.value = null
        syncedAt.value = 0
        store.music.update { it.copy(sentTo = "") }
    }

    private fun reason(e: Exception) = when {
        e is HttpError && (e.code == 401 || e.code == 403) -> "login"
        e is HttpError && e.code == 404 -> "notTubeHaus"
        e is kotlinx.serialization.SerializationException -> "notTubeHaus"
        // the server's certificate isn't one the device (or the certificates added for it) trusts
        causes(e).any { c -> c::class.simpleName.orEmpty().let { "SSLHandshake" in it || "CertPath" in it || "CertificateException" in it } ||
            c.message.orEmpty().let { "Trust anchor" in it || "certification path" in it || "not trusted" in it } } -> "cert"
        // what went wrong, shown under the message (a name that doesn't resolve, a refused connection, a timeout)
        else -> "network: " + causes(e).last().let { (it::class.simpleName ?: "") + (it.message?.let { m -> ": " + m.take(140) } ?: "") }
    }

    private fun causes(e: Throwable): List<Throwable> = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(8).toList()

    companion object {
        internal fun mergeServerPlaylists(
            server: Map<String, PlaylistData>,
            local: Map<String, PlaylistData>,
        ): Map<String, PlaylistData> = server.mapValues { (id, pl) ->
            if (!pl.music && local[id]?.music == true) pl.copy(music = true) else pl
        }

        private val addressPattern = Regex("""https?://(?:\[([0-9a-fA-F:.]+)\]|[^/\[\]?#:]+)(?::([0-9]+))?(?:[/?#].*)?""")
        private val hextet = Regex("[0-9a-fA-F]{1,4}")
        private val octet = Regex("0|[1-9][0-9]{0,2}")

        // A full IPv6 address occupies eight 16-bit groups. A single :: fills one or more groups.
        private fun validIpv6(literal: String): Boolean {
            val sides = literal.split("::")
            if (sides.size > 2) return false
            val groups = sides.filter { it.isNotEmpty() }.flatMap { it.split(':') }
            var count = groups.size
            for ((i, group) in groups.withIndex()) {
                if (hextet.matches(group)) continue
                // An IPv4 tail occupies the last two groups, even in a compressed address.
                if (i != groups.lastIndex || !literal.endsWith(group)) return false
                val bytes = group.split('.')
                if (bytes.size != 4 || bytes.any { !octet.matches(it) || it.toInt() > 255 }) return false
                count++
            }
            return if (sides.size == 2) count < 8 else count == 8
        }

        /** where the server's logo is: a whole address, or a path on the server itself; "" for anything else */
        fun logoUrl(base: String, logo: String): String = when {
            logo.startsWith("https://", true) || logo.startsWith("http://", true) -> logo
            logo.startsWith("/") && !logo.startsWith("//") -> base + logo
            else -> ""
        }

        /** "tube.example.com" or "https://tube.example.com/" → "https://tube.example.com"; null when it isn't an address */
        fun normalize(raw: String): String? {
            val address = raw.trim().trimEnd('/')
            if (address.isEmpty() || ' ' in address) return null
            val scheme = address.substringBefore("://", missingDelimiterValue = "").lowercase()
            val u = when (scheme) {
                "http", "https" -> scheme + address.substring(scheme.length)
                else -> "https://$address"
            }
            val match = addressPattern.matchEntire(u) ?: return null
            val literal = match.groups[1]?.value
            val port = match.groups[2]?.value
            if (port != null && (port.toIntOrNull() ?: 0) !in 1..65535) return null
            return u.takeIf { literal == null || validIpv6(literal) }
        }
    }
}
