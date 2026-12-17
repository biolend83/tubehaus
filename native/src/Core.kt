package app.tubehaus.native

import app.tubehaus.data.CardMeta
import app.tubehaus.data.Settings
import app.tubehaus.data.SongMeta
import app.tubehaus.data.Store
import app.tubehaus.engine.DeArrow
import app.tubehaus.engine.Dislikes
import app.tubehaus.engine.Lyrics
import app.tubehaus.engine.Music
import app.tubehaus.engine.MusicCard
import app.tubehaus.engine.Net
import app.tubehaus.engine.Song
import app.tubehaus.engine.SponsorBlock
import app.tubehaus.engine.Storyboard
import app.tubehaus.engine.Video
import app.tubehaus.rec.Feed
import app.tubehaus.rec.Learn
import app.tubehaus.rec.Profiles
import app.tubehaus.rec.Recommender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import kotlin.concurrent.AtomicLong

/*
 * The app's own data for the Rust desktop app: the same files the Kotlin app keeps (library, settings, taste,
 * music...) in the same folder, so a library carries over, and the same recommenders, through thn_call like the
 * engine's calls. "open" first, with the data folder. Each change bumps a number "rev" hands back, which the
 * screens poll to know when to read the library or the settings again.
 */
internal object Core {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: Store? = null
    private var feed: Feed? = null
    private var rec: Recommender? = null
    val rev = AtomicLong(0)

    private fun st() = store ?: throw IllegalStateException("open the data folder first")

    private fun open(dir: String) {
        if (store != null) return
        val s = Store(dir.toPath())
        store = s
        feed = Feed(s)
        rec = Recommender(s, feed!!)
        // every saved change: the screens read again
        listOf(s.lib.state, s.settings.state, s.music.state, s.taste.state, s.people.state, s.stats.state).forEach { f ->
            f.drop(1).onEach { rev.incrementAndGet() }.launchIn(scope)
        }
    }

    private fun video(e: JsonElement?): Video = json.decodeFromJsonElement(Video.serializer(), e ?: throw IllegalArgumentException("needs \"video\""))
    private fun videos(e: JsonElement?): List<Video> = (e as? JsonArray)?.map { video(it) } ?: emptyList()
    private fun vlist(v: List<Video>) = json.encodeToString(ListSerializer(Video.serializer()), v)

    private fun song(s: Song) = buildJsonObject {
        put("id", s.id); put("title", s.title); put("artist", s.artist); put("artistId", s.artistId)
        put("album", s.album); put("albumId", s.albumId); put("lengthSec", s.lengthSec); put("art", s.cover)
    }
    private fun songs(l: List<Song>) = JsonArray(l.map { song(it) })
    private fun card(c: MusicCard) = buildJsonObject {
        put("id", c.id); put("title", c.title); put("subtitle", c.subtitle); put("art", c.art); put("kind", c.kind)
    }
    private fun songOf(o: JsonObject): Song {
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull ?: ""
        return Song(s("id"), s("title"), s("artist"), s("artistId"), s("album"), s("albumId"),
            (o["lengthSec"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0, s("art"))
    }

    /** null: not a call of this file */
    suspend fun call(m: String, a: JsonObject): String? {
        fun s(k: String) = (a[k] as? JsonPrimitive)?.contentOrNull
        fun need(k: String) = s(k) ?: throw IllegalArgumentException("$m needs \"$k\"")
        fun b(k: String) = (a[k] as? JsonPrimitive)?.booleanOrNull ?: false
        fun n(k: String, d: Long = 0) = (a[k] as? JsonPrimitive)?.longOrNull ?: d
        fun strs(k: String) = (a[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
        return when (m) {
            "open" -> { open(need("dir")); "true" }
            "rev" -> rev.value.toString()
            "flush" -> { store?.flush(); "true" }

            // ---------------------------------------------------------------- reading
            "lib" -> json.encodeToString(app.tubehaus.data.Library.serializer(), st().lib.value)
            "settings" -> json.encodeToString(Settings.serializer(), st().settings.value)
            "music" -> json.encodeToString(app.tubehaus.data.MusicData.serializer(), st().music.value)
            "stats" -> json.encodeToString(app.tubehaus.data.WatchStats.serializer(), st().stats.value)
            "people" -> json.encodeToString(app.tubehaus.data.People.serializer(), st().people.value)
            "avatars" -> JsonObject(st().avatars.value.mapValues { JsonPrimitive(it.value) }).toString()
            "taste" -> st().taste.value.let { t ->
                buildJsonObject {
                    put("channels", JsonObject(t.ch.entries.sortedByDescending { it.value }.take(50).associate { (k, v) -> (t.names[k] ?: k) to JsonPrimitive(v) }))
                    put("words", JsonObject(t.kw.entries.sortedByDescending { it.value }.take(80).associate { (k, v) -> k to JsonPrimitive(v) }))
                    put("hiddenVideos", t.hiddenVideos.size); put("hiddenChannels", t.hiddenChannels.size)
                }.toString()
            }
            "position" -> (st().position(need("id")) ?: -1L).toString()
            "inList" -> st().inList(need("list"), need("id")).toString()

            // ---------------------------------------------------------------- settings: the changed fields only
            "settingsPatch" -> {
                val patch = a["patch"] as? JsonObject ?: throw IllegalArgumentException("needs \"patch\"")
                st().settings.update { cur ->
                    val all = json.encodeToJsonElement(Settings.serializer(), cur).jsonObject
                    json.decodeFromJsonElement(Settings.serializer(), JsonObject(all + patch))
                }
                "true"
            }
            "searched" -> {
                val q = need("q").trim()
                val s = st()
                if (q.isNotEmpty() && !s.noHistory) {
                    s.settings.update { x -> x.copy(recentSearches = (listOf(q) + x.recentSearches.filter { !it.equals(q, true) }).take(30)) }
                    Learn.searched(s, q)
                }
                "true"
            }
            "forgetSearch" -> { val q = need("q"); st().settings.update { it.copy(recentSearches = it.recentSearches - q) }; "true" }
            "incognito" -> { st().incognito.value = b("on"); rev.incrementAndGet(); "true" }

            // ---------------------------------------------------------------- library
            "subscribe" -> { st().subscribe(need("id"), s("name") ?: "", s("thumb") ?: "", b("on")); feed?.startOver(); "true" }
            "isSubbed" -> st().isSubbed(need("id")).toString()
            "setInList" -> { st().setInList(need("list"), video(a["video"]), b("on")); "true" }
            "newPlaylist" -> json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(st().newPlaylist(need("title"), a["video"]?.takeIf { it !is JsonNull }?.let { video(it) }, b("music"))))
            "renamePlaylist" -> { st().renamePlaylist(need("id"), need("title")); "true" }
            "deletePlaylist" -> { st().deletePlaylist(need("id")); "true" }
            "movePlaylistItem" -> { st().movePlaylistItem(need("id"), n("from").toInt(), n("to").toInt()); "true" }
            "savePosition" -> { val s = st(); if (!s.noHistory) s.savePosition(video(a["video"]), n("sec"), n("len")); "true" }
            "addWatch" -> { val s = st(); if (!s.noHistory) s.addWatch(video(a["video"]), n("sec"), b("music"), b("started")); "true" }
            "removeFromHistory" -> { st().removeFromHistory(need("id")); "true" }
            "clearHistory" -> { st().clearHistory(); "true" }
            "markWatched" -> { st().applyWatchedLocal(video(a["video"]), b("on")); "true" }
            "fillMeta" -> { st().fillMeta(need("id"), s("title") ?: "", s("author") ?: "", s("authorId") ?: ""); "true" }
            "newGroup" -> { st().newGroup(need("name")); "true" }
            "renameGroup" -> { st().renameGroup(need("old"), need("name")); "true" }
            "deleteGroup" -> { st().deleteGroup(need("name")); "true" }
            "setInGroup" -> { st().setInGroup(need("name"), need("id"), b("on")); "true" }
            "unsubscribeAll" -> { st().unsubscribeAll(); "true" }
            "eraseAll" -> { st().eraseAll(); rec?.startOver(); feed?.startOver(); "true" }

            // ---------------------------------------------------------------- learning and recommendations
            "learn" -> {
                val s = st()
                if (!s.noHistory && !s.settings.value.learnOff) {
                    val v = video(a["video"])
                    Learn.learn(s, v, strs("keywords"), n("watchedSec").toDouble(), n("lengthSec").toDouble(),
                        liked = s.inList("likes", v.id), disliked = s.inList("dislikes", v.id), short = b("short"))
                }
                "true"
            }
            "rememberRelated" -> { if (!st().noHistory) Learn.rememberRelated(st(), need("id"), videos(a["related"])); "true" }
            "notInterested" -> { Learn.notInterested(st(), video(a["video"]), b("channel")); rec?.clearCache(); "true" }
            "resetTaste" -> { Learn.reset(st()); rec?.startOver(); "true" }
            "home" -> vlist(rec!!.also { st() }.home(n("n", 60).toInt(), strs("skip").toSet()))
            "discover" -> vlist(rec!!.discover(n("n", 40).toInt(), strs("skip").toSet()))
            "shortsFeed" -> vlist(rec!!.shorts(n("n", 10).toInt(), strs("skip").toSet(), strs("seeds")))
            "homeAgain" -> { rec?.startOver(); "true" }
            "needsTopics" -> rec!!.needsTopics().toString()
            "setTopics" -> { Learn.setTopics(st(), strs("picked"), strs("all")); rec?.clearCache(); "true" }
            "subsFeed" -> vlist(feed!!.all(b("force")))
            "subsCached" -> vlist(feed!!.cached())
            "sourceOf" -> rec!!.sourceOf(need("id"))?.let { (why, cid) -> buildJsonObject { put("why", why); put("channelId", cid) }.toString() } ?: "null"

            // ---------------------------------------------------------------- people and profiles
            "switchPerson" -> { st().switchPerson(need("id")); rec?.startOver(); feed?.startOver(); "true" }
            "addPerson" -> JsonPrimitive(st().addPerson(need("name"))).toString()
            "removePerson" -> { st().removePerson(need("id")); "true" }
            "profiles" -> JsonArray(Profiles.names(st()).map { JsonPrimitive(it) }).toString()
            "switchProfile" -> { Profiles.switch(st(), need("name")); rec?.startOver(); "true" }

            // ---------------------------------------------------------------- music
            "musicSearch" -> Music.search(need("q")).let { r ->
                buildJsonObject {
                    put("artists", JsonArray(r.artists.map { card(it) })); put("albums", JsonArray(r.albums.map { card(it) })); put("songs", songs(r.songs))
                }.toString()
            }
            "musicRadio" -> songs(Music.radio(need("id"))).toString()
            "musicMix" -> songs(Music.mix(need("id"), s("video"))).toString()
            "songsFor" -> songs(Music.songsFor(need("q"))).toString()
            "musicVideoOf" -> (Music.videoOf(need("id"))?.let { JsonPrimitive(it) } ?: JsonNull).toString()
            "album" -> Music.album(need("id")).let { p ->
                buildJsonObject {
                    put("title", p.title); put("subtitle", p.subtitle); put("info", p.info); put("artist", p.artist)
                    put("artistId", p.artistId); put("art", p.art); put("songs", songs(p.songs))
                }.toString()
            }
            "artist" -> Music.artist(need("id")).let { p ->
                buildJsonObject {
                    put("name", p.name); put("audience", p.audience); put("art", p.art); put("about", p.about)
                    put("shuffleId", p.shuffleId); put("radioId", p.radioId); put("songs", songs(p.songs))
                    put("shelves", buildJsonArray { p.shelves.forEach { (t, cs) -> add(buildJsonObject { put("title", t); put("cards", JsonArray(cs.map { card(it) })) }) } })
                }.toString()
            }
            "rememberSong" -> { if (!st().noHistory) st().rememberSong(json.decodeFromJsonElement(SongMeta.serializer(), a["song"]!!)); "true" }
            "likeSong" -> { st().likeSong(json.decodeFromJsonElement(SongMeta.serializer(), a["song"]!!), b("on")); "true" }
            "saveSong" -> { st().songSaved(json.decodeFromJsonElement(SongMeta.serializer(), a["song"]!!), b("on")); "true" }
            "clearMusic" -> { st().music.update { it.copy(recent = emptyList(), searches = emptyList(), opened = emptyList()) }; "true" }
            "rememberMusicSearch" -> { st().rememberMusicSearch(need("q")); "true" }
            "rememberCard" -> { st().rememberCard(json.decodeFromJsonElement(CardMeta.serializer(), a["card"]!!)); "true" }
            "lyrics" -> (Lyrics.find(songOf(a["song"]!!.jsonObject))?.let { f ->
                buildJsonObject {
                    put("synced", f.synced); put("youTube", f.youTube)
                    put("lines", JsonArray(f.lines.map { l -> buildJsonObject { put("ms", l.ms); put("text", l.text) } }))
                }
            } ?: JsonNull).toString()

            // ---------------------------------------------------------------- the watch page's extras
            "sponsor" -> JsonArray(SponsorBlock.segments(need("id"), strs("auto")).map { g ->
                buildJsonObject { put("uuid", g.uuid); put("category", g.category); put("startMs", g.startMs); put("endMs", g.endMs) }
            }).toString()
            "dearrow" -> (DeArrow.brand(need("id"))?.let { x -> buildJsonObject { put("title", x.title); put("timeSec", x.timeSec) } } ?: JsonNull).toString()
            "dislikes" -> (Dislikes.votes(need("id"))?.let { x -> buildJsonObject { put("likes", x.likes); put("dislikes", x.dislikes) } } ?: JsonNull).toString()
            "storyboard" -> (Storyboard.parse(s("spec"))?.let { sb ->
                val f = sb.frame(n("ms"), n("dur"))
                buildJsonObject { put("url", f.url); put("col", f.col); put("row", f.row); put("w", sb.width); put("h", sb.height); put("cols", sb.cols); put("rows", sb.rows) }
            } ?: JsonNull).toString()
            "captionText" -> JsonPrimitive(Net.get(need("url"))).toString()
            else -> null
        }
    }
}
