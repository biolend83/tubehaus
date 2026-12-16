package app.tubehaus.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/** what the app says on a device without a file or folder picker (#509), in every language it offers */
class NoPickerTextTest {
    @Test
    fun noPickerIsTranslated() {
        val keys = listOf(
            "This device has no file picker. Import on a phone or computer connected to the same TubeHaus server, or install a file manager.",
            "This device has no folder picker, so the download folder can't be changed.",
        )
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") for (key in keys) {
                L.lang = lang
                assertTrue("Missing $lang translation for $key", tr(key).let { it.isNotBlank() && it != key })
            }
        } finally {
            L.lang = prev
        }
    }
}
