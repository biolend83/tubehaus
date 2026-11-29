package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.luminance
import app.tubehaus.engine.Sys
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.scaleOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Net
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.disk.DiskCache
import coil3.request.crossfade

/** true on a phone-sized touch screen: the bottom bar, edge-to-edge cards; false on tablets and desktops */
val LocalCompact = compositionLocalOf { true }

@Composable
fun App(app: AppState) {
    val settings by app.store.settings.state.collectAsState()
    val lang = settings.lang.ifEmpty { "en" }
    L.lang = lang
    InnerTube.hl = if (lang == "zh") "zh-CN" else lang
    InnerTube.gl = settings.region.ifEmpty { app.platform.deviceRegion() }.uppercase()
    LaunchedEffect(Unit) { YouTube.force = settings.playMethod }
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { Sys.imageNetwork(this) }
            .diskCache { DiskCache.Builder().directory(app.platform.cacheDir / "images").maxSizeBytes(150L shl 20).build() }
            // a small TV stick: a smaller picture memory and no fades, so scrolling a row doesn't stall
            .memoryCache { coil3.memory.MemoryCache.Builder().maxSizePercent(ctx, if (app.platform.weak) 0.12 else 0.25).build() }
            .crossfade(!app.platform.weak)
            .build()
    }
    key(lang, settings.tvMode) {
        TubeTheme(settings.dark, app.platform::wallpaperColors, app.platform.font, look = if (app.platform.tv) 0 else settings.look, night = settings.nightTheme) {
            val bg = MaterialTheme.colorScheme.background
            LaunchedEffect(bg) { app.platform.titleBar(bg) }
            val tv = app.platform.tv
            // every haptic in the app goes through here: off by the setting, else the platform's own motor
            val host = androidx.compose.ui.platform.LocalHapticFeedback.current
            val hapticsOn by androidx.compose.runtime.rememberUpdatedState(settings.haptics && !tv)
            val haptic = remember(host) {
                object : androidx.compose.ui.hapticfeedback.HapticFeedback {
                    override fun performHapticFeedback(hapticFeedbackType: androidx.compose.ui.hapticfeedback.HapticFeedbackType) {
                        if (!hapticsOn) return
                        if (!app.platform.vibrate(hapticFeedbackType)) host.performHapticFeedback(hapticFeedbackType)
                    }
                }
            }
            CompositionLocalProvider(
                LocalPlatform provides app.platform,
                androidx.compose.ui.platform.LocalHapticFeedback provides haptic,
                // TV: buttons, tabs and menu rows the remote has selected glow teal, clearly enough for the sofa
                LocalRippleConfiguration provides if (tv) RippleConfiguration(Teal, RippleAlpha(0.16f, 0.34f, 0.08f, 0.2f)) else LocalRippleConfiguration.current,
            ) {
                Surface(
                    Modifier.fillMaxSize().let { if (tv) it.onPreviewKeyEvent { e -> tvKey(app, e) } else it },
                    color = MaterialTheme.colorScheme.background,
                ) {
                    // phones get the phone layout; tablets and the desktop the wide one
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val d = LocalDensity.current
                        // iPhone: full screen when turned sideways while a video plays, out of it upright (#58);
                        // Android phones do the same in MainActivity
                        if (app.platform.name == "ios") {
                            val landscape = maxWidth > maxHeight
                            val phone = minOf(maxWidth, maxHeight) < 600.dp
                            LaunchedEffect(landscape) {
                                if (!phone || !app.store.settings.value.rotateFull) return@LaunchedEffect
                                if (landscape && !app.fullscreen && app.current is Screen.Watch && app.playback.video != null) app.setFull(true)
                                else if (!landscape && app.fullscreen) app.setFull(false)
                            }
                        }
                        CompositionLocalProvider(
                            LocalCompact provides (app.platform.touch && maxWidth < 600.dp),
                            LocalDensity provides Density(d.density, d.fontScale * settings.textScale),
                        ) {
                            when {
                                settings.lang.isEmpty() -> LanguagePicker(app)
                                !settings.welcomed && app.store.lib.value.subs.isEmpty() -> Welcome(app)
                                app.pip -> Box(Modifier.fillMaxSize().background(Color.Black)) {
                                    app.player.View(Modifier.fillMaxSize())
                                }
                                // a TV: its own big-screen layout and player
                                tv -> TvApp(app)
                                // a phone or computer the household shares: "Who's watching?" when it opens
                                !app.whoAsked && app.store.people.value.askOnOpen && app.store.people.value.names.size > 1 -> WhoIsWatching(app, app.store.people.value)
                                app.fullscreen && app.current is Screen.Watch -> FullscreenWatch(app)
                                else -> Shell(app)
                            }
                        }
                    }
                    if (!app.extra) LaunchedEffect(Unit) {
                        app.fillSubInfo()
                        app.sync.refreshSoon()
                        app.whatsNewAfterUpdate()
                        // at start, and every hour for a window left open (Android also asks each time
                        // the app comes back to the front: MainActivity.onStart)
                        while (true) { app.checkForUpdates(); kotlinx.coroutines.delay(3_600_000) }
                    }
                    LaunchedEffect(settings.hideBars) { app.platform.setImmersive(settings.hideBars) }
                    LaunchedEffect(settings.longBuffer, settings.bufferMb) { app.player.setReadAhead(settings.longBuffer); app.player.setBufferMb(settings.bufferMb) }
                    LaunchedEffect(settings.captionSize, settings.captionBg, settings.captionPos) {
                        app.player.setCaptionStyle(settings.captionSize, settings.captionBg, settings.captionPos)
                    }
                    LaunchedEffect(settings.audioDevice) { app.player.setAudioDevice(settings.audioDevice) }
                    app.update?.let { UpdateDialog(app, it) }
                    if (app.chaptersOpen) ChaptersSheet(app) { app.chaptersOpen = false }
                    if (app.casting.picking) CastDialog(app)
                    app.whatsNew?.let { WhatsNewDialog(app, it) }
                    app.reminder?.let { ReminderDialog(app, it) }
                    app.offline.asking?.let { OfflineDialog(app, it) }
                    if (app.playback.soundOpen) SoundDialog(app) { app.playback.soundOpen = false }
                }
            }
        }
    }
}

/** TV remote keys for every screen: the search key, and Shorts (up and down change the Short, OK pauses) */
private fun tvKey(app: AppState, e: KeyEvent): Boolean {
    if (e.type != KeyEventType.KeyDown) return false
    if (e.key == Key.Search) { app.go(Screen.Search()); return true }
    val shorts = app.shortsKeys
    if (app.current is Screen.Shorts && shorts != null) return when (e.key) {
        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> playerKey(app, Key.Spacebar)
        else -> shorts(e.key)
    }
    return false
}

private data class Tab(val screen: Screen, val label: String, val on: ImageVector, val off: ImageVector)

/**
 * The tabs: on a phone, as in YouTube's app now, the bottom bar is Home, Shorts and Library, and
 * Subscriptions moved to the tabs at the top (TopTabs); the side menu of tablets, desktops and TVs keeps all four.
 */
@Composable
private fun tabs(app: AppState, phone: Boolean): List<Tab> {
    return listOfNotNull(
        if (app.store.settings.value.homeOff && !phone) null else Tab(Screen.Home, tr("Home"), Sym.Home.fill, Sym.Home.outline),
        if (app.noShorts) null else Tab(Screen.Shorts, tr("Shorts"), Sym.Bolt.fill, Sym.Bolt.outline),
        if (phone) null else Tab(Screen.Subs, tr("Subscriptions"), Sym.Subscriptions.fill, Sym.Subscriptions.outline),
        if (app.store.settings.value.hideMusicTab) null else Tab(Screen.Music, tr("Music"), Sym.Music.fill, Sym.Music.outline),
        Tab(Screen.Library, tr("Library"), Sym.VideoLibrary.fill, Sym.VideoLibrary.outline),
    )
}

@Composable
private fun Shell(app: AppState) {
    val now = app.current
    val compact = LocalCompact.current
    val root = app.stack.firstOrNull()
    // leaving the video page: as set, the mini player, or paused, or stopped
    val wasWatch = remember { mutableStateOf(false) }
    LaunchedEffect(now) {
        val w = now is Screen.Watch
        if (wasWatch.value && !w && now !is Screen.NowPlaying && !app.platform.touch) when (app.store.settings.value.leaveVideo) {
            1 -> app.player.pause()
            2 -> app.playback.close()
        }
        wasWatch.value = w
    }
    // phones: the video page is a sheet over the page it was opened from, which stays put under it
    // and is what the rest of the shell lays out (WatchSheet)
    val sheet = compact && app.platform.touch && !app.platform.tv && app.playback.video != null && app.playback.song == null
    val cur = if (sheet && now is Screen.Watch) app.stack.lastOrNull { it !is Screen.Watch } ?: Screen.Home else now
    var barPx by remember { mutableStateOf(0) }
    val showTop = cur !is Screen.Watch && cur !is Screen.Shorts && cur !is Screen.Search && cur !is Screen.NowPlaying
    // the desktop: while you browse, the video keeps playing in a small window at the bottom right
    val floating = !app.platform.touch && !app.platform.tv
    // dragged with the mouse: how far from that corner it was moved, kept inside the window
    var floatAt by remember { mutableStateOf(Offset.Zero) }
    var floatArea by remember { mutableStateOf(IntSize.Zero) }
    val floatMargin = with(LocalDensity.current) { 32.dp.toPx() }
    val moveFloat = { d: Offset, card: IntSize ->
        val maxX = (floatArea.width - card.width - floatMargin).coerceAtLeast(0f)
        val maxY = (floatArea.height - card.height - floatMargin).coerceAtLeast(0f)
        floatAt = Offset((floatAt.x + d.x).coerceIn(-maxX, 0f), (floatAt.y + d.y).coerceIn(-maxY, 0f))
    }
    // touch screens: the tabs (bottom on phones, the side rail on tablets) and the top bar slide away
    // while scrolling down and come back scrolling up
    val autoHide = app.platform.touch && app.store.settings.state.collectAsState().value.autoHideNav
    var navShown by remember { mutableStateOf(true) }
    // the side menu folded away: a small menu button brings it back (in the top bar, or above the video)
    val railCollapsed = !compact && app.store.settings.state.collectAsState().value.railCollapsed
    val unfold = { app.store.settings.update { it.copy(railCollapsed = false) } }
    // a computer: the menu button sits left of the logo in the top bar, as on YouTube's website
    val deskBar = !compact && !app.platform.touch && !app.platform.tv
    val fold = { app.store.settings.update { it.copy(railCollapsed = true) } }
    val navScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -6f) navShown = false else if (available.y > 6f) navShown = true
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(now) {
        navShown = true
        // Shorts has its own player; a video playing in the background stops
        if (now is Screen.Shorts) app.playback.close()
    }
    Box(Modifier.fillMaxSize()) {
    Scaffold(
        topBar = { if (showTop) AnimatedVisibility(navShown || !autoHide, enter = expandVertically(), exit = shrinkVertically()) { TopBar(app, if (railCollapsed) unfold else if (deskBar) fold else null, page = cur, depth = if (sheet) app.stack.count { it !is Screen.Watch } else app.stack.size) } },
        bottomBar = {
            Column {
                // the mini player rises from the bottom edge and sinks back into it (phones, tablets, TVs;
                // the desktop has a floating one with the picture, below)
                AnimatedVisibility(
                    app.playback.video != null && cur !is Screen.Watch && cur !is Screen.Shorts && cur !is Screen.NowPlaying && !floating && !sheet,
                    enter = slideInVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { it } + fadeIn(tween(Motion.SHORT)),
                    exit = slideOutVertically(tween(Motion.SHORT, easing = Motion.emphasizedOut)) { it } + fadeOut(tween(Motion.SHORT)),
                ) { MiniPlayer(app) }
                // the sheet's mini player sits here, over this room
                if (sheet && cur !is Screen.Shorts) Spacer(Modifier.height(66.dp))
                Box(Modifier.onSizeChanged { barPx = it.height }) {
                    if (compact && cur !is Screen.Watch && cur !is Screen.NowPlaying) androidx.compose.animation.AnimatedVisibility(navShown || !autoHide, enter = expandVertically(), exit = shrinkVertically()) {
                        PhoneBar(app, root)
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(app.snackbar) },
    ) { pad ->
        Row(Modifier.fillMaxSize().padding(pad).let { if (autoHide) it.nestedScroll(navScroll) else it }) {
            // tablets: the side rail steps aside while watching, so the video gets the room
            if (!compact && !(cur is Screen.Watch && app.platform.touch) && !railCollapsed) AnimatedVisibility(navShown || !autoHide, enter = expandHorizontally(), exit = shrinkHorizontally()) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.background,
                    header = {
                        if (!(deskBar && showTop)) IconButton(onClick = { app.store.settings.update { it.copy(railCollapsed = true) } }) {
                            Icon(Sym.MenuOpen.fill, tr("Fold the menu"))
                        }
                        // the desktop goes back with the mouse's side buttons and Alt+arrows, no buttons here
                    },
                ) {
                    for (t in tabs(app, phone = false)) {
                        val sel = t.screen.lit(root)
                        NavigationRailItem(
                            selected = sel, onClick = { app.go(t.screen) },
                            icon = { Icon(if (sel) t.on else t.off, null) },
                            // as on the web: small labels, the open page bold, its filled icon in a soft teal pill
                            label = { Text(t.label, fontSize = 11.sp, maxLines = 1,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium) },
                            colors = NavigationRailItemDefaults.colors(
                                indicatorColor = accentSoft,
                                selectedIconColor = MaterialTheme.colorScheme.onSurface, selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant, unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                    // below a line, smaller: back to the last video, and the settings
                    HorizontalDivider(Modifier.width(40.dp).padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outline)
                    val last = app.playback.video ?: app.store.lib.state.collectAsState().value.hist.firstOrNull()?.video()
                    if (last != null) SmallRailItem(Sym.History.outline, tr("Resume"), cur is Screen.Watch) {
                        if (app.playback.video?.id == last.id) app.go(Screen.Watch(last.id)) else app.watch(last)
                    }
                    SmallRailItem(Sym.Settings.outline, tr("Settings"), cur == Screen.Settings) { app.go(Screen.Settings) }
                    // the video page has no top bar, so search sits here too
                    if (!showTop) SmallRailItem(Sym.Search.outline, tr("Search"), cur is Screen.Search) { app.go(Screen.Search()) }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
              // the watch page has no top bar: the folded menu's button sits in a slim row above the video
              if (railCollapsed && cur is Screen.Watch && !app.platform.touch) {
                  IconButton(onClick = unfold, modifier = Modifier.padding(start = 4.dp).size(36.dp)) { Icon(Sym.Menu.fill, tr("Menu")) }
              }
              Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { floatArea = it }) {
                NearbyAsk(app)
                AutoSaveRunner(app)
                key(cur) {
                  // a new page fades in: going forward it slides in from the right, going back from the
                  // left, a tab settles from a touch smaller (not the watch page or Shorts: a video
                  // surface shouldn't be see-through or moving while it starts)
                  val move = remember { app.lastMove }
                  val shown = remember { Animatable(if (cur is Screen.Watch || cur is Screen.Shorts) 1f else 0f) }
                  LaunchedEffect(Unit) { shown.animateTo(1f, if (move == 0) tween(400, easing = Motion.out) else tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) }
                  Box(Modifier.fillMaxSize().graphicsLayer {
                      val rest = 1f - shown.value
                      alpha = shown.value
                      when (move) {
                          // the music player rises from the mini player, as a sheet
                          1 -> if (cur is Screen.NowPlaying) translationY = rest * 72.dp.toPx() else translationX = rest * 40.dp.toPx()
                          -1 -> translationX = -rest * 24.dp.toPx()
                          // a tab: the page rises in a little, as on the web
                          else -> translationY = rest * 10.dp.toPx()
                      }
                  }) { key(app.reload.value) {
                    when (cur) {
                        Screen.Home -> HomeScreen(app)
                        Screen.Shorts -> ShortsScreen(app)
                        Screen.Subs -> SubsScreen(app)
                        Screen.Library -> LibraryScreen(app)
                        Screen.Settings -> SettingsScreen(app)
                        Screen.Learned -> LearnedScreen(app)
                        Screen.ManageSubs -> ManageSubsScreen(app)
                        Screen.History -> HistoryScreen(app)
                        is Screen.Search -> SearchScreen(app, cur.query)
                        is Screen.Watch -> WatchScreen(app)
                        is Screen.Channel -> ChannelScreen(app, cur.id, cur.name)
                        is Screen.Playlist -> PlaylistScreen(app, cur.id, cur.title)
                        is Screen.Local -> LocalListScreen(app, cur.key)
                        Screen.Downloads -> DownloadsScreen(app)
                        is Screen.Topic -> TopicScreen(app, cur.key)
                        Screen.Music -> MusicScreen(app)
                        Screen.MusicSearch -> MusicScreen(app, searchPage = true)
                        Screen.MusicLibrary -> MusicLibraryScreen(app)
                        Screen.NowPlaying -> NowPlayingScreen(app)
                        is Screen.Album -> AlbumScreen(app, cur.id, cur.title)
                        is Screen.Artist -> ArtistScreen(app, cur.id, cur.name)
                        is Screen.SettingsPage -> SettingsPageScreen(app, cur.key)
                        Screen.Stats -> StatsScreen(app)
                        Screen.Recommended -> HomeScreen(app)
                    } }
                  }
                }
                // the plain one: inside a Box that sits in a Column, the Column version would be picked
                androidx.compose.animation.AnimatedVisibility(
                    floating && app.playback.video != null && cur !is Screen.Watch && cur !is Screen.Shorts && cur !is Screen.NowPlaying,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).offset { IntOffset(floatAt.x.roundToInt(), floatAt.y.roundToInt()) },
                    enter = fadeIn(tween(Motion.MEDIUM)) + scaleIn(tween(Motion.MEDIUM, easing = Motion.emphasizedIn), initialScale = 0.9f),
                    exit = fadeOut(tween(Motion.SHORT)) + scaleOut(tween(Motion.SHORT), targetScale = 0.9f),
                ) { FloatingPlayer(app, moveFloat) }
              }
            }
        }
    }
    if (sheet && cur !is Screen.Shorts) WatchSheet(app, expanded = now is Screen.Watch, barPx = barPx)
    }
}

/** whether this tab is the open one: Home also for the pages of the top tabs that sit under it (Music, Live; Subscriptions on phones) */
private fun Screen.lit(root: Screen?): Boolean = when {
    root == null -> false
    this == Screen.Home -> root == Screen.Home || (root is Screen.Topic && root.key in TOP_TOPICS)
    else -> root == this
}

/**
 * The tabs that open up from a tab of the phone's bottom bar, as in Toss: tapping Music turns the bar
 * into a back button and Music's own pages (home, search, library), and the back button brings the tabs back.
 */
@Composable
private fun subTabs(app: AppState, root: Screen?): List<Tab>? = when (root) {
    Screen.Music -> listOf(
        Tab(Screen.Music, tr("Home"), Sym.Home.fill, Sym.Home.outline),
        Tab(Screen.MusicSearch, tr("Search"), Sym.Search.fill, Sym.Search.outline),
        Tab(Screen.MusicLibrary, tr("Library"), Sym.QueueMusic.fill, Sym.QueueMusic.outline),
    )
    else -> null
}

/**
 * The phone's bottom bar as a floating piece of glass (Apple's Liquid Glass): a rounded pill with light
 * along its top edge and a bright rim, and the open tab in a drop of glass that flows to the next one,
 * stretching as it goes. A tab with pages of its own (Music) opens up into them, see [subTabs].
 */
@Composable
private fun PhoneBar(app: AppState, root: Screen?) {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < 0.5f
    val pill = RoundedCornerShape(50)
    val sub = subTabs(app, root)
    // the page of the opened-up tab that is in front (the tab itself when nothing is on top of it)
    val top = app.stack.lastOrNull { s -> sub?.any { it.screen == s } == true } ?: root
    val main = tabs(app, phone = true)
    val firstTab = main.first().screen
    Column(Modifier.fillMaxWidth().background(c.background).windowInsetsPadding(NavigationBarDefaults.windowInsets)) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp).height(64.dp)
                .shadow(18.dp, pill, ambientColor = Color.Black.copy(alpha = 0.5f), spotColor = Color.Black.copy(alpha = 0.5f))
                .clip(pill)
                .background(if (dark) c.surfaceContainerHigh.copy(alpha = 0.92f) else Color.White.copy(alpha = 0.92f))
                // the glass: a sheen over the top half and a rim that is bright above and fades below
                .background(Brush.verticalGradient(0f to Color.White.copy(alpha = if (dark) 0.10f else 0.6f), 0.5f to Color.Transparent))
                .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) 0.32f else 0.9f), Color.White.copy(alpha = if (dark) 0.05f else 0.3f))), pill),
        ) {
            // opening up slides the pages in from the right over the tabs; the back button slides them out again
            androidx.compose.animation.AnimatedContent(
                targetState = sub != null,
                transitionSpec = {
                    val dir = if (targetState) 1 else -1
                    (androidx.compose.animation.slideInHorizontally(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { it * dir / 3 } + fadeIn(tween(Motion.MEDIUM)))
                        .togetherWith(androidx.compose.animation.slideOutHorizontally(tween(Motion.SHORT, easing = Motion.emphasizedOut)) { -it * dir / 3 } + fadeOut(tween(Motion.SHORT)))
                },
                modifier = Modifier.fillMaxSize(),
                label = "bar",
            ) { open ->
                if (open && sub != null) {
                    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                    GlassTabs(sub, sub.indexOfFirst { it.screen == top }, lead = {
                        // the round back button at the left end, a smaller drop of glass (Toss's)
                        Box(
                            Modifier.padding(start = 8.dp, end = 2.dp).size(46.dp).clip(CircleShape)
                                .background(c.onSurface.copy(alpha = if (dark) 0.1f else 0.06f))
                                .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) 0.28f else 0.9f), Color.Transparent)), CircleShape)
                                .clickable(role = Role.Button, onClickLabel = tr("Back")) {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                                    app.go(firstTab)
                                },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Sym.ArrowBack.outline, tr("Back"), Modifier.size(22.dp), tint = c.onSurface) }
                    }) { t -> app.goUnder(root!!, t.screen) }
                } else {
                    GlassTabs(main, main.indexOfFirst { it.screen.lit(root) || (it.screen == Screen.Home && root == Screen.Subs) }) { t -> app.go(t.screen) }
                }
            }
        }
    }
}

/**
 * A row of tabs with the open one in a drop of glass. The drop flows to the tab picked: it springs
 * across and stretches with its speed, then settles round (a liquid more than a sliding box).
 */
@Composable
private fun GlassTabs(tabs: List<Tab>, sel: Int, lead: (@Composable () -> Unit)? = null, onPick: (Tab) -> Unit) {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < 0.5f
    val d = LocalDensity.current
    // where each tab sits in the row: its left edge and width
    val spots = remember(tabs.size) { androidx.compose.runtime.mutableStateMapOf<Int, Pair<Float, Float>>() }
    val x = remember { Animatable(0f) }
    val w = remember { Animatable(0f) }
    var placed by remember { mutableStateOf(false) }
    val target = spots[sel]
    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        if (!placed) { x.snapTo(t.first); w.snapTo(t.second); placed = true; return@LaunchedEffect }
        launch { x.animateTo(t.first, spring(dampingRatio = 0.68f, stiffness = 320f)) }
        launch { w.animateTo(t.second, spring(dampingRatio = 0.6f, stiffness = 260f)) }
    }
    val fill = if (dark) Color.White.copy(alpha = 0.13f) else Color.Black.copy(alpha = 0.07f)
    val rimTop = Color.White.copy(alpha = if (dark) 0.42f else 0.95f)
    val rimLow = Color.White.copy(alpha = if (dark) 0.06f else 0.35f)
    Box(Modifier.fillMaxSize().padding(horizontal = 5.dp)) {
        Spacer(Modifier.matchParentSize().drawBehind {
            if (sel < 0 || !placed) return@drawBehind
            // moving fast, the drop draws out long and a little thin, as a drop of water does
            val stretch = (kotlin.math.abs(x.velocity) * 0.035f).coerceAtMost(28.dp.toPx())
            val inset = 3.dp.toPx()
            val h = size.height - 2 * 5.dp.toPx() - stretch * 0.15f
            val left = x.value + inset - stretch / 2
            val width = w.value - 2 * inset + stretch
            val topY = (size.height - h) / 2
            val r = androidx.compose.ui.geometry.CornerRadius(h / 2)
            drawRoundRect(fill, Offset(left, topY), androidx.compose.ui.geometry.Size(width, h), r)
            // the light on the drop: brighter above, as on the bar
            drawRoundRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) 0.12f else 0.5f), Color.Transparent), startY = topY, endY = topY + h * 0.6f),
                Offset(left, topY), androidx.compose.ui.geometry.Size(width, h), r)
            drawRoundRect(Brush.verticalGradient(listOf(rimTop, rimLow), startY = topY, endY = topY + h), Offset(left, topY),
                androidx.compose.ui.geometry.Size(width, h), r, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
        })
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            lead?.invoke()
            tabs.forEachIndexed { i, t ->
                BarTab(t, i == sel, Modifier.onPlaced { spots[i] = it.positionInParent().x to it.size.width.toFloat() }) { onPick(t) }
            }
        }
    }
}

/**
 * One tab of the phone's bar. Pressed as in YouTube's app: a grey circle swells behind the icon, which
 * dips and springs back when let go; the open one is drawn bold over the drop of glass ([GlassTabs]).
 */
@Composable
private fun androidx.compose.foundation.layout.RowScope.BarTab(t: Tab, sel: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val dip by animateFloatAsState(if (pressed) 0.86f else 1f,
        if (pressed) tween(Motion.SHORT) else spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow))
    val shade by animateFloatAsState(if (pressed) 0.10f else 0f, tween(if (pressed) 90 else Motion.LONG))
    val ink = c.onSurface
    Column(
        Modifier.weight(1f).fillMaxHeight().then(modifier)
            .selectable(sel, interactionSource = touch, indication = null, role = Role.Tab, onClick = {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick); onClick()
            }),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(width = 52.dp, height = 28.dp).drawBehind {
                if (shade > 0f) drawRoundRect(ink.copy(alpha = shade), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (sel) t.on else t.off, null, Modifier.size(24.dp).graphicsLayer { scaleX = dip; scaleY = dip },
                tint = if (sel) c.onSurface else c.onSurfaceVariant)
        }
        Text(t.label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (sel) c.onSurface else c.onSurfaceVariant,
            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, modifier = Modifier.padding(top = 2.dp, start = 2.dp, end = 2.dp))
    }
}


/** A quieter item at the bottom of the side menu (Resume, Settings): a smaller icon and label */
@Composable
private fun SmallRailItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(72.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
    }
}

/** Full screen; on a wide screen the comments can open beside the video (the button at the top right). */
@Composable
private fun FullscreenWatch(app: AppState) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val token = app.playback.details?.commentsToken?.takeIf { !app.store.settings.value.hideComments }
        val canSide = maxWidth > 600.dp && token != null
        val panel = minOf(400.dp, maxWidth * 0.35f)
        CompositionLocalProvider(LocalSideComments provides canSide) {
            Row(Modifier.fillMaxSize()) {
                VideoArea(app, Modifier.weight(1f).fillMaxHeight(), fullscreen = true)
                if (canSide && app.fsComments) {
                    Surface(Modifier.width(panel).fillMaxHeight(), color = MaterialTheme.colorScheme.background) {
                        CommentsPanel(app, token!!) { app.fsComments = false }
                    }
                }
            }
        }
    }
}

/** true when full screen can show the comments beside the video (a wide screen, a video with comments) */
val LocalSideComments = compositionLocalOf { false }

/** The TubeHaus mark (web/y/icon.svg): a teal house with an arched door and a play triangle in it */
@Composable
fun HouseMark(modifier: Modifier = Modifier) {
    val house = remember { PathParser().parsePathString("M72 244 256 82l184 162h-42v184H114V244z").toPath() }
    val door = remember { PathParser().parsePathString("M204 428V312a52 52 0 0 1 104 0v116z").toPath() }
    val play = remember { PathParser().parsePathString("m226 286 58 26-58 26z").toPath() }
    Canvas(modifier) {
        // the house spans x 72..440, y 82..428 of the 512 grid
        val s = minOf(size.width / 368f, size.height / 346f)
        withTransform({
            translate((size.width - 368f * s) / 2f, (size.height - 346f * s) / 2f)
            scale(s, s, pivot = Offset.Zero)
            translate(-72f, -82f)
        }) {
            drawPath(house, Color(0xFF2DD4BF))
            drawPath(door, Color(0xFF14283F))
            drawPath(play, Color.White)
        }
    }
}

@Composable
fun Logo(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        HouseMark(Modifier.size(width = 26.dp, height = 22.dp))
        Spacer(Modifier.width(6.dp))
        Text("TubeHaus", fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, letterSpacing = (-0.6).sp)
    }
}

@Composable
// page, depth: the page shown and how deep it is, without the watch sheet over it (so the bar under
// the sheet is already what it will be when the video folds away)
private fun TopBar(app: AppState, onMenu: (() -> Unit)? = null, page: Screen = app.current, depth: Int = app.stack.size) {
    Column {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onMenu != null) IconButton(onClick = onMenu) { Icon(Sym.Menu.fill, tr("Menu")) }
            if (depth > 1) {
                IconButton(onClick = { app.back() }) { Icon(Sym.ArrowBack.fill, tr("Back")) }
            }
            if (!app.store.settings.value.hideLogo) Logo(Modifier.clickable { app.go(Screen.Home) })
            // a computer: a search box in the middle of the bar, as on YouTube's website (a click opens search)
            if (!LocalCompact.current && !app.platform.touch && !app.platform.tv) {
                val c = MaterialTheme.colorScheme
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Row(
                        Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 24.dp).height(40.dp)
                            .clip(RoundedCornerShape(20.dp)).border(1.dp, c.outlineVariant, RoundedCornerShape(20.dp))
                            .clickable { app.go(Screen.Search()) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(tr("Search"), Modifier.weight(1f).padding(start = 18.dp), color = c.onSurfaceVariant, maxLines = 1)
                        Box(Modifier.fillMaxHeight().width(64.dp).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                            Icon(Sym.Search.outline, tr("Search"), Modifier.size(22.dp))
                        }
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { app.go(Screen.Search()) }) { Icon(Sym.Search.outline, tr("Search")) }
            }
            if (LocalCompact.current || (onMenu != null && app.store.settings.value.railCollapsed)) IconButton(onClick = { app.go(Screen.Settings) }) { Icon(Sym.Settings.outline, tr("Settings")) }
        }
        // every device: Home, Subscriptions, Music, Live and More under the logo, on those pages themselves
        if (depth == 1 && page.underHome()) TopTabs(app)
    }
}

/** A newer version is out: get it now, later, or never for this one. */
@Composable
private fun UpdateDialog(app: AppState, r: app.tubehaus.engine.Remote.Release) {
    // the download in the app (Android): null before it starts, then 0..1
    var got by remember { mutableStateOf<Float?>(null) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (got == null) app.update = null },
        title = { Text(tr("TubeHaus {v} is out").replace("{v}", r.version)) },
        text = {
            Column {
                Text(tr("You have {v}.").replace("{v}", VERSION) + " " + tr(r.download?.let { "Download it and install it over this one; your library stays." } ?: "Pick the file for your system on the release page."))
                if (r.notes.isNotEmpty()) {
                    Text(tr("What's new"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                    // focusable: a TV remote can reach the notes and scroll them
                    Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()).focusable()) { NoteLines(r.notes) }
                }
                got?.let { p ->
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
                    Text(if (p >= 1f) tr("Opening the installer...") else "${(p * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                }
                if (failed) Text(tr("The download failed. Opening the release page instead."), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = got == null, onClick = {
                val url = r.download
                val inApp = url != null && app.platform.installUpdate(url, { got = it }) { ok ->
                    if (ok) app.update = null else { failed = true; app.platform.openExternal(r.page); app.update = null }
                }
                if (inApp) got = 0f else { app.platform.openExternal(url ?: r.page); app.update = null }
            }) { Text(tr(if (r.download != null && (app.platform.name == "android" || r.download.endsWith(".msi"))) "Update now" else "Download")) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { app.store.settings.update { it.copy(skipVersion = r.version) }; app.update = null }) { Text(tr("Skip this version")) }
                TextButton(onClick = { app.update = null }) { Text(tr("Later")) }
            }
        },
    )
}

/** The bar above the tabs while a video plays and you look at something else. */
/** The desktop's mini player: the playing video, small, over the page; a click goes back to it. */
@Composable
private fun FloatingPlayer(app: AppState, move: (Offset, IntSize) -> Unit) {
    val v = app.playback.video ?: return
    val st by app.player.state.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    Surface(
        // drag it anywhere by the picture or the title; a click (no drag) still opens the video
        Modifier.width(360.dp).onSizeChanged { size = it }
            .pointerInput(Unit) { detectDragGestures { change, d -> change.consume(); move(d, size) } },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 8.dp,
    ) {
        Column {
            val song = app.playback.song
            val open = { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black).clickable { open() }) {
                if (song != null && !app.playback.withVideo) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SongCover(song, Modifier.fillMaxHeight(), round = 0)
                }
                else if (st.videoId == v.id) app.player.View(Modifier.fillMaxSize())
                else if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.fillMaxSize())
                if (st.durationMs > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                    Box(Modifier.fillMaxWidth((st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)).height(3.dp).background(Red))
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp).clickable { open() }) {
                    Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                if (song != null) IconButton(onClick = { app.playback.previous() }) { Icon(Sym.SkipPrevious.fill, tr("Previous")) }
                IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                    Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
                }
                if (song != null) IconButton(onClick = { app.playback.skipNext() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
                IconButton(onClick = { app.playback.close() }) { Icon(Sym.Close.fill, tr("Close")) }
            }
        }
    }
}

/** Settings → Wellbeing: time for a break, or today's amount reached */
@Composable
private fun ReminderDialog(app: AppState, msg: String) {
    AlertDialog(
        onDismissRequest = { app.reminder = null },
        icon = { Icon(Sym.Wellbeing.outline, null) },
        title = { Text(tr("Wellbeing")) },
        text = { Text(msg) },
        confirmButton = { TextButton(onClick = { app.reminder = null }) { Text(tr("OK")) } },
        dismissButton = { TextButton(onClick = { app.reminder = null; app.go(Screen.Stats) }) { Text(tr("Watch time")) } },
    )
}

@Composable
private fun MiniPlayer(app: AppState) {
    val v = app.playback.video ?: return
    val song = app.playback.song
    val st by app.player.state.collectAsState()
    val tone = rememberCoverTone(song)
    // as YouTube's: swipe it up to open the video, sideways to close it (a song: to the next or the last
    // one); it follows the finger and fades as it goes, and let go early it slides back
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val slide = remember(v.id) { Animatable(0f) }
    var wide by remember { mutableStateOf(1f) }
    Column(Modifier.fillMaxWidth().onSizeChanged { wide = it.width.toFloat().coerceAtLeast(1f) }
        .graphicsLayer { translationX = slide.value; alpha = 1f - (kotlin.math.abs(slide.value) / wide).coerceIn(0f, 1f) * 0.9f }
        .pointerInput(v.id) {
            var up = 0f
            detectDragGestures(
                onDragStart = { up = 0f },
                onDrag = { change, d ->
                    change.consume()
                    up += d.y
                    scope.launch { slide.snapTo(slide.value + d.x) }
                },
                onDragCancel = { scope.launch { slide.animateTo(0f, tween(Motion.SHORT)) } },
                onDragEnd = {
                    scope.launch {
                        when {
                            kotlin.math.abs(slide.value) > wide * 0.35f -> {
                                val dir = if (slide.value > 0) 1f else -1f
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
                                slide.animateTo(dir * wide, tween(Motion.SHORT, easing = Motion.emphasizedOut))
                                // a song: sideways is the next or the last one, as in YouTube Music
                                if (app.playback.song != null) {
                                    if (dir < 0) app.playback.skipNext() else app.playback.previous()
                                    slide.snapTo(-dir * wide * 0.5f)
                                    slide.animateTo(0f, androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 420f))
                                } else app.playback.close()
                            }
                            up < -40.dp.toPx() && kotlin.math.abs(slide.value) < 48.dp.toPx() -> {
                                slide.snapTo(0f)
                                if (app.playback.song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id))
                            }
                            else -> slide.animateTo(0f, androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 600f))
                        }
                    }
                },
            )
        }
        // a card floating over the tabs, as the video's mini player; a song's in its cover's colour
        .padding(start = 8.dp, end = 8.dp, bottom = 6.dp)
        .shadow(6.dp, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp))
        .background(if (song != null) tone else MaterialTheme.colorScheme.surfaceContainerHigh)) {
      CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides (if (song != null) Color.White else androidx.compose.material3.LocalContentColor.current)) {
        Row(
            Modifier.fillMaxWidth().tvClickable(RoundedCornerShape(0.dp)) { if (song != null) app.go(Screen.NowPlaying) else app.go(Screen.Watch(v.id)) }.padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (song != null) SongCover(song, Modifier.padding(8.dp).size(44.dp).clip(RoundedCornerShape(8.dp)))
            else if (!app.store.settings.value.hideThumbs) Img(v.thumb, Modifier.width(100.dp).aspectRatio(16f / 9f))
            else Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (song != null) MiniLyricLine(app, song, v.author, color = Color.White.copy(alpha = 0.72f))
                else Text(v.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (song != null) {
                val liked = app.store.lib.state.collectAsState().value.likes.any { it.id == song.id }
                IconButton(onClick = { toggleSongLike(app, song) }) {
                    Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else Color.White)
                }
            }
            IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
            }
            if (song == null) IconButton(onClick = { app.playback.close() }) { Icon(Sym.Close.fill, tr("Close")) }
        }
        // a song: a thin white line along the bottom inside the card; a video: the red one across it
        if (st.durationMs > 0) {
            val at = (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)
            if (song != null) Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 3.dp).fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp)).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxWidth(at).height(2.dp).background(Color.White))
            } else Box(Modifier.fillMaxWidth().height(2.dp).background(MaterialTheme.colorScheme.outline)) {
                Box(Modifier.fillMaxWidth(at).height(2.dp).background(Red))
            }
        }
      }
    }
}
