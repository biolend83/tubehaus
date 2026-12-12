package app.tubehaus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Sys
import app.tubehaus.engine.TvAccount
import kotlinx.coroutines.delay

/** Signing in the TV way: a code to type in at youtube.com/activate. Kept quiet, in a corner of About. */
@Composable
fun TvLoginDialog(app: AppState, onClose: () -> Unit) {
    var signedIn by remember { mutableStateOf(TvAccount.signedIn) }
    var code by remember { mutableStateOf<TvAccount.Code?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableStateOf(0) }
    if (!signedIn) LaunchedEffect(round) {
        err = null; code = null
        val c = try { TvAccount.start() } catch (e: Exception) { err = e.message ?: "Couldn't get a code."; return@LaunchedEffect }
        code = c
        while (Sys.nowMs() < c.untilMs) {
            delay(c.intervalMs)
            try { if (TvAccount.poll(c)) { signedIn = true; return@LaunchedEffect } }
            catch (e: Exception) { err = e.message; return@LaunchedEffect }
        }
        err = "The code ran out. Get a new one."
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("YouTube account") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    signedIn -> Text("Signed in. Videos YouTube holds back with \"Sign in to confirm you're not a bot\" play through this account.")
                    err != null -> Text(err!!, color = MaterialTheme.colorScheme.error)
                    code == null -> CircularProgressIndicator()
                    else -> {
                        Text("On your phone or computer, open")
                        Text(code!!.url.removePrefix("https://"), fontWeight = FontWeight.Bold)
                        Text("and enter")
                        Text(code!!.user, fontSize = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                    }
                }
                if (!signedIn) Text("Use a second account if you can: YouTube may limit accounts used in apps it didn't make.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            when {
                signedIn -> TextButton({ TvAccount.signOut(); signedIn = false; round++ }) { Text("Sign out") }
                err != null -> TextButton({ round++ }) { Text("New code") }
                else -> {}
            }
        },
        dismissButton = { TextButton(onClose) { Text("Close") } },
    )
}
