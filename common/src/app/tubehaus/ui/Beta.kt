package app.tubehaus.ui

import androidx.compose.runtime.Composable

/** the supporter preview's gate, open since 3.0.0 went out to everyone */
@Composable
fun BetaGate(content: @Composable () -> Unit) {
    content()
}
