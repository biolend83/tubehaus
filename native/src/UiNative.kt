package app.tubehaus.ui

import app.tubehaus.engine.Diag
import kotlinx.coroutines.CoroutineExceptionHandler

// What the engine borrows from the app's screens (common/src/app/tubehaus/ui), for the C library without them.

/** a failed background task is noted, not thrown (Safe.kt in the app) */
val Quiet = CoroutineExceptionHandler { _, e -> Diag.note("task", e) }
