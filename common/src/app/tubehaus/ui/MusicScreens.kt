package app.tubehaus.ui

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxHeight

import androidx.compose.ui.unit.sp

import app.tubehaus.engine.Sys

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.blur
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.CardMeta
import app.tubehaus.engine.AlbumPage
import app.tubehaus.engine.ArtistPage
import app.tubehaus.engine.Lyrics
import app.tubehaus.engine.Music
import app.tubehaus.engine.MusicCard
import app.tubehaus.engine.MusicResults
import app.tubehaus.engine.Song
import androidx.compose.material3.LinearProgressIndicator
import kotlinx.coroutines.async
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity

// ---------------------------------------------------------------------------------------------- pieces

/** a song's cover, square; a video's picture has black bars above and below, which are cut off */
@Composable
fun SongCover(s: Song, modifier: Modifier = Modifier, round: Int = 6) {
    Box(modifier.aspectRatio(1f).clip(RoundedCornerShape(round.dp))) {
        if (s.art.isNotEmpty()) Img(s.art, Modifier.fillMaxSize())
        else Img(s.cover, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.34f; scaleY = 1.34f })
    }
}

private fun Song.line(): String = listOf(artist, album, if (lengthSec > 0) duration(lengthSec) else "").filter { it.isNotEmpty() }.joinToString(" • ")

/** one song in a list: its cover (or its number on an album), title, artist; a menu with the queue and links */
@Composable
fun SongRow(app: AppState, s: Song, number: Int? = null, playing: Boolean = false, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(if (playing) c.secondaryContainer else c.background.copy(alpha = 0f))
            .tvClickable(RoundedCornerShape(8.dp), onLongClick = { menu = true }, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (number != null) Text("$number", Modifier.width(32.dp), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center)
        else SongCover(s, Modifier.size(48.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(s.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (playing) FontWeight.SemiBold else null)
            Text(if (number != null) listOf(s.artist, if (s.lengthSec > 0) duration(s.lengthSec) else "").filter { it.isNotEmpty() }.joinToString(" • ") else s.line(),
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onRemove != null) IconButton(onClick = onRemove) { Icon(Sym.Close.outline, tr("Remove")) }
        // the heart on every song, without playing it first
        val liked = app.store.lib.state.collectAsState().value.likes.any { it.id == s.id }
        IconButton(onClick = { toggleSongLike(app, s) }) {
            Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else c.onSurfaceVariant)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Sym.MoreVert.fill, tr("More")) }
            DropdownMenu(menu, { menu = false }) {
                val pb = app.playback
                DropdownMenuItem(text = { Text(tr("Play next")) }, leadingIcon = { Icon(Sym.QueueMusic.outline, null) }, onClick = { menu = false; pb.playNext(s); app.toast(tr("Plays next")) })
                DropdownMenuItem(text = { Text(tr("Add to queue")) }, leadingIcon = { Icon(Sym.PlaylistPlay.outline, null) }, onClick = { menu = false; pb.addToQueue(s); app.toast(tr("Added to the queue")) })
                DropdownMenuItem(text = { Text(tr("Start radio")) }, leadingIcon = { Icon(Sym.Explore.outline, null) }, onClick = { menu = false; pb.playRadio(s) })
                if (s.albumId.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Go to album")) }, leadingIcon = { Icon(Sym.Album.outline, null) }, onClick = { menu = false; app.go(Screen.Album(s.albumId, s.album)) })
                if (s.artistId.startsWith("UC")) DropdownMenuItem(text = { Text(tr("Go to artist")) }, leadingIcon = { Icon(Sym.Person.outline, null) }, onClick = { menu = false; app.go(Screen.Artist(s.artistId, s.artist)) })
                DropdownMenuItem(text = { Text(tr("Watch video")) }, leadingIcon = { Icon(Sym.MusicVideo.outline, null) }, onClick = { menu = false; pb.open(s.video()); app.go(Screen.Watch(s.id)) })
                // saving for offline from any list, not only from the player
                if (LocalPlatform.current.canDownload) {
                    val saved = app.offline.saved.collectAsState().value.items.containsKey(s.id)
                    val going = app.offline.progress[s.id] != null
                    DropdownMenuItem(text = { Text(tr(when { going -> "Cancel download"; saved -> "Remove download"; else -> "Save song for offline" })) },
                        leadingIcon = { Icon(if (saved) Sym.DownloadDone.outline else Sym.Download.outline, null) },
                        onClick = {
                            menu = false
                            when {
                                going -> app.offline.cancel(s.id)
                                saved -> { dropSong(app, s.id); app.toast(tr("Removed from downloads")) }
                                else -> saveSong(app, s)
                            }
                        })
                }
            }
        }
    }
}

/** an album, a playlist or an artist in a row of cards; artists are round */
@Composable
private fun CardTile(c: MusicCard, onClick: () -> Unit) {
    val round = c.kind == "artist"
    Column(Modifier.width(160.dp).tvClickable(RoundedCornerShape(18.dp), onClick = onClick).padding(6.dp)) {
        Img(c.art, Modifier.fillMaxWidth().aspectRatio(1f).clip(if (round) CircleShape else RoundedCornerShape(16.dp)))
        Text(c.title, Modifier.padding(top = 6.dp).fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = if (round) TextAlign.Center else null)
        if (c.subtitle.isNotEmpty()) Text(c.subtitle, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = if (round) TextAlign.Center else null)
    }
}

@Composable
private fun CardShelf(app: AppState, title: String, cards: List<MusicCard>) {
    if (cards.isEmpty()) return
    Column {
        ShelfTitle(title)
        LazyRow(contentPadding = PaddingValues(horizontal = 10.dp)) {
            items(cards.distinctBy { it.id }, key = { it.id }) { c -> CardTile(c) { openCard(app, c) } }
        }
    }
}

/** where a card goes: an album, an artist, a playlist */
fun openCard(app: AppState, c: MusicCard) {
    when {
        c.kind == "artist" || c.id.startsWith("UC") -> app.go(Screen.Artist(c.id, c.title))
        c.kind == "playlist" || c.id.startsWith("VL") -> app.go(Screen.Playlist(c.id.removePrefix("VL"), c.title))
        else -> app.go(Screen.Album(c.id, c.title))
    }
}

private fun CardMeta.card() = MusicCard(id, title, subtitle, art, kind)

// ---------------------------------------------------------------------------------------------- the tab

/** quick picks are a radio of the last song; asked once per song, not each time the tab opens */
private var picksFor = ""
private var picks: List<Song> = emptyList()
/** the last search's results, kept while you go into an album and come back */
private var lastTerm = ""
private var lastResults: MusicResults? = null

/**
 * The music tab: a search over songs, artists and albums; what you played and opened.
 * [searchPage]: the search on its own (the phone's opened-up bar): the box at the top, your recent searches under it.
 */
@Composable
fun MusicScreen(app: AppState, searchPage: Boolean = false) {
    var q by rememberSaveable { mutableStateOf(lastTerm) }
    var term by rememberSaveable { mutableStateOf(lastTerm) }
    var res by remember { mutableStateOf(lastResults.takeIf { term.isNotEmpty() && term == lastTerm }) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    val md by app.store.music.state.collectAsState()
    fun submit(t: String) {
        val x = t.trim()
        q = x
        if (x.isEmpty()) { term = ""; return }
        if (x != term) { term = x; res = null }
        app.store.rememberMusicSearch(x)
    }
    LaunchedEffect(term, attempt) {
        if (term.isEmpty() || (res != null && term == lastTerm)) return@LaunchedEffect
        busy = true; failed = false
        val r = runCatching { Music.search(term) }.getOrNull()
        busy = false
        if (r == null) failed = true else { res = r; lastResults = r; lastTerm = term }
    }
    Narrow {
        Column(Modifier.fillMaxSize()) {
            val box: @Composable (Modifier) -> Unit = { m ->
                SearchField(
                    q, { q = it; if (it.isEmpty()) term = "" }, tr("Songs, artists, albums"),
                    m, leading = Sym.Music.outline, onSearch = { submit(q) },
                    trailing = { IconButton(onClick = { submit(q) }) { Icon(Sym.Search.outline, tr("Search")) } },
                )
            }
            if (term.isNotEmpty() || searchPage) box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            when {
                term.isEmpty() && searchPage -> RecentMusicSearches(md.searches) { submit(it) }
                term.isEmpty() -> MusicHome(app, md.recent.map { it.song() }, md.opened.map { it.card() }, md.searches,
                    md.liked.map { it.song() }, { submit(it) }, box)
                busy && res == null -> Busy(Modifier.fillMaxWidth().padding(32.dp))
                failed && res == null -> Problem(tr("Couldn't search. Check the connection and try again.")) { attempt++ }
                else -> res?.let { r -> MusicResultsList(app, r) }
            }
        }
    }
}

/** the search page before you type: what you looked for lately, newest first */
@Composable
private fun RecentMusicSearches(searches: List<String>, search: (String) -> Unit) {
    if (searches.isEmpty()) { Empty(tr("Songs, artists, albums")); return }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { SectionTitle(tr("Recent searches")) }
        items(searches.take(30)) { t ->
            Row(Modifier.fillMaxWidth().clickable { search(t) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Sym.History.outline, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(t, Modifier.weight(1f).padding(start = 16.dp), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

/** The music library: the songs you liked and the ones you played, the albums and artists you opened. */
@Composable
fun MusicLibraryScreen(app: AppState) {
    val md by app.store.music.state.collectAsState()
    val liked = md.liked.map { it.song() }
    val recent = md.recent.map { it.song() }
    val opened = md.opened.map { it.card() }
    // the songs saved here: on the device or on their way (the downloaded videos stay in the video library)
    val ids = savedSongIds(app)
    val files = app.offline.saved.collectAsState().value.items
    val offline = md.saved.filter { it.id in ids && (it.id in files || app.offline.progress[it.id] != null) }.map { it.song() }
    val lib by app.store.lib.state.collectAsState()
    val lists = lib.playlists.entries.filter { it.value.items.isNotEmpty() }.sortedByDescending { it.value.updated }
    var importing by remember { mutableStateOf(false) }
    if (importing) ImportPlaylistDialog(app) { importing = false }
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                HomeSection(tr("Playlists"), if (lists.isEmpty()) "" else "${lists.size}", end = {
                    PillButton(tr("Import a playlist"), Sym.Add.fill, height = 36.dp) { importing = true }
                })
            }
            if (lists.isEmpty()) item {
                Text(tr("Paste a YouTube or YouTube Music playlist link to bring its songs here."), Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(lists, key = { "p" + it.key }) { (id, pl) ->
                val songs = pl.items.map { m -> Song(m.id, m.title, m.author, m.authorId, lengthSec = m.len) }
                Row(
                    Modifier.fillMaxWidth().tvClickable { app.playback.playSongs(songs, 0) }.padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SongCover(songs.first(), Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(pl.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tr("{n} songs").replace("{n}", "${songs.size}"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { app.playback.playSongs(songs, 0, shuffled = true) }) { Icon(Sym.Shuffle.fill, tr("Shuffle")) }
                    IconButton(onClick = { remix(app, songs) }) { Icon(Sym.Tune.outline, tr("Remix")) }
                    IconButton(onClick = { app.go(Screen.Playlist(id, pl.title)) }) { Icon(Sym.ChevronRight.outline, tr("Open")) }
                }
            }
            if (offline.isNotEmpty()) {
                item {
                    HomeSection(tr("Downloaded songs"), "${offline.size}", end = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(offline, 0) }
                            PillButton(tr("Shuffle"), Sym.Shuffle.fill, height = 36.dp) { app.playback.playSongs(offline, 0, shuffled = true) }
                        }
                    })
                }
                itemsIndexed(offline, key = { _, s -> "d" + s.id }) { i, s -> SongRow(app, s) { app.playback.playSongs(offline, i) } }
            }
            if (opened.isNotEmpty()) item { CardShelf(app, tr("Albums and artists you opened"), opened) }
            if (liked.isNotEmpty()) {
                item {
                    HomeSection(tr("Liked songs"), "${liked.size}", end = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(liked, 0) }
                            PillButton(tr("Shuffle"), Sym.Shuffle.fill, height = 36.dp) { app.playback.playSongs(liked, 0, shuffled = true) }
                            PillButton(tr("Remix"), Sym.Tune.outline, height = 36.dp) { remix(app, liked) }
                        }
                    })
                }
                itemsIndexed(liked, key = { _, s -> "l" + s.id }) { i, s -> SongRow(app, s) { app.playback.playSongs(liked, i) } }
            }
            if (recent.isNotEmpty()) {
                item {
                    HomeSection(tr("Listen again"), "${recent.size}", end = {
                        PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(recent.take(100), 0) }
                    })
                }
                itemsIndexed(recent.take(100), key = { _, s -> "r" + s.id }) { i, s -> SongRow(app, s) { app.playback.playRadio(recent[i]) } }
            }
        }
    }
}

@Composable
private fun MusicResultsList(app: AppState, r: MusicResults) {
    if (r.artists.isEmpty() && r.albums.isEmpty() && r.songs.isEmpty()) { Empty(tr("Nothing found")); return }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (r.artists.isNotEmpty()) item { CardShelf(app, tr("Artists"), r.artists) }
        if (r.albums.isNotEmpty()) item { CardShelf(app, tr("Albums"), r.albums) }
        if (r.songs.isNotEmpty()) {
            item { SectionTitle(tr("Songs")) }
            // a song from a search: it, then songs like it
            itemsIndexed(r.songs, key = { _, s -> "s" + s.id }) { _, s -> SongRow(app, s) { app.playback.playRadio(s) } }
        }
    }
}

@Composable
private fun MusicHome(app: AppState, recent: List<Song>, opened: List<MusicCard>, searches: List<String>, liked: List<Song>,
                      search: (String) -> Unit, box: @Composable (Modifier) -> Unit) {
    val seed = recent.firstOrNull()
    var quick by remember { mutableStateOf(if (seed != null && seed.id == picksFor) picks else emptyList()) }
    LaunchedEffect(seed?.id) {
        if (seed == null || seed.id == picksFor) return@LaunchedEffect
        val r = runCatching { Music.radio(seed.id) }.getOrDefault(emptyList()).filter { it.id != seed.id }.take(20)
        if (r.isNotEmpty()) { picksFor = seed.id; picks = r; quick = r }
    }
    val phone = LocalCompact.current
    val hello = when (Sys.hour()) {
        in 0..4 -> tr("Late-night music")
        in 5..11 -> tr("Good morning")
        in 12..17 -> tr("Afternoon music")
        else -> tr("Music for tonight")
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        // the greeting and the search box: side by side on a wide screen, one over the other on a phone
        item {
            val greet: @Composable () -> Unit = {
                Column {
                    Text(tr("Music"), color = accent, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp, letterSpacing = 0.4.sp)
                    Text(hello, fontSize = if (phone) 28.sp else 36.sp, lineHeight = if (phone) 32.sp else 40.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp,
                        modifier = Modifier.padding(top = 4.dp))
                }
            }
            // a narrow window is a phone here too: side by side, the greeting would wrap under the box
            androidx.compose.foundation.layout.BoxWithConstraints { val narrow = phone || maxWidth < 640.dp
            if (narrow) Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp)) {
                greet()
                box(Modifier.fillMaxWidth().padding(top = 14.dp))
            } else Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 14.dp), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.weight(1f)) { greet() }
                box(Modifier.widthIn(max = 520.dp).weight(1f))
            }
            }
        }
        if (searches.isNotEmpty()) item {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(searches.take(10)) { t -> Chip(false, { search(t) }, t, Sym.History.outline) }
            }
        }
        if (quick.isNotEmpty() && seed != null) item {
            HomeSection(tr("Quick picks"), tr("Based on ‘{0}’").replace("{0}", seed.title),
                end = { PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(quick, 0, radio = true) } })
            QuickGrid(app, quick) { i -> app.playback.playSongs(quick, i, radio = true) }
        }
        if (recent.isNotEmpty()) item {
            HomeSection(tr("Listen again"), end = { PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(recent.take(100), 0) } })
            QuickGrid(app, recent.take(20)) { i -> app.playback.playRadio(recent[i]) }
        }
        if (liked.isNotEmpty()) item {
            HomeSection(tr("Liked songs"), "${liked.size}", end = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(tr("Play all"), Sym.PlayArrow.fill, height = 36.dp) { app.playback.playSongs(liked, 0) }
                    PillButton(tr("Shuffle"), Sym.Shuffle.fill, height = 36.dp) { app.playback.playSongs(liked, 0, shuffled = true) }
                }
            })
            QuickGrid(app, liked.take(20)) { i -> app.playback.playSongs(liked, i) }
        }
        if (opened.isNotEmpty()) item { CardShelf(app, tr("Albums and artists you opened"), opened) }
        if (recent.isEmpty() && liked.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Sym.Music.fill, null, Modifier.size(56.dp), tint = accent)
                Text(tr("Find a song you want to hear"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Text(tr("Albums and artists come from YouTube Music, and songs play sound only. The lyrics come along too."),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
        // YouTube's own music shelves (videos), as at the bottom of the web's music page
        item {
            HomeSection(tr("Music videos on YouTube"))
            Row(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                    .tvClickable(RoundedCornerShape(20.dp)) { app.go(Screen.Topic("Music")) }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Sym.MusicVideo.outline, null, tint = accent)
                Text(tr("Popular music videos, new releases and live performances"), Modifier.weight(1f).padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
                Icon(Sym.ChevronRight.outline, null)
            }
        }
    }
}

/** a section's heading with a quiet note after it (a count, "based on ...") and buttons at the end */
@Composable
private fun HomeSection(title: String, note: String = "", end: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp, maxLines = 1)
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp, bottom = 2.dp))
        }
        end?.invoke()
    }
}

/** songs four to a column, the columns side by side and swiped across (the web's .m-quick) */
@Composable
private fun QuickGrid(app: AppState, songs: List<Song>, play: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val colW = if (LocalCompact.current) maxWidth * 0.88f else 320.dp
        val rows = minOf(4, songs.size)
        androidx.compose.foundation.lazy.grid.LazyHorizontalGrid(
            androidx.compose.foundation.lazy.grid.GridCells.Fixed(rows),
            Modifier.fillMaxWidth().height(64.dp * rows),
            contentPadding = PaddingValues(horizontal = 4.dp),
        ) {
            items(songs.size, key = { "q" + songs[it].id + it }) { i ->
                Box(Modifier.width(colW).height(64.dp)) { SongRow(app, songs[i], playing = app.playback.song?.id == songs[i].id) { play(i) } }
            }
        }
    }
}

/**
 * The songs played last as big square tiles, two rows of them, as music apps open with; the first
 * tile shuffles them all.
 */
@Composable
private fun SpeedDial(app: AppState, recent: List<Song>) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        val cols = (maxWidth / 150.dp).toInt().coerceIn(3, 6)
        val shuffle = recent.size > 1
        val tiles: List<Song?> = (if (shuffle) listOf<Song?>(null) else emptyList()) + recent.take(cols * 2 - if (shuffle) 1 else 0)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (row in tiles.chunked(cols)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (s in row) Box(Modifier.weight(1f)) { DialTile(app, s, recent) }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun DialTile(app: AppState, s: Song?, recent: List<Song>) {
    val shape = RoundedCornerShape(18.dp)
    val list = recent.take(100)
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .tvClickable(shape) { if (s == null) app.playback.playSongs(list, 0, shuffled = true) else app.playback.playSongs(list, list.indexOf(s).coerceAtLeast(0)) },
    ) {
        if (s == null) Column(
            Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Teal.copy(alpha = 0.45f), Red.copy(alpha = 0.3f)))).padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(Sym.Shuffle.fill, null, Modifier.size(30.dp))
            Text(tr("Shuffle my songs"), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        } else {
            SongCover(s, Modifier.fillMaxSize(), round = 0)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.4f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.8f))))
            Column(Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                Text(s.title, color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (s.artist.isNotEmpty()) Text(s.artist, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (app.playback.song?.id == s.id) Icon(Sym.Music.fill, null, Modifier.align(Alignment.TopEnd).padding(8.dp)
                .size(26.dp).clip(CircleShape).background(Teal).padding(4.dp), tint = Color.Black)
        }
    }
}

// ---------------------------------------------------------------------------------------------- album, artist

private val albums = HashMap<String, AlbumPage>()
private val artists = HashMap<String, ArtistPage>()

@Composable
fun AlbumScreen(app: AppState, id: String, title: String) {
    var page by remember(id) { mutableStateOf(albums[id]) }
    var failed by remember(id) { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(id, attempt) {
        if (page != null) return@LaunchedEffect
        failed = false
        val p = runCatching { Music.album(id) }.getOrNull()
        if (p == null) failed = true else { albums[id] = p; page = p }
    }
    LaunchedEffect(page) { page?.let { app.store.rememberCard(CardMeta(id, it.title, listOf(it.artist, it.subtitle).filter { s -> s.isNotEmpty() }.joinToString(" • "), it.art, "album")) } }
    val p = page
    Narrow {
        when {
            p == null && failed -> Problem(tr("Couldn't open this album.")) { attempt++ }
            p == null -> Busy(Modifier.fillMaxWidth().padding(32.dp))
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Img(p.art, Modifier.widthIn(max = 260.dp).fillMaxWidth(0.65f).aspectRatio(1f).clip(RoundedCornerShape(24.dp)))
                        Text(p.title.ifEmpty { title }, Modifier.padding(top = 16.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                        if (p.artist.isNotEmpty()) TextButton(onClick = { if (p.artistId.isNotEmpty()) app.go(Screen.Artist(p.artistId, p.artist)) }) { Text(p.artist) }
                        Text(listOf(p.subtitle, p.info).filter { it.isNotEmpty() }.joinToString(" • "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                        PlayButtons(enabled = p.songs.isNotEmpty(), play = { app.playback.playSongs(p.songs, 0) }, shuffle = { app.playback.playSongs(p.songs, (p.songs.indices).random(), shuffled = true) })
                        if (p.songs.isNotEmpty()) {
                            val likes = app.store.lib.state.collectAsState().value.likes
                            val all = p.songs.all { s -> likes.any { it.id == s.id } }
                            TextButton(onClick = {
                                for (s in p.songs) if (all || likes.none { it.id == s.id }) toggleSongLike(app, s)
                                app.toast(tr(if (all) "Removed from favorites" else "Added to favorites"))
                            }) {
                                Icon(if (all) Sym.Favorite.fill else Sym.Favorite.outline, null, Modifier.size(18.dp), tint = if (all) Red else LocalContentColor.current)
                                Text(tr(if (all) "Remove all from favorites" else "Add all to favorites"), Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                }
                itemsIndexed(p.songs, key = { i, s -> "$i" + s.id }) { i, s ->
                    SongRow(app, s, number = i + 1, playing = app.playback.song?.id == s.id) { app.playback.playSongs(p.songs, i) }
                }
                if (p.songs.isEmpty()) item { Empty(tr("This album has no songs that can be played here")) }
            }
        }
    }
}

@Composable
private fun PlayButtons(enabled: Boolean, play: () -> Unit, shuffle: () -> Unit, radio: (() -> Unit)? = null) {
    Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (radio == null) PillButton(tr("Play"), Sym.PlayArrow.fill, filled = true, enabled = enabled, onClick = play)
        PillButton(tr("Shuffle"), Sym.Shuffle.fill, filled = radio != null, enabled = enabled, onClick = shuffle)
        if (radio != null) PillButton(tr("Radio"), Sym.Explore.outline, onClick = radio)
    }
}

@Composable
fun ArtistScreen(app: AppState, id: String, name: String) {
    var page by remember(id) { mutableStateOf(artists[id]) }
    var failed by remember(id) { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    // the artist page has no song list of its own: its shuffle mix stands in
    var songs by remember(id) { mutableStateOf(artists[id]?.songs ?: emptyList()) }
    var aboutOpen by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id, attempt) {
        if (page == null) {
            failed = false
            val p = runCatching { Music.artist(id) }.getOrNull()
            if (p == null) { failed = true; return@LaunchedEffect }
            page = p
        }
        val p = page ?: return@LaunchedEffect
        if (p.songs.isEmpty() && p.shuffleId != null) {
            val mix = runCatching { Music.mix(p.shuffleId) }.getOrDefault(emptyList())
            if (mix.isNotEmpty()) { songs = mix; artists[id] = p.copy(songs = mix) } else artists[id] = p
        } else { songs = p.songs; artists[id] = p }
    }
    LaunchedEffect(page) { page?.let { app.store.rememberCard(CardMeta(id, it.name, it.audience, it.art, "artist")) } }
    val scope = app.scope
    val p = page
    Narrow {
        when {
            p == null && failed -> Problem(tr("Couldn't open this artist.")) { attempt++ }
            p == null -> Busy(Modifier.fillMaxWidth().padding(32.dp))
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Img(p.art, Modifier.size(160.dp).clip(CircleShape))
                        Text(p.name.ifEmpty { name }, Modifier.padding(top = 16.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                        if (p.audience.isNotEmpty()) Text(p.audience, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PlayButtons(
                            enabled = songs.isNotEmpty() || p.shuffleId != null,
                            play = {},
                            shuffle = {
                                if (songs.isNotEmpty()) app.playback.playSongs(songs, songs.indices.random(), shuffled = true)
                                else p.shuffleId?.let { sid -> scope.launch { val l = runCatching { Music.mix(sid) }.getOrDefault(emptyList()); app.playback.playSongs(l, 0, shuffled = true) } }
                            },
                            radio = p.radioId?.let { rid -> {
                                scope.launch {
                                    val l = runCatching { Music.mix(rid) }.getOrDefault(emptyList())
                                    if (l.isEmpty()) app.toast(tr("Couldn't start the radio")) else app.playback.playSongs(l, 0, radio = true)
                                }
                                Unit
                            } },
                        )
                    }
                }
                if (songs.isNotEmpty()) {
                    item { SectionTitle(tr("Songs")) }
                    itemsIndexed(songs.take(10), key = { i, s -> "$i" + s.id }) { i, s ->
                        SongRow(app, s, playing = app.playback.song?.id == s.id) { app.playback.playSongs(songs, i) }
                    }
                }
                for ((t, cards) in p.shelves) if (cards.isNotEmpty()) item { CardShelf(app, t, cards) }
                if (p.about.isNotEmpty()) item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        SectionTitle(tr("About"), Modifier.padding(start = 0.dp))
                        Text(p.about, Modifier.tvClickable { aboutOpen = !aboutOpen }, style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (aboutOpen) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------- now playing

/** the lyrics of the songs heard this session (LRCLIB is asked once per song) */
private val lyricsCache = HashMap<String, Lyrics.Found?>()
/** lyrics were opened this session: from then on the next songs' are looked up too, for the mini player's line */
private var lyricsWanted by mutableStateOf(false)
private var lyricsCached by mutableStateOf(0)

/**
 * The music mini player's second line: the line being sung, sliding up as the next one
 * comes; the artist when there are no timed lyrics (or lyrics were never opened, so nothing is asked
 * for that wasn't before).
 */
@Composable
fun MiniLyricLine(app: AppState, s: Song, fallback: String, modifier: Modifier = Modifier,
                  style: androidx.compose.ui.text.TextStyle? = null, color: Color = Color.Unspecified, lines: Int = 1) {
    LaunchedEffect(s.id, lyricsWanted) {
        if (!lyricsWanted || lyricsCache.containsKey(s.id)) return@LaunchedEffect
        lyricsCache[s.id] = runCatching { Lyrics.find(s) }.getOrNull(); lyricsCached++
    }
    val f = remember(s.id, lyricsCached) { lyricsCache[s.id]?.takeIf { it.synced } }
    val st by app.player.state.collectAsState()
    val clock = rememberSongClock(st.positionMs, st.playing, st.speed)
    val line by remember(f) { androidx.compose.runtime.derivedStateOf {
        val l = f?.lines ?: return@derivedStateOf ""
        val t = clock()
        l.lastOrNull { it.ms <= t + 150 }?.text?.trim().orEmpty()
    } }
    val shown = line.ifEmpty { fallback }
    androidx.compose.animation.AnimatedContent(shown, modifier, transitionSpec = {
        (androidx.compose.animation.slideInVertically(tween(Motion.MEDIUM, easing = Motion.standard)) { it } + androidx.compose.animation.fadeIn(tween(Motion.MEDIUM))) togetherWith
            (androidx.compose.animation.slideOutVertically(tween(Motion.MEDIUM, easing = Motion.standard)) { -it } + androidx.compose.animation.fadeOut(tween(Motion.SHORT)))
    }, label = "mini lyric") { t ->
        Text(t, style = style ?: MaterialTheme.typography.bodySmall, color = color.takeOrElse { MaterialTheme.colorScheme.onSurfaceVariant },
            maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/** What plays as music: the cover (or the video), the controls, the lyrics and what comes next. */
@Composable
fun NowPlayingScreen(app: AppState) {
    val pb = app.playback
    val s = pb.song
    if (s == null) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Empty(tr("Nothing is playing"))
            Button(onClick = { app.go(Screen.Music) }) { Text(tr("Music")) }
        }
        return
    }
    // as on the web: "Up next" and "Lyrics" under the song; on a phone a tab opens in place of the cover,
    // and the same tab again goes back to it
    var tab by rememberSaveable { mutableStateOf(0) }
    var panel by rememberSaveable { mutableStateOf(false) }
    // Back (the gesture or the key) puts the lyrics or the queue away first, then leaves
    var wideNow by remember { mutableStateOf(false) }
    BackHook(app, panel && !wideNow && app.current is Screen.NowPlaying) { panel = false }
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val d = LocalDensity.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val fling = with(d) { 900.dp.toPx() }
    // pulled down: the page follows the finger and leaves past a fifth of the screen (or flung)
    val drop = remember { Animatable(0f) }
    // the cover swiped sideways: the next song from the right, the last one from the left
    val skip = remember { Animatable(0f) }
    var tall by remember { mutableStateOf(1f) }
    var wide by remember { mutableStateOf(1f) }
    // the songs either side, drawn beside the cover so a swipe pulls the neighbour in
    val prevSong = pb.songs.getOrNull(pb.songAt - 1)
    val nextSong = pb.songs.getOrNull(pb.songAt + 1)
    LaunchedEffect(s.id) {
        // the neighbour already sits in the middle: the new song's cover is the same picture
        if (kotlin.math.abs(skip.value) > 1f) skip.snapTo(0f)
    }
    fun dropEnd(vy: Float) = scope.launch {
        if (drop.value > tall * 0.2f || vy > fling) {
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureEnd)
            drop.animateTo(tall, tween(Motion.SHORT + 50, easing = Motion.emphasizedOut), initialVelocity = vy)
            app.back(hooks = false)
        } else drop.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 500f), initialVelocity = vy)
    }
    fun skipEnd(vx: Float) = scope.launch {
        val dir = if (skip.value + vx * 0.1f < 0) -1 else 1
        val there = if (dir < 0) nextSong != null || pb.next != null else prevSong != null
        if (there && (kotlin.math.abs(skip.value) > wide * 0.3f || kotlin.math.abs(vx) > fling)) {
            val was = s.id
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
            skip.animateTo(dir * wide, tween(220, easing = Motion.emphasizedOut), initialVelocity = vx)
            // a swipe back is always the song before (the button restarts a song a few seconds in)
            if (dir < 0) pb.skipNext() else pb.playSongAt(pb.songAt - 1)
            // nothing came (no next song): the cover comes back
            delay(700)
            if (pb.song?.id == was) skip.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 420f))
        } else skip.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 600f), initialVelocity = vx)
    }
    val pullDown = Modifier.pointerInput(Unit) {
        val track = VelocityTracker()
        var acc = 0f
        detectVerticalDragGestures(
            onDragStart = { acc = 0f; track.resetTracking() },
            onVerticalDrag = { ch, dy ->
                ch.consume(); acc += dy; track.addPosition(ch.uptimeMillis, Offset(0f, acc))
                scope.launch { drop.snapTo((drop.value + dy).coerceAtLeast(0f)) }
            },
            onDragCancel = { dropEnd(0f) },
            onDragEnd = { dropEnd(track.calculateVelocity().y) },
        )
    }
    val coverDrag = Modifier.pointerInput(s.id) {
        val track = VelocityTracker()
        var acc = Offset.Zero
        var sideways: Boolean? = null
        detectDragGestures(
            onDragStart = { acc = Offset.Zero; sideways = null; track.resetTracking() },
            onDrag = { ch, delta ->
                ch.consume(); acc += delta
                if (sideways == null) sideways = kotlin.math.abs(acc.x) > kotlin.math.abs(acc.y)
                track.addPosition(ch.uptimeMillis, acc)
                scope.launch {
                    // no song that way: the cover gives a little, then springs back
                    val to = skip.value + delta.x
                    val free = if (to < 0) nextSong != null || pb.next != null else prevSong != null
                    if (sideways == true) skip.snapTo((skip.value + delta.x * (if (free) 1f else 0.3f)).coerceIn(-wide, wide))
                    else drop.snapTo((drop.value + delta.y).coerceAtLeast(0f))
                }
            },
            onDragCancel = { if (sideways == true) skipEnd(0f) else dropEnd(0f) },
            onDragEnd = {
                val v = track.calculateVelocity()
                if (sideways == true) skipEnd(v.x) else dropEnd(v.y)
            },
        )
    }
    val st by app.player.state.collectAsState()
    // paused: the cover sinks back a little, as music apps do
    val rest by animateFloatAsState(if (st.playing || st.buffering) 1f else 0.9f, spring(dampingRatio = 0.7f, stiffness = 300f))
    val coverLook = Modifier.graphicsLayer {
        translationX = skip.value
        scaleX = rest; scaleY = rest
    }
    val peek: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { side ->
        prevSong?.let { SongCover(it, Modifier.size(side).graphicsLayer { translationX = skip.value - wide; scaleX = rest; scaleY = rest }, round = 24) }
        nextSong?.let { SongCover(it, Modifier.size(side).graphicsLayer { translationX = skip.value + wide; scaleX = rest; scaleY = rest }, round = 24) }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { tall = it.height.toFloat().coerceAtLeast(1f); wide = it.width.toFloat().coerceAtLeast(1f) }
        .graphicsLayer {
            translationY = drop.value
            alpha = 1f - (drop.value / tall).coerceIn(0f, 1f) * 0.6f
        }) {
        val tone = rememberCoverTone(s)
        NowBackdrop(tone)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > 760.dp
            androidx.compose.runtime.SideEffect { wideNow = wide }
            val viewH = maxHeight
            if (wide) Column(Modifier.fillMaxSize()) {
                NowTop(app, s, pullDown)
                Row(Modifier.fillMaxSize().padding(start = 40.dp, end = 40.dp, bottom = 32.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { SongPanel(app, s, big = true, cover = coverDrag.then(coverLook), peek = peek) }
                    Column(Modifier.weight(1f).widthIn(max = 470.dp).fillMaxHeight().clip(RoundedCornerShape(28.dp))
                        .background(c.background.copy(alpha = 0.55f)).padding(8.dp)) {
                        NowTabs(tab) { tab = it }
                        Box(Modifier.weight(1f)) { if (tab == 0) QueuePanel(app) else LyricsPanel(app, s) }
                    }
                }
            } else {
                // the phone, as Spotify's: the player fills the screen, and scrolling on brings the lyrics
                // and what plays next as cards; the lyrics or the queue open over the whole page
                val scroll = rememberScrollState()
                androidx.compose.animation.AnimatedContent(panel, Modifier.fillMaxSize(),
                    transitionSpec = {
                        (androidx.compose.animation.fadeIn(tween(Motion.MEDIUM, delayMillis = 60)) + androidx.compose.animation.scaleIn(tween(Motion.MEDIUM, easing = Motion.emphasizedIn), initialScale = 0.96f)) togetherWith
                            androidx.compose.animation.fadeOut(tween(Motion.SHORT))
                    }, label = "now") { open ->
                    if (!open) Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                            Column(Modifier.fillMaxWidth().height(viewH)) {
                                NowTop(app, s, pullDown)
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    SongPanel(app, s, big = true, cover = coverDrag.then(coverLook), peek = peek, phone = true,
                                        onLyrics = { tab = 1; panel = true }, onQueue = { tab = 0; panel = true })
                                }
                            }
                            NowCards(app, s, tone, onLyrics = { tab = 1; panel = true }, onQueue = { tab = 0; panel = true })
                        }
                        // scrolled down to the cards: the song stays in a bar at the top
                        val past = with(d) { viewH.toPx() } * 0.8f
                        androidx.compose.animation.AnimatedVisibility(scroll.value > past,
                            enter = androidx.compose.animation.fadeIn(tween(Motion.SHORT)) + androidx.compose.animation.slideInVertically(tween(Motion.MEDIUM, easing = Motion.emphasizedIn)) { -it },
                            exit = androidx.compose.animation.fadeOut(tween(Motion.SHORT)) + androidx.compose.animation.slideOutVertically(tween(Motion.SHORT)) { -it }) {
                            NowStickyBar(app, s, tone) { scope.launch { scroll.animateScrollTo(0) } }
                        }
                    } else Column(Modifier.fillMaxSize().then(if (tab == 1) Modifier.background(tone) else Modifier).navigationBarsPadding()) {
                        PanelTop(app, s) { panel = false }
                        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp)) { if (tab == 0) QueuePanel(app) else LyricsPanel(app, s, tone) }
                        // the lyrics opened up: the seek bar and the play button stay under them
                        if (tab == 1) Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                                PillButton(tr("Share"), Sym.Share.outline, height = 36.dp) { app.share(s.title, "https://youtu.be/${s.id}") }
                            }
                            SeekRow(app)
                            BigPlay(app, 64.dp)
                        }
                    }
                }
            }
        }
    }
}

/** the page's colour: the cover's own, fading down into the background (Spotify's player) */
@Composable
private fun NowBackdrop(tone: Color) {
    val bg = MaterialTheme.colorScheme.background
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to tone, 0.55f to androidx.compose.ui.graphics.lerp(tone, bg, 0.55f), 1f to bg)))
}

/** the top of the opened lyrics or queue: down puts them away; the song in the middle */
@Composable
private fun PanelTop(app: AppState, s: Song, close: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = close) { Icon(Sym.KeyboardArrowDown.fill, tr("Close")) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(s.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(48.dp))
    }
}

/** the bar that stays at the top once the page is scrolled down to the cards; a tap goes back up */
@Composable
private fun NowStickyBar(app: AppState, s: Song, tone: Color, up: () -> Unit) {
    val st by app.player.state.collectAsState()
    val liked = app.store.lib.state.collectAsState().value.likes.any { it.id == s.id }
    Column(Modifier.fillMaxWidth().background(tone).clickable(onClick = up)) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(s.artist, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { toggleSongLike(app, s) }) {
                Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else Color.White)
            }
            IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"), tint = Color.White)
            }
        }
        val dur = st.durationMs.coerceAtLeast(1)
        Box(Modifier.fillMaxWidth().height(2.dp).background(Color.White.copy(alpha = 0.25f))) {
            Box(Modifier.fillMaxWidth((st.positionMs.toFloat() / dur).coerceIn(0f, 1f)).height(2.dp).background(Color.White))
        }
    }
}

/** under the player: the lyrics as they go, what plays next and the artist, each a card */
@Composable
private fun NowCards(app: AppState, s: Song, tone: Color, onLyrics: () -> Unit, onQueue: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val pb = app.playback
    val card = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        LyricsCard(app, s, tone, onLyrics)
        pb.songs.getOrNull(pb.songAt + 1)?.let { next ->
            Column(card.background(c.surfaceContainerHigh).padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Next songs"), Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    TextButton(onClick = onQueue) { Text(tr("See all"), color = accent, fontWeight = FontWeight.Bold) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp, end = 12.dp).clip(RoundedCornerShape(8.dp)).clickable { pb.playSongAt(pb.songAt + 1) },
                    verticalAlignment = Alignment.CenterVertically) {
                    SongCover(next, Modifier.size(60.dp))
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(next.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(next.artist, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (s.artistId.startsWith("UC")) Row(card.background(c.surfaceContainerHigh).clickable { app.go(Screen.Artist(s.artistId, s.artist)) }.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(c.onSurface.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                Icon(Sym.Person.outline, null, Modifier.size(28.dp))
            }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(s.artist, fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tr("Go to artist"), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            Icon(Sym.ChevronRight.outline, null)
        }
    }
}

/** the lyrics card: a few lines around the one being sung, in the cover's colour; a tap opens them all */
@Composable
private fun LyricsCard(app: AppState, s: Song, tone: Color, open: () -> Unit) {
    LaunchedEffect(s.id) {
        lyricsWanted = true
        if (lyricsCache.containsKey(s.id)) return@LaunchedEffect
        lyricsCache[s.id] = runCatching { Lyrics.find(s) }.getOrNull(); lyricsCached++
    }
    val f = remember(s.id, lyricsCached) { lyricsCache[s.id] }
    if (f == null || f.lines.isEmpty()) return
    val st by app.player.state.collectAsState()
    val clock = rememberSongClock(st.positionMs, st.playing, st.speed)
    val cur by remember(f) { androidx.compose.runtime.derivedStateOf { if (!f.synced) -1 else clock().let { t -> f.lines.indexOfLast { it.ms <= t + 150 } } } }
    val from = (cur - 1).coerceAtLeast(0).coerceAtMost((f.lines.size - 6).coerceAtLeast(0))
    val face = androidx.compose.ui.graphics.lerp(tone, Color.White, 0.1f)
    val dim = androidx.compose.ui.graphics.lerp(tone, Color.White, 0.55f)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(face).clickable(onClick = open).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Lyrics"), Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Box(Modifier.size(36.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
                Icon(Sym.Fullscreen.outline, tr("Lyrics"), Modifier.size(20.dp), tint = Color.White)
            }
        }
        Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (i in from until minOf(from + 6, f.lines.size)) {
                val lit by animateFloatAsState(if (i == cur) 1f else 0f, tween(380, easing = Motion.standard))
                Text(f.lines[i].text.ifEmpty { "♪" }, color = androidx.compose.ui.graphics.lerp(dim, Color.White, lit),
                    fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** likes the song or takes the like back (the heart): as a liked video and a liked song */
fun toggleSongLike(app: AppState, s: Song) {
    val liked = app.store.lib.value.likes.any { it.id == s.id }
    app.store.setInList("likes", s.video(), !liked)
    app.store.likeSong(s.meta(), !liked)
}

private val toneCache = mutableMapOf<String, Color>()

/**
 * The cover's own colour, darkened so white sits on it (Spotify's player and mini player): the cover
 * drawn tiny, its colours averaged with the vivid ones counting most. The theme's card colour until it is known.
 */
@Composable
fun rememberCoverTone(s: Song?): Color {
    val url = s?.let { it.art.ifEmpty { it.cover } }.orEmpty()
    val fallback = MaterialTheme.colorScheme.surfaceContainerHigh
    var tone by remember(url) { mutableStateOf(toneCache[url]) }
    if (url.isNotEmpty() && tone == null) {
        val ctx = coil3.compose.LocalPlatformContext.current
        val plat = LocalPlatform.current
        val req = remember(url) { coil3.request.ImageRequest.Builder(ctx).let { plat.readableImage(it) }.data(url).size(24, 24).memoryCacheKey("$url#tone").build() }
        val painter = coil3.compose.rememberAsyncImagePainter(req)
        val ps by painter.state.collectAsState()
        val density = LocalDensity.current
        LaunchedEffect(ps) {
            val p = (ps as? coil3.compose.AsyncImagePainter.State.Success)?.painter ?: return@LaunchedEffect
            val n = 12
            val bmp = androidx.compose.ui.graphics.ImageBitmap(n, n)
            // never let the colour pick take the app down: a picture that cannot be read just keeps the plain colour
            val px = IntArray(n * n)
            try { androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(density, androidx.compose.ui.unit.LayoutDirection.Ltr,
                androidx.compose.ui.graphics.Canvas(bmp), androidx.compose.ui.geometry.Size(n.toFloat(), n.toFloat())) { with(p) { draw(size) } }; bmp.readPixels(px) } catch (e: Throwable) { toneCache[url] = fallback; tone = fallback; return@LaunchedEffect }
            var r = 0.0; var g = 0.0; var b = 0.0; var w = 0.0
            for (x in px) {
                val R = (x shr 16 and 255) / 255.0; val G = (x shr 8 and 255) / 255.0; val B = (x and 255) / 255.0
                val mx = maxOf(R, G, B); val mn = minOf(R, G, B)
                val sat = if (mx > 0) (mx - mn) / mx else 0.0
                val k = 0.12 + sat * sat * mx
                r += R * k; g += G * k; b += B * k; w += k
            }
            r /= w; g /= w; b /= w
            val k = 0.42 / maxOf(r, g, b, 0.05)
            val t = Color((r * k).toFloat().coerceIn(0f, 1f), (g * k).toFloat().coerceIn(0f, 1f), (b * k).toFloat().coerceIn(0f, 1f))
            toneCache[url] = t
            tone = t
        }
    }
    return androidx.compose.animation.animateColorAsState(tone ?: fallback, tween(Motion.LONG), label = "tone").value
}

/** the player's top: down to leave, "Now playing" and where it came from, and the menu */
@Composable
private fun NowTop(app: AppState, s: Song, drag: Modifier) {
    val pb = app.playback
    var more by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().then(drag).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { app.back(hooks = false) }) { Icon(Sym.KeyboardArrowDown.fill, tr("Close")) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tr("Now playing"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(s.album.ifEmpty { s.artist }, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box {
            IconButton(onClick = { more = true }) { Icon(Sym.MoreVert.fill, tr("More")) }
            DropdownMenu(more, { more = false }) {
                if (!pb.withVideo) DropdownMenuItem(text = { Text(tr("Watch video")) }, leadingIcon = { Icon(Sym.MusicVideo.outline, null) },
                    onClick = { more = false; pb.showVideo() })
                else DropdownMenuItem(text = { Text(tr("Open the video")) }, leadingIcon = { Icon(Sym.Fullscreen.outline, null) },
                    onClick = { more = false; app.go(Screen.Watch(s.id)) })
                if (pb.withVideo) DropdownMenuItem(text = { Text(tr("Back to music")) }, leadingIcon = { Icon(Sym.Album.outline, null) },
                    onClick = { more = false; pb.hideVideo() })
                DropdownMenuItem(text = { Text(tr("Start radio")) }, leadingIcon = { Icon(Sym.Explore.outline, null) }, onClick = { more = false; pb.playRadio(s) })
                if (s.albumId.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Go to album")) }, leadingIcon = { Icon(Sym.Album.outline, null) },
                    onClick = { more = false; app.go(Screen.Album(s.albumId, s.album)) })
                if (s.artistId.startsWith("UC")) DropdownMenuItem(text = { Text(tr("Go to artist")) }, leadingIcon = { Icon(Sym.Person.outline, null) },
                    onClick = { more = false; app.go(Screen.Artist(s.artistId, s.artist)) })
                DropdownMenuItem(text = { Text(tr("Share")) }, leadingIcon = { Icon(Sym.Share.outline, null) },
                    onClick = { more = false; app.share(s.title, "https://youtu.be/${s.id}") })
                if (LocalPlatform.current.canDownload) {
                    val saved = app.offline.saved.collectAsState().value.items.containsKey(s.id)
                    DropdownMenuItem(text = { Text(tr(if (saved) "Remove download" else "Save song for offline")) },
                        leadingIcon = { Icon(if (saved) Sym.DownloadDone.outline else Sym.Download.outline, null) },
                        onClick = { more = false; if (saved) dropSong(app, s.id) else saveSong(app, s) })
                }
            }
        }
    }
}

/**
 * The cover, shrunk to a few pixels and blurred, behind the whole screen and fading into the
 * background: each song tints the page with its own colours.
 */
@Composable
private fun CoverGlow(s: Song) {
    val url = s.art.ifEmpty { s.cover }
    if (url.isEmpty()) return
    val ctx = coil3.compose.LocalPlatformContext.current
    // its own key, so the tiny picture never stands in for the sharp cover (or the other way round)
    val req = remember(url) { coil3.request.ImageRequest.Builder(ctx).data(url).size(32, 32).memoryCacheKey("$url#glow").build() }
    val bg = MaterialTheme.colorScheme.background
    coil3.compose.AsyncImage(req, null, Modifier.fillMaxSize().graphicsLayer { alpha = 0.85f }.blur(40.dp),
        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(bg.copy(alpha = 0.1f), bg.copy(alpha = 0.55f), bg.copy(alpha = 0.92f)))))
}

/** "Up next" and "Lyrics" as one segmented bar (the web's .mf-tabs); -1: neither chosen */
@Composable
private fun NowTabs(at: Int, pick: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.onBackground.copy(alpha = 0.07f)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((i, n) in listOf(tr("Next songs"), tr("Lyrics")).withIndex()) {
            val on = i == at
            Box(Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(16.dp)).background(if (on) c.background else Color.Transparent)
                .tvClickable(RoundedCornerShape(16.dp)) { pick(i) }, contentAlignment = Alignment.Center) {
                Text(n, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = if (on) c.onBackground else c.onSurfaceVariant)
            }
        }
    }
}

/** the cover, the title, the seek bar and the buttons; small: one line above the lyrics or the queue */
@Composable
private fun SongPanel(app: AppState, s: Song, big: Boolean, cover: Modifier = Modifier, peek: (@Composable (androidx.compose.ui.unit.Dp) -> Unit)? = null,
                      phone: Boolean = false, onLyrics: () -> Unit = {}, onQueue: () -> Unit = {}) {
    val pb = app.playback
    val st by app.player.state.collectAsState()
    val c = MaterialTheme.colorScheme
    val liked = app.store.lib.state.collectAsState().value.likes.any { it.id == s.id }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun like() {
        haptic.performHapticFeedback(if (liked) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
        app.store.setInList("likes", s.video(), !liked)
        app.store.likeSong(s.meta(), !liked)
    }
    if (!big) {
        Row(Modifier.fillMaxWidth().then(cover).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SongCover(s, Modifier.size(52.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(s.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(s.artist, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1)
            }
            IconButton(onClick = { pb.previous() }) { Icon(Sym.SkipPrevious.fill, tr("Previous")) }
            IconButton(onClick = { if (st.playing) app.player.pause() else app.player.play() }) {
                Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"))
            }
            IconButton(onClick = { pb.skipNext() }) { Icon(Sym.SkipNext.fill, tr("Next")) }
        }
        return
    }
    // the cover as big as fits with everything under it; on a short window the rest scrolls
    BoxWithConstraints(Modifier.widthIn(max = 520.dp)) {
    val side = minOf(maxWidth - 48.dp, maxHeight - (if (phone) 470.dp else 340.dp), 400.dp).coerceAtLeast(140.dp)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (pb.withVideo) {
            Box(Modifier.widthIn(max = side * 16f / 9f).fillMaxWidth().aspectRatio(16f / 9f).then(cover).clip(RoundedCornerShape(12.dp)).background(androidx.compose.ui.graphics.Color.Black)
                .tvClickable(RoundedCornerShape(12.dp)) { app.go(Screen.Watch(s.id)) }) {
                if (st.videoId == s.id) app.player.View(Modifier.fillMaxSize())
            }
        } else Box(contentAlignment = Alignment.Center) {
            peek?.invoke(side)
            SongCover(s, Modifier.size(side).then(cover), round = 24)
        }
        if (phone) {
            // the line being sung, under the cover (Spotify's); nothing when the song has no timed lyrics
            MiniLyricLine(app, s, "", Modifier.fillMaxWidth().padding(top = 18.dp).heightIn(min = 26.dp),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = c.onBackground)
            Row(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                if (!pb.withVideo) PillButton(tr("Watch video"), Sym.MusicVideo.outline, height = 34.dp) { pb.showVideo() }
                else PillButton(tr("Back to music"), Sym.Album.outline, height = 34.dp) { pb.hideVideo() }
            }
        }
        // the title on the left and the heart on the right, as music apps have it
        Row(Modifier.fillMaxWidth().padding(top = if (phone) 12.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(s.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(s.artist, Modifier.tvClickable(RoundedCornerShape(6.dp)) { if (s.artistId.startsWith("UC")) app.go(Screen.Artist(s.artistId, s.artist)) },
                    style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            RoundIcon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), 48.dp, tint = if (liked) Red else Color.Unspecified) { like() }
        }
        SeekRow(app)
        // the five buttons in one row, as on the web: shuffle, previous, the big round play, next, repeat
        Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Sym.Shuffle.fill, tr("Shuffle"), on = pb.shuffle) { pb.toggleShuffle() }
            RoundIcon(Sym.SkipPrevious.fill, tr("Previous"), 56.dp) { pb.previous() }
            BigPlay(app, 76.dp)
            RoundIcon(Sym.SkipNext.fill, tr("Next"), 56.dp) { pb.skipNext() }
            RoundIcon(if (pb.repeat == 2) Sym.RepeatOne.fill else Sym.Repeat.fill, tr("Repeat"), on = pb.repeat > 0) {
                pb.repeat = (pb.repeat + 1) % 3
                app.toast(tr(when (pb.repeat) { 1 -> "Repeat all"; 2 -> "Repeat this song"; else -> "Repeat off" }))
            }
        }
        // Spotify's last row: the lyrics on the left; sharing and the queue on the right
        if (phone) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onLyrics) { Icon(Sym.Lyrics.outline, tr("Lyrics")) }
            Spacer(Modifier.weight(1f))
            SongSaveButton(app, s)
            IconButton(onClick = { app.share(s.title, "https://youtu.be/${s.id}") }) { Icon(Sym.Share.outline, tr("Share")) }
            IconButton(onClick = onQueue) { Icon(Sym.QueueMusic.outline, tr("Next songs")) }
        }
    }
    }
}

/**
 * Remix: a list played anew. Its songs shuffled, with songs like them (the radios of a few of them) mixed in,
 * one new song after every two of yours, so a list heard too often sounds fresh again.
 */
fun remix(app: AppState, songs: List<Song>) {
    if (songs.isEmpty()) return
    app.toast(tr("Mixing..."))
    app.scope.launch {
        val mine = songs.shuffled()
        val seeds = mine.take(4)
        val new = kotlinx.coroutines.coroutineScope {
            seeds.map { s -> async { runCatching { Music.radio(s.id) }.getOrDefault(emptyList()) } }.map { it.await() }
        }.flatten().distinctBy { it.id }.filter { n -> songs.none { it.id == n.id } }.shuffled()
        val out = ArrayList<Song>()
        var k = 0
        mine.forEachIndexed { i, s ->
            out += s
            if (i % 2 == 1 && k < new.size) out += new[k++]
        }
        while (k < new.size && out.size < mine.size * 2) out += new[k++]
        app.playback.playSongs(out.take(300), 0)
    }
}

/** a YouTube or YouTube Music playlist (its link, or its ID) brought in as one of your playlists */
@Composable
private fun ImportPlaylistDialog(app: AppState, done: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) done() },
        title = { Text(tr("Import a playlist")) },
        text = {
            Column {
                OutlinedTextField(text, { text = it; note = "" }, singleLine = true, enabled = !busy,
                    placeholder = { Text("music.youtube.com/playlist?list=...") }, modifier = Modifier.fillMaxWidth())
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                if (note.isNotEmpty()) Text(note, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && text.isNotBlank(), onClick = {
                val t = text.trim()
                val id = Regex("list=([\\w-]+)").find(t)?.groupValues?.get(1)
                    ?: t.removePrefix("VL").takeIf { Regex("(PL|OLAK5uy_|RD|LL|FL|UU)[\\w-]{8,}").matches(it) }
                if (id == null) { note = tr("That doesn't look like a playlist link"); return@TextButton }
                busy = true
                app.scope.launch {
                    try {
                        val page = YouTube.playlist(id)
                        val all = ArrayList<app.tubehaus.engine.Video>(page.items.items.filterIsInstance<app.tubehaus.engine.Video>())
                        var next = page.items.next
                        // a long list comes in pages: up to 1000 songs
                        while (next != null && all.size < 1000) {
                            val more = YouTube.browseMore(next)
                            all += more.items.filterIsInstance<app.tubehaus.engine.Video>()
                            next = more.next
                        }
                        val vids = all.filter { !it.live }.distinctBy { it.id }
                        if (vids.isEmpty()) error(tr("This playlist is empty or private"))
                        val title = page.title.ifEmpty { tr("Imported playlist") }
                        val pl = app.store.newPlaylist(title, vids.first())
                        vids.drop(1).forEach { app.store.setInList(pl, it, true) }
                        app.toast(tr("Imported: {t}").replace("{t}", "$title · ${vids.size}"))
                        done()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        note = e.message ?: tr("Couldn't load that playlist")
                        busy = false
                    }
                }
            }) { Text(tr("Import")) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = done) { Text(tr("Cancel")) } },
    )
}

/** a song saved on its own: just the sound (small), played from the file from then on, with no internet */
private fun saveSong(app: AppState, s: Song) {
    app.store.songSaved(s.meta(), true)
    app.offline.start(s.video(), 0, audioOnly = true)
}

/** a saved song taken off the device (and out of the music library's downloads) */
private fun dropSong(app: AppState, id: String) {
    app.offline.remove(id)
    app.store.music.value.saved.firstOrNull { it.id == id }?.let { app.store.songSaved(it, false) }
}

/** the player's save button: save the song, its progress while it comes, a tick once it is here (a tap then removes it) */
@Composable
private fun SongSaveButton(app: AppState, s: Song) {
    if (!LocalPlatform.current.canDownload) return
    val saved = app.offline.saved.collectAsState().value.items.containsKey(s.id)
    val p = app.offline.progress[s.id]
    when {
        p != null -> IconButton(onClick = { app.offline.cancel(s.id) }) {
            CircularProgressIndicator(progress = { p }, modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp, color = LocalContentColor.current)
        }
        saved -> IconButton(onClick = { dropSong(app, s.id); app.toast(tr("Removed from downloads")) }) { Icon(Sym.DownloadDone.fill, tr("Remove download")) }
        else -> IconButton(onClick = { saveSong(app, s) }) { Icon(Sym.Download.outline, tr("Save song for offline")) }
    }
}

/** the seek bar and the times under it: dragging moves the thumb; the song jumps when it is let go */
@Composable
private fun SeekRow(app: AppState) {
    val st by app.player.state.collectAsState()
    val c = MaterialTheme.colorScheme
    var drag by remember { mutableStateOf<Float?>(null) }
    val dur = st.durationMs.coerceAtLeast(1)
    // a thin line with a round handle that grows while held, as YouTube Music's (Material's new
    // slider, with its tall bar of a handle and a gap in the line, looked out of place here);
    // white on the dark page (black on the light one), the rest a faint line
    Track(
        value = (st.positionMs.toFloat() / dur).coerceIn(0f, 1f), color = c.onBackground,
        onDrag = { drag = it }, onDone = { app.player.seekTo((it * dur).toLong()); drag = null },
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp),
        rail = c.onBackground.copy(alpha = 0.18f), rounded = true,
        label = tr("Seek bar"), state = tr("{a} of {b}").replace("{a}", durationMs(st.positionMs)).replace("{b}", durationMs(st.durationMs)),
    )
    Row(Modifier.fillMaxWidth()) {
        Text(durationMs(drag?.let { (it * dur).toLong() } ?: st.positionMs), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        Text(if (st.durationMs > 0) durationMs(st.durationMs) else "", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
    }
}

/** the big round play button that dips when pressed */
@Composable
private fun BigPlay(app: AppState, size: androidx.compose.ui.unit.Dp) {
    val st by app.player.state.collectAsState()
    val c = MaterialTheme.colorScheme
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val dip by animateFloatAsState(if (down) 0.9f else 1f, if (down) tween(90) else spring(dampingRatio = 0.5f, stiffness = 500f))
    Box(Modifier.size(size).graphicsLayer { scaleX = dip; scaleY = dip }.clip(CircleShape).background(c.onBackground)
        .clickable(interactionSource = press, indication = androidx.compose.material3.ripple()) { if (st.playing) app.player.pause() else app.player.play() }, contentAlignment = Alignment.Center) {
        if (st.buffering && !st.playing) CircularProgressIndicator(Modifier.size(size * 0.4f), color = c.background, strokeWidth = 3.dp)
        else Icon(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play"), Modifier.size(size * 0.52f), tint = c.background)
    }
}

@Composable
private fun LyricsPanel(app: AppState, s: Song, tone: Color? = null) {
    var found by remember(s.id) { mutableStateOf(lyricsCache[s.id]) }
    var done by remember(s.id) { mutableStateOf(lyricsCache.containsKey(s.id)) }
    LaunchedEffect(s.id) {
        lyricsWanted = true
        if (done) return@LaunchedEffect
        val f = runCatching { Lyrics.find(s) }.getOrNull()
        lyricsCache[s.id] = f; lyricsCached++
        found = f; done = true
    }
    val f = found
    when {
        !done -> Busy(Modifier.fillMaxWidth().padding(32.dp))
        f == null || f.lines.isEmpty() -> Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tr("No lyrics found for this song"), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Text(tr("Lyrics come from LRCLIB"), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> {
            val st by app.player.state.collectAsState()
            if (f.synced) {
                val clock = rememberSongClock(st.positionMs, st.playing, st.speed)
                SyncedLyrics(f.lines, clock, { app.player.seekTo(it) }, tr(if (f.youTube) "Lyrics from YouTube Music" else "Lyrics come from LRCLIB"), Modifier.fillMaxSize(), app.store.settings.value.lyricsAt,
                    flat = tone?.let { androidx.compose.ui.graphics.lerp(it, Color.White, 0.62f) })
                return
            }
            val list = rememberLazyListState()
            val cur = if (!f.synced) -1 else f.lines.indexOfLast { it.ms <= st.positionMs + 300 }
            var readAt by remember { mutableStateOf(0L) }
            LaunchedEffect(list) {
                list.interactionSource.interactions.collect { if (it is DragInteraction.Start || it is DragInteraction.Stop) readAt = Sys.nowMs() }
            }
            LaunchedEffect(cur) {
                if (cur < 0 || Sys.nowMs() - readAt < 3500) return@LaunchedEffect
                val h = list.layoutInfo.viewportSize.height
                val seen = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == cur }
                if (seen != null) list.animateScrollBy(seen.offset - h * 0.3f, tween(650, easing = Motion.standard))
                else list.animateScrollToItem((cur - 2).coerceAtLeast(0))
            }
            val c = MaterialTheme.colorScheme
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 200.dp)) {
                itemsIndexed(f.lines) { i, l ->
                    val lit by animateFloatAsState(if (i == cur) 1f else 0f, tween(380, easing = Motion.standard))
                    val dim = c.onSurfaceVariant.copy(alpha = if (i < cur) 0.45f else 0.7f)
                    Text(
                        l.text.ifEmpty { "♪" },
                        Modifier.fillMaxWidth().then(if (f.synced) Modifier.tvClickable(RoundedCornerShape(8.dp)) { readAt = 0L; app.player.seekTo(l.ms) } else Modifier)
                            .padding(vertical = if (f.synced) 7.dp else 2.dp, horizontal = 4.dp)
                            .graphicsLayer {
                                val k = 1f + 0.06f * lit
                                scaleX = k; scaleY = k
                                transformOrigin = TransformOrigin(0f, 0.5f)
                            },
                        style = if (f.synced) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                        fontWeight = if (f.synced) FontWeight.Bold else null,
                        color = if (!f.synced) c.onBackground else lerp(dim, c.onBackground, lit),
                    )
                }
                item {
                    Text(tr(if (f.youTube) "Lyrics from YouTube Music" else "Lyrics come from LRCLIB"), Modifier.padding(top = 20.dp),
                        style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun QueuePanel(app: AppState) {
    val pb = app.playback
    val list = rememberLazyListState(initialFirstVisibleItemIndex = pb.songAt.coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
        itemsIndexed(pb.songs, key = { i, s -> "$i" + s.id }) { i, s ->
            SongRow(app, s, playing = i == pb.songAt, onRemove = if (i > pb.songAt) ({ pb.removeSong(i) }) else null) { pb.playSongAt(i) }
        }
        item {
            Text(tr(if (pb.repeat == 1) "The queue starts again after the last song" else "Songs like these are added near the end"),
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
