package app.tubehaus.desktop

import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * One TubeHaus at a time: opening it again (the shortcut, Start with Windows' copy while one waits in the tray)
 * brings the window that is already open to the front instead of starting a second app with its own player.
 * The first one holds a lock on `instance.lock` in the data folder and listens on a local port written next to it;
 * a later one finds the lock taken, tells that port to show the window and ends.
 */
object SingleInstance {
    /** counts the times another start asked for the window: Main.kt shows it on each change */
    val wakes = MutableStateFlow(0)
    private var lock: FileLock? = null
    private var server: ServerSocket? = null

    /** on the way out, the files written: from now on a TubeHaus opened again starts as the only one */
    fun release() {
        runCatching { server?.close() }
        runCatching { lock?.release(); lock?.channel()?.close() }
        server = null
        lock = null
    }

    /** true: this is the only TubeHaus, go on; false: another one was told to come forward, end this one */
    fun claim(dir: File): Boolean {
        dir.mkdirs()
        val portFile = File(dir, "instance.port")
        val got = runCatching { RandomAccessFile(File(dir, "instance.lock"), "rw").channel.tryLock() }.getOrNull()
        if (got == null) {
            // another TubeHaus has it: ask it to show itself. If it doesn't answer (stuck, or quitting), start anyway
            val asked = runCatching {
                Socket(InetAddress.getLoopbackAddress(), portFile.readText().trim().toInt()).use { s ->
                    s.soTimeout = 2_000
                    // a link it was started with (tubehaus://, #187) opens in the one already open
                    val link = LinkHandler.link.value
                    s.getOutputStream().write((if (link != null) "open $link\n" else "show\n").toByteArray())
                    s.getInputStream().read() >= 0
                }
            }.getOrDefault(false)
            return !asked
        }
        lock = got
        runCatching {
            val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
            this.server = server
            portFile.writeText(server.localPort.toString())
            Thread({
                // until release() closes it
                while (!server.isClosed) runCatching {
                    server.accept().use { c ->
                        c.soTimeout = 2_000
                        val line = c.getInputStream().bufferedReader().readLine() ?: ""
                        if (line == "show" || line.startsWith("open ")) {
                            if (line.startsWith("open ")) LinkHandler.clean(line.substring(5))?.let { LinkHandler.link.value = it }
                            wakes.value++
                            c.getOutputStream().write('k'.code)
                        }
                    }
                }
            }, "single-instance").apply { isDaemon = true }.start()
        }
        return true
    }
}
