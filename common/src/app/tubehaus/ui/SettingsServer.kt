package app.tubehaus.ui

import app.tubehaus.data.RecSync
import app.tubehaus.data.Settings
import app.tubehaus.engine.Net
import app.tubehaus.engine.Sys
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState

/** Not connected: one line that opens [ServerDialog]. Connected: where, how the last sync went, sync now, disconnect. */
@Composable
internal fun ServerItems(app: AppState, open: () -> Unit) {
    val s by app.store.settings.state.collectAsState()
    val problem by app.sync.problem.collectAsState()
    val at by app.sync.syncedAt.collectAsState()
    var adding by remember { mutableStateOf(false) }
    if (s.server.isEmpty()) {
        SItem(tr("Connect to a TubeHaus server"),
            tr("Share subscriptions, history and playlists with TubeHaus on your own server and your other devices"), open)
        return
    }
    Column {
        if (s.serverPublic) {
            // a public instance: it plays the videos, nothing to sync
            SItem(tr("Connected to {s}").replace("{s}", s.server.substringAfter("://")),
                tr("A public instance: videos come through it, your library stays on this device"), open)
            ShareLinks(app, s)
            SItem(tr("Disconnect"), tr("Videos come straight from YouTube to this device again")) { app.sync.disconnect() }
            return@Column
        }
        val status = when {
            !problem.isNullOrEmpty() -> serverProblem(problem!!)
            at > 0 -> tr("Synced at {t}").replace("{t}", Sys.shortTime(at))
            else -> tr("Syncing…")
        }
        SItem(tr("Connected to {s}").replace("{s}", s.server.substringAfter("://")), status, open)
        Toggle(tr("Play videos through the server"),
            if (RecSync.on(s)) tr("Off: videos come straight from YouTube to this device, and the server keeps your library and recommendations in sync")
            else tr("Off: videos come straight from YouTube to this device, and the server keeps only your library in sync"), s.serverPlayback) { b ->
            app.store.settings.update { it.copy(serverPlayback = b) }
        }
        RecItems(app, s)
        ShareLinks(app, s)
        SItem(tr("Sync now"), tr("Changes on this device go to the server within seconds; changes elsewhere arrive when the app opens and every few minutes")) {
            app.sync.syncNow()
        }
        SItem(tr("Disconnect"), tr("This device keeps its copy of the library")) { app.sync.disconnect() }
        // another account on the server (#437): a person of its own on this device, with its own login, a tap apart
        SItem(tr("Another account"), tr("Add a person for it: each person here has their own server login, and the round letter at the top switches between them")) { adding = true }
    }
    if (adding) AddPersonDialog(app) { adding = false }
}

/** which address Share gives: the server's, or YouTube's own, which other apps know (#714) */
@Composable
private fun ShareLinks(app: AppState, s: Settings) {
    Toggle(tr("Share YouTube links"),
        tr("Shared videos, channels and playlists open on YouTube instead of your server, and other YouTube apps can take them"), s.shareYouTube) { b ->
        app.store.settings.update { it.copy(shareYouTube = b) }
    }
}

/** the account's Personal recommendations, on a server that has them (an older one: nothing shown) */
@Composable
private fun RecItems(app: AppState, s: Settings) {
    var rec by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(s.server) { rec = RecSync.get(app.store, app.sync) }
    if (rec == null) return
    // only the main profile belongs to the account, as its history does
    val main = s.profile.isEmpty()
    Toggle(tr("Personal recommendations"),
        if (main) tr("Learned on your server from what you watch on all your devices, and used here too. Off: this device learns on its own")
        else tr("Only with the main profile"), s.recHome, enabled = main) { b ->
        app.updateRecommendations(home = b)
    }
    if (main && s.recHome) Toggle(tr("Home from the server"),
        tr("Home shows the list your server makes, as on its web page. If it doesn't answer, this device makes its own"), s.serverHome) { b ->
        app.store.settings.update { it.copy(serverHome = b) }
        app.rec.clearCache(); forgetHome(); forgetTvHome()
    }
}

internal fun AppState.updateRecommendations(home: Boolean? = null, learn: Boolean? = null) {
    val owner = first
    val person = owner.store.people.value.current
    owner.scope.launch {
        if (owner.store.people.value.current != person) return@launch
        if (!RecSync.set(owner.store, owner.sync, learn = learn, home = home)) owner.toast(tr("Couldn't change it on the server"))
    }
}

internal fun serverProblem(code: String) = when (code) {
    "address" -> tr("That doesn't look like a web address")
    "login" -> tr("The user name or password is wrong")
    "public" -> tr("This is a public instance: it keeps libraries in each browser, so there is nothing to sync")
    "publicLogin" -> tr("This is a public instance: sign in with the user name and password of your account on its website")
    "notTubeHaus" -> tr("No TubeHaus server answered there")
    "noBrowserSignIn" -> tr("This server has no accounts, or is older than 1.6.5: use the user name and password")
    "expired" -> tr("Nobody pressed Allow in time. Try again")
    "cert" -> tr("The server's certificate isn't trusted. Add its CA certificate with Add certificate")
    "badId" -> tr("Something went wrong")
    else -> tr("Couldn't reach the server") + (code.substringAfter("network: ", "").takeIf { it.isNotEmpty() }?.let { "\n($it)" } ?: "")
}

@Composable
internal fun ServerDialog(app: AppState, close: () -> Unit) {
    val s = app.store.settings.value
    var address by remember { mutableStateOf(s.server) }
    var user by remember { mutableStateOf(s.serverUser) }
    var pass by remember { mutableStateOf(s.serverPass) }
    var extra by remember { mutableStateOf(s.serverHeaders) }
    var showExtra by remember { mutableStateOf(s.serverHeaders.isNotBlank()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var browser by remember { mutableStateOf<Pair<String, String>?>(null) }      // the page and its code, while waiting
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(tr("TubeHaus server")) },
        text = {
            // scrolls: on a TV the browser sign-in (single sign-on, nothing to type with the remote) is further down (#185)
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("The address of your TubeHaus server (the web version). Your subscriptions, history and playlists from here are added to it, and from then on both stay the same."),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(address, { address = it.trim() }, Modifier.fillMaxWidth().padding(top = 8.dp).tvField(), singleLine = true,
                    placeholder = { Text("tube.example.com") }, keyboardOptions = NextField)
                Text(tr("If the server asks for a login:"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth().tvField(), singleLine = true, placeholder = { Text(tr("User name")) },
                    keyboardOptions = NextField)
                PasswordField(app, pass, { pass = it }, Modifier.fillMaxWidth().padding(top = 4.dp))
                // a proxy in front of the server with its own sign-in (Cloudflare Access, ...) wants headers of its own
                if (!showExtra) TextButton(onClick = { showExtra = true }, modifier = Modifier.padding(top = 4.dp)) { Text(tr("Extra headers")) }
                else {
                    Text(tr("Extra headers, sent with every request to the server. One a line, Name: value"),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                    OutlinedTextField(extra, { extra = it }, Modifier.fillMaxWidth().padding(top = 4.dp).tvField(), minLines = 2, maxLines = 5,
                        textStyle = MaterialTheme.typography.bodySmall,
                        placeholder = { Text("CF-Access-Client-Id: …\nCF-Access-Client-Secret: …", style = MaterialTheme.typography.bodySmall) },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                }
                if (Net.customCerts) {
                val live = app.store.settings.state.collectAsState().value
                Text(tr("Custom certificates (internal / local SSL):"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                Text(tr("{n} certificate(s) trusted for this server").replace("{n}", live.serverCerts.size.toString()),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp))
                Row(Modifier.padding(top = 4.dp)) {
                    TextButton(onClick = {
                        app.platform.openTextFile { text ->
                            if (text != null && text.isNotBlank()) {
                                app.store.settings.update { it.copy(serverCerts = it.serverCerts + text) }
                                app.toast(tr("Certificate added"))
                            }
                        }
                    }) { Text(tr("Add certificate")) }
                    if (live.serverCerts.isNotEmpty()) TextButton(onClick = {
                        app.store.settings.update { it.copy(serverCerts = emptyList()) }
                        app.toast(tr("Certificates cleared"))
                    }) { Text(tr("Clear")) }
                }
                }
                Text(tr("Or, for single sign-on (Authentik, ...) or to type nothing here:"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                val b = browser
                if (b == null) {
                    TextButton(enabled = !busy && address.isNotBlank(), onClick = {
                        busy = true; error = null
                        job = app.scope.launch {
                            // (another person picked in another window ends it)
                            val e = try { app.sync.connectInBrowser(address, "TubeHaus " + tr("app"), extra.trim()) { url, code ->
                                browser = url to code
                                app.platform.openExternal(url)
                            } } finally { busy = false; browser = null }
                            if (e == null) { app.toast(tr("Connected: the library is shared with the server")); close() } else error = e
                        }
                    }) { Text(tr("Sign in with the browser")) }
                } else BrowserWait(app, b.first, b.second)
                error?.let { Text(serverProblem(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && address.isNotBlank(), onClick = {
                busy = true; error = null
                app.scope.launch {
                    val e = try { app.sync.connect(address, user, pass, extra.trim()) } finally { busy = false }
                    if (e == null) { app.toast(tr("Connected: the library is shared with the server")); close() } else error = e
                }
            }) { Text(if (busy) tr("Connecting…") else tr("Connect")) }
        },
        dismissButton = { TextButton(enabled = !busy || browser != null, onClick = { job?.cancel(); close() }) { Text(tr("Cancel")) } },
    )
}

/** while the browser sign-in waits: the page to open and the code the page may ask for */
@Composable
internal fun BrowserWait(app: AppState, url: String, code: String) {
    Text(tr("Sign in on the page that opened and press Allow. On a TV, open this on your phone:"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(url, style = MaterialTheme.typography.bodySmall, color = Blue, modifier = Modifier.padding(top = 4.dp))
    }
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 4.dp)) {
        Text(tr("Code") + ": " + code, style = MaterialTheme.typography.titleMedium, modifier = Modifier.align(Alignment.CenterVertically))
        // the page often asks for the code to be typed (#619); only the code itself: its box takes nine
        // characters, so "Code: " pasted along would cut it short. A TV has nothing to paste it into
        if (!app.platform.tv) TextButton(onClick = {
            clip.setText(androidx.compose.ui.text.AnnotatedString(code))
            app.toast(tr("Copied"))
        }) { Text(tr("Copy code")) }
    }
}

/**
 * A password box that takes keys as typed: on the desktop the input method is off while it has
 * the focus (with a Korean one on, a letter only arrived with the next key), and phones show
 * their password keyboard, without suggestions.
 */
@Composable
private fun PasswordField(app: AppState, value: String, onChange: (String) -> Unit, modifier: Modifier) {
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused) {
        // after the text field has started its own input, which turns the input method back on
        if (focused) { delay(80); app.platform.plainKeys(true) } else app.platform.plainKeys(false)
    }
    DisposableEffect(Unit) { onDispose { app.platform.plainKeys(false) } }
    OutlinedTextField(value, onChange, modifier.tvField().onFocusChanged { focused = it.isFocused }, singleLine = true,
        placeholder = { Text(tr("Password")) }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
}
