package app.tubehaus.engine

/** Something in a list: a video, a channel or a playlist. */
sealed interface Item { val id: String }

data class Video(
    override val id: String,
    val title: String,
    val author: String = "",
    val channelId: String = "",
    val lengthSec: Int = 0,
    val viewsText: String = "",
    val views: Long = 0,
    val publishedText: String = "",
    /** epoch seconds when known exactly (RSS feeds, history), else 0 */
    val publishedAt: Long = 0,
    val live: Boolean = false,
    val short: Boolean = false,
    val avatar: String = "",
    /** for the channel's paying members only (the "Members only" badge): it won't play without their account */
    val members: Boolean = false,
    /**
     * Search (#409): the title of YouTube's own suggestion section it came in ("People also watched",
     * "For you"...), apart from the results for the words; "" for those
     */
    val section: String = "",
) : Item {
    val thumb: String get() = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    val thumbHigh: String get() = "https://i.ytimg.com/vi/$id/maxresdefault.jpg"
}

data class Channel(
    override val id: String,
    val name: String,
    val avatar: String = "",
    val subsText: String = "",
    val handle: String = "",
) : Item

data class Playlist(
    override val id: String,
    val title: String,
    val thumb: String = "",
    val countText: String = "",
    val author: String = "",
    /** a Mix (id "RD…"): the video YouTube makes it from, which it needs to list the Mix (YouTube.playlist) */
    val seed: String = "",
    /** what YouTube calls it, for its label (#328): a Mix and an album open like any playlist */
    val kind: Kind = Kind.PLAYLIST,
) : Item {
    enum class Kind { PLAYLIST, MIX, ALBUM }
}

data class Page<T>(val items: List<T>, val next: String? = null)

/** One downloadable stream from the player response. */
data class Format(
    val itag: Int,
    val url: String,
    val mime: String,          // "video/webm"
    val codecs: String,        // "vp9", "avc1.640028", "opus"
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrate: Int = 0,
    val contentLength: Long = 0,
    val initRange: LongRange? = null,
    val indexRange: LongRange? = null,
    val qualityLabel: String = "",
    val sampleRate: Int = 0,
    val channels: Int = 2,
    /** audio language track (for videos with dubbing); null when there is only one */
    val audioTrack: String? = null,
    val audioTrackName: String? = null,
    val audioDefault: Boolean = true,
    val drc: Boolean = false,
    /** the format's xtags as text ("acont=original:lang=en-US"): kept for the formats served from this device (SABR), whose URLs don't carry them */
    val xtags: String? = null,
) {
    val isVideo get() = mime.startsWith("video")
    /** the very same file, at another address: dubs and the steady-volume sound share an itag */
    fun sameFile(o: Format) = itag == o.itag && audioTrack == o.audioTrack && drc == o.drc && xtags == o.xtags &&
        (contentLength <= 0 || o.contentLength <= 0 || contentLength == o.contentLength)
    /** the audio track's language ("ko", "en-US"), from its id ("ko.4"); null when the video has one track */
    val audioLang: String? get() = audioTrack?.substringBefore('.')?.takeIf { it.isNotEmpty() }
    /** what YouTube says the audio track is: "original", "dubbed-auto", "dubbed", "descriptive"... (xtags in the stream URL) */
    val audioContent: String? get() = Regex("acont(?:=|%3D)([a-z-]+)", RegexOption.IGNORE_CASE).let { r -> r.find(url) ?: xtags?.let { r.find(it) } }
        ?.groupValues?.get(1)?.lowercase()
    val codecFamily: String
        get() = when {
            codecs.startsWith("av01") -> "av1"
            codecs.startsWith("vp9") || codecs.startsWith("vp09") -> "vp9"
            codecs.startsWith("avc1") -> "h264"
            codecs.startsWith("opus") -> "opus"
            codecs.startsWith("mp4a") -> "aac"
            else -> codecs
        }
}

/**
 * A video's audio tracks with the original language as the default. YouTube marks the dub in
 * the request's language (English) as its default, so a Korean video started in an auto-dubbed
 * English; the stream URLs say which track is the original.
 *
 * Some music uploads have 2 s of sound in every 10 s in their "original" (in Võro or Afar), and all of it in the
 * "dubs", the same in every language. Such a video starts in the dub in [lang] (the app's language), as on YouTube's
 * own page, else in English, else in the first.
 */
fun originalFirst(audio: List<Format>, lang: String = InnerTube.hl): List<Format> {
    // no tags at all: the track's id says it, "en-US.4" the original, ".3" the uploader's dub, ".10" an automatic one
    val kinds = audio.map { it.audioContent }.let { tags ->
        if (tags.any { it != null }) tags
        else audio.map { when (it.audioTrack?.substringAfterLast('.')) { "4" -> "original"; "3" -> "dubbed"; else -> null } }
    }
    if ("original" !in kinds) return audio
    // (an automatic dub is made from the original: never the way out of a silent one)
    val dubs = audio.filterIndexed { i, _ -> kinds[i] == "dubbed" }
    if (!mostlySilent(audio.filterIndexed { i, _ -> kinds[i] == "original" }, dubs))
        return audio.mapIndexed { i, f -> f.copy(audioDefault = kinds[i] == "original") }
    fun dub(l: String) = dubs.firstOrNull { it.audioLang == l } ?: dubs.firstOrNull { it.audioLang?.substringBefore('-') == l.substringBefore('-') }
    val start = dub(lang) ?: dub("en") ?: dubs.first()
    return audio.map { it.copy(audioDefault = it.audioTrack == start.audioTrack) }
}

/**
 * Opus spends next to nothing on silence, so an original much smaller than a dub is mostly that: usual ones are
 * 0.85 to 1.33 times as big (57 videos measured), these 0.25 to 0.40. AAC files are as big whatever is in them.
 */
private fun mostlySilent(original: List<Format>, dubs: List<Format>): Boolean = original.any { o ->
    o.codecFamily == "opus" && o.contentLength > 0 && dubs.any { it.itag == o.itag && o.contentLength < 0.6 * it.contentLength }
}

/** YouTube's latencyClass ("MDE_STREAM_OPTIMIZATIONS_RENDERER_LATENCY_LOW") as "LOW"; null when there is none */
/** a player answer's loudness over YouTube's target in dB (see [Stream.loudnessDb]) */
fun loudnessIn(d: kotlinx.serialization.json.JsonElement?): Float? {
    val ac = d.at("playerConfig.audioConfig")
    val target = ac.at("loudnessTargetLkfs").str?.toDoubleOrNull() ?: -14.0
    for (k in listOf("perceptualLoudnessDb", "trackAbsoluteLoudnessLkfs"))
        ac.at(k).str?.toDoubleOrNull()?.let { return (it - target).toFloat() }
    ac.at("loudnessDb").str?.toDoubleOrNull()?.let { return it.toFloat() }
    return d.at("streamingData.adaptiveFormats").arr
        .firstOrNull { it.at("mimeType").str?.startsWith("audio") == true && it.at("loudnessDb").str?.toDoubleOrNull() != null }
        ?.at("loudnessDb").str?.toDoubleOrNull()?.toFloat()
}

fun latencyClass(s: String?): String? = s?.substringAfter("LATENCY_", "")?.takeIf { it.isNotEmpty() }

/** [quiet]: kept with a saved video by itself, so not shown until captions are turned on (one picked for it is) */
data class Caption(val lang: String, val name: String, val url: String, val auto: Boolean, val quiet: Boolean = false)

/** What the player needs. URLs expire after a few hours ([expiresAt], epoch seconds). */
data class Stream(
    val id: String,
    val title: String,
    val author: String,
    val channelId: String,
    val lengthSec: Int,
    val views: Long,
    val description: String,
    val keywords: List<String>,
    val live: Boolean,
    val hls: String?,
    val video: List<Format>,
    val audio: List<Format>,
    val captions: List<Caption>,
    val expiresAt: Long,
    val client: String,
    /** YouTube's storyboard spec: the small pictures shown over the seek bar while you drag it */
    val storyboard: String? = null,
    /** a live stream's latency class from YouTube: "ULTRA_LOW" (1 s segments), "LOW" (2 s), "NORMAL" (5 s), or null */
    val latency: String? = null,
    /** how many dB louder than YouTube's loudness target (-14 LKFS) it is, negative when quieter; null when unknown */
    val loudnessDb: Float? = null,
    /** "Music in this video", as the TubeHaus server found it on the watch page (its /api/v1/videos answer, #491) */
    val music: List<VideoSong> = emptyList(),
) {
    fun asVideo() = Video(id, title, author, channelId, lengthSec, views = views, live = live)
}

/** The watch page around a video: owner, likes, related videos, the comments' entry point. */
data class Details(
    val likesText: String = "",
    val subsText: String = "",
    val avatar: String = "",
    val publishedText: String = "",
    val viewsText: String = "",
    val related: List<Item> = emptyList(),
    val relatedNext: String? = null,
    val commentsToken: String? = null,
    /** the live chat (a live stream, or the replay of one that ended) */
    val chatToken: String? = null,
    val chatReplay: Boolean = false,
    /** "Top" and "Newest", each with the token that loads the comments in that order */
    val commentSorts: List<Pair<String, String>> = emptyList(),
    val commentsCount: String = "",
    val chapters: List<Chapter> = emptyList(),
    /** the title and channel as the watch page shows them (a video opened from a link knows only its id) */
    val title: String = "",
    val author: String = "",
    val channelId: String = "",
    /** YouTube's "Most replayed" wave over the seek bar */
    val heat: Heat = Heat(),
    /** "Music in this video": the songs YouTube names in the description (#491) */
    val music: List<VideoSong> = emptyList(),
)

/**
 * A song YouTube names under a video ("Music" in its description): the song, its artist, album and cover.
 * [videoId], the song's own video, only where YouTube's card opens one; a song without it is looked up (Music.songOf)
 */
data class VideoSong(val song: String, val artist: String, val album: String = "", val cover: String = "", val videoId: String? = null)

/**
 * The title to show for a video. YouTube puts a title into the app's language (hl) on the watch page
 * ([Details.title]) and in its lists, as the YouTube app shows it; the player response keeps the one the
 * video was uploaded with, so it comes last (#384)
 */
fun shownTitle(watchPage: String?, list: String, player: String): String =
    watchPage?.takeIf { it.isNotBlank() } ?: list.ifBlank { player }

/** A chapter of a video: its title, where it starts and its picture. */
data class Chapter(val title: String, val startMs: Long, val thumb: String = "")

/** a live stream's chat line; [offsetMs] is where in the video it was said (a replay), [paid] a Super Chat's amount */
data class ChatMessage(val id: String, val author: String, val text: String, val photo: String = "", val offsetMs: Long = 0, val paid: String = "")
/** a piece of a live chat: its lines, the token for the next piece and how long to wait before asking for it */
data class ChatPage(val items: List<ChatMessage>, val next: String?, val waitMs: Long = 5000)

data class Comment(
    val id: String,
    val author: String,
    val avatar: String,
    val text: String,
    val likes: String,
    val replies: Int,
    val published: String,
    val channelId: String,
    val repliesToken: String?,
    val byCreator: Boolean = false,
    val pinned: Boolean = false,
)

data class ChannelPage(
    val id: String,
    val name: String,
    val avatar: String,
    val banner: String,
    val handle: String,
    val subsText: String,
    val videoCountText: String,
    val items: Page<Item>,
    /** the start of the channel's description, as under its name on YouTube */
    val description: String = "",
    /** for [YouTube.channelAbout]: what "...more" opens */
    val aboutToken: String? = null,
    /** the tabs this channel has, in YouTube's order (Home, Videos, Shorts, Live, Courses, Playlists, Posts...) */
    val tabs: List<ChannelTab> = emptyList(),
    /** whether YouTube offers a search inside this channel */
    val searchable: Boolean = false,
    /** the link line under the description: its first link and "and 4 more links" */
    val linkText: String = "",
    val linkMore: String = "",
    /** the Home tab: the featured video (with the start of its description) and the shelves under it */
    val featured: Video? = null,
    val featuredText: String = "",
    val shelves: Page<Shelf> = Page(emptyList()),
    /** the Posts tab */
    val posts: Page<Post> = Page(emptyList()),
    /** Latest, Popular, Oldest over a tab's videos, in the app's language: each one's list from [YouTube.browseMore] (#584) */
    val sorts: List<ChannelSort> = emptyList(),
)

/** One of the orders YouTube offers over a channel's videos ("Latest", "Popular", "Oldest") */
data class ChannelSort(val title: String, val token: String, val selected: Boolean)

/** One tab of a channel: its name as YouTube shows it, what to ask for it, and what it is ("videos", "posts"...). */
data class ChannelTab(val title: String, val params: String, val kind: String)

/** A row on a channel's Home tab: a title and its videos, shorts or playlists, and where "Play all" goes. */
data class Shelf(val title: String, val items: List<Item>, val playlistId: String? = null, val tabParams: String? = null) {
    val id: String get() = title + (items.firstOrNull()?.id ?: "")
}

/** A post on a channel's Posts tab. [links] mark the parts of [text] that are links. */
data class Post(
    val id: String,
    val author: String,
    val avatar: String,
    val published: String,
    val text: String,
    val links: List<TextLink> = emptyList(),
    val likes: String = "",
    val replies: String = "",
    val images: List<String> = emptyList(),
    val video: Video? = null,
    val playlist: Playlist? = null,
    val poll: List<String> = emptyList(),
    val pollVotes: String = "",
    /** the post's own page (its comments are there): browseId and params */
    val page: Pair<String, String>? = null,
)

/** characters [start] until [end] of a text are a link to [url] */
data class TextLink(val start: Int, val end: Int, val url: String)

/** A channel's "more about this channel": the whole description, its links and the numbers. */
data class ChannelAbout(
    val description: String,
    val links: List<ChannelLink>,
    val url: String,
    val country: String,
    val joinedText: String,
    val viewsText: String,
    val subsText: String,
    val videoCountText: String,
)

/** a link the channel lists: its title, the address as shown, where it goes, and the site's icon */
data class ChannelLink(val title: String, val text: String, val url: String, val icon: String)

data class PlaylistPage(
    val id: String,
    val title: String,
    val author: String,
    val countText: String,
    val items: Page<Item>,
)

class YtError(message: String, val kind: Kind = Kind.OTHER, /** removed, private or never there: no other client will play it */ val gone: Boolean = false) : Exception(message) {
    enum class Kind { UNAVAILABLE, AGE, LOGIN, NETWORK, OTHER }
}
