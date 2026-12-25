package app.tubehaus.data

import app.tubehaus.engine.Diag
import app.tubehaus.engine.Video
import app.tubehaus.engine.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import app.tubehaus.engine.Sys
import app.tubehaus.engine.SysLock
import app.tubehaus.engine.hex
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.random.Random

val storeJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

/** One JSON file kept in memory as a StateFlow and written back (atomically) shortly after each change. */
@OptIn(FlowPreview::class)
class JsonFile<T>(private val file: Path, private val ser: KSerializer<T>, private val empty: T, scope: CoroutineScope) {
    // a getter, not a field: load() runs in the first initializer below, before fields after it are set
    private val fs: FileSystem get() = FileSystem.SYSTEM
    // the debounced save (a background thread) and flushNow (the main one) may meet
    private val writing = SysLock()
    /** what the file holds, as far as we know; [writing] while nobody can say */
    private var written: Any? = writing
    /** what's in memory isn't its owner's (see [recover]): nothing is saved until it is */
    private var waits = false
    private var broken = false
    /** the file is there and couldn't be read yet: nothing is written over it until it was (see [ready]) */
    private var unread = false
    private val flow = MutableStateFlow(load() ?: empty)
    val state: StateFlow<T> get() = flow
    val value: T get() = flow.value

    init {
        if (!broken) written = flow.value
        // Windows: an antivirus, the search indexer or a second copy of the app can hold the file for a moment.
        // Try again a few times, and never let a save that fails take the app down (it did: issue #47)
        flow.drop(1).debounce(400).onEach {
            for (i in 1..5) { if (trySave()) break; delay(300L * i) }
        }.launchIn(scope)
        if (unread) scope.launch { while (!ready()) delay(1000) }
    }

    private fun load(): T? = try {
        if (fs.exists(file)) storeJson.decodeFromString(ser, patiently { fs.read(file) { readUtf8() } }) else null
    } catch (e: okio.IOException) {
        unread = true
        null
    } catch (e: Exception) {
        broken = true
        // keep the unreadable file for the user instead of overwriting it with nothing
        runCatching { fs.copy(file, (file.toString() + ".broken-" + Sys.nowMs()).toPath()) }
        null
    }

    /** what's in it now, unless the file has that already (not a value from a moment ago: it may be the last person's) */
    private fun save() = writing.run {
        if (waits) throw okio.IOException("$file waits for its owner's copy")
        if (unread && !readable()) throw okio.IOException("$file can't be read")
        val v = flow.value
        if (written !== v) {
            written = writing
            file.parent?.let { fs.createDirectories(it) }
            val tmp = (file.toString() + ".tmp").toPath()
            val text = storeJson.encodeToString(ser, v)
            // (half a copy on a full disk would take the room the next file needs)
            try { fs.write(tmp) { writeUtf8(text) } } catch (e: okio.IOException) { runCatching { fs.delete(tmp) }; throw e }
            try {
                fs.atomicMove(tmp, file)
            } catch (e: okio.IOException) {
                // the swap was refused (the file is open elsewhere): write it in place, which Windows often still allows
                fs.write(file) { writeUtf8(text) }
                runCatching { fs.delete(tmp) }
            }
            written = v
        }
    }

    /** what the file held all along takes the place of what is in memory since a start that couldn't read it */
    private fun reread() {
        val was = read(file)
        unread = false
        if (was != null) { flow.value = was.v; written = flow.value }
    }

    /** false while the file is there but can't be read */
    fun ready(): Boolean = writing.run { readable() }
    private fun readable(): Boolean = try {
        // (after a switch that didn't end it may hold the other person's: [recover] looks)
        if (unread && !waits) reread()
        !waits
    } catch (e: okio.IOException) { false } catch (e: Exception) {
        // not JSON any more: kept, as in [load]
        runCatching { fs.copy(file, (file.toString() + ".broken-" + Sys.nowMs()).toPath()) }
        unread = false
        true
    }

    /** false when the file couldn't be written this time (the next change, or the retry, writes it) */
    fun trySave(): Boolean = try { save(); true } catch (e: Exception) { false }

    fun update(f: (T) -> T) = flow.update(f)

    fun flushNow() { trySave() }

    /** back to how it was before anything was kept, saved at once */
    fun reset() { unread = false; flow.value = empty; trySave() }

    /** a copy of what's in it, written to [to] (another person's folder, see Store.switchPerson) */
    fun copyTo(to: Path) = patiently {
        val text = storeJson.encodeToString(ser, flow.value)
        to.parent?.let { fs.createDirectories(it) }
        val tmp = ("$to.tmp").toPath()
        try {
            fs.write(tmp) { writeUtf8(text) }
            // really on the disk: soon it's the only copy
            fs.openReadWrite(tmp).let { h -> try { h.flush() } finally { h.close() } }
            fs.atomicMove(tmp, to)
        } catch (e: okio.IOException) { runCatching { fs.delete(tmp) }; throw e }
    }

    /** throws when it can't be written */
    fun saveNow() = patiently { save() }

    private class Content<T>(val v: T)

    /** null: no such file. Throws an IOException when it can't be read, an IllegalArgumentException when it isn't JSON any more */
    private fun read(from: Path): Content<T>? =
        if (!fs.isThere(from)) null else Content(storeJson.decodeFromString(ser, patiently { fs.read(from) { readUtf8() } }))

    /**
     * What [from] holds ([missing]: when there is no such file). Throws when it can't be read: taken for empty, it
     * would be overwritten with nothing the next time its owner is put away. One that isn't JSON any more is kept
     * beside it, as in [load].
     */
    fun peek(from: Path, missing: T = empty): T = try { read(from).let { if (it == null) missing else it.v } } catch (e: IllegalArgumentException) {
        fs.copy(from, (from.toString() + ".broken-" + Sys.nowMs()).toPath())
        missing
    }

    /** what [from] holds, read now, to take the place of what's in it with [Swap.take] */
    fun swapFor(from: Path, missing: T = empty): Swap {
        val theirs = peek(from, missing)
        return object : Swap {
            private var mine = flow.value
            override fun take() { mine = flow.value; flow.value = theirs; saveNow() }
            override fun back() { flow.value = mine; runCatching { saveNow() } }
        }
    }

    /** one file's part in Store.switchPerson: [take] throws when it can't be saved, [back] undoes it (on disk if that works now) */
    interface Swap { fun take(); fun back() }

    /**
     * After a switch that didn't end: the file is either still its owner's, maybe changed since, and stays, or it is
     * what [theirs] holds (or half written), and the owner's copy [mine] comes back. False when that can't be told
     * now: it is empty then, and isn't saved, until it can.
     */
    fun recover(mine: Path, theirs: Path, missing: () -> T = { empty }): Boolean = try {
        val here = try { read(file) } catch (e: IllegalArgumentException) { null }
        flow.value = if (here != null && here.v != peek(theirs, missing())) here.v else peek(mine)
        waits = false
        unread = false
        true
    } catch (e: Exception) {
        waits = true
        flow.value = empty
        false
    }
}

/** tries [f] again for a quarter of a second while a file is held (Windows: a virus scanner looks at each one just written) */
private fun <R> patiently(f: () -> R): R {
    repeat(5) {
        try { return f() } catch (_: okio.IOException) { runBlocking { delay(50) } }
    }
    return f()
}

/** like exists(), which also says no when it isn't allowed to look: this throws then */
private fun FileSystem.isThere(p: Path): Boolean {
    if (exists(p)) return true
    val folder = p.parent ?: return false
    return isThere(folder) && list(folder).any { it.name == p.name }
}

/** The people who use the app on this device, each with a library, taste and settings of their own (a household on one TV) */
@Serializable
data class People(
    /** who is using it now; "" is the first person, whose files have always been in the data folder itself */
    val current: String = "",
    /** everyone, the first person included (as [firstName]) */
    val names: List<String> = emptyList(),
    val firstName: String = "",
    /** person id -> their PIN, hashed (Store.pinHash); someone without one is picked with no question */
    val pins: Map<String, String> = emptyMap(),
    /** phones and computers: ask who is watching when the app opens (a TV always asks) */
    val askOnOpen: Boolean = false,
    /**
     * person id -> their picture (#655): "b:<n>" one of the built-in ones (ui/People.kt), "f:<time>" one from a file,
     * kept at Store.pictureFile (the time tells a new one from the last); none: the first letter of their name
     */
    val pictures: Map<String, String> = emptyMap(),
    /**
     * who is coming, while Store.switchPerson changes the files: still there at the start of the app, it ended in the
     * middle, and some files may be theirs
     */
    val switching: String? = null,
)

private fun now() = Sys.nowMs() / 1000
private val WATCH_QUEUE_PATHS = setOf("/yt/pos", "/yt/watched", "/yt/hist/del")

/** A change the TubeHaus server (ServerSync) hasn't taken yet: its endpoint and body; a newer one with the same [key] replaces it. */
@Serializable
data class SyncOp(val path: String, val body: JsonObject, val key: String = "")

/** The app's data: library, learned taste and settings, each in its own file. */
class Store(dir: Path) {
    private val scope = CoroutineScope(SupervisorJob() + Sys.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Diag.note("store", e) })
    val lib = JsonFile(dir / "library.json", Library.serializer(), Library(), scope)
    val taste = JsonFile(dir / "taste.json", Taste.serializer(), Taste(), scope)
    val settings = JsonFile(dir / "settings.json", Settings.serializer(), Settings(), scope)
    /**
     * Incognito (#416): until it's switched off or the app closes, nothing watched or searched is remembered
     * (history, resume points, watch time, recommendations); subscribing, likes and playlists still work
     */
    val incognito = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** history paused in Settings, or incognito */
    val noHistory: Boolean get() = settings.value.historyOff || incognito.value
    /** the taste profiles not in use, by name ("" = the main one); the one in use is [taste] (see rec/Profiles) */
    val profiles = JsonFile(dir / "profiles.json", MapSerializer(String.serializer(), Taste.serializer()), emptyMap(), scope)
    /** the main profile's own taste, put away while it uses the account's on the server (data/RecSync); null: none */
    val ownTaste = JsonFile(dir / "taste-own.json", Taste.serializer().nullable, null, scope)
    /** changes for the connected server, kept on disk until it has them */
    val queue = JsonFile(dir / "sync-queue.json", ListSerializer(SyncOp.serializer()), emptyList(), scope)
    /** channel id -> its picture, for cards whose list came without one (see channelAvatar) */
    val avatars = JsonFile(dir / "avatars.json", MapSerializer(String.serializer(), String.serializer()), emptyMap(), scope)
    /** watch time by day (Wellbeing, the recap) */
    val stats = JsonFile(dir / "stats.json", WatchStats.serializer(), WatchStats(), scope)
    /** the music tab's recent songs, searches and pages */
    val music = JsonFile(dir / "music.json", MusicData.serializer(), MusicData(), scope)
    val people = JsonFile(dir / "people.json", People.serializer(), People(), scope)
    private val base = dir
    /** what each person has of their own; the channel pictures stay shared */
    private val own get() = listOf(lib to "library.json", taste to "taste.json", settings to "settings.json", profiles to "profiles.json",
        queue to "sync-queue.json", stats to "stats.json", music to "music.json", ownTaste to "taste-own.json")
    private fun folder(id: String) = base / "people" / id.ifEmpty { "_first" }

    /**
     * Another person's things in place of this one's: whoever uses the app now is put away in
     * people/<id>/, and [id]'s come out (nothing yet: an empty library and the usual settings).
     * The files in the data folder are always the person using it, so nothing else needs to know.
     * All or nothing: when a file can't be read or written it throws, and whoever uses the app now stays; when the
     * app ends in the middle, the next start brings them back ([settled]).
     */
    fun switchPerson(id: String) = moving.run {
        // what a switch before this one left undone
        patiently { if (!settled()) throw okio.IOException("the files can't be saved") }
        val cur = people.value.current
        if (id == cur) return@run
        val swaps = own.map { (f, name) ->
            // a new person starts in the device's language and look, not the defaults
            if (f === settings) settings.swapFor(folder(id) / name, usual(settings.value)) else f.swapFor(folder(id) / name)
        }
        for ((f, name) in own) f.copyTo(folder(cur) / name)
        val begun = ArrayList<JsonFile.Swap>()
        try {
            people.update { it.copy(switching = id) }
            people.saveNow()
            for (s in swaps) { begun += s; s.take() }
            people.update { it.copy(current = id, switching = null) }
            people.saveNow()
            // incognito was the last person's choice, not the next one's (#524)
            incognito.value = false
        } catch (e: Exception) {
            people.update { it.copy(current = cur, switching = id) }
            // the last one first: on a full disk it makes the room the others need
            for (s in begun.asReversed()) s.back()
            if (!settled()) settleSoon()
            throw e
        }
    }

    /** the settings of the others on this device. Throws an IOException when one's can't be read now */
    fun othersSettings(): List<Settings> =
        (listOf("") + people.value.names.map { personId(it) }).distinct().filter { it != people.value.current }.mapNotNull { id ->
            val f = folder(id.ifEmpty { "_first" }) / "settings.json"
            if (!FileSystem.SYSTEM.exists(f)) return@mapNotNull null
            val text = FileSystem.SYSTEM.read(f) { readUtf8() }
            runCatching { storeJson.decodeFromString(Settings.serializer(), text) }.getOrNull()
        }
    private fun usual(s: Settings) = Settings(lang = s.lang, region = s.region, dark = s.dark)

    /** one at a time: a switch, and what is left of one */
    private val moving = SysLock()

    /** A confirmed import runs in the background. Keep its library and song
     * updates together with respect to a profile switch. */
    internal fun importFor(person: String, files: List<Imported>): List<ImportResult>? = moving.run {
        if (people.value.current == person) files.map { Transfer.merge(this, it) } else null
    }

    /** files that may be the other person's, after the app ended in the middle of a switch */
    private val waiting = ArrayList<Pair<JsonFile<*>, String>>()
    private var settling = false
    private var looked = false

    /**
     * Everything is on disk as it is in memory, and nothing of a switch is left over: what the app ended in the middle
     * of is put right first, and [People.switching] goes last. False when some of it doesn't work now. In [moving].
     */
    private fun settled(): Boolean {
        if (!people.ready()) return false
        if (!looked) { looked = true; if (people.value.switching != null) waiting += own }
        people.value.switching?.let { id ->
            val cur = folder(people.value.current)
            waiting.removeAll { (f, name) ->
                if (f === settings) settings.recover(cur / name, folder(id) / name) { usual(settings.peek(cur / name)) }
                else f.recover(cur / name, folder(id) / name)
            }
        }
        val saved = own.map { (f, _) -> f.trySave() }.all { it }
        if (!saved || waiting.isNotEmpty()) return false
        people.update { it.copy(switching = null) }
        return people.trySave()
    }

    /** [settled], tried until it works */
    private fun settleSoon() {
        if (settling) return
        settling = true
        scope.launch {
            var wait = 2000L
            do { delay(wait); wait = minOf(wait * 2, 60_000) } while (!moving.run { settled().also { if (it) settling = false } })
        }
    }
    init { if ((!people.ready() || people.value.switching != null) && !settled()) settleSoon() }

    /** a new person (their library starts empty); returns their id */
    fun addPerson(name: String): String {
        people.ready()      // (if it can be: the others would come back without the new one)
        val id = "p" + Sys.nowMs().toString(36)
        people.update { it.copy(names = (if (it.names.isEmpty()) listOf("") else it.names) + "$id:$name") }
        people.flushNow()
        return id
    }

    /** a new name for [id], the first person included (Discord) */
    fun renamePerson(id: String, name: String) {
        val n = name.trim().take(40)
        if (n.isEmpty()) return
        people.update { p -> if (id.isEmpty()) p.copy(firstName = n) else p.copy(names = p.names.map { if (personId(it) == id) "$id:$n" else it }) }
        people.flushNow()
    }

    /**
     * What [id] has put together with what the person using the app now has: subscriptions, history, lists, groups and
     * liked songs, nothing twice. [id] keeps theirs. Null when their files can't be read now.
     */
    fun bringTogether(id: String): ImportResult? = moving.run {
        if (id == people.value.current || !settled()) return@run null
        runCatching {
            val l = lib.peek(folder(id) / "library.json")
            val m = music.peek(folder(id) / "music.json")
            Transfer.merge(this, Imported("TubeHaus", l.subs, l.hist, l.playlists.values.filter { !it.music }.map { it.title to it.items }, l.wl, l.likes, l.dislikes,
                l.pos.filterValues { it.size > 2 }, l.groups.map { it.name to it.channels }, m.liked))
        }.getOrNull()
    }

    fun hasPin(id: String) = people.value.pins[id] != null
    fun pinOk(id: String, pin: String) = people.value.pins[id].let { it == null || it == pinHash(id, pin) }
    /** a PIN for [id], or none ([pin] null) */
    fun setPin(id: String, pin: String?) {
        people.update { p -> p.copy(pins = if (pin == null) p.pins - id else p.pins + (id to pinHash(id, pin))) }
        people.flushNow()
    }
    private fun pinHash(id: String, pin: String) = app.tubehaus.engine.sha256("tubehaus-person:$id:$pin".encodeToByteArray()).hex()

    /** where [id]'s picture from a file is kept: in their folder, so it goes when they do */
    fun pictureFile(id: String) = folder(id) / "picture.jpg"
    /** [id]'s picture: one of the built-in ones ("b:3"), or none (their letter again); a file of theirs goes */
    fun setPicture(id: String, key: String?) {
        people.update { p -> p.copy(pictures = if (key == null) p.pictures - id else p.pictures + (id to key)) }
        people.flushNow()
        if (key?.startsWith("f:") != true) runCatching { FileSystem.SYSTEM.delete(pictureFile(id)) }
    }
    /** [id]'s picture from a file, [jpeg] already square and small; false when it can't be kept */
    fun setPictureFile(id: String, jpeg: ByteArray): Boolean {
        val f = pictureFile(id)
        val tmp = f.parent!! / "picture.tmp"
        return runCatching {
            FileSystem.SYSTEM.createDirectories(f.parent!!)
            FileSystem.SYSTEM.write(tmp) { write(jpeg) }
            FileSystem.SYSTEM.atomicMove(tmp, f)
            setPicture(id, "f:" + Sys.nowMs().toString(36))
        }.isSuccess
    }

    /** someone else on this device leaves: their folder is deleted (never the one using it now) */
    fun removePerson(id: String) {
        // (nor the one a switch that went wrong was for, while their folder still tells whose a file is)
        if (id == people.value.current || !moving.run { settled() } && id == people.value.switching) return
        runCatching { FileSystem.SYSTEM.deleteRecursively(folder(id)) }
        // (their picture was in the folder)
        people.update { p -> p.copy(names = p.names.filter { personId(it) != id }, pins = p.pins - id, pictures = p.pictures - id) }
        people.flushNow()
    }

    /** set by ServerSync: something was queued */
    var onQueued: (() -> Unit)? = null

    fun flush() {
        moving.run { settled() }
        avatars.flushNow()
    }

    companion object {
        /** names are kept as "id:name" ("" for the first person) */
        fun personId(entry: String) = if (entry.isEmpty()) "" else entry.substringBefore(":")
        fun personName(entry: String) = entry.substringAfter(":", "")

        /** as many hidden channels as the server keeps for an account (its /yt/block) */
        const val MAX_BLOCKED = 5000
        private val CHANNEL = Regex("^UC[\\w-]{22}$")
        /** a channel id the server's list takes */
        fun blockable(cid: String) = CHANNEL.matches(cid)

        /** as many videos marked "Not interested" as the server keeps for an account (its /yt/hide) */
        const val MAX_HIDDEN = 5000
    }

    /** with a server connected: the same change for it (the endpoints the web version uses) */
    private fun push(path: String, key: String = "", body: JsonObjectBuilder.() -> Unit) {
        if (settings.value.server.isEmpty() || settings.value.serverPublic) return   // a public instance keeps no library
        val op = SyncOp(path, buildJsonObject(body), key)
        queue.update { q -> (if (key.isEmpty()) q else q.filter { it.key != key }) + op }
        onQueued?.invoke()
    }

    private fun JsonObjectBuilder.video(m: Meta) = put("video", storeJson.encodeToJsonElement(Meta.serializer(), m))

    // ---------------------------------------------------------- watch time
    /** [sec] more seconds of [v] played today; music counts by artist, videos by channel */
    fun addWatch(v: Video, sec: Long, music: Boolean, started: Boolean = false) {
        if (noHistory || (sec <= 0 && !started)) return
        val day = Sys.today()
        stats.update { s ->
            val d = s.days[day] ?: DayStats()
            val nd = if (music) d.copy(music = d.music + sec, art = if (v.author.isEmpty()) d.art else d.art + (v.author to (d.art[v.author] ?: 0) + sec))
            else d.copy(video = d.video + sec, ch = if (v.channelId.isEmpty()) d.ch else d.ch + (v.channelId to (d.ch[v.channelId] ?: 0) + sec))
            var days = s.days + (day to nd.copy(n = nd.n + if (started) 1 else 0))
            // a year and a bit, so last year's month can still be compared
            if (days.size > 400) days = days.entries.sortedByDescending { it.key }.take(400).associate { it.key to it.value }
            val names = if (!music && v.channelId.isNotEmpty() && v.author.isNotEmpty() && s.names[v.channelId] != v.author) s.names + (v.channelId to v.author) else s.names
            s.copy(days = days, names = names)
        }
    }

    // ---------------------------------------------------------- music
    fun rememberSong(m: SongMeta) {
        if (noHistory) return
        music.update { it.copy(recent = (listOf(m) + it.recent.filter { r -> r.id != m.id }).take(200)) }
        push("/yt/mstate") { put("k", "recent"); put("item", songJson(m)) }
    }

    fun setLastWasMusic(on: Boolean) {
        if (music.value.lastWasMusic != on) music.update { it.copy(lastWasMusic = on) }
    }

    /** the music queue for the next start (#491), null when there is none. While history is off (or in incognito) the
     *  one kept before stays as it was: nothing is kept, nothing dropped */
    fun keepMusicQueue(q: KeptQueue?) {
        if (noHistory) return
        if (music.value.queue != q) music.update { it.copy(queue = q) }
    }

    // the music tab's lists on the server (the web's shape: an opened page's "sub", a search as {id})
    private fun songJson(m: SongMeta) = storeJson.encodeToJsonElement(SongMeta.serializer(), m)
    private fun cardJson(c: CardMeta) = buildJsonObject { put("id", c.id); put("title", c.title); put("sub", c.subtitle); put("art", c.art); put("kind", c.kind) }

    /** the server's music lists (from ServerSync), in place of this device's */
    fun takeServerMusic(o: kotlinx.serialization.json.JsonObject) {
        fun arr(k: String) = (o[k] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        fun str(x: kotlinx.serialization.json.JsonObject, k: String) = (x[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val songs = { k: String -> arr(k).mapNotNull { x -> runCatching { storeJson.decodeFromJsonElement(SongMeta.serializer(), x) }.getOrNull() } }
        music.update { it.copy(
            recent = songs("recent"), liked = songs("likes"),
            opened = arr("opened").map { x -> CardMeta(str(x, "id"), str(x, "title"), str(x, "sub"), str(x, "art"), str(x, "kind")) }.filter { c -> c.id.isNotEmpty() },
            searches = arr("searches").map { x -> str(x, "id") }.filter { t -> t.isNotEmpty() },
        ) }
    }

    /** this device's music lists, for the first sync with a server (it keeps its own first) */
    fun musicLists() = buildJsonObject {
        val m = music.value
        put("lists", buildJsonObject {
            put("recent", kotlinx.serialization.json.JsonArray(m.recent.map { songJson(it) }))
            put("likes", kotlinx.serialization.json.JsonArray(m.liked.map { songJson(it) }))
            put("opened", kotlinx.serialization.json.JsonArray(m.opened.map { cardJson(it) }))
            put("searches", kotlinx.serialization.json.JsonArray(m.searches.map { buildJsonObject { put("id", it) } }))
        })
    }

    fun rememberMusicSearch(q: String) {
        val t = q.trim()
        if (t.isEmpty() || noHistory) return
        music.update { it.copy(searches = (listOf(t) + it.searches.filter { s -> !s.equals(t, true) }).take(20)) }
        push("/yt/mstate") { put("k", "searches"); put("item", buildJsonObject { put("id", t) }) }
    }

    fun rememberCard(c: CardMeta) {
        if (noHistory) return
        music.update { it.copy(opened = (listOf(c) + it.opened.filter { o -> o.id != c.id }).take(40)) }
        push("/yt/mstate") { put("k", "opened"); put("item", cardJson(c)) }
    }

    /** a song saved for offline in the music tab (or no more) */
    fun songSaved(m: SongMeta, on: Boolean) {
        music.update { it.copy(saved = (if (on) listOf(m) else emptyList()) + it.saved.filter { l -> l.id != m.id }) }
    }

    fun likeSong(m: SongMeta, on: Boolean) {
        music.update { it.copy(liked = (if (on) listOf(m) else emptyList()) + it.liked.filter { l -> l.id != m.id }) }
        push("/yt/mstate") { put("k", "likes"); if (on) put("item", songJson(m)) else put("drop", m.id) }
    }

    // ---------------------------------------------------------- subscriptions
    fun isSubbed(cid: String) = cid in lib.value.subs

    fun subscribe(cid: String, name: String, thumb: String, on: Boolean) {
        lib.update { l -> l.copy(subs = if (on) l.subs + (cid to Sub(name, thumb, now())) else l.subs - cid) }
        push("/yt/sub", "sub:$cid") { put("id", cid); put("on", on); put("name", name); put("thumb", thumb) }
    }

    /**
     * A channel hidden ("Don't recommend this channel") or shown again, for the server's list, which hides it on every
     * device (#622). Whatever profile is in use: what you hid belongs to you and goes with every profile, as subscriptions do
     */
    fun pushBlock(cid: String, name: String, on: Boolean) {
        if (!blockable(cid)) return
        push("/yt/block", "block:$cid") { put("id", cid); put("name", name.take(200)); put("on", on) }
    }

    /**
     * A video marked "Not interested" or brought back, for the server's list, which hides it on every device (#622),
     * whatever the profile, as a hidden channel. Only once a sync read that list (data/ServerSync): a server before it
     * gets nothing, and what was hidden meanwhile goes up with that first sync
     */
    fun pushHide(id: String, on: Boolean) {
        if (!Watched.isValidVideoId(id) || settings.value.hiddenSentTo.isEmpty()) return
        push("/yt/hide", "hide:$id") { put("id", id); put("on", on) }
    }

    /** the videos hidden here that the server's list hasn't got, in one go (oldest first, as it keeps them) */
    fun pushHidden(ids: List<String>) {
        if (ids.isEmpty()) return
        push("/yt/hide") { put("ids", kotlinx.serialization.json.JsonArray(ids.map { kotlinx.serialization.json.JsonPrimitive(it) })); put("on", true) }
    }

    /** fills in a channel's name and picture (imports often come without them); keeps the subscription date */
    fun updateSub(cid: String, name: String, thumb: String) = lib.update { l ->
        val s = l.subs[cid] ?: return@update l
        l.copy(subs = l.subs + (cid to s.copy(name = name.ifEmpty { s.name }, thumb = thumb.ifEmpty { s.thumb })))
    }

    // ---------------------------------------------------------- subscription groups (also on a connected server, #431)
    /** the whole set, as the server's web page sends it (/yt/groups) */
    private fun pushGroups() = push("/yt/groups", "groups") {
        put("groups", kotlinx.serialization.json.buildJsonArray {
            for (g in lib.value.groups) add(buildJsonObject {
                put("name", g.name)
                put("channels", kotlinx.serialization.json.buildJsonArray { g.channels.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            })
        })
    }

    fun newGroup(name: String) {
        val n = name.trim().take(60)
        if (n.isEmpty()) return
        lib.update { l -> if (l.groups.any { it.name == n }) l else l.copy(groups = l.groups + SubGroup(n)) }
        pushGroups()
    }

    fun renameGroup(old: String, name: String) {
        val n = name.trim().take(60)
        if (n.isEmpty() || n == old) return
        lib.update { l -> if (l.groups.any { it.name == n }) l else l.copy(groups = l.groups.map { if (it.name == old) it.copy(name = n) else it }) }
        pushGroups()
        if (settings.value.subsGroup == old) settings.update { it.copy(subsGroup = n) }
    }

    fun deleteGroup(name: String) {
        lib.update { l -> l.copy(groups = l.groups.filter { it.name != name }) }
        pushGroups()
        if (settings.value.subsGroup == name) settings.update { it.copy(subsGroup = "") }
    }

    fun setInGroup(name: String, cid: String, on: Boolean) {
        lib.update { l ->
            l.copy(groups = l.groups.map { g ->
                if (g.name != name) g else g.copy(channels = if (on) (g.channels - cid) + cid else g.channels - cid)
            })
        }
        pushGroups()
    }

    fun unsubscribeAll() {
        val all = lib.value.subs.keys
        lib.update { it.copy(subs = emptyMap()) }
        for (cid in all) push("/yt/sub", "sub:$cid") { put("id", cid); put("on", false) }
    }

    /** Gives a saved video that came in with only its id (an imported playlist or history) its title and
     *  channel, wherever it is saved (#71). Only on this device; nothing is sent to the server. */
    fun fillMeta(id: String, title: String, author: String, authorId: String) {
        if (title.isEmpty()) return
        fun List<Meta>.fill() = map {
            if (it.id == id && it.title.isEmpty()) it.copy(title = title, author = it.author.ifEmpty { author }, authorId = it.authorId.ifEmpty { authorId }) else it
        }
        lib.update { l ->
            l.copy(hist = l.hist.fill(), wl = l.wl.fill(), likes = l.likes.fill(),
                playlists = l.playlists.mapValues { (_, p) -> if (p.items.any { it.id == id }) p.copy(items = p.items.fill()) else p })
        }
    }

    // ---------------------------------------------------------- history and resume points
    fun isWatched(id: String): Boolean = Watched.isWatched(lib.value, id)

    fun savePosition(v: Video, seconds: Long, length: Long) {
        if (noHistory) return
        val t = now()
        lib.update { l ->
            val pos = Watched.trimPos(l.pos + (v.id to listOf(seconds, length, t)))
            val old = l.hist.firstOrNull { it.id == v.id }
            val m = Watched.mergeHistoryMeta(old, v.meta(t), v.id, t)
            l.copy(pos = pos, hist = (listOf(m) + l.hist.filter { it.id != v.id }).take(Watched.MAX_HIST))
        }
        // a server keeps one history, the main profile's; another profile's stays on this device
        if (settings.value.profile.isEmpty()) push("/yt/pos", "pos:${v.id}") {
            put("id", v.id); put("t", seconds); put("len", length)
            put("meta", storeJson.encodeToJsonElement(Meta.serializer(), v.meta()))
        }
    }

    fun applyWatchedLocal(v: Video, watched: Boolean, serverPos: Pair<Long, Long>? = null) {
        lib.update { l -> Watched.applyWatched(l, v, watched, now(), serverPos) }
        lib.flushNow()
    }

    fun dropQueuedWatchOps(videoId: String) {
        var changed = false
        queue.update { q ->
            val filtered = q.filterNot { op ->
                op.path in WATCH_QUEUE_PATHS && op.body["id"].str == videoId
            }
            changed = filtered.size != q.size
            filtered
        }
        if (changed) queue.flushNow()
    }

    fun position(id: String): Long? = lib.value.pos[id]?.let { p ->
        val t = p.getOrNull(0) ?: 0
        val len = p.getOrNull(1) ?: 0
        // finished (or nearly) means start again from the beginning
        if (t < 10 || (len > 0 && t > len - 15)) null else t
    }

    fun removeFromHistory(id: String) {
        lib.update { it.copy(hist = it.hist.filter { h -> h.id != id }, pos = it.pos - id) }
        if (settings.value.profile.isEmpty()) push("/yt/hist/del") { put("id", id) }
    }

    /** how often the history was cleared since the start: the music queue playing then isn't kept again (#491) */
    var historyCleared = 0
        private set

    fun clearHistory() {
        historyCleared++
        lib.update { it.copy(hist = emptyList(), pos = emptyMap()) }
        if (settings.value.profile.isEmpty()) push("/yt/hist/del") { put("all", true) }
        // what was watched when goes too, and the music tab's recent songs and its kept queue (#491)
        stats.update { WatchStats() }
        music.update { it.copy(recent = emptyList(), searches = emptyList(), queue = null) }
    }

    /**
     * Everything this person has here, gone: subscriptions, history, lists, what was learned, music and settings
     * (the language, region and look stay). Only on this device: a connected server keeps its copy.
     */
    fun eraseAll() {
        val keep = settings.value.let { Triple(it.lang, it.region, it.dark) }
        for (f in listOf(lib, taste, profiles, ownTaste, queue, stats, music, avatars, settings)) f.reset()
        settings.update { it.copy(lang = keep.first, region = keep.second, dark = keep.third) }
        settings.flushNow()
    }

    // ---------------------------------------------------------- lists
    fun inList(list: String, id: String): Boolean = when (list) {
        "wl" -> lib.value.wl.any { it.id == id }
        "likes" -> lib.value.likes.any { it.id == id }
        "dislikes" -> id in lib.value.dislikes
        else -> lib.value.playlists[list]?.items?.any { it.id == id } == true
    }

    fun setInList(list: String, v: Video, on: Boolean) {
        setInListHere(list, v, on)
        push("/yt/list", "list:$list:${v.id}") { put("list", list); put("on", on); video(v.meta()) }
    }

    private fun setInListHere(list: String, v: Video, on: Boolean) = lib.update { l ->
        val m = v.meta()
        when (list) {
            "wl" -> l.copy(wl = (if (on) listOf(m) else emptyList()) + l.wl.filter { it.id != v.id })
            "likes" -> l.copy(
                likes = (if (on) listOf(m) else emptyList()) + l.likes.filter { it.id != v.id },
                dislikes = if (on) l.dislikes - v.id else l.dislikes,
            )
            "dislikes" -> l.copy(
                dislikes = l.dislikes.filter { it != v.id } + (if (on) listOf(v.id) else emptyList()),
                likes = if (on) l.likes.filter { it.id != v.id } else l.likes,
            )
            else -> l.playlists[list]?.let { pl ->
                val items = pl.items.filter { it.id != v.id } + (if (on) listOf(m) else emptyList())
                l.copy(playlists = l.playlists + (list to pl.copy(items = items, updated = now())))
            } ?: l
        }
    }

    fun newPlaylist(title: String, first: Video?, music: Boolean = false): String {
        val id = "HP" + Random.nextBytes(8).hex()
        lib.update { it.copy(playlists = it.playlists + (id to PlaylistData(title.take(150), listOfNotNull(first?.meta()), now(), music))) }
        push("/yt/pl/new") { put("id", id); put("title", title.take(150)); if (music) put("music", true); first?.let { video(it.meta()) } }
        return id
    }

    fun renamePlaylist(id: String, title: String) {
        lib.update { l ->
            l.playlists[id]?.let { l.copy(playlists = l.playlists + (id to it.copy(title = title.take(150), updated = now()))) } ?: l
        }
        push("/yt/pl/rename", "rename:$id") { put("id", id); put("title", title.take(150)) }
    }

    fun deletePlaylist(id: String) {
        lib.update { it.copy(playlists = it.playlists - id) }
        push("/yt/pl/del") { put("id", id) }
    }

    /** an older server chose another ID for a playlist made here: use its ID, here and in what's still queued */
    fun renamePlaylistId(mine: String, theirs: String) {
        lib.update { l -> l.playlists[mine]?.let { l.copy(playlists = l.playlists - mine + (theirs to it)) } ?: l }
        queue.update { q ->
            q.map { op ->
                val b = op.body
                when {
                    b["id"].str == mine -> op.copy(body = JsonObject(b + ("id" to kotlinx.serialization.json.JsonPrimitive(theirs))))
                    b["list"].str == mine -> op.copy(body = JsonObject(b + ("list" to kotlinx.serialization.json.JsonPrimitive(theirs))))
                    else -> op
                }
            }
        }
    }

    fun movePlaylistItem(id: String, from: Int, to: Int) {
        val n = (if (id == "wl") lib.value.wl.size else lib.value.playlists[id]?.items?.size) ?: return
        if (from !in 0 until n || to !in 0 until n) return
        moveHere(id, from, to)
        push("/yt/pl/move") { put("id", id); put("from", from); put("to", to) }
    }

    private fun moveHere(id: String, from: Int, to: Int) = lib.update { l ->
        // Watch later in your own order too (Discord)
        if (id == "wl") return@update l.wl.toMutableList().let { w ->
            if (from !in w.indices || to !in w.indices) l else { w.add(to, w.removeAt(from)); l.copy(wl = w) }
        }
        val pl = l.playlists[id] ?: return@update l
        val items = pl.items.toMutableList()
        if (from !in items.indices || to !in items.indices) return@update l
        items.add(to, items.removeAt(from))
        l.copy(playlists = l.playlists + (id to pl.copy(items = items, updated = now())))
    }
}
