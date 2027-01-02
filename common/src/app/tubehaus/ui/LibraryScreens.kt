package app.tubehaus.ui

import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.animation.core.tween
import androidx.compose.material3.IconButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import app.tubehaus.data.Meta
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.coroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.Transfer
import app.tubehaus.data.ImportResult
import app.tubehaus.data.SubGroup
import androidx.compose.material3.HorizontalDivider
import app.tubehaus.engine.Video
import app.tubehaus.engine.Sys
import androidx.compose.foundation.background
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import kotlinx.coroutines.launch

// ---------------------------------------------------------------- subscriptions
@Composable
fun SubsScreen(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    if (!online(app) && app.platform.canDownload && lib.subs.isNotEmpty()) { OfflineFeed(app, lib.subs.keys); return }
    val scope = rememberQuietScope()
    var items by remember { mutableStateOf(app.feed.cached().filter { it.channelId in lib.subs }) }
    var loading by remember { mutableStateOf(false) }
    suspend fun load(force: Boolean) {
        loading = true
        try { items = app.feed.all(force) } finally { loading = false }
    }
    LaunchedEffect(lib.subs.size) { if (!app.store.settings.value.subsFeedOff) load(false) }
    // groups: one tab each; "All" first unless it's switched off
    val set by app.store.settings.state.collectAsState()
    val picked = pickedSubs(lib, set)
    val group = picked.group?.takeIf { it != UNGROUPED }
    val shown = picked.channels
    val tabs: @Composable () -> Unit = { GroupTabs(app, lib.groups, picked.group, picked.hideAll) }
    // typed words narrow the feed as you type (title or channel)
    var query by remember { mutableStateOf("") }
    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    // a channel picked in the row of pictures: the feed is just its videos, as YouTube's Subscriptions does
    var only by remember { mutableStateOf<String?>(null) }
    // YouTube's chips over the feed: what kind, how new, watched or not
    var kind by remember { mutableStateOf("All") }
    // only what came out between two days, either end open (Discord)
    var dates by remember { mutableStateOf<Pair<Long?, Long?>?>(null) }
    var pickDates by remember { mutableStateOf(false) }
    if (pickDates) DatesDialog(dates, { pickDates = false }) { dates = it }
    if (only != null && only !in lib.subs) only = null
    if (lib.subs.isEmpty()) {
        // in the middle with a big picture, as YouTube's empty pages: bring them in, or go find channels
        Column(Modifier.fillMaxSize().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Icon(Sym.Subscriptions.outline, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(tr("Subscriptions"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 16.dp))
            Text(tr("Channels you subscribe to show up here. Subscriptions are kept on this device - no account needed."),
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp))
            Button(onClick = { importFile(app) }, modifier = Modifier.padding(top = 20.dp)) { Text(tr("Import subscriptions")) }
            OutlinedButton(onClick = { app.go(Screen.Search()) }, modifier = Modifier.padding(top = 8.dp)) { Text(tr("Find channels")) }
            Text(tr("From YouTube (Google Takeout), NewPipe, FreeTube, Invidious, TubeHaus or any OPML file"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        return
    }
    // feed switched off: just the channels, each opens its own page
    if (app.store.settings.value.subsFeedOff) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Text(tr("The subscription feed is off. Open a channel to see its videos."), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            }
            item {
                TextButton(onClick = { app.go(Screen.ManageSubs) }, modifier = Modifier.padding(horizontal = 8.dp)) { Text(tr("Manage subscriptions")) }
            }
            if (lib.groups.isNotEmpty()) item { tabs() }
            items(lib.subs.entries.filter { it.key in shown }.sortedBy { it.value.name.lowercase() }.toList(), key = { it.key }) { (cid, s) ->
                Row(
                    Modifier.fillMaxWidth().clickable { app.go(Screen.Channel(cid, s.name)) }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(s.thumb, 44)
                    Text(s.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 14.dp))
                    Icon(Sym.ChevronRight.outline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        return
    }
    val base = items.filter { (!it.short || !app.noShorts) && it.channelId in shown }
    // a group: its own short feed (unwatched, the last 7 days, every channel's newest first, at most 20)
    val feed = if (group != null) groupFeed(base, lib.hist.mapTo(HashSet()) { it.id }, app.store.settings.value.groupDays) else base
    // the row of pictures in the order YouTube keeps it: who uploaded last first; a dot for an unwatched upload of the last 3 days
    val watchedIds = remember(lib.hist) { lib.hist.mapTo(HashSet()) { it.id } }
    val latest = remember(items) { items.groupBy { it.channelId }.mapValues { (_, l) -> l.maxOf { it.publishedAt } } }
    val fresh = remember(items, watchedIds) {
        val since = Sys.nowMs() / 1000 - 3 * 86400
        items.filter { it.publishedAt > since && it.id !in watchedIds }.mapTo(HashSet()) { it.channelId }
    }
    val strip = lib.subs.entries.filter { it.key in shown }
        .sortedWith(compareByDescending<Map.Entry<String, app.tubehaus.data.Sub>> { latest[it.key] ?: 0L }.thenByDescending { it.value.at }).toList()
    val kinds = SUB_KINDS.filter { it != "Shorts" || !app.noShorts }
    val today = Sys.today()
    val compact = LocalCompact.current
    ItemGrid(
        feed.filter { v -> (only == null || v.channelId == only) && subKind(v, kind, today, watchedIds, lib.pos) && inDates(v.publishedAt, dates) &&
            words.all { w -> w in v.title.lowercase() || w in v.author.lowercase() } }, app, loading = loading,
        refresh = { load(true) },
        header = {
            Column {
                if (lib.groups.isNotEmpty()) tabs()
                // above the search, where they're seen at once
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (group != null) Text(
                        tr(if (app.store.settings.value.groupDays >= 30) "Each channel's newest video from the last 30 days, if you haven't watched it" else "Each channel's newest video from the last 7 days, if you haven't watched it"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
                    ) else Spacer(Modifier.weight(1f))
                    // a wide screen: a small search beside the buttons, not a second big one under the app's own (#225)
                    if (!compact) SearchField(query, { query = it }, tr("Search this feed"), Modifier.widthIn(max = 300.dp).padding(end = 8.dp))
                    PillButton(tr("Manage"), Sym.Settings.outline, height = 36.dp) { app.go(Screen.ManageSubs) }
                    PillButton(tr("Refresh"), Sym.Replay.outline, height = 36.dp, modifier = Modifier.padding(start = 8.dp)) { scope.launch { load(true) } }
                }
                if (compact) SearchField(query, { query = it }, tr("Search this feed"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LazyRow(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(strip, key = { it.key }) { (cid, s) ->
                            val picked = only == cid
                            // a touch picks the channel (a second one opens its page); a TV or a mouse opens the page at once
                            val tap = { if (app.platform.touch && !picked) only = cid else app.go(Screen.Channel(cid, s.name)) }
                            Column(Modifier.width(64.dp).tvClickable(onClick = tap)
                                .then(if (only != null && !picked) Modifier.alpha(0.45f) else Modifier),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                // a new upload you haven't seen: a coloured ring round the picture; the picked one: a thick one
                                val ring = when {
                                    picked -> androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary)
                                    cid in fresh -> androidx.compose.ui.graphics.Brush.sweepGradient(listOf(
                                        androidx.compose.ui.graphics.Color(0xFF3EA6FF), androidx.compose.ui.graphics.Color(0xFFB57BFF),
                                        androidx.compose.ui.graphics.Color(0xFFFF5C8A), androidx.compose.ui.graphics.Color(0xFF3EA6FF)))
                                    else -> null
                                }
                                // the new-upload ring turns slowly, as a story ring; picked, the picture gives a little bounce
                                val spin = if (cid in fresh && !picked && Moving.extras) androidx.compose.animation.core.rememberInfiniteTransition(label = "ring")
                                    .animateFloat(0f, 360f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(6000, easing = androidx.compose.animation.core.LinearEasing)), label = "r").value else 0f
                                Box(Modifier.size(64.dp).boing(picked), contentAlignment = Alignment.Center) {
                                    if (ring != null) Box(Modifier.matchParentSize().graphicsLayer { rotationZ = spin }
                                        .border(if (picked) 3.dp else 2.5.dp, ring, androidx.compose.foundation.shape.CircleShape))
                                    Avatar(s.thumb, 54)
                                }
                                Text(s.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (picked) androidx.compose.ui.text.font.FontWeight.Bold else null)
                            }
                        }
                    }
                    // YouTube's "All" at the end of the row: every channel, to manage
                    if (app.platform.touch) Text(tr("All"), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.clip(Round(8.dp)).clickable { app.go(Screen.ManageSubs) }
                            .padding(horizontal = 14.dp, vertical = 10.dp))
                }
                if (group == null) LazyRow(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(kinds) { k -> Chip(kind == k, { kind = k }, tr(k)) }
                    item { Chip(dates != null, { pickDates = true }, dates?.let { (a, b) -> (a?.let { dayOf(it) } ?: "…") + " – " + (b?.let { dayOf(it - 1) } ?: "…") } ?: tr("Dates")) }
                }
                // the picked channel: its name, the way to its page, and back to everyone
                val pickedSub = only?.let { lib.subs[it] }
                if (pickedSub != null) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(pickedSub.name, Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    PillButton(tr("View channel"), height = 34.dp) { app.go(Screen.Channel(only!!, pickedSub.name)) }
                    IconButton(onClick = { only = null }) { Icon(Sym.Close.outline, tr("All")) }
                }
            }
        },
    )
}

/** [at] (seconds) lies in [dates]: from its first moment up to, not with, the second */
internal fun inDates(at: Long, dates: Pair<Long?, Long?>?): Boolean =
    dates == null || at > 0 && at >= (dates.first ?: 0L) && at < (dates.second ?: Long.MAX_VALUE)

/** the days the feed is narrowed to: only a first one, or a first and a last */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun DatesDialog(now: Pair<Long?, Long?>?, close: () -> Unit, pick: (Pair<Long?, Long?>?) -> Unit) {
    // the picker counts days in UTC; the feed's days are the device's: the noon of a UTC day tells which day it was
    val st = androidx.compose.material3.rememberDateRangePickerState(now?.first?.let { it * 1000 + 43_200_000 }, now?.second?.let { it * 1000 - 43_200_000 })
    androidx.compose.material3.DatePickerDialog(
        onDismissRequest = close,
        confirmButton = { TextButton(onClick = {
            val a = st.selectedStartDateMillis?.let { dayStart(it / 86_400_000) }
            val b = st.selectedEndDateMillis?.let { dayStart(it / 86_400_000 + 1) }
            pick(if (a == null && b == null) null else a to b); close()
        }) { Text(tr("Save")) } },
        dismissButton = {
            if (now != null) TextButton(onClick = { pick(null); close() }) { Text(tr("All")) }
            TextButton(onClick = close) { Text(tr("Cancel")) }
        },
    ) { androidx.compose.material3.DateRangePicker(st, Modifier.weight(1f), title = { Text(tr("Uploaded between"), Modifier.padding(16.dp)) }) }
}

/** the chips over the subscription feed, as YouTube's */
private val SUB_KINDS = listOf("All", "Today", "Unwatched", "Continue watching", "Videos", "Shorts", "Live")

/** whether [v] belongs under the chip [kind]: uploaded [today], not watched, half watched, or of a kind */
private fun subKind(v: Video, kind: String, today: String, watched: Set<String>, pos: Map<String, List<Long>>): Boolean = when (kind) {
    "Today" -> v.publishedAt > 0 && dayOf(v.publishedAt) == today
    "Unwatched" -> v.id !in watched
    "Continue watching" -> pos[v.id]?.let { p -> val t = p.getOrNull(0) ?: 0L; val len = p.getOrNull(1) ?: 0L; t > 10 && (len == 0L || t < len - 15) } ?: false
    "Videos" -> !v.short && !v.live
    "Shorts" -> v.short
    "Live" -> v.live
    else -> true
}

/**
 * A group's feed (asked for by PocketTube users): one video per channel, its newest, when it came
 * out in the last 7 days and you haven't watched it yet; members-only videos left out. So it ends
 * after a screen or so instead of scrolling on, and a busy channel can't fill it.
 */
private fun groupFeed(items: List<Video>, watched: Set<String>, days: Int): List<Video> {
    val since = Sys.nowMs() / 1000 - days.coerceAtLeast(1) * 86400L
    return items.filter { !it.members }.distinctBy { it.id }.groupBy { it.channelId }.values
        .map { l -> l.maxBy { it.publishedAt } }
        .filter { it.id !in watched && (it.publishedAt == 0L || it.publishedAt >= since) }
        .sortedByDescending { it.publishedAt }
}

/** the group picked in Subscriptions (null: all of them, [UNGROUPED]: the channels in none), and its channels; the TV's page uses it too */
internal class PickedSubs(val group: String?, val hideAll: Boolean, val channels: Set<String>)

internal fun pickedSubs(lib: app.tubehaus.data.Library, set: app.tubehaus.data.Settings): PickedSubs {
    val hideAll = set.subsHideAll && lib.groups.isNotEmpty()
    // "Ungrouped" (#468): the channels in no group, kept by the app itself
    if (set.subsGroup == UNGROUPED && lib.groups.isNotEmpty()) {
        val inSome = lib.groups.flatMapTo(HashSet()) { it.channels }
        return PickedSubs(UNGROUPED, hideAll, lib.subs.keys.filterTo(HashSet()) { it !in inSome })
    }
    val group = lib.groups.firstOrNull { it.name == set.subsGroup } ?: if (hideAll) lib.groups.first() else null
    return PickedSubs(group?.name, hideAll, group?.channels?.filter { it in lib.subs }?.toSet() ?: lib.subs.keys)
}

/** The groups as tabs above the subscriptions: All (unless switched off), then each group. */
@Composable
private fun GroupTabs(app: AppState, groups: List<SubGroup>, selected: String?, hideAll: Boolean) {
    fun pick(name: String) = app.store.settings.update { it.copy(subsGroup = name) }
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!hideAll) item { Chip(selected == null, onClick = { pick("") }, label = tr("All")) }
        items(groups, key = { "g" + it.name }) { g ->
            Chip(selected == g.name, onClick = { pick(g.name) }, label = g.name)
        }
        if (groups.isNotEmpty()) item { Chip(selected == UNGROUPED, onClick = { pick(UNGROUPED) }, label = tr("Ungrouped")) }
    }
}

/** the "Ungrouped" tab's value in Settings.subsGroup: a group's name is trimmed, so it can never be this (#468) */
internal const val UNGROUPED = "\u0000ungrouped"

/** Every subscribed channel, to remove one or all of them, and the groups they are sorted into. */
@Composable
fun ManageSubsScreen(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.fillSubInfo() }
    val all = lib.subs.entries.sortedBy { it.value.name.lowercase() }.toList()
    // the channel list narrows as you type, to find the ones to put in a group
    var query by remember { mutableStateOf("") }
    val subs = if (query.isBlank()) all else all.filter { (cid, s) -> s.name.ifEmpty { cid }.contains(query.trim(), ignoreCase = true) }
    val set by app.store.settings.state.collectAsState()
    var newGroup by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var sorting by remember { mutableStateOf<Set<String>?>(null) }    // the channels whose groups are being picked
    // several channels picked at once, to put in a group together (#315)
    var selecting by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Groups"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { newGroup = true }) { Text(tr("New group")) }
            }
            if (lib.groups.isEmpty()) Text(
                tr("Sort channels into groups and Subscriptions gets a tab for each. A PocketTube backup brings its groups along (Library → Import)."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        items(lib.groups, key = { "g" + it.name }) { g ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(g.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(tr("{n} channels").replace("{n}", "${g.channels.count { it in lib.subs }}"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { renaming = g.name }) { Text(tr("Rename")) }
                IconButton(onClick = { deleting = g.name }) { Icon(Sym.Close.outline, tr("Delete")) }
            }
        }
        // the same switch as in Settings, here where the groups are made
        if (lib.groups.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().clickable { app.store.settings.update { it.copy(subsHideAll = !set.subsHideAll) } }.padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("Only my groups in Subscriptions"), style = MaterialTheme.typography.bodyLarge)
                    Text(tr("With subscription groups: no \"All\" tab, just the groups"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(set.subsHideAll, { b -> app.store.settings.update { it.copy(subsHideAll = b) } })
            }
        }
        item { HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outline) }
        item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) {
                    Text(tr("{n} selected").replace("{n}", "${picked.size}"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { picked = if (picked.size == subs.size) emptySet() else subs.map { it.key }.toSet() }) { Text(tr("Select all")) }
                    TextButton(onClick = { sorting = picked }, enabled = picked.isNotEmpty()) { Text(tr("Add to group")) }
                    TextButton(onClick = { selecting = false; picked = emptySet() }) { Text(tr("Cancel")) }
                } else {
                    Text(tr("{n} channels").replace("{n}", "${all.size}"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (all.size > 1) TextButton(onClick = { selecting = true }) { Text(tr("Select")) }
                    if (all.isNotEmpty()) TextButton(onClick = { confirm = true }) { Text(tr("Unsubscribe from all"), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        if (all.size > 5) item {
            SearchField(query, { query = it }, tr("Search your subscriptions"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
        if (subs.isEmpty()) item {
            Text(tr(if (all.isEmpty()) "No subscriptions" else "Nothing here"), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        }
        items(subs, key = { it.key }) { (cid, s) ->
            Row(
                Modifier.fillMaxWidth().clickable { if (selecting) picked = if (cid in picked) picked - cid else picked + cid else app.go(Screen.Channel(cid, s.name)) }
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selecting) Checkbox(cid in picked, onCheckedChange = { on -> picked = if (on) picked + cid else picked - cid })
                Avatar(s.thumb, 40)
                Column(Modifier.padding(start = 14.dp).weight(1f)) {
                    Text(s.name.ifEmpty { cid }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val inGroups = lib.groups.filter { cid in it.channels }.joinToString(", ") { it.name }
                    if (inGroups.isNotEmpty()) Text(inGroups, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!selecting) {
                    IconButton(onClick = { sorting = setOf(cid) }) { Icon(Sym.LibraryAdd.outline, tr("Groups")) }
                    IconButton(onClick = { app.store.subscribe(cid, s.name, s.thumb, false) }) {
                        Icon(Sym.Close.outline, tr("Unsubscribe"))
                    }
                }
            }
        }
    }
    if (newGroup) NameDialog(tr("New group"), "", { newGroup = false }) { app.store.newGroup(it); newGroup = false }
    renaming?.let { old -> NameDialog(tr("Rename"), old, { renaming = null }) { app.store.renameGroup(old, it); renaming = null } }
    deleting?.let { name ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(tr("Delete the group \"{g}\"?").replace("{g}", name)) },
            text = { Text(tr("The channels stay subscribed.")) },
            confirmButton = { TextButton(onClick = { app.store.deleteGroup(name); deleting = null }) { Text(tr("Delete"), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(tr("Cancel")) } },
        )
    }
    sorting?.let { cids -> GroupPicker(app, cids) { sorting = null; if (selecting) { selecting = false; picked = emptySet() } } }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr("Unsubscribe from all {n} channels?").replace("{n}", "${all.size}")) },
        text = { Text(tr("Your history and playlists stay. You can import subscriptions again at any time.")) },
        confirmButton = {
            TextButton(onClick = { app.store.unsubscribeAll(); confirm = false }) { Text(tr("Unsubscribe from all"), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("Cancel")) } },
    )
}

// ---------------------------------------------------------------- library
@Composable
fun LibraryScreen(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    var newPl by remember { mutableStateOf(false) }
    val saved by app.offline.saved.collectAsState()
    val songs = savedSongIds(app)
    val busy = app.offline.progress.keys.count { it !in songs }
    fun videos(n: Int) = tr("{n} videos").replace("{n}", "$n")
    // a phone: YouTube's "You" page (history and playlists as rows of pictures, then a plain list)
    // a computer: the same page, as YouTube's website has it too (larger pictures)
    if ((LocalCompact.current && app.platform.touch) || app.desk) {
        YouPage(app, lib, videos(saved.items.keys.count { it !in songs }) + if (busy > 0) " (+$busy)" else "") { newPl = true }
        if (newPl) NameDialog(tr("New playlist"), "", { newPl = false }) { app.store.newPlaylist(it, null) }
        return
    }
    // as music apps lay it out: the recap first, then what you watched, then rounded boxes of lists
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { RecapCard(app) }
        item {
            ShelfTitle(tr("History"), Sym.History.outline, onMore = { app.go(Screen.History) })
            if (lib.hist.isEmpty()) Text(tr("Videos you watch show up here"), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
            else LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(lib.hist.take(20), key = { it.id }) { m ->
                    val v = m.video()
                    Column(Modifier.arrive(m.id, lib.hist.indexOf(m), Arrivals.of("lib-hist")).width(196.dp).tvClickable { app.watch(v) }) {
                        if (!app.store.settings.value.hideThumbs) Thumb(v, app, Modifier.fillMaxWidth(), rounded = 16)
                        Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                        if (v.author.isNotEmpty()) Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        item { GroupLabel(tr("Your content")) }
        item {
            RowGroup {
                GroupRow(Sym.History.outline, tr("History"), videos(lib.hist.size)) { app.go(Screen.History) }
                GroupRow(Sym.WatchLater.outline, tr("Watch later"), videos(lib.wl.size)) { app.go(Screen.Local("wl")) }
                GroupRow(Sym.ThumbUp.outline, tr("Liked videos"), videos(lib.likes.size)) { app.go(Screen.Local("likes")) }
                if (app.platform.canDownload) GroupRow(Sym.DownloadForOffline.outline, tr("Downloads"),
                    videos(saved.items.keys.count { it !in songs }) + if (busy > 0) " (+$busy)" else "") { app.go(Screen.Downloads) }
            }
        }
        item { GroupLabel(tr("Playlists")) }
        item {
            RowGroup {
                for ((id, p) in lib.playlists.entries.sortedByDescending { it.value.updated }) {
                    GroupRow(Sym.PlaylistPlay.outline, p.title, videos(p.items.size)) { app.go(Screen.Local(id)) }
                }
                GroupRow(Sym.Add.outline, tr("New playlist"), arrow = false) { newPl = true }
            }
        }
        item { GroupLabel(tr("Your data")) }
        item {
            RowGroup {
                GroupRow(Sym.Psychology.outline, tr("What TubeHaus learned about you")) { app.go(Screen.Learned) }
                GroupRow(Sym.SwapVert.outline, tr("Import and export")) { app.go(Screen.SettingsPage("data")) }
            }
        }
    }
    if (newPl) NameDialog(tr("New playlist"), "", { newPl = false }) { app.store.newPlaylist(it, null) }
}

/** A phone's library as YouTube's "You" tab: who is watching, History and Playlists as rows you swipe, then a list. */
@Composable
private fun YouPage(app: AppState, lib: app.tubehaus.data.Library, downloads: String, newPlaylist: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val profile = app.store.settings.value.profile
    val hide = app.store.settings.value.hideThumbs
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        // who: the profile in use (Settings > Profiles), as YouTube shows the account
        item {
            Row(Modifier.fillMaxWidth().clickable { app.go(Screen.Learned) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(64.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Red, Teal))), contentAlignment = Alignment.Center) {
                    Text((profile.ifEmpty { "TubeHaus" }).take(1).uppercase(), color = androidx.compose.ui.graphics.Color.White,
                        fontSize = 28.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                }
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(profile.ifEmpty { tr("You") }, style = MaterialTheme.typography.headlineSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, maxLines = 1)
                    Text(tr("What TubeHaus learned about you") + " ›", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1)
                }
            }
        }
        // History
        item {
            YouShelf(tr("History")) { app.go(Screen.History) }
            if (lib.hist.isEmpty()) Text(tr("Videos you watch show up here"), color = c.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            else LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(lib.hist.take(20), key = { it.id }) { m ->
                    val v = m.video()
                    Column(Modifier.arrive(m.id, lib.hist.indexOf(m), Arrivals.of("lib-hist2")).width(if (app.desk) 250.dp else 168.dp).clip(Round(14.dp)).clickable { app.watch(v) }) {
                        if (!hide) Thumb(v, app, Modifier.fillMaxWidth(), rounded = 14)
                        Text(v.title, style = MaterialTheme.typography.bodyMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                        if (v.author.isNotEmpty()) Text(v.author, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        // Playlists: Watch later and Liked first, as YouTube puts them, then yours, then a new one
        item {
            YouShelf(tr("Playlists")) { app.go(Screen.Playlists) }
            val lists = buildList {
                add(Triple("wl", tr("Watch later"), lib.wl))
                add(Triple("likes", tr("Liked videos"), lib.likes))
                for ((id, pl) in lib.playlists.entries.sortedByDescending { it.value.updated }) add(Triple(id, pl.title, pl.items))
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(lists, key = { it.first }) { (id, title, items) ->
                    PlaylistTile(app, id, title, items, Modifier.arrive(id, lists.indexOfFirst { it.first == id }, Arrivals.of("lib-lists")).width(if (app.desk) 250.dp else 168.dp))
                }
                item(key = "new") {
                    Column(Modifier.width(if (app.desk) 250.dp else 168.dp).clip(Round(14.dp)).clickable { newPlaylist() }) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).padding(top = 4.dp).clip(Round(14.dp))
                            .background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                            Icon(Sym.Add.outline, null, Modifier.size(32.dp))
                        }
                        Text(tr("New playlist"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
        // the rest as a plain list, as YouTube's
        item {
          Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(Round(24.dp)).background(c.surfaceContainer).padding(vertical = 6.dp)) {
            if (app.platform.canDownload) YouRow(Sym.DownloadForOffline.outline, tr("Downloads"), downloads) { app.go(Screen.Downloads) }
            YouRow(Sym.BarChart.outline, tr("Recap"), monthName(Sys.today().take(7))) { app.go(Screen.Stats) }
            YouRow(Sym.Psychology.outline, tr("What TubeHaus learned about you")) { app.go(Screen.Learned) }
            YouRow(Sym.Bolt.outline, tr("Your benefits"), tr("No ads, background play, downloads and more")) { app.go(Screen.Perks) }
            YouRow(Sym.SwapVert.outline, tr("Import and export")) { app.go(Screen.SettingsPage("data")) }
          }
        }
    }
}

/** every playlist at once, to look through or search when there are hundreds (#284) */
@Composable
fun PlaylistsScreen(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    var find by remember { mutableStateOf("") }
    var newPl by remember { mutableStateOf(false) }
    val lists = buildList {
        add(Triple("wl", tr("Watch later"), lib.wl))
        add(Triple("likes", tr("Liked videos"), lib.likes))
        for ((id, pl) in lib.playlists.entries.sortedByDescending { it.value.updated }) add(Triple(id, pl.title, pl.items))
    }.filter { find.isBlank() || it.second.contains(find.trim(), ignoreCase = true) }
    LazyVerticalGrid(
        androidx.compose.foundation.lazy.grid.GridCells.Adaptive(if (app.desk) 220.dp else 150.dp),
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "head", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Playlists"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                TextButton(onClick = { newPl = true }) { Text(tr("New playlist")) }
            }
        }
        if (lib.playlists.size > 8) item(key = "find", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
            OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth().tvField(), singleLine = true, placeholder = { Text(tr("Search playlists")) },
                leadingIcon = { Icon(Sym.Search.outline, null) })
        }
        items(lists.size, key = { lists[it].first }) { i ->
            val (id, title, items) = lists[i]
            PlaylistTile(app, id, title, items, Modifier.arrive(id, i, Arrivals.of("all-lists")).fillMaxWidth())
        }
    }
    if (newPl) NameDialog(tr("New playlist"), "", { newPl = false }) { app.store.newPlaylist(it, null) }
}

/** a playlist as YouTube draws one: its first picture with a stack behind it, the count, the name */
@Composable
private fun PlaylistTile(app: AppState, id: String, title: String, items: List<app.tubehaus.data.Meta>, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    val hide = app.store.settings.value.hideThumbs
    Column(modifier.clip(Round(14.dp)).clickable { app.go(Screen.Local(id)) }) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            // the stack behind, as YouTube draws a playlist
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth(0.86f).height(6.dp)
                .clip(Round(topStart = 6.dp, topEnd = 6.dp)).background(c.surfaceVariant))
            Box(Modifier.fillMaxSize().padding(top = 4.dp).clip(Round(14.dp)).background(c.surfaceContainerHigh)) {
                val first = items.firstOrNull()
                if (first != null && !hide) Img(first.video().thumb, Modifier.fillMaxSize())
                else Icon(if (id == "likes") Sym.ThumbUp.outline else if (id == "wl") Sym.WatchLater.outline else Sym.PlaylistPlay.outline, null,
                    Modifier.align(Alignment.Center).size(32.dp), tint = c.onSurfaceVariant)
                Row(Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(Round(4.dp))
                    .background(androidx.compose.ui.graphics.Color(0xB3000000)).padding(horizontal = 5.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.PlaylistPlay.outline, null, Modifier.size(14.dp), tint = androidx.compose.ui.graphics.Color.White)
                    Text("${items.size}", color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 3.dp))
                }
            }
        }
        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(tr("Private") + " · " + tr("Playlist"), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1)
    }
}

/** a shelf's name with YouTube's outlined "View all" pill at the right */
@Composable
private fun YouShelf(title: String, action: String = tr("View all"), onAll: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        Text(action, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.clip(Round(50))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, Round(50))
                .clickable(onClick = onAll).padding(horizontal = 12.dp, vertical = 6.dp))
    }
}

@Composable
private fun YouRow(icon: ImageVector, label: String, sub: String = "", onClick: () -> Unit) {
    // each in a soft coloured circle, the label bold, a chevron at the end: the rows of one card
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = c.onSecondaryContainer)
        }
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Sym.ChevronRight.outline, null, Modifier.size(22.dp), tint = c.onSurfaceVariant)
    }
}

/** this month's watch time and who it went to; opens the whole recap */
@Composable
private fun RecapCard(app: AppState) {
    val st by app.store.stats.state.collectAsState()
    val m = monthSums(st).firstOrNull { it.month == Sys.today().take(7) }
    val c = MaterialTheme.colorScheme
    val shape = Round(24.dp)
    Row(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp).fillMaxWidth().clip(shape)
            .background(c.surfaceContainer)
            .background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Red.copy(alpha = 0.16f), Teal.copy(alpha = 0.16f))))
            .tvClickable(shape) { app.go(Screen.Stats) }.padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp).clip(androidx.compose.foundation.shape.CircleShape)
            .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Red, Teal))), contentAlignment = Alignment.Center) {
            Icon(Sym.Insights.outline, null, Modifier.size(28.dp), tint = androidx.compose.ui.graphics.Color.White)
        }
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(tr("Recap") + " · " + monthName(Sys.today().take(7)), style = MaterialTheme.typography.titleMedium)
            Text(
                if (m == null || m.video + m.music < 60) tr("What you watched and listened to, month by month")
                else tr("{t} in all · {v} videos, {m} music").replace("{t}", minutesText((m.video + m.music) / 60))
                    .replace("{v}", minutesText(m.video / 60)).replace("{m}", minutesText(m.music / 60)),
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
            )
        }
        Icon(Sym.ChevronRight.outline, null, tint = c.onSurfaceVariant)
    }
}

@Composable
private fun LibRow(icon: ImageVector, label: String, count: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null)
        Text(label, Modifier.weight(1f).padding(start = 20.dp), style = MaterialTheme.typography.titleSmall)
        Text(count, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Videos saved with only their id (a playlist or history imported from Google Takeout, Invidious and the
 *  like) have no title or channel to show (#71): look those up once the list is open, a few at a time. */
@Composable
internal fun FillMissingTitles(app: AppState, list: String, items: List<Meta>) {
    // again when the list changes (a sync from your server brings items after the list is open)
    val missing = items.filter { it.title.isEmpty() }.map { it.id }.distinct().take(200)
    LaunchedEffect(list, missing) {
        for (part in missing.chunked(4)) coroutineScope {
            for (id in part) launch {
                val d = try { YouTube.details(id) } catch (_: Exception) { null }
                if (d != null && d.title.isNotEmpty()) app.store.fillMeta(id, d.title, d.author, d.channelId)
                else oembed(id)?.let { (t, a) -> app.store.fillMeta(id, t, a, d?.channelId.orEmpty()) }
            }
        }
    }
}

/** title and channel name from YouTube's oEmbed (a small public JSON), when the watch page gives none */
private suspend fun oembed(id: String): Pair<String, String>? = try {
    val j = kotlinx.serialization.json.Json.parseToJsonElement(
        app.tubehaus.engine.Net.get("https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D$id"),
    ) as kotlinx.serialization.json.JsonObject
    val t = (j["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
    val a = (j["author_name"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
    if (t.isEmpty()) null else t to a
} catch (_: Exception) {
    null
}

/** the ways a list's videos can be put in order; your own order first */
private val LIST_SORTS = listOf("Your order", "Title", "Channel", "Longest first", "Shortest first")

/** what is left of [v] to watch, from where it was left ([at]: seconds in) */
internal fun left(v: Video, at: (Video) -> Int): Int = (v.lengthSec - at(v).let { if (it > v.lengthSec - 15) 0 else it }).coerceAtLeast(0)

/**
 * "Fit my time": the videos of [list], in its order, that fit in [sec] together, each counted from where it was
 * left; one too long is passed over for later ones that still fit. Lives and unknown lengths stay out.
 */
internal fun fitIn(list: List<Video>, sec: Int, at: (Video) -> Int): List<Video> {
    var room = sec
    val out = ArrayList<Video>()
    for (v in list) {
        if (v.live || v.lengthSec <= 0) continue
        val need = left(v, at)
        if (need in 1..room) { out += v; room -= need }
        if (room < 60) break
    }
    return out
}

/** Watch later, liked videos or one of your playlists. */
@Composable
fun LocalListScreen(app: AppState, key: String) {
    val lib by app.store.lib.state.collectAsState()
    val pl = lib.playlists[key]
    val (title, items) = when (key) {
        "wl" -> tr("Watch later") to lib.wl
        "likes" -> tr("Liked videos") to lib.likes
        else -> (pl?.title ?: "") to (pl?.items ?: emptyList())
    }
    FillMissingTitles(app, key, items)
    var rename by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    var sort by remember(key) { mutableStateOf(0) }
    var query by remember(key) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var clean by remember { mutableStateOf(false) }
    var empty by remember { mutableStateOf(false) }
    var fitMenu by remember { mutableStateOf(false) }
    // a video once (a list from before #499 can have the same one twice: as rows they'd crash the list)
    val all = items.map { it.video() }.distinctBy { it.id }
    val repeats = all.size != items.size
    // watched to the end (as the resume point counts it): what "Remove watched videos" takes away
    val watched = all.filter { v ->
        val p = lib.pos[v.id] ?: return@filter false
        val t = p.getOrNull(0) ?: 0
        val len = p.getOrNull(1) ?: 0
        len > 0 && t > len - 15
    }
    val q = query.trim()
    val videos = all
        .filter { q.isEmpty() || it.title.contains(q, ignoreCase = true) || it.author.contains(q, ignoreCase = true) }
        .let { l ->
            when (LIST_SORTS[sort]) {
                "Title" -> l.sortedBy { it.title.lowercase() }
                "Channel" -> l.sortedBy { it.author.lowercase() }
                "Longest first" -> l.sortedByDescending { it.lengthSec }
                "Shortest first" -> l.sortedBy { if (it.lengthSec > 0) it.lengthSec else Int.MAX_VALUE }
                else -> l
            }
        }
    // moving by hand only makes sense in your own order with the whole list showing
    val movable = (pl != null || key == "wl") && sort == 0 && q.isEmpty() && !repeats
    val total = all.sumOf { it.lengthSec.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val line = tr("{n} videos").replace("{n}", "${items.size}") + if (total > 0) " · " + duration(total) else ""
    val canSave = LocalPlatform.current.canDownload
    val header: @Composable (Boolean) -> Unit = { panel ->
        ListHeader(
            cover = if (app.store.settings.value.hideThumbs) "" else all.firstOrNull()?.thumb ?: "",
            title = title, line = line, enabled = videos.isNotEmpty(),
            play = { videos.firstOrNull()?.let { app.watch(it, videos.drop(1), title) } },
            shuffle = { videos.shuffled().let { s -> s.firstOrNull()?.let { app.watch(it, s.drop(1), title) } } },
            panel = panel,
        ) {
            if (all.size > 1) Box {
                PillButton(tr(LIST_SORTS[sort]), height = 36.dp) { sortMenu = true }
                androidx.compose.material3.DropdownMenu(sortMenu, { sortMenu = false }) {
                    LIST_SORTS.forEachIndexed { i, name ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(tr(name)) },
                            leadingIcon = { if (i == sort) Icon(Sym.Check.outline, null, Modifier.size(18.dp)) else Spacer(Modifier.size(18.dp)) },
                            onClick = { sort = i; sortMenu = false },
                        )
                    }
                }
            }
            // as many as fit in the time there is, each from where it was left (no other YouTube app does this)
            if (all.any { it.lengthSec > 0 }) Box {
                PillButton(tr("Fit my time"), height = 36.dp) { fitMenu = true }
                androidx.compose.material3.DropdownMenu(fitMenu, { fitMenu = false }) {
                    for (m in listOf(10, 20, 30, 45, 60, 90)) androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("{n} minutes").replace("{n}", "$m")) },
                        onClick = {
                            fitMenu = false
                            val picked = fitIn(videos, m * 60) { v -> lib.pos[v.id]?.getOrNull(0)?.toInt() ?: 0 }
                            if (picked.isEmpty()) app.toast(tr("Nothing here fits in {n} minutes").replace("{n}", "$m"))
                            else {
                                app.watch(picked.first(), picked.drop(1), title)
                                app.toast(tr("{n} videos that fit: {t}").replace("{n}", "${picked.size}")
                                    .replace("{t}", duration(picked.sumOf { v -> left(v) { lib.pos[it.id]?.getOrNull(0)?.toInt() ?: 0 } })))
                            }
                        },
                    )
                }
            }
            if (pl != null) {
                PillButton(tr("Rename"), height = 36.dp) { rename = true }
                PillButton(tr("Delete"), height = 36.dp) { delete = true }
            }
            if (all.isNotEmpty()) Box {
                PillButton(tr("More"), height = 36.dp) { menu = true }
                androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                    androidx.compose.material3.DropdownMenuItem(text = { Text(tr("Add all to queue")) }, onClick = {
                        menu = false
                        val pb = app.playback
                        if (pb.video == null || pb.music) videos.firstOrNull()?.let { app.watch(it, videos.drop(1)) }
                        else { videos.forEach { pb.queueAdd(it) }; app.toast(tr("Added {n} videos to the queue").replace("{n}", "${videos.size}")) }
                    })
                    if (canSave) androidx.compose.material3.DropdownMenuItem(text = { Text(tr("Save all for offline")) }, onClick = {
                        menu = false
                        val h = app.store.settings.value.offlineHeight
                        videos.filter { !it.live && !app.offline.has(it.id) }.forEach { app.offline.start(it, h, byItself = true) }
                    })
                    if (watched.isNotEmpty()) androidx.compose.material3.DropdownMenuItem(text = { Text(tr("Remove watched videos")) }, onClick = {
                        menu = false; clean = true
                    })
                    // a list filled by mistake (an import into Watch later) is emptied at once, not one video at a time
                    androidx.compose.material3.DropdownMenuItem(text = { Text(tr("Remove all videos")) }, onClick = {
                        menu = false; empty = true
                    })
                }
            }
        }
    }
    SplitList({ header(true) }) { inList -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = if (inList) 0.dp else 8.dp)) {
        if (inList) item { header(false) }
        if (all.size > 8) item {
            OutlinedTextField(
                query, { query = it }, singleLine = true,
                placeholder = { Text(tr("Search this list")) },
                leadingIcon = { Icon(Sym.Search.outline, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Sym.Close.outline, tr("Clear")) } },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).tvField(),
            )
        }
        if (items.isEmpty()) item { Empty(tr("Nothing here")) }
        else if (videos.isEmpty()) item { Empty(tr("No results")) }
        items(videos.withIndex().toList(), key = { it.value.id }) { (i, v) ->
            val extra = buildList {
                add(tr("Remove from this list") to { app.store.setInList(key, v, false) })
                if (movable && i > 0) add(tr("Move up") to { app.store.movePlaylistItem(key, i, i - 1) })
                if (movable && i < videos.size - 1) add(tr("Move down") to { app.store.movePlaylistItem(key, i, i + 1) })
            }
            // swiped aside it leaves the list; the handle at the end drags it to another place (Discord)
            ListRow(movable && videos.size > 1, i, onRemove = if (key == "likes") null else ({
                // a swipe taken by mistake (the edge's back gesture, a scroll a little sideways) is put back with Undo,
                // in its place (#495)
                val at = items.indexOfFirst { it.id == v.id }
                app.store.setInList(key, v, false)
                app.toast(tr(if (key == "wl") "Removed from Watch later" else "Removed from this list"), tr("Undo")) {
                    app.store.setInList(key, v, true)
                    val now = if (key == "wl") app.store.lib.value.wl else app.store.lib.value.playlists[key]?.items.orEmpty()
                    val from = now.indexOfFirst { it.id == v.id }
                    if (at >= 0 && from >= 0 && from != at) app.store.movePlaylistItem(key, from, at.coerceAtMost(now.lastIndex))
                }
            }), onMove = { to -> app.store.movePlaylistItem(key, i, to.coerceIn(0, videos.lastIndex)) }) {
                // the list from here: the whole of it in the watch page's box (the ones above too), under its name
                VideoRow(v, app, extra = extra) { app.watch(v, videos.drop(i + 1), title, before = videos.take(i)) }
            }
        }
    } }
    if (rename && pl != null) NameDialog(tr("Rename playlist"), pl.title, { rename = false }) { app.store.renamePlaylist(key, it) }
    if (delete && pl != null) AlertDialog(
        onDismissRequest = { delete = false },
        title = { Text(tr("Delete this playlist?")) },
        confirmButton = { TextButton(onClick = { delete = false; app.back(); app.store.deletePlaylist(key) }) { Text(tr("Delete")) } },
        dismissButton = { TextButton(onClick = { delete = false }) { Text(tr("Cancel")) } },
    )
    if (empty) AlertDialog(
        onDismissRequest = { empty = false },
        title = { Text(tr("Remove all {n} videos from this list?").replace("{n}", "${all.size}")) },
        text = { Text(tr("The list stays, empty. This can't be undone.")) },
        confirmButton = { TextButton(onClick = { empty = false; all.forEach { app.store.setInList(key, it, false) } }) { Text(tr("Remove")) } },
        dismissButton = { TextButton(onClick = { empty = false }) { Text(tr("Cancel")) } },
    )
    if (clean) AlertDialog(
        onDismissRequest = { clean = false },
        title = { Text(tr("Remove {n} watched videos from this list?").replace("{n}", "${watched.size}")) },
        text = { Text(tr("Videos you've watched to the end. They stay in your history.")) },
        confirmButton = { TextButton(onClick = { clean = false; watched.forEach { app.store.setInList(key, it, false) } }) { Text(tr("Remove")) } },
        dismissButton = { TextButton(onClick = { clean = false }) { Text(tr("Cancel")) } },
    )
}

/** a row of one of your lists: swiped sideways (on a touch screen) it's taken out; with [movable], a handle at its
 *  end drags it up or down to another place */
@Composable
private fun ListRow(movable: Boolean, at: Int, onRemove: (() -> Unit)?, onMove: (Int) -> Unit, row: @Composable () -> Unit) {
    val touch = LocalPlatform.current.touch
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val scope = rememberQuietScope()
    // sideways: follows the finger, springs back if let go early; past the line a tick, and it slides away
    val dx = remember { androidx.compose.animation.core.Animatable(0f) }
    val edge = with(androidx.compose.ui.platform.LocalDensity.current) { 32.dp.toPx() }
    var fromEdge by remember { mutableStateOf(false) }
    var dy by remember { mutableStateOf(0f) }
    var w by remember { mutableStateOf(1) }
    var h by remember { mutableStateOf(1) }
    var armed by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().onSizeChanged { w = it.width.coerceAtLeast(1); h = it.height.coerceAtLeast(1) }
        .zIndex(if (dy != 0f) 1f else 0f).graphicsLayer { translationY = dy; shadowElevation = if (dy != 0f) 12f else 0f }) {
        if (dx.value != 0f) {
            val bg by androidx.compose.animation.animateColorAsState(if (armed) c.error else c.errorContainer, tween(Motion.SHORT))
            val grow by androidx.compose.animation.core.animateFloatAsState(if (armed) 1.25f else 1f, androidx.compose.animation.core.spring(0.5f, 600f))
            Box(Modifier.matchParentSize().padding(horizontal = 8.dp, vertical = 2.dp).clip(Round(18.dp)).background(bg),
                contentAlignment = if (dx.value > 0) Alignment.CenterStart else Alignment.CenterEnd) {
                Row(Modifier.padding(horizontal = 22.dp).graphicsLayer { scaleX = grow; scaleY = grow }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Close.outline, null, tint = if (armed) c.onError else c.onErrorContainer)
                    Text(tr("Remove"), color = if (armed) c.onError else c.onErrorContainer, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
        Row(Modifier.fillMaxWidth().graphicsLayer { translationX = dx.value }.background(c.background)
            .then(if (touch && onRemove != null) Modifier.pointerInput(at) {
                // a drag from the screen's edge is the system's back gesture, not this row's
                detectHorizontalDragGestures(
                    onDragStart = { o -> fromEdge = o.x < edge || o.x > w - edge },
                    onDragEnd = {
                        scope.launch {
                            if (!fromEdge && kotlin.math.abs(dx.value) > w * 0.4f) {
                                dx.animateTo(if (dx.value > 0) w.toFloat() else -w.toFloat(), tween(Motion.SHORT))
                                onRemove!!(); dx.snapTo(0f)
                            } else dx.animateTo(0f, androidx.compose.animation.core.spring(0.7f, 500f))
                            armed = false
                        }
                    },
                    onDragCancel = { scope.launch { dx.animateTo(0f); armed = false } },
                ) { ch, d ->
                    if (fromEdge) return@detectHorizontalDragGestures
                    ch.consume()
                    scope.launch { dx.snapTo(dx.value + d) }
                    val past = kotlin.math.abs(dx.value + d) > w * 0.4f
                    if (past != armed) { armed = past; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
                }
            } else Modifier),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { row() }
            if (movable) Icon(Sym.DragHandle.outline, tr("Move up") + " / " + tr("Move down"), tint = c.onSurfaceVariant,
                modifier = Modifier.size(44.dp).padding(10.dp).pointerInput(at) {
                    detectVerticalDragGestures(
                        onDragEnd = { val to = at + kotlin.math.round(dy / h).toInt(); dy = 0f; if (to != at) onMove(to) },
                        onDragCancel = { dy = 0f },
                    ) { ch, d -> ch.consume(); dy += d }
                })
        }
    }
}

/** Ticks the groups a channel is in; a new group can be made right here. */
@Composable
internal fun GroupPicker(app: AppState, cids: Set<String>, dismiss: () -> Unit) {
    val lib by app.store.lib.state.collectAsState()
    var name by remember { mutableStateOf("") }
    // one channel, or several picked together: a group holds them when it holds all of them
    fun put(group: String, on: Boolean) { for (c in cids) app.store.setInGroup(group, c, on) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (cids.size == 1) lib.subs[cids.first()]?.name?.ifEmpty { null } ?: tr("Groups") else tr("{n} channels").replace("{n}", "${cids.size}")) },
        text = {
            Column {
                for (g in lib.groups) Row(
                    Modifier.fillMaxWidth().clickable { put(g.name, !g.channels.containsAll(cids)) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(g.channels.containsAll(cids), onCheckedChange = { on -> put(g.name, on) })
                    Text(g.name)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val add = {
                        val n = name.trim()
                        if (n.isNotEmpty()) { app.store.newGroup(n); put(n, true); name = "" }
                    }
                    // the keyboard's Done adds it too: a TV remote's Right stays in the field (#531)
                    OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text(tr("New group")) }, modifier = Modifier.weight(1f).tvField(),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { add() }))
                    TextButton(onClick = add) { Text(tr("Add")) }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(tr("Done")) } },
    )
}

@Composable
fun NameDialog(title: String, initial: String, dismiss: () -> Unit, ok: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it.take(150) }, Modifier.tvField(), singleLine = true, placeholder = { Text(tr("Name")) }) },
        confirmButton = { TextButton(onClick = { if (name.isNotBlank()) { ok(name.trim()); dismiss() } }) { Text(tr("Save")) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr("Cancel")) } },
    )
}

/** Save to playlist: tick the playlists the video should be in, or make a new one. */
@Composable
/** [music]: a song saved to one of the music playlists (Music's own), not the video ones */
fun PlaylistPicker(v: Video, app: AppState, music: Boolean = false, dismiss: () -> Unit) {
    val lib by app.store.lib.state.collectAsState()
    var making by remember { mutableStateOf(false) }
    var find by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr("Save to playlist")) },
        text = {
            // "New playlist" first and the playlists in a list of their own that scrolls: with many playlists the
            // dialog used to grow past the window, with no way to the ones below or to the button (#135)
            Column {
                TextButton(onClick = { making = true }) {
                    Icon(Sym.Add.outline, null, Modifier.size(18.dp)); Text(tr("New playlist"), Modifier.padding(start = 6.dp))
                }
                if (lib.playlists.size > 8) OutlinedTextField(
                    find, { find = it }, singleLine = true, placeholder = { Text(tr("Search")) },
                    leadingIcon = { Icon(Sym.Search.outline, null) }, modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp).tvField(),
                )
                val f = find.trim()
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(lib.playlists.entries.filter { (!music || it.value.music) && (f.isEmpty() || it.value.title.contains(f, ignoreCase = true)) }
                        .sortedByDescending { it.value.updated }, key = { it.key }) { (id, p) ->
                        val on = p.items.any { it.id == v.id }
                        Row(Modifier.fillMaxWidth().clickable { app.store.setInList(id, v, !on) }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, { app.store.setInList(id, v, !on) })
                            Text(p.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(tr("Done")) } },
    )
    if (making) NameDialog(tr("New playlist"), "", { making = false }) { app.store.newPlaylist(it, v, music) }
}

/**
 * Asks for files (several at once: Takeout gives one CSV per playlist) and merges whatever is in
 * them into the library.
 */
fun importFile(app: AppState, done: (Boolean) -> Unit = {}) = importFiles(app, null, done)

/**
 * The same for one kind of Google Takeout file, picked on Import's Google Takeout page (subs, history, playlist,
 * liked, later, music): read as that whatever language Takeout wrote it in (#199).
 */
fun importTakeout(app: AppState, kind: String) = importFiles(app, kind) {}

/** files picked to import, read but not added yet: [from] their names, [lines] what they hold; [answer] adds them or not */
class ImportAsk(val from: String, val lines: List<String>, val answer: (Boolean) -> Unit)

/** a whole Google Takeout folder at once: every file in it that TubeHaus can use, each known by the folder it sits in */
fun importTakeoutFolder(app: AppState) = app.platform.openFolderFiles { files ->
    if (files.isEmpty()) return@openFolderFiles
    importRead(app, files, "folder") {}
}

private fun importFiles(app: AppState, takeout: String?, done: (Boolean) -> Unit) {
    app.platform.openTextFiles { files -> importRead(app, files, takeout, done) }
}

private fun importRead(app: AppState, files: List<Pair<String, String>>, takeout: String?, done: (Boolean) -> Unit) {
    run {
        if (files.isEmpty()) return done(false)
        // read and merged away from the screen's thread: a big watch history (20,000 entries) froze the app
        // until Android closed it
        app.scope.launch(kotlinx.coroutines.Dispatchers.Default) {
        // every file read first, nothing added yet
        val found = ArrayList<Pair<String, app.tubehaus.data.Imported>>()
        var profile = false
        var videosNotSubs = false
        for ((name, text) in files) {
            // a taste profile someone exported lands next to the other profiles
            if (takeout == null && importProfile(app, text) != null) { profile = true; continue }
            val p = when (takeout) {
                null -> Transfer.parse(text, name)
                "folder" -> Transfer.takeoutFile(name, text)
                else -> Transfer.takeout(takeout, text, name)
            }
            if (p.videosNotSubs) videosNotSubs = true
            if (p.format == null || p.empty) continue
            found += name to p
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        if (found.isEmpty()) {
            if (!profile) app.toast(tr(if (videosNotSubs) "This file is a list of videos, not subscriptions" else "Couldn't find anything to import in this file"))
            return@withContext done(profile)
        }
        // what the files hold, for a yes or no before anything is added: a file read as the wrong kind shows here
        // (a list of liked videos once came in as subscriptions to their channels)
        fun n(i: Int) = i.toString()
        val all = found.map { it.second }
        val lists = all.flatMap { it.playlists }
        val lines = listOfNotNull(
            all.sumOf { it.subs.size }.takeIf { it > 0 }?.let { tr("Subscriptions") + ": " + n(it) },
            all.sumOf { it.likes.size }.takeIf { it > 0 }?.let { tr("Liked videos") + ": " + n(it) },
            all.sumOf { it.wl.size }.takeIf { it > 0 }?.let { tr("Watch later") + ": " + n(it) },
            all.sumOf { it.hist.size }.takeIf { it > 0 }?.let { tr("History") + ": " + tr("{n} videos").replace("{n}", n(it)) },
            lists.takeIf { it.isNotEmpty() }?.let { l ->
                tr("Playlists") + ": " + n(l.size) + " · " + tr("{n} videos").replace("{n}", n(l.sumOf { it.second.size })) +
                    " (" + l.take(3).joinToString(", ") { "“" + it.first + "”" } + (if (l.size > 3) ", …" else "") + ")"
            },
            all.sumOf { it.songs.size }.takeIf { it > 0 }?.let { tr("Songs") + ": " + n(it) },
        )
        val from = if (takeout == "folder") "Google Takeout" else found.joinToString(", ") { it.first.substringAfterLast('/').substringAfterLast('\\') }
        app.importAsk = ImportAsk(from, lines) { yes ->
            app.importAsk = null
            if (!yes) return@ImportAsk done(profile)
            // Once accepted, merging and its server push are a single library operation.
            val owner = app.first
            val person = owner.store.people.value.current
            owner.scope.launch(kotlinx.coroutines.Dispatchers.Default) {
                var total: ImportResult? = null
                val formats = LinkedHashSet<String>()
                val results = owner.store.importFor(person, found.map { it.second }) ?: return@launch
                for (r in results) {
                    formats += r.format
                    total = total?.let { it.copy(subs = it.subs + r.subs, hist = it.hist + r.hist, playlists = it.playlists + r.playlists, videos = it.videos + r.videos, songs = it.songs + r.songs) } ?: r
                }
                val t = total
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (t == null) return@withContext done(profile)
                    if (owner.store.people.value.current != person) return@withContext
                    owner.fillSubInfo()
                    owner.sync.importedLocally()
                    app.toast(
                        tr("Imported from {f}: {s} subscriptions, {h} history, {p} playlists")
                            .replace("{f}", if (takeout != null) "Google Takeout" else formats.joinToString(", ")).replace("{s}", "${t.subs}").replace("{h}", "${t.hist}").replace("{p}", "${t.playlists}") +
                            (if (t.videos > 0) ", " + tr("{n} videos").replace("{n}", "${t.videos}") else "") +
                            (if (t.songs > 0) ", " + tr("{n} songs").replace("{n}", "${t.songs}") else ""),
                    )
                    done(true)
                }
            }
        }
        }
        }
    }
}
