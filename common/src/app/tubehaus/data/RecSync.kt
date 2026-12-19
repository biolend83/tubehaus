package app.tubehaus.data

import app.tubehaus.engine.HttpError
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.round

/**
 * Recommendations shared with the account on your own TubeHaus server, only while it has "Personal
 * recommendations" switched on and the main profile is in use. Then each viewing goes to the server
 * as a short note (through the same queue as the library), the server learns from all your devices,
 * and each sync brings its scores back here, where Home and Shorts are still ranked. Without a server,
 * or with the switch off, nothing here runs and the device learns on its own as always.
 * The first time, this device's own scores go up once (POST /yt/rec/merge; not while learning is off, here or for
 * the account): the server keeps its own and takes only what it lacks, at half weight. This device's taste is put
 * away meanwhile and comes back as it was when the sync ends.
 */
object RecSync {
    const val SIG = "/yt/rec/sig"
    const val RESET = "/yt/rec/reset"
    private const val CAP = 10.0
    private val UC = Regex("^UC[\\w-]{22}$")

    /** synced: a server, the main profile, and the account's "Personal recommendations" on */
    fun on(s: Settings) = s.server.isNotEmpty() && s.profile.isEmpty() && s.recHome
    /** synced, but the account learns nothing ("Learn from what I watch" off on the server) */
    fun paused(s: Settings) = on(s) && !s.recLearn

    /** a JSON true or false; not the text "true" */
    private fun flag(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun num(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

    /**
     * An export's "shorts" (the account's profile and switches), read without parsing the whole export a second time:
     * the server writes it last, so only the text after its key is read. Anything else (another order, a word
     * "shorts" in it): the whole export, once more. Null when there is none.
     */
    fun shorts(text: String): JsonObject? {
        val end = text.lastIndexOf('}')
        var i = text.lastIndexOf("\"shorts\"")
        var tries = 0
        while (i >= 0 && tries++ < 5) {
            val colon = i + 8 + text.substring(i + 8, minOf(text.length, i + 40)).let { it.length - it.trimStart().length }
            if (colon < end && text[colon] == ':') {
                val v = runCatching { storeJson.parseToJsonElement(text.substring(colon + 1, end)) }.getOrNull()
                if (v is JsonObject) return v
            }
            i = text.lastIndexOf("\"shorts\"", i - 1)
        }
        return (runCatching { storeJson.parseToJsonElement(text) }.getOrNull() as? JsonObject)?.get("shorts") as? JsonObject
    }

    /** the account's switches in an export's "shorts": home only when it says so, learn unless it says no */
    fun flags(sh: JsonObject?): Pair<Boolean, Boolean> = (flag(sh?.get("home")) == true) to (flag(sh?.get("learn")) != false)

    // ---------------------------------------------------------- signals
    /** one viewing as the server's /yt/rec/sig takes it; null when it can't count */
    fun event(v: Video, keywords: List<String>, watched: Double, length: Double, liked: Boolean, disliked: Boolean,
              short: Boolean, nowMs: Long = Sys.nowMs()): JsonObject? {
        if (!Watched.isValidVideoId(v.id)) return null
        val len = length.toLong().coerceIn(0, 86400)
        if (!short && len in 1..180) return null      // a Short opened as a video: the server leaves it out too
        return buildJsonObject {
            put("kind", if (short) "short" else "long")
            put("id", v.id)
            put("ev", "a:${v.id}:$nowMs")
            put("at", nowMs / 1000)
            if (v.channelId.startsWith("UC")) put("authorId", v.channelId)
            put("author", v.author.take(100))
            put("title", v.title.take(300))
            if (keywords.isNotEmpty()) put("keywords", JsonArray(keywords.take(15).map(::JsonPrimitive)))
            put("watched", round(watched.coerceIn(0.0, 86400.0) * 10) / 10)
            put("len", len)
            if (liked) put("liked", true)
            if (disliked) put("disliked", true)
        }
    }

    /**
     * [e] added to the queue: into the newest signal op when it has room (50 at most), wherever it is (a resume
     * point saved after it doesn't matter: each event has its own time), else as a new one; 10 ops at most
     */
    fun append(q: List<SyncOp>, e: JsonObject): List<SyncOp> {
        val i = q.indexOfLast { it.path == SIG }
        val evs = q.getOrNull(i)?.body?.get("events") as? JsonArray
        val out = if (evs != null && evs.size < 50) q.toMutableList().also { it[i] = batch(evs + e) } else q + batch(listOf(e))
        if (out.count { it.path == SIG } <= 10) return out
        val oldest = out.indexOfFirst { it.path == SIG }
        return out.filterIndexed { j, _ -> j != oldest }
    }

    private fun batch(evs: List<JsonElement>) = SyncOp(SIG, JsonObject(mapOf("events" to JsonArray(evs))))

    /** from Learn.learn: the viewing goes to the account too, once this device's taste has gone up */
    fun signal(store: Store, v: Video, keywords: List<String>, watched: Double, length: Double,
               liked: Boolean, disliked: Boolean, short: Boolean) {
        val s = store.settings.value
        if (!on(s) || !s.recMerged) return
        val e = event(v, keywords, watched, length, liked, disliked, short) ?: return
        store.queue.update { append(it, e) }
        store.onQueued?.invoke()
    }

    /**
     * from Learn.searched, with [kw] the words after the search: the account doesn't learn searches (no signal for
     * them), so while synced what each search added is kept apart too, the strongest 100, and each sync adds it to the
     * account's words ([takeOver]); added, not a floor, so what the account learns after the search still counts
     */
    fun searched(s: Settings, t: Taste, kw: Map<String, Double>, words: List<String>): Map<String, Double> {
        if (!on(s) || !s.recMerged) return t.searched
        val m = t.searched + words.associateWith { w ->
            minOf(2 * CAP, (t.searched[w] ?: 0.0) + maxOf(0.0, (kw[w] ?: 0.0) - (t.kw[w] ?: 0.0)))
        }
        return if (m.size > 100) m.entries.sortedByDescending { it.value }.take(100).associate { it.key to it.value } else m
    }

    /** the reset got to the account: what still waits was watched after it (reset dropped the rest), so it counts from now */
    fun resetSent(store: Store, nowSec: Long = Sys.nowMs() / 1000) = store.queue.update { q ->
        q.map { op ->
            val evs = op.body["events"] as? JsonArray
            if (op.path != SIG || evs == null) op
            else batch(evs.map { e -> if (e is JsonObject && (num(e["at"]) ?: 0.0) < nowSec) JsonObject(e + ("at" to JsonPrimitive(nowSec))) else e })
        }
    }

    // ---------------------------------------------------------- switches
    /** goes up with each answer about the switches: an export read before that one is out of date */
    private val answers = MutableStateFlow(0)
    fun answers() = answers.value

    /** the account's switches as the server said them; true when "Personal recommendations" just came on */
    fun mirror(store: Store, o: JsonObject): Boolean {
        answers.update { it + 1 }
        val home = flag(o["home"])
        val learn = flag(o["learn"])
        val was = store.settings.value.recHome
        if (home == false) stop(store)
        else store.settings.update { it.copy(recHome = home ?: it.recHome, recLearn = learn ?: it.recLearn) }
        return home == true && !was
    }

    /** off (or never on): the device learns on its own again, from its own taste */
    private fun stop(store: Store) {
        store.queue.update { q -> q.filter { it.path != SIG } }
        store.settings.update { it.copy(recHome = false, recLearn = true, recMerged = false) }
        restore(store)
    }

    /** the sync ended (switched off, another server, disconnected): the main profile's own taste back, as it was put away */
    fun restore(store: Store, now: Long = Sys.nowMs() / 1000) {
        val own = store.ownTaste.value ?: return
        // what was seen stays joined, and what is only kept here (related videos, hidden ones, times of day) as it is;
        // it fades from now on: put away, it didn't age, and the times of day already did against the account's;
        // the searches made meanwhile went with the account's words, so they go with them
        // (a hidden channel keeps its name, for the list of them: one hidden on another device has no score here)
        fun back(t: Taste) = t.copy(ch = own.ch, kw = own.kw, names = own.names + t.names.filterKeys { it in t.hiddenChannels },
            searched = emptyMap(), decayed = now, resetAt = -1)
        // the main profile is in use, or waits while another one is
        if (store.settings.value.profile.isEmpty()) store.taste.update(::back)
        else store.profiles.update { m -> m[""]?.let { m + ("" to back(it)) } ?: m }
        store.ownTaste.update { null }
    }

    /** the account's switches (GET /yt/rec); null on a server without them, or when it can't be reached */
    suspend fun get(store: Store, sync: ServerSync): JsonObject? = sync.forThisPerson { getNow(store, sync) }

    private suspend fun getNow(store: Store, sync: ServerSync): JsonObject? {
        val (base, h) = sync.endpoint() ?: return null
        val o = runCatching { storeJson.parseToJsonElement(PersonNet.get("$base/api/p/yt/rec", h)) as? JsonObject }.getOrNull()
        if (o == null || flag(o["learn"]) == null) return null
        if (mirror(store, o)) sync.refreshSoon()
        return o
    }

    /** changes the account's switches on the server; false when it didn't take it */
    suspend fun set(store: Store, sync: ServerSync, learn: Boolean? = null, home: Boolean? = null): Boolean =
        sync.forThisPerson { setNow(store, sync, learn, home) }

    private suspend fun setNow(store: Store, sync: ServerSync, learn: Boolean?, home: Boolean?): Boolean {
        val (base, h) = sync.endpoint() ?: return false
        val body = buildJsonObject {
            learn?.let { put("learn", it) }
            home?.let { put("home", it) }
        }
        val o = runCatching { storeJson.parseToJsonElement(PersonNet.post("$base/api/p/yt/rec", body.toString(), h)) as? JsonObject }.getOrNull()
        if (o == null || flag(o["learn"]) == null) return false
        // just switched on: the next sync sends this device's taste up and takes the account's
        if (mirror(store, o)) sync.refreshSoon()
        return true
    }

    /** "Start over" while synced: the account starts over too (queued, so it gets there offline as well) */
    fun reset(store: Store) {
        if (!on(store.settings.value)) return
        // this device's own taste, put away, is forgotten too: nothing comes back when the sync ends
        store.ownTaste.update { it?.let { Taste() } }
        store.queue.update { q -> q.filter { it.path != SIG && it.path != RESET } + SyncOp(RESET, JsonObject(emptyMap()), "rec:reset") }
        store.onQueued?.invoke()
    }

    // ---------------------------------------------------------- taking the account's taste
    /**
     * after each pull: the switches, the first merge, then the account's scores in place of this device's;
     * [asOf] is answers() from before the export was read. True when this device's taste just went up:
     * the caller reads the export again, to take what the server made of it.
     */
    suspend fun pulled(store: Store, base: String, headers: Map<String, String>, sh: JsonObject?, asOf: Int = answers()): Boolean {
        // switched while it was on its way (say off, just now): what the server said then wins, the next pull brings the rest
        if (asOf != answers()) return false
        val (home, learn) = flags(sh)
        if (!home || sh == null) { stop(store); return false }
        store.settings.update { it.copy(recHome = true, recLearn = learn) }
        val s = store.settings.value
        // another profile, or signals (or a reset) still on their way: the next pull
        if (!on(s) || store.queue.value.any { it.path.startsWith("/yt/rec") }) return false
        if (!s.recMerged) {
            // nothing goes up from a device that doesn't learn (here, or the account's own switch)
            val body = if (s.learnOff || s.historyOff || !s.recLearn) null else mergeBody(store.ownTaste.value ?: store.taste.value)
            var sent = false
            if (body != null) {
                try {
                    PersonNet.post("$base/api/p/yt/rec/merge", body.toString(), headers)
                    sent = true
                } catch (e: HttpError) {
                    if (e.code == 401 || e.code == 403) throw e
                    // the server's trouble: again with the next pull
                    if (e.code == 429 || e.code !in 400..499) return false
                    // switched off there meanwhile (409), a server without it (404), or refused: the account's taste is used
                }
                // switched while it was on its way: what the server said then wins
                if (asOf != answers()) return false
            }
            store.settings.update { it.copy(recMerged = true) }
            if (sent) return true
            // another profile picked meanwhile: that one is in use, the next pull takes the account's
            if (!on(store.settings.value)) return false
        }
        // the first time: this device's own taste is put away, to come back when the sync ends
        if (store.ownTaste.value == null) store.ownTaste.update { own(store.taste.value) }
        store.taste.update { takeOver(it, sh, Sys.nowMs() / 1000) }
        return false
    }

    /** what of a taste is the account's while synced */
    private fun own(t: Taste) = Taste(ch = t.ch, kw = t.kw, names = t.names, decayed = t.decayed)

    private fun scores(e: JsonElement?, ok: (String) -> Boolean): Map<String, Double> =
        (e as? JsonObject).orEmpty().mapNotNull { (k, v) -> num(v)?.takeIf { ok(k) }?.let { k to it.coerceIn(-CAP, CAP) } }.toMap()

    private fun channel(k: String) = UC.matches(k)
    // (the server's genre: words are for the web's Shorts; its tags keep a few that say nothing about a video)
    private fun word(k: String) = k.length in 1..60 && !k.startsWith("genre:") && k !in Learn.STOP

    /** what was seen here and there, the newest 3000 */
    private fun seen(mine: Map<String, Long>, e: JsonElement?): Map<String, Long> {
        val m = mine.toMutableMap()
        for ((k, v) in (e as? JsonObject).orEmpty()) {
            val at = num(v)?.toLong() ?: continue
            if (Watched.isValidVideoId(k)) m[k] = maxOf(m[k] ?: 0L, at)
        }
        return if (m.size > 3000) m.entries.sortedByDescending { it.value }.take(3000).associate { it.key to it.value } else m
    }

    private fun names(e: JsonElement?, keys: Set<String>): Map<String, String> =
        (e as? JsonObject).orEmpty().mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.takeIf { it.isString && k in keys }?.let { k to it.content.take(100) }
        }.toMap()

    /**
     * the account's channels, words and names in place of this device's, with what this device's searches added on
     * top (up to 4, as Learn.searched does, never lowering one); what was seen is joined; the rest stays. What only
     * this device keeps (times of day, searches) fades until the account's time, so it fades as it does without the
     * sync, and goes when the account started over since the last sync (from another device or the web).
     */
    fun takeOver(t: Taste, sh: JsonObject, now: Long): Taste {
        val ch = scores(sh["ch"], ::channel)
        val at = maxOf(num(sh["decayed"])?.toLong() ?: now, t.decayed)
        val f = if (t.decayed == 0L) 1.0 else Learn.fade((at - t.decayed) / 86400.0)
        fun aged(m: Map<String, Double>) = if (f == 1.0) m else m.mapValues { it.value * f }.filterValues { abs(it) >= 0.05 }
        // (-1: the first sync, which only notes when the account last started over)
        val resetAt = num(sh["resetAt"])?.toLong() ?: 0L
        val over = t.resetAt in 0 until resetAt
        val searched = if (over) emptyMap() else aged(t.searched)
        val kw = scores(sh["kw"], ::word).toMutableMap()
        for ((w, b) in searched) if (word(w)) kw[w] = (kw[w] ?: 0.0).let { s -> minOf(s + b, maxOf(s, 4.0)) }
        // (the hidden channels' names stay, for the list of them: the account's only name the channels it scores)
        val hidden = t.hiddenChannels.toSet()
        return t.copy(ch = ch, kw = kw, names = t.names.filterKeys { it in hidden } + names(sh["names"], ch.keys), seen = seen(t.seen, sh["seen"]),
            kwTime = if (over) emptyMap() else t.kwTime.mapValues { aged(it.value) }, searched = searched, decayed = at,
            resetAt = maxOf(resetAt, t.resetAt))
    }

    /**
     * This device's scores as the server's /yt/rec/merge takes them: channels and words it can learn, the strongest
     * 300 and 500 (as many as it keeps), and the channels' names; null when there is nothing to send.
     */
    fun mergeBody(t: Taste): JsonObject? {
        fun top(m: Map<String, Double>, ok: (String) -> Boolean, keep: Int) = m.entries
            .filter { ok(it.key) && it.value.isFinite() }.sortedByDescending { abs(it.value) }.take(keep)
            .associate { it.key to JsonPrimitive(it.value.coerceIn(-CAP, CAP)) }
        val ch = top(t.ch, ::channel, 300)
        val kw = top(t.kw, ::word, 500)
        if (ch.isEmpty() && kw.isEmpty()) return null
        return buildJsonObject {
            put("ch", JsonObject(ch))
            put("kw", JsonObject(kw))
            put("names", JsonObject(ch.keys.mapNotNull { k -> t.names[k]?.let { k to JsonPrimitive(it.take(100)) } }.toMap()))
        }
    }
}
