package app.tubehaus.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import app.tubehaus.engine.Sys
import app.tubehaus.data.Settings

const val KOFI_URL = "https://ko-fi.com/tubehaus_official"
/** the thank-you list (Settings → About), kept with the source so a new name needs no new version */
const val SUPPORTERS_URL = "https://github.com/biolend83/tubehaus/blob/main/SUPPORTERS.md"
private const val MONTH_MS = 30L * 24 * 3600 * 1000
private const val LATER_MS = 2L * 24 * 3600 * 1000

/** the first time the app opens, then once a month: a word asking for support on Ko-fi ("Don't show again" ends it) */
fun kofiDue(s: Settings): Boolean = !s.kofiNever && Sys.nowMs() - s.kofiShown > MONTH_MS

@Composable
fun KofiDialog(app: AppState, close: () -> Unit) {
    // Later (or closed): again in 2 days; supported: in a month
    fun seen(never: Boolean = false, later: Boolean = false) {
        val at = if (later) Sys.nowMs() - MONTH_MS + LATER_MS else Sys.nowMs()
        app.store.settings.update { it.copy(kofiShown = at, kofiNever = it.kofiNever || never) }
        close()
    }
    AlertDialog(
        onDismissRequest = { seen(later = true) },
        title = { Text(tr("Support TubeHaus")) },
        text = { Text(tr("TubeHaus is free, with no ads and no tracking, made by one person. If it's useful to you, a coffee on Ko-fi keeps it going.")) },
        confirmButton = { Button(onClick = { app.platform.openExternal(KOFI_URL); seen() }) { Text(tr("Support on Ko-fi")) } },
        dismissButton = {
            TextButton(onClick = { seen(never = true) }) { Text(tr("Don't show again")) }
            TextButton(onClick = { seen(later = true) }) { Text(tr("Later")) }
        },
    )
}
