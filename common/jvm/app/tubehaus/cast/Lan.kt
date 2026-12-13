package app.tubehaus.cast

import app.tubehaus.ui.NearDevice
import app.tubehaus.ui.NearNow
import app.tubehaus.ui.Nearby
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * Nearby devices over the home network: each TubeHaus says hello (who it is, what it plays) by UDP
 * broadcast every few seconds on one port, and listens there for the others' hellos and for the
 * commands sent straight to it. Small JSON messages; nothing leaves the local network.
 */
class Lan(private val awake: (Boolean) -> Unit = {}) : Nearby {
    companion object { const val PORT = 47615 }

    private val list = MutableStateFlow<List<NearDevice>>(emptyList())
    override val devices: StateFlow<List<NearDevice>> get() = list
    private val seen = java.util.concurrent.ConcurrentHashMap<String, NearDevice>()
    /**
     * Devices that hear no broadcasts (an iPhone or iPad: iOS lets an app send and take them only with a permission
     * Apple gives few apps); they say so in their hello ("u") and get ours sent to them straight instead.
     */
    private val direct = java.util.concurrent.ConcurrentHashMap<String, Pair<InetAddress, Int>>()
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var me: Map<String, String> = emptyMap()
    @Volatile private var now: NearNow? = null
    @Volatile private var on = false

    override fun start(id: String, name: String, kind: String, message: (String, String, Map<String, String>) -> Unit) {
        if (on) return
        on = true
        awake(true)
        val s = runCatching {
            DatagramSocket(null as java.net.SocketAddress?).apply { reuseAddress = true; broadcast = true; soTimeout = 1000; bind(InetSocketAddress(PORT)) }
        }.getOrElse { runCatching { DatagramSocket().apply { broadcast = true; soTimeout = 1000 } }.getOrNull() } ?: run { on = false; return }
        sock = s
        me = mapOf("id" to id, "name" to name, "kind" to kind, "port" to "${s.localPort}")
        thread(isDaemon = true, name = "tubehaus-near-in") {
            val buf = ByteArray(4096)
            while (on) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { expire(); continue } catch (_: Exception) { if (!on) break else continue }
                val m = runCatching { parse(String(p.data, 0, p.length, Charsets.UTF_8)) }.getOrNull() ?: continue
                val from = m["id"] ?: continue
                if (from == id) continue
                when (m["t"]) {
                    "hi" -> {
                        val fresh = !seen.containsKey(from)
                        val port = m["port"]?.toIntOrNull() ?: PORT
                        val playing = m["v"]?.takeIf { it.isNotEmpty() }?.let {
                            NearNow(it, m["vt"] ?: "", m["va"] ?: "", m["vp"]?.toLongOrNull() ?: 0, m["vl"]?.toLongOrNull() ?: 0, m["vs"] == "1")
                        }
                        seen[from] = NearDevice(from, m["name"] ?: from, m["kind"] ?: "", p.address.hostAddress ?: "", port, playing, System.currentTimeMillis())
                        if (m["u"] == "1") direct[from] = p.address to port else direct.remove(from)
                        publish()
                        // a newcomer hears from us at once instead of at our next hello
                        if (fresh) hello(p.address, port)
                    }
                    "cmd" -> runCatching { message(from, m["name"] ?: from, m) }
                }
            }
        }
        thread(isDaemon = true, name = "tubehaus-near-out") {
            while (on) {
                for (a in broadcasts()) hello(a, PORT)
                for ((a, port) in direct.values) hello(a, port)
                expire()
                Thread.sleep(3000)
            }
        }
    }

    override fun stop() {
        on = false
        runCatching { sock?.close() }
        sock = null
        seen.clear()
        direct.clear()
        publish()
        awake(false)
    }

    override fun announce(now: NearNow?) { this.now = now }

    override fun send(to: NearDevice, msg: Map<String, String>) {
        val body = me + msg + ("t" to "cmd")
        thread(isDaemon = true) { runCatching { packet(InetAddress.getByName(to.host), to.port, body) } }
    }

    override fun openDoor(token: String, mine: ByteArray, got: (ByteArray?) -> Unit): Int {
        val server = runCatching { java.net.ServerSocket(0).apply { soTimeout = 60_000 } }.getOrNull() ?: return -1
        thread(isDaemon = true, name = "tubehaus-near-sync") {
            var theirs: ByteArray? = null
            try {
                // the first that knows the token; anyone else is turned away
                val deadline = System.currentTimeMillis() + 60_000
                while (theirs == null && System.currentTimeMillis() < deadline) {
                    val c = try { server.accept() } catch (_: Exception) { break }
                    c.use { s ->
                        s.soTimeout = 30_000
                        val inp = java.io.DataInputStream(s.getInputStream().buffered())
                        val out = java.io.DataOutputStream(s.getOutputStream().buffered())
                        if (runCatching { inp.readUTF() }.getOrNull() != token) return@use
                        val b = readBlob(inp) ?: return@use
                        writeBlob(out, mine)
                        theirs = b
                    }
                }
            } finally {
                runCatching { server.close() }
                got(theirs)
            }
        }
        return server.localPort
    }

    override fun knock(host: String, port: Int, token: String, mine: ByteArray): ByteArray? = runCatching {
        java.net.Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 8_000)
            s.soTimeout = 30_000
            val out = java.io.DataOutputStream(s.getOutputStream().buffered())
            out.writeUTF(token)
            writeBlob(out, mine)
            readBlob(java.io.DataInputStream(s.getInputStream().buffered()))
        }
    }.getOrNull()

    /** gzipped, after its length; at most 64 MB */
    private fun writeBlob(out: java.io.DataOutputStream, b: ByteArray) {
        val z = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
        out.writeInt(z.size); out.write(z); out.flush()
    }

    private fun readBlob(inp: java.io.DataInputStream): ByteArray? {
        val n = inp.readInt()
        if (n !in 1..64_000_000) return null
        val z = ByteArray(n).also { inp.readFully(it) }
        return java.util.zip.GZIPInputStream(z.inputStream()).use { it.readBytes() }
    }

    private fun hello(to: InetAddress, port: Int) {
        val n = now
        val body = me + ("t" to "hi") + (if (n == null) emptyMap() else mapOf(
            "v" to n.id, "vt" to n.title.take(140), "va" to n.author.take(60), "vp" to "${n.posMs}", "vl" to "${n.lenMs}", "vs" to if (n.playing) "1" else "0",
        ))
        runCatching { packet(to, port, body) }
    }

    private fun packet(to: InetAddress, port: Int, body: Map<String, String>) {
        val s = sock ?: return
        val bytes = JsonObject(body.mapValues { JsonPrimitive(it.value) }).toString().toByteArray(Charsets.UTF_8)
        s.send(DatagramPacket(bytes, bytes.size, to, port))
    }

    private fun parse(text: String): Map<String, String> =
        Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull ?: "" }

    private fun expire() {
        val old = System.currentTimeMillis() - 10_000
        if (seen.values.removeIf { it.seenAt < old }) publish()
        direct.keys.retainAll(seen.keys)
    }

    private fun publish() { list.value = seen.values.sortedBy { it.name } }

    /** every IPv4 network's broadcast address, and the general one */
    private fun broadcasts(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (a in nif.interfaceAddresses) if (a.address is Inet4Address) a.broadcast?.let { out += it }
            }
        }
        out += InetAddress.getByName("255.255.255.255")
        return out.toList()
    }
}
