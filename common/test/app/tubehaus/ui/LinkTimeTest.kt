package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** a link with a start time opens the video there */
class LinkTimeTest {
    @Test fun theSecondALinkStartsAt() {
        assertEquals(300L, linkTime("https://youtu.be/dQw4w9WgXcQ?t=300"))
        assertEquals(300L, linkTime("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=300s"))
        assertEquals(3723L, linkTime("https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=1h2m3s"))
        assertEquals(90L, linkTime("https://www.youtube.com/embed/dQw4w9WgXcQ?start=90"))
        assertEquals(120L, linkTime("https://youtu.be/dQw4w9WgXcQ?si=abc&t=2m"))
    }

    @Test fun noneWithoutOne() {
        for (u in listOf("https://youtu.be/dQw4w9WgXcQ", "https://youtu.be/dQw4w9WgXcQ?t=0", "https://youtu.be/dQw4w9WgXcQ?t=", "https://youtu.be/dQw4w9WgXcQ?t=s")) assertEquals(u, null, linkTime(u))
    }
}
