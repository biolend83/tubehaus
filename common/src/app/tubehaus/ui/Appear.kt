package app.tubehaus.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * How things arrive and move across the app, in one place: one feel everywhere instead of each screen its own.
 * Everything here springs (no timed curves), so it settles softly and a fast hand never sees it jump, and
 * everything is skipped on a TV and on a weak phone, where moving lists cost frames.
 */

/**
 * A count that rolls when it changes (likes, comments, subscribers): each character that differs slides up out
 * and the new one up in, as a mechanical counter; going down rolls the other way.
 */
@Composable
fun RollingText(text: String, style: TextStyle = TextStyle.Default, color: Color = LocalContentColor.current, fontSize: TextUnit = TextUnit.Unspecified, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf(text) }
    val up = remember(text) { compare(text, last) >= 0 }
    LaunchedEffect(text) { last = text }
    Row(modifier) {
        // aligned from the right, so "999" → "1,000" rolls the ones under the ones
        val pad = maxOf(text.length, last.length)
        val now = text.padStart(pad, '\u0000')
        now.forEachIndexed { i, ch ->
            if (ch == '\u0000') return@forEachIndexed
            AnimatedContent(ch, transitionSpec = {
                val dir = if (up) 1 else -1
                (slideInVertically(spring(0.8f, Spring.StiffnessMediumLow)) { it * dir } + fadeIn(tween(Motion.SHORT)))
                    .togetherWith(slideOutVertically(spring(0.8f, Spring.StiffnessMediumLow)) { -it * dir } + fadeOut(tween(Motion.SHORT)))
                    .using(SizeTransform(clip = true))
            }, label = "roll$i") { c -> Text(c.toString(), style = style, color = color, fontSize = fontSize, maxLines = 1) }
        }
    }
}

/** which way a count moved: by the number in it when there is one ("1.2K" and "1,201" compare as text otherwise) */
private fun compare(a: String, b: String): Int {
    fun num(s: String) = s.filter { it.isDigit() || it == '.' }.toDoubleOrNull()
    val x = num(a); val y = num(b)
    return if (x != null && y != null) x.compareTo(y) else a.compareTo(b)
}

/** a shake from side to side, each time [trigger] changes: something that failed or was refused */
fun Modifier.shake(trigger: Any?): Modifier = composed {
    val x = remember { Animatable(0f) }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(trigger) {
        if (first) { first = false; return@LaunchedEffect }
        for (v in listOf(14f, -12f, 9f, -6f, 3f)) x.animateTo(v, tween(45))
        x.animateTo(0f, spring(0.4f, Spring.StiffnessMedium))
    }
    graphicsLayer { translationX = x.value * density }
}

/** a slow glow in and out: something waiting (a live dot, a pending row) */
fun Modifier.breathe(low: Float = 0.45f, ms: Int = 1100): Modifier = composed {
    if (LocalPlatform.current.tv) return@composed this
    val a by rememberInfiniteTransition(label = "breathe").animateFloat(low, 1f, infiniteRepeatable(tween(ms), RepeatMode.Reverse), label = "a")
    graphicsLayer { alpha = a }
}

/** content that pops in on a spring and shrinks away (a badge, a chip that appears, a check) */
@Composable
fun PopIn(shown: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(shown, modifier,
        enter = scaleIn(spring(0.5f, Spring.StiffnessMedium), initialScale = 0.6f) + fadeIn(tween(Motion.SHORT)),
        exit = scaleOut(tween(Motion.SHORT), targetScale = 0.8f) + fadeOut(tween(Motion.SHORT)),
    ) { content() }
}

/** a picture at the top of a scrolling page moves at half the speed and fades as it goes: depth (a channel's banner) */
fun Modifier.parallax(list: LazyListState, index: Int = 0): Modifier = graphicsLayer {
    val off = if (list.firstVisibleItemIndex == index) list.firstVisibleItemScrollOffset.toFloat() else if (list.firstVisibleItemIndex > index) size.height else 0f
    translationY = off * 0.5f
    alpha = (1f - off / size.height.coerceAtLeast(1f) * 0.8f).coerceIn(0f, 1f)
}

/** pressed and let go: a quick dip and spring back, for things that aren't buttons (a picture, a number) */
fun Modifier.boing(trigger: Any?): Modifier = composed {
    val s = remember { Animatable(1f) }
    var first by remember { mutableStateOf(true) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(trigger) {
        if (first) { first = false; return@LaunchedEffect }
        scope.launch { s.snapTo(0.85f); s.animateTo(1f, spring(0.35f, Spring.StiffnessMedium)) }
    }
    graphicsLayer { scaleX = s.value; scaleY = s.value }
}

/**
 * The "already shown" sets of the app's smaller lists (rails, playlists, history), by name: kept while the app
 * runs, so coming back to a page doesn't play its cards in again, only ones that are new since.
 */
object Arrivals {
    private val sets = LinkedHashMap<String, MutableSet<Any>>()
    fun of(name: String): MutableSet<Any> = sets.getOrPut(name) { HashSet() }.also {
        while (sets.size > 40) sets.remove(sets.keys.first())
    }
}
