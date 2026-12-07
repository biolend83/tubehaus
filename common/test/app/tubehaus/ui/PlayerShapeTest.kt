package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #327: the watch page's player takes a wide film's shape; the thin progress line by input and setting */
class PlayerShapeTest {
    @Test fun wideFilmsKeepTheirShape() {
        assertEquals(1920f / 804f, videoRatio(1920, 804), 1e-4f)
        assertEquals(2560f / 1080f, videoRatio(2560, 1080), 1e-4f)
        assertEquals(16f / 9f, videoRatio(1920, 1080), 1e-4f)
    }

    @Test fun neverTallerThan16by9() {
        assertEquals(16f / 9f, videoRatio(640, 480), 1e-4f)
        assertEquals(16f / 9f, videoRatio(1080, 1920), 1e-4f)
        assertEquals(16f / 9f, videoRatio(1000, 1000), 1e-4f)
    }

    @Test fun unknownSizeIs16by9() {
        assertEquals(16f / 9f, videoRatio(0, 0), 1e-4f)
        assertEquals(16f / 9f, videoRatio(1920, 0), 1e-4f)
        assertEquals(16f / 9f, videoRatio(0, 804), 1e-4f)
        assertEquals(16f / 9f, videoRatio(-1, 804), 1e-4f)
        assertEquals(16f / 9f, streamRatio(null), 1e-4f)
    }

    @Test fun progressLineByDefaultOnlyOnTouch() {
        assertTrue(progressLine(null, touch = true))
        assertFalse(progressLine(null, touch = false))
    }

    @Test fun progressLineAsSet() {
        assertTrue(progressLine(true, touch = false))
        assertTrue(progressLine(true, touch = true))
        assertFalse(progressLine(false, touch = true))
        assertFalse(progressLine(false, touch = false))
    }
}
