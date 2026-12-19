package app.tubehaus.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.shape.CircleShape
import app.tubehaus.engine.Details
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Paint
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.floor
import kotlin.math.pow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollDispatcher
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Velocity
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Channel
import app.tubehaus.engine.Comment
import app.tubehaus.engine.Playlist
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.launch

/** The comments with a title and a close button: under the video on a phone, beside it in full screen. */
@Composable
fun CommentsPanel(app: AppState, token: String, info: Details? = app.playback.details, handle: Modifier = Modifier, list: androidx.compose.foundation.lazy.LazyListState? = null, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        // a phone: a small grip on top, as YouTube's sheet; the header drags the panel down
        if (handle != Modifier) Box(Modifier.fillMaxWidth().then(handle).padding(top = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).clip(Round(2.dp)).background(MaterialTheme.colorScheme.outline))
        }
        Row(Modifier.fillMaxWidth().then(handle).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // YouTube's count takes in the replies, which sit under their comments: said so, or the list looks short
            val count = info?.takeIf { it.commentsToken == token }?.commentsCount?.takeIf { it.isNotEmpty() }?.let { "$it · " + tr("incl. replies") } ?: ""
            Text(tr("Comments"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
            Text(count, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp).weight(1f))
            IconButton(onClick = onClose) { Icon(Sym.Close.fill, tr("Close")) }
        }
        HorizontalDivider()
        Comments(app, token, info, list)
    }
}

/** A scrolling list of comments that loads the next page by itself when you reach the end. */
@Composable
internal fun Comments(app: AppState, token: String, info: Details? = app.playback.details, list: androidx.compose.foundation.lazy.LazyListState? = null) {
    // "Top" and "Newest", as YouTube offers them; each is its own list
    val sorts = info?.takeIf { it.commentsToken == token }?.commentSorts ?: emptyList()
    var sorted by remember(token) { mutableStateOf(token) }
    val pager = rememberPager(sorted, { YouTube.comments(sorted) }, { YouTube.comments(it) })
    // a TV hands in the list's state: its remote scrolls it with up and down (TvWatch)
    LazyColumn(Modifier.fillMaxSize(), state = list ?: rememberLazyListState()) {
        if (sorts.size > 1) item("sorts") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                sorts.forEachIndexed { i, (title, t) ->
                    val on = if (sorted == token) i == 0 else sorted == t
                    Chip(on, onClick = { sorted = if (i == 0) token else t }, label = title)
                }
            }
        }
        if (pager.items.isEmpty() && pager.loading) items(6) { BoneComment() }
        if (pager.items.isEmpty() && pager.started && !pager.loading) item { Empty(tr("No comments")) }
        items(pager.items, key = { "c" + it.id }) { Box(Modifier.animateItem().arrive(it.id, pager.items.indexOf(it), Arrivals.of("c:" + sorted))) { CommentView(app, it) } }
        if (pager.next != null) item("more") {
            // reaching the end asks for the next page (again after a page that brought nothing new)
            LaunchedEffect(pager.items.size, pager.next) { pager.loadMore() }
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
        } else if (pager.failed != null) item("retry") {
            // a page that didn't load doesn't end the comments: scrolled to the end, it's asked for again by itself,
            // a little later each time (no button to press)
            var tries by remember(sorted) { mutableStateOf(0) }
            LaunchedEffect(pager.failed) {
                if (tries >= 6) return@LaunchedEffect
                kotlinx.coroutines.delay(800L shl tries.coerceAtMost(4))
                tries++
                pager.retry()
            }
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                if (tries < 6) CircularProgressIndicator(Modifier.size(24.dp))
                else Text(tr("Couldn't load this"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // the first page didn't come: asked for again by itself too
        if (pager.items.isEmpty() && pager.error != null && !pager.loading) item("again") {
            var tries by remember(sorted) { mutableStateOf(0) }
            LaunchedEffect(pager.error, tries) {
                if (tries >= 5) return@LaunchedEffect
                kotlinx.coroutines.delay(1000L shl tries); tries++; pager.load()
            }
            if (tries >= 5) Empty(tr("Couldn't load this"))
            else Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
        }
    }
}

/** big: phones show related videos as full-width cards, wide screens as rows with larger pictures */
internal fun LazyListScope.related(app: AppState, big: Boolean, thumb: Dp = 200.dp, heading: Boolean = false) {
    val pb = app.playback
    val queue = pb.queue
    // the list that is playing (a playlist, a Mix, your queue) gets a box of its own above the related videos
    val boxed = queue.isNotEmpty() || pb.list.size > 1 && pb.list.any { it.id == pb.video?.id }
    if (boxed) item(key = "list") { ListBox(app, thumb, if (big) 360.dp else 520.dp) }
    if (app.store.settings.value.hideRelated) return
    // a phone's list under the video starts with its name, so it reads apart from the video's own details
    // with YouTube's Autoplay switch beside it: whether the first of these plays when the video ends
    if (heading && !boxed) item(key = "upnext") {
        val set by app.store.settings.state.collectAsState()
        Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SectionTitle(tr("Up next")) }
            if (!set.calm) {
                Text(tr("Autoplay"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
                androidx.compose.material3.Switch(set.autoplay, { on -> app.store.settings.update { it.copy(autoplay = on) } },
                    modifier = Modifier.graphicsLayer { scaleX = 0.8f; scaleY = 0.8f })
            }
        }
    }
    val d = pb.details ?: run {
        // the watch page didn't load, also after YouTube's own retries: a tap asks again, instead of grey rows for good
        if (pb.detailsFailed) item(key = "pagefailed") {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                TextButton(onClick = { pb.reloadDetails() }) { Text(tr("Try again")) }
            }
        } else items(4) { BoneVideo(big, thumb) }
        return
    }
    val pages = pb.related
    val hidden = app.store.taste.value.hiddenChannels.toSet()
    items((pages?.items ?: d.related).filter { !(app.noShorts && it is Video && it.short) && !(it is Video && it.channelId in hidden) }, key = { "r" + it.id }, contentType = { kindOf(it) }) {
        when (it) {
            is Video -> if (big) VideoCard(it, app) else VideoRow(it, app, thumbWidth = thumb)
            is Playlist -> PlaylistRow(it, app)
            is Channel -> ChannelRow(it, app)
        }
    }
    // reaching the end asks for the next page: on the app's scope, so scrolling away doesn't end the list
    if (pages?.next != null) item("relatedmore") {
        LaunchedEffect(pages.items.size, pages.next) { app.scope.launch { pages.loadMore() } }
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
    }
}

/** A card under the buttons: "Comments" and two lines of the first one; a tap opens them all. */
@Composable
internal fun CommentsTeaser(token: String, count: String = "", open: () -> Unit) {
    val pager = rememberPager(token, { YouTube.comments(token) }, { YouTube.comments(it) })
    // the top comments take turns in the card, each sliding up in place of the last, as YouTube's teaser does
    val top = pager.items.take(5).filter { it.text.isNotBlank() }
    var turn by remember(token) { mutableStateOf(0) }
    val calmTv = LocalPlatform.current.tv
    LaunchedEffect(token, top.size) {
        if (calmTv) return@LaunchedEffect
        while (top.size > 1) { kotlinx.coroutines.delay(5000); turn = (turn + 1) % top.size }
    }
    val first = top.getOrNull(turn.coerceAtMost((top.size - 1).coerceAtLeast(0))) ?: pager.items.firstOrNull()
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(Round(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(Round(20.dp), onClick = open).padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        // "Comments 1.2K", as YouTube's, and an arrow: the whole card opens them
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Comments"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            if (count.isNotEmpty()) Text(count, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
            Spacer(Modifier.weight(1f))
            Icon(Sym.KeyboardArrowDown.outline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (first != null) androidx.compose.animation.AnimatedContent(first, transitionSpec = {
            (androidx.compose.animation.slideInVertically(spring(0.85f, 260f)) { it / 2 } + androidx.compose.animation.fadeIn(tween(Motion.MEDIUM)))
                .togetherWith(androidx.compose.animation.slideOutVertically(tween(Motion.SHORT)) { -it / 2 } + androidx.compose.animation.fadeOut(tween(Motion.SHORT)))
                .using(androidx.compose.animation.SizeTransform(clip = true))
        }, contentKey = { it.id }, label = "teaser") { one ->
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(one.avatar, 28)
                Text(one.text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 10.dp))
            }
        } else if (pager.loading) Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            // a stand-in line while the first comment loads, so the card doesn't jump
            Box(Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest))
            Box(Modifier.padding(start = 10.dp).fillMaxWidth(0.7f).height(12.dp).clip(Round(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
        }
    }
}


@Composable
internal fun CommentView(app: AppState, c: Comment, reply: Boolean = false) {
    var showReplies by remember { mutableStateOf(false) }
    val calm = app.store.settings.value.calm
    val line = MaterialTheme.colorScheme.outlineVariant
    // the comment and its replies one under the other, whatever the list wraps it in (a Box stacked them)
    Column(Modifier.fillMaxWidth().animateContentSize(spring(0.9f, Spring.StiffnessMediumLow))) {
    // a reply hangs off its comment by a thin line: down the left, then a curve into its picture
    Row(Modifier.fillMaxWidth().then(if (reply) Modifier.drawBehind {
        val x = 30.dp.toPx(); val y = 8.dp.toPx() + 13.dp.toPx(); val r = 10.dp.toPx(); val w = 1.5.dp.toPx()
        drawLine(line, androidx.compose.ui.geometry.Offset(x, 0f), androidx.compose.ui.geometry.Offset(x, size.height), w)
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(x, y - r); quadraticTo(x, y, x + r, y); lineTo(52.dp.toPx() - 4.dp.toPx(), y)
        }
        drawPath(path, line, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
    } else Modifier).padding(start = if (reply) 52.dp else 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)) {
        Avatar(c.avatar, if (reply) 26 else 36, Modifier.clickable { if (c.channelId.isNotEmpty()) app.go(Screen.Channel(c.channelId, c.author)) })
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            // pinned by the channel: said above the name, as YouTube
            if (c.pinned && !reply) Text("📌 " + tr("Pinned"), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 2.dp))
            // as YouTube: the name in the text colour, the time after it in grey; the video's own channel in a grey pill
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.author, style = MaterialTheme.typography.bodySmall, fontWeight = if (c.byCreator) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).then(if (c.byCreator) Modifier.clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 1.dp) else Modifier))
                if (c.published.isNotEmpty()) Text(c.published, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(start = 4.dp))
            }
            val translated = app.translations.shownText(c.id)
            // as YouTube: a time like 3:25 jumps there in the video, addresses and #tags open
            SelectionContainer { LinkedText(translated ?: c.text, app, style = MaterialTheme.typography.bodyMedium, onTime = { t -> app.player.seekTo(t * 1000L) }) }
            // as YouTube: Translate and the likes right under the text, then the replies as a small blue
            // button with an arrow that turns when they open (a full-height text button left a gap above)
            val lang = L.lang
            val canTr = app.platform.canTranslate && remember(c.text, lang) { !needsNoTranslation(c.text, lang) }
            val likes = !calm && c.likes.isNotEmpty()
            if (canTr || likes) Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (canTr) {
                    val scope = rememberQuietScope()
                    val busy = app.translations.busy(c.id)
                    // plain text, not a TextButton: its minimum width would push the word off the comment's left edge
                    Text(
                        tr(when { busy -> "Translating…"; translated != null -> "Show original"; else -> "Translate" }),
                        style = MaterialTheme.typography.labelLarge, color = Blue,
                        modifier = Modifier
                            .clickable(enabled = !busy) { scope.launch { app.translations.toggle(app.platform, c.id, c.text, lang, app::toast) } }
                            .padding(vertical = 4.dp),
                    )
                    if (likes) Spacer(Modifier.width(16.dp))
                }
                if (likes) {
                    Icon(Sym.ThumbUp.outline, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(c.likes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp))
                }
            }
            // a thread YouTube only says "View replies" for (no number) has replies too
            if (c.repliesToken != null) {
                val turn by androidx.compose.animation.core.animateFloatAsState(if (showReplies) -90f else 90f, tween(Motion.SHORT))
                Row(
                    Modifier.padding(top = 4.dp).clip(Round(18.dp)).clickable { showReplies = !showReplies }
                        .padding(start = 4.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Sym.ChevronRight.outline, null, Modifier.size(18.dp).graphicsLayer { rotationZ = turn }, tint = Blue)
                    Text(if (c.replies > 0) tr("{n} replies").replace("{n}", "${c.replies}") else tr("View replies"), color = Blue, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
    if (showReplies && c.repliesToken != null) {
        val pager = rememberPager(c.repliesToken, { YouTube.comments(c.repliesToken) }, { YouTube.comments(it) })
        val scope = rememberQuietScope()
        for (r in pager.items) CommentView(app, r, reply = true)
        if (pager.loading) Busy()
        // the rest of the replies come by themselves, page after page, while the thread is open
        if (pager.next != null) LaunchedEffect(pager.items.size, pager.next) { scope.launch { pager.loadMore() } }
        if (pager.failed != null) LaunchedEffect(pager.failed) { kotlinx.coroutines.delay(1500); pager.retry() }
    }
    }
}


// ---------------------------------------------------------------------- the phone's watch sheet

/** a header icon with its [name] on hover (a long press on a touch screen) */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Named(name: String, content: @Composable () -> Unit) {
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(name) } }, rememberTooltipState()) { content() }
}

/**
 * The list that is playing, in a box of its own at the top of the side list, as YouTube shows a playlist or Mix
 * beside the video: its name, where in it you are, the videos already played above the one playing (marked ▶) and
 * the ones still to come, scrolling inside the box. The related videos follow below it, so the two don't mix.
 * The header folds the box away (it then says what plays next).
 */
@Composable
private fun ListBox(app: AppState, thumb: Dp, maxHeight: Dp) {
    val pb = app.playback
    val cur = pb.video ?: return
    val queue = pb.queue
    val c = MaterialTheme.colorScheme
    // played: the list's videos before the one playing that aren't to come again
    val played = (if (pb.list.any { it.id == cur.id }) pb.list.takeWhile { it.id != cur.id } else emptyList())
        .filter { p -> queue.none { it.id == p.id } }
    val all = played + cur + queue
    // Settings → Display → Neon frame: the playing one in its frame of light, or (off) just tinted
    val neon = !app.store.settings.state.collectAsState().value.noNeon
    // saved, not just remembered: the page drops the box when it scrolls it away and makes it again when it comes back
    var open by rememberSaveable { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    val shape = Round(12.dp)
    val state = rememberLazyListState()
    val scope = rememberQuietScope()
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(shape).border(1.dp, c.outlineVariant, shape)) {
        // the header in a box colour of its own (the description's), as YouTube's: it sets the box apart from the page
        Row(Modifier.fillMaxWidth().background(c.surfaceContainer).clickable { open = !open }.padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(pb.listTitle.ifEmpty { tr(if (pb.ownQueue) "Queue" else "Up next") }, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // where you are and how long it all is, as YouTube's box says it; folded: what plays next
                val total = all.sumOf { it.lengthSec.coerceAtLeast(0) }
                val where = "${played.size + 1} / ${all.size}" + (if (total > 0) " · " + duration(total) else "")
                Text(if (open) where else queue.firstOrNull()?.let { tr("Next") + ": " + it.title } ?: where,
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (open) {
                // "Reset": back to the video playing, scrolled to as a new one is (it near the top, the one before it
                // in view); the list may have been scrolled far from it. The video goes on as it is
                Named(tr("Reset")) {
                    IconButton(onClick = { scope.launch { state.animateScrollToItem((played.size - 1).coerceAtLeast(0)) } }) {
                        Icon(Sym.Refresh.outline, tr("Reset"), tint = c.onSurfaceVariant)
                    }
                }
                // "Repeat playlist" (#91): after the last video the list starts again
                Named(tr("Repeat playlist")) {
                    IconButton(onClick = { pb.loopList = !pb.loopList }) {
                        Icon(if (pb.loopList) Sym.Repeat.fill else Sym.Repeat.outline, tr("Repeat playlist"),
                            tint = if (pb.loopList) c.primary else c.onSurfaceVariant)
                    }
                }
                if (queue.size > 1) Named(tr("Shuffle")) {
                    IconButton(onClick = { pb.shuffleQueue() }) { Icon(Sym.Shuffle.outline, tr("Shuffle"), tint = c.onSurfaceVariant) }
                }
                // keep it: the list as a playlist of your own
                Named(tr("Save as playlist")) {
                    IconButton(onClick = { saving = true }) { Icon(Sym.LibraryAdd.outline, tr("Save as playlist"), tint = c.onSurfaceVariant) }
                }
                if (pb.ownQueue) Named(tr("Clear queue")) {
                    IconButton(onClick = { pb.clearQueue(); app.toast(tr("Queue cleared")) }) {
                        Icon(Sym.Close.outline, tr("Clear queue"), tint = c.onSurfaceVariant)
                    }
                }
            }
            Icon(if (open) Sym.KeyboardArrowUp.outline else Sym.KeyboardArrowDown.outline, null,
                Modifier.padding(start = 4.dp, end = 12.dp).size(24.dp), tint = c.onSurfaceVariant)
        }
        if (saving) NameDialog(tr("Save as playlist"), pb.listTitle.ifEmpty { cur.title }.take(60), { saving = false }) { name ->
            val id = app.store.newPlaylist(name, all.firstOrNull())
            for (v in all.drop(1)) app.store.setInList(id, v, true)
            saving = false
            app.toast(tr("Saved to your playlists"), tr("Open")) { app.go(Screen.Local(id)) }
        }
        if (!open) return@Column
        // a new video playing: it comes near the top, with the one before it still in view; only then, so the
        // box coming back into view keeps the place it was scrolled to
        var placedFor by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(cur.id) {
            if (placedFor != cur.id) { state.scrollToItem((played.size - 1).coerceAtLeast(0)); placedFor = cur.id }
        }
        val latch = LocalWheelLatch.current
        val up = remember { NestedScrollDispatcher() }
        val wheel = remember(latch) { object : NestedScrollConnection {
            // the page has the wheel (the box slid under a pointer that stayed still): the page moves, not the box
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (latch?.box != false) return Offset.Zero
                up.dispatchPostScroll(Offset.Zero, available, source)
                return available
            }
            // the box has the wheel: what is left at its end stops here instead of moving the page
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
                if (latch?.box == true) available else Offset.Zero
            override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
                if (latch?.box == true) available else Velocity.Zero
        } }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = maxHeight).nestedScroll(wheel, up).let { m ->
            if (latch == null) m else m.pointerInput(latch) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        if (e.type != PointerEventType.Scroll) continue
                        val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                        if (dy == 0f) continue
                        val can = if (dy > 0) state.canScrollForward else state.canScrollBackward
                        // the wheel is free and the pointer is on the box: the box takes it if it can go that way
                        if (latch.choosing) { latch.box = can; latch.choosing = false }
                        // the box has it and is at its end: nothing moves until the pointer moves
                        if (latch.box == true && !can) e.changes.forEach { it.consume() }
                    }
                }
            }
        // a little room above and below: the frame's glow round the first or last row isn't cut off
        }.scrollBar(state), state = state, contentPadding = PaddingValues(top = 6.dp, bottom = 6.dp, end = BAR_ROOM)) {
            itemsIndexed(all, key = { i, v -> "$i/" + v.id }) { i, v ->
                // where in the queue: -1 is the one playing, below that the played ones
                val at = i - played.size - 1
                // the handle at the end drags a video to another place in the queue (#85); the menu moves it one step
                var dy by remember(v.id) { mutableStateOf(0f) }
                var rowH by remember { mutableStateOf(1) }
                Row(
                    Modifier.fillMaxWidth().onSizeChanged { rowH = it.height.coerceAtLeast(1) }
                        .zIndex(if (dy != 0f) 1f else if (at == -1 && neon) -1f else 0f).graphicsLayer { translationY = dy }
                        // the one playing: in a frame of neon light, with room round it for the frame (the picture used
                        // to stand on its line), its glow reaching under the rows beside it; Neon frame off: tinted
                        .then(if (at != -1) Modifier else if (neon) Modifier.neonFrame(app).padding(12.dp) else Modifier.background(c.primary.copy(alpha = 0.12f))),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // its number in the list, ▶ for the one playing
                    Box(Modifier.padding(start = 4.dp).width(24.dp), contentAlignment = Alignment.Center) {
                        if (at == -1) Icon(Sym.PlayArrow.fill, null, Modifier.size(18.dp), tint = if (neon) NEON_BAND else c.primary)
                        else Text("${i + 1}", style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, maxLines = 1)
                    }
                    Box(Modifier.weight(1f)) {
                        VideoRow(v, app, extra = if (at < 0) emptyList() else listOfNotNull(
                            (tr("Move up") to { pb.moveInQueue(v, at - 1) }).takeIf { at > 0 },
                            (tr("Move down") to { pb.moveInQueue(v, at + 1) }).takeIf { at < queue.lastIndex },
                            tr("Remove from queue") to { pb.unqueue(v) },
                        ), thumbWidth = minOf(thumb, 120.dp)) {
                            when {
                                at == -1 -> {}
                                // a played one again: the list goes on from it
                                at < -1 -> { pb.open(v, all.drop(i + 1)); app.stack[app.stack.size - 1] = Screen.Watch(v.id) }
                                else -> { pb.open(v, queue.dropWhile { it.id != v.id }.drop(1)); app.stack[app.stack.size - 1] = Screen.Watch(v.id) }
                            }
                        }
                    }
                    if (at >= 0 && queue.size > 1) Icon(Sym.DragHandle.outline, tr("Move up") + " / " + tr("Move down"), tint = c.onSurfaceVariant,
                        modifier = Modifier.size(44.dp).padding(10.dp).pointerInput(v.id, at, queue.size) {
                            detectVerticalDragGestures(
                                onDragEnd = { val to = at + kotlin.math.round(dy / rowH).toInt(); dy = 0f; if (to != at) pb.moveInQueue(v, to) },
                                onDragCancel = { dy = 0f },
                            ) { ch, d -> ch.consume(); dy += d }
                        })
                    else Spacer(Modifier.width(8.dp))
                }
            }
        }
    }
}

/**
 * Which list the mouse wheel moves while the list box is on the watch page, decided as a browser does: whatever
 * the pointer was over when it last moved. It keeps the wheel until the pointer moves again, so the box's list
 * stops at its end instead of handing the wheel to the page, and a page scrolled under a still pointer keeps the
 * wheel when the box slides under it. After a real move the next wheel turn chooses again: the box when the
 * pointer is on it and its list can still go that way, otherwise the page.
 */
internal class WheelLatch {
    /** true: the box has the wheel; false: the page; null: the next wheel turn chooses */
    var box: Boolean? = null
    /** this wheel turn chooses (the box, if the pointer is on it, makes the choice) */
    var choosing = false
    /** where the pointer was when the wheel was given */
    var at = Offset.Unspecified
}

internal val LocalWheelLatch = staticCompositionLocalOf<WheelLatch?> { null }

/** on the watch page's root, which doesn't move: a real pointer move frees the wheel; a free wheel turn goes to the page
 *  unless the list box under the pointer takes it (it hears the turn after this) */
internal fun Modifier.wheelLatch(latch: WheelLatch) = pointerInput(latch) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            val p = e.changes.firstOrNull()?.position ?: continue
            when (e.type) {
                // when the page moves under a still pointer Compose repeats the pointer's place: only a real move counts
                PointerEventType.Move -> if (latch.box != null && latch.at.isSpecified && (p - latch.at).getDistance() > 4.dp.toPx()) latch.box = null
                PointerEventType.Scroll -> {
                    latch.choosing = latch.box == null
                    if (latch.choosing) { latch.box = false; latch.at = p }
                }
                else -> {}
            }
        }
    }
}

// ---------------------------------------------------------------- the neon frame round the video playing
// Copied from the clip the user picked ("Dynamic Blue Neon Glowing Frame Animation Loop", 960x540, 10 s, 30 fps) by
// measuring its frames: where the light is along the frame, its colours, and how its glow falls off.

/** one lap of the lights: 10 s */
private const val NEON_LAP_NS = 10_000_000_000L
/** the glow's colour away from the line */
private val NEON_GLOW = Color(0xFF00A5D7)
private val NEON_BAND = Color(0xFF38BDDD)

/** a colour measured in the clip as light over the dark: the clip's wall taken off, the rest as a colour with its strength */
private fun neonLight(r: Int, g: Int, b: Int): Color {
    val rr = (r - 13).coerceAtLeast(0); val gg = (g - 19).coerceAtLeast(0); val bb = (b - 23).coerceAtLeast(0)
    val m = maxOf(rr, gg, bb, 1)
    return Color(rr * 255 / m, gg * 255 / m, bb * 255 / m, (m * 255 / 231).coerceAtMost(255))
}

// Four comets of light go round, each a quarter of the way: along one, from the end of the one ahead of it (0) to its
// own head (1), averaged over the clip's 400 comets: a dark notch, a thin dim cyan line that brightens and whitens
// over its first half, full to the head, which ends within its last hundredths.
private val NEON_U = floatArrayOf(0f, .01f, .02f, .03f, .05f, .07f, .10f, .12f, .18f, .24f, .30f, .36f, .42f, .48f, .54f, .60f, .66f, .72f, .78f, .84f, .95f, .96f, .97f, .98f, .99f)
/** the line's colour there */
private val NEON_LINE = arrayOf(
    neonLight(33, 143, 174), neonLight(10, 57, 77), neonLight(15, 30, 39), neonLight(18, 35, 45), neonLight(21, 54, 71),
    neonLight(25, 76, 98), neonLight(33, 107, 135), neonLight(41, 126, 158), neonLight(54, 171, 207), neonLight(70, 202, 238),
    neonLight(102, 220, 250), neonLight(132, 230, 252), neonLight(155, 235, 253), neonLight(173, 238, 254), neonLight(185, 241, 254),
    neonLight(194, 244, 254), neonLight(201, 244, 253), neonLight(207, 245, 254), neonLight(213, 247, 253), neonLight(215, 247, 254),
    neonLight(214, 247, 254), neonLight(212, 247, 254), neonLight(207, 246, 254), neonLight(192, 245, 254), neonLight(157, 239, 254),
)
/** how strong the glow is there (it rises later than the line and fades over a longer way round the head: the taper) */
private val NEON_GLOWS = floatArrayOf(.615f, .30f, .105f, .04f, .045f, .08f, .185f, .25f, .43f, .575f, .685f, .77f, .83f, .88f, .915f, .94f, .965f, .982f, .99f, 1f, .995f, .985f, .965f, .925f, .845f)
// a weak glow is also a narrow one: the wide glow goes with the strength to the power 2.5, a narrow one fills in
private val NEON_WIDE = Array(NEON_GLOWS.size) { Color.White.copy(alpha = NEON_GLOWS[it].pow(2.5f)) }
private val NEON_NARROW = Array(NEON_GLOWS.size) { val g = NEON_GLOWS[it]; Color.White.copy(alpha = g * (1f - g.pow(1.5f))) }

/** [table] at [u] of the way along a comet */
private fun neonAt(table: Array<Color>, u: Float): Color {
    var i = NEON_U.size - 1
    while (i > 0 && NEON_U[i] > u) i--
    val next = if (i == NEON_U.size - 1) 1f else NEON_U[i + 1]
    return lerp(table[i], table[(i + 1) % table.size], ((u - NEON_U[i]) / (next - NEON_U[i])).coerceIn(0f, 1f))
}

/**
 * The video playing, in the list box, in the clip's neon frame: the lights go round while the video plays, moved
 * about 30 times a second (the clip's own rate); paused, they stand still and nothing is redrawn.
 */
@Composable
private fun Modifier.neonFrame(app: AppState): Modifier {
    val playing by remember(app) { app.player.state.map { it.playing }.distinctUntilChanged() }.collectAsState(app.player.state.value.playing)
    // how far round the lights are, 0..1
    var turn by remember { mutableFloatStateOf(0.168f) }
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        val from = turn
        var start = -1L
        while (true) {
            withFrameNanos { t -> if (start < 0) start = t; turn = (from + ((t - start) % NEON_LAP_NS) / NEON_LAP_NS.toFloat()) % 1f }
            delay(30)
        }
    }
    return neonLights(MaterialTheme.colorScheme.background.luminance() < 0.5f) { turn }
}

/**
 * The frame itself, its lights [turn] of the way round (0..1); [dark]: on a dark page, where it has its dark panel.
 *
 * As the clip: a dark panel with a thin line of light on its edge, square-cornered, and the light's glow outside it
 * (wide where the line is at full strength, narrow where it is dim) with only a little inside, where the panel is
 * in its way. Drawn with rectangles and gradients on whole pixels (no blur: Android has that from 12 on only). The
 * glow is drawn at full strength into two layers, the wide one and the narrow one, and each is then left as strong
 * as the comets are along its edge (DstIn); the line is drawn over them in the comets' own colours.
 */
internal fun Modifier.neonLights(dark: Boolean, turn: () -> Float): Modifier = drawWithCache {
    // one pixel of the clip here: a little more than to scale, so the line and its glow stay readable on a small row
    val unit = 0.28f * density
    fun whole(v: Float) = maxOf(1f, kotlin.math.round(v))
    // the panel's edge, on whole pixels, so the pieces of glow meet without seams
    val inset = whole(10 * density)
    val l = inset
    val t = inset
    val r = size.width - inset
    val b = size.height - inset
    val w = r - l
    val h = b - t
    val line = whole(3f * unit)                                // the line's width, outside the panel's edge
    val wide = whole(57 * unit)                                // how far the wide glow reaches outside the line
    val narrow = whole(19 * unit)                              // the narrow one
    val inn = whole(25 * unit)                                 // the glow inside the panel
    if (w < 4 * inn || h < 2 * inn + 2) return@drawWithCache onDrawWithContent { drawContent() }
    // the line's outer edge
    val outL = l - line
    val outT = t - line
    val outR = r + line
    val outB = b + line

    // a glow's strength by its distance from the line, measured in the clip's pixels
    fun fall(reach: Float, vararg at: Pair<Float, Color>) = Array(at.size) { (at[it].first * unit / reach).coerceIn(0f, 1f) to at[it].second }
    fun glow(a: Float) = NEON_GLOW.copy(alpha = a)
    val fallWide = fall(wide, 0f to Color(0xFF96E1F5), 1f to Color(0xFF84D5F1), 3f to Color(0xFF39BDDF), 5f to glow(.93f), 7f to glow(.84f), 9f to glow(.71f),
        11f to glow(.62f), 13f to glow(.54f), 15f to glow(.43f), 17f to glow(.38f), 19f to glow(.33f), 23f to glow(.25f), 27f to glow(.185f),
        33f to glow(.12f), 41f to glow(.065f), 49f to glow(.03f), 57f to glow(0f))
    val fallNarrow = fall(narrow, 0f to glow(1f), 1f to glow(.87f), 2f to glow(.69f), 3f to glow(.55f), 5f to glow(.35f), 7f to glow(.22f),
        9f to glow(.14f), 12f to glow(.07f), 15f to glow(.035f), 19f to glow(0f))
    val fallIn = fall(inn, 0f to glow(.9f), 1f to glow(.8f), 3f to glow(.6f), 5f to glow(.36f), 7f to glow(.25f), 9f to glow(.18f), 11f to glow(.12f),
        13f to glow(.10f), 15f to glow(.075f), 19f to glow(.045f), 25f to glow(0f))
    // the four sides' glow outside the line (top, right, bottom, left) and round its corners (clockwise from the top left)
    fun sides(f: Array<Pair<Float, Color>>, reach: Float) = listOf(
        Brush.verticalGradient(*f, startY = outT, endY = outT - reach), Brush.horizontalGradient(*f, startX = outR, endX = outR + reach),
        Brush.verticalGradient(*f, startY = outB, endY = outB + reach), Brush.horizontalGradient(*f, startX = outL, endX = outL - reach))
    fun rounds(f: Array<Pair<Float, Color>>, reach: Float) =
        listOf(Offset(outL, outT), Offset(outR, outT), Offset(outR, outB), Offset(outL, outB)).map { Brush.radialGradient(*f, center = it, radius = reach) }
    val wideSides = sides(fallWide, wide)
    val wideRounds = rounds(fallWide, wide)
    val narrowSides = sides(fallNarrow, narrow)
    val narrowRounds = rounds(fallNarrow, narrow)
    val inSides = listOf(
        Brush.verticalGradient(*fallIn, startY = t, endY = t + inn), Brush.horizontalGradient(*fallIn, startX = r, endX = r - inn),
        Brush.verticalGradient(*fallIn, startY = b, endY = b - inn), Brush.horizontalGradient(*fallIn, startX = l, endX = l + inn))
    val layer = Paint()
    // on a light page the line's white-hot colours wouldn't show: one cyan, as strong as the line is there
    val lineTint = if (dark) null else ColorFilter.tint(Color(0xFF0A94C2))

    // the way round the panel's edge, clockwise from its top left corner; a comet is a quarter of it
    val len = 2 * (w + h)
    val q = len / 4
    val from = listOf(Offset(l, t), Offset(r, t), Offset(r, b), Offset(l, b))        // where each side starts
    val starts = floatArrayOf(0f, w, w + h, 2 * w + h, len)

    onDrawWithContent {
        val head = turn() * len
        fun along(s: Float): Float { val u = (s - head) / q; return u - floor(u) }
        // one side's comets as a gradient along it: [table] says what a comet is like from its tail to its head
        fun side(i: Int, table: Array<Color>): Brush {
            val s0 = starts[i]
            val s1 = starts[i + 1]
            val colors = ArrayList<Color>(56)
            val stops = ArrayList<Float>(56)
            fun stop(s: Float, c: Color) { stops += ((s - s0) / (s1 - s0)).coerceIn(0f, 1f); colors += c }
            stop(s0, neonAt(table, along(s0)))
            var base = head + floor((s0 - head) / q) * q
            while (base < s1) {
                for (k in NEON_U.indices) { val s = base + NEON_U[k] * q; if (s > s0 && s < s1) stop(s, table[k]) }
                base += q
            }
            stop(s1, neonAt(table, along(s1)))
            return ShaderBrush(LinearGradientShader(from[i], from[(i + 1) % 4], colors, stops))
        }
        // the ring outside the line, [reach] wide: its four sides and its four corners, without a pixel in two of them
        fun outside(reach: Float, sides: List<Brush>, rounds: List<Brush>, blend: BlendMode) {
            drawRect(sides[0], Offset(outL, outT - reach), Size(outR - outL, reach), blendMode = blend)
            drawRect(sides[1], Offset(outR, outT), Size(reach, outB - outT), blendMode = blend)
            drawRect(sides[2], Offset(outL, outB), Size(outR - outL, reach), blendMode = blend)
            drawRect(sides[3], Offset(outL - reach, outT), Size(reach, outB - outT), blendMode = blend)
            drawRect(rounds[0], Offset(outL - reach, outT - reach), Size(reach, reach), blendMode = blend)
            drawRect(rounds[1], Offset(outR, outT - reach), Size(reach, reach), blendMode = blend)
            drawRect(rounds[2], Offset(outR, outB), Size(reach, reach), blendMode = blend)
            drawRect(rounds[3], Offset(outL - reach, outB), Size(reach, reach), blendMode = blend)
        }
        // the ring inside the panel's edge
        fun inside(sides: List<Brush>, blend: BlendMode) {
            drawRect(sides[0], Offset(l, t), Size(w, inn), blendMode = blend)
            drawRect(sides[2], Offset(l, b - inn), Size(w, inn), blendMode = blend)
            drawRect(sides[1], Offset(r - inn, t + inn), Size(inn, h - 2 * inn), blendMode = blend)
            drawRect(sides[3], Offset(l, t + inn), Size(inn, h - 2 * inn), blendMode = blend)
        }
        fun corners(table: Array<Color>) = List(4) { SolidColor(neonAt(table, along(starts[it]))) }

        // the dark panel the light comes from behind (a light page keeps its own)
        if (dark) drawRect(Color.Black.copy(alpha = 0.4f), Offset(l, t), Size(w, h))
        val canvas = drawContext.canvas
        // the wide glow, and the glow inside: all the way round at full strength, then as strong as the comets are
        val wideLights = List(4) { side(it, NEON_WIDE) }
        canvas.saveLayer(Rect(outL - wide, outT - wide, outR + wide, outB + wide), layer)
        outside(wide, wideSides, wideRounds, BlendMode.SrcOver)
        inside(inSides, BlendMode.SrcOver)
        outside(wide, wideLights, corners(NEON_WIDE), BlendMode.DstIn)
        inside(wideLights, BlendMode.DstIn)
        canvas.restore()
        // the narrow glow, which is all a dim stretch of line has
        canvas.saveLayer(Rect(outL - narrow, outT - narrow, outR + narrow, outB + narrow), layer)
        outside(narrow, narrowSides, narrowRounds, BlendMode.SrcOver)
        outside(narrow, List(4) { side(it, NEON_NARROW) }, corners(NEON_NARROW), BlendMode.DstIn)
        canvas.restore()
        // the line, in the comets' own colours (the top and bottom take the corners)
        val lines = List(4) { side(it, NEON_LINE) }
        drawRect(lines[0], Offset(outL, outT), Size(outR - outL, line), colorFilter = lineTint)
        drawRect(lines[2], Offset(outL, b), Size(outR - outL, line), colorFilter = lineTint)
        drawRect(lines[1], Offset(r, t), Size(line, h), colorFilter = lineTint)
        drawRect(lines[3], Offset(outL, t), Size(line, h), colorFilter = lineTint)
        drawContent()
    }
}
