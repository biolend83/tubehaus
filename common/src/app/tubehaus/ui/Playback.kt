package app.tubehaus.ui

import app.tubehaus.engine.Diag
import app.tubehaus.engine.FrameRate
import app.tubehaus.engine.SponsorBlock
import app.tubehaus.engine.Music as MusicVideo
import app.tubehaus.engine.Sys
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Chapter
import app.tubehaus.engine.Storyboard
import app.tubehaus.engine.chaptersIn
import app.tubehaus.engine.shownTitle
import app.tubehaus.engine.Details
import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.YtError
import app.tubehaus.rec.Learn
import app.tubehaus.data.KeptQueue
import app.tubehaus.data.SongMeta
import app.tubehaus.data.Settings
import app.tubehaus.engine.Music
import app.tubehaus.engine.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Optional support for replacing a failed native stream without opening a new watch page.
 * The controller accepts the full stream on its own scope and returns the tracks to play. */
internal interface RecoverablePlayer {
    fun bindRecovery(scope: CoroutineScope, lookups: CoroutineScope = scope, preferredAudio: String = "", replace: (Stream) -> Stream?)
    fun retryPlayback()
    /** Last confirmed playback position. A requested start alone is not progress. */
    fun historyPosition(videoId: String): Long?
    /** A music queue may also keep the requested position while its first frame is pending. */
    fun resumePosition(videoId: String): Long?
}

/** mpv can be ready for Pause while its playback clock is still waiting for media. */
internal fun SwitchPlayer.advancing(state: PlayerState) =
    state.playing && (!state.buffering || target.value !is RecoverablePlayer)

data class MusicControlState(val music: Boolean = false, val shuffle: Boolean = false, val repeat: Int = 0)

/**
 * What is playing: loads a video's streams and its watch page, resumes where you left off,
 * keeps the history and resume point up to date, learns from how much you watched and
 * plays the next one (your queue, else the top related video).
 */
/** Previous within this far into a video goes to the one before, when Settings says so (#544) */
private const val PREV_VIDEO_MS = 3000L

class Playback(private val app: AppState) {
    companion object { const val END = -1L; const val CHAPTER = -2L }

    var video by mutableStateOf<Video?>(null)
        private set
    var stream by mutableStateOf<Stream?>(null)
        private set
    var details by mutableStateOf<Details?>(null)
        private set
    /**
     * The related list, its first page from [details] and the next ones as its end comes into view (#328):
     * YouTube puts most of its Mixes and playlists on the later pages. Up next stays with the first page.
     */
    var related by mutableStateOf<Pager<Item>?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    /** the error is YouTube's age check, which needs a signed-in account: the player offers YouTube instead */
    var errorAge by mutableStateOf(false)
        private set
    /** the error is YouTube's "sign in to confirm you're not a bot" for this network (a VPN, usually) */
    var errorWall by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    /** videos to play after this one (a playlist you started) */
    var queue by mutableStateOf<List<Video>>(emptyList())
        private set
    /** a video ended on its own: the one about to start, counted down on the player (5 s) */
    var upNext by mutableStateOf<Video?>(null)
    private var upNextJob: Job? = null
    /** the countdown's "Cancel": the video stays at its end */
    fun cancelUpNext() { upNextJob?.cancel(); upNextJob = null; upNext = null }
    /** "Play now" */
    fun playUpNext() { val n = upNext ?: return; cancelUpNext(); goNext(n) }
    private fun goNext(n: Video) {
        open(n, rest(n))
        if (app.current is Screen.Watch) app.stack[app.stack.size - 1] = Screen.Watch(n.id)
    }
    /** "Up next" when there is no queue */
    val next: Video?
        get() = if (music) (songs.getOrNull(songAt + 1) ?: songs.firstOrNull()?.takeIf { repeat == 1 })?.video()
        else queue.firstOrNull() ?: round.firstOrNull()?.takeIf { loopList && round.size > 1 } ?: details?.related?.filterIsInstance<Video>()?.firstOrNull { !it.live && !it.short }

    /** the playlist or queue that was started, all of it: "Repeat playlist" (#91) starts it again after the last one */
    private var round by mutableStateOf<List<Video>>(emptyList())
    /** that list, for the watch page's list box: the videos already played in it stay there, above the one playing */
    val list: List<Video> get() = round
    /** that list's name (a playlist's, a Mix's), "" when it has none: a queue made by hand, a list from a page */
    var listTitle by mutableStateOf("")
        private set
    var loopList by mutableStateOf(false)
    /** the videos after [n]: the queue, or the whole list again when it starts over */
    private fun rest(n: Video): List<Video> =
        if (queue.isEmpty() && loopList && round.firstOrNull()?.id == n.id) round.drop(1)
        else queue.drop(if (queue.firstOrNull()?.id == n.id) 1 else 0)

    // ------------------------------------------------------------------ music
    /** what plays came from the music tab: the cover instead of the picture, songs one after another */
    var music by mutableStateOf(false)
        private set
    /** the music queue, the songs already heard included (so Previous works); [songAt] is the one playing */
    var songs by mutableStateOf<List<Song>>(emptyList())
        private set
    var songAt by mutableStateOf(0)
        private set
    /** goes up when the queue is made anew (another list, shuffled, a video, stopped), not when a song is added or removed */
    var queueMade = 0
        private set
    val song: Song? get() = if (music) songs.getOrNull(songAt) else null
    private val _controls = MutableStateFlow(MusicControlState())
    val controls: StateFlow<MusicControlState> = _controls
    private fun emitControls() { _controls.value = MusicControlState(music, shuffle, repeat) }

    private var repeatState by mutableStateOf(0)
    /** 0 off, 1 the whole queue, 2 this song */
    var repeat: Int
        get() = repeatState
        set(value) {
            val clamped = value.coerceIn(0, 2)
            if (repeatState != clamped) {
                repeatState = clamped
                emitControls()
                keepQueue()
            }
        }

    fun cycleRepeat() {
        if (music) repeat = (repeat + 1) % 3
    }
    var shuffle by mutableStateOf(false)
        private set
    /** the queue comes from a radio and grows by itself near its end */
    private var radio = false
    /** "Watch video" in music: this song with its picture */
    var withVideo by mutableStateOf(false)
    /** with [withVideo]: the song's own music video, when YouTube Music pairs one with it */
    private var mvStream: Stream? = null
    private var mvJob: kotlinx.coroutines.Job? = null
    /** the music video YouTube Music pairs with a song (the tests give their own) */
    internal var musicVideoOf: suspend (String) -> String? = { MusicVideo.videoOf(it) }
    /** a video's sound alone (the player's menu: Audio only): only the sound is loaded, for listening with the screen off or to save data */
    var soundOnly by mutableStateOf(false)
        private set
    /** the speed picked in the player for the video playing: it keeps it when it plays again (#367) */
    private var picked: SpeedPick? = null

    /** A-B repeat: the part between [abA] and [abB] (ms) plays over and over; -1 when not set */
    var abA by mutableStateOf(-1L)
        private set
    var abB by mutableStateOf(-1L)
        private set

    /** the transcript was asked for (the player's menu, the button under the video): the watch page opens it */
    var transcriptAsked by mutableStateOf(false)
    /** a word to search the transcript for when it opens */
    var transcriptSearch by mutableStateOf("")
    /** chapters made from the captions (ui/Smart.kt) for a video without its own, by video id */
    var autoChapters by mutableStateOf<Pair<String, List<Chapter>>>("" to emptyList())
    /** the times people mention in the top comments (ui/Moments.kt), and chapters a comment lists, by video id */
    var moments by mutableStateOf<Pair<String, List<Moments.Moment>>>("" to emptyList())
    var commentChapters by mutableStateOf<Pair<String, List<Chapter>>>("" to emptyList())

    /** the sound panel (ui/Sound.kt) is open */
    var soundOpen by mutableStateOf(false)
    /** the player's keyboard shortcuts on screen (desktop: Shift + /, or the video's right-click menu) */
    var keysHelp by mutableStateOf(false)

    /** "Loop video": this one plays again from the start; off again for the next video */
    var loop by mutableStateOf(false)
        private set
    /** full screen only: the picture fills the screen, its edges cut off (spread two fingers, or the menu); stays on from video to video until full screen ends */
    var fillScreen by mutableStateOf(false)
    /** full screen: stretched to the screen instead (Fill screen's third choice) */
    var stretch by mutableStateOf(false)
    /** full screen: the picture forced into this shape (16:9, 4:3, as VLC offers); 0 = the video's own */
    var aspect by mutableStateOf(0f)
    /** the picture chosen in full screen for this video: back in full screen it comes back; a new video starts from Settings' */
    var fitFor: Pair<String, String>? = null
    /** the player's "Dim screen": 0 off, else how dark a black veil over the app is (1 = the screen looks off) */
    var dim by mutableStateOf(0f)
    /** the sleep timer: when it pauses (epoch ms), [END] for the end of this video, 0 when off */
    var sleepAt by mutableStateOf(0L)
        private set
    private var sleepJob: Job? = null

    /** SponsorBlock: the parts of this video people marked (empty while switched off or unknown) */
    var segments by mutableStateOf<List<SponsorBlock.Segment>>(emptyList())
        private set
    /** the part playing now that isn't skipped by itself, or the highlight near the start: the player offers a button */
    var skippable by mutableStateOf<SponsorBlock.Segment?>(null)
        private set
    /** the part just skipped by itself: the player says so for a few seconds, with Undo */
    var justSkipped by mutableStateOf<SponsorBlock.Segment?>(null)
        private set
    private val skipped = HashSet<String>()
    /** where the last check found the player: was the part played into, or jumped into */
    private var lastSponsorPos = -1L
    private var noticeJob: Job? = null

    /** the button: past the part, or to the highlight */
    fun skipSegment() {
        val s = skippable ?: return
        skipped += s.uuid
        skippable = null
        player.seekTo(if (s.category == SponsorBlock.HIGHLIGHT) s.startMs else s.endMs)
    }

    /** back to where the skipped part began; it then plays through */
    fun undoSkip() {
        val s = justSkipped ?: return
        justSkipped = null
        player.seekTo(s.startMs)
    }

    private fun sponsorCheck(st: PlayerState, trackPosition: Boolean) {
        val set = store.settings.value
        if (!set.sponsor || segments.isEmpty()) { skippable = null; return }
        // a channel whose sponsors are watched: the button still offers the skip
        val keep = channel in set.sponsorKeep
        val pos = st.positionMs
        // where parts overlap, one skipped by itself wins
        val hits = segments.filter { it.category != SponsorBlock.HIGHLIGHT && it.category !in set.sponsorIgnore && pos >= it.startMs && pos < it.endMs - 300 }
        val seg = hits.firstOrNull { !keep && it.category in set.sponsorCats && it.uuid !in skipped } ?: hits.firstOrNull()
        val before = lastSponsorPos
        // A pause just before a segment still counts as its approach, a pause inside it does not.
        if (trackPosition || (!st.playing && !st.buffering && seg == null)) lastSponsorPos = pos
        if (seg != null && !keep && seg.category in set.sponsorCats && seg.uuid !in skipped) {
            if (!trackPosition) { skippable = null; return }
            if (!st.playing) return
            // skipped by itself only when playing ran into it: a jump into the part (the seek bar, a time in the
            // description) means it is wanted, and the button offers the skip instead (#118)
            if (before !in (seg.startMs - 3000)..pos) {
                skipped += seg.uuid
                skippable = seg
                return
            }
            skipped += seg.uuid
            skippable = null
            player.seekTo(seg.endMs)
            justSkipped = seg
            noticeJob?.cancel()
            noticeJob = app.scope.launch { delay(5000); justSkipped = null }
            return
        }
        // the highlight: offered in the first 20 seconds, while it is still ahead
        val hl = segments.firstOrNull { it.category == SponsorBlock.HIGHLIGHT && it.category !in set.sponsorIgnore && it.uuid !in skipped && pos < it.startMs - 2000 && pos < 20_000 }
        // a part jumped into (or played again after Undo) keeps its button
        skippable = seg?.takeIf { keep || it.category !in set.sponsorCats || it.uuid in skipped } ?: hl
    }

    fun loopVideo(on: Boolean) { loop = on; player.setLoop(on) }

    /** pause after [minutes]; [END] at the end of this video; 0 turns the timer off */
    fun sleep(minutes: Int) {
        sleepJob?.cancel()
        sleepAt = when { minutes == 0 -> 0L; minutes == -2 -> CHAPTER; minutes < 0 -> END; else -> Sys.nowMs() + minutes * 60_000L }
        if (minutes > 0) sleepJob = app.scope.launch {
            delay(minutes * 60_000L)
            player.pause(); sleepAt = 0L
            app.toast(tr("Sleep timer: paused"))
        }
    }

    /** the video's chapters: YouTube's, or the ones written in its description */
    val chapters: List<Chapter>
        get() = details?.chapters?.takeIf { it.isNotEmpty() } ?: stream?.let { s ->
            if (chapterCache.first != s.id) chapterCache = s.id to chaptersIn(s.description)
            chapterCache.second
        }.orEmpty().ifEmpty { commentChapters.takeIf { it.first == video?.id }?.second ?: emptyList() }
            .ifEmpty { autoChapters.takeIf { it.first == video?.id && store.settings.value.smart }?.second ?: emptyList() }
    private var chapterCache: Pair<String, List<Chapter>> = "" to emptyList()

    /** "Music in this video" (#491): from the watch page, else from the server's answer (it plays through the server
     *  where YouTube wants a sign-in from this device, and the watch page may not come) */
    val videoMusic: List<app.tubehaus.engine.VideoSong>
        get() = details?.music?.takeIf { it.isNotEmpty() } ?: stream?.takeIf { it.id == video?.id }?.music.orEmpty()

    // ------------------------------------------------------------------ Next and Previous by chapters
    /** Settings → Player → "Next and Previous by chapters", and the video has chapters to go by */
    val byChapters: Boolean get() = !music && store.settings.value.chapterSkip && chapters.size > 1
    /** Next has somewhere to go: a video or song after this one, or a chapter */
    val canNext: Boolean get() = next != null || byChapters
    /** the last press of Next, for "pressed twice quickly" */
    private var nextPressAt = 0L
    /** the last jump to a chapter: the video, where to and when (the player may report the old place for a moment) */
    private var jumped = Triple("", 0L, 0L)

    private fun chapterPos(now: Long): Long {
        val (id, to, at) = jumped
        return if (id == video?.id && now - at < 1500) to else player.state.value.positionMs
    }

    private fun jump(ms: Long, now: Long) { jumped = Triple(video?.id ?: "", ms, now); player.seekTo(ms) }

    /** Ctrl + left or right: the chapter before or after, whatever Next and Previous do. False without chapters. */
    fun chapterStep(d: Int): Boolean {
        if (music || chapters.size < 2) return false
        val now = Sys.nowMs()
        val pos = chapterPos(now)
        if (d < 0) jump(chapterBefore(chapters, pos, store.settings.value.chapterBackMs.toLong()), now)
        else chapters.firstOrNull { it.startMs > pos + 500 }?.let { jump(it.startMs, now) }
        return true
    }

    /** the pictures the seek bar shows while dragging */
    val storyboard: Storyboard?
        get() = stream?.let { s ->
            if (boardCache.first != s.id) boardCache = s.id to Storyboard.parse(s.storyboard)
            boardCache.second
        }
    private var boardCache: Pair<String, Storyboard?> = "" to null

    private var job: Job? = null
    private var watchedMs = 0L          // the furthest point reached, for learning
    private var prefetched = false      // the next video was asked for ahead (Streams)
    private var learned = false
    private var endHandled = false
    private var watchedLocked = false
    private var unwatchedAtSec: Long? = null
    // a song the kept queue brought back (#491): shown, but nothing loaded (nor asked of YouTube) until Play
    private var restoredIdle = false
    // where the song opened last was to start (s): Play loads it from there when it waits unloaded or couldn't load
    // (state: Now playing shows it while the song waits)
    private var startedAt by mutableStateOf<Long?>(null)
    // Clear history's count when the music queue was made: one made before isn't kept again (#491)
    private var keptSince = 0
    // the song was playing (or buffering after playing): when it stops, its place is kept (#491). Each load starts
    // it over, so a pause after a load (casting stopped, another way to play) isn't taken for a stop
    private var wasPlaying = false
    private val player get() = app.player
    private val store get() = app.store

    fun onWatchedChanged(videoId: String, watched: Boolean) {
        if (video?.id != videoId) return
        if (watched) {
            watchedLocked = true
            unwatchedAtSec = null
        } else {
            watchedLocked = false
            unwatchedAtSec = player.state.value.positionMs / 1000
        }
    }

    private var audioLangFor: String? = null

    /** the open video's channel, "" while not known */
    val channel: String get() = video?.channelId.orEmpty().ifEmpty { stream?.takeIf { it.id == video?.id }?.channelId.orEmpty() }

    /** the captions read aloud (ui/VoiceOver.kt) */
    val voice = VoiceOver(app)

    /** Settings → Keep music apart: a song leaves nothing in the video history nor in what Home learns */
    private val apart: Boolean get() = music && store.settings.value.musicApart

    init {
        app.scope.launch {
            store.settings.state.map { listOf(it.soundNorm, it.soundVideo, it.eqOn, it.eqGains, it.soundWidth, it.soundBalance, it.nightSound, it.skipSilence) }
                .distinctUntilChanged().drop(1).collect { soundChanged() }
        }
        // follow the player: save the resume point every few seconds, react to the end
        app.scope.launch {
            var lastSave = 0L
            player.state.collectLatest { s ->
                val v = video ?: return@collectLatest
                val advancing = player.advancing(s)
                // the music queue's place is kept when it stops playing, not every few seconds (#491), also while
                // the song's music video plays in its place ("Watch video")
                // (a song loaded paused reports no place until the player has opened it: that isn't a stop)
                if (music && songsOwn(s.videoId)) {
                    if (wasPlaying && !s.playing && !s.buffering && !s.ended) keepQueue()
                    wasPlaying = s.playing || (wasPlaying && s.buffering)
                }
                if (s.videoId != v.id) return@collectLatest
                val local = player.target.value as? RecoverablePlayer
                val progress = if (local == null) s.positionMs else local.historyPosition(v.id)
                if (progress != null && progress > watchedMs) watchedMs = progress
                if (!prefetched && s.durationMs > 0 && s.positionMs > s.durationMs - 20_000 && !store.settings.value.calm) {
                    prefetched = true
                    next?.let { n -> Streams.prefetch(app.streamScope, n.id) }
                }
                // A requested seek is not a play-through (#118). Refresh manual buttons without
                // moving the previous playback position, and offer nothing at a placeholder zero.
                if (progress == null) skippable = null
                else sponsorCheck(s, trackPosition = local == null || (advancing && s.positionMs == progress))
                // the audio language picked before (#355), once per video, when this one has it
                val al = wantedAudio(store.settings.value, v.channelId.ifEmpty { stream?.channelId.orEmpty() })
                if (al.isNotEmpty() && audioLangFor != v.id && s.audioTracks.size > 1) {
                    audioLangFor = v.id
                    // "es" is also "es-419": the exact one first
                    val t = s.audioTracks.firstOrNull { it.first == al } ?: s.audioTracks.firstOrNull { it.first.substringBefore('-') == al }
                    if (t != null && s.audioTrack != t.first) player.setAudioTrack(t.first)
                }
                if (abB > 0 && advancing && s.positionMs >= abB) player.seekTo(abA.coerceAtLeast(0))
                val now = Sys.nowMs()
                countTime(v, advancing && progress != null, now)
                if (advancing && progress != null && now - lastSave > 5000) {
                    lastSave = now
                    val posSec = progress / 1000
                    if (!apart && shouldSavePlaybackPosition(watchedLocked, unwatchedAtSec, posSec, closing = false)) {
                        unwatchedAtSec = null
                        store.savePosition(v.copy(lengthSec = v.lengthSec.takeIf { it > 0 } ?: (s.durationMs / 1000).toInt()), posSec, s.durationMs / 1000)
                    }
                }
                // playing again after an end (replayed, sought back, the player reopened it): the next end counts
                // too; before, a video that had "ended" once never went on to the next one again (#186)
                if (!s.ended && endHandled && (s.playing || s.buffering)) endHandled = false
                if (s.ended && !endHandled) { endHandled = true; runCatching { onEnded() } }
            }
        }
    }

    /** [title]: the name of the list [newQueue] comes from (a new list takes it; null keeps the one going on);
     *  [before]: that list's videos ahead of [v], when it was picked from the middle of it */
    fun open(v: Video, newQueue: List<Video> = emptyList(), startSec: Long? = null, title: String? = null, before: List<Video> = emptyList()) {
        openVideo(v, newQueue, startSec, asSong = false, title, before)
    }

    /** the next video opened waits for Play, once (Settings → New windows start paused) */
    var holdNext = false

    /** [load] false: shown only, nothing asked of YouTube nor put in the player until Play (a song the kept queue brought back) */
    private fun openVideo(v: Video, newQueue: List<Video>, startSec: Long?, asSong: Boolean, title: String? = null, before: List<Video> = emptyList(), autoplay: Boolean = true, load: Boolean = true) {
        val play = autoplay && !holdNext
        holdNext = false
        if (upNextJob?.isActive == true && upNext?.id != v.id) cancelUpNext()
        upNext = null
        // the one playing is remembered for Previous (#544): not on the way back, not songs, not the same video again
        val was = video
        if (!goingBack && !asSong && !music && was != null && was.id != v.id) {
            earlier.addLast(Earlier(was, leftAt(was), queue, round, listTitle, loopList, ownQueue))
            while (earlier.size > 30) earlier.removeFirst()
        }
        finishCurrent()
        if (!asSong) { music = false; songs = emptyList(); songAt = 0; radio = false; queueMade++; dropQueue() }
        store.setLastWasMusic(asSong)
        emitControls()
        withVideo = false
        mvJob?.cancel(); mvStream = null
        abA = -1L; abB = -1L
        countedStart = false
        // another video starts at its own speed; the same one again keeps the one picked for it
        if (picked?.id != v.id) picked = null
        video = v
        // a queue made by hand (#59) keeps going when another video is opened on the way, and as it plays;
        // a playlist's list replaces it
        val mine = ownQueue && !asSong && newQueue.all { n -> queue.any { it.id == n.id } }
        queue = (if (mine && newQueue.isEmpty()) queue else newQueue).filter { it.id != v.id }
        ownQueue = mine && queue.isNotEmpty()
        when {
            asSong -> { round = emptyList(); loopList = false; listTitle = "" }
            // going on through the same list keeps all of it; another list replaces it
            // the whole list, the videos ahead of this one too (picked from the middle of it, or its last one)
            !mine && (newQueue.isNotEmpty() || before.isNotEmpty()) ->
                if (!(round.any { it.id == v.id } && queue.all { q -> round.any { it.id == q.id } } && before.all { b -> round.any { it.id == b.id } })) {
                    round = before.filter { it.id != v.id } + v + queue; listTitle = title ?: ""
                } else if (title != null) listTitle = title
            mine -> if (round.none { it.id == v.id }) round = listOf(v) + queue else round = round + queue.filter { q -> round.none { it.id == q.id } }
            round.none { it.id == v.id } -> { round = emptyList(); loopList = false; listTitle = "" }
        }
        stream = null
        details = null; related = null; detailsFailed = false
        error = null; errorAge = false; errorWall = false
        loading = true
        watchedMs = 0
        prefetched = false
        learned = false
        endHandled = false
        watchedLocked = false
        unwatchedAtSec = null
        restoredIdle = false
        startedAt = startSec
        loop = false
        segments = emptyList(); skippable = null; justSkipped = null; skipped.clear(); lastSponsorPos = -1L
        job?.cancel()
        if (!load) { loading = false; restoredIdle = true; return }
        job = app.scope.launch {
            if (store.settings.value.sponsor) launch {
                val s = SponsorBlock.segments(v.id, store.settings.value.sponsorCats)
                val ignore = store.settings.value.sponsorIgnore
                if (video?.id == v.id) segments = s.filter { it.category !in ignore }
            }
            launch { loadDetails(v) }
            try {
                // a saved copy plays from the device, also without internet
                val s = app.offline.stream(v.id) ?: Streams.get(app.streamScope, v.id)
                if (video?.id != v.id) return@launch
                // kids mode: only the picked channels, and nothing once today's time is used up
                val up = app.kidsTimeUp()
                if (up || !app.kidsAllow(s.channelId.ifEmpty { v.channelId })) {
                    error = tr(if (up) KIDS_TIME_UP else "This video isn't from a channel picked for kids mode.")
                    loading = false
                    return@launch
                }
                stream = s
                // the player response knows the exact channel and length; its title is the uploaded one, so the
                // watch page's or the list's (in the app's language) comes first (#384)
                video = v.copy(
                    title = shownTitle(details?.title, v.title, s.title), author = s.author.ifEmpty { v.author },
                    channelId = s.channelId.ifEmpty { v.channelId }, lengthSec = s.lengthSec.takeIf { it > 0 } ?: v.lengthSec,
                    views = if (s.views > 0) s.views else v.views, live = s.live,
                )
                // songs start from the top; a video where you left it, unless Settings → Resume is off (#589)
                start(s, startSec ?: if (asSong || !store.settings.value.resume) null else store.position(v.id), play)
            } catch (e: YtError) {
                Diag.note("open ${v.id}", "${e.kind}: ${e.message}")
                errorAge = e.kind == YtError.Kind.AGE
                errorWall = e.kind == YtError.Kind.LOGIN
                error = when (e.kind) {
                    YtError.Kind.LOGIN -> tr(BOT_CHECK)
                    YtError.Kind.AGE -> tr("This video has an age check, and YouTube only shows it to a signed-in account. You can watch it on YouTube.")
                    else -> e.message
                }
                // in a playlist or the queue, one that can't play here gives way to the next after a moment
                if ((e.kind == YtError.Kind.AGE || e.kind == YtError.Kind.UNAVAILABLE) && queue.isNotEmpty()) {
                    error = (error ?: "") + "\n" + tr("Moving on to the next video")
                    val at = v.id
                    app.scope.launch { delay(4000); if (video?.id == at && error != null && queue.isNotEmpty()) nextVideo() }
                }
            } catch (e: Exception) {
                // a cancellation from inside (a timeout) while this video is still the one wanted is no reason
                // to show "StandaloneCoroutine was cancelled" (#94)
                if (e is kotlinx.coroutines.CancellationException && coroutineContext[kotlinx.coroutines.Job]?.isActive == false) throw e
                Diag.note("open ${v.id}", e)
                error = if (e is kotlinx.coroutines.CancellationException) tr("The server didn't answer") else e.message ?: e.toString()
            } finally {
                // a job cancelled by the next open (or the same video opened again) ends after that one began:
                // it leaves the spinner and the error to the job that replaced it
                if (coroutineContext[kotlinx.coroutines.Job]?.isActive != false) loading = false
            }
        }
    }

    // ------------------------------------------------------------------ the watch page
    /** the watch page didn't load, also when asked again: it offers "Try again" instead of empty rows */
    var detailsFailed by mutableStateOf(false)
        private set

    /**
     * The watch page of [v]: its title in the app's language, the related videos, the comments, and the top comments'
     * moments and chapters. YouTube's requests are asked again by themselves (Backoff: busy, a server hiccup, a dropped
     * connection); when the page still doesn't come, the reason goes to the error log (Settings → Copy error log) and
     * the page offers "Try again" instead of grey rows for good, as before, while the video played on.
     */
    private suspend fun loadDetails(v: Video) = kotlinx.coroutines.coroutineScope {
        val d = try {
            Infos.get(app.streamScope, v.id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Diag.note("watch page ${v.id}", e)
            if (video?.id == v.id) detailsFailed = true
            return@coroutineScope
        }
        if (video?.id != v.id) return@coroutineScope
        try {
            related = Pager({ Page(d.related, d.relatedNext) }, YouTube::relatedMore).also { it.load() }
            details = d
            // its title is in the app's language (#384); a video opened from a link or a notification knows
            // only its id, and if it then won't play, this is also where its channel comes from
            video?.let { cur ->
                val title = shownTitle(d.title, cur.title, "")
                if (title != cur.title || cur.author.isEmpty()) video = cur.copy(
                    title = title, author = cur.author.ifEmpty { d.author },
                    channelId = cur.channelId.ifEmpty { d.channelId },
                )
                // the notification and the cast got the title known when it started
                if (song == null && stream?.id == v.id) player.setTitle(title)
            }
            Learn.rememberRelated(store, v.id, d.related.filterIsInstance<Video>())
            // the top comments' moments and chapters: once it has started, as YouTube's page loads its comments
            val set = store.settings.value
            if (set.commentMoments && !set.hideComments) d.commentsToken?.let { t ->
                launch {
                    delay(2500)
                    val top = runCatching { YouTube.comments(t).items }.getOrElse { Diag.note("moments", it); emptyList() }
                    if (video?.id == v.id) {
                        moments = v.id to Moments.of(top)
                        commentChapters = v.id to Moments.chapters(top)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
    }

    /** "Try again" on a watch page that didn't load */
    fun reloadDetails() {
        val v = video ?: return
        detailsFailed = false
        app.scope.launch { loadDetails(v) }
    }

    /** the same video again from [posMs] on whichever player is in use now (casting started or stopped) */
    /** the codec this video plays with instead of the one in Settings (picked with a quality only it reaches) */
    var codecFor: Pair<String, String>? = null

    /** the codec family playing now: this video's own pick, else Settings' (empty: the device's choice) */
    fun codecNow(): String = codecFor?.takeIf { it.first == stream?.id }?.second ?: store.settings.value.codec

    /** plays this video with codec [c] at [height] (a quality the codec playing doesn't reach) */
    fun playWithCodec(c: String, height: Int) {
        val s = stream ?: return
        codecFor = s.id to c
        replay(player.state.value.positionMs)
        player.setHeight(height)
    }

    /** Settings' quality or codec changed: the video playing now follows at once (#166); a quality picked in the
     *  player stays across a codec change */
    fun settingsChanged(keepHeight: Boolean) {
        val s = stream ?: return
        if (s.live || s.video.isEmpty()) return
        val st = player.state.value
        val h = if (keepHeight) st.height else 0
        codecFor = null
        replay(st.positionMs, autoplay = st.playing || st.buffering)
        if (h > 0) player.setHeight(h)
    }

    fun replay(posMs: Long, autoplay: Boolean = true) {
        val s = (if (withVideo) mvStream else null) ?: stream ?: return
        endHandled = false
        start(s, posMs / 1000, autoplay)
    }

    private fun start(s: Stream, startSec: Long?, autoplay: Boolean = true) {
        wasPlaying = false
        val set = store.settings.value
        val cap = heightCap(s, set.maxHeight)
        val choice = captionChoice(s)
        val activeSong = song
        fun framed(stream: Stream): Stream = if (music || set.fpsPref.isEmpty()) stream
            else stream.copy(video = FrameRate.filter(stream.video, cap, set.fpsPref))
        player.load(
            framed(s),
            PlayOptions(
                startMs = (startSec ?: 0) * 1000,
                maxHeight = cap,
                autoplay = autoplay,
                speed = if (music) 1f else startSpeed(set, video?.channelId.orEmpty().ifEmpty { s.channelId }, video?.id ?: s.id, picked),
                audioOnly = (music && set.musicAudioOnly && !withVideo) || (!music && soundOnly),
                codec = codecFor?.takeIf { it.first == s.id }?.second ?: set.codec,
                audioQuality = set.audioQuality,
                captions = choice?.first?.takeIf { set.captions || (s.client == "offline" && !it.quiet) },
                captionLang = set.captionLang.ifEmpty { lang() },
                standbyCaption = choice?.first,
                standbyTranslate = choice?.second,
                volume = set.volume,
                title = activeSong?.title?.ifEmpty { s.title } ?: shownTitle(null, video?.takeIf { it.id == s.id }?.title ?: "", s.title),
                artist = activeSong?.artist?.ifEmpty { s.author } ?: s.author,
                album = activeSong?.album ?: "",
                artwork = activeSong?.art?.ifEmpty { video?.thumbHigh ?: "" } ?: (video?.thumbHigh ?: ""),
                music = music,
            ),
        )
        val local = player.local as? RecoverablePlayer
        val paired = withVideo && mvStream === s
        if (local != null && player.target.value === local && (stream === s || paired)) {
            var expected: Stream? = s
            local.bindRecovery(app.scope, app.streamScope, wantedAudio(set, channel)) { replacement ->
                // A new selection can already own this window while it awaits extraction.
                val current = if (paired) mvStream else stream
                if (current !== expected || (!paired && video?.id != s.id) || replacement.id != s.id ||
                    (replacement.client == "WEB_SABR" && app.offline.downloading(s.id)) ||
                    player.target.value !== local || app.kidsTimeUp() ||
                    !app.kidsAllow(replacement.channelId.ifEmpty { s.channelId.ifEmpty { video?.channelId.orEmpty() } })) return@bindRecovery null
                if (paired) mvStream = replacement else stream = replacement
                // Compose may retain the existing instance on an equal update.
                val retained = (if (paired) mvStream else stream) ?: return@bindRecovery null
                Streams.replace(expected, retained)
                expected = retained
                framed(replacement)
            }
        }
        player.setSound(soundFor(set, s, music))
        // each load, so a video after a song plays whole: its quiet parts are part of it (#491)
        player.setSkipSilence(music && set.skipSilence)
    }

    /** the sound settings changed: the video playing now hears them at once */
    fun soundChanged() {
        val set = store.settings.value
        player.setSound(soundFor(set, stream, music))
        player.setSkipSilence(music && set.skipSilence)
    }

    // YouTube names Traditional Chinese captions and their translation zh-Hant (#360)
    private fun lang() = store.settings.value.lang.ifEmpty { "en" }.let { if (it == "zh-TW") "zh-Hant" else it }

    /** the track in [want], else one that YouTube can translate into it */
    /** what the captions button shows: the track in your caption language, or YouTube's translation into it */
    fun captionChoice(s: Stream? = stream): Pair<Caption, String?>? {
        val want = store.settings.value.captionLang.ifEmpty { lang() }
        val c = pickCaption(s?.captions ?: return null, want) ?: return null
        return c to want.takeIf { c.lang.substringBefore('-') != it && !c.lang.equals(it, ignoreCase = true) && s.client != "offline" }
    }

    fun pickCaption(list: List<Caption>, want: String): Caption? =
        list.firstOrNull { it.lang.equals(want, ignoreCase = true) && !it.auto }
            ?: list.firstOrNull { it.lang.substringBefore('-') == want && !it.auto }
            ?: list.firstOrNull { it.lang.substringBefore('-') == want }
            ?: list.firstOrNull { !it.auto } ?: list.firstOrNull()

    /** The watch page keeps the song as its item even when its music video has another ID. */
    internal val playingId get() = (if (withVideo) mvStream?.id else null) ?: video?.id

    internal fun playerError(state: PlayerState): String? = state.error?.takeIf {
        error == null && stream != null && playingId == state.videoId &&
            player.target.value === player.local && player.local is RecoverablePlayer
    }

    fun retry() {
        val local = player.local
        if (error == null && local is RecoverablePlayer) {
            if (playerError(player.state.value) != null) local.retryPlayback()
            return
        }
        video?.let { Streams.forget(it.id); open(it, queue) }
    }

    /** plays this and the next videos the [method] way ("" the usual order), from where this one is */
    fun playWith(method: String) {
        store.settings.update { it.copy(playMethod = method) }
        YouTube.force = method
        Streams.clear()
        val v = video ?: return
        // a song brought back waits unloaded: it plays the new way when Play loads it
        if (restoredIdle) return
        // the player's place only when it is this video's: one that failed to load leaves the last video's in the
        // player, and it starts where it was left instead (#563). Paused stays paused: Settings → Quality can
        // change the method while the video waits in the mini player
        // (a song's music video with "Watch video" is the song's place too)
        val st = player.state.value.takeIf { it.videoId == v.id || (music && songsOwn(it.videoId)) }
        // a song that couldn't load (#491: one brought back, after Play) keeps the place it was to start from
        val at = st?.let { it.positionMs / 1000 } ?: startedAt.takeIf { music && stream == null }
        val go = st == null || st.playing || st.buffering
        // a song stays a song, with its list or radio
        if (music && songs.getOrNull(songAt)?.id == v.id) playSongAt(songAt, at, autoplay = go)
        else openVideo(v, queue, at, asSong = false, autoplay = go)
    }

    private fun onEnded() {
        val v = video ?: return
        // what is kept at the end must never stand in the way of what plays next (#186)
        runCatching { learnNow() }
        if (!watchedLocked && !apart) {
            unwatchedAtSec = null
            runCatching { store.savePosition(v, v.lengthSec.toLong(), v.lengthSec.toLong()) }
        }
        if (sleepAt == END || sleepAt == CHAPTER) { sleepAt = 0L; app.toast(tr("Sleep timer: paused")); return }
        if (music) {
            app.scope.launch {
                delay(300)
                if (video?.id != v.id) return@launch
                when {
                    repeat == 2 -> { endHandled = false; player.seekTo(0); player.play() }
                    songAt + 1 < songs.size -> playSongAt(songAt + 1)
                    repeat == 1 && songs.isNotEmpty() -> playSongAt(0)
                }
            }
            return
        }
        if (app.store.settings.value.calm) return       // calm mode: nothing starts by itself
        if (!app.store.settings.value.autoplay && queue.isEmpty() && !(loopList && round.size > 1)) return
        val n = next ?: return
        // a playlist goes straight on; a suggestion is counted down first, so it can be stopped
        val wait = upNextWait(queue.isNotEmpty(), app.platform.tv, app.platform.inSight)
        upNextJob?.cancel()
        upNextJob = app.scope.launch {
            if (wait > 800L) upNext = n
            Streams.prefetch(app.streamScope, n.id)
            delay(wait)
            upNext = null; upNextJob = null
            if (video?.id == v.id) goNext(n)
        }
    }

    private fun learnNow() {
        val v = video ?: return
        if (learned || apart || app.store.noHistory || app.store.settings.value.learnOff) return
        learned = true
        val len = (v.lengthSec.takeIf { it > 0 } ?: (player.state.value.durationMs / 1000).toInt()).toDouble()
        Learn.learn(
            store, v, stream?.keywords ?: emptyList(), watchedMs / 1000.0, len,
            liked = store.inList("likes", v.id), disliked = store.inList("dislikes", v.id),
        )
    }

    private fun finishCurrent() {
        val v = video ?: return
        val s = player.state.value
        val local = player.target.value as? RecoverablePlayer
        val pos = if (local != null) local.historyPosition(v.id) ?: 0L else s.positionMs
        val posSec = pos / 1000
        if (!apart && s.videoId == v.id && pos > 0 &&
            shouldSavePlaybackPosition(watchedLocked, unwatchedAtSec, posSec, closing = true)) {
            store.savePosition(v, posSec, s.durationMs / 1000)
        }
        if (watchedMs > 0) learnNow()
        if (watchedMs >= 60_000) app.starNote()
    }

    /** close the video entirely; [keep]: the music queue stays for the next start (the app quits, another person
     *  comes), else stopping the music ends it (#491) */
    fun close(keep: Boolean = false) {
        if (keep) keepQueue() else if (music) dropQueue()
        cancelUpNext()
        finishCurrent()
        job?.cancel()
        voice.stop()
        app.platform.resetBrightness()
        player.stop()
        // a Short loads straight on the player: it plays whole (#491)
        player.setSkipSilence(false)
        video = null; stream = null; details = null; related = null; error = null; errorAge = false; errorWall = false; queue = emptyList(); ownQueue = false
        round = emptyList(); loopList = false; watchedLocked = false; unwatchedAtSec = null
        segments = emptyList(); skippable = null; justSkipped = null
        music = false; songs = emptyList(); songAt = 0; radio = false; abA = -1L; abB = -1L; queueMade++
        picked = null
        emitControls()
    }

    /** Next as pressed: the buttons, keys and media buttons (a video that ends or can't play goes on by [nextVideo]) */
    fun skipNext() {
        if (music) { if (songAt + 1 < songs.size) playSongAt(songAt + 1) else if (repeat == 1 && songs.isNotEmpty()) playSongAt(0); return }
        // by chapters: the next one; pressed again quickly, or in the last chapter, the next video (and again, the one after)
        val now = Sys.nowMs()
        val quick = now - nextPressAt <= store.settings.value.chapterDoubleMs
        nextPressAt = now
        if (byChapters && (!quick || next == null)) {
            val pos = chapterPos(now)
            chapters.firstOrNull { it.startMs > pos + 500 }?.let { jump(it.startMs, now); return }
        }
        nextVideo()
    }

    /** the next video, whatever chapters are left in this one */
    fun nextVideo() {
        val n = next ?: return
        open(n, rest(n))
        if (app.current is Screen.Watch) app.stack[app.stack.size - 1] = Screen.Watch(n.id)
    }

    // ------------------------------------------------------------------ speed per channel
    /** the speed picked in the player: for this video, and kept for its channel when Settings says so;
     *  the Default speed changes only in Settings (#367) */
    fun setSpeed(x: Float) {
        player.setSpeed(x)
        if (music) return
        val v = video
        picked = speedPick(v, player.state.value.videoId, x) ?: return
        val cid = v?.channelId.orEmpty()
        store.settings.update { keepSpeedPick(it, cid, x) }
    }

    // ------------------------------------------------------------------ A-B repeat
    /** first press: A here; second: B here, and the part repeats; third: off */
    fun abStep() {
        val pos = player.state.value.positionMs
        when {
            abB > 0 -> { abA = -1L; abB = -1L; app.toast(tr("A-B repeat off")) }
            abA >= 0 && pos > abA + 500 -> { abB = pos; app.toast(tr("Repeating {a} to {b}").replace("{a}", durationMs(abA)).replace("{b}", durationMs(abB))) }
            else -> { abA = pos; app.toast(tr("A set at {t}. Choose A-B repeat again where it should end.").replace("{t}", durationMs(pos))) }
        }
    }

    fun abOff() { abA = -1L; abB = -1L }

    // ------------------------------------------------------------------ music
    /** plays [list] from [at] as music; [radio]: when it runs low, songs like the last one are added */
    fun playSongs(list: List<Song>, at: Int = 0, radio: Boolean = false, shuffled: Boolean = false, startSec: Long? = null) {
        if (list.isEmpty()) return
        var l = list
        var i = at.coerceIn(0, list.size - 1)
        if (shuffled) { val first = l[i]; l = listOf(first) + (l - first).shuffled(); i = 0 }
        music = true; songs = l; songAt = i; this.radio = radio; shuffle = shuffled; queueMade++; keptSince = store.historyCleared
        emitControls()
        playSongAt(i, startSec)
        // a single song: its radio follows it
        if (radio && l.size < 3) moreRadio()
    }

    /** one song, then songs like it. The song that is on goes on from where it is: only what follows it changes (#687) */
    fun playRadio(s: Song) {
        val on = songs.getOrNull(songAt)
        if (!music || on?.id != s.id || unloaded() || player.state.value.ended) { playSongs(listOf(s), 0, radio = true); return }
        // the radio of the song that was last in the queue isn't wanted any more
        radioJob?.cancel(); radioJob = null
        songs = listOf(on); songAt = 0; radio = true; shuffle = false; queueMade++; keptSince = store.historyCleared
        emitControls()
        keepQueue()
        if (!loading && !player.state.value.playing) player.play()
        moreRadio()
    }

    fun playSongAt(i: Int, startSec: Long? = null, autoplay: Boolean = true) {
        val s = songs.getOrNull(i) ?: return
        songAt = i
        music = true
        emitControls()
        store.rememberSong(s.meta())
        openVideo(s.video(), emptyList(), startSec, asSong = true, autoplay = autoplay)
        // A new selection starts at its requested place even if the previous player still reports the same song.
        keepQueue(startSec ?: 0L)
        if (radio && songs.size - i <= 3) moreRadio()
    }

    /**
     * The music queue as it was left (#491): its songs, the one playing at its place, shuffle and repeat. At the start of
     * the app the mini player and Now playing show it, and nothing more happens until Play: nothing is asked of YouTube,
     * nothing buffered, nothing learned (each start, also on mobile data). [autoplay]: it plays now (the car's or a
     * headset's Play). A saved song plays from its file, as always. False when there is none
     */
    fun resumeQueue(autoplay: Boolean = false): Boolean {
        if (app.extra) return false
        // shown only where the music shows: simple mode keeps it out of the way, the TV has no mini player; while
        // history is off it stays as it was, for when it is on again
        if (!autoplay && (app.platform.tv || store.settings.value.simple || store.noHistory)) return false
        val k = store.music.value.queue ?: return false
        val l = k.songs.map { it.song() }
        if (l.isEmpty()) return false
        val i = k.at.coerceIn(l.indices)
        music = true; songs = l; songAt = i; radio = k.radio; shuffle = k.shuffle; repeatState = k.repeat.coerceIn(0, 2); queueMade++
        keptSince = store.historyCleared
        // (a radio kept near its end fetches more once it plays, as it does while playing)
        if (autoplay) { playSongAt(i, k.pos); return true }
        emitControls()
        openVideo(l[i].video(), emptyList(), k.pos, asSong = true, load = false)
        return true
    }

    /**
     * Play with nothing of this song in the player: one brought back (above) loads now, from its place; one that couldn't
     * load (no internet at the start, a bot check) is tried again, instead of Play doing nothing. True when it did
     */
    fun playUnloaded(): Boolean {
        if (!unloaded()) return false
        playSongAt(songAt, startedAt)
        return true
    }

    /** the song shown has nothing in the player yet: it loads, waits for Play, or couldn't load (#491) */
    private fun notInPlayer(): Boolean {
        val s = song ?: return false
        val st = player.state.value
        // A failed paired load can leave the video ID behind without a playable session.
        return stream == null && st.videoId != s.id && (st.error != null || !songsOwn(st.videoId))
    }

    /** the song shown has nothing in the player: brought back and waiting for Play, or it couldn't load (#491) */
    private fun unloaded(): Boolean = !loading && notInPlayer()

    /** what is shown isn't in the player yet: it loads, or a song waits unloaded for Play (#491) */
    fun opening(): Boolean = loading || unloaded()

    /** a song not in the player yet (#491: waiting for Play, loading, or it couldn't load): where it starts when it
     *  plays (ms), for Now playing's time and seek bar, which would show the empty player's 0:00 (or the song before's
     *  place) until it is in; null else */
    fun waitingAtMs(): Long? = if (notInPlayer()) (startedAt ?: 0) * 1000 else null

    /** a song waits for Play after it couldn't load (no internet, a bot check): why, for Now playing and the mini player */
    fun songFailed(): String? = error?.takeIf { unloaded() }

    /** [id] (the player's) is the song playing: itself, or its music video with "Watch video" */
    private fun songsOwn(id: String?): Boolean = id != null && (id == song?.id || (withVideo && id == mvStream?.id))

    /**
     * The music queue kept for the next start, as it is now (nothing while no music plays): when it changes, and its place
     * when the music pauses or stops and when the app goes away. The first window's only; a long radio keeps the songs
     * around the one playing. A queue playing when the history was cleared isn't kept again (a new one is)
     */
    fun keepQueue() = keepQueue(null)

    private fun queueSeconds(st: PlayerState, id: String): Long {
        if (st.ended || (st.durationMs > 0 && st.positionMs > st.durationMs - 15_000)) return 0L
        return ((player.target.value as? RecoverablePlayer)?.resumePosition(id) ?: st.positionMs) / 1000
    }

    private fun keepQueue(requestedStart: Long?) {
        if (app.extra || keptSince != store.historyCleared) return
        val s = song ?: return
        val st = player.state.value
        // before the song has loaded the player still has the one before: the place kept for this one stays
        // one played to its end (or nearly) comes back from its start, as a video does (leftAt)
        // (with "Watch video" its music video's place, which follows the song's)
        val playing = st.videoId
        val pos = requestedStart ?: when {
            playing == null || !songsOwn(playing) ->
                startedAt ?: store.music.value.queue?.takeIf { it.songs.getOrNull(it.at)?.id == s.id }?.pos ?: 0L
            else -> queueSeconds(st, playing)
        }
        val from = (songAt - 100).coerceAtLeast(0)
        store.keepMusicQueue(KeptQueue(songs.drop(from).take(300).map { it.meta() }, songAt - from, pos, shuffle, repeat, radio))
    }

    /** no music queue for the next start: a video took its place, or the music was stopped (#491) */
    private fun dropQueue() { if (!app.extra) store.keepMusicQueue(null) }

    /** a video watched before this one, as it was left: where in it, and its list with what was still to come */
    private class Earlier(val video: Video, val atMs: Long, val queue: List<Video>, val round: List<Video>, val title: String, val loop: Boolean, val own: Boolean)

    /** the videos watched before this one: Previous goes back through them (#544) */
    private val earlier = ArrayDeque<Earlier>()
    private var goingBack = false

    /** where [v] is being left, to come back to: one that has ended, or nearly (as a resume point, Store.position),
     *  starts over, or Previous would open it at its end and the next one would start again */
    private fun leftAt(v: Video): Long {
        val s = player.state.value.takeIf { it.videoId == v.id } ?: return 0
        return if (s.ended || (s.durationMs > 0 && s.positionMs > s.durationMs - 15_000)) 0 else s.positionMs.coerceAtLeast(0)
    }

    /** Previous's way back: on in Settings, in the video's first seconds, and a video before it */
    private fun backToEarlier(posMs: Long): Boolean {
        if (!store.settings.value.prevVideo || posMs > PREV_VIDEO_MS) return false
        val e = earlier.removeLastOrNull() ?: return false
        // a queue made by hand stays as it is now
        val mine = ownQueue
        goingBack = true
        try { open(e.video, startSec = e.atMs / 1000) } finally { goingBack = false }
        // its playlist comes back as it was, with what was still to come: the video left is the next one again
        if (!mine) {
            queue = e.queue.filter { it.id != e.video.id }; ownQueue = e.own && queue.isNotEmpty()
            round = e.round; listTitle = e.title; loopList = e.loop
        }
        if (app.current is Screen.Watch) app.stack[app.stack.size - 1] = Screen.Watch(e.video.id)
        return true
    }

    fun previous() {
        if (!music) {
            // by chapters: more than the set time into one, back to its start; nearer its start, the one before
            if (byChapters) {
                val now = Sys.nowMs()
                val pos = chapterPos(now)
                if (chapters.indexOfLast { it.startMs <= pos + 500 } <= 0 && backToEarlier(pos)) return
                jump(chapterBefore(chapters, pos, store.settings.value.chapterBackMs.toLong()), now)
                return
            }
            if (backToEarlier(player.state.value.positionMs)) return
            player.seekTo(0); return
        }
        // as music players do: a song more than a few seconds in starts over, else the one before. One waiting
        // unloaded (#491) is at its kept place, though the empty player says 0: it starts over when Play loads it
        val idle = unloaded()
        val pos = if (idle) (startedAt ?: 0) * 1000 else player.state.value.positionMs
        if (pos > 4000 || songAt == 0) { if (idle) { startedAt = 0; keepQueue() } else player.seekTo(0) } else playSongAt(songAt - 1)
    }

    fun toggleShuffle() {
        if (!music) return
        shuffle = !shuffle
        if (shuffle) {
            val head = songs.take(songAt + 1)
            songs = head + songs.drop(songAt + 1).shuffled()
            queueMade++
        }
        emitControls()
        keepQueue()
    }

    /** the queue's songs after this one, to reorder or remove (the Up next list) */
    fun removeSong(i: Int) {
        if (i == songAt || i !in songs.indices) return
        songs = songs.toMutableList().also { it.removeAt(i) }
        if (i < songAt) songAt--
        keepQueue()
    }

    /**
     * [s] into the queue ("Music in this video": a song found while the first plays): right after the song [after]
     * (its id), first when null, after the one playing when [after] was taken out. Already there, it stays where it is.
     * false, and nothing changes, when the queue was made anew since [made] ([queueMade]) or the music stopped;
     * Play next, Add to queue and removing a song don't count
     */
    fun insertSong(made: Int, after: String?, s: Song): Boolean {
        if (made != queueMade || !music) return false
        if (songs.any { it.id == s.id }) return true
        val i = if (after == null) 0 else songs.indexOfFirst { it.id == after }.let { if (it >= 0) it + 1 else songAt + 1 }
        songs = songs.subList(0, i) + s + songs.subList(i, songs.size)
        if (i <= songAt) songAt++
        keepQueue()
        return true
    }

    /** "Play next" on a song: right after the one playing */
    fun playNext(s: Song) {
        if (!music || songs.isEmpty()) { playSongs(listOf(s)); return }
        val rest = songs.filterIndexed { j, x -> j <= songAt || x.id != s.id }
        songs = rest.take(songAt + 1) + s + rest.drop(songAt + 1)
        keepQueue()
    }

    /** the queue was made by hand with Play next / Add to queue (#59): it stays until it has played or playback stops */
    var ownQueue by mutableStateOf(false)

    /** full screen locked: touches don't reach the controls until the lock is tapped */
    var locked by mutableStateOf(false)

    /** a video's ⋮ menu: right after the one playing (nothing playing: it plays now) */
    fun queueNext(v: Video) {
        if (video == null || music) { app.watch(v); return }
        // the rest of the list this video was opened from is not a queue you made: yours starts here (#66)
        val mine = if (ownQueue) queue else emptyList()
        queue = listOf(v) + mine.filter { it.id != v.id }
        ownQueue = true
    }

    fun queueAdd(v: Video) {
        if (video == null || music) { app.watch(v); return }
        val mine = if (ownQueue) queue else emptyList()
        queue = if (mine.any { it.id == v.id }) mine else mine + v
        ownQueue = true
    }

    /** the queue reordered by hand (#85): dragged by its handle, or Move up / Move down */
    fun moveInQueue(v: Video, to: Int) {
        val rest = queue.filter { it.id != v.id }
        if (rest.size == queue.size) return
        queue = rest.take(to.coerceIn(0, rest.size)) + v + rest.drop(to.coerceIn(0, rest.size))
        ownQueue = true
    }

    /** the queue in a new order; what plays now stays */
    fun shuffleQueue() {
        if (queue.size < 2) return
        queue = queue.shuffled()
        ownQueue = true
    }

    /** the queue made by hand, gone; the list this video came from isn't brought back */
    fun clearQueue() {
        queue = emptyList()
        ownQueue = false
    }

    fun unqueue(v: Video) {
        queue = queue.filter { it.id != v.id }
        if (queue.isEmpty()) ownQueue = false
    }

    fun addToQueue(s: Song) {
        if (!music || songs.isEmpty()) { playSongs(listOf(s)); return }
        if (songs.drop(songAt + 1).none { it.id == s.id }) { songs = songs + s; keepQueue() }
    }

    private var radioJob: Job? = null
    private fun moreRadio() {
        if (radioJob?.isActive == true) return
        val seed = songs.lastOrNull() ?: return
        radioJob = app.scope.launch {
            val more = runCatching { Music.radio(seed.id) }.getOrDefault(emptyList())
            val have = songs.map { it.id }.toHashSet()
            val add = more.filter { it.id !in have }
            if (add.isNotEmpty() && music) { songs = songs + add; keepQueue() }
        }
    }

    /** a video: the sound alone, or the picture back, from where it is */
    fun setAudioOnly(on: Boolean) {
        if (music || soundOnly == on) return
        soundOnly = on
        replay(player.state.value.positionMs, autoplay = player.state.value.playing || player.state.value.buffering)
    }

    /** music: the same song with its picture ("Watch video"), from where it is */
    fun showVideo() {
        if (!music || withVideo) return
        val v = video ?: return
        // a song waiting unloaded (#491: brought back, or it couldn't load) loads first, from its place, as Play
        // does, with its own picture; its music video follows once it is in the player
        val first = if (unloaded()) { playSongAt(songAt, startedAt); job } else null
        withVideo = true
        val alreadyEnded = player.target.value.state.value.let { it.videoId == v.id && it.ended }
        val songAtRequest = stream
        val handledAtRequest = endHandled
        // the music video when the song has one; else the song's own picture (often just its cover)
        mvJob?.cancel()
        mvJob = app.scope.launch {
            val mv = try { musicVideoOf(v.id) } catch (_: Exception) { null }
            val s = mv?.let { try { Streams.get(app.streamScope, it) } catch (_: Exception) { null } }
            first?.join()
            coroutineContext.ensureActive()
            if (video?.id != v.id || !withVideo) return@launch
            // With neither source available, leave Watch video usable for a later retry.
            if (stream == null && (first != null || (s == null && !loading))) {
                withVideo = false
                return@launch
            }
            if (first != null && s == null) return@launch // loaded with its own picture already
            // The song may have kept playing through a failed method change, or Previous
            // may have moved its pending start while the paired video was being found.
            val active = player.target.value
            val st = active.state.value
            // The old ended player may have been replaced by a new load of the same song.
            val sameEnd = alreadyEnded && stream === songAtRequest && (handledAtRequest || !endHandled)
            if (st.ended && st.videoId == v.id && !sameEnd) {
                // A late answer must not restart a song after natural end or the sleep timer.
                withVideo = false
                return@launch
            }
            mvStream = s
            val start = (startedAt ?: 0) * 1000
            val position = (active as? RecoverablePlayer)?.resumePosition(v.id) ?: st.positionMs
            val at = when {
                st.videoId != v.id || st.ended -> start
                first != null -> position.coerceAtLeast(start)
                else -> position
            }
            replay(at)
        }
    }

    /** music: back to the song alone after [showVideo], from where it is (the sound only when that is set) */
    fun hideVideo() {
        if (!music || !withVideo) return
        // The paired video can play while the song is still loading. Its place belongs to this
        // selection, even in a private window with no saved queue.
        val st = player.state.value
        val id = st.videoId
        if (stream == null && id != null && id == mvStream?.id) startedAt = queueSeconds(st, id)
        withVideo = false
        mvJob?.cancel(); mvStream = null
        replay(player.state.value.positionMs, autoplay = player.state.value.playing)
    }

    // ------------------------------------------------------------------ watch time
    private var countedStart = false
    private var lastTick = 0L
    private var pending = 0L
    /** when the bedtime reminder last came up (once a night) */
    private var bedSaid = 0L
    /** time played without a pause longer than 5 minutes, for the break reminder */
    private var streakMs = 0L
    private var lastPlaying = 0L

    private fun countTime(v: Video, playing: Boolean, now: Long) {
        if (!playing) { lastTick = 0L; return }
        if (!countedStart) { countedStart = true; store.addWatch(v, 0, music, started = true) }
        if (lastPlaying > 0 && now - lastPlaying > 5 * 60_000L) streakMs = 0
        lastPlaying = now
        val step = if (lastTick == 0L) 0L else (now - lastTick).coerceIn(0, 3000)
        lastTick = now
        pending += step
        streakMs += step
        if (pending >= 30_000) { store.addWatch(v, pending / 1000, music); pending %= 1000; checkReminders() }
    }

    /** the reminders of Settings → Wellbeing: a break after so long in a row, a daily amount */
    private fun checkReminders() {
        val set = store.settings.value
        if (app.kidsTimeUp()) { player.pause(); app.reminder = tr(KIDS_TIME_UP); return }
        if (set.breakMinutes > 0 && streakMs >= set.breakMinutes * 60_000L) {
            streakMs = 0
            if (!music) player.pause()
            app.reminder = tr("You've been watching for {n} minutes. Time for a short break?").replace("{n}", "${set.breakMinutes}")
        }
        if (bedtimeNow(set.bedStart, set.bedEnd, Sys.hour()) && Sys.nowMs() - bedSaid > 6 * 3600_000L) {
            bedSaid = Sys.nowMs()
            app.reminder = tr("It's your bedtime. Time to wind down?")
        }
        if (set.dailyMinutes > 0) {
            val today = Sys.today()
            val st = store.stats.value
            val d = st.days[today]
            if (st.remindedOn != today && d != null && (d.video + d.music) >= set.dailyMinutes * 60L) {
                store.stats.update { it.copy(remindedOn = today) }
                app.reminder = tr("You've reached today's {n} minutes.").replace("{n}", "${set.dailyMinutes}")
            }
        }
    }
}

fun Song.meta() = SongMeta(id, title, artist, artistId, album, albumId, lengthSec, art)
fun SongMeta.song() = Song(id, title, artist, artistId, album, albumId, len, art)

/** how long a suggested next video is counted down on the player before it starts */
const val UP_NEXT_MS = 5000L

/** how long after a video's end the next one starts. The countdown is there to be stopped, so it needs someone who sees
 *  it: with the phone locked a car's radio took the silence for a stop, and its Play began the same video again (#752) */
fun upNextWait(inList: Boolean, tv: Boolean, inSight: Boolean): Long = if (inList || tv || !inSight) 800L else UP_NEXT_MS

internal fun shouldSavePlaybackPosition(
    watchedLocked: Boolean,
    unwatchedAtSec: Long?,
    posSec: Long,
    closing: Boolean,
): Boolean {
    if (watchedLocked) return false
    if (unwatchedAtSec != null) {
        if (closing) return false
        if (kotlin.math.abs(posSec - unwatchedAtSec) < 3L) return false
    }
    return true
}

/** a speed picked in the player for the video [id] */
internal data class SpeedPick(val id: String, val speed: Float)

/** a speed [x] picked while [v] is open and [playingId] plays: for [v], or nothing while [v] still loads
 *  and the last video plays on (#367) */
internal fun speedPick(v: Video?, playingId: String?, x: Float): SpeedPick? =
    v?.takeIf { it.id == playingId }?.let { SpeedPick(it.id, x) }

/** Settings after a speed [x] is picked for a video of [channelId] ("" when not known yet): kept for the channel
 *  when Settings says so (none when it's the Default speed), else for that video only (#367) */
internal fun keepSpeedPick(set: Settings, channelId: String, x: Float): Settings =
    if (!set.speedPerChannel || channelId.isEmpty()) set
    else set.copy(channelSpeed = if (x == set.speed) set.channelSpeed - channelId else set.channelSpeed + (channelId to x))

/** the speed the video [id] of [channelId] starts at: the one [picked] for it (played again), else the one
 *  chosen for its channel (when Settings keeps them), else the Default speed */
internal fun startSpeed(set: Settings, channelId: String, id: String, picked: SpeedPick?): Float =
    picked?.takeIf { it.id == id }?.speed
        ?: set.channelSpeed[channelId]?.takeIf { set.speedPerChannel }
        ?: set.speed

/** the audio language a video of [channel] starts in (Settings → Default audio); "" the original */
internal fun wantedAudio(s: Settings, channel: String): String = when (s.audioDefault) {
    "" -> s.audioLang
    "channel" -> s.channelAudio[channel].orEmpty()
    "original" -> ""
    else -> s.audioDefault
}

/** the quality cap [q] (1080 for 1080p; 0: none) as a frame height for [s]: a quality names a picture's short
 *  side, so a vertical one (a Short at 1080p is 1080x1920) may be as tall as its shape makes it */
fun heightCap(s: Stream, q: Int): Int {
    if (q <= 0) return Int.MAX_VALUE
    val f = s.video.filter { it.width > 0 && it.height > it.width }.maxByOrNull { it.height } ?: return q
    return q * f.height / f.width
}

/** where Previous goes at [pos]: more than [backMs] into a chapter its start, nearer its start the one before */
internal fun chapterBefore(ch: List<Chapter>, pos: Long, backMs: Long): Long {
    val at = ch.indexOfLast { it.startMs <= pos + 500 }
    return when {
        at < 0 -> 0L
        at == 0 || pos - ch[at].startMs > backMs -> ch[at].startMs
        else -> ch[at - 1].startMs
    }
}
