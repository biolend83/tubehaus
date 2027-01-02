package app.tubehaus.desktop

import java.awt.Desktop
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * YouTube links opened in TubeHaus from anywhere on the computer (discussion #187). Windows gives a browser's
 * links only to the default browser, so TubeHaus answers its own scheme, tubehaus://, as FreeTube does
 * freetube://: a browser extension that redirects (Redirector, LibRedirect) turns youtube.com/watch?v=... into
 * tubehaus://youtube.com/watch?v=..., and a link given on the command line opens too. Windows: the scheme is set
 * under the user's own Classes key (no administrator needed) by the installed app. macOS registers it in the
 * app bundle, and Linux desktop integration uses the .desktop file.
 */
object LinkHandler {
    /** a link that came in and isn't open yet (on start, or from a second start, through [SingleInstance]) */
    val link = MutableStateFlow<String?>(null)

    /** the YouTube link among a start's arguments, as an https link */
    fun fromArgs(args: Array<String>): String? = args.firstNotNullOfOrNull { clean(it) }

    /** tubehaus://youtube.com/..., tubehaus:https://..., or a plain YouTube link; null for anything else */
    fun clean(raw: String): String? {
        var s = raw.trim().trim('"')
        if (s.startsWith("tubehaus:", ignoreCase = true)) s = s.substring(9).trimStart('/')
        if (s.startsWith("http://", true) || s.startsWith("https://", true)) s = s.substringAfter("://")
        val host = s.substringBefore('/').substringBefore('?').lowercase()
        if (!(host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com"))) {
            // tubehaus://watch?v=ID or tubehaus://ID
            val id = Regex("(?:^|[?&])v=([\\w-]{11})").find(s)?.groupValues?.get(1) ?: s.takeIf { Regex("^[\\w-]{11}$").matches(it) }
            return id?.let { "https://www.youtube.com/watch?v=$it" }
        }
        return "https://$s"
    }

    /** macOS delivers URLs to the application event handler even when the window is already open. */
    internal fun openDesktopUri(uri: URI) {
        val destination = clean(uri.toString()) ?: return
        link.value = destination
        SingleInstance.wakes.update { it + 1 }
    }

    fun register() {
        if (isMac) {
            runCatching {
                val desktop = Desktop.getDesktop()
                if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
                    desktop.setOpenURIHandler { openDesktopUri(it.uri) }
                }
            }
            return
        }
        registerWindows()
    }

    /** Windows, the installed app: tubehaus:// opens this TubeHaus.exe (set again on each start, so a moved app stays right) */
    private fun registerWindows() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        val exe = Autostart.exe ?: return
        Thread({
            // a .reg file imported, not reg add: the quotes around the path and "%1" survive that way
            val path = exe.replace("\\", "\\\\")
            val text = """
                |Windows Registry Editor Version 5.00
                |
                |[HKEY_CURRENT_USER\Software\Classes\tubehaus]
                |@="URL:TubeHaus"
                |"URL Protocol"=""
                |
                |[HKEY_CURRENT_USER\Software\Classes\tubehaus\DefaultIcon]
                |@="\"$path\",0"
                |
                |[HKEY_CURRENT_USER\Software\Classes\tubehaus\shell\open\command]
                |@="\"$path\" \"%1\""
                |""".trimMargin().replace("\n", "\r\n")
            val f = java.io.File.createTempFile("tubehaus-link", ".reg")
            try {
                // what regedit writes: UTF-16 little-endian with its mark
                f.writeText("﻿" + text, Charsets.UTF_16LE)
                reg("import", f.absolutePath)
            } finally { f.delete() }
        }, "link-handler").apply { isDaemon = true }.start()
    }

    private fun reg(vararg args: String): Int = runCatching {
        ProcessBuilder(listOf("reg") + args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
    }.getOrDefault(-1)
}
