package app.tubehaus.desktop

import app.tubehaus.ui.L
import app.tubehaus.ui.LANGS
import app.tubehaus.ui.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** what the desktop player does once YouTube cut a stream of its video off part-way (#651) */
class AfterCutTest {
    @Test
    fun withoutAPickedMethodTheVideoIsAskedForAnewOnce() {
        assertEquals(AfterCut.ASK_AGAIN, afterCut("", askedAgain = false))
        // cut again after that (no SABR here after all): opened again as any stream that broke off
        assertEquals(AfterCut.NOTHING, afterCut("", askedAgain = true))
    }

    @Test
    fun withAPickedMethodItSaysSoInsteadOfABlackPicture() {
        assertEquals(AfterCut.FAIL, afterCut("VISIONOS", askedAgain = false))
        assertEquals(AfterCut.FAIL, afterCut("TV", askedAgain = true))
    }

    @Test
    fun theMessageIsInEveryLanguage() {
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") {
                L.lang = lang
                assertTrue("Missing $lang translation", tr(CUT_OFF).let { it.isNotBlank() && it != CUT_OFF })
            }
        } finally {
            L.lang = prev
        }
    }
}
