package app.tubehaus.ui

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateContentSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.Sys
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Video
import kotlinx.coroutines.launch

/**
 * TV: the remote moves a focus from card to card, and the selected one has to show from across
 * the room: it gets a teal frame and grows a little. Elsewhere this does nothing.
 */
@Composable
fun Modifier.tvFocus(shape: Shape = Round(12.dp)): Modifier {
    if (!LocalPlatform.current.tv) return this
    var on by remember { mutableStateOf(false) }
    val grow by animateFloatAsState(if (on) 1.04f else 1f, tween(Motion.SHORT, easing = Motion.standard))
    return this.graphicsLayer { scaleX = grow; scaleY = grow }
        .onFocusChanged { on = it.hasFocus }
        .let { if (on) it.border(3.dp, Teal, shape) else it }
}

/** a middle click on a card (a computer): the video it opens goes to a window of its own ([AppState.watch]) */
object NewWindow { var next = false }

/**
 * clickable, and on a TV with [tvFocus]'s frame instead of a tint over the whole card;
 * [onLongClick] is holding OK on the remote (the card's ⋮ menu). On a touch screen or with a mouse
 * it is pressed as in YouTube's app: the card sinks a little and a soft grey shape comes up behind
 * it (no ripple), quickly in and slowly out.
 */
@Composable
fun Modifier.tvClickable(shape: Shape = Round(12.dp), onLongClick: (() -> Unit)? = null, sink: Float = 0.97f, onClick: () -> Unit): Modifier {
    if (!LocalPlatform.current.tv) {
        val touch = remember { MutableInteractionSource() }
        val pressed by touch.collectIsPressedAsState()
        // a remote's arrows or a keyboard's Tab on the phone/tablet/computer layout: the card or button they reach is ringed (#358)
        val focused by touch.collectIsFocusedAsState()
        val ring = MaterialTheme.colorScheme.primary
        // let go: a button springs back (the web's buttons), a card settles
        val sink by animateFloatAsState(if (pressed) sink else 1f,
            if (pressed) tween(Motion.SHORT, easing = Motion.standard) else if (sink < 0.96f) spring(0.5f, Spring.StiffnessMedium) else tween(Motion.MEDIUM, easing = Motion.standard))
        val shade by animateFloatAsState(if (pressed) 0.1f else 0f, tween(if (pressed) 90 else Motion.LONG, easing = Motion.standard))
        val ink = MaterialTheme.colorScheme.onSurface
        val click = androidx.compose.runtime.rememberUpdatedState(onClick)
        // held for a menu: once it has been held a moment the card stops sinking and lifts towards the finger
        // instead, so you can tell the long press has taken before the menu comes up
        var held by remember { mutableStateOf(false) }
        LaunchedEffect(pressed) {
            held = false
            if (pressed && onLongClick != null && Moving.extras) { kotlinx.coroutines.delay(260); held = true }
        }
        val lift by animateFloatAsState(if (held && pressed) 1f else 0f, spring(0.6f, Spring.StiffnessMediumLow), label = "lift")
        return graphicsLayer {
                val k = sink + (1.03f - sink) * lift
                scaleX = k; scaleY = k
                if (lift > 0.01f) { shadowElevation = 14.dp.toPx() * lift; this.shape = shape; clip = false }
            }
            // the mouse's middle button: as a click, with a video going to a new window
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Press && e.buttons.let { b -> b.isTertiaryPressed && !b.isPrimaryPressed }) {
                            e.changes.forEach { it.consume() }
                            NewWindow.next = true
                            try { click.value() } finally { NewWindow.next = false }
                        }
                    }
                }
            }
            .drawBehind { if (shade > 0f) drawOutline(shape.createOutline(size, layoutDirection, this), ink.copy(alpha = shade)) }
            .drawWithContent {
                drawContent()
                if (focused) drawOutline(shape.createOutline(size, layoutDirection, this), ring, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx()))
            }
            .combinedClickable(touch, indication = null, role = Role.Button, onLongClick = onLongClick, onClick = onClick)
    }
    // a remote's OK held down: the menu opens when it is let go, not while it is held. Opened while held,
    // the key's repeats and its release went to the menu that had just taken the focus and closed it (#243)
    val downAt = remember { longArrayOf(0L) }
    val long = androidx.compose.runtime.rememberUpdatedState(onLongClick)
    val click = androidx.compose.runtime.rememberUpdatedState(onClick)
    return tvFocus(shape)
        .let { m ->
            if (onLongClick != null) m.onPreviewKeyEvent { e ->
                val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                when {
                    e.type == KeyEventType.KeyDown && e.key == Key.Menu -> { long.value?.invoke(); true }
                    ok && e.type == KeyEventType.KeyDown -> { if (downAt[0] == 0L) downAt[0] = Sys.nowMs(); true }
                    ok && e.type == KeyEventType.KeyUp -> {
                        // a release whose press was elsewhere (it opened this page) does nothing here
                        val at = downAt[0]
                        downAt[0] = 0L
                        if (at != 0L) { if (Sys.nowMs() - at >= 450) long.value?.invoke() else click.value() }
                        true
                    }
                    else -> false
                }
            } else m
        }
        .combinedClickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onLongClick = onLongClick, onClick = onClick)
}

/**
 * A chip as the web app 1.0 draws them: a pill, the chosen one filled with the text color (white on
 * dark, black on light), the others a quiet grey. Home, Subscriptions' groups, search, comments.
 */
@Composable
fun Chip(selected: Boolean, onClick: () -> Unit, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    val c = MaterialTheme.colorScheme
    // YouTube's chips: rounded rectangles (a TV keeps the pills, easier to see from the sofa)
    val tvChip = LocalPlatform.current.tv
    val shape = if (tvChip) Round(50) else Round(10.dp)
    // the colours turn over smoothly when it is chosen
    val bg by animateColorAsState(if (selected) c.onSurface else c.surfaceVariant, tween(Motion.SHORT))
    val fg by animateColorAsState(if (selected) c.surface else c.onSurface, tween(Motion.SHORT))
    // chosen: a small bounce, as a key pressed home
    val pop = remember { Animatable(1f) }
    var was by remember { mutableStateOf(selected) }
    LaunchedEffect(selected) {
        if (selected && !was && !tvChip) { pop.snapTo(0.9f); pop.animateTo(1f, spring(0.45f, Spring.StiffnessMedium)) }
        was = selected
    }
    Row(
        Modifier.graphicsLayer { scaleX = pop.value; scaleY = pop.value }
            .height(if (tvChip) 36.dp else 34.dp).tvClickable(shape, sink = 0.94f, onClick = onClick).semantics { this.selected = selected }.clip(shape).background(bg)
            .animateContentSize(spring(0.8f, Spring.StiffnessMediumLow))
            .padding(horizontal = if (icon != null && label.isEmpty()) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = fg)
        if (icon != null && label.isNotEmpty()) Spacer(Modifier.width(6.dp))
        if (label.isNotEmpty()) Text(label, color = fg, fontSize = 14.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}

/** on a TV the remote skips this (a button inside a card, reached by holding OK instead) */
@Composable
fun Modifier.notOnTv(): Modifier = if (LocalPlatform.current.tv) focusProperties { canFocus = false } else this

/**
 * A text field on a TV: Down and Up go on to what is below or above it once the keyboard is closed (#531). Compose
 * does that by itself only for a remote that says it is a D-pad, and not every TV's does (an IR remote can come as a
 * keyboard or a virtual device): with those the field kept the keys for its cursor, and the remote couldn't get out.
 * Phones and computers keep the keys as they were.
 */
@Composable
fun Modifier.tvField(): Modifier {
    if (!LocalPlatform.current.tv) return this
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    return onPreviewKeyEvent { e ->
        e.type == KeyEventType.KeyDown && when (e.key) {
            Key.DirectionDown -> focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
            Key.DirectionUp -> focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Up)
            else -> false
        }
    }
}

/** the keyboard's Next: the field below, also on a TV */
val NextField = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Next)

/**
 * Back closes this first while [enabled] (a panel, the lyrics...), then goes back as usual. Hooks
 * stack: the newest one gets Back first, and one that is off lets it through, so a panel left open
 * on a page that is no longer in front never swallows a press.
 */
@Composable
fun BackHook(app: AppState, enabled: Boolean, onBack: () -> Unit) {
    val on by androidx.compose.runtime.rememberUpdatedState(enabled)
    val act by androidx.compose.runtime.rememberUpdatedState(onBack)
    androidx.compose.runtime.DisposableEffect(app) {
        val h: () -> Boolean = { if (on) { act(); true } else false }
        app.backHooks.add(h)
        onDispose { app.backHooks.remove(h) }
    }
}

/**
 * One piece of a segmented group (Material 3 Expressive): rounded large at the group's
 * outer corners and small between pieces, 2 dp apart, on the raised surface colour.
 */
@Composable
fun Segment(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val big = 24.dp
    val small = 6.dp
    val shape = Round(if (first) big else small, if (first) big else small, if (last) big else small, if (last) big else small)
    // a column: a row that puts out two things (two switches) shows them one under the other, never drawn over each other
    Column(modifier.fillMaxWidth().padding(top = if (first) 0.dp else 2.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)) { content() }
}

/** a section's name over its group: small, bold, in the accent colour */
@Composable
fun SectionLabel(t: String, modifier: Modifier = Modifier) {
    Text(t, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = accent,
        modifier = modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp))
}

/**
 * Starts fetching a video's streams the moment a finger rests on its card,
 * so the player has them by the time the tap ends. A touch that turns into a scroll asks nothing:
 * the finger has to stay put for a moment first. Not on a metered connection.
 */
@Composable
fun Modifier.warmOnPress(app: AppState, v: Video): Modifier {
    if (v.live || v.short || v.id.isEmpty()) return this
    return pointerInput(v.id) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            val still = withTimeoutOrNull(90L) {
                while (true) {
                    val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                    if (!c.pressed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: true
            if (still && !app.platform.metered()) { Streams.prefetch(app.streamScope, v.id); Infos.prefetch(app.streamScope, v.id) }
        }
    }
}

/**
 * The computer: the pointer resting on a video's picture plays the video there, silent and small (360p), as
 * YouTube does. One at a time, in a player of its own (Platform.previewPlayer); the picture stays until the
 * video's first frame is there. The stream it asks for is the one a click then opens at once.
 */
@Composable
internal fun BoxScope.HoverPreview(v: Video, app: AppState, hovered: Boolean) {
    if (!hovered || v.live || app.platform.touch || app.platform.tv || app.store.settings.value.hideThumbs) return
    var preview by remember(app, v.id) { mutableStateOf<VideoPlayer?>(null) }
    DisposableEffect(app, v.id) {
        // in the app's scope, not this card's: a lookup that fails (a sign-in wanted, an upcoming stream, no connection)
        // ends a composable's scope and with it the whole window, which then never draws again (#362, #516)
        val job = app.scope.launch {
            delay(HOVER_WAIT_MS)
            val pp = app.platform.previewPlayer ?: return@launch
            val s = runCatching { Streams.get(app.streamScope, v.id) }.getOrNull() ?: return@launch
            // only a video that's there to watch, not a live one
            if (s.live || s.lengthSec <= 0 || s.video.isEmpty()) return@launch
            val set = app.store.settings.value
            preview = pp
            pp.load(s, PlayOptions(maxHeight = 360, volume = 0f, loop = true, codec = set.codec))
        }
        onDispose {
            job.cancel()
            preview?.let { if (it.state.value.videoId == v.id) it.stop() }
        }
    }
    val pp = preview ?: return
    val st by pp.state.collectAsState()
    // only once it moves: until then YouTube's picture stays
    if (st.videoId == v.id && st.positionMs > 0) pp.View(Modifier.matchParentSize().background(Color.Black))
}

private const val HOVER_WAIT_MS = 500L
