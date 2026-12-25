package app.tubehaus.ui

import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import app.tubehaus.engine.Sys
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.collectAsState
import app.tubehaus.engine.InnerTube
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Item
import app.tubehaus.engine.Video
import app.tubehaus.data.storeJson
import kotlinx.coroutines.withContext
import app.tubehaus.rec.Learn
import app.tubehaus.rec.Profiles
import kotlinx.coroutines.launch

/**
 * The last Home, kept on disk: shown the moment the app opens instead of grey shapes, while the fresh feed
 * loads behind it and then takes its place (and still there with no connection). Only the main feed, and only
 * for the person and the taste profile it was made for.
 */
@kotlinx.serialization.Serializable
private data class HomeSnap(val profile: String = "", val videos: List<SnapVideo> = emptyList(), val person: String? = null)

@kotlinx.serialization.Serializable
private data class SnapVideo(
    val id: String, val title: String = "", val author: String = "", val channelId: String = "", val lengthSec: Int = 0,
    val viewsText: String = "", val views: Long = 0, val publishedText: String = "", val publishedAt: Long = 0,
    val live: Boolean = false, val short: Boolean = false, val avatar: String = "",
)

private fun AppState.homeSnapFile() = platform.cacheDir / "home.json"

internal suspend fun AppState.readHomeSnap(): List<Video> = withContext(Sys.IO) {
    runCatching {
        val fs = okio.FileSystem.SYSTEM
        val f = homeSnapFile()
        if (!fs.exists(f)) return@runCatching emptyList()
        val snap = storeJson.decodeFromString(HomeSnap.serializer(), fs.read(f) { readUtf8() })
        if (snap.profile != store.settings.value.profile || snap.person != store.people.value.current) emptyList()
        else snap.videos.map { Video(it.id, it.title, it.author, it.channelId, it.lengthSec, it.viewsText, it.views, it.publishedText, it.publishedAt, it.live, it.short, it.avatar) }
    }.getOrDefault(emptyList())
}

internal suspend fun AppState.saveHomeSnap(items: List<Item>) {
    val snap = HomeSnap(store.settings.value.profile, items.filterIsInstance<Video>().take(60).map {
        SnapVideo(it.id, it.title, it.author, it.channelId, it.lengthSec, it.viewsText, it.views, it.publishedText, it.publishedAt, it.live, it.short, it.avatar)
    }, store.people.value.current)
    withContext(Sys.IO) {
        runCatching {
            val fs = okio.FileSystem.SYSTEM
            val f = homeSnapFile()
            f.parent?.let { fs.createDirectories(it) }
            fs.write(f) { writeUtf8(storeJson.encodeToString(HomeSnap.serializer(), snap)) }
        }
    }
}

/** Remembered across visits to the tab so going back to Home doesn't reshuffle it. */
internal object HomeCache {
    val items = mutableStateListOf<Item>()
    var at = 0L
}

/** what the chips over the home feed (drawn with the top tabs, one row) ask the feed to do */
object HomeCtl {
    /** 0 All, 1 Discover, 2 New to you */
    var show: (Int) -> Unit = {}
    var fresh: () -> Unit = {}
    var changed: () -> Unit = {}
}

@Composable
fun HomeScreen(app: AppState) {
    // kids mode: the new videos of the picked channels
    if (app.store.settings.value.kids) { SubsScreen(app); return }
    if (app.store.settings.value.homeOff) {
        FeedOff(tr("The home feed is off"), tr("Search for what you came for, or open your subscriptions.")) {
            Button(onClick = { app.go(Screen.Search()) }) { Text(tr("Search")) }
            TextButton(onClick = { app.go(Screen.Subs) }) { Text(tr("Subscriptions")) }
        }
        return
    }
    val profile = app.store.settings.state.collectAsState().value.profile
    var askTopics by remember(profile) { mutableStateOf(app.rec.needsTopics()) }
    if (askTopics) {
        TopicPicker(app) { askTopics = false }
        return
    }
    if (!online(app) && app.platform.canDownload) { OfflineFeed(app); return }
    val scope = rememberQuietScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun load(more: Boolean) {
        if (loading) return
        loading = true; error = null
        val person = app.store.people.value.current
        try {
            val skip = if (more) HomeCache.items.map { it.id }.toSet() else emptySet()
            val got = if (app.discover) app.rec.discover(40, skip)
                else if (app.newToYou) newToYou(app, skip)
                else app.homeFeed(40, skip)
            if (app.store.people.value.current != person) return
            if (!more) HomeCache.items.clear()
            val before = HomeCache.items.size
            HomeCache.items.addAll(got.filter { g -> HomeCache.items.none { it.id == g.id } })
            // a focused Home ran out of what's close to you: say so, Discover is the way further
            if (more && HomeCache.items.size == before && app.store.settings.value.homeFocused && !app.discover && !app.newToYou)
                app.toast(tr("That's everything close to what you watch. Discover has more"))
            HomeCache.at = Sys.nowMs()
            if (!more && !app.discover && !app.newToYou) app.saveHomeSnap(HomeCache.items.toList())
        } catch (e: Exception) {
            error = e.message ?: tr("Something went wrong")
        } finally { loading = false }
    }
    LaunchedEffect(Unit) {
        // the app just opened: the last Home at once, while the fresh one loads (HomeCache.at stays 0, so it does)
        if (HomeCache.items.isEmpty() && HomeCache.at == 0L && !app.discover && !app.newToYou) {
            val person = app.store.people.value.current
            val last = app.readHomeSnap()
            if (HomeCache.items.isEmpty() && app.store.people.value.current == person) HomeCache.items.addAll(last)
        }
        if (HomeCache.items.isEmpty() || Sys.nowMs() - HomeCache.at > 30 * 60_000) load(false)
    }
    // the chip already chosen, tapped again, brings a fresh feed (as does the refresh at the end)
    HomeCtl.fresh = { app.rec.clearCache(); scope.launch { load(false) }; Unit }
    HomeCtl.show = { mode ->
        if (homeMode(app) == mode) HomeCtl.fresh()
        else { app.discover = mode == 1; app.newToYou = mode == 2; HomeCache.items.clear(); scope.launch { load(false) } }
    }
    HomeCtl.changed = { HomeCache.items.clear(); app.rec.clearCache(); scope.launch { load(false) } }
    when {
        HomeCache.items.isEmpty() && loading -> Skeleton()
        HomeCache.items.isEmpty() && error != null -> Problem(error!!) { scope.launch { load(false) } }
        HomeCache.items.isEmpty() -> Empty(tr("Nothing to show yet. Search for something you like"))
        else -> HomeFeed(
            HomeCache.items, app, loading = loading,
            onEnd = { load(true) },
            hero = LocalLook.current == 1 && !app.discover,
            refresh = { app.rec.clearCache(); load(false) },
            header = {
                // the chips (All, Discover, the region...) are in the one row of tabs above the page
                if (app.discover) HomeNote(Sym.Explore, tr("Videos from topics you don't usually watch. Your likes aren't used here."))
                else if (app.newToYou) HomeNote(Sym.Sparkle, tr("Only channels you aren't subscribed to, and nothing you've watched."))
                else {
                    if (app.store.settings.state.collectAsState().value.homeFocused) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Focused: only what's close to what you watch"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        TextButton(onClick = { HomeCtl.show(1) }) { Text(tr("Discover")) }
                    }
                    ResumeCard(app)
                }
                NearbyBanner(app)
            },
        )
    }
}

/** what this kind of Home is, in a soft card with its icon, above the videos */
@Composable
private fun HomeNote(icon: Symbol, text: String) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(Round(20.dp)).background(c.secondaryContainer)
        .padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon.fill, null, Modifier.size(22.dp), tint = c.onSecondaryContainer)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = c.onSecondaryContainer, modifier = Modifier.padding(start = 12.dp))
    }
}

fun profileLabel(name: String) = name.ifEmpty { tr("Main") }

fun homeMode(app: AppState) = if (app.discover) 1 else if (app.newToYou) 2 else 0

/**
 * The home feed without subscribed channels and without anything watched: a few rounds of it,
 * since a feed built on your taste is mostly those, until there are enough (or nothing new comes).
 */
internal suspend fun newToYou(app: AppState, skip: Set<String>): List<Video> {
    val lib = app.store.lib.value
    val seen = HashSet<String>(skip).apply { lib.hist.forEach { add(it.id) }; addAll(lib.pos.keys) }
    val out = ArrayList<Video>()
    repeat(4) {
        val got = app.rec.home(40, seen)
        if (got.isEmpty()) return out
        for (v in got) {
            if (!seen.add(v.id)) continue
            if (v.channelId.isNotEmpty() && v.channelId in lib.subs) continue
            if (app.store.isWatched(v.id)) continue
            out.add(v)
        }
        if (out.size >= 24) return out
    }
    return out
}

/** Imports a profile file; shows what it was added as, or returns null (nothing said) when it isn't one. */
fun importProfile(app: AppState, text: String): String? =
    Profiles.import(app.store, text, tr("Imported"))?.also { n ->
        app.toast(tr("Imported the profile “{p}”").replace("{p}", n))
    }

/** the home feed is built again next time (after a profile changed elsewhere) */
fun clearHome() = HomeCache.items.clear()

/** nothing of it is left, as when the app just opened (another person uses it now) */
internal fun forgetHome() { HomeCache.items.clear(); HomeCache.at = 0L }

/**
 * Taste profiles (rec/Profiles): a chip with the one in use, the others and a new one in its menu.
 * With only the main profile it is just the icon.
 */
@Composable
fun ProfilePicker(app: AppState, changed: () -> Unit) {
    val s by app.store.settings.state.collectAsState()
    val parked by app.store.profiles.state.collectAsState()
    val names = remember(s.profile, parked) { Profiles.names(app.store) }
    var open by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    Box {
        Chip(false, onClick = { open = true }, label = if (names.size > 1) profileLabel(s.profile) else "", icon = Sym.Psychology.outline)
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for (n in names) DropdownMenuItem(
                text = { Text(profileLabel(n)) },
                leadingIcon = { if (n == s.profile) androidx.compose.material3.Icon(Sym.Check.outline, null) },
                onClick = { open = false; if (n != s.profile) { Profiles.switch(app.store, n); changed() } },
            )
            DropdownMenuItem(text = { Text(tr("New profile")) }, leadingIcon = { androidx.compose.material3.Icon(Sym.Add.outline, null) },
                onClick = { open = false; naming = true })
            DropdownMenuItem(text = { Text(tr("Manage profiles")) }, leadingIcon = { androidx.compose.material3.Icon(Sym.Settings.outline, null) },
                onClick = { open = false; app.go(Screen.Learned) })
        }
    }
    if (naming) NameDialog(tr("New profile"), "", { naming = false }) { name ->
        if (name in names) app.toast(tr("That name is already used"))
        else { Profiles.switch(app.store, name); changed() }
    }
}

/** The region the feeds come from, switched from Home: a few common ones, or any two letters in Settings. */
@Composable
fun RegionPicker(app: AppState, changed: () -> Unit) {
    val s by app.store.settings.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    val now = InnerTube.region(s.region.ifEmpty { app.platform.deviceRegion() })
    Box {
        // a short chip: the globe and the two letters (the full name is in the menu)
        Chip(false, onClick = { open = true }, label = now, icon = Sym.Public.outline)
        DropdownMenu(open, onDismissRequest = { open = false }) {
            val common = listOf("US", "GB", "CA", "AU", "IN", "DE", "FR", "ES", "IT", "NL", "TR", "BR", "MX", "JP", "KR", "ID")
            DropdownMenuItem(text = { Text(tr("This device") + " (" + app.platform.deviceRegion().uppercase() + ")") }, onClick = {
                open = false; app.store.settings.update { it.copy(region = "") }; changed()
            })
            for (c in common) DropdownMenuItem(
                text = { Text(Sys.countryName(c, InnerTube.hl) + "  ·  " + c) },
                onClick = { open = false; app.store.settings.update { it.copy(region = c) }; changed() },
            )
            DropdownMenuItem(text = { Text(tr("Other...")) }, onClick = { open = false; app.go(Screen.Settings) })
        }
    }
}

/** What a page shows when its feed is switched off in Settings → Focus. */
@Composable
fun FeedOff(title: String, sub: String, actions: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, bottom = 20.dp))
            actions()
        }
    }
}

/** First start: a few topics give the recommender something to begin with. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TopicPicker(app: AppState, editing: Boolean = false, done: () -> Unit) {
    // changing them later (Settings): the ones liked now start picked, and the ones unpicked are let go
    val picked = remember {
        mutableStateListOf<String>().apply {
            if (editing) { val kw = app.store.taste.value.kw; addAll(app.rec.topics.filter { (kw[it.lowercase()] ?: 0.0) >= 1.0 }) }
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val profile = app.store.settings.state.collectAsState().value.profile
            if (profile.isNotEmpty()) Box(Modifier.padding(bottom = 12.dp)) { ProfilePicker(app) { clearHome(); app.rec.clearCache() } }
            Text(tr(if (editing) "Your interests" else "What do you like to watch?"), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(
                tr("Pick a few topics to start. Your recommendations are worked out on this device, from what you watch - nothing leaves it."),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in app.rec.topics) {
                    val on = t in picked
                    FilterChip(on, onClick = { if (on) picked.remove(t) else picked.add(t) }, label = { Text(tr(t)) })
                }
            }
            Button(
                onClick = {
                    if (editing) Learn.setTopics(app.store, picked.toList(), app.rec.topics) else Learn.pickTopics(app.store, picked.toList())
                    done()
                },
                enabled = editing || picked.isNotEmpty(), modifier = Modifier.padding(top = 24.dp),
            ) { Text(tr(if (editing) "Save" else "Continue")) }
            if (!editing) OutlinedButton(onClick = { app.go(Screen.Settings) }, modifier = Modifier.padding(top = 8.dp), border = BorderStroke(0.dp, MaterialTheme.colorScheme.background)) {
                Text(tr("Import subscriptions from another app"))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LanguagePicker(app: AppState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 480.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Logo(Modifier.padding(bottom = 24.dp))
            Text("Language", style = MaterialTheme.typography.titleLarge)
            FlowRow(
                Modifier.padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((code, name) in LANGS) {
                    OutlinedButton(onClick = { app.store.settings.update { it.copy(lang = code) } }) { Text(name) }
                }
            }
        }
    }
}

/**
 * First start, right after the language: bring the subscriptions over from YouTube or another app.
 * Each source says in one line where its export is; one button opens the file, whatever it came from.
 */
@Composable
fun Welcome(app: AppState) {
    fun finish() = app.store.settings.update { it.copy(welcomed = true) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // Skip always in sight, top right: on a short window (display scaling) the one at the bottom was below the edge
        TextButton(onClick = { finish() }, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) { Text(tr("Skip for now")) }
        Column(
            Modifier.widthIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Logo(Modifier.padding(top = 16.dp, bottom = 24.dp))
            Text(tr("Bring your subscriptions"), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Text(
                tr("Your channels are kept on this device, no account needed. Pick the file you exported from another app:"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
            )
            for ((name, how) in listOf(
                "YouTube" to "takeout.google.com → YouTube → subscriptions.csv",
                "NewPipe" to tr("Subscriptions → ⋮ → Export to → File"),
                "FreeTube" to tr("Settings → Data settings → Export subscriptions"),
                "Invidious" to tr("Settings → Import/Export → Export subscriptions"),
                "TubeHaus · OPML" to tr("a TubeHaus backup, or any feed reader's OPML"),
            )) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, Round(12.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    Text(how, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Button(onClick = { importFile(app) { ok -> if (ok) finish() } }, modifier = Modifier.padding(top = 20.dp).fillMaxWidth()) {
                Text(tr("Choose a file"))
            }
            TextButton(onClick = { finish() }, modifier = Modifier.padding(top = 4.dp)) { Text(tr("Skip for now")) }
        }
    }
}
