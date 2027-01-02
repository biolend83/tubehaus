package app.tubehaus.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Heat
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// ------------------------------------------------------------------ Jump ahead

/**
 * Where "Jump ahead" goes from [nowMs]: the start of the next part most people replay, as YouTube's
 * Premium button does. The most-replayed graph is cut into equal slices; the first slice at least
 * 10 seconds on that stands out (a local top, well above where you are now) is the place, moved back
 * to where its rise begins so the moment isn't missed. Null when nothing ahead stands out.
 */
fun jumpAheadTarget(heat: Heat, nowMs: Long, durMs: Long): Long? {
    val pts = heat.points
    if (pts.size < 8 || heat.spanMs <= 0) return null
    val slice = heat.spanMs.toDouble() / pts.size
    val here = (nowMs / slice).toInt().coerceIn(0, pts.lastIndex)
    val base = pts[here]
    val from = ((nowMs + 10_000) / slice).toInt()
    for (i in from until pts.size) {
        val v = pts[i]
        val top = v >= (pts.getOrNull(i - 1) ?: 0f) && v >= (pts.getOrNull(i + 1) ?: 0f)
        if (!top || v < 0.5f || v < base + 0.15f) continue
        // back to where it starts climbing
        var s = i
        while (s > from && pts[s - 1] >= v * 0.8f) s--
        val at = (s * slice).toLong()
        return at.coerceAtMost(maxOf(0L, durMs - 3_000))
    }
    return heat.peakMs?.takeIf { it > nowMs + 10_000 && it < durMs - 3_000 }
}

/**
 * The "Jump ahead" pill: after a double tap forward it slides in at the right for a few seconds, and a
 * tap on it goes on to the part of the video most people come back to. [trigger] changes with each
 * forward jump; below zero it stays put.
 */
@Composable
fun BoxScope.JumpAheadPill(app: AppState, trigger: Int) {
    val set by app.store.settings.state.collectAsState()
    var visible by remember { mutableStateOf(false) }
    var shownAt by remember { mutableStateOf(0L) }
    LaunchedEffect(trigger) {
        if (trigger < 0) return@LaunchedEffect
        visible = true
        shownAt = Sys.nowMs()
        delay(5000)
        visible = false
    }
    val heat = app.playback.details?.heat
    val st = app.player.state.value
    val to = if (set.jumpAhead && heat != null && app.playback.video?.live != true) jumpAheadTarget(heat, st.positionMs, st.durationMs) else null
    AnimatedVisibility(visible && to != null,
        enter = fadeIn(tween(Motion.SHORT)) + slideInHorizontally(tween(Motion.SHORT)) { it / 3 },
        exit = fadeOut(tween(Motion.SHORT)) + slideOutHorizontally(tween(Motion.SHORT)) { it / 3 },
        // low on the right, above the seek bar: in the middle it came up under the finger still tapping forward, and
        // a third tap jumped minutes ahead (#456); taps in its first moment are still the forward taps
        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 72.dp)) {
        Row(
            Modifier.clip(Round(50)).background(Color(0xCC000000))
                .border(1.dp, Color(0x40FFFFFF), Round(50))
                .clickable {
                    if (Sys.nowMs() - shownAt < 1200) return@clickable
                    val t = to ?: return@clickable
                    app.player.seekTo(t)
                    visible = false
                    app.toast(tr("Jumped ahead to {t}").replace("{t}", durationMs(t)))
                }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Sym.SkipNext.fill, null, Modifier.size(18.dp), tint = Color.White)
            Text(tr("Jump ahead"), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

// ------------------------------------------------------------------ Lock screen

/**
 * Full screen, locked: the picture plays on and every touch is kept from the controls (a phone in a
 * pocket, a child watching). A tap shows the lock for a moment; tapping the lock opens it again.
 */
@Composable
fun BoxScope.LockLayer(app: AppState) {
    var shownAt by remember { mutableIntStateOf(1) }
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(shownAt) { visible = true; delay(2500); visible = false }
    Box(
        Modifier.matchParentSize().pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                shownAt++
                do {
                    val e = awaitPointerEvent()
                    e.changes.forEach { it.consume() }
                } while (e.changes.any { it.pressed })
            }
        },
    ) {
        AnimatedVisibility(visible, enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.MEDIUM)), modifier = Modifier.align(Alignment.Center)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(64.dp).clip(CircleShape).background(Color(0xB3000000))
                        .clickable { app.playback.locked = false; app.toast(tr("Screen unlocked")) },
                    contentAlignment = Alignment.Center,
                ) { Icon(Sym.Lock.fill, tr("Unlock"), Modifier.size(30.dp), tint = Color.White) }
                Text(tr("Screen locked. Tap the lock to unlock"), color = Color.White, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp).clip(Round(50)).background(Color(0x99000000))
                        .padding(horizontal = 12.dp, vertical = 5.dp))
            }
        }
    }
}

// ------------------------------------------------------------------ Speed

/** the speeds offered as chips under the slider, as YouTube's speed sheet */
private val SPEED_CHIPS = listOf(1f, 1.25f, 1.5f, 2f, 3f)

internal fun speedText(x: Float): String {
    val r = (x * 100).roundToInt() / 100f
    val s = if (r == r.toInt().toFloat()) "${r.toInt()}.0" else r.toString().trimEnd('0')
    return s + "x"
}

/**
 * The speed page of the player's settings, as YouTube's newer sheet: the speed in big type, − and +
 * in steps of 0.05, a slider from 0.25x to 4x, and the usual speeds as chips. Settings' Default speed
 * offers the same, from [start] (#367).
 */
@Composable
fun ColumnScope.SpeedPicker(start: Float, pick: (Float) -> Unit) {
    var x by remember { mutableStateOf(start) }
    fun put(v: Float) {
        val r = ((v.coerceIn(0.25f, 4f) * 20).roundToInt() / 20f)
        x = r
        pick(r)
    }
    Text(speedText(x), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
        modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundStep("−", tr("Slower")) { put(x - 0.05f) }
        Slider(x, { put(it) }, valueRange = 0.25f..4f, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
        RoundStep("+", tr("Faster")) { put(x + 0.05f) }
    }
    // a flowing row, not a lazy one: on a computer this page sits in a drop-down menu, which measures its content first
    androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (v in SPEED_CHIPS) Chip(kotlin.math.abs(x - v) < 0.01f, { put(v) }, if (v == 1f) tr("Normal") else speedText(v))
    }
    // always laid out, so the dialog or the menu keeps its size and place when the speed crosses 2x;
    // seen, and read out, only above 2x
    Text(tr("Above 2x the sound may skip on some devices"), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            .let { if (x > 2f) it else it.alpha(0f).clearAndSetSemantics {} })
}

/** the player's speed page: the speed as [SpeedPicker], then the pitch */
@Composable
fun ColumnScope.SpeedPage(app: AppState) {
    val st by app.player.state.calmState()
    SpeedPicker(st.speed) { app.playback.setSpeed(it) }
    // the pitch, in semitones, apart from the speed
    if (app.player.canPitch) {
        fun pitch(v: Float) { app.pitch = v.coerceIn(-12f, 12f); app.player.setPitch(app.pitch) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Pitch"), Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            RoundStep("−", tr("Lower")) { pitch(app.pitch - 1f) }
            Text((if (app.pitch > 0) "+" else "") + app.pitch.roundToInt(), Modifier.width(48.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            RoundStep("+", tr("Higher")) { pitch(app.pitch + 1f) }
        }
        // the reset sits under the row and is always there, chosen at 0 as "Normal" among the speeds: beside
        // the row it squeezed the label to "Pit/ch" in the computer's narrow menu, and coming and going it
        // changed the menu's height, which moved − and + away from under the pointer
        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Chip(app.pitch == 0f, { pitch(0f) }, tr("Normal")) }
    }
}

@Composable
private fun RoundStep(sign: String, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Text(sign, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    }
}

// ------------------------------------------------------------------ Smart downloads

/** how many videos smart downloads keeps ready */
val SMART_COUNTS = listOf(3, 5, 10, 20, 50, 100)
private const val SMART_MAX = 500

private fun watchedToEnd(pos: List<Long>?): Boolean {
    val t = pos?.getOrNull(0) ?: return false
    val len = pos.getOrNull(1) ?: 0L
    return len > 0 && t > len - 15
}

/** [list] first, then the [feed]'s new videos: what smart downloads wants, but for the watch-again list and Home's */
internal fun smartPick(s: app.tubehaus.data.Settings, list: List<Video>, feed: List<Video>, watched: Set<String>, ended: (String) -> Boolean, nowSec: Long): List<Video> {
    val n = s.smartCount.coerceIn(1, SMART_MAX)
    val out = LinkedHashMap<String, Video>()
    for (v in list) {
        if (out.size >= n) break
        if (!v.live && !ended(v.id)) out[v.id] = v
    }
    var left = if (s.smartNew < 0) n - out.size else s.smartNew.coerceAtMost(SMART_MAX)
    val since = nowSec - s.smartDays.coerceIn(1, 60) * 86400L
    val picked = s.smartChannels.toHashSet()
    val per = HashMap<String, Int>()
    for (v in feed) {
        if (left <= 0) break
        if (v.live || v.short || v.members || v.id in watched || v.publishedAt < since || v.id in out) continue
        if (picked.isNotEmpty() && v.channelId !in picked) continue
        if (s.smartPerChannel > 0 && (per[v.channelId] ?: 0) >= s.smartPerChannel) continue
        per[v.channelId] = (per[v.channelId] ?: 0) + 1
        out[v.id] = v
        left--
    }
    return out.values.toList()
}

/** whether a video it brought, no longer wanted, goes now ([savedAt] in seconds, null: not on the device) */
internal fun smartGoes(s: app.tubehaus.data.Settings, ended: Boolean, pick: Boolean, savedAt: Long?, nowSec: Long): Boolean {
    if (ended || savedAt == null) return true
    // one from Home has no list to say it is still wanted: a week, unless another time is set
    val days = if (pick && s.smartDelete == 0) 7 else s.smartDelete
    return days == 0 || days > 0 && nowSec - savedAt > days * 86400L
}

/**
 * What smart downloads wants on the device: the playlist to watch again (all of it), Watch later or the playlist
 * chosen instead (what you meant to watch), then the newest uploads of your subscriptions that you haven't watched;
 * no live streams, no Shorts, no members-only videos, nothing watched to the end.
 */
private suspend fun smartWanted(app: AppState): List<Video> {
    val lib = app.store.lib.value
    val s = app.store.settings.value
    val list = s.smartList.takeIf { it != "wl" }?.let { lib.playlists[it]?.items } ?: lib.wl
    val needFeed = lib.subs.isNotEmpty() && !s.subsFeedOff && s.smartNew != 0
    val feed = if (needFeed) runCatching { app.feed.all() }.getOrDefault(app.feed.cached()) else emptyList()
    val again = s.smartKeep.takeIf { it.isNotEmpty() }?.let { lib.playlists[it]?.items }.orEmpty().map { it.video() }.filter { !it.live }.take(SMART_MAX)
    return (again + smartPick(s, list.map { it.video() }, feed, lib.hist.mapTo(HashSet()) { it.id }, { watchedToEnd(lib.pos[it]) }, Sys.nowMs() / 1000)).distinctBy { it.id }
}

/** why the last round brought nothing, shown under "0 ready" (empty: nothing to say) */
val smartStatus = mutableStateOf("")

/** one round at a time: the half-hourly one, the background job and "Download now" */
private val smartLock = kotlinx.coroutines.sync.Mutex()

/**
 * One round of smart downloads: starts what is wanted and isn't on the device yet, and takes away
 * what it brought earlier that isn't wanted any more (watched, or past the time it is kept). Your own downloads
 * are never touched: only the ones it started itself are in [smartIds].
 */
suspend fun smartPass(app: AppState, force: Boolean = false) = smartLock.withLock {
    val s = app.store.settings.value
    if (!s.smartDownloads || !app.platform.canDownload) return@withLock
    // "Download now" goes ahead without the charger, and at any hour
    if (!force && s.smartCharging && !app.platform.charging()) { smartStatus.value = tr("Waiting for the charger"); return@withLock }
    if (!force && s.smartFrom >= 0 && !bedtimeNow(s.smartFrom, s.smartUntil, Sys.hour())) {
        smartStatus.value = tr("Next downloads from {t}").replace("{t}", hh(s.smartFrom)); return@withLock
    }
    val person = app.store.people.value.current
    val want = smartWanted(app).toMutableList()
    // by your interests: only as many new ones as were watched or deleted, or Home's changing list would be
    // downloaded anew each round
    val picks = s.smartPicks.filter { (app.offline.has(it) || app.offline.downloading(it)) && !watchedToEnd(app.store.lib.value.pos[it]) }
    val fresh = ArrayList<Video>()
    if (s.smartHome > picks.size) {
        val skip = (want.map { it.id } + s.smartIds + app.store.lib.value.hist.map { it.id }).toSet()
        val home = runCatching { app.homeFeed(40, skip) }.getOrDefault(emptyList())
        fresh += home.filter { !it.live && !it.short && !it.members && it.id !in skip }.take(s.smartHome - picks.size)
        want += fresh
    }
    // A cancelled feed read can return an empty cache. It must not delete saved videos.
    kotlin.coroutines.coroutineContext.ensureActive()
    // someone else was picked while the feeds were read: their smart downloads are their own
    if (app.store.people.value.current != person) return@withLock
    val now = app.store.settings.value
    // changed meanwhile: the change started a round of its own
    if (smartKey(now) != smartKey(s)) return@withLock
    smartStatus.value = if (want.isEmpty()) tr("Nothing new to download") else ""
    val wantIds = want.mapTo(HashSet()) { it.id }
    val lib = app.store.lib.value
    val saved = app.offline.saved.value.items
    val mine = s.smartIds.toMutableList()
    // the ones no longer wanted go, unless they are still coming down
    for (id in mine.toList()) {
        if (id in wantIds || app.offline.downloading(id)) continue
        if (!smartGoes(now, watchedToEnd(lib.pos[id]), id in s.smartPicks, saved[id]?.at, Sys.nowMs() / 1000)) continue
        if (app.offline.has(id)) app.offline.remove(id)
        mine.remove(id)
    }
    for (v in want) {
        if (app.offline.has(v.id) || app.offline.downloading(v.id)) continue
        app.offline.start(v, now.smartHeight, byItself = true)
        mine.add(v.id)
    }
    app.store.settings.update { it.copy(smartIds = mine.distinct(), smartPicks = (picks + fresh.map { v -> v.id }).distinct()) }
}

private fun smartKey(s: app.tubehaus.data.Settings) = listOf(s.smartDownloads, s.smartList, s.smartCount, s.smartNew, s.smartPerChannel, s.smartDays,
    s.smartHome, s.smartDelete, s.smartKeep, s.smartChannels, s.smartIds)

/** keeps smart downloads going while the app is open: a little after start, then every half hour */
@Composable
fun SmartDownloads(app: AppState) {
    val on = app.store.settings.state.collectAsState().value.smartDownloads
    LaunchedEffect(on) {
        if (!on || !app.platform.canDownload) return@LaunchedEffect
        delay(20_000)
        while (true) {
            runCatching { smartPass(app) }.onFailure { smartStatus.value = tr("Couldn't start: {e}").replace("{e}", it.message ?: "$it") }
            delay(30 * 60_000L)
        }
    }
}

/** turning it off: what it downloaded goes too (your own downloads stay) */
fun smartOff(app: AppState) {
    val ids = app.store.settings.value.smartIds
    for (id in ids) if (app.offline.downloading(id)) app.offline.cancel(id) else if (app.offline.has(id)) app.offline.remove(id)
    app.store.settings.update { it.copy(smartDownloads = false, smartIds = emptyList(), smartPicks = emptyList()) }
}

/** the smart downloads switch and how many, for the Downloads page and the benefits page */
@Composable
fun SmartDownloadsCard(app: AppState, modifier: Modifier = Modifier) {
    val s by app.store.settings.state.collectAsState()
    val c = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().clip(Round(16.dp)).background(c.surfaceContainer).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) { Icon(Sym.Downloading.outline, null, Modifier.size(22.dp)) }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(tr("Smart downloads"), style = MaterialTheme.typography.titleMedium)
                Text(tr("Keeps Watch later and new videos from your subscriptions ready to watch without internet."),
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            Switch(s.smartDownloads, { on ->
                if (on) {
                    app.store.settings.update { it.copy(smartDownloads = true) }
                    app.launchSmart()
                } else smartOff(app)
            })
        }
        if (s.smartDownloads) {
            // which list it keeps ready: Watch later or one of your playlists
            val lib by app.store.lib.state.collectAsState()
            val lists = listOf("wl" to tr("Watch later")) + lib.playlists.entries.filter { !it.value.music }.map { it.key to it.value.title }
            if (lists.size > 1) {
                Text(tr("Which list"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
                val cur = s.smartList.takeIf { k -> lists.any { it.first == k } } ?: "wl"
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((k, title) in lists) Chip(cur == k, {
                        app.store.settings.update { it.copy(smartList = k) }
                        app.launchSmart()
                    }, title)
                }
            }
            Text(tr("How many videos"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in SMART_COUNTS) Chip(s.smartCount == n, {
                    app.store.settings.update { it.copy(smartCount = n) }
                    app.launchSmart()
                }, "$n")
                var other by remember { mutableStateOf(false) }
                Chip(s.smartCount !in SMART_COUNTS, { other = true }, if (s.smartCount in SMART_COUNTS) tr("Other…") else "${s.smartCount}")
                if (other) NameDialog(tr("How many videos"), "${s.smartCount}", { other = false }) { t ->
                    t.trim().toIntOrNull()?.takeIf { it > 0 }?.let { n -> app.store.settings.update { it.copy(smartCount = n.coerceAtMost(SMART_MAX)) }; app.launchSmart() }
                }
            }
            Text(tr("Quality"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (h in listOf(360, 480, 720, 1080)) Chip(s.smartHeight == h, {
                    app.store.settings.update { it.copy(smartHeight = h) }
                }, "${h}p")
            }
            if (lib.subs.isNotEmpty()) {
                var picking by remember { mutableStateOf(false) }
                Text(tr("New videos from"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(s.smartChannels.isEmpty(), { app.store.settings.update { it.copy(smartChannels = emptyList()) }; app.launchSmart() }, tr("All channels"))
                    Chip(s.smartChannels.isNotEmpty(), { picking = true },
                        if (s.smartChannels.isEmpty()) tr("Pick channels") else tr("{n} channels").replace("{n}", "${s.smartChannels.size}"))
                }
                if (picking) SmartChannelsDialog(app) { picking = false }
            }
            fun put(f: (app.tubehaus.data.Settings) -> app.tubehaus.data.Settings) { app.store.settings.update(f); app.launchSmart() }
            var more by remember { mutableStateOf(false) }
            TextButton({ more = !more }) { Text(tr(if (more) "Fewer options" else "More options")) }
            if (more) Column {
                if (lib.subs.isNotEmpty()) {
                    val own = if (s.smartNew < 0) tr("Shared with the list") else "${s.smartNew}"
                    Choice(tr("New videos from subscriptions"), own, listOf("-1" to tr("Shared with the list")) + listOf(0, 3, 5, 10, 20, 50, 100).map { "$it" to "$it" }) { k -> put { it.copy(smartNew = k.toInt()) } }
                    Choice(tr("From each channel at most"), if (s.smartPerChannel == 0) tr("Any number") else "${s.smartPerChannel}",
                        listOf(0, 1, 2, 3, 5, 10).map { "$it" to if (it == 0) tr("Any number") else "$it" }) { k -> put { it.copy(smartPerChannel = k.toInt()) } }
                    Choice(tr("Uploaded in the last"), days(s.smartDays), listOf(1, 3, 7, 14, 30).map { "$it" to days(it) }) { k -> put { it.copy(smartDays = k.toInt()) } }
                }
                Choice(tr("Picked for you from Home"), "${s.smartHome}", listOf(0, 3, 5, 10, 20).map { "$it" to "$it" }) { k -> put { it.copy(smartHome = k.toInt()) } }
                fun gone(d: Int) = when (d) { 0 -> tr("When they're no longer new"); -1 -> tr("Only once watched"); else -> tr("After {t}").replace("{t}", days(d)) }
                Choice(tr("Delete them"), gone(s.smartDelete), listOf(0, 7, 14, 30, 90, -1).map { "$it" to gone(it) }) { k -> put { it.copy(smartDelete = k.toInt()) } }
                val pls = lib.playlists.entries.filter { !it.value.music }.map { it.key to it.value.title }
                if (pls.isNotEmpty()) Choice(tr("Keep to watch again"), pls.firstOrNull { it.first == s.smartKeep }?.second ?: tr("None"),
                    listOf("" to tr("None")) + pls) { k -> put { it.copy(smartKeep = k) } }
                Choice(tr("Download from"), if (s.smartFrom < 0) tr("Any time") else hh(s.smartFrom),
                    (listOf(-1) + (0..23)).map { "$it" to if (it < 0) tr("Any time") else hh(it) }) { k -> put { it.copy(smartFrom = k.toInt()) } }
                if (s.smartFrom >= 0) Choice(tr("Until"), hh(s.smartUntil), (0..23).filter { it != s.smartFrom }.map { "$it" to hh(it) }) { k -> put { it.copy(smartUntil = k.toInt()) } }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Only while charging"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(s.smartCharging, { on -> app.store.settings.update { it.copy(smartCharging = on) } })
            }
            val ready = s.smartIds.count { app.offline.has(it) }
            val coming = s.smartIds.count { app.offline.downloading(it) }
            val why by smartStatus
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (coming > 0) tr("{n} downloading").replace("{n}", "$coming") else why,
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                TextButton({ smartStatus.value = ""; app.launchSmart(force = true) }) { Text(tr("Download now")) }
            }
            Text(tr("{n} ready").replace("{n}", "$ready") + " · " + tr("Up to {h}p").replace("{h}", "${s.smartHeight}"),
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

private fun days(n: Int) = if (n == 1) tr("1 day") else tr("{n} days").replace("{n}", "$n")

private fun AppState.launchSmart(force: Boolean = false) {
    val owner = first
    owner.scope.launch { runCatching { smartPass(owner, force) }.onFailure { smartStatus.value = tr("Couldn't start: {e}").replace("{e}", it.message ?: "$it") } }
}

// ------------------------------------------------------------------ Your benefits

/**
 * Settings → Your benefits: the things a paid YouTube plan sells, which TubeHaus does for free, each
 * with its switch or the way to it. Nothing here needs an account.
 */
@Composable
fun PerksScreen(app: AppState) {
    val s by app.store.settings.state.collectAsState()
    fun set(f: (app.tubehaus.data.Settings) -> app.tubehaus.data.Settings) = app.store.settings.update(f)
    val touch = app.platform.touch
    val android = app.platform.name == "android"
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(top = 8.dp).clip(Round(20.dp))
                        .background(Brush.linearGradient(listOf(Color(0xFF8E0E1F), Red, Color(0xFFFF6A3D))))
                        .padding(22.dp),
                ) {
                    Text(tr("Your benefits"), color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(tr("No ads, background play, downloads and more. Free, with no account, on this device."),
                        color = Color.White.copy(alpha = 0.9f), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
                }
            }
            item { Perk(Sym.Check.outline, tr("No ads"), tr("Nothing plays before, during or after a video. Always on.")) }
            if (android) item {
                Perk(Sym.Pip.outline, tr("Background play"), tr("Keep playing with the screen off or in another app"), on = s.backgroundPlay) { b -> set { it.copy(backgroundPlay = b) } }
            }
            if (app.platform.canDownload) item {
                Perk(Sym.DownloadForOffline.outline, tr("Downloads"), tr("Save videos to watch without internet"), go = { app.go(Screen.Downloads) })
            }
            if (app.platform.canDownload) item { SmartDownloadsCard(app) }
            item {
                Perk(Sym.SkipNext.outline, tr("Jump ahead"), tr("After a double tap forward, skip to the part most people replay"), on = s.jumpAhead) { b -> set { it.copy(jumpAhead = b) } }
            }
            item {
                Perk(Sym.BarChart.outline, tr("Most replayed"), tr("The graph over the seek bar of the parts watched most"), on = s.heatmap) { b -> set { it.copy(heatmap = b) } }
            }
            item {
                Perk(Sym.Bolt.outline, tr("Skip sponsors"), tr("Sponsored parts are skipped (SponsorBlock)"), on = s.sponsor) { b -> set { it.copy(sponsor = b) } }
            }
            item {
                Perk(Sym.VolumeUp.outline, tr("Loudness matching"), tr("Loud videos and songs are turned down so everything plays at a similar level"), on = s.soundNorm) { b -> set { it.copy(soundNorm = b) } }
            }
            item { Perk(Sym.Speed.outline, tr("Up to 4x speed"), tr("In the player's settings: Speed. Hold the video for 2x")) }
            if (touch) item { Perk(Sym.Tune.outline, tr("Hold and slide"), tr("While holding the video at 2x, slide left or right for another speed")) }
            item { Perk(Sym.Timer.outline, tr("Sleep timer"), tr("Pause after a while, at the end of the chapter or of the video; the sound fades out")) }
            item {
                Perk(Sym.Wellbeing.outline, tr("Remind me when it's bedtime"), if (s.bedStart < 0) tr("Off") else bedText(s.bedStart, s.bedEnd),
                    go = { app.go(Screen.SettingsPage("wellbeing")) })
            }
            if (touch) item { Perk(Sym.Lock.outline, tr("Lock screen"), tr("In full screen, the player's settings: Lock screen. Touches are ignored until you unlock")) }
            item { Perk(Sym.QueueMusic.outline, tr("Queue"), tr("A video's ⋮: Play next or Add to queue. Up next can shuffle, clear or be saved")) }
            item { Perk(Sym.HighQuality.outline, tr("Best picture"), tr("Up to 4K, as sharp as the video and your screen allow"), go = { app.go(Screen.SettingsPage("player")) }) }
        }
    }
}

@Composable
private fun Perk(icon: ImageVector, title: String, sub: String, on: Boolean? = null, go: (() -> Unit)? = null, set: ((Boolean) -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(Round(16.dp)).background(c.surfaceContainer)
            .let { m -> when { go != null -> m.clickable(onClick = go); on != null && set != null -> m.clickable { set(!on) }; else -> m } }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        when {
            on != null && set != null -> Switch(on, set)
            go != null -> Icon(Sym.ChevronRight.outline, null, tint = c.onSurfaceVariant)
            else -> Icon(Sym.Check.outline, null, tint = Teal)
        }
    }
}

// ------------------------------------------------------------------ hold and slide for speed

/** the speeds sliding a held finger walks through; 2x where the hold starts */
internal val HOLD_SPEEDS = listOf(1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)

/** the speed for a held finger [dx] pixels from where it went down */
internal fun holdSpeedAt(dx: Float, stepPx: Float): Float {
    val home = HOLD_SPEEDS.indexOf(2f)
    val steps = (dx / stepPx).toInt()
    return HOLD_SPEEDS[(home + steps).coerceIn(0, HOLD_SPEEDS.lastIndex)]
}

/** "2x", "1.75x" */
internal fun speedLabel(x: Float): String =
    if (x == x.toInt().toFloat()) "${x.toInt()}x" else "${x}x"

/** under the "2x" pill while held: how to pick another speed */
@Composable
internal fun HoldHint(held: Boolean, modifier: Modifier) {
    AnimatedVisibility(held, enter = fadeIn(tween(400, delayMillis = 600)), exit = fadeOut(tween(150)), modifier = modifier) {
        Text(
            tr("Slide left or right to change speed"),
            color = Color.White, fontSize = 12.sp,
            modifier = Modifier.background(Color(0x66000000), Round(50)).padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

// ------------------------------------------------------------------ sleep timer

/**
 * What the sleep timer can't do with one delay: pause where the chapter playing now ends, and, where the app
 * has its own volume, fade the sound out over the last 10 seconds (put back once it has paused).
 */
@Composable
fun SleepWatch(app: AppState) {
    val pb = app.playback
    LaunchedEffect(pb.sleepAt) {
        val at = pb.sleepAt
        when {
            at == Playback.CHAPTER -> {
                val startedAt = app.player.state.value.positionMs
                val ends = chapterEndAfter(pb.chapters.map { it.startMs }, startedAt) ?: return@LaunchedEffect
                while (true) {
                    delay(400)
                    if (pb.sleepAt != Playback.CHAPTER) return@LaunchedEffect
                    val pos = app.player.state.value.positionMs
                    // a seek back before the chapter keeps the same end; a seek past it pauses at once
                    if (pos >= ends) {
                        app.player.pause()
                        pb.sleep(0)
                        app.toast(tr("Sleep timer: paused"))
                        return@LaunchedEffect
                    }
                }
            }
            at > 0 && app.player.hasVolume -> {
                val wait = at - Sys.nowMs() - FADE_MS
                if (wait > 0) delay(wait)
                val from = app.player.state.value.volume
                try {
                    while (true) {
                        val left = pb.sleepAt - Sys.nowMs()
                        if (pb.sleepAt != at || left <= 0) break
                        app.player.setVolume(from * fadeLevel(left))
                        delay(200)
                    }
                    // the timer's own job pauses; wait for it so the sound doesn't come back first
                    while (pb.sleepAt == at) delay(100)
                } finally {
                    app.player.setVolume(from)
                }
            }
        }
    }
}

private const val FADE_MS = 10_000L

/** 1 when [leftMs] is the whole fade or more, down to 0, eased so the end is gentle */
internal fun fadeLevel(leftMs: Long): Float {
    val t = (leftMs.toFloat() / FADE_MS).coerceIn(0f, 1f)
    return t * t
}

/** where the chapter playing at [posMs] ends: the next chapter's start; null in the last chapter (the video's end does it) */
internal fun chapterEndAfter(starts: List<Long>, posMs: Long): Long? =
    starts.sorted().firstOrNull { it > posMs + 500 }

// ------------------------------------------------------------------ bedtime

/** whether [hour] falls in the bedtime window [start]..[end] (over midnight when start > end); off when start < 0 */
internal fun bedtimeNow(start: Int, end: Int, hour: Int): Boolean = when {
    start < 0 || start == end -> false
    start < end -> hour in start until end
    else -> hour >= start || hour < end
}

private fun hh(h: Int) = h.toString().padStart(2, '0') + ":00"

/** "22:00 – 06:00" */
internal fun bedText(start: Int, end: Int): String = hh(start) + " – " + hh(end)

private val BED_STARTS = listOf(-1, 20, 21, 22, 23, 0, 1)
private val BED_ENDS = listOf(4, 5, 6, 7, 8)

/** Settings → Wellbeing: when the reminder starts, and (once on) when it stops */
@Composable
internal fun BedtimeRows(start: Int, end: Int, set: (Int, Int) -> Unit) {
    Column {
        Choice(tr("Remind me when it's bedtime"), if (start < 0) tr("Off") else tr("From {t}").replace("{t}", hh(start)),
            BED_STARTS.map { "$it" to if (it < 0) tr("Off") else tr("From {t}").replace("{t}", hh(it)) }) { c -> set(c.toInt(), end) }
        if (start >= 0) Choice(tr("Until"), hh(end), BED_ENDS.map { "$it" to hh(it) }) { c -> set(start, c.toInt()) }
    }
}

/** which subscriptions smart downloads keeps new videos from */
@Composable
private fun SmartChannelsDialog(app: AppState, close: () -> Unit) {
    val lib by app.store.lib.state.collectAsState()
    var chosen by remember { mutableStateOf(app.store.settings.value.smartChannels.toSet()) }
    val subs = lib.subs.entries.sortedBy { it.value.name.lowercase() }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = close,
        title = { Text(tr("New videos from")) },
        text = {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(subs.size) { i ->
                    val (id, sub) = subs[i]
                    Row(Modifier.fillMaxWidth().clickable { chosen = if (id in chosen) chosen - id else chosen + id }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Checkbox(id in chosen, null)
                        Text(sub.name.ifEmpty { id }, Modifier.padding(start = 8.dp), maxLines = 1)
                    }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton({
            app.store.settings.update { it.copy(smartChannels = chosen.toList()) }; app.launchSmart(); close()
        }) { Text(tr("Save")) } },
        dismissButton = { androidx.compose.material3.TextButton(close) { Text(tr("Cancel")) } },
    )
}
