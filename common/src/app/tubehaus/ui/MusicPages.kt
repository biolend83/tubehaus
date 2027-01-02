package app.tubehaus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.data.CardMeta
import app.tubehaus.engine.AlbumPage
import app.tubehaus.engine.ArtistPage
import app.tubehaus.engine.Music
import kotlinx.coroutines.launch

internal val albums = HashMap<String, AlbumPage>()
internal val artists = HashMap<String, ArtistPage>()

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
                        Img(p.art, Modifier.widthIn(max = 260.dp).fillMaxWidth(0.65f).aspectRatio(1f).clip(Round(24.dp)))
                        Text(p.title.ifEmpty { title }, Modifier.padding(top = 16.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                        if (p.artist.isNotEmpty()) TextButton(onClick = { if (p.artistId.isNotEmpty()) app.go(Screen.Artist(p.artistId, p.artist)) }) { Text(p.artist) }
                        Text(listOf(p.subtitle, p.info).filter { it.isNotEmpty() }.joinToString(" • "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                        PlayButtons(enabled = p.songs.isNotEmpty(), play = { app.playback.playSongs(p.songs, 0) }, shuffle = { app.playback.playSongs(p.songs, (p.songs.indices).random(), shuffled = true) })
                        if (p.songs.isNotEmpty()) {
                            val apart = app.store.settings.state.collectAsState().value.musicApart
                            val likes = app.store.lib.state.collectAsState().value.likes.takeIf { !apart }.orEmpty()
                            val songs = app.store.music.state.collectAsState().value.liked
                            fun on(id: String) = likes.any { it.id == id } || songs.any { it.id == id }
                            val all = p.songs.all { s -> on(s.id) }
                            TextButton(onClick = {
                                for (s in p.songs) if (all || !on(s.id)) toggleSongLike(app, s)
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
