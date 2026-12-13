package app.tubehaus.ios

import app.tubehaus.ui.NearDevice
import app.tubehaus.ui.NearNow
import app.tubehaus.ui.Nearby
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import okio.GzipSink
import okio.GzipSource
import okio.buffer
import okio.use
import platform.Foundation.NSDate
import platform.Foundation.NSLock
import platform.Foundation.timeIntervalSince1970
import platform.posix.AF_INET
import platform.posix.POLLIN
import platform.posix.SOCK_DGRAM
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.SO_REUSEPORT
import platform.posix.SO_SNDTIMEO
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.posix.getsockname
import platform.darwin.ifaddrs
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.recvfrom
import platform.posix.send
import platform.posix.sendto
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval

/**
 * Nearby devices on an iPhone or iPad, speaking the same small JSON hellos on the same port as Android and the
 * desktop (cast/Lan.kt), so each sees the others, can hand a video over and sync the library.
 *
 * iOS lets an app send or take broadcasts only with a permission Apple hands to few apps; a sideloaded one never
 * has it. Plain messages to one address need only the "Local Network" question iOS asks once. So this device says
 * hello to every address of its Wi-Fi network one by one (a home network is a few hundred at most), says in it that
 * it hears no broadcasts ("u"), and the others answer it straight (Lan.kt keeps those in its "direct" list).
 */
@OptIn(ExperimentalForeignApi::class)
internal class NearIos : Nearby {
    companion object {
        const val PORT = 47615
        /** a hello to the whole network every this many beats (of 3 s); the known devices get one every beat */
        private const val SWEEP_EVERY = 2
        /** the most addresses one sweep tries: a /22 */
        private const val SWEEP_MAX = 1022
    }

    private val list = kotlinx.coroutines.flow.MutableStateFlow<List<NearDevice>>(emptyList())
    override val devices: kotlinx.coroutines.flow.StateFlow<List<NearDevice>> get() = list
    private val lock = NSLock()
    private val seen = HashMap<String, NearDevice>()
    private var fd = -1
    private var me: Map<String, String> = emptyMap()
    private var now: NearNow? = null
    private var scope: CoroutineScope? = null

    override fun start(id: String, name: String, kind: String, message: (String, String, Map<String, String>) -> Unit) {
        if (scope != null) return
        val s = udpSocket() ?: return
        fd = s
        me = mapOf("id" to id, "name" to name, "kind" to kind, "port" to "$PORT", "u" to "1")
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = sc
        sc.launch {
            val buf = ByteArray(4096)
            while (isActive) {
                val got = receive(s, buf)
                if (got == null) { if (fd != s) return@launch; expire(); continue }
                val (text, host) = got
                val m = runCatching { parse(text) }.getOrNull() ?: continue
                val from = m["id"] ?: continue
                if (from == id) continue
                when (m["t"]) {
                    "hi" -> {
                        val port = m["port"]?.toIntOrNull() ?: PORT
                        val playing = m["v"]?.takeIf { it.isNotEmpty() }?.let {
                            NearNow(it, m["vt"] ?: "", m["va"] ?: "", m["vp"]?.toLongOrNull() ?: 0, m["vl"]?.toLongOrNull() ?: 0, m["vs"] == "1")
                        }
                        val fresh = locked { val f = !seen.containsKey(from); seen[from] = NearDevice(from, m["name"] ?: from, m["kind"] ?: "", host, port, playing, nowMs()); f }
                        publish()
                        if (fresh) hello(host, port)
                    }
                    "cmd" -> runCatching { message(from, m["name"] ?: from, m) }
                }
            }
        }
        sc.launch {
            var beat = 0
            while (isActive) {
                val known = locked { seen.values.map { it.host to it.port } }
                for ((h, p) in known) hello(h, p)
                if (beat % SWEEP_EVERY == 0) {
                    val mine = ownAddresses()
                    for (h in sweep(mine)) if (h !in mine) { hello(h, PORT); if (!isActive) break }
                }
                beat++
                expire()
                delay(3000)
            }
        }
    }

    override fun stop() {
        scope?.cancel()
        scope = null
        val s = fd
        fd = -1
        if (s >= 0) close(s)
        locked { seen.clear() }
        publish()
    }

    override fun announce(now: NearNow?) { this.now = now }

    override fun send(to: NearDevice, msg: Map<String, String>) {
        val body = me + msg + ("t" to "cmd")
        CoroutineScope(Dispatchers.IO).launch { packet(to.host, to.port, body) }
    }

    // ------------------------------------------------------------------ library sync (same framing as Lan.kt)

    override fun openDoor(token: String, mine: ByteArray, got: (ByteArray?) -> Unit): Int {
        val server = socket(AF_INET, SOCK_STREAM, 0)
        if (server < 0) return -1
        val port = memScoped {
            noSigPipe(server)
            val a = alloc<sockaddr_in>()
            fill(a, 0u, 0)
            if (bind(server, a.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0 || listen(server, 4) != 0) { close(server); return -1 }
            val len = alloc<socklen_tVar>().also { it.value = sizeOf<sockaddr_in>().convert() }
            getsockname(server, a.ptr.reinterpret(), len.ptr)
            swap16(a.sin_port.toInt())
        }
        CoroutineScope(Dispatchers.IO).launch {
            var theirs: ByteArray? = null
            try {
                val deadline = nowMs() + 60_000
                while (theirs == null) {
                    val left = deadline - nowMs()
                    if (left <= 0) break
                    val ready = memScoped {
                        val p = alloc<pollfd>()
                        p.fd = server; p.events = POLLIN.convert(); p.revents = 0
                        poll(p.ptr, 1u, left.toInt())
                    }
                    if (ready <= 0) break
                    val c = accept(server, null, null)
                    if (c < 0) continue
                    try {
                        timeouts(c, 30)
                        noSigPipe(c)
                        // the first that knows the token; anyone else is turned away
                        if (readUtf(c) != token) continue
                        val b = readBlob(c) ?: continue
                        if (!writeBlob(c, mine)) continue
                        theirs = b
                    } finally { close(c) }
                }
            } finally {
                close(server)
                got(theirs)
            }
        }
        return port
    }

    override fun knock(host: String, port: Int, token: String, mine: ByteArray): ByteArray? {
        val c = socket(AF_INET, SOCK_STREAM, 0)
        if (c < 0) return null
        try {
            noSigPipe(c)
            timeouts(c, 30)
            val ok = memScoped {
                val a = alloc<sockaddr_in>()
                fill(a, ipToAddr(host) ?: return null, port)
                connect(c, a.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0
            }
            if (!ok) return null
            if (!writeUtf(c, token) || !writeBlob(c, mine)) return null
            return readBlob(c)
        } finally { close(c) }
    }

    /** Java's DataOutputStream.writeUTF for a plain ASCII token: two bytes of length, then the bytes */
    private fun writeUtf(c: Int, s: String): Boolean {
        val b = s.encodeToByteArray()
        return sendAll(c, byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b)
    }

    private fun readUtf(c: Int): String? {
        val h = readFully(c, 2) ?: return null
        val n = ((h[0].toInt() and 255) shl 8) or (h[1].toInt() and 255)
        return readFully(c, n)?.decodeToString()
    }

    /** gzipped, after its length (four bytes, big-endian); at most 64 MB */
    private fun writeBlob(c: Int, b: ByteArray): Boolean {
        val z = Buffer()
        GzipSink(z).buffer().use { it.write(b) }
        val bytes = z.readByteArray()
        val n = bytes.size
        return sendAll(c, byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + bytes)
    }

    private fun readBlob(c: Int): ByteArray? {
        val h = readFully(c, 4) ?: return null
        val n = ((h[0].toInt() and 255) shl 24) or ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
        if (n !in 1..64_000_000) return null
        val z = readFully(c, n) ?: return null
        return runCatching { GzipSource(Buffer().write(z)).buffer().use { it.readByteArray() } }.getOrNull()
    }

    private fun sendAll(c: Int, b: ByteArray): Boolean {
        var off = 0
        b.usePinned { pin ->
            while (off < b.size) {
                val n = send(c, pin.addressOf(off), (b.size - off).convert(), 0)
                if (n <= 0) return false
                off += n.toInt()
            }
        }
        return true
    }

    private fun readFully(c: Int, size: Int): ByteArray? {
        val out = ByteArray(size)
        var off = 0
        out.usePinned { pin ->
            while (off < size) {
                val n = recv(c, pin.addressOf(off), (size - off).convert(), 0)
                if (n <= 0) return null
                off += n.toInt()
            }
        }
        return out
    }

    // ------------------------------------------------------------------ UDP

    private fun udpSocket(): Int? {
        val s = socket(AF_INET, SOCK_DGRAM, 0)
        if (s < 0) return null
        val ok = memScoped {
            val one = alloc<IntVar>().also { it.value = 1 }
            setsockopt(s, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<IntVar>().convert())
            setsockopt(s, SOL_SOCKET, SO_REUSEPORT, one.ptr, sizeOf<IntVar>().convert())
            val tv = alloc<timeval>().also { it.tv_sec = 1; it.tv_usec = 0 }
            setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())
            val a = alloc<sockaddr_in>()
            fill(a, 0u, PORT)
            bind(s, a.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0
        }
        if (!ok) { close(s); return null }
        return s
    }

    /** one message and who sent it; null when a second went by with none (or the socket closed) */
    private fun receive(s: Int, buf: ByteArray): Pair<String, String>? = memScoped {
        val from = alloc<sockaddr_in>()
        val len = alloc<socklen_tVar>().also { it.value = sizeOf<sockaddr_in>().convert() }
        val n = buf.usePinned { recvfrom(s, it.addressOf(0), buf.size.convert(), 0, from.ptr.reinterpret(), len.ptr) }
        if (n <= 0) return null
        buf.decodeToString(0, n.toInt()) to addrToIp(from.sin_addr.s_addr)
    }

    private fun hello(host: String, port: Int) {
        val n = now
        val body = me + ("t" to "hi") + (if (n == null) emptyMap() else mapOf(
            "v" to n.id, "vt" to n.title.take(140), "va" to n.author.take(60), "vp" to "${n.posMs}", "vl" to "${n.lenMs}", "vs" to if (n.playing) "1" else "0",
        ))
        packet(host, port, body)
    }

    private fun packet(host: String, port: Int, body: Map<String, String>) {
        val s = fd
        if (s < 0) return
        val to = ipToAddr(host) ?: return
        val bytes = JsonObject(body.mapValues { JsonPrimitive(it.value) }).toString().encodeToByteArray()
        memScoped {
            val a = alloc<sockaddr_in>()
            fill(a, to, port)
            bytes.usePinned { sendto(s, it.addressOf(0), bytes.size.convert(), 0, a.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) }
        }
    }

    private fun parse(text: String): Map<String, String> =
        Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull ?: "" }

    private fun expire() {
        val old = nowMs() - 10_000
        val gone = locked { val before = seen.size; seen.values.removeAll { it.seenAt < old }; seen.size != before }
        if (gone) publish()
    }

    private fun publish() { list.value = locked { seen.values.sortedBy { it.name } } }

    // ------------------------------------------------------------------ addresses

    /** this device's own addresses on Wi-Fi or Ethernet (en*), with their netmasks */
    private fun ownNets(): List<Pair<UInt, UInt>> {
        val out = ArrayList<Pair<UInt, UInt>>()
        memScoped {
            val head = alloc<CPointerVar<ifaddrs>>()
            if (getifaddrs(head.ptr) != 0) return out
            var p: CPointer<ifaddrs>? = head.value
            while (p != null) {
                val i = p.pointed
                val name = i.ifa_name?.toKString() ?: ""
                val a = i.ifa_addr
                val m = i.ifa_netmask
                if (name.startsWith("en") && a != null && m != null && a.pointed.sa_family.toInt() == AF_INET) {
                    out += a.reinterpret<sockaddr_in>().pointed.sin_addr.s_addr to m.reinterpret<sockaddr_in>().pointed.sin_addr.s_addr
                }
                p = i.ifa_next
            }
            freeifaddrs(head.value)
        }
        return out
    }

    private fun ownAddresses(): Set<String> = ownNets().map { addrToIp(it.first) }.toSet()

    /** every other address of this device's networks (a /24 at least, a /22 at most around this device) */
    private fun sweep(mine: Set<String>): List<String> {
        val out = LinkedHashSet<String>()
        for ((addr, mask) in ownNets()) {
            val ip = hostOrder(addr)
            var m = hostOrder(mask)
            val bits = m.countOneBits()
            if (bits < 22) m = (0xFFFFFFFFu shl (32 - 22))
            if (bits > 30) continue
            val net = ip and m
            val size = (m.inv()).toLong()
            for (k in 1 until size) {
                if (out.size >= SWEEP_MAX) break
                out += hostToIp(net + k.toUInt())
            }
        }
        return out.filter { it !in mine }
    }

    // network order (as in sockaddr_in) is the bytes a.b.c.d in memory: on the little-endian ARM of every iPhone, a is the low byte
    private fun addrToIp(s: UInt) = "${s and 255u}.${(s shr 8) and 255u}.${(s shr 16) and 255u}.${(s shr 24) and 255u}"

    private fun ipToAddr(ip: String): UInt? {
        val p = ip.split('.').mapNotNull { it.toUIntOrNull() }
        if (p.size != 4 || p.any { it > 255u }) return null
        return p[0] or (p[1] shl 8) or (p[2] shl 16) or (p[3] shl 24)
    }

    private fun hostOrder(s: UInt): UInt = ((s and 255u) shl 24) or (((s shr 8) and 255u) shl 16) or (((s shr 16) and 255u) shl 8) or ((s shr 24) and 255u)
    private fun hostToIp(h: UInt) = "${(h shr 24) and 255u}.${(h shr 16) and 255u}.${(h shr 8) and 255u}.${h and 255u}"

    private fun swap16(p: Int) = ((p and 255) shl 8) or ((p shr 8) and 255)

    private fun fill(a: sockaddr_in, addr: UInt, port: Int) {
        a.sin_len = sizeOf<sockaddr_in>().convert()
        a.sin_family = AF_INET.convert()
        a.sin_port = swap16(port).convert()
        a.sin_addr.s_addr = addr
    }

    private fun noSigPipe(s: Int) = memScoped {
        val one = alloc<IntVar>().also { it.value = 1 }
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
    }

    private fun timeouts(s: Int, sec: Int) = memScoped {
        val tv = alloc<timeval>().also { it.tv_sec = sec.convert(); it.tv_usec = 0 }
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())
        setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, tv.ptr, sizeOf<timeval>().convert())
    }

    private inline fun <T> locked(f: () -> T): T { lock.lock(); try { return f() } finally { lock.unlock() } }

    private fun nowMs() = (NSDate().timeIntervalSince1970 * 1000).toLong()
}
