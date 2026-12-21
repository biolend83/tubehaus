package app.tubehaus.data

import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn
import app.tubehaus.rec.Profiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** "Don't recommend this channel" kept with the server's per-account list (#622), as the web keeps it */
class BlockedSyncTest {
    /** the server's export and POST /yt/block, with its list in [blocked]; an older server has none ([hasList] false) */
    private class Server : AutoCloseable {
        val blocked = LinkedHashMap<String, String>()
        @Volatile var hasList = true
        /** the account's subscriptions in the export (none: as on a server set up again) */
        @Volatile var subs = "{}"
        /** what happens on this device while its library goes up (POST /yt/import) */
        @Volatile var onImport: () -> Unit = {}
        val posts = CopyOnWriteArrayList<JsonObject>()
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url get() = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching { socket.accept().use { s ->
                    val inp = s.getInputStream().buffered()
                    val (method, path) = line(inp).split(' ').let { it[0] to it[1].substringBefore('?') }
                    val h = generateSequence { line(inp).takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val body = String(inp.readNBytes(h["content-length"]?.toInt() ?: 0))
                    val (code, text) = when ("$method $path") {
                        "GET /api/p/yt/export" -> 200 to export()
                        "POST /api/p/yt/import" -> { onImport(); 200 to """{"ok": true}""" }
                        "POST /api/p/yt/block" -> if (!hasList) 404 to "{}" else {
                            val b = storeJson.parseToJsonElement(body) as JsonObject
                            posts += b
                            val id = b["id"]!!.jsonPrimitive.content
                            synchronized(blocked) {
                                if (b["on"]!!.jsonPrimitive.boolean) blocked[id] = b["name"]!!.jsonPrimitive.content else blocked.remove(id)
                            }
                            200 to """{"ok": true}"""
                        }
                        else -> 404 to "{}"
                    }
                    val bytes = text.toByteArray()
                    s.getOutputStream().apply {
                        write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                } }
            }
        }

        private fun export(): String {
            val list = synchronized(blocked) { JsonObject(blocked.mapValues { JsonPrimitive(it.value) }) }
            return """{"format": "tubehaus-backup", "version": 1, "exported": 1796584515, "subs": $subs, "hist": [], "pos": {}, "wl": [],
                "likes": [], "dislikes": [], "playlists": {}, "groups": []""" + (if (hasList) """, "blocked": $list""" else "") + """, "shorts": {}}"""
        }

        private fun line(inp: InputStream): String {
            val b = ByteArrayOutputStream()
            while (true) { val c = inp.read(); if (c == -1 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
            return b.toString("UTF-8")
        }

        override fun close() { socket.close() }
    }

    private val ca = "UC" + "a".repeat(22)
    private val cb = "UC" + "b".repeat(22)
    private val cc = "UC" + "c".repeat(22)

    private fun env(block: suspend (Server, Store, ServerSync) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("tubehaus-blocked-sync").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val srv = Server()
        try {
            val store = Store(dir.toOkioPath())
            store.settings.update { it.copy(server = srv.url, serverToken = "tok-123") }
            block(srv, store, ServerSync(store, scope))
        } finally {
            scope.cancel()
            srv.close()
            ServerVideo.set("", "", "", "")
            Net.setCustomCerts(emptyList(), "")
            dir.deleteRecursively()
        }
    }

    private fun blockOps(store: Store) = store.queue.value.filter { it.path == "/yt/block" }
    private fun bodies(store: Store) = blockOps(store).map { o -> Triple(o.body["id"]!!.jsonPrimitive.content, o.body["name"]!!.jsonPrimitive.content, o.body["on"]!!.jsonPrimitive.boolean) }

    @Test
    fun pullTakesTheServersList() = env { srv, store, sync ->
        // this device's list went up before: from now on the server's wins
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        store.taste.update { it.copy(hiddenChannels = listOf(ca, cb), ch = mapOf(ca to -10.0, cb to -10.0)) }
        srv.blocked += mapOf(cb to "Bee", cc to "Sea")
        sync.sync()
        // a shown again on another device (and its score with it, as "Show again" does); c hidden there
        assertEquals(listOf(cb, cc), store.taste.value.hiddenChannels)
        assertEquals(mapOf(cb to -10.0), store.taste.value.ch)
        assertEquals("Sea", store.taste.value.names[cc])
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun anOlderServerLeavesTheListHereAlone() = env { srv, store, sync ->
        srv.hasList = false
        store.taste.update { it.copy(hiddenChannels = listOf(ca, cb)) }
        sync.sync()
        assertEquals(listOf(ca, cb), store.taste.value.hiddenChannels)
        assertTrue(store.queue.value.isEmpty())
        // nothing went up: a server updated later still gets this device's list
        assertEquals("", store.settings.value.blockedSentTo)
    }

    @Test
    fun theListHereGoesUpOncePerServer() = env { srv, store, sync ->
        store.taste.update { it.copy(hiddenChannels = listOf(ca, cb), names = mapOf(ca to "Ay")) }
        srv.blocked[cc] = "Sea"
        sync.sync()
        assertEquals(listOf(Triple(ca, "Ay", true), Triple(cb, cb, true)), bodies(store))
        assertEquals(listOf(ca, cb, cc), store.taste.value.hiddenChannels)
        assertEquals(srv.url, store.settings.value.blockedSentTo)
        // sent, then read again: nothing more goes up, now or later
        sync.sync()
        sync.sync()
        assertEquals(2, srv.posts.size)
        assertTrue(store.queue.value.isEmpty())
        assertEquals(setOf(ca, cb, cc), srv.blocked.keys)
        assertEquals(listOf(ca, cb, cc), store.taste.value.hiddenChannels)
    }

    @Test
    fun aServerWithNoneAtAllGetsTheListAgain() = env { srv, store, sync ->
        // (no list and no library either: set up again, which must not empty the list here, #311)
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        store.taste.update { it.copy(hiddenChannels = listOf(ca)) }
        sync.sync()
        assertEquals(listOf(Triple(ca, ca, true)), bodies(store))
        assertEquals(listOf(ca), store.taste.value.hiddenChannels)
    }

    @Test
    fun theLastOneShownAgainElsewhereStaysShown() = env { srv, store, sync ->
        // the account's library is there, only its list is empty: "Show again" on another device
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        srv.subs = """{"$cc": {"name": "Sea"}}"""
        store.taste.update { it.copy(hiddenChannels = listOf(ca), ch = mapOf(ca to -10.0)) }
        sync.sync()
        assertTrue(store.queue.value.isEmpty())
        assertTrue(store.taste.value.hiddenChannels.isEmpty())
        assertTrue(store.taste.value.ch.isEmpty())
        sync.sync()
        assertTrue(srv.blocked.isEmpty())
        assertTrue(store.taste.value.hiddenChannels.isEmpty())
    }

    @Test
    fun aChannelHiddenWhileTheLibraryGoesUpStays() = env { srv, store, sync ->
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        srv.blocked[cb] = "Bee"
        // subscriptions only here: they go up during the pull, and the person hides a channel meanwhile
        store.lib.update { it.copy(subs = mapOf(cc to Sub("Sea"))) }
        srv.onImport = { Learn.notInterested(store, Video("vvvvvvvvvvv", "A video", "Ay Channel", ca, 600), channel = true) }
        sync.sync()
        srv.onImport = {}
        assertEquals(-10.0, store.taste.value.ch[ca]!!, 0.0)
        assertTrue(ca in store.taste.value.hiddenChannels)
        // the next sync sends it, then takes the server's list
        sync.sync()
        assertEquals(setOf(cb, ca), srv.blocked.keys)
        assertEquals(setOf(ca, cb), store.taste.value.hiddenChannels.toSet())
        assertEquals(-10.0, store.taste.value.ch[ca]!!, 0.0)
    }

    @Test
    fun aChannelHiddenElsewhereKeepsItsNameWithTheAccountsTaste() {
        // the account's scores name only the channels they score; the list of hidden ones still needs this one's
        val t = Taste(hiddenChannels = listOf(ca), names = mapOf(ca to "Ay", cb to "Bee"))
        val sh = storeJson.parseToJsonElement("""{"ch": {"$cc": 2}, "names": {"$cc": "Sea"}, "decayed": 42}""") as JsonObject
        assertEquals(mapOf(ca to "Ay", cc to "Sea"), RecSync.takeOver(t, sh, 42).names)
    }

    @Test
    fun aChannelHiddenElsewhereKeepsItsNameWhenTheSyncEnds() = env { _, store, _ ->
        store.ownTaste.update { Taste(names = mapOf(cc to "Sea")) }
        store.taste.update { Taste(hiddenChannels = listOf(ca), names = mapOf(ca to "Ay", cb to "Bee")) }
        RecSync.restore(store)
        assertEquals(mapOf(cc to "Sea", ca to "Ay"), store.taste.value.names)
    }

    @Test
    fun hidingAndUndoQueueOneChangeForTheChannel() = env { _, store, _ ->
        val v = Video("vvvvvvvvvvv", "A video", "Ay Channel", ca, 600)
        val before = store.taste.value
        Learn.notInterested(store, v, channel = true)
        assertEquals(listOf(Triple(ca, "Ay Channel", true)), bodies(store))
        assertEquals("block:$ca", blockOps(store).single().key)
        Learn.undoNotInterested(store, v, channel = true, before)
        assertEquals(listOf(Triple(ca, "Ay Channel", false)), bodies(store))
        // (a hidden video goes only to a server whose list of them was read: HiddenSyncTest)
        Learn.notInterested(store, v, channel = false)
        assertEquals(1, store.queue.value.size)
    }

    @Test
    fun showAgainSendsOff() = env { srv, store, sync ->
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        srv.blocked[ca] = "Ay"
        sync.sync()
        assertEquals(listOf(ca), store.taste.value.hiddenChannels)
        // what the Learned screen's "Show again" does
        store.taste.update { x -> x.copy(hiddenChannels = x.hiddenChannels - ca, ch = x.ch - ca) }
        store.pushBlock(ca, store.taste.value.names[ca] ?: ca, false)
        assertEquals(listOf(Triple(ca, "Ay", false)), bodies(store))
        sync.sync()
        assertTrue(srv.blocked.isEmpty())
        assertTrue(store.taste.value.hiddenChannels.isEmpty())
    }

    @Test
    fun aChannelHiddenInAnotherProfileIsEveryones() = env { srv, store, sync ->
        store.settings.update { it.copy(blockedSentTo = srv.url) }
        Profiles.switch(store, "Music")
        Learn.notInterested(store, Video("vvvvvvvvvvv", "A video", "Ay Channel", ca, 600), channel = true)
        assertEquals(listOf(Triple(ca, "Ay Channel", true)), bodies(store))
        sync.sync()
        Profiles.switch(store, "")
        assertEquals(listOf(ca), store.taste.value.hiddenChannels)
        sync.sync()
        assertEquals(mapOf(ca to "Ay Channel"), srv.blocked)
        assertEquals(listOf(ca), store.taste.value.hiddenChannels)
    }

    @Test
    fun notAChannelIdIsntSent() = env { _, store, _ ->
        store.pushBlock("not-a-channel", "x", true)
        store.pushBlock("UC" + "a".repeat(21), "x", true)
        assertTrue(store.queue.value.isEmpty())
    }
}
