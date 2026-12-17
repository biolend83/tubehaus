package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Music
import app.tubehaus.engine.Song
import app.tubehaus.engine.Video
import app.tubehaus.engine.VideoSong
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Music in this video" (#491): the songs YouTube names in the description, as cards in a row under it, as on
 * YouTube. A tap plays the song in the music player, then the video's other songs.
 */
@Composable
internal fun MusicCards(app: AppState, modifier: Modifier, after: () -> Unit) {
    val list = app.playback.videoMusic
    val v = app.playback.video
    if (list.isEmpty() || v == null) return
    // a song without a video of its own is looked up first: its card waits meanwhile
    var busy by remember(v.id) { mutableStateOf(-1) }
    Column(modifier) {
        Text(tr("Music in this video"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
        LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(list) { i, m ->
                Column(Modifier.width(128.dp).alpha(if (busy == i) 0.5f else 1f).tvClickable(Round(8.dp)) {
                    if (busy >= 0) return@tvClickable
                    busy = i
                    app.scope.launch {
                        try { playVideoMusic(app, list, i, v) } finally { busy = -1 }
                        after()
                    }
                }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(Round(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center) {
                        if (m.cover.isNotEmpty()) Img(m.cover, Modifier.fillMaxWidth().aspectRatio(1f))
                        else Icon(Sym.Music.fill, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(m.song, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    val by = listOf(m.artist, m.album).filter { it.isNotBlank() }.joinToString(" · ")
                    if (by.isNotEmpty()) Text(by, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * The same songs on a TV's watch page: a row under the buttons over the video, as "Up next" is ([first] takes the
 * cursor when it opens). A song chosen, [after] closes the row
 */
@Composable
internal fun TvMusicRow(app: AppState, first: FocusRequester, modifier: Modifier, after: () -> Unit) {
    val list = app.playback.videoMusic
    val v = app.playback.video
    if (list.isEmpty() || v == null) return
    var busy by remember(v.id) { mutableStateOf(-1) }
    LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(18.dp),
        contentPadding = PaddingValues(start = 56.dp, end = 120.dp, top = 8.dp, bottom = 8.dp)) {
        itemsIndexed(list) { i, m ->
            Column(Modifier.width(144.dp).let { if (i == 0) it.focusRequester(first) else it }.alpha(if (busy == i) 0.5f else 1f)
                .tvClickable(Round(10.dp)) {
                    if (busy >= 0) return@tvClickable
                    busy = i
                    app.scope.launch {
                        try { playVideoMusic(app, list, i, v) } finally { busy = -1 }
                        after()
                    }
                }.padding(6.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(Round(8.dp)).background(Color.White.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center) {
                    if (m.cover.isNotEmpty()) Img(m.cover, Modifier.fillMaxWidth().aspectRatio(1f))
                    else Icon(Sym.Music.fill, null, Modifier.size(40.dp), tint = Color.White.copy(alpha = 0.7f))
                }
                Text(m.song, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                val by = listOf(m.artist, m.album).filter { it.isNotBlank() }.joinToString(" · ")
                if (by.isNotEmpty()) Text(by, color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** letters and digits only, lower case, without what's in brackets: "Hold Up (Live)" -> "holdup" */
private fun plain(s: String) = s.lowercase().replace(Regex("""\(.*?\)"""), "").filter { it.isLetterOrDigit() }

/**
 * Song [i] of [list], the songs YouTube names for video [v], then the others, in the music player. A song without a
 * video of its own is looked up on YouTube Music (its album's track); not found, it is mostly [v] itself, a music
 * video: its one song, named in its title. Not that either (a vlog): the music search, for the listener to choose.
 * The others without a video are looked up one by one while the first plays, each to its place in the queue.
 * Playing, Now playing opens
 */
internal suspend fun playVideoMusic(app: AppState, list: List<VideoSong>, i: Int, v: Video) {
    val pb = app.playback
    val m = list.getOrNull(i) ?: return
    fun song(x: VideoSong, id: String) = Song(id, x.song, x.artist, album = x.album, art = x.cover)
    val self = list.size == 1 && plain(m.song).isNotEmpty() && plain(v.title).contains(plain(m.song))
    val songs = list.map { x -> x.videoId?.let { song(x, it) } }.toMutableList()
    if (songs[i] == null) {
        val page = app.current
        // its recording, which is no longer than v only when v is that song
        songs[i] = findSong(m, if (self) v.lengthSec else 0)
        if (pb.video?.id != v.id || app.current != page) return     // another video or page since: not taken away from it
        if (songs[i] == null && self) songs[i] = song(m, v.id).copy(lengthSec = v.lengthSec)
        if (songs[i] == null) { searchMusic(app, "${m.song} ${m.artist}".trim()); return }
    }
    val play = songs.filterNotNull()
    pb.playSongs(play, play.indexOf(songs[i]))
    // the song's cover, lyrics and queue, not the video's last picture (a song plays as sound)
    app.go(Screen.NowPlaying)
    if (songs.any { it == null }) app.scope.launch { fillIn(pb, list, songs, pb.queueMade) }
}

private suspend fun findSong(x: VideoSong, maxSec: Int = 0) =
    withTimeoutOrNull(8000) { runCatching { Music.songOf(x.song, x.artist, maxSec) }.getOrNull() }

/** the video's other songs without a video of their own: looked up one by one while the first plays, each to its
 *  place (after the song named before it); until the queue is made anew */
private suspend fun fillIn(pb: Playback, list: List<VideoSong>, songs: MutableList<Song?>, made: Int) {
    for (k in list.indices) {
        if (songs[k] != null) continue
        val s = findSong(list[k]) ?: continue
        if (songs.any { it?.id == s.id }) continue  // named twice
        songs[k] = s
        if (!pb.insertSong(made, songs.subList(0, k).lastOrNull { it != null }?.id, s)) return
    }
}
