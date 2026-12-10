package app.tubehaus.ui

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A newer version is out: get it now, later, or never for this one. */
@Composable
internal fun UpdateDialog(app: AppState, r: app.tubehaus.engine.Remote.Release) {
    // the download in the app (Android): null before it starts, then 0..1
    var got by remember { mutableStateOf<Float?>(null) }
    var failed by remember { mutableStateOf(false) }
    // a TV remote starts on "Update now": nothing in the box had the focus, so the remote couldn't reach it (#167)
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { repeat(5) { delay(120); if (runCatching { first.requestFocus() }.isSuccess) return@LaunchedEffect } }
    AlertDialog(
        onDismissRequest = { if (got == null) app.update = null },
        title = { Text(tr("TubeHaus {v} is out").replace("{v}", r.version)) },
        text = {
            Column {
                Text(tr("You have {v}.").replace("{v}", VERSION) + " " + tr(r.download?.let { "Download it and install it over this one; your library stays." } ?: "Pick the file for your system on the release page."))
                if (r.notes.isNotEmpty()) {
                    Text(tr("What's new"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                    // focusable: a TV remote can reach the notes and scroll them
                    Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()).focusable()) { NoteLines(r.notes) }
                }
                got?.let { p ->
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
                    Text(if (p >= 1f) tr("Opening the installer...") else "${(p * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                }
                if (failed) Text(tr("The download failed. Opening the release page instead."), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = got == null, modifier = Modifier.focusRequester(first), onClick = {
                val url = r.download
                val inApp = url != null && app.platform.installUpdate(url, { got = it }) { ok ->
                    if (ok) app.update = null else { failed = true; app.platform.openExternal(r.page); app.update = null }
                }
                if (inApp) got = 0f else { app.platform.openExternal(url ?: r.page); app.update = null }
            }) { Text(tr(if (r.download != null && (app.platform.name == "android" || r.download.endsWith(".msi"))) "Update now" else "Download")) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { app.store.settings.update { it.copy(skipVersion = r.version) }; app.update = null }) { Text(tr("Skip this version")) }
                TextButton(onClick = { app.update = null }) { Text(tr("Later")) }
            }
        },
    )
}

/** Once ever: an invitation to the Discord server */
@Composable
internal fun DiscordDialog(app: AppState) {
    val done = { app.discord = false; app.store.settings.update { it.copy(discordAsked = true) } }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { repeat(5) { delay(120); if (runCatching { first.requestFocus() }.isSuccess) return@LaunchedEffect } }
    AlertDialog(
        onDismissRequest = done,
        icon = { Icon(Sym.Comment.outline, null) },
        title = { Text(tr("Join us on Discord")) },
        text = { Text(tr("TubeHaus has a Discord server: ask for help, report a bug, suggest a feature and hear about new versions first. It's still small, so what you say there shapes the app.")) },
        confirmButton = { TextButton(onClick = { done(); app.platform.openExternal(DISCORD) }) { Text(tr("Join")) } },
        dismissButton = { TextButton(onClick = done, modifier = Modifier.focusRequester(first)) { Text(tr("No thanks")) } },
    )
}

/** The app closed on an error last time: what ended it, to copy into a bug report */
@Composable
internal fun CrashDialog(app: AppState, report: String) {
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = { app.crash = null },
        icon = { Icon(Sym.Comment.outline, null) },
        title = { Text(tr("TubeHaus closed unexpectedly")) },
        text = { Text(tr("Last time TubeHaus closed on an error. Copy the report and paste it into a bug report on GitHub or Discord, so it can be fixed.")) },
        confirmButton = { TextButton(onClick = { clip.setText(androidx.compose.ui.text.AnnotatedString(report)); app.crash = null; app.toast(tr("Copied")) }) { Text(tr("Copy report")) } },
        dismissButton = { TextButton(onClick = { app.crash = null }) { Text(tr("No thanks")) } },
    )
}

/** files picked to import: what they hold, added only on Import (a file read as the wrong kind shows here first) */
@Composable
internal fun ImportAskDialog(ask: ImportAsk) {
    AlertDialog(
        onDismissRequest = { ask.answer(false) },
        title = { Text(tr("Import")) },
        text = {
            Column {
                Text(ask.from, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp))
                for (l in ask.lines) Text(l, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 2.dp))
            }
        },
        confirmButton = { TextButton(onClick = { ask.answer(true) }) { Text(tr("Import")) } },
        dismissButton = { TextButton(onClick = { ask.answer(false) }) { Text(tr("Cancel")) } },
    )
}

/** Settings → Wellbeing: time for a break, or today's amount reached */
@Composable
internal fun ReminderDialog(app: AppState, msg: String) {
    AlertDialog(
        onDismissRequest = { app.reminder = null },
        icon = { Icon(Sym.Wellbeing.outline, null) },
        title = { Text(tr("Wellbeing")) },
        text = { Text(msg) },
        confirmButton = { TextButton(onClick = { app.reminder = null }) { Text(tr("OK")) } },
        dismissButton = { TextButton(onClick = { app.reminder = null; app.go(Screen.Stats) }) { Text(tr("Watch time")) } },
    )
}
