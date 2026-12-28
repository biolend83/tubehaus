package app.tubehaus.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import app.tubehaus.data.KeptQueue
import app.tubehaus.data.Meta
import app.tubehaus.data.PlaylistData
import app.tubehaus.data.SongMeta
import app.tubehaus.engine.AlbumPage
import app.tubehaus.engine.ArtistPage
import app.tubehaus.engine.Music
import app.tubehaus.engine.MusicCard
import app.tubehaus.engine.MusicResults
import app.tubehaus.engine.Net
import app.tubehaus.engine.Song
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.song
import app.tubehaus.ui.L
import app.tubehaus.ui.song
import app.tubehaus.ui.toggleSongLike
import app.tubehaus.ui.tr
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

internal enum class VoiceKind { BLANK, PLAYLIST, ALBUM, ARTIST, SONG, GENERIC }

internal data class VoiceRequest(
    val kind: VoiceKind,
    val query: String,
    val artist: String = "",
    val album: String = "",
    val title: String = "",
    val playlist: String = "",
)

internal sealed interface ResumptionTarget {
    data class Songs(val list: List<Song>) : ResumptionTarget
    data class Videos(val list: List<Video>) : ResumptionTarget
    /** the music queue as it was left (#491): its song playing then, and where in it */
    data class Kept(val song: Song, val posMs: Long) : ResumptionTarget
    data object Empty : ResumptionTarget
}

/**
 * Android Auto: the lists the car shows (Music, Home, Subscriptions, Library) and search, by
 * typing or by voice. A song picked in Music plays through Playback's music queue and radio; a
 * video picked elsewhere plays as a video with the rest of that list after it. While a car is
 * connected only the sound is loaded.
 */
@OptIn(UnstableApi::class)
class CarLibrary(private val ctx: Context) : MediaLibrarySession.Callback {
    companion object {
        const val ROOT = "root"
        const val MUSIC = "m:root"
        const val MUSIC_PICKS = "m:picks"
        const val MUSIC_RECENT = "m:recent"
        const val MUSIC_LIKED = "m:liked"
        const val MUSIC_SAVED = "m:saved"
        const val MUSIC_OPENED = "m:opened"
        const val MUSIC_PL = "m:pl:"
        const val MUSIC_ALBUM = "m:album:"
        const val MUSIC_ARTIST = "m:artist:"
        const val MUSIC_MIX = "m:mix:"
        const val MUSIC_RADIO = "m:radio"
        const val MUSIC_SHUFFLE = "m:shuffle"
        /** the kept music queue (#491), played whole from where it was left */
        const val MUSIC_KEPT = "m:kept"
        const val SHUFFLE_ALL = "all"
        const val HOME = "home"
        const val SUBS = "subs"
        const val HISTORY = "history"
        const val LIBRARY = "library"
        const val WL = "wl"
        const val LIKES = "likes"
        const val OFFLINE = "offline"
        const val SEARCH = "search"
        const val MUSIC_SEARCH = "m:search"
        const val PL = "pl:"
        const val EXTRA_FOCUS = "android.intent.extra.focus"
        const val EXTRA_TITLE = "android.intent.extra.title"
        const val EXTRA_ARTIST = "android.intent.extra.artist"
        const val EXTRA_ALBUM = "android.intent.extra.album"
        const val EXTRA_PLAYLIST = "android.intent.extra.playlist"
        const val EXTRA_GENRE = "android.intent.extra.genre"
        const val FOCUS_AUDIO = "vnd.android.cursor.item/audio"
        const val FOCUS_ARTIST = "vnd.android.cursor.item/artist"
        const val FOCUS_ALBUM = "vnd.android.cursor.item/album"
        const val FOCUS_PLAYLIST = "vnd.android.cursor.item/playlist"
        const val FOCUS_GENRE = "vnd.android.cursor.item/genre"
        /** the most a list shows (and a queue takes) */
        const val MAX = 100
        val LIKE: SessionCommand by lazy { SessionCommand("app.tubehaus.LIKE", Bundle.EMPTY) }
        val SHUFFLE: SessionCommand by lazy { SessionCommand("app.tubehaus.SHUFFLE", Bundle.EMPTY) }
        val REPEAT: SessionCommand by lazy { SessionCommand("app.tubehaus.REPEAT", Bundle.EMPTY) }

        internal fun selectResumption(lastWasMusic: Boolean, recentSongs: List<SongMeta>, hist: List<Meta>, kept: KeptQueue? = null): ResumptionTarget {
            val songs = recentSongs.take(MAX).map { it.song() }
            val videos = hist.take(MAX).map { it.video() }
            val keptAt = kept?.let { k -> k.songs.getOrNull(k.at)?.let { ResumptionTarget.Kept(it.song(), k.pos * 1000) } }
            return when {
                lastWasMusic && keptAt != null -> keptAt
                lastWasMusic && songs.isNotEmpty() -> ResumptionTarget.Songs(songs)
                videos.isNotEmpty() -> ResumptionTarget.Videos(videos)
                songs.isNotEmpty() -> ResumptionTarget.Songs(songs)
                else -> ResumptionTarget.Empty
            }
        }

        /** a list's id and the item's id out of a playable media id */
        internal fun split(mediaId: String): Pair<String, String>? {
            val i = mediaId.lastIndexOf('|')
            if (i <= 0 || i == mediaId.length - 1) return null
            return mediaId.substring(0, i) to mediaId.substring(i + 1)
        }

        internal fun isMusicParent(parent: String): Boolean = parent.startsWith("m:")

        internal fun shouldAutoRadio(parent: String): Boolean =
            isMusicParent(parent) && parent != MUSIC_SAVED && !parent.startsWith(MUSIC_ALBUM) && !parent.startsWith(MUSIC_PL)

        internal fun cardFolderId(kind: String, id: String): String = when {
            kind == "artist" || id.startsWith("UC") -> MUSIC_ARTIST + id
            kind == "playlist" || id.startsWith("VL") -> MUSIC_MIX + id.removePrefix("VL")
            else -> MUSIC_ALBUM + id
        }

        private fun normKey(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

        internal fun parseVoiceRequest(
            query: String?,
            focus: String?,
            title: String?,
            artist: String?,
            album: String?,
            playlist: String?,
            genre: String?,
        ): VoiceRequest {
            val q = query?.trim().orEmpty()
            val f = focus?.trim().orEmpty()
            val t = title?.trim().orEmpty()
            val ar = artist?.trim().orEmpty()
            val al = album?.trim().orEmpty()
            val pl = playlist?.trim().orEmpty()
            val g = genre?.trim().orEmpty()
            if (q.isEmpty() && t.isEmpty() && ar.isEmpty() && al.isEmpty() && pl.isEmpty() && g.isEmpty()) {
                return VoiceRequest(VoiceKind.BLANK, "")
            }
            val kind = when {
                f == FOCUS_PLAYLIST || (pl.isNotEmpty() && f != FOCUS_AUDIO && f != FOCUS_ALBUM && f != FOCUS_ARTIST) -> VoiceKind.PLAYLIST
                f == FOCUS_ALBUM || (al.isNotEmpty() && t.isEmpty() && f != FOCUS_ARTIST && f != FOCUS_AUDIO) -> VoiceKind.ALBUM
                f == FOCUS_ARTIST || (ar.isNotEmpty() && t.isEmpty() && al.isEmpty() && f != FOCUS_AUDIO) -> VoiceKind.ARTIST
                f == FOCUS_AUDIO || t.isNotEmpty() -> VoiceKind.SONG
                f == FOCUS_GENRE || g.isNotEmpty() -> VoiceKind.SONG
                else -> VoiceKind.GENERIC
            }
            val resolvedQuery = when (kind) {
                VoiceKind.PLAYLIST -> pl.ifEmpty { q }
                VoiceKind.ALBUM -> listOf(al, ar).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { q }
                VoiceKind.ARTIST -> ar.ifEmpty { q }
                VoiceKind.SONG -> listOf(t, ar).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { g }.ifEmpty { q }
                VoiceKind.GENERIC, VoiceKind.BLANK -> q
            }
            return VoiceRequest(kind, resolvedQuery, artist = ar, album = al, title = t, playlist = pl)
        }

        internal fun matchLocalPlaylist(query: String, playlists: Map<String, PlaylistData>): Pair<String, PlaylistData>? {
            val nq = normKey(query)
            if (nq.isEmpty()) return null
            val entries = playlists.entries.map { it.key to it.value }
            fun findIn(pool: List<Pair<String, PlaylistData>>): Pair<String, PlaylistData>? {
                pool.firstOrNull { normKey(it.second.title) == nq }?.let { return it }
                return pool
                    .mapNotNull { entry ->
                        val nt = normKey(entry.second.title)
                        if (nt.isNotEmpty() && (nt.contains(nq) || nq.contains(nt))) entry to nt.length else null
                    }
                    .minByOrNull { it.second }
                    ?.first
            }
            return findIn(entries.filter { it.second.music }) ?: findIn(entries.filter { !it.second.music })
        }

        internal fun enrichPlaylistSongs(items: List<Meta>, known: List<SongMeta>): List<Song> {
            val byId = buildMap<String, SongMeta> {
                for (s in known) putIfAbsent(s.id, s)
            }
            return items.map { m ->
                val k = byId[m.id]
                Song(
                    id = m.id,
                    title = m.title.ifEmpty { k?.title.orEmpty() },
                    artist = m.author.ifEmpty { k?.artist.orEmpty() },
                    artistId = m.authorId.ifEmpty { k?.artistId.orEmpty() },
                    album = k?.album.orEmpty(),
                    albumId = k?.albumId.orEmpty(),
                    lengthSec = m.len.takeIf { it > 0 } ?: (k?.len ?: 0),
                    art = k?.art.orEmpty(),
                )
            }
        }
    }

    private val app get() = ctx.tube.state

    /** the last list shown for each folder: a picked video or song plays on with the ones after it */
    val shown = ConcurrentHashMap<String, List<Video>>()
    val shownSongs = ConcurrentHashMap<String, List<Song>>()
    private var picksCache: Pair<String, List<Song>> = "" to emptyList()
    private val albumCache = ConcurrentHashMap<String, AlbumPage>()
    private val artistCache = ConcurrentHashMap<String, ArtistPage>()
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (isCar(session, controller)) ctx.tube.platform.androidPlayer.audioOnly(true)
        // the heart, shuffle, and repeat in the notification / car. The defaults for this controller, not
        // super.onConnect: since Media3 1.11 that is a stand-in with no commands at all, and taking its lists gave every
        // controller none, the system's notification one too: no notification, no lock screen or car controls (#631, #633)
        val r = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller).build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(r.availableSessionCommands.buildUpon().add(LIKE).add(SHUFFLE).add(REPEAT).build())
            .setAvailablePlayerCommands(r.availablePlayerCommands)
            .setMediaButtonPreferences(mediaButtons())
            .build()
    }

    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            LIKE.customAction -> toggleLike()
            SHUFFLE.customAction -> if (app.playback.music) app.playback.toggleShuffle()
            REPEAT.customAction -> if (app.playback.music) app.playback.cycleRepeat()
            else -> return super.onCustomCommand(session, controller, customCommand, args)
        }
        session.setMediaButtonPreferences(mediaButtons())
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /** what plays now is liked: a song among the favourite songs, a video among the liked videos */
    fun liked(): Boolean {
        val song = app.playback.song
        if (song != null) return app.store.music.value.liked.any { it.id == song.id } || app.store.lib.value.likes.any { it.id == song.id }
        val id = app.playback.video?.id ?: return false
        return app.store.lib.value.likes.any { it.id == id }
    }

    private fun toggleLike() {
        val song = app.playback.song
        if (song != null) { toggleSongLike(app, song); return }
        val v = app.playback.video ?: return
        app.store.setInList("likes", v, !liked())
    }

    fun likeButton(): CommandButton =
        CommandButton.Builder(if (liked()) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setDisplayName(tr("Like")).setSessionCommand(LIKE).build()

    fun shuffleButton(): CommandButton =
        CommandButton.Builder(if (app.playback.shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
            .setDisplayName(tr("Shuffle")).setSessionCommand(SHUFFLE).build()

    fun repeatButton(): CommandButton {
        val icon = when (app.playback.repeat) {
            1 -> CommandButton.ICON_REPEAT_ALL
            2 -> CommandButton.ICON_REPEAT_ONE
            else -> CommandButton.ICON_REPEAT_OFF
        }
        return CommandButton.Builder(icon).setDisplayName(tr("Repeat")).setSessionCommand(REPEAT).build()
    }

    fun mediaButtons(): List<CommandButton> =
        if (app.playback.music) listOf(likeButton(), shuffleButton(), repeatButton()) else listOf(likeButton())

    // whether a car is still there is read from the controllers connected now, not counted: a count could stay
    // above zero when a car went without saying so, and the picture stayed off until the app was closed (#129)
    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        if (!isCar(session, controller)) return
        val still = session.connectedControllers.any { it != controller && isCar(session, it) }
        if (!still) ctx.tube.platform.androidPlayer.audioOnly(false)
    }

    private fun isCar(s: MediaSession, c: MediaSession.ControllerInfo) = s.isAutoCompanionController(c) || s.isAutomotiveController(c)

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
        // the phone's "recent media" card asks for this too: only the car gets the lists
        if (params?.isRecent == true) return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_NOT_SUPPORTED))
        L.lang = app.store.settings.value.lang.ifEmpty { "en" }
        val extras = Bundle().apply {
            putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
        }
        return Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "TubeHaus"), LibraryParams.Builder().setExtras(extras).build()))
    }

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
        val (parent, id) = split(mediaId) ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
        if (isMusicParent(parent)) {
            val item = when (parent) {
                MUSIC_SHUFFLE -> shuffleItem()
                MUSIC_RADIO -> radioItem(id, "", "")
                else -> {
                    val s = shownSongs[parent]?.firstOrNull { it.id == id } ?: Song(id, "", "")
                    song(parent, s, downloaded = parent == MUSIC_SAVED)
                }
            }
            return Futures.immediateFuture(LibraryResult.ofItem(item, null))
        }
        val v = shown[parent]?.firstOrNull { it.id == id } ?: Video(id, "")
        return Futures.immediateFuture(LibraryResult.ofItem(video(parent, v), null))
    }

    override fun onGetChildren(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        val items = when {
            parentId == ROOT -> listOf(
                folder(MUSIC, tr("Music"), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                folder(HOME, tr("Home"), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_VIDEOS),
                folder(SUBS, tr("Subscriptions"), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_VIDEOS),
                folder(LIBRARY, tr("Library"), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            )
            parentId == LIBRARY -> buildList {
                add(folder(HISTORY, tr("History")))
                add(folder(WL, tr("Watch later")))
                add(folder(LIKES, tr("Liked videos")))
                add(folder(OFFLINE, tr("Downloads")))
                for ((id, p) in app.store.lib.value.playlists) if (!p.music) add(folder(PL + id, p.title, mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST))
            }
            parentId == MUSIC -> musicRoot()
            parentId == MUSIC_OPENED -> app.store.music.value.opened.take(MAX).map { c ->
                musicCardItem(MusicCard(c.id, c.title, c.subtitle, c.art, c.kind), gridItem = true)
            }
            parentId.startsWith(MUSIC_ARTIST) -> artistChildren(parentId)
            isMusicParent(parentId) -> songs(parentId).also { shownSongs[parentId] = it }.map { song(parentId, it, downloaded = parentId == MUSIC_SAVED) }
            else -> videos(parentId).also { shown[parentId] = it }.map { video(parentId, it) }
        }
        LibraryResult.ofItemList(pageOf(items, page, pageSize), params)
    }

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
        app.scope.launch {
            val items = runCatching { buildSearchItems(searchAll(query)) }.getOrDefault(emptyList())
            session.notifySearchResultChanged(browser, query, items.size, params)
        }
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        val res = lastSearch?.takeIf { it.query == query } ?: searchAll(query)
        LibraryResult.ofItemList(pageOf(buildSearchItems(res), page, pageSize), params)
    }

    private data class CarSearchResults(
        val query: String,
        val songs: List<Song>,
        val albums: List<MusicCard>,
        val artists: List<MusicCard>,
        val videos: List<Video>,
    )

    @Volatile private var lastSearch: CarSearchResults? = null

    private suspend fun searchAll(q: String): CarSearchResults = coroutineScope {
        val musicDeferred = async {
            runCatching { Music.search(q) }.getOrElse { MusicResults(emptyList(), emptyList(), emptyList()) }
        }
        val videoDeferred = async {
            runCatching {
                YouTube.search(q, YouTube.Filter.VIDEOS).items.filterIsInstance<Video>().filter { !it.short }
            }.getOrDefault(emptyList())
        }
        val music = musicDeferred.await()
        val songs = music.songs.take(20)
        val songIds = songs.map { it.id }.toHashSet()
        val videos = videoDeferred.await().filter { it.id !in songIds }.take(20)
        CarSearchResults(q, songs, music.albums.take(8), music.artists.take(6), videos).also {
            shownSongs[MUSIC_SEARCH] = songs
            shown[SEARCH] = videos
            lastSearch = it
        }
    }

    private fun buildSearchItems(res: CarSearchResults): List<MediaItem> = buildList {
        val songsGroup = tr("Songs")
        for (s in res.songs) {
            if (size >= MAX) break
            add(song(MUSIC_SEARCH, s, groupTitle = songsGroup))
        }
        val albumsGroup = tr("Albums")
        for (a in res.albums) {
            if (size >= MAX) break
            add(musicCardItem(a, groupTitle = albumsGroup, gridItem = true))
        }
        val artistsGroup = tr("Artists")
        for (ar in res.artists) {
            if (size >= MAX) break
            add(musicCardItem(ar, groupTitle = artistsGroup, gridItem = true))
        }
        val videosGroup = tr("Videos")
        for (v in res.videos) {
            if (size >= MAX) break
            add(video(SEARCH, v, groupTitle = videosGroup))
        }
    }

    /** "Hey Google, play … on TubeHaus": routes voice intents across music, playlists, albums, artists, and videos */
    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
        val meta = mediaItems.firstOrNull()?.requestMetadata
        val ex = meta?.extras
        val isVoice = meta != null && (meta.searchQuery != null || ex?.containsKey(EXTRA_FOCUS) == true)
        if (!isVoice) return Futures.immediateFuture(mediaItems)
        val req = parseVoiceRequest(
            query = meta?.searchQuery,
            focus = ex?.getString(EXTRA_FOCUS),
            title = ex?.getString(EXTRA_TITLE),
            artist = ex?.getString(EXTRA_ARTIST),
            album = ex?.getString(EXTRA_ALBUM),
            playlist = ex?.getString(EXTRA_PLAYLIST),
            genre = ex?.getString(EXTRA_GENRE),
        )
        return future { resolveVoice(req) }
    }

    private suspend fun resolveVoice(req: VoiceRequest): List<MediaItem> {
        when (req.kind) {
            VoiceKind.BLANK -> {
                for (parent in listOf(MUSIC_PICKS, MUSIC_RECENT, MUSIC_LIKED, MUSIC_SAVED)) {
                    val list = songs(parent)
                    if (list.isNotEmpty()) {
                        shownSongs[parent] = list
                        return list.map { song(parent, it, downloaded = parent == MUSIC_SAVED) }
                    }
                }
                return videos(HOME).also { shown[HOME] = it }.map { video(HOME, it) }
            }
            VoiceKind.PLAYLIST -> {
                val nq = normKey(req.query)
                val builtIn = when (nq) {
                    "likedsongs", "favorites", "favourites", normKey(tr("Liked songs")) -> MUSIC_LIKED
                    "downloads", "saved", "offlinesongs", normKey(tr("Downloads")) -> MUSIC_SAVED
                    "recentlyplayed", "recent", normKey(tr("Recently played")) -> MUSIC_RECENT
                    "quickpicks", normKey(tr("Quick picks")) -> MUSIC_PICKS
                    else -> null
                }
                if (builtIn != null) {
                    val list = songs(builtIn)
                    if (list.isNotEmpty()) {
                        shownSongs[builtIn] = list
                        return list.map { song(builtIn, it, downloaded = builtIn == MUSIC_SAVED) }
                    }
                }
                matchLocalPlaylist(req.query, app.store.lib.value.playlists)?.let { (id, pl) ->
                    if (pl.music) {
                        val parent = MUSIC_PL + id
                        val list = songs(parent)
                        if (list.isNotEmpty()) {
                            shownSongs[parent] = list
                            return list.map { song(parent, it) }
                        }
                    } else {
                        val parent = PL + id
                        val list = videos(parent)
                        if (list.isNotEmpty()) {
                            shown[parent] = list
                            return list.map { video(parent, it) }
                        }
                    }
                }
                return resolveVoiceSearch(req.query)
            }
            VoiceKind.ALBUM -> {
                val res = runCatching { Music.search(req.query) }.getOrNull()
                val album = res?.albums?.firstOrNull()
                if (album != null) {
                    val parent = MUSIC_ALBUM + album.id
                    val tracks = songs(parent)
                    if (tracks.isNotEmpty()) {
                        shownSongs[parent] = tracks
                        return tracks.map { song(parent, it) }
                    }
                }
                val fallback = res?.songs.orEmpty().take(MAX)
                if (fallback.isNotEmpty()) {
                    shownSongs[MUSIC_SEARCH] = fallback
                    return fallback.map { song(MUSIC_SEARCH, it) }
                }
                return resolveVoiceSearch(req.query)
            }
            VoiceKind.ARTIST -> {
                val res = runCatching { Music.search(req.query) }.getOrNull()
                val artist = res?.artists?.firstOrNull()
                if (artist != null) {
                    val page = artistCache[artist.id] ?: runCatching { Music.artist(artist.id) }.getOrNull()?.also {
                        if (artistCache.size >= 30) artistCache.clear()
                        artistCache[artist.id] = it
                    }
                    val radioId = page?.radioId
                    if (!radioId.isNullOrEmpty()) {
                        val parent = MUSIC_MIX + radioId
                        val tracks = songs(parent)
                        if (tracks.isNotEmpty()) {
                            shownSongs[parent] = tracks
                            return tracks.map { song(parent, it) }
                        }
                    }
                    val top = page?.songs.orEmpty().take(MAX)
                    if (top.isNotEmpty()) {
                        val parent = MUSIC_ARTIST + artist.id
                        shownSongs[parent] = top
                        return top.map { song(parent, it) }
                    }
                }
                val fallback = res?.songs.orEmpty().take(MAX)
                if (fallback.isNotEmpty()) {
                    shownSongs[MUSIC_SEARCH] = fallback
                    return fallback.map { song(MUSIC_SEARCH, it) }
                }
                return resolveVoiceSearch(req.query)
            }
            VoiceKind.SONG, VoiceKind.GENERIC -> return resolveVoiceSearch(req.query)
        }
    }

    private suspend fun resolveVoiceSearch(q: String): List<MediaItem> {
        if (q.isBlank()) return emptyList()
        val res = searchAll(q)
        return if (res.songs.isNotEmpty()) res.songs.map { song(MUSIC_SEARCH, it) }
        else res.videos.map { video(SEARCH, it) }
    }

    /** Play in the car with nothing loaded: the music queue as it was left (#491), else the last song or video you played */
    override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val md = app.store.music.value
        val musicPool = md.recent.ifEmpty { md.liked }.ifEmpty { md.saved }
        return when (val target = selectResumption(md.lastWasMusic, musicPool, app.store.lib.value.hist, md.queue)) {
            is ResumptionTarget.Kept -> {
                shownSongs[MUSIC_KEPT] = listOf(target.song)
                Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(song(MUSIC_KEPT, target.song)), 0, target.posMs))
            }
            is ResumptionTarget.Songs -> {
                val parent = if (md.recent.isEmpty() && md.liked.isEmpty()) MUSIC_SAVED else MUSIC_RECENT
                shownSongs[parent] = target.list
                Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(song(parent, target.list[0], downloaded = parent == MUSIC_SAVED)), 0, C.TIME_UNSET))
            }
            is ResumptionTarget.Videos -> {
                shown[HISTORY] = target.list
                // asked to carry on, as Home's Continue: where it stopped, with Settings → Resume off too (#589)
                val first = target.list[0]
                val at = app.store.position(first.id)?.times(1000) ?: C.TIME_UNSET
                Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(video(HISTORY, first)), 0, at))
            }
            ResumptionTarget.Empty -> Futures.immediateFailedFuture(UnsupportedOperationException("nothing watched yet"))
        }
    }

    private fun musicRoot(): List<MediaItem> = buildList {
        val md = app.store.music.value
        if ((md.liked + md.saved + md.recent).isNotEmpty()) add(shuffleItem())
        if (md.recent.isNotEmpty() || md.liked.isNotEmpty()) add(folder(MUSIC_PICKS, tr("Quick picks"), mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST))
        add(folder(MUSIC_RECENT, tr("Recently played"), mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST))
        add(folder(MUSIC_LIKED, tr("Liked songs"), mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST))
        add(folder(MUSIC_SAVED, tr("Downloads"), mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST))
        add(folder(MUSIC_OPENED, tr("Your albums and artists"), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, gridChildren = true))
        val plTitle = tr("Playlists")
        for ((id, p) in app.store.lib.value.playlists) {
            if (p.music) add(folder(MUSIC_PL + id, p.title, mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST, groupTitle = plTitle))
        }
    }

    private suspend fun artistChildren(parentId: String): List<MediaItem> {
        val browseId = parentId.removePrefix(MUSIC_ARTIST)
        val page = artistCache[browseId] ?: runCatching { Music.artist(browseId) }.getOrNull()?.also {
            if (artistCache.size >= 30) artistCache.clear()
            artistCache[browseId] = it
        } ?: return emptyList()
        return buildList {
            page.radioId?.let { add(radioItem(it, page.name, page.art)) }
            val top = (page.songs.ifEmpty {
                if (page.name.isNotEmpty()) runCatching { Music.songsFor(page.name) }.getOrDefault(emptyList()) else emptyList()
            }).take(MAX)
            shownSongs[parentId] = top
            val songsGroup = tr("Songs")
            for (s in top) {
                if (size >= MAX) break
                add(song(parentId, s, groupTitle = songsGroup))
            }
            for ((shelfTitle, cards) in page.shelves) {
                for (c in cards) {
                    if (size >= MAX) break
                    if (c.kind == "album" || c.kind == "playlist") {
                        add(musicCardItem(c, groupTitle = shelfTitle, gridItem = true))
                    }
                }
                if (size >= MAX) break
            }
        }
    }

    private suspend fun songs(parent: String): List<Song> {
        val md = app.store.music.value
        val list = when {
            parent == MUSIC_PICKS -> {
                val seed = md.recent.firstOrNull()?.song() ?: md.liked.firstOrNull()?.song() ?: return emptyList()
                picksCache.takeIf { it.first == seed.id && it.second.isNotEmpty() }?.second
                    ?: runCatching { Music.radio(seed.id) }.getOrDefault(emptyList())
                        .filter { it.id != seed.id }
                        .ifEmpty { listOf(seed) }
                        .take(MAX)
                        .also { if (it.isNotEmpty()) picksCache = seed.id to it }
            }
            parent == MUSIC_RECENT -> md.recent.map { it.song() }
            parent == MUSIC_LIKED -> md.liked.map { it.song() }
            parent == MUSIC_SAVED -> md.saved.map { it.song() }
            parent.startsWith(MUSIC_PL) -> {
                val plId = parent.removePrefix(MUSIC_PL)
                val items = app.store.lib.value.playlists[plId]?.items.orEmpty()
                enrichPlaylistSongs(items, md.liked + md.saved + md.recent)
            }
            parent.startsWith(MUSIC_ALBUM) -> {
                val browseId = parent.removePrefix(MUSIC_ALBUM)
                val page = albumCache[browseId] ?: runCatching { Music.album(browseId) }.getOrNull()?.also {
                    if (albumCache.size >= 30) albumCache.clear()
                    albumCache[browseId] = it
                }
                page?.songs.orEmpty()
            }
            parent.startsWith(MUSIC_MIX) -> {
                val listId = parent.removePrefix(MUSIC_MIX)
                runCatching { Music.mix(listId) }.getOrDefault(emptyList())
            }
            else -> emptyList()
        }
        return list.take(MAX)
    }

    private suspend fun videos(parent: String): List<Video> {
        val lib = app.store.lib.value
        val list = when {
            parent == HOME -> app.rec.home(40)
            parent == SUBS -> app.feed.cached().ifEmpty { app.feed.all() }.filter { !it.short }
            parent == HISTORY -> lib.hist.map { it.video() }
            parent == WL -> lib.wl.map { it.video() }
            parent == LIKES -> lib.likes.map { it.video() }
            parent == OFFLINE -> app.offline.saved.value.items.values.sortedByDescending { it.at }.map { it.asVideo() }
            parent.startsWith(PL) -> lib.playlists[parent.removePrefix(PL)]?.items?.map { it.video() }.orEmpty()
            else -> emptyList()
        }
        return list.take(MAX)
    }

    private fun folder(
        id: String,
        title: String,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        groupTitle: String? = null,
        gridChildren: Boolean = false,
    ): MediaItem {
        val extras = Bundle().apply {
            if (groupTitle != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            if (gridChildren) putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        }
        return MediaItem.Builder().setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title).setIsBrowsable(true).setIsPlayable(false)
                    .setMediaType(mediaType)
                    .apply { if (!extras.isEmpty) setExtras(extras) }
                    .build(),
            ).build()
    }

    /** a video in a list: its id says which list, so the ones after it can follow */
    private fun video(parent: String, v: Video, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            if (groupTitle != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
        }
        return MediaItem.Builder().setMediaId("$parent|${v.id}")
            .setUri("tubehaus://video/${v.id}")
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(v.title).setArtist(v.author).setArtworkUri(ArtProvider.uri(ctx, v.id))
                    .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_VIDEO)
                    .apply { if (!extras.isEmpty) setExtras(extras) }
                    .build(),
            ).build()
    }

    /** a song in a music list: its id says which list, so the ones after it can follow */
    private fun song(parent: String, s: Song, groupTitle: String? = null, downloaded: Boolean = false): MediaItem {
        val extras = Bundle().apply {
            if (groupTitle != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            if (downloaded) putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
        }
        return MediaItem.Builder().setMediaId("$parent|${s.id}")
            .setUri("tubehaus://song/${s.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(s.title)
                    .setArtist(s.artist)
                    .apply { if (s.album.isNotEmpty()) setAlbumTitle(s.album) }
                    .setArtworkUri(ArtProvider.uriFor(ctx, s.id, s.art))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .apply { if (!extras.isEmpty) setExtras(extras) }
                    .build(),
            ).build()
    }

    private fun musicCardItem(c: MusicCard, groupTitle: String? = null, gridItem: Boolean = false): MediaItem {
        val type = when {
            c.kind == "artist" || c.id.startsWith("UC") -> MediaMetadata.MEDIA_TYPE_ARTIST
            c.kind == "playlist" || c.id.startsWith("VL") -> MediaMetadata.MEDIA_TYPE_PLAYLIST
            else -> MediaMetadata.MEDIA_TYPE_ALBUM
        }
        val extras = Bundle().apply {
            if (groupTitle != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            if (gridItem) putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        }
        return MediaItem.Builder().setMediaId(cardFolderId(c.kind, c.id))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(c.title)
                    .apply { if (c.subtitle.isNotEmpty()) setSubtitle(c.subtitle) }
                    .setArtworkUri(ArtProvider.uriFor(ctx, "", c.art))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(type)
                    .apply { if (!extras.isEmpty) setExtras(extras) }
                    .build(),
            ).build()
    }

    private fun shuffleItem() = MediaItem.Builder().setMediaId("$MUSIC_SHUFFLE|$SHUFFLE_ALL")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(tr("Shuffle my songs"))
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                .build(),
        ).build()

    private fun radioItem(playlistId: String, artistName: String, art: String) =
        MediaItem.Builder().setMediaId("$MUSIC_RADIO|$playlistId")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(tr("Start radio"))
                    .apply { if (artistName.isNotEmpty()) setArtist(artistName) }
                    .setArtworkUri(ArtProvider.uriFor(ctx, "", art))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            ).build()

    /** a list's id and the item's id out of a playable media id */
    fun split(mediaId: String): Pair<String, String>? = Companion.split(mediaId)

    private fun pageOf(items: List<MediaItem>, page: Int, size: Int): List<MediaItem> =
        if (size <= 0 || size == Int.MAX_VALUE) items else items.drop(page * size).take(size)

    /** runs [f] on the app's scope; a failed load shows an empty list rather than an error */
    private fun <T> future(f: suspend () -> T): ListenableFuture<T> {
        val r = SettableFuture.create<T>()
        app.scope.launch { runCatching { f() }.onSuccess { r.set(it) }.onFailure { r.setException(it) } }
        return r
    }
}

/**
 * The session's player: the app's ExoPlayer, except that a song or video picked in the car (or by
 * voice) is opened by the app's Playback, which finds its streams; and Next plays what comes next.
 */
@OptIn(UnstableApi::class)
class CarPlayer(private val ctx: Context, exo: Player, private val lib: CarLibrary) : ForwardingPlayer(exo) {
    companion object {
        internal fun toMedia3RepeatMode(repeat: Int): Int = when (repeat) {
            1 -> Player.REPEAT_MODE_ALL
            2 -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }

        internal fun fromMedia3RepeatMode(mode: Int): Int = when (mode) {
            Player.REPEAT_MODE_ALL -> 1
            Player.REPEAT_MODE_ONE -> 2
            else -> 0
        }

        /**
         * A car's Play right as a song or video ends (many send one with the track change): the session takes Play on an
         * ended player as "from the start", which played the same one again (#565). With something next, that goes on.
         * Not while the app opens one ([opening]): the next one already, or the kept queue's song at its place (#491),
         * which playback resumption opens on a player still empty, and so ended
         */
        internal fun endedWithNext(ended: Boolean, opening: Boolean, music: Boolean, repeat: Int, songAt: Int, songs: Int, hasNext: Boolean): Boolean =
            ended && !opening && !(music && repeat == 2) && (if (music) songAt + 1 < songs || repeat == 1 else hasNext)
    }

    private val app get() = ctx.tube.state
    private val listeners = CopyOnWriteArrayList<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        listeners += listener
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners -= listener
        super.removeListener(listener)
    }

    fun notifyMusicControlsChanged() {
        val shuffled = shuffleModeEnabled
        val rep = repeatMode
        val cmds = availableCommands
        for (l in listeners) {
            l.onShuffleModeEnabledChanged(shuffled)
            l.onRepeatModeChanged(rep)
            l.onAvailableCommandsChanged(cmds)
        }
    }

    override fun setMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) = open(items, startIndex, startPositionMs)
    override fun setMediaItems(items: List<MediaItem>, resetPosition: Boolean) = open(items, 0, C.TIME_UNSET)
    override fun setMediaItems(items: List<MediaItem>) = open(items, 0, C.TIME_UNSET)
    override fun setMediaItem(item: MediaItem) = open(listOf(item), 0, C.TIME_UNSET)
    override fun setMediaItem(item: MediaItem, startPositionMs: Long) = open(listOf(item), 0, startPositionMs)
    override fun setMediaItem(item: MediaItem, resetPosition: Boolean) = open(listOf(item), 0, C.TIME_UNSET)

    private fun open(items: List<MediaItem>, index: Int, startMs: Long) {
        val picked = items.getOrNull(index.coerceAtLeast(0)) ?: return
        val (parent, id) = lib.split(picked.mediaId) ?: return
        if (CarLibrary.isMusicParent(parent)) {
            openMusic(parent, id, picked)
            return
        }
        val list = lib.shown[parent].orEmpty()
        val at = list.indexOfFirst { it.id == id }
        val v = list.getOrNull(at) ?: Video(id, picked.mediaMetadata.title?.toString() ?: "", picked.mediaMetadata.artist?.toString() ?: "")
        val queue = if (at >= 0) list.drop(at + 1).filter { !it.live } else emptyList()
        app.playback.open(v, queue, startSec = startMs.takeIf { it > 0 && it != C.TIME_UNSET }?.let { it / 1000 })
    }

    private fun openMusic(parent: String, id: String, picked: MediaItem) {
        when (parent) {
            CarLibrary.MUSIC_SHUFFLE -> {
                val md = app.store.music.value
                val pool = (md.liked + md.saved + md.recent).distinctBy { it.id }.map { it.song() }.take(CarLibrary.MAX)
                if (pool.isNotEmpty()) app.playback.playSongs(pool, 0, radio = true, shuffled = true)
            }
            // the whole kept queue, from where it was left (#491)
            CarLibrary.MUSIC_KEPT -> app.playback.resumeQueue(autoplay = true)
            CarLibrary.MUSIC_RADIO -> {
                app.scope.launch {
                    val list = runCatching { Music.mix(id) }.getOrDefault(emptyList()).take(CarLibrary.MAX)
                    if (list.isNotEmpty()) app.playback.playSongs(list, 0, radio = true)
                }
            }
            else -> {
                val list = lib.shownSongs[parent].orEmpty()
                val at = list.indexOfFirst { it.id == id }
                val radio = CarLibrary.shouldAutoRadio(parent)
                if (at >= 0) {
                    app.playback.playSongs(list, at, radio = radio)
                } else {
                    val s = Song(
                        id = id,
                        title = picked.mediaMetadata.title?.toString() ?: "",
                        artist = picked.mediaMetadata.artist?.toString() ?: "",
                        album = picked.mediaMetadata.albumTitle?.toString() ?: "",
                    )
                    app.playback.playSongs(listOf(s), 0, radio = radio)
                }
            }
        }
    }

    override fun seekToNext() = app.playback.skipNext()
    override fun seekToNextMediaItem() = app.playback.skipNext()
    private fun endedWithNext() = endedWithNext(wrappedPlayer.playbackState == Player.STATE_ENDED, app.playback.opening(),
        app.playback.music, app.playback.repeat, app.playback.songAt, app.playback.songs.size, app.playback.next != null)
    // while the app opens a song or video, it starts it where it is to start: the session's seek to the start of an
    // ended player would play the one before again until then
    override fun seekToDefaultPosition() { if (endedWithNext()) app.playback.skipNext() else if (!app.playback.opening()) super.seekToDefaultPosition() }
    // a song waiting unloaded (#491: brought back, or it couldn't load) loads from its place, as the app's own Play does
    override fun play() { if (app.playback.playUnloaded()) return; if (endedWithNext()) app.playback.skipNext() else super.play() }
    override fun hasNextMediaItem(): Boolean = app.playback.next != null || app.playback.byChapters
    // music: Previous goes to the song before (or the start of this one); a video by chapters, to the chapter before
    override fun seekToPrevious() { if (app.playback.music || app.playback.byChapters) app.playback.previous() else super.seekToPrevious() }
    override fun seekToPreviousMediaItem() { if (app.playback.music || app.playback.byChapters) app.playback.previous() else super.seekToPreviousMediaItem() }
    override fun hasPreviousMediaItem(): Boolean = app.playback.music || app.playback.byChapters || super.hasPreviousMediaItem()

    override fun getShuffleModeEnabled(): Boolean = app.playback.music && app.playback.shuffle

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        if (!app.playback.music) return
        if (app.playback.shuffle != shuffleModeEnabled) app.playback.toggleShuffle()
    }

    override fun getRepeatMode(): Int = if (app.playback.music) toMedia3RepeatMode(app.playback.repeat) else super.getRepeatMode()

    override fun setRepeatMode(repeatMode: Int) {
        // a car sends its own "repeat all" along; the player holds one video at a time, so that repeated it for ever (#752)
        if (app.playback.music) app.playback.repeat = fromMedia3RepeatMode(repeatMode)
    }

    private fun withNext(c: Player.Commands): Player.Commands =
        if (wrappedPlayer.mediaItemCount == 0) c
        else c.buildUpon().addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .let { if (app.playback.music || app.playback.byChapters) it.addAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) else it }
            .let { if (app.playback.music) it.addAll(Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE) else it.remove(Player.COMMAND_SET_REPEAT_MODE) }
            .build()

    override fun getAvailableCommands(): Player.Commands = withNext(super.getAvailableCommands())
    override fun isCommandAvailable(command: Int): Boolean = withNext(super.getAvailableCommands()).contains(command)
}

/**
 * Thumbnails for the car's lists. Android Auto only loads pictures from content:// addresses, so
 * this fetches YouTube's (the 16:9 one without black bars) and hands over a copy kept in the cache.
 */
class ArtProvider : ContentProvider() {
    companion object {
        fun uri(ctx: Context, id: String): Uri = Uri.parse("content://${ctx.packageName}.art/$id.jpg")

        private val ID = Regex("[A-Za-z0-9_-]{11}")
        private val KEY = Regex("u_[0-9a-f]{24}")
        private val ALLOWED_HOSTS = setOf(
            "i.ytimg.com",
            "i9.ytimg.com",
            "lh3.googleusercontent.com",
            "yt3.googleusercontent.com",
            "yt3.ggpht.com",
        )
        private val urls = object : LinkedHashMap<String, String>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 1000
        }

        internal fun isAllowedArtUrl(raw: String): Boolean {
            val u = raw.toHttpUrlOrNull() ?: return false
            return u.isHttps && u.port == 443 && u.username.isEmpty() && u.password.isEmpty() && u.host.lowercase() in ALLOWED_HOSTS
        }

        internal fun register(url: String): String? {
            if (!isAllowedArtUrl(url)) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            val key = "u_" + hex.take(24)
            synchronized(urls) { urls[key] = url }
            return key
        }

        fun uriFor(ctx: Context, videoId: String, artUrl: String): Uri? {
            if (artUrl.isNotEmpty()) {
                register(artUrl)?.let { return Uri.parse("content://${ctx.packageName}.art/$it.jpg") }
            }
            return if (ID.matches(videoId)) uri(ctx, videoId) else null
        }

        internal fun isValidSegment(segment: String): Boolean = ID.matches(segment) || KEY.matches(segment)

        internal fun resolveTargetUrl(segment: String): String? = when {
            KEY.matches(segment) -> synchronized(urls) { urls[segment] }?.takeIf(::isAllowedArtUrl)
            ID.matches(segment) -> "https://i.ytimg.com/vi/$segment/mqdefault.jpg"
            else -> null
        }
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val seg = uri.lastPathSegment?.removeSuffix(".jpg")?.takeIf(::isValidSegment) ?: throw FileNotFoundException(uri.toString())
        val dir = File(context!!.cacheDir, "art").apply { mkdirs() }
        val f = File(dir, "$seg.jpg")
        if (f.length() == 0L) {
            val url = resolveTargetUrl(seg) ?: throw FileNotFoundException(uri.toString())
            val part = File(dir, "$seg.${Thread.currentThread().id}.part")
            try {
                Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw FileNotFoundException("HTTP ${r.code}")
                    part.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                }
                part.renameTo(f)
            } catch (e: Exception) {
                part.delete()
                throw FileNotFoundException(e.message)
            }
            // keep the newest few hundred
            dir.listFiles()?.filter { it.name.endsWith(".jpg") }?.sortedByDescending { it.lastModified() }?.drop(400)?.forEach { it.delete() }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
