package app.tubehaus.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors

/**
 * Keeps the screen on (and the computer awake) while a video plays (#137). The picture is drawn by libmpv into
 * the app's own window, so mpv's own "stop-screensaver" does nothing here: the app asks the system itself.
 *  - Linux: an inhibitor on the session bus (GNOME's session manager, else org.freedesktop.ScreenSaver: KDE,
 *    Cinnamon, ..., else xfce4-screensaver's own). It holds as long as its connection stays open; closing the connection lifts it.
 *  - Windows: SetThreadExecutionState on a thread of its own (the state belongs to the thread that set it).
 *  - macOS: caffeinate, for as long as it runs.
 */
object StayAwake {
    private val os = System.getProperty("os.name").lowercase()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "stay-awake").apply { isDaemon = true } }
    private val playing = mutableSetOf<Any>()     // the players playing now (each window has its own)
    private var want = false
    private var on = false
    private var bus: SocketChannel? = null
    private var caffeinate: Process? = null

    /** called with every player state ([player] says which); only a change does anything */
    @Synchronized
    fun set(player: Any, isPlaying: Boolean) {
        if (isPlaying) playing.add(player) else playing.remove(player)
        val w = playing.isNotEmpty()
        if (w == want) return
        want = w
        worker.execute { apply(w) }
    }

    private fun apply(v: Boolean) {
        if (v == on) return
        on = v
        runCatching {
            when {
                os.contains("win") -> win(v)
                os.contains("mac") -> mac(v)
                else -> linux(v)
            }
        }.onFailure { System.err.println("[awake] ${if (v) "inhibit" else "release"} failed: $it") }
    }

    // ---- Windows
    private interface Kernel32 : Library { fun SetThreadExecutionState(flags: Int): Int }
    private val kernel32 by lazy { runCatching { Native.load("kernel32", Kernel32::class.java) }.getOrNull() }
    private const val ES_CONTINUOUS = 0x80000000.toInt()
    private const val ES_SYSTEM_REQUIRED = 0x00000001
    private const val ES_DISPLAY_REQUIRED = 0x00000002

    private fun win(v: Boolean) {
        kernel32?.SetThreadExecutionState(if (v) ES_CONTINUOUS or ES_SYSTEM_REQUIRED or ES_DISPLAY_REQUIRED else ES_CONTINUOUS)
    }

    // ---- macOS
    private fun mac(v: Boolean) {
        caffeinate?.destroy()
        caffeinate = if (v) ProcessBuilder("caffeinate", "-d", "-i", "-w", ProcessHandle.current().pid().toString()).start() else null
    }

    // ---- Linux
    private fun linux(v: Boolean) {
        bus?.let { runCatching { it.close() } }
        bus = null
        if (!v) return
        val c = DBus.session() ?: return
        val ok = runCatching {
            // GNOME: inhibit idle (8: the screen blanking and locking) and suspend (4)
            DBus.call(c, "org.gnome.SessionManager", "/org/gnome/SessionManager", "org.gnome.SessionManager", "Inhibit",
                "susu", listOf("TubeHaus", 0, "Playing a video", 8 or 4))
        }.getOrNull() ?: runCatching {
            DBus.call(c, "org.freedesktop.ScreenSaver", "/org/freedesktop/ScreenSaver", "org.freedesktop.ScreenSaver", "Inhibit",
                "ss", listOf("TubeHaus", "Playing a video"))
        }.getOrNull() ?: runCatching {
            // xfce4-screensaver answers under its own name only (#791)
            DBus.call(c, "org.xfce.ScreenSaver", "/org/xfce/ScreenSaver", "org.xfce.ScreenSaver", "Inhibit",
                "ss", listOf("TubeHaus", "Playing a video"))
        }.getOrNull()
        if (ok == null) { runCatching { c.close() }; System.err.println("[awake] no screensaver inhibitor on the session bus"); return }
        bus = c
    }
}

/** just enough of D-Bus (the session bus, method calls with string and uint32 arguments) for [StayAwake] */
internal object DBus {
    private var serial = 0

    fun session(): SocketChannel? {
        val addr = System.getenv("DBUS_SESSION_BUS_ADDRESS")
            ?: "unix:path=/run/user/${uid() ?: return null}/bus"
        // unix:path=/run/user/1000/bus (abstract sockets, which Java can't open, are rare on today's desktops)
        val path = addr.split(";").firstNotNullOfOrNull { a ->
            if (!a.startsWith("unix:")) null
            else a.removePrefix("unix:").split(",").firstOrNull { it.startsWith("path=") }?.removePrefix("path=")
        } ?: return null
        if (!File(path).exists()) return null
        val c = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            c.connect(UnixDomainSocketAddress.of(path))
            val hexUid = (uid() ?: return null.also { c.close() }).toString().toByteArray().joinToString("") { "%02x".format(it) }
            write(c, byteArrayOf(0) + "AUTH EXTERNAL $hexUid\r\n".toByteArray())
            if (!readLine(c).startsWith("OK")) { c.close(); return null }
            write(c, "BEGIN\r\n".toByteArray())
            call(c, "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", "", emptyList())
            return c
        } catch (e: Exception) {
            runCatching { c.close() }
            throw e
        }
    }

    private fun uid(): Long? = runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("Uid:") }.split(Regex("\\s+"))[1].toLong()
    }.getOrNull()

    /** one method call; the reply's body, or an exception when it is an error */
    fun call(c: SocketChannel, dest: String, path: String, iface: String, member: String, sig: String, args: List<Any>): ByteArray {
        val s = ++serial
        val body = Out()
        sig.forEachIndexed { i, t ->
            when (t) {
                's' -> body.str(args[i] as String)
                'u' -> body.u32((args[i] as Number).toLong())
                else -> error("type $t")
            }
        }
        val h = Out()
        h.bytes(byteArrayOf('l'.code.toByte(), 1, 0, 1))
        h.u32(body.size.toLong()); h.u32(s.toLong())
        val fields = Out(h.size + 4)        // the header fields' array, after its length
        fun field(code: Int, type: Char, v: String) {
            fields.align(8); fields.bytes(byteArrayOf(code.toByte())); fields.sig(type.toString())
            if (type == 'g') fields.sig(v) else fields.str(v)
        }
        field(1, 'o', path); field(2, 's', iface); field(3, 's', member); field(6, 's', dest)
        if (sig.isNotEmpty()) field(8, 'g', sig)
        h.u32(fields.size.toLong()); h.bytes(fields.toByteArray())
        h.align(8)
        write(c, h.toByteArray() + body.toByteArray())
        while (true) {
            val (type, replyTo, b) = readMessage(c)
            if (replyTo != s) continue          // a signal (NameAcquired), or something else
            if (type == 3) error("$member: D-Bus error")
            return b
        }
    }

    private fun readMessage(c: SocketChannel): Triple<Int, Int, ByteArray> {
        val fixed = read(c, 16)
        val bb = ByteBuffer.wrap(fixed).order(if (fixed[0] == 'B'.code.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        val type = fixed[1].toInt()
        val bodyLen = bb.getInt(4)
        val fieldsLen = bb.getInt(12)
        val fields = read(c, fieldsLen + (8 - (16 + fieldsLen) % 8) % 8)
        val fb = ByteBuffer.wrap(fields).order(bb.order())
        var replyTo = -1
        var i = 0              // the array starts at 16 in the message, a multiple of 8: offsets in it align the same way
        while (i < fieldsLen) {
            i = (i + 7) / 8 * 8
            val code = fields[i].toInt(); i++
            val sl = fields[i].toInt(); val t = fields[i + 1].toInt().toChar(); i += sl + 2
            when (t) {
                'u', 'i' -> { i = (i + 3) / 4 * 4; if (code == 5) replyTo = fb.getInt(i); i += 4 }
                's', 'o' -> { i = (i + 3) / 4 * 4; val l = fb.getInt(i); i += 4 + l + 1 }
                'g' -> { val l = fields[i].toInt() and 0xff; i += 1 + l + 1 }
                else -> return Triple(type, replyTo, read(c, bodyLen))      // nothing else in a header we need
            }
        }
        return Triple(type, replyTo, read(c, bodyLen))
    }

    private fun write(c: SocketChannel, b: ByteArray) {
        val buf = ByteBuffer.wrap(b)
        while (buf.hasRemaining()) c.write(buf)
    }

    private fun read(c: SocketChannel, n: Int): ByteArray {
        val buf = ByteBuffer.allocate(n)
        while (buf.hasRemaining()) if (c.read(buf) < 0) error("D-Bus connection closed")
        return buf.array()
    }

    private fun readLine(c: SocketChannel): String {
        val o = ByteArrayOutputStream()
        val one = ByteBuffer.allocate(1)
        while (true) {
            one.clear()
            if (c.read(one) < 0) break
            val b = one.get(0)
            if (b == '\n'.code.toByte()) break
            if (b != '\r'.code.toByte()) o.write(b.toInt())
        }
        return o.toString(Charsets.UTF_8)
    }

    /** little-endian marshalling; [base] is where this part sits in the message, for alignment */
    private class Out(val base: Int = 0) {
        private val o = ByteArrayOutputStream()
        val size get() = o.size()
        fun toByteArray(): ByteArray = o.toByteArray()
        fun align(n: Int) { while ((base + o.size()) % n != 0) o.write(0) }
        fun bytes(b: ByteArray) = o.write(b)
        fun u32(v: Long) { align(4); for (k in 0 until 4) o.write(((v shr (8 * k)) and 0xff).toInt()) }
        fun str(v: String) { val b = v.toByteArray(); u32(b.size.toLong()); o.write(b); o.write(0) }
        fun sig(v: String) { val b = v.toByteArray(); o.write(b.size); o.write(b); o.write(0) }
    }
}
