package app.tubehaus.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The app's short messages, drawn by us rather than Material's bar: a dark pill that springs up from the
 * bottom with an icon that says what kind of message it is, and, with an Undo, a ring round the button that
 * runs down for the time left. It goes on its own after Material's times (toastMillis), a swipe sideways
 * puts it away early.
 */
@Composable
fun ToastHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    val data = state.currentSnackbarData
    // kept after it goes, so the pill can slide away with its words still on it
    var last by remember { mutableStateOf(data) }
    if (data != null) last = data
    val shown = data != null
    val a11y = LocalAccessibilityManager.current
    // Material's SnackbarHost counts this down; drawing the pill ourselves, we have to (#648, #649)
    LaunchedEffect(data) {
        val ms = data?.let { toastMillis(it.visuals.duration, it.visuals.actionLabel != null, a11y) } ?: return@LaunchedEffect
        delay(ms)
        data.dismiss()
    }
    AnimatedVisibility(shown, modifier.fillMaxWidth(),
        enter = slideInVertically(spring(0.75f, Spring.StiffnessMediumLow)) { it * 2 } + fadeIn(tween(Motion.SHORT)) +
            scaleIn(spring(0.7f, Spring.StiffnessMediumLow), initialScale = 0.9f),
        exit = slideOutVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedOut)) { it * 2 } + fadeOut(tween(Motion.MEDIUM)),
    ) {
        val d = last ?: return@AnimatedVisibility
        val msg = d.visuals.message
        val action = d.visuals.actionLabel
        val c = MaterialTheme.colorScheme
        val drag = remember(d) { Animatable(0f) }
        val scope = rememberCoroutineScope()
        // the time an Undo stays, the same the pill is put away after, shown as a ring running down round the button;
        // counted in frame time, which the animation speed setting doesn't stretch, so it empties as the pill goes
        val left = remember(d) { Animatable(1f) }
        LaunchedEffect(d) {
            val ms = toastMillis(d.visuals.duration, action != null, a11y)
            if (action == null || d.visuals.duration != SnackbarDuration.Long || ms == null) return@LaunchedEffect
            val start = withFrameMillis { it }
            do {
                val p = (withFrameMillis { it } - start) / ms.toFloat()
                left.snapTo((1f - p).coerceAtLeast(0f))
            } while (p < 1f)
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.BottomCenter) {
            Row(
                Modifier.widthIn(max = 560.dp).fillMaxWidth()
                    .graphicsLayer {
                        translationX = drag.value
                        alpha = (1f - kotlin.math.abs(drag.value) / (size.width * 0.6f)).coerceIn(0f, 1f)
                        rotationZ = drag.value / size.width * 6f
                    }
                    .pointerInput(d) {
                        detectHorizontalDragGestures(
                            onDragEnd = {
                                scope.launch {
                                    if (kotlin.math.abs(drag.value) > size.width * 0.3f) {
                                        drag.animateTo(if (drag.value > 0) size.width.toFloat() else -size.width.toFloat(), tween(Motion.SHORT))
                                        d.dismiss()
                                    } else drag.animateTo(0f, spring(0.6f, Spring.StiffnessMedium))
                                }
                            },
                        ) { _, dx -> scope.launch { drag.snapTo(drag.value + dx) } }
                    }
                    .shadow(12.dp, Round(20.dp))
                    .clip(Round(20.dp)).background(c.inverseSurface)
                    .heightIn(min = 52.dp).padding(start = 14.dp, end = if (action != null) 6.dp else 18.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(30.dp).clip(CircleShape).background(c.inversePrimary.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
                    Icon(toastIcon(msg, action), null, Modifier.size(18.dp), tint = c.inversePrimary)
                }
                Text(msg, color = c.inverseOnSurface, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (action != null) Box(contentAlignment = Alignment.Center,
                    modifier = Modifier.clip(Round(14.dp)).tvClickable(Round(14.dp)) { d.performAction() }
                        .padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val ring = c.inversePrimary
                        if (d.visuals.duration == SnackbarDuration.Long) Box(Modifier.size(16.dp).drawBehind {
                            drawCircle(ring.copy(alpha = 0.25f), style = Stroke(2.dp.toPx()))
                            drawArc(ring, -90f, 360f * left.value, false, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round),
                                topLeft = Offset.Zero, size = size)
                        })
                        Text(action, color = c.inversePrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                            modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }
}

/**
 * how long a message stays, as Material's bar: 4 s, 10 s, or till it is put away (null). With accessibility
 * settings that ask for more time to read or act, Android stretches it, as it does for Material's bar.
 */
internal fun toastMillis(duration: SnackbarDuration, hasAction: Boolean, a11y: AccessibilityManager?): Long? {
    val ms = when (duration) {
        SnackbarDuration.Short -> 4_000L
        SnackbarDuration.Long -> 10_000L
        SnackbarDuration.Indefinite -> return null
    }
    return a11y?.calculateRecommendedTimeoutMillis(ms, containsIcons = true, containsText = true, containsControls = hasAction) ?: ms
}

/** an icon for a message, from its words (in English or the app's language) */
internal fun toastIcon(msg: String, action: String?): ImageVector {
    fun has(vararg w: String) = w.any { k -> msg.contains(tr(k), ignoreCase = true) || msg.contains(k, ignoreCase = true) }
    return when {
        // "Copied" is a key, so its translation matches too; English still matches any case
        has("Copied", "Link copied") -> Sym.Share.fill
        has("Download") -> Sym.Download.fill
        has("Removed", "Unsubscribed", "Deleted") -> Sym.Close.fill
        has("Saved", "Added", "Subscribed") -> Sym.Check.fill
        has("error", "fail", "Couldn't", "Something went wrong") -> Sym.Info.fill
        action != null -> Sym.Refresh.fill
        else -> Sym.Notifications.fill
    }
}
