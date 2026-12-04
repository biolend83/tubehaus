package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageUrlTest {
    @Test fun serverPathsBecomeYouTubeAddresses() {
        assertEquals("https://yt3.ggpht.com/abc=s88-c-k", imageUrl("/ggpht/abc=s88-c-k"))
        assertEquals("https://yt3.ggpht.com/abc=s88", imageUrl("https://invidious.example/ggpht/abc=s88"))
        assertEquals("https://i.ytimg.com/vi/xyz/hqdefault.jpg", imageUrl("/vi/xyz/hqdefault.jpg"))
        assertEquals("https://yt3.ggpht.com/a", imageUrl("//yt3.ggpht.com/a"))
    }

    @Test fun othersStayAsTheyAre() {
        for (u in listOf("", "https://yt3.googleusercontent.com/x=s160", "https://i.ytimg.com/vi/a/mq.jpg",
            "/data/user/0/app.tubehaus/files/thumbs/a.jpg", "C:/Users/x/a.jpg")) assertEquals(u, imageUrl(u))
    }
}
