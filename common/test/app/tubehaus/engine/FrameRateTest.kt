package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Test

// #411: what each Frame rate choice leaves the player to pick from (it takes the highest height under the limit)
class FrameRateTest {
    private fun f(h: Int, fps: Int) = Format(h * 100 + fps, "", "video/webm", "vp9", height = h, fps = fps)
    private fun best(list: List<Format>, cap: Int) = list.filter { it.height <= cap }.maxWith(compareBy({ it.height }, { it.fps }))

    @Test fun bothPick1440p60WhenThereIsOne() {
        val all = listOf(f(1440, 60), f(1440, 30), f(1080, 60), f(1080, 30))
        for (p in listOf("res", "fps")) assertEquals(f(1440, 60), best(FrameRate.filter(all, 1440, p), 1440))
    }

    @Test fun resolutionOrFrameRateFirst() {
        val all = listOf(f(1440, 30), f(1080, 60), f(720, 60), f(480, 30))
        assertEquals(f(1440, 30), best(FrameRate.filter(all, 1440, "res"), 1440))
        assertEquals(f(1080, 60), best(FrameRate.filter(all, 1440, "fps"), 1440))
        // a slow connection can still drop below the smallest 60 fps size
        assert(f(480, 30) in FrameRate.filter(all, 1440, "fps"))
    }

    @Test fun no60fpsLeavesTheVideoAsItIs() {
        val all = listOf(f(1080, 30), f(720, 30))
        assertEquals(all, FrameRate.filter(all, 1080, "fps"))
        assertEquals(all, FrameRate.filter(all, 1080, "res"))
        assertEquals(all, FrameRate.filter(all, 1080, ""))
    }
}
