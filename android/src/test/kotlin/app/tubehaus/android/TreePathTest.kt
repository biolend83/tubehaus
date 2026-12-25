package app.tubehaus.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class TreePathTest {
    private val storage = File("/storage/emulated/0")
    private val downloads = File(storage, "Download")
    private val ext = "com.android.externalstorage.documents"
    private val dl = TreePath.DOWNLOADS_AUTHORITY

    private fun p(s: String) = File(s).path

    @Test fun phoneAndCard() {
        assertEquals(p("/storage/emulated/0/Movies"), TreePath.of(ext, "primary:Movies", storage, downloads))
        assertEquals(p("/storage/emulated/0"), TreePath.of(ext, "primary:", storage, downloads))
        assertEquals(p("/storage/1A2B-3C4D/Videos"), TreePath.of(ext, "1A2B-3C4D:Videos", storage, downloads))
        assertEquals(p("/storage/emulated/0/Documents/Notes"), TreePath.of(ext, "home:Notes", storage, downloads))
    }

    @Test fun pickedThroughDownloads() {
        // the realme / Android 14 report: Downloads > Youtube came back as this, and became /storage/raw/storage/...
        assertEquals("/storage/emulated/0/Download/Youtube", TreePath.of(dl, "raw:/storage/emulated/0/Download/Youtube", storage, downloads))
        assertEquals(p("/storage/emulated/0/Download"), TreePath.of(dl, "downloads", storage, downloads))
        assertEquals(p("/storage/emulated/0/Download/Youtube"), TreePath.of(dl, "msf:1234", storage, downloads) { "Youtube" })
        assertNull(TreePath.of(dl, "msf:1234", storage, downloads))
        assertNull(TreePath.of(dl, "msf:1234", storage, downloads) { "../x/y" })
        assertNull(TreePath.of(dl, "raw:relative", storage, downloads))
    }
}
