package app.tubehaus.engine

import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aFileThatCannotBeReadIsNoText() {
        val dir = tmp.root.toOkioPath()
        assertNull((dir / "missing").readTextOrNull())
        // there, but nothing to read: a folder stands in for a file another program holds
        assertNull(tmp.newFolder("held").toOkioPath().readTextOrNull())
        (dir / "a" / "b.txt").writeText("text")
        assertEquals("text", (dir / "a" / "b.txt").readTextOrNull())
    }
}
