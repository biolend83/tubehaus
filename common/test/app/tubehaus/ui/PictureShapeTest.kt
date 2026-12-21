package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #655: what a picture from a file is cut and read down to, the built-in pictures' keys, and the texts */
class PictureShapeTest {
    @Test fun theMiddleSquare() {
        assertEquals(Triple(100, 0, 300), squareCrop(500, 300))
        assertEquals(Triple(0, 50, 200), squareCrop(200, 301))
        assertEquals(Triple(0, 0, 7), squareCrop(7, 7))
    }

    @Test fun readSmallerButNotTooSmall() {
        assertEquals(1, pictureSample(300, 300, 256))
        assertEquals(1, pictureSample(511, 4000, 256))
        assertEquals(2, pictureSample(512, 4000, 256))
        assertEquals(8, pictureSample(4032, 3024, 256))
        assertEquals(1, pictureSample(100, 50, 256))
    }

    @Test fun builtInKeys() {
        assertEquals(0, builtInIndex("b:0"))
        assertEquals(BUILT_IN_PICTURES.lastIndex, builtInIndex("b:${BUILT_IN_PICTURES.lastIndex}"))
        // one a newer version added, a file, or nothing: the letter (or the file)
        for (k in listOf("b:${BUILT_IN_PICTURES.size}", "b:-1", "b:x", "f:abc", "3", "", null)) assertNull(k, builtInIndex(k))
        assertTrue(BUILT_IN_PICTURES.size in 8..12)
        assertEquals("each its own colour", BUILT_IN_PICTURES.size, BUILT_IN_PICTURES.map { it.second }.distinct().size)
    }

    @Test fun textsAreTranslated() {
        val keys = listOf("Picture for {n}", "First letter", "From a file…", "The picture couldn't be opened", "Picture {n}")
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") for (key in keys) {
                L.lang = lang
                assertTrue("Missing $lang translation for $key", tr(key).let { it.isNotBlank() && it != key })
                if ("{n}" in key) assertTrue("$lang: $key", "{n}" in tr(key))
            }
        } finally {
            L.lang = prev
        }
    }
}
