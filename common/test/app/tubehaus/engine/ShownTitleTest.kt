package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Test

// #384: YouTube translates a title into the app's language on the watch page and in its lists; the player
// response keeps the uploaded one, which shows only when nothing else is known
class ShownTitleTest {
    @Test fun watchPageTitleComesFirst() {
        assertEquals("أشياء في Sonic لا منطق لها إطلاقاً (ثغرات في القصة)",
            shownTitle("أشياء في Sonic لا منطق لها إطلاقاً (ثغرات في القصة)", "Sonic Has Things That Make NO Sense (Plot Holes)",
                "Sonic tiene cosas que NO tienen ningún sentido (Agujeros de Guion)"))
    }

    @Test fun thenTheListsThenThePlayer() {
        assertEquals("Liste", shownTitle(null, "Liste", "Original"))
        assertEquals("Liste", shownTitle("  ", "Liste", "Original"))
        assertEquals("Original", shownTitle(null, "", "Original"))
        assertEquals("Original", shownTitle("", " ", "Original"))
    }
}
