package app.tubehaus.data

import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round

/** The rules of data/RecSync, without a network. */
class RecSyncTest {
    private val fields = setOf("kind", "id", "ev", "at", "authorId", "author", "title", "keywords", "watched", "len", "liked", "disliked")
    private val ca = "UC" + "a".repeat(22)
    private val cc = "UC" + "c".repeat(22)
    private val cd = "UC" + "d".repeat(22)
    private val video = Video("LLLLLLLLLLL", "Cooking pasta at home", "Cat Cooking", cc, 600)
    private val clip = Video("uuuuuuuuuuu", "Roll over #dogs", "Dog Tricks", cd, 30)

    private fun obj(text: String) = storeJson.parseToJsonElement(text) as JsonObject
    private fun shorts(export: String) = obj(export)["shorts"] as JsonObject
    private fun sigEvents(q: List<SyncOp>) = q.filter { it.path == RecSync.SIG }.map { (it.body["events"] as JsonArray).size }
    private fun scores(e: JsonElement?) = (e as JsonObject).mapValues { it.value.jsonPrimitive.double }

    private fun withStore(block: (Store) -> Unit) {
        val dir = Files.createTempDirectory("tubehaus-rec-test").toFile()
        try { block(Store(dir.toOkioPath())) } finally { dir.deleteRecursively() }
    }

    @Test
    fun eventHasTheServersFields() {
        val now = Sys.nowMs()
        val v = Video("LLLLLLLLLLL", "t".repeat(400), "a".repeat(150), cc, 600)
        val e = RecSync.event(v, (1..20).map { "k$it" }, 590.04, 600.0, liked = false, disliked = true, short = false, nowMs = now)!!
        assertTrue(fields.containsAll(e.keys))
        assertTrue(Regex("[\\w:.-]{1,64}").matches(e["ev"]!!.jsonPrimitive.content))
        assertTrue(abs(e["at"]!!.jsonPrimitive.long - now / 1000) <= 2)
        assertEquals(100, e["author"]!!.jsonPrimitive.content.length)
        assertEquals(300, e["title"]!!.jsonPrimitive.content.length)
        assertEquals(15, e["keywords"]!!.jsonArray.size)
        assertEquals(590.0, e["watched"]!!.jsonPrimitive.double, 0.0)
        assertEquals(600L, e["len"]!!.jsonPrimitive.long)
        assertNull(e["liked"])
        assertEquals(JsonPrimitive(true), e["disliked"])
        // the same keys as the queued form the server was checked with
        val sent = (obj(RecFixtures.SIG_BATCH_REQUEST)["events"] as JsonArray)[0] as JsonObject
        val mine = RecSync.event(video, listOf("pasta", "italian food"), 590.0, 600.0, liked = false, disliked = false, short = false)!!
        assertEquals(sent.keys, mine.keys)
        assertEquals(sent["kind"], mine["kind"])
        val s = RecSync.event(clip, emptyList(), 3.0, 30.0, liked = true, disliked = false, short = true)!!
        assertEquals("short", s["kind"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), s["liked"])
        assertNull(s["keywords"])
    }

    @Test
    fun noEventForBadIdOrShortAsVideo() {
        assertNull(RecSync.event(video.copy(id = "bad"), emptyList(), 10.0, 600.0, false, false, false))
        assertNull(RecSync.event(video, emptyList(), 10.0, 50.0, false, false, false))
        assertNull(RecSync.event(video, emptyList(), 10.0, 180.0, false, false, false))
        assertNotNull(RecSync.event(video, emptyList(), 30.0, 0.0, false, false, false))
        assertNotNull(RecSync.event(video, emptyList(), 30.0, 181.0, false, false, false))
        assertNotNull(RecSync.event(clip, emptyList(), 30.0, 30.0, false, false, true))
        // a channel id that isn't one stays out
        assertNull(RecSync.event(video.copy(channelId = "abc"), emptyList(), 30.0, 600.0, false, false, false)!!["authorId"])
    }

    @Test
    fun appendBatchesUpTo50() {
        val e = RecSync.event(video, emptyList(), 300.0, 600.0, false, false, false)!!
        val sub = SyncOp("/yt/sub", buildJsonObject { put("id", cc) })
        var q = listOf(sub)
        repeat(50) { q = RecSync.append(q, e) }
        assertEquals(listOf(50), sigEvents(q))
        assertEquals(sub, q[0])
        q = RecSync.append(q, e)
        assertEquals(listOf(50, 1), sigEvents(q))
        // the newest op with room takes more, wherever it is
        q = q + sub
        q = RecSync.append(q, e)
        assertEquals(listOf(50, 2), sigEvents(q))
        assertEquals(listOf("/yt/sub", RecSync.SIG, RecSync.SIG, "/yt/sub"), q.map { it.path })
        // ten ops at most: the oldest goes
        var big = emptyList<SyncOp>()
        repeat(600) { i -> big = RecSync.append(big, buildJsonObject { put("n", i) }) }
        assertEquals(List(10) { 50 }, sigEvents(big))
        assertEquals(100, ((big[0].body["events"] as JsonArray)[0] as JsonObject)["n"]!!.jsonPrimitive.long.toInt())
    }

    @Test
    fun resumePointsBetweenViewingsDontSplitTheQueue() {
        // a long video saves its resume point every few seconds, so that op is the newest when the viewing ends
        var q = emptyList<SyncOp>()
        repeat(25) { i ->
            q = q + SyncOp("/yt/pos", buildJsonObject { put("id", "v$i") }, "pos:v$i")
            q = RecSync.append(q, buildJsonObject { put("n", i) })
        }
        assertEquals(listOf(25), sigEvents(q))
        // offline, up to 500 wait
        repeat(575) { i -> q = RecSync.append(q + SyncOp("/yt/pos", buildJsonObject { put("id", "w$i") }, "pos:w$i"), buildJsonObject { put("n", i) }) }
        assertEquals(List(10) { 50 }, sigEvents(q))
    }

    @Test
    fun flagsFromExport() {
        assertEquals(false to true, RecSync.flags(shorts(RecFixtures.OLD_EXPORT)))
        assertEquals(false to true, RecSync.flags(shorts(RecFixtures.NEW_EXPORT_FRESH)))
        assertEquals(false to true, RecSync.flags(shorts(RecFixtures.NEW_EXPORT_HOME_OFF)))
        assertEquals(true to true, RecSync.flags(shorts(RecFixtures.NEW_EXPORT_HOME_ON)))
        assertEquals(true to false, RecSync.flags(shorts(RecFixtures.NEW_EXPORT_LEARN_OFF)))
        assertEquals(false to true, RecSync.flags(obj("""{"home":"true","learn":"false"}""")))
        assertEquals(false to true, RecSync.flags(null))
    }

    @Test
    fun shortsReadFromTheExportsEnd() {
        for (text in listOf(RecFixtures.OLD_EXPORT, RecFixtures.NEW_EXPORT_FRESH, RecFixtures.NEW_EXPORT_HOME_ON, RecFixtures.NEW_EXPORT_AFTER_REC_MERGE))
            assertEquals(shorts(text), RecSync.shorts(text))
        // the word "shorts" in it (a tag, a channel's name, a title), spaces, or another order: still the right one
        val sh = buildJsonObject {
            put("ch", buildJsonObject { put(cc, 1.0) }); put("kw", buildJsonObject { put("shorts", 2.0) })
            put("names", buildJsonObject { put(cc, "shorts") }); put("home", true)
        }
        val lib = buildJsonObject { put("hist", JsonArray(listOf(buildJsonObject { put("id", "sssssssssss"); put("title", "shorts") }))) }
        val last = JsonObject(lib + ("shorts" to sh)).toString()
        assertEquals(sh, RecSync.shorts(last))
        assertEquals(sh, RecSync.shorts(last.replace(":", " :\n ").replace("}", " }\n")))
        assertEquals(sh, RecSync.shorts(JsonObject(mapOf("shorts" to sh) + lib).toString()))
        assertNull(RecSync.shorts(lib.toString()))
        assertNull(RecSync.shorts("""{"shorts": null}"""))
        assertNull(RecSync.shorts("[]"))
    }

    @Test
    fun takeOverUsesTheServersScores() {
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        val junk = JsonObject(sh + mapOf(
            "ch" to JsonObject((sh["ch"] as JsonObject) + mapOf("notachannel" to JsonPrimitive(1), "UC" + "x".repeat(22) to JsonPrimitive("2"),
                "UC" + "y".repeat(22) to JsonPrimitive(true), "UC" + "z".repeat(22) to JsonPrimitive(50))),
            "kw" to JsonObject((sh["kw"] as JsonObject) + mapOf("genre:music" to JsonPrimitive(1), "flag" to JsonPrimitive(false), "w".repeat(61) to JsonPrimitive(1),
                "video" to JsonPrimitive(3), "official" to JsonPrimitive(2))),
        ))
        val meta = Meta("hhhhhhhhhhh", "Kept")
        val mine = Taste(ch = mapOf(cd to 9.0, "UC" + "q".repeat(22) to 4.0), kw = mapOf("local" to 2.0), seen = mapOf("sssssssssss" to 5L, "ooooooooooo" to 7L),
            names = mapOf("UC" + "q".repeat(22) to "Gone"), related = mapOf("x" to listOf(meta)), hiddenVideos = listOf("vvvvvvvvvvv"),
            hiddenChannels = listOf(cd), kwTime = mapOf("wdm" to mapOf("local" to 1.0)), hist = listOf(meta), pos = mapOf("a" to listOf(1L)),
            decayed = sh["decayed"]!!.jsonPrimitive.double.toLong())
        val t = RecSync.takeOver(mine, junk, 42)
        assertEquals(scores(sh["ch"]) + ("UC" + "z".repeat(22) to 10.0), t.ch)
        assertEquals(scores(sh["kw"]), t.kw)
        assertEquals(setOf(cd, cc, ca), t.names.keys)
        assertEquals("App Channel", t.names[ca])
        assertEquals(sh["decayed"]!!.jsonPrimitive.double.toLong(), t.decayed)
        // what was shown here and there: the newer time of each
        val theirs = (sh["seen"] as JsonObject).mapValues { it.value.jsonPrimitive.long }
        assertEquals(mapOf("ooooooooooo" to 7L) + theirs, t.seen)
        assertTrue(theirs.values.all { it > 5L } && "sssssssssss" in theirs)
        assertEquals(mine.related, t.related)
        assertEquals(mine.kwTime, t.kwTime)
        assertEquals(mine.hiddenVideos, t.hiddenVideos)
        assertEquals(mine.hiddenChannels, t.hiddenChannels)
        assertEquals(mine.hist, t.hist)
        assertEquals(mine.pos, t.pos)
        // no time from the server: now
        assertEquals(42L, RecSync.takeOver(mine.copy(decayed = 0), obj("""{"decayed":"x"}"""), 42).decayed)
    }

    @Test
    fun searchesStayOnTopOfTheAccountsWords() = withStore { store ->
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        val account = scores(sh["kw"])
        // without a server, or before this device's taste went up: nothing kept apart, as always
        Learn.searched(store, "sourdough pasta")
        store.settings.update { it.copy(server = "http://127.0.0.1:9", recHome = true) }
        Learn.searched(store, "sourdough pasta")
        assertTrue(store.taste.value.searched.isEmpty())
        // synced: the account doesn't learn searches, so the next syncs put them on top of its words
        store.settings.update { it.copy(recMerged = true) }
        store.taste.update { RecSync.takeOver(Taste(), sh, 42) }
        Learn.searched(store, "sourdough pasta dogs")
        // what each search added: the account's -0.25 for "dogs" went up to 0.6
        assertEquals(mapOf("sourdough" to 0.6, "pasta" to 0.6, "dogs" to 0.85), store.taste.value.searched.mapValues { round(it.value * 1e9) / 1e9 })
        repeat(2) {
            store.taste.update { RecSync.takeOver(it, sh, 42) }
            val kw = store.taste.value.kw
            assertEquals(0.6, kw["sourdough"]!!, 1e-9)
            assertEquals(account["pasta"]!! + 0.6, kw["pasta"]!!, 1e-9)
            assertEquals(0.6, kw["dogs"]!!, 1e-9)                        // the account's -0.25: as a search does it
            assertEquals(account - "pasta" - "dogs", kw - "sourdough" - "pasta" - "dogs")
        }
        // a stronger word of the account's isn't lowered
        val strong = JsonObject(sh + ("kw" to buildJsonObject { put("pasta", 6.0) }))
        assertEquals(6.0, RecSync.takeOver(store.taste.value, strong, 42).kw["pasta"]!!, 0.0)
        // the account learns afterwards that "dogs" isn't for you (skipped on every device): it goes down, not back to 0.6
        val skipped = JsonObject(sh + ("kw" to buildJsonObject { put("dogs", -5.0); put("pasta", 0.5) }))
        val later = RecSync.takeOver(store.taste.value, skipped, 42)
        assertEquals(-5.0 + 0.85, later.kw["dogs"]!!, 1e-9)
        assertEquals(1.1, later.kw["pasta"]!!, 1e-9)
        // searched again: as without a server, from where the word is now, and the sync keeps it there
        store.taste.update { later }
        Learn.searched(store, "dogs")
        assertEquals(0.6, store.taste.value.kw["dogs"]!!, 1e-9)
        assertEquals(0.6, RecSync.takeOver(store.taste.value, skipped, 42).kw["dogs"]!!, 1e-9)
        // the sync ends: they went with the account's words
        store.ownTaste.update { Taste(kw = mapOf("own" to 1.0)) }
        RecSync.restore(store)
        assertEquals(mapOf("own" to 1.0), store.taste.value.kw)
        assertTrue(store.taste.value.searched.isEmpty())
    }

    @Test
    fun whatOnlyThisDeviceKeepsAgesToTheAccountsTime() {
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        val at = sh["decayed"]!!.jsonPrimitive.double.toLong()
        val mine = Taste(kwTime = mapOf("wdm" to mapOf("wood" to 1.0, "faint" to 0.06)), searched = mapOf("sourdough" to 1.0), decayed = at - 10 * 86400)
        val t = RecSync.takeOver(mine, sh, 42)
        val f = 0.98.pow(10)
        assertEquals(at, t.decayed)
        assertEquals(f, t.kwTime["wdm"]!!["wood"]!!, 1e-9)
        assertEquals(setOf("wood"), t.kwTime["wdm"]!!.keys)                 // "faint" below 0.05: gone, as Learn's own fading does
        assertEquals(f, t.searched["sourdough"]!!, 1e-9)
        assertEquals(f, t.kw["sourdough"]!!, 1e-9)
        // the account's time again (each sync until it next fades): nothing more
        assertEquals(t, RecSync.takeOver(t, sh, 42))
        // this device ahead of the account (it learned what the account skips): nothing comes back, its time stays
        val ahead = mine.copy(decayed = at + 86400)
        val u = RecSync.takeOver(ahead, sh, 42)
        assertEquals(ahead.decayed, u.decayed)
        assertEquals(ahead.kwTime, u.kwTime)
        assertEquals(ahead.searched, u.searched)
    }

    @Test
    fun startedOverElsewhereDropsWhatOnlyThisDeviceKept() {
        val sh = shorts(RecFixtures.NEW_EXPORT_HOME_ON)
        val mine = Taste(kwTime = mapOf("wdm" to mapOf("pasta" to 1.0)), searched = mapOf("sourdough" to 0.6, "pasta" to 0.6),
            decayed = shorts(RecFixtures.NEW_EXPORT_AFTER_RESET)["decayed"]!!.jsonPrimitive.double.toLong())   // nothing fades here
        // the first sync only notes when the account last started over: nothing of this device's goes
        val first = RecSync.takeOver(mine, shorts(RecFixtures.NEW_EXPORT_AFTER_MERGE), 42)
        assertEquals(mine.searched, first.searched)
        assertEquals(mine.kwTime, first.kwTime)
        val synced = RecSync.takeOver(mine, sh, 42)
        assertEquals(0.6, synced.kw["sourdough"]!!, 1e-9)
        // "Start over" on another device or the web: the account's words are empty, and so are this device's searches
        val after = RecSync.takeOver(synced, shorts(RecFixtures.NEW_EXPORT_AFTER_RESET), 42)
        assertEquals(emptyMap<String, Double>(), after.kw)
        assertTrue(after.searched.isEmpty())
        assertTrue(after.kwTime.isEmpty())
        // searched after it: kept, the next syncs bring it as before
        val again = after.copy(searched = mapOf("bread" to 0.6))
        assertEquals(mapOf("bread" to 0.6), RecSync.takeOver(again, shorts(RecFixtures.NEW_EXPORT_AFTER_RESET), 42).kw)
        // the sync ends and starts again: a first sync once more
        val back = RecSync.takeOver(again.copy(resetAt = -1, searched = mapOf("bread" to 0.6)), shorts(RecFixtures.NEW_EXPORT_AFTER_MERGE), 42)
        assertEquals(0.6, back.searched["bread"]!!, 1e-9)
    }

    @Test
    fun mergeBodyIsWhatTheServerTakes() {
        val mine = Taste(ch = mapOf(ca to 8.0, cd to 3.0, "nope" to 4.0), kw = mapOf("woodworking" to 5.0, "dog training" to 2.0,
            "genre:music" to 9.0, "video" to 9.0, "official" to 9.0, "w".repeat(61) to 9.0, "nan" to Double.NaN),
            names = mapOf(ca to "Other name", cd to "Dog Tricks", cc to "Not sent"), related = mapOf("x" to emptyList()), seen = mapOf("sssssssssss" to 1L))
        // the body the server was checked with (new-merge-nonempty.json)
        assertEquals(obj(RecFixtures.MERGE_REQUEST), RecSync.mergeBody(mine))
        // as many as the server takes, the strongest (either way) first, within its bounds
        val many = Taste(ch = (1..400).associate { "UC" + it.toString().padStart(22, '0') to (if (it % 2 == 0) it else -it) / 40.0 },
            kw = (1..600).associate { "w$it" to it / 60.0 } + ("huge" to 50.0), names = mapOf(ca to "n".repeat(150)) + (("UC" + "400".padStart(22, '0')) to "n".repeat(150)))
        val big = RecSync.mergeBody(many)!!
        val ch = scores(big["ch"])
        assertEquals(300, ch.size)
        assertEquals(-9.975, ch["UC" + "399".padStart(22, '0')]!!, 0.0)
        assertTrue(("UC" + "100".padStart(22, '0')) !in ch && ("UC" + "101".padStart(22, '0')) in ch)
        assertEquals(500, (big["kw"] as JsonObject).size)
        assertEquals(10.0, scores(big["kw"])["huge"]!!, 0.0)
        assertEquals(setOf("UC" + "400".padStart(22, '0')), (big["names"] as JsonObject).keys)
        assertEquals(100, (big["names"] as JsonObject).values.single().jsonPrimitive.content.length)
        // nothing the server could learn: nothing sent
        assertNull(RecSync.mergeBody(Taste()))
        assertNull(RecSync.mergeBody(Taste(ch = mapOf("nope" to 1.0), kw = mapOf("genre:x" to 2.0, "youtube" to 2.0))))
    }

    @Test
    fun standaloneUnchanged() = withStore { store ->
        store.settings.update { it.copy(recHome = true, recMerged = true) }    // without a server these mean nothing
        Learn.learn(store, video, listOf("pasta", "italian food"), 590.0, 600.0)
        val t = store.taste.value
        assertEquals(mapOf(cc to 1.0), t.ch)
        assertEquals(mapOf("pasta" to 0.5, "italian food" to 0.5, "cooking" to 0.2, "home" to 0.2), t.kw)
        assertTrue(store.queue.value.isEmpty())
        store.settings.update { it.copy(learnOff = true) }
        Learn.learn(store, clip, emptyList(), 30.0, 30.0, short = true)
        assertEquals(t, store.taste.value)
        assertTrue(store.queue.value.isEmpty())
    }

    @Test
    fun gates() = withStore { store ->
        val on = Settings(server = "http://127.0.0.1:9", serverToken = "tok-123", recHome = true, recMerged = true)
        fun sent(s: Settings): Boolean {
            store.queue.update { emptyList() }
            store.settings.update { s }
            Learn.learn(store, video, emptyList(), 590.0, 600.0)
            return store.queue.value.isNotEmpty()
        }
        assertTrue(sent(on))
        assertFalse(sent(on.copy(profile = "cooking")))
        assertFalse(sent(on.copy(learnOff = true)))
        assertFalse(sent(on.copy(historyOff = true)))
        assertFalse(sent(on.copy(recMerged = false)))
        assertFalse(sent(on.copy(recHome = false)))
        // the account's learning off: nothing here either
        val before = store.taste.value
        assertFalse(sent(on.copy(recLearn = false)))
        assertEquals(before, store.taste.value)
    }
}
