package app.tubehaus.ios

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.window.ComposeUIViewController
import app.tubehaus.data.Store
import app.tubehaus.engine.Engine
import app.tubehaus.patch.TubePatch
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.Screen
import kotlinx.coroutines.launch
import app.tubehaus.ui.App
import app.tubehaus.ui.AppState
import app.tubehaus.ui.playerKey
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillTerminateNotification
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification
import platform.UIKit.UIViewController

/**
 * The app, for the Swift side (ios/app/App.swift): one Compose screen in a view controller.
 * [hideBars] is called with true in full screen, when the status bar and the home indicator should go.
 */
fun MainViewController(hideBars: (Boolean) -> Unit): UIViewController {
    val platform = IosPlatform()
    platform.hideBars = hideBars
    // what ended the app last time, for the "Copy report" dialog (read by AppState)
    CrashLog.start(platform.dataDir)
    val state = AppState(platform, Store(platform.dataDir))
    app = state
    shared?.let { shared = null; openShared(it) }
    pendingQuick?.let { pendingQuick = null; Handoff.quick(state, it) }
    pendingHandoff?.let { pendingHandoff = null; it(state) }
    Handoff.start(state)
    // Control Center and the lock screen: what plays and its buttons
    MediaControls(state).start()
    (platform.player as? IosPlayer)?.keepPlaying = { state.store.settings.value.backgroundPlay }
    PhoneBits.start(state)
    val center = NSNotificationCenter.defaultCenter
    // written to disk before iOS may end the app; synced when it comes back
    center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ -> state.store.flush(); CrashLog.front(false); Handoff.update(state) }
    center.addObserverForName(UIApplicationWillTerminateNotification, null, NSOperationQueue.mainQueue) { _ -> state.store.flush(); CrashLog.ended() }
    // iOS is short of memory: the pictures kept in memory go first (they come back from the disk cache), so iOS
    // doesn't end the app for it (an iPhone has far less room than the iPad this app was first made on)
    center.addObserverForName(UIApplicationDidReceiveMemoryWarningNotification, null, NSOperationQueue.mainQueue) { _ ->
        CrashLog.memoryWarning()
        runCatching { coil3.SingletonImageLoader.get(coil3.PlatformContext.INSTANCE).memoryCache?.clear() }
    }
    state.scope.launch {
        androidx.compose.runtime.snapshotFlow { (state.current::class.simpleName ?: "") + " " + (state.playback.video?.id ?: "") }
            .collect { CrashLog.at(it) }
    }
    center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ ->
        CrashLog.front(true)
        state.sync.refreshSoon()
        state.scope.launch { Engine.update(); TubePatch.update() }
    }
    // the YouTube engine (engine.js): a note in its folder, and a newer one from GitHub if there is one
    writeFolderNote()
    TubePatch.load()
    state.scope.launch { Engine.update(); TubePatch.update() }
    // for the simulator check in CI: `-open <video id>` starts on that video
    val args = NSProcessInfo.processInfo.arguments.map { it.toString() }
    args.indexOf("-open").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { id -> state.watch(Video(id, "", "", "", 0)) }
    // `-stress`: what a person does over and over (another video, full screen on and off), for the CI's screenshots
    if ("-stress" in args) state.scope.launch {
        kotlinx.coroutines.delay(5_000)
        repeat(2) {
            for (id in listOf("jNQXAC9IVRw", "aqz-KE-bpKQ", "dQw4w9WgXcQ")) {
                state.watch(Video(id, "", "", "", 0)); kotlinx.coroutines.delay(12_000)
                state.setFull(true); kotlinx.coroutines.delay(4_000)
                state.setFull(false); kotlinx.coroutines.delay(3_000)
            }
        }
    }
    return ComposeUIViewController {
        val settings by state.store.settings.state.collectAsState()
        // outside full screen the app stays clear of the status bar and the home indicator;
        // the strip behind them takes the theme's background
        val dark = when (settings.dark) { 1 -> false; 2, 3 -> true; else -> isSystemInDarkTheme() }
        val edge = when { settings.dark == 3 -> Color.Black; dark -> Color(0xFF0F0F0F); else -> Color.White }
        // an iPad's keyboard reaches Compose only through what has the focus, and a touch focuses nothing:
        // the app holds the focus itself whenever nothing else (a search field) does
        val keys = remember { FocusRequester() }
        var focused by remember { mutableStateOf(false) }
        LaunchedEffect(focused) { if (!focused) runCatching { keys.requestFocus() } }
        Box(
            Modifier.fillMaxSize().background(edge).let { if (state.fullscreen) it else it.windowInsetsPadding(WindowInsets.safeDrawing) }
                .focusRequester(keys).onFocusChanged { focused = it.hasFocus }.focusable().onKeyEvent { keyboard(state, it) }
        ) {
            App(state)
        }
    }.also { platform.root = it }
}

/**
 * An iPad's keyboard: the player's keys (space, arrows, J/K/L, F, M) where a video is on screen, as on the
 * desktop. Only what a focused search field leaves over
 */
private fun keyboard(state: AppState, e: KeyEvent): Boolean {
    if (e.type != KeyEventType.KeyDown || e.isCtrlPressed || e.isMetaPressed || e.isAltPressed) return false
    return when {
        state.current is Screen.Shorts -> state.shortsKeys?.invoke(e.key) ?: false
        state.fullscreen || state.current is Screen.Watch -> playerKey(state, e.key, e.isShiftPressed)
        else -> false
    }
}

private var app: AppState? = null
/** a link shared before the app was there (a cold start), opened once it is */
private var shared: String? = null

/**
 * A YouTube link shared to TubeHaus (the share extension, via tubehaus://open?url=…): a video,
 * playlist or channel opens here, as on Android. Anything else is left alone.
 */
fun openShared(link: String) {
    val state = app ?: run { shared = link; return }
    state.scope.launch {
        val r = runCatching { YouTube.resolve(link) }.getOrNull() ?: return@launch
        when (r.first) {
            "video" -> state.watch(Video(r.second, ""))
            "playlist" -> state.go(Screen.Playlist(r.second))
            "channel" -> state.go(Screen.Channel(r.second))
        }
    }
}

private var pendingQuick: String? = null
private var pendingHandoff: ((AppState) -> Unit)? = null

/** for App.swift: a quick action of the home-screen icon (Search, Subscriptions, Downloads, Continue watching) */
fun quickAction(type: String) {
    val state = app ?: run { pendingQuick = type; return }
    Handoff.quick(state, type)
}

/** for App.swift: a video handed over from another iPhone, iPad or Mac (Handoff) */
fun handoff(id: String, seconds: Long, length: Long, title: String, author: String) {
    val take: (AppState) -> Unit = { Handoff.take(it, id, seconds, length, title, author) }
    val state = app ?: run { pendingHandoff = take; return }
    take(state)
}

/** for App.swift: full screen keeps the phone upright (a video that stands up) */
fun fullscreenUpright(): Boolean = uprightFull

/** what the TubeHaus folder in Files is for */
private fun writeFolderNote() {
    val path = with(okio.Path.Companion) { (Engine.folder + "/README.txt").toPath() }
    if (okio.FileSystem.SYSTEM.exists(path)) return
    val note = "TubeHaus keeps its YouTube engine here (engine.js).\n\n" +
        "The app checks GitHub every few hours and puts a newer engine.js here by itself, so a fix for YouTube\n" +
        "reaches the iPad without reinstalling the app. You can also put an engine.js here yourself: the one\n" +
        "with the higher ENGINE_VERSION (this one or the app's built-in one) is used. Delete it to go back to\n" +
        "the built-in engine.\n\n" +
        "patch.js works the same way: replacements for some of the app's own functions (TubePatch).\n"
    runCatching { okio.FileSystem.SYSTEM.write(path) { writeUtf8(note) } }
}
