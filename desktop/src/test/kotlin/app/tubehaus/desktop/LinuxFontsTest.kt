package app.tubehaus.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LinuxFontsTest {
    private val own = "/home/u/.cache/TubeHaus/fontconfig.conf"

    @Test
    fun includesTheUsualConfiguration() {
        assertNull(LinuxFonts.base(own, true, null, own, true))
        assertEquals("/x/y.conf", LinuxFonts.base("/x/y.conf", true, null, own, true))
        assertEquals("/etc/fonts/fonts.conf", LinuxFonts.base(null, false, null, own, true))
        assertEquals("/etc/fonts/fonts.conf", LinuxFonts.base("  ", false, null, own, true))
        assertEquals("fonts.conf", LinuxFonts.base(null, false, "/p", own, true))
        assertEquals("fonts.conf", LinuxFonts.base(null, false, null, own, false))
    }

    @Test
    fun aStaleFontconfigFileCountsAsUnset() {
        assertEquals("/etc/fonts/fonts.conf", LinuxFonts.base("/gone/fonts.conf", false, null, own, true))
        assertEquals("fonts.conf", LinuxFonts.base("/gone/fonts.conf", false, "/p", own, true))
    }

    @Test
    fun ownFileGoneIsWrittenAgainWithoutIncludingItself() {
        assertEquals("/etc/fonts/fonts.conf", LinuxFonts.base(own, false, null, own, true))
        assertEquals("fonts.conf", LinuxFonts.base(own, false, "/p", own, true))
    }

    @Test
    fun oursThroughASymlinkIsOurs() {
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))   // Linux's own, and links differ there
        val dir = java.nio.file.Files.createTempDirectory("linuxfonts").toFile()
        try {
            val real = File(dir, "real").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), real.toPath())
            val own = File(real, "fontconfig.conf")
            assertTrue(LinuxFonts.sameFile(File(dir, "link/fontconfig.conf").path, own))
            assertFalse(LinuxFonts.sameFile(File(dir, "link/other.conf").path, own))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hidesBitmapFonts() {
        val c = LinuxFonts.config("a&b<c")
        assertEquals(1, Regex(Regex.escape("<include ignore_missing=\"yes\">a&amp;b&lt;c</include>")).findAll(c).count())
        assertTrue(c.contains("<rejectfont>") && c.contains("<patelt name=\"scalable\"><bool>false</bool></patelt>"))
        val f = DocumentBuilderFactory.newInstance()
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val doc = f.newDocumentBuilder().parse(c.byteInputStream())
        assertEquals("fontconfig", doc.documentElement.tagName)
        assertEquals("a&b<c", doc.getElementsByTagName("include").item(0).textContent)
    }
}
