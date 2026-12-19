package app.tubehaus.data

import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Video
import app.tubehaus.engine.bool
import app.tubehaus.engine.int
import app.tubehaus.engine.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class ServerSyncWatchedTest {
    private class MockServer(
        private val legacyMode: Boolean = false,
        private val expectedToken: String = "tok-123",
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
        val subs = linkedMapOf<String, Sub>()
        val wl = mutableListOf<Meta>()
        val likes = mutableListOf<Meta>()
        val dislikes = mutableListOf<String>()
        val playlists = linkedMapOf<String, PlaylistData>()
        val groups = mutableListOf<SubGroup>()
        val hist = mutableListOf<Meta>()
        val pos = linkedMapOf<String, List<Long>>()

        var overrideWatchedStatus: Int? = null
        var overrideWatchedBody: String? = null
        var overrideLegacyStatus: Int? = null

        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val worker = thread(isDaemon = true, name = "mock-tubehaus-http") {
            while (!serverSocket.isClosed) {
                val sock = try { serverSocket.accept() } catch (_: Exception) { break }
                try {
                    sock.use { handleSocket(it) }
                } catch (_: Exception) {
                }
            }
        }

        val baseUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}"

        private fun readLine(inp: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = inp.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString("ISO_8859_1")
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString("ISO_8859_1")
        }

        private fun readExact(inp: InputStream, n: Int): ByteArray {
            val out = ByteArray(n)
            var off = 0
            while (off < n) {
                val got = inp.read(out, off, n - off)
                if (got <= 0) break
                off += got
            }
            return if (off == n) out else out.copyOf(off)
        }

        private fun send(out: OutputStream, code: Int, body: String, contentType: String = "application/json") {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val status = when (code) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                404 -> "Not Found"
                else -> "Error"
            }
            val head = "HTTP/1.1 $code $status\r\nContent-Type: $contentType; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }

        private fun handleSocket(sock: Socket) {
            val inp = sock.getInputStream().buffered()
            val out = sock.getOutputStream()
            val reqLine = readLine(inp) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val uri = URI(parts[1])
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (len > 0) readExact(inp, len).toString(Charsets.UTF_8) else ""
            dispatch(method, uri.path.orEmpty(), uri.rawQuery.orEmpty(), headers["authorization"], body, out)
        }

        @Synchronized
        private fun dispatch(method: String, path: String, rawQuery: String, auth: String?, body: String, out: OutputStream) {
            requests += Triple(method, if (rawQuery.isEmpty()) path else "$path?$rawQuery", body)

            if (expectedToken.isNotEmpty() && auth != "Bearer $expectedToken") {
                send(out, 401, """{"error":"unauthorized"}""")
                return
            }

            when {
                path == "/api/p/yt/export" -> {
                    val lib = Library(subs.toMap(), hist.toList(), pos.toMap(), wl.toList(), likes.toList(), dislikes.toList(), playlists.toMap(), groups.toList())
                    send(out, 200, Transfer.exportFile(lib, "tubehaus").second.decodeToString())
                }
                path == "/api/p/yt/lib" -> {
                    val lib = Library(subs.toMap(), hist.toList(), pos.toMap(), wl.toList(), likes.toList(), dislikes.toList(), playlists.toMap(), groups.toList())
                    val libJson = storeJson.encodeToJsonElement(Library.serializer(), lib) as JsonObject
                    val obj = buildJsonObject {
                        put("subs", libJson["subs"] ?: buildJsonObject {})
                        put("wl", libJson["wl"] ?: buildJsonArray {})
                        put("likes", libJson["likes"] ?: buildJsonArray {})
                        put("dislikes", libJson["dislikes"] ?: buildJsonArray {})
                        put("playlists", buildJsonObject {})
                        put("groups", libJson["groups"] ?: buildJsonArray {})
                        if (!legacyMode) {
                            put("watched", buildJsonArray {})
                        }
                    }
                    send(out, 200, obj.toString())
                }
                path == "/api/p/yt/mstate" -> send(out, 200, """{"recent":[],"likes":[],"opened":[],"searches":[]}""")
                path == "/api/p/yt/sub" -> {
                    val j = storeJson.parseToJsonElement(body) as JsonObject
                    val cid = j["id"].str!!
                    if (j["on"].bool) subs[cid] = Sub(j["name"].str.orEmpty(), j["thumb"].str.orEmpty(), 100L)
                    else subs.remove(cid)
                    send(out, 200, """{"ok":true}""")
                }
                path == "/api/p/yt/watched" -> {
                    overrideWatchedStatus?.let { code ->
                        send(out, code, overrideWatchedBody ?: """{"error":"err"}""", if (code == 200) "text/html" else "application/json")
                        return
                    }
                    overrideWatchedBody?.let { raw ->
                        send(out, 200, raw)
                        return
                    }
                    if (legacyMode) {
                        send(out, 404, """{"error":"not found"}""")
                        return
                    }
                    val j = storeJson.parseToJsonElement(body) as JsonObject
                    val vid = j["id"].str.orEmpty()
                    val on = j["watched"] == JsonPrimitive(true)
                    if (!Watched.isValidVideoId(vid)) {
                        send(out, 400, """{"error":"bad id"}""")
                        return
                    }
                    if (on) {
                        val m = j["meta"]?.let { runCatching { storeJson.decodeFromJsonElement(Meta.serializer(), it) }.getOrNull() }
                        val old = hist.firstOrNull { it.id == vid }
                        val (_, posLen) = Watched.resolveLength(m, old, pos[vid])
                        pos[vid] = listOf(posLen, posLen, 500L)
                        val merged = Watched.mergeHistoryMeta(old, m, vid, 500L)
                        hist.removeAll { it.id == vid }
                        hist.add(0, merged)
                        send(out, 200, """{"ok":true,"watched":true,"pos":[$posLen,$posLen]}""")
                    } else {
                        hist.removeAll { it.id == vid }
                        pos.remove(vid)
                        send(out, 200, """{"ok":true,"watched":false,"pos":null}""")
                    }
                }
                path == "/api/p/yt/pos" -> {
                    overrideLegacyStatus?.let { code ->
                        send(out, code, """{"error":"legacy err"}""")
                        return
                    }
                    val j = storeJson.parseToJsonElement(body) as JsonObject
                    val vid = j["id"].str.orEmpty()
                    val t = (j["t"] as? JsonPrimitive)?.int?.toLong() ?: 0L
                    val ln = (j["len"] as? JsonPrimitive)?.int?.toLong() ?: 0L
                    pos[vid] = listOf(t, ln, 500L)
                    val m = j["meta"]?.let { runCatching { storeJson.decodeFromJsonElement(Meta.serializer(), it) }.getOrNull() }
                    val old = hist.firstOrNull { it.id == vid }
                    if (m != null || old != null) {
                        val merged = Watched.mergeHistoryMeta(old, m, vid, 500L)
                        hist.removeAll { it.id == vid }
                        hist.add(0, merged)
                    }
                    send(out, 200, """{"ok":true}""")
                }
                path == "/api/p/yt/hist/del" -> {
                    overrideLegacyStatus?.let { code ->
                        send(out, code, """{"error":"legacy err"}""")
                        return
                    }
                    val j = storeJson.parseToJsonElement(body) as JsonObject
                    val vid = j["id"].str.orEmpty()
                    hist.removeAll { it.id == vid }
                    pos.remove(vid)
                    send(out, 200, """{"ok":true}""")
                }
                else -> send(out, 404, """{"error":"not found"}""")
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            worker.join(1000)
        }
    }

    private fun withSyncEnv(
        legacyMode: Boolean = false,
        profile: String = "",
        block: suspend (MockServer, Store, ServerSync, okio.Path) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("tubehaus-sync-test").toFile()
        val okioDir = dir.toOkioPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val srv = MockServer(legacyMode = legacyMode)
        try {
            val store = Store(okioDir)
            store.settings.update {
                it.copy(server = srv.baseUrl, serverToken = "tok-123", profile = profile)
            }
            store.flush()
            val sync = ServerSync(store, scope)
            block(srv, store, sync, okioDir)
        } finally {
            scope.cancel()
            srv.close()
            ServerVideo.set("", "", "", "")
            Net.setCustomCerts(emptyList(), "")
            dir.deleteRecursively()
        }
    }

    @Test
    fun newServerRoundTripPersistsAndPreservesLibrary() = withSyncEnv { srv, store, sync, dir ->
        val ch = "UC" + "c".repeat(22)
        val wlVideo = Video("wwwwwwwwwww", "WL Vid", "Channel A", ch, lengthSec = 600)
        val likedVideo = Video("lllllllllll", "Liked Vid", "Channel A", ch, lengthSec = 300)
        srv.subs[ch] = Sub("Chan A", "", 100L)
        srv.wl += wlVideo.meta()
        srv.likes += likedVideo.meta()
        srv.dislikes += "ddddddddddd"
        srv.groups += SubGroup("Tech", listOf(ch))
        store.newGroup("DeviceGroup")

        sync.sync(pull = true)
        assertFalse(store.isWatched(wlVideo.id))

        val markErr = sync.setWatched(wlVideo, true)
        assertNull(markErr)
        assertTrue(store.isWatched(wlVideo.id))
        assertEquals(listOf(600L, 600L), store.lib.value.pos[wlVideo.id]?.take(2))
        val watchedReq = srv.requests.last { it.second == "/api/p/yt/watched" }
        val reqJson = storeJson.parseToJsonElement(watchedReq.third) as JsonObject
        assertEquals("wwwwwwwwwww", reqJson["id"].str)
        assertEquals(JsonPrimitive(true), reqJson["watched"])
        assertNotNull(reqJson["meta"])

        val reloadedMark = Store(dir)
        assertTrue(reloadedMark.isWatched(wlVideo.id))
        assertEquals(listOf(wlVideo.id), reloadedMark.lib.value.wl.map { it.id })
        assertEquals(listOf(likedVideo.id), reloadedMark.lib.value.likes.map { it.id })
        // the subscription groups are the server's once it has some (#431)
        assertEquals(listOf("Tech"), reloadedMark.lib.value.groups.map { it.name })

        val unmarkErr = sync.setWatched(wlVideo, false)
        assertNull(unmarkErr)
        assertFalse(store.isWatched(wlVideo.id))
        val unmarkReq = srv.requests.last { it.second == "/api/p/yt/watched" }
        val unmarkJson = storeJson.parseToJsonElement(unmarkReq.third) as JsonObject
        assertEquals(JsonPrimitive(false), unmarkJson["watched"])
        assertNull(unmarkJson["meta"])

        sync.sync(pull = true)
        val reloadedUnmark = Store(dir)
        assertFalse(reloadedUnmark.isWatched(wlVideo.id))
        assertEquals(setOf(ch), reloadedUnmark.lib.value.subs.keys)
        assertEquals(listOf(wlVideo.id), reloadedUnmark.lib.value.wl.map { it.id })
        assertEquals(listOf(likedVideo.id), reloadedUnmark.lib.value.likes.map { it.id })
        assertEquals(listOf("ddddddddddd"), reloadedUnmark.lib.value.dislikes)
        assertEquals(listOf("Tech"), reloadedUnmark.lib.value.groups.map { it.name })
    }

    @Test
    fun pullUsesExportOnlyAndDoesNotDeleteHistoryOrCallYtLib() = withSyncEnv { srv, store, sync, dir ->
        srv.hist += listOf(
            Meta("histonly001", "History Only", len = 0, at = 100),
            Meta("partialvid1", "Partial", len = 600, at = 100),
            Meta("nearend0001", "Near End", len = 600, at = 100),
            Meta("markedvid01", "Marked Watched", len = 300, at = 100),
        )
        srv.pos["partialvid1"] = listOf(120L, 600L, 100L)
        srv.pos["nearend0001"] = listOf(560L, 600L, 100L)
        srv.pos["markedvid01"] = listOf(300L, 300L, 100L)

        sync.sync(pull = true)

        assertTrue(srv.requests.none { it.second == "/api/p/yt/lib" })
        val synced = Store(dir)
        assertEquals(
            setOf("histonly001", "partialvid1", "nearend0001", "markedvid01"),
            synced.lib.value.hist.map { it.id }.toSet(),
        )
        assertEquals(120L, store.position("partialvid1"))
        assertEquals(560L, store.position("nearend0001"))
        assertTrue(store.isWatched("histonly001"))
        assertTrue(store.isWatched("markedvid01"))
        assertFalse(store.isWatched("partialvid1"))

        // Server removal of one entry still syncs cleanly via /api/p/yt/export without touching remaining history
        srv.hist.removeAll { it.id == "markedvid01" }
        srv.pos.remove("markedvid01")
        sync.sync(pull = true)

        assertFalse(store.isWatched("markedvid01"))
        assertEquals(setOf("histonly001", "partialvid1", "nearend0001"), store.lib.value.hist.map { it.id }.toSet())
    }

    @Test
    fun markNotWatchedDropsQueuedPosAndPreventsResurrection() = withSyncEnv { srv, store, sync, _ ->
        val vid = Video("qqqqqqqqqqq", "Queued Vid", lengthSec = 300)
        val ch = "UC" + "s".repeat(22)
        store.savePosition(vid, 290, 300)
        store.subscribe(ch, "SubChan", "", true)
        assertTrue(store.queue.value.any { it.path == "/yt/pos" && it.body["id"].str == vid.id })

        val err = sync.setWatched(vid, false)
        assertNull(err)
        assertFalse(store.isWatched(vid.id))
        assertFalse(store.queue.value.any { it.path == "/yt/pos" && it.body["id"].str == vid.id })
        assertTrue(store.queue.value.any { it.path == "/yt/sub" && it.body["id"].str == ch })

        srv.requests.clear()
        sync.sync(pull = true)

        assertTrue(srv.requests.none { it.second == "/api/p/yt/pos" })
        assertTrue(srv.requests.any { it.second == "/api/p/yt/sub" })
        assertFalse(store.isWatched(vid.id))
        assertTrue(ch in store.lib.value.subs)
    }

    @Test
    fun olderServerFallbackSupportsMarkWatchedAndNotWatched() = withSyncEnv(legacyMode = true) { srv, store, sync, dir ->
        val vid = Video("legacy00001", "Legacy Vid", lengthSec = 0)
        store.savePosition(vid, 1, 1)

        val markErr = sync.setWatched(vid, true)
        assertNull(markErr)
        assertTrue(store.isWatched(vid.id))
        assertEquals(listOf(1L, 1L), store.lib.value.pos[vid.id]?.take(2))
        assertEquals(0, store.lib.value.hist.first { it.id == vid.id }.len)
        assertNull(store.position(vid.id))
        assertTrue(srv.requests.any { it.second == "/api/p/yt/pos" })

        sync.sync(pull = true)
        assertTrue(Store(dir).isWatched(vid.id))

        val unmarkErr = sync.setWatched(vid, false)
        assertNull(unmarkErr)
        assertFalse(store.isWatched(vid.id))
        assertTrue(srv.requests.any { it.second == "/api/p/yt/hist/del" })

        sync.sync(pull = true)
        assertFalse(Store(dir).isWatched(vid.id))
    }

    @Test
    fun noFalseSuccessOnServerErrorsOrInvalidResponses() = withSyncEnv { srv, store, sync, _ ->
        val unwatched = Video("errunwatch1", "Err Unwatched", lengthSec = 200)
        val watched = Video("errwatched1", "Err Watched", lengthSec = 200)
        store.applyWatchedLocal(watched, true)

        // 500 server error -> no local change
        srv.overrideWatchedStatus = 500
        assertNotNull(sync.setWatched(unwatched, true))
        assertFalse(store.isWatched(unwatched.id))
        assertNotNull(sync.setWatched(watched, false))
        assertTrue(store.isWatched(watched.id))

        // 401 unauthorized -> "login", no legacy fallback
        srv.overrideWatchedStatus = 401
        srv.requests.clear()
        assertEquals("login", sync.setWatched(unwatched, true))
        assertFalse(store.isWatched(unwatched.id))
        assertTrue(srv.requests.none { it.second == "/api/p/yt/pos" })

        // 404 on both /yt/watched and legacy fallback -> "notTubeHaus", no local change
        srv.overrideWatchedStatus = 404
        srv.overrideLegacyStatus = 404
        assertEquals("notTubeHaus", sync.setWatched(unwatched, true))
        assertFalse(store.isWatched(unwatched.id))
        srv.overrideLegacyStatus = null

        // 200 HTML instead of JSON -> "notTubeHaus", no local change
        srv.overrideWatchedStatus = 200
        srv.overrideWatchedBody = "<html>login</html>"
        assertEquals("notTubeHaus", sync.setWatched(unwatched, true))
        assertFalse(store.isWatched(unwatched.id))

        // 200 mismatched watched boolean -> "notTubeHaus", no local change
        srv.overrideWatchedBody = """{"ok":true,"watched":false}"""
        assertEquals("notTubeHaus", sync.setWatched(unwatched, true))
        assertFalse(store.isWatched(unwatched.id))
        srv.overrideWatchedStatus = null
        srv.overrideWatchedBody = null

        // Unreachable server -> network error, no local change
        val deadPort = srv.baseUrl.substringAfterLast(':').toInt()
        srv.close()
        store.settings.update { it.copy(server = "http://127.0.0.1:$deadPort") }
        val netErr = sync.setWatched(watched, false)
        assertNotNull(netErr)
        assertTrue(store.isWatched(watched.id))
    }

    @Test
    fun nonMainProfileUpdatesLocallyWithoutTouchingServer() = withSyncEnv(profile = "cooking") { srv, store, sync, dir ->
        val vid = Video("profvid0001", "Cooking", lengthSec = 240)
        srv.requests.clear()

        assertNull(sync.setWatched(vid, true))
        assertTrue(store.isWatched(vid.id))
        assertTrue(srv.requests.isEmpty())
        assertTrue(Store(dir).isWatched(vid.id))

        assertNull(sync.setWatched(vid, false))
        assertFalse(store.isWatched(vid.id))
        assertTrue(srv.requests.isEmpty())
        assertFalse(Store(dir).isWatched(vid.id))
    }
}
