package app.tubehaus.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.runtime.rememberCoroutineScope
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
            Box(Modifier.size(width = 36.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.outline))
        }
        Row(Modifier.fillMaxWidth().then(handle).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // YouTube's count takes in the replies, which sit under their comments: said so, or the list looks short
            val count = info?.takeIf { it.commentsToken == token }?.commentsCount?.takeIf { it.isNotEmpty() }?.let { "$it · " + tr("incl. replies") } ?: ""
            Text(tr("Comments"), style = MaterialTheme.typography.titleMedium)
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
    LazyColumn(Modifier.fillMaxSize(), state = list ?: androidx.compose.foundation.lazy.rememberLazyListState()) {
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
        items(pager.items, key = { "c" + it.id }) { CommentView(app, it) }
        if (pager.next != null) item("more") {
            // reaching the end asks for the next page
            LaunchedEffect(pager.items.size) { pager.loadMore() }
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
        }
    }
}

/** big: phones show related videos as full-width cards, wide screens as rows with larger pictures */
internal fun LazyListScope.related(app: AppState, big: Boolean, thumb: Dp = 200.dp, heading: Boolean = false) {
    val pb = app.playback
    val queue = pb.queue
    // a playlist opened in its middle, or played on: the videos before this one, folded, so they can be played again
    val passed = pb.passed
    if (passed.isNotEmpty()) {
        item(key = "passed") {
            var open by remember(pb.round) { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Earlier in this list") + " (${passed.size})", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(if (open) Sym.KeyboardArrowUp.outline else Sym.KeyboardArrowDown.outline, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open) Column { for (v in passed) VideoRow(v, app, thumbWidth = minOf(thumb, 168.dp)) { pb.playFromList(v) } }
        }
    }
    if (queue.isNotEmpty()) {
        item {
            var saving by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle(tr("Up next"))
                    // how many and how long, as YouTube's queue says it
                    val total = queue.sumOf { it.lengthSec.coerceAtLeast(0) }
                    Text(tr("{n} videos").replace("{n}", "${queue.size}") + (if (total > 0) " · " + duration(total) else ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp))
                }
                // "Repeat playlist" (#91): after the last video the list starts again
                IconButton(onClick = { pb.loopList = !pb.loopList }) {
                    Icon(if (pb.loopList) Sym.Repeat.fill else Sym.Repeat.outline, tr("Repeat playlist"),
                        tint = if (pb.loopList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (queue.size > 1) IconButton(onClick = { pb.shuffleQueue() }) {
                    Icon(Sym.Shuffle.outline, tr("Shuffle"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // keep it: the queue as a playlist of your own
                IconButton(onClick = { saving = true }) { Icon(Sym.LibraryAdd.outline, tr("Save as playlist"), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (pb.ownQueue) IconButton(onClick = { pb.clearQueue(); app.toast(tr("Queue cleared")) }, modifier = Modifier.padding(end = 4.dp)) {
                    Icon(Sym.Close.outline, tr("Clear queue"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (saving) NameDialog(tr("Save as playlist"), pb.video?.title?.take(60) ?: "", { saving = false }) { name ->
                val list = listOfNotNull(pb.video) + queue.filter { it.id != pb.video?.id }
                val id = app.store.newPlaylist(name, list.firstOrNull())
                for (v in list.drop(1)) app.store.setInList(id, v, true)
                saving = false
                app.toast(tr("Saved to your playlists"), tr("Open")) { app.go(Screen.Local(id)) }
            }
        }
        items(queue, key = { "q" + it.id }) { v ->
            // the handle at the end drags a video to another place in the queue (#85); the menu moves it one step
            val at = queue.indexOfFirst { it.id == v.id }
            var dy by remember(v.id) { mutableStateOf(0f) }
            var rowH by remember { mutableStateOf(1) }
            Row(
                Modifier.fillMaxWidth().onSizeChanged { rowH = it.height.coerceAtLeast(1) }
                    .zIndex(if (dy != 0f) 1f else 0f).graphicsLayer { translationY = dy },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    VideoRow(v, app, extra = listOfNotNull(
                        (tr("Move up") to { pb.moveInQueue(v, at - 1) }).takeIf { at > 0 },
                        (tr("Move down") to { pb.moveInQueue(v, at + 1) }).takeIf { at < queue.lastIndex },
                        tr("Remove from queue") to { pb.unqueue(v) },
                    ), thumbWidth = minOf(thumb, 168.dp)) { pb.open(v, queue.dropWhile { it.id != v.id }.drop(1)); app.stack[app.stack.size - 1] = Screen.Watch(v.id) }
                }
                if (queue.size > 1) Icon(Sym.DragHandle.outline, tr("Move up") + " / " + tr("Move down"), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(44.dp).padding(10.dp).pointerInput(v.id, at, queue.size) {
                        detectVerticalDragGestures(
                            onDragEnd = { val to = at + kotlin.math.round(dy / rowH).toInt(); dy = 0f; if (to != at) pb.moveInQueue(v, to) },
                            onDragCancel = { dy = 0f },
                        ) { ch, d -> ch.consume(); dy += d }
                    })
            }
        }
    }
    if (app.store.settings.value.hideRelated) return
    // a phone's list under the video starts with its name, so it reads apart from the video's own details
    if (heading && queue.isEmpty()) item(key = "upnext") { SectionTitle(tr("Up next")) }
    val d = pb.details ?: run { items(4) { BoneVideo(big, thumb) }; return }
    val hidden = app.store.taste.value.hiddenChannels.toSet()
    items(d.related.filter { !(app.noShorts && it is Video && it.short) && !(it is Video && it.channelId in hidden) }, key = { "r" + it.id }, contentType = { kindOf(it) }) {
        when (it) {
            is Video -> if (big) VideoCard(it, app) else VideoRow(it, app, thumbWidth = thumb)
            is Playlist -> PlaylistRow(it, app)
            is Channel -> ChannelRow(it, app)
        }
    }
}

/** A card under the buttons: "Comments" and two lines of the first one; a tap opens them all. */
@Composable
internal fun CommentsTeaser(token: String, count: String = "", open: () -> Unit) {
    val pager = rememberPager(token, { YouTube.comments(token) }, { YouTube.comments(it) })
    val first = pager.items.firstOrNull()
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .tvClickable(onClick = open).padding(12.dp),
    ) {
        // "Comments 1.2K", as YouTube's
        Row(verticalAlignment = Alignment.Bottom) {
            Text(tr("Comments"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            if (count.isNotEmpty()) Text(count, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
        }
        if (first != null) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(first.avatar, 24)
            Text(first.text, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 10.dp))
        }
    }
}


@Composable
internal fun CommentView(app: AppState, c: Comment, reply: Boolean = false) {
    var showReplies by remember { mutableStateOf(false) }
    val calm = app.store.settings.value.calm
    Row(Modifier.fillMaxWidth().padding(start = if (reply) 52.dp else 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)) {
        Avatar(c.avatar, if (reply) 24 else 32, Modifier.clickable { if (c.channelId.isNotEmpty()) app.go(Screen.Channel(c.channelId, c.author)) })
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            // as YouTube: the name in the text colour, the time after it in grey
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.author, style = MaterialTheme.typography.bodySmall, fontWeight = if (c.byCreator) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (c.published.isNotEmpty()) Text(c.published, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(start = 4.dp))
            }
            val translated = app.translations.shownText(c.id)
            SelectionContainer { Text(translated ?: c.text, style = MaterialTheme.typography.bodyMedium) }
            // as YouTube: Translate and the likes right under the text, then the replies as a small blue
            // button with an arrow that turns when they open (a full-height text button left a gap above)
            val lang = L.lang
            val canTr = app.platform.canTranslate && remember(c.text, lang) { !needsNoTranslation(c.text, lang) }
            val likes = !calm && c.likes.isNotEmpty()
            if (canTr || likes) Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (canTr) {
                    val scope = rememberCoroutineScope()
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
            if (c.replies > 0 && c.repliesToken != null) {
                val turn by androidx.compose.animation.core.animateFloatAsState(if (showReplies) -90f else 90f, tween(Motion.SHORT))
                Row(
                    Modifier.padding(top = 4.dp).clip(RoundedCornerShape(18.dp)).clickable { showReplies = !showReplies }
                        .padding(start = 4.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Sym.ChevronRight.outline, null, Modifier.size(18.dp).graphicsLayer { rotationZ = turn }, tint = Blue)
                    Text(tr("{n} replies").replace("{n}", "${c.replies}"), color = Blue, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
    if (showReplies && c.repliesToken != null) {
        val pager = rememberPager(c.repliesToken, { YouTube.comments(c.repliesToken) }, { YouTube.comments(it) })
        val scope = rememberCoroutineScope()
        for (r in pager.items) CommentView(app, r, reply = true)
        if (pager.loading) Busy()
        if (pager.next != null && !pager.loading) TextButton(onClick = { scope.launch { pager.loadMore() } }, modifier = Modifier.padding(start = 52.dp)) {
            Text(tr("More replies"))
        }
    }
}


// ---------------------------------------------------------------------- the phone's watch sheet
