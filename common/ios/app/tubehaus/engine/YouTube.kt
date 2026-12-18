package app.tubehaus.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Everything the app asks YouTube, on iOS: the same calls as the Kotlin engine of the other
 * platforms (common/jvm/.../YouTube.kt), answered by the JavaScript engine (Engine, engine.js)
 * and turned into the app's own types here.
 */
object YouTube {
    /** the player's playback method: on iOS the engine picks (the menu is not shown, [methods] is empty) */
    var force: String = ""
    val methods: List<String> get() = emptyList()

    enum class Filter(val params: String?) {
        ALL(null),
        VIDEOS("EgIQAQ%3D%3D"),
        CHANNELS("EgIQAg%3D%3D"),
        PLAYLISTS("EgIQAw%3D%3D"),
        SHORT("EgIYAQ%3D%3D"),
    }

    enum class Tab(val params: String) {
        VIDEOS("EgZ2aWRlb3PyBgQKAjoA"),
        SHORTS("EgZzaG9ydHPyBgUKA5oBAA%3D%3D"),
        LIVE("EgdzdHJlYW1z8gYECgJ6AA%3D%3D"),
        PLAYLISTS("EglwbGF5bGlzdHPyBgQKAkIA"),
    }

    private fun args(vararg a: Any?) = JsonArray(a.map {
        when (it) {
            null -> JsonNull
            is Number -> JsonPrimitive(it)
            is Boolean -> JsonPrimitive(it)
            else -> JsonPrimitive(it.toString())
        }
    })

    private suspend fun run(op: String, vararg a: Any?) = Engine.call(op, args(*a))

    // ------------------------------------------------------------------ the calls
    suspend fun search(query: String, filter: Filter = Filter.ALL): Page<Item> = itemPage(run("search", query, filter.params))
    /** a search with YouTube's filters (upload date, length, live, order) */
    suspend fun search(query: String, o: SearchOptions): Page<Item> = itemPage(run("search", query, o.params()))
    suspend fun searchMore(token: String): Page<Item> = itemPage(run("searchMore", token))
    suspend fun suggestions(q: String): List<String> = if (q.isBlank()) emptyList() else run("suggestions", q).arr.mapNotNull { it.str }
    /**
     * Through the connected TubeHaus server when there is one (its HLS list, see
     * [ServerVideo.streamHls]), from this device when there isn't or the server can't.
     */
    suspend fun stream(id: String): Stream {
        // a test copy that plays everything the SABR way: no other client, no server
        if (Sabr.only && Sabr.available) return Sabr.stream(id)
        if (!ServerVideo.plays) return device(id)
        return try {
            ServerVideo.streamHls(id)
        } catch (e: YtError) {
            try { device(id) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x; throw e }
        }
    }

    /**
     * From this iPad: the engine's answer, made into HLS here when it has no list (YouTube Kids, the TV
     * client), and when nothing with addresses plays the video, YouTube's web player way (SABR).
     */
    private suspend fun device(id: String): Stream {
        val s = try {
            stream(run("stream", id))
        } catch (e: YtError) {
            if (e.kind == YtError.Kind.AGE || e.kind == YtError.Kind.NETWORK || !Sabr.available) throw e
            return try { Sabr.stream(id) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x; throw e }
        }
        if (s.hls != null) return s
        val local = Sabr.withHls(s)
        if (local.hls != null) return local
        // nothing the iPad plays in it (no H.264 or AAC): the web player's way
        if (!Sabr.available) return s
        return try { Sabr.stream(id) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x; s }
    }
    suspend fun details(id: String): Details = details(run("details", id))
    suspend fun relatedMore(token: String): Page<Item> = itemPage(run("relatedMore", token))
    suspend fun browseMore(token: String): Page<Item> = itemPage(run("browseMore", token))
    /** the Shorts YouTube's own app plays after [seed], 8 to a page; nothing from an engine too old to know them */
    suspend fun shortsAfter(seed: String, cont: String? = null): Page<Video> =
        try {
            val e = run("shortsAfter", seed, cont)
            Page(e.at("items").arr.mapNotNull(::item).filterIsInstance<Video>(), e.at("next").str)
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            Page(emptyList(), null)
        }

    /** a piece of a live chat (see the engine's chat) */
    suspend fun chat(token: String, replay: Boolean, offsetMs: Long = 0): ChatPage {
        val d = run("chat", token, replay, offsetMs)
        return ChatPage(d.at("items").arr.map { m ->
            ChatMessage(m.at("id").str ?: "", m.at("author").str ?: "", m.at("text").str ?: "", m.at("photo").str ?: "",
                m.at("offsetMs").long ?: 0, m.at("paid").str ?: "")
        }, d.at("next").str, d.at("waitMs").long ?: 5000)
    }

    /** a channel post's comments: not asked for here yet (the post shows without them) */
    suspend fun postComments(browseId: String, params: String): String? = null

    suspend fun comments(token: String): Page<Comment> {
        val d = run("comments", token)
        return Page(d.at("items").arr.map(::comment), d.at("next").str)
    }

    suspend fun channel(id: String, tab: Tab = Tab.VIDEOS): ChannelPage = channel(id, tab.params)

    /** The tab [params] stands for (one of [ChannelPage.tabs]); null is the channel's first tab, Home. */
    suspend fun channel(id: String, params: String?): ChannelPage {
        val d = run("channel", id, params)
        return ChannelPage(
            id = d.at("id").str ?: id, name = d.at("name").str ?: "", avatar = d.at("avatar").str ?: "",
            banner = d.at("banner").str ?: "", handle = d.at("handle").str ?: "", subsText = d.at("subsText").str ?: "",
            videoCountText = d.at("videoCountText").str ?: "", items = itemPage(d.at("items")),
            description = d.at("description").str ?: "", aboutToken = d.at("aboutToken").str,
            tabs = d.at("tabs").arr.mapNotNull { t ->
                ChannelTab(t.at("title").str ?: "", t.at("params").str ?: return@mapNotNull null, t.at("kind").str ?: "")
            },
            searchable = d.at("searchable").bool, linkText = d.at("linkText").str ?: "", linkMore = d.at("linkMore").str ?: "",
            featured = d.at("featured")?.let { item(it) as? Video }, featuredText = d.at("featuredText").str ?: "",
            shelves = shelfPage(d.at("shelves"), id), posts = postPage(d.at("posts")),
        )
    }

    /** more rows of a channel's Home tab */
    suspend fun shelvesMore(token: String, channelId: String): Page<Shelf> = shelfPage(run("shelvesMore", token, channelId), channelId)

    /** more of a channel's posts */
    suspend fun postsMore(token: String): Page<Post> = postPage(run("postsMore", token))

    /** the search inside a channel (more pages come from [browseMore]) */
    suspend fun channelSearch(id: String, query: String): Page<Item> = itemPage(run("channelSearch", id, query))

    /** what "...more" on a channel shows: the whole description, links, country, joined date, views */
    suspend fun channelAbout(token: String): ChannelAbout {
        val a = run("channelAbout", token)
        return ChannelAbout(
            description = a.at("description").str ?: "",
            links = a.at("links").arr.map { l ->
                ChannelLink(l.at("title").str ?: "", l.at("text").str ?: "", l.at("url").str ?: "", l.at("icon").str ?: "")
            },
            url = a.at("url").str ?: "", country = a.at("country").str ?: "", joinedText = a.at("joinedText").str ?: "",
            viewsText = a.at("viewsText").str ?: "", subsText = a.at("subsText").str ?: "", videoCountText = a.at("videoCountText").str ?: "",
        )
    }

    /** [seed]: a Mix's starting video on the other platforms; the engine here lists it without one */
    suspend fun playlist(id: String, seed: String = ""): PlaylistPage {
        val d = run("playlist", id)
        return PlaylistPage(
            id = d.at("id").str ?: id, title = d.at("title").str ?: "", author = d.at("author").str ?: "",
            countText = d.at("countText").str ?: "", items = itemPage(d.at("items")),
        )
    }

    suspend fun resolve(url: String): Pair<String, String>? {
        val d = run("resolve", url).arr
        val kind = d.getOrNull(0).str ?: return null
        val id = d.getOrNull(1).str ?: return null
        return kind to id
    }

    suspend fun feed(channelId: String): List<Video> = run("feed", channelId).arr.mapNotNull { item(it) as? Video }

    /** "3 days ago" / "3일 전" → seconds; null when it can't be read */
    fun ago(text: String): Long? {
        val m = Regex("(\\d+)\\s*(second|minute|hour|day|week|month|year|초|분|시간|일|주|개월|달|년)", RegexOption.IGNORE_CASE).find(text) ?: return null
        val n = m.groupValues[1].toLong()
        val unit = when (m.groupValues[2].lowercase()) {
            "second", "초" -> 1L
            "minute", "분" -> 60L
            "hour", "시간" -> 3600L
            "day", "일" -> 86400L
            "week", "주" -> 7 * 86400L
            "month", "개월", "달" -> 30 * 86400L
            else -> 365 * 86400L
        }
        return n * unit
    }

    /** WebVTT text of a caption track, optionally machine-translated to [to]. */
    fun captionUrl(c: Caption, to: String? = null): String =
        ServerVideo.captionUrl(c, to) ?: c.url + "&fmt=vtt" + (to?.takeIf { it != c.lang.substringBefore('-') }?.let { "&tlang=$it" } ?: "")

    // ------------------------------------------------------------------ JSON → the app's types
    private fun itemPage(e: JsonElement?) = Page(e.at("items").arr.mapNotNull(::item), e.at("next").str)

    private fun shelfPage(e: JsonElement?, channelId: String) = Page(e.at("items").arr.mapNotNull { r ->
        val items = r.at("items").arr.mapNotNull(::item)
        if (items.isEmpty()) null else Shelf(r.at("title").str ?: "", items, r.at("playlistId").str, r.at("tabParams").str)
    }, e.at("next").str)

    private fun postPage(e: JsonElement?) = Page(e.at("items").arr.mapNotNull { p ->
        Post(
            id = p.at("id").str ?: return@mapNotNull null, author = p.at("author").str ?: "", avatar = p.at("avatar").str ?: "",
            published = p.at("published").str ?: "", text = p.at("text").str ?: "",
            links = p.at("links").arr.mapNotNull { l ->
                val a = l.arr
                TextLink(a.getOrNull(0).int ?: return@mapNotNull null, a.getOrNull(1).int ?: return@mapNotNull null, a.getOrNull(2).str ?: return@mapNotNull null)
            },
            likes = p.at("likes").str ?: "", replies = p.at("replies").str ?: "",
            images = p.at("images").arr.mapNotNull { it.str },
            video = p.at("video")?.let { item(it) as? Video }, playlist = p.at("playlist")?.let { item(it) as? Playlist },
            poll = p.at("poll").arr.mapNotNull { it.str }, pollVotes = p.at("pollVotes").str ?: "",
        )
    }, e.at("next").str)

    private fun item(e: JsonElement): Item? {
        val id = e.at("id").str ?: return null
        return when (e.at("type").str) {
            "video" -> Video(
                id = id, title = e.at("title").str ?: "", author = e.at("author").str ?: "", channelId = e.at("channelId").str ?: "",
                lengthSec = e.at("lengthSec").int ?: 0, viewsText = e.at("viewsText").str ?: "", views = e.at("views").long ?: 0,
                publishedText = e.at("publishedText").str ?: "", publishedAt = e.at("publishedAt").long ?: 0,
                live = e.at("live").bool, short = e.at("short").bool, avatar = e.at("avatar").str ?: "",
            )
            "channel" -> Channel(id, e.at("name").str ?: "", e.at("avatar").str ?: "", e.at("subsText").str ?: "", e.at("handle").str ?: "")
            "playlist" -> Playlist(id, e.at("title").str ?: "", e.at("thumb").str ?: "", e.at("countText").str ?: "", e.at("author").str ?: "")
            else -> null
        }
    }

    private fun range(e: JsonElement?): LongRange? {
        val a = e.arr
        val s = a.getOrNull(0).long ?: return null
        val t = a.getOrNull(1).long ?: return null
        return s..t
    }

    private fun format(f: JsonElement) = Format(
        itag = f.at("itag").int ?: 0, url = f.at("url").str ?: "", mime = f.at("mime").str ?: "", codecs = f.at("codecs").str ?: "",
        width = f.at("width").int ?: 0, height = f.at("height").int ?: 0, fps = f.at("fps").int ?: 0, bitrate = f.at("bitrate").int ?: 0,
        contentLength = f.at("contentLength").long ?: 0, initRange = range(f.at("initRange")), indexRange = range(f.at("indexRange")),
        qualityLabel = f.at("qualityLabel").str ?: "", sampleRate = f.at("sampleRate").int ?: 0, channels = f.at("channels").int ?: 2,
        audioTrack = f.at("audioTrack").str, audioTrackName = f.at("audioTrackName").str,
        audioDefault = f.at("audioDefault").str?.let { it == "true" } ?: true, drc = f.at("drc").bool,
    )

    private fun stream(d: JsonElement) = Stream(
        id = d.at("id").str ?: "", title = d.at("title").str ?: "", author = d.at("author").str ?: "", channelId = d.at("channelId").str ?: "",
        lengthSec = d.at("lengthSec").int ?: 0, views = d.at("views").long ?: 0, description = d.at("description").str ?: "",
        keywords = d.at("keywords").arr.mapNotNull { it.str }, live = d.at("live").bool, hls = d.at("hls").str,
        video = d.at("video").arr.map(::format), audio = d.at("audio").arr.map(::format),
        captions = d.at("captions").arr.map { Caption(it.at("lang").str ?: "", it.at("name").str ?: "", it.at("url").str ?: "", it.at("auto").bool) },
        expiresAt = d.at("expiresAt").long ?: (Sys.nowMs() / 1000 + 18000), client = d.at("client").str ?: "",
        storyboard = d.at("storyboard").str,
    )

    private fun details(d: JsonElement) = Details(
        likesText = d.at("likesText").str ?: "", subsText = d.at("subsText").str ?: "", avatar = d.at("avatar").str ?: "",
        publishedText = d.at("publishedText").str ?: "", viewsText = d.at("viewsText").str ?: "",
        related = d.at("related").arr.mapNotNull(::item), relatedNext = d.at("relatedNext").str, commentsToken = d.at("commentsToken").str,
        chatToken = d.at("chatToken").str, chatReplay = d.at("chatReplay").bool,
        commentSorts = d.at("commentSorts").arr.mapNotNull { m ->
            val a = m.arr
            (a.getOrNull(0).str ?: return@mapNotNull null) to (a.getOrNull(1).str ?: return@mapNotNull null)
        },
        commentsCount = d.at("commentsCount").str ?: "",
        title = d.at("title").str ?: "", author = d.at("author").str ?: "", channelId = d.at("channelId").str ?: "",
        chapters = d.at("chapters").arr.mapNotNull { c ->
            Chapter(c.at("title").str ?: "", c.at("startMs").long ?: return@mapNotNull null, c.at("thumb").str ?: "")
        },
        // "Most replayed" (an older engine.js has none: then there is no wave)
        heat = d.at("heat")?.let { h ->
            Heat(h.at("points").arr.map { it.str?.toFloatOrNull() ?: 0f }, h.at("spanMs").long ?: 0, h.at("peakMs").long)
        } ?: Heat(),
    )

    private fun comment(c: JsonElement) = Comment(
        id = c.at("id").str ?: "", author = c.at("author").str ?: "", avatar = c.at("avatar").str ?: "", text = c.at("text").str ?: "",
        likes = c.at("likes").str ?: "", replies = c.at("replies").int ?: 0, published = c.at("published").str ?: "",
        channelId = c.at("channelId").str ?: "", repliesToken = c.at("repliesToken").str,
        byCreator = c.at("byCreator").bool, pinned = c.at("pinned").bool,
    )
}
