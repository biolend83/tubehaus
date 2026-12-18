package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.Dp
import app.tubehaus.engine.Diag
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.plus

/*
 * Guards against the two ways a small slip used to close the whole app.
 *
 * 1. coerceIn with its ends the wrong way round throws. Sizes measured before a layout settles (0 wide, a bar
 *    taller than its room, an empty list's lastIndex) make that happen now and then, so in this package
 *    coerceIn never throws: with the ends crossed it gives the lower one. In every other case it is Kotlin's.
 *    (Declarations in the same package win over Kotlin's default imports.)
 */
fun Int.coerceIn(minimumValue: Int, maximumValue: Int): Int =
    if (maximumValue < minimumValue || this < minimumValue) minimumValue else if (this > maximumValue) maximumValue else this
fun Long.coerceIn(minimumValue: Long, maximumValue: Long): Long =
    if (maximumValue < minimumValue || this < minimumValue) minimumValue else if (this > maximumValue) maximumValue else this
fun Float.coerceIn(minimumValue: Float, maximumValue: Float): Float =
    if (maximumValue < minimumValue || this < minimumValue) minimumValue else if (this > maximumValue) maximumValue else this
fun Double.coerceIn(minimumValue: Double, maximumValue: Double): Double =
    if (maximumValue < minimumValue || this < minimumValue) minimumValue else if (this > maximumValue) maximumValue else this
fun Dp.coerceIn(minimumValue: Dp, maximumValue: Dp): Dp =
    if (maximumValue < minimumValue || this < minimumValue) minimumValue else if (this > maximumValue) maximumValue else this

/*
 * 2. An error in background work (a page that failed to load, a sync that broke off) ended the app. Every
 *    coroutine scope of the app carries this: the error is written to the error log and the app carries on.
 */
val Quiet = CoroutineExceptionHandler { _, e -> Diag.note("task", e) }

/**
 * A composable's own scope, ended when it leaves the screen: use this, not rememberCoroutineScope { Quiet }. There
 * an error is logged too, but it also ends the scope and, above it, the window's recomposer: nothing is drawn again
 * until the app is restarted (#516). Here only the work that failed ends.
 */
@Composable
fun rememberQuietScope(): CoroutineScope {
    val scope = rememberCoroutineScope { Quiet }
    return remember(scope) { scope + SupervisorJob(scope.coroutineContext.job) }
}
