// Windows: a new version installed from inside the app, like on Android. The .msi is downloaded with a
// progress bar, Windows Installer replaces the app with only its own small progress window (no wizard),
// and TubeHaus opens again. The library and settings are in %APPDATA%, which an update never touches.
package app.tubehaus.desktop

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.system.exitProcess

object WinUpdate {
    val supported: Boolean get() = System.getProperty("os.name").startsWith("Windows")

    private val exe: String get() = ProcessHandle.current().info().command().orElse("")

    /**
     * The portable .zip unpacked somewhere of your own, rather than installed (Discord: "updating the portable
     * version should update it in its folder, not install a full version"): not under Program Files or
     * %LOCALAPPDATA%\Programs, where the .msi and the setup put it.
     */
    val portable: Boolean get() {
        val dir = File(exe).parentFile?.absolutePath?.lowercase() ?: return false
        if (!exe.endsWith("TubeHaus.exe", ignoreCase = true)) return false
        val installed = listOf(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), System.getenv("ProgramW6432"),
            System.getenv("LOCALAPPDATA")?.let { "$it\\Programs" })
            .filterNotNull().map { it.lowercase() }
        return installed.none { dir.startsWith(it) }
    }

    /** false when it can't be done here (then the release page opens instead) */
    fun install(url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean {
        if (!supported || !url.endsWith(".msi")) return false
        if (portable) return installPortable(url, progress, done)
        Thread {
            val ok = runCatching {
                val dir = File(System.getenv("TEMP") ?: System.getProperty("java.io.tmpdir"), "TubeHaus-update").apply {
                    mkdirs(); listFiles()?.forEach { it.delete() }
                }
                val msi = File(dir, "TubeHaus.msi")
                val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build()
                val r = http.send(HttpRequest.newBuilder(URI(url)).header("User-Agent", "TubeHaus").build(), HttpResponse.BodyHandlers.ofInputStream())
                require(r.statusCode() == 200) { "HTTP ${r.statusCode()}" }
                val total = r.headers().firstValueAsLong("Content-Length").orElse(-1)
                r.body().use { inp ->
                    msi.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var got = 0L
                        var shown = -1
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); got += n
                            val pct = if (total > 0) (got * 100 / total).toInt() else 0
                            if (pct != shown) { shown = pct; progress(pct / 100f) }
                        }
                    }
                }
                require(msi.length() > 1_000_000) { "too small" }
                progress(1f)
                // after this app has quit: install with only Windows' progress bar, then open the new version
                val exe = exe
                val again = if (exe.endsWith("TubeHaus.exe", ignoreCase = true)) " & start \"\" \"$exe\"" else ""
                ProcessBuilder("cmd", "/c", "timeout /t 2 /nobreak >nul & msiexec /i \"${msi.absolutePath}\" /passive /norestart$again")
                    .redirectErrorStream(true).start()
            }.isSuccess
            done(ok)
            if (ok) { Thread.sleep(500); exitProcess(0) }
        }.start()
        return true
    }
    /**
     * The same release's portable .zip, unpacked next to the running copy: once the app has quit, its files are
     * copied over the old ones in the same folder (nothing else there is removed) and it opens again.
     */
    private fun installPortable(msiUrl: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean {
        val ver = Regex("""TubeHaus-([0-9.]+)\.msi$""").find(msiUrl)?.groupValues?.get(1) ?: return false
        val arch = if (System.getProperty("os.arch").contains("aarch64") || System.getProperty("os.arch").contains("arm")) "arm64" else "x64"
        val url = msiUrl.substringBeforeLast('/') + "/TubeHaus-$ver-win-$arch-portable.zip"
        val appDir = File(exe).parentFile ?: return false
        Thread {
            val ok = runCatching {
                val dir = File(System.getenv("TEMP") ?: System.getProperty("java.io.tmpdir"), "TubeHaus-update").apply {
                    deleteRecursively(); mkdirs()
                }
                val zip = File(dir, "TubeHaus.zip")
                val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build()
                val r = http.send(HttpRequest.newBuilder(URI(url)).header("User-Agent", "TubeHaus").build(), HttpResponse.BodyHandlers.ofInputStream())
                require(r.statusCode() == 200) { "HTTP ${r.statusCode()}" }
                val total = r.headers().firstValueAsLong("Content-Length").orElse(-1)
                r.body().use { inp ->
                    zip.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var got = 0L
                        var shown = -1
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); got += n
                            // the download is most of the work; unpacking is the last 10%
                            val pct = if (total > 0) (got * 90 / total).toInt() else 0
                            if (pct != shown) { shown = pct; progress(pct / 100f) }
                        }
                    }
                }
                require(zip.length() > 1_000_000) { "too small" }
                val unpacked = File(dir, "new").apply { mkdirs() }
                val root = unpacked.canonicalPath + File.separator
                java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { z ->
                    while (true) {
                        val e = z.nextEntry ?: break
                        val f = File(unpacked, e.name)
                        require(f.canonicalPath.startsWith(root)) { "bad entry" }
                        if (e.isDirectory) f.mkdirs() else { f.parentFile.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                    }
                }
                // the zip holds one TubeHaus folder with TubeHaus.exe in it
                val src = File(unpacked, "TubeHaus").takeIf { File(it, "TubeHaus.exe").isFile }
                    ?: unpacked.takeIf { File(it, "TubeHaus.exe").isFile } ?: error("no TubeHaus.exe in the zip")
                progress(1f)
                val cmd = "timeout /t 2 /nobreak >nul & robocopy \"${src.absolutePath}\" \"${appDir.absolutePath}\" /E /R:10 /W:1 /NFL /NDL /NJH /NJS >nul" +
                    " & start \"\" \"${File(appDir, "TubeHaus.exe").absolutePath}\""
                ProcessBuilder("cmd", "/c", cmd).redirectErrorStream(true).start()
            }.isSuccess
            done(ok)
            if (ok) { Thread.sleep(500); exitProcess(0) }
        }.start()
        return true
    }
}
