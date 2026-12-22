package app.tubehaus.desktop

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkHandlerTest {
    @Test
    fun desktopEventQueuesVideoAndRaisesWindow() {
        val previousLink = LinkHandler.link.value
        val previousWake = SingleInstance.wakes.value
        try {
            LinkHandler.openDesktopUri(URI("tubehaus://watch?v=dQw4w9WgXcQ"))
            assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", LinkHandler.link.value)
            assertEquals(previousWake + 1, SingleInstance.wakes.value)

            LinkHandler.openDesktopUri(URI("tubehaus://watch?v=invalid"))
            assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", LinkHandler.link.value)
            assertEquals(previousWake + 1, SingleInstance.wakes.value)
        } finally {
            LinkHandler.link.value = previousLink
            SingleInstance.wakes.value = previousWake
        }
    }

    @Test
    fun linksBecomeYouTubeLinks() {
        val w = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertEquals(w, LinkHandler.clean("tubehaus://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(w, LinkHandler.clean("tubehaus:https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(w, LinkHandler.clean("tubehaus://https//www.youtube.com/watch?v=dQw4w9WgXcQ".replace("https//", "https://")))
        assertEquals(w, LinkHandler.clean("tubehaus://watch?v=dQw4w9WgXcQ"))
        assertEquals(w, LinkHandler.clean("tubehaus://dQw4w9WgXcQ"))
        assertEquals("https://youtu.be/dQw4w9WgXcQ", LinkHandler.clean("\"https://youtu.be/dQw4w9WgXcQ\""))
        assertEquals("https://m.youtube.com/@chan", LinkHandler.clean("tubehaus://m.youtube.com/@chan"))
        assertNull(LinkHandler.clean("https://example.com/watch?x=1"))
        assertNull(LinkHandler.clean("--tray"))
        assertEquals(w, LinkHandler.fromArgs(arrayOf("--tray", "tubehaus://www.youtube.com/watch?v=dQw4w9WgXcQ")))
    }
}
