package app.tubehaus.desktop

import app.tubehaus.engine.Format
import org.junit.Assert.assertEquals
import org.junit.Test

/** which picture the desktop player fetches: never more than it draws, and a picked codec where the video has it (#651) */
class PickVideoTest {
    private fun f(itag: Int, w: Int, h: Int, codecs: String) =
        Format(itag = itag, url = "u$itag", mime = "video/webm", codecs = codecs, width = w, height = h)

    /** a usual 16:9 video up to 4K: VP9 and AV1 everywhere, H.264 up to 1080p */
    private val wide = listOf(
        f(313, 3840, 2160, "vp9"), f(401, 3840, 2160, "av01.0.12M.08"),
        f(271, 2560, 1440, "vp9"), f(400, 2560, 1440, "av01.0.12M.08"),
        f(137, 1920, 1080, "avc1.640028"), f(248, 1920, 1080, "vp9"), f(399, 1920, 1080, "av01.0.08M.08"),
        f(136, 1280, 720, "avc1.4d401f"), f(247, 1280, 720, "vp9"),
        f(135, 854, 480, "avc1.4d401e"), f(244, 854, 480, "vp9"),
    )

    /** a Short: 1080x1920 at its top */
    private val tall = listOf(
        f(248, 1080, 1920, "vp9"), f(137, 1080, 1920, "avc1.640028"),
        f(247, 720, 1280, "vp9"), f(136, 720, 1280, "avc1.4d401f"),
        f(244, 480, 854, "vp9"),
    )

    private val box = 1920 to 1080

    @Test
    fun bestAvailableIsNoMoreThanWhatIsDrawn() {
        // "Best available" (no cap) and 2160p in Settings: a 1080p picture is all mpv draws
        assertEquals(1080, videoCap(wide, pinned = 0, maxHeight = Int.MAX_VALUE, box, fill = false))
        assertEquals(248, pickVideo(wide, videoCap(wide, 0, Int.MAX_VALUE, box, fill = false), "")!!.itag)
        assertEquals(248, pickVideo(wide, videoCap(wide, 0, 2160, box, fill = false), "")!!.itag)
        // Lower processor use draws 720p
        assertEquals(247, pickVideo(wide, videoCap(wide, 0, Int.MAX_VALUE, 1280 to 720, fill = false), "")!!.itag)
        // a lower cap in Settings stays
        assertEquals(244, pickVideo(wide, videoCap(wide, 0, 480, box, fill = false), "")!!.itag)
        // a height picked in the player is that one, the box or not
        assertEquals(1440, videoCap(wide, pinned = 1440, maxHeight = 720, box, fill = false))
    }

    @Test
    fun aZoomedOrStretchedPictureGetsTheLinesItDraws() {
        // full screen's Fill crops a 2.4:1 film at the sides: its full height is drawn 1080 high, so 2560x1066, not 800p
        val film = listOf(f(313, 3840, 1600, "vp9"), f(271, 2560, 1066, "vp9"), f(248, 1920, 800, "vp9"))
        assertEquals(800, videoCap(film, 0, Int.MAX_VALUE, box, fill = false))
        assertEquals(1066, videoCap(film, 0, Int.MAX_VALUE, box, fill = true))
        // a Short filling the width: all of its 1080x1920
        assertEquals(248, pickVideo(tall, videoCap(tall, 0, Int.MAX_VALUE, box, fill = true), "")!!.itag)
        // a 16:9 video fills the box either way
        assertEquals(1080, videoCap(wide, 0, Int.MAX_VALUE, box, fill = true))
    }

    @Test
    fun theCapGoesByWhatIsDrawnAtTheVideosShape() {
        assertEquals(1080, drawCap(wide, 1920, 1080))
        assertEquals(720, drawCap(wide, 1280, 720))
        // a Short drawn in the 1920x1080 box is 608x1080: its 720x1280 fills that, 1080x1920 is only shrunk
        assertEquals(1280, drawCap(tall, 1920, 1080))
        assertEquals(247, pickVideo(tall, drawCap(tall, 1920, 1080), "")!!.itag)
        // a wide film (2.4:1): 1920x800 fills the box's width
        val film = listOf(f(313, 3840, 1600, "vp9"), f(271, 2560, 1066, "vp9"), f(248, 1920, 800, "vp9"), f(247, 1280, 534, "vp9"))
        assertEquals(800, drawCap(film, 1920, 1080))
        // a height a pixel or two short of the exact shape still counts as filling it
        val odd = listOf(f(313, 3840, 2076, "vp9"), f(248, 1920, 1036, "vp9"))
        assertEquals(1036, drawCap(odd, 1920, 1080))
        // a video smaller than the box: nothing to cap
        assertEquals(Int.MAX_VALUE, drawCap(wide.filter { it.height <= 720 }, 1920, 1080))
    }

    @Test
    fun aPickedCodecTakesTheHighestHeightThatHasIt() {
        // H.264 under a 4K cap (a quality picked in Settings): H.264's 1080p, not VP9's 2160p
        assertEquals(137, pickVideo(wide, 2160, "h264")!!.itag)
        assertEquals(401, pickVideo(wide, 2160, "av1")!!.itag)
        assertEquals(136, pickVideo(wide, 720, "h264")!!.itag)
        // a video without it: the usual pick
        val noAv1 = wide.filter { it.codecFamily != "av1" }
        assertEquals(313, pickVideo(noAv1, 2160, "av1")!!.itag)
        assertEquals(313, pickVideo(wide, 2160, "")!!.itag)
    }

    @Test
    fun aHeightPickedInThePlayerIsThatHeight() {
        // 1440p picked in the player with H.264 in Settings: 1440p (in VP9), the codec only where that height has it
        assertEquals(271, pickVideo(wide, 1440, "h264", exact = true)!!.itag)
        assertEquals(137, pickVideo(wide, 1080, "h264", exact = true)!!.itag)
    }
}
