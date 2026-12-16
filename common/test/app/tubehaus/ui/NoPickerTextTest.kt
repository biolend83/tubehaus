package app.tubehaus.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/** what Change on the Downloads page says on a device without a folder picker (#509), in every language the app offers */
class NoPickerTextTest {
    @Test
    fun noFolderPickerIsTranslated() {
        val key = "This device has no folder picker, so the download folder can't be changed."
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") {
                L.lang = lang
                assertTrue("Missing $lang translation for $key", tr(key).let { it.isNotBlank() && it != key })
            }
        } finally {
            L.lang = prev
        }
    }
}
