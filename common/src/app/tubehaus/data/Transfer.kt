package app.tubehaus.data

import app.tubehaus.engine.arr
import app.tubehaus.engine.at
import app.tubehaus.engine.bool
import app.tubehaus.engine.long
import app.tubehaus.engine.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import app.tubehaus.engine.Sys
import app.tubehaus.engine.hex
import kotlin.random.Random

// Import and export, so your data is never stuck in the app. The same formats the TubeHaus
// server reads and writes: a full TubeHaus backup, Invidious' export, the CSV Google Takeout
// uses for subscriptions and OPML; on import also NewPipe, FreeTube (profiles, playlists, history)
// and Takeout's history (JSON, HTML or CSV) and playlists (one CSV per playlist), and a plain list of video links.

private val UCID = Regex("UC[\\w-]{22}")
private val VID = Regex("[\\w-]{11}")
private val WATCH_URL = Regex("""^https?://(?:(?:www|music|m)\.)?youtube\.com/watch\?(?:[^&\s]*&)*v=([\w-]{11})(?:[&#].*)?$""")
/** a video's link as people copy it: watch?v=, youtu.be/, Shorts, lives and embeds (not a playlist's embed/videoseries), with or without https:// */
private val VIDEO_LINK = Regex(
    """^(?:https?://)?(?:(?:(?:www|music|m)\.)?youtube\.com/watch\?(?:[^&#\s]*&)*v=([\w-]{11})(?:[&#]\S*)?""" +
        """|youtu\.be/([\w-]{11})(?:[?#]\S*)?|(?:(?:www|music|m)\.)?youtube\.com/(?:shorts|live|embed)/(?!videoseries)([\w-]{11})(?:[?#]\S*)?)$""",
)

data class Imported(
    val format: String?,
    val subs: Map<String, Sub> = emptyMap(),
    val hist: List<Meta> = emptyList(),
    val playlists: List<Pair<String, List<Meta>>> = emptyList(),
    val wl: List<Meta> = emptyList(),
    val likes: List<Meta> = emptyList(),
    val dislikes: List<String> = emptyList(),
    val pos: Map<String, List<Long>> = emptyMap(),
    /** subscription groups: name → channel ids */
    val groups: List<Pair<String, List<String>>> = emptyList(),
    /** YouTube Music's library (Takeout's "music library songs.csv"): the music tab's Liked songs (#199) */
    val songs: List<SongMeta> = emptyList(),
    /** picked as subscriptions, but the file is a list of videos: nothing taken (it used to subscribe to their channels) */
    val videosNotSubs: Boolean = false,
) {
    val empty get() = subs.isEmpty() && hist.isEmpty() && playlists.isEmpty() && wl.isEmpty() && likes.isEmpty() && songs.isEmpty()
}

data class ImportResult(val format: String, val subs: Int, val hist: Int, val playlists: Int, val videos: Int, val songs: Int = 0)

object Transfer {
    fun exportFile(lib: Library, format: String): Pair<String, ByteArray> {
        val day = Sys.today()
        return when (format) {
            "invidious" -> {
                val o = buildJsonObject {
                    put("subscriptions", buildJsonArray { lib.subs.keys.forEach { add(JsonPrimitive(it)) } })
                    put("watch_history", buildJsonArray { lib.hist.forEach { add(JsonPrimitive(it.id)) } })
                    put("preferences", JsonObject(emptyMap()))
                    put("playlists", buildJsonArray {
                        lib.playlists.values.forEach { p ->
                            add(buildJsonObject {
                                put("title", p.title); put("description", ""); put("privacy", "Private")
                                put("videos", buildJsonArray { p.items.forEach { add(JsonPrimitive(it.id)) } })
                            })
                        }
                    })
                }
                "invidious-export-$day.json" to o.toString().encodeToByteArray()
            }
            "csv" -> {
                val sb = StringBuilder("Channel Id,Channel Url,Channel Title\n")
                lib.subs.forEach { (cid, s) -> sb.append("$cid,http://www.youtube.com/channel/$cid,${csv(s.name)}\n") }
                "subscriptions-$day.csv" to sb.toString().encodeToByteArray()
            }
            "opml" -> {
                val rows = lib.subs.entries.joinToString("") { (cid, s) ->
                    val n = xml(s.name.ifEmpty { cid })
                    "\n      <outline text=\"$n\" title=\"$n\" type=\"rss\" xmlUrl=\"https://www.youtube.com/feeds/videos.xml?channel_id=$cid\"/>"
                }
                val x = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"1.1\">\n  <head><title>TubeHaus subscriptions</title></head>\n" +
                    "  <body>\n    <outline text=\"YouTube\" title=\"YouTube\">$rows\n    </outline>\n  </body>\n</opml>\n"
                "subscriptions-$day.opml" to x.encodeToByteArray()
            }
            else -> {
                val body = storeJson.encodeToJsonElement(lib) as JsonObject
                val o = JsonObject(
                    mapOf(
                        "format" to JsonPrimitive("tubehaus-backup"),
                        "version" to JsonPrimitive(1),
                        "exported" to JsonPrimitive(Sys.nowMs() / 1000),
                    ) + body,
                )
                "tubehaus-backup-$day.json" to o.toString().encodeToByteArray()
            }
        }
    }

    private fun csv(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun meta(e: JsonElement?): Meta? {
        if (e is JsonPrimitive) return e.str?.takeIf { VID.matches(it) }?.let { Meta(it) }
        val id = e.at("id").str?.takeIf { VID.matches(it) } ?: return null
        return Meta(
            id, e.at("title").str ?: "", e.at("author").str ?: "", e.at("authorId").str ?: "",
            e.at("len").long?.toInt() ?: 0, e.at("published").long ?: 0, e.at("views").long ?: 0,
            at = e.at("at").long ?: 0,
        )
    }

    /**
     * A FreeTube video: a playlist item or a history entry. FreeTube keeps times in milliseconds
     * (older exports have some in seconds).
     */
    private fun freeTube(e: JsonElement, atMs: Long?): Meta? {
        val id = e.at("videoId").str?.takeIf { VID.matches(it) } ?: return null
        fun sec(t: Long?) = t?.let { if (it > 100_000_000_000L) it / 1000 else it } ?: 0
        return Meta(
            id, (e.at("title").str ?: "").take(300), (e.at("author").str ?: "").take(300),
            e.at("authorId").str?.takeIf { UCID.matches(it) } ?: "",
            e.at("lengthSeconds").long?.toInt() ?: 0, sec(e.at("published").long), e.at("viewCount").long ?: 0,
            at = sec(atMs),
        )
    }

    private fun unhtml(s: String) = s.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&").trim()

    /**
     * Takeout's watch-history.html (what Takeout gives unless JSON is picked): one cell per video,
     * newest first. The dates are written in the account's language, so only the order is kept.
     */
    private fun takeoutHtml(text: String): List<Meta> {
        val t = Sys.nowMs() / 1000
        val video = Regex("""href="https://(?:www|music)\.youtube\.com/watch\?v=([\w-]{11})[^"]*">([\s\S]*?)</a>""")
        val channel = Regex("""href="https://www\.youtube\.com/channel/(UC[\w-]{22})">([\s\S]*?)</a>""")
        return Regex("""<div class="content-cell[^"]*body-1">([\s\S]*?)</div>""").findAll(text).mapNotNull { m ->
            if (isAd(text, m.range.last + 1)) return@mapNotNull null
            val c = m.groupValues[1]
            val v = video.find(c) ?: return@mapNotNull null
            val ch = channel.find(c)
            Meta(v.groupValues[1], unhtml(v.groupValues[2]).take(300), ch?.let { unhtml(it.groupValues[2]).take(300) } ?: "", ch?.groupValues?.get(1) ?: "")
        }.take(20000).toList().mapIndexed { i, m -> m.copy(at = t - i) }
    }

    /**
     * Whether the entry whose video cell ends at [from] is an ad YouTube showed: its caption cell has a third
     * label (Details: From Google Ads) besides Products and Why is this here, whatever the account's language.
     */
    private fun isAd(text: String, from: Int): Boolean {
        val next = text.indexOf("<div class=\"outer-cell", from).let { if (it < 0) minOf(text.length, from + 4000) else it }
        val tail = text.substring(from, minOf(next, from + 4000))
        val cap = tail.indexOf("caption")
        if (cap < 0) return false
        return "Google Ads" in tail || Regex("<b>").findAll(tail.substring(cap)).count() >= 3
    }

    /**
     * Takeout's watch-history.html is often hundreds of MB, more than a phone can hold as one string (#110):
     * read piece by piece ([next] gives the next piece, null at the end), only the cells naming a video are
     * kept, the newest 20,000 (the file is newest first). What comes back is a small page [parse] reads as usual.
     */
    fun takeoutHtmlCells(next: () -> String?): String {
        val cell = Regex("""<div class="content-cell[^"]*body-1">([\s\S]*?)</div>""")
        val start = "<div class=\"content-cell"
        val video = Regex("""<a href="https://(?:www|music)\.youtube\.com/watch\?v=[\w-]{11}[^"]*">[\s\S]*?</a>""")
        val channel = Regex("""<a href="https://www\.youtube\.com/channel/UC[\w-]{22}">[\s\S]*?</a>""")
        val out = StringBuilder("<html><body>\n")
        var n = 0
        var carry = ""
        while (n < 20000) {
            val piece = next() ?: break
            val buf = carry + piece
            var end = 0
            for (m in cell.findAll(buf)) {
                end = m.range.last + 1
                if (isAd(buf, end)) continue
                // only the two links [takeoutHtml] reads are kept, so 20,000 of them stay small (#110)
                val v = video.find(m.value) ?: continue
                out.append("<div class=\"content-cell body-1\">").append(v.value)
                channel.find(m.value)?.let { out.append(' ').append(it.value) }
                out.append("</div>\n")
                if (++n >= 20000) break
            }
            // what follows the last whole cell: the start of the next one, carried over to the next piece
            val rest = buf.substring(end)
            val k = rest.lastIndexOf(start)
            carry = when {
                k >= 0 && rest.length - k < 1_000_000 -> rest.substring(k)
                else -> rest.takeLast(64)
            }
        }
        // nothing named a video (search history, say): an empty text, so the import says it found nothing
        if (n == 0) return ""
        return out.append("</body></html>").toString()
    }

    /** Whether [first] looks like a Google Takeout watch history CSV rather than JSON, HTML or playlist CSV. A list
     *  of videos with no dates (a liked list someone made) isn't one: read whole, it goes where its name says */
    fun looksLikeHistoryCsv(first: String): Boolean {
        val s = first.trimStart('\uFEFF').trimStart()
        if (s.isEmpty() || s[0] == '{' || s[0] == '[' || s[0] == '<') return false
        return "youtube.com/watch?" in s && hasDates(s)
    }

    /** the header of the compact copy [takeoutHistoryCsvCells] makes of a watch history CSV */
    private const val HISTORY_CELLS_HEAD = "Video title,Video URL,Channel,Channel URL"
    private val YEAR = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")

    /** a column of dates ("Dec 1, 2026", "2026-12-01", "01.12.2026"), as a watch history has (when each was watched),
     *  in most of the first 60 rows: a year and another number, in a short cell that isn't a link */
    private fun hasDates(text: String): Boolean {
        val rows = ArrayList<List<String>>()
        var pending: String? = text
        forEachCsvRecord({ pending?.also { pending = null } }) { r -> rows += r; rows.size < 61 }
        val body = rows.drop(1).filter { r -> r.any { it.isNotEmpty() } }
        if (body.isEmpty()) return false
        fun date(c: String) = c.length <= 40 && "://" !in c && YEAR.containsMatchIn(c) && Regex("""\d""").containsMatchIn(YEAR.replace(c, ""))
        return (0 until body.maxOf { it.size }).any { col -> body.count { r -> r.getOrNull(col)?.let(::date) == true } * 2 > body.size }
    }

    /** a list of videos (watch links, or a column of video IDs): never a list of subscriptions, whatever channels are in it */
    private fun videoList(text: String): Boolean {
        if ("youtube.com/watch?" in text || "youtu.be/" in text) return true
        val rows = text.lineSequence().drop(1).take(50).map(::csvCells).filter { r -> r.any { it.isNotEmpty() } }.toList()
        if (rows.isEmpty()) return false
        return (0 until rows.maxOf { it.size }).any { col -> rows.count { r -> r.getOrNull(col)?.let { VID.matches(it) } == true } * 2 > rows.size }
    }

    /** a file's name without its folder, extension and Takeout's "-videos" */
    private fun baseName(name: String): String {
        val b = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        return (TAKEOUT_SUFFIXES.firstOrNull { b.endsWith(it, true) }?.let { b.dropLast(it.length) } ?: b).trim()
    }

    /** a name to compare with the liked and Watch later names, brought to their form the same way: lower case, "-" and "_" as spaces */
    private fun words(s: String) = s.lowercase().replace('-', ' ').replace('_', ' ')

    /**
     * A list of videos that isn't a watch history (no dates): a liked list someone made, a playlist from another tool.
     * Its file's name says which: liked videos, Watch later, or else a playlist of that name. Never history (every
     * video would count as watched) nor subscriptions (every video's channel was subscribed to).
     */
    private fun videoListAs(name: String, items: List<Meta>): Imported {
        val base = baseName(name)
        // the whole name, Takeout's "-videos" still on it: taken off, "Mag ich-Videos" (Liked videos) would leave "Mag ich"
        val words = words(name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.'))
        return when {
            LIKED.any { words(it) in words } || Regex("""\blike[sd]?\b""").containsMatchIn(words) -> Imported("video-list", likes = items)
            LATER.any { words(it) in words } -> Imported("video-list", wl = items)
            else -> Imported("video-list", playlists = listOf(base.ifEmpty { "Imported" }.take(150) to items))
        }
    }

    /**
     * A plain list of video links, one per line, as people keep them in a .txt (#482): empty lines and comment lines
     * (#, ; or ], as in yt-dlp's batch files) left out, each video once. Null when any other line is in it: then it is read as before.
     */
    private fun linkList(text: String): List<Meta>? {
        val out = LinkedHashMap<String, Meta>()
        for (line in text.lineSequence()) {
            val s = line.trim()
            if (s.isEmpty() || s[0] == '#' || s[0] == ';' || s[0] == ']') continue
            val m = VIDEO_LINK.matchEntire(s) ?: return null
            val id = m.groupValues.drop(1).first { it.isNotEmpty() }
            if (out.size < 5000 && id !in out) out[id] = Meta(id)
        }
        return out.values.toList().takeIf { it.isNotEmpty() }
    }

    /** Reads RFC 4180 CSV records across arbitrary text chunks ([next] returns null at EOF) until [onRecord] returns false. */
    private fun forEachCsvRecord(next: () -> String?, onRecord: (List<String>) -> Boolean) {
        val row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var sawQuote = false
        var skipLf = false
        var first = true
        fun pushChar(c: Char) { if (cell.length < 65536) cell.append(c) }
        fun flushRow(): Boolean {
            row += cell.toString().trim()
            cell.clear()
            val r = if (row.size == 1 && row[0].isEmpty()) null else row.toList()
            row.clear()
            return r == null || onRecord(r)
        }
        while (true) {
            val piece = next() ?: break
            if (piece.isEmpty()) continue
            var i = 0
            if (first) {
                first = false
                if (piece[0] == '\uFEFF') i = 1
            }
            while (i < piece.length) {
                val c = piece[i++]
                if (skipLf) {
                    skipLf = false
                    if (c == '\n') continue
                }
                if (sawQuote) {
                    sawQuote = false
                    if (c == '"') { pushChar('"'); continue }
                    inQuotes = false
                }
                if (inQuotes) {
                    if (c == '"') sawQuote = true else pushChar(c)
                } else when (c) {
                    '"' -> if (cell.isEmpty()) inQuotes = true else pushChar(c)
                    ',' -> { row += cell.toString().trim(); cell.clear() }
                    '\r' -> { skipLf = true; if (!flushRow()) return }
                    '\n' -> if (!flushRow()) return
                    else -> pushChar(c)
                }
            }
        }
        if (row.isNotEmpty() || cell.isNotEmpty()) flushRow()
    }

    /**
     * Streams a Takeout watch history CSV across chunks, detects the watch-URL and channel-URL columns from
     * a 200-row sample regardless of header language, and passes up to 20,000 video entries to [onEntry].
     */
    private fun scanHistoryCsv(
        next: () -> String?,
        onEntry: (id: String, title: String, url: String, channel: String, channelUrl: String) -> Unit,
    ) {
        var head: List<String>? = null
        val sample = ArrayList<List<String>>(200)
        var urlCol = -1
        var titleCol: Int? = null
        var chCol: Int? = null
        var chUrlCol: Int? = null
        var detected = false
        var n = 0

        fun detect(): Boolean {
            val h = head ?: return false
            if (sample.isEmpty()) return false
            val width = maxOf(h.size, sample.maxOf { it.size })
            // pick the rightmost column with the most watch URLs so deleted-video rows (title == URL) still leave titleCol = urlCol - 1
            var bestWatch = 0
            for (c in width - 1 downTo 0) {
                if (WATCH_URL.matches(h.getOrNull(c).orEmpty())) continue
                val count = sample.count { r -> WATCH_URL.matches(r.getOrNull(c).orEmpty()) }
                if (count > bestWatch) { bestWatch = count; urlCol = c }
            }
            if (urlCol < 0) return false
            var bestCh = 0
            for (c in 0 until width) {
                if (c == urlCol || UCID.containsMatchIn(h.getOrNull(c).orEmpty())) continue
                val count = sample.count { r -> UCID.containsMatchIn(r.getOrNull(c).orEmpty()) }
                if (count > bestCh) { bestCh = count; chUrlCol = c }
            }
            titleCol = if (urlCol > 0 && urlCol - 1 != chUrlCol) urlCol - 1 else null
            chCol = chUrlCol?.let { cu -> if (cu > 0 && cu - 1 != urlCol && cu - 1 != titleCol) cu - 1 else null }
            return true
        }

        fun emit(row: List<String>): Boolean {
            if (n >= 20000) return false
            val rawUrl = row.getOrNull(urlCol) ?: return true
            val id = WATCH_URL.matchEntire(rawUrl)?.groupValues?.get(1) ?: return true
            fun clean(col: Int?) = col?.let { row.getOrNull(it) }.orEmpty().replace('\r', ' ').replace('\n', ' ').trim().take(300)
            val cid = chUrlCol?.let { row.getOrNull(it) }?.let { UCID.find(it)?.value } ?: ""
            val chUrl = if (cid.isNotEmpty()) "https://www.youtube.com/channel/$cid" else ""
            onEntry(id, clean(titleCol), "https://www.youtube.com/watch?v=$id", clean(chCol), chUrl)
            n++
            return n < 20000
        }

        forEachCsvRecord(next) { row ->
            if (!detected) {
                if (head == null) { head = row; return@forEachCsvRecord true }
                sample += row
                if (sample.size < 200) return@forEachCsvRecord true
                detected = true
                if (!detect()) return@forEachCsvRecord false
                for (s in sample) if (!emit(s)) return@forEachCsvRecord false
                sample.clear()
                return@forEachCsvRecord n < 20000
            }
            emit(row)
        }
        if (!detected && detect()) {
            for (s in sample) if (!emit(s)) break
        }
    }

    /**
     * Takeout's YouTube watch history CSV can be tens of MB with multi-line quoted Activity cells, too large
     * to parse whole on a phone (#110): read piece by piece, keep only the newest 20,000 video rows in a
     * compact 4-column CSV [parse] reads as usual. Returns empty when no watched videos are present.
     */
    fun takeoutHistoryCsvCells(next: () -> String?): String {
        val out = StringBuilder(HISTORY_CELLS_HEAD + "\n")
        var n = 0
        scanHistoryCsv(next) { _, title, url, channel, channelUrl ->
            out.append(csv(title)).append(',').append(url).append(',').append(csv(channel)).append(',').append(channelUrl).append('\n')
            n++
        }
        return if (n == 0) "" else out.toString()
    }

    /** Takeout's watch history CSV: one row per watched video, newest first. Dates are localized, so order is kept. */
    private fun takeoutHistoryCsv(text: String): List<Meta> {
        val t = Sys.nowMs() / 1000
        var i = 0
        var pending: String? = text
        val out = ArrayList<Meta>()
        scanHistoryCsv({ pending?.also { pending = null } }) { id, title, _, channel, channelUrl ->
            out += Meta(id, title, channel, UCID.find(channelUrl)?.value ?: "", at = t - i++)
        }
        return out
    }

    /** one CSV line's cells, with quoted cells (commas and "" inside) as Takeout writes them */
    private fun csvCells(line: String): List<String> {
        val out = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quoted && c == '"' && line.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> { out += cell.toString().trim(); cell.clear() }
                else -> cell.append(c)
            }
            i++
        }
        out += cell.toString().trim()
        return out
    }

    /**
     * Takeout's YouTube Music library ("music library songs.csv", #199). Takeout writes its column names in the
     * account's language, so the file is recognised by what is in it: one column of video IDs and at least two of
     * text (not dates). Columns are named by their header when it is a known word, else taken in Takeout's order
     * (Song Title, Album Title, Artist Name 1...). Null when the file isn't that.
     */
    private fun takeoutSongs(text: String, sure: Boolean = false): List<SongMeta>? {
        val iter = text.lineSequence().filter { it.isNotBlank() }.iterator()
        if (!iter.hasNext()) return null
        val head = csvCells(iter.next()).map { it.lowercase() }
        // only parse enough rows to recognise the columns before walking the whole file
        val sample = ArrayList<List<String>>(50)
        while (iter.hasNext() && sample.size < 50) sample += csvCells(iter.next())
        if (sample.isEmpty()) return null
        val date = Regex("""^\d{4}-\d{2}-\d{2}|^\d{10,13}$""")
        // the IDs: the column where (nearly) every row is one, the header isn't
        val id = (0 until head.size).firstOrNull { c ->
            !VID.matches(head[c]) && sample.count { r -> r.getOrNull(c)?.let { VID.matches(it) } == true } >= maxOf(1, sample.size * (if (sure) 5 else 9) / 10)
        } ?: return null
        val textCols = (0 until head.size).filter { c ->
            c != id && sample.any { r -> !r.getOrNull(c).isNullOrEmpty() } &&
                sample.none { r -> r.getOrNull(c)?.let { date.containsMatchIn(it) } == true }
        }
        // picked with its own button ([songs]), a single text column will do
        if (textCols.size < (if (sure) 1 else 2)) return null
        fun named(words: List<String>, skip: Set<Int> = emptySet()) = textCols.firstOrNull { c -> c !in skip && words.any { it in head[c] } }
        val album = named(ALBUM_WORDS)
        val artist = named(ARTIST_WORDS, setOfNotNull(album))
        val title = named(TITLE_WORDS, setOfNotNull(album, artist))
        val rest = textCols.filter { it != album && it != artist && it != title }.toMutableList()
        val t = title ?: rest.removeFirstOrNull()
        val al = album ?: rest.removeFirstOrNull()
        val ar = artist ?: rest.removeFirstOrNull()
        val seen = HashSet<String>()
        val out = ArrayList<SongMeta>()
        fun addRow(c: List<String>) {
            val v = c.getOrNull(id)?.takeIf { VID.matches(it) } ?: return
            if (!seen.add(v)) return
            fun at(i: Int?) = i?.let { c.getOrNull(it) }.orEmpty().take(300)
            out += SongMeta(v, at(t), at(ar), album = at(al))
        }
        for (c in sample) {
            addRow(c)
            if (out.size >= 20000) break
        }
        while (iter.hasNext() && out.size < 20000) addRow(csvCells(iter.next()))
        return out.takeIf { it.isNotEmpty() }
    }

    /**
     * A file picked with Import's YouTube Music library button (#199): read as Takeout's song list whatever its
     * name and language; empty when no column of video IDs is found.
     */
    fun songs(raw: String): Imported = Imported("takeout-music", songs = takeoutSongs(raw.trimStart('\uFEFF').trim(), sure = true).orEmpty())

    /**
     * A Google Takeout file whose kind was picked on Import's Google Takeout page: read as that, whatever the
     * account's language named the file and its columns. [kind]: subs, history, playlist, liked, later, music.
     * format = null when nothing of that kind is in it.
     */
    fun takeout(kind: String, raw: String, name: String): Imported {
        val text = raw.trimStart('\uFEFF').trim()
        val none = Imported(null)
        return when (kind) {
            "subs" -> {
                // a list of videos has channels in it too: those are the videos' channels, not subscriptions
                if (videoList(text)) return Imported(null, videosNotSubs = true)
                val subs = LinkedHashMap<String, Sub>()
                for (line in text.lineSequence()) {
                    val cells = csvCells(line)
                    val cid = cells.firstOrNull { UCID.matches(it) } ?: UCID.find(line)?.value ?: continue
                    val title = cells.firstOrNull { it.isNotEmpty() && !UCID.containsMatchIn(it) && "://" !in it } ?: ""
                    if (cid !in subs) subs[cid] = Sub(title.ifEmpty { cid }.take(200), "")
                }
                if (subs.isEmpty()) none else Imported("takeout-subscriptions", subs)
            }
            "history" -> parse(text, name).let { if (it.hist.isEmpty()) none else Imported("takeout-history", hist = it.hist) }
            "music" -> songs(text).let { if (it.songs.isEmpty()) none else it }
            else -> {
                // a list with watch links (titles and channels beside them, as other tools write it): the videos from the
                // links; read as Takeout's columns, a title or channel name of 11 letters passed for a video's ID
                val links = "youtube.com/watch?" in text
                val items = if (links) takeoutHistoryCsv(text) else takeoutVideos(text)
                if (items.isEmpty()) none else when (kind) {
                    "liked" -> Imported("takeout-liked", likes = items)
                    "later" -> Imported("takeout-later", wl = items)
                    else -> {
                        // the playlist's name: the older files' Title row, else the file's name without Takeout's "-videos";
                        // a list with watch links has a Title column of the videos' titles, so its name is the file's
                        val rows = text.lineSequence().take(2).map(::csvCells).toList()
                        var title = if (links) "" else rows.first().indexOfFirst { it.equals("Title", true) }.takeIf { it >= 0 }?.let { rows.getOrNull(1)?.getOrNull(it) } ?: ""
                        if (title.isEmpty()) {
                            val base = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
                            title = TAKEOUT_SUFFIXES.firstOrNull { base.endsWith(it, true) }?.let { base.dropLast(it.length) } ?: base
                        }
                        Imported("takeout-playlist", playlists = listOf(title.trim().ifEmpty { "Imported" }.take(150) to items))
                    }
                }
            }
        }
    }

    // the folders of a Takeout, in the languages it is most often made in (English first): what each holds
    private val SUBS_DIRS = listOf("subscri", "구독", "suscrip", "abonn", "abo", "inscri", "登録", "подпис", "订阅", "訂閱")
    private val HIST_DIRS = listOf("history", "기록", "historial", "historique", "verlauf", "histórico", "履歴", "истори", "记录", "記錄")
    private val LIST_DIRS = listOf("playlist", "재생목록", "listas", "lista", "再生リスト", "плейлист", "播放列表", "播放清單")
    private val MUSIC_DIRS = listOf("music", "음악", "música", "musique", "musik", "音楽", "музык", "音乐", "音樂")
    private val SEARCH = listOf("search", "검색", "búsqueda", "recherche", "such", "pesquisa", "検索", "поиск", "搜索", "搜尋")

    /**
     * One file of a whole Takeout folder picked at once (Discord: no picking each file in its folder): [path] is
     * where it sits under that folder, whose names say what it is, in English and the other common languages;
     * format = null for what isn't for TubeHaus (comments, channel data, searches, your own uploads).
     */
    fun takeoutFile(path: String, raw: String): Imported {
        val parts = path.replace('\\', '/').lowercase().split('/').filter { it.isNotEmpty() }
        val file = parts.lastOrNull() ?: return Imported(null)
        val ext = file.substringAfterLast('.', "")
        if (ext !in setOf("csv", "json", "html")) return Imported(null)
        val dirs = parts.dropLast(1)
        // only the folder the file is in: the one above is "YouTube and YouTube Music", which would match music for all
        val parent = dirs.lastOrNull() ?: ""
        fun inDir(keys: List<String>) = keys.any { it in parent }
        val base = baseName(file).lowercase()
        val none = Imported(null)
        // the name as written, for a playlist's title
        val named = path.replace('\\', '/').substringAfterLast('/')
        return when {
            SEARCH.any { it in file } -> none
            inDir(SUBS_DIRS) && ext == "csv" -> takeout("subs", raw, file)
            inDir(HIST_DIRS) -> takeout("history", raw, file)
            // the music library's songs (its uploads and the like go by)
            inDir(MUSIC_DIRS) && ext == "csv" && !inDir(LIST_DIRS) -> songs(raw).takeIf { it.songs.isNotEmpty() } ?: none
            inDir(LIST_DIRS) && ext == "csv" -> {
                // the folder's own list of the playlists (named as the folder, or playlists.csv): their names only, no videos
                if (base == parent || base == baseName(parent).lowercase() || base == "playlists") return none
                // the playlist's title (Takeout always adds "-videos"), compared in the same form as the names: "Mag ich-Videos"
                val words = words(base)
                takeout(when { LIKED.any { words(it) in words } -> "liked"; LATER.any { words(it) in words } -> "later"; else -> "playlist" }, raw, named)
            }
            else -> none
        }
    }

    /** the videos of a Takeout playlist CSV (liked videos and Watch later are ones too): the column of video IDs, and the time added when there is one */
    private fun takeoutVideos(text: String): List<Meta> {
        val date = Regex("""^\d{4}-\d{2}-\d{2}""")
        return text.lineSequence().mapNotNull { l ->
            val c = csvCells(l)
            val id = c.firstOrNull { VID.matches(it) } ?: return@mapNotNull null
            val when_ = c.firstOrNull { date.containsMatchIn(it) }
            val at = when_?.let { Sys.isoSeconds(it) ?: Sys.isoSeconds(it.replace(" UTC", "Z").replace(' ', 'T')) } ?: 0
            Meta(id, at = at)
        }.distinctBy { it.id }.take(5000).toList()
    }

    // column names in Takeout's languages (lowercase, a part is enough)
    private val TITLE_WORDS = listOf("song title", "title", "노래 제목", "곡 제목", "제목", "曲名", "タイトル", "歌曲名", "标题", "標題", "titel", "titre", "título", "titolo", "название", "judul", "başlık", "শিরোনাম", "शीर्षक")
    private val ALBUM_WORDS = listOf("album", "앨범", "アルバム", "专辑", "專輯", "álbum", "альбом")
    private val ARTIST_WORDS = listOf("artist", "아티스트", "アーティスト", "艺人", "歌手", "藝人", "künstler", "interprète", "artiste", "artista", "исполнитель", "sanatçı", "শিল্পী", "कलाकार")

    /** the words Takeout puts after a playlist's name in its file name ("Cats-videos.csv") */
    private val TAKEOUT_SUFFIXES = listOf("-videos", "-video", "-동영상", "-vidéos", "-vídeos", "-videó", "-動画", "-视频", "-影片", "-видео", "-filmy")
    private val LIKED = setOf("liked videos", "좋아요 표시한 동영상", "vidéos j'aime", "videos que me gustan", "mag ich-videos", "高く評価した動画")
    private val LATER = setOf("watch later", "나중에 볼 동영상", "à regarder plus tard", "ver más tarde", "später ansehen", "後で見る")

    /**
     * One Takeout playlist CSV: rows of video ID and the time it was added. The title comes from
     * the older files' header (a Title column) or else the file name.
     */
    private fun takeoutPlaylist(text: String, name: String): Pair<String, List<Meta>>? {
        val date = Regex("""^\d{4}-\d{2}-\d{2}""")
        var row0: List<String>? = null
        var row1: List<String>? = null
        val items = ArrayList<Meta>()
        for (l in text.lineSequence()) {
            val r = l.split(',').map { it.trim().trim('"') }
            if (row0 == null) row0 = r else if (row1 == null) row1 = r
            val id = r.getOrNull(0)?.takeIf { VID.matches(it) } ?: continue
            val when_ = r.getOrNull(1)?.takeIf { date.containsMatchIn(it) } ?: continue
            val at = Sys.isoSeconds(when_) ?: Sys.isoSeconds(when_.replace(" UTC", "Z").replace(' ', 'T')) ?: 0
            items += Meta(id, at = at)
        }
        if (items.isEmpty()) return null
        var title = row0?.indexOfFirst { it.equals("Title", true) }?.takeIf { it >= 0 }?.let { row1?.getOrNull(it) } ?: ""
        if (title.isEmpty()) {
            val base = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            title = TAKEOUT_SUFFIXES.firstOrNull { base.endsWith(it, true) }?.let { base.dropLast(it.length) } ?: base
        }
        return title.trim().take(150) to items
    }

    /**
     * Recognises the file by its content ([name], the file's name, only names a Takeout playlist);
     * returns format = null when nothing is in it.
     */
    fun parse(raw: String, name: String = ""): Imported {
        val text = raw.trimStart('﻿').trim()
        val subs = LinkedHashMap<String, Sub>()
        fun sub(cid: String?, name: String? = "", thumb: String? = "") {
            if (cid != null && UCID.matches(cid) && cid !in subs) subs[cid] = Sub((name ?: "").ifEmpty { cid }.take(200), app.tubehaus.engine.imageUrl(thumb ?: "").take(500))
        }
        val data = runCatching { storeJson.parseToJsonElement(text) }.getOrNull()
        // FreeTube's .db exports: one JSON object per line, each a profile (its subscriptions), a
        // playlist or a watched video; playlists exported before 0.20 are one JSON array
        val rows: List<JsonElement>? = when {
            data == null && text.startsWith("{") ->
                text.lineSequence().mapNotNull { l -> l.trim().takeIf { it.startsWith("{") }?.let { runCatching { storeJson.parseToJsonElement(it) }.getOrNull() } }.toList()
            data is JsonObject && ("playlistName" in data || "timeWatched" in data) -> listOf(data)
            data is JsonArray && data.firstOrNull()?.at("playlistName") != null -> data
            else -> null
        }
        if (!rows.isNullOrEmpty()) {
            val pls = ArrayList<Pair<String, List<Meta>>>()
            val hist = ArrayList<Meta>()
            for (r in rows) {
                if (r.at("\$\$deleted").bool) continue
                r.at("subscriptions").arr.forEach { s -> sub(s.at("id").str, s.at("name").str, s.at("thumbnail").str) }
                val title = r.at("playlistName").str
                if (title != null) pls += title.take(150) to r.at("videos").arr.mapNotNull { freeTube(it, it.at("timeAdded").long) }
                else if (r.at("timeWatched") != null) freeTube(r, r.at("timeWatched").long)?.let(hist::add)
            }
            if (subs.isNotEmpty() || pls.isNotEmpty() || hist.isNotEmpty())
                return Imported("freetube", subs, hist.sortedByDescending { it.at }.distinctBy { it.id }.take(20000), pls)
        }
        if (data is JsonObject && data["format"].str == "tubehaus-backup") {
            data["subs"].let { it as? JsonObject }?.forEach { (cid, s) -> sub(cid, s.at("name").str, s.at("thumb").str) }
            val pls = (data["playlists"] as? JsonObject)?.values?.map { p ->
                (p.at("title").str ?: "").take(150) to p.at("items").arr.mapNotNull(::meta)
            } ?: emptyList()
            val pos = (data["pos"] as? JsonObject)?.mapNotNull { (k, v) ->
                val l = v.arr.mapNotNull { it.long }
                if (VID.matches(k) && l.size == 3) k to l else null
            }?.toMap() ?: emptyMap()
            return Imported(
                "tubehaus", subs,
                hist = data["hist"].arr.mapNotNull(::meta),
                playlists = pls,
                wl = data["wl"].arr.mapNotNull(::meta),
                likes = data["likes"].arr.mapNotNull(::meta),
                dislikes = data["dislikes"].arr.mapNotNull { it.str?.takeIf { s -> VID.matches(s) } },
                pos = pos,
                groups = data["groups"].arr.mapNotNull { g ->
                    val name = g.at("name").str?.trim()?.take(60) ?: return@mapNotNull null
                    name to g.at("channels").arr.mapNotNull { it.str?.takeIf { s -> UCID.matches(s) } }
                },
            )
        }
        pocketTube(data)?.let { groups ->
            groups.forEach { (_, ids) -> ids.forEach { sub(it) } }
            return Imported("pockettube", subs, groups = groups)
        }
        if (data is JsonObject && data["subscriptions"] is JsonArray) {
            val list = data["subscriptions"].arr
            val first = list.firstOrNull()
            val format = when {
                first is JsonObject && "url" in first -> "newpipe"
                first is JsonObject -> "freetube"
                else -> "invidious"
            }
            for (s in list) when (format) {
                "newpipe" -> if ((s.at("service_id").str ?: "0") == "0") UCID.find(s.at("url").str ?: "")?.let { sub(it.value, s.at("name").str) }
                "freetube" -> sub(s.at("id").str, s.at("name").str, s.at("thumbnail").str)
                else -> sub(s.str)
            }
            val t = Sys.nowMs() / 1000
            val hist = data["watch_history"].arr.mapNotNull { it.str?.takeIf { s -> VID.matches(s) } }.take(Watched.MAX_HIST)
                .mapIndexed { i, id -> Meta(id, at = t - i) }
            val pls = data["playlists"].arr.mapNotNull { p ->
                val ids = p.at("videos").arr.mapNotNull { it.str?.takeIf { s -> VID.matches(s) } }
                (p.at("title").str ?: "Imported").take(150) to ids.map { Meta(it) }
            }
            return Imported(format, subs, hist, pls)
        }
        if (data is JsonArray && data.firstOrNull() is JsonObject) {
            val f = data.first() as JsonObject
            if ("titleUrl" in f || "header" in f) {
                // Google Takeout watch-history.json
                // entries with details are ads YouTube showed ("From Google Ads"), not videos watched
                val hist = data.filter { it.at("details").arr.isEmpty() }.take(20000).mapNotNull { x ->
                    val id =Regex("[?&]v=([\\w-]{11})").find(x.at("titleUrl").str ?: "")?.groupValues?.get(1) ?: return@mapNotNull null
                    val ch = x.at("subtitles.0")
                    val at = (Sys.isoSeconds(x.at("time").str ?: "") ?: 0)
                    Meta(id, (x.at("title").str ?: "").removePrefix("Watched "), ch.at("name").str ?: "",
                        UCID.find(ch.at("url").str ?: "")?.value ?: "", at = at)
                }
                return Imported("takeout-history", hist = hist)
            }
            data.forEach { s -> sub(s.at("authorId").str ?: s.at("id").str, s.at("author").str ?: s.at("name").str) }
            return Imported("invidious-subscriptions", subs)
        }
        // nothing but video links: a list of videos, with no header for the CSV reading below to take
        // (one link without https:// reads as a bare JSON word, hence the JsonPrimitive). Before the Takeout
        // history page and OPML, which never are one: a list's comment lines are left out, whatever they hold
        if (data == null || data is JsonPrimitive) linkList(text)?.let { return videoListAs(name, it) }
        if (data == null && "content-cell" in text && "youtube.com/watch?v=" in text) {
            val hist = takeoutHtml(text)
            if (hist.isNotEmpty()) return Imported("takeout-history", hist = hist)
        }
        if ("<opml" in text.take(500).lowercase() || "<outline" in text) {
            Regex("<outline\\b[^>]*>").findAll(text).forEach { m ->
                val tag = m.value
                val cid = UCID.find(tag)?.value
                val name = Regex("""\b(?:title|text)=(?:"([^"]*)"|'([^']*)')""").find(tag)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                sub(cid, name?.replace("&amp;", "&")?.replace("&quot;", "\"")?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&#39;", "'"))
            }
            return Imported(if (subs.isEmpty()) null else "opml", subs)
        }
        if (data == null && "youtube.com/watch?" in text) {
            val list = takeoutHistoryCsv(text)
            if (list.isNotEmpty()) {
                // a watch history has the date each was watched (Takeout's CSV; the phone's compact copy of it, made
                // while reading, starts with its own header); any other list of videos goes where its name says
                return if (text.startsWith(HISTORY_CELLS_HEAD) || hasDates(text)) Imported("takeout-history", hist = list)
                else videoListAs(name, list)
            }
        }
        if (data == null) takeoutSongs(text)?.let { return Imported("takeout-music", songs = it) }
        if (data == null && !UCID.containsMatchIn(text)) takeoutPlaylist(text, name)?.let { (title, items) ->
            return when (title.lowercase()) {
                in LIKED -> Imported("takeout-playlist", likes = items)
                in LATER -> Imported("takeout-playlist", wl = items)
                else -> Imported("takeout-playlist", playlists = listOf(title to items))
            }
        }
        if (UCID.containsMatchIn(text) && !videoList(text)) {
            for (line in text.lineSequence()) {
                val cells = line.split(',').map { it.trim().trim('"') }
                val cid = cells.firstOrNull { UCID.matches(it) } ?: UCID.find(line)?.value ?: continue
                val name = cells.getOrNull(2)?.takeIf { !UCID.matches(it) } ?: ""
                sub(cid, name)
            }
            return Imported("csv", subs)
        }
        return Imported(null)
    }

    /**
     * PocketTube's backup (youtube_subscription_manager_<date>.json): one key per group with its
     * channel ids; a group over 250 channels comes in several "_ysm_" pieces, joined again here.
     * Its own settings (other keys) are skipped. Null when the file isn't that.
     */
    private fun pocketTube(data: JsonElement?): List<Pair<String, List<String>>>? {
        if (data !is JsonObject || "format" in data || "subscriptions" in data) return null
        val groups = LinkedHashMap<String, MutableList<String>>()
        for ((key, value) in data) {
            if (value !is JsonArray) continue
            val ids = value.mapNotNull { v -> (v.str ?: v.at("id").str ?: v.at("channelId").str)?.takeIf { UCID.matches(it) } }
            if (ids.isEmpty()) continue
            val name = key.replace(Regex("_ysm_\\d*$"), "").replace(Regex("^_?ysm_"), "").trim().ifEmpty { key }.take(60)
            groups.getOrPut(name) { mutableListOf() }.addAll(ids)
        }
        return groups.map { (k, v) -> k to v.distinct() }.takeIf { it.isNotEmpty() }
    }

    /** Merges an import into the library without losing anything already there. */
    fun merge(store: Store, p: Imported): ImportResult {
        val t = Sys.nowMs() / 1000
        var n = ImportResult(p.format ?: "?", 0, 0, 0, 0)
        store.lib.update { l ->
            val subs = l.subs.toMutableMap()
            p.subs.forEach { (k, v) -> if (k !in subs) { subs[k] = v.copy(at = t); n = n.copy(subs = n.subs + 1) } }
            val have = l.hist.map { it.id }.toSet()
            val newHist = p.hist.filter { it.id !in have }.distinctBy { it.id }.map { if (it.at == 0L) it.copy(at = t) else it }
            n = n.copy(hist = newHist.size)
            val hist = (l.hist + newHist).sortedByDescending { it.at }.take(Watched.MAX_HIST)
            fun fresh(a: List<Meta>, b: List<Meta>) = a.mapTo(HashSet()) { it.id }.let { ids -> b.filter { it.id !in ids } }
            fun add(a: List<Meta>, b: List<Meta>) = (a + fresh(a, b)).take(5000)
            val pos = l.pos.toMutableMap()
            p.pos.forEach { (k, v) -> if ((pos[k]?.getOrNull(2) ?: -1) < v[2]) pos[k] = v }
            // a video once per playlist (the same link twice crashed the list, #499); a playlist with the same name
            // (the next export of the same list, #497) gets the videos it didn't have, as on the server
            val pls = l.playlists.toMutableMap()
            val byTitle = LinkedHashMap<String, String>()
            pls.forEach { (k, v) -> byTitle.getOrPut(v.title.ifEmpty { "Imported" }) { k } }
            for ((title0, items0) in p.playlists) {
                val items = items0.distinctBy { it.id }
                if (items.isEmpty()) continue
                val title = title0.ifEmpty { "Imported" }
                val into = byTitle[title]
                if (into != null) {
                    val have = pls.getValue(into)
                    val ids = have.items.mapTo(HashSet()) { it.id }
                    val add = items.filter { it.id !in ids }
                    if (add.isNotEmpty()) {
                        pls[into] = have.copy(items = (have.items + add).distinctBy { it.id }.take(5000), updated = t)
                        n = n.copy(videos = n.videos + add.size)
                    }
                    continue
                }
                val id = "HP" + Random.nextBytes(8).hex()
                pls[id] = PlaylistData(title, items.take(5000), t)
                byTitle[title] = id
                n = n.copy(playlists = n.playlists + 1, videos = n.videos + items.size)
            }
            // groups: a new name is added, one already there gets the channels it didn't have
            val groups = l.groups.toMutableList()
            for ((name, ids) in p.groups) {
                val i = groups.indexOfFirst { it.name == name }
                if (i < 0) groups += SubGroup(name, ids) else groups[i] = groups[i].copy(channels = (groups[i].channels + ids).distinct())
            }
            n = n.copy(videos = n.videos + fresh(l.likes, p.likes).size + fresh(l.wl, p.wl).size)
            l.copy(
                subs = subs, hist = hist, pos = pos, playlists = pls, groups = groups,
                wl = add(l.wl, p.wl), likes = add(l.likes, p.likes),
                dislikes = (l.dislikes + p.dislikes).distinct(),
            )
        }
        // what was watched elsewhere teaches Home as well: an imported history was only listed (Discord)
        app.tubehaus.rec.Learn.fromHistory(store, p.hist.sortedByDescending { it.at })
        // YouTube Music's library: the music tab's Liked songs, after the ones already there
        if (p.songs.isNotEmpty()) store.music.update { m ->
            val have = m.liked.map { it.id }.toSet()
            val add = p.songs.filter { it.id !in have }
            n = n.copy(songs = add.size)
            // (a server hears of them when the lists go up again)
            if (add.isEmpty()) m else m.copy(liked = m.liked + add, sentTo = "")
        }
        return n
    }
}
