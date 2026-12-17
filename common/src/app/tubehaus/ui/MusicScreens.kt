package app.tubehaus.ui

import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Sys
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.CardMeta
import app.tubehaus.engine.Music
import app.tubehaus.engine.MusicCard
import app.tubehaus.engine.MusicResults
import app.tubehaus.engine.Song
import app.tubehaus.engine.YouTube
import androidx.compose.foundation.clickable

/** a song's cover, square; a video's picture has black bars above and below, which are cut off */
@Composable
fun SongCover(s: Song, modifier: Modifier = Modifier, round: Int = 6) {
    Box(modifier.aspectRatio(1f).clip(Round(round.dp))) {
        if (s.art.isNotEmpty()) Img(s.art, Modifier.fillMaxSize())
        else Img(s.cover, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.34f; scaleY = 1.34f })
    }
}

internal fun Song.line(): String = listOf(artist, album, if (lengthSec > 0) duration(lengthSec) else "").filter { it.isNotEmpty() }.joinToString(" • ")

/** one song in a list: its cover (or its number on an album), title, artist; a menu with the queue and links */
@Composable
fun SongRow(app: AppState, s: Song, number: Int? = null, playing: Boolean = false, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(if (playing) c.secondaryContainer else c.background.copy(alpha = 0f))
            .tvClickable(Round(8.dp), onLongClick = { menu = true }, onClick = onClick)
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
        val liked = rememberSongLiked(app, s.id)
        IconButton(onClick = { toggleSongLike(app, s) }) {
            Icon(if (liked) Sym.Favorite.fill else Sym.Favorite.outline, tr("Like"), tint = if (liked) Red else c.onSurfaceVariant)
        }
        var listing by remember { mutableStateOf(false) }
        if (listing) PlaylistPicker(s.video(), app, music = true) { listing = false }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Sym.MoreVert.fill, tr("More")) }
            DropdownMenu(menu, { menu = false }) {
                val pb = app.playback
                DropdownMenuItem(text = { Text(tr("Add to playlist")) }, leadingIcon = { Icon(Sym.LibraryAdd.outline, null) }, onClick = { menu = false; listing = true })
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
    Column(Modifier.width(160.dp).tvClickable(Round(18.dp), onClick = onClick).padding(6.dp)) {
        Img(c.art, Modifier.fillMaxWidth().aspectRatio(1f).clip(if (round) CircleShape else Round(16.dp)))
        Text(c.title, Modifier.padding(top = 6.dp).fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = if (round) TextAlign.Center else null)
        if (c.subtitle.isNotEmpty()) Text(c.subtitle, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = if (round) TextAlign.Center else null)
    }
}

@Composable
internal fun CardShelf(app: AppState, title: String, cards: List<MusicCard>) {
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

internal fun CardMeta.card() = MusicCard(id, title, subtitle, art, kind)

// ---------------------------------------------------------------------------------------------- the tab

/** quick picks are a radio of the last song; asked once per song, not each time the tab opens */
private var picksFor = ""
private var picks: List<Song> = emptyList()
/** the last search's results, kept while you go into an album and come back */
private var lastTerm = ""
private var lastResults: MusicResults? = null
/** another person uses the app now */
internal fun forgetMusicSearch() { lastTerm = ""; lastResults = null }
/** the music tab, searching for [q] ("Music in this video": a song not found by itself) */
internal fun searchMusic(app: AppState, q: String) { lastTerm = q; lastResults = null; app.goUnder(Screen.Music, Screen.MusicSearch) }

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
    // Music's own playlists (made or imported here); the video playlists folded below them (Discord: "one separate for music")
    val all = lib.playlists.entries.filter { it.value.items.isNotEmpty() || it.value.music }.sortedByDescending { it.value.updated }
    val lists = all.filter { it.value.music }
    val videoLists = all.filter { !it.value.music }
    var videoListsOpen by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var making by remember { mutableStateOf(false) }
    if (importing) ImportPlaylistDialog(app) { importing = false }
    if (making) NameDialog(tr("New playlist"), "", { making = false }) { name ->
        app.store.newPlaylist(name, null, music = true); making = false
        app.toast(tr("Add songs with ⋮ → Add to playlist"))
    }
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                HomeSection(tr("Playlists"), if (lists.isEmpty()) "" else "${lists.size}", end = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(tr("New playlist"), Sym.Add.fill, height = 36.dp) { making = true }
                        PillButton(tr("Import a playlist"), Sym.LibraryAdd.outline, height = 36.dp) { importing = true }
                    }
                })
            }
            if (lists.isEmpty()) item {
                Text(tr("Paste a YouTube or YouTube Music playlist link to bring its songs here."), Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val shown = lists + if (videoListsOpen) videoLists else emptyList()
            items(shown, key = { "p" + it.key }) { (id, pl) ->
                val songs = pl.items.map { m -> Song(m.id, m.title, m.author, m.authorId, lengthSec = m.len) }
                Row(
                    Modifier.fillMaxWidth().tvClickable { if (songs.isEmpty()) app.go(Screen.Local(id)) else app.playback.playSongs(songs, 0) }.padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    songs.firstOrNull()?.let { SongCover(it, Modifier.size(48.dp).clip(Round(8.dp))) }
                        ?: Box(Modifier.size(48.dp).clip(Round(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) { Icon(Sym.QueueMusic.outline, null) }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(pl.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tr("{n} songs").replace("{n}", "${songs.size}"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (songs.isNotEmpty()) IconButton(onClick = { app.playback.playSongs(songs, 0, shuffled = true) }) { Icon(Sym.Shuffle.fill, tr("Shuffle")) }
                    if (songs.isNotEmpty()) IconButton(onClick = { remix(app, songs) }) { Icon(Sym.Tune.outline, tr("Remix")) }
                    IconButton(onClick = { app.go(Screen.Local(id)) }) { Icon(Sym.ChevronRight.outline, tr("Open")) }
                }
            }
            if (videoLists.isNotEmpty()) item(key = "videolists") {
                TextButton(onClick = { videoListsOpen = !videoListsOpen }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(tr(if (videoListsOpen) "Hide your video playlists" else "Your video playlists") + " (${videoLists.size})")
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
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(Round(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                    .tvClickable(Round(20.dp)) { app.go(Screen.Topic("Music")) }.padding(16.dp),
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
        LazyHorizontalGrid(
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
    val shape = Round(18.dp)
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
