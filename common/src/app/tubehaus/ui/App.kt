package app.tubehaus.ui

import androidx.compose.foundation.gestures.detectTapGestures
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.Sys
import app.tubehaus.engine.AiSlop
import kotlinx.coroutines.withContext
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.animation.core.VectorConverter
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.disk.DiskCache
import coil3.request.crossfade

/** true on a phone-sized touch screen: the bottom bar, edge-to-edge cards; false on tablets and desktops */
val LocalCompact = compositionLocalOf { true }
/** an unfolded foldable (or another small wide touch screen): wider than a phone, far smaller than an iPad (#319) */
val LocalMid = compositionLocalOf { false }

@Composable
fun App(app: AppState) {
    val settings by app.store.settings.state.collectAsState()
    val lang = settings.lang.ifEmpty { "en" }
    app.useLanguage(settings)
    Sym.apple = app.platform.name == "ios"
    LaunchedEffect(Unit) { YouTube.force = settings.playMethod }
    // Hide AI-made channels: AiSList's lists, from the kept copy, fetched again once a day
    LaunchedEffect(settings.aiSlop) {
        if (settings.aiSlop) withContext(Sys.IO) { AiSlop.ensure(app.platform.cacheDir / "aislist") }
    }
    PlayerExtrasEffects(app)
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { Sys.imageNetwork(this) }
            .diskCache { DiskCache.Builder().directory(app.platform.cacheDir / "images").maxSizeBytes(150L shl 20).build() }
            // a small TV stick: a smaller picture memory and no fades, so scrolling a row doesn't stall
            .memoryCache { coil3.memory.MemoryCache.Builder().maxSizePercent(ctx, if (app.platform.weak || app.platform.name == "ios") 0.12 else 0.25).build() }
            .crossfade(!app.platform.weak)
            .build()
    }
    key(lang, settings.tvMode) {
        TubeTheme(settings.dark, app.platform::wallpaperColors, app.platform.font, look = if (app.platform.tv) 0 else when (settings.look) { 0 -> 0; 4 -> 4; else -> 3 }, night = settings.nightTheme, corners = settings.corners) {
            val bg = MaterialTheme.colorScheme.background
            LaunchedEffect(bg) { app.platform.titleBar(bg) }
            val tv = app.platform.tv
            // every haptic in the app goes through here: off by the setting, else the platform's own motor
            val host = androidx.compose.ui.platform.LocalHapticFeedback.current
            val hapticsOn by androidx.compose.runtime.rememberUpdatedState(settings.haptics && !tv)
            // Settings → Motion, and a weak phone moves less of its own accord
            Moving.level = maxOf(settings.motion, if (app.platform.stillScreen) 2 else if (app.platform.weak) 1 else 0)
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
                // Arabic reads right to left: the whole layout mirrors, and so do the dialogs and sheets the app
                // opens over it, which are composed outside the layout below (the seek bar stays left to right, #283, #390)
                androidx.compose.ui.platform.LocalLayoutDirection provides
                    if (settings.lang == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.platform.LocalLayoutDirection.current,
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
                            LocalMid provides (app.platform.touch && !tv && maxWidth >= 600.dp && maxWidth < 900.dp && minOf(maxWidth, maxHeight) < 740.dp),
                            // on a TV "Smaller" makes everything smaller, not only the letters: some boxes draw it all too big (Discord)
                            LocalDensity provides if (tv && settings.textScale < 1f) Density(d.density * settings.textScale, d.fontScale)
                                else Density(d.density, d.fontScale * settings.textScale),
                        ) {
                            BetaGate { when {
                                settings.lang.isEmpty() -> LanguagePicker(app)
                                !settings.welcomed && app.store.lib.value.subs.isEmpty() -> Welcome(app)
                                app.pip -> Box(Modifier.fillMaxSize().background(Color.Black)) {
                                    app.player.View(Modifier.fillMaxSize())
                                }
                                // a TV: its own big-screen layout and player
                                tv -> TvApp(app)
                                settings.simple -> SimpleApp(app)
                                // a phone or computer the household shares: "Who's watching?" when it opens
                                !app.whoAsked && app.store.people.value.askOnOpen && app.store.people.value.names.size > 1 -> WhoIsWatching(app, app.store.people.value)
                                app.fullscreen && app.current is Screen.Watch -> FullscreenWatch(app)
                                else -> Shell(app)
                            } }
                            OpeningIntro(app)
                            DimVeil(app)
                        }
                    }
                    // the music queue as it was left, paused (#491), once "Who's watching?" is answered (a pick of
                    // someone else brings theirs); not over what already plays (the car started it)
                    val asking = app.store.people.value.askOnOpen && app.store.people.value.names.size > 1
                    var queueBack by remember { mutableStateOf(false) }
                    if (!app.extra && !queueBack && (app.whoAsked || !asking)) LaunchedEffect(Unit) {
                        queueBack = true
                        if (app.playback.video == null) app.playback.resumeQueue()
                    }
                    if (!app.extra) LaunchedEffect(Unit) {
                        app.fillSubInfo()
                        app.sync.refreshSoon()
                        app.whatsNewAfterUpdate()
                        app.inviteToDiscordSoon()
                        // at start, and every hour for a window left open (Android also asks each time
                        // the app comes back to the front: MainActivity.onStart)
                        while (true) { app.checkForUpdates(); kotlinx.coroutines.delay(3_600_000) }
                    }
                    LaunchedEffect(settings.hideBars) { app.platform.setImmersive(settings.hideBars) }
                    LaunchedEffect(settings.longBuffer, settings.bufferMb) { app.player.setReadAhead(settings.longBuffer); app.player.setBufferMb(settings.bufferMb) }
                    LaunchedEffect(settings.noQuic) { app.player.setQuic(!settings.noQuic) }
                    LaunchedEffect(settings.captionSize, settings.captionBg, settings.captionPos) {
                        app.player.setCaptionStyle(settings.captionSize, settings.captionBg, settings.captionPos)
                    }
                    LaunchedEffect(settings.audioDevice) { app.player.setAudioDevice(settings.audioDevice) }
                    LaunchedEffect(settings.lightPicture) { app.player.setLightPicture(settings.lightPicture) }
                    app.update?.let { UpdateDialog(app, it) }
                    if (app.chaptersOpen) ChaptersSheet(app) { app.chaptersOpen = false }
                    if (app.casting.picking) CastDialog(app)
                    app.whatsNew?.let { WhatsNewDialog(app, it) }
                    // first thing on opening (after the first-run pages), then once a month
                    var kofi by remember { mutableStateOf(kofiDue(settings)) }
                    if (kofi && app.whatsNew == null && app.update == null) KofiDialog(app) { kofi = false }
                    app.reminder?.let { ReminderDialog(app, it) }
                    app.importAsk?.let { ImportAskDialog(it) }
                    if (app.discord) DiscordDialog(app)
                    app.crash?.let { CrashDialog(app, it) }
                    if (!app.extra) SmartDownloads(app)
                    if (!app.extra) SleepWatch(app)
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
    // the screen "off" (Dim screen): any button turns it back on, and does nothing else
    if (app.playback.dim >= 1f) { app.playback.dim = 0f; return true }
    if (e.key == Key.Search) { app.go(Screen.Search()); return true }
    val shorts = app.shortsKeys
    if (app.current is Screen.Shorts && shorts != null) return when (e.key) {
        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> playerKey(app, Key.Spacebar)
        else -> shorts(e.key)
    }
    return false
}

/** [short]: the name under its icon in the side menu, where a long one doesn't fit */
internal data class Tab(val screen: Screen, val label: String, val on: ImageVector, val off: ImageVector, val short: String = label)

/** the pages that can be added to the side menu (the computer: Settings → Display) */
internal val RAIL_EXTRAS = listOf("wl", "history", "likes", "downloads", "channels", "stats")

internal fun railExtra(key: String): Tab? = when (key) {
    "wl" -> Tab(Screen.Local("wl"), tr("Watch later"), Sym.WatchLater.fill, Sym.WatchLater.outline)
    "history" -> Tab(Screen.History, tr("History"), Sym.History.fill, Sym.History.outline)
    "likes" -> Tab(Screen.Local("likes"), tr("Liked videos"), Sym.ThumbUp.fill, Sym.ThumbUp.outline, short = tr("Likes"))
    "downloads" -> Tab(Screen.Downloads, tr("Downloads"), Sym.DownloadDone.fill, Sym.DownloadDone.outline)
    "channels" -> Tab(Screen.ManageSubs, tr("Channels"), Sym.Person.fill, Sym.Person.outline)
    "stats" -> Tab(Screen.Stats, tr("Watch time"), Sym.BarChart.fill, Sym.BarChart.outline)
    else -> null
}

/**
 * The tabs: on a phone, as in YouTube's app now, the bottom bar is Home, Shorts and Library, and
 * Subscriptions moved to the tabs at the top (TopTabs); the side menu of tablets, desktops and TVs keeps all four.
 */
@Composable
internal fun tabs(app: AppState, phone: Boolean): List<Tab> {
    return listOfNotNull(
        if (app.store.settings.value.homeOff && !phone) null else Tab(Screen.Home, tr("Home"), Sym.Home.fill, Sym.Home.outline),
        if (app.noShorts) null else Tab(Screen.Shorts, tr("Shorts"), Sym.Bolt.fill, Sym.Bolt.outline),
        Tab(Screen.Subs, tr("Subscriptions"), Sym.Subscriptions.fill, Sym.Subscriptions.outline),
        if (app.store.settings.value.hideMusicTab) null else Tab(Screen.Music, tr("Music"), Sym.Music.fill, Sym.Music.outline),
        Tab(Screen.Library, tr("Library"), Sym.VideoLibrary.fill, Sym.VideoLibrary.outline),
    )
}

/**
 * The height the top bar that slides away with the scroll takes: [measured] less the part scrolled away ([offset], 0 or
 * below). A bar that just got shorter (its tabs gone) can still carry the old, larger offset: never below 0 (#451).
 */
internal fun slidingBarHeight(measured: Int, offset: Float): Int = (measured + offset.roundToInt()).coerceIn(0, measured)

@Composable
internal fun Shell(app: AppState) {
    val now = app.current
    val compact = LocalCompact.current
    // an unfolded foldable keeps the phone's bottom bar: a side rail takes too much of its small width (#319)
    val mid = LocalMid.current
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
    val miniFloat = app.store.settings.state.collectAsState().value.miniFloat
    val sheet = compact && app.platform.touch && !app.platform.tv && app.playback.video != null && app.playback.song == null && !miniFloat
    val shortsOver = compact && app.platform.touch && !app.platform.tv && now is Screen.Shorts && app.stack.size > 1
    val cur = if (sheet && now is Screen.Watch || shortsOver) app.stack.lastOrNull { it !is Screen.Watch && it != now } ?: Screen.Home else now
    val depth = app.stack.lastIndexOf(cur) + 1
    var barPx by remember { mutableStateOf(0) }
    // the video page keeps the top bar too (not on a TV, where the picture takes the whole screen)
    // a computer keeps it on the search page too: its search box is the one in the bar, as on YouTube's website
    // a video open on a phone: no app bar over it at all, from the first frame; the video starts at the top
    val showTop = (cur !is Screen.Watch || (!app.platform.tv && !(app.platform.touch && !app.desk))) && cur !is Screen.Shorts && (cur !is Screen.Search || app.desk) && cur !is Screen.NowPlaying
    // the desktop: while you browse, the video keeps playing in a small window at the bottom right
    // phones and tablets too, with Settings → Floating mini player (the video alone, over the page, as YouTube's)
    // music keeps its bar at the bottom: a song has no picture worth floating
    val floating = (!app.platform.touch && !app.platform.tv) || (app.platform.touch && !app.platform.tv && miniFloat && app.playback.song == null)
    // dragged with the mouse: how far from that corner it was moved, kept inside the window
    var floatAt by remember { mutableStateOf(Offset.Zero) }
    var floatArea by remember { mutableStateOf(IntSize.Zero) }
    val floatMargin = with(LocalDensity.current) { 32.dp.toPx() }
    // touch screens, as YouTube's: pushed past a side it tucks in there with a strip showing (a tap brings it
    // back); pulled down past the bottom it closes. It glides to where it ends up instead of jumping.
    var floatDocked by remember { mutableStateOf(false) }
    val floatScope = rememberQuietScope()
    val floatEdge = with(LocalDensity.current) { 16.dp.toPx() }
    val floatPeek = with(LocalDensity.current) { 36.dp.toPx() }
    val glideFloat = { to: Offset ->
        floatScope.launch {
            androidx.compose.animation.core.animate(Offset.VectorConverter, floatAt, to, animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 500f)) { v, _ -> floatAt = v }
        }
        Unit
    }
    val moveFloat = { d: Offset, card: IntSize ->
        val maxX = (floatArea.width - card.width - floatMargin).coerceAtLeast(0f)
        val maxY = (floatArea.height - card.height - floatMargin).coerceAtLeast(0f)
        if (app.platform.touch) {
            val w = card.width.toFloat()
            floatAt = Offset((floatAt.x + d.x).coerceIn(floatPeek - floatArea.width + floatEdge, w + floatEdge - floatPeek), (floatAt.y + d.y).coerceIn(-maxY, card.height.toFloat()))
        } else floatAt = Offset((floatAt.x + d.x).coerceIn(-maxX, 0f), (floatAt.y + d.y).coerceIn(-maxY, 0f))
    }
    val settleFloat = { card: IntSize ->
        val maxX = (floatArea.width - card.width - floatMargin).coerceAtLeast(0f)
        val maxY = (floatArea.height - card.height - floatMargin).coerceAtLeast(0f)
        val w = card.width.toFloat()
        val y = floatAt.y.coerceIn(-maxY, 0f)
        when {
            floatAt.y > card.height * 0.45f -> { floatDocked = false; app.playback.close(); floatAt = Offset(floatAt.x.coerceIn(-maxX, 0f), 0f) }
            floatAt.x > w * 0.3f -> { floatDocked = true; glideFloat(Offset(w + floatEdge - floatPeek, y)) }
            floatAt.x < -maxX - w * 0.3f -> { floatDocked = true; glideFloat(Offset(floatPeek - floatArea.width + floatEdge, y)) }
            else -> { floatDocked = false; glideFloat(Offset(floatAt.x.coerceIn(-maxX, 0f), y)) }
        }
    }
    val undockFloat = { card: IntSize ->
        val maxX = (floatArea.width - card.width - floatMargin).coerceAtLeast(0f)
        floatDocked = false
        glideFloat(Offset(if (floatAt.x > 0f) 0f else -maxX, floatAt.y))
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
    // the side menu down the left; the tabs under the top bar start where it ends, not over it
    // a computer: never hidden; the slim menu at least, on the video page too
    val railShown = if (deskBar) true else !compact && !mid && !(cur is Screen.Watch && app.platform.touch) && !railCollapsed
    val fold = { app.store.settings.update { it.copy(railCollapsed = true) } }
    // a computer, as YouTube's website: the guide with names beside the icons when the window has room, the slim
    // menu when it was folded (the menu button switches them); on the video page and in a narrow window the slim one, the
    // menu button opens the long one over the page
    var guideOver by remember { mutableStateOf(false) }
    LaunchedEffect(now, app.stack.size) { guideOver = false }
    var shellWidth by remember { mutableStateOf(androidx.compose.ui.unit.Dp.Infinity) }
    val guideFits = shellWidth >= GUIDE_MIN_WIDTH
    val guideShown = deskBar && railShown && !railCollapsed && guideFits && cur !is Screen.Watch
    val deskMenu = {
        if (cur is Screen.Watch || !guideFits) guideOver = !guideOver
        else app.store.settings.update { it.copy(railCollapsed = !it.railCollapsed) }
    }
    // Shorts pages up and down: that's not a list scroll, the bars stay where they are (they hid and came back with
    // each Short, resizing it as it moved)
    val navScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // the bottom bar stays put: never hidden by scrolling
                return Offset.Zero
            }
        }
    }
    // the top bar stays put while the page scrolls under it
    val topScroll = TopAppBarDefaults.pinnedScrollBehavior(canScroll = { showTop })
    LaunchedEffect(now) {
        navShown = true
        topScroll.state.heightOffset = 0f
        // Shorts has its own player; a video playing in the background stops
        if (now is Screen.Shorts) app.playback.close()
    }
    val dens = LocalDensity.current
    // iPhone and iPad: a swipe in from the left edge goes back, the page following the finger (iOS's own gesture)
    val edge = remember { Animatable(0f) }
    val edgeScope = rememberQuietScope()
    val swipeBack = app.platform.name == "ios" && app.stack.size > 1 && !app.fullscreen
    val backSwipe = Modifier.edgeSwipe({ edgeScope.launch { edge.snapTo(it) } }) { go ->
        edgeScope.launch {
            if (go) {
                edge.animateTo(1f, tween(Motion.SHORT, easing = Motion.out))
                app.back()
                edge.snapTo(0f)
            } else edge.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 500f))
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { shellWidth = with(dens) { it.width.toDp() } }) {
    Scaffold(
        topBar = { if (showTop) Box(Modifier.clipToBounds().layout { m, c ->
            val p = m.measure(c)
            topScroll.state.heightOffsetLimit = -p.height.toFloat()
            val h = slidingBarHeight(p.height, topScroll.state.heightOffset)
            layout(p.width, h) { p.place(0, h - p.height) }
        }) { TopBar(app, if (deskBar) deskMenu else if (railCollapsed) unfold else null, page = cur, depth = depth, tabs = !railShown) } },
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
                val barOn = (compact || mid) && cur !is Screen.Watch && cur !is Screen.NowPlaying
                Box(Modifier.onSizeChanged { barPx = it.height }) {
                    if (barOn) androidx.compose.animation.AnimatedVisibility(navShown || !autoHide, enter = expandVertically(), exit = shrinkVertically()) {
                        PhoneBar(app, root)
                    }
                }
                // no tab bar under it (scrolled away, or a tablet's side menu): the mini player and the page stop above
                // Android's three buttons instead of under them (a swipe bar is thin, the buttons aren't). The video
                // and Now playing pages keep clear of them by themselves
                if (!(barOn && (navShown || !autoHide)) && cur !is Screen.Watch && cur !is Screen.NowPlaying)
                    Spacer(Modifier.windowInsetsBottomHeight(androidx.compose.foundation.layout.WindowInsets.navigationBars))
            }
        },
        snackbarHost = { ToastHost(app.snackbar) },
    ) { pad ->
        // the bars' room counts as already given: a bottom search box with imePadding rises by the keyboard's height
        // minus the tab bar under it, not by the whole keyboard on top of the tab bar (an empty gap above the keyboard)
        Row(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).let { if (autoHide && cur !is Screen.Shorts) it.nestedScroll(navScroll).nestedScroll(topScroll.nestedScrollConnection) else it }) {
            // tablets: the side rail steps aside while watching, so the video gets the room
            if (guideShown) DeskGuide(app, cur, root, tabs(app, phone = false))
            else if (railShown) AnimatedVisibility(navShown || !autoHide, enter = expandHorizontally(), exit = shrinkHorizontally()) {
                NavigationRail(
                    // with pages added it can be taller than the window: it scrolls
                    Modifier.verticalScroll(rememberScrollState()),
                    containerColor = MaterialTheme.colorScheme.background,
                    header = {
                        if (deskBar && !showTop) IconButton(onClick = deskMenu) { Icon(Sym.Menu.fill, tr("Menu")) }
                        else if (!(deskBar && showTop)) IconButton(onClick = { app.store.settings.update { it.copy(railCollapsed = true) } }) {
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
                    // below a line, smaller: the pages added in the settings, back to the last video, and the settings
                    HorizontalDivider(Modifier.width(40.dp).padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outline)
                    val extras = app.store.settings.state.collectAsState().value.railExtra
                    for (t in RAIL_EXTRAS.filter { it in extras }.mapNotNull { railExtra(it) }) {
                        SmallRailItem(if (cur == t.screen) t.on else t.off, t.short, cur == t.screen) { app.go(t.screen) }
                    }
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
              // the side menu's pages: their tabs at the top of the page, beside the menu, not across the top bar
              // (where the menu's column had an empty strip beside them)
              if (railShown && showTop && cur.underHome() && cur != Screen.Subs && depth == 1) TopTabs(app, rail = true)
              // with no top bar on the watch page (a TV): the folded menu's button sits in a slim row above the video
              if (railCollapsed && cur is Screen.Watch && !app.platform.touch && !showTop) {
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
                  val shown = remember { Animatable(if (cur is Screen.Watch || cur is Screen.Shorts || !Moving.any) 1f else 0f) }
                  // a spring, not a timed curve: it settles softly, and a quick tap after tap never jumps
                  LaunchedEffect(Unit) { shown.animateTo(1f, spring(dampingRatio = 0.9f, stiffness = if (move == 0) 380f else 520f)) }
                  Box(Modifier.fillMaxSize().then(if (swipeBack && !shortsOver) backSwipe else Modifier).graphicsLayer {
                      translationX = if (shortsOver) 0f else edge.value * size.width
                      // Android's predictive back: the page draws in a little and leans away from the edge being swiped
                      val peek = if (app.stack.size > 1) app.backPeek else 0f
                      if (peek > 0f) {
                          val k = 1f - 0.1f * peek
                          scaleX = k; scaleY = k
                          translationX += (if (app.backFromRight) -1f else 1f) * 20.dp.toPx() * peek
                          shape = Round(28.dp * peek); clip = true
                      }
                      val rest = 1f - shown.value
                      alpha = shown.value
                      when (move) {
                          // the music player rises from the mini player, as a sheet
                          1 -> if (cur is Screen.NowPlaying) translationY = rest * 72.dp.toPx() else { translationX += rest * 56.dp.toPx(); scaleX *= 1f - rest * 0.02f; scaleY *= 1f - rest * 0.02f }
                          -1 -> { translationX += -rest * 32.dp.toPx(); scaleX *= 1f - rest * 0.02f; scaleY *= 1f - rest * 0.02f }
                          // a tab: the page rises in a little and settles from a touch smaller
                          else -> { translationY = rest * 14.dp.toPx(); scaleX *= 1f - rest * 0.03f; scaleY *= 1f - rest * 0.03f }
                      }
                  }) { key(app.reload.value) {
                    when (cur) {
                        Screen.Home -> HomeScreen(app)
                        Screen.Shorts -> ShortsScreen(app)
                        Screen.Subs -> SubsScreen(app)
                        Screen.Library -> LibraryScreen(app)
                        Screen.Settings -> SettingsScreen(app)
                        Screen.Learned -> LearnedScreen(app)
                        Screen.Interests -> TopicPicker(app, editing = true) { app.rec.clearCache(); app.back() }
                        is Screen.Feed -> FeedScreen(app, cur.name)
                        Screen.ManageSubs -> ManageSubsScreen(app)
                        Screen.History -> HistoryScreen(app)
                        Screen.Playlists -> PlaylistsScreen(app)
                        is Screen.Search -> SearchScreen(app, cur.query)
                        is Screen.Watch -> WatchScreen(app)
                        is Screen.Channel -> ChannelScreen(app, cur.id, cur.name)
                        is Screen.Playlist -> PlaylistScreen(app, cur.id, cur.title, cur.seed)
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
                        Screen.Notifications -> NotificationsScreen(app)
                        Screen.Perks -> PerksScreen(app)
                    } }
                  }
                }
                // the plain one: inside a Box that sits in a Column, the Column version would be picked
                androidx.compose.animation.AnimatedVisibility(
                    floating && app.playback.video != null && cur !is Screen.Watch && cur !is Screen.Shorts && cur !is Screen.NowPlaying,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).offset { IntOffset(floatAt.x.roundToInt(), floatAt.y.roundToInt()) },
                    enter = fadeIn(tween(Motion.MEDIUM)) + scaleIn(tween(Motion.MEDIUM, easing = Motion.emphasizedIn), initialScale = 0.9f),
                    exit = fadeOut(tween(Motion.SHORT)) + scaleOut(tween(Motion.SHORT), targetScale = 0.9f),
                ) { FloatingPlayer(app, moveFloat, if (app.platform.touch) settleFloat else null, floatDocked, undockFloat) }
              }
            }
        }
    }
    if (sheet && cur !is Screen.Shorts) WatchSheet(app, expanded = now is Screen.Watch, barPx = barPx)
    if (shortsOver) Box(Modifier.fillMaxSize().padding(bottom = with(dens) { barPx.toDp() })
        .then(if (swipeBack) backSwipe else Modifier).graphicsLayer { translationX = edge.value * size.width }) { ShortsScreen(app) }
    if (guideOver && deskBar) GuideOverlay(app, cur, root, tabs(app, phone = false)) { guideOver = false }
    }
}

internal fun Modifier.edgeSwipe(move: (Float) -> Unit, end: (go: Boolean) -> Unit) = pointerInput(Unit) {
    val edgeW = 22.dp.toPx()
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.isConsumed || down.position.x > edgeW) return@awaitEachGesture
        var x = 0f
        var y = 0f
        var mine = false
        val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
        while (true) {
            val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!ch.pressed) break
            x = (x + ch.position.x - ch.previousPosition.x).coerceAtLeast(0f)
            y += ch.position.y - ch.previousPosition.y
            vt.addPosition(ch.uptimeMillis, ch.position)
            if (!mine) {
                if (ch.isConsumed || kotlin.math.abs(y) > maxOf(x, slop)) return@awaitEachGesture
                if (x <= slop) continue
                mine = true
            }
            ch.consume()
            move(x / size.width)
        }
        if (mine) end(x > size.width / 3f || vt.calculateVelocity().x > 900f)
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
        Tab(Screen.Music, tr("Music home"), Sym.Home.fill, Sym.Home.outline),
        Tab(Screen.MusicSearch, tr("Search"), Sym.Search.fill, Sym.Search.outline),
        Tab(Screen.MusicLibrary, tr("Library"), Sym.QueueMusic.fill, Sym.QueueMusic.outline),
    )
    else -> null
}

/**
 * The phone's bottom bar as the web app 1.0 draws it: no line on top, the icons and small labels close
 * together, the open one filled in a soft teal pill that pops in. Subscriptions lights Home, as it is one
 * of Home's top tabs here. A tab with pages of its own (Music) opens up into them, see [subTabs].
 */
/** the phone's floating tab bar: its distance from the screen's sides and its roundness (the mini player keeps the same sides) */
internal val BAR_SIDE = 12.dp
internal val BAR_R = 31.dp

@Composable
private fun PhoneBar(app: AppState, root: Screen?) {
    val c = MaterialTheme.colorScheme
    val sub = subTabs(app, root)
    // the page of the opened-up tab that is in front (the tab itself when nothing is on top of it)
    val top = app.stack.lastOrNull { s -> sub?.any { it.screen == s } == true } ?: root
    // a capsule floating over the bottom edge (Android and iPhone alike), a shade lighter than the page with a
    // hairline round it; the mini player above it has the same sides and colour, so the two read as one
    val apple = app.platform.name == "ios"
    val shape = Round(BAR_R)
    // Material's own bar: flat, full width, on the bottom edge, the open tab in a coloured pill
    val barSet = app.store.settings.state.collectAsState().value
    val m3 = !apple && barSet.phoneBar == "m3"
    // YouTube's own bar: flat on the page's colour, a hairline above, no pill (Settings → Tab bar, or the YouTube design)
    val yt = barSet.phoneBar == "yt" || (barSet.phoneBar == "" && LocalLook.current == 4)
    Column(if (yt) Modifier.fillMaxWidth().background(c.background).drawBehind {
            drawLine(c.outlineVariant.copy(alpha = 0.5f), Offset(0f, 0f), Offset(size.width, 0f), 1f)
        }.windowInsetsPadding(NavigationBarDefaults.windowInsets)
        else if (m3) Modifier.fillMaxWidth().background(c.surfaceContainer).windowInsetsPadding(NavigationBarDefaults.windowInsets)
        else Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets).padding(start = BAR_SIDE, end = BAR_SIDE, top = 4.dp, bottom = 8.dp)) {
        CompositionLocalProvider(LocalM3Bar provides m3, LocalYtBar provides yt) {
        Box(
            if (yt) Modifier.fillMaxWidth().height(54.dp)
            else if (m3) Modifier.fillMaxWidth().height(80.dp).padding(horizontal = 4.dp)
            else Modifier.fillMaxWidth().height(if (apple) 58.dp else 62.dp)
                .shadow(10.dp, shape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f))
                .clip(shape).background(c.surfaceContainerHigh.copy(alpha = 0.97f))
                .border(0.5.dp, c.outlineVariant.copy(alpha = 0.45f), shape)
                .padding(horizontal = 4.dp),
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
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    if (open && sub != null) {
                        val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                        val firstTab = tabs(app, phone = true).first().screen
                        // the round back button at the left end, as Toss's
                        Box(
                            Modifier.padding(start = 8.dp, end = 4.dp).size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                .background(c.onSurface.copy(alpha = 0.08f))
                                .clickable(role = Role.Button, onClickLabel = tr("Back")) {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                                    app.go(firstTab)
                                },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Sym.ArrowBack.outline, tr("Back"), Modifier.size(22.dp), tint = c.onSurface) }
                        for (t in sub) BarTab(t, sel = t.screen == top) { app.goUnder(root!!, t.screen) }
                    } else {
                        for (t in tabs(app, phone = true)) {
                            val sel = t.screen.lit(root)
                            BarTab(t, sel) { app.go(t.screen) }
                        }
                    }
                }
            }
        }
        }
    }
}

/** the phone's bar is Material's flat one (Settings → Tab bar) */
private val LocalM3Bar = androidx.compose.runtime.staticCompositionLocalOf { false }
/** the phone's bar is YouTube's flat one */
private val LocalYtBar = androidx.compose.runtime.staticCompositionLocalOf { false }

/**
 * One tab of the phone's bar. Pressed as in YouTube's app: a grey circle swells behind the icon, which
 * dips and springs back when let go; the open one sits in a soft teal pill that grows in with a little
 * spring (the web's navPop).
 */
@Composable
private fun androidx.compose.foundation.layout.RowScope.BarTab(t: Tab, sel: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val dip by animateFloatAsState(if (pressed) 0.86f else 1f,
        if (pressed) tween(Motion.SHORT) else spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow))
    val shade by animateFloatAsState(if (pressed) 0.12f else 0f, tween(if (pressed) 90 else Motion.LONG))
    val ink = c.onSurface
    val apple = LocalPlatform.current.name == "ios"
    val pill by animateFloatAsState(if (sel) 1f else 0f,
        if (sel) spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow) else tween(Motion.SHORT))
    val m3 = LocalM3Bar.current
    val yt = LocalYtBar.current
    val pillInk = if (m3) c.secondaryContainer else c.primaryContainer
    Column(
        Modifier.weight(1f).fillMaxHeight()
            .selectable(sel, interactionSource = touch, indication = null, role = Role.Tab, onClick = {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick); onClick()
            }),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        // the open tab sits in a plain grey pill that grows in; pressing one shades it the same way
        Box(
            Modifier.size(width = if (m3) 64.dp else 56.dp, height = 32.dp.takeIf { m3 } ?: 30.dp).drawBehind {
                // YouTube's: no pill for the open tab, only the filled icon and the press shade
                val a = if (yt) shade else maxOf(pill.coerceIn(0f, 1f), shade)
                if (a > 0.005f) {
                    val p = pill.coerceIn(0f, 1.1f)
                    val w = size.width * (if (shade > pill) 1f else 0.7f + 0.3f * p)
                    drawRoundRect((if (pill < 0.05f) ink else pillInk).copy(alpha = a.coerceAtMost(1f)), topLeft = Offset((size.width - w) / 2, 0f),
                        size = androidx.compose.ui.geometry.Size(w, size.height), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            // the outline fills in as the tab is chosen (a quick cross-fade, the filled one growing in), not a swap
            val tint by androidx.compose.animation.animateColorAsState(if (sel) (if (m3) c.onSecondaryContainer else c.onPrimaryContainer) else c.onSurfaceVariant, tween(Motion.MEDIUM), label = "tint")
            androidx.compose.animation.AnimatedContent(sel, transitionSpec = {
                (fadeIn(tween(Motion.MEDIUM)) + scaleIn(spring(0.5f, Spring.StiffnessMedium), initialScale = if (targetState) 0.7f else 1f))
                    .togetherWith(fadeOut(tween(Motion.SHORT)))
            }, label = "tabIcon") { on ->
                Icon(if (on) t.on else t.off, null, Modifier.size(24.dp).graphicsLayer { scaleX = dip; scaleY = dip }, tint = tint)
            }
        }
        Text(t.label, fontSize = if (yt) 10.sp else if (apple) 10.sp else if (m3) 12.sp else 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (sel) c.onSurface else c.onSurfaceVariant,
            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.padding(top = if (apple) 1.dp else if (m3) 4.dp else 3.dp, start = 2.dp, end = 2.dp))
    }
}


/** A quieter item at the bottom of the side menu (Resume, Settings): a smaller icon and label */
@Composable
private fun SmallRailItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(72.dp).clip(Round(12.dp)).clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        // one line, centred under the icon (a longer name ends in …)
        Text(label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 2.dp, start = 2.dp, end = 2.dp))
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

/**
 * The player's "Dim screen": a black veil over the whole app while a video plays, the sound going on.
 * Partly dark, touches go through it to the app; fully dark ("Screen off"), it takes them all and a
 * double tap (any button on a TV) takes it away.
 */
@Composable
private fun DimVeil(app: AppState) {
    val dim = app.playback.dim
    if (dim <= 0f) return
    if (app.playback.video == null) { LaunchedEffect(Unit) { app.playback.dim = 0f }; return }
    val off = dim >= 1f
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim.coerceAtMost(1f)))
            .let { if (off) it.pointerInput(Unit) { detectTapGestures(onDoubleTap = { app.playback.dim = 0f }) } else it },
    )
}
