package app.tubehaus.desktop

import java.net.URI
import java.util.concurrent.CompletableFuture

/**
 * Linux: links and folders open through xdg-open. Java's Desktop.browse only works there when GTK 3 and gvfs are
 * installed (GIO has to list the http scheme), so on KDE and most other desktops without gvfs, and in the Flatpak,
 * a link did nothing. xdg-open picks the desktop's own opener (kde-open, gio, exo-open, xdg-desktop-portal in a
 * Flatpak, snapd in a Snap), so it goes first and Desktop is only the fallback when xdg-open can't open it.
 */
object LinuxOpen {
    /** an http(s) link that is safe to give to another program, else null (file:, javascript:, tubehaus:, -x...) */
    fun webLink(url: String): String? {
        val u = runCatching { URI(url) }.getOrNull() ?: return null
        if (u.scheme?.lowercase() !in setOf("http", "https")) return null
        // URI.host is null for hosts it can't parse as server-based (bücher.de, a_b.com), so the host comes from URL,
        // which splits any authority: https://:443 or http://user@:80 have none
        return url.takeIf { runCatching { u.toURL().host }.getOrNull().orEmpty().isNotEmpty() }
    }

    /** the command that opens [arg]: xdg-open with it as the only argument, no shell in between */
    fun command(arg: String) = listOf("xdg-open", arg)

    /**
     * opens [arg] (a link from [webLink] or an absolute path) without waiting. [fallback] runs when xdg-open can't be
     * started or exits with an error, e.g. no handler on a bare window manager. [start] gives xdg-open's exit code.
     */
    fun open(arg: String, start: (List<String>) -> CompletableFuture<Int> = ::launch, fallback: () -> Unit) {
        if (arg.isEmpty() || arg.startsWith("-")) return // never an option
        val exit = runCatching { start(command(arg)) }.getOrNull() ?: return fallback()
        exit.thenAccept { if (it != 0) fallback() }
    }

    // nothing is read back, so a full pipe can't block it; Java reaps the process when it ends
    private fun launch(cmd: List<String>): CompletableFuture<Int> {
        val p = ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        p.outputStream.close()
        return p.onExit().thenApply { it.exitValue() }
    }
}
