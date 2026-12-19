package app.tubehaus.engine

import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile

/**
 * The app's one look outside YouTube, at most once a day and only when the setting is on:
 * GitHub, for two public files. Nothing about the user is sent.
 *
 * - clients.json: the InnerTube clients the player asks for streams. YouTube breaks clients
 *   by retiring their versions; with the list fetched here a fix reaches installed apps
 *   without a new release. The last good list is kept, and the built-in one is the fallback.
 * - the releases list: whether a newer version of this app is out.
 */
object Remote {
    private const val CLIENTS_URL = "https://raw.githubusercontent.com/biolend83/tubehaus/android-app/clients.json"
    private const val RELEASES_URL = "https://api.github.com/repos/biolend83/tubehaus/releases?per_page=30"
    /** the daily engine check sends its CI token: without one GitHub allows 60 requests an hour per address,
     *  and WARP's shared addresses run out of them */
    var githubToken: String? = null
    private fun ghHeaders() = mapOf("Accept" to "application/vnd.github+json") +
        (githubToken?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap())
    const val DAY = 86_400_000L

    /** where the last good client list is kept; set by the app */
    @Volatile var clientsFile: okio.Path? = null

    /** the list saved by an earlier check, if any; called once at start */
    fun restoreClients() {
        val text = runCatching { clientsFile?.readTextOrNull() }.getOrNull() ?: return
        runCatching { clients(text) }.getOrNull()?.let { Clients.PLAYERS = it }
        runCatching { web(text) }
    }

    /** fetches the client list; keeps the current one when the file is missing or doesn't make sense */
    suspend fun refreshClients() {
        val text = runCatching { Net.get(CLIENTS_URL) }.getOrNull() ?: return
        val list = runCatching { clients(text) }.getOrNull() ?: return
        Clients.PLAYERS = list
        runCatching { web(text) }
        runCatching { clientsFile?.writeText(text) }
    }

    /**
     * {"web": {"chrome": "160", "year": "2026", "version": "2.20261210.10.00", "pageCl": "...", "pageLabel": "..."}}:
     * the Chrome and web-site set ([Web]), each part optional
     */
    private fun web(text: String) {
        val w = parse(text).at("web").obj ?: return
        fun s(k: String) = w[k]?.str?.takeIf { it.isNotBlank() && it.length < 80 }
        s("chrome")?.takeIf { it.all(Char::isDigit) }?.let { Web.chrome = it }
        s("year")?.takeIf { it.length == 4 && it.all(Char::isDigit) }?.let { Web.year = it }
        s("version")?.let { Web.version = it }
        s("pageCl")?.let { Web.pageCl = it }
        s("pageLabel")?.let { Web.pageLabel = it }
        Clients.WEB = Clients.WEB.copy(version = Web.version, userAgent = Web.ua)
        Clients.MUSIC = Clients.MUSIC.copy(userAgent = Web.ua)
    }

    /**
     * {"players": [{"name": "VISIONOS", "version": "1.02", "id": 101, "userAgent": "...",
     *               "extra": {"deviceMake": "Apple", ...}}, ...]}  (in the order they are tried)
     */
    private fun clients(text: String): List<Client>? {
        val list = parse(text).at("players").arr.mapNotNull { p ->
            Client(
                name = p.at("name").str ?: return@mapNotNull null,
                version = p.at("version").str ?: return@mapNotNull null,
                id = p.at("id").int ?: return@mapNotNull null,
                userAgent = p.at("userAgent").str ?: return@mapNotNull null,
                extra = p.at("extra").obj?.mapValues { (_, v) ->
                    val prim = v as? JsonPrimitive
                    if (prim != null && !prim.isString) prim.content.toIntOrNull() ?: prim.content else v.str ?: ""
                } ?: emptyMap(),
            )
        }
        return list.takeIf { it.isNotEmpty() }
    }

    /** [notes]: its "What's new" lines (see [whatsNew]) */
    data class Release(val version: String, val page: String, val download: String?, val notes: List<String> = emptyList())

    /** one version's "What's new" lines */
    data class Notes(val version: String, val lines: List<String>)

    /** the releases of [tag]'s line on GitHub, newest first, with what each one changed; null when GitHub can't be reached */
    suspend fun releaseNotes(tag: String = "app-v"): List<Notes>? {
        val text = runCatching { Net.get(RELEASES_URL, ghHeaders()) }.getOrNull() ?: return null
        val list = runCatching { parse(text).arr }.getOrNull() ?: return null
        return list.filter { it.at("draft").bool.not() && it.at("tag_name").str?.startsWith(tag) == true }
            .map { Notes(it.at("tag_name").str!!.removePrefix(tag), whatsNew(it.at("body").str ?: "")) }
            .filter { it.lines.isNotEmpty() }
            .sortedByDescending { version(it.version) }
    }

    /**
     * The "### What's new" part of a release's notes, a line each: "- " for a point, "  - " for
     * one under it, plain for a line between them. Links keep their text, code marks and
     * *italics* go; **bold** stays marked for the app to show.
     */
    fun whatsNew(body: String): List<String> {
        val lines = body.replace("\r", "").lines()
        val start = lines.indexOfFirst { it.trimStart().startsWith("#") && it.contains("What's new", ignoreCase = true) }
        if (start < 0) return emptyList()
        val out = mutableListOf<String>()
        for (raw in lines.drop(start + 1)) {
            if (raw.trimStart().startsWith("#")) break
            if (raw.isBlank()) continue
            val indent = raw.length - raw.trimStart().length
            val t = raw.trimStart()
            val point = t.startsWith("- ") || t.startsWith("* ")
            val text = clean(if (point) t.drop(2) else t)
            when {
                point && indent >= 2 -> out += "  - $text"
                point -> out += "- $text"
                // a line carried on from the point above
                indent >= 2 && out.isNotEmpty() -> out[out.lastIndex] = out.last() + " " + text
                else -> out += text
            }
        }
        return out
    }

    private val link = Regex("""\[([^\]]+)]\([^)]*\)""")
    private fun clean(s: String): String =
        s.replace(link, "$1").replace("`", "").replace("<br>", " ")
            .replace("**", "\u0001").replace("*", "").replace("\u0001", "**")
            .replace("> [!", "[!").trim()

    /** whether version [a] comes after [b] ("0.5.10" after "0.5.9") */
    fun newer(a: String, b: String) = version(a) > version(b)

    /**
     * The newest release for this app newer than [current], or null. [tag] is the release
     * line: "app-v", one release per version with every platform's file (apps up to 0.3.6
     * looked for "desktop-v" on the desktop); [asset] picks the file to offer (".apk", ".msi",
     * ".dmg"), and without one the release page is offered.
     */
    suspend fun newerRelease(tag: String, current: String, asset: String?): Release? =
        newerReleaseWhere(tag, current, asset?.let { a -> { name: String -> name.endsWith(a) } })

    /** the same, with [pick] choosing the file by its name */
    suspend fun newerReleaseWhere(tag: String, current: String, pick: ((String) -> Boolean)?): Release? {
        val text = runCatching { Net.get(RELEASES_URL, ghHeaders()) }.getOrNull() ?: return null
        val best = runCatching { parse(text).arr }.getOrNull().orEmpty()
            .filter { it.at("draft").bool.not() && it.at("tag_name").str?.startsWith(tag) == true }
            .maxByOrNull { version(it.at("tag_name").str!!.removePrefix(tag)) }
            ?: return null
        val v = best.at("tag_name").str!!.removePrefix(tag)
        if (version(v) <= version(current)) return null
        val file = pick?.let { p -> best.at("assets").arr.firstOrNull { it.at("name").str?.let(p) == true }?.at("browser_download_url").str }
        return Release(v, best.at("html_url").str ?: "https://github.com/biolend83/tubehaus/releases", file, whatsNew(best.at("body").str ?: ""))
    }

    /** "0.3.10" → comparable, so 0.3.10 sorts after 0.3.9 */
    private fun version(v: String): Long =
        v.split('.').take(3).map { it.takeWhile(Char::isDigit).toLongOrNull() ?: 0 }
            .let { p -> (p.getOrElse(0) { 0 } shl 32) + (p.getOrElse(1) { 0 } shl 16) + p.getOrElse(2) { 0 } }
}
