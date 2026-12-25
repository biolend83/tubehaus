package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import app.tubehaus.engine.song
import kotlinx.coroutines.launch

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
fun VideoCard(v: Video, app: AppState, queue: List<Video> = emptyList(), earlier: List<Video> = emptyList()) {
    if (app.dismissed(v)) return
    if (!app.kidsAllow(v.channelId)) return
    val calm = app.store.settings.value.calm
    val menu = remember { mutableStateOf(false) }
    // as the web app 1.0 draws them: a rounded picture (on a phone inside the page's 12dp margin,
    // one video per row), the avatar lined up with its edge, a bold title, the rows well apart
    val phone = LocalCompact.current
    val bleed = false
    Column(Modifier.fillMaxWidth().padding(horizontal = if (phone && !bleed) 12.dp else 0.dp)
        .warmOnPress(app, v).tvClickable(Round(if (bleed) 0.dp else 18.dp), onLongClick = { menu.value = true }) { app.watch(v, queue, before = earlier) }.padding(bottom = if (bleed) 20.dp else if (phone) 22.dp else 32.dp)) {
        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.fillMaxWidth(), rounded = if (bleed) 0 else 16)
        Row(Modifier.padding(top = if (phone) 10.dp else 12.dp, start = if (bleed) 12.dp else 0.dp, end = if (bleed) 4.dp else 0.dp)) {
            if (v.channelId.isNotEmpty()) {
                Avatar(channelAvatar(app, v.channelId, v.avatar), 38,
                    Modifier.notOnTv().clickable { app.go(Screen.Channel(v.channelId, v.author)) })
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(titleOf(v, app), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
fun VideoRow(v: Video, app: AppState, queue: List<Video> = emptyList(), earlier: List<Video> = emptyList(), extra: List<Pair<String, () -> Unit>> = emptyList(), thumbWidth: Dp = 168.dp, big: Boolean = false, onClick: (() -> Unit)? = null) {
    if (app.dismissed(v)) return
    if (!app.kidsAllow(v.channelId)) return
    val calm = app.store.settings.value.calm
    val menu = remember { mutableStateOf(false) }
    // a narrow column (a small window, a split screen): the picture gives way so the title stays readable
    androidx.compose.foundation.layout.BoxWithConstraints { val tw = minOf(thumbWidth, maxWidth * 0.42f)
    Row(
        Modifier.fillMaxWidth().let { if (onClick == null) it.warmOnPress(app, v) else it }.tvClickable(Round(16.dp), onLongClick = { menu.value = true }) { if (onClick != null) onClick() else app.watch(v, queue, before = earlier) }.padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // big: YouTube's search results on a computer, a large picture and a larger title beside it
        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.width(tw), rounded = if (big) 20 else 14)
        Column(Modifier.weight(1f).padding(start = if (big) 16.dp else 12.dp, top = 2.dp)) {
            val title = titleOf(v, app)
            if (big) Text(title, fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            else Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(Round(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(Round(24.dp)) { app.go(Screen.Channel(c.id, c.name)) }.padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // the picture at the start (it sat alone in the middle of a thumbnail's width)
        Avatar(c.avatar, if (LocalCompact.current) 56 else 88)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(c.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (c.handle.isNotEmpty()) Text(c.handle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (c.subsText.isNotEmpty()) Text(c.subsText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        SubscribeButton(c.id, c.name, c.avatar, app)
    }
}

@Composable
fun PlaylistRow(p: Playlist, app: AppState) {
    Row(
        Modifier.fillMaxWidth().tvClickable(Round(16.dp)) { app.go(Screen.Playlist(p.id, p.title, p.seed)) }.padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // with thumbnails off the box stays (it carries the video count) but is left plain
        val w = if (app.store.settings.value.hideThumbs) 72.dp else 168.dp
        // two cards peeking out above the picture: a list of videos, not one
        Box(Modifier.width(w)) {
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth(0.8f).height(4.dp).clip(Round(topStart = 6.dp, topEnd = 6.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)))
        Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).fillMaxWidth(0.9f).height(4.dp).clip(Round(topStart = 6.dp, topEnd = 6.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)))
        Box(Modifier.padding(top = 8.dp).fillMaxWidth().aspectRatio(16f / 9f).clip(Round(14.dp))) {
            if (!app.store.settings.value.hideThumbs) Img(p.thumb, Modifier.fillMaxSize())
            else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant))
            Row(
                Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color(0xB3000000), Round(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Sym.PlaylistPlay.outline, null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(p.countText, color = Color.White, fontSize = 12.sp)
            }
        }
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(p.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val kind = when (p.kind) { Playlist.Kind.MIX -> tr("Mix"); Playlist.Kind.ALBUM -> tr("Album"); else -> tr("Playlist") }
            Text(listOf(p.author, kind).filter { it.isNotEmpty() }.joinToString(" · "),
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
    val scope = rememberQuietScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // subscribed, with the bell in use: the pill carries the channel's bell and opens YouTube's menu (all, none, unsubscribe)
    val set by app.store.settings.state.collectAsState()
    val withBell = subbed && app.bellShown()
    val muted = cid in set.bellMuted
    var menu by remember { mutableStateOf(false) }
    var grouping by remember { mutableStateOf(false) }
    if (grouping) GroupPicker(app, setOf(cid)) { grouping = false }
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
            modifier = Modifier.burst(subbed, c.primary, count = 12, reach = 1.6f).height(40.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value },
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
            // straight after subscribing, without looking the channel up in the list first (#709)
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr("Add to a group")) },
                leadingIcon = { Icon(Sym.LibraryAdd.outline, null) },
                onClick = { menu = false; grouping = true },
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

/** Design 3 (TubeHaus 1.5): an opaque rounded box with the channel's picture; a plain card on a phone */
@Composable
fun BigCard(v: Video, app: AppState, queue: List<Video> = emptyList()) {
    if (app.dismissed(v)) return
    // the opaque box around every video made the lists heavy: a plain card on a phone
    if (LocalCompact.current) { VideoCard(v, app, queue); return }
    if (!app.kidsAllow(v.channelId)) return
    val menu = remember { mutableStateOf(false) }
    val shape = Round(24.dp)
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
    val shape = Round(26.dp)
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
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).background(if (v.live) Red else Color(0xB3000000), Round(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp))
        Column(Modifier.align(Alignment.BottomStart).padding(start = if (phone) 18.dp else 28.dp, end = 56.dp, bottom = if (phone) 16.dp else 24.dp)
            .widthIn(max = 720.dp)) {
            Text(titleOf(v, app), color = Color.White, fontSize = if (phone) 19.sp else 26.sp, fontWeight = FontWeight.ExtraBold,
                lineHeight = if (phone) 24.sp else 32.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(v.details(app, calm), color = Color(0xD9FFFFFF), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        }
        // fills from the left in every language, as the player's bar (#390)
        if (progress != null) TimeLtr { Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF))) {
            Box(Modifier.fillMaxWidth(progress).height(4.dp).background(Red))
        } }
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

/** Continue opens the video where it stopped, with Settings → Resume off too (#589), as the web's Continue does */
fun continueVideo(app: AppState, v: Video) = app.watch(v, startSec = app.store.lib.value.pos[v.id]?.getOrNull(0))

/**
 * Home's first card when the last video you opened was left in the middle, after the app was closed too:
 * its picture with how far you got, and Continue, which opens it where you stopped ([continueVideo]).
 * Settings → Continue watching on Home turns it off; its × leaves this video out.
 */
@Composable
fun ResumeCard(app: AppState) {
    val v = resumeVideo(app) ?: return
    val p = app.store.lib.state.collectAsState().value.pos[v.id] ?: return
    val phone = LocalCompact.current
    // left playing as a song (the last song played is this one): it goes on as music, in the Music tab
    val go = {
        if (app.store.music.value.recent.firstOrNull()?.id == v.id) {
            app.playback.playSongs(listOf(v.song()), 0, radio = true, startSec = p[0])
            app.go(Screen.NowPlaying)
        } else continueVideo(app, v)
    }
    Row(
        Modifier.padding(horizontal = if (phone) 12.dp else 4.dp, vertical = 8.dp).widthIn(max = 760.dp).fillMaxWidth()
            .clip(Round(24.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(Round(24.dp)) { go() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(v, app, Modifier.width(if (phone) 136.dp else 200.dp), rounded = 16)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(tr("Pick up where you left off"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            Text(titleOf(v, app), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            // "0:00 / 12:34" in every language: right to left the two times swapped places (#390)
            Text(duration(p[0].toInt()).ifEmpty { "0:00" } + " / " + duration(p[1].toInt()), style = MaterialTheme.typography.bodySmall.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            androidx.compose.material3.Button(onClick = { go() }, modifier = Modifier.padding(top = 10.dp).height(40.dp)) {
                Icon(Sym.PlayArrow.fill, null, Modifier.size(18.dp))
                Text(tr("Continue"), Modifier.padding(start = 6.dp))
            }
        }
        IconButton(onClick = { app.store.settings.update { it.copy(resumeHidden = v.id) } }) { Icon(Sym.Close.outline, tr("Close")) }
    }
}
