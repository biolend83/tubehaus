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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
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

/** "Not interested" on a video kept with the server's per-account list (#622), as the hidden channels are (BlockedSyncTest) */
class HiddenSyncTest {
    /** the server's export and POST /yt/hide, with its list in [hidden]; an older server has none ([hasList] false) */
    private class Server : AutoCloseable {
        val hidden = ArrayList<String>()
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
                        "POST /api/p/yt/hide" -> if (!hasList) 404 to "{}" else {
                            val b = storeJson.parseToJsonElement(body) as JsonObject
                            posts += b
                            val ids = b["ids"]?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf(b["id"]!!.jsonPrimitive.content)
                            val n = synchronized(hidden) {
                                for (id in ids) if (b["on"]!!.jsonPrimitive.boolean) { if (id !in hidden) hidden += id } else hidden.remove(id)
                                hidden.size
                            }
                            200 to """{"hidden": $n}"""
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
            val list = synchronized(hidden) { JsonArray(hidden.map { JsonPrimitive(it) }) }
            return """{"format": "tubehaus-backup", "version": 1, "exported": 1796584515, "subs": $subs, "hist": [], "pos": {}, "wl": [],
                "likes": [], "dislikes": [], "playlists": {}, "groups": [], "blocked": {}""" + (if (hasList) """, "hidden": $list""" else "") + """, "shorts": {}}"""
        }

        private fun line(inp: InputStream): String {
            val b = ByteArrayOutputStream()
            while (true) { val c = inp.read(); if (c == -1 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
            return b.toString("UTF-8")
        }

        override fun close() { socket.close() }
    }

    private val va = "a".repeat(11)
    private val vb = "b".repeat(11)
    private val vc = "c".repeat(11)
    private val ca = "UC" + "a".repeat(22)

    private fun env(block: suspend (Server, Store, ServerSync) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("tubehaus-hidden-sync").toFile()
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

    private fun hideOps(store: Store) = store.queue.value.filter { it.path == "/yt/hide" }
    private fun bodies(store: Store) = hideOps(store).map { o -> o.body["id"]!!.jsonPrimitive.content to o.body["on"]!!.jsonPrimitive.boolean }

    @Test
    fun pullTakesTheServersList() = env { srv, store, sync ->
        // this device's list went up before: from now on the server's wins
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        store.taste.update { it.copy(hiddenVideos = listOf(va, vb)) }
        srv.hidden += listOf(vb, vc)
        sync.sync()
        // a brought back on another device, c hidden there
        assertEquals(listOf(vb, vc), store.taste.value.hiddenVideos)
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun anOlderServerLeavesTheListHereAlone() = env { srv, store, sync ->
        srv.hasList = false
        store.taste.update { it.copy(hiddenVideos = listOf(va, vb)) }
        sync.sync()
        assertEquals(listOf(va, vb), store.taste.value.hiddenVideos)
        assertTrue(store.queue.value.isEmpty())
        // nothing went up, nor goes: a server updated later still gets this device's list
        assertEquals("", store.settings.value.hiddenSentTo)
        val v = Video(vc, "A video", "Ay Channel", ca, 600)
        val before = store.taste.value
        Learn.notInterested(store, v, channel = false)
        Learn.undoNotInterested(store, v, channel = false, before)
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun theListHereGoesUpOncePerServerInOneGo() = env { srv, store, sync ->
        store.taste.update { it.copy(hiddenVideos = listOf(va, vb, "not a video")) }
        srv.hidden += vc
        sync.sync()
        val up = hideOps(store).single().body
        assertEquals(listOf(va, vb), up["ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(true, up["on"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(va, vb, "not a video", vc), store.taste.value.hiddenVideos)
        assertEquals(srv.url, store.settings.value.hiddenSentTo)
        // sent, then read again: nothing more goes up, now or later
        sync.sync()
        sync.sync()
        assertEquals(1, srv.posts.size)
        assertTrue(store.queue.value.isEmpty())
        assertEquals(listOf(vc, va, vb), synchronized(srv.hidden) { srv.hidden.toList() })
        assertEquals(setOf(va, vb, vc), store.taste.value.hiddenVideos.filter { it != "not a video" }.toSet())
    }

    @Test
    fun aServerWithNoneAtAllGetsTheListAgain() = env { srv, store, sync ->
        // (no list and no library either: set up again, which must not empty the list here, #311)
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        store.taste.update { it.copy(hiddenVideos = listOf(va)) }
        sync.sync()
        assertEquals(listOf(va), hideOps(store).single().body["ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf(va), store.taste.value.hiddenVideos)
    }

    @Test
    fun theLastOneBroughtBackElsewhereStaysBack() = env { srv, store, sync ->
        // the account's library is there, only its list is empty: Undo on another device
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        srv.subs = """{"$ca": {"name": "Ay"}}"""
        store.taste.update { it.copy(hiddenVideos = listOf(va)) }
        sync.sync()
        assertTrue(store.queue.value.isEmpty())
        assertTrue(store.taste.value.hiddenVideos.isEmpty())
        sync.sync()
        assertTrue(srv.hidden.isEmpty())
        assertTrue(store.taste.value.hiddenVideos.isEmpty())
    }

    @Test
    fun aVideoHiddenWhileTheLibraryGoesUpStays() = env { srv, store, sync ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        srv.hidden += vb
        // subscriptions only here: they go up during the pull, and the person hides a video meanwhile
        store.lib.update { it.copy(subs = mapOf(ca to Sub("Ay"))) }
        srv.onImport = { Learn.notInterested(store, Video(va, "A video", "Ay Channel", ca, 600), channel = false) }
        sync.sync()
        srv.onImport = {}
        assertTrue(va in store.taste.value.hiddenVideos)
        // the next sync sends it, then takes the server's list
        sync.sync()
        assertEquals(listOf(vb, va), synchronized(srv.hidden) { srv.hidden.toList() })
        assertEquals(setOf(va, vb), store.taste.value.hiddenVideos.toSet())
    }

    @Test
    fun oneHiddenBeforeTheListWasReadGoesUpWithIt() = env { srv, store, sync ->
        // connected, not synced yet: nothing goes on its own, the first sync takes it
        Learn.notInterested(store, Video(va, "A video", "Ay Channel", ca, 600), channel = false)
        assertTrue(store.queue.value.isEmpty())
        sync.sync()
        sync.sync()
        assertEquals(listOf(va), synchronized(srv.hidden) { srv.hidden.toList() })
        assertEquals(listOf(va), store.taste.value.hiddenVideos)
    }

    @Test
    fun hidingAndUndoQueueOneChangeForTheVideo() = env { srv, store, _ ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        val v = Video(va, "A video", "Ay Channel", ca, 600)
        val before = store.taste.value
        Learn.notInterested(store, v, channel = false)
        assertEquals(listOf(va to true), bodies(store))
        assertEquals("hide:$va", hideOps(store).single().key)
        Learn.undoNotInterested(store, v, channel = false, before)
        assertEquals(listOf(va to false), bodies(store))
        // a hidden channel goes to its own list
        Learn.notInterested(store, v, channel = true)
        assertEquals(1, hideOps(store).size)
    }

    @Test
    fun undoSendsOff() = env { srv, store, sync ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        srv.hidden += va
        sync.sync()
        assertEquals(listOf(va), store.taste.value.hiddenVideos)
        val v = Video(va, "A video", "Ay Channel", ca, 600)
        Learn.undoNotInterested(store, v, channel = false, store.taste.value)
        assertEquals(listOf(va to false), bodies(store))
        sync.sync()
        assertTrue(srv.hidden.isEmpty())
        assertTrue(store.taste.value.hiddenVideos.isEmpty())
    }

    @Test
    fun aVideoHiddenInAnotherProfileIsEveryones() = env { srv, store, sync ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        Profiles.switch(store, "Music")
        Learn.notInterested(store, Video(va, "A video", "Ay Channel", ca, 600), channel = false)
        assertEquals(listOf(va to true), bodies(store))
        sync.sync()
        Profiles.switch(store, "")
        assertEquals(listOf(va), store.taste.value.hiddenVideos)
        sync.sync()
        assertEquals(listOf(va), synchronized(srv.hidden) { srv.hidden.toList() })
        assertEquals(listOf(va), store.taste.value.hiddenVideos)
    }

    @Test
    fun asManyAsTheServerKeeps() = env { _, store, _ ->
        val many = (0 until Store.MAX_HIDDEN).map { "v" + it.toString().padStart(10, '0') }
        store.taste.update { it.copy(hiddenVideos = many) }
        Learn.notInterested(store, Video(va, "A video", "Ay Channel", ca, 600), channel = false)
        assertEquals(Store.MAX_HIDDEN, store.taste.value.hiddenVideos.size)
        assertEquals(many.drop(1) + va, store.taste.value.hiddenVideos)
    }

    @Test
    fun disconnectingForgetsTheServer() = env { srv, store, sync ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        sync.disconnect()
        assertEquals("", store.settings.value.hiddenSentTo)
    }

    @Test
    fun notAVideoIdIsntSent() = env { srv, store, _ ->
        store.settings.update { it.copy(hiddenSentTo = srv.url) }
        store.pushHide("not a video", true)
        store.pushHide("a".repeat(12), true)
        assertTrue(store.queue.value.isEmpty())
    }
}
