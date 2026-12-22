package app.tubehaus.android

import androidx.media3.common.Player
import app.tubehaus.data.KeptQueue
import app.tubehaus.data.Meta
import app.tubehaus.data.PlaylistData
import app.tubehaus.data.ServerSync
import app.tubehaus.data.SongMeta
import app.tubehaus.ui.song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLibraryTest {
    @Test
    fun splitsPlayableMediaIdsForVideosAndMusic() {
        assertEquals(CarLibrary.HOME to "dQw4w9WgXcQ", CarLibrary.split("home|dQw4w9WgXcQ"))
        assertEquals(CarLibrary.MUSIC_RECENT to "dQw4w9WgXcQ", CarLibrary.split("m:recent|dQw4w9WgXcQ"))
        assertEquals("m:pl:HP123" to "dQw4w9WgXcQ", CarLibrary.split("m:pl:HP123|dQw4w9WgXcQ"))
        assertEquals("m:album:MPREb_abc" to "dQw4w9WgXcQ", CarLibrary.split("m:album:MPREb_abc|dQw4w9WgXcQ"))

        assertNull(CarLibrary.split(""))
        assertNull(CarLibrary.split("no-separator"))
        assertNull(CarLibrary.split("|dQw4w9WgXcQ"))
        assertNull(CarLibrary.split("m:recent|"))
    }

    @Test
    fun identifiesMusicParentsSeparatelyFromVideoParents() {
        val musicParents = listOf(
            CarLibrary.MUSIC,
            CarLibrary.MUSIC_PICKS,
            CarLibrary.MUSIC_RECENT,
            CarLibrary.MUSIC_LIKED,
            CarLibrary.MUSIC_SAVED,
            CarLibrary.MUSIC_OPENED,
            CarLibrary.MUSIC_PL + "HP1",
            CarLibrary.MUSIC_ALBUM + "MPREb_1",
            CarLibrary.MUSIC_ARTIST + "UC1",
            CarLibrary.MUSIC_MIX + "RD1",
            CarLibrary.MUSIC_RADIO,
            CarLibrary.MUSIC_SHUFFLE,
            CarLibrary.MUSIC_SEARCH,
        )
        for (p in musicParents) {
            assertTrue("Expected music parent: $p", CarLibrary.isMusicParent(p))
        }

        val videoParents = listOf(
            CarLibrary.ROOT,
            CarLibrary.HOME,
            CarLibrary.SUBS,
            CarLibrary.HISTORY,
            CarLibrary.LIBRARY,
            CarLibrary.WL,
            CarLibrary.LIKES,
            CarLibrary.OFFLINE,
            CarLibrary.PL + "HP1",
            CarLibrary.SEARCH,
        )
        for (p in videoParents) {
            assertFalse("Expected video parent: $p", CarLibrary.isMusicParent(p))
        }
    }

    @Test
    fun enablesAutoRadioOnlyForAppropriateMusicBuckets() {
        assertFalse(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_SAVED))
        assertFalse(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_ALBUM + "MPREb_1"))
        assertFalse(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_PL + "HP1"))
        assertFalse(CarLibrary.shouldAutoRadio(CarLibrary.HOME))

        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_PICKS))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_RECENT))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_LIKED))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_ARTIST + "UC1"))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_MIX + "RD1"))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_RADIO))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_SHUFFLE))
        assertTrue(CarLibrary.shouldAutoRadio(CarLibrary.MUSIC_SEARCH))
    }

    @Test
    fun mapsMusicCardsToCorrectFolderIds() {
        assertEquals("m:artist:UC123", CarLibrary.cardFolderId("artist", "UC123"))
        assertEquals("m:artist:UC456", CarLibrary.cardFolderId("other", "UC456"))
        assertEquals("m:mix:PL789", CarLibrary.cardFolderId("playlist", "VLPL789"))
        assertEquals("m:mix:RD999", CarLibrary.cardFolderId("other", "VLRD999"))
        assertEquals("m:album:MPREb_abc", CarLibrary.cardFolderId("album", "MPREb_abc"))
    }

    @Test
    fun enrichesPlaylistSongsWithKnownCoverAndAlbumMetadata() {
        val items = listOf(
            Meta(id = "songA123456", title = "Playlist Title A", author = "Artist A", authorId = "UCA", len = 210),
            Meta(id = "songB123456", title = "", author = "", len = 0),
            Meta(id = "songC123456", title = "Fallback Song", author = "Channel C", len = 180),
        )
        val known = listOf(
            SongMeta(
                id = "songA123456",
                title = "Known Title A",
                artist = "Known Artist A",
                artistId = "UCKnownA",
                album = "Album A",
                albumId = "MPREb_A",
                len = 205,
                art = "https://lh3.googleusercontent.com/coverA=w544-h544",
            ),
            SongMeta(
                id = "songB123456",
                title = "Known Title B",
                artist = "Known Artist B",
                artistId = "UCKnownB",
                album = "Album B",
                albumId = "MPREb_B",
                len = 240,
                art = "https://lh3.googleusercontent.com/coverB=w544-h544",
            ),
            SongMeta(
                id = "songA123456",
                title = "Older Duplicate",
                artist = "Older Artist",
                album = "Wrong Album",
                art = "https://lh3.googleusercontent.com/wrong=w544-h544",
            ),
        )

        val songs = CarLibrary.enrichPlaylistSongs(items, known)
        assertEquals(3, songs.size)

        assertEquals("songA123456", songs[0].id)
        assertEquals("Playlist Title A", songs[0].title)
        assertEquals("Artist A", songs[0].artist)
        assertEquals("UCA", songs[0].artistId)
        assertEquals("Album A", songs[0].album)
        assertEquals("MPREb_A", songs[0].albumId)
        assertEquals(210, songs[0].lengthSec)
        assertEquals("https://lh3.googleusercontent.com/coverA=w544-h544", songs[0].art)

        assertEquals("songB123456", songs[1].id)
        assertEquals("Known Title B", songs[1].title)
        assertEquals("Known Artist B", songs[1].artist)
        assertEquals("UCKnownB", songs[1].artistId)
        assertEquals("Album B", songs[1].album)
        assertEquals("MPREb_B", songs[1].albumId)
        assertEquals(240, songs[1].lengthSec)
        assertEquals("https://lh3.googleusercontent.com/coverB=w544-h544", songs[1].art)

        assertEquals("songC123456", songs[2].id)
        assertEquals("Fallback Song", songs[2].title)
        assertEquals("Channel C", songs[2].artist)
        assertEquals("", songs[2].album)
        assertEquals("", songs[2].art)
        assertEquals(180, songs[2].lengthSec)
    }

    @Test
    fun parsesVoiceRequestsAcrossFocusesAndStructuredExtras() {
        assertEquals(
            VoiceRequest(VoiceKind.BLANK, ""),
            CarLibrary.parseVoiceRequest(null, null, null, null, null, null, null),
        )
        assertEquals(
            VoiceRequest(VoiceKind.BLANK, ""),
            CarLibrary.parseVoiceRequest("   ", CarLibrary.FOCUS_AUDIO, "", "", "", "", ""),
        )

        val artistReq = CarLibrary.parseVoiceRequest(
            "IU", CarLibrary.FOCUS_ARTIST, "", "IU", "", "", "",
        )
        assertEquals(VoiceKind.ARTIST, artistReq.kind)
        assertEquals("IU", artistReq.query)

        val albumReq = CarLibrary.parseVoiceRequest(
            "Palette", CarLibrary.FOCUS_ALBUM, "", "IU", "Palette", "", "",
        )
        assertEquals(VoiceKind.ALBUM, albumReq.kind)
        assertEquals("Palette IU", albumReq.query)

        val songReq = CarLibrary.parseVoiceRequest(
            "Blueming by IU", CarLibrary.FOCUS_AUDIO, "Blueming", "IU", "", "", "",
        )
        assertEquals(VoiceKind.SONG, songReq.kind)
        assertEquals("Blueming IU", songReq.query)

        val plReq = CarLibrary.parseVoiceRequest(
            "Chill Mix", CarLibrary.FOCUS_PLAYLIST, "", "", "", "Chill Mix", "",
        )
        assertEquals(VoiceKind.PLAYLIST, plReq.kind)
        assertEquals("Chill Mix", plReq.query)

        val genreReq = CarLibrary.parseVoiceRequest(
            "jazz", CarLibrary.FOCUS_GENRE, "", "", "", "", "jazz",
        )
        assertEquals(VoiceKind.SONG, genreReq.kind)
        assertEquals("jazz", genreReq.query)

        // Unstructured focus inferred from extras
        assertEquals(
            VoiceRequest(VoiceKind.ARTIST, "NewJeans", artist = "NewJeans"),
            CarLibrary.parseVoiceRequest("play NewJeans", null, null, "NewJeans", null, null, null),
        )
        assertEquals(
            VoiceRequest(VoiceKind.ALBUM, "Get Up NewJeans", artist = "NewJeans", album = "Get Up"),
            CarLibrary.parseVoiceRequest("", null, null, "NewJeans", "Get Up", null, null),
        )
        assertEquals(
            VoiceRequest(VoiceKind.SONG, "Hype Boy NewJeans", artist = "NewJeans", title = "Hype Boy"),
            CarLibrary.parseVoiceRequest("", null, "Hype Boy", "NewJeans", null, null, null),
        )
        assertEquals(
            VoiceRequest(VoiceKind.GENERIC, "lofi beats"),
            CarLibrary.parseVoiceRequest("lofi beats", null, null, null, null, null, null),
        )
    }

    @Test
    fun matchesLocalPlaylistsWithMusicPreferenceAndFuzzyFallback() {
        val playlists = mapOf(
            "vid1" to PlaylistData("Workout", music = false),
            "mus1" to PlaylistData("Workout", music = true),
            "mus2" to PlaylistData("Late Night Chill!", music = true),
            "mus3" to PlaylistData("Late Night Chill Mix Extended", music = true),
            "vid2" to PlaylistData("Tech Talks", music = false),
        )

        // Exact normalized match prefers music playlist over video playlist
        assertEquals("mus1", CarLibrary.matchLocalPlaylist("workout", playlists)?.first)

        // Case- and punctuation-insensitive exact match
        assertEquals("mus2", CarLibrary.matchLocalPlaylist("late night chill", playlists)?.first)

        // Substring match picks shortest matching music playlist
        assertEquals("mus2", CarLibrary.matchLocalPlaylist("chill", playlists)?.first)

        // Falls back to video playlist when no music playlist matches
        assertEquals("vid2", CarLibrary.matchLocalPlaylist("tech talks", playlists)?.first)

        // Blank or unmatched returns null
        assertNull(CarLibrary.matchLocalPlaylist("   ", playlists))
        assertNull(CarLibrary.matchLocalPlaylist("nonexistent", playlists))
    }

    @Test
    fun convertsRepeatModesBetweenPlaybackAndMedia3() {
        assertEquals(Player.REPEAT_MODE_OFF, CarPlayer.toMedia3RepeatMode(0))
        assertEquals(Player.REPEAT_MODE_ALL, CarPlayer.toMedia3RepeatMode(1))
        assertEquals(Player.REPEAT_MODE_ONE, CarPlayer.toMedia3RepeatMode(2))
        assertEquals(Player.REPEAT_MODE_OFF, CarPlayer.toMedia3RepeatMode(99))

        assertEquals(0, CarPlayer.fromMedia3RepeatMode(Player.REPEAT_MODE_OFF))
        assertEquals(1, CarPlayer.fromMedia3RepeatMode(Player.REPEAT_MODE_ALL))
        assertEquals(2, CarPlayer.fromMedia3RepeatMode(Player.REPEAT_MODE_ONE))
        assertEquals(0, CarPlayer.fromMedia3RepeatMode(99))
    }

    /** Play on an ended player goes on to the next one (#565), but not while the app opens one: a headset's Play with
     *  nothing loaded resumes the kept queue (#491) on a player still empty, and so ended, and played the song after it */
    @Test
    fun playOnAnEndedPlayerGoesOnUnlessOneOpens() {
        // the kept queue's 4th song of 6 opens (or waits unloaded): Play doesn't skip it
        assertFalse(CarPlayer.endedWithNext(ended = true, opening = true, music = true, repeat = 0, songAt = 3, songs = 6, hasNext = true))
        assertFalse(CarPlayer.endedWithNext(ended = true, opening = true, music = false, repeat = 0, songAt = 0, songs = 0, hasNext = true))
        // a song that ended, the next not opened yet: on to it (#565)
        assertTrue(CarPlayer.endedWithNext(ended = true, opening = false, music = true, repeat = 0, songAt = 3, songs = 6, hasNext = true))
        assertTrue(CarPlayer.endedWithNext(ended = true, opening = false, music = true, repeat = 1, songAt = 5, songs = 6, hasNext = false))
        assertTrue(CarPlayer.endedWithNext(ended = true, opening = false, music = false, repeat = 0, songAt = 0, songs = 0, hasNext = true))
        // the last song, repeat one, or not ended: the player's own Play
        assertFalse(CarPlayer.endedWithNext(ended = true, opening = false, music = true, repeat = 0, songAt = 5, songs = 6, hasNext = false))
        assertFalse(CarPlayer.endedWithNext(ended = true, opening = false, music = true, repeat = 2, songAt = 3, songs = 6, hasNext = true))
        assertFalse(CarPlayer.endedWithNext(ended = false, opening = false, music = true, repeat = 0, songAt = 3, songs = 6, hasNext = true))
    }

    @Test
    fun selectsResumptionTargetBasedOnLastPlayedMode() {
        val songs = listOf(SongMeta(id = "song1234567", title = "Song", artist = "Artist"))
        val hist = listOf(Meta(id = "vid12345678", title = "Video", author = "Author"))

        val musicTarget = CarLibrary.selectResumption(lastWasMusic = true, recentSongs = songs, hist = hist)
        assertTrue(musicTarget is ResumptionTarget.Songs)
        assertEquals("song1234567", (musicTarget as ResumptionTarget.Songs).list.first().id)

        val videoTarget = CarLibrary.selectResumption(lastWasMusic = false, recentSongs = songs, hist = hist)
        assertTrue(videoTarget is ResumptionTarget.Videos)
        assertEquals("vid12345678", (videoTarget as ResumptionTarget.Videos).list.first().id)

        val fallbackVideo = CarLibrary.selectResumption(lastWasMusic = true, recentSongs = emptyList(), hist = hist)
        assertTrue(fallbackVideo is ResumptionTarget.Videos)

        val fallbackMusic = CarLibrary.selectResumption(lastWasMusic = false, recentSongs = songs, hist = emptyList())
        assertTrue(fallbackMusic is ResumptionTarget.Songs)

        assertEquals(ResumptionTarget.Empty, CarLibrary.selectResumption(lastWasMusic = true, recentSongs = emptyList(), hist = emptyList()))
    }

    /** the music queue as it was left comes first, at its song and place (#491); after a video, the video */
    @Test
    fun resumesTheKeptMusicQueue() {
        val songs = listOf(SongMeta(id = "song1234567", title = "Song"))
        val hist = listOf(Meta(id = "vid12345678", title = "Video"))
        val kept = KeptQueue(listOf(SongMeta(id = "keptA123456"), SongMeta(id = "keptB123456", title = "B")), at = 1, pos = 42)

        val target = CarLibrary.selectResumption(lastWasMusic = true, recentSongs = songs, hist = hist, kept = kept)
        assertEquals(ResumptionTarget.Kept(SongMeta(id = "keptB123456", title = "B").song(), 42_000L), target)

        assertTrue(CarLibrary.selectResumption(lastWasMusic = false, recentSongs = songs, hist = hist, kept = kept) is ResumptionTarget.Videos)
        assertTrue(CarLibrary.selectResumption(lastWasMusic = true, recentSongs = songs, hist = hist, kept = KeptQueue()) is ResumptionTarget.Songs)
    }

    @Test
    fun preservesLocalMusicFlagWhenMergingServerPlaylists() {
        val server = mapOf(
            "plMusic" to PlaylistData("Road Trip", items = listOf(Meta(id = "s1")), updated = 200, music = false),
            "plServerMusic" to PlaylistData("Gym", items = listOf(Meta(id = "s2")), updated = 200, music = true),
            "plVideo" to PlaylistData("Watch Later 2", items = listOf(Meta(id = "v1")), updated = 200, music = false),
        )
        val local = mapOf(
            "plMusic" to PlaylistData("Old Road Trip", items = emptyList(), updated = 100, music = true),
            "plVideo" to PlaylistData("Watch Later 2", items = emptyList(), updated = 100, music = false),
        )

        val merged = ServerSync.mergeServerPlaylists(server, local)
        assertEquals(true, merged["plMusic"]?.music)
        assertEquals("Road Trip", merged["plMusic"]?.title)
        assertEquals(1, merged["plMusic"]?.items?.size)
        assertEquals(true, merged["plServerMusic"]?.music)
        assertEquals(false, merged["plVideo"]?.music)
    }
}
