package app.tubehaus.ui

import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import app.tubehaus.data.Watched
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.Sys
import app.tubehaus.engine.DeArrow
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.runtime.MutableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import app.tubehaus.rec.Learn
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch

/**
 * TV: the remote moves a focus from card to card, and the selected one has to show from across
 * the room: it gets a teal frame and grows a little. Elsewhere this does nothing.
 */
@Composable
fun Modifier.tvFocus(shape: Shape = RoundedCornerShape(12.dp)): Modifier {
    if (!LocalPlatform.current.tv) return this
    var on by remember { mutableStateOf(false) }
    val grow by animateFloatAsState(if (on) 1.04f else 1f, tween(Motion.SHORT, easing = Motion.standard))
    return this.graphicsLayer { scaleX = grow; scaleY = grow }
        .onFocusChanged { on = it.hasFocus }
        .let { if (on) it.border(3.dp, Teal, shape) else it }
}

/** a middle click on a card (a computer): the video it opens goes to a window of its own ([AppState.watch]) */
object NewWindow { var next = false }

/**
 * clickable, and on a TV with [tvFocus]'s frame instead of a tint over the whole card;
 * [onLongClick] is holding OK on the remote (the card's ⋮ menu). On a touch screen or with a mouse
 * it is pressed as in YouTube's app: the card sinks a little and a soft grey shape comes up behind
 * it (no ripple), quickly in and slowly out.
 */
@Composable
fun Modifier.tvClickable(shape: Shape = RoundedCornerShape(12.dp), onLongClick: (() -> Unit)? = null, sink: Float = 0.97f, onClick: () -> Unit): Modifier {
    if (!LocalPlatform.current.tv) {
        val touch = remember { MutableInteractionSource() }
        val pressed by touch.collectIsPressedAsState()
        // let go: a button springs back (the web's buttons), a card settles
        val sink by animateFloatAsState(if (pressed) sink else 1f,
            if (pressed) tween(Motion.SHORT, easing = Motion.standard) else if (sink < 0.96f) spring(0.5f, Spring.StiffnessMedium) else tween(Motion.MEDIUM, easing = Motion.standard))
        val shade by animateFloatAsState(if (pressed) 0.1f else 0f, tween(if (pressed) 90 else Motion.LONG, easing = Motion.standard))
        val ink = MaterialTheme.colorScheme.onSurface
        val click = androidx.compose.runtime.rememberUpdatedState(onClick)
        return graphicsLayer { scaleX = sink; scaleY = sink }
            // the mouse's middle button: as a click, with a video going to a new window
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Press && e.buttons.let { b -> b.isTertiaryPressed && !b.isPrimaryPressed }) {
                            e.changes.forEach { it.consume() }
                            NewWindow.next = true
                            try { click.value() } finally { NewWindow.next = false }
                        }
                    }
                }
            }
            .drawBehind { if (shade > 0f) drawOutline(shape.createOutline(size, layoutDirection, this), ink.copy(alpha = shade)) }
            .combinedClickable(touch, indication = null, role = Role.Button, onLongClick = onLongClick, onClick = onClick)
    }
    // a remote's OK held down: the menu opens when it is let go, not while it is held. Opened while held,
    // the key's repeats and its release went to the menu that had just taken the focus and closed it (#243)
    val downAt = remember { longArrayOf(0L) }
    val long = androidx.compose.runtime.rememberUpdatedState(onLongClick)
    val click = androidx.compose.runtime.rememberUpdatedState(onClick)
    return tvFocus(shape)
        .let { m ->
            if (onLongClick != null) m.onPreviewKeyEvent { e ->
                val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                when {
                    e.type == KeyEventType.KeyDown && e.key == Key.Menu -> { long.value?.invoke(); true }
                    ok && e.type == KeyEventType.KeyDown -> { if (downAt[0] == 0L) downAt[0] = Sys.nowMs(); true }
                    ok && e.type == KeyEventType.KeyUp -> {
                        // a release whose press was elsewhere (it opened this page) does nothing here
                        val at = downAt[0]
                        downAt[0] = 0L
                        if (at != 0L) { if (Sys.nowMs() - at >= 450) long.value?.invoke() else click.value() }
                        true
                    }
                    else -> false
                }
            } else m
        }
        .combinedClickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onLongClick = onLongClick, onClick = onClick)
}

/**
 * A chip as the web app 1.0 draws them: a pill, the chosen one filled with the text color (white on
 * dark, black on light), the others a quiet grey. Home, Subscriptions' groups, search, comments.
 */
@Composable
fun Chip(selected: Boolean, onClick: () -> Unit, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    val c = MaterialTheme.colorScheme
    // YouTube's chips: rounded rectangles (a TV keeps the pills, easier to see from the sofa)
    val tvChip = LocalPlatform.current.tv
    val shape = if (tvChip) RoundedCornerShape(50) else RoundedCornerShape(8.dp)
    // the colours turn over smoothly when it is chosen
    val bg by animateColorAsState(if (selected) c.onSurface else c.surfaceVariant, tween(Motion.SHORT))
    val fg by animateColorAsState(if (selected) c.surface else c.onSurface, tween(Motion.SHORT))
    Row(
        Modifier.height(if (tvChip) 36.dp else 32.dp).tvClickable(shape, sink = 0.94f, onClick = onClick).semantics { this.selected = selected }.clip(shape).background(bg)
            .padding(horizontal = if (icon != null && label.isEmpty()) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = fg)
        if (icon != null && label.isNotEmpty()) Spacer(Modifier.width(6.dp))
        if (label.isNotEmpty()) Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** on a TV the remote skips this (a button inside a card, reached by holding OK instead) */
@Composable
fun Modifier.notOnTv(): Modifier = if (LocalPlatform.current.tv) focusProperties { canFocus = false } else this

@Composable
fun Img(url: String, modifier: Modifier = Modifier, crop: Boolean = true) {
    // a new address starts afresh: Coil otherwise keeps showing the last picture until the new one arrives,
    // and the next video's page showed the previous video's picture for a second or two
    androidx.compose.runtime.key(url) {
        AsyncImage(
            model = app.tubehaus.engine.imageUrl(url).ifEmpty { null },
            contentDescription = null,
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
        )
    }
}

@Composable
fun Avatar(url: String, size: Int = 36, modifier: Modifier = Modifier) {
    Img(url, modifier.size(size.dp).clip(CircleShape))
}

/** LIVE, SHORTS or the length: on the thumbnail, or before the details when thumbnails are off */
@Composable
fun Video.badge(): String {
    // a subscription feed video comes without its length: its channel is asked for it (#131)
    if (lengthSec <= 0 && !live && !short) LaunchedEffect(id) { app.tubehaus.rec.Lengths.want(this@badge) }
    return when {
        live -> tr("LIVE")
        short -> tr("SHORTS")
        else -> duration(app.tubehaus.rec.Lengths.of(this))
    }
}

/** The line under a title; with thumbnails switched off it starts with the length they would show. */
@Composable
fun Video.details(app: AppState, calm: Boolean): String =
    listOf(badge().takeIf { app.store.settings.value.hideThumbs } ?: "", subline(calm)).filter { it.isNotEmpty() }.joinToString(" · ")

/**
 * A channel's picture for a card whose list came without one (YouTube leaves it out of many lists):
 * a subscription's, else the one its channel page shows, asked once and kept on the device.
 */
@Composable
fun channelAvatar(app: AppState, channelId: String, given: String): String {
    if (given.isNotEmpty() || channelId.isEmpty()) return given
    app.store.lib.value.subs[channelId]?.thumb?.takeIf { it.isNotEmpty() }?.let { return it }
    val known = app.store.avatars.state.collectAsState().value[channelId]
    if (known != null) return known
    LaunchedEffect(channelId) { ChannelAvatars.fetch(app, channelId) }
    return ""
}

private object ChannelAvatars {
    private val asking = Sys.concurrentMap<String, Boolean>()
    /** a home page of 40 cards asks a few channels at a time */
    private val gate = Semaphore(3)

    suspend fun fetch(app: AppState, id: String) {
        if (asking.containsKey(id)) return
        asking[id] = true
        try {
            val url = gate.withPermit { YouTube.channel(id).avatar }
            if (url.isNotEmpty()) app.store.avatars.update { m -> (if (m.size > 3000) m.entries.drop(500).associate { it.key to it.value } else m) + (id to url) }
        } catch (e: CancellationException) {
            asking.remove(id)      // the card went away: the next one showing this channel asks again
            throw e
        } catch (_: Exception) {
            // offline or YouTube said no: leave the circle empty until the app opens again
        }
    }
}

/** DeArrow's title and thumbnail for [v] while switched on: asked once per video, then kept */
@Composable
fun branded(v: Video, app: AppState): DeArrow.Brand? {
    if (!app.store.settings.value.dearrow || v.short || v.id.isEmpty()) return null
    var b by remember(v.id) { mutableStateOf(DeArrow.cached(v.id)) }
    LaunchedEffect(v.id) { if (b == null) b = DeArrow.brand(v.id) }
    return b
}

/** the title to show: DeArrow's when it has one */
@Composable
fun titleOf(v: Video, app: AppState): String = branded(v, app)?.title?.ifEmpty { null } ?: v.title

internal fun watchedMenuLabel(watched: Boolean): String = tr(if (watched) "Mark as not watched" else "Mark as watched")

@Composable
internal fun rememberWatchUi(app: AppState, videoId: String): Pair<Float?, Boolean> =
    remember(videoId, app.store) {
        app.store.lib.state.map { lib ->
            Watched.progressFraction(lib.pos[videoId]) to Watched.isWatched(lib, videoId)
        }.distinctUntilChanged()
    }.collectAsState(
        initial = app.store.lib.value.let { lib ->
            Watched.progressFraction(lib.pos[videoId]) to Watched.isWatched(lib, videoId)
        },
    ).value

@Composable
internal fun BoxScope.WatchedBadge(tv: Boolean, compact: Boolean = false) {
    Row(
        Modifier.align(Alignment.TopStart)
            .padding(if (tv) 8.dp else if (compact) 4.dp else 8.dp)
            .background(Color(0xC7000000), RoundedCornerShape(if (tv) 8.dp else 6.dp))
            .padding(horizontal = if (tv) 7.dp else 6.dp, vertical = if (tv) 3.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Sym.Check.fill, null, tint = Color.White, modifier = Modifier.size(if (tv) 15.dp else 13.dp))
        Spacer(Modifier.width(3.dp))
        Text(tr("Watched"), color = Color.White, fontSize = if (tv) 13.sp else 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Thumbnail with the length badge and a red bar for how much you've watched. */
@Composable
fun Thumb(v: Video, app: AppState, modifier: Modifier = Modifier, rounded: Int = 16) {
    val (progress, watched) = rememberWatchUi(app, v.id)
    val hover = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(rounded.dp)).hoverable(hover)) {
        if (v.author.endsWith("- Topic") || v.author.endsWith("- 주제")) {
            // a song's picture is its square cover in grey bars: the cover sharp in the middle, a blur of it behind
            // (YouTube's 16:9 picture of it: the cover is its middle square; the 4:3 one has bars all round)
            val art = "https://i.ytimg.com/vi/" + v.id + "/mqdefault.jpg"
            // the blur is a layer of its own each frame: a small TV's GPU draws the cover on plain grey instead (#142)
            if (!app.platform.weak) Img(art, Modifier.fillMaxSize().graphicsLayer { scaleX = 2.2f; scaleY = 2.2f }.blur(28.dp))
            Box(Modifier.fillMaxSize().background(Color(0x33000000)))
            Img(art, Modifier.fillMaxHeight().aspectRatio(1f).align(Alignment.Center))
        } else Img(v.thumb, Modifier.fillMaxSize())
        // DeArrow's frame laid over YouTube's picture: it shows once it has loaded, and not at all if it can't
        val sec = branded(v, app)?.timeSec?.takeIf { app.store.settings.value.dearrowThumbs && !v.live }
        if (sec != null) AsyncImage(DeArrow.thumbUrl(v.id, sec), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        HoverPreview(v, app, hovered)
        if (watched) WatchedBadge(tv = LocalPlatform.current.tv, compact = rounded < 12)
        val label = v.badge()
        if (label.isNotEmpty()) {
            Text(
                label,
                color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(if (rounded >= 12) 8.dp else 4.dp)
                    .background(if (v.live) Red else Color(0xB3000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (progress != null) {
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF))) {
                Box(Modifier.fillMaxWidth(progress).height(4.dp).background(Red))
            }
        }
    }
}

/**
 * "Not interested": the video leaves the page at once, as on YouTube. Not in your own lists (Watch later,
 * a playlist, history, downloads), where you put it yourself.
 */
@Composable
fun AppState.dismissed(v: Video): Boolean {
    val hidden = store.taste.state.collectAsState().value.hiddenVideos
    val hideWatched = store.settings.state.collectAsState().value.hideWatched
    val pos = if (hideWatched) store.lib.state.collectAsState().value.pos else emptyMap()
    return !ownList() && (v.id in hidden || hideWatched && seenToEnd(pos[v.id]))
}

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
    add(MenuEntry(tr("Share"), Sym.Share.outline) { app.share(v.title, "https://youtu.be/${v.id}") })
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
                for (e in videoMenuEntries(v, app, extra, inWl, watched, app.ownList()) { pick = true }) {
                    DropdownMenuItem(text = { Text(e.label) }, onClick = { open = false; e.act() })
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
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = close,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = c.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            // which video this is about
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(titleOf(v, app), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (v.author.isNotEmpty()) Text(v.author, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 8.dp), color = c.outlineVariant)
            for (e in entries) Row(
                Modifier.fillMaxWidth().clickable { close(); e.act() }.padding(horizontal = 20.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(e.icon, null, Modifier.size(22.dp))
                Text(e.label, Modifier.padding(start = 20.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** Big card: thumbnail on top, avatar + title + details below (home, subscriptions, search). */
/**
 * Settings → Fade watched videos: in Subscriptions, a video you've opened is drawn faded. Taken here, around
 * the card, so it holds for every look of the list (rows, the computer's cards, big cards), not one card only
 */
@Composable
fun watchedDim(app: AppState, v: Video): Boolean {
    val on = app.store.settings.state.collectAsState().value.dimWatched
    if (!on || app.current != Screen.Subs) return false
    return remember(v.id, app.store) {
        app.store.lib.state.map { l -> l.hist.any { it.id == v.id } }.distinctUntilChanged()
    }.collectAsState(initial = app.store.lib.value.hist.any { it.id == v.id }).value
}

@Composable
fun VideoCard(v: Video, app: AppState, queue: List<Video> = emptyList()) {
    if (app.dismissed(v)) return
    if (!app.kidsAllow(v.channelId)) return
    val calm = app.store.settings.value.calm
    val menu = remember { mutableStateOf(false) }
    // as the web app 1.0 draws them: a rounded picture (on a phone inside the page's 12dp margin,
    // one video per row), the avatar lined up with its edge, a bold title, the rows well apart
    val phone = LocalCompact.current
    val bleed = phone && LocalPlatform.current.touch
    Column(Modifier.fillMaxWidth().padding(horizontal = if (phone && !bleed) 12.dp else 0.dp)
        .warmOnPress(app, v).tvClickable(RoundedCornerShape(if (bleed) 0.dp else 18.dp), onLongClick = { menu.value = true }) { app.watch(v, queue) }.padding(bottom = if (bleed) 20.dp else if (phone) 22.dp else 32.dp)) {
        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.fillMaxWidth(), rounded = if (bleed) 0 else 16)
        Row(Modifier.padding(top = if (phone) 10.dp else 12.dp, start = if (bleed) 12.dp else 0.dp, end = if (bleed) 4.dp else 0.dp)) {
            if (v.channelId.isNotEmpty()) {
                Avatar(channelAvatar(app, v.channelId, v.avatar), 36,
                    Modifier.notOnTv().clickable { app.go(Screen.Channel(v.channelId, v.author)) })
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(titleOf(v, app), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(v.details(app, calm), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
            }
            VideoMenu(v, app, openState = menu)
        }
    }
}

/** Compact row: small thumbnail on the left (related videos, playlists, history). */
@Composable
fun VideoRow(v: Video, app: AppState, queue: List<Video> = emptyList(), extra: List<Pair<String, () -> Unit>> = emptyList(), thumbWidth: Dp = 168.dp, big: Boolean = false, onClick: (() -> Unit)? = null) {
    if (app.dismissed(v)) return
    if (!app.kidsAllow(v.channelId)) return
    val calm = app.store.settings.value.calm
    val menu = remember { mutableStateOf(false) }
    // a narrow column (a small window, a split screen): the picture gives way so the title stays readable
    androidx.compose.foundation.layout.BoxWithConstraints { val tw = minOf(thumbWidth, maxWidth * 0.42f)
    Row(
        Modifier.fillMaxWidth().let { if (onClick == null) it.warmOnPress(app, v) else it }.tvClickable(RoundedCornerShape(16.dp), onLongClick = { menu.value = true }) { if (onClick != null) onClick() else app.watch(v, queue) }.padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // big: YouTube's search results on a computer, a large picture and a larger title beside it
        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.width(tw), rounded = if (big) 18 else 12)
        Column(Modifier.weight(1f).padding(start = if (big) 16.dp else 10.dp)) {
            val title = titleOf(v, app)
            if (big) Text(title, fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            else Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(v.details(app, calm), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        }
        VideoMenu(v, app, extra, openState = menu)
    }
    }
}

@Composable
fun ChannelRow(c: Channel, app: AppState) {
    Row(
        Modifier.fillMaxWidth().tvClickable(RoundedCornerShape(16.dp)) { app.go(Screen.Channel(c.id, c.name)) }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // the picture at the start (it sat alone in the middle of a thumbnail's width)
        Avatar(c.avatar, if (LocalCompact.current) 56 else 88)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(c.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (c.handle.isNotEmpty()) Text(c.handle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (c.subsText.isNotEmpty()) Text(c.subsText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        SubscribeButton(c.id, c.name, c.avatar, app)
    }
}

@Composable
fun PlaylistRow(p: Playlist, app: AppState) {
    Row(
        Modifier.fillMaxWidth().tvClickable(RoundedCornerShape(16.dp)) { app.go(Screen.Playlist(p.id, p.title)) }.padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // with thumbnails off the box stays (it carries the video count) but is left plain
        Box(Modifier.width(if (app.store.settings.value.hideThumbs) 72.dp else 168.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))) {
            if (!app.store.settings.value.hideThumbs) Img(p.thumb, Modifier.fillMaxSize())
            else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant))
            Row(
                Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color(0xB3000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Sym.PlaylistPlay.outline, null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(p.countText, color = Color.White, fontSize = 12.sp)
            }
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(p.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOf(p.author, tr("Playlist")).filter { it.isNotEmpty() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SubscribeButton(cid: String, name: String, thumb: String, app: AppState) {
    // collected, so the button turns over the moment you press it (it used to wait for the page to reload)
    val subbed = cid in app.store.lib.state.collectAsState().value.subs
    // from the bright pill to the grey one (and back) in a short fade, not a jump
    val c = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (subbed) c.surfaceVariant else c.primary, tween(Motion.MEDIUM))
    val fg by animateColorAsState(if (subbed) c.onSurface else c.onPrimary, tween(Motion.MEDIUM))
    val pop = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // subscribed, with the bell in use: the pill carries the channel's bell and opens YouTube's menu (all, none, unsubscribe)
    val set by app.store.settings.state.collectAsState()
    val withBell = subbed && app.bellShown()
    val muted = cid in set.bellMuted
    var menu by remember { mutableStateOf(false) }
    fun unsubscribe() {
        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff)
        app.store.subscribe(cid, name, thumb, false)
    }
    Box {
        Button(
            onClick = {
                if (withBell) { menu = true; return@Button }
                if (subbed) { unsubscribe(); return@Button }
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                app.store.subscribe(cid, name, thumb, true)
                scope.launch { pop.snapTo(0.9f); pop.animateTo(1f, spring(0.4f, Spring.StiffnessMedium)) }
            },
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = bg, contentColor = fg),
            contentPadding = PaddingValues(start = if (withBell) 12.dp else 18.dp, end = if (withBell) 10.dp else 18.dp),
            modifier = Modifier.height(40.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value },
        ) {
            if (withBell) Icon(if (muted) Sym.Notifications.outline else Sym.Notifications.fill, null, Modifier.padding(end = 6.dp).size(18.dp))
            Text(tr(if (subbed) "Subscribed" else "Subscribe"), fontSize = 14.sp, fontWeight = FontWeight.Bold)
            if (withBell) Icon(Sym.KeyboardArrowDown.outline, null, Modifier.padding(start = 2.dp).size(18.dp))
        }
        androidx.compose.material3.DropdownMenu(menu, onDismissRequest = { menu = false }) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr("All notifications")) },
                leadingIcon = { Icon(Sym.Notifications.fill, null) },
                trailingIcon = { if (!muted) Icon(Sym.Check.outline, null) },
                onClick = { menu = false; app.store.settings.update { it.copy(bellMuted = it.bellMuted - cid) } },
            )
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr("None")) },
                leadingIcon = { Icon(Sym.Notifications.outline, null) },
                trailingIcon = { if (muted) Icon(Sym.Check.outline, null) },
                onClick = { menu = false; app.store.settings.update { it.copy(bellMuted = (it.bellMuted - cid) + cid) } },
            )
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr("Unsubscribe")) },
                leadingIcon = { Icon(Sym.Close.outline, null) },
                onClick = {
                    menu = false
                    unsubscribe()
                    app.store.settings.update { it.copy(bellMuted = it.bellMuted - cid) }
                    app.toast(tr("Unsubscribed"), tr("Undo")) { app.store.subscribe(cid, name, thumb, true) }
                },
            )
        }
    }
}

@Composable
fun Busy(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp)) }
}

@Composable
fun Problem(msg: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(msg, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (retry != null) Button(onClick = retry, modifier = Modifier.padding(top = 12.dp)) { Text(tr("Try again")) }
    }
}

@Composable
fun Empty(msg: String) {
    Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
        Text(msg, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun idOf(x: Any?): Any? = (x as? Item)?.id ?: (x as? app.tubehaus.engine.Comment)?.id ?: x

/** Loads a first page, then more pages as the end of the list comes into view. */
class Pager<T>(private val first: suspend () -> Page<T>, private val more: suspend (String) -> Page<T>) {
    val items = androidx.compose.runtime.mutableStateListOf<T>()
    var next by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var started = false

    suspend fun load() {
        if (loading) return
        loading = true; error = null
        try {
            val p = first()
            items.clear(); items.addAll(p.items); next = p.next
        } catch (e: Exception) {
            error = e.message ?: tr("Something went wrong")
        } finally { loading = false; started = true }
    }

    suspend fun loadMore() {
        val t = next ?: return
        if (loading) return
        loading = true
        try {
            val p = more(t)
            val have = items.map(::idOf).toHashSet()
            items.addAll(p.items.filter { idOf(it) !in have })
            next = p.next.takeIf { it != t && p.items.isNotEmpty() }
        } catch (e: Exception) {
            next = null
        } finally { loading = false }
    }
}

@Composable
fun <T> rememberPager(key: Any?, first: suspend () -> Page<T>, more: suspend (String) -> Page<T>): Pager<T> {
    val p = remember(key) { Pager(first, more) }
    LaunchedEffect(key) { if (!p.started) p.load() }
    return p
}

/** A responsive list of items: one column on a phone, a grid of cards on a wide window. */
@Composable
fun ItemGrid(
    items: List<Item>,
    app: AppState,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    loading: Boolean = false,
    onEnd: (suspend () -> Unit)? = null,
    rows: Boolean = false,
    header: (@Composable () -> Unit)? = null,
    /** with rows: one column of large rows down the middle, as YouTube lists search results on a computer */
    wideRows: Boolean = false,
    /** the cards look on Home: the first video large */
    hero: Boolean = false,
    /** pulled down (touch), or its tab tapped again at the top: a fresh list */
    refresh: (suspend () -> Unit)? = null,
    /** a full-width row (a shelf) after the first [shelfAt] items */
    shelf: (@Composable () -> Unit)? = null,
    shelfAt: Int = 4,
) {
    val look = LocalLook.current
    val scope = rememberCoroutineScope()
    if (onEnd != null) {
        LaunchedEffect(state, items.size) {
            snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
                if (last >= state.layoutInfo.totalItemsCount - 4) scope.launch { onEnd() }
            }
        }
    }
    val dismissed = app.store.taste.state.collectAsState().value.hiddenVideos.toSet()
    val own = app.ownList()
    val hideWatched = app.store.settings.state.collectAsState().value.hideWatched
    val pos = if (hideWatched && !own) app.store.lib.state.collectAsState().value.pos else emptyMap()
    val list = items.distinctBy { it.id }.filter { own || !(it is Video && (it.id in dismissed || hideWatched && seenToEnd(pos[it.id]))) }
    // TV: the first card takes the remote's focus when the list arrives, so the arrows work at once
    val tv = LocalPlatform.current.tv
    val first = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    if (tv) LaunchedEffect(list.isNotEmpty()) {
        if (list.isNotEmpty() && !focused) { delay(150); focused = runCatching { first.requestFocus() }.isSuccess }
    }
    val big = rows && wideRows
    // the cards already shown: those arrive once, not again each time they scroll back into view
    val seen = remember { HashSet<Any>() }
    if (list.isEmpty() && loading && header == null) { Skeleton(rows, wideRows); return }
    Refreshable(app, refresh, atTop = { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0 }, toTop = {
        if (state.firstVisibleItemIndex > 8) state.scrollToItem(8)
        state.animateScrollToItem(0)
    }) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    // the large rows' picture shrinks with the window, so a narrow one still leaves room for the title
    val bigThumb = when { maxWidth > 900.dp -> 360.dp; maxWidth > 640.dp -> 246.dp; else -> 168.dp }
    LazyVerticalGrid(
        columns = if (big) GridCells.Fixed(1) else if (rows) GridCells.Adaptive(560.dp) else if (tv) GridCells.Fixed(4)
            else if (look == 3 && !app.desk) GridCells.Adaptive(330.dp) else GridCells.Adaptive(320.dp),
        state = state,
        modifier = Modifier.let { if (big) it.widthIn(max = 1120.dp) else it }.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(if (app.desk && !rows) 16.dp else if (LocalCompact.current || look == 3) 0.dp else if (tv) 22.dp else 20.dp),
        contentPadding = PaddingValues(horizontal = if (LocalCompact.current) 0.dp else if (tv) TV_EDGE else 24.dp, vertical = if (tv) 16.dp else 8.dp),
    ) {
        if (header != null) item(span = { GridItemSpan(maxLineSpan) }) { header() }
        // with a shelf: the first items, the shelf across, the rest
        val cut = if (shelf != null) minOf(shelfAt, list.size) else list.size
        val cell: @Composable (Int, Item) -> Unit = { i, it ->
            Box((if (tv && it.id == list[0].id) Modifier.focusRequester(first) else Modifier).arrive(it.id, i, seen).let { m -> if (it is Video && watchedDim(app, it)) m.alpha(0.45f) else m }) {
                when (it) {
                    is Video -> if (rows) VideoRow(it, app, thumbWidth = if (big) bigThumb else 168.dp, big = big)
                        // TV: the big-screen card, which grows in a white frame when chosen
                        else if (tv) TvCard(it, app, Modifier.fillMaxWidth().padding(bottom = 30.dp))
                        else if (hero && i == 0) HeroCard(it, app)
                        // a computer: YouTube's website's card (no box), whatever the design
                        else if (look == 3 && !app.desk) BigCard(it, app)
                        else VideoCard(it, app)
                    is Channel -> ChannelRow(it, app)
                    is Playlist -> PlaylistRow(it, app)
                }
            }
        }
        itemsIndexed(list.take(cut), key = { _, it -> it.id }, contentType = { _, it -> kindOf(it) }, span = { i, it -> if (it is Video && !rows && !(hero && i == 0)) GridItemSpan(1) else GridItemSpan(maxLineSpan) }) { i, it -> cell(i, it) }
        if (shelf != null && list.isNotEmpty()) item(key = "shelf", span = { GridItemSpan(maxLineSpan) }) { shelf() }
        itemsIndexed(list.drop(cut), key = { _, it -> it.id }, contentType = { _, it -> kindOf(it) }, span = { i, it -> if (it is Video && !rows && !(hero && i + cut == 0)) GridItemSpan(1) else GridItemSpan(maxLineSpan) }) { i, it -> cell(i + cut, it) }
        if (loading) item(span = { GridItemSpan(maxLineSpan) }, contentType = "busy") { Busy() }
    }
    }
    }
}

/**
 * A list that can be made fresh, as YouTube's: pulled down from the top on a touch screen it reloads
 * (a spinner comes down with the finger); its tab tapped again glides it back to the top, or reloads
 * it when it is already there.
 */
@Composable
fun Refreshable(app: AppState, refresh: (suspend () -> Unit)?, atTop: () -> Boolean, toTop: suspend () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val again: () -> Unit = {
        if (refresh != null && !busy) {
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
            scope.launch { busy = true; try { refresh() } finally { busy = false } }
        }
    }
    val tick = app.reselect
    val start = remember { tick }
    LaunchedEffect(tick) { if (tick != start) { if (atTop()) again() else toTop() } }
    val home = app.homeKey
    val homeStart = remember { home }
    LaunchedEffect(home) { if (home != homeStart && !atTop()) toTop() }
    if (refresh != null && app.platform.touch && !app.platform.tv) {
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(busy, again, Modifier.fillMaxSize()) { content() }
    } else content()
}

/**
 * What the web app shows while a page loads: soft grey shapes where the pictures and the lines of text
 * will be, a light sweeping across them, instead of a spinner. rows: the list form (a picture on the
 * left); wide: the one large column of search results on a computer.
 */
@Composable
fun Skeleton(rows: Boolean = false, wide: Boolean = false) {
    val phone = LocalCompact.current
    val sweep by rememberInfiniteTransition().animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart),
    )
    val grey = MaterialTheme.colorScheme.surfaceContainer
    val light = MaterialTheme.colorScheme.surfaceContainerHighest
    fun Modifier.bone(shape: Shape = RoundedCornerShape(6.dp)) = this.clip(shape).background(grey).drawBehind {
        val w = size.width
        val x = -0.5f * w + sweep * 2f * w
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, light, Color.Transparent), startX = x - w * 0.3f, endX = x + w * 0.3f))
    }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val big = rows && wide
        val thumb = when { !big -> 168.dp; maxWidth > 900.dp -> 360.dp; maxWidth > 640.dp -> 246.dp; else -> 168.dp }
        LazyVerticalGrid(
            columns = if (big) GridCells.Fixed(1) else if (rows) GridCells.Adaptive(560.dp) else GridCells.Adaptive(320.dp),
            modifier = Modifier.let { if (big) it.widthIn(max = 1120.dp) else it }.fillMaxSize(),
            userScrollEnabled = false,
            horizontalArrangement = Arrangement.spacedBy(if (phone) 0.dp else 20.dp),
            contentPadding = PaddingValues(horizontal = if (phone) 0.dp else 24.dp, vertical = 8.dp),
        ) {
            items(12) {
                if (rows) Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Box(Modifier.width(thumb).aspectRatio(16f / 9f).bone(RoundedCornerShape(if (big) 18.dp else 12.dp)))
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                        Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                        Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.5f).height(12.dp).bone())
                    }
                } else Column(Modifier.padding(horizontal = if (phone) 12.dp else 0.dp).padding(bottom = if (phone) 22.dp else 32.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).bone(RoundedCornerShape(16.dp)))
                    Row(Modifier.padding(top = 12.dp, end = 12.dp)) {
                        Box(Modifier.size(36.dp).bone(CircleShape))
                        Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                            Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.6f).height(12.dp).bone())
                        }
                    }
                }
            }
        }
    }
}

/** a grey stand-in with a light sweeping across it, for what is still loading (see [Skeleton]) */
@Composable
fun Modifier.bone(shape: Shape = RoundedCornerShape(6.dp)): Modifier {
    val sweep by rememberInfiniteTransition().animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart),
    )
    val grey = MaterialTheme.colorScheme.surfaceContainer
    val light = MaterialTheme.colorScheme.surfaceContainerHighest
    return this.clip(shape).background(grey).drawBehind {
        val w = size.width
        val x = -0.5f * w + sweep * 2f * w
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, light, Color.Transparent), startX = x - w * 0.3f, endX = x + w * 0.3f))
    }
}

/** a video still loading: a full-width card ([big], phones) or a row with a picture on the left */
@Composable
fun BoneVideo(big: Boolean, thumb: Dp = 168.dp) {
    if (big) Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).bone(RoundedCornerShape(0.dp)))
        Row(Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp)) {
            Box(Modifier.size(36.dp).bone(CircleShape))
            Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
                Box(Modifier.fillMaxWidth(0.9f).height(16.dp).bone())
                Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.6f).height(12.dp).bone())
            }
        }
    } else Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Box(Modifier.width(thumb).aspectRatio(16f / 9f).bone(RoundedCornerShape(12.dp)))
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
            Box(Modifier.fillMaxWidth(0.9f).height(14.dp).bone())
            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.5f).height(11.dp).bone())
        }
    }
}

/** a comment still loading */
@Composable
fun BoneComment() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Box(Modifier.size(32.dp).bone(CircleShape))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Box(Modifier.fillMaxWidth(0.35f).height(11.dp).bone())
            Box(Modifier.padding(top = 8.dp).fillMaxWidth(0.95f).height(13.dp).bone())
            Box(Modifier.padding(top = 6.dp).fillMaxWidth(0.7f).height(13.dp).bone())
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp))
}

// ---------------------------------------------------------------- rounded, tonal pieces
// The quieter look of music apps such as Flow: soft grey boxes with big round corners instead of
// lines and outlines, pill-shaped buttons, icons in circles.

private val PillShape = RoundedCornerShape(50)

/** a pill-shaped button: grey, or [filled] with the text colour (the main action, such as Play all) */
@Composable
fun PillButton(
    label: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, filled: Boolean = false,
    enabled: Boolean = true, modifier: Modifier = Modifier, height: Dp = 44.dp, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val fg = if (filled) c.surface else c.onSurface
    Row(
        modifier.height(height).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.clip(PillShape)
            .background(if (filled) c.onSurface else c.surfaceVariant)
            .then(if (enabled) Modifier.tvClickable(PillShape, sink = 0.94f, onClick = onClick) else Modifier)
            .padding(horizontal = if (label.isEmpty()) 12.dp else 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = fg)
        if (icon != null && label.isNotEmpty()) Spacer(Modifier.width(8.dp))
        if (label.isNotEmpty()) Text(label, color = fg, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** a round grey button with an icon; [on] tints it teal (shuffle or repeat switched on) */
@Composable
fun RoundIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector, label: String?, size: Dp = 44.dp, on: Boolean = false,
    tint: Color = Color.Unspecified, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Box(
        modifier.size(size).tvClickable(CircleShape, sink = 0.9f, onClick = onClick).clip(CircleShape).background(if (on) accentSoft else c.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(size * 0.5f), tint = if (on) accent else if (tint != Color.Unspecified) tint else c.onSurface)
    }
}

/** a small label in the accent colour above a group of rows ("Your content", "Playlists") */
@Composable
fun GroupLabel(text: String) = SectionLabel(text, Modifier.padding(start = 4.dp))

/**
 * rows as one segmented group: the group's outer corners large, each row its own
 * piece with small corners, 2 dp apart
 */
@Composable
fun RowGroup(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}

/** a row of a [RowGroup]: the icon, a title, a line under it, a count, an arrow */
@Composable
fun GroupRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String = "", trailing: String = "",
    arrow: Boolean = true, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(c.surfaceContainer)
            .tvClickable(RoundedCornerShape(6.dp), onClick = onClick).padding(horizontal = 18.dp, vertical = if (sub.isEmpty()) 18.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = accent)
        Column(Modifier.weight(1f).padding(start = 18.dp, end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing.isNotEmpty()) Text(trailing, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        if (arrow) Icon(Sym.ChevronRight.outline, null, Modifier.padding(start = 4.dp).size(22.dp), tint = c.onSurfaceVariant)
    }
}

/** a shelf's title, with its icon; when it opens a page, the whole line does, with an arrow at the end */
@Composable
fun ShelfTitle(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onMore: (() -> Unit)? = null, end: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onMore != null) Modifier.tvClickable(RoundedCornerShape(12.dp), onClick = onMore) else Modifier)
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(end = 10.dp).size(22.dp))
        Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (end != null) end()
        if (onMore != null) Icon(Sym.ChevronRight.outline, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** a search box as a grey pill, without the outline */
@Composable
fun SearchField(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    leading: androidx.compose.ui.graphics.vector.ImageVector = Sym.Search.outline, onSearch: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    androidx.compose.material3.TextField(
        value, onChange, modifier.fillMaxWidth().heightIn(min = 52.dp), singleLine = true,
        shape = PillShape,
        placeholder = { Text(placeholder, maxLines = 1) },
        leadingIcon = { Icon(leading, null) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (value.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Sym.Close.outline, tr("Clear")) }
                if (trailing != null) trailing()
            }
        },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = if (onSearch != null) androidx.compose.ui.text.input.ImeAction.Search else androidx.compose.ui.text.input.ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSearch?.invoke() }),
        colors = androidx.compose.material3.TextFieldDefaults.colors(
            focusedContainerColor = c.surfaceVariant, unfocusedContainerColor = c.surfaceVariant,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
        ),
    )
}

/**
 * The top of a list of videos (a playlist, Watch later, liked videos): its picture large and
 * rounded, the name, a line about it, Play all and Shuffle, and whatever else [more] adds.
 */
@Composable
fun ListHeader(
    cover: String, title: String, line: String, enabled: Boolean, play: () -> Unit, shuffle: () -> Unit,
    /** the panel down the left of a wide window (see [SplitList]) */
    panel: Boolean = false,
    more: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    if (panel) {
        // as YouTube's website: a tall card with the cover's colours, soft, behind the cover and the words
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
            Backdrop(cover.ifEmpty { null }, Modifier.matchParentSize())
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                    if (cover.isNotEmpty()) Img(cover, Modifier.fillMaxSize())
                    else Icon(Sym.PlaylistPlay.outline, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 20.dp))
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(tr("Play all"), Sym.PlayArrow.fill, filled = true, enabled = enabled, modifier = Modifier.weight(1f), onClick = play)
                    PillButton(tr("Shuffle"), Sym.Shuffle.fill, enabled = enabled, modifier = Modifier.weight(1f), onClick = shuffle)
                }
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { more() }
            }
        }
        return
    }
    // a phone, as YouTube's app: the cover's colours soft behind the whole header, fading into the page
    Box(Modifier.fillMaxWidth()) {
    if (LocalCompact.current && cover.isNotEmpty()) {
        Backdrop(cover, Modifier.matchParentSize())
        Box(Modifier.matchParentSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(
            0.5f to androidx.compose.ui.graphics.Color.Transparent, 1f to MaterialTheme.colorScheme.surface)))
    }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp)) {
        val wide = maxWidth > 700.dp
        val pic: @Composable (Modifier) -> Unit = { m ->
            Box(m.aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                if (cover.isNotEmpty()) Img(cover, Modifier.fillMaxSize())
                else Icon(Sym.PlaylistPlay.outline, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val words: @Composable () -> Unit = {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            // narrow: the two buttons share the width, as YouTube's app
            Row(Modifier.padding(top = 14.dp).then(if (wide) Modifier else Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PillButton(tr("Play all"), Sym.PlayArrow.fill, filled = true, enabled = enabled, onClick = play, modifier = if (wide) Modifier else Modifier.weight(1f))
                PillButton(tr("Shuffle"), Sym.Shuffle.fill, enabled = enabled, onClick = shuffle, modifier = if (wide) Modifier else Modifier.weight(1f))
            }
            androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { more() }
        }
        if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
            pic(Modifier.width(360.dp))
            Column(Modifier.weight(1f).padding(start = 24.dp)) { words() }
        } else Column {
            pic(Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            words()
        }
    }
    }
}

/**
 * A playlist's page: on a wide window the cover, title and buttons stay in a panel on the left while
 * the videos scroll on the right, as on YouTube's website; narrower, the header scrolls away at the
 * top of the list. [list] gets whether it should put the header in itself.
 */
@Composable
fun SplitList(side: @Composable () -> Unit, list: @Composable (headerInList: Boolean) -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = maxWidth
        if (w > 1000.dp && !LocalPlatform.current.tv) Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(minOf(400.dp, w * 0.34f)).fillMaxHeight().padding(start = 16.dp, top = 8.dp, bottom = 16.dp)) { side() }
            Box(Modifier.weight(1f).fillMaxHeight()) { list(false) }
        } else list(true)
    }
}

/**
 * The web's cardIn: a card rises 16dp into place, fades in and grows to its size, the first dozen one
 * after another (30 ms apart), each card once (seen holds the ones that have arrived). Not on a TV.
 */
@Composable
fun Modifier.arrive(key: Any, order: Int, seen: MutableSet<Any>): Modifier {
    val platform = LocalPlatform.current
    if (platform.tv) return this
    val fresh = remember(key) {
        // the time the list first showed, kept in the same set
        if (seen.none { it is ArriveStart }) seen.add(ArriveStart(Sys.nowMs()))
        seen.add(key)
    }
    if (!fresh) return this
    // with a mouse, only the cards the page opens with come in this way; the ones the wheel brings are simply
    // there, as on a web page (cards rising under a turning wheel looked like a phone)
    if (!platform.touch) {
        val start = seen.firstNotNullOfOrNull { it as? ArriveStart }?.at ?: 0L
        if (remember(key) { Sys.nowMs() - start } > ARRIVE_FIRST_MS) return this
    }
    val a = remember(key) { Animatable(0f) }
    LaunchedEffect(key) {
        if (order in 1..11) delay(order * 30L)
        a.animateTo(1f, tween(500, easing = Motion.out))
    }
    return graphicsLayer {
        alpha = a.value
        translationY = (1f - a.value) * 16.dp.toPx()
        val s = 0.985f + 0.015f * a.value
        scaleX = s; scaleY = s
    }
}

/** when a list's first cards arrived (Modifier.arrive) */
private data class ArriveStart(val at: Long)

/** with a mouse, cards that show up this long after the list opened (scrolled to) don't animate */
private const val ARRIVE_FIRST_MS = 1500L

@Composable
fun Narrow(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 900.dp).fillMaxWidth()) { content() }
    }
}


// ---------------------------------------------------------------------- the looks (Settings → Design)

/** the kind of card an item becomes: lists reuse a scrolled-away card only for one of the same kind, which keeps scrolling smooth */
fun kindOf(it: Item): Int = when (it) { is Video -> if (it.short) 1 else 0; is Channel -> 2; else -> 3 }

/** Design 3 (TubeHaus 1.5): an opaque rounded box with the channel's picture; a plain card on a phone */
@Composable
fun BigCard(v: Video, app: AppState, queue: List<Video> = emptyList()) {
    if (app.dismissed(v)) return
    // the opaque box around every video made the lists heavy: a plain card on a phone
    if (LocalCompact.current) { VideoCard(v, app, queue); return }
    if (!app.kidsAllow(v.channelId)) return
    val menu = remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(24.dp)
    val c = MaterialTheme.colorScheme
    val calm = app.store.settings.value.calm
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 7.dp)
            .clip(shape).background(c.surfaceContainer)
            .tvClickable(shape, onLongClick = { menu.value = true }) { app.watch(v, queue) }.padding(8.dp),
    ) {
        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.fillMaxWidth(), rounded = 18)
        Row(Modifier.padding(top = 10.dp, start = 2.dp, bottom = 4.dp)) {
            if (v.channelId.isNotEmpty()) {
                Avatar(channelAvatar(app, v.channelId, v.avatar), 34,
                    Modifier.notOnTv().clickable { app.go(Screen.Channel(v.channelId, v.author)) })
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(titleOf(v, app), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                // the channel, views and age, as on the classic card
                Text(v.details(app, calm), style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
            VideoMenu(v, app, openState = menu)
        }
    }
}

/** Design 1 (cards): Home's first video, large, its title over the picture */
@Composable
fun HeroCard(v: Video, app: AppState, queue: List<Video> = emptyList()) {
    if (app.dismissed(v)) return
    if (!app.kidsAllow(v.channelId)) return
    val menu = remember { mutableStateOf(false) }
    val (progress, watched) = rememberWatchUi(app, v.id)
    val phone = LocalCompact.current
    val calm = app.store.settings.value.calm
    val shape = RoundedCornerShape(26.dp)
    Box(
        // a phone: the picture as it is; a computer: a wide banner cut from it, so it doesn't fill the window
        Modifier.fillMaxWidth().padding(horizontal = if (phone) 12.dp else 5.dp).padding(bottom = 18.dp, top = 4.dp)
            .aspectRatio(if (phone) 16f / 9f else 2.6f)
            .clip(shape).tvClickable(shape, onLongClick = { menu.value = true }) { app.watch(v, queue) },
    ) {
        Img(if (phone || app.platform.weak) v.thumb else v.thumbHigh, Modifier.fillMaxSize())
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0xD9000000))))
        if (watched) WatchedBadge(tv = LocalPlatform.current.tv)
        val label = v.badge()
        if (label.isNotEmpty()) Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).background(if (v.live) Red else Color(0xB3000000), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp))
        Column(Modifier.align(Alignment.BottomStart).padding(start = if (phone) 18.dp else 28.dp, end = 56.dp, bottom = if (phone) 16.dp else 24.dp)
            .widthIn(max = 720.dp)) {
            Text(titleOf(v, app), color = Color.White, fontSize = if (phone) 19.sp else 26.sp, fontWeight = FontWeight.ExtraBold,
                lineHeight = if (phone) 24.sp else 32.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(v.details(app, calm), color = Color(0xD9FFFFFF), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        }
        if (progress != null) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF))) {
            Box(Modifier.fillMaxWidth(progress).height(4.dp).background(Red))
        }
        Box(Modifier.align(Alignment.BottomEnd).padding(6.dp)) { VideoMenu(v, app, openState = menu) }
    }
}

/** the last video you opened, if you left it in the middle (and its Continue card wasn't closed); null otherwise */
@Composable
fun resumeVideo(app: AppState): Video? {
    val lib by app.store.lib.state.collectAsState()
    val set by app.store.settings.state.collectAsState()
    if (!set.continueHome) return null
    val m = lib.hist.firstOrNull() ?: return null
    val p = lib.pos[m.id] ?: return null
    val t = p.getOrNull(0) ?: 0L; val len = p.getOrNull(1) ?: 0L
    if (m.live || len <= 0 || t <= 20 || t >= len - 30 || m.id == set.resumeHidden) return null
    return m.video().takeIf { app.kidsAllow(it.channelId) }
}

/**
 * Home's first card when the last video you opened was left in the middle, after the app was closed too:
 * its picture with how far you got, and Continue, which opens it where you stopped (Playback resumes from the
 * saved point). Settings → Continue watching on Home turns it off; its × leaves this video out.
 */
@Composable
fun ResumeCard(app: AppState) {
    val v = resumeVideo(app) ?: return
    val p = app.store.lib.state.collectAsState().value.pos[v.id] ?: return
    val phone = LocalCompact.current
    Row(
        Modifier.padding(horizontal = if (phone) 12.dp else 4.dp, vertical = 8.dp).widthIn(max = 760.dp).fillMaxWidth()
            .clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(RoundedCornerShape(18.dp)) { app.watch(v) }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(v, app, Modifier.width(if (phone) 136.dp else 200.dp), rounded = 12)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(tr("Pick up where you left off"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(titleOf(v, app), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            Text(duration(p[0].toInt()).ifEmpty { "0:00" } + " / " + duration(p[1].toInt()), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            androidx.compose.material3.FilledTonalButton(onClick = { app.watch(v) }, modifier = Modifier.padding(top = 8.dp)) {
                Icon(Sym.PlayArrow.fill, null, Modifier.size(18.dp))
                Text(tr("Continue"), Modifier.padding(start = 6.dp))
            }
        }
        IconButton(onClick = { app.store.settings.update { it.copy(resumeHidden = v.id) } }) { Icon(Sym.Close.outline, tr("Close")) }
    }
}

/**
 * Back closes this first while [enabled] (a panel, the lyrics...), then goes back as usual. Hooks
 * stack: the newest one gets Back first, and one that is off lets it through, so a panel left open
 * on a page that is no longer in front never swallows a press.
 */
@Composable
fun BackHook(app: AppState, enabled: Boolean, onBack: () -> Unit) {
    val on by androidx.compose.runtime.rememberUpdatedState(enabled)
    val act by androidx.compose.runtime.rememberUpdatedState(onBack)
    androidx.compose.runtime.DisposableEffect(app) {
        val h: () -> Boolean = { if (on) { act(); true } else false }
        app.backHooks.add(h)
        onDispose { app.backHooks.remove(h) }
    }
}

/**
 * One piece of a segmented group (Material 3 Expressive): rounded large at the group's
 * outer corners and small between pieces, 2 dp apart, on the raised surface colour.
 */
@Composable
fun Segment(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val big = 24.dp
    val small = 6.dp
    val shape = RoundedCornerShape(if (first) big else small, if (first) big else small, if (last) big else small, if (last) big else small)
    Box(modifier.fillMaxWidth().padding(top = if (first) 0.dp else 2.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)) { content() }
}

/** a section's name over its group: small, bold, in the accent colour */
@Composable
fun SectionLabel(t: String, modifier: Modifier = Modifier) {
    Text(t, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = accent,
        modifier = modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp))
}

/**
 * Starts fetching a video's streams the moment a finger rests on its card,
 * so the player has them by the time the tap ends. A touch that turns into a scroll asks nothing:
 * the finger has to stay put for a moment first. Not on a metered connection.
 */
@Composable
fun Modifier.warmOnPress(app: AppState, v: Video): Modifier {
    if (v.live || v.short || v.id.isEmpty()) return this
    return pointerInput(v.id) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            val still = withTimeoutOrNull(90L) {
                while (true) {
                    val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                    if (!c.pressed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: true
            if (still && !app.platform.metered()) { Streams.prefetch(app.scope, v.id); Infos.prefetch(app.scope, v.id) }
        }
    }
}

/**
 * The computer: the pointer resting on a video's picture plays the video there, silent and small (360p), as
 * YouTube does. One at a time, in a player of its own (Platform.previewPlayer); the picture stays until the
 * video's first frame is there. The stream it asks for is the one a click then opens at once.
 */
@Composable
private fun BoxScope.HoverPreview(v: Video, app: AppState, hovered: Boolean) {
    val pp = app.platform.previewPlayer ?: return
    if (!hovered || v.live || app.platform.touch || app.platform.tv || app.store.settings.value.hideThumbs) return
    val scope = rememberCoroutineScope()
    DisposableEffect(v.id) {
        val job = scope.launch {
            delay(HOVER_WAIT_MS)
            val s = runCatching { Streams.get(scope, v.id) }.getOrNull() ?: return@launch
            val set = app.store.settings.value
            pp.load(s, PlayOptions(maxHeight = 360, volume = 0f, loop = true, codec = set.codec))
        }
        onDispose {
            job.cancel()
            if (pp.state.value.videoId == v.id) pp.stop()
        }
    }
    val st by pp.state.collectAsState()
    // only once it moves: until then YouTube's picture stays
    if (st.videoId == v.id && st.positionMs > 0) pp.View(Modifier.matchParentSize().background(Color.Black))
}

private const val HOVER_WAIT_MS = 500L
