package app.tubehaus.data

import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** two people on one device: whatever goes wrong while switching, each keeps their own library */
class SwitchPersonTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private lateinit var store: Store
    private lateinit var second: String

    private fun subs(s: Store = store) = s.lib.value.subs.keys
    private fun restarted() = Store(dir.toOkioPath())

    /** the first person follows "mine", the second "theirs"; the first uses the app */
    @Before fun twoPeople() {
        dir = tmp.newFolder()
        store = Store(dir.toOkioPath())
        store.lib.update { it.copy(subs = mapOf("mine" to Sub("Mine"))) }
        // (only what differs is written: each file does)
        store.taste.update { it.copy(kw = mapOf("mine" to 1.0)) }
        store.ownTaste.update { Taste(kw = mapOf("mine" to 2.0)) }
        store.music.update { it.copy(liked = listOf(SongMeta("mine"))) }
        second = store.addPerson("Second")
        store.switchPerson(second)
        assertEquals(emptySet<String>(), subs())
        store.lib.update { it.copy(subs = mapOf("theirs" to Sub("Theirs"))) }
        store.switchPerson("")
        assertEquals(setOf("mine"), subs())
    }

    /** nothing changed, in the app or after a restart, and the switch works once the trouble is over */
    private fun staysThenWorks(trouble: () -> Unit, over: () -> Unit) {
        trouble()
        assertThrows(IOException::class.java) { store.switchPerson(second) }
        assertEquals("", store.people.value.current)
        assertEquals(setOf("mine"), subs())
        over()
        restarted().let { assertEquals("", it.people.value.current); assertEquals(setOf("mine"), subs(it)) }
        store.switchPerson(second)
        assertEquals(setOf("theirs"), subs())
        restarted().let { assertEquals(second, it.people.value.current); assertEquals(setOf("theirs"), subs(it)) }
        store.switchPerson("")
        assertEquals(setOf("mine"), subs())
    }

    @Test fun theirFileCannotBeRead() {
        val f = File(dir, "people/$second/library.json")
        val away = File(dir, "away.json")
        // there, but not to be read: a folder stands in for a file another program holds
        staysThenWorks({ assertTrue(f.renameTo(away)); f.mkdir() }, { f.delete(); assertTrue(away.renameTo(f)) })
    }

    /** a folder where the new copy is written first */
    private fun held(name: String) = File(dir, "$name.tmp/x").let { x -> staysThenWorks({ x.mkdirs() }, { x.parentFile.deleteRecursively() }) }

    @Test fun theFirstFileCannotBeWritten() = held("library.json")
    @Test fun theLastFileCannotBeWritten() = held("taste-own.json")
    @Test fun whoUsesItCannotBeWritten() = held("people.json")

    /** Windows: a virus scanner looks at a file just written, for a moment */
    @Test fun aFileHeldForAMomentIsWaitedFor() {
        val x = File(dir, "taste.json.tmp/x").apply { mkdirs() }
        val scanner = Thread { Thread.sleep(100); x.parentFile.deleteRecursively() }.apply { start() }
        store.switchPerson(second)
        scanner.join()
        assertEquals(setOf("theirs"), subs())
        restarted().let { assertEquals(second, it.people.value.current); assertEquals(setOf("theirs"), subs(it)) }
    }

    /** no right to look into their folder isn't the same as nothing there */
    @Test fun theirFolderCannotBeOpened() {
        val folder = File(dir, "people/$second")
        assumeTrue(folder.setExecutable(false, false) && folder.setReadable(false, false) && folder.list() == null)   // (root may, and Windows has no such right)
        staysThenWorks({ }, { folder.setReadable(true, true); folder.setExecutable(true, true) })
    }

    /** a file held at the moment the app starts is read later, and never written over with nothing */
    @Test fun aFileHeldAtTheStartIsReadLater() {
        store.switchPerson(second)
        store.setPin(second, "1234")
        for (name in listOf("people.json", "library.json")) for (how in listOf("flush", "switch", "wait")) {
            val f = File(dir, name)
            val away = File(dir, "away.json")
            assertTrue(f.renameTo(away)); f.mkdir()
            val s = restarted()
            s.flush()
            assertThrows(IOException::class.java) { s.switchPerson("x") }
            f.delete(); assertTrue(away.renameTo(f))
            when (how) {
                "flush" -> s.flush()
                "switch" -> s.switchPerson(second)
                else -> Thread.sleep(1600)
            }
            for (x in listOf(s, restarted())) {
                assertEquals("$name $how", second, x.people.value.current)
                assertTrue(x.hasPin(second))
                assertEquals(setOf("theirs"), subs(x))
            }
        }
        restarted().let { it.switchPerson(""); assertEquals(setOf("mine"), subs(it)) }
    }

    private val people get() = File(dir, "people.json")
    private fun follow(id: String, s: Store = store) = s.lib.update { it.copy(subs = it.subs + (id to Sub(id))) }
    /** people.json as it is in the middle of the first person's switch to the second */
    private fun inTheMiddle() = people.writeText(storeJson.encodeToString(People.serializer(), store.people.value.copy(current = "", switching = second)))

    /** the app ended while the files were changed: some are the other person's already */
    @Test fun endedInTheMiddle() {
        follow("new")
        store.settings.update { it.copy(region = "KR") }
        store.switchPerson(second)
        inTheMiddle()
        val after = restarted()
        assertEquals("", after.people.value.current)
        assertEquals(setOf("mine", "new"), subs(after))
        assertEquals("KR", after.settings.value.region)
        assertFalse("switching" in people.readText())
        after.switchPerson(second)
        assertEquals(setOf("theirs"), subs(after))
    }

    /** the same with someone who has nothing yet: what they start with isn't taken for the first person's */
    @Test fun endedInTheMiddleOfANewPersonsStart() {
        store.settings.update { it.copy(region = "KR", historyOff = true) }
        val third = store.addPerson("Third")
        store.switchPerson(third)
        store.flush()
        File(dir, "people/$third").deleteRecursively()
        people.writeText(storeJson.encodeToString(People.serializer(), store.people.value.copy(current = "", switching = third)))
        restarted().let { assertTrue(it.settings.value.historyOff); assertEquals(setOf("mine"), subs(it)) }
    }

    /** ... and their own copy is gone or broken: a file that is still theirs stays */
    @Test fun endedInTheMiddleWithoutACopy() {
        for (copy in listOf(null, "", "{\"subs\":")) {
            store.flush()
            File(dir, "people/_first/library.json").let { if (copy == null) it.delete() else it.writeText(copy) }
            inTheMiddle()
            restarted().let { assertEquals("$copy", setOf("mine"), subs(it)); it.flush() }
            assertTrue("mine" in File(dir, "library.json").readText())
        }
    }

    /** the file itself is held at the next start: what the other one has in it is never shown, not even for a moment */
    @Test fun endedInTheMiddleAndTheFileIsHeld() {
        store.switchPerson(second)
        inTheMiddle()
        val f = File(dir, "library.json")
        val away = File(dir, "away.json")
        assertTrue(f.renameTo(away)); f.mkdir()
        val s = restarted()
        f.delete(); assertTrue(away.renameTo(f))
        val end = System.currentTimeMillis() + 10_000
        while ("switching" in people.readText() && System.currentTimeMillis() < end) {
            assertFalse("theirs" in subs(s))
            Thread.sleep(5)
        }
        assertEquals(setOf("mine"), subs(s))
        assertEquals(setOf("mine"), subs(restarted()))
    }

    /** ... and their copy can't be read for now: nothing of the other person is shown or kept as theirs */
    @Test fun endedInTheMiddleAndTheCopyIsHeld() {
        store.switchPerson(second)
        inTheMiddle()
        val copy = File(dir, "people/_first/library.json")
        val away = File(dir, "away.json")
        assertTrue(copy.renameTo(away)); copy.mkdir()
        val after = restarted()
        assertEquals(emptySet<String>(), subs(after))
        follow("meanwhile", after)
        after.flush()
        assertThrows(IOException::class.java) { after.switchPerson(second) }
        // the next start, with the copy free again (in a folder of its own: this app still runs in the first one)
        val next = tmp.newFolder()
        dir.copyRecursively(next, overwrite = true)
        File(next, "people/_first/library.json").let { it.delete(); away.copyTo(it) }
        assertEquals(setOf("mine"), subs(Store(next.toOkioPath())))
        // the running app takes it too
        copy.delete(); assertTrue(away.renameTo(copy))
        after.switchPerson(second)
        after.switchPerson("")
        assertEquals(setOf("mine"), subs(after))
    }

    /** a file that stays held after a switch went wrong: what is kept since is still there after a restart */
    @Test fun whatIsNewSinceASwitchThatWentWrongStays() {
        for (name in listOf("music.json", "taste.json", "taste-own.json", "people.json")) {
            val x = File(dir, "$name.tmp/x").apply { mkdirs() }
            assertThrows(IOException::class.java) { store.switchPerson(second) }
            // the worst that can be left: the mark is on disk and can't be taken away
            inTheMiddle()
            follow(name)
            store.flush()
            val want = subs().toSet()
            assertTrue(name in want)
            assertEquals(want, subs(restarted()))
            x.parentFile.deleteRecursively()
            store.flush()
            assertEquals(want, subs(restarted()))
        }
    }

    /** the mark goes by itself once the file is free */
    @Test fun theMarkGoes() {
        val held = File(dir, "taste-own.json.tmp/x").apply { mkdirs() }
        assertThrows(IOException::class.java) { store.switchPerson(second) }
        held.parentFile.deleteRecursively()
        val end = System.currentTimeMillis() + 10_000
        while ("switching" in people.readText() && System.currentTimeMillis() < end) Thread.sleep(50)
        assertFalse("switching" in people.readText())
        assertEquals(setOf("mine"), subs(restarted()))
    }

    /** a save that was refused and is tried again after the switch writes the next person's library, not the last one's */
    @Test fun aLateSaveIsTheNextPersons() {
        store.flush()
        val x = File(dir, "library.json.tmp/x").apply { mkdirs() }
        follow("late")
        Thread.sleep(600)
        x.parentFile.deleteRecursively()
        store.switchPerson(second)
        val end = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < end) { assertFalse("late" in File(dir, "library.json").readText()); Thread.sleep(5) }
        store.switchPerson("")
        assertEquals(setOf("mine", "late"), subs())
    }

    @Test fun aBrokenFileIsKept() {
        val folder = File(dir, "people/$second")
        File(folder, "library.json").writeText("{\"subs\":")
        store.switchPerson(second)
        assertEquals(emptySet<String>(), subs())
        val kept = folder.listFiles()!!.single { it.name.startsWith("library.json.broken-") }
        assertEquals("{\"subs\":", kept.readText())
    }
}
