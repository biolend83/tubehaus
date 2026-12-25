package app.tubehaus.ui

import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.data.Meta
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import kotlinx.coroutines.delay

private fun nowSec() = Sys.nowMs() / 1000

/**
 * The local day ("2026-12-01") an epoch second falls on. There is no time zone in common code, so the offset
 * from UTC comes from today's date and the hour on the clock (rounded to the hour: a half-hour zone can put
 * something watched in the half hour around midnight on the next day, which is all it costs).
 */
/** when the day [day] (days since 1970, as a calendar counts them) begins here, in epoch seconds */
fun dayStart(day: Long): Long = day * 86400 - utcOffset()

private fun utcOffset(): Long {
    val now = nowSec()
    val p = Sys.today().split('-').mapNotNull { it.toIntOrNull() }
    if (p.size != 3) return 0
    return Math_round(daysFromCivil(p[0], p[1], p[2]) * 86400 + Sys.hour() * 3600L + now % 3600 - now, 3600)
}

fun dayOf(epoch: Long): String {
    val now = nowSec()
    val p = Sys.today().split('-').mapNotNull { it.toIntOrNull() }
    if (p.size != 3 || epoch <= 0) return ""
    val localNow = daysFromCivil(p[0], p[1], p[2]) * 86400 + Sys.hour() * 3600L + now % 3600
    val off = Math_round(localNow - now, 3600)
    val (y, m, d) = civil((epoch + off).floorDiv(86400L))
    return "$y-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"
}

/** [x] to the nearest multiple of [step] */
private fun Math_round(x: Long, step: Long): Long {
    val r = x.mod(step)
    return if (r * 2 >= step) x - r + step else x - r
}

/** the heading a watch at [at] goes under, as YouTube's history: Today, Yesterday, This week, This month, then the month */
fun historyBucket(at: Long, today: String = Sys.today()): String {
    if (at <= 0) return tr("Earlier")
    val day = dayOf(at)
    return when {
        day == today -> tr("Today")
        day == dayBefore(today, 1) -> tr("Yesterday")
        day > dayBefore(today, 7) -> tr("This week")
        day.take(7) == today.take(7) -> tr("This month")
        else -> monthName(day.take(7))
    }
}

/** the kinds the history can be narrowed to, as YouTube's chips over it */
private val HISTORY_KINDS = listOf("All", "Videos", "Shorts", "Live")

private fun Meta.kind(): String = when {
    live -> "Live"
    len in 1..60 -> "Shorts"
    else -> "Videos"
}

/** History: what you watched, newest first, under the day it was watched, with search, kinds and a pause switch. */
@Composable
fun HistoryScreen(app: AppState) {
    val lib by app.store.lib.state.collectAsState()
    val set by app.store.settings.state.collectAsState()
    val incognito by app.store.incognito.collectAsState()
    FillMissingTitles(app, "hist", lib.hist)
    var q by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("All") }
    var confirm by remember { mutableStateOf(false) }
    val phone = LocalCompact.current && app.platform.touch
    val words = q.lowercase().split(' ').filter { it.isNotBlank() }
    val list = lib.hist.filter { m ->
        (kind == "All" || m.kind() == kind) &&
            words.all { w -> m.title.lowercase().contains(w) || m.author.lowercase().contains(w) }
    }
    val today = Sys.today()
    // grouped in the order they come (newest first), so each heading shows once
    val groups = remember(list, today) {
        val out = LinkedHashMap<String, MutableList<Meta>>()
        for (m in list) out.getOrPut(historyBucket(m.at, today)) { mutableListOf() }.add(m)
        out.toList()
    }
    val c = MaterialTheme.colorScheme
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            // a TV's page has its name above already
            if (!app.platform.tv) item(key = "title") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("History"), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    if (lib.hist.isNotEmpty()) TextButton(onClick = { confirm = true }) { Text(tr("Clear all")) }
                }
            }
            if (app.platform.tv && lib.hist.isNotEmpty()) item(key = "clear") {
                TextButton(onClick = { confirm = true }, modifier = Modifier.padding(horizontal = 8.dp)) { Text(tr("Clear all")) }
            }
            item(key = "search") {
                SearchField(q, { q = it }, tr("Search your history"), Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
            }
            item(key = "kinds") {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(HISTORY_KINDS) { k -> Chip(kind == k, { kind = k }, tr(k)) }
                }
            }
            // paused: said plainly at the top, with the way back
            if (incognito) item(key = "incognito") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).clip(Round(12.dp))
                    .background(c.surfaceContainerHigh).padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Incognito.outline, null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
                    Text(tr("Incognito: nothing you watch or search is remembered"), Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { app.store.incognito.value = false }) { Text(tr("Turn off incognito")) }
                }
            }
            if (set.historyOff) item(key = "paused") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).clip(Round(12.dp))
                    .background(c.surfaceContainerHigh).padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Pause.outline, null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
                    Text(tr("Watch history is paused"), Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { app.store.settings.update { it.copy(historyOff = false) } }) { Text(tr("Turn history back on")) }
                }
            }
            if (list.isEmpty()) item(key = "empty") {
                Empty(if (lib.hist.isEmpty()) tr("Videos you watch show up here") else tr("Nothing here"))
            }
            for ((label, ms) in groups) {
                // the day stays at the top while its videos scroll under it, with how many there were
                @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
                stickyHeader(key = "h:$label") {
                    Row(Modifier.fillMaxWidth().background(c.background).padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold)
                        Text("${ms.size}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = c.onSecondaryContainer,
                            modifier = Modifier.padding(start = 8.dp).clip(CircleShape).background(c.secondaryContainer).padding(horizontal = 8.dp, vertical = 1.dp))
                    }
                }
                items(ms, key = { "v:" + it.id }) { m ->
                    VideoRow(m.video(), app, big = phone, extra = listOf(tr("Remove from history") to {
                        app.store.removeFromHistory(m.id)
                        app.playback.onWatchedChanged(m.id, false)
                    }))
                }
            }
            // the switch itself, at the bottom as YouTube keeps "Manage all history"
            if (!set.historyOff) item(key = "pause") {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) {
                    if (lib.hist.isNotEmpty()) TextButton(onClick = { app.store.settings.update { it.copy(historyOff = true) } }) {
                        Icon(Sym.Pause.outline, null, Modifier.size(18.dp))
                        Text(tr("Pause watch history"), Modifier.padding(start = 8.dp))
                    }
                    // for a while only (#416): until switched off or the app closes
                    if (!incognito) TextButton(onClick = { app.store.incognito.value = true }) {
                        Icon(Sym.Incognito.outline, null, Modifier.size(18.dp))
                        Text(tr("Turn on incognito"), Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr("Clear all watch history?")) },
        text = { Text(tr("Resume points are cleared too. This can't be undone.")) },
        confirmButton = { TextButton(onClick = { app.store.clearHistory(); confirm = false }) { Text(tr("Clear")) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("Cancel")) } },
    )
}

/** how far back the bell looks: older uploads are not news */
private const val NOTIF_DAYS = 14L

/** when the bell was last opened; a first start counts the last two days as new, not every upload ever */
private fun AppState.notifSeen(): Long = store.settings.value.notifSeen.takeIf { it > 0 } ?: (nowSec() - 2 * 86400)

/** the uploads the bell is about: the subscriptions' videos of the last two weeks, newest first */
private fun AppState.notifItems(all: List<Video>): List<Video> {
    val subs = store.lib.value.subs
    val muted = store.settings.value.bellMuted.toSet()
    val from = nowSec() - NOTIF_DAYS * 86400
    val hidden = store.taste.value.hiddenVideos.toSet()
    return all.filter { it.channelId in subs && it.channelId !in muted && it.publishedAt > from && !(noShorts && it.short) && it.id !in hidden }.distinctBy { it.id }.take(150)
}

/** the bell shows at all: there are channels, their feed is on, it isn't switched off, and it isn't a TV */
fun AppState.bellShown(): Boolean {
    val s = store.settings.value
    return !platform.tv && !s.bellOff && !s.subsFeedOff && store.lib.value.subs.isNotEmpty()
}

/**
 * The bell at the top, as YouTube's: a red count of the subscriptions' uploads since it was last opened.
 * It counts what the subscription feed already has; with nothing yet it asks for the feed once, a little
 * after start-up so the first page isn't slowed, and looks again every few minutes.
 */
@Composable
fun NotifBell(app: AppState) {
    val set by app.store.settings.state.collectAsState()
    val person = app.store.people.state.collectAsState().value.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(person) {
        delay(8000)
        if (app.feed.cached().isEmpty()) runCatching { app.feed.all() }
        while (true) { tick++; delay(180_000) }
    }
    val seen = remember(set.notifSeen) { app.notifSeen() }
    val n = remember(tick, seen, person) { app.notifItems(app.feed.cached()).count { it.publishedAt > seen } }
    Box {
        IconButton(onClick = { app.go(Screen.Notifications) }) {
            Icon(if (n > 0) Sym.Notifications.fill else Sym.Notifications.outline, tr("Notifications"))
        }
        if (n > 0) Box(
            Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 4.dp).height(16.dp).widthIn(min = 16.dp)
                .clip(Round(8.dp)).background(Red).padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (n > 9) "9+" else "$n", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                // the digits' own middle on the bubble's: a line of text is centred with room for letters that go
                // below it, which digits don't have, so they sat low. Digits stand on the baseline, about 0.72 em tall
                modifier = Modifier.layout { m, c ->
                    val p = m.measure(c)
                    val base = p[androidx.compose.ui.layout.FirstBaseline]
                    val shift = if (base == androidx.compose.ui.layout.AlignmentLine.Unspecified) 0
                        else kotlin.math.round(p.height / 2f - (base - 10.sp.toPx() * 0.36f)).toInt()
                    layout(p.width, p.height) { p.place(0, shift) }
                })
        }
    }
}

/** The bell's page: new uploads first (with a blue dot), then the rest of the last two weeks. Leaving it marks them read. */
@Composable
fun NotificationsScreen(app: AppState) {
    val seen = remember { app.notifSeen() }
    var items by remember { mutableStateOf(app.notifItems(app.feed.cached())) }
    var loading by remember { mutableStateOf(items.isEmpty()) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        loading = items.isEmpty()
        failed = false
        runCatching { app.feed.all(force = reload > 0) }
            .onSuccess { items = app.notifItems(it) }
            .onFailure { failed = items.isEmpty() }
        loading = false
    }
    // whatever was on the page when it is left is read now (left for another person: theirs isn't)
    DisposableEffect(Unit) {
        val person = app.store.people.value.current
        onDispose { if (app.store.people.value.current == person) app.store.settings.update { it.copy(notifSeen = nowSec()) } }
    }
    var read by remember { mutableStateOf(false) }
    val (fresh, older) = items.partition { !read && it.publishedAt > seen }
    val c = MaterialTheme.colorScheme
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "title") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Notifications"), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    if (fresh.isNotEmpty()) TextButton(onClick = {
                        read = true
                        app.store.settings.update { it.copy(notifSeen = nowSec()) }
                    }) { Text(tr("Mark all as read")) }
                    IconButton(onClick = { reload++ }) { Icon(Sym.Replay.outline, tr("Refresh")) }
                }
            }
            when {
                loading -> item(key = "busy") { Busy(Modifier.fillMaxWidth().padding(48.dp)) }
                failed -> item(key = "problem") { Problem(tr("Couldn't load your subscriptions")) { reload++ } }
                items.isEmpty() -> item(key = "empty") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Sym.Notifications.outline, null, Modifier.size(72.dp), tint = c.onSurfaceVariant)
                        Text(tr("Nothing new from your subscriptions"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
                        Text(tr("New videos from channels you subscribe to show up here"), color = c.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                else -> {
                    if (fresh.isNotEmpty()) {
                        item(key = "h:new") { NotifHeading(tr("New")) }
                        itemsIndexed(fresh, key = { _, it -> "n:" + it.id }) { i, v -> Box(Modifier.arrive(v.id, i, Arrivals.of("notif"))) { NotifRow(v, app, unread = true) } }
                    }
                    if (older.isNotEmpty()) {
                        item(key = "h:old") { NotifHeading(tr("Earlier")) }
                        itemsIndexed(older, key = { _, it -> "o:" + it.id }) { i, v -> Box(Modifier.arrive(v.id, i + fresh.size, Arrivals.of("notif"))) { NotifRow(v, app, unread = false) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotifHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 6.dp))
}

/** one upload, as YouTube's notification: a dot when new, the channel's picture, "who uploaded: what", when, the picture */
@Composable
private fun NotifRow(v: Video, app: AppState, unread: Boolean) {
    val c = MaterialTheme.colorScheme
    val hide = app.store.settings.value.hideThumbs
    Row(
        Modifier.fillMaxWidth().clickable { app.watch(v) }.padding(start = 4.dp, end = 0.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.width(16.dp).padding(top = 18.dp), contentAlignment = Alignment.Center) {
            if (unread) Box(Modifier.breathe(0.5f, 1400).size(6.dp).clip(CircleShape).background(Color(0xFF3EA6FF)))
        }
        Avatar(channelAvatar(app, v.channelId, v.avatar), 44, Modifier.clickable { app.go(Screen.Channel(v.channelId, v.author)) })
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
            Text(
                buildAnnotatedString {
                    // the words come from the language ("{a} uploaded: {t}"), the channel's name in bold wherever it falls
                    val tpl = tr("{a} uploaded: {t}").replace("{t}", titleOf(v, app))
                    val at = tpl.indexOf("{a}")
                    if (at < 0) append(tpl) else {
                        append(tpl.substring(0, at))
                        withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(v.author) }
                        append(tpl.substring(at + 3))
                    }
                },
                style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                color = if (unread) c.onSurface else c.onSurface.copy(alpha = 0.85f),
            )
            Text(ago(v.publishedAt), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
        if (!hide) Thumb(v, app, Modifier.width(120.dp), rounded = 8)
        VideoMenu(v, app)
    }
}
