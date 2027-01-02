package app.tubehaus.ui

import app.tubehaus.engine.Diag
import app.tubehaus.engine.TvAccount
import app.tubehaus.data.Store
import app.tubehaus.engine.SponsorBlock
import app.tubehaus.engine.Sys
import app.tubehaus.engine.YouTube
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import app.tubehaus.data.RecSync
import app.tubehaus.data.Settings
import app.tubehaus.data.Transfer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/** the parts under a video that Settings → Focus can hide one by one */
val UNDER_PARTS = listOf(
    "title" to "Title", "views" to "View count", "date" to "Upload date", "channel" to "Channel",
    "subscribers" to "Subscriber count", "subscribe" to "Subscribe button", "likes" to "Like and dislike",
    "later" to "Watch later", "save" to "Save to playlist", "share" to "Share", "download" to "Download",
    "description" to "Description",
)

const val VERSION = "3.1.2"

/** Settings' categories, as cards on its first page: key, icon, title, what is inside */
private class Cat(val key: String, val icon: Symbol, val title: String, val sub: String)

private fun cats(app: AppState) = listOfNotNull(
    Cat("display", Sym.Palette, "Display & theme", "Theme, text size, tabs"),
    Cat("language", Sym.Language, "Language & region", "The app's language, the region of videos"),
    Cat("player", Sym.PlayCircle, "Player & playback", "Speed, autoplay, captions, background play"),
    Cat("quality", Sym.HighQuality, "Quality", "Resolution, video codec"),
    Cat("music", Sym.Music, "Music", "Sound only, lyrics"),
    Cat("focus", Sym.Feed, "Feeds & focus", "Home, Shorts, thumbnails, what's under the video"),
    Cat("home", Sym.Home, "Home page", "Continue watching, Shorts, your interests, its rows"),
    Cat("integrations", Sym.Extension, "Integrations", "SponsorBlock, DeArrow, dislikes"),
    Cat("wellbeing", Sym.Wellbeing, "Wellbeing", "Watch time and break reminders"),
    Cat("data", Sym.Database, "Your data", "History, import and export, TubeHaus server"),
    // the computer's own: only where TubeHaus has a tray icon (Windows)
    if (app.platform.hasTray) Cat("system", Sym.Tune, "System", if (app.platform.canAutostart) "Start with Windows, the tray, new video notifications" else "The tray, new video notifications")
    else if (app.platform.canStayOnTop) Cat("system", Sym.Tune, "System", "Always on top") else null,
    Cat("about", Sym.Info, "About", "Version, updates, source code"),
)

fun catTitleOf(key: String) = catTitle(key)

private fun catIcon(key: String): Symbol = when (key) {
    "display" -> Sym.Palette; "language" -> Sym.Language; "player" -> Sym.PlayCircle; "quality" -> Sym.HighQuality
    "music" -> Sym.Music; "focus" -> Sym.Feed; "integrations" -> Sym.Extension; "wellbeing" -> Sym.Wellbeing
    "data" -> Sym.Database; "home" -> Sym.Home; "system" -> Sym.Tune; else -> Sym.Info
}

private fun catTitle(key: String): String = when (key) {
    "display" -> tr("Display & theme"); "language" -> tr("Language & region"); "player" -> tr("Player & playback")
    "quality" -> tr("Quality"); "music" -> tr("Music"); "focus" -> tr("Feeds & focus"); "home" -> tr("Home page"); "integrations" -> tr("Integrations")
    "wellbeing" -> tr("Wellbeing"); "data" -> tr("Your data"); "system" -> tr("System"); "about" -> tr("About"); else -> tr("Settings")
}

/**
 * Settings' first page. Phones, tablets and computers: as the web app 1.0 draws it, every category as
 * a rounded card on one page and a menu that jumps to them ([SettingsHome]). A TV: a search box over
 * every setting and the categories as cards, each opening a page of its own.
 */
@Composable
fun SettingsScreen(app: AppState) {
    if (app.store.settings.state.collectAsState().value.kids) { KidsLock(app); return }
    if (!app.platform.tv) SettingsHome(app, null) else TvSettingsScreen(app)
}

@Composable
private fun TvSettingsScreen(app: AppState) {
    var q by remember { mutableStateOf("") }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    Narrow {
        Column(Modifier.fillMaxSize()) {
            OutlinedTextField(
                q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).tvField(),
                singleLine = true, shape = Round(26.dp),
                placeholder = { Text(tr("Search settings...")) },
                // Done: on into what it found (#531)
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = {
                    defaultKeyboardAction(androidx.compose.ui.text.input.ImeAction.Done)
                    focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                }),
                leadingIcon = { Icon(Sym.Search.outline, null) },
                trailingIcon = if (q.isNotEmpty()) ({ IconButton(onClick = { q = "" }) { Icon(Sym.Close.fill, tr("Clear")) } }) else null,
            )
            if (q.isBlank()) {
                val today = app.store.stats.state.collectAsState().value.days[Sys.today()]
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(cats(app), key = { it.key }) { c ->
                        val sub = if (c.key == "wellbeing" && today != null && today.video + today.music >= 60)
                            tr("Today: {t}").replace("{t}", minutesText((today.video + today.music) / 60)) else tr(c.sub)
                        CatCard(c.icon, tr(c.title), sub) { app.go(Screen.SettingsPage(c.key)) }
                    }
                }
            } else SettingsRows(app, null, q.trim())
        }
    }
}

/** One category of Settings: on a TV a page of its own, elsewhere the settings scrolled to it */
@Composable
fun SettingsPageScreen(app: AppState, key: String) {
    if (app.store.settings.state.collectAsState().value.kids) { KidsLock(app); return }
    if (!app.platform.tv) { SettingsHome(app, key); return }
    Narrow {
        Column(Modifier.fillMaxSize()) {
            if (!app.platform.tv) SectionTitle(catTitle(key))
            SettingsRows(app, key, "")
        }
    }
}

/**
 * The web app 1.0's settings: wide screens have the title, the search box and the categories on the
 * left and the cards on the right; phones and narrow windows have the title and the search box on
 * top, then the categories as pills that stay at the top while the cards scroll under them. The
 * category the list is at is lit; a tap scrolls to its card. [start]: the category to open at.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SettingsHome(app: AppState, start: String?) {
    var q by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    // where each category's card starts in the list (filled while the list is built)
    val starts = remember { HashMap<String, Int>() }
    var jump by remember { mutableStateOf(start) }
    val all = remember { cats(app) }
    val scope = rememberQuietScope()
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = !LocalCompact.current && maxWidth >= 860.dp
        val top = if (wide) 0 else 3
        // the pills cover the top of the list on a phone
        val navPx = with(LocalDensity.current) { (if (wide) 0.dp else 52.dp).roundToPx() }
        val at by remember(wide) {
            derivedStateOf {
                val here = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= top && it.offset + it.size > navPx + 1 }?.index ?: 0
                all.lastOrNull { (starts[it.key] ?: Int.MAX_VALUE) <= here }?.key ?: all.first().key
            }
        }
        val go: (String) -> Unit = { k ->
            if (q.isNotEmpty()) { q = ""; jump = k }
            else starts[k]?.let { i -> scope.launch { list.animateScrollToItem(i, -navPx) } }
        }
        LaunchedEffect(jump, q) {
            val k = jump ?: return@LaunchedEffect
            if (q.isNotEmpty()) return@LaunchedEffect
            withFrameNanos { }
            starts[k]?.let { list.scrollToItem(it, -navPx) }
            jump = null
        }
        if (wide) Row(Modifier.widthIn(max = 1080.dp).fillMaxSize().padding(horizontal = 24.dp)) {
            Column(Modifier.width(240.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(top = 16.dp, bottom = 24.dp)) {
                Text(tr("Settings"), fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp,
                    modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 14.dp))
                SearchField(q, { q = it }, tr("Search settings..."), Modifier.padding(bottom = 12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (k in all) NavButton(k, k.key == at && q.isEmpty(), pill = false) { go(k.key) }
                }
            }
            Spacer(Modifier.width(16.dp))
            SettingsRows(app, null, q.trim(), list, starts, Modifier.weight(1f).fillMaxHeight())
        } else Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            SettingsRows(app, null, q.trim(), list, starts, Modifier.fillMaxSize(), top = top) {
                item("title") {
                    Text(tr("Settings"), fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.6).sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp))
                }
                item("search") { SearchField(q, { q = it }, tr("Search settings..."), Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
                stickyHeader("nav") { NavPills(all, if (q.isEmpty()) at else "", go) }
            }
        }
    }
}

/** the categories as pills in a row that scrolls sideways, the lit one kept in view */
@Composable
private fun NavPills(all: List<Cat>, at: String, go: (String) -> Unit) {
    val row = rememberScrollState()
    val xs = remember { HashMap<String, Int>() }
    LaunchedEffect(at) { xs[at]?.let { row.animateScrollTo((it - 48).coerceAtLeast(0)) } }
    Row(
        Modifier.fillMaxWidth().height(52.dp).background(MaterialTheme.colorScheme.background).horizontalScroll(row).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        for (k in all) Box(Modifier.onPlaced { xs[k.key] = it.positionInParent().x.toInt() }) {
            NavButton(k, k.key == at, pill = true) { go(k.key) }
        }
    }
}

/** one category in the menu: on the left of a wide screen a full-width row, on a phone a pill */
@Composable
private fun NavButton(k: Cat, on: Boolean, pill: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = Round(if (pill) 18.dp else 12.dp)
    val bg by animateColorAsState(if (on) accentSoft else if (pill) c.surfaceContainer else Color.Transparent, tween(Motion.SHORT))
    Row(
        (if (pill) Modifier.height(36.dp) else Modifier.fillMaxWidth().height(44.dp))
            .tvClickable(shape, sink = 0.96f, onClick = onClick).clip(shape).background(bg)
            .padding(start = if (pill) 11.dp else 12.dp, end = if (pill) 14.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (on) k.icon.fill else k.icon.outline, null, Modifier.size(if (pill) 17.dp else 20.dp), tint = if (on) accent else c.onSurfaceVariant)
        Text(tr(k.title), fontSize = if (pill) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (on) c.onSurface else c.onSurfaceVariant, modifier = Modifier.padding(start = if (pill) 7.dp else 12.dp))
    }
}

@Composable
private fun CatCard(icon: Symbol, title: String, sub: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(Round(16.dp)).background(c.surfaceContainer)
            .tvClickable(Round(16.dp), onClick = onClick).padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(42.dp).clip(Round(12.dp)).background(Teal.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(icon.outline, null, Modifier.size(24.dp), tint = if (c.background.luminance() < 0.5f) Teal else Color(0xFF0F766E))
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2)
        }
        Icon(Sym.KeyboardArrowUp.outline, null, Modifier.rotate(90f), tint = c.onSurfaceVariant)
    }
}

/** "1 h 25 min", "40 min" */
fun minutesText(min: Long): String =
    if (min >= 60) tr("{h} h {m} min").replace("{h}", "${min / 60}").replace("{m}", "${min % 60}")
    else tr("{m} min").replace("{m}", "$min")

/**
 * Adds the rows of one category ([cat]) or, while searching ([q]), the rows whose words match it,
 * under the name of their category.
 */
private class Rows(val scope: LazyListScope, val cat: String?, val q: String, val tv: Boolean, private var n: Int, val starts: MutableMap<String, Int>?) {
    private var lastCat: String? = null
    var count = 0
    /** the card being filled: how many pieces it has (read when they are drawn, after it is complete) */
    private class Card { var size = 0 }
    private var card = Card()
    private var afterHead = false
    init { starts?.clear() }
    private fun add(content: @Composable () -> Unit) {
        val k = card; val i = k.size++
        afterHead = false
        n++
        scope.item { Piece(tv, i == 0, i == k.size - 1, content) }
    }
    /** a title above a group (Material 3's segmented lists): outside the cards, and the rows after it a group of their own */
    private fun head(content: @Composable () -> Unit) {
        n++
        scope.item { content() }
        card = Card(); afterHead = true
    }
    /** every category shown (the settings page, or a search): each starts with its name */
    private fun enter(c: String) {
        if (cat != null || c == lastCat) return
        lastCat = c; card = Card(); starts?.put(c, n)
        val t = catTitle(c)
        if (tv) head { Group(t) } else { val ic = catIcon(c); head { CatHead(ic, t) } }
    }
    fun group(c: String, title: String) {
        if (q.isNotEmpty() || (cat != null && c != cat)) return
        enter(c)
        head { Group(title) }
    }
    fun row(c: String, words: String, content: @Composable () -> Unit) {
        val show = if (q.isEmpty()) cat == null || c == cat else q.split(' ').filter { it.isNotBlank() }.all { words.contains(it, ignoreCase = true) }
        if (!show) return
        count++
        enter(c)
        add(content)
    }
}

/**
 * One row of a group, as Material 3's segmented lists: each row its own rounded
 * piece, the group's outer corners large and the inner ones small, a 2 dp gap between them instead
 * of a line. A TV: the row alone.
 */
@Composable
private fun Piece(tv: Boolean, first: Boolean, last: Boolean, content: @Composable () -> Unit) {
    if (tv) { content(); return }
    Segment(first, last, Modifier.padding(horizontal = if (LocalCompact.current) 12.dp else 16.dp)) { content() }
}

/** a category's name at the top of its card, with its icon in a small rounded square */
@Composable
private fun CatHead(icon: Symbol, title: String) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon.fill, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.3).sp, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun SettingsRows(
    app: AppState, cat: String?, q: String, list: LazyListState = rememberLazyListState(), starts: MutableMap<String, Int>? = null,
    modifier: Modifier = Modifier.fillMaxSize(), top: Int = 0, head: LazyListScope.() -> Unit = {},
) {
    val s by app.store.settings.state.collectAsState()
    fun set(f: (Settings) -> Settings) = app.store.settings.update(f)
    var dialog by remember { mutableStateOf<String?>(null) }
    val heights = listOf(0, 2160, 1440, 1080, 720, 480, 360, 240, 144)
    fun hLabel(h: Int) = if (h == 0) tr("Best available") else "${h}p"
    val android = app.platform.name == "android"
    val touch = app.platform.touch
    // a phone: no side menu (its pages can't be added to one)
    val compact = LocalCompact.current
    // read once per page, for the sound output row
    val devices = remember { if (app.platform.player.hasVolume) app.platform.player.audioDevices() else emptyList() }
    LazyColumn(modifier, state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
        head()
        val r = Rows(this, cat, q, app.platform.tv, top, starts)
        // ------------------------------------------------------------------ display
        run {
            val themes = listOf("0" to tr("Follow the system"), "1" to tr("Light"), "2" to tr("Dark"), "3" to tr("Black (AMOLED)")) +
                // Android 12+: Material You, the colours of the wallpaper
                listOfNotNull(("4" to tr("Wallpaper colours")).takeIf { app.platform.wallpaperColors(false) != null })
            if (!app.platform.tv) r.row("display", tr("Simple mode") + " simple easy big large basic elderly") {
                Toggle(tr("Simple mode"), tr("Three big tabs (New, Search, Saved), large text and buttons, nothing else"), s.simple) { on -> set { it.copy(simple = on) } }
            }
            if (!app.platform.tv) r.row("display", tr("Motion") + " animation animations movement reduce") {
                Seg(tr("Motion"), "${s.motion}", listOf("0" to tr("Full"), "1" to tr("Less"), "2" to tr("Off"))) { c -> set { it.copy(motion = c.toInt()) } }
            }
            r.row("display", tr("Theme") + " dark light black") { Seg(tr("Theme"), "${s.dark}", themes) { c -> set { it.copy(dark = c.toInt()) } } }
            if (s.dark == 0) r.row("display", tr("When it's dark") + " night dark black amoled") {
                Seg(tr("When it's dark"), "${s.nightTheme}", listOf("2" to tr("Dark"), "3" to tr("Black (AMOLED)"))) { c -> set { it.copy(nightTheme = c.toInt()) } }
            }
            if (!app.platform.tv) r.row("display", tr("Design") + " look style layout cards") {
                Seg(tr("Design"), "${when (s.look) { 0 -> 0; 4 -> 4; else -> 3 }}", listOf("4" to "YouTube", "3" to tr("TubeHaus 1.5"), "0" to tr("Classic"))) { c -> set { it.copy(look = c.toInt()) } }
            }
            if (!app.platform.tv) r.row("display", tr("Corners") + " round rounded square shape radius") {
                val steps = listOf("0" to tr("Square"), "50" to tr("Less round"), "100" to tr("Normal"), "150" to tr("Rounder"), "200" to tr("Round"))
                val now = steps.minBy { kotlin.math.abs(it.first.toInt() - s.corners) }.first
                Seg(tr("Corners"), now, steps) { c -> set { it.copy(corners = c.toInt()) } }
            }
            if (app.platform.touch && !app.platform.tv) r.row("display", tr("Compact list") + " small rows grid cards density") {
                Toggle(tr("Compact list"), tr("Videos as small rows, the picture beside the title, so more fit on the screen"), s.compactList) { b -> set { it.copy(compactList = b) } }
            }
            if (app.platform.touch && !app.platform.tv) r.row("display", tr("Big cards under the video") + " related next list") {
                Toggle(tr("Big cards under the video"), tr("What comes next as big pictures, not a list"), s.relatedCards) { b -> set { it.copy(relatedCards = b) } }
            }
            val sizes = listOf(0.85f to tr("Smaller"), 1f to tr("Normal"), 1.15f to tr("Large"), 1.3f to tr("Larger"), 1.5f to tr("Largest"))
            r.row("display", tr("Text size") + " font") {
                Seg(tr("Text size"), "${sizes.firstOrNull { it.first == s.textScale }?.first ?: 1f}", sizes.map { "${it.first}" to it.second }) { c -> set { it.copy(textScale = c.toFloat()) } }
            }
        }
        // computers too: a mini PC under the TV driven by a remote (#422); there Automatic is off
        if (android || app.platform.name == "desktop") r.row("display", tr("TV mode")) {
            val modes = if (android) listOf("0" to tr("Automatic"), "1" to tr("On"), "2" to tr("Off")) else listOf("0" to tr("Off"), "1" to tr("On"))
            Seg(tr("TV mode"), "${s.tvMode}", modes) { c -> set { it.copy(tvMode = c.toInt()) } }
        }
        if (touch) r.row("display", tr("Hide the tabs while scrolling") + tr("The tabs and the top bar slide away as you scroll down")) {
            Toggle(tr("Hide the tabs while scrolling"), tr("The tabs and the top bar slide away as you scroll down"), s.autoHideNav) { b -> set { it.copy(autoHideNav = b) } }
        }
        // the mini player: the bar above the tabs, or the video alone floating over the page (YouTube's), resizable
        if (touch && !app.platform.tv) r.row("display", tr("Floating mini player") + " miniplayer mini player resize") {
            Toggle(tr("Floating mini player"), tr("The video keeps playing in a small window over the page. Drag it, pinch or pull its corner to resize it"), s.miniFloat) { b -> set { it.copy(miniFloat = b) } }
        }
        if (!app.platform.tv) r.row("display", tr("Title under the mini player") + " miniplayer details") {
            Toggle(tr("Title under the mini player"), tr("Off: the video alone, its buttons on it when tapped"), s.miniDetails) { b -> set { it.copy(miniDetails = b) } }
        }
        if (touch) r.row("display", tr("Search box at the bottom") + tr("Within reach of your thumb")) {
            Toggle(tr("Search box at the bottom"), tr("Within reach of your thumb"), s.searchAtBottom) { b -> set { it.copy(searchAtBottom = b) } }
        }
        if (android) r.row("display", tr("Hide system bars")) {
            Toggle(tr("Hide system bars"), tr("Hide the status and navigation bars everywhere. Swipe from the edge to see them."), s.hideBars) { b -> set { it.copy(hideBars = b) } }
        }
        if (app.platform.touch) r.row("display", tr("Tab bar") + " navigation bottom material floating youtube") {
            Choice(tr("Tab bar"), when (s.phoneBar) { "m3" -> tr("Material"); "yt" -> "YouTube"; "fl" -> tr("Floating"); else -> tr("Automatic") },
                listOf("" to tr("Automatic"), "fl" to tr("Floating"), "yt" to "YouTube", "m3" to tr("Material")).filter { it.first != "m3" || app.platform.name != "ios" }) { c -> set { it.copy(phoneBar = c) } }
        }
        r.row("display", tr("Beside the video") + tr("Comments") + tr("Up next")) {
            Choice(tr("Beside the video"), tr(if (s.sideTab == "comments") "Comments" else "Up next"),
                listOf("next" to tr("Up next"), "comments" to tr("Comments"))) { c -> set { it.copy(sideTab = c) } }
        }
        // the video playing, in the list beside (or under) it: framed in running neon light, or just tinted
        r.row("display", tr("Neon frame") + tr("Lights running round the video playing, in its list") + " neon glow frame playing list up next") {
            Toggle(tr("Neon frame"), tr("Lights running round the video playing, in its list"), !s.noNeon) { b -> set { it.copy(noNeon = !b) } }
        }
        // things some people would rather not see (#57)
        r.row("display", tr("Music tab") + " music tabs") {
            Toggle(tr("Music tab"), tr("Music in the tabs"), !s.hideMusicTab) { b -> set { it.copy(hideMusicTab = !b) } }
        }
        // wherever there is a side menu (a computer, a tablet; not a phone or a TV): pages of the library added to it, below its tabs
        if (!compact && !app.platform.tv) for (key in RAIL_EXTRAS) {
            val t = railExtra(key) ?: continue
            r.row("display", t.label + tr("Show in the side menu, below the tabs") + " side menu rail") {
                Toggle(t.label, tr("Show in the side menu, below the tabs"), key in s.railExtra) { b ->
                    set { it.copy(railExtra = if (b) it.railExtra + key else it.railExtra - key) }
                }
            }
        }
        r.row("display", tr("Logo in the top bar") + " logo") {
            Toggle(tr("Logo in the top bar"), tr("The TubeHaus name and house at the top"), !s.hideLogo) { b -> set { it.copy(hideLogo = !b) } }
        }
        // the logo's opening animation covers the page, already loaded, for about two seconds
        r.row("display", tr("Opening animation") + " intro logo animation start splash") {
            Toggle(tr("Opening animation"), tr("The TubeHaus logo for about two seconds when the app opens"), !s.noIntro) { b -> set { it.copy(noIntro = !b) } }
        }
        // ------------------------------------------------------------------ language
        r.row("language", tr("Language") + " language") { Choice(tr("Language"), LANGS.firstOrNull { it.first == s.lang }?.second ?: "English", LANGS) { c -> set { it.copy(lang = c) } } }
        r.row("language", tr("Region") + " region country") {
            SItem(tr("Region"), s.region.ifEmpty { app.platform.deviceRegion() + " (" + tr("from this device") + ")" }) { dialog = "region" }
        }
        // ------------------------------------------------------------------ player
        if (!app.platform.touch && !app.platform.tv) r.row("player", tr("Leaving the video page") + " mini player pip pause stop") {
            androidx.compose.foundation.layout.Column {
            Toggle(tr("Pause when leaving the video page"), tr("No mini player: the video pauses"), s.leaveVideo == 1) { b -> set { it.copy(leaveVideo = if (b) 1 else 0) } }
            Toggle(tr("Stop when leaving the video page"), tr("No mini player: the video closes"), s.leaveVideo == 2) { b -> set { it.copy(leaveVideo = if (b) 2 else 0) } }
            }
        }
        r.row("player", tr("Your benefits") + " premium jump ahead smart downloads lock") {
            SItem(tr("Your benefits"), tr("No ads, background play, downloads and more")) { app.go(Screen.Perks) }
        }
        // the speeds the player offers (#367): its slider and chips, on a TV its list (with a speed set before, too)
        if (app.platform.touch) r.row("player", tr("Full screen picture") + " fit fill stretch zoom aspect") {
            Choice(tr("Full screen picture"), tr(FITS.firstOrNull { it.first == s.fitDefault }?.second ?: "Best fit"), FITS.map { it.first to tr(it.second) }) { c -> set { it.copy(fitDefault = c) } }
        }
        r.row("player", tr("Default speed") + " speed") {
            val now = if (s.speed == 1f) tr("Normal") else speedText(s.speed)
            if (app.platform.tv) Choice(tr("Default speed"), now, (SPEEDS + s.speed).distinct().sorted().map { "$it" to if (it == 1f) tr("Normal") else speedText(it) }) { c -> set { it.copy(speed = c.toFloat()) } }
            else SItem(tr("Default speed"), now) { dialog = "speed" }
        }
        r.row("player", tr("Remember the speed for each channel") + " speed") {
            Toggle(tr("Remember the speed for each channel"), tr("A speed you pick while watching is kept for that channel's videos"), s.speedPerChannel) { b -> set { it.copy(speedPerChannel = b) } }
        }
        r.row("player", tr("Default audio") + " audio track language dub dubbed original translation") {
            fun name(k: String) = when (k) { "" -> tr("The one picked last"); "channel" -> tr("The one picked last on the channel"); "original" -> tr("Always the original"); else -> langName(k) }
            Choice(tr("Default audio"), name(s.audioDefault), (listOf("original", "", "channel") + LANGS.map { it.first }).map { it to name(it) }) { c -> set { it.copy(audioDefault = c) } }
        }
        r.row("player", tr("Keep music apart") + " music songs history home recommendations") {
            Toggle(tr("Keep music apart"), tr("Songs from the Music tab stay out of your video history, your liked videos and Home's recommendations"), s.musicApart) { b ->
                // Home at once without what the songs taught it, or with it again
                set { it.copy(musicApart = b) }; app.rec.clearCache(); HomeCtl.changed()
            }
        }
        if (s.channelSpeed.isNotEmpty()) r.row("player", tr("Channel speeds") + " speed") {
            SItem(tr("Forget the channel speeds"), tr("{n} channels have a speed of their own").replace("{n}", "${s.channelSpeed.size}")) { set { it.copy(channelSpeed = emptyMap()) }; app.toast(tr("Done")) }
        }
        r.row("player", tr("Resume where I left off") + " resume continue start beginning position") {
            Toggle(tr("Resume where I left off"), tr("A video you stopped partway through goes on from there; off, it starts from the beginning"), s.resume) { b -> set { it.copy(resume = b) } }
        }
        r.row("player", tr("Autoplay") + tr("Play the next video when one ends; off, a Short you open plays alone")) {
            // Calm mode stops it: the switch says so instead of looking on (#186)
            Toggle(tr("Autoplay"), tr(if (s.calm) "Off while Calm mode is on" else "Play the next video when one ends; off, a Short you open plays alone"), s.autoplay && !s.calm) { b ->
                set { it.copy(autoplay = b, calm = if (b) false else it.calm) }
            }
        }
        if (app.platform.canStayOnTop && !app.platform.tv) r.row("player", tr("Start new windows paused") + " new window autoplay middle click") {
            Toggle(tr("Start new windows paused"), tr("A video opened in a new window waits until you press Play"), s.newWindowPaused) { b -> set { it.copy(newWindowPaused = b) } }
        }
        // a long video in chapters (an album's tracks) gone through like a list
        r.row("player", tr("Next and Previous by chapters") + " chapters tracks album skip next previous double press") {
            Toggle(tr("Next and Previous by chapters"), tr("In a video split into chapters, such as an album: Next goes to the next chapter, and pressed twice quickly to the next video. Previous goes back to the start of the chapter, or near its start to the one before"),
                s.chapterSkip) { b -> set { it.copy(chapterSkip = b) } }
        }
        if (s.chapterSkip) {
            r.row("player", tr("Press Next twice within") + " chapters double press next video time") {
                Choice(tr("Press Next twice within"), shortSecs(s.chapterDoubleMs),
                    listOf(300, 500, 700, 1000, 1500, 2000).map { "$it" to shortSecs(it) }) { v -> set { it.copy(chapterDoubleMs = v.toInt()) } }
            }
            r.row("player", tr("Previous restarts the chapter after") + " chapters previous restart time") {
                Choice(tr("Previous restarts the chapter after"), shortSecs(s.chapterBackMs),
                    listOf(1000, 2000, 3000, 4000, 5000, 7000, 10000, 15000).map { "$it" to shortSecs(it) }) { v -> set { it.copy(chapterBackMs = v.toInt()) } }
            }
        }
        r.row("player", tr("Previous goes to the video before") + " previous back last video history") {
            Toggle(tr("Previous goes to the video before"), tr("In a video's first 3 seconds, Previous opens the one you watched before it, where you left it"), s.prevVideo) { b -> set { it.copy(prevVideo = b) } }
        }
        if (touch) r.row("player", tr("Tap the video to pause")) {
            Toggle(tr("Tap the video to pause"), tr("A tap plays or pauses; the controls show with it"), s.tapToPause) { b -> set { it.copy(tapToPause = b) } }
        }
        r.row("player", tr("Captions") + " subtitles") { Toggle(tr("Captions"), tr("Turn captions on when a video has them"), s.captions) { b -> set { it.copy(captions = b) } } }
        // the look of the captions, as in the web player's caption menu, plus where they sit (#54)
        r.row("player", tr("Caption size") + " subtitles captions text") {
            Choice(tr("Caption size"), "${s.captionSize}%", listOf(50, 75, 100, 150, 200).map { "$it" to "$it%" }) { c -> set { it.copy(captionSize = c.toInt()) } }
        }
        r.row("player", tr("Caption background") + " subtitles captions box") {
            Choice(tr("Caption background"), "${s.captionBg}%", listOf(0, 50, 75, 100).map { "$it" to "$it%" }) { c -> set { it.copy(captionBg = c.toInt()) } }
        }
        val capPos = listOf("0" to tr("At the bottom"), "1" to tr("A little higher"), "2" to tr("At the top"))
        r.row("player", tr("Caption position") + " subtitles captions") {
            Choice(tr("Caption position"), (capPos.getOrNull(s.captionPos) ?: capPos[0]).second, capPos) { c -> set { it.copy(captionPos = c.toInt()) } }
        }
        // the player's touch gestures, one switch each (#57), and full screen when a phone turns sideways (#58)
        if (touch) r.row("player", tr("Double-tap to skip") + " gestures seek") {
            Toggle(tr("Double-tap to skip"), tr("Double-tap the left or right of the video to go back or forward 10 seconds"), s.doubleTapSeek) { b -> set { it.copy(doubleTapSeek = b) } }
        }
        if (touch && s.doubleTapSeek) r.row("player", tr("Skip by") + " double tap seek seconds") {
            val opts = listOf(1, 2, 3, 5, 10, 15, 20, 30).map { "$it" to "$it s" }
            Choice(tr("Skip by"), "${s.doubleTapSec} s", opts) { c -> set { it.copy(doubleTapSec = c.toInt()) } }
        }
        if (touch) r.row("player", tr("Swipe to seek") + " gestures scrub") {
            Toggle(tr("Swipe to seek"), tr("Swipe sideways over the video to move through it; off, only the progress bar does"), s.swipeSeek) { b -> set { it.copy(swipeSeek = b) } }
        }
        if (touch && !app.platform.tv) r.row("player", tr("Pull down for full screen") + " gestures swipe mini player upright") {
            Toggle(tr("Pull down for full screen"), tr("Pull the open video down to watch it full screen, upright. Off: it goes to the mini player"), s.pullDownFull) { b -> set { it.copy(pullDownFull = b) } }
        }
        if (touch) r.row("player", tr("Swipe for brightness and volume") + " gestures") {
            Toggle(tr("Swipe for brightness and volume"), tr("In full screen, swipe up or down on the left for brightness, on the right for volume"), s.swipeGestures) { b -> set { it.copy(swipeGestures = b) } }
        }
        if (touch && !app.platform.tv) r.row("player", tr("Vibration") + " haptics vibrate") {
            Toggle(tr("Vibration"), tr("A light buzz on gestures, skips and likes"), s.haptics) { b -> set { it.copy(haptics = b) } }
        }
        if (touch && !app.platform.tv) r.row("player", tr("Full screen when turned sideways") + " rotate landscape") {
            Toggle(tr("Full screen when turned sideways"), tr("Turning the phone sideways while a video plays goes full screen"), s.rotateFull) { b -> set { it.copy(rotateFull = b) } }
        }
        if (app.platform.airplay != null || app.platform.caster != null) r.row("player", tr("Cast button") + " airplay cast tv") {
            Toggle(tr("Cast button"), tr("The AirPlay or cast button on the player"), !s.hideCastButton) { b -> set { it.copy(hideCastButton = !b) } }
        }
        r.row("player", tr("Video at a glance") + " summary smart chapters keywords") {
            Toggle(tr("Video at a glance"), tr("A summary, key moments and chapters made on this device from the captions"), s.smart) { b -> set { it.copy(smart = b) } }
        }
        if (app.near.available) r.row("player", tr("Nearby devices") + " remote tv handoff wifi cast") {
            Toggle(tr("Nearby devices"), tr("Find TubeHaus on your other devices on this Wi-Fi: carry on watching, send videos, use this as a remote"), s.nearby) { b -> set { it.copy(nearby = b) } }
        }
        if (app.serverCast.available && (app.platform.tv || s.nearby)) r.row("player", tr("Videos from every account") + " send to tv cast server accounts family") {
            Toggle(tr("Videos from every account"), tr("Everyone with an account on your TubeHaus server can send videos to this device, not only this account"),
                app.serverCast.fromAll) { b -> set { it.copy(castFromAll = b) } }
        }
        if (app.near.available && s.nearby) r.row("player", tr("Sync library") + " nearby devices wifi qr sync another device") {
            SItem(tr("Sync library"), tr("With another device on this Wi-Fi: both get everything either has, without a server")) { dialog = "libsync" }
        }
        if (app.near.available) r.row("player", tr("Sync phrase") + " passphrase sync devices no account") {
            SItem(tr("Sync phrase"), if (s.syncPhrase.isEmpty()) tr("Off. Devices with the same phrase sync by themselves on this Wi-Fi, no account")
                else tr("On: devices with the same phrase sync by themselves on this Wi-Fi")) { dialog = "phrase" }
        }
        if (app.near.available && s.nearAllowed.isNotEmpty()) r.row("player", tr("Forget allowed devices") + " nearby") {
            SItem(tr("Forget allowed devices"), tr("Devices allowed to control this one: {n}").replace("{n}", "${s.nearAllowed.size}")) { set { it.copy(nearAllowed = emptyList()) } }
        }
        r.row("player", tr("Most replayed") + " heatmap") { Toggle(tr("Most replayed"), tr("A wave over the seek bar shows the parts people watch again"), s.heatmap) { b -> set { it.copy(heatmap = b) } } }
        r.row("player", tr("Moments from comments") + " timestamps comments chapters") {
            Toggle(tr("Moments from comments"), tr("Times people mention in the top comments show as dots on the seek bar with what they said, and a comment that lists the parts gives chapters"), s.commentMoments) { b -> set { it.copy(commentMoments = b) } }
        }
        if (!app.platform.tv) r.row("player", tr("Progress line under the video") + " seek bar red line hidden controls") {
            Toggle(tr("Progress line under the video"), tr("A thin line shows how far the video has played while the controls are hidden"),
                progressLine(s.progressLine, app.platform.touch)) { b -> set { it.copy(progressLine = b) } }
        }
        if (app.player.canFrame && !app.platform.tv) r.row("player", tr("Ambient mode")) {
            Toggle(tr("Ambient mode"), tr("In the dark theme, the video's colours glow softly around it"), s.ambientOn(app)) { b -> set { it.withAmbient(app, b) } }
        }
        // a computer (#434): a row of its own; two switches in one row are drawn over each other (#483)
        if (!app.platform.touch && !app.platform.tv) r.row("player", tr("Only the video") + " up next comments focus") {
            Toggle(tr("Only the video"), tr("No up next beside it; the comments open with a button"), s.watchFocus) { b -> set { it.copy(watchFocus = b) } }
        }
        if (android) r.row("player", tr("Background play")) {
            Toggle(tr("Background play"), tr("Keep playing with the screen off or in another app"), s.backgroundPlay) { b -> set { it.copy(backgroundPlay = b) } }
        }
        if (android && !app.platform.tv) r.row("player", tr("Picture in picture when leaving the app") + " pip floating window small") {
            Toggle(tr("Picture in picture when leaving the app"), tr("Off: leaving the app doesn't make the video a small window"), s.pipOnLeave) { b -> set { it.copy(pipOnLeave = b) } }
        }
        if (android && !app.platform.tv) r.row("player", tr("Keep playing after swiping the app away") + " background recent close") {
            Toggle(tr("Keep playing after swiping the app away"), tr("Off: swiping TubeHaus away from recent apps stops the video and closes it"), s.playAfterSwipe) { b -> set { it.copy(playAfterSwipe = b) } }
        }
        r.row("player", tr("Read further ahead") + " buffer") {
            Toggle(tr("Read further ahead"), tr("About 20 minutes of the video instead of 5, for fewer stops on a fast connection. Uses more memory") +
                if (android) " " + tr("(from the next start)") else "", s.longBuffer) { b -> set { it.copy(longBuffer = b) } }
        }
        if (app.platform.quic) r.row("player", tr("Fast video connection") + " quic cronet network http3") {
            Toggle(tr("Fast video connection"), tr("Video downloads over QUIC, as Chrome does: faster starts and seeks. Turn off if videos stall on your network"), !s.noQuic) { b -> set { it.copy(noQuic = !b) } }
        }
        if (app.platform.player.memoryLimit) r.row("player", tr("Memory for the video (MB)") + " memory buffer ram") {
            // an exact number of MB (#87); 0 = automatic
            var text by remember { mutableStateOf(if (s.bufferMb > 0) s.bufferMb.toString() else "0") }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(tr("Memory for the video (MB)"), style = MaterialTheme.typography.bodyLarge)
                Text(tr("How much of the video the player keeps in memory, ahead and behind. 0 = automatic: 150 MB, or 2 GB with Read further ahead"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(text, { t ->
                    text = t.filter(Char::isDigit).take(5)
                    val mb = (text.toIntOrNull() ?: 0).let { if (it == 0) 0 else it.coerceIn(16, 16384) }
                    set { it.copy(bufferMb = mb) }
                }, Modifier.width(140.dp).padding(top = 8.dp).tvField(), singleLine = true, suffix = { Text("MB") })
            }
        }
        if (app.platform.offersGpuVideo) r.row("player", tr("GPU video rendering") + " gpu hardware decoding opengl video") {
            Toggle(tr("GPU video rendering"), tr("Experimental. Use the GPU for scaling and color conversion. Decoding may still copy frames through memory, depending on the driver. Restart TubeHaus after changing this setting."), s.gpuVideo) { b ->
                set { it.copy(gpuVideo = b) }
            }
        }
        if (app.platform.player.canLightPicture) r.row("player", tr("Lower processor use") + " cpu gpu lag slow old") {
            Toggle(tr("Lower processor use"), tr("The picture is drawn at most 720p with a quicker scaler: less work for an older processor, a little less sharp"), s.lightPicture) { b -> set { it.copy(lightPicture = b) } }
        }
        if (devices.isNotEmpty()) r.row("player", tr("Sound output") + " audio speaker headphones") {
            // the desktop: which speaker or headphones (#46)
            val opts = listOf("" to tr("System default")) + devices.filter { it.first != "auto" }.map { (n, d) -> n to d.ifEmpty { n } }
            Choice(tr("Sound output"), opts.firstOrNull { it.first == s.audioDevice }?.second ?: s.audioDevice, opts) { c -> set { it.copy(audioDevice = c) } }
        }
        // with the player's other rows: a "player" row among another category's would make "Player & playback" a second
        // time, and the menu jumped to that one (#526)
        if (app.platform.player.canSound) r.row("player", tr("Loudness matching") + " volume loudness normalize") {
            Toggle(tr("Loudness matching"), tr("Uses the loudness YouTube gives for each video: loud videos and songs are turned down so everything plays at a similar level"), s.soundNorm) { b -> set { it.copy(soundNorm = b) } }
        }
        // the computer: more buttons on the video's bar, left of Cast, each one switched on here
        val pl = app.platform.player
        if ((pl.canScreenshot || pl.canBoost || pl.canPicture) && !app.platform.tv) {
            r.group("player", tr("Buttons on the video"))
            if (!touch) r.row("player", tr("Speed button") + " speed playback rate button") {
                Toggle(tr("Speed button"), tr("The speed: the mouse wheel over it changes it by 0.1x, a click puts it back to 1x"), s.btnSpeed) { b -> set { it.copy(btnSpeed = b) } }
            }
            if (pl.canScreenshot) r.row("player", tr("Screenshot button") + " screenshot capture picture frame button") {
                Toggle(tr("Screenshot button"), tr(if (touch) "Saves the frame showing now in your gallery and copies it" else "Saves the frame showing now in Pictures › TubeHaus and copies it"), s.btnShot) { b -> set { it.copy(btnShot = b) } }
            }
            if (pl.canPicture) r.row("player", tr("Picture button") + " filter brightness contrast saturation sharpness color button") {
                Toggle(tr("Picture button"), tr("Brightness, contrast, colour and sharpness of the video"), s.btnPicture) { b -> set { it.copy(btnPicture = b) } }
            }
            if (pl.canBoost) r.row("player", tr("Volume boost button") + " boost louder volume amplify button") {
                Toggle(tr("Volume boost button"), tr(if (touch) "Louder than the phone's highest volume, up to twice" else "Louder than the slider's highest, up to twice"), s.btnBoost) { b -> set { it.copy(btnBoost = b) } }
            }
        }
        // ------------------------------------------------------------------ quality
        r.row("quality", tr("Quality") + " resolution") { Choice(tr("Quality"), hLabel(s.maxHeight), heights.map { "$it" to hLabel(it) }) { c -> set { it.copy(maxHeight = c.toInt()) }; app.playback.settingsChanged(keepHeight = false) } }
        // which wins when the limit allows a bigger picture at 30 fps or a smaller one at 60 (#411)
        r.row("quality", tr("Frame rate") + " fps 60 smooth") {
            val opts = listOf("" to tr("Automatic"), "res" to tr("Resolution first, 60 fps at the same size"), "fps" to tr("60 fps first, then the highest resolution"))
            Choice(tr("Frame rate"), opts.firstOrNull { it.first == s.fpsPref }?.second ?: tr("Automatic"), opts) { c -> val was = s.fpsPref; set { it.copy(fpsPref = c) }; if (c != was) app.playback.settingsChanged(keepHeight = false) }
        }
        r.row("quality", tr("Video codec") + " codec h264 vp9 av1") {
            val opts = listOf("" to tr("Automatic"), "h264" to "H.264 (AVC)", "vp9" to "VP9", "av1" to "AV1")
            Choice(tr("Video codec"), opts.firstOrNull { it.first == s.codec }?.second ?: tr("Automatic"), opts) { c -> val was = s.codec; set { it.copy(codec = c) }; if (c != was) app.playback.settingsChanged(keepHeight = true) }
        }
        r.row("quality", tr("Sound quality") + " audio opus m4a aac bitrate") {
            val opts = listOf("" to tr("Best"), "opus" to "Opus", "m4a" to "M4A (AAC)", "low" to tr("Data saver"))
            Choice(tr("Sound quality"), opts.firstOrNull { it.first == s.audioQuality }?.second ?: tr("Best"), opts) { c -> val was = s.audioQuality; set { it.copy(audioQuality = c) }; if (c != was) app.playback.settingsChanged(keepHeight = true) }
        }
        r.row("quality", tr("Video codec") + " codec") {
            Note(tr("Automatic picks what this device decodes best. H.264 is the most compatible, VP9 and AV1 look better for the same data but need a newer device. A video without the codec plays in another."))
        }
        // here too, not only in the player's menu: a method that can't play leaves no player to open that menu from (#563)
        if (YouTube.methods.isNotEmpty()) r.row("quality", tr("Playback method") + " client auto server tv sabr") {
            val opts = listOf("" to tr("Auto")) + YouTube.methods.map { it to methodName(it) }
            Choice(tr("Playback method"), methodName(s.playMethod), opts) { c -> if (c != s.playMethod) app.playback.playWith(c) }
        }
        // ------------------------------------------------------------------ music
        if (app.platform.player.canSound) {
            r.row("music", tr("Equalizer & effects") + " equalizer eq bass sound night stereo balance") {
                SItem(tr("Equalizer & effects"), tr("Presets and a 10-band equalizer, stereo width, balance, night mode")) { app.playback.soundOpen = true }
            }
        }
        r.row("music", tr("Sound only for music") + " audio data") {
            Toggle(tr("Sound only for music"), tr("Songs from the Music tab load only their sound, which saves data. \"Watch video\" brings the picture back."), s.musicAudioOnly) { b -> set { it.copy(musicAudioOnly = b) } }
        }
        // only where the player can (Android, #491): elsewhere the switch would do nothing
        if (app.platform.player.canSkipSilence) r.row("music", tr("Skip silence") + " silence quiet gaps pause") {
            Toggle(tr("Skip silence"), tr("Quiet parts of songs are skipped, such as silence at the start or end"), s.skipSilence) { b -> set { it.copy(skipSilence = b) } }
        }
        r.row("music", tr("Lyrics position") + " lyrics position") {
            val opts = listOf(25, 35, 45, 55, 65).map { "$it" to (if (it == 45) "$it% (" + tr("Default") + ")" else "$it%") }
            Choice(tr("Lyrics position"), opts.firstOrNull { it.first == "${s.lyricsAt}" }?.second ?: "${s.lyricsAt}%", opts) { c -> set { it.copy(lyricsAt = c.toInt()) } }
        }
        r.row("music", tr("Lyrics timing") + " lyrics timing delay sync offset") {
            fun label(ms: Int) = when { ms == 0 -> "0 (" + tr("Default") + ")"; else -> (if (ms > 0) "+" else "-") + "${kotlin.math.abs(ms) / 1000}.${kotlin.math.abs(ms) % 1000 / 100} s" }
            val opts = listOf(-1000, -500, 0, 250, 500, 750, 1000, 1500, 2000, 3000).map { "$it" to label(it) }
            Choice(tr("Lyrics timing"), label(s.lyricsShift), opts) { c -> set { it.copy(lyricsShift = c.toInt()) } }
        }
        r.row("music", tr("Lyrics") + " lyrics lrclib") {
            Note(tr("Lyrics are looked for first on YouTube Music (only the song's video id is sent), then on LRCLIB (lrclib.net), a free database of lyrics (the song's title and artist are sent). Only when you open the lyrics."))
        }
        r.row("music", tr("Clear music history") + " recent") {
            SItem(tr("Clear music history"), tr("Recently played songs, searches and opened albums")) {
                app.store.music.update { it.copy(recent = emptyList(), searches = emptyList(), opened = emptyList()) }; app.toast(tr("Done"))
            }
        }
        // ------------------------------------------------------------------ focus
        r.row("focus", tr("Calm mode") + tr("No view counts, no Shorts, nothing plays by itself")) { Toggle(tr("Calm mode"), tr("No view counts, no Shorts, nothing plays by itself"), s.calm) { b -> set { it.copy(calm = b) } } }
        r.row("focus", tr("Hide thumbnails")) { Toggle(tr("Hide thumbnails"), tr("Titles only, no pictures to click on"), s.hideThumbs) { b -> set { it.copy(hideThumbs = b) } } }
        r.row("focus", tr("Hide comments")) { Toggle(tr("Hide comments"), tr("No comments under videos"), s.hideComments) { b -> set { it.copy(hideComments = b) } } }
        r.row("focus", tr("Hide watched videos")) { Toggle(tr("Hide watched videos"), tr("Videos you've watched to the end are left out of Home, Subscriptions, search and related videos"), s.hideWatched) { b -> set { it.copy(hideWatched = b, dimWatched = it.dimWatched && !b) } } }
        r.row("focus", tr("Hide members-only videos") + " member paid join") {
            Toggle(tr("Hide members-only videos"), tr("Videos only a channel's paying members can watch are left out of lists. They don't play in TubeHaus"), s.hideMembers) { b -> set { it.copy(hideMembers = b) } }
        }
        if (!s.homeOff) r.row("focus", tr("Home opens on") + " home start default chip discover new") {
            Seg(tr("Home opens on"), "${s.homeStart}", listOf("0" to tr("All"), "2" to tr("New to you"), "1" to tr("Discover"))) { c -> set { it.copy(homeStart = c.toInt()) } }
        }
        r.row("focus", tr("Turn off the home feed")) { Toggle(tr("Turn off the home feed"), tr("Home becomes a search page"), s.homeOff) { b -> set { it.copy(homeOff = b) } } }
        r.row("focus", tr("Fade watched videos")) { Toggle(tr("Fade watched videos"), tr("In Subscriptions, videos you've watched are drawn faded"), s.dimWatched) { b -> set { it.copy(dimWatched = b, hideWatched = it.hideWatched && !b) } } }
        r.row("focus", tr("Group feeds: last 30 days")) { Toggle(tr("Group feeds: last 30 days"), tr("A subscription group shows the last 30 days instead of 7"), s.groupDays >= 30) { b -> set { it.copy(groupDays = if (b) 30 else 7) } } }
        // a phone or tablet: by the bell, as there is no System section (no tray)
        if (app.platform.notifiesUploads) r.row("focus", tr("New video notifications") + " notification upload subscriptions alert") {
            Toggle(tr("New video notifications"), tr("A notification when a channel you follow uploads, also while TubeHaus is closed"), s.uploadAlerts) { b -> set { it.copy(uploadAlerts = b) } }
        }
        r.row("focus", tr("Hide the notification bell")) { Toggle(tr("Hide the notification bell"), tr("No count of new videos at the top"), s.bellOff) { b -> set { it.copy(bellOff = b) } } }
        r.row("focus", tr("Turn off the subscription feed")) { Toggle(tr("Turn off the subscription feed"), tr("Subscriptions shows your channels, not their new videos"), s.subsFeedOff) { b -> set { it.copy(subsFeedOff = b) } } }
        r.row("focus", tr("Only my groups in Subscriptions")) { Toggle(tr("Only my groups in Subscriptions"), tr("With subscription groups: no \"All\" tab, just the groups"), s.subsHideAll) { b -> set { it.copy(subsHideAll = b) } } }
        r.row("focus", tr("Shorts from the same channel")) { Toggle(tr("Shorts from the same channel"), tr("A Short opened on a channel goes on with that channel's Shorts"), s.shortsSameChannel) { b -> set { it.copy(shortsSameChannel = b) } } }
        r.row("focus", tr("Hide Shorts")) { Toggle(tr("Hide Shorts"), tr("No Shorts tab, no Shorts in lists"), s.hideShorts || s.calm) { b -> set { it.copy(hideShorts = b) } } }
        r.row("focus", tr("Hide videos with these words") + " filter block keyword mute words channel") {
            // a word per comma; a video whose title or channel has one is left out of every list but your own
            var text by remember { mutableStateOf(s.blockWords.joinToString(", ")) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(tr("Hide videos with these words"), style = MaterialTheme.typography.bodyLarge)
                Text(tr("Separated by commas. A video whose title or channel has one of them is left out of Home, Subscriptions, search and related videos"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(text, { t ->
                    text = t.take(2000)
                    set { it.copy(blockWords = text.split(',').map { w -> w.trim() }.filter { w -> w.isNotEmpty() }.distinct()) }
                }, Modifier.fillMaxWidth().padding(top = 8.dp).tvField())
            }
        }
        r.row("focus", tr("Hide AI-made channels") + " ai slop aislist generated filter") {
            Toggle(tr("Hide AI-made channels"), tr("Channels on AiSList, a community list of AI-generated channels, are left out of Home, search and related videos, and others it warns about are marked. Not your subscriptions. The list (CC BY-NC 4.0) is fetched from GitHub once a day"), s.aiSlop) { b -> set { it.copy(aiSlop = b) } }
        }
        r.row("focus", tr("Hide related videos")) { Toggle(tr("Hide related videos"), tr("Nothing suggested next to or under a video"), s.hideRelated) { b -> set { it.copy(hideRelated = b) } } }
        // immersive mode: what is left under the video, down to just the player
        r.group("focus", tr("Immersive mode"))
        r.row("focus", tr("Under the video") + tr("Immersive mode")) {
            Column {
                Note(tr("Choose what shows under a video while you watch: everything, only the title, or just the player. With everything, switch off the parts you don't want one by one."))
                val opts = listOf("0" to tr("Everything"), "1" to tr("Only the title"), "2" to tr("Nothing, just the player"))
                Choice(tr("Under the video"), opts.getOrNull(s.underVideo)?.second ?: opts[0].second, opts) { c -> set { it.copy(underVideo = c.toInt()) } }
            }
        }
        // with "everything": each part on its own (grey while "nothing" or "only the title" is chosen)
        for ((k, label) in UNDER_PARTS) r.row("focus", tr(label) + tr("Under the video")) {
            Box(Modifier.padding(start = 24.dp).alpha(if (s.underVideo == 0) 1f else 0.4f)) {
                Toggle(tr(label), "", k !in s.hideUnder, enabled = s.underVideo == 0) { b ->
                    set { it.copy(hideUnder = if (b) it.hideUnder - k else (it.hideUnder + k).distinct()) }
                }
            }
        }
        // ------------------------------------------------------------------ home page: what Home shows (Home2.kt HOME_PARTS)
        // the interests picked at the first start, changed any time (Discord: "only when the app was first launched")
        r.row("home", tr("Your interests") + " interests topics change edit") {
            // synced with the server's account: picked topics would last only until the next sync, so it says where they come from
            if (RecSync.on(s)) SItem(tr("Your interests"), tr("Your server learns them from what you watch on all your devices")) { app.go(Screen.Learned) }
            else SItem(tr("Your interests"), tr("Add or remove the topics Home and recommendations start from")) { app.go(Screen.Interests) }
        }
        r.row("home", tr("Focused Home") + " focused narrow diversity explore") {
            Toggle(tr("Focused Home"), tr("Only videos close to what you watch and subscribe to: no starter topics or exploring. Discover still has the rest"), s.homeFocused) { b ->
                set { it.copy(homeFocused = b) }; app.rec.clearCache(); HomeCtl.changed()
            }
        }
        r.row("home", tr("Continue watching on Home") + " resume continue left off") {
            Toggle(tr("Continue watching on Home"), tr("Home starts with the video you stopped in the middle, even after TubeHaus was closed"), s.continueHome) { b -> set { it.copy(continueHome = b, resumeHidden = "") } }
        }
        for ((k, label) in HOME_PARTS) {
            // the greeting is only on phones and tablets; a TV's Home has only the subscriptions' and the topics' rows (TvBrowse.kt)
            if (k == "greeting" && !app.platform.touch) continue
            if (app.platform.tv && k != "subs" && k != "picked") continue
            r.row("home", tr(label) + " home shelf row") {
                Toggle(tr(label), tr("Shown on Home"), k !in s.homeHidden) { b ->
                    set { it.copy(homeHidden = if (b) it.homeHidden - k else (it.homeHidden + k).distinct()) }
                }
            }
        }
        // ------------------------------------------------------------------ integrations
        r.group("integrations", "SponsorBlock")
        if (app.platform.linkSettings) r.row("integrations", tr("Open YouTube links in TubeHaus") + " links youtube open") {
            SItem(tr("Open YouTube links in TubeHaus"), tr("Android asks for this once: under \"Open by default\", turn on the YouTube addresses")) { app.platform.openLinkSettings() }
        }
        r.row("integrations", "SponsorBlock sponsor skip") {
            Column {
                Toggle("SponsorBlock", tr("Skips sponsors and other parts people marked inside videos (sponsor.ajay.app). Only 4 characters of a hash are sent, not the video"), s.sponsor) { b -> set { it.copy(sponsor = b) } }
            }
        }
        for (c in SponsorBlock.CATS) r.row("integrations", tr(c.label) + " SponsorBlock") {
            // each kind: skipped by itself, a button that offers the skip, or not shown at all (#316)
            val opts = listOf("auto" to tr("Skip by itself"), "ask" to tr("Skip button"), "off" to tr("Not shown"))
            val now = when (c.key) { in s.sponsorIgnore -> "off"; in s.sponsorCats -> "auto"; else -> "ask" }
            Box(Modifier.padding(start = 24.dp).alpha(if (s.sponsor) 1f else 0.4f)) {
                Choice(tr(c.label), opts.first { it.first == now }.second, opts) { k ->
                    if (s.sponsor) set { it.copy(
                        sponsorCats = if (k == "auto") (it.sponsorCats + c.key).distinct() else it.sponsorCats - c.key,
                        sponsorIgnore = if (k == "off") (it.sponsorIgnore + c.key).distinct() else it.sponsorIgnore - c.key) }
                }
            }
        }
        // the highlight is jumped to, never skipped: only shown or not (#350)
        r.row("integrations", tr("Jump to the highlight") + " SponsorBlock highlight") {
            Box(Modifier.padding(start = 24.dp).alpha(if (s.sponsor) 1f else 0.4f)) {
                Toggle(tr("Jump to the highlight"), "", SponsorBlock.HIGHLIGHT !in s.sponsorIgnore, enabled = s.sponsor) { b ->
                    set { it.copy(sponsorIgnore = if (b) it.sponsorIgnore - SponsorBlock.HIGHLIGHT else (it.sponsorIgnore + SponsorBlock.HIGHLIGHT).distinct()) }
                }
            }
        }
        r.group("integrations", tr("Titles and votes"))
        // DeArrow: no clickbait; its thumbnails can be switched off on their own
        r.row("integrations", "DeArrow clickbait " + tr("Titles and thumbnails people chose instead of clickbait (dearrow.ajay.app). Only 4 characters of a hash are sent, not the video")) {
            Toggle("DeArrow", tr("Titles and thumbnails people chose instead of clickbait (dearrow.ajay.app). Only 4 characters of a hash are sent, not the video"), s.dearrow) { b -> set { it.copy(dearrow = b) } }
        }
        r.row("integrations", tr("DeArrow thumbnails") + " DeArrow") {
            Box(Modifier.padding(start = 24.dp).alpha(if (s.dearrow) 1f else 0.4f)) {
                Toggle(tr("DeArrow thumbnails"), tr("A frame people picked, straight from DeArrow's server"), s.dearrowThumbs, enabled = s.dearrow) { b -> set { it.copy(dearrowThumbs = b) } }
            }
        }
        r.row("integrations", tr("Show dislikes") + " Return YouTube Dislike") {
            Toggle(tr("Show dislikes"), tr("An estimate from Return YouTube Dislike (returnyoutubedislikeapi.com), which is sent the video's ID"), s.showDislikes) { b -> set { it.copy(showDislikes = b) } }
        }
        // your own AI, asked about a video from its transcript (#314)
        r.group("integrations", tr("AI assistant"))
        r.row("integrations", tr("AI assistant") + " ai llm openai ollama gemini chatgpt summary summarize ask") {
            var url by remember { mutableStateOf(s.aiUrl) }
            var key by remember { mutableStateOf(s.aiKey) }
            var model by remember { mutableStateOf(s.aiModel) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(tr("AI assistant"), style = MaterialTheme.typography.bodyLarge)
                Text(tr("Ask about a video with your own AI: its transcript and your question go to this address, only when you ask. Any service with OpenAI's chat API works, also Ollama or LM Studio on your computer (http://localhost:11434/v1). Then \"Ask AI\" is in the transcript"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(url, { t -> url = t.take(500); set { it.copy(aiUrl = url.trim()) } }, Modifier.fillMaxWidth().padding(top = 8.dp).tvField(),
                    singleLine = true, label = { Text(tr("Address")) }, placeholder = { Text("https://api.openai.com/v1") })
                OutlinedTextField(key, { t -> key = t.take(500); set { it.copy(aiKey = key.trim()) } }, Modifier.fillMaxWidth().padding(top = 8.dp).tvField(),
                    singleLine = true, label = { Text(tr("API key (if it needs one)")) },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                OutlinedTextField(model, { t -> model = t.take(200); set { it.copy(aiModel = model.trim()) } }, Modifier.fillMaxWidth().padding(top = 8.dp).tvField(),
                    singleLine = true, label = { Text(tr("Model")) }, placeholder = { Text("gpt-4o-mini, gemini-2.5-flash, llama3.2…") })
            }
        }
        // extensions: tools fetched only when asked, from their own makers (on a computer: yt-dlp)
        if (YtDlpExt.available(app)) {
            r.group("integrations", tr("Extensions"))
            r.row("integrations", "yt-dlp " + tr("Extensions") + " download extension plugin") {
                LaunchedEffect(Unit) { YtDlpExt.check(app) }
                val ver by YtDlpExt.version.collectAsState()
                val busy by YtDlpExt.busy.collectAsState()
                Column(Modifier.fillMaxWidth()) {
                    SItem("yt-dlp", when {
                        busy.isNotEmpty() -> busy
                        ver == null -> "…"
                        ver!!.isEmpty() -> tr("Not installed. Adds \"Download with yt-dlp\" to the video menu, in any quality yt-dlp offers. Downloaded from github.com/yt-dlp when you install it")
                        else -> tr("Installed: {v}. \"Download with yt-dlp\" is in the video menu; files go to Downloads").replace("{v}", ver!!)
                    }) { if (ver.isNullOrEmpty()) YtDlpExt.install(app) else YtDlpExt.update(app) }
                    if (!ver.isNullOrEmpty()) Row(Modifier.padding(start = 12.dp)) {
                        TextButton(onClick = { YtDlpExt.update(app) }, enabled = busy.isEmpty()) { Text(tr("Update")) }
                        TextButton(onClick = { YtDlpExt.remove(app) }, enabled = busy.isEmpty()) { Text(tr("Remove")) }
                    }
                }
            }
        }
        // ------------------------------------------------------------------ wellbeing
        r.row("wellbeing", tr("Watch time") + " stats statistics recap") {
            val st by app.store.stats.state.collectAsState()
            val d = st.days[Sys.today()]
            SItem(tr("Watch time"), tr("Today: {t}").replace("{t}", minutesText(((d?.video ?: 0) + (d?.music ?: 0)) / 60)) + " · " + tr("By day, channel and month")) { app.go(Screen.Stats) }
        }
        val mins = listOf(0, 15, 30, 45, 60, 90, 120)
        r.row("wellbeing", tr("Remind me to take a break") + " break reminder") {
            Choice(tr("Remind me to take a break"), if (s.breakMinutes == 0) tr("Off") else tr("Every {t}").replace("{t}", minutesText(s.breakMinutes.toLong())),
                mins.map { "$it" to if (it == 0) tr("Off") else tr("Every {t}").replace("{t}", minutesText(it.toLong())) }) { c -> set { it.copy(breakMinutes = c.toInt()) } }
        }
        r.row("wellbeing", tr("Remind me when it's bedtime") + " bedtime sleep night") {
            BedtimeRows(s.bedStart, s.bedEnd) { a, b -> set { it.copy(bedStart = a, bedEnd = b) } }
        }
        val daily = listOf(0, 30, 60, 90, 120, 180, 240)
        r.row("wellbeing", tr("Daily reminder") + " limit") {
            Choice(tr("Daily reminder"), if (s.dailyMinutes == 0) tr("Off") else tr("After {t} a day").replace("{t}", minutesText(s.dailyMinutes.toLong())),
                daily.map { "$it" to if (it == 0) tr("Off") else tr("After {t} a day").replace("{t}", minutesText(it.toLong())) }) { c -> set { it.copy(dailyMinutes = c.toInt()) } }
        }
        r.row("wellbeing", tr("Kids mode") + " children child parental pin lock") {
            SItem(tr("Kids mode"), tr("Only the channels you pick, a daily time limit, and a PIN to leave it")) { dialog = "kids" }
        }
        r.row("wellbeing", tr("Watch time")) {
            Note(watchTimeNote(s))
        }
        // ------------------------------------------------------------------ data
        r.row("data", tr("Pause watch history") + " history") { Toggle(tr("Pause watch history"), tr("Videos you watch aren't added to history and don't shape recommendations"), s.historyOff) { b -> set { it.copy(historyOff = b) } } }
        r.row("data", tr("Don't learn from what I watch")) {
            // synced with the server's account: its "Learn from what I watch" goes with it (said only when it is off there)
            val synced = RecSync.on(s)
            Toggle(tr("Don't learn from what I watch"),
                if (synced && !s.recLearn) tr("History stays, and your server stops learning too") else tr("History stays, but nothing goes into what TubeHaus learned about you"),
                s.learnOff || synced && !s.recLearn) { b ->
                set { it.copy(learnOff = b) }
                if (synced) app.updateRecommendations(learn = !b)
            }
        }
        r.row("data", tr("What TubeHaus learned about you") + " taste recommendations") { SItem(tr("What TubeHaus learned about you"), tr("See and change what your recommendations are based on")) { app.go(Screen.Learned) } }
        r.row("data", tr("Import") + " takeout newpipe freetube invidious opml txt links") { SItem(tr("Import"), tr("Subscriptions, history and playlists from YouTube (Google Takeout), NewPipe, FreeTube, Invidious, TubeHaus, OPML or a list of video links")) { importFile(app) } }
        r.row("data", tr("Import from Google Takeout") + " takeout youtube music songs history playlists liked watch later") { SItem(tr("Import from Google Takeout"), tr("Pick which file it is, so it works in any language")) { dialog = "takeout" } }
        r.row("data", tr("Manage subscriptions")) { SItem(tr("Manage subscriptions"), tr("Remove channels, or all of them")) { app.go(Screen.ManageSubs) } }
        r.row("data", tr("Export") + " backup") { SItem(tr("Export"), tr("A backup you can import here, into TubeHaus on a server, or into other apps")) { dialog = "export" } }
        r.row("data", tr("Clear watch history") + " history") { SItem(tr("Clear watch history"), "") { dialog = "clear" } }
        r.row("data", tr("Erase everything") + " reset wipe delete all data start over") { SItem(tr("Erase everything"), tr("Subscriptions, history, playlists, what TubeHaus learned and settings, on this device")) { dialog = "erase" } }
        r.group("data", tr("People on this device"))
        r.row("data", tr("People on this device") + " family household profile account switch user") { PeopleItems(app) }
        r.group("data", tr("TubeHaus server"))
        r.row("data", tr("TubeHaus server") + " sync server") { ServerItems(app) { dialog = "server" } }
        // ------------------------------------------------------------------ system (Windows: the tray, notifications)
        // starting with Windows, in the tray (read from Windows itself, where the switch lives)
        if (app.platform.canAutostart) r.row("system", tr("Start with Windows") + " startup autostart login boot tray") {
            var auto by remember { mutableStateOf(app.platform.autostartOn()) }
            Toggle(tr("Start with Windows"), tr("TubeHaus waits in the tray from when you sign in, so new video notifications can come"), auto) { b ->
                if (app.platform.setAutostart(b)) auto = b else app.toast(tr("Something went wrong"))
            }
        }
        if (app.platform.hasTray) r.row("system", tr("Close button minimizes to the tray") + " tray close minimize") {
            Toggle(tr("Close button minimizes to the tray"), tr("TubeHaus keeps running by the clock; Quit in its icon's menu closes it"), s.closeToTray) { b -> set { it.copy(closeToTray = b) } }
        }
        if (app.platform.hasTray) r.row("system", tr("New video notifications") + " notification upload subscriptions alert tray") {
            Toggle(tr("New video notifications"), tr("While TubeHaus is in the tray or in the background, a notification when a channel you follow uploads"), s.uploadAlerts) { b -> set { it.copy(uploadAlerts = b) } }
        }
        if (app.platform.canStayOnTop) r.row("system", tr("Always on top") + " window top over pin float") {
            Toggle(tr("Always on top"), tr("The TubeHaus window stays over the other windows"), s.onTop) { b -> set { it.copy(onTop = b) } }
        }
        if (app.platform.name == "desktop") r.row("system", tr("Discord Rich Presence") + " discord rpc activity game status watch listen playing") {
            Toggle(tr("Discord Rich Presence"), tr("Share what you're watching or listening to with Discord"), s.discordRpc) { b -> set { it.copy(discordRpc = b) } }
        }
        // ------------------------------------------------------------------ about
        if (!app.platform.touch && !app.platform.tv) {
            r.group("about", tr("Keyboard shortcuts"))
            r.row("about", tr("Keyboard shortcuts") + " keys hotkeys") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    for ((k, d) in listOf(
                        "Space / K" to tr("Play / pause"), "J / L" to tr("Back / forward 10 s"), "← / →" to tr("Back / forward 5 s"),
                        "↑ / ↓" to tr("Volume"), "M" to tr("Mute"), "F" to tr("Full screen"), "C" to tr("Captions"),
                        "< / >" to tr("Slower / faster"), "N / P" to tr("Next / previous video"), "Ctrl+→ / ←" to tr("Next / previous chapter"), "0–9" to tr("Jump to 0–90%"),
                        "F5" to tr("Refresh the page"), "F11" to tr("Full screen window"), "Esc" to tr("Back"), "Alt+← / Alt+→" to tr("Back / forward"), tr("Middle click") to tr("Open a video in a new window"),
                        "Home" to tr("Back to the top of the page"), "End" to tr("To the bottom of the page"),
                        "PgUp / PgDn" to tr("Up / down a screen"),
                    )) Row(Modifier.padding(vertical = 3.dp)) {
                        Text(k, Modifier.width(150.dp), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        Text(d, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        if (!app.platform.updates) r.row("about", tr("Fixes from GitHub") + " update") {
            Toggle(tr("Fixes from GitHub"), tr("Each time the app opens: what to ask YouTube for after it changed something. Nothing about you is sent. New versions come from F-Droid."), s.checkUpdates) { b -> set { it.copy(checkUpdates = b) } }
        } else r.row("about", tr("Check for updates") + " update") {
            Toggle(tr("Check for updates"), tr("Each time the app opens, on GitHub: a newer version, and fixes for when YouTube changes something. Nothing about you is sent."), s.checkUpdates) { b -> set { it.copy(checkUpdates = b) } }
        }
        if (app.platform.updates) r.row("about", tr("Check now") + " update") { SItem(tr("Check now"), tr("See if a newer version is out")) { app.checkForUpdates(now = true, quiet = false) } }
        app.platform.engineVersion()?.let { first ->
            r.row("about", tr("Update the YouTube engine") + " engine") {
                var engine by remember { mutableStateOf(first) }
                var busy by remember { mutableStateOf(false) }
                SItem(
                    tr("Update the YouTube engine"),
                    if (busy) tr("Checking…") else tr("Version {n}. Fixes for when YouTube changes something, without reinstalling the app").replace("{n}", engine.toString()),
                ) {
                    if (!busy) {
                        busy = true
                        app.scope.launch {
                            val res = app.platform.updateEngine()
                            busy = false
                            when {
                                res > 0 -> { engine = res; app.toast(tr("Engine updated to version {n}").replace("{n}", res.toString())) }
                                res == 0 -> app.toast(tr("The engine is up to date"))
                                else -> app.toast(tr("Couldn't reach GitHub. Try again later."))
                            }
                        }
                    }
                }
            }
        }
        r.row("about", tr("Copy error log") + " log errors debug bug report diagnostics") {
            val clip = androidx.compose.ui.platform.LocalClipboardManager.current
            SItem(tr("Copy error log"), tr("The errors TubeHaus got past lately, to paste into a bug report. It stays on this device")) {
                val log = Diag.text()
                if (log.isEmpty()) app.toast(tr("No errors so far"))
                else {
                    clip.setText(androidx.compose.ui.text.AnnotatedString("TubeHaus $VERSION · ${app.platform.name}\n$log"))
                    app.toast(tr("Copied"))
                }
            }
        }
        r.row("about", tr("What's new") + " changelog") { SItem(tr("What's new"), tr("What changed in the last versions")) { app.showWhatsNew() } }
        r.row("about", "TubeHaus version") {
            SItem("TubeHaus $VERSION",
                if (RecSync.on(s)) tr("It talks to YouTube directly, with no tracking. Your library and recommendations are shared only with your own TubeHaus server, and Home is still worked out on this device.")
                else tr("Everything happens on this device: it talks to YouTube directly, with no TubeHaus server, no account and no tracking. Your library and recommendations never leave it.")) {
                app.platform.openExternal("https://github.com/biolend83/tubehaus/tree/android-app")
            }
        }
        r.row("about", tr("Source code and updates") + " github") { SItem(tr("Source code and updates"), "github.com/biolend83/tubehaus") { app.platform.openExternal("https://github.com/biolend83/tubehaus/releases") } }
        r.row("about", tr("Support on Ko-fi") + " donate support kofi") { SItem(tr("Support on Ko-fi"), tr("Supporters get new versions to try first and a monthly note on what's coming")) { app.platform.openExternal(KOFI_URL) } }
        r.row("about", tr("Thank you, supporters") + " supporters credits thanks donors") { SItem(tr("Thank you, supporters"), tr("Everyone whose support keeps TubeHaus going")) { app.platform.openExternal(SUPPORTERS_URL) } }
        r.row("about", "Discord" + " community chat help") { SItem("Discord", tr("Help, bug reports, ideas and news")) { app.platform.openExternal(DISCORD) } }
        if (TvAccount.supported) r.row("about", "YouTube account") { SItem("YouTube account", if (TvAccount.signedIn) "Signed in" else "Not signed in") { dialog = "tvlogin" } }
        r.row("about", tr("Disclaimer")) { SItem(tr("Disclaimer"), tr("TubeHaus is independent, free, open-source software, not affiliated with YouTube or Google. It doesn't host any videos and comes with no warranty. Downloaded videos are for your own viewing: sharing or re-uploading them is your own responsibility. Use it in line with your local laws and the terms of the services it connects to.")) { app.platform.openExternal("https://github.com/biolend83/tubehaus#disclaimer") } }
        if (q.isNotEmpty() && r.count == 0) item { Empty(tr("No setting matches \"{q}\"").replace("{q}", q)) }
    }
    when (dialog) {
        "kids" -> KidsSetupDialog(app) { dialog = null }
        "tvlogin" -> TvLoginDialog(app) { dialog = null }
        "region" -> {
            var code by remember { mutableStateOf(s.region) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(tr("Region")) },
                text = {
                    Column {
                        Text(tr("Two letters, like US, KR, DE. Empty means this device's region."), style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(code, { code = it.filter(Char::isLetter).take(2).uppercase() }, Modifier.tvField(), singleLine = true)
                    }
                },
                confirmButton = { TextButton(onClick = { set { it.copy(region = code) }; app.rec.clearCache(); dialog = null }) { Text(tr("Save")) } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancel")) } },
            )
        }
        "libsync" -> SyncLibraryDialog(app) { dialog = null }
        "phrase" -> SyncPhraseDialog(app) { dialog = null }
        "export" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Export")) },
            text = {
                Column {
                    for ((fmt, label) in listOf(
                        "tubehaus" to tr("TubeHaus backup (everything)"),
                        "invidious" to tr("Invidious (subscriptions, history, playlists)"),
                        "csv" to tr("CSV subscriptions (YouTube / Google Takeout format)"),
                        "opml" to tr("OPML subscriptions (feed readers)"),
                    )) {
                        Text(label, Modifier.fillMaxWidth().clickable {
                            dialog = null
                            val (name, bytes) = Transfer.exportFile(app.store.lib.value, fmt)
                            val mime = when (fmt) { "csv" -> "text/csv"; "opml" -> "text/x-opml"; else -> "application/json" }
                            app.platform.saveFile(name, mime, bytes) { ok -> if (ok) app.toast(tr("Saved")) }
                        }.padding(vertical = 12.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancel")) } },
        )
        "takeout" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Import from Google Takeout")) },
            text = {
                // the files Takeout makes (YouTube and YouTube Music), with the English names; in other languages they're named alike
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    // the whole Takeout at once, each file known by its folder (Discord)
                    if (app.platform.canOpenFolderFiles) Column(Modifier.fillMaxWidth().clickable { dialog = null; importTakeoutFolder(app) }.padding(vertical = 10.dp)) {
                        Text(tr("Whole Takeout folder"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                        Text(tr("Pick the Takeout folder: subscriptions, history and playlists in it all come in"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    for ((kind, label, file) in listOf(
                        Triple("subs", tr("Subscriptions"), "subscriptions.csv"),
                        Triple("history", tr("History"), "watch-history.html / .json"),
                        Triple("playlist", tr("Playlists"), tr("One CSV per playlist; pick several")),
                        Triple("liked", tr("Liked videos"), "Liked videos.csv"),
                        Triple("later", tr("Watch later"), "Watch later.csv"),
                        Triple("music", tr("YouTube Music library"), "music library songs.csv"),
                    )) {
                        Column(Modifier.fillMaxWidth().clickable { dialog = null; importTakeout(app, kind) }.padding(vertical = 10.dp)) {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                            Text(file, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancel")) } },
        )
        "server" -> ServerDialog(app) { dialog = null }
        "speed" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Default speed")) },
            text = { Column { SpeedPicker(s.speed) { x -> set { it.copy(speed = x) } } } },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(tr("Done")) } },
        )
        "clear" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Clear all watch history?")) },
            text = { Text(tr("Resume points are cleared too. This can't be undone.")) },
            confirmButton = { TextButton(onClick = { app.store.clearHistory(); dialog = null }) { Text(tr("Clear")) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancel")) } },
        )
        "erase" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Erase everything?")) },
            text = { Text(tr("TubeHaus starts over as if it was just installed. Export a backup first if you may want it back. This can't be undone.")) },
            confirmButton = { TextButton(onClick = { app.store.eraseAll(); dialog = null; app.toast(tr("Done")) }) { Text(tr("Erase")) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancel")) } },
        )
    }
}

/**
 * Everyone who uses the app on this device, each with their own library, recommendations, settings
 * and TubeHaus server login. A tap switches; "Add a person" starts someone with an empty library.
 */
@Composable
private fun PeopleItems(app: AppState) {
    val p by app.store.people.state.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var pinFor by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    var pictureFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf<String?>(null) }
    Column {
        if (p.names.isEmpty()) Note(tr("Everyone in the house can have their own subscriptions, history and recommendations here, and their own TubeHaus server login."))
        for (e in p.names) {
            val id = Store.personId(e)
            val me = id == p.current
            Row(verticalAlignment = Alignment.CenterVertically) {
                // their picture: a click chooses another (#655)
                val c = MaterialTheme.colorScheme
                IconButton(onClick = { pictureFor = id }, Modifier.padding(start = 6.dp)
                    .semantics { contentDescription = tr("Picture for {n}").replace("{n}", personLabel(app, e)) }) {
                    PersonFace(app, id, Modifier.size(34.dp)) { LetterFace(personLabel(app, e), Modifier.size(34.dp), c.primaryContainer, c.onPrimaryContainer) }
                }
                Box(Modifier.weight(1f)) {
                    SItem(personLabel(app, e), if (me) tr("Using the app now") else tr("Switch to this person")) { if (!me) switching = id }
                }
                IconButton(onClick = { renaming = id }) { Icon(Sym.Edit.outline, tr("Rename"), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!me) IconButton(onClick = { joining = id }) { Icon(Sym.LibraryAdd.outline, tr("Bring their library into mine"), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!me) IconButton(onClick = { removing = id }) { Icon(Sym.Close.outline, tr("Remove"), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        SItem(tr("Add a person"), tr("Starts with an empty library; switch any time here")) { adding = true }
        if (p.names.size > 1 && !app.platform.tv) Toggle(tr("Ask who's watching when the app opens"), "", p.askOnOpen) { b ->
            app.store.people.update { it.copy(askOnOpen = b) }; app.store.people.flushNow()
        }
        if (p.names.isNotEmpty()) SItem(tr("PIN for {n}").replace("{n}", personLabel(app, p.names.firstOrNull { Store.personId(it) == p.current } ?: "")),
            if (p.pins[p.current] != null) tr("On: asked before switching to you") else tr("Off: anyone here can switch to you")) { pinFor = true }
    }
    if (adding) AddPersonDialog(app) { adding = false }
    if (pinFor) SetPinDialog(app) { pinFor = false }
    PersonSwitch(app, switching, cancel = { switching = null }) { switching = null }
    pictureFor?.let { PictureDialog(app, it) { pictureFor = null } }
    fun nameOf(id: String) = p.names.firstOrNull { Store.personId(it) == id }?.let { personLabel(app, it) } ?: ""
    renaming?.let { id -> NameDialog(tr("Rename"), nameOf(id), { renaming = null }) { app.store.renamePerson(id, it) } }
    joining?.let { id ->
        fun join() {
            joining = null
            val r = app.store.bringTogether(id)
            app.toast(if (r == null) tr("Something went wrong") else tr("Added {s} channels, {h} watched videos and {p} playlists")
                .replace("{s}", "${r.subs}").replace("{h}", "${r.hist}").replace("{p}", "${r.playlists}"))
            if (r != null) app.sync.syncNow()
        }
        val title = tr("Bring {n}'s library into yours?").replace("{n}", nameOf(id))
        if (p.pins[id] != null) PinDialog(app, title, { joining = null }) { pin -> app.store.pinOk(id, pin).also { if (it) join() } }
        else AlertDialog(
            onDismissRequest = { joining = null },
            title = { Text(title) },
            text = { Text(tr("Their subscriptions, history, playlists and likes are added to yours. {n} stays as they are; remove them afterwards if you like.").replace("{n}", nameOf(id))) },
            confirmButton = { TextButton(onClick = { join() }) { Text(tr("Add")) } },
            dismissButton = { TextButton(onClick = { joining = null }) { Text(tr("Cancel")) } },
        )
    }
    removing?.let { id ->
        val who = p.names.firstOrNull { Store.personId(it) == id }?.let { personLabel(app, it) } ?: ""
        val locked = p.pins[id] != null
        if (locked) PinDialog(app, tr("Remove {n}?").replace("{n}", who), { removing = null }) { pin ->
            app.store.pinOk(id, pin).also { if (it) { app.store.removePerson(id); removing = null } }
        } else AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr("Remove {n}?").replace("{n}", who)) },
            text = { Text(tr("Their library, history and settings on this device are deleted. What's on a TubeHaus server stays there.")) },
            confirmButton = { TextButton(onClick = { app.store.removePerson(id); removing = null }) { Text(tr("Remove")) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(tr("Cancel")) } },
        )
    }
}

/** a short time in the settings: "0.5 s", "4 s" */
private fun shortSecs(ms: Int) = (if (ms % 1000 == 0) "${ms / 1000}" else "${ms / 1000}.${ms % 1000 / 100}") + " s"
