package app.tubehaus.android

import app.tubehaus.engine.Diag
import app.tubehaus.ui.Quiet
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.net.Uri
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Dash
import app.tubehaus.engine.Format
import app.tubehaus.engine.Net
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.PlayOptions
import app.tubehaus.ui.PlayerState
import app.tubehaus.ui.VideoPlayer
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * ExoPlayer playing YouTube's adaptive streams through a DASH manifest built on the device
 * (see [Dash]), so quality follows the connection and can be pinned from the app.
 * One player for the whole app; [PlaybackService] puts it in a media session for the
 * notification, the lock screen and background play.
 */
@OptIn(UnstableApi::class)
class AndroidPlayer(private val ctx: Context) : VideoPlayer {
    companion object {
        /** Settings → Read further ahead, set before the player is first made */
        @Volatile var longBuffer = false
    }

    override fun setReadAhead(long: Boolean) { longBuffer = long }
    override fun setQuic(on: Boolean) { QuickNet.on = on; QuickNet.warm(ctx) }

    private val st = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = st
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + Quiet)

    /** a TV (the same test as TubeApp's): only there is the video fitted to the set, see [decodes] and the read-ahead below */
    private val tv: Boolean by lazy {
        (ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    /** Amazon's Fire TV sticks, boxes and sets, see [View] */
    private val fireTv: Boolean by lazy { tv && android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true) }

    private val dataSource = DefaultDataSource.Factory(ctx, QuickNet.factory(ctx, OkHttpDataSource.Factory(Net.client)))

    /**
     * The memory this app may use. The read-ahead lives there: ExoPlayer's usual ~130 MB of video is more than a
     * small TV (Chromecast with Google TV HD, Fire TV sticks: a 192-256 MB limit) has room for next to the app, and
     * it crashed after a few minutes of video (#99). So at most a third of it, and such a device counts as [weak].
     */
    private val heap = Runtime.getRuntime().maxMemory()
    private val weak: Boolean by lazy {
        heap <= 300L * 1024 * 1024 ||
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
    }

    /** a TV stick with up to 2.5 GB (Fire TV Stick 4K Max, Chromecast HD): VP9 and AV1 above 1080p crawl there
     *  while H.264 plays smoothly (#142), so Automatic picks H.264; a higher quality is still one tap away */
    private val smallTv: Boolean by lazy {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        tv && runCatching { android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem }.getOrDefault(0L) in 1L..(2560L * 1024 * 1024)
    }

    /** loudness matching, the equalizer and effects (SoundProcessor), between the decoder and the speaker */
    // one per audio sink: a processor belongs to one chain only
    private val sounds = java.util.concurrent.CopyOnWriteArrayList<SoundProcessor>()
    @Volatile private var soundFx = app.tubehaus.ui.SoundFx()
    override val canSound get() = true
    override fun setSound(fx: app.tubehaus.ui.SoundFx) { heard = fx; soundFx = boosted(fx); for (p in sounds) p.fx = soundFx }
    /** the sound settings as asked, before the Volume boost is added */
    @Volatile private var heard = app.tubehaus.ui.SoundFx()
    /** the Volume boost button: decibels added to the sound's gain (SoundProcessor clips what goes over) */
    @Volatile private var boostDb = 0f
    private fun boosted(fx: app.tubehaus.ui.SoundFx) = if (boostDb == 0f) fx else fx.copy(gainDb = fx.gainDb + boostDb)

    // Skip silence (#491): ExoPlayer's own, in the audio sink after SoundProcessor (setAudioProcessors keeps it)
    override val canSkipSilence get() = true
    override fun setSkipSilence(on: Boolean) { exo.skipSilenceEnabled = on }

    // the extra buttons on the video (PlayerExtras.kt): Screenshot (Android 10+, saved with MediaStore) and Volume boost
    override val canScreenshot get() = !tv && Build.VERSION.SDK_INT >= 29
    override val canBoost get() = !tv
    override fun setBoost(x: Float) {
        boostDb = if (x <= 1f) 0f else (20 * kotlin.math.log10(x.toDouble())).toFloat()
        setSound(heard)
    }

    /** the frame showing now, copied off the video surface at the video's own size (as many pixels as it shows) */
    override suspend fun screenshot(path: String): Boolean {
        val surface = view?.videoSurfaceView ?: return false
        val vs = exo.videoSize
        val w = if (vs.width > 0) vs.width else surface.width
        val h = if (vs.height > 0) vs.height else surface.height
        if (w <= 0 || h <= 0) return false
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val ok = runCatching {
            when (surface) {
                is SurfaceView -> surface.holder.surface.isValid && suspendCancellableCoroutine { c ->
                    PixelCopy.request(surface, bmp, { r -> c.resume(r == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
                }
                is TextureView -> surface.getBitmap(bmp) != null
                else -> false
            }
        }.getOrDefault(false)
        if (!ok) return false
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { java.io.File(path).apply { parentFile?.mkdirs() }.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }.getOrDefault(false)
        }
    }

    val exo: ExoPlayer = ExoPlayer.Builder(ctx, object : androidx.media3.exoplayer.DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): androidx.media3.exoplayer.audio.AudioSink =
            androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(SoundProcessor().also { it.fx = soundFx; sounds += it }))
                .build()
    })
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        // read far ahead (up to 5 minutes, within ExoPlayer's memory budget) so a slow patch of network doesn't stop the video;
        // Settings → Read further ahead: up to 20 minutes, with up to 400 MB for it (150 MB on a TV: many have little memory)
        .setLoadControl(
            DefaultLoadControl.Builder()
                // starts as soon as the first piece arrives (a quarter second), not after 1.5 s of it
                .setBufferDurationsMs(60_000, if (longBuffer) 1_200_000 else 300_000, 250, 3_000)
                .setBackBuffer(if (weak) 5_000 else 30_000, true)
                .apply {
                    val third = (heap / 3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    if (longBuffer) setTargetBufferBytes(minOf((if (tv) 150 else 400) * 1024 * 1024, third)).setPrioritizeTimeOverSizeThresholds(true)
                    else if (weak) setTargetBufferBytes(third)
                }
                .build(),
        )
        .build()

    private var audioContentType = C.AUDIO_CONTENT_TYPE_MOVIE
    private var stream: Stream? = null
    /** a SABR video's conversation (see SabrPlay): one picture format and one sound, the menu's choices reload it */
    private var sabr: SabrPlay? = null
    /** the quality picked for SABR videos in the menu (0: automatic) and the sound's language (null: the original) */
    private var sabrHeight = 0
    private var sabrLang: String? = null
    private var opts = PlayOptions()
    private var caption: Caption? = null
    private var translateTo: String? = null
    /** the subtitle track inside the media item (shown or not): toggling it never reloads the video */
    private var loadedCaption: Caption? = null
    private var loadedTranslate: String? = null
    /** a car is connected (Android Auto): no picture is loaded while the app isn't on the phone's screen */
    private var car = false
    /** the app is on the phone's screen (or in picture-in-picture): the picture is wanted, car or not (#129) */
    private var onScreen = true
    /** behind other apps or with the screen off no picture is loaded or decoded: decoding one nobody sees took
     *  the CPU the sound needed, and Bluetooth sound stuttered in the background (discussion #98) */
    private val noPicture get() = !onScreen
    /** the view on screen, for [frame] */
    private var view: PlayerView? = null
    private var zoomed = false
    private val views = mutableSetOf<PlayerView>()
    private var stretched = false
    private fun mode() = when { stretched -> AspectRatioFrameLayout.RESIZE_MODE_FILL; zoomed -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
    override fun setZoom(on: Boolean) {
        zoomed = on
        // every view showing it: the page's and the full-screen one are both alive while full screen
        for (v in views) v.resizeMode = mode()
    }
    override fun setStretch(on: Boolean) {
        stretched = on
        for (v in views) v.resizeMode = mode()
    }
    /** a shape forced on the picture (16:9, 4:3); 0: the video's own */
    private var forcedAspect = 0f
    override fun setAspect(ratio: Float) {
        forcedAspect = ratio
        for (v in views) shape(v)
    }
    /** the PlayerView sets its frame to the video's shape on every size change: ours goes on top, after it */
    private fun shape(v: PlayerView) {
        val frame = v.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val own = exo.videoSize.let { if (it.width > 0 && it.height > 0) it.width * it.pixelWidthHeightRatio / it.height else 0f }
        frame.setAspectRatio(if (forcedAspect > 0f) forcedAspect else own)
    }
    /** the captions, drawn by a view of ours over the video in place of the PlayerView's own (see [youTubeLook]) */
    private var captions: SubtitleView? = null

    /** codec families this phone decodes in hardware, best first */
    private val codecs: List<String> by lazy {
        val hw = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && isHardware(it) }
            .flatMap { it.supportedTypes.toList() }.map { it.lowercase() }.toSet()
        buildList {
            // a weak device decodes AV1 and VP9 in hardware on paper, yet stutters on them (#99): H.264 first there
            if (weak || smallTv) add("h264")
            if ("video/av01" in hw) add("av1")
            if ("video/x-vnd.on2.vp9" in hw) add("vp9")
            add("h264")
            add("vp9"); add("av1")
        }.distinct()
    }

    private val decoders by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder } }

    /**
     * The codecs for this video, the one whose pictures reach highest in hardware first (#712): some phones' VP9
     * decoder stops at 480p for 60 fps video, where their H.264 one goes on to 1080p. A tie keeps [codecs]' order.
     */
    private fun codecsFor(video: List<Format>): List<String> = codecs.sortedByDescending { c ->
        video.filter { it.codecFamily == c && smooth(it) }.maxOfOrNull { minOf(it.width, it.height) } ?: 0
    }

    /** a hardware decoder says it keeps up with this size at this frame rate: what ExoPlayer itself asks */
    private fun smooth(f: Format): Boolean {
        val type = when (f.codecFamily) { "av1" -> "video/av01"; "vp9" -> "video/x-vnd.on2.vp9"; "h264" -> "video/avc"; else -> return false }
        if (f.width <= 0 || f.height <= 0) return false
        val fps = if (f.fps > 0) f.fps else 30
        return decoders.any { c ->
            isHardware(c) && c.supportedTypes.any { it.equals(type, ignoreCase = true) } && runCatching {
                val v = c.getCapabilitiesForType(type).videoCapabilities ?: return@runCatching false
                val points = if (Build.VERSION.SDK_INT >= 29) v.supportedPerformancePoints else null
                if (Build.VERSION.SDK_INT >= 29 && !points.isNullOrEmpty()) {
                    val want = MediaCodecInfo.VideoCapabilities.PerformancePoint(f.width, f.height, fps)
                    points.any { it.covers(want) }
                } else v.areSizeAndRateSupported(f.width, f.height, fps.toDouble())
            }.getOrDefault(false)
        }
    }

    /** the screen in pixels (a TV's panel, not its smaller menu resolution) */
    private val screen by lazy { Util.getCurrentDisplayModeSize(ctx) }

    /**
     * For a TV: whether the screen shows more than the size below and a hardware decoder takes this size at this
     * frame rate. Some TVs freeze outright on 8K (or 8K at 60) rather than fail, and software decoding 4K stutters on them.
     */
    private fun decodes(f: Format): Boolean {
        val type = when (f.codecFamily) { "av1" -> "video/av01"; "vp9" -> "video/x-vnd.on2.vp9"; "h264" -> "video/avc"; else -> return true }
        if (f.width <= 0 || f.height <= 0) return true
        // the short sides: a 4096x2160 film still counts as 4K, a vertical video by its width
        if (screen.x > 0 && screen.y > 0 && minOf(f.width, f.height) > minOf(screen.x, screen.y)) return false
        return decoders.any { c ->
            isHardware(c) && type in c.supportedTypes.map { it.lowercase() } &&
                runCatching {
                    val v = c.getCapabilitiesForType(type).videoCapabilities ?: return@runCatching true
                    if (f.fps > 0) v.areSizeAndRateSupported(f.width, f.height, f.fps.toDouble()) else v.isSizeSupported(f.width, f.height)
                }.getOrDefault(true)
        }
    }

    /** isHardwareAccelerated is Android 10+; before that, the software decoders are the ones named OMX.google.* / c2.android.* */
    private fun isHardware(c: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) c.isHardwareAccelerated
        else c.name.lowercase().let { !it.startsWith("omx.google.") && !it.startsWith("c2.android.") && !it.contains(".sw.") }

    private var refreshedId: String? = null
    private var refreshedAt = 0L

    // The connection dropped or changed (Wi-Fi to mobile data, another Wi-Fi, a tunnel): keep trying until the
    // video plays again, as long as it is still the one open. A new network means a new address, and YouTube's
    // links are tied to the address they were made for, so then fresh links, from where it stopped.
    private var recovering: kotlinx.coroutines.Job? = null
    private var recoverId: String? = null
    private var lastPos = 0L
    private val netChanged = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var netSeen: Network? = null

    private fun recover(s: Stream, fresh: Boolean) {
        if (recovering?.isActive == true && recoverId == s.id) return
        recoverId = s.id
        val play = exo.playWhenReady
        val pos = exo.currentPosition.takeIf { it > 0 } ?: lastPos
        recovering = scope.launch {
            var n = 0
            var needFresh = fresh
            while (stream?.id == s.id && exo.playerError != null) {
                sync()
                if (n > 0) {
                    // longer waits, at most 30 s; a network coming back cuts the wait short
                    kotlinx.coroutines.withTimeoutOrNull(minOf(30_000L, 1_000L shl n.coerceAtMost(5))) { netChanged.receive(); needFresh = true }
                }
                n++
                if (stream?.id != s.id || exo.playerError == null) break
                if (needFresh || n % 3 == 0 || sabr != null) {
                    val got = if (sabr != null && !needFresh && n % 3 != 0) s else runCatching { YouTube.stream(s.id) }.getOrNull()
                    if (got != null && stream?.id == s.id) {
                        refreshedId = s.id; refreshedAt = android.os.SystemClock.elapsedRealtime()
                        load(got, opts.copy(startMs = pos))
                        exo.playWhenReady = play
                        needFresh = false
                        // the answer of this try before the next one
                        kotlinx.coroutines.withTimeoutOrNull(20_000L) { while (exo.playerError == null && !exo.isPlaying) delay(300) }
                        if (exo.playerError == null) break
                    }
                } else {
                    exo.prepare(); exo.playWhenReady = play
                    kotlinx.coroutines.withTimeoutOrNull(15_000L) { while (exo.playerError == null && !exo.isPlaying) delay(300) }
                    if (exo.playerError == null) break
                }
            }
            recovering = null
            sync()
        }
    }

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
            if (netSeen == network) return
            val had = netSeen
            netSeen = network
            if (had == null) return
            // another network: the old pooled connections lead nowhere now
            runCatching { Net.client.connectionPool.evictAll() }
            netChanged.trySend(Unit)
            scope.launch {
                val s = stream ?: return@launch
                if (exo.playerError != null) recover(s, true)
            }
        }
    }

    init {
        runCatching {
            (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).registerDefaultNetworkCallback(netCallback)
        }
        exo.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { if (exo.isPlaying) lastPos = exo.currentPosition; sync() }
            override fun onCues(cueGroup: CueGroup) { captions?.setCues(placed(cueGroup.cues)) }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) { pinPicked(); hdrWindow() }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (forcedAspect > 0f) for (v in views) v.post { shape(v) }
                hdrWindow()
            }
            override fun onPlayerError(error: PlaybackException) {
                Diag.note("player ${stream?.id}", "${error.errorCodeName}: ${error.cause?.message ?: error.message}")
                // the decoder refused a forced quality after all (#712)
                if (forced != 0 && error.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
                    stepDown(); exo.prepare(); return
                }
                st.update { it.copy(error = error.message ?: error.errorCodeName) }
                // stream URLs expire after a few hours: fetch fresh ones and carry on
                val s = stream ?: return
                // refused past the start (YouTube cuts token-free streams off): the fresh links below come the SABR way
                (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.let { e ->
                    if (e.responseCode == 403) YouTube.streamCut(e.dataSpec.uri.toString(), e.dataSpec.position)
                }
                // a live stream fallen out of its window: back to the live edge
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    exo.seekToDefaultPosition(); exo.prepare(); return
                }
                // the connection dropped or changed (Wi-Fi to mobile data, a tunnel, a lift): keep trying until it
                // plays again (see recover)
                val net = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                // anything else (refused links, a broken file, a fetch that gave up): fresh links, and again with
                // longer waits (at most 30 s) until it plays, as long as the video is still the one open
                recover(s, !net)
            }
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            // YouTube often turns down its machine translations (HTTP 429): then the track as it is
            override fun onLoadError(t: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, error: IOException, wasCanceled: Boolean) {
                // side-loaded subtitles load as a plain file (track type unknown): tell them by the address
                val c = loadedCaption ?: return
                if (loadedTranslate == null || info.dataSpec.uri.toString() != YouTube.captionUrl(c, loadedTranslate)) return
                caption?.let { setCaptions(it, null) }
            }
        })
        scope.launch {
            while (true) {
                if (exo.isPlaying || exo.isLoading) sync()
                sabr?.playhead(exo.currentPosition)
                watchForced()
                delay(500)
            }
        }
    }

    private fun sync() {
        val heights = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).height } }.filter { it > 0 }.distinct().sorted()
        val pinned = exo.trackSelectionParameters.minVideoHeight.takeIf { it > 0 && it != Int.MAX_VALUE } ?: 0
        // one adaptation set per container and language (see Dash): one entry per language
        val audio = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
        val languages = audio.mapNotNull { g -> g.getTrackFormat(0).let { f -> f.language?.let { l -> l to (f.label ?: l) } } }.distinctBy { it.first }
        val playingLang = audio.firstOrNull { it.isSelected }?.getTrackFormat(0)?.language
        val sp = sabr
        val ss = stream
        st.update {
            it.copy(
                videoId = stream?.id,
                playing = exo.isPlaying,
                buffering = exo.playbackState == Player.STATE_BUFFERING || recovering?.isActive == true,
                positionMs = exo.currentPosition.coerceAtLeast(0),
                durationMs = exo.duration.takeIf { d -> d != C.TIME_UNSET } ?: 0,
                bufferedMs = exo.bufferedPosition.coerceAtLeast(0),
                ended = exo.playbackState == Player.STATE_ENDED,
                heights = if (sp != null && ss != null) sabrPictures(ss).map { f -> f.height }.filter { h -> h > 0 }.distinct().sorted() else heights,
                height = if (sp != null) sabrHeight else pinned,
                // the manifest names each representation by its itag (an audio one "itag-track")
                videoItag = if (sp != null) sp.video?.itag ?: 0 else exo.videoFormat?.id?.toIntOrNull() ?: 0,
                audioItag = if (sp != null) sp.audio.itag else exo.audioFormat?.id?.substringBefore('-')?.toIntOrNull() ?: 0,
                speed = exo.playbackParameters.speed,
                captions = caption,
                captionsTranslated = translateTo.takeIf { caption != null },
                audioTracks = if (sp != null && ss != null) ss.audio.mapNotNull { f -> f.audioLang?.let { l -> l to (f.audioTrackName ?: l) } }.distinctBy { p -> p.first } else languages,
                audioTrack = if (sp != null) sp.audio.audioLang else playingLang,
                error = if (exo.playerError == null || recovering?.isActive == true) null else it.error,
            )
        }
    }

    override fun preload(s: Stream, o: PlayOptions, seconds: Int) {
        val f = startFormats(s, o).ifEmpty { return }
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) { app.tubehaus.engine.Ahead.fetch(f, seconds) }
    }

    private fun startFormats(s: Stream, o: PlayOptions): List<app.tubehaus.engine.Format> {
        if (s.live || s.video.isEmpty()) return emptyList()
        val audio = Dash.audioFor(s.audio, o.audioQuality).ifEmpty { s.audio }.filter { it.audioDefault }.ifEmpty { s.audio }.maxByOrNull { it.bitrate }
        val order = if (o.codec.isNotEmpty()) listOf(o.codec) + codecs else if (tv || weak) codecs else codecsFor(s.video)
        val family = order.firstOrNull { c -> s.video.any { it.codecFamily == c && it.indexRange != null } }
        val cap = minOf(o.maxHeight, maxOf(720, minOf(screen.x, screen.y)))
        // the player's first pick isn't known ahead (it goes by the connection): the two it is most likely to start on
        val pics = s.video.filter { it.codecFamily == family && it.indexRange != null && it.height <= cap }
            .sortedByDescending { it.height }.take(2)
        return listOfNotNull(audio) + pics
    }

    override fun load(s: Stream, o: PlayOptions) {
        // the same video again (fresh stream URLs) keeps the language you picked
        val audioLang = exo.trackSelectionParameters.preferredAudioLanguages.firstOrNull()?.takeIf { stream?.id == s.id }
        // and the quality picked in the player: fresh links after a refusal (or a lost network) went back to Auto,
        // which then dropped a picked 4K to 1080p (Discord "Lower Video Resolution")
        val keepHeight = exo.trackSelectionParameters.minVideoHeight.takeIf { stream?.id == s.id && it > 0 && it != Int.MAX_VALUE } ?: 0
        if (stream?.id != s.id) { sabrHeight = 0; sabrLang = null }
        stream = s
        opts = o
        caption = o.captions
        translateTo = if (o.captions != null && o.captionLang != null && o.captions.lang.substringBefore('-') != o.captionLang) o.captionLang else null
        loadedCaption = caption ?: o.standbyCaption
        loadedTranslate = if (caption != null) translateTo else o.standbyTranslate
        st.value = PlayerState(videoId = s.id, buffering = true, speed = o.speed, captions = caption, captionsTranslated = translateTo)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .let {
                if (keepHeight > 0) it.setMinVideoSize(0, keepHeight).setMaxVideoSize(Int.MAX_VALUE, keepHeight).clearViewportSizeConstraints()
                else it.setMinVideoSize(0, 0).setMaxVideoSize(Int.MAX_VALUE, o.maxHeight).viewport(o.maxHeight)
            }
            // Auto starts on the best this screen can show, not low and climbing with the connection (#644, #646)
            .setForceHighestSupportedBitrate(true)
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .also { forced = 0 }
            .setPreferredAudioLanguage(audioLang)      // null: the original track (the manifest's "main" one)
            .setPreferredTextLanguage(caption?.lang)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, caption == null)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, noPicture || o.audioOnly)
            .build()
        setSource(s, o.startMs)
        exo.repeatMode = if (o.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        exo.playbackParameters = PlaybackParameters(o.speed, pitchFactor)
        val wantContentType = if (o.music) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE
        if (audioContentType != wantContentType) {
            audioContentType = wantContentType
            exo.setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(wantContentType).build(),
                true,
            )
        }
        exo.prepare()
        exo.playWhenReady = o.autoplay
    }

    /** the video into the player at [pos]: a SABR one as its own conversation, anything else as a media item */
    private fun setSource(s: Stream, pos: Long) {
        sabr?.close(); sabr = null
        val host = app.tubehaus.engine.Sabr.host as? WebSabr
        val a = if (host != null && !s.live && s.video.isNotEmpty()) sabrAudio(s) else null
        if (host == null || a == null) { exo.setMediaItem(item(s), pos); return }
        val v = if (opts.audioOnly) null else sabrVideo(s)
        val p = SabrPlay(host, s.id, a, v, sabrIndex(a) ?: return, v?.let { sabrIndex(it) } ?: -1, s.lengthSec * 1000L, pos)
        sabr = p
        if (v != null && noPicture) p.audioOnly(true)
        val main = p.source(item(s))
        val subs = subtitleSource()
        exo.setMediaSource(if (subs == null) main else androidx.media3.exoplayer.source.MergingMediaSource(main, subs), pos)
    }

    /** a format served by Sabr: its place in the video's adaptiveFormats */
    private fun sabrIndex(f: Format) = if ("/sabr?v=" in f.url) f.url.substringAfter("&i=").substringBefore('&').toIntOrNull() else null

    private fun sabrAudio(s: Stream): Format? {
        val all = s.audio.filter { sabrIndex(it) != null }
        if (all.isEmpty() || s.video.none { sabrIndex(it) != null }) return null
        val list = Dash.audioFor(all, opts.audioQuality).ifEmpty { all }
        return (sabrLang?.let { l -> list.filter { it.audioLang == l } }?.takeIf { it.isNotEmpty() }
            ?: list.filter { it.audioDefault }.ifEmpty { list }).maxByOrNull { it.bitrate }
    }

    /** the picture formats of one codec family, as the DASH way picks it (Settings' codec, then what plays best here) */
    private fun sabrPictures(s: Stream): List<Format> {
        val mine = s.video.filter { sabrIndex(it) != null }
        val all = if (tv) mine.filter { decodes(it) }.ifEmpty { mine.sortedBy { it.height }.take(1) } else mine
        val order = if (opts.codec.isNotEmpty()) listOf(opts.codec) + codecs else if (tv || weak) codecs else codecsFor(mine)
        val best = if (!tv || opts.codec.isNotEmpty() || weak || smallTv) order
            else codecs.sortedByDescending { c -> all.filter { it.codecFamily == c }.maxOfOrNull { it.height } ?: 0 }
        val family = best.firstOrNull { c -> all.any { it.codecFamily == c } } ?: return all
        return all.filter { it.codecFamily == family }
    }

    private fun sabrVideo(s: Stream): Format? {
        val usable = sabrPictures(s)
        // automatic: the most the settings allow, but not past this screen (no other quality to change to on the way)
        val auto = if (tv || chosen(opts.maxHeight)) opts.maxHeight else minOf(opts.maxHeight, maxOf(720, minOf(screen.x, screen.y)))
        val limit = if (sabrHeight > 0) sabrHeight else auto
        return usable.filter { it.height <= limit }.maxWithOrNull(compareBy<Format>({ it.height }, { it.fps }, { it.bitrate }))
            ?: usable.minByOrNull { it.height }
    }

    /** the caption track beside a SABR video, parsed as it loads (as the media item's side-loaded one is) */
    private fun subtitleSource(): androidx.media3.exoplayer.source.MediaSource? {
        val c = loadedCaption ?: return null
        val f = androidx.media3.common.Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).setLanguage(c.lang).setLabel(c.name)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val parsers = androidx.media3.extractor.text.DefaultSubtitleParserFactory()
        return androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(dataSource, androidx.media3.extractor.ExtractorsFactory {
            arrayOf(androidx.media3.extractor.text.SubtitleExtractor(parsers.create(f), f))
        }).createMediaSource(MediaItem.fromUri(YouTube.captionUrl(c, loadedTranslate)))
    }

    /** a SABR video again where it is: another quality or language */
    private fun sabrReload() {
        val s = stream ?: return
        val pos = exo.currentPosition
        val play = exo.playWhenReady
        setSource(s, pos)
        exo.prepare()
        exo.playWhenReady = play
        sync()
    }

    override fun setTitle(title: String) {
        if (title.isEmpty() || title == opts.title) return
        opts = opts.copy(title = title)
        // a SABR video plays from a source of its own, which would start over for a new item: it keeps its title
        if (sabr != null) return
        val cur = exo.currentMediaItem ?: return
        if (cur.mediaId != stream?.id) return
        // the library's sources take an item with only new metadata as it plays (media3 1.2+)
        exo.replaceMediaItem(exo.currentMediaItemIndex, cur.buildUpon().setMediaMetadata(cur.mediaMetadata.buildUpon().setTitle(title).build()).build())
    }

    private fun item(s: Stream): MediaItem {
        val artUri = ArtProvider.uriFor(ctx, s.id, opts.artwork)
            ?: opts.artwork.takeIf { it.isNotEmpty() }?.let(Uri::parse)
        val meta = MediaMetadata.Builder()
            .setTitle(opts.title.ifEmpty { s.title })
            .setArtist(opts.artist.ifEmpty { s.author })
            .apply { if (opts.album.isNotEmpty()) setAlbumTitle(opts.album) }
            .setArtworkUri(artUri)
            .setMediaType(if (opts.music) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_VIDEO)
            .build()
        val b = MediaItem.Builder().setMediaId(s.id).setMediaMetadata(meta)
        if (s.live || s.video.isEmpty()) {
            // a downloaded video: one file, opened as it is
            // (or one the connected server keeps, #126)
            if (s.hls?.startsWith("file:") == true || app.tubehaus.engine.ServerVideo.isKept(s.hls)) b.setUri(s.hls)
            else b.setUri(s.hls).setMimeType(MimeTypes.APPLICATION_M3U8)
            // close to the edge, as far behind it as the stream's segments allow (1 s in an ultra-low-latency one, 2 s in a
            // low one, 5 s otherwise), and a little faster or slower to stay there
            if (s.live) {
                val (target, min) = when (s.latency) { "ULTRA_LOW" -> 3_000L to 2_000L; "LOW" -> 5_000L to 3_000L; else -> 8_000L to 5_000L }
                b.setLiveConfiguration(MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(target).setMinOffsetMs(min).setMinPlaybackSpeed(0.97f).setMaxPlaybackSpeed(1.03f).build())
            }
        } else {
            // the codec chosen in Settings first, then the best this phone decodes
            val order = if (opts.codec.isNotEmpty()) listOf(opts.codec) + codecs else if (tv || weak) codecs else codecsFor(s.video.filter { it.indexRange != null })
            val s = s.copy(audio = Dash.audioFor(s.audio, opts.audioQuality).ifEmpty { s.audio })
            val mpd = if (!tv) Dash.manifest(s, order) else {
                // on a TV the codec that reaches the highest quality there first (say VP9 at 4K over AV1 that stops at 1080p)
                val best = if (opts.codec.isNotEmpty() || weak || smallTv) order else codecs.sortedByDescending { c -> s.video.filter { it.codecFamily == c && it.indexRange != null && decodes(it) }.maxOfOrNull { it.height } ?: 0 }
                Dash.manifest(s, best, plays = ::decodes)
            }
            b.setUri("data:application/dash+xml;base64," + Base64.encodeToString(mpd.toByteArray(), Base64.NO_WRAP))
                .setMimeType(MimeTypes.APPLICATION_MPD)
        }
        loadedCaption?.let { c ->
            b.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(YouTube.captionUrl(c, loadedTranslate)))
                        .setMimeType(MimeTypes.TEXT_VTT).setLanguage(c.lang).setLabel(c.name)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build(),
                ),
            )
        }
        return b.build()
    }

    override fun play() { if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0); exo.play() }
    override fun pause() = exo.pause()
    override fun seekTo(ms: Long) { exo.seekTo(ms); sabr?.playhead(ms) }

    override fun setSpeed(x: Float) {
        exo.playbackParameters = PlaybackParameters(x, pitchFactor); sync()
    }

    private var pitchFactor = 1f
    override val canPitch get() = true
    override fun setPitch(semitones: Float) {
        pitchFactor = Math.pow(2.0, semitones / 12.0).toFloat()
        exo.playbackParameters = PlaybackParameters(exo.playbackParameters.speed, pitchFactor)
    }

    override fun plays(f: Format): Boolean = !tv || decodes(f)

    /** an HDR picture playing: the window asks for the screen's HDR brightness (Android 14+), which a phone otherwise
     *  holds back with the rest of the page (Discord: HDR videos looked no different); back to normal after */
    private var hdrOn = false
    private fun hdrWindow() {
        if (android.os.Build.VERSION.SDK_INT < 34) return
        val t = exo.videoFormat?.colorInfo?.colorTransfer
        val want = t == C.COLOR_TRANSFER_ST2084 || t == C.COLOR_TRANSFER_HLG
        if (want == hdrOn) return
        hdrOn = want
        val w = (views.firstOrNull()?.context as? android.app.Activity ?: ctx as? android.app.Activity)?.window ?: return
        runCatching { w.colorMode = if (want) android.content.pm.ActivityInfo.COLOR_MODE_HDR else android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT }
    }

    /** a quality picked in Settings (not Auto): kept even above this screen's size, as YouTube's own app lets it be
     *  (Discord: sharper there on a 1080p phone set to 1440p) */
    private fun chosen(maxHeight: Int) = maxHeight in 1..100_000

    private fun TrackSelectionParameters.Builder.viewport(maxHeight: Int): TrackSelectionParameters.Builder =
        if (chosen(maxHeight)) clearViewportSizeConstraints() else setViewportSizeToPhysicalDisplaySize(ctx, true)

    /** the height playing against what the decoder declares (0: none), watched by [watchForced] */
    private var forced = 0
    private var forcedTicks = 0
    private var forcedBad = 0
    private var forcedShown = -1
    private var forcedDropped = 0

    /**
     * A quality picked by hand is played even when the decoder says it can't (#712: some phones play VP9 60 fps
     * that they declare they don't). A track override isn't checked against what the phone declares; if it then
     * doesn't play well, [stepDown] takes the next one.
     */
    private fun pinPicked() {
        val h = exo.trackSelectionParameters.minVideoHeight
        if (h <= 0 || h == Int.MAX_VALUE) return
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            val at = (0 until g.length).filter { g.getTrackFormat(it).height == h }
            if (at.isEmpty()) continue
            forced = if (at.none { g.isTrackSupported(it) }) h else 0
            val pick = androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, at)
            if (exo.trackSelectionParameters.overrides[g.mediaTrackGroup] != pick) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setOverrideForType(pick).build()
            }
            return
        }
    }

    /** every half second: two 5 s stretches in a row with over a fifth of a forced quality's frames dropped, or
     *  none shown, and the next one down is taken */
    private fun watchForced() {
        val counters = exo.videoDecoderCounters
        if (forced == 0 || counters == null || !exo.isPlaying || !onScreen || noPicture || exo.videoFormat?.height != forced ||
            C.TRACK_TYPE_VIDEO in exo.trackSelectionParameters.disabledTrackTypes) {
            forcedTicks = 0; forcedBad = 0; forcedShown = -1
            return
        }
        if (forcedShown >= 0 && ++forcedTicks < 10) return
        counters.ensureUpdated()
        if (forcedShown >= 0) {
            val shown = counters.renderedOutputBufferCount - forcedShown
            val dropped = counters.droppedBufferCount - forcedDropped
            forcedBad = if (shown == 0 || dropped > (shown + dropped) / 5) forcedBad + 1 else 0
        }
        forcedTicks = 0
        forcedShown = counters.renderedOutputBufferCount
        forcedDropped = counters.droppedBufferCount
        if (forcedBad >= 2) stepDown()
    }

    private fun stepDown() {
        val lower = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).height } }.filter { it < forced }.maxOrNull() ?: 0
        val to = if (lower > 0) "${lower}p" else "Auto"
        android.widget.Toast.makeText(ctx, "This phone can't play ${forced}p well: switched to $to", android.widget.Toast.LENGTH_LONG).show()
        forced = 0; forcedTicks = 0; forcedBad = 0; forcedShown = -1
        setHeight(lower)
    }

    override fun setHeight(h: Int) {
        if (sabr != null) { if (h != sabrHeight) { sabrHeight = h; sabrReload() }; return }
        val p: TrackSelectionParameters.Builder = exo.trackSelectionParameters.buildUpon()
        p.setForceHighestSupportedBitrate(true)
        if (h <= 0) p.setMinVideoSize(0, 0).setMaxVideoSize(Int.MAX_VALUE, opts.maxHeight).viewport(opts.maxHeight)
        else p.setMinVideoSize(0, h).setMaxVideoSize(Int.MAX_VALUE, h).clearViewportSizeConstraints()
        exo.trackSelectionParameters = p.clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
        forced = 0
        pinPicked()
        sync()
    }

    override fun setDuck(on: Boolean) { val v = if (on) 0.25f else 1f; if (exo.volume != v) exo.volume = v }

    override fun setCaptions(c: Caption?, translateTo: String?) {
        val s = stream ?: return
        caption = c
        this.translateTo = translateTo
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage(c?.lang ?: loadedCaption?.lang).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, c == null).build()
        // off, or back on with the track that is already loaded: just show or hide it
        if (c == null || (c == loadedCaption && translateTo == loadedTranslate)) { sync(); return }
        // another track: side-loaded subtitles are part of the media item, so rebuild it where we are
        loadedCaption = c
        loadedTranslate = translateTo
        val pos = exo.currentPosition
        val playing = exo.playWhenReady
        setSource(s, pos)
        exo.prepare()
        exo.playWhenReady = playing
        sync()
    }

    /**
     * Android Auto: only the sound is loaded while a car is connected, as nothing shows the picture there; but while
     * the app is open on the phone (a passenger, or parked) the video plays as usual (#129)
     */
    fun audioOnly(on: Boolean) {
        car = on
        pictureTracks()
    }

    /** the app came onto the phone's screen or left it */
    fun onScreen(shown: Boolean) {
        if (onScreen == shown) return
        onScreen = shown
        pictureTracks()
    }

    private fun pictureTracks() {
        val off = noPicture || opts.audioOnly
        if (exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) == off) return
        sabr?.audioOnly(off)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, off).build()
    }

    override fun setAudioTrack(lang: String) {
        if (sabr != null) { if (lang != sabr?.audio?.audioLang) { sabrLang = lang; sabrReload() }; return }
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setPreferredAudioLanguage(lang).build()
        sync()
    }

    /** the picture copied off the video surface at 32×18 (the copy scales it), then blurred: scaled up it is a soft wash of colour */
    override suspend fun frame(): ImageBitmap? {
        val surface = view?.videoSurfaceView ?: return null
        if (surface.width == 0 || surface.height == 0) return null
        val bmp = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val ok = runCatching {
            when (surface) {
                is SurfaceView -> surface.holder.surface.isValid && suspendCancellableCoroutine { c ->
                    PixelCopy.request(surface, bmp, { r -> c.resume(r == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
                }
                is TextureView -> surface.getBitmap(bmp) != null
                else -> false
            }
        }.getOrDefault(false)
        if (!ok) return null
        val w = bmp.width
        val h = bmp.height
        var px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        repeat(3) { px = blur(px, w, h, true); px = blur(px, w, h, false) }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp.asImageBitmap()
    }

    /** one pass of a box blur, across or down */
    private fun blur(src: IntArray, w: Int, h: Int, across: Boolean, r: Int = 2): IntArray {
        val out = IntArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var red = 0; var green = 0; var blue = 0
            for (d in -r..r) {
                val p = if (across) src[y * w + (x + d).coerceIn(0, w - 1)] else src[(y + d).coerceIn(0, h - 1) * w + x]
                red += p shr 16 and 0xff; green += p shr 8 and 0xff; blue += p and 0xff
            }
            val n = 2 * r + 1
            out[y * w + x] = (0xff shl 24) or (red / n shl 16) or (green / n shl 8) or (blue / n)
        }
        return out
    }

    /**
     * Captions as YouTube draws them: white on a see-through black box behind each line, a bit
     * larger than the phone's own caption style, and the video's colours and fonts left out.
     */
    private fun SubtitleView.youTubeLook() {
        // Settings → caption size, background (no box: an outline keeps them readable) and position (#54)
        val a = (capBg * 255 / 100).coerceIn(0, 255)
        setStyle(CaptionStyleCompat(android.graphics.Color.WHITE, (a shl 24) or 0x080808, android.graphics.Color.TRANSPARENT,
            if (a == 0) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE, android.graphics.Color.BLACK, null))
        setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.1f * capSize / 100f)
        setBottomPaddingFraction(if (capPos == 1) 0.2f else if (capLift && capPos != 2) 0.16f else SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
        setApplyEmbeddedStyles(false)
    }

    @Volatile private var capSize = 100
    @Volatile private var capBg = 75
    @Volatile private var capPos = 0
    @Volatile private var capLift = false

    override fun setCaptionLift(up: Boolean) {
        if (up == capLift) return
        capLift = up
        captions?.let { v -> v.post { v.youTubeLook() } }
    }

    override fun setCaptionStyle(size: Int, bg: Int, pos: Int) {
        capSize = size; capBg = bg; capPos = pos
        captions?.let { v -> v.post { v.youTubeLook(); v.setCues(placed(exo.currentCues.cues)) } }
    }

    /** the cues to show: centred, and with captions at the top stacked down from the top edge, one under the other */
    private fun placed(cues: List<Cue>): List<Cue> {
        if (capPos != 2) return cues.map(::centred)
        var line = 1
        return cues.map { c ->
            val n = c.text?.lines()?.size ?: 1
            centred(c).buildUpon().setLine(line.toFloat(), Cue.LINE_TYPE_NUMBER).setLineAnchor(Cue.ANCHOR_TYPE_START).build().also { line += n }
        }
    }

    /**
     * Placed as on YouTube. Auto-generated captions come pinned to the video's left edge
     * (align:start position:0%): the lines stay left-aligned but the block sits in the middle.
     * And WebVTT puts a caption on the very last line, half cut off by the edge: it goes a little
     * way up instead.
     */
    private fun centred(c: Cue): Cue {
        val b = c.buildUpon()
        if (c.position != Cue.DIMEN_UNSET || c.size != Cue.DIMEN_UNSET) b.setPosition(Cue.DIMEN_UNSET).setPositionAnchor(Cue.TYPE_UNSET).setSize(Cue.DIMEN_UNSET)
        if (c.lineType == Cue.LINE_TYPE_NUMBER && c.line < 0) b.setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
        return b.build()
    }

    override fun setLoop(on: Boolean) {
        exo.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    override fun stop() {
        sabr?.close(); sabr = null
        exo.stop()
        exo.clearMediaItems()
        stream = null
        st.value = PlayerState()
    }

    /** the one view the picture is drawn in: the biggest shown (the newest when none is laid out yet) */
    private fun claim() {
        val shown = views.filter { it.isShown && it.width > 0 && it.height > 0 }
        val owner = shown.maxByOrNull { it.width.toLong() * it.height } ?: views.lastOrNull() ?: return
        for (v in views) if (v !== owner && v.player != null) v.player = null
        if (owner.player !== exo) owner.player = exo
        if (view !== owner) { view = owner; captions = owner.overlayFrameLayout?.let { o -> (0 until o.childCount).map { o.getChildAt(it) }.filterIsInstance<SubtitleView>().firstOrNull() } ?: captions }
    }

    @Composable
    override fun View(modifier: Modifier) {
        val on by remember { state.map { it.playing }.distinctUntilChanged() }.collectAsState(state.value.playing)
        AndroidView(
            factory = { c ->
                // Android 14+: a SurfaceView, which follows the page's moves and scale there (and is
                // the lighter one); older: a TextureView, as a SurfaceView would stay put while the
                // player folds into the mini player. A Fire TV gets the SurfaceView too: with Fire OS 7 a
                // TextureView there shows red and blue the wrong way round, whatever the codec
                val made = if (android.os.Build.VERSION.SDK_INT >= 34 || fireTv) PlayerView(c)
                    else android.view.LayoutInflater.from(c).inflate(R.layout.player_texture, null) as PlayerView
                made.apply {
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    setShowSubtitleButton(true)
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)   // the thumbnail shows until the first frame
                    resizeMode = mode()
                    player = exo
                    // several views at once (the music screen's and one under it, a mini player sliding away): the
                    // picture goes to one surface only, so the biggest one on screen gets it, else that one stood still
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> claim() }
                    subtitleView?.visibility = View.GONE
                    val subs = SubtitleView(c).apply {
                        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        youTubeLook()
                        setCues(placed(exo.currentCues.cues))
                    }
                    overlayFrameLayout?.addView(subs)
                    captions = subs
                }.also { view = it; views += it }
            },
            update = { v ->
                // the controls are drawn in Compose (PlayerControls.kt), the same on every screen
                v.useController = false
                claim()
                v.keepScreenOn = on
                if (forcedAspect > 0f) shape(v)
            },
            onRelease = { v ->
                v.player = null
                views -= v
                if (view === v) { view = null; captions = null }
                claim()
            },
            modifier = modifier,
        )
    }
}
