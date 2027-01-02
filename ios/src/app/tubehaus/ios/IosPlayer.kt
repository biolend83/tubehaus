package app.tubehaus.ios

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.UIKitView
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.PlayOptions
import app.tubehaus.ui.PlayerState
import app.tubehaus.ui.VideoPlayer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.readValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioSession
import platform.AVFoundation.allowedAudioSpatializationFormats
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVKit.AVPictureInPictureController
import platform.AVFoundation.AVMediaCharacteristicAudible
import platform.AVFoundation.AVMediaSelectionOption
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.appliesMediaSelectionCriteriaAutomatically
import platform.AVFoundation.asset
import platform.AVFoundation.assetCache
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.playImmediatelyAtRate
import platform.AVFoundation.preferredForwardBufferDuration
import platform.AVFoundation.configuredTimeOffsetFromLive
import platform.AVFoundation.automaticallyPreservesTimeOffsetFromLive
import platform.AVFoundation.preferredMaximumResolution
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.mediaSelectionGroupForMediaCharacteristic
import platform.AVFoundation.seekToTime
import platform.AVFoundation.currentMediaSelection
import platform.AVFoundation.externalPlaybackActive
import platform.AVFoundation.selectMediaOption
import platform.AVFoundation.timeControlStatus
import platform.CoreGraphics.CGRectEqualToRect
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSURL
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIView

/** YouTube's own HLS lists: the only ones whose MP4 streams [HlsBridge] can make lists from */
internal const val YOUTUBE_HLS = "https://manifest.googlevideo.com/"
/** the notice over the video when [IosPlayer.fallBack] plays from lists made on the device (a key of tr) */
private const val OWN_LISTS = "YouTube's stream list for this video is broken, so it plays from one made on this device"
/** how long that notice stays, from when the video starts showing */
private const val NOTICE_MS = 5000L

/**
 * The iPad's player: AVPlayer on YouTube's HLS stream (one address, every quality from 144p to
 * 4K, sound included). Captions are drawn here in Compose from the cleaned WebVTT, because
 * AVPlayer can't take a side-loaded track for HLS.
 */
class IosPlayer : VideoPlayer {
    private val st = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> get() = st

    val av = AVPlayer()
    private val scope = MainScope()
    private var stream: Stream? = null
    private var opts = PlayOptions()
    /** where to start once the item is ready (AVPlayer ignores a seek before that); -1 = done */
    private var startAt = -1L
    /** the player's picture-in-picture button (nothing happens while AVPlayer can't yet) */
    fun startPip() { picture.pip?.startPictureInPicture() }
    /** the video is in the picture-in-picture window now */
    var inPip by mutableStateOf(false)
        private set

    /** the original audio is chosen once per video, as soon as AVPlayer has read the list */
    private var audioPicked = false
    /** the item was made again for a higher quality ([again]): seek to the very frame, then play on if this is true */
    private var swapped: Boolean? = null
    /** the height [limit] last set (0: no limit) */
    private var limited = 0
    private var heightsJob: Job? = null
    private var capsJob: Job? = null
    private var cues by mutableStateOf<List<Cue>>(emptyList())
    /** Settings → caption size (%), background (% opacity) and position (0 bottom, 1 higher, 2 top) (#54) */
    private var capStyle by mutableStateOf(Triple(100, 75, 0))

    override fun setCaptionStyle(size: Int, bg: Int, pos: Int) { capStyle = Triple(size, bg, pos) }
    private var readAhead = false
    /** the lists made here after YouTube's HLS list failed (see [fallBack]) */
    private enum class Fallback { NONE, TRYING, ON, GAVE_UP }
    private var fallback = Fallback.NONE
    private var fallbackJob: Job? = null
    /** hands the made lists to AVPlayer; AVFoundation keeps only a weak reference, so it is kept here */
    private var listsLoader: HlsBridge.Lists? = null
    /** a line shown over the video for a few seconds ([NOTICE_MS]); [noticeDue]: show it once the item is ready */
    private var notice by mutableStateOf<String?>(null)
    private var noticeDue = false
    private var noticeJob: Job? = null

    /**
     * The one picture of the player (one AVPlayerLayer, one picture-in-picture controller), moved into
     * whichever place shows the video now: the video page, full screen, Shorts. A new layer and PiP
     * controller each time the video changed place piled up on the same AVPlayer and fought over it
     * (a black or misplaced picture, PiP that stopped working) after going back and forth a few times.
     */
    /** Settings → Background play: whether the sound goes on with the screen locked (set by Main) */
    var keepPlaying: () -> Boolean = { true }
    private val picture by lazy { PlayerView(av, { inPip = it }, { keepPlaying() }) }
    /** the places on screen, newest last: the newest one gets the picture */
    private val hosts = ArrayList<PlayerHost>()

    private fun place() {
        val h = hosts.lastOrNull() ?: return
        if (picture.superview !== h) h.addSubview(picture)
        if (!CGRectEqualToRect(picture.frame, h.bounds)) picture.setFrame(h.bounds)
    }

    private fun hostMoved(h: PlayerHost, onScreen: Boolean) {
        hosts.remove(h)
        if (onScreen) hosts.add(h)
        place()
    }

    init {
        // sound even with the silent switch on, and the audio keeps playing with the screen locked
        AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategoryPlayback, error = null)
        AVAudioSession.sharedInstance().setActive(true, error = null)
        // AVPlayer would pick the audio track in the device's language (an auto-dub in Dutch, say) over the original
        av.appliesMediaSelectionCriteriaAutomatically = false
        scope.launch {
            while (true) {
                tick()
                delay(250)
            }
        }
    }

    private fun secs(t: CValue<CMTime>): Double = CMTimeGetSeconds(t).takeIf { it.isFinite() && it >= 0 } ?: 0.0

    private fun tick() {
        val item = av.currentItem ?: return
        if (startAt >= 0 && item.status == AVPlayerItemStatusReadyToPlay) {
            val swap = swapped
            swapped = null
            if (swap != null) {
                av.seekToTime(CMTimeMake(startAt, 1000), toleranceBefore = kCMTimeZero.readValue(), toleranceAfter = kCMTimeZero.readValue()) {
                    if (swap) scope.launch { av.playImmediatelyAtRate(opts.speed) }
                }
            } else if (startAt > 0) av.seekToTime(CMTimeMake(startAt, 1000))
            startAt = -1
        }
        if (!audioPicked && item.status == AVPlayerItemStatusReadyToPlay) {
            audioPicked = true
            pickOriginalAudio(item)
        }
        if (noticeDue && item.status == AVPlayerItemStatusReadyToPlay) {
            noticeDue = false
            notice = app.tubehaus.ui.tr(OWN_LISTS)
            noticeJob?.cancel()
            noticeJob = scope.launch { delay(NOTICE_MS); notice = null }
        }
        val dur = secs(item.duration)
        val pos = secs(av.currentTime())
        val playing = av.timeControlStatus == AVPlayerTimeControlStatusPlaying
        val waiting = av.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
        val ended = dur > 0 && pos >= dur - 0.4 && !playing
        if (ended && opts.loop) {
            av.seekToTime(CMTimeMake(0, 1000))
            av.playImmediatelyAtRate(opts.speed)
        }
        val itemFailed = item.status == AVPlayerItemStatusFailed
        if (itemFailed && fallback == Fallback.NONE) fallBack(maxOf(st.value.positionMs, startAt))
        // while the lists are being made, the failure isn't one yet (Playback would start the video over)
        val failed = itemFailed && fallback != Fallback.TRYING
        st.update {
            it.copy(
                playing = playing,
                buffering = waiting || (startAt >= 0 && !failed),
                positionMs = if (startAt > 0) startAt else (pos * 1000).toLong(),
                durationMs = (dur * 1000).toLong().takeIf { d -> d > 0 } ?: it.durationMs,
                ended = ended && !opts.loop,
                error = if (failed) item.error?.localizedDescription ?: "Playback failed" else null,
            )
        }
    }

    /**
     * YouTube's HLS list failed (on some fresh uploads its H.264 and audio lists answer 404 while the
     * MP4 files are fine): play the same video from HLS lists made here from those files ([HlsBridge]),
     * from where it stopped, and say so once. Only for YouTube's own lists: a downloaded video or
     * the server's list has nothing else to fall back on.
     */
    private fun fallBack(atMs: Long) {
        val s = stream
        if (s == null || s.hls?.startsWith(YOUTUBE_HLS) != true) {
            fallback = Fallback.GAVE_UP
            return
        }
        fallback = Fallback.TRYING
        heightsJob?.cancel()
        fallbackJob = scope.launch {
            val lists = try {
                HlsBridge.build(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("IosPlayer: couldn't make HLS lists for ${s.id}: ${e.message}")
                null
            }
            if (stream !== s) return@launch
            if (lists == null) {
                fallback = Fallback.GAVE_UP
                return@launch
            }
            fallback = Fallback.ON
            val (asset, loader) = HlsBridge.asset(s.id, lists)
            listsLoader = loader
            val item = AVPlayerItem(asset = asset)
            limit(item, st.value.height.takeIf { it > 0 } ?: opts.maxHeight)
            if (readAhead) item.preferredForwardBufferDuration = 1200.0
            av.replaceCurrentItemWithPlayerItem(item)
            audioPicked = false
            swapped = null
            startAt = atMs
            st.update { it.copy(heights = heights(lists.getValue(HlsBridge.MASTER))) }
            noticeDue = true
            if (opts.autoplay || atMs > 0) av.playImmediatelyAtRate(opts.speed) else av.pause()
        }
    }

    private fun clearNotice() {
        noticeJob?.cancel()
        noticeDue = false
        notice = null
    }

    /** the qualities a master list offers */
    private fun heights(master: String): List<Int> =
        Regex("RESOLUTION=\\d+x(\\d+)").findAll(master).mapNotNull { it.groupValues[1].toIntOrNull() }.distinct().sorted().toList()

    override fun load(s: Stream, o: PlayOptions) {
        stream = s
        opts = o
        fallbackJob?.cancel()
        fallback = Fallback.NONE
        listsLoader = null
        clearNotice()
        val hls = s.hls
        if (hls == null) {
            st.value = PlayerState(videoId = s.id, error = "This video has no stream the iPad can play")
            return
        }
        // from the connected server, the list and every piece need its login
        val headers = ServerVideo.headersFor(hls)
        val item = if (headers == null) AVPlayerItem(uRL = NSURL(string = hls))
            else AVPlayerItem(asset = AVURLAsset(uRL = NSURL(string = hls), options = mapOf<Any?, Any>("AVURLAssetHTTPHeaderFieldsKey" to headers)))
        limit(item, o.maxHeight)
        if (readAhead) item.preferredForwardBufferDuration = 1200.0
        // live: 8 s behind the edge (two segments), kept there
        if (s.live) { item.configuredTimeOffsetFromLive = CMTimeMake(8_000, 1000); item.automaticallyPreservesTimeOffsetFromLive = true }
        av.replaceCurrentItemWithPlayerItem(item)
        audioPicked = false
        swapped = null
        startAt = o.startMs
        st.value = PlayerState(videoId = s.id, buffering = true, positionMs = o.startMs, durationMs = s.lengthSec * 1000L,
            speed = o.speed, captions = o.captions,
            audioTracks = s.audio.mapNotNull { f -> f.audioLang?.let { it to (f.audioTrackName ?: it) } }.distinctBy { it.first })
        if (o.autoplay) av.playImmediatelyAtRate(o.speed) else av.pause()
        // the qualities on offer, from the HLS master list
        heightsJob?.cancel()
        heightsJob = scope.launch {
            val text = runCatching { Net.get(hls) }.getOrNull() ?: return@launch
            st.update { it.copy(heights = heights(text)) }
        }
        val translate = if (o.captions != null && o.captionLang != null && o.captions.lang.substringBefore('-') != o.captionLang) o.captionLang else null
        captions(o.captions, translate)
    }

    /** the original language's audio track (from the stream's formats), else the list's default */
    private fun pickOriginalAudio(item: AVPlayerItem) {
        val group = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicAudible) ?: return
        val options = group.options.filterIsInstance<AVMediaSelectionOption>()
        if (options.size < 2) return
        // a saved video has only the track that was saved with it
        val kept = (item.asset as? AVURLAsset)?.assetCache?.mediaSelectionOptionsInMediaSelectionGroup(group)
            ?.filterIsInstance<AVMediaSelectionOption>()?.firstOrNull()
        if (kept != null && stream?.client == "offline") {
            item.selectMediaOption(kept, inMediaSelectionGroup = group)
            st.update { it.copy(audioTrack = kept.extendedLanguageTag) }
            return
        }
        val audio = stream?.audio.orEmpty()
        val lang = (audio.firstOrNull { it.audioContent == "original" } ?: audio.firstOrNull { it.audioDefault && it.audioLang != null })
            ?.audioLang?.substringBefore('-')?.lowercase()
        val pick = lang?.let { l -> options.firstOrNull { it.extendedLanguageTag?.substringBefore('-')?.lowercase() == l } }
            ?: group.defaultOption ?: return
        item.selectMediaOption(pick, inMediaSelectionGroup = group)
        st.update { it.copy(audioTrack = lang ?: pick.extendedLanguageTag) }
    }

    /** switch to one of the video's audio tracks (#355); AVPlayer swaps the sound and keeps the picture */
    override fun setAudioTrack(lang: String) {
        val item = av.currentItem ?: return
        val group = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicAudible) ?: return
        val key = lang.substringBefore('-').lowercase()
        val pick = group.options.filterIsInstance<AVMediaSelectionOption>()
            .firstOrNull { it.extendedLanguageTag?.substringBefore('-')?.lowercase() == key } ?: return
        item.selectMediaOption(pick, inMediaSelectionGroup = group)
        st.update { it.copy(audioTrack = lang) }
    }

    /** the highest quality AVPlayer may pick; 0 = no limit (it adapts to the connection) */
    private fun limit(item: AVPlayerItem, h: Int) {
        limited = if (h in 1..4319) h else 0
        item.preferredMaximumResolution = if (h in 1..4319) CGSizeMake(h * 16.0 / 9.0, h.toDouble()) else CGSizeMake(0.0, 0.0)
        // only surround sound is made spatial: stereo follows the user's Spatialize Stereo choice in Control Center (#587)
        item.allowedAudioSpatializationFormats = platform.AVFoundation.AVAudioSpatializationFormatMultichannel
    }

    override fun play() {
        if (st.value.ended) av.seekToTime(CMTimeMake(0, 1000))
        av.playImmediatelyAtRate(opts.speed)
        st.update { it.copy(playing = true, ended = false) }
    }

    override fun pause() {
        av.pause()
        st.update { it.copy(playing = false) }
    }

    override fun seekTo(ms: Long) {
        val to = ms.coerceAtLeast(0)
        if (startAt >= 0) startAt = to else av.seekToTime(CMTimeMake(to, 1000))
        st.update { it.copy(positionMs = to, ended = false) }
    }

    override fun setSpeed(x: Float) {
        opts = opts.copy(speed = x)
        if (av.rate > 0f) av.rate = x
        st.update { it.copy(speed = x) }
    }

    override fun setHeight(h: Int) {
        av.currentItem?.let { item ->
            val was = limited
            limit(item, if (h == 0) opts.maxHeight else h)
            // the most the video offers under a limit (0: none): Auto after its top quality isn't a higher one
            val top = st.value.heights.maxOrNull() ?: 0
            fun most(l: Int) = if (top <= 0) (if (l == 0) Int.MAX_VALUE else l) else if (l == 0) top else minOf(l, top)
            val higher = was > 0 && most(limited) > most(was)
            // over AirPlay the receiver loads the list itself: this device's pieces aren't what plays
            if (higher && item.status == AVPlayerItemStatusReadyToPlay && startAt < 0 && stream?.live == false &&
                !st.value.ended && !av.externalPlaybackActive) again(item)
        }
        st.update { it.copy(height = h) }
    }

    /**
     * AVPlayer plays what it already loaded at the lower quality first, a minute and more with read-ahead, so a
     * higher quality picked in the player showed only after a seek (#646). A new item on the same list starts
     * without those pieces: paused until it is at the very frame the video was at, then as it was, with the same
     * audio track. A lower pick keeps the better pieces already loaded, on purpose.
     */
    private fun again(old: AVPlayerItem) {
        val at = (secs(av.currentTime()) * 1000).toLong()
        val going = av.rate > 0f
        val item = AVPlayerItem(asset = old.asset)
        limit(item, limited)
        if (readAhead) item.preferredForwardBufferDuration = 1200.0
        // the list is read already: the track playing now, given before the item plays (no default dub in between)
        old.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicAudible)?.let { g ->
            old.currentMediaSelection.selectedMediaOptionInMediaSelectionGroup(g)?.let { item.selectMediaOption(it, inMediaSelectionGroup = g) }
        }
        av.pause()
        av.replaceCurrentItemWithPlayerItem(item)
        audioPicked = true
        startAt = at
        swapped = going
    }

    override fun setCaptions(c: Caption?, translateTo: String?) {
        st.update { it.copy(captions = c) }
        captions(c, translateTo)
    }

    private fun captions(c: Caption?, translateTo: String?) {
        capsJob?.cancel()
        cues = emptyList()
        if (c == null) return
        capsJob = scope.launch {
            val text = runCatching { Net.get(YouTube.captionUrl(c, translateTo)) }.getOrNull() ?: return@launch
            cues = parseVtt(text)
        }
    }

    override fun setLoop(on: Boolean) { opts = opts.copy(loop = on) }
    /** Fill screen: the picture covers the whole screen, its edges cut instead of black bars */
    override fun setZoom(on: Boolean) { picture.fill(on) }

    override fun setReadAhead(long: Boolean) {
        // 0 lets AVPlayer choose (a few seconds to a minute)
        readAhead = long
        av.currentItem?.preferredForwardBufferDuration = if (long) 1200.0 else 0.0
    }

    override fun stop() {
        av.pause()
        av.replaceCurrentItemWithPlayerItem(null)
        heightsJob?.cancel(); capsJob?.cancel(); fallbackJob?.cancel()
        fallback = Fallback.NONE
        listsLoader = null
        clearNotice()
        stream = null
        startAt = -1
        swapped = null
        cues = emptyList()
        st.value = PlayerState()
    }

    @Composable
    override fun View(modifier: Modifier) {
        val s by st.collectAsState()
        BoxWithConstraints(modifier.background(Color.Black)) {
            UIKitView(factory = { PlayerHost(::hostMoved) }, modifier = Modifier.fillMaxSize())
            val line = if (s.captions != null) cues.lastOrNull { s.positionMs >= it.start && s.positionMs < it.end }?.text else null
            // sized to the player like Android's (about 1/19 of its height): a fixed size was tiny on an iPad in full screen
            val (pct, bg, pos) = capStyle
            val base = (maxHeight.value / 19f).coerceIn(16f, 44f)
            val size = base * pct / 100f
            // no box: a soft shadow keeps white text readable on a bright picture
            val style = if (bg == 0) TextStyle(shadow = Shadow(Color.Black, Offset(0f, 1f), 6f)) else TextStyle.Default
            val place = when (pos) {
                2 -> Modifier.align(Alignment.TopCenter).padding(start = 24.dp, end = 24.dp, top = (base * 1.4f).dp)
                1 -> Modifier.align(Alignment.BottomCenter).padding(start = 24.dp, end = 24.dp, bottom = (maxHeight.value * 0.2f).dp)
                else -> Modifier.align(Alignment.BottomCenter).padding(start = 24.dp, end = 24.dp, bottom = (base * 1.4f).dp)
            }
            if (line != null) Text(
                line, color = Color.White, fontSize = size.sp, lineHeight = (size * 1.25f).sp, textAlign = TextAlign.Center, style = style,
                modifier = place.background(Color.Black.copy(alpha = bg / 100f)).padding(horizontal = (size / 2).dp, vertical = 2.dp),
            )
            // above where captions sit at the bottom, so the two don't cover each other
            notice?.let { text ->
                val small = (base * 0.7f).coerceAtLeast(13f)
                Text(
                    text, color = Color.White, fontSize = small.sp, lineHeight = (small * 1.3f).sp, textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(start = 24.dp, end = 24.dp, bottom = (base * 4f).dp)
                        .background(Color(0xB3000000), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** a place for the player's picture; it tells the player when it comes onto the screen or leaves it, and when it changes size */
private class PlayerHost(private val moved: (PlayerHost, Boolean) -> Unit) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    init {
        backgroundColor = UIColor.blackColor
        userInteractionEnabled = false
    }

    override fun didMoveToWindow() {
        super.didMoveToWindow()
        moved(this, window != null)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        // only when the size really changed: setting a frame lays things out again
        subviews.forEach { v -> (v as? UIView)?.takeIf { !CGRectEqualToRect(it.frame, bounds) }?.setFrame(bounds) }
    }
}

/**
 * The picture: an AVPlayerLayer that follows the view's size; taps go through to the controls.
 * Going to the home screen while it plays moves the video into a picture-in-picture window.
 */
private class PlayerView(private val player: AVPlayer, pipChanged: (Boolean) -> Unit, keepPlaying: () -> Boolean) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    private val picture = AVPlayerLayer.playerLayerWithPlayer(player)
    val pip: AVPictureInPictureController? =
        if (AVPictureInPictureController.isPictureInPictureSupported()) AVPictureInPictureController(playerLayer = picture) else null
    /** the controller holds its delegate weakly: kept here */
    private val pipWatch = PipWatch(pipChanged)

    init {
        backgroundColor = UIColor.blackColor
        userInteractionEnabled = false
        picture.videoGravity = AVLayerVideoGravityResizeAspect
        layer.addSublayer(picture)
        pip?.canStartPictureInPictureAutomaticallyFromInline = true
        pip?.delegate = pipWatch
        // iOS pauses a player whose picture is on a layer once the app is in the background (the screen locked):
        // the sound stopped with it (#639). The picture lets go of the player there, unless it is in its
        // picture-in-picture window, and takes it again on coming back (Apple's QA1668)
        val center = platform.Foundation.NSNotificationCenter.defaultCenter
        center.addObserverForName(platform.UIKit.UIApplicationDidEnterBackgroundNotification, null, platform.Foundation.NSOperationQueue.mainQueue) { _ ->
            val rate = player.rate
            if (pip?.isPictureInPictureActive() != true && keepPlaying()) {
                picture.player = null
                if (rate != 0f) player.playImmediatelyAtRate(rate)
            }
        }
        center.addObserverForName(platform.UIKit.UIApplicationWillEnterForegroundNotification, null, platform.Foundation.NSOperationQueue.mainQueue) { _ ->
            if (picture.player == null) picture.player = player
        }
    }

    fun fill(on: Boolean) { picture.videoGravity = if (on) AVLayerVideoGravityResizeAspectFill else AVLayerVideoGravityResizeAspect }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (CGRectEqualToRect(picture.frame, bounds)) return
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        picture.frame = bounds
        CATransaction.commit()
    }
}

private class PipWatch(val changed: (Boolean) -> Unit) : platform.darwin.NSObject(), platform.AVKit.AVPictureInPictureControllerDelegateProtocol {
    override fun pictureInPictureControllerDidStartPictureInPicture(pictureInPictureController: AVPictureInPictureController) = changed(true)
    override fun pictureInPictureControllerDidStopPictureInPicture(pictureInPictureController: AVPictureInPictureController) = changed(false)
}

private class Cue(val start: Long, val end: Long, val text: String)

/** cues of a cleaned WebVTT (Vtt.clean: no tags, no overlaps) */
private fun parseVtt(src: String): List<Cue> {
    val out = ArrayList<Cue>()
    val rows = src.replace("\r\n", "\n").split('\n')
    var i = 0
    fun ms(t: String): Long {
        val p = t.trim().split(':')
        val (h, m, s) = if (p.size == 3) Triple(p[0].toLong(), p[1].toLong(), p[2]) else Triple(0L, p[0].toLong(), p[1])
        return (h * 3600 + m * 60) * 1000 + (s.toDouble() * 1000).toLong()
    }
    while (i < rows.size) {
        val row = rows[i]
        if ("-->" !in row) { i++; continue }
        val a = row.substringBefore("-->")
        val b = row.substringAfter("-->").trim().substringBefore(' ')
        i++
        val text = StringBuilder()
        while (i < rows.size && rows[i].isNotBlank()) { if (text.isNotEmpty()) text.append('\n'); text.append(rows[i].trim()); i++ }
        runCatching { out += Cue(ms(a), ms(b), text.toString()) }
    }
    return out
}
