package app.tubehaus.engine

import app.tubehaus.ui.Quiet
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlin.concurrent.Volatile

/** Everything the app asks YouTube, straight from this device. */
object YouTube {

    enum class Filter(val params: String?) {
        ALL(null),
        VIDEOS("EgIQAQ%3D%3D"),
        CHANNELS("EgIQAg%3D%3D"),
        PLAYLISTS("EgIQAw%3D%3D"),
        SHORT("EgIYAQ%3D%3D"),          // videos under 4 minutes (used for Shorts)
    }

    enum class Tab(val params: String) {
        VIDEOS("EgZ2aWRlb3PyBgQKAjoA"),
        SHORTS("EgZzaG9ydHPyBgUKA5oBAA%3D%3D"),
        LIVE("EgdzdHJlYW1z8gYECgJ6AA%3D%3D"),
        PLAYLISTS("EglwbGF5bGlzdHPyBgQKAkIA"),
    }

    private fun enc(s: String) = urlEncode(s)

    // ------------------------------------------------------------------ search
    suspend fun search(query: String, filter: Filter = Filter.ALL): Page<Item> {
        val d = InnerTube.call("search", mapOf("query" to query, "params" to filter.params?.let { urlDecode(it) }))
        val root = d.at("contents")
        return Page(parseItems(root, sections = true), continuationOf(root))
    }

    /** a search with YouTube's filters (upload date, length, live, order) */
    suspend fun search(query: String, o: SearchOptions): Page<Item> {
        val d = InnerTube.call("search", mapOf("query" to query, "params" to o.params()))
        val root = d.at("contents")
        return Page(parseItems(root, sections = true), continuationOf(root))
    }

    suspend fun searchMore(token: String): Page<Item> {
        val d = InnerTube.call("search", mapOf("continuation" to token))
        val root = d.at("onResponseReceivedCommands")
        return Page(parseItems(root, sections = true), continuationOf(root))
    }

    suspend fun suggestions(q: String): List<String> {
        if (q.isBlank()) return emptyList()
        val t = Net.get("https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=${InnerTube.hl}&q=${enc(q)}")
        return parse(t).at("1").arr.mapNotNull { it.str }
    }

    // ------------------------------------------------------------------ player: the way to a video's streams, in [Play]
    /** the way to play videos picked in the player (Settings → Playback method), see [Play.force] */
    var force: String
        get() = Play.force
        set(v) { Play.force = v }
    val methods: List<String> get() = Play.methods
    suspend fun stream(id: String): Stream = Play.stream(id)
    fun prewarm(delayMs: Long = 0) = Play.prewarm(delayMs)
    /** a stream address refused (403) at byte [from]: see [Play.cut] */
    fun streamCut(url: String, from: Long): Boolean = Play.cut(url, from)
    internal suspend fun sabr(id: String): Stream = Play.sabr(id)
    suspend fun playerWith(id: String, c: Client): Stream = Play.playerWith(id, c)

    // ------------------------------------------------------------------ watch page
    /**
     * A piece of a live chat. Live: the newest lines, then ask again after [ChatPage.waitMs]. A replay: the lines
     * around [offsetMs] in the video, each with its time, so they can be shown as the video reaches them.
     */
    suspend fun chat(token: String, replay: Boolean, offsetMs: Long = 0): ChatPage {
        val body = buildMap<String, Any?> {
            put("continuation", token)
            if (replay) put("currentPlayerState", mapOf("playerOffsetMs" to offsetMs.toString()))
        }
        val d = InnerTube.call(if (replay) "live_chat/get_live_chat_replay" else "live_chat/get_live_chat", body)
        val c = d.at("continuationContents.liveChatContinuation")
        val items = c.at("actions").arr.flatMap { a ->
            val r = a.at("replayChatItemAction")
            if (r != null) {
                val off = r.at("videoOffsetTimeMsec").str?.toLongOrNull() ?: 0
                r.at("actions").arr.mapNotNull { chatLine(it, off) }
            } else listOfNotNull(chatLine(a, 0))
        }
        val cont = c.at("continuations").arr.firstOrNull()
        val data = cont?.let { it.at("invalidationContinuationData") ?: it.at("timedContinuationData") ?: it.at("liveChatReplayContinuationData") ?: it.at("reloadContinuationData") }
        return ChatPage(items, data.at("continuation").str, (data.at("timeoutMs").long ?: 5000).coerceIn(1000, 20_000))
    }

    private fun chatLine(a: JsonElement, offsetMs: Long): ChatMessage? {
        val item = a.at("addChatItemAction.item") ?: return null
        val r = item.at("liveChatTextMessageRenderer") ?: item.at("liveChatPaidMessageRenderer") ?: return null
        // an ordinary emoji's id is the emoji itself; a channel's or YouTube's own is a picture: its short name
        val text = r.at("message.runs").arr.joinToString("") { run ->
            run.at("text").str ?: run.at("emoji.emojiId").str?.takeIf { !run.at("emoji.isCustomEmoji").bool }
                ?: run.at("emoji.shortcuts").arr.firstOrNull()?.str ?: ""
        }
        return ChatMessage(r.at("id").str ?: "", r.at("authorName").text ?: "", text, bestImage(r.at("authorPhoto")), offsetMs,
            r.at("purchaseAmountText").text ?: "")
    }

    suspend fun details(id: String): Details {
        val d = InnerTube.call("next", mapOf("videoId" to id))
        val watch = d.at("contents.twoColumnWatchNextResults")
        val primary = watch?.findFirst("videoPrimaryInfoRenderer")
        val owner = watch?.findFirst("videoOwnerRenderer")
        val like = watch?.findFirst("segmentedLikeDislikeButtonViewModel")
        val related = watch.at("secondaryResults.secondaryResults")
        val panels = d.at("engagementPanels").arr.map { it.at("engagementPanelSectionListRenderer") }
        val comments = panels.firstOrNull { it.at("panelIdentifier").str == "engagement-panel-comments-section" }
        val commentsToken = comments.at("content")?.findFirst("token").str
            ?: watch?.findAll("itemSectionRenderer")?.firstOrNull { it.at("sectionIdentifier").str == "comment-item-section" }
                ?.findFirst("token").str
        return Details(
            title = primary.at("title").text ?: "",
            author = owner.at("title").text ?: "",
            channelId = owner.at("navigationEndpoint.browseEndpoint.browseId").str ?: "",
            likesText = like.at("likeButtonViewModel.likeButtonViewModel.toggleButtonViewModel.toggleButtonViewModel.defaultButtonViewModel.buttonViewModel.title").str ?: "",
            subsText = owner.at("subscriberCountText").text ?: "",
            avatar = bestImage(owner.at("thumbnail")).ifEmpty { bestImage(watch?.findFirst("decoratedAvatarViewModel")) },
            publishedText = primary.at("relativeDateText").text ?: primary.at("dateText").text ?: "",
            viewsText = primary.at("viewCount.videoViewCountRenderer.viewCount").text ?: "",
            related = parseItems(related),
            relatedNext = continuationOf(related),
            commentsToken = commentsToken,
            chatToken = watch.at("conversationBar.liveChatRenderer.continuations").arr.firstOrNull()?.findFirst("continuation").str,
            chatReplay = watch.at("conversationBar.liveChatRenderer.isReplay").bool,
            // "Top" / "Newest" sit in the comments panel's header
            commentSorts = comments.at("header")?.findFirst("sortFilterSubMenuRenderer", emptySet()).at("subMenuItems").arr.mapNotNull { m ->
                val t = m.findFirst("token", emptySet()).str ?: return@mapNotNull null
                (m.at("title").str ?: return@mapNotNull null) to t
            },
            commentsCount = comments.at("header")?.findFirst("contextualInfo").text ?: "",
            // the chapters the seek bar shows (the video's own, or YouTube's automatic ones)
            chapters = d.at("playerOverlays.playerOverlayRenderer.decoratedPlayerBarRenderer.decoratedPlayerBarRenderer.playerBar.multiMarkersPlayerBarRenderer.markersMap").arr
                .firstOrNull { (it.at("key").str ?: "").contains("CHAPTERS") }?.at("value.chapters").arr.mapNotNull { c ->
                    val r = c.at("chapterRenderer") ?: return@mapNotNull null
                    Chapter(r.at("title").text ?: "", r.at("timeRangeStartMillis").long ?: return@mapNotNull null, bestImage(r.at("thumbnail")))
                },
            heat = heatOf(d),
            music = Music.videoMusic(d),
        )
    }

    suspend fun relatedMore(token: String): Page<Item> {
        val d = InnerTube.call("next", mapOf("continuation" to token))
        val root = d.at("onResponseReceivedEndpoints")
        return Page(parseItems(root), continuationOf(root))
    }

    /**
     * The Shorts YouTube's own app plays after [seed], 8 to a page ([cont] for the next page), from its
     * Shorts-only list (reel_watch_sequence). They come as ids only: the title arrives with each one's stream.
     * The list's key is what the Shorts page itself carries, {1: id, 5: {3: 12}}, made here from the id.
     */
    suspend fun shortsAfter(seed: String, cont: String? = null): Page<Video> {
        val key = cont ?: run {
            val id = seed.encodeToByteArray()
            val b = byteArrayOf(0x0a, id.size.toByte()) + id + byteArrayOf(0x2a, 2, 0x18, 12)
            @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
            urlEncode(kotlin.io.encoding.Base64.encode(b))      // as the page has it: "...GAw%3D"
        }
        val d = InnerTube.call("reel/reel_watch_sequence", mapOf("sequenceParams" to key), Clients.VISIONOS)
        val ids = d.at("entries").arr.mapNotNull { it.at("command.reelWatchEndpoint.videoId").str }
            .filter { it != seed && Regex("[\\w-]{11}").matches(it) }.distinct()
        return Page(ids.map { Video(it, "", short = true) }, d.at("continuation").str ?: d.at("continuationEndpoint.continuationCommand.token").str)
    }

    /** One page of comments, or of replies when [token] is a thread's replies token. */
    suspend fun comments(token: String): Page<Comment> {
        // a post's comments page through "browse", a video's through "next": the token says which ("B:" in front)
        val post = token.startsWith("B:")
        val d = InnerTube.call(if (post) "browse" else "next", mapOf("continuation" to token.removePrefix("B:")))
        fun mark(t: String?) = if (post && t != null) "B:$t" else t
        val payloads = HashMap<String, JsonElement>()
        for (m in d.at("frameworkUpdates.entityBatchUpdate.mutations").arr) {
            val p = m.at("payload.commentEntityPayload") ?: continue
            p.at("properties.commentId").str?.let { payloads[it] = p }
        }
        val endpoints = d.at("onResponseReceivedEndpoints").arr
        // the items of this page: the last list in the response (the first one is the header on page 1)
        val items = endpoints.flatMap {
            (it.at("reloadContinuationItemsCommand.continuationItems") ?: it.at("appendContinuationItemsAction.continuationItems")).arr
        }
        val out = ArrayList<Comment>()
        for (it in items) {
            val thread = it.at("commentThreadRenderer")
            val vm = (thread?.at("commentViewModel.commentViewModel") ?: it.at("commentViewModel")) ?: continue
            val cid = vm.at("commentId").str ?: continue
            val p = payloads[cid] ?: continue
            val token2 = mark(thread?.at("replies")?.findFirst("token").str)
            out += Comment(
                id = cid,
                author = p.at("author.displayName").str ?: "",
                avatar = https(p.at("author.avatarThumbnailUrl").str),
                text = p.at("properties.content.content").str ?: "",
                likes = p.at("toolbar.likeCountNotliked").str?.trim() ?: "",
                replies = countOf(p.at("toolbar.replyCount").str).toInt(),
                published = p.at("properties.publishedTime").str ?: "",
                channelId = p.at("author.channelId").str ?: "",
                repliesToken = token2,
                byCreator = p.at("author.isCreator").bool,
                pinned = vm.at("pinnedText") != null,
            )
        }
        val next = items.lastOrNull()?.let { last ->
            (last.at("continuationItemRenderer") ?: return@let null).let { cr ->
                mark(cr.findFirst("token").str)
            }
        }
        return Page(out, next)
    }

    /** a community post's comments: its own page asked for, and the comments' first token found in it */
    suspend fun postComments(browseId: String, params: String): String? {
        val d = InnerTube.call("browse", mapOf("browseId" to browseId, "params" to params))
        val section = d.findAll("itemSectionRenderer").firstOrNull { it.at("sectionIdentifier").str == "comment-item-section" }
            ?: d.findAll("itemSectionRenderer").lastOrNull()
        return section?.findFirst("continuationCommand")?.at("token").str?.let { "B:$it" }
    }

    // ------------------------------------------------------------------ channels and playlists
    /** the search box inside a channel */
    private const val CHANNEL_SEARCH = "EgZzZWFyY2jyBgQKAloA"

    suspend fun channel(id: String, tab: Tab = Tab.VIDEOS): ChannelPage = channel(id, tab.params)

    /** The tab [params] stands for (one of [ChannelPage.tabs]); null is the channel's first tab, Home. */
    suspend fun channel(id: String, params: String?, lang: String = InnerTube.hl): ChannelPage {
        val d = InnerTube.call("browse", mapOf("browseId" to id, "params" to params?.let(::urlDecode)), lang = lang)
        val tabs = d.at("contents.twoColumnBrowseResultsRenderer.tabs").arr
        val sel = selectedTab(d)
        val sections = sel.at("sectionListRenderer.contents").arr
        val player = sections.firstNotNullOfOrNull { it.at("itemSectionRenderer.contents.0.channelVideoPlayerRenderer") }
        val head = d.at("header")?.findFirst("pageHeaderViewModel")
        val attr = head.at("attribution.attributionViewModel")
        val rows = head.at("metadata.contentMetadataViewModel.metadataRows").arr.map { r ->
            r.at("metadataParts").arr.mapNotNull { it.at("text").text }
        }.flatten()
        val stats = rows.filter { !it.startsWith("@") && it.any(Char::isDigit) }   // [subscribers, videos]
        val old = d.at("header.c4TabbedHeaderRenderer")
        val meta = d.at("metadata.channelMetadataRenderer")
        val preview = head?.findFirst("descriptionPreviewViewModel")
        return ChannelPage(
            id = id,
            name = head.at("title").text ?: old.at("title").str ?: meta.at("title").str ?: "",
            avatar = bestImage(head.at("image") ?: old.at("avatar") ?: meta.at("avatar")),
            banner = bestImage(head.at("banner") ?: old.at("banner")),
            handle = rows.firstOrNull { it.startsWith("@") } ?: "",
            subsText = stats.getOrNull(0) ?: old.at("subscriberCountText").text ?: "",
            videoCountText = stats.getOrNull(1) ?: "",
            items = Page(parseItems(sel), continuationOf(sel)),
            description = preview.at("description.content").str ?: meta.at("description").str ?: "",
            // "...more" opens a panel that is loaded with this token
            aboutToken = (preview ?: head)?.findFirst("continuationCommand").at("token").str,
            tabs = tabs.mapNotNull { t ->
                val r = t.at("tabRenderer") ?: return@mapNotNull null
                val p = r.at("endpoint.browseEndpoint.params").str ?: return@mapNotNull null
                val kind = r.at("endpoint.commandMetadata.webCommandMetadata.url").str?.substringAfterLast('/') ?: ""
                ChannelTab(r.at("title").str ?: kind, p, kind)
            },
            searchable = tabs.any { it.at("expandableTabRenderer") != null },
            linkText = attr.at("text.content").str?.trim() ?: "",
            linkMore = attr.at("suffix.content").str?.trim() ?: "",
            featured = player?.at("videoId").str?.let { v ->
                val views = player.at("viewCountText").text ?: ""
                Video(v, player.at("title").text ?: "", author = head.at("title").text ?: "", channelId = id,
                    viewsText = views, views = countOf(views), publishedText = player.at("publishedTimeText").text ?: "")
            },
            featuredText = player.at("description").text ?: "",
            shelves = Page(parseShelves(sections, id), continuationOf(sel)),
            posts = Page(parsePosts(sel), continuationOf(sel)),
            sorts = channelSorts(sel),
        )
    }

    /** the chips over a channel's videos: chipViewModel now, chipCloudChipRenderer before */
    private fun channelSorts(sel: JsonElement?): List<ChannelSort> {
        sel ?: return emptyList()
        val now = sel.findAll("chipViewModel").mapNotNull { c ->
            val t = c.at("text").str ?: c.at("text").text ?: return@mapNotNull null
            val tok = c.findFirst("continuationCommand").at("token").str ?: return@mapNotNull null
            ChannelSort(t, tok, c.at("selected").bool)
        }
        if (now.isNotEmpty()) return now
        return sel.findAll("chipCloudChipRenderer").mapNotNull { c ->
            val t = c.at("text").text ?: return@mapNotNull null
            val tok = c.findFirst("continuationCommand").at("token").str ?: return@mapNotNull null
            ChannelSort(t, tok, c.at("isSelected").bool)
        }
    }

    /** the content of the tab a browse response opened */
    private fun selectedTab(d: JsonElement): JsonElement? {
        val tabs = d.at("contents.twoColumnBrowseResultsRenderer.tabs").arr
        val t = tabs.firstOrNull { it.at("tabRenderer.selected").bool || it.at("expandableTabRenderer.selected").bool } ?: tabs.firstOrNull()
        return (t.at("tabRenderer") ?: t.at("expandableTabRenderer")).at("content")
    }

    /** more rows of a channel's Home tab */
    suspend fun shelvesMore(token: String, channelId: String): Page<Shelf> {
        val d = InnerTube.call("browse", mapOf("continuation" to token))
        val root = d.at("onResponseReceivedActions") ?: d.at("onResponseReceivedEndpoints")
        val sections = root.arr.flatMap { it.at("appendContinuationItemsAction.continuationItems").arr }
        return Page(parseShelves(sections, channelId), continuationOf(root))
    }

    /** more of a channel's posts */
    suspend fun postsMore(token: String): Page<Post> {
        val d = InnerTube.call("browse", mapOf("continuation" to token))
        val root = d.at("onResponseReceivedActions") ?: d.at("onResponseReceivedEndpoints")
        return Page(parsePosts(root), continuationOf(root))
    }

    /** the search inside a channel (more pages come from [browseMore]) */
    suspend fun channelSearch(id: String, query: String): Page<Item> {
        val d = InnerTube.call("browse", mapOf("browseId" to id, "params" to urlDecode(CHANNEL_SEARCH), "query" to query))
        val sel = selectedTab(d)
        return Page(parseItems(sel), continuationOf(sel))
    }

    /** what "...more" on a channel shows: the whole description, links, country, joined date, views */
    suspend fun channelAbout(token: String): ChannelAbout {
        val d = InnerTube.call("browse", mapOf("continuation" to token))
        val a = d.findFirst("aboutChannelViewModel") ?: throw YtError("This channel has no details", YtError.Kind.UNAVAILABLE)
        return ChannelAbout(
            description = a.at("description").str ?: "",
            links = a.at("links").arr.mapNotNull { l ->
                val m = l.at("channelExternalLinkViewModel") ?: return@mapNotNull null
                val text = m.at("link.content").str ?: return@mapNotNull null
                // YouTube's redirect page carries the real address in q=
                val redirect = m.findFirst("urlEndpoint").at("url").str ?: ""
                val url = Regex("[?&]q=([^&]+)").find(redirect)?.groupValues?.get(1)?.let(::urlDecode)
                    ?: if (text.startsWith("http")) text else "https://$text"
                ChannelLink(m.at("title.content").str ?: text, text, url, m.at("favicon.sources").arr.lastOrNull().at("url").str ?: "")
            },
            url = a.at("displayCanonicalChannelUrl").str ?: a.at("canonicalChannelUrl").str ?: "",
            country = a.at("country").str ?: "",
            joinedText = a.at("joinedDateText.content").str ?: a.at("joinedDateText").text ?: "",
            viewsText = a.at("viewCountText").str ?: a.at("viewCountText").text ?: "",
            subsText = a.at("subscriberCountText").str ?: a.at("subscriberCountText").text ?: "",
            videoCountText = a.at("videoCountText").str ?: a.at("videoCountText").text ?: "",
        )
    }

    suspend fun browseMore(token: String): Page<Item> {
        val d = InnerTube.call("browse", mapOf("continuation" to token))
        val root = d.at("onResponseReceivedActions") ?: d.at("onResponseReceivedEndpoints")
        return Page(parseItems(root), continuationOf(root))
    }

    /**
     * A playlist's page. A Mix (an id starting with "RD") isn't a stored playlist: YouTube makes it from a video and
     * lists it only beside that video ("next"), while "browse" answers "This playlist type is unviewable" with no
     * videos. [seed] is the video it starts from (Playlist.seed); "RD" + a video's id needs none.
     */
    suspend fun playlist(id: String, seed: String = ""): PlaylistPage {
        if (id.startsWith("RD")) mix(id, seed)?.let { return it }
        val d = InnerTube.call("browse", mapOf("browseId" to if (id.startsWith("VL")) id else "VL$id"))
        val head = d.at("header")?.findFirst("pageHeaderViewModel")
        val rows = head.at("metadata.contentMetadataViewModel.metadataRows").arr.map { r ->
            r.at("metadataParts").arr.mapNotNull { it.at("text").text }
        }
        val content = d.at("contents")
        return PlaylistPage(
            id = id,
            title = head.at("title").text ?: d.at("metadata.playlistMetadataRenderer.title").str ?: "",
            author = rows.firstOrNull()?.firstOrNull() ?: "",
            countText = rows.flatten().firstOrNull { it.any(Char::isDigit) } ?: "",
            items = Page(parseItems(content).filterIsInstance<Video>(), playlistContinuationOf(content)),
        )
    }

    /** a Mix as the watch page's side list has it (about 25 videos, no more pages); null when YouTube gives none */
    private suspend fun mix(id: String, seed: String): PlaylistPage? {
        val d = InnerTube.call("next", mapOf("playlistId" to id, "videoId" to seed.ifEmpty { null }))
        val list = d.at("contents.twoColumnWatchNextResults.playlist.playlist") ?: return null
        val videos = parseItems(list.at("contents")).filterIsInstance<Video>()
        if (videos.isEmpty()) return null
        return PlaylistPage(
            id = id,
            title = list.at("title").text ?: "",
            author = list.at("ownerName").text ?: "",
            countText = "",
            items = Page(videos, null),
        )
    }

    /** youtube.com/@handle, /c/name, /watch?v=, youtu.be/... -> what it points to */
    suspend fun resolve(url: String): Pair<String, String>? {
        Regex("(?:v=|youtu\\.be/|shorts/|live/|embed/)([\\w-]{11})").find(url)?.let { return "video" to it.groupValues[1] }
        Regex("list=([\\w-]+)").find(url)?.let { return "playlist" to it.groupValues[1] }
        Regex("channel/(UC[\\w-]{22})").find(url)?.let { return "channel" to it.groupValues[1] }
        val full = if (url.startsWith("@")) "https://www.youtube.com/$url" else url
        val d = InnerTube.call("navigation/resolve_url", mapOf("url" to full))
        d.at("endpoint.browseEndpoint.browseId").str?.let { return "channel" to it }
        d.at("endpoint.watchEndpoint.videoId").str?.let { return "video" to it }
        return null
    }

    // ------------------------------------------------------------------ feeds
    private val rssState = RssState()

    /**
     * A channel's latest uploads: its RSS feed (exact times, one small request), or when that
     * fails its Videos tab, with the times worked out from "3 days ago".
     */
    suspend fun feed(channelId: String): List<Video> {
        var failed = false
        if (!rssState.down(Sys.nowMs())) {
            try {
                return rss(channelId).also { rssState.ok() }
            } catch (e: okio.IOException) {
                if (e is HttpError && e.code !in 500..599 && e.code != 404) throw e
                // YouTube's own answer, or none in time. A connection lost while the phone changes networks says nothing
                // about the feeds, and the page, which is asked again then, often still loads
                failed = e is HttpError || e is java.net.SocketTimeoutException
            }
        }
        val lang = InnerTube.hl
        val c = channel(channelId, Tab.VIDEOS.params, lang)
        // the channel's Videos tab (when the RSS feed is down) also lists members-only videos, which won't play here
        val videos = c.items.items.filterIsInstance<Video>().filter { !it.members }
        if (failed && videos.isNotEmpty()) rssState.failed(Sys.nowMs())
        // titles and words stay in the app's language. Where its "3 hours ago" can't be read, the dates come from
        // the same page in English: without them the feed lay one channel after the other (#512)
        val english = if (lang != "en" && videos.any { it.publishedText.isNotBlank() } && videos.none { feedAge(it.publishedText, lang) != null })
            channel(channelId, Tab.VIDEOS.params, "en").items.items.filterIsInstance<Video>().associate { it.id to feedAge(it.publishedText, "en") }
            else emptyMap()
        val now = Sys.nowMs() / 1000
        return videos.map { v ->
            val age = feedAge(v.publishedText, lang) ?: english[v.id]
            v.copy(author = v.author.ifEmpty { c.name }, channelId = channelId, publishedAt = age?.let { now - it } ?: 0)
        }
    }

    /** "3 days ago" / "3일 전" → seconds; null when it can't be read */
    fun ago(text: String): Long? {
        // also the short spellings YouTube uses in some lists ("5 min ago", "2 hr", "3 wk", "1 mo", "2 yr")
        val m = Regex("(\\d+)\\s*(second|sec|minute|min|hour|hr|day|week|wk|month|mo|year|yr|초|분|시간|일|주|개월|달|년)", RegexOption.IGNORE_CASE).find(text) ?: return null
        val n = m.groupValues[1].toLong()
        val unit = when (m.groupValues[2].lowercase()) {
            "second", "sec", "초" -> 1L
            "minute", "min", "분" -> 60L
            "hour", "hr", "시간" -> 3600L
            "day", "일" -> 86400L
            "week", "wk", "주" -> 7 * 86400L
            "month", "mo", "개월", "달" -> 30 * 86400L
            else -> 365 * 86400L
        }
        return n * unit
    }

    private suspend fun rss(channelId: String): List<Video> {
        val xml = Net.get("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId")
        val author = Regex("<author>\\s*<name>([^<]*)</name>").find(xml)?.groupValues?.get(1)?.let(::unxml) ?: ""
        return Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL).findAll(xml).mapNotNull { m ->
            val e = m.groupValues[1]
            val id = Regex("<yt:videoId>([\\w-]{11})</yt:videoId>").find(e)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = Regex("<title>([^<]*)</title>").find(e)?.groupValues?.get(1)?.let(::unxml) ?: ""
            val pub = Regex("<published>([^<]+)</published>").find(e)?.groupValues?.get(1)
            val views = Regex("views=\"(\\d+)\"").find(e)?.groupValues?.get(1)?.toLongOrNull() ?: 0
            val short = e.contains("/shorts/")
            Video(
                id, title, author, channelId,
                views = views,
                publishedAt = pub?.let { Sys.isoSeconds(it) } ?: 0,
                short = short,
            )
        }.toList()
    }

    private fun unxml(s: String) = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")

    /** WebVTT text of a caption track, optionally machine-translated to [to]. */
    fun captionUrl(c: Caption, to: String? = null): String {
        if (c.url.startsWith("file:")) return c.url        // saved with a download: as it is
        ServerVideo.captionUrl(c, to)?.let { return it }
        val track = c.url + "&fmt=vtt"
        val tl = to?.takeIf { it != c.lang.substringBefore('-') } ?: return track
        // YouTube's own translation (tlang) answers apps 429 now: the track translated on this device
        return runCatching { Sabr.translatedUrl(track, tl) }.getOrElse { "$track&tlang=$tl" }
    }
}
