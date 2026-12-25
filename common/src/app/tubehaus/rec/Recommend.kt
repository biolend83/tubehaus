package app.tubehaus.rec

import app.tubehaus.patch.Patchable
import app.tubehaus.data.Library
import app.tubehaus.data.Meta
import app.tubehaus.data.MusicData
import app.tubehaus.data.RecSync
import app.tubehaus.data.Store
import app.tubehaus.data.Sub
import app.tubehaus.data.Taste
import app.tubehaus.data.storeJson
import kotlinx.serialization.Serializable
import app.tubehaus.data.meta
import app.tubehaus.engine.ChannelPage
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.feedAge
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import app.tubehaus.engine.Sys
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.random.Random

// The recommendation engine. It runs entirely on this device: it learns from what you watch,
// how much of it, what you like, dislike, skip and hide, and keeps a score per channel and per
// keyword (a video's tags and #hashtags). Nothing is sent anywhere, unless you connect your own
// TubeHaus server and switch on Personal recommendations for your account there (data/RecSync.kt).
// Settings shows everything it learned and can wipe it.
//
// Home is built from candidate pools (videos related to what you watched, new uploads from
// your subscriptions, searches for the words you like, topics you picked, channels that keep
// showing up beside yours) ranked by those scores, with a few slots kept for something new so
// the feed doesn't collapse into one topic.
//
// It also learns title words as well as tags, tastes by the time of day and week, a rotating choice of
// which interests to search, neighbour channels, searches as a light signal, a limit per topic,
// a relevance floor once the profile knows enough, and fatigue after a binge of one channel.

private const val DECAY = 0.98          // per day: old tastes fade
private const val CAP = 10.0
private const val SHORT_MAX = 180       // seconds: what counts as a Short among search results

private fun now() = Sys.nowMs() / 1000

object Learn {
    /** words that say nothing about a video (data/RecSync leaves them out of what the server learned too) */
    internal val STOP = setOf("shorts", "short", "youtubeshorts", "viral", "fyp", "trending", "video", "youtube", "new", "official")

    /** Words that describe a video: its tags and the #hashtags in its title. */
    @Patchable
    fun tokens(title: String, keywords: List<String> = emptyList()): List<String> {
        val tags = Regex("#([^\\s#]{2,40})").findAll(title).map { it.groupValues[1] }.toList()
        return (keywords.take(15) + tags).map { it.trim().lowercase().removePrefix("#") }
            .filter { it.length in 2..40 && it !in STOP }.distinct().take(20)
    }

    /** words every kind of title uses: never a taste of their own */
    private val GENERIC = setOf(
        "the", "and", "for", "with", "you", "your", "this", "that", "from", "are", "was", "how", "what", "why", "who", "when",
        "best", "top", "full", "part", "episode", "ep", "vs", "feat", "ft", "live", "music", "mv", "lyrics", "lyric", "audio",
        "hd", "4k", "1080p", "2024", "2025", "2026", "2027", "day", "time", "first", "last", "most", "ever", "all", "can", "will",
        "about", "just", "out", "not", "but", "one", "two", "my", "me", "we", "our", "his", "her", "they", "it", "is", "in", "on",
        "of", "to", "a", "an", "at", "by", "or", "be", "do", "so", "no", "up", "if", "as",
        "공식", "영상", "라이브", "풀버전", "하이라이트", "모음", "최신", "오늘", "이번", "그리고", "진짜", "너무", "정말", "가장",
        "하는", "있는", "없는", "되는", "하기", "보기", "합니다", "입니다", "ㅋㅋ", "ㅋㅋㅋ", "eng", "sub", "kor",
    )
    /** Korean particles: "아이유의", "아이유를" are "아이유" */
    private val PARTICLES = listOf("에서", "으로", "까지", "부터", "에게", "한테", "의", "를", "을", "이", "가", "은", "는", "에", "와", "과", "도", "로")

    /**
     * The runs of letters and digits in [s]. Not a Regex with p{L} classes: Kotlin/Native (the iPhone
     * and iPad app) has none and throws "No such character class" (#79, as #67 before it).
     */
    fun letterRuns(s: String): List<String> {
        val out = ArrayList<String>()
        val b = StringBuilder()
        for (c in s) if (c.isLetterOrDigit()) b.append(c) else if (b.isNotEmpty()) { out += b.toString(); b.clear() }
        if (b.isNotEmpty()) out += b.toString()
        return out
    }

    /** A title's own words, for the videos without tags: lower case, particles and everyday words left out. */
    fun words(title: String): List<String> =
        title.lowercase().replace(Regex("#[^\\s#]+"), " ").let(::letterRuns).asSequence()
            .map { w ->
                val hangul = w.any { it in '\uAC00'..'\uD7A3' }
                if (!hangul) w else PARTICLES.firstOrNull { w.length > it.length + 1 && w.endsWith(it) }?.let { w.dropLast(it.length) } ?: w
            }
            .filter { it.length >= 2 && it !in GENERIC && it !in STOP && !it.all(Char::isDigit) }
            .distinct().take(12).toList()

    /** the part of the week now: weekday or weekend, morning, afternoon, evening or night */
    fun bucket(): String {
        val h = Sys.hour()
        val d = Sys.today().split('-').mapNotNull { it.toIntOrNull() }
        val dow = if (d.size == 3) {
            // Sakamoto's method: 0 Sunday .. 6 Saturday
            val t = intArrayOf(0, 3, 2, 5, 0, 3, 5, 1, 4, 6, 2, 4)
            val y = if (d[1] < 3) d[0] - 1 else d[0]
            (y + y / 4 - y / 100 + y / 400 + t[d[1] - 1] + d[2]) % 7
        } else 1
        val part = when (h) { in 6..11 -> "m"; in 12..17 -> "a"; in 18..23 -> "e"; else -> "n" }
        return (if (dow == 0 || dow == 6) "we" else "wd") + part
    }

    /** A search: its words count a little as an interest, now and at this time of day. */
    /** "Don't learn from what I watch" (or history off, or the account's switch while synced): nothing is learned, from any screen (#153) */
    private fun off(store: Store) = store.incognito.value || store.settings.value.let { it.learnOff || it.historyOff || RecSync.paused(it) }

    fun searched(store: Store, q: String) {
        if (off(store)) return
        val ws = words(q).take(5)
        if (ws.isEmpty()) return
        val b = bucket()
        store.taste.update { t ->
            val kw = t.kw.toMutableMap()
            for (w in ws) kw[w] = minOf(4.0, maxOf(0.0, kw[w] ?: 0.0) + 0.6)
            val bt = (t.kwTime[b] ?: emptyMap()).toMutableMap()
            for (w in ws) bt[w] = minOf(4.0, (bt[w] ?: 0.0) + 0.4)
            t.copy(kw = kw, kwTime = t.kwTime + (b to bt), searched = RecSync.searched(store.settings.value, t, kw, ws))
        }
    }

    /** How much one viewing says you liked it: skipped < 0 < watched < finished < replayed < liked. */
    @Patchable
    fun engagement(watched: Double, length: Double, liked: Boolean = false, disliked: Boolean = false): Double {
        val len = length.coerceAtLeast(1.0)
        val ratio = watched.coerceAtLeast(0.0) / len
        var e = when {
            watched < 2 || ratio < 0.15 -> -0.8
            ratio < 0.5 -> 0.2
            ratio < 0.85 -> 0.6
            else -> 1.0 + 0.5 * minOf(3, if (ratio >= 2) ratio.toInt() - 1 else 0)
        }
        if (liked) e += 2.0
        if (disliked) e -= 3.0
        return e
    }

    private fun decayed(t: Taste): Taste {
        val days = (now() - (if (t.decayed == 0L) now() else t.decayed)) / 86400.0
        if (days < 0.25) return if (t.decayed == 0L) t.copy(decayed = now()) else t
        val f = DECAY.pow(days)
        fun m(x: Map<String, Double>) = x.mapValues { it.value * f }.filterValues { abs(it) >= 0.05 }
        return t.copy(ch = m(t.ch), kw = m(t.kw), kwTime = t.kwTime.mapValues { m(it.value) }, searched = m(t.searched), decayed = now())
    }

    /** what is left of a score after [days] (data/RecSync ages what only this device keeps with it) */
    internal fun fade(days: Double) = DECAY.pow(days)

    /** Learn from one viewing. [short]: also remember it as seen so it doesn't come back. */
    fun learn(store: Store, v: Video, keywords: List<String>, watched: Double, length: Double,
              liked: Boolean = false, disliked: Boolean = false, short: Boolean = false) {
        if (off(store)) return
        RecSync.signal(store, v, keywords, watched, length, liked, disliked, short)
        val e = engagement(watched, length, liked, disliked)
        val toks = tokens(v.title, keywords)
        // the title's words count too, less than the tags (most videos found in lists have no tags)
        val ws = words(v.title).filter { it !in toks }
        val b = bucket()
        store.taste.update { t0 ->
            val t = decayed(t0)
            val ch = t.ch.toMutableMap()
            val names = t.names.toMutableMap()
            if (v.channelId.startsWith("UC")) {
                ch[v.channelId] = ((ch[v.channelId] ?: 0.0) + e).coerceIn(-CAP, CAP)
                names[v.channelId] = v.author.take(100)
            }
            val kw = t.kw.toMutableMap()
            for (k in toks) kw[k] = ((kw[k] ?: 0.0) + e * 0.5).coerceIn(-CAP, CAP)
            for (k in ws) kw[k] = ((kw[k] ?: 0.0) + e * 0.2).coerceIn(-CAP, CAP)
            // the same words by the time of the week: what you watch on weekday mornings, on weekend nights...
            val bt = (t.kwTime[b] ?: emptyMap()).toMutableMap()
            for (k in toks + ws) bt[k] = ((bt[k] ?: 0.0) + e * 0.4).coerceIn(-CAP, CAP)
            val seen = if (short) (t.seen + (v.id to now())).let { s ->
                if (s.size > 3000) s.entries.sortedByDescending { it.value }.take(3000).associate { it.key to it.value } else s
            } else t.seen
            fun trim(x: Map<String, Double>, keep: Int) =
                if (x.size > keep) x.entries.sortedByDescending { abs(it.value) }.take(keep).associate { it.key to it.value } else x
            val chT = trim(ch, 400)
            // (a hidden channel keeps its name, for the list of them: one hidden on another device has no score here)
            val hidden = t.hiddenChannels.toSet()
            t.copy(ch = chT, kw = trim(kw, 900), seen = seen, names = names.filterKeys { it in chT || it in hidden },
                kwTime = t.kwTime + (b to trim(bt, 150)))
        }
    }

    /**
     * Taste from an imported history, newest first: how often each channel and title word is in the latest [MOST] videos.
     * Weaker than what is watched here, and only where nothing is known yet, so importing twice changes nothing.
     */
    fun fromHistory(store: Store, hist: List<Meta>) {
        if (off(store) || RecSync.on(store.settings.value) || hist.size < 5) return
        val (ch, kw) = historyTaste(hist)
        val names = hist.take(MOST).filter { it.authorId in ch }.associate { it.authorId to it.author.take(100) }
        store.taste.update { t -> t.copy(ch = ch + t.ch, kw = kw + t.kw, names = names + t.names) }
    }
    private const val MOST = 1000

    internal fun historyTaste(hist: List<Meta>): Pair<Map<String, Double>, Map<String, Double>> {
        val vs = hist.take(MOST)
        val ch = vs.filter { it.authorId.startsWith("UC") }.groupingBy { it.authorId }.eachCount().filterValues { it >= 2 }
            .entries.sortedByDescending { it.value }.take(200).associate { it.key to minOf(4.0, 0.4 * it.value) }
        val kw = vs.flatMap { (words(it.title) + tokens(it.title)).distinct() }.groupingBy { it }.eachCount().filterValues { it >= 3 }
            .entries.sortedByDescending { it.value }.take(300).associate { it.key to minOf(3.0, 0.15 * it.value) }
        return ch to kw
    }

    /** Explicit signals from buttons. */
    fun nudgeChannel(store: Store, channelId: String, name: String, by: Double) = store.taste.update { t ->
        t.copy(ch = t.ch + (channelId to ((t.ch[channelId] ?: 0.0) + by).coerceIn(-CAP, CAP)), names = t.names + (channelId to name))
    }

    /** Settings → Your interests: [picked] liked as at the start, the other starter [all] topics forgotten */
    fun setTopics(store: Store, picked: List<String>, all: List<String>) = store.taste.update { t ->
        val gone = all.map { it.lowercase() }.filter { a -> picked.none { it.lowercase() == a } }.toSet()
        t.copy(kw = (t.kw - gone) + picked.associate { it.lowercase() to maxOf(2.0, t.kw[it.lowercase()] ?: 0.0) })
    }

    fun pickTopics(store: Store, topics: List<String>) = store.taste.update { t ->
        t.copy(kw = t.kw + topics.associate { it.lowercase() to maxOf(2.0, t.kw[it.lowercase()] ?: 0.0) })
    }

    fun rememberRelated(store: Store, id: String, related: List<Video>) = store.taste.update { t ->
        val m = (t.related - id) + (id to related.filter { !it.short && !it.live }.take(20).map { it.meta() })
        t.copy(related = if (m.size > 40) m.entries.toList().takeLast(40).associate { it.key to it.value } else m)
    }

    fun notInterested(store: Store, v: Video, channel: Boolean) {
        store.taste.update { t ->
            // (as many channels and videos as the server keeps: a list that came from it isn't cut down by the next one hidden here)
            if (channel) t.copy(hiddenChannels = (t.hiddenChannels + v.channelId).distinct().takeLast(Store.MAX_BLOCKED),
                ch = t.ch + (v.channelId to -CAP))
            else t.copy(hiddenVideos = (t.hiddenVideos + v.id).distinct().takeLast(Store.MAX_HIDDEN),
                ch = if (v.channelId.isEmpty()) t.ch else t.ch + (v.channelId to ((t.ch[v.channelId] ?: 0.0) - 1.5).coerceIn(-CAP, CAP)))
        }
        // a connected server hides the channel, or the video, on every device (#622)
        if (channel) store.pushBlock(v.channelId, v.author, true) else store.pushHide(v.id, true)
    }

    /** Undo of [notInterested]: the video (or channel) as [before] had it; what was learned since stays */
    fun undoNotInterested(store: Store, v: Video, channel: Boolean, before: Taste) {
        store.taste.update { t ->
            val ch = if (v.channelId.isEmpty()) t.ch else before.ch[v.channelId]?.let { t.ch + (v.channelId to it) } ?: (t.ch - v.channelId)
            if (channel) t.copy(hiddenChannels = t.hiddenChannels - v.channelId, ch = ch)
            else t.copy(hiddenVideos = t.hiddenVideos - v.id, ch = ch)
        }
        if (channel) store.pushBlock(v.channelId, v.author, false) else store.pushHide(v.id, false)
    }

    fun reset(store: Store) = store.taste.update { Taste() }
}

/**
 * Settings → Keep music apart: what was learned from songs before the switch was turned on doesn't count for Home
 * either (Discord: one had to start over to get them off it). Nothing learned is deleted, so the switch turned off
 * brings it back. [keep]: words that stay whatever the songs are called (the starter topics).
 */
internal class Songs(music: MusicData, private val lib: Library, private val keep: Set<String> = emptySet()) {
    private val known = music.recent + music.liked + music.saved
    private val ids = known.mapTo(HashSet()) { it.id }
    private val artists = known.mapNotNullTo(HashSet()) { it.artistId.ifEmpty { null } }

    /** a song from the Music tab, or one of its artists' own song channel's */
    fun has(id: String, channel: String, author: String) = id in ids || topic(author) || channel in artists
    fun has(v: Video) = has(v.id, v.channelId, v.author)

    /** [t] without the songs, their artists and the words only they have; a dislike and a subscription stay */
    fun outOf(t: Taste): Taste {
        val (songs, videos) = lib.hist.take(2000).partition { has(it.id, it.authorId, it.author) }
        val words = HashSet<String>()
        for (s in known) words += Learn.words(s.title + " " + s.artist)
        for (s in songs) words += Learn.words(s.title + " " + s.author.removeSuffix(" - Topic"))
        for (v in videos) words -= Learn.words(v.title).toSet()
        words -= keep
        words -= t.searched.keys
        fun kw(m: Map<String, Double>) = m.filter { (k, x) -> x <= 0 || k !in words }
        return t.copy(
            ch = t.ch.filter { (c, x) -> x <= 0 || c in lib.subs || c !in artists && !topic(t.names[c].orEmpty()) },
            kw = kw(t.kw), kwTime = t.kwTime.mapValues { kw(it.value) },
            related = (t.related - ids - songs.map { it.id }.toSet()).mapValues { (_, l) -> l.filter { !has(it.id, it.authorId, it.author) } },
        )
    }

    private fun topic(author: String) = author.endsWith(" - Topic") || author.endsWith(" - 주제")
}

/**
 * Taste profiles: separate sets of what was learned, say one for machining videos, one for
 * documentaries and one for music, switched from Home. The one in use is store.taste, so learning
 * and ranking work unchanged; the others wait in store.profiles. What you hid and the Shorts
 * already shown count for every profile. Each profile has its own watch history and resume points
 * (Continue watching); subscriptions, playlists, Watch later and likes belong to the person.
 */
object Profiles {
    fun active(store: Store): String = store.settings.value.profile

    /** the main profile ("") first, then the others by name */
    fun names(store: Store): List<String> =
        listOf("") + (store.profiles.value.keys + active(store)).filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() }

    fun switch(store: Store, name: String) {
        val from = active(store)
        if (name == from) return
        val cur = store.taste.value
        val stored = store.profiles.value[name]
        val next = stored ?: Taste()
        val lib = store.lib.value
        store.profiles.update {
            it - name + (from to cur.copy(seen = emptyMap(), hiddenVideos = emptyList(), hiddenChannels = emptyList(),
                hist = lib.hist, pos = lib.pos, ownHist = true))
        }
        store.taste.update {
            next.copy(seen = cur.seen, hiddenVideos = cur.hiddenVideos, hiddenChannels = cur.hiddenChannels,
                hist = emptyList(), pos = emptyMap(), ownHist = false)
        }
        // its history comes in: a new profile starts with none; one put away before profiles had their own keeps today's
        if (stored == null || stored.ownHist) store.lib.update { it.copy(hist = next.hist, pos = next.pos) }
        store.settings.update { it.copy(profile = name) }
    }

    /** false when the name is taken or empty */
    fun rename(store: Store, old: String, new: String): Boolean {
        val n = new.trim()
        if (old.isEmpty() || n.isEmpty() || n in names(store)) return false
        if (old == active(store)) store.settings.update { it.copy(profile = n) }
        else store.profiles.update { m -> m[old]?.let { (m - old) + (n to it) } ?: m }
        return true
    }

    fun delete(store: Store, name: String) {
        if (name.isEmpty()) return
        if (name == active(store)) switch(store, "")
        store.profiles.update { it - name }
    }

    @Serializable
    private class ProfileFile(val tubehaus: String, val version: Int, val name: String, val taste: Taste)

    /**
     * A profile as a file to keep or give to someone: only the channel and topic scores and the
     * channel names. No history, no related videos, nothing you hid.
     */
    fun export(store: Store, name: String): Pair<String, ByteArray> {
        val t = if (name == active(store)) store.taste.value else store.profiles.value[name] ?: Taste()
        val clean = Taste(ch = t.ch, kw = t.kw, names = t.names.filterKeys { it in t.ch })  // no history: it's yours
        val slug = buildString {
            for (c in name.ifEmpty { "main" }) if (c.isLetterOrDigit() || c == '_' || c == '-') append(c) else if (lastOrNull() != '-') append('-')
        }.trim('-').ifEmpty { "profile" }
        val json = storeJson.encodeToString(ProfileFile.serializer(), ProfileFile("profile", 1, name, clean))
        return "tubehaus-profile-$slug.json" to json.encodeToByteArray()
    }

    /** Adds the profile in [text] next to the others (not switched to); its name, or null when it isn't a profile file. */
    fun import(store: Store, text: String, mainName: String): String? {
        val f = runCatching { storeJson.decodeFromString(ProfileFile.serializer(), text) }.getOrNull() ?: return null
        if (f.tubehaus != "profile" || f.taste.ch.isEmpty() && f.taste.kw.isEmpty()) return null
        val base = f.name.trim().take(40).ifEmpty { mainName }
        val taken = names(store)
        var n = base
        var i = 2
        while (n in taken) n = "$base (${i++})"
        val t = f.taste
        store.profiles.update {
            it + (n to Taste(
                ch = t.ch.mapValues { (_, v) -> v.coerceIn(-CAP, CAP) },
                kw = t.kw.entries.take(2000).associate { (k, v) -> k to v.coerceIn(-CAP, CAP) },
                names = t.names.filterKeys { it in t.ch },
                ownHist = true,  // someone else's profile starts with no history here
            ))
        }
        return n
    }
}

/** New uploads of every subscription, from their RSS feeds (fast, no API quota, no account). */
private const val LIVE_ASK_MAX = 20
private const val LIVE_PER_CHANNEL = 3

/**
 * [weak]: a device with little memory (a Fire TV stick, #626): fewer feeds at once, and the live tabs, the heaviest
 * pages, not before a first full read is done. [readFeed] and [readLiveTab] are YouTube's, or a test's.
 */
class Feed(
    private val store: Store,
    private val weak: Boolean = false,
    private val readFeed: suspend (String) -> List<Video> = { YouTube.feed(it) },
    private val readLiveTab: suspend (String) -> ChannelPage = { YouTube.channel(it, YouTube.Tab.LIVE) },
) {
    private val cache = Sys.concurrentMap<String, Pair<Long, List<Video>>>()
    @Volatile var updated = 0L
        private set
    @Volatile private var run = 0

    /** another person's subscriptions from now on: the last full read isn't of theirs, nor is one still on its way */
    fun startOver() { run++; updated = 0L }

    suspend fun channel(cid: String, maxAge: Long = 900): List<Video> {
        cache[cid]?.let { (t, v) -> if (now() - t < maxAge) return v }
        return try {
            readFeed(cid).also { cache[cid] = now() to it }
        } catch (e: Exception) {
            cache[cid]?.second ?: emptyList()
        }
    }

    private class Reading(val run: Int, val cids: Set<String>, val force: Boolean, val job: Deferred<List<Video>>)
    private val lock = Mutex()
    @Volatile private var reading: Reading? = null
    // a read goes on when the screen that asked is left: whoever asks next takes it up
    private val scope = CoroutineScope(SupervisorJob() + Sys.IO)

    /**
     * Every subscription's new uploads. Callers at the same time share one read: at start Home and the TV's
     * subscription row (or a phone's bell) each read all of them side by side, twice 500 feeds on a TV stick that ran
     * out of memory (#626). A forced read doesn't take up one that may use older feeds.
     */
    suspend fun all(force: Boolean = false): List<Video> {
        val r = lock.withLock {
            val subs = store.lib.value.subs
            val mine = run
            reading?.takeIf { it.job.isActive && it.run == mine && (it.force || !force) && it.cids == subs.keys }
                ?: Reading(mine, subs.keys, force, scope.async { read(subs, force, mine) }).also { n ->
                    reading = n
                    // its answer, thousands of videos, isn't kept here once everyone has it
                    n.job.invokeOnCompletion { scope.launch { lock.withLock { if (reading === n) reading = null } } }
                }
        }
        return r.job.await()
    }

    private suspend fun read(subs: Map<String, Sub>, force: Boolean, mine: Int): List<Video> {
        val first = updated == 0L
        val gate = Semaphore(if (weak) 3 else 8)
        val lists = coroutineScope {
            subs.keys.map { cid -> async { gate.withPermit { channel(cid, if (force) 60 else 900) } } }.awaitAll()
        }
        // a weak device asks them from its second read on, through the same gate of 3
        if (!weak || !first) lives(subs.keys.toList(), gate)
        if (run == mine) updated = now()
        Lengths.feedRead()
        return withLive(lists.flatten().sortedByDescending { it.publishedAt }, subs.keys).map { v ->
            // the feed has no avatar; the subscription remembers one
            if (v.avatar.isEmpty()) v.copy(avatar = subs[v.channelId]?.thumb ?: "") else v
        }
    }

    // ---- live now (#237): RSS lists a channel's 15 newest uploads, so a stream that began hours or days ago
    // (a 24/7 radio, a news channel's live desk) isn't in it, and one that is shows as a plain upload. The
    // channel's Live tab says what is live right now: read each refresh for channels that streamed lately, once a
    // day for the others, at most LIVE_ASK_MAX a refresh, the longest unread first (as the TubeHaus server does).
    private class LiveNow(val at: Long, val recent: Boolean, val live: List<Video>, val seen: Map<String, Long>)
    private val live = Sys.concurrentMap<String, LiveNow>()
    private val liveTried = Sys.concurrentMap<String, Long>()

    private fun liveDue(cid: String, t: Long): Boolean {
        val s = live[cid] ?: return true
        return t - s.at > if (s.recent || s.live.isNotEmpty()) 840 else 86400
    }

    private suspend fun lives(cids: List<String>, gate: Semaphore) {
        val t = now()
        val due = cids.filter { liveDue(it, t) }.sortedBy { liveTried[it] ?: 0L }.take(LIVE_ASK_MAX)
        coroutineScope { due.map { cid -> async { gate.withPermit { readLive(cid) } } }.awaitAll() }
    }

    private suspend fun readLive(cid: String) {
        val t = now()
        liveTried[cid] = t
        val lang = InnerTube.hl
        val page = try { readLiveTab(cid) } catch (e: Exception) { return }
        val vs = page.items.items.filterIsInstance<Video>()
        Lengths.learn(vs)   // the streams that ended
        val old = live[cid]?.seen.orEmpty()
        val on = vs.filter { it.live }.sortedByDescending { it.views }
        // a stream already seen live keeps the time it was first seen, so the order doesn't shuffle each refresh
        val seen = on.associate { it.id to (old[it.id] ?: t) }
        val recent = on.isNotEmpty() || vs.any { v -> (feedAge(v.publishedText, lang) ?: Long.MAX_VALUE) < 30 * 86400 }
        live[cid] = LiveNow(t, recent, on.take(LIVE_PER_CHANNEL).map { v ->
            v.copy(channelId = cid, author = v.author.ifEmpty { page.name }, publishedAt = seen[v.id] ?: t, live = true)
        }, seen)
    }

    /** the feed with what is live now on top, the channel whose stream went live last first; an upload the feed
     *  already lists is moved up instead of shown twice, or marked live where it is */
    private fun withLive(items: List<Video>, cids: Collection<String>): List<Video> {
        val states = cids.mapNotNull { live[it] }
        val top = states.filter { it.live.isNotEmpty() }.sortedByDescending { s -> s.seen.values.maxOrNull() ?: 0L }.flatMap { it.live }
        val ids = top.mapTo(HashSet()) { it.id }
        val on = states.flatMapTo(HashSet()) { it.seen.keys }
        return top + items.filter { it.id !in ids }.map { if (it.id in on && !it.live) it.copy(live = true) else it }
    }

    /** the subscriptions' videos from the last full read ([all]); empty before one. The cache also holds single
     *  channels read on their own (Home's picks, smart downloads), and those alone once stood in for the whole
     *  feed: Subscriptions, Home and the bell showed one channel's videos until a restart (#383) */
    fun cached(): List<Video> {
        if (updated == 0L) return emptyList()
        val subs = store.lib.value.subs
        return cache.entries.filter { it.key in subs }.flatMap { it.value.second }.sortedByDescending { it.publishedAt }
    }
}

private data class Cand(val v: Video, val src: String, val tag: String? = null)

/**
 * Answers kept for [get]'s ttl seconds. A page left early or a request that failed isn't an answer: kept as one,
 * "nothing" stayed for half an hour, and Shorts were gone for everybody on the device (Discord). What was there
 * before stays then, and it is asked again after 30 s.
 */
internal class Pools<T> {
    private val kept = Sys.concurrentMap<String, Pair<Long, List<T>>>()
    fun clear() = kept.clear()
    suspend fun get(key: String, ttl: Long, at: () -> Long = ::now, fetch: suspend () -> List<T>): List<T> {
        val had = kept[key]
        if (had != null && at() - had.first < ttl) return had.second
        val got = try { fetch() } catch (e: Exception) {
            // the page was left: nothing to keep (a timeout inside fetch is a failure like any other)
            currentCoroutineContext().ensureActive()
            null
        }
        val items = got ?: had?.second.orEmpty()
        kept[key] = (if (got == null) at() - ttl + 30 else at()) to items
        return items
    }
}

class Recommender(private val store: Store, private val feed: Feed) {
    private val pools = Pools<Cand>()
    /**
     * How often each video was handed to Home this session without being opened: once a little lower, three times much lower, five
     * times not again, so a pull to refresh brings different videos instead of the same ones.
     */
    private val impressions = Sys.concurrentMap<String, Int>()
    private fun shown(list: List<Video>) { for (v in list) impressions[v.id] = (impressions[v.id] ?: 0) + 1 }
    private val rnd = Random(Sys.nowMs())

    private suspend fun pool(key: String, ttl: Long, fetch: suspend () -> List<Cand>): List<Cand> = pools.get(key, ttl, fetch = fetch)

    private suspend fun search(q: String, src: String, tag: String?, shorts: Boolean): List<Cand> =
        YouTube.search(q, if (shorts) YouTube.Filter.SHORT else YouTube.Filter.VIDEOS).items
            .filterIsInstance<Video>()
            .filter { if (shorts) it.short || it.lengthSec in 1..SHORT_MAX else !it.short }
            .map { Cand(it, src, tag) }

    /** Starter topics for an empty profile. */
    val topics = listOf(
        "Music", "Gaming", "News", "Science", "Technology", "Cooking", "Travel", "Sports", "Comedy",
        "Movies", "Podcasts", "Documentaries", "Fitness", "Art", "Nature", "Cars", "Anime", "Education", "DIY", "Finance",
    )

    /** the songs to leave out of Home (Settings → Keep music apart), null: they count like any video */
    private fun songs(): Songs? = if (store.settings.value.musicApart)
        Songs(store.music.value, store.lib.value, topics.mapTo(HashSet()) { it.lowercase() }) else null

    /** a Home made elsewhere (the server's) without them; a subscribed channel's videos stay */
    fun withoutSongs(list: List<Video>): List<Video> {
        val songs = songs() ?: return list
        return list.filter { it.channelId in store.lib.value.subs || !songs.has(it) }
    }

    fun needsTopics(): Boolean {
        // synced with the server's account: it learns them from what you watch on all your devices
        if (RecSync.on(store.settings.value)) return false
        val t = store.taste.value
        val lib = store.lib.value
        // a new profile starts empty, whatever the library holds
        return t.kw.isEmpty() && (Profiles.active(store).isNotEmpty() && t.ch.isEmpty() || lib.hist.isEmpty() && lib.subs.isEmpty())
    }

    // these gather and rank hundreds of videos: off the main thread, so a slow TV box stays responsive
    suspend fun home(n: Int = 60, skip: Set<String> = emptySet()): List<Video> = withContext(Dispatchers.Default) {
        val mine = run
        // a long history and nothing learned from it (imported before imports taught anything)
        if (!RecSync.on(store.settings.value) && Profiles.active(store).isEmpty() && store.lib.value.hist.size >= 50 &&
            store.taste.value.let { it.ch.size + it.kw.size } < 20) Learn.fromHistory(store, store.lib.value.hist)
        val songs = songs()
        val t = store.taste.value.let { songs?.outOf(it) ?: it }
        val lib = store.lib.value
        val cands = ArrayList<Cand>()
        // a focused Home has only what's close to you, so it looks in more places for it (Discord: it ended after twenty)
        val wide = store.settings.value.homeFocused
        // videos related to what you watched recently (remembered when you watched them)
        for ((_, list) in t.related) cands += list.map { Cand(it.video(), "rel") }
        // subscriptions: the last two weeks
        val subs = (feed.cached().ifEmpty { feed.all() }).filter { !it.short && now() - it.publishedAt < 14 * 86400 }
        cands += subs.map { Cand(it, "sub") }
        // the words you like: five of your top fifteen, drawn at random by weight (the square root,
        // so the strongest doesn't win every time), so each refresh searches a different mix; and
        // the two you favour at this time of the week
        val top = t.kw.entries.filter { it.value > 0.5 }.sortedByDescending { it.value }.take(15).toMutableList()
        val drawn = ArrayList<String>()
        while (drawn.size < (if (wide) 9 else 5) && top.isNotEmpty()) {
            var r = rnd.nextDouble() * top.sumOf { sqrt(it.value) }
            val i = top.indexOfFirst { r -= sqrt(it.value); r <= 0 }.let { if (it < 0) top.size - 1 else it }
            drawn += top.removeAt(i).key
        }
        val now = t.kwTime[Learn.bucket()].orEmpty().entries.filter { it.value > 0.8 && it.key !in drawn }
            .sortedByDescending { it.value }.take(2).map { it.key }
        val liked = drawn + now
        val kwPools = liked.map { kw -> async { pool("kw:$kw", 3600) { search(kw, "kw", kw, false) } } }
        // channels you like but aren't subscribed to
        val likedCh = t.ch.entries.sortedByDescending { it.value }.filter { it.value > 1.5 && it.key !in lib.subs }.map { it.key }.take(if (wide) 10 else 4)
        val chPools = likedCh.map { cid -> async { pool("ch:$cid", 3600) { feed.channel(cid, 3600).filter { !it.short }.map { Cand(it, "chan") } } } }
        // neighbour channels: ones YouTube lists beside the videos of two or more different channels you
        // watched (several of your channels agreeing on one is "made for the same audience")
        val watchedCh = lib.hist.take(300).associate { it.id to it.authorId }
        val near = HashMap<String, MutableSet<String>>()
        for ((vid, list) in t.related) {
            val src = watchedCh[vid]?.takeIf { it.isNotEmpty() } ?: continue
            for (m in list) if (m.authorId.isNotEmpty() && m.authorId != src) near.getOrPut(m.authorId) { HashSet() } += src
        }
        val neighbours = near.entries.filter { (cid, from) ->
            from.size >= 2 && cid !in lib.subs && cid !in likedCh && cid !in t.hiddenChannels && (t.ch[cid] ?: 0.0) > -1.0
        }.sortedByDescending { it.value.size }.take(if (wide) 8 else 3).map { it.key }
        val nearPools = neighbours.map { cid -> async { pool("near:$cid", 3600) { feed.channel(cid, 3600).filter { !it.short }.take(6).map { Cand(it, "near") } } } }
        cands += kwPools.awaitAll().flatten() + chPools.awaitAll().flatten() + nearPools.awaitAll().flatten()
        // Settings → Focused Home (#410): only what's close to what you watch, no starter topics to fill it up
        val focused = store.settings.value.homeFocused && (liked.isNotEmpty() || lib.subs.isNotEmpty())
        if (cands.size < 30 && !(focused && cands.isNotEmpty())) {
            // a profile of its own stays on its words; the main one may wander into any topic
            val any = (Profiles.active(store).isEmpty() || liked.isEmpty()) && !focused
            val seeds = (liked + (if (any) topics.shuffled(rnd) else emptyList())).distinct().take(4)
            cands += seeds.map { q -> async { pool("seed:$q", 3600) { search(q, "pop", q, false) } } }.awaitAll().flatten()
        }
        if (songs != null) cands.removeAll { it.src != "sub" && songs.has(it.v) }
        // (one asked for the last person, from outside a page (Android Auto), counts for nobody after the switch)
        if (run == mine) for (c in cands) if (c.v.id !in sources) sources[c.v.id] = c.src to (c.tag ?: "")
        rank(cands, n, skip, t, lib.hist.associate { it.id to it }, shorts = false, focused = focused).also { if (run == mine) shown(it) }
    }

    /** where Home's videos came from (subscriptions, related, a liked word...), for the 2.0 home's rows */
    private val sources = Sys.concurrentMap<String, Pair<String, String>>()
    fun sourceOf(id: String): Pair<String, String?>? = sources[id]?.let { it.first to it.second.ifEmpty { null } }

    /**
     * Discover: what you'd never be shown otherwise. Popular videos from topics you haven't
     * shown interest in, ranked without your taste (only what you've watched is left out).
     */
    suspend fun discover(n: Int = 40, skip: Set<String> = emptySet()): List<Video> = withContext(Dispatchers.Default) {
        val liked = store.taste.value.kw.keys.map { it.lowercase() }.toSet()
        val fresh = topics.filter { it.lowercase() !in liked }.shuffled(rnd).take(6)
        val cands = fresh.map { q -> async { pool("disc:$q", 3600) { search(q, "pop", q, false) } } }.awaitAll().flatten()
        rank(cands, n, skip, Taste(), store.lib.value.hist.associate { it.id to it }, shorts = false)
    }

    /**
     * [seeds]: Shorts just watched to the end or liked. YouTube's own Shorts list after each of them
     * (what its app plays next) joins the pools; without any, the Shorts liked last start it.
     */
    suspend fun shorts(n: Int = 10, skip: Set<String> = emptySet(), seeds: List<String> = emptyList()): List<Video> = withContext(Dispatchers.Default) {
        val t = store.taste.value.let { songs()?.outOf(it) ?: it }
        val lib = store.lib.value
        val cands = ArrayList<Cand>()
        val from = seeds.ifEmpty { lib.likes.filter { it.len in 1..SHORT_MAX }.map { it.id } }.distinct().take(2)
        val reels = from.map { id -> async { pool("reel:$id", 1800) { YouTube.shortsAfter(id).items.map { Cand(it, "reel") } } } }
        cands += feed.cached().filter { it.short }.map { Cand(it, "sub") }
        val likedCh = t.ch.entries.sortedByDescending { it.value }.filter { it.value > 0.5 && it.key !in lib.subs }.map { it.key }.take(6)
        val likedKw = t.kw.entries.sortedByDescending { it.value }.filter { it.value > 0.5 }.map { it.key }.take(5)
        val jobs = likedCh.map { cid -> async { pool("sch:$cid", 3600) { feed.channel(cid, 3600).filter { it.short }.map { Cand(it, "chan") } } } } +
            likedKw.map { kw -> async { pool("skw:$kw", 1800) { search("$kw #shorts", "kw", kw, true) } } } +
            listOf(async { pool("spop", 1800) { search("#shorts", "pop", null, true) } })
        cands += jobs.awaitAll().flatten()
        cands += reels.awaitAll().flatten()
        val seen = t.seen.filterValues { now() - it < 30 * 86400 }.keys
        rank(cands.filter { it.v.id !in seen }, n, skip, t, emptyMap(), shorts = true)
    }

    private fun rank(items: List<Cand>, n: Int, skip: Set<String>, t: Taste, hist: Map<String, Meta>, shorts: Boolean, focused: Boolean = false): List<Video> {
        val lib = store.lib.value
        val hiddenV = t.hiddenVideos.toSet() + lib.dislikes + skip
        val hiddenC = t.hiddenChannels.toSet()
        // in a profile of its own, a subscription counts only as much as the profile likes its channel
        val subBonus = if (Profiles.active(store).isEmpty()) 0.6 else 0.0
        val bonus = mapOf("sub" to subBonus, "rel" to 0.5, "reel" to 0.5, "chan" to 0.4, "near" to 0.35, "kw" to 0.25, "pop" to 0.0)
        // the words you favour at this time of the week
        val nowKw = t.kwTime[Learn.bucket()].orEmpty()
        // enough watched to know: popular videos with nothing to do with you sink (subscriptions never)
        val mature = lib.hist.size >= 80
        val topicOf = HashMap<String, String?>()
        val best = HashMap<String, Pair<Double, Cand>>()
        // momentum: a channel in two or more of the last ten videos watched is what you're into right now
        val recent = lib.hist.take(10).groupingBy { it.authorId }.eachCount()
        for (c in items) {
            val v = c.v
            if (v.id in hiddenV || v.channelId in hiddenC) continue
            var lower = 0.0
            if (!shorts) {
                // already watched most of it
                val p = lib.pos[v.id]
                if (p != null && (p.getOrNull(1) ?: 0) > 0 && p[0] > (p[1] * 0.8)) continue
                if (v.id in hist && p == null) continue
                // opened and left early: a little lower, it can come back
                if (p != null && (p.getOrNull(1) ?: 0) > 0 && p[0] > p[1] * 0.15) lower += 0.2
                val n = impressions[v.id] ?: 0
                if (n >= 5) continue
                lower += when { n >= 3 -> 0.8; n >= 1 -> 0.3; else -> 0.0 }
            }
            // momentum, but a binge of one channel (5 of the last 10) gets tired instead
            val rc = recent[v.channelId] ?: 0
            if (v.channelId.isNotEmpty()) { if (rc >= 5) lower += 0.1 else if (rc >= 2) lower -= 0.15 }
            val toks = Learn.tokens(v.title, listOfNotNull(c.tag))
            val ws = Learn.words(v.title).filter { it !in toks }
            val n = (toks.size + ws.size).coerceAtLeast(1).toDouble()
            // tags count fully, the title's words half
            val kw = (toks.sumOf { t.kw[it] ?: 0.0 } + 0.5 * ws.sumOf { t.kw[it] ?: 0.0 }) / sqrt(n)
            val ctx = (toks + ws).sumOf { nowKw[it] ?: 0.0 } / sqrt(n)
            if (mature && c.src == "pop" && kw <= 0.05 && (t.ch[v.channelId] ?: 0.0) <= 0.0) lower += 0.35
            // focused: nothing popular that has nothing to do with you
            if (focused && c.src == "pop" && kw <= 0.05 && (t.ch[v.channelId] ?: 0.0) <= 0.0) continue
            // found by one liked word that isn't even in its title, from a channel you don't know: YouTube's guess, not yours
            if (c.src == "kw" && c.tag != null && (t.ch[v.channelId] ?: 0.0) <= 0.0 && ws.none { (t.kw[it] ?: 0.0) > 0.3 } && !v.title.contains(c.tag, ignoreCase = true)) {
                if (focused) continue
                lower += 0.3
            }
            // its topic, for the limit per topic: the search word that found it, else its strongest liked word
            topicOf[v.id] = c.tag?.lowercase() ?: (toks + ws).filter { (t.kw[it] ?: 0.0) > 0.5 }.maxByOrNull { t.kw[it] ?: 0.0 }
            val fresh = v.publishedAt > 0 && now() - v.publishedAt < 3 * 86400
            val s = (t.ch[v.channelId] ?: 0.0) * 0.5 + 0.6 * kw + 0.3 * ctx.coerceIn(-2.0, 3.0) + (bonus[c.src] ?: 0.0) +
                0.1 * log10(1.0 + v.views) / 7 + (if (fresh) 0.25 else 0.0) +
                gauss() * 0.2 - lower
            val old = best[v.id]
            // the same video from several pools: keep the best score plus a little for each extra pool
            best[v.id] = if (old == null) s to c else (maxOf(old.first, s) + 0.15) to (if (s > old.first) c else old.second)
        }
        val ranked = best.values.sortedByDescending { it.first }
        val explore = ranked.filter { it.second.src == "pop" || it.second.src == "kw" }.map { it.second }.shuffled(rnd).toMutableList()
        val out = ArrayList<Video>()
        val perCh = HashMap<String, Int>()
        val ids = HashSet<String>()
        val perChMax = if (shorts) 2 else 3
        // titles nearly the same as one already taken (re-uploads, "part 2" of the same clip) are left out
        val words = ArrayList<Set<String>>()
        val perTopic = HashMap<String, Int>()
        fun wordsOf(title: String) = Learn.letterRuns(title.lowercase()).filter { it.length >= 2 }.toSet()
        fun alike(a: Set<String>, b: Set<String>): Boolean {
            if (a.size < 3 || b.size < 3) return false
            val both = a.count { it in b }
            return both.toDouble() / (a.size + b.size - both) >= 0.6
        }
        fun take(c: Cand): Boolean {
            val v = c.v
            if (v.id in ids || (perCh[v.channelId] ?: 0) >= perChMax && v.channelId.isNotEmpty()) return false
            if ((t.ch[v.channelId] ?: 0.0) <= -3) return false       // channels you keep skipping
            val w = wordsOf(v.title)
            if (words.any { alike(it, w) }) return false
            // at most three of one topic in the first twenty, so one interest can't fill the page
            val topic = topicOf[v.id]
            if (!focused && topic != null && out.size < 20 && (perTopic[topic] ?: 0) >= 3) return false
            if (topic != null) perTopic[topic] = (perTopic[topic] ?: 0) + 1
            words += w
            out += v; ids += v.id
            perCh[v.channelId] = (perCh[v.channelId] ?: 0) + 1
            return true
        }
        for ((_, c) in ranked) {
            if (out.size >= n) break
            if (!focused && out.size % 5 == 4) {        // every 5th slot: something new (not in a focused Home)
                while (explore.isNotEmpty()) if (take(explore.removeAt(explore.size - 1))) break
                if (out.size >= n) break
            }
            take(c)
        }
        return out
    }

    private fun gauss(): Double {
        // Box-Muller
        val u = rnd.nextDouble().coerceAtLeast(1e-9)
        val v = rnd.nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2 * PI * v)
    }

    fun clearCache() = pools.clear()

    /** for another person: what was shown to the last one, and why, doesn't count for them */
    fun startOver() { run++; pools.clear(); impressions.clear(); sources.clear() }
    @Volatile private var run = 0
}
