package app.tubehaus.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Turns the many shapes YouTube uses for "a video in a list" into Video / Channel / Playlist.
// Old renderers (videoRenderer, channelRenderer...) and the newer view models
// (lockupViewModel, shortsLockupViewModel) are both still in use, sometimes in one response.

private val ITEM_KEYS = setOf(
    "videoRenderer", "compactVideoRenderer", "gridVideoRenderer", "playlistVideoRenderer",
    "lockupViewModel", "shortsLockupViewModel", "reelItemRenderer",
    "channelRenderer", "playlistRenderer", "playlistPanelVideoRenderer",
)

private val ID = Regex("[\\w-]{11}")
private val UC = Regex("UC[\\w-]{22}")
/** "1.2M views", "조회수 79만회", "12K watching", "1,7 млн переглядів" */
private val VIEWS = Regex("(?i)\\bviews?\\b|\\bwatching\\b|조회수|시청 ?중|vues?\\b|visualiza|просмотр|перегляд|дивляться|व्यू|ditonton|görüntüleme|ভিউ|观看|回視聴|Aufrufe")
/** "3 days ago", "3일 전", "Streamed 2 weeks ago" */
private val AGO = Regex("(?i)\\bago\\b|전\$|^streamed|스트리밍|^il y a|^há |назад|тому\$|पहले|yang lalu|önce|আগে|前\$|^hace |^vor ")

/**
 * Every item below [root], in order, without duplicates. [sections] (search results): a video in one of
 * YouTube's titled shelves of its own suggestions carries that title ([Video.section]); a shelf of Shorts doesn't count.
 */
fun parseItems(root: JsonElement?, sections: Boolean = false): List<Item> {
    if (root == null) return emptyList()
    val out = LinkedHashMap<String, Item>()
    fun walk(e: JsonElement, section: String) {
        when (e) {
            is JsonObject -> for ((k, v) in e) {
                if (k in ITEM_KEYS) {
                    parseItem(k, v)?.let { if (it.id !in out) out[it.id] = if (section.isNotEmpty() && it is Video && !it.short) it.copy(section = section) else it }
                } else if (sections && k == "shelfRenderer") {
                    walk(v, searchShelfTitle(v) ?: section)
                } else if (k !in NOISE && k != "continuationItemRenderer") walk(v, section)
            }
            is JsonArray -> for (x in e) walk(x, section)
            else -> {}
        }
    }
    walk(root, "")
    return out.values.toList()
}

/** a search shelf's title when it is a list of YouTube's suggestions (not Shorts, not untitled) */
private fun searchShelfTitle(v: JsonElement): String? {
    val t = v.at("title").text?.trim().orEmpty()
    if (t.isEmpty()) return null
    if (v.findAll("reelItemRenderer").isNotEmpty() || v.findAll("shortsLockupViewModel").isNotEmpty()) return null
    return t
}

/** The last "load more" token below [root] (the one that continues this list). */
fun continuationOf(root: JsonElement?): String? {
    if (root == null) return null
    val renderers = root.findAll("continuationItemRenderer") + root.findAll("continuationItemViewModel")
    return renderers.mapNotNull { it.findFirst("token").str }.lastOrNull()
}

/** A playlist's "load more": the one ending its videos' section. A section after it has one too, and the last one isn't theirs. */
fun playlistContinuationOf(contents: JsonElement?): String? = continuationOf(contents?.findFirst("itemSectionRenderer") ?: contents)

fun parseItem(kind: String, v: JsonElement): Item? = try {
    when (kind) {
        "videoRenderer", "compactVideoRenderer", "gridVideoRenderer", "playlistVideoRenderer", "playlistPanelVideoRenderer" -> videoRenderer(v)
        "lockupViewModel" -> lockup(v)
        "shortsLockupViewModel" -> shortsLockup(v)
        "reelItemRenderer" -> v.at("videoId").str?.let {
            Video(it, v.at("headline").text ?: "", viewsText = v.at("viewCountText").text ?: "", short = true)
        }
        "channelRenderer" -> channelRenderer(v)
        "playlistRenderer" -> playlistRenderer(v)
        else -> null
    }
} catch (e: Exception) {
    null       // one odd item must never sink the whole list
}

fun https(u: String?): String = when {
    u.isNullOrEmpty() -> ""
    u.startsWith("//") -> "https:$u"
    else -> u
}

private val SERVER_PICTURE = Regex("^(?:https?://[^/]+)?/(ggpht|vi|vi_webp|sb)/(.+)$")

/**
 * A picture address the app can open: subscriptions brought over from the TubeHaus web, Invidious or
 * FreeTube keep that server's own paths (/ggpht/..., /vi/...), which only that server answers.
 * Files on the device (absolute paths) are left as they are.
 */
fun imageUrl(u: String): String {
    if (u.startsWith("//")) return "https:$u"
    if (u.contains("ytimg.com/") || u.contains("ggpht.com/") || u.contains("googleusercontent.com/")) return u
    val m = SERVER_PICTURE.find(u) ?: return u
    val rest = m.groupValues[2]
    return if (m.groupValues[1] == "ggpht") "https://yt3.ggpht.com/$rest" else "https://i.ytimg.com/${m.groupValues[1]}/$rest"
}

/** The largest image in a {thumbnails:[...]} or {sources:[...]} list. */
fun bestImage(e: JsonElement?): String {
    val list = e?.findFirst("thumbnails")?.arr?.takeIf { it.isNotEmpty() } ?: e?.findFirst("sources")?.arr ?: return ""
    return https(list.maxByOrNull { (it.at("width").int ?: 0) }?.at("url").str)
}

private fun videoRenderer(v: JsonElement): Video? {
    val id = v.at("videoId").str?.takeIf { ID.matches(it) } ?: return null
    val byline = v.at("longBylineText") ?: v.at("ownerText") ?: v.at("shortBylineText")
    val channelId = byline?.findFirst("browseId").str ?: ""
    val badges = v.at("badges")?.findAll("style")?.mapNotNull { it.str } ?: emptyList()
    val overlays = v.at("thumbnailOverlays")?.findAll("style")?.mapNotNull { it.str } ?: emptyList()
    val views = v.at("viewCountText").text ?: v.at("videoInfo").text ?: ""
    val live = "BADGE_STYLE_TYPE_LIVE_NOW" in badges || "LIVE" in overlays
    val length = v.at("lengthText").text?.let(::secondsOf) ?: v.at("lengthSeconds").int ?: 0
    return Video(
        id = id,
        title = v.at("title").text ?: v.at("headline").text ?: "",
        author = byline.text ?: "",
        channelId = channelId,
        lengthSec = length,
        viewsText = views,
        views = countOf(views),
        publishedText = v.at("publishedTimeText").text ?: "",
        live = live,
        short = v.at("navigationEndpoint.reelWatchEndpoint") != null || "SHORTS" in overlays,
        members = badges.any { "MEMBERS" in it },
        avatar = bestImage(v.at("channelThumbnailSupportedRenderers") ?: v.at("channelThumbnail")),
    )
}

private fun lockup(v: JsonElement): Item? {
    val id = v.at("contentId").str ?: return null
    // an ad among the results (search sorted by views has them): no title, nothing to open
    if (v.at("metadata.feedAdMetadataViewModel") != null) return null
    val type = v.at("contentType").str ?: ""
    val meta = v.at("metadata.lockupMetadataViewModel")
    val title = meta.at("title").text ?: ""
    val rows = meta?.at("metadata.contentMetadataViewModel.metadataRows").arr.map { row ->
        row.at("metadataParts").arr.mapNotNull { it.at("text").text }
    }.filter { it.isNotEmpty() }
    val image = v.at("contentImage")
    val badges = image?.findAll("thumbnailBadgeViewModel") ?: emptyList()
    val badgeText = badges.mapNotNull { it.at("text").str }.firstOrNull() ?: ""
    val live = badges.any { (it.at("badgeStyle").str ?: "").contains("LIVE") }
    val channelId = (meta?.findAll("browseId", skip = setOf("menuButton"))?.mapNotNull { it.str } ?: emptyList())
        .firstOrNull { UC.matches(it) } ?: ""
    if (type == "LOCKUP_CONTENT_TYPE_VIDEO" || (type.isEmpty() && ID.matches(id))) {
        // channel pages show [views, date]; everywhere else [channel] then [views, date]
        val (author, stats) = when {
            rows.isEmpty() -> "" to emptyList()
            rows.size == 1 -> "" to rows[0]
            else -> rows[0].first() to rows[1]
        }
        // where the views and the date sit differs by page and by YouTube's experiments: look for them by
        // what they say first, by position second
        val parts = rows?.flatten().orEmpty()
        val viewsText = parts.firstOrNull { VIEWS.containsMatchIn(it) } ?: stats.getOrNull(0) ?: ""
        val dateText = parts.firstOrNull { it != viewsText && AGO.containsMatchIn(it) } ?: stats.getOrNull(1)?.takeIf { it != viewsText } ?: ""
        return Video(
            id = id, title = title, author = author, channelId = channelId,
            // the duration isn't always the first badge (a "New" or "4K" one can come first) (#452)
            lengthSec = secondsOf(badges.mapNotNull { it.at("text").str }.firstOrNull(::isLength)),
            viewsText = viewsText, views = countOf(viewsText),
            publishedText = dateText,
            live = live,
            avatar = bestImage(meta?.at("image")),
            // channel pages put a "Members only" badge in a metadata row of its own
            members = meta?.findAll("badgeStyle")?.any { (it.str ?: "").contains("MEMBERS") } == true,
        )
    }
    // playlists, mixes, albums, podcasts: all open as a playlist
    val kind = listKind(id, type)
    return Playlist(
        id = id, title = title,
        thumb = bestImage(image),
        countText = badgeText,
        // a Mix has no owner: its first row only says "Playlist"
        author = if (kind == Playlist.Kind.MIX) "" else rows?.firstOrNull()?.firstOrNull() ?: "",
        // a Mix starts from a video: the one a tap on it plays
        seed = if (id.startsWith("RD")) v.at("rendererContext.commandContext.onTap.innertubeCommand.watchEndpoint.videoId").str ?: "" else "",
        kind = kind,
    )
}

/**
 * An album ("OLAK…", or what YouTube types as one), a Mix ("RD…" made from a video, a channel or a genre;
 * "RDCLAK…" are YouTube Music's own playlists), else a playlist.
 */
internal fun listKind(id: String, type: String = ""): Playlist.Kind = when {
    type == "LOCKUP_CONTENT_TYPE_ALBUM" || id.startsWith("OLAK") -> Playlist.Kind.ALBUM
    id.startsWith("RD") && !id.startsWith("RDCLAK") -> Playlist.Kind.MIX
    else -> Playlist.Kind.PLAYLIST
}

private fun shortsLockup(v: JsonElement): Video? {
    val id = v.at("onTap.innertubeCommand.reelWatchEndpoint.videoId").str
        ?: v.at("entityId").str?.substringAfterLast('-')?.takeIf { ID.matches(it) }
        ?: return null
    // the newer layout keeps the views in a second row of parts
    val views = v.at("overlayMetadata.secondRow.metadataParts")?.arr?.firstOrNull()?.at("text")?.text ?: v.at("overlayMetadata.secondaryText").text ?: ""
    // (in search the age stands in the same text: "2.7M views · 1 day ago")
    return Video(id, v.at("overlayMetadata.primaryText").text ?: "", viewsText = views.substringBefore(" · "), views = countOf(views),
        publishedText = views.substringAfter(" · ", ""), short = true)
}

private fun channelRenderer(v: JsonElement): Channel? {
    val id = v.at("channelId").str ?: return null
    // since 2024 "subscriberCountText" holds the @handle and "videoCountText" the subscribers
    val a = v.at("subscriberCountText").text ?: ""
    val b = v.at("videoCountText").text ?: ""
    val handle = listOf(a, b).firstOrNull { it.startsWith("@") } ?: ""
    val subs = listOf(a, b).firstOrNull { !it.startsWith("@") && it.isNotBlank() } ?: ""
    return Channel(id, v.at("title").text ?: "", bestImage(v.at("thumbnail")), subs, handle)
}

private fun playlistRenderer(v: JsonElement): Playlist? {
    val id = v.at("playlistId").str ?: return null
    return Playlist(
        id, v.at("title").text ?: "",
        bestImage(v.at("thumbnails")),
        v.at("videoCountText").text ?: v.at("videoCount").str ?: "",
        v.at("shortBylineText").text ?: v.at("longBylineText").text ?: "",
        seed = if (id.startsWith("RD")) v.at("navigationEndpoint.watchEndpoint.videoId").str ?: "" else "",
        kind = listKind(id),
    )
}

// ---------------------------------------------------------------- channel Home and Posts

/** Where a link in a YouTube text goes, as an address; outside links lose YouTube's redirect page. */
fun linkOf(e: JsonElement?): String? {
    if (e == null) return null
    e.at("urlEndpoint.url").str?.let { u ->
        return Regex("[?&]q=([^&]+)").find(u)?.groupValues?.get(1)?.let(::urlDecode)
            ?: if (u.startsWith("/")) "https://www.youtube.com$u" else u
    }
    e.at("watchEndpoint.videoId").str?.let { v ->
        val t = e.at("watchEndpoint.startTimeSeconds").int
        return "https://www.youtube.com/watch?v=$v" + (t?.let { "&t=${it}s" } ?: "")
    }
    val b = e.at("browseEndpoint") ?: return null
    b.at("canonicalBaseUrl").str?.let { return "https://www.youtube.com$it" }
    val id = b.at("browseId").str ?: return null
    return when {
        id.startsWith("UC") -> "https://www.youtube.com/channel/$id"
        id.startsWith("VL") -> "https://www.youtube.com/playlist?list=${id.drop(2)}"
        else -> null
    }
}

/** A text's runs joined into one string, with the parts that are links. */
fun linkedText(e: JsonElement?): Pair<String, List<TextLink>> {
    val runs = e.at("runs").arr
    if (runs.isEmpty()) return (e.text ?: "") to emptyList()
    val sb = StringBuilder()
    val links = ArrayList<TextLink>()
    for (r in runs) {
        val t = r.at("text").str ?: continue
        val start = sb.length
        sb.append(t)
        linkOf(r.at("navigationEndpoint"))?.let { links += TextLink(start, sb.length, it) }
    }
    return sb.toString() to links
}

/**
 * The rows of a channel's Home tab, from its sections (or the sections a continuation adds):
 * each titled row of videos, shorts or playlists. The featured video is read separately.
 */
fun parseShelves(sections: List<JsonElement>, channelId: String): List<Shelf> = sections.mapNotNull { s ->
    val c = s.at("itemSectionRenderer.contents.0") ?: s
    val (kind, v) = (c as? JsonObject)?.entries?.firstOrNull()?.let { it.key to it.value } ?: return@mapNotNull null
    if (kind in setOf("channelVideoPlayerRenderer", "continuationItemRenderer", "recognitionShelfRenderer")) return@mapNotNull null
    val items = parseItems(v)
    if (items.isEmpty()) return@mapNotNull null
    val title = (v.at("title") ?: v.at("headerRenderer")?.findFirst("title")).text?.trim() ?: ""
    // "Play all" on a playlist's row, or the tab a row like "Videos" stands for
    val go = (v.at("endpoint") ?: v.at("title"))?.findFirst("browseEndpoint")
    val browse = go.at("browseId").str
    Shelf(title, items, playlistId = browse?.takeIf { it.startsWith("VL") }?.drop(2), tabParams = go.at("params").str?.takeIf { browse == channelId })
}

/** The posts below [root] (a Posts tab, or a page more of it), each once: a post that shares another holds the original's renderer too. */
fun parsePosts(root: JsonElement?): List<Post> = root?.findAll("backstagePostRenderer")?.mapNotNull(::post)?.distinctBy { it.id } ?: emptyList()

private fun post(p: JsonElement): Post? = try {
    val id = p.at("postId").str
    if (id == null) null else {
        val (text, links) = linkedText(p.at("contentText"))
        val att = p.at("backstageAttachment")
        val images = att.at("backstageImageRenderer")?.let { listOf(bestImage(it.at("image"))) }
            ?: att.at("postMultiImageRenderer.images").arr.map { bestImage(it.at("backstageImageRenderer.image")) }
        // a video or a playlist the post shares
        val shared = if (att != null) parseItems(att) else emptyList()
        val poll = att.at("pollRenderer")
        Post(
            id = id,
            author = p.at("authorText").text ?: "",
            avatar = bestImage(p.at("authorThumbnail")),
            published = p.at("publishedTimeText").text ?: "",
            text = text,
            links = links,
            likes = p.at("voteCount").text?.trim() ?: "",
            replies = p.at("actionButtons")?.findFirst("replyButton")?.findFirst("text").text?.trim() ?: "",
            images = images.filter { it.isNotEmpty() },
            video = shared.firstOrNull { it is Video } as? Video,
            playlist = shared.firstOrNull { it is Playlist } as? Playlist,
            poll = poll.at("choices").arr.mapNotNull { it.at("text").text },
            pollVotes = poll.at("totalVotes").text ?: "",
            page = (p.at("actionButtons")?.findFirst("replyButton") ?: p).findFirst("browseEndpoint")?.let { b ->
                val id = b.at("browseId").str; val pr = b.at("params").str
                if (id != null && pr != null) id to pr else null
            },
        )
    }
} catch (e: Exception) {
    null
}

/**
 * Chapters written in a description ("0:00 Intro", "1:23 - The part"), as YouTube reads them:
 * at least three, the first at 0:00, in order. Empty when the description has none.
 */
fun chaptersIn(description: String): List<Chapter> {
    val line = Regex("""^\s*[\[(]?((?:\d{1,2}:)?\d{1,2}:\d{2})[\])]?\s*[-–—:|.]?\s*(.+)$""")
    val out = description.lineSequence().mapNotNull { l ->
        val m = line.find(l) ?: return@mapNotNull null
        Chapter(m.groupValues[2].trim(), secondsOf(m.groupValues[1]) * 1000L)
    }.toList()
    if (out.size < 3 || out[0].startMs != 0L || out.zipWithNext().any { (a, b) -> b.startMs <= a.startMs }) return emptyList()
    return out
}
