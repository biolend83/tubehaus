package app.tubehaus.ui

import androidx.compose.ui.unit.Dp
import app.tubehaus.engine.Diag
import kotlinx.coroutines.CoroutineExceptionHandler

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
