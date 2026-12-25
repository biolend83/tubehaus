package app.tubehaus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import app.tubehaus.engine.Sys
import app.tubehaus.engine.AiSlop
import app.tubehaus.data.Watched
import app.tubehaus.engine.YouTube
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn

/**
 * "Not interested": the video leaves the page at once, as on YouTube. Not in your own lists (Watch later,
 * a playlist, history, downloads), where you put it yourself.
 */
@Composable
fun AppState.dismissed(v: Video): Boolean {
    // up to 5000 ids, synced from the server (#622): a set, not a list walked for every card
    val list = store.taste.state.collectAsState().value.hiddenVideos
    val hidden = remember(list) { list.toSet() }
    val hideWatched = store.settings.state.collectAsState().value.hideWatched
    val pos = if (hideWatched) store.lib.state.collectAsState().value.pos else emptyMap()
    val noMembers = store.settings.state.collectAsState().value.hideMembers
    val words = store.settings.state.collectAsState().value.blockWords
    val slop = aiSlopSet(this)
    return !ownList() && (v.id in hidden || hideWatched && seenToEnd(pos[v.id]) || noMembers && v.members || blockedBy(words, v) || v.channelId in slop)
}

/**
 * Hide AI-made channels on: AiSList's blocklist, less the channels you subscribe to (FreeTube leaves
 * subscriptions alone too), and nothing while Subscriptions is open. Empty when the setting is off.
 */
@Composable
fun aiSlopSet(app: AppState): Set<String> {
    val on = app.store.settings.state.collectAsState().value.aiSlop
    val block = aiBlock()
    if (!on || app.current == Screen.Subs || block.isEmpty()) return emptySet()
    val subs = app.store.lib.state.collectAsState().value.subs
    return if (subs.keys.none { it in block }) block else block - subs.keys
}

@Composable
private fun aiBlock(): Set<String> = AiSlop.block.collectAsState().value

/** a channel on AiSList's warnlist (or its blocklist, shown where it isn't hidden), with Hide AI-made channels on */
@Composable
fun aiMarked(app: AppState, channelId: String): Boolean {
    if (channelId.isEmpty() || !app.store.settings.state.collectAsState().value.aiSlop) return false
    return channelId in AiSlop.warn.collectAsState().value || channelId in aiBlock()
}

/** the video's title or channel has one of [words] (Hide videos with these words), case left aside */
fun blockedBy(words: List<String>, v: Video): Boolean =
    words.isNotEmpty() && words.any { w -> w.isNotBlank() && (v.title.contains(w, true) || v.author.contains(w, true)) }

/** a resume point [t, length] (seconds) at the end, or within its last 30 s: the video was watched (Hide watched videos) */
fun seenToEnd(p: List<Long>?): Boolean {
    val t = p?.getOrNull(0) ?: return false
    val len = p.getOrNull(1) ?: 0L
    return len > 0 && t >= len - 30
}

/** a list you made yourself (Watch later, a playlist, history, downloads), not one suggested to you */
fun AppState.ownList(): Boolean = current.let { it is Screen.Local || it is Screen.Playlist || it == Screen.History || it == Screen.Downloads }

/** The ⋮ menu of a video: save, add to playlist, not interested, share. */
/** one line of a video's menu: what it says, its picture (in the phone's sheet), what it does */
private class MenuEntry(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val act: () -> Unit)

/** what a video's ⋮ offers, in YouTube's order: queue, watched, save, download, share, then what to see less of */
private fun videoMenuEntries(v: Video, app: AppState, extra: List<Pair<String, () -> Unit>>, inWl: Boolean, watched: Boolean, own: Boolean, pickList: () -> Unit): List<MenuEntry> = buildList {
    // while a video plays: line this one up after it (#59)
    val pb = app.playback
    if (pb.video != null && !pb.music && pb.video?.id != v.id) {
        add(MenuEntry(tr("Play next"), Sym.SkipNext.outline) { pb.queueNext(v); app.toast(tr("Plays next")) })
        add(MenuEntry(tr("Add to queue"), Sym.QueueMusic.outline) { pb.queueAdd(v); app.toast(tr("Added to the queue")) })
    }
    // a computer: the video in a window of its own, as a middle click on the card does (#252)
    if (app.platform.canStayOnTop && !v.short) add(MenuEntry(tr("Open in new window"), Sym.GridView.outline) {
        NewWindow.next = true
        try { app.watch(v) } finally { NewWindow.next = false }
    })
    add(MenuEntry(watchedMenuLabel(watched), if (watched) Sym.Replay.outline else Sym.Check.outline) { app.setWatched(v, !watched) })
    add(MenuEntry(tr(if (inWl) "Remove from Watch later" else "Save to Watch later"), Sym.WatchLater.outline) { app.store.setInList("wl", v, !inWl) })
    add(MenuEntry(tr("Save to playlist"), Sym.LibraryAdd.outline, pickList))
    // saved on this device to watch without internet
    when {
        app.offline.has(v.id) -> add(MenuEntry(tr("Remove download"), Sym.DownloadDone.outline) { app.offline.remove(v.id) })
        app.offline.downloading(v.id) -> add(MenuEntry(tr("Cancel download"), Sym.Downloading.outline) { app.offline.cancel(v.id) })
        !v.live && app.platform.canDownload -> add(MenuEntry(tr("Download"), Sym.Download.outline) { app.offline.asking = v })
    }
    if (app.platform.name == "android" && !app.offline.has(v.id)) add(MenuEntry(tr("Download with another app"), Sym.DownloadForOffline.outline) { app.download(v) })
    // the yt-dlp extension, once installed (Settings → Extensions, on a computer)
    if (!v.live && YtDlpExt.available(app) && YtDlpExt.installed(app)) add(MenuEntry(tr("Download with yt-dlp"), Sym.Extension.outline) { YtDlpExt.download(app, v.id, v.title) })
    add(MenuEntry(tr("Share"), Sym.Share.outline) { app.share(v.title, app.videoLink(v.id)) })
    if (v.channelId.isNotEmpty()) add(MenuEntry(tr("Go to channel"), Sym.Person.outline) { app.go(Screen.Channel(v.channelId, v.author)) })
    for ((label, act) in extra) add(MenuEntry(label, Sym.Close.outline, act))
    // in your own lists the menu is about the video, not about what is suggested to you
    if (!own) add(MenuEntry(tr("Not interested"), Sym.ThumbDown.outline) {
        val before = app.store.taste.value
        Learn.notInterested(app.store, v, channel = false)
        app.toast(tr("Got it. You'll see less like this"), tr("Undo")) { Learn.undoNotInterested(app.store, v, channel = false, before) }
    })
    if (!own && v.channelId.isNotEmpty()) add(MenuEntry(tr("Don't recommend this channel"), Sym.Close.outline) {
        val before = app.store.taste.value
        Learn.notInterested(app.store, v, channel = true)
        app.toast(tr("This channel won't be recommended"), tr("Undo")) { Learn.undoNotInterested(app.store, v, channel = true, before) }
    })
}

/**
 * A video's ⋮. On a phone it opens a sheet from the bottom with a picture beside each line and the video
 * at the top, as YouTube's app; with a mouse or a remote a menu drops down beside the button.
 */
@Composable
fun VideoMenu(v: Video, app: AppState, extra: List<Pair<String, () -> Unit>> = emptyList(), openState: MutableState<Boolean>? = null) {
    val opener = openState ?: remember { mutableStateOf(false) }
    var open by opener
    var pick by remember { mutableStateOf(false) }
    val sheet = LocalCompact.current && app.platform.touch
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp).notOnTv()) {
            Icon(Sym.MoreVert.fill, tr("More"), modifier = Modifier.size(18.dp))
        }
        if (!sheet) DropdownMenu(open, onDismissRequest = { open = false }) {
            if (open) {
                val lib by app.store.lib.state.collectAsState()
                val inWl = lib.wl.any { it.id == v.id }
                val watched = Watched.isWatched(lib, v.id)
                // a TV remote's OK held to open it: the same press must not pick the first entry (Mark as watched, #321)
                val openedAt = remember { Sys.nowMs() }
                for (e in videoMenuEntries(v, app, extra, inWl, watched, app.ownList()) { pick = true }) {
                    DropdownMenuItem(text = { Text(e.label) }, onClick = {
                        if (!app.platform.tv || Sys.nowMs() - openedAt > 600) { open = false; e.act() }
                    })
                }
            }
        }
    }
    if (sheet && open) {
        val lib by app.store.lib.state.collectAsState()
        val inWl = lib.wl.any { it.id == v.id }
        val watched = Watched.isWatched(lib, v.id)
        VideoSheet(v, app, videoMenuEntries(v, app, extra, inWl, watched, app.ownList()) { pick = true }) { open = false }
    }
    if (pick) PlaylistPicker(v, app) { pick = false }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun VideoSheet(v: Video, app: AppState, entries: List<MenuEntry>, close: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Sheet(onDismissRequest = close, containerColor = c.surfaceContainer) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            // which video this is about
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.width(112.dp).aspectRatio(16f / 9f).clip(Round(12.dp)))
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(titleOf(v, app), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (v.author.isNotEmpty()) Text(v.author, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp))
                }
            }
            // the things done most (save, a playlist, download, share) as big tiles in a row, the rest as a list under them
            val quickIcons = setOf(Sym.WatchLater.outline, Sym.LibraryAdd.outline, Sym.Download.outline, Sym.DownloadDone.outline, Sym.Downloading.outline, Sym.Share.outline)
            val quick = entries.filter { it.icon in quickIcons }.take(4)
            val rest = entries - quick.toSet()
            if (quick.size >= 3) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (e in quick) Column(
                    Modifier.weight(1f).clip(Round(18.dp)).background(c.surfaceContainerHighest).clickable { close(); e.act() }
                        .padding(vertical = 14.dp, horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(e.icon, null, Modifier.size(24.dp))
                    Text(e.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 2,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                }
            } else androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 8.dp), color = c.outlineVariant)
            for (e in if (quick.size >= 3) rest else entries) Row(
                Modifier.fillMaxWidth().clickable { close(); e.act() }.padding(horizontal = 20.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(e.icon, null, Modifier.size(22.dp))
                Text(e.label, Modifier.padding(start = 20.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
