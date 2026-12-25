package app.tubehaus.data

import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** #655: each person's picture, built in or from a file, kept with the people and gone when they are */
class PersonPictureTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(s: Store, id: String) = s.pictureFile(id).toFile()

    /** people.json from before pictures: everyone has their letter, and nothing else changes */
    @Test fun oldPeopleHaveNoPicture() {
        val dir = tmp.newFolder()
        File(dir, "people.json").writeText("""{"current":"p1","names":["","p1:Second"],"firstName":"First","pins":{"p1":"x"}}""")
        val p = Store(dir.toOkioPath()).people.value
        assertEquals(emptyMap<String, String>(), p.pictures)
        assertEquals(listOf("", "p1:Second"), p.names)
        assertEquals("p1", p.current)
        // and none is written when nobody has one
        assertFalse(storeJson.encodeToString(People.serializer(), p).contains("pictures"))
    }

    @Test fun aPictureFromAFileIsKeptAndReplaced() {
        val dir = tmp.newFolder()
        val s = Store(dir.toOkioPath())
        val id = s.addPerson("Second")
        assertTrue(s.setPictureFile(id, byteArrayOf(1, 2, 3)))
        val key = s.people.value.pictures[id]!!
        assertTrue(key.startsWith("f:"))
        assertEquals(listOf<Byte>(1, 2, 3), file(s, id).readBytes().toList())
        // in their folder, after a restart too
        assertEquals(File(dir, "people/$id/picture.jpg"), file(s, id))
        assertEquals(key, Store(dir.toOkioPath()).people.value.pictures[id])
        // the first person's goes in theirs
        assertTrue(s.setPictureFile("", byteArrayOf(4)))
        assertEquals(File(dir, "people/_first/picture.jpg"), file(s, ""))
        // another file: another key, so the old picture isn't shown from memory
        Thread.sleep(2)
        assertTrue(s.setPictureFile(id, byteArrayOf(5)))
        assertTrue(s.people.value.pictures[id] != key)
        assertEquals(listOf<Byte>(5), file(s, id).readBytes().toList())
        assertFalse(File(dir, "people/$id/picture.tmp").exists())
    }

    @Test fun aBuiltInOneOrTheLetterTakesTheFileAway() {
        val s = Store(tmp.newFolder().toOkioPath())
        val id = s.addPerson("Second")
        s.setPictureFile(id, byteArrayOf(1))
        s.setPicture(id, "b:3")
        assertEquals("b:3", s.people.value.pictures[id])
        assertFalse(file(s, id).exists())
        s.setPictureFile(id, byteArrayOf(1))
        s.setPicture(id, null)
        assertNull(s.people.value.pictures[id])
        assertFalse(file(s, id).exists())
    }

    @Test fun someoneWhoLeavesTakesTheirPicture() {
        val dir = tmp.newFolder()
        val s = Store(dir.toOkioPath())
        val id = s.addPerson("Second")
        Thread.sleep(2)     // (an id is the time it was added at)
        val third = s.addPerson("Third")
        s.setPictureFile(id, byteArrayOf(1))
        s.setPicture(third, "b:1")
        s.removePerson(id)
        assertFalse(file(s, id).exists())
        assertEquals(mapOf(third to "b:1"), s.people.value.pictures)
        s.removePerson(third)
        assertEquals(emptyMap<String, String>(), Store(dir.toOkioPath()).people.value.pictures)
    }

    /** switching people leaves each one's picture where it is */
    @Test fun aSwitchKeepsThePictures() {
        val s = Store(tmp.newFolder().toOkioPath())
        val id = s.addPerson("Second")
        s.setPictureFile("", byteArrayOf(1))
        s.setPictureFile(id, byteArrayOf(2))
        s.switchPerson(id)
        s.switchPerson("")
        assertEquals(listOf<Byte>(1), file(s, "").readBytes().toList())
        assertEquals(listOf<Byte>(2), file(s, id).readBytes().toList())
    }
}
