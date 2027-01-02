package app.tubehaus.data

import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn
import app.tubehaus.rec.Profiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** ServerSync and RecSync against the server's captured answers (RecFixtures). */
class ServerSyncRecTest {
    /** answers "METHOD /path" with a fixed status and body; anything else 404; wants Bearer tok-123 when [token] */
    private class Mock(private val token: Boolean = true) : AutoCloseable {
        val routes = HashMap<String, Pair<Int, String>>()
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        /** ... without the server's name and logo, which are asked for besides (ServerLogoTest) */
        fun asked() = requests.map { it.first }.filter { it != "GET /api/p/health" }
        @Volatile var seen: ((String) -> Unit)? = null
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
                    val key = "$method $path"
                    requests += key to body
                    seen?.invoke(key)
                    val (code, text) = if (token && h["authorization"] != "Bearer tok-123") 401 to RecFixtures.REC_NOAUTH
                        else routes[key] ?: (404 to RecFixtures.OLD_REC_GET)
                    val bytes = text.toByteArray()
                    s.getOutputStream().apply {
                        write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                } }
            }
        }

        private fun line(inp: InputStream): String {
            val b = ByteArrayOutputStream()
            while (true) { val c = inp.read(); if (c == -1 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
            return b.toString("UTF-8")
        }

        fun sent(key: String) = requests.filter { it.first == key }
        override fun close() { socket.close() }
    }

    private val cc = "UC" + "c".repeat(22)
    private val cd = "UC" + "d".repeat(22)
    private val ca = "UC" + "a".repeat(22)
    private val video = Video("LLLLLLLLLLL", "Cooking pasta at home", "Cat Cooking", cc, 600)
    private val clip = Video("uuuuuuuuuuu", "Roll over #dogs", "Dog Tricks", cd, 30)
    private val export = "GET /api/p/yt/export"
    private val sig = "POST /api/p/yt/rec/sig"
    private val merge = "POST /api/p/yt/rec/merge"
    /** what this device learned on its own (new-merge-nonempty.json sends it), with a word the server would only misuse */
    private val mine = Taste(ch = mapOf(ca to 8.0, cd to 3.0), kw = mapOf("woodworking" to 5.0, "dog training" to 2.0, "video" to 4.0),
        names = mapOf(ca to "Other name", cd to "Dog Tricks"), decayed = 1796584516L - 30 * 86400, kwTime = mapOf("wdm" to mapOf("woodworking" to 1.0)))
    /** [mine]'s times of day once the account's profile (its time [at]) is taken: they fade until then */
    private fun minesKwTimeAt(at: Long) = mine.kwTime.mapValues { (_, m) -> m.mapValues { it.value * Learn.fade((at - mine.decayed) / 86400.0) } }

    private fun env(token: Boolean = true, exportText: String? = null, block: suspend (Mock, Store, ServerSync) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("tubehaus-rec-sync").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val srv = Mock(token)
        try {
            exportText?.let { srv.routes[export] = 200 to it }
            srv.routes["GET /api/p/yt/mstate"] = 200 to """{"recent":[],"likes":[],"opened":[],"searches":[]}"""
            srv.routes["GET /api/p/auth/me"] = 200 to RecFixtures.NEW_AUTH_ME
            val store = Store(dir.toOkioPath())
            // signed in to alice's account, and the app knows it is hers
            store.settings.update { it.copy(server = srv.url, serverToken = "tok-123", recAccount = "alice") }
            block(srv, store, ServerSync(store, scope))
        } finally {
            scope.cancel()
            srv.close()
            ServerVideo.set("", "", "", "")
            Net.setCustomCerts(emptyList(), "")
            dir.deleteRecursively()
        }
    }

    private fun obj(text: String) = storeJson.parseToJsonElement(text) as JsonObject
    private fun shorts(text: String) = obj(text)["shorts"] as JsonObject
    private fun scores(o: JsonObject, key: String) = (o[key] as JsonObject).mapValues { it.value.jsonPrimitive.double }
    /** [text] with some of its "shorts" (and of the rest) replaced */
    private fun edit(text: String, sh: Map<String, JsonElement> = emptyMap(), top: Map<String, JsonElement> = emptyMap()) =
        obj(text).let { JsonObject(it + top + ("shorts" to JsonObject(it["shorts"] as JsonObject + sh))).toString() }
    private fun watch(store: Store) {
        Learn.learn(store, video, listOf("pasta", "italian food"), 590.0, 600.0)
        Learn.learn(store, clip, emptyList(), 3.0, 30.0, disliked = true, short = true)
    }

    /** Home from the server (#622): its order, its own fields left alone, one it can't read left out; and no list, no failure */
    @Test
    fun homeFromTheServer() = env { srv, _, sync ->
        assertNull("a server without it", sync.home())
        srv.routes["GET /api/p/yt/home"] = 409 to """{"error":"off"}"""
        assertNull(sync.home())
        srv.routes["GET /api/p/yt/home"] = 200 to """{"items":[
            {"id":"LLLLLLLLLLL","title":"Cooking pasta","author":"Cat Cooking","authorId":"$cc","len":600,"published":1796584516,"src":"sub","views":null,"thumb":"x"},
            {"id":"bad","title":"no id"}, {"id":"uuuuuuuuuuu","title":"Live now","len":0,"src":"sub","views":12,"live":true,"tags":["dogs"]},
            {"id":"LLLLLLLLLLL","title":"again"}, 5],"personal":true,"learned":3}"""
        val got = sync.home()!!
        assertEquals(listOf("LLLLLLLLLLL", "uuuuuuuuuuu"), got.map { it.id })
        assertEquals(listOf(cc, 600, 0L, 1796584516L), got[0].let { listOf(it.channelId, it.lengthSec, it.views, it.publishedAt) })
        assertTrue(got[1].live)
        srv.routes["GET /api/p/yt/home"] = 200 to "<html>sign in</html>"
        assertNull(sync.home())
    }

    @Test
    fun oldServerChangesNothing() = env(exportText = RecFixtures.OLD_EXPORT) { srv, store, sync ->
        val mine = Taste(ch = mapOf(ca to 3.0), kw = mapOf("woodworking" to 1.0))
        store.taste.update { mine }
        val before = store.settings.value
        sync.sync()
        assertEquals(mine, store.taste.value)
        assertEquals(before, store.settings.value)
        watch(store)
        assertTrue(store.queue.value.isEmpty())
        assertEquals(listOf(export, "GET /api/p/yt/mstate"), srv.asked())
        assertNull(RecSync.get(store, sync))
        assertFalse(RecSync.set(store, sync, home = true))
        assertFalse(store.settings.value.recHome)
    }

    @Test
    fun homeOnQueuesAndSends() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { srv, store, sync ->
        srv.routes[sig] = 200 to RecFixtures.SIG_BATCH_RESPONSE
        sync.sync()
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        assertTrue(store.settings.value.recHome && store.settings.value.recMerged)
        assertEquals(scores(sh, "ch"), store.taste.value.ch)
        assertEquals(scores(sh, "kw"), store.taste.value.kw)
        watch(store)
        val q = store.queue.value
        assertEquals(1, q.size)
        assertEquals(RecSync.SIG, q[0].path)
        val evs = q[0].body["events"] as JsonArray
        assertEquals(listOf("long", "short"), evs.map { (it as JsonObject)["kind"]!!.jsonPrimitive.content })
        sync.sync(pull = false)
        assertTrue(store.queue.value.isEmpty())
        assertEquals(2, (obj(srv.sent(sig).single().second)["events"] as JsonArray).size)
        // a viewing that joins the op while it is on its way: the op goes again, the server counts the first ones as dup (same ev)
        watch(store)
        srv.seen = { if (it == sig) { srv.seen = null; Learn.learn(store, video.copy(id = "MMMMMMMMMMM"), emptyList(), 590.0, 600.0) } }
        sync.sync(pull = false)
        assertTrue(store.queue.value.isEmpty())
        val (first, again) = srv.sent(sig).drop(1).map { obj(it.second)["events"] as JsonArray }
        assertEquals(2, first.size)
        assertEquals(3, again.size)
        assertEquals(first.toList(), again.take(2))
    }

    @Test
    fun homeOffSendsNothing() = env(exportText = RecFixtures.NEW_EXPORT_HOME_OFF) { srv, store, sync ->
        val mine = Taste(ch = mapOf(ca to 3.0))
        store.taste.update { mine }
        sync.sync()
        assertFalse(store.settings.value.recHome)
        assertEquals(mine.ch, store.taste.value.ch)
        watch(store)
        assertTrue(store.queue.value.isEmpty())
        assertTrue(srv.sent(sig).isEmpty())
    }

    @Test
    fun queueDropsRecOpsOn404_400_403() = env { srv, store, sync ->
        srv.routes["POST /api/p/yt/sub"] = 200 to """{"ok":true}"""
        val e = RecSync.event(video, emptyList(), 590.0, 600.0, false, false, false)!!
        val sub = SyncOp("/yt/sub", buildJsonObject { put("id", cc); put("on", true) })
        for ((code, body) in listOf(404 to RecFixtures.OLD_REC_SIG, 400 to RecFixtures.SIG_TOO_MANY_RESPONSE, 403 to RecFixtures.PUBLIC_REC_SIG)) {
            srv.routes[sig] = code to body
            srv.requests.clear()
            store.queue.update { RecSync.append(emptyList(), e) + sub }
            sync.sync(pull = false)
            assertTrue("$code", store.queue.value.isEmpty())
            assertEquals(listOf(sig, "POST /api/p/yt/sub"), srv.asked())
        }
        // a sign-in problem still stops the queue
        srv.routes[sig] = 401 to RecFixtures.REC_NOAUTH
        srv.requests.clear()
        store.queue.update { RecSync.append(emptyList(), e) + sub }
        assertTrue(runCatching { sync.sync(pull = false) }.isFailure)
        assertEquals(2, store.queue.value.size)
        assertEquals(listOf(sig), srv.asked())
        assertEquals("login", sync.problem.value)
    }

    @Test
    fun firstMergeSendsThisDevicesTasteOnce() {
        // the server keeps what it has and takes the rest at half (an account that learned channels, and one that hasn't)
        for ((before, after) in listOf(RecFixtures.NEW_EXPORT_AFTER_MERGE to RecFixtures.NEW_EXPORT_AFTER_REC_MERGE,
                RecFixtures.NEW_EXPORT_AFTER_RESET to RecFixtures.NEW_EXPORT_AFTER_REC_MERGE_EMPTY)) env(exportText = before) { srv, store, sync ->
            srv.routes[merge] = 200 to (if (before == RecFixtures.NEW_EXPORT_AFTER_RESET) RecFixtures.MERGE_EMPTY_RESPONSE else RecFixtures.MERGE_NONEMPTY_RESPONSE)
            srv.seen = { if (it == merge) srv.routes[export] = 200 to after }
            store.taste.update { mine }
            sync.sync()
            assertEquals(obj(RecFixtures.MERGE_REQUEST), obj(srv.sent(merge).single().second))
            // read again at once: what the server made of it is used here
            assertEquals(listOf(export, merge, export, "GET /api/p/yt/mstate"), srv.asked())
            assertTrue(store.settings.value.recMerged)
            assertEquals(scores(shorts(after), "ch"), store.taste.value.ch)
            assertEquals(scores(shorts(after), "kw"), store.taste.value.kw)
            assertEquals(minesKwTimeAt(shorts(after)["decayed"]!!.jsonPrimitive.double.toLong()), store.taste.value.kwTime)
            // and this device's own taste is put away
            assertEquals(Taste(ch = mine.ch, kw = mine.kw, names = mine.names, decayed = mine.decayed), store.ownTaste.value)
            // once
            sync.sync()
            assertEquals(1, srv.sent(merge).size)
        }
    }

    @Test
    fun firstMergeGivesUpOrWaits() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { srv, store, sync ->
        val account = scores(shorts(RecFixtures.NEW_EXPORT_HOME_ON), "ch")
        // the server's trouble: nothing taken, again with the next pull
        for ((code, body) in listOf(500 to "{}", 429 to """{"error": "Too many requests"}""")) {
            srv.routes[merge] = code to body
            store.taste.update { mine }
            sync.sync()
            assertFalse("$code", store.settings.value.recMerged)
            assertEquals(mine, store.taste.value)
        }
        // not signed in: it waits too, and says so
        srv.routes[merge] = 401 to RecFixtures.REC_NOAUTH
        assertTrue(runCatching { sync.sync() }.isFailure)
        assertEquals("login", sync.problem.value)
        assertFalse(store.settings.value.recMerged)
        // switched off there meanwhile, a server without it, or refused: given up, the account's taste is used, never stuck
        for ((code, body) in listOf(409 to RecFixtures.MERGE_OFF_RESPONSE, 404 to RecFixtures.OLD_REC_MERGE, 400 to RecFixtures.MERGE_BAD_KEY_RESPONSE)) {
            srv.routes[merge] = code to body
            srv.requests.clear()
            store.settings.update { it.copy(recMerged = false) }
            store.ownTaste.update { null }
            store.taste.update { mine }
            sync.sync()
            assertEquals("$code", listOf(export, merge, "GET /api/p/yt/mstate"), srv.asked())
            assertTrue("$code", store.settings.value.recMerged)
            assertEquals(account, store.taste.value.ch)
            sync.sync()
            assertEquals(1, srv.sent(merge).size)
        }
    }

    @Test
    fun searchesOutlastTheSync() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { _, store, sync ->
        val account = scores(shorts(RecFixtures.NEW_EXPORT_HOME_ON), "kw")
        sync.sync()
        assertEquals(account, store.taste.value.kw)
        // the account doesn't learn searches: the next sync keeps this device's (it used to take them away)
        Learn.searched(store, "sourdough pasta")
        sync.sync()
        assertEquals(0.6, store.taste.value.kw["sourdough"]!!, 1e-9)
        assertEquals(account["pasta"]!! + 0.6, store.taste.value.kw["pasta"]!!, 1e-9)
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun pendingRecOpsBlockTakeOver() = env { srv, store, _ ->
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        val mine = Taste(ch = mapOf(ca to 9.0))
        store.taste.update { mine }
        store.settings.update { it.copy(recHome = true, recMerged = true) }
        val e = RecSync.event(video, emptyList(), 590.0, 600.0, false, false, false)!!
        for (q in listOf(RecSync.append(emptyList(), e), listOf(SyncOp("/yt/rec/reset", JsonObject(emptyMap()), "rec:reset")))) {
            store.queue.update { q }
            RecSync.pulled(store, srv.url, emptyMap(), sh)
            assertEquals(mine, store.taste.value)
        }
        store.queue.update { emptyList() }
        RecSync.pulled(store, srv.url, emptyMap(), sh)
        assertEquals(scores(sh, "ch"), store.taste.value.ch)
        assertTrue(srv.requests.isEmpty())
    }

    @Test
    fun resetGoesToServerOnlyWhenSynced() = env { srv, store, sync ->
        srv.routes["POST /api/p/yt/rec/reset"] = 200 to RecFixtures.REC_RESET
        val e = RecSync.event(video, emptyList(), 590.0, 600.0, false, false, false)!!
        val sub = SyncOp("/yt/sub", buildJsonObject { put("id", cc); put("on", true) })
        store.queue.update { listOf(sub) + RecSync.append(emptyList(), e) }
        val waiting = store.queue.value
        RecSync.reset(store)
        assertEquals(waiting, store.queue.value)
        store.settings.update { it.copy(recHome = true, recMerged = true) }
        RecSync.reset(store)
        assertEquals(listOf("/yt/sub", "/yt/rec/reset"), store.queue.value.map { it.path })
        assertEquals("rec:reset", store.queue.value.last().key)
        srv.routes["POST /api/p/yt/sub"] = 200 to """{"ok":true}"""
        sync.sync(pull = false)
        assertTrue(store.queue.value.isEmpty())
        assertEquals("{}", srv.sent("POST /api/p/yt/rec/reset").single().second)
    }

    @Test
    fun switchMirrorsServerAnswer() = env { srv, store, sync ->
        val set = "POST /api/p/yt/rec"
        // (switching on starts a sync in the background: what it may send stays queued)
        srv.routes[sig] = 500 to "{}"
        srv.routes[set] = 200 to RecFixtures.REC_SET_HOME_ON
        assertTrue(RecSync.set(store, sync, home = true))
        assertEquals(obj("""{"home":true}"""), obj(srv.sent(set).single().second))
        assertTrue(store.settings.value.recHome)
        srv.routes[set] = 200 to RecFixtures.REC_SET_LEARN_OFF
        assertTrue(RecSync.set(store, sync, learn = false))
        assertFalse(store.settings.value.recLearn)
        assertTrue(RecSync.paused(store.settings.value))
        val before = store.settings.value
        srv.routes[set] = 400 to RecFixtures.REC_SET_BAD
        assertFalse(RecSync.set(store, sync, home = false))
        srv.routes[set] = 404 to RecFixtures.OLD_REC_SET
        assertFalse(RecSync.set(store, sync, home = false))
        assertEquals(before, store.settings.value)
        // off: what waited for the account is dropped, and the first merge comes again next time
        store.settings.update { it.copy(recMerged = true) }
        store.queue.update { RecSync.append(emptyList(), RecSync.event(video, emptyList(), 590.0, 600.0, false, false, false)!!) }
        srv.routes[set] = 200 to RecFixtures.REC_SET_HOME_OFF
        assertTrue(RecSync.set(store, sync, home = false))
        assertFalse(store.settings.value.recHome || store.settings.value.recMerged)
        assertTrue(store.queue.value.isEmpty())
        srv.routes["GET /api/p/yt/rec"] = 200 to RecFixtures.REC_FRESH
        assertNotNull(RecSync.get(store, sync))
        srv.routes["GET /api/p/yt/rec"] = 404 to RecFixtures.OLD_REC_GET
        assertNull(RecSync.get(store, sync))
    }

    @Test
    fun disconnectAndConnectClearRecState() = env(token = false) { srv, store, sync ->
        val synced = { store.settings.update { it.copy(recHome = true, recLearn = false, recMerged = true) } }
        synced()
        sync.disconnect()
        val s = store.settings.value
        assertTrue(!s.recHome && s.recLearn && !s.recMerged && s.server.isEmpty())
        // another server (its export missing here, so nothing after connecting sets them again)
        synced()
        srv.routes["GET /api/p/health"] = 200 to RecFixtures.NEW_HEALTH
        assertNotNull(sync.connect(srv.url, "alice", "pw"))
        val c = store.settings.value
        assertEquals(srv.url, c.server)
        assertTrue(!c.recHome && c.recLearn && !c.recMerged)
    }

    @Test
    fun aPublicInstanceOnlyPlays() = env(token = false) { srv, store, sync ->
        sync.disconnect()
        val health = RecFixtures.NEW_HEALTH.replace("\"public\": false", "\"public\": true")
        srv.routes["GET /api/p/health"] = 200 to health
        // no account: it says how to sign in; a wrong one: "login"
        assertEquals("publicLogin", sync.connect(srv.url, "", ""))
        srv.routes["GET /api/p/auth/me"] = 200 to RecFixtures.OLD_AUTH_ME.replace("\"accounts\": false", "\"accounts\": true")
        assertEquals("login", sync.connect(srv.url, "alice", "nope"))
        assertTrue(store.settings.value.server.isEmpty())
        // the account's right: videos come through it, the library is never sent or asked for
        srv.routes["GET /api/p/auth/me"] = 200 to RecFixtures.NEW_AUTH_ME
        srv.requests.clear()
        assertNull(sync.connect(srv.url, "alice", "pw"))
        val s = store.settings.value
        assertTrue(s.serverPublic && s.server == srv.url && s.serverUser == "alice" && !s.recHome)
        var tries = 0
        while (!ServerVideo.on && tries++ < 100) kotlinx.coroutines.delay(20)
        assertTrue(ServerVideo.on)
        assertFalse(sync.connected)
        watch(store)
        sync.sync()
        assertTrue(store.queue.value.isEmpty())
        assertEquals(listOf("GET /api/p/health", "GET /api/p/auth/me"), srv.requests.map { it.first })
        sync.disconnect()
        assertFalse(store.settings.value.serverPublic)
        // one that keeps its accounts' libraries: an ordinary server
        srv.routes["GET /api/p/health"] = 200 to health.replaceFirst("{", "{\"library_on_server\": true, ")
        sync.connect(srv.url, "alice", "pw")
        assertFalse(store.settings.value.serverPublic)
        assertTrue(srv.requests.any { "/api/p/yt/" in it.first })
    }

    @Test
    fun signingInAgainToTheSameAccountKeepsItsState() = env(token = false, exportText = RecFixtures.NEW_EXPORT_AFTER_RESET) { srv, store, sync ->
        val me = "GET /api/p/auth/me"
        val reset = "POST /api/p/yt/rec/reset"
        srv.routes["GET /api/p/health"] = 200 to RecFixtures.NEW_HEALTH
        srv.routes["POST /api/p/yt/import"] = 200 to RecFixtures.IMPORT_LIBRARY
        srv.routes[reset] = 200 to RecFixtures.REC_RESET
        srv.routes[merge] = 200 to RecFixtures.MERGE_NONEMPTY_RESPONSE
        // synced since before the app asked whose account it is: the next pull asks once
        store.settings.update { it.copy(serverUser = "alice", serverPass = "old", serverToken = "", recHome = true, recMerged = true, recAccount = null) }
        store.ownTaste.update { mine }
        sync.sync()
        assertEquals("alice", store.settings.value.recAccount)
        sync.sync()
        assertEquals(1, srv.sent(me).size)
        // the sign-in ran out ("login"), and "Start over" here: it waits in the queue, and signing in again sends it first
        Learn.reset(store)
        RecSync.reset(store)
        srv.requests.clear()
        assertNull(sync.connect(srv.url, "alice", "pw"))
        val keys = srv.requests.map { it.first }
        assertTrue(keys.indexOf(reset) in 0 until keys.indexOf(export))
        assertTrue(srv.sent(merge).isEmpty())
        assertTrue(store.taste.value.ch.isEmpty() && store.taste.value.kw.isEmpty())
        assertEquals(Taste(), store.ownTaste.value)
        val s = store.settings.value
        assertTrue(s.recHome && s.recMerged && s.serverPass == "pw" && s.recAccount == "alice")
        assertTrue(store.queue.value.isEmpty())
        // "Start over" on the web instead: signing in again doesn't send this device's old taste up once more
        store.ownTaste.update { mine }
        assertNull(sync.connect(srv.url, "alice", "pw"))
        assertTrue(srv.sent(merge).isEmpty())
        assertEquals(mine, store.ownTaste.value)
        // another account on the same server: nothing that waited for alice goes to it
        RecSync.reset(store)
        val resets = srv.sent(reset).size
        srv.routes[me] = 200 to JsonObject(obj(RecFixtures.NEW_AUTH_ME) + ("user" to JsonPrimitive("bob"))).toString()
        assertNull(sync.connect(srv.url, "bob", "pw"))
        assertEquals(resets, srv.sent(reset).size)
        assertEquals("bob", store.settings.value.recAccount)
        // a server without accounts: the same server is the same library
        srv.routes[me] = 200 to RecFixtures.OLD_AUTH_ME
        assertNull(sync.connect(srv.url, "", ""))
        assertEquals("", store.settings.value.recAccount)
    }

    @Test
    fun noUploadWhileNotLearning() = env { srv, store, sync ->
        srv.routes[merge] = 200 to RecFixtures.MERGE_NONEMPTY_RESPONSE
        val learnOff = edit(RecFixtures.NEW_EXPORT_HOME_ON, mapOf("learn" to JsonPrimitive(false)))
        for ((exportText, s) in listOf(RecFixtures.NEW_EXPORT_HOME_ON to Settings(learnOff = true),
                RecFixtures.NEW_EXPORT_HOME_ON to Settings(historyOff = true), learnOff to Settings())) {
            srv.routes[export] = 200 to exportText
            store.settings.update { it.copy(learnOff = s.learnOff, historyOff = s.historyOff, recMerged = false) }
            store.ownTaste.update { null }
            store.taste.update { mine }
            sync.sync()
            assertTrue(srv.sent(merge).isEmpty())
            // the account's taste is used all the same, and this device's doesn't go up later
            assertTrue(store.settings.value.recMerged)
            assertEquals(scores(shorts(RecFixtures.NEW_EXPORT_HOME_ON), "ch"), store.taste.value.ch)
        }
    }

    @Test
    fun otherProfileKeepsItsTaste() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { srv, store, sync ->
        val kids = Taste(ch = mapOf(cd to 4.0))
        store.taste.update { kids }
        store.settings.update { it.copy(profile = "kids") }
        sync.sync()
        assertEquals(kids, store.taste.value)
        assertTrue(store.settings.value.recHome && !store.settings.value.recMerged)
        assertTrue(srv.sent(merge).isEmpty())
        assertNull(store.ownTaste.value)
    }

    @Test
    fun profileSwitchDuringFirstMerge() = env(exportText = RecFixtures.NEW_EXPORT_AFTER_MERGE) { srv, store, sync ->
        val kids = Taste(ch = mapOf(cd to 4.0))
        store.profiles.update { it + ("kids" to kids) }
        store.taste.update { mine }
        srv.routes[merge] = 200 to RecFixtures.MERGE_NONEMPTY_RESPONSE
        srv.seen = { if (it == merge) { srv.routes[export] = 200 to RecFixtures.NEW_EXPORT_AFTER_REC_MERGE; Profiles.switch(store, "kids") } }
        sync.sync()
        assertEquals("kids", store.settings.value.profile)
        assertEquals(kids.ch, store.taste.value.ch)
        // back on the main profile, the next pull takes the account's, without sending it again
        Profiles.switch(store, "")
        sync.sync()
        assertEquals(1, srv.sent(merge).size)
        assertTrue(store.settings.value.recMerged)
        assertEquals(scores(shorts(RecFixtures.NEW_EXPORT_AFTER_REC_MERGE), "ch"), store.taste.value.ch)
    }

    @Test
    fun switchedOffWhilePulling() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { srv, store, sync ->
        // the server answered "off" (RecSync.set) while an export from before was on its way
        srv.seen = { if (it == export) { srv.seen = null; RecSync.mirror(store, obj(RecFixtures.REC_SET_HOME_OFF)) } }
        sync.sync()
        assertFalse(store.settings.value.recHome || store.settings.value.recMerged)
        watch(store)
        assertTrue(store.queue.value.isEmpty())
        // the next pull is up to date
        sync.sync()
        assertTrue(store.settings.value.recHome && store.settings.value.recMerged)
    }

    @Test
    fun switchedOffByPullOrLearningPaused() = env(exportText = RecFixtures.NEW_EXPORT_LEARN_OFF) { srv, store, sync ->
        // the account learns nothing: its taste is used all the same, and this device learns nothing either
        sync.sync()
        assertTrue(RecSync.paused(store.settings.value))
        assertEquals(scores(shorts(RecFixtures.NEW_EXPORT_LEARN_OFF), "ch"), store.taste.value.ch)
        val t = store.taste.value
        watch(store)
        assertEquals(t, store.taste.value)
        assertTrue(store.queue.value.isEmpty())
        // switched off elsewhere: what waited for the account goes, and the first merge comes again next time
        store.settings.update { it.copy(recLearn = true) }
        watch(store)
        assertEquals(listOf(RecSync.SIG), store.queue.value.map { it.path })
        RecSync.pulled(store, srv.url, emptyMap(), shorts(RecFixtures.NEW_EXPORT_HOME_OFF))
        assertTrue(store.queue.value.isEmpty())
        assertFalse(store.settings.value.recHome || store.settings.value.recMerged)
        // asked directly (the sync that starts then finds no export here, so it changes nothing)
        srv.routes.remove(export)
        srv.routes["GET /api/p/yt/rec"] = 200 to RecFixtures.REC_HOME_ON
        assertNotNull(RecSync.get(store, sync))
        assertTrue(store.settings.value.recHome)
    }

    @Test
    fun offlineStartOverKeepsWhatCameAfter() = env { srv, store, sync ->
        srv.routes["POST /api/p/yt/rec/reset"] = 200 to RecFixtures.REC_RESET
        srv.routes[sig] = 200 to RecFixtures.SIG_BATCH_RESPONSE
        store.settings.update { it.copy(recHome = true, recMerged = true) }
        RecSync.reset(store)
        // watched an hour before the reset gets to the server
        val hourAgo = Sys.nowMs() - 3_600_000
        val e = RecSync.event(video, emptyList(), 590.0, 600.0, false, false, false, nowMs = hourAgo)!!
        store.queue.update { RecSync.append(it, e) }
        val start = Sys.nowMs() / 1000
        sync.sync(pull = false)
        assertTrue(store.queue.value.isEmpty())
        val got = (obj(srv.sent(sig).single().second)["events"] as JsonArray).single() as JsonObject
        assertTrue(got["at"]!!.jsonPrimitive.long >= start)
        assertEquals(e["ev"], got["ev"])
    }

    @Test
    fun resetStaysOn403() = env { srv, store, sync ->
        store.settings.update { it.copy(recHome = true, recMerged = true) }
        RecSync.reset(store)
        // a proxy in front saying no: kept for later
        srv.routes["POST /api/p/yt/rec/reset"] = 403 to """{"error": "Forbidden"}"""
        assertTrue(runCatching { sync.sync(pull = false) }.isFailure)
        assertEquals(listOf("/yt/rec/reset"), store.queue.value.map { it.path })
        // an old server without it: dropped
        srv.routes["POST /api/p/yt/rec/reset"] = 404 to RecFixtures.OLD_REC_RESET
        sync.sync(pull = false)
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun ownTasteComesBackWhenTheSyncEnds() = env(exportText = RecFixtures.NEW_EXPORT_HOME_ON) { srv, store, sync ->
        srv.routes[merge] = 200 to RecFixtures.MERGE_NONEMPTY_RESPONSE
        val account = scores(shorts(RecFixtures.NEW_EXPORT_HOME_ON), "ch")
        suspend fun on() {
            srv.routes[export] = 200 to RecFixtures.NEW_EXPORT_HOME_ON
            store.taste.update { mine }
            sync.sync()
            assertEquals(account, store.taste.value.ch)
        }
        val t0 = Sys.nowMs() / 1000
        fun isMine(t: Taste) {
            assertEquals(mine.ch, t.ch)
            assertEquals(mine.kw, t.kw)
            assertEquals(mine.names, t.names)
            assertTrue(t.decayed >= t0)          // put away, it didn't age: it fades from now on
            assertNull(store.ownTaste.value)
        }
        // switched off here
        on()
        srv.routes["POST /api/p/yt/rec"] = 200 to RecFixtures.REC_SET_HOME_OFF
        assertTrue(RecSync.set(store, sync, home = false))
        isMine(store.taste.value)
        // what was shown as Shorts meanwhile stays shown
        assertTrue(shorts(RecFixtures.NEW_EXPORT_HOME_ON)["seen"].let { it as JsonObject }.keys.all { it in store.taste.value.seen })
        // the first viewing after it takes nothing off it for the time it was put away (mine.decayed is long ago)
        Learn.learn(store, video, emptyList(), 590.0, 600.0)
        assertEquals(mine.ch, store.taste.value.ch - cc)
        assertEquals(mine.kw, store.taste.value.kw.filterKeys { it in mine.kw })
        val accountAt = shorts(RecFixtures.NEW_EXPORT_HOME_ON)["decayed"]!!.jsonPrimitive.double.toLong()
        assertEquals(minesKwTimeAt(accountAt)["wdm"], store.taste.value.kwTime["wdm"]?.filterKeys { it == "woodworking" })
        // switched off elsewhere, while another profile is in use: the main one gets it back
        on()
        Profiles.switch(store, "kids")
        srv.routes[export] = 200 to RecFixtures.NEW_EXPORT_HOME_OFF
        sync.sync()
        isMine(store.profiles.value[""]!!)
        Profiles.switch(store, "")
        isMine(store.taste.value)
        // disconnected
        on()
        sync.disconnect()
        isMine(store.taste.value)
        // "Start over" while synced: forgotten here too, nothing comes back
        store.settings.update { it.copy(server = srv.url, serverToken = "tok-123") }
        on()
        RecSync.reset(store)
        assertEquals(Taste(), store.ownTaste.value)
        store.queue.update { emptyList() }
        srv.routes[export] = 200 to RecFixtures.NEW_EXPORT_HOME_OFF
        sync.sync()
        assertTrue(store.taste.value.ch.isEmpty() && store.taste.value.kw.isEmpty())
        assertNull(store.ownTaste.value)
    }

    @Test
    fun exportNotAnObjectIsNotTubeHaus() = env(exportText = "[]") { _, _, sync ->
        assertTrue(runCatching { sync.sync() }.isFailure)
        assertEquals("notTubeHaus", sync.problem.value)
    }
}
