package app.tubehaus.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.ranges.coerceIn as kotlinCoerceIn

// in the UI package coerceIn never throws: ends the wrong way round (a list with no rows, a bar taller than
// its room) give the lower end; otherwise it is Kotlin's
class SafeTest {
    @Test fun crossedEndsGiveTheLowerOne() {
        assertEquals(0, 5.coerceIn(0, -1))
        assertEquals(0L, 5L.coerceIn(0L, -1L))
        assertEquals(-3f, 2f.coerceIn(-3f, -8f))
        assertEquals(10.dp, 4.dp.coerceIn(10.dp, 0.dp))
    }

    @Test fun otherwiseAsKotlin() {
        for (x in -3..12) assertEquals(x.kotlinCoerceIn(0, 9), x.coerceIn(0, 9))
        assertEquals(0.5f, 0.5f.coerceIn(0f, 1f))
        assertEquals(1f, 7f.coerceIn(0f, 1f))
    }
}
