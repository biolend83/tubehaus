package app.tubehaus.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/** the speed page and the player's gear menu, in every language the app offers */
class PlayerTextTest {
    @Test
    fun speedPageAndGearMenuAreTranslated() {
        val keys = listOf("Pitch", "Lower", "Higher", "Playback method", "Sleep timer", "End of video", "{n} min left", "up to {q}",
            // Stats for nerds on the desktop (#651)
            "Hardware decoding", "Dropped frames", "Dropped by the decoder", "Frames not drawn")
        val prev = L.lang
        try {
            for (lang in LANGS.map { it.first } - "en") {
                L.lang = lang
                for (key in keys) assertTrue("Missing $lang translation for $key", tr(key).let { it.isNotBlank() && it != key })
            }
        } finally {
            L.lang = prev
        }
    }
}
