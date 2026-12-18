package app.tubehaus.rec

import app.tubehaus.engine.ChannelPage
import app.tubehaus.engine.ChannelTab
import app.tubehaus.engine.Page
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube.Tab.LIVE
import app.tubehaus.engine.YouTube.Tab.VIDEOS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which of a channel's tabs is asked for a video without a length, and when again (#452). */
class LengthAnswersTest {
    private val min = 60_000L
    private val t = 1_000 * min
    private val old = t - 600 * min

    private fun page(vararg videos: Pair<String, Int>, live: Boolean = true) = ChannelPage(
        "UC", "", "", "", "", "", "", Page(videos.map { (id, len) -> Video(id, "", lengthSec = len) }),
        tabs = listOfNotNull(ChannelTab("Videos", "", "videos"), if (live) ChannelTab("Live", "", "streams") else null),
    )

    @Test fun videosTabFirstThenTheLiveTabOnce() {
        val a = LengthAnswers()
        assertEquals(VIDEOS, a.next("stream", old, t))
        a.got(VIDEOS, page("upload" to 60), t)
        assertEquals(LIVE, a.next("stream", old, t))
        a.got(LIVE, page("other" to 60), t)
        assertNull(a.next("stream", old, t + 6000 * min))
    }

    @Test fun noLiveTabNoSecondRequest() {
        val a = LengthAnswers()
        a.got(VIDEOS, page("upload" to 60, live = false), t)
        assertNull(a.next("gone", old, t + 6000 * min))
    }

    @Test fun aVideoWithoutADateDoesNotAskTheLiveTab() {
        val a = LengthAnswers()
        assertEquals(VIDEOS, a.next("imported", 0, t))
        a.got(VIDEOS, page("upload" to 60), t)
        assertNull(a.next("imported", 0, t + 6000 * min))
    }

    @Test fun aNewerVideoIsAskedForAgain() {
        val a = LengthAnswers()
        a.got(VIDEOS, page("upload" to 60, live = false), t)
        assertEquals(VIDEOS, a.next("new", t + 30 * min, t + 31 * min))
        // the tab can be behind the RSS feed: again, but not at once
        a.got(VIDEOS, page("upload" to 60, live = false), t + 31 * min)
        assertNull(a.next("new", t + 30 * min, t + 32 * min))
        assertEquals(VIDEOS, a.next("new", t + 30 * min, t + 33 * min))
        a.got(VIDEOS, page("upload" to 60, live = false), t + 36 * min)
        assertNull(a.next("new", t + 30 * min, t + 6000 * min))
    }

    @Test fun aStreamStillOnIsAskedForAgainLater() {
        val a = LengthAnswers()
        a.got(VIDEOS, page("upload" to 60), t)
        a.got(LIVE, page("stream" to 0), t)
        assertNull(a.next("stream", old, t + 29 * min))
        assertEquals(LIVE, a.next("stream", old, t + 30 * min))
    }

    @Test fun aPremiereInTheVideosTabDoesNotAskTheLiveTab() {
        val a = LengthAnswers()
        a.got(VIDEOS, page("premiere" to 0), t)
        assertNull(a.next("premiere", old, t + 29 * min))
        assertEquals(VIDEOS, a.next("premiere", old, t + 30 * min))
    }

    @Test fun aFailureIsTriedAgain() {
        val a = LengthAnswers()
        a.got(VIDEOS, null, t)
        assertNull(a.next("upload", old, t + min))
        assertEquals(VIDEOS, a.next("upload", old, t + 2 * min))
        a.got(VIDEOS, page("upload" to 60), t + 2 * min)
        a.got(LIVE, null, t + 2 * min)
        assertNull(a.next("stream", old, t + 3 * min))
        assertEquals(LIVE, a.next("stream", old, t + 4 * min))
    }
}
