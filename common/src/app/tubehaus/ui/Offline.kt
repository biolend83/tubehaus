package app.tubehaus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import app.tubehaus.data.SongMeta
import app.tubehaus.data.Watched
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.JsonFile
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Format
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.oneDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** One downloaded file: the format it came from (with its index ranges) and where it lies. */
@Serializable
data class SavedFile(
    val itag: Int,
    val mime: String,
    val codecs: String,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrate: Int = 0,
    val size: Long = 0,
    val init: List<Long>? = null,
    val index: List<Long>? = null,
    val sampleRate: Int = 0,
    val channels: Int = 2,
    /** relative to the offline folder */
    val file: String,
)

/** captions saved with a video, cleaned WebVTT ([file] relative to the offline folder) */
@Serializable
data class SavedCaption(val lang: String, val name: String, val file: String)

@Serializable
data class SavedVideo(
    val id: String,
    val title: String,
    val author: String = "",
    val channelId: String = "",
    val lengthSec: Int = 0,
    val video: SavedFile,
    val audio: SavedFile,
    val at: Long = 0,
    /** the audio track's name when it isn't the original (a dub, audio description) */
    val audioName: String = "",
    val caption: SavedCaption? = null,
    /** captions kept with one saved by itself, where nobody was asked ([SavedCaption.file] in the app's own folder, not among the user's files) */
    val ownCaption: SavedCaption? = null,
    /** the folder it is in when that isn't the one downloads are kept in now (as [OfflineIndex.dir]) */
    val dir: String? = null,
) {
    val size: Long get() = if (video.file == audio.file) video.size else video.size + audio.size
    fun asVideo() = Video(id, title, author, channelId, lengthSec)
}

@Serializable
data class OfflineIndex(
    val items: Map<String, SavedVideo> = emptyMap(),
    /** where downloads are kept, for everyone on the device like this list; "" = the app's own folder, null = not
     *  taken over yet from the people's settings, where it was up to 2.9.0 */
    val dir: String? = null,
)

/** a download not finished yet, kept so it starts again after the app was closed (discussion #455) */
@Serializable
data class QueuedDownload(val v: app.tubehaus.data.Meta, val height: Int, val track: String? = null, val audioOnly: Boolean = false,
                          val h264: Boolean = false, val kbps: Int = 0, val byItself: Boolean = false)

@Serializable
data class DownloadQueue(val items: Map<String, QueuedDownload> = emptyMap())

/** "123 MB", "1.4 GB" */
fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 30 -> oneDecimal(bytes / (1024.0 * 1024 * 1024)) + " GB"
    else -> "${(bytes shr 20).coerceAtLeast(1)} MB"
}

/** a video's audio tracks to pick from: (track id, name), the original first; empty when it has one */
fun audioChoices(audio: List<Format>): List<Pair<String, String>> {
    val out = audio.filter { !it.drc && it.audioTrack != null }.distinctBy { it.audioTrack }.sortedBy { if (it.audioDefault) 0 else 1 }
        .map { f -> f.audioTrack!! to (f.audioTrackName ?: f.audioLang?.let { Sys.languageName(it, L.lang) } ?: f.audioTrack) }
    return if (out.size > 1) out else emptyList()
}

/** a label with the choice beside it; the choice opens a list */
@Composable
private fun Choice(label: String, now: String, options: List<String>, pick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(now, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; pick(i) }) }
            }
        }
    }
}

/**
 * Which quality to save (asked once per download, the last choice is remembered), and where the
 * device can: the audio track (original, a dub, audio description) and captions to keep with it.
 */
/** the sound's qualities a download offers: the best, then about 128, 64 and 48 kbps */
private val AUDIO_KBPS = listOf(0, 128, 64, 48)

private fun audioLabel(k: Int, rates: List<Int>): String =
    if (k == 0) tr("Best") + (rates.firstOrNull()?.let { " · $it kbps" } ?: "")
    else "~$k kbps" + when (k) { 48 -> " · " + tr("smallest"); else -> "" }

internal fun AppState.keepOnServer(v: Video, height: Int): Job {
    toast(tr("Keeping it on the server..."))
    val owner = first
    val person = store.people.value.current
    return owner.scope.launch {
        if (owner.store.people.value.current != person) return@launch
        try {
            owner.sync.forThisPerson { ServerVideo.keep(v, height) }
            owner.toast(tr("Kept on the server"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            owner.toast(tr(e.message ?: "The server couldn't save it"))
        }
    }
}

/** "1:23", "1:02:03" or "83" as seconds; null when it isn't a time */
internal fun clockSecs(t: String): Int? {
    val parts = t.trim().split(':')
    if (parts.isEmpty() || parts.size > 3 || parts.any { it.isEmpty() || !it.all(Char::isDigit) || it.length > 5 }) return null
    return parts.fold(0) { acc, p -> acc * 60 + p.toInt() }
}

@Composable
fun OfflineDialog(app: AppState, v: Video) {
    val all = listOf(4320, 2160, 1440, 1080, 720, 480, 360, 240, 144)
    var pick by remember { mutableStateOf(app.store.settings.value.offlineHeight) }
    // remembered for next time only when picked here (not when lowered to fit this video)
    var picked by remember { mutableStateOf(false) }
    // the video's own sharpest picture (the short side, so an upright 1080×1920 is 1080p): only the qualities up to it
    // are offered; 0 while it is asked for, or when it couldn't be
    var best by remember { mutableStateOf(0) }
    val heights = if (best <= 0) all else all.filter { it <= best }.ifEmpty { listOf(all.last()) }
    // the video's audio tracks and captions, asked for while the dialog is open
    var tracks by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var caps by remember { mutableStateOf<List<Caption>>(emptyList()) }
    // what the video offers, to show beside each choice
    var audioRates by remember { mutableStateOf<List<Int>>(emptyList()) }
    LaunchedEffect(v.id) {
        runCatching { YouTube.stream(v.id) }.getOrNull()?.let { s ->
            best = s.video.maxOfOrNull { f -> if (f.width > 0 && f.height > 0) minOf(f.width, f.height) else f.height } ?: 0
            // the choice from last time, if this video doesn't have it: the best it has
            if (best > 0 && pick > best) pick = all.firstOrNull { it <= best } ?: all.last()
            tracks = audioChoices(s.audio)
            if (app.offline.pickTracks) caps = s.captions
            audioRates = s.audio.filter { !it.drc && it.bitrate > 0 }.map { it.bitrate / 1000 }.distinct().sortedDescending()
        }
    }
    var track by remember { mutableStateOf(0) }
    var cap by remember { mutableStateOf<Caption?>(null) }
    // with a server connected: kept on the server instead, and played from there on every device (#126)
    var onServer by remember { mutableStateOf(false) }
    var h264 by remember { mutableStateOf(app.store.settings.value.offlineH264) }
    // the sound's quality on its own (Discord: "different qualities for the audio"), remembered
    var kbps by remember { mutableStateOf(app.store.settings.value.offlineAudioKbps) }
    // only a part of it (#650): from and to as 1:23 or 1:02:03, saved as its own MP4 file
    var part by remember { mutableStateOf(false) }
    var partFrom by remember { mutableStateOf("0:00") }
    var partTo by remember { mutableStateOf("1:00") }
    val fromSec = clockSecs(partFrom)
    val toSec = clockSecs(partTo)
    val partOk = fromSec != null && toSec != null && toSec > fromSec && (v.lengthSec <= 0 || fromSec < v.lengthSec)
    AlertDialog(
        onDismissRequest = { app.offline.asking = null },
        title = { Text(tr("Download")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(v.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 8.dp))
                for (h in heights) Row(
                    Modifier.fillMaxWidth().clickable { pick = h; picked = true }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(pick == h, onClick = { pick = h; picked = true })
                    Text(if (h == 144) "${h}p · " + tr("smallest") else if (h == 4320) "8K" else "${h}p")
                }
                // the sound alone, as a song is kept: much smaller, and it plays with the screen off
                Row(
                    Modifier.fillMaxWidth().clickable { pick = 0 }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(pick == 0, onClick = { pick = 0 })
                    Text(tr("Audio only"))
                }
                // H.264 only: a file every phone gallery, TV and player plays smoothly (up to 1080p)
                if (pick > 0 && !onServer) Row(
                    Modifier.fillMaxWidth().clickable { h264 = !h264 }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(h264, onCheckedChange = { h264 = it })
                    Column {
                        Text(tr("Plays everywhere"))
                        Text(tr("H.264, up to 1080p: smooth in any gallery or player"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (pick > 0 && !v.live && app.offline.pickTracks) Row(
                    Modifier.fillMaxWidth().clickable { part = !part; if (part) onServer = false }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(part, onCheckedChange = { part = it; if (it) onServer = false })
                    Column {
                        Text(tr("Only a part"))
                        Text(tr("A clip from one time to another, as its own MP4 file"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (part && pick > 0) Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.OutlinedTextField(partFrom, { partFrom = it.take(9) }, Modifier.weight(1f), singleLine = true,
                        label = { Text(tr("From")) }, isError = fromSec == null)
                    androidx.compose.material3.OutlinedTextField(partTo, { partTo = it.take(9) }, Modifier.weight(1f), singleLine = true,
                        label = { Text(tr("To")) }, isError = !partOk)
                }
                if (ServerVideo.on && !app.store.settings.value.serverPublic && !part) Row(
                    Modifier.fillMaxWidth().clickable { onServer = !onServer }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(onServer, onCheckedChange = { onServer = it })
                    Column {
                        Text(tr("Keep on the server instead"))
                        Text(tr("Every device then plays it from the server"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!onServer) {
                    val opts = AUDIO_KBPS.filter { k -> k == 0 || audioRates.isEmpty() || audioRates.any { it < k * 1.25 } }
                    Choice(tr("Audio quality"), audioLabel(kbps, audioRates), opts.map { audioLabel(it, audioRates) }) { kbps = opts[it] }
                }
                if (!onServer && pick > 0 && tracks.isNotEmpty()) Choice(tr("Audio track"), tracks.getOrNull(track)?.second ?: "", tracks.map { it.second }) { track = it }
                if (!onServer && pick > 0 && caps.isNotEmpty()) Choice(tr("Captions"), cap?.name ?: tr("Off"), listOf(tr("Off")) + caps.map { it.name }) { cap = caps.getOrNull(it - 1) }
                // only when the video's own qualities aren't known
                if (best <= 0 && pick > 0) Text(tr("If the video isn't that sharp, the best it has is saved."), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                Text(tr("For your own viewing only. Sharing or re-uploading it is your own responsibility."), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                // your own downloader app (Seal, YTDLnis...), from the same place as TubeHaus's (Discord: "the button is gone")
                if (app.platform.name == "android") TextButton(
                    onClick = { app.offline.asking = null; app.download(v) },
                    modifier = Modifier.padding(top = 4.dp),
                ) { Text(tr("Download with another app")) }
            }
        },
        confirmButton = {
            TextButton(enabled = !part || pick == 0 || partOk, onClick = {
                if (part && pick > 0 && partOk) {
                    app.offline.asking = null
                    app.offline.clip(v, pick, fromSec!!.toDouble(), toSec!!.toDouble()) { at -> if (at != null) app.toast(tr("Saved: ") + at) }
                    return@TextButton
                }
                if (picked && pick > 0) app.store.settings.update { it.copy(offlineHeight = pick) }
                if (h264 != app.store.settings.value.offlineH264) app.store.settings.update { it.copy(offlineH264 = h264) }
                if (kbps != app.store.settings.value.offlineAudioKbps) app.store.settings.update { it.copy(offlineAudioKbps = kbps) }
                app.offline.asking = null
                if (pick == 0 && !onServer) app.offline.start(v, 0, audioOnly = true, audioKbps = kbps)
                else if (onServer) app.keepOnServer(v, pick.takeIf { it > 0 } ?: 360)
                else app.offline.start(v, pick, tracks.getOrNull(track)?.takeIf { track > 0 }?.first, cap, h264 = h264, audioKbps = kbps)
            }) { Text(tr("Download")) }
        },
        dismissButton = { TextButton(onClick = { app.offline.asking = null }) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun DownloadFolder(app: AppState) {
    val scope = rememberQuietScope()
    var folder by remember { mutableStateOf(app.offline.folder) }
    var note by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("Download folder"), style = MaterialTheme.typography.titleSmall)
            Text(folder, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (app.platform.canPickFolder) TextButton(onClick = { app.platform.openFolder(folder) }) { Text(tr("Open")) }
        TextButton(onClick = {
            app.platform.pickFolder(folder) { picked ->
                if (picked != null) scope.launch {
                    note = tr("Moving...")
                    val ok = app.offline.moveTo(picked)
                    folder = app.offline.folder
                    note = if (ok) "" else if (app.offline.progress.isNotEmpty()) tr("Wait until the downloads finish, then try again.")
                        else tr("TubeHaus can't write to that folder.")
                }
            }
        }) { Text(tr("Change")) }
    }
}

/**
 * The songs saved in the music tab, which its library shows rather than Downloads. Those saved before the
 * list was kept (2.2.0: the sound alone, no picture) are put into it once.
 */
@Composable
fun savedSongIds(app: AppState): Set<String> {
    val md by app.store.music.state.collectAsState()
    val saved by app.offline.saved.collectAsState()
    LaunchedEffect(md.savedSorted, saved.items.size) {
        if (md.savedSorted || saved.items.isEmpty()) return@LaunchedEffect
        val old = saved.items.values.filter { it.video.file == it.audio.file && it.video.height <= 0 && md.saved.none { m -> m.id == it.id } }
        app.store.music.update { m -> m.copy(saved = m.saved + old.map { SongMeta(it.id, it.title, it.author, it.channelId, len = it.lengthSec) }, savedSorted = true) }
    }
    return md.saved.map { it.id }.toSet()
}

/** whether the device has a network, looked at every few seconds while a page shows it */
@Composable
internal fun online(app: AppState): Boolean {
    var on by remember { mutableStateOf(app.platform.online()) }
    LaunchedEffect(Unit) { while (true) { on = app.platform.online(); kotlinx.coroutines.delay(3000) } }
    return on
}

/** Home and Subscriptions without internet: the videos on this device, of [channels] only when given (Discord) */
@Composable
internal fun OfflineFeed(app: AppState, channels: Set<String>? = null) {
    val saved by app.offline.saved.collectAsState()
    val songs = savedSongIds(app)
    val vs = saved.items.values.filter { it.id !in songs && (channels == null || it.channelId in channels) }.sortedByDescending { it.at }.map { it.asVideo() }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Text(tr(if (vs.isEmpty()) "No internet, and no downloads to show here" else "No internet: these are the videos on this device"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        }
        items(vs, key = { it.id }) { v -> VideoRow(v, app, queue = vs.dropWhile { it.id != v.id }.drop(1)) }
    }
}

/** Library → Downloads: what is being saved, and what is saved (it plays without internet). */
@Composable
fun DownloadsScreen(app: AppState) {
    // ones deleted in the gallery or a file app since: off the list
    androidx.compose.runtime.LaunchedEffect(Unit) { app.offline.prune() }
    val saved by app.offline.saved.collectAsState()
    val songs = savedSongIds(app)
    val items = saved.items.values.filter { it.id !in songs }.sortedByDescending { it.at }
    var note by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            SectionTitle(tr("Downloads"))
            Text(
                if (items.isEmpty()) tr("Videos you download play here without internet.")
                else tr("{n} videos · {s} on this device").replace("{n}", "${items.size}").replace("{s}", sizeText(items.sumOf { it.size })),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            )
            // one list for the device: said where several people use it (#525)
            if (items.isNotEmpty() && app.store.people.value.names.size > 1) Text(
                tr("Everyone who uses this device sees these downloads"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            )
            // desktop: where the files are, and a button to keep them somewhere else
            if (app.platform.canChooseDownloads) DownloadFolder(app)
            SmartDownloadsCard(app, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            // the watched ones in one go (Discord)
            val lib by app.store.lib.state.collectAsState()
            val seen = remember(saved, lib.pos, songs) { items.filter { Watched.isWatchedPos(lib.pos[it.id]) } }
            var asking by remember { mutableStateOf(false) }
            if (seen.isNotEmpty()) TextButton(onClick = { asking = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(tr("Remove watched videos ({n})").replace("{n}", "${seen.size}"))
            }
            if (asking) androidx.compose.material3.AlertDialog(
                onDismissRequest = { asking = false },
                title = { Text(tr("Remove watched videos?")) },
                text = { Text(tr("{n} downloads you've watched are deleted from this device ({s}).").replace("{n}", "${seen.size}").replace("{s}", sizeText(seen.sumOf { it.size }))) },
                confirmButton = { TextButton(onClick = { asking = false; seen.forEach { app.offline.remove(it.id) } }) { Text(tr("Remove")) } },
                dismissButton = { TextButton(onClick = { asking = false }) { Text(tr("Cancel")) } },
            )
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        }
        items(app.offline.pending.values.filter { it.id !in songs }, key = { "p" + it.id }) { v ->
            Box(Modifier.animateItem()) { Downloading(app, v) }
        }
        items(items, key = { "s" + it.id }) { s ->
            // (Remove download is in the video's menu already)
            VideoRow(s.asVideo(), app, extra = listOfNotNull(
                if (app.platform.canPickFolder) tr("Save as one file") to {
                    note = tr("Saving as one file...")
                    app.offline.export(s.id) { p -> note = if (p != null) tr("Saved: ") + p else tr("Couldn't put it into one file.") }
                } else null,
            ))
            Text(
                listOfNotNull(if (s.video.height > 0) "${s.video.height}p" else tr("Audio only"), s.audioName.ifEmpty { null }, s.caption?.name, sizeText(s.size)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
            )
        }
    }
}


/**
 * A download on its way, as a card: its picture with a ring that fills round a percentage, the title, a bar
 * with stripes running along it (so a slow download still looks alive) and a round button to stop it.
 */
@Composable
private fun Downloading(app: AppState, v: app.tubehaus.engine.Video) {
    val c = MaterialTheme.colorScheme
    val target = app.offline.progress[v.id] ?: 0f
    // the bar glides to each new figure instead of stepping
    val p by androidx.compose.animation.core.animateFloatAsState(target.coerceIn(0f, 1f), androidx.compose.animation.core.spring(0.9f, 60f), label = "p")
    val run by androidx.compose.animation.core.rememberInfiniteTransition(label = "stripes").animateFloat(0f, 1f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.LinearEasing)), label = "s")
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(Round(20.dp)).background(c.surfaceContainer).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width = 96.dp, height = 54.dp).clip(Round(12.dp))) {
            Img(v.thumb, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x88000000)), contentAlignment = Alignment.Center) {
                val ring = c.primary
                Box(Modifier.size(34.dp).drawBehind {
                    val w = 3.dp.toPx()
                    drawCircle(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.25f), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
                    drawArc(ring, -90f, 360f * p, false, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round))
                }, contentAlignment = Alignment.Center) {
                    Text("${(p * 100).toInt()}", color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                }
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(v.title, style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(6.dp).clip(Round(3.dp)).background(c.surfaceContainerHighest)) {
                Box(Modifier.fillMaxWidth(p).fillMaxHeight().clip(Round(3.dp)).background(c.primary).drawBehind {
                    // light stripes slanting across the filled part, running to the right
                    val step = 12.dp.toPx(); val off = run * step
                    var x = -step + off
                    while (x < size.width) {
                        drawLine(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.22f),
                            androidx.compose.ui.geometry.Offset(x, size.height), androidx.compose.ui.geometry.Offset(x + size.height, 0f), 3.dp.toPx())
                        x += step
                    }
                })
            }
            Text(if (p <= 0f) tr("Waiting…") else "${(p * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
        }
        Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.surfaceContainerHigh)
            .tvClickable(androidx.compose.foundation.shape.CircleShape) { app.offline.cancel(v.id) }, contentAlignment = Alignment.Center) {
            Icon(Sym.Close.outline, tr("Cancel"), Modifier.size(20.dp), tint = c.onSurfaceVariant)
        }
    }
}
