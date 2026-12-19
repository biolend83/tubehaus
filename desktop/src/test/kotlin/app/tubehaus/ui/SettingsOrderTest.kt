package app.tubehaus.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * #526: the settings page is one list, and a category's name is put above its rows each time the category changes.
 * A row put among another category's made that name a second time, and the menu jumped to it ("Player & playback"
 * with only Loudness matching under it). Rows are only left out, never moved, so it is enough that each category's
 * rows are together in the code, in the order of the menu.
 */
class SettingsOrderTest {
    private val code: String = listOf("../common", "common").map { File(it, "src/app/tubehaus/ui/SettingsScreen.kt") }
        .first { it.isFile }.readText()

    /** the categories of the rows, as they come in the list (one entry for each run of rows of one category) */
    private fun runs(): List<String> {
        val body = code.substring(code.indexOf("private fun SettingsRows("))
        val cats = Regex("""r\.(row|group)\("([a-z]+)"""").findAll(body).map { it.groupValues[2] }.toList()
        return cats.fold(mutableListOf()) { out, c -> if (out.lastOrNull() != c) out += c; out }
    }

    @Test fun eachCategoryIsOneGroup() {
        val twice = runs().groupingBy { it }.eachCount().filterValues { it > 1 }
        assertEquals("categories whose rows are in more than one place", emptyMap<String, Int>(), twice)
    }

    @Test fun theListGoesInTheMenusOrder() {
        val menu = Regex("""Cat\("([a-z]+)"""").findAll(code).map { it.groupValues[1] }.distinct().toList()
        assertEquals(menu, runs().distinct())
    }
}
