package app.tubehaus.ui

import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.alpha
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.Sys
import androidx.compose.ui.input.key.key
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Item
import app.tubehaus.engine.Video

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp))
}

// ---------------------------------------------------------------- rounded, tonal pieces
// The quieter look of music apps: soft grey boxes with big round corners instead of
// lines and outlines, pill-shaped buttons, icons in circles.

private val PillShape = Round(50)

/** a pill-shaped button: grey, or [filled] with the text colour (the main action, such as Play all) */
/** two buttons joined as one: round on the outside, small corners where they meet */
val JoinLeft get() = Round(topStart = 24.dp, bottomStart = 24.dp, topEnd = 6.dp, bottomEnd = 6.dp)
val JoinRight get() = Round(topStart = 6.dp, bottomStart = 6.dp, topEnd = 24.dp, bottomEnd = 24.dp)

@Composable
fun PillButton(
    label: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, filled: Boolean = false,
    enabled: Boolean = true, modifier: Modifier = Modifier, height: Dp = 44.dp,
    shape: androidx.compose.ui.graphics.Shape = PillShape, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val fg = if (filled) c.surface else c.onSurface
    Row(
        modifier.height(height).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.clip(shape)
            .background(if (filled) c.onSurface else c.surfaceVariant)
            .then(if (enabled) Modifier.tvClickable(shape, sink = 0.94f, onClick = onClick) else Modifier)
            .padding(horizontal = if (label.isEmpty()) 12.dp else 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = fg)
        if (icon != null && label.isNotEmpty()) Spacer(Modifier.width(8.dp))
        if (label.isNotEmpty()) Text(label, color = fg, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** a round grey button with an icon; [on] tints it teal (shuffle or repeat switched on) */
@Composable
fun RoundIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector, label: String?, size: Dp = 44.dp, on: Boolean = false,
    tint: Color = Color.Unspecified, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Box(
        modifier.size(size).tvClickable(CircleShape, sink = 0.9f, onClick = onClick).clip(CircleShape).background(if (on) accentSoft else c.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(size * 0.5f), tint = if (on) accent else if (tint != Color.Unspecified) tint else c.onSurface)
    }
}

/** a small label in the accent colour above a group of rows ("Your content", "Playlists") */
@Composable
fun GroupLabel(text: String) = SectionLabel(text, Modifier.padding(start = 4.dp))

/**
 * rows as one segmented group: the group's outer corners large, each row its own
 * piece with small corners, 2 dp apart
 */
@Composable
fun RowGroup(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(Round(24.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}

/** a row of a [RowGroup]: the icon, a title, a line under it, a count, an arrow */
@Composable
fun GroupRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String = "", trailing: String = "",
    arrow: Boolean = true, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(Round(6.dp)).background(c.surfaceContainer)
            .tvClickable(Round(6.dp), onClick = onClick).padding(horizontal = 18.dp, vertical = if (sub.isEmpty()) 18.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = accent)
        Column(Modifier.weight(1f).padding(start = 18.dp, end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing.isNotEmpty()) Text(trailing, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        if (arrow) Icon(Sym.ChevronRight.outline, null, Modifier.padding(start = 4.dp).size(22.dp), tint = c.onSurfaceVariant)
    }
}

/** a shelf's title, with its icon; when it opens a page, the whole line does, with an arrow at the end */
@Composable
fun ShelfTitle(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onMore: (() -> Unit)? = null, end: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onMore != null) Modifier.tvClickable(Round(12.dp), onClick = onMore) else Modifier)
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(end = 10.dp).size(22.dp))
        Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (end != null) end()
        if (onMore != null) Icon(Sym.ChevronRight.outline, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** a search box as a grey pill, without the outline */
@Composable
fun SearchField(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    leading: androidx.compose.ui.graphics.vector.ImageVector = Sym.Search.outline, onSearch: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    val tv = LocalPlatform.current.tv
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    androidx.compose.material3.TextField(
        value, onChange, modifier.fillMaxWidth().heightIn(min = 52.dp).tvField(), singleLine = true,
        shape = PillShape,
        placeholder = {
            androidx.compose.animation.AnimatedContent(placeholder, transitionSpec = {
                (androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(0.85f, 300f)) { it } + androidx.compose.animation.fadeIn())
                    .togetherWith(androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.spring(0.85f, 300f)) { -it } + androidx.compose.animation.fadeOut())
            }, label = "hint") { Text(it, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        },
        leadingIcon = { Icon(leading, null) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (value.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Sym.Close.outline, tr("Clear")) }
                if (trailing != null) trailing()
            }
        },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = if (onSearch != null) androidx.compose.ui.text.input.ImeAction.Search else androidx.compose.ui.text.input.ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSearch?.invoke() }, onDone = {
            // on a TV, on into what it found (#531)
            defaultKeyboardAction(androidx.compose.ui.text.input.ImeAction.Done)
            if (tv) focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
        }),
        colors = androidx.compose.material3.TextFieldDefaults.colors(
            focusedContainerColor = c.surfaceVariant, unfocusedContainerColor = c.surfaceVariant,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
        ),
    )
}

/**
 * The top of a list of videos (a playlist, Watch later, liked videos): its picture large and
 * rounded, the name, a line about it, Play all and Shuffle, and whatever else [more] adds.
 */
@Composable
fun ListHeader(
    cover: String, title: String, line: String, enabled: Boolean, play: () -> Unit, shuffle: () -> Unit,
    /** the panel down the left of a wide window (see [SplitList]) */
    panel: Boolean = false,
    more: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    if (panel) {
        // as YouTube's website: a tall card with the cover's colours, soft, behind the cover and the words
        Box(Modifier.fillMaxSize().clip(Round(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
            Backdrop(cover.ifEmpty { null }, Modifier.matchParentSize())
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(Round(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                    if (cover.isNotEmpty()) Img(cover, Modifier.fillMaxSize())
                    else Icon(Sym.PlaylistPlay.outline, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 20.dp))
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    PillButton(tr("Play all"), Sym.PlayArrow.fill, filled = true, enabled = enabled, modifier = Modifier.weight(1f), height = 48.dp, shape = JoinLeft, onClick = play)
                    PillButton(tr("Shuffle"), Sym.Shuffle.fill, enabled = enabled, modifier = Modifier.weight(1f), height = 48.dp, shape = JoinRight, onClick = shuffle)
                }
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { more() }
            }
        }
        return
    }
    // a phone, as YouTube's app: the cover's colours soft behind the whole header, fading into the page
    Box(Modifier.fillMaxWidth()) {
    if (LocalCompact.current && cover.isNotEmpty()) {
        Backdrop(cover, Modifier.matchParentSize())
        Box(Modifier.matchParentSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(
            0.5f to androidx.compose.ui.graphics.Color.Transparent, 1f to MaterialTheme.colorScheme.surface)))
    }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp)) {
        val wide = maxWidth > 700.dp
        val pic: @Composable (Modifier) -> Unit = { m ->
            Box(m.aspectRatio(16f / 9f).clip(Round(20.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                if (cover.isNotEmpty()) Img(cover, Modifier.fillMaxSize())
                else Icon(Sym.PlaylistPlay.outline, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val words: @Composable () -> Unit = {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            // narrow: the two buttons share the width, as YouTube's app
            Row(Modifier.padding(top = 14.dp).then(if (wide) Modifier else Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                PillButton(tr("Play all"), Sym.PlayArrow.fill, filled = true, enabled = enabled, onClick = play, height = 48.dp, shape = JoinLeft, modifier = if (wide) Modifier else Modifier.weight(1f))
                PillButton(tr("Shuffle"), Sym.Shuffle.fill, enabled = enabled, onClick = shuffle, height = 48.dp, shape = JoinRight, modifier = if (wide) Modifier else Modifier.weight(1f))
            }
            androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { more() }
        }
        if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
            pic(Modifier.width(360.dp))
            Column(Modifier.weight(1f).padding(start = 24.dp)) { words() }
        } else Column {
            pic(Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            words()
        }
    }
    }
}

/**
 * A playlist's page: on a wide window the cover, title and buttons stay in a panel on the left while
 * the videos scroll on the right, as on YouTube's website; narrower, the header scrolls away at the
 * top of the list. [list] gets whether it should put the header in itself.
 */
@Composable
fun SplitList(side: @Composable () -> Unit, list: @Composable (headerInList: Boolean) -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = maxWidth
        if (w > 1000.dp && !LocalPlatform.current.tv) Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(minOf(400.dp, w * 0.34f)).fillMaxHeight().padding(start = 16.dp, top = 8.dp, bottom = 16.dp)) { side() }
            Box(Modifier.weight(1f).fillMaxHeight()) { list(false) }
        } else list(true)
    }
}

/**
 * The web's cardIn: a card rises 16dp into place, fades in and grows to its size, the first dozen one
 * after another (30 ms apart), each card once (seen holds the ones that have arrived). Not on a TV.
 */
@Composable
fun Modifier.arrive(key: Any, order: Int, seen: MutableSet<Any>): Modifier {
    val platform = LocalPlatform.current
    if (platform.tv || !Moving.extras) return this
    val fresh = remember(key) {
        // the time the list first showed, kept in the same set
        if (seen.none { it is ArriveStart }) seen.add(ArriveStart(Sys.nowMs()))
        seen.add(key)
    }
    if (!fresh) return this
    // with a mouse, only the cards the page opens with come in this way; the ones the wheel brings are simply
    // there, as on a web page (cards rising under a turning wheel looked like a phone)
    if (!platform.touch) {
        val start = seen.firstNotNullOfOrNull { it as? ArriveStart }?.at ?: 0L
        if (remember(key) { Sys.nowMs() - start } > ARRIVE_FIRST_MS) return this
    }
    val a = remember(key) { Animatable(0f) }
    LaunchedEffect(key) {
        if (order in 1..11) delay(order * 30L)
        a.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 260f))
    }
    return graphicsLayer {
        alpha = a.value
        translationY = (1f - a.value) * 16.dp.toPx()
        val s = 0.985f + 0.015f * a.value
        scaleX = s; scaleY = s
    }
}

/** when a list's first cards arrived (Modifier.arrive) */
private data class ArriveStart(val at: Long)

/** with a mouse, cards that show up this long after the list opened (scrolled to) don't animate */
private const val ARRIVE_FIRST_MS = 1500L

@Composable
fun Narrow(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 900.dp).fillMaxWidth()) { content() }
    }
}


// ---------------------------------------------------------------------- the looks (Settings → Design)

/** the kind of card an item becomes: lists reuse a scrolled-away card only for one of the same kind, which keeps scrolling smooth */
fun kindOf(it: Item): Int = when (it) { is Video -> if (it.short) 1 else 0; is Channel -> 2; else -> 3 }
