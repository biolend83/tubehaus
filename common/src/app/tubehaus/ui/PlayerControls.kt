package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.layout
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import kotlin.math.pow
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import androidx.compose.ui.input.pointer.isSecondaryPressed

/**
 * The video with its controls, drawn in Compose on both platforms.
 * Touch: tap to show or hide, double-tap a side to jump 10 seconds, big centre buttons, a sheet for settings.
 * Mouse: the controls appear while the pointer moves, click plays or pauses, double-click is full screen,
 * and the bottom bar has volume and a settings menu, like YouTube on a computer.
 */
@Composable
fun VideoArea(app: AppState, modifier: Modifier = Modifier, fullscreen: Boolean = false, sideGestures: Boolean = false, controls: Boolean = true) {
    Box(modifier.background(Color.Black)) {
        app.player.View(Modifier.fillMaxSize())
        if (controls) Controls(app, fullscreen, sideGestures)
        // TV has its own focusable retry row. Other players keep their existing error UI.
        if (app.platform.tv || app.player.local !is RecoverablePlayer) return@Box
        val state by app.player.state.calmState()
        app.playback.playerError(state)?.let { message ->
            Column(Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .8f)).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(tr(message), color = Color.White)
                Button(onClick = { app.playback.retry() }, modifier = Modifier.padding(top = 12.dp)) { Text(tr("Try again")) }
            }
        }
    }
}

/** < and > by the character typed, whatever the keyboard layout (and AltGr) puts it on. True when it was one. */
fun playerSpeedChar(app: AppState, ch: Int): Boolean {
    val d = when (ch) { '<'.code -> -1; '>'.code -> 1; else -> return false }
    if (app.player.state.value.videoId == null) return false
    val x = askSpeed(app) { speedKeyStep(it, d) }
    app.toast(if (x == 1f) tr("Normal") else "${x}x")
    return true
}

/** sets the speed a step asks for, from the one last asked for while the player catches up (see [nextSpeedAsk]) */
internal fun askSpeed(app: AppState, step: (Float) -> Float): Float =
    askSpeed(app.player, app.speedAsk, Sys.nowMs(), step, app.playback::setSpeed).also { app.speedAsk = it }.speed

/** the same for [player], after [last]: [set] sets the speed through [player], once (Playback.setSpeed in the app) */
internal fun askSpeed(player: SwitchPlayer, last: SpeedAsk?, nowMs: Long, step: (Float) -> Float, set: (Float) -> Unit): SpeedAsk {
    val a = nextSpeedAsk(player.state.value.speed, last, nowMs, player.speedSets, step)
    set(a.speed)
    return a
}

/** Keyboard shortcuts while a video is on screen (YouTube's). True when the key was used. */
fun playerKey(app: AppState, key: Key, shift: Boolean = false): Boolean {
    val player = app.player
    val st = player.state.value
    if (st.videoId == null) return false
    fun seekBy(sec: Int) = player.seekTo((st.positionMs + sec * 1000L).coerceIn(0, maxOf(0, st.durationMs - 500)))
    fun volumeBy(d: Float) {
        val v = (st.volume + d).coerceIn(0f, 1f)
        player.setVolume(v); player.setMuted(false)
        // a TV's volume while casting is the TV's own, not the one this device remembers
        if (app.casting.link == null) app.store.settings.update { it.copy(volume = v) }
    }
    fun speedStep(d: Int) {
        val x = askSpeed(app) { speedKeyStep(it, d) }
        app.toast(if (x == 1f) tr("Normal") else "${x}x")
    }
    if (shift) when (key) {
        // Shift + / (that is ?): the list of keys
        Key.Slash -> { if (app.platform.touch || app.platform.tv) return false; app.playback.keysHelp = true; return true }
        // YouTube's: Shift+N the next video, Shift+P the one before, < and > the speed
        Key.N -> { if (app.playback.canNext || app.playback.music) app.playback.skipNext() else return false; return true }
        Key.P -> { app.playback.previous(); return true }
        Key.Comma -> { speedStep(-1); return true }
        Key.Period -> { speedStep(1); return true }
        else -> {}
    }
    when (key) {
        Key.C -> toggleCaptions(app, st)
        // 1 to 9: that tenth of the video
        Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine -> {
            val n = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine).indexOf(key) + 1
            if (st.durationMs <= 0) return false
            player.seekTo(st.durationMs * n / 10)
        }
        Key.MediaPrevious -> app.playback.previous()
        Key.Spacebar, Key.K -> if (st.playing) player.pause() else player.play()
        Key.DirectionLeft -> seekBy(-5)
        Key.DirectionRight -> seekBy(5)
        Key.J -> seekBy(-10)
        Key.L -> seekBy(10)
        Key.F -> app.setFull(!app.fullscreen)
        // theater mode, as on YouTube: the desktop only (a tablet's and a phone's page has no side panel to move)
        Key.T -> if (!app.platform.touch && !app.platform.tv) app.store.settings.update { it.copy(theater = !it.theater) } else return false
        Key.M -> if (player.hasVolume) player.setMuted(!st.muted) else return false
        Key.DirectionUp -> if (player.hasVolume) volumeBy(0.05f) else return false
        Key.DirectionDown -> if (player.hasVolume) volumeBy(-0.05f) else return false
        Key.Home, Key.Zero -> player.seekTo(0)
        // media keys (TV remotes, keyboards)
        Key.MediaPlayPause -> if (st.playing) player.pause() else player.play()
        Key.MediaPlay -> player.play()
        Key.MediaPause -> player.pause()
        Key.MediaFastForward -> seekBy(10)
        Key.MediaRewind -> seekBy(-10)
        Key.MediaNext -> if (app.playback.canNext) app.playback.skipNext() else return false
        else -> return false
    }
    return true
}

/** the speeds the player offers */
val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)

/** < and > from [from]: the next of [SPEEDS] up or down */
internal fun speedKeyStep(from: Float, d: Int): Float {
    val i = SPEEDS.indexOfFirst { it >= from - 0.01f }.let { if (it < 0) SPEEDS.size - 1 else it }
    return SPEEDS[(i + d).coerceIn(0, SPEEDS.size - 1)]
}

/**
 * A speed asked for by a key, the wheel or the speed button at [atMs], the ones the run of steps went through, and
 * the player's count of speeds set ([SwitchPlayer.speedSets]) with this one set.
 */
internal class SpeedAsk(val speed: Float, val atMs: Long, val trail: List<Float>, val sets: Long)

/** how long after a step the player may still report a speed from before it */
internal const val SPEED_CATCH_UP_MS = 1500L

/**
 * The next speed asked for, by [step] from where it starts. The player reports a new speed a moment after it is
 * asked for (the hop to the main thread, ExoPlayer, a TV), so a quick second press read the old one and landed on
 * the same step: while [playing] is still one of the run's own speeds and nothing else set one since ([sets]), the
 * step goes on from the one [last] asked for. A speed set since (the menu, the slider, a new video) or one the run
 * never asked for (another device) is where it starts.
 */
internal fun nextSpeedAsk(playing: Float, last: SpeedAsk?, nowMs: Long, sets: Long, step: (Float) -> Float): SpeedAsk {
    val from = last?.takeIf {
        sets == it.sets && nowMs - it.atMs in 0 until SPEED_CATCH_UP_MS && it.trail.any { t -> abs(t - playing) < 0.01f }
    }
    val x = step(from?.speed ?: playing)
    return SpeedAsk(x, nowMs, if (from != null) (from.trail + x).distinct() else listOf(playing, x).distinct(), sets + 1)
}

/**
 * The thin progress line under the video while its controls are hidden (#327): as set in Settings → Player, and
 * by default ([on] null) only on touch screens, as YouTube's app; with a mouse it hides with the controls, as on
 * YouTube's website (the pointer was off the video most of the time, so the line was always there).
 */
internal fun progressLine(on: Boolean?, touch: Boolean): Boolean = on ?: touch

/** brightness the swipe works in (what the eye sees, gamma 2.2) and the screen's own value */
private fun perceived(b: Float) = b.coerceIn(0f, 1f).toDouble().pow(1 / 2.2).toFloat()
private fun actual(p: Float) = p.coerceIn(0f, 1f).toDouble().pow(2.2).toFloat().coerceAtLeast(0.004f)

@Composable
private fun Controls(app: AppState, fullscreen: Boolean, sideGestures: Boolean) {
    val touch = app.platform.touch
    val player = app.player
    val st by player.state.calmState()   // the overlays read the position themselves, only while they show
    // a video starts with its picture alone: the controls come when asked for (a tap, the mouse, a key), not on their own (#336)
    var shown by remember { mutableStateOf(false) }
    // captions step up over the controls while they show, and back down after
    LaunchedEffect(shown) { player.setCaptionLift(shown) }
    var poke by remember { mutableIntStateOf(0) }          // any touch or mouse move restarts the hide timer
    var dragging by remember { mutableStateOf<Float?>(null) }
    var jump by remember { mutableStateOf<Pair<Int, Int>?>(null) }   // side (-1/1), seconds
    // where the last of a run of double-tap jumps was tapped, and a count that restarts its ripple
    var jumpAt by remember { mutableStateOf(Offset.Zero) }
    var jumpTick by remember { mutableIntStateOf(0) }
    // held down: playing at twice the speed until let go (the speed it had before)
    var fast by remember { mutableStateOf<Float?>(null) }
    /** the speed while held (2x, or what sliding picked) */
    var holdSpeed by remember { mutableStateOf(2f) }
    var settings by remember { mutableStateOf(false) }
    // a sideways swipe over the picture: where it will land and how far that is from where it started
    var scrub by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    // a click on the picture (mouse): the new state's icon swells in the middle and fades, as YouTube's
    var bezelTick by remember { mutableIntStateOf(0) }
    var bezelPlay by remember { mutableStateOf(false) }
    var gesture by remember { mutableStateOf<Pair<String, Float>?>(null) }   // "brightness"/"volume", level
    // TV: the video itself holds the remote's focus (OK, left/right); up or down moves it onto the buttons
    val tv = app.platform.tv
    val videoFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var toBar by remember { mutableStateOf(false) }
    var inBar by remember { mutableStateOf(false) }
    var eatBack by remember { mutableStateOf(false) }
    // read inside the pointer loops, which outlive the composition they started in
    val playingNow by rememberUpdatedState(st.playing)
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val settingsNow by rememberUpdatedState(settings)
    // the mouse's right button on the video: where its menu opens (null: closed)
    var menuAt by remember { mutableStateOf<Offset?>(null) }

    // the mouse resting over the bottom bar keeps the controls up, as on YouTube; they hide once it leaves
    var overBar by remember { mutableStateOf(false) }
    LaunchedEffect(shown, poke, st.playing, dragging, settings, overBar) {
        if (shown && st.playing && dragging == null && !settings && !overBar) {
            delay(if (touch) 3000 else 2500)
            shown = false
        }
    }
    LaunchedEffect(jumpTick) {
        if (jump != null) { delay(800); jump = null }
    }
    // each jump forward brings up "Jump ahead" for a few seconds
    var forward by remember { mutableIntStateOf(-1) }
    LaunchedEffect(jumpTick) { if (jump?.first == 1) forward = jumpTick }
    // locked: the controls go, and come back only when it is opened (leaving full screen opens it too)
    val pbLock = app.playback
    LaunchedEffect(pbLock.locked) { if (pbLock.locked) { shown = false; settings = false } }
    LaunchedEffect(app.fullscreen) { if (!app.fullscreen) pbLock.locked = false }
    if (tv) {
        LaunchedEffect(Unit) { runCatching { videoFocus.requestFocus() } }
        // the buttons fade away: the focus goes back to the video instead of getting lost
        LaunchedEffect(shown) { if (!shown) { inBar = false; runCatching { videoFocus.requestFocus() } } }
        // the buttons may still be fading in: keep asking until the focus is on them
        LaunchedEffect(toBar, shown) {
            if (toBar && shown) {
                for (i in 0 until 10) {
                    delay(60)
                    if (inBar) break
                    runCatching { playFocus.requestFocus() }
                }
                toBar = false
            }
        }
    }

    fun seekBy(sec: Int) {
        val to = (player.state.value.positionMs + sec * 1000L).coerceIn(0, maxOf(0, st.durationMs - 500))
        player.seekTo(to)
    }

    fun toggle() { if (st.playing) player.pause() else player.play() }

    /** the remote while the video has the focus; false lets the key move the focus instead */
    fun remote(key: Key): Boolean {
        when (key) {
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> when {
                !fullscreen -> app.setFull(true)
                st.ended -> if (app.playback.next != null) app.playback.nextVideo() else { player.seekTo(0); player.play() }
                else -> toggle()
            }
            Key.DirectionLeft, Key.DirectionRight -> {
                if (!fullscreen) return false
                val side = if (key == Key.DirectionLeft) -1 else 1
                seekBy(side * 10)
                jump = side to ((if (jump?.first == side) jump!!.second else 0) + 10)
                jumpTick++
            }
            // down always goes to the buttons (settings, full screen), also in the small player on the
            // watch page; from there down again leaves for the page. Up leaves the small player
            Key.DirectionDown -> toBar = true
            Key.DirectionUp -> if (fullscreen) toBar = true else return false
            else -> return playerKey(app, key)
        }
        shown = true; poke++
        return true
    }

    val blank = app.platform.blankPointer
    // Settings → gestures (#57); the mouse's double-click (full screen) stays
    val prefs by app.store.settings.state.collectAsState()
    val dtap = !touch || prefs.doubleTapSeek
    val swipe = prefs.swipeGestures
    val swipeSeek = prefs.swipeSeek
    /** where the last finger came down on the picture */
    var downAt by remember { mutableStateOf<Offset?>(null) }
    // full screen reaches the screen's bottom edge, where the phone's own swipe (home, recent apps) starts: a drag
    // from there is the phone's, not a seek
    val gestureBottom = if (fullscreen) WindowInsets.mandatorySystemGestures.getBottom(androidx.compose.ui.platform.LocalDensity.current) else 0
    // everything on the picture left to right, as time runs, in every language: the buttons, the time, the thin line and
    // the double tap's half-moon on the side tapped (#390). Not the settings sheet under it; menus opened in here use AppDirection
    // the mouse: on the outer box, so moving over the buttons counts too
    TimeLtr { BoxWithConstraints(
        Modifier.fillMaxSize()
            .let { if (blank != null && !shown && st.playing) it.pointerHoverIcon(blank) else it }
            // TV: any key brings the controls back; Back hides them first, then leaves
            .let {
                if (!tv) it else it.onPreviewKeyEvent { e ->
                    if (e.key == Key.Back) {
                        when {
                            e.type == KeyEventType.KeyDown && shown && st.playing && !settings -> { shown = false; eatBack = true; true }
                            e.type == KeyEventType.KeyUp && eatBack -> { eatBack = false; true }
                            else -> false
                        }
                    } else {
                        if (e.type == KeyEventType.KeyDown) { shown = true; poke++ }
                        false
                    }
                }
            }
            .pointerInput(touch) {
                if (touch) return@pointerInput
                awaitPointerEventScope {
                    // only a real move counts: hiding the pointer, and the controls fading in or out
                    // under a still pointer, send move, exit and enter events with the pointer where
                    // it was, which kept the controls up for good
                    var last: Offset? = null
                    while (true) {
                        val e = awaitPointerEvent()
                        val at = e.changes.firstOrNull()?.position
                        when (e.type) {
                            PointerEventType.Move, PointerEventType.Enter -> {
                                val moved = at == null || last == null || (at - last!!).getDistance() > 3f
                                if (at != null) last = at
                                overBar = at != null && at.y >= size.height - 80.dp.toPx()
                                if (moved) { shown = true; poke++ }
                            }
                            PointerEventType.Exit -> {
                                // a real exit: the pointer is outside the video now
                                val out = at == null || at.x < 0 || at.y < 0 || at.x >= size.width || at.y >= size.height
                                if (out) { last = null; overBar = false; if (playingNow && !settingsNow) shown = false }
                            }
                        }
                    }
                }
            },
    ) {
        val w = constraints.maxWidth.toFloat()
        // full screen on a phone: two fingers spread fill the screen with the picture, pinched fit it back
        val pbz = app.playback
        // off when full screen ends; by the app's state, not this player's: the page's own player under the full-screen one is never full screen
        // full screen starts with the picture last chosen for this video in full screen, else Settings' (a new video too)
        LaunchedEffect(app.fullscreen, pbz.video?.id) {
            if (!app.fullscreen) { pbz.fillScreen = false; pbz.stretch = false; pbz.aspect = 0f }
            else setFit(pbz, pbz.fitFor?.takeIf { it.first == pbz.video?.id }?.second ?: app.store.settings.value.fitDefault, remember = false)
        }
        LaunchedEffect(pbz.fillScreen) { player.setZoom(pbz.fillScreen) }
        LaunchedEffect(pbz.stretch) { player.setStretch(pbz.stretch) }
        LaunchedEffect(pbz.aspect) { player.setAspect(pbz.aspect) }
        var zoomNote by remember { mutableStateOf(0) }
        val pinchHaptic = androidx.compose.ui.platform.LocalHapticFeedback.current
        // taps and clicks anywhere on the video
        Box(
            Modifier.fillMaxSize()
                .let { if (touch && fullscreen) it.pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var scale = 1f
                        var decided = false
                        do {
                            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            val fingers = e.changes.count { it.pressed }
                            if (fingers >= 2) {
                                scale *= e.calculateZoom()
                                e.changes.forEach { it.consume() }
                                if (!decided && (scale > 1.12f || scale < 0.88f)) {
                                    decided = true
                                    val want = scale > 1f
                                    if (want != pbz.fillScreen) { setFit(pbz, if (want) "zoom" else "fit"); zoomNote++; pinchHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate) }
                                }
                            }
                        } while (e.changes.any { it.pressed })
                    }
                } else it }
                .let { if (tv) it.onKeyEvent { e -> e.type == KeyEventType.KeyDown && remote(e.key) }.focusRequester(videoFocus).focusable() else it }
                // the mouse's right button: a menu of what can be done with this video, as on YouTube's website.
                // Seen first (Initial) and taken, so the click doesn't also play or pause
                .pointerInput(touch, tv) {
                    if (touch || tv) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) {
                                e.changes.forEach { it.consume() }
                                menuAt = e.changes.firstOrNull()?.position
                                shown = true; poke++
                            } else if (menuAt != null && e.type == PointerEventType.Release) e.changes.forEach { it.consume() }
                        }
                    }
                }
                // swiped sideways: the whole width is a minute and a half (less in a short video), a tick
                // every five seconds; it jumps there when the finger lifts
                .pointerInput(touch) {
                    if (!touch) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (e.type == PointerEventType.Press && e.changes.size == 1) downAt = e.changes[0].position
                        }
                    }
                }
                .pointerInput(touch, st.durationMs > 0, app.playback.video?.live == true, swipeSeek, gestureBottom, fullscreen) {
                    if (!touch || !swipeSeek || app.playback.video?.live == true) return@pointerInput
                    var base = 0L; var travel = 0f; var lastTick = 0L
                    var phones = false
                    detectHorizontalDragGestures(
                        onDragStart = { at ->
                            // nor one from the top (the notification shade, pulled at a slant) or, in full screen, from the sides
                            // (Back): where the finger came down, as [at] is already past the first stretch
                            val from = downAt ?: at
                            val top = if (fullscreen) maxOf(48.dp.toPx(), size.height * 0.08f) else 20.dp.toPx()
                            val side = if (fullscreen) 24.dp.toPx() else 0f
                            phones = gestureBottom > 0 && at.y >= size.height - gestureBottom ||
                                from.y < top || from.x < side || from.x > size.width - side
                            if (phones) return@detectHorizontalDragGestures
                            base = player.state.value.positionMs; travel = 0f; lastTick = base
                            scrub = base to 0L
                        },
                        onDragEnd = {
                            if (!phones) scrub?.let { (to, by) -> if (by != 0L) player.seekTo(to) }
                            scrub = null
                        },
                        onDragCancel = { scrub = null },
                    ) { c, dx ->
                        if (phones) return@detectHorizontalDragGestures
                        c.consume()
                        val dur = player.state.value.durationMs
                        if (dur <= 0 || size.width <= 0) return@detectHorizontalDragGestures
                        val span = minOf(90_000L, dur)
                        travel += dx
                        val raw = base + (travel / size.width * span).toLong()
                        val to = raw.coerceIn(0L, maxOf(0L, dur - 500))
                        if (to != raw) travel = (to - base).toFloat() / span * size.width
                        scrub = to to (to - base)
                        if (abs(to - lastTick) >= 5_000L) { lastTick = to; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick) }
                    }
                }
                .pointerInput(touch, st.durationMs, w, dtap) {
                    if (!touch) {
                        // as YouTube's website: a click plays or pauses at once (no wait to see if a second click
                        // follows); a second click soon after undoes it and goes full screen
                        var lastClick = 0L
                        var before = false
                        detectTapGestures(onTap = {
                            val now = Sys.nowMs()
                            if (now - lastClick < viewConfiguration.doubleTapTimeoutMillis) {
                                lastClick = 0L
                                // back to how it was before the first click
                                if (before) player.play() else player.pause()
                                app.setFull(!fullscreen)
                            } else {
                                lastClick = now
                                before = playingNow
                                bezelPlay = !playingNow; toggle(); bezelTick++
                            }
                        })
                        return@pointerInput
                    }
                    // as YouTube's app: a double tap on a side jumps 10 seconds, and each further tap
                    // on that side soon after jumps 10 more; held down, the video plays at 2x until let go
                    var runUntil = 0L
                    var runTo = -1L
                    fun sideOf(x: Float) = when {
                        x < w * 0.4f -> -1
                        x > w * 0.6f -> 1
                        else -> 0
                    }
                    fun jumpTo(side: Int, at: Offset, t: Long, more: Boolean) {
                        val s0 = player.state.value
                        val base = if (more && runTo >= 0) runTo else s0.positionMs
                        val step = app.store.settings.value.doubleTapSec.coerceIn(1, 60)
                        val to = (base + side * step * 1000L).coerceIn(0, maxOf(0, s0.durationMs - 500))
                        player.seekTo(to)
                        runTo = to
                        runUntil = t + 700
                        jump = side to ((if (more && jump?.first == side) jump!!.second else 0) + step)
                        jumpAt = at; jumpTick++
                        shown = false
                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                    }
                    fun single(o: Offset) {
                        if (app.store.settings.value.tapToPause && o.x in w * 0.25f..w * 0.75f) { toggle(); poke++ }   // pausing doesn't bring the controls (#336)
                        else { shown = !shown; poke++ }
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val side = sideOf(down.position.x)
                        // in a run of jumps: the tap counts at once
                        if (dtap && side != 0 && jump?.first == side && down.uptimeMillis < runUntil) {
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            up.consume()
                            jumpTo(side, up.position, up.uptimeMillis, more = true)
                            return@awaitEachGesture
                        }
                        var moved = false
                        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            waitForUpOrCancellation().also { if (it == null) moved = true }
                        }
                        if (moved) return@awaitEachGesture
                        if (up == null) {
                            // held: 2x while the finger stays down (not when paused or already faster)
                            val before = player.state.value.speed
                            if (!playingNow || before >= 2f) return@awaitEachGesture
                            player.setSpeed(2f)
                            fast = before
                            holdSpeed = 2f
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                            shown = false
                            // still held: sliding left or right picks another speed, a step every 36 dp (YouTube's)
                            val startX = down.position.x
                            val stepPx = 36.dp.toPx()
                            try {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    e.changes.forEach { if (it.pressed) it.consume() }
                                    if (e.changes.none { it.pressed }) break
                                    val p = e.changes.firstOrNull { it.id == down.id }?.position ?: continue
                                    val x = holdSpeedAt(p.x - startX, stepPx)
                                    if (x != holdSpeed) {
                                        holdSpeed = x
                                        player.setSpeed(x)
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                    }
                                }
                            } finally {
                                player.setSpeed(before)
                                fast = null
                            }
                            return@awaitEachGesture
                        }
                        up.consume()
                        if (!dtap) { single(up.position); return@awaitEachGesture }
                        val second = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) { awaitFirstDown() }
                        if (second == null) { single(up.position); return@awaitEachGesture }
                        val s2 = sideOf(second.position.x)
                        if (s2 == 0) toggle() else jumpTo(s2, second.position, second.uptimeMillis, more = false)
                        waitForUpOrCancellation()?.consume()
                    }
                }
                // full screen on a phone: swipe up or down on the left for brightness, on the right for volume;
                // beside the comments on a tablet the same, on the outer thirds (the middle still
                // swipes the video down into the mini player)
                // full screen: swipe down in the middle to leave it (#64)
                .pointerInput(touch, fullscreen, sideGestures, swipe) {
                    if (!touch || !(fullscreen || (swipe && sideGestures))) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val x = down.position.x
                        // a touch starting at the very top or bottom edge is the system's (the notification shade,
                        // going home or to the recent apps), not brightness or volume
                        // (#: a swipe from the edge to see the notifications changed the volume): a band of 8 % of the
                        // height at least, and the sides' back-gesture strips too
                        val edge = maxOf(48.dp.toPx(), size.height * 0.08f)
                        val sideEdge = 24.dp.toPx()
                        if (down.position.y < edge || down.position.y > size.height - edge) return@awaitEachGesture
                        if (down.position.x < sideEdge || down.position.x > size.width - sideEdge) return@awaitEachGesture
                        // full screen with black bands (a tall or unfolded screen, the picture whole): only the picture
                        // takes the brightness and volume swipes, not the bands around it
                        var inBand = false
                        if (fullscreen && !pbz.fillScreen && !pbz.stretch) {
                            val stNow = player.state.value
                            val f = app.playback.stream?.video?.firstOrNull { it.itag == stNow.videoItag }
                                ?: app.playback.stream?.video?.maxByOrNull { it.height }
                            val shape = if (pbz.aspect > 0f) pbz.aspect else f?.let { if (it.width > 0 && it.height > 0) it.width.toFloat() / it.height else 0f } ?: 0f
                            if (shape > 0f) {
                                val boxShape = size.width.toFloat() / size.height
                                val pw = if (shape > boxShape) size.width.toFloat() else size.height * shape
                                val ph = if (shape > boxShape) size.width / shape else size.height.toFloat()
                                val left = (size.width - pw) / 2f; val top = (size.height - ph) / 2f
                                val p = down.position
                                if (pw < size.width * 0.97f && (p.x < left || p.x > left + pw)) inBand = true
                                if (ph < size.height * 0.97f && (p.y < top + edge / 2 || p.y > top + ph - edge / 2)) inBand = true
                            }
                        }
                        val middle = x in size.width / 3f..size.width * 2f / 3f
                        if (fullscreen && (middle || !swipe)) {
                            val start = awaitVerticalTouchSlopOrCancellation(down.id) { c, _ -> c.consume() } ?: return@awaitEachGesture
                            var pulled = 0f
                            verticalDrag(start.id) { c -> pulled += c.position.y - c.previousPosition.y; c.consume() }
                            if (pulled > 60.dp.toPx()) app.setFull(false)
                            return@awaitEachGesture
                        }
                        if (!swipe || (!fullscreen && middle) || inBand) return@awaitEachGesture
                        val kind = if (x < size.width / 2) "brightness" else "volume"
                        var level = (if (kind == "brightness") app.platform.brightness()?.let { perceived(it) } else app.platform.mediaVolume()) ?: return@awaitEachGesture
                        val start = awaitVerticalTouchSlopOrCancellation(down.id) { c, _ -> c.consume() } ?: return@awaitEachGesture
                        val h = size.height * if (fullscreen) 0.8f else 1.2f
                        try {
                            verticalDrag(start.id) { c ->
                                level = (level - (c.position.y - c.previousPosition.y) / h).coerceIn(0f, 1f)
                                c.consume()
                                if (kind == "brightness") app.platform.setBrightness(actual(level)) else app.platform.setMediaVolume(level)
                                gesture = kind to level
                            }
                        } finally { gesture = null }
                    }
                },
        )
        // the level as a standing bar on the side away from the swiping thumb, so the hand does not
        // cover the number it is aiming for; it follows the finger on a spring and fades out
        var lastGesture by remember { mutableStateOf("volume" to 0f) }
        gesture?.let { lastGesture = it }
        AnimatedVisibility(gesture != null, enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.MEDIUM)),
            modifier = Modifier.align(if (lastGesture.first == "brightness") Alignment.CenterEnd else Alignment.CenterStart).padding(horizontal = 24.dp)) {
            LevelHud(lastGesture.first, lastGesture.second, tall = fullscreen)
        }
        // a double tap's jump, as YouTube's app shows it: a light half-moon on that side, a ripple
        // from the finger, arrows running the way of the jump and the seconds jumped so far
        jump?.let { (side, secs) -> JumpRipple(side, secs, jumpAt, jumpTick, w) }
        JumpAheadPill(app, forward)
        if (bezelTick > 0) {
            val grow = remember { androidx.compose.animation.core.Animatable(1f) }
            LaunchedEffect(bezelTick) { grow.snapTo(0f); grow.animateTo(1f, tween(520, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) }
            if (grow.value < 1f) Box(
                Modifier.align(Alignment.Center).size(64.dp)
                    .graphicsLayer { val k = grow.value; alpha = 1f - k; scaleX = 1f + 0.5f * k; scaleY = 1f + 0.5f * k }
                    .clip(CircleShape).background(Color(0x66000000)),
                contentAlignment = Alignment.Center,
            ) { Icon(if (bezelPlay) Sym.PlayArrow.fill else Sym.Pause.fill, null, tint = Color.White, modifier = Modifier.size(40.dp)) }
        }
        // the seek swipe's read-out in the middle of the picture
        var lastScrub by remember { mutableStateOf(0L to 0L) }
        scrub?.let { lastScrub = it }
        AnimatedVisibility(scrub != null, enter = fadeIn(tween(Motion.SHORT)) + androidx.compose.animation.scaleIn(initialScale = 0.92f),
            exit = fadeOut(tween(Motion.SHORT)) + androidx.compose.animation.scaleOut(targetScale = 0.94f), modifier = Modifier.align(Alignment.Center)) {
            val (to, by) = lastScrub
            Column(Modifier.clip(Round(20.dp)).background(Color(0x8F000000)).padding(horizontal = 22.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(durationMs(to), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text((if (by < 0) "-" else "+") + durationMs(abs(by)), color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        // held down: "2x" at the top while the finger stays
        AnimatedVisibility(fast != null, enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.SHORT)),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)) {
            Row(
                Modifier.background(Color(0x99000000), Round(50)).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(speedLabel(holdSpeed), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Arrows(1, Modifier.padding(start = 6.dp).size(width = 22.dp, height = 10.dp))
            }
        }
        if (touch) HoldHint(fast != null, Modifier.align(Alignment.TopCenter).padding(top = 48.dp))
        if (st.buffering && (!shown || !touch)) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(48.dp), color = Color.White, strokeWidth = 3.dp)
        }
        AnimatedVisibility(shown || st.ended || !st.playing && tv, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            val now by player.state.collectAsState()
            if (touch) TouchOverlay(app, now, fullscreen, dragging, { dragging = it; poke++ }, { dragging = null }, ::seekBy, { poke++ }, { settings = true })
            else MouseOverlay(app, now, fullscreen, dragging, { dragging = it; poke++ }, { dragging = null }, settings, { settings = it; poke++ }, playFocus.takeIf { tv }) { inBar = it }
        }
        SponsorPill(app, lifted = shown || st.ended || !st.playing)
        if (!touch && !tv) PlayerRightClickMenu(app, menuAt, { menuAt = null; poke++ }, { app.playback.keysHelp = true })
        if (app.playback.keysHelp && fullscreen == app.fullscreen) AppDirection { KeysDialog { app.playback.keysHelp = false } }
        if (zoomNote > 0) {
            var showNote by remember { mutableStateOf(false) }
            LaunchedEffect(zoomNote) { showNote = true; delay(1100); showNote = false }
            androidx.compose.animation.AnimatedVisibility(showNote, enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.MEDIUM)), modifier = Modifier.align(Alignment.TopCenter).padding(top = 28.dp)) {
                Text(tr(if (pbz.fillScreen) "Zoomed to fill" else "Original size"), color = Color.White, style = MaterialTheme.typography.labelLarge.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content),
                    modifier = Modifier.clip(Round(50)).background(Color(0x99000000)).padding(horizontal = 14.dp, vertical = 6.dp))
            }
        }
        // ended with a suggestion next: it is counted down, and can be stopped or started now
        LaunchedEffect(st.ended) { if (!st.ended) app.playback.cancelUpNext() }
        val upNext = app.playback.upNext
        androidx.compose.animation.AnimatedVisibility(upNext != null, enter = fadeIn(tween(Motion.SHORT)), exit = fadeOut(tween(Motion.SHORT)), modifier = Modifier.fillMaxSize()) {
            var held by remember { mutableStateOf<Video?>(null) }
            if (upNext != null) held = upNext
            // a card to read (title, Cancel / Play now), not a control: in the app's direction (#390)
            held?.let { AppDirection { UpNextCard(app, it, fullscreen) } }
        }
        // a thin progress line while the controls are hidden (not in full screen); by default only on touch screens (#327)
        if (!shown && !fullscreen && st.durationMs > 0 && st.playing && progressLine(prefs.progressLine, touch)) {
            PlayedLine(app, Modifier.align(Alignment.BottomStart).fillMaxWidth().height(2.dp).background(Color(0x55FFFFFF)), Red)
        }
        if (pbLock.locked && fullscreen) LockLayer(app)
    } }
    if (touch && settings) {
        // opened all the way and scrolling: a phone held sideways has room for only a few rows
        Sheet(onDismissRequest = { settings = false }, belowVideo = !app.fullscreen) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) { SettingsPages(app) { settings = false } }
        }
    }
}

// ---------------------------------------------------------------------- phones

@Composable
private fun TouchOverlay(
    app: AppState, st: PlayerState, fullscreen: Boolean, dragging: Float?,
    onDrag: (Float) -> Unit, onDragEnd: () -> Unit, seekBy: (Int) -> Unit, poke: () -> Unit, openSettings: () -> Unit,
) {
    val player = app.player
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // kept, in full screen and out of it and for the next videos (Discord)
    val remaining = app.store.settings.state.collectAsState().value.timeLeft
    Box(Modifier.fillMaxSize().background(Color(0x3D000000)).drawWithCache {
        val edge = (if (fullscreen) 120.dp else 72.dp).toPx().coerceAtMost(size.height / 2)
        val top = Brush.verticalGradient(listOf(Color(0x8C000000), Color.Transparent), endY = edge)
        val bottom = Brush.verticalGradient(listOf(Color.Transparent, Color(0x8C000000)), startY = size.height - edge, endY = size.height)
        onDrawBehind {
            drawRect(top, size = Size(size.width, edge))
            drawRect(bottom, topLeft = Offset(0f, size.height - edge), size = Size(size.width, edge))
        }
    }) {
        // top: a chevron that folds the video into the mini player (in full screen: back out of it),
        // the title and channel in full screen; captions and settings on the right
        Row(
            Modifier.fillMaxWidth().align(Alignment.TopStart)
                // full screen upright on a phone: clear of the notch / camera cut-out, not behind it (#639)
                .let { if (fullscreen) it.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) else it }
                .padding(horizontal = 4.dp, vertical = if (fullscreen) 8.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { app.back(hooks = false) }) { Icon(Sym.KeyboardArrowDown.fill, tr(if (fullscreen) "Exit full screen" else "Minimize"), tint = Color.White, modifier = Modifier.size(28.dp)) }
            Column(Modifier.weight(1f)) {
                if (fullscreen) {
                    val v = app.playback.video
                    // the title reads its own way in the left-to-right row: an Arabic one with "Sonic" in it came out of order (#390)
                    Text(v?.title ?: "", color = Color.White, style = MaterialTheme.typography.titleMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!v?.author.isNullOrEmpty()) Text(v!!.author, color = Color(0xCCFFFFFF), style = MaterialTheme.typography.bodySmall.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content), maxLines = 1)
                }
            }
            // phones and tablets: Screenshot and Volume boost, each one switched on in Settings
            AutoplaySwitch(app)
            PlayerExtras(app, st, iconSize = 24)
            if (app.platform.canPip && app.casting.link == null)
                IconButton(onClick = { app.platform.startPip() }) { Icon(Sym.Pip.outline, tr("Picture in picture"), tint = Color.White) }
            CastButton(app) { poke() }
            // full screen: one tap between fitting the picture and filling the screen (Settings' choice, else stretched)
            if (fullscreen && app.platform.touch) {
                val fit = fitKey(app.playback) == "fit"
                IconButton(onClick = {
                    val d = app.store.settings.value.fitDefault
                    setFit(app.playback, if (fit) (if (d != "fit") d else "stretch") else "fit"); poke()
                }) { Icon(if (fit) Sym.WidthWide.outline else Sym.WidthNormal.outline, tr(if (fit) "Fill screen" else "Best fit"), tint = Color.White) }
            }
            CaptionsButton(app, st) { poke() }
            IconButton(onClick = openSettings) { Icon(Sym.Settings.outline, tr("Settings"), tint = Color.White) }
        }
        // centre: back 10s, play/pause, forward 10s (or next when it has ended)
        Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (fullscreen) 56.dp else 28.dp)) {
            SkipButton(Sym.SkipPrevious.fill, tr("Previous")) { app.playback.previous(); poke() }
            PlayButton(st) {
                when {
                    st.ended -> { player.seekTo(0); player.play() }
                    st.playing -> { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff); player.pause() }
                    else -> { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn); player.play() }
                }
                poke()
            }
            SkipButton(Sym.SkipNext.fill, tr("Next"), enabled = app.playback.canNext) { app.playback.skipNext() }
        }
        // bottom: time, full screen, seek bar
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                // above the navigation bar, and above the phone's swipe-up area when the bar is hidden: the seek bar
                // took the swipe for home or recent apps. The buttons under it (48 dp and the 8 below them) already lift it
                // that far; with the whole swipe-up area on top of that a fifth of the screen stayed empty (#738)
                .let { if (fullscreen) it.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom).exclude(WindowInsets(bottom = 56.dp))))
                    .padding(horizontal = 16.dp, vertical = 8.dp) else it },
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // the pills get what the speed and the button leave: with large text a long chapter pushed the button out
                Box(Modifier.weight(1f).padding(end = 6.dp)) {
                    TimePills(app, st, dragging, remaining, toLive = { player.seekTo(st.durationMs); poke() }) { app.store.settings.update { it.copy(timeLeft = !it.timeLeft) }; poke() }
                }
                if (st.speed != 1f) Text("${st.speed}x", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    modifier = Modifier.padding(end = 6.dp).height(28.dp).clip(CircleShape).background(PILL).clickable(onClick = openSettings).wrapContentHeight().padding(horizontal = 12.dp))
                FullscreenButton(app, fullscreen)
            }
            // outside full screen the bar ran to the video's edges and the handle stuck out past them (#56)
            Box(Modifier.padding(horizontal = if (fullscreen) 0.dp else 12.dp)) {
                SeekBar(app, st, dragging, onDrag) { f -> player.seekTo((f * st.durationMs).toLong()); onDragEnd() }
            }
            if (fullscreen) FullscreenActions(app) { poke() }
        }
    }
}

/** Full screen on a phone: like, dislike, watch later and share under the seek bar, without leaving the video */
@Composable
private fun FullscreenActions(app: AppState, poke: () -> Unit) {
    val v = app.playback.video ?: return
    val lib by app.store.lib.state.collectAsState()
    val saved = lib.wl.any { it.id == v.id }
    Row(Modifier.height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        VoteBars(app, v, poke)
        Bar(if (saved) Sym.WatchLater.fill else Sym.WatchLater.outline, tr("Watch later")) { app.store.setInList("wl", v, !saved); poke() }
        Bar(Sym.Share.outline, tr("Share")) { app.share(v.title, app.videoLink(v.id)) }
    }
}

/** like and dislike over the video in full screen, filled while on: the same as the buttons under it */
@Composable
private fun VoteBars(app: AppState, v: Video, poke: () -> Unit = {}) {
    val lib by app.store.lib.state.collectAsState()
    val liked = lib.likes.any { it.id == v.id }
    val disliked = v.id in lib.dislikes
    Bar(if (liked) Sym.ThumbUp.fill else Sym.ThumbUp.outline, tr("Like")) { vote(app.store, v, like = true); poke() }
    Bar(if (disliked) Sym.ThumbDown.fill else Sym.ThumbDown.outline, tr("Dislike")) { vote(app.store, v, like = false); poke() }
}

/** brightness or volume while it is swiped: the number, a bar that fills upward, the icon */
@Composable
private fun LevelHud(kind: String, level: Float, tall: Boolean) {
    val shown by animateFloatAsState(level, androidx.compose.animation.core.spring(stiffness = 1400f))
    val icon = when {
        kind == "brightness" -> Sym.BrightnessMedium.fill
        level == 0f -> Sym.VolumeOff.fill
        else -> Sym.VolumeUp.fill
    }
    Column(
        Modifier.width(52.dp).clip(Round(26.dp)).background(Color(0x8A000000)).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${(level * 100).toInt()}", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Box(Modifier.padding(vertical = 12.dp).width(8.dp).height(if (tall) 150.dp else 84.dp).clip(CircleShape).background(Color(0x40FFFFFF)), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(shown.coerceIn(0f, 1f)).clip(CircleShape).background(Color.White))
        }
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}

/** what rests on the video: pills and round buttons (40 % black) */
private val PILL = Color(0x66000000)

/** shrinks a little while pressed and springs back */
@Composable
private fun Modifier.squeeze(src: androidx.compose.foundation.interaction.MutableInteractionSource, to: Float): Modifier {
    val down by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) to else 1f, androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 700f))
    return graphicsLayer { scaleX = s; scaleY = s }
}

/** previous and next: a white icon with no circle, dimmed when there is nowhere to go */
@Composable
private fun SkipButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(
        Modifier.size(52.dp).squeeze(src, 0.82f).clip(CircleShape)
            .clickable(src, androidx.compose.foundation.LocalIndication.current, enabled = enabled) {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ContextClick); onClick()
            },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (enabled) Color.White else Color(0x4DFFFFFF), modifier = Modifier.size(36.dp)) }
}

/** play, pause, replay or the loading ring, in one round button; the icon pops from one to the next */
@Composable
private fun PlayButton(st: PlayerState, onClick: () -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val what = when { st.buffering && !st.ended -> 0; st.ended -> 1; st.playing -> 2; else -> 3 }
    Box(
        Modifier.size(66.dp).squeeze(src, 0.88f).clip(CircleShape).background(PILL)
            .clickable(src, androidx.compose.foundation.LocalIndication.current, enabled = what != 0, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.animation.AnimatedContent(what, transitionSpec = {
            val sp = androidx.compose.animation.core.spring<Float>(dampingRatio = 0.7f, stiffness = 900f)
            (androidx.compose.animation.scaleIn(sp, initialScale = 0.6f) + fadeIn(tween(120))) togetherWith
                (androidx.compose.animation.scaleOut(sp, targetScale = 0.6f) + fadeOut(tween(90)))
        }, contentAlignment = Alignment.Center) { w ->
            when (w) {
                0 -> CircularProgressIndicator(Modifier.size(40.dp), color = Color.White, strokeWidth = 3.dp)
                1 -> Icon(Sym.Replay.fill, tr("Replay"), tint = Color.White, modifier = Modifier.size(44.dp))
                2 -> Icon(Sym.Pause.fill, tr("Pause"), tint = Color.White, modifier = Modifier.size(44.dp))
                else -> Icon(Sym.PlayArrow.fill, tr("Play"), tint = Color.White, modifier = Modifier.size(48.dp))
            }
        }
    }
}

/** the time in a pill (a tap: what is left instead), and the chapter playing in another, which opens the list */
@Composable
private fun TimePills(app: AppState, st: PlayerState, dragging: Float?, remaining: Boolean, toLive: () -> Unit = {}, onTime: () -> Unit) {
    val pos = dragging?.let { (it * st.durationMs).toLong() } ?: st.positionMs
    val chapter = app.playback.chapters.lastOrNull { it.startMs <= pos }
    val live = app.playback.video?.live == true
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // live and behind the edge (gone back, #415): a grey dot, how far behind, and a tap goes back to live
        val behind = if (live) st.durationMs - pos else 0L
        val edge = behind < 30_000
        Row(Modifier.height(28.dp).clip(CircleShape).background(PILL).clickable(enabled = !live || !edge, onClick = if (live) toLive else onTime).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (live) {
                Box(Modifier.size(8.dp).background(if (edge) Red else Color(0xFF9E9E9E), CircleShape))
                Text(tr("LIVE"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp, modifier = Modifier.padding(start = 6.dp))
                if (!edge) Text(" -" + durationMs(behind), color = Color(0xB3FFFFFF), fontSize = 12.sp)
            } else {
                Text(if (remaining) "-" + durationMs(maxOf(0L, st.durationMs - pos)) else durationMs(pos), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(" / " + durationMs(st.durationMs), color = Color(0xB3FFFFFF), fontSize = 12.sp, maxLines = 1)
            }
        }
        if (chapter != null && chapter.title.isNotEmpty()) Row(
            Modifier.weight(1f, fill = false).height(28.dp).clip(CircleShape).background(PILL).clickable { app.chaptersOpen = true }.padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(chapter.title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).widthIn(max = 160.dp))
            Icon(Sym.ChevronRight.outline, null, tint = Color(0xB3FFFFFF), modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun CenterButton(icon: ImageVector, label: String, size: Int, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(size.dp).graphicsLayer { alpha = if (enabled) 1f else 0.35f }.clip(CircleShape).background(Color(0x4D000000)).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size((size * 0.58f).dp)) }
}

// ---------------------------------------------------------------------- mouse and keyboard

@Composable
private fun MouseOverlay(
    app: AppState, st: PlayerState, fullscreen: Boolean, dragging: Float?,
    onDrag: (Float) -> Unit, onDragEnd: () -> Unit, settings: Boolean, setSettings: (Boolean) -> Unit,
    playFocus: FocusRequester? = null,
    onBarFocus: (Boolean) -> Unit = {},
) {
    val player = app.player
    Box(Modifier.fillMaxSize()) {
        // full screen: the title over a shade at the top
        if (fullscreen) {
            Row(
                Modifier.fillMaxWidth().align(Alignment.TopStart)
                    .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // picture in picture: a button back to the whole window (also the window's close button, Esc or a double click; #260)
                if (app.platform.inPip) IconButton(onClick = { app.setFull(false) }) { Icon(Sym.FullscreenExit.fill, tr("Exit full screen"), tint = Color.White) }
                else IconButton(onClick = { app.setFull(false) }) { Icon(Sym.ArrowBack.fill, tr("Back"), tint = Color.White) }
                // the title reads its own way (an Arabic one right to left) but sits next to the back arrow, as on the phone (#390)
                Text(
                    app.playback.video?.title ?: "", color = Color.White, style = MaterialTheme.typography.titleMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Left,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (LocalSideComments.current) IconButton(onClick = { app.fsComments = !app.fsComments }) {
                    Icon(if (app.fsComments) Sym.Comment.fill else Sym.Comment.outline, tr("Comments"), tint = Color.White)
                }
            }
        }
        if (st.ended) {
            Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                SkipButton(Sym.SkipPrevious.fill, tr("Previous")) { app.playback.previous() }
                PlayButton(st) { player.seekTo(0); player.play() }
                if (app.playback.canNext) SkipButton(Sym.SkipNext.fill, tr("Next")) { app.playback.skipNext() }
            }
        }
        // bottom: seek bar, then the buttons
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                // a click on the bar's empty parts is the bar's, not the picture's: it must not play or pause
                .pointerInput(Unit) { detectTapGestures { } }
                .onFocusChanged { onBarFocus(it.hasFocus) }
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xAA000000))))
                .padding(horizontal = 12.dp).padding(top = 24.dp, bottom = 4.dp),
        ) {
            SeekBar(app, st, dragging, onDrag) { f -> player.seekTo((f * st.durationMs).toLong()); onDragEnd() }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // Previous, left of Pause as on the phone: the chapter before (Settings → Player), else the start
                Bar(Sym.SkipPrevious.fill, tr("Previous")) { app.playback.previous() }
                Bar(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"),
                    playFocus?.let { Modifier.focusRequester(it) } ?: Modifier) {
                    if (st.ended) { player.seekTo(0); player.play() } else if (st.playing) player.pause() else player.play()
                }
                if (app.playback.canNext) Bar(Sym.SkipNext.fill, tr("Next")) { app.playback.skipNext() }
                if (player.hasVolume) Volume(app, st)
                Spacer(Modifier.width(8.dp))
                TimeText(app, st, dragging) { player.seekTo(st.durationMs) }
                // the right-hand buttons: when the window is too narrow, the leftmost ones go into a ⋮ menu first.
                // Each has its own key, so one that comes or goes (the speed pill) doesn't make the ones after it
                // new: the settings menu stays open on its page when a pick there changes the speed
                val right = mutableListOf<BarItem>()
                // full screen: like and dislike without leaving it (#329)
                if (fullscreen) app.playback.video?.let { v -> right += BarItem("votes") { VoteBars(app, v) } }
                if (st.speed != 1f && !app.store.settings.value.btnSpeed) right += BarItem("speedPill") { Text("${st.speed}x", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(end = 6.dp).clip(CircleShape).background(PILL).clickable { setSettings(true) }.padding(horizontal = 10.dp, vertical = 3.dp)) }
                // the computer's own: speed, screenshot, picture, volume boost (each one switched on in Settings)
                right += playerExtraButtons(app, st)
                right += BarItem("cast") { CastButton(app, iconSize = 26) }
                // as on YouTube's website: Autoplay just left of captions
                right += BarItem("autoplay") { AutoplaySwitch(app) }
                right += BarItem("captions") { CaptionsButton(app, st) {} }
                // the computer: picture in picture, the window made small over the others (not while full screen)
                if (app.platform.canPip && !fullscreen && app.casting.link == null)
                    right += BarItem("pip") { Bar(Sym.Pip.outline, tr("Picture in picture")) { app.platform.startPip() } }
                right += BarItem("settings") { Box {
                    Bar(Sym.Settings.fill, tr("Settings")) { setSettings(!settings) }
                    // the menu in the app's direction, the bar it hangs from left to right (#390)
                    AppDirection { DropdownMenu(settings, { setSettings(false) }) {
                        Column(Modifier.width(260.dp)) { SettingsPages(app) { setSettings(false) } }
                    } }
                } }
                // theater mode (T): the video across the window, the rest under it; only on the video's own page
                if (!fullscreen && !app.platform.inPip && !app.platform.tv && app.current is Screen.Watch) right += BarItem("theater") {
                    val theater = app.store.settings.state.collectAsState().value.theater
                    Bar(if (theater) Sym.WidthNormal.fill else Sym.WidthWide.fill, tr(if (theater) "Default view" else "Theater mode")) {
                        app.store.settings.update { it.copy(theater = !it.theater) }
                    }
                }
                right += BarItem("fullscreen") { FullscreenButton(app, fullscreen) }
                OverflowRow(right, Modifier.weight(1f))
            }
        }
    }
}

/** a button of the video's bar, under a key of its own among the others (not "more" or "probe") */
class BarItem(val key: String, val content: @Composable () -> Unit)

/**
 * Buttons right-aligned in the space left; what doesn't fit goes, leftmost first, into a ⋮ menu
 * (the buttons themselves, in a dark strip, so each keeps its own wheel, menus and state).
 * Each button is composed under its key, not its place, so the others keep their state when one comes or goes.
 */
@Composable
internal fun OverflowRow(items: List<BarItem>, modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.ui.layout.SubcomposeLayout(modifier) { c ->
        val loose = c.copy(minWidth = 0, minHeight = 0)
        val ps = items.map { b -> subcompose(b.key) { b.content() }.map { m -> m.measure(loose) } }
        val ws = ps.map { l -> l.sumOf { it.width } }
        var first = 0
        var more: List<androidx.compose.ui.layout.Placeable> = emptyList()
        if (ws.sum() > c.maxWidth) {
            val moreW = subcompose("probe") { Bar(Sym.MoreVert.fill, "") {} }.sumOf { it.measure(loose).width }
            while (first < items.size && ws.drop(first).sum() + moreW > c.maxWidth) first++
            val hidden = items.take(first)
            more = subcompose("more") {
                Box {
                    Bar(Sym.MoreVert.fill, tr("More")) { open = !open }
                    DropdownMenu(open, { open = false }, containerColor = Color(0xF0202020)) {
                        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) { hidden.forEach { androidx.compose.runtime.key(it.key) { it.content() } } }
                    }
                }
            }.map { it.measure(loose) }
        } else if (open) open = false
        val shown = more + ps.drop(first).flatten()
        val h = (shown.maxOfOrNull { it.height } ?: 0).coerceAtMost(c.maxHeight)
        val w = if (c.hasBoundedWidth) c.maxWidth else shown.sumOf { it.width }
        layout(w, h) {
            var x = w - shown.sumOf { it.width }
            shown.forEach { it.placeRelative(x, (h - it.height) / 2); x += it.width }
        }
    }
}

@Composable
private fun Bar(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(26.dp)) }
}

@Composable
internal fun Volume(app: AppState, st: PlayerState) {
    val player = app.player
    // the mouse wheel over the volume button or bar turns it up or down, 5 % a notch, instead of scrolling the page (#208)
    val now by androidx.compose.runtime.rememberUpdatedState(st)
    val wheel = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent()
                if (e.type != androidx.compose.ui.input.pointer.PointerEventType.Scroll) continue
                val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                if (dy == 0f) continue
                val v = ((if (now.muted) 0f else now.volume) - kotlin.math.sign(dy) * 0.05f).coerceIn(0f, 1f)
                player.setMuted(false); player.setVolume(v)
                if (app.casting.link == null) app.store.settings.update { it.copy(volume = v) }
                e.changes.forEach { it.consume() }
            }
        }
    }
    Bar(if (st.muted || st.volume == 0f) Sym.VolumeOff.fill else Sym.VolumeUp.fill, tr(if (st.muted) "Unmute" else "Mute"), wheel) {
        player.setMuted(!st.muted)
    }
    Track(
        value = if (st.muted) 0f else st.volume, color = Color.White,
        onDrag = { v -> player.setMuted(false); player.setVolume(v) },
        onDone = { v -> if (app.casting.link == null) app.store.settings.update { it.copy(volume = v) } },
        modifier = wheel.width(88.dp).padding(end = 4.dp),
        label = tr("Volume"), state = "${((if (st.muted) 0f else st.volume) * 100).toInt()}%",
    )
}

// ---------------------------------------------------------------------- shared pieces

/** the time, and the chapter playing (which opens the list of chapters), as on YouTube */
@Composable
private fun TimeText(app: AppState, st: PlayerState, dragging: Float?, toLive: () -> Unit = {}) {
    val pos = dragging?.let { (it * st.durationMs).toLong() } ?: st.positionMs
    val chapter = app.playback.chapters.lastOrNull { it.startMs <= pos }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (app.playback.video?.live == true) {
            // behind the edge: grey, and a tap goes back to live
            val edge = st.durationMs - st.positionMs < 30_000
            Row(Modifier.clip(CircleShape).clickable(enabled = !edge, onClick = toLive).padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("● ", color = if (edge) Color(0xFFFF0033) else Color(0xFF9E9E9E), fontSize = 13.sp)
                Text(tr("LIVE"), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        } else Text(
            "${durationMs(pos)} / ${durationMs(st.durationMs)}",
            color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
        )
        // left to right after the time; the title set apart (U+2068 … U+2069), so an Arabic one reads right to left inside it (#390)
        if (chapter != null && chapter.title.isNotEmpty()) Text(
            " • \u2068" + chapter.title + "\u2069 ›", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            style = androidx.compose.material3.LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
            overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 220.dp).clip(Round(4.dp)).clickable { app.chaptersOpen = true },
        )
    }
}

/** every chapter with its picture and time; the one playing is marked, a press jumps there */
@Composable
internal fun ChaptersSheet(app: AppState, onClose: () -> Unit) {
    val player = app.player
    val chapters = app.playback.chapters
    val now by player.state.atPosition(chapters) { pos -> chapters.lastOrNull { it.startMs <= pos } }
    Sheet(onDismissRequest = onClose, title = tr("Chapters"), count = chapters.size.toString()) {
        LazyColumn(Modifier.fillMaxWidth()) {
            items(chapters) { c ->
                Row(
                    Modifier.fillMaxWidth().clickable { player.seekTo(c.startMs); onClose() }
                        .background(if (c == now) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (c.thumb.isNotEmpty()) Img(c.thumb, Modifier.width(112.dp).aspectRatio(16f / 9f).clip(Round(6.dp)))
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(c.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(durationMs(c.startMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun FullscreenButton(app: AppState, fullscreen: Boolean) {
    IconButton(onClick = { app.setFull(!fullscreen) }) {
        Icon(if (fullscreen) Sym.FullscreenExit.fill else Sym.Fullscreen.fill, tr(if (fullscreen) "Exit full screen" else "Full screen"), tint = Color.White)
    }
}

/** On or off with one press: the track in your language, or YouTube's translation of one. */
@Composable
private fun CaptionsButton(app: AppState, st: PlayerState, onPress: () -> Unit) {
    val player = app.player
    val caps = app.playback.stream?.captions ?: emptyList()
    if (caps.isEmpty()) return
    IconButton(onClick = {
        onPress()
        if (st.captions != null) {
            player.setCaptions(null, null); app.store.settings.update { it.copy(captions = false) }
        } else {
            val (c, translate) = app.playback.captionChoice() ?: return@IconButton
            player.setCaptions(c, translate)
            app.store.settings.update { it.copy(captions = true) }
        }
    }) {
        Icon(if (st.captions != null) Sym.ClosedCaption.fill else Sym.ClosedCaptionOff.outline, tr("Captions"), tint = Color.White)
    }
}
