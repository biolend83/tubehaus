package app.tubehaus.ui

import app.tubehaus.engine.Sys
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.Transfer
import app.tubehaus.engine.Video
import app.tubehaus.engine.sha256
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/*
 * Nearby devices (Settings → Nearby devices, off until turned on): the TubeHaus apps on the same Wi-Fi
 * find each other and say what they are playing. From here you can carry on with what the TV is
 * playing, send the video you're watching to the computer, or use the phone as the TV's remote.
 * Everything stays on the home network (UDP to the other devices, nothing over the internet), and a
 * device only obeys another after you allowed that one on it, once.
 */

data class NearNow(val id: String, val title: String, val author: String, val posMs: Long, val lenMs: Long, val playing: Boolean)
data class NearDevice(val id: String, val name: String, val kind: String, val host: String, val port: Int, val now: NearNow?, val seenAt: Long)

/** what a platform supplies for it (Android and the desktop: cast/Lan.kt; iPhone and iPad: NearIos.kt) */
interface Nearby {
    /** the devices heard lately (not this one) */
    val devices: StateFlow<List<NearDevice>>
    /** starts listening and saying hello; [message] gets the commands sent here, from a background thread */
    fun start(id: String, name: String, kind: String, message: (fromId: String, fromName: String, msg: Map<String, String>) -> Unit)
    fun stop()
    /** what this device plays now, sent with its next hello */
    fun announce(now: NearNow?)
    fun send(to: NearDevice, msg: Map<String, String>)
    /**
     * Library sync (#242): a one-time door on this device for one other device that knows [token]. It hands over
     * [mine] and gets theirs, given to [got] (null: nobody came within a minute). The port, or -1 when it can't open.
     */
    fun openDoor(token: String, mine: ByteArray, got: (ByteArray?) -> Unit): Int = -1
    /** the other side of [openDoor]: hands [mine] to [host]:[port] and returns what it hands back (null: it failed) */
    fun knock(host: String, port: Int, token: String, mine: ByteArray): ByteArray? = null
}

class NearbyHub(private val app: AppState) {
    private val net get() = app.platform.nearby
    private var running = false
    private var job: Job? = null
    private var beats = 0
    /** a device not allowed yet asked for something: the question shown, and what it asked */
    var asking by mutableStateOf<Pair<String, String>?>(null)
    private var pending: Map<String, String>? = null
    /** what the device asking wants is a library sync, not the player */
    val askingSync get() = pending?.get("c") == "libsync"
    private val none = MutableStateFlow<List<NearDevice>>(emptyList())
    val devices: StateFlow<List<NearDevice>> get() = net?.devices ?: none

    val available get() = net != null

    fun myId(): String {
        val s = app.store.settings.value
        if (s.nearId.isNotEmpty()) return s.nearId
        val id = (1..12).map { "0123456789abcdef"[Random.nextInt(16)] }.joinToString("")
        app.store.settings.update { it.copy(nearId = id) }
        return id
    }

    fun kind() = when {
        app.platform.tv -> "tv"
        app.platform.name == "desktop" -> "pc"
        app.platform.name == "ios" -> "tablet"
        else -> "phone"
    }

    fun myName(): String {
        val s = app.store.settings.value
        if (s.nearName.isNotEmpty()) return s.nearName
        val base = when (kind()) { "tv" -> "TV"; "pc" -> "PC"; "tablet" -> "iPad"; else -> "Phone" }
        return base + " · " + myId().take(4).uppercase()
    }

    fun sync(on: Boolean) {
        if (on == running || (on && !app.scope.isActive)) return
        val n = net ?: return
        running = on
        if (!on) { job?.cancel(); n.stop(); return }
        n.start(myId(), myName(), kind()) { fromId, fromName, msg -> app.scope.launch { received(fromId, fromName, msg) } }
        job = app.scope.launch {
            while (true) {
                val v = app.playback.video
                val st = app.player.state.value
                n.announce(if (v == null || app.playback.music) null else NearNow(v.id, v.title, v.author, st.positionMs, st.durationMs, st.playing))
                if (++beats % 24 == 3) runCatching { phraseRound() }
                delay(2500)
            }
        }
    }

    // ---- the sync phrase: devices that know the same one sync without asking (and without an account) ----

    private fun phrase() = app.store.settings.value.syncPhrase.trim().lowercase().replace(Regex("\\s+"), " ")

    /** proof of knowing the phrase, for this [nonce] only (the phrase itself never goes over the Wi-Fi) */
    private fun proof(nonce: String): String {
        val p = phrase()
        return sha256((p + "\u0000" + nonce).encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }.take(32)
    }

    private fun nonce() = (1..20).map { "0123456789abcdefghijklmnopqrstuvwxyz"[Random.nextInt(36)] }.joinToString("")

    /** nonces already answered (a copied message isn't let in twice) */
    private val usedNonces = HashSet<String>()
    /** device → when it was last synced by the phrase (ms) */
    private val phraseSynced = HashMap<String, Long>()
    /** devices known to share the phrase */
    private val mates = HashSet<String>()

    private fun proved(m: Map<String, String>): Boolean {
        val n = m["pn"] ?: return false
        if (phrase().isEmpty() || m["pf"] != proof(n) || n in usedNonces) return false
        usedNonces += n
        return true
    }

    /** about once a minute: a device seen that may share the phrase is asked (only the smaller id asks, so one sync at a time) */
    private fun phraseRound() {
        if (phrase().isEmpty() || syncing) return
        val now = Sys.nowMs()
        for (d in devices.value) {
            if (d.id >= myId()) continue
            if (now - (phraseSynced[d.id] ?: 0L) < 30 * 60_000L) continue
            val n = nonce()
            send(d, "phrase", mapOf("pn" to n, "pf" to proof(n)))
            phraseSynced[d.id] = now
        }
    }

    private fun received(fromId: String, fromName: String, msg: Map<String, String>) {
        // the sync phrase: answered without asking, and only when it matches (anything else is let go quietly)
        when (msg["c"]) {
            "phrase" -> {
                if (!proved(msg)) return
                mates += fromId
                val d = devices.value.firstOrNull { it.id == fromId } ?: return
                val n = nonce()
                send(d, "phrase-ok", mapOf("pn" to n, "pf" to proof(n)))
                return
            }
            "phrase-ok" -> {
                if (!proved(msg)) return
                mates += fromId
                devices.value.firstOrNull { it.id == fromId }?.let { syncLibrary(it, quiet = true) }
                return
            }
            "libsync" -> if (fromId in mates && proved(msg)) { obey(msg, fromId, quiet = true); return }
        }
        if (fromId !in app.store.settings.value.nearAllowed) {
            pending = msg
            asking = fromId to fromName
            return
        }
        obey(msg, fromId)
    }

    fun answer(allow: Boolean) {
        val (id, _) = asking ?: return
        asking = null
        val msg = pending
        pending = null
        if (!allow) return
        app.store.settings.update { it.copy(nearAllowed = (it.nearAllowed + id).distinct()) }
        msg?.let { obey(it, id) }
    }

    private fun obey(m: Map<String, String>, from: String, quiet: Boolean = false) {
        val p = app.player
        when (m["c"]) {
            "libsync" -> {
                val d = devices.value.firstOrNull { it.id == from } ?: return
                val port = m["port"]?.toIntOrNull() ?: return
                val token = m["token"] ?: return
                val owner = app.first
                val person = owner.store.people.value.current
                owner.scope.launch {
                    if (owner.store.people.value.current == person) {
                        owner.near.syncWith(d, quiet) { mine -> owner.platform.nearby?.knock(d.host, port, token, mine) }
                    }
                }
            }
            "open" -> {
                val id = m["v"] ?: return
                if (!app.kidsAllow(m["ch"] ?: "")) return
                app.playback.open(Video(id, m["vt"] ?: "", m["va"] ?: "", m["ch"] ?: ""), startSec = (m["vp"]?.toLongOrNull() ?: 0L) / 1000)
                app.go(Screen.Watch(id))
            }
            "toggle" -> if (p.state.value.playing) p.pause() else p.play()
            "pause" -> p.pause()
            "play" -> p.play()
            "seek" -> m["vp"]?.toLongOrNull()?.let { p.seekTo(it.coerceAtLeast(0)) }
            "next" -> app.playback.skipNext()
        }
    }

    fun send(to: NearDevice, c: String, extra: Map<String, String> = emptyMap()) {
        net?.send(to, mapOf("c" to c) + extra)
    }

    /** plays [v] there from [posMs], and pauses it here */
    fun sendVideo(to: NearDevice, v: Video, posMs: Long) {
        send(to, "open", mapOf("v" to v.id, "vt" to v.title, "va" to v.author, "ch" to v.channelId, "vp" to "$posMs"))
        app.player.pause()
        app.toast(tr("Sent to {d}").replace("{d}", to.name))
    }

    /** a library sync running (one at a time) */
    var syncing by mutableStateOf(false)
        private set

    /**
     * Library sync with [d] (#242): both devices end up with everything either had (subscriptions, history and
     * where each video was left, playlists, likes, Watch later, groups). Nothing is removed on either side. It
     * goes straight from one device to the other over the Wi-Fi, no server; [d] asks before it lets this one in.
     */
    fun syncLibrary(d: NearDevice, quiet: Boolean = false) {
        // The exchange, unlike discovery, belongs to the device's library.
        if (app.extra) return app.first.near.syncLibrary(d, quiet)
        val n = net ?: return
        if (syncing) return
        val token = (1..24).map { "0123456789abcdefghijklmnopqrstuvwxyz"[Random.nextInt(36)] }.joinToString("")
        syncing = true
        val person = app.store.people.value.current
        val lib = app.store.lib.value
        app.scope.launch {
            val mine = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Transfer.exportFile(lib, "tubehaus").second }
            // (opening a socket isn't for Android's main thread)
            val port = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { n.openDoor(token, mine) { theirs -> app.scope.launch { finish(d, person, theirs, quiet) } } }
            val n2 = nonce()
            val doorPort = port
            if (doorPort < 0) { syncing = false; if (!quiet) app.toast(tr("Couldn't sync the library")); return@launch }
            send(d, "libsync", mapOf("port" to "$doorPort", "token" to token) + if (quiet) mapOf("pn" to n2, "pf" to proof(n2)) else emptyMap())
            if (!quiet) app.toast(tr("Syncing with {d}. Allow it there if it asks").replace("{d}", d.name))
        }
    }

    /** the answering side: hands over this library and takes theirs */
    private suspend fun syncWith(d: NearDevice, quiet: Boolean = false, knock: (ByteArray) -> ByteArray?) {
        if (syncing) return
        syncing = true
        val person = app.store.people.value.current
        val lib = app.store.lib.value
        val theirs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            knock(Transfer.exportFile(lib, "tubehaus").second)
        }
        finish(d, person, theirs, quiet)
    }

    /** [person]: whose library went over (another one picked since: what came back isn't for them) */
    private suspend fun finish(d: NearDevice, person: String, theirs: ByteArray?, quiet: Boolean = false) {
        try {
            if (theirs == null) { if (!quiet) app.toast(tr("Couldn't sync the library")); return }
            val came = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Transfer.parse(theirs.decodeToString()) }
            if (app.store.people.value.current != person) return
            val r = Transfer.merge(app.store, came)
            if (quiet) phraseSynced[d.id] = Sys.nowMs()
            // by the phrase: said only when something came over
            if (!quiet || r.subs + r.hist + r.playlists > 0) app.toast(tr("Synced with {d}: {s} subscriptions, {h} watched videos, {p} playlists added")
                .replace("{d}", d.name).replace("{s}", "${r.subs}").replace("{h}", "${r.hist}").replace("{p}", "${r.playlists}"))
        } catch (e: Exception) {
            if (!quiet) app.toast(tr("Couldn't sync the library"))
        } finally { syncing = false }
    }

    /** carries on here with what [d] plays, and pauses it there */
    fun takeOver(d: NearDevice) {
        val now = d.now ?: return
        send(d, "pause")
        app.playback.open(Video(now.id, now.title, now.author), startSec = now.posMs / 1000)
        app.go(Screen.Watch(now.id))
    }
}

/** at the top of both apps: starts or stops it with the setting, and asks before obeying a new device */
@Composable
fun NearbyAsk(app: AppState) {
    val s = app.store.settings.state.collectAsState().value
    val on = s.nearby
    LaunchedEffect(on) { app.near.sync(on) }
    // through the server: a TV connected to one always waits there for videos, another device when Nearby devices is on
    LaunchedEffect(on, s.server, s.serverUser, s.serverPass, s.serverToken, s.serverHeaders, s.castFromAll) {
        app.serverCast.receive(app.serverCast.available && (app.platform.tv || on))
    }
    val ask = app.near.asking ?: return
    AlertDialog(
        onDismissRequest = { app.near.answer(false) },
        icon = { Icon(Sym.Cast.outline, null) },
        title = { Text(tr("Allow {d}?").replace("{d}", ask.second)) },
        text = { Text(if (app.near.askingSync) tr("This device on your Wi-Fi wants to sync its library with this one: both get everything either has. Allow it from now on?")
            else tr("This device on your Wi-Fi wants to play videos and control the player here. Allow it from now on?")) },
        confirmButton = { TextButton(onClick = { app.near.answer(true) }) { Text(tr("Allow")) } },
        dismissButton = { TextButton(onClick = { app.near.answer(false) }) { Text(tr("Don't allow")) } },
    )
}

private fun kindIcon(kind: String) = when (kind) { "tv" -> Sym.LiveTv; "pc" -> Sym.GridView; else -> Sym.PlayCircle }

/** on Home: what the other devices are playing, to carry on here or to steer from here */
@Composable
fun NearbyBanner(app: AppState) {
    if (!app.store.settings.state.collectAsState().value.nearby) return
    val list by app.near.devices.collectAsState()
    val playing = list.filter { it.now != null && it.now.id != app.playback.video?.id }
    var remote by androidx.compose.runtime.remember { mutableStateOf<NearDevice?>(null) }
    val c = MaterialTheme.colorScheme
    val phone = LocalCompact.current
    for (d in playing.take(2)) {
        val now = d.now ?: continue
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (phone) 12.dp else 0.dp, vertical = 6.dp).clip(Round(20.dp))
                .background(c.surfaceContainerHigh).padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Img(Video(now.id, now.title).thumb, Modifier.size(96.dp, 54.dp).clip(Round(12.dp)))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(kindIcon(d.kind).outline, null, Modifier.size(15.dp), tint = accent)
                    Spacer(Modifier.width(5.dp))
                    Text(tr("Playing on {d}").replace("{d}", d.name), style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1)
                }
                Text(now.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // "1:02 / 3:45" in every language: right to left the two times swapped places (#390)
                Text(durationMs(now.posMs) + " / " + durationMs(now.lenMs), style = MaterialTheme.typography.labelSmall.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr), color = c.onSurfaceVariant)
            }
            if (!phone) OutlinedButton(onClick = { remote = d }, modifier = Modifier.padding(end = 8.dp)) { Text(tr("Remote")) }
            Button(onClick = { app.near.takeOver(d) }) { Text(tr("Watch here")) }
        }
        if (phone) TextButton(onClick = { remote = d }, modifier = Modifier.padding(start = 12.dp)) { Text(tr("Use as remote")) }
    }
    remote?.let { d -> RemoteDialog(app, d.id) { remote = null } }
}

/** the other device's player, steered from here */
@Composable
fun RemoteDialog(app: AppState, id: String, close: () -> Unit) {
    val list by app.near.devices.collectAsState()
    val d = list.firstOrNull { it.id == id }
    // the first command of a device waits there until someone presses Allow, which nobody sees from here (#114):
    // said when a press changed nothing for longer than two of its hellos
    val playing = d?.now?.playing
    var pressed by androidx.compose.runtime.remember { mutableStateOf(false) }
    var stuck by androidx.compose.runtime.remember { mutableStateOf(false) }
    LaunchedEffect(playing) { pressed = false; stuck = false }
    LaunchedEffect(pressed) { if (pressed) { delay(7000); stuck = true } }
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(kindIcon(d?.kind ?: "").outline, null) },
        title = { Text(d?.name ?: tr("Not found")) },
        text = {
            val now = d?.now
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (d == null) Text(tr("This device isn't answering. Is TubeHaus open on it, with Nearby devices on?"))
                else if (now == null) Text(tr("Nothing is playing there."))
                else {
                    Text(now.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    // the time, and back 10 s, play, forward 10 s, next, left to right in every language, as on the player (#390)
                    Text(durationMs(now.posMs) + " / " + durationMs(now.lenMs), style = MaterialTheme.typography.labelMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                    TimeLtr { Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalIconButton(onClick = { app.near.send(d, "seek", mapOf("vp" to "${now.posMs - 10_000}")) }) { Icon(Sym.Replay.outline, tr("Back 10 seconds")) }
                        FilledTonalIconButton(onClick = { app.near.send(d, "toggle"); pressed = true }, modifier = Modifier.size(56.dp)) {
                            Icon(if (now.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr("Play or pause"), Modifier.size(30.dp))
                        }
                        FilledTonalIconButton(onClick = { app.near.send(d, "seek", mapOf("vp" to "${now.posMs + 10_000}")) }) {
                            Icon(Sym.Replay.outline, tr("Forward 10 seconds"), Modifier.graphicsLayer { scaleX = -1f })
                        }
                        FilledTonalIconButton(onClick = { app.near.send(d, "next") }) { Icon(Sym.SkipNext.outline, tr("Next")) }
                    } }
                    if (stuck) Text(tr("Nothing happens? Allow this device on {d} if it asks there").replace("{d}", d.name), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 14.dp))
                }
            }
        },
        confirmButton = {
            if (d?.now != null) TextButton(onClick = { app.near.takeOver(d); close() }) { Text(tr("Watch here")) }
        },
        dismissButton = { TextButton(onClick = close) { Text(tr("Close")) } },
    )
}

/** under the video: send it to another device (it carries on there from here) */
@Composable
fun SendToDialog(app: AppState, v: Video, close: () -> Unit) {
    val list by app.near.devices.collectAsState()
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Sym.Cast.outline, null) },
        title = { Text(tr("Play on another device")) },
        text = {
            Column {
                if (list.isEmpty()) Text(tr("No other TubeHaus found on this Wi-Fi. Open TubeHaus there and turn on Nearby devices in its settings."))
                for (d in list) Row(
                    Modifier.fillMaxWidth().clip(Round(12.dp)).tvClickable(Round(12.dp)) {
                        app.near.sendVideo(d, v, app.player.state.value.positionMs); close()
                    }.padding(vertical = 10.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(kindIcon(d.kind).outline, null)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = MaterialTheme.typography.titleSmall)
                        Text(d.now?.title ?: tr("Nothing playing"), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(tr("Close")) } },
    )
}


/** Settings → Sync library: the other devices on this Wi-Fi, one tap to sync with one (#242) */
/** Settings → Sync phrase: the same words on each device, and they keep their libraries in step on this Wi-Fi */
@Composable
fun SyncPhraseDialog(app: AppState, close: () -> Unit) {
    var text by androidx.compose.runtime.remember { mutableStateOf(app.store.settings.value.syncPhrase) }
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Sym.Lock.outline, null) },
        title = { Text(tr("Sync phrase")) },
        text = {
            Column {
                Text(tr("Type the same phrase on each of your devices. When they are on the same Wi-Fi with Nearby devices on, they sync subscriptions, history, playlists, likes and Watch later by themselves, about every 30 minutes. No account and no server; the phrase itself is never sent."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
                androidx.compose.material3.OutlinedTextField(text, { text = it.take(80) }, singleLine = true, label = { Text(tr("Sync phrase")) },
                    modifier = Modifier.fillMaxWidth().tvField())
                Row {
                    TextButton(onClick = {
                        val w = listOf("amber", "birch", "cobalt", "delta", "ember", "fjord", "garnet", "harbor", "indigo", "juniper", "kestrel", "lumen",
                            "maple", "nectar", "orbit", "pebble", "quartz", "raven", "saffron", "tundra", "umber", "velvet", "willow", "zephyr")
                        text = (1..4).joinToString(" ") { w[Random.nextInt(w.size)] } + " " + Random.nextInt(10, 99)
                    }) { Text(tr("Make one")) }
                    if (app.store.settings.value.syncPhrase.isNotEmpty()) TextButton(onClick = {
                        app.store.settings.update { it.copy(syncPhrase = "") }; close()
                    }) { Text(tr("Turn off")) }
                }
                if (text.isNotBlank() && text.trim().length < 12) Text(tr("Use at least 12 characters, so others on this Wi-Fi can't guess it"),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = text.trim().length >= 12, onClick = {
                app.store.settings.update { it.copy(syncPhrase = text.trim(), nearby = true) }
                close()
            }) { Text(tr("Save")) }
        },
        dismissButton = { TextButton(onClick = close) { Text(tr("Cancel")) } },
    )
}

@Composable
fun SyncLibraryDialog(app: AppState, close: () -> Unit) {
    val list by app.near.devices.collectAsState()
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Sym.Cast.outline, null) },
        title = { Text(tr("Sync library")) },
        text = {
            Column {
                Text(tr("Both devices get everything either has: subscriptions, history, playlists, likes and Watch later. Nothing is removed. It goes straight between the two over this Wi-Fi, without a server."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
                if (list.isEmpty()) Text(tr("No other TubeHaus found on this Wi-Fi. Open TubeHaus there and turn on Nearby devices in its settings."))
                for (d in list) Row(
                    Modifier.fillMaxWidth().clip(Round(12.dp)).tvClickable(Round(12.dp)) {
                        app.near.syncLibrary(d); close()
                    }.padding(vertical = 10.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(kindIcon(d.kind).outline, null)
                    Spacer(Modifier.width(12.dp))
                    Text(d.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(tr("Close")) } },
    )
}
