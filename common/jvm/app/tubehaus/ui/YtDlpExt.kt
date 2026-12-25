package app.tubehaus.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Extensions (on a computer): yt-dlp, fetched only when you ask from its own GitHub releases, then used for
 * "Download with yt-dlp" (any quality it offers, merged with ffmpeg when that is installed). Kept in the app's
 * folder, updated with its own -U, removed with one tap. Nothing of it is in the app itself.
 */
object YtDlpExt {
    /** "" not installed, else its version; null while it is being looked at */
    val version = MutableStateFlow<String?>(null)
    /** what it is doing now, shown under its row ("" nothing) */
    val busy = MutableStateFlow("")

    private val win = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    private val mac = System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    private fun asset(): String = when {
        win -> "yt-dlp.exe"
        mac -> "yt-dlp_macos"
        System.getProperty("os.arch").orEmpty().contains("aarch64") || System.getProperty("os.arch").orEmpty().contains("arm") -> "yt-dlp_linux_aarch64"
        else -> "yt-dlp_linux"
    }

    fun available(app: AppState) = app.platform.name == "desktop"

    private fun file(app: AppState) = File(File(app.platform.dataDir.toString(), "extensions"), if (win) "yt-dlp.exe" else "yt-dlp")

    fun installed(app: AppState) = file(app).let { it.isFile && it.length() > 0 }

    private fun run(vararg args: String, line: (String) -> Unit = {}): Int {
        val p = ProcessBuilder(*args).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().forEachLine(line)
        return p.waitFor()
    }

    fun check(window: AppState) {
        val app = window.first
        if (!available(app)) { version.value = ""; return }
        app.scope.launch {
            version.value = withContext(Dispatchers.IO) {
                if (!installed(app)) "" else runCatching {
                    var v = ""
                    run(file(app).path, "--version") { if (v.isEmpty()) v = it.trim() }
                    v
                }.getOrDefault("")
            }
        }
    }

    fun install(window: AppState) {
        val app = window.first
        if (busy.value.isNotEmpty()) return
        busy.value = tr("Downloading yt-dlp…")
        app.scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val f = file(app)
                    f.parentFile.mkdirs()
                    val part = File(f.path + ".part")
                    var url = URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/" + asset())
                    var c: HttpURLConnection
                    var hops = 0
                    while (true) {
                        c = url.openConnection() as HttpURLConnection
                        c.instanceFollowRedirects = false
                        c.connectTimeout = 15_000; c.readTimeout = 60_000
                        val code = c.responseCode
                        if (code in 300..399 && hops++ < 6) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); continue }
                        if (code != 200) error("HTTP $code")
                        break
                    }
                    c.inputStream.use { i -> part.outputStream().use { o -> i.copyTo(o) } }
                    if (part.length() < 1_000_000) error("too small")
                    f.delete(); part.renameTo(f)
                    f.setExecutable(true)
                    true
                }.getOrDefault(false)
            }
            busy.value = ""
            app.toast(tr(if (ok) "yt-dlp is installed" else "Couldn't download yt-dlp"))
            check(app)
        }
    }

    fun update(window: AppState) {
        val app = window.first
        if (busy.value.isNotEmpty() || !installed(app)) return
        busy.value = tr("Updating yt-dlp…")
        app.scope.launch {
            val code = withContext(Dispatchers.IO) { runCatching { run(file(app).path, "-U") }.getOrDefault(-1) }
            busy.value = ""
            app.toast(tr(if (code == 0) "yt-dlp is up to date" else "Couldn't update yt-dlp"))
            check(app)
        }
    }

    fun remove(app: AppState) {
        file(app).delete()
        check(app)
    }

    /** downloads [id] into the Downloads folder, up to [height] lines (0: the best there is) */
    fun download(window: AppState, id: String, title: String, height: Int = 0) {
        val app = window.first
        if (!installed(app)) return
        val dir = File(System.getProperty("user.home"), "Downloads").apply { mkdirs() }
        val fmt = if (height > 0) "bv*[height<=$height]+ba/b[height<=$height]/b" else "bv*+ba/b"
        app.toast(tr("Downloading with yt-dlp: {t}").replace("{t}", title))
        app.scope.launch {
            var last = ""
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    run(file(app).path, "--newline", "--no-playlist", "-f", fmt, "-P", dir.path, "-o", "%(title)s [%(id)s].%(ext)s",
                        "https://www.youtube.com/watch?v=$id") { l ->
                        last = l
                        Regex("""\[download]\s+([\d.]+)%""").find(l)?.let { busy.value = title.take(40) + " · " + it.groupValues[1] + "%" }
                    }
                }.getOrDefault(-1)
            }
            busy.value = ""
            if (code == 0) app.toast(tr("Saved to Downloads: {t}").replace("{t}", title))
            else app.toast(tr("yt-dlp couldn't download it") + if (last.isNotBlank()) ": " + last.takeLast(120) else "")
        }
    }
}
