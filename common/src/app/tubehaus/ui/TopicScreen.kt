package app.tubehaus.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Item
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.launch

/**
 * YouTube's own topic pages, the ones its app opens from the tabs at the top (Music, Live) and from
 * "More": each is a channel of YouTube's whose first tab is one flat list of videos and playlists.
 * What they hold depends on the region (News is empty in some), so an empty page says so.
 */
val TOPICS = linkedMapOf(
    "Music" to "UC-9-kyTW8ZkZNDHQJ6FgpwQ",
    "Live" to "UC4R8DWoMoI7CAwX8_LjQHig",
    "News" to "UCYfdidRxbB8Qhf0Nx7ioOYw",
    "Sports" to "UCEgdi0XIXXZ-qJOFPf4JSKw",
    "Learning" to "UCtFRv9O2AHqOZjjynzrv-xg",
    "Gaming" to "UCOpNcN46UbXVtpKMrmU4Abg",
    "Fashion & beauty" to "UCrpQ4p1Ql_hG8rKXIKM1MOQ",
)

/** the topics that are tabs at the top on a phone; the rest are under "More" */
val TOP_TOPICS = listOf("Live")

/** the screens the phone's top tabs switch between, all under Home in the bottom bar */
fun Screen.underHome(): Boolean = this == Screen.Home || this == Screen.Subs || (this is Screen.Topic && key in TOP_TOPICS)

@Composable
fun TopicScreen(app: AppState, key: String) {
    val id = TOPICS[key] ?: return
    val scope = rememberCoroutineScope { Quiet }
    val pager = rememberPager("topic:$key", { YouTube.channel(id, null as String?).items }, { YouTube.browseMore(it) })
    val noShorts = app.noShorts
    val items: List<Item> = pager.items.filter { !(noShorts && it is Video && it.short) && !(it is Video && it.members) }
    // a topic opened from "More" has a title above it; the top tabs already say which one is open
    val titled = key !in TOP_TOPICS || app.platform.tv
    when {
        items.isEmpty() && pager.error != null -> Problem(pager.error!!) { scope.launch { pager.load() } }
        // grey shapes while the first page comes, as on YouTube
        items.isEmpty() && (pager.loading || !pager.started) -> Skeleton()
        items.isEmpty() && pager.started && !pager.loading -> Column {
            if (titled) SectionTitle(tr(key))
            Empty(tr("YouTube shows nothing here for your region"))
        }
        else -> ItemGrid(
            items, app, loading = pager.loading, onEnd = { pager.loadMore() }, ended = pager.started && pager.next == null && pager.failed == null,
            header = { if (titled) SectionTitle(tr(key)) },
        )
    }
}

/**
 * The phone's tabs under the top bar, as in YouTube's app: Home, Subscriptions, Music, Live and
 * More (the other topics). With the home feed turned off (focus) only Home and Subscriptions stay.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopTabs(app: AppState, rail: Boolean = false) {
    val root = app.stack.firstOrNull() ?: Screen.Home
    val discover = !app.store.settings.value.homeOff
    // on Home itself one row for everything, as YouTube's: All and Discover (the feed),
    // then the other pages, then where the feed comes from (region, taste profile)
    val onHome = root == Screen.Home && discover && !app.store.settings.value.kids
    val screens = buildList<Pair<Screen, String>> {
        // beside the side menu, Home and Subscriptions are in the menu already: not twice (#225)
        if (!onHome && !rail) add(Screen.Home to tr("Home"))
        if (!LocalCompact.current && !rail) add(Screen.Subs to tr("Subscriptions"))
        if (discover) for (k in TOP_TOPICS) add(Screen.Topic(k) to tr(k))
    }
    var more by remember { mutableStateOf(false) }
    var newFeed by remember { mutableStateOf(false) }
    if (newFeed) FeedDialog(app, null) { newFeed = false }
    val open = screens.indexOfFirst { it.first == root }.let { if (onHome || (rail && it < 0)) -1 else it.coerceAtLeast(0) }
    if (screens.isEmpty() && !onHome && !discover) return
    // pills in a row that scrolls sideways, the open one filled (the web 1.0's tabs)
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState())
            .padding(horizontal = if (LocalCompact.current) 12.dp else 16.dp, vertical = 6.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        if (onHome) {
            val mode = homeMode(app)
            Chip(mode == 0, onClick = { HomeCtl.show(0) }, label = tr("All"))
            Chip(mode == 2, onClick = { HomeCtl.show(2) }, label = tr("New to you"), icon = Sym.Bolt.outline)
            Chip(mode == 1, onClick = { HomeCtl.show(1) }, label = tr("Discover"), icon = Sym.Explore.outline)
        }
        screens.forEachIndexed { i, (s, label) -> TopTab(i == open, label) { app.go(s) } }
        if (discover) Box {
            TopTab(false, tr("More")) { more = true }
            DropdownMenu(more, onDismissRequest = { more = false }) {
                for (k in TOPICS.keys) if (k !in TOP_TOPICS) DropdownMenuItem(
                    text = { Text(tr(k)) },
                    onClick = { more = false; app.go(Screen.Topic(k)) },
                    modifier = Modifier.padding(end = 24.dp),
                )
                // your own feeds (YouTube's "custom feed"), and making one
                for (f in app.store.settings.value.feeds) DropdownMenuItem(
                    text = { Text(f.name) }, leadingIcon = { androidx.compose.material3.Icon(Sym.Feed.outline, null) },
                    onClick = { more = false; app.go(Screen.Feed(f.name)) },
                )
                DropdownMenuItem(
                    text = { Text(tr("New custom feed")) }, leadingIcon = { androidx.compose.material3.Icon(Sym.Add.outline, null) },
                    onClick = { more = false; newFeed = true },
                )
            }
        }
        // the desktop keeps the row to the pages, as YouTube's site: region and profiles are in Settings, and All again is a fresh feed
        if (onHome && (app.platform.touch || app.platform.tv)) {
            // a thin line between the pages and the feed's own settings
            Box(Modifier.width(1.dp).height(22.dp).background(MaterialTheme.colorScheme.outline))
            RegionPicker(app) { HomeCtl.changed() }
            ProfilePicker(app) { HomeCtl.changed() }
            // a touch screen pulls the list down (or taps Home again) for a fresh one
            if (!app.platform.touch || app.platform.tv) Chip(false, onClick = { HomeCtl.fresh() }, label = tr("Refresh"), icon = Sym.Replay.outline)
        }
    }
}

/** one of the top tabs: a pill, the open one filled with the text colour */
@Composable
private fun TopTab(selected: Boolean, label: String, onClick: () -> Unit) {
    Chip(selected, onClick = onClick, label = label, icon = null)
}
