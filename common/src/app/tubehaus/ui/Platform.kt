package app.tubehaus.ui

import app.tubehaus.engine.Format

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.flow.StateFlow
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Sys
import okio.Path

/** What each platform (Android, the desktop, iOS) supplies; everything else is shared. */
interface Platform {
    val name: String               // "android" / "desktop" / "ios"
    val dataDir: Path
    val cacheDir: Path
    /** Available on desktops where the window can share GPU textures with the player. */
    val offersGpuVideo: Boolean get() = false
    /** phones get the bottom bar and portrait layouts; desktops a wider grid */
    val touch: Boolean
    /** a TV (Android TV, Google TV): the remote moves a visible focus, and videos fill the screen */
    val tv: Boolean get() = false
    /** a device with little memory (small TV sticks): lighter pictures, fewer animations */
    val weak: Boolean get() = false
    /** the system's own "remove animations" (accessibility) is on: the app moves as little as Settings → Motion → Off */
    val stillScreen: Boolean get() = false
    /** videos can be saved to watch without internet (every app does; a platform without it can say so) */
    val canDownload: Boolean get() = true
    /** [n] downloads under way or waiting (0: none): Android keeps running with the screen off while there are any */
    fun downloading(n: Int) {}
    /** Windows: TubeHaus has an icon by the clock it can stay in (desktop/TrayMenu.kt) */
    val hasTray: Boolean get() = false
    /** Windows: TubeHaus can start with Windows, in the tray (desktop/Autostart.kt) */
    val canAutostart: Boolean get() = false
    fun autostartOn(): Boolean = false
    fun setAutostart(on: Boolean): Boolean = false
    /** new video notifications come while TubeHaus is closed: Android's job scheduler (android/UploadAlerts.kt) */
    val notifiesUploads: Boolean get() = false
    /** someone can see the app: not with the phone locked or another app in front (Android) */
    val inSight: Boolean get() = true
    /** the TV's keyboard covers the top of the screen, search box and all, and not the bottom (Fire TV) */
    val keyboardOnTop: Boolean get() = false
    val player: VideoPlayer
    /** a picture request whose pixels code can read (Android draws to the GPU by default, which software canvases refuse) */
    fun readableImage(b: coil3.request.ImageRequest.Builder): coil3.request.ImageRequest.Builder = b
    /** Google Cast: the TVs on this Wi-Fi to send videos to (Android, the desktop); null where there is none */
    val caster: Caster? get() = null
    /** the other TubeHaus apps on this Wi-Fi (ui/Nearby.kt); null where there is none */
    val nearby: Nearby? get() = null
    /** the computer: a second, silent player for the video under the pointer (Components.HoverPreview); null elsewhere */
    val previewPlayer: VideoPlayer? get() = null
    /** iPad and iPhone: the AirPlay button in the player's controls; null elsewhere */
    val airplay: (@Composable (Modifier) -> Unit)? get() = null
    /** the player's button that moves the video into a small window over other apps (Android phones, iPhone and iPad) */
    val canPip: Boolean get() = false
    /** desktop: the window can stay over the others (Settings → System → Always on top) */
    val canStayOnTop: Boolean get() = false
    fun setOnTop(on: Boolean) {}
    /** the Screenshot button: keeps the PNG the player made at [png] where this device keeps pictures, as [name],
     *  and copies it; returns where it went, for [openScreenshot], or null when it couldn't */
    fun saveScreenshot(png: String, name: String): String? = null
    fun openScreenshot(at: String) {}
    /** the screenshot message's button: the folder on the computer, the picture itself on a phone */
    val screenshotOpen: String get() = "Open folder"
    /** the computer: the window is in picture in picture now (small, over the others) */
    val inPip: Boolean get() = false
    /** Android 12+: the system page where YouTube's addresses are switched on for this app ("Open by default") */
    val linkSettings: Boolean get() = false
    fun openLinkSettings() {}
    fun startPip() {}

    /** a share sheet where there is one; false when the link was copied to the clipboard instead */
    fun share(title: String, url: String): Boolean
    fun openExternal(url: String)
    /** a computer: [v] in a window of its own (a middle click on it), this one left as it is; false where there is none */
    fun newWindow(v: app.tubehaus.engine.Video, queue: List<app.tubehaus.engine.Video>): Boolean = false
    /** asks where to save [bytes]; calls [done] with true when written */
    fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit)
    /** lets the user pick a file; calls [done] with its text (null when cancelled) */
    fun openTextFile(done: (String?) -> Unit)
    /** lets the user pick one file or several; calls [done] with each one's name and text (none when cancelled) */
    fun openTextFiles(done: (List<Pair<String, String>>) -> Unit) = openTextFile { t -> done(if (t == null) emptyList() else listOf("" to t)) }
    /** a folder picked (a Google Takeout): its .csv, .json and .html files, in its folders too, as (path under it, text) */
    val canOpenFolderFiles: Boolean get() = false
    fun openFolderFiles(done: (List<Pair<String, String>>) -> Unit) { done(emptyList()) }
    /** a person's picture can come from a file (#655): phones, tablets and computers; many TVs have no picker (#509) */
    val canPickPicture: Boolean get() = false
    /**
     * lets the user pick a picture; calls [done] with its middle square ([squareCrop]), at most [size] pixels a side,
     * as a JPEG; null when cancelled, a failure when it couldn't be opened
     */
    fun pickPicture(size: Int, done: (Result<ByteArray>?) -> Unit) { done(null) }
    fun setFullscreen(on: Boolean)
    /** the video about to go full screen is taller than wide: a phone stays upright for it (#158) */
    fun fullscreenPortrait(portrait: Boolean) {}
    /** false: a store brings the new versions (F-Droid), so the app doesn't look for them */
    val updates: Boolean get() = true
    /** the videos' bytes can come over QUIC (Android, not in the F-Droid edition) */
    val quic: Boolean get() = false
    /**
     * Downloads [url] (an app update) and opens the system installer; false when this platform
     * can't, and the release page is opened instead.
     */
    fun installUpdate(url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean = false
    /** Android: signed with the release key (TubeHaus-release-*.apk, IzzyOnDroid) rather than the debug key of TubeHaus-*.apk */
    val releaseKey: Boolean get() = false
    /** iPad: the YouTube engine (engine.js) is updated on its own; its version, null elsewhere */
    fun engineVersion(): Int? = null
    /** iPad: the newest engine.js from GitHub now: its version when one was put in, 0 when up to date, -1 when it failed */
    suspend fun updateEngine(): Int = -1
    /** Android: hide the status and navigation bars outside full screen too */
    fun setImmersive(on: Boolean) {}
    /** screen brightness for the player's swipe gesture, 0..1; null where there is none (the desktop) */
    fun brightness(): Float? = null
    fun setBrightness(v: Float) {}
    /** the system's brightness again, once the video is closed */
    fun resetBrightness() {}
    /** whether there is a network at all; true where the device can't tell */
    fun online(): Boolean = true
    /** reads [text] aloud in [lang] (Voice-over); [canSpeak] false: this device has no voice for the app */
    val canSpeak: Boolean get() = false
    fun speak(text: String, lang: String, rate: Float) {}
    fun stopSpeaking() {}
    /** plays a haptic on the vibration motor itself (Android: the system's own path is silent on many phones); false: not played */
    fun vibrate(type: androidx.compose.ui.hapticfeedback.HapticFeedbackType): Boolean = false
    /** the system media volume, 0..1, for the other swipe gesture; null where the app has its own (the desktop) */
    fun mediaVolume(): Float? = null
    fun setMediaVolume(v: Float) {}
    /** a mouse pointer that shows nothing, hidden while a video plays (none on touch screens) */
    val blankPointer: androidx.compose.ui.input.pointer.PointerIcon? get() = null
    /** plugged in (or a device with no battery): smart downloads can wait for it */
    fun charging(): Boolean = true
    /** the device language, e.g. "ko" */
    fun deviceLanguage(): String = Sys.deviceLanguage()
    fun deviceRegion(): String = InnerTube.region(Sys.deviceRegion())
    /** Android 12+: colours taken from the wallpaper (Material You); null where there are none */
    fun wallpaperColors(dark: Boolean): androidx.compose.material3.ColorScheme? = null
    /** the app's type face, Pretendard (built in, as on the web 1.0); null: the system's */
    val font: androidx.compose.ui.text.font.FontFamily? get() = null
    /**
     * Hands a video link to a downloader app (YTDLnis, Seal, ...): false when there is none
     * installed, or the platform has no such thing
     */
    fun externalDownload(url: String): Boolean = false
    /** desktop: the window's own title bar in the app's background colour (light, dark or black) */
    fun titleBar(background: androidx.compose.ui.graphics.Color) {}
    /**
     * desktop: typing goes past the input method (Korean, Japanese...) while [on], as in the
     * system's own password boxes; a password typed through one waits on its composition
     */
    fun plainKeys(on: Boolean) {}
    /** desktop: the downloads can be kept in a folder of the user's choosing */
    val canPickFolder: Boolean get() = false
    /** the Downloads page offers to change where downloads go (desktop, and Android with the system's folder picker) */
    val canChooseDownloads: Boolean get() = canPickFolder
    /** desktop: asks for a folder, starting at [start]; null when cancelled */
    fun pickFolder(start: String, done: (String?) -> Unit) { done(null) }
    /** desktop: shows a folder in the file manager */
    fun openFolder(path: String) {}
    /** Android: a file saved or removed in a folder of the user's, told to the gallery and music apps (they see it at once) */
    fun mediaChanged(path: String) {}
    /** a saved part of a video (#650): somewhere the user finds it (Android: Movies/TubeHaus); returns where, or null */
    fun keepClip(path: String): String? { mediaChanged(path); return path }

    /** Android: the system's VPN settings, where a VPN app can leave TubeHaus out (split tunnelling) */
    val canVpnSettings: Boolean get() = false
    fun openVpnSettings() {}

    /** the device's own translation (iOS 18+, macOS 26+): a "Translate" link under each comment; false hides it */
    val canTranslate: Boolean get() = false
    /** translates [text] into [target] (e.g. "ko") on the device */
    suspend fun translate(text: String, target: String): Translated = Translated.Failed
}

/** what came of [Platform.translate] */
sealed interface Translated {
    data class Text(val text: String) : Translated
    /** the text is in [Platform.translate]'s language already */
    data object SameLanguage : Translated
    /** the language pair is known but its files aren't on the device yet (System Settings fetches them) */
    data object NeedsDownload : Translated
    data object Failed : Translated
}

data class PlayerState(
    val videoId: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** how far ahead is already downloaded */
    val bufferedMs: Long = 0,
    val ended: Boolean = false,
    val error: String? = null,
    /** heights the current video offers */
    val heights: List<Int> = emptyList(),
    /** chosen height, 0 = automatic */
    val height: Int = 0,
    /** the picture and sound playing now, by YouTube's itag (0: unknown); Stats for nerds shows these (#167) */
    val videoItag: Int = 0,
    val audioItag: Int = 0,
    val speed: Float = 1f,
    val captions: Caption? = null,
    /** the language YouTube is machine-translating [captions] into; null: the track as it is */
    val captionsTranslated: String? = null,
    /** the video's audio languages (YouTube's dubs) as language to name; empty or one when there is no choice */
    val audioTracks: List<Pair<String, String>> = emptyList(),
    /** the language playing now */
    val audioTrack: String? = null,
    /** 0..1, only where the app has its own volume (the desktop) */
    val volume: Float = 1f,
    val muted: Boolean = false,
    /** why nothing can be heard while the picture plays (the desktop player finds out); null: all is well */
    val soundIssue: String? = null,
)

data class PlayOptions(
    val startMs: Long = 0,
    val maxHeight: Int = 1080,
    val autoplay: Boolean = true,
    val speed: Float = 1f,
    val captions: Caption? = null,
    val captionLang: String? = null,
    /** the track the captions button turns on: loaded with the video but hidden, so the button is instant */
    val standbyCaption: Caption? = null,
    val standbyTranslate: String? = null,
    val loop: Boolean = false,
    val volume: Float = 1f,
    /** music: only the sound is downloaded and played (the picture is a cover drawn by the app) */
    val audioOnly: Boolean = false,
    /** the video codec to prefer where there is a choice: "" automatic, "h264", "vp9", "av1" */
    val codec: String = "",
    /** Settings → Sound quality: "" best, "opus", "m4a", "low" (see Dash.audioFor) */
    val audioQuality: String = "",
    /** for the system media controls */
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artwork: String = "",
    /** true when playing a song from Music (clean song metadata, music media type and audio attributes) */
    val music: Boolean = false,
)

interface VideoPlayer {
    val state: StateFlow<PlayerState>
    fun load(s: Stream, o: PlayOptions)
    /** fetches the first [seconds] of [s] as this player would start it, so opening it next plays at once (the next Short) */
    fun preload(s: Stream, o: PlayOptions, seconds: Int = 10) {}
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun setSpeed(x: Float)
    /** 0 = automatic */
    fun setHeight(h: Int)
    /** whether this player plays [f] here: a TV only takes what its hardware decodes (#167), so the codec and
     *  quality menus offer only those */
    fun plays(f: Format): Boolean = true
    fun setCaptions(c: Caption?, translateTo: String?)
    /** one of [PlayerState.audioTracks] for this video; every video starts in its original language */
    fun setAudioTrack(lang: String) {}
    fun setLoop(on: Boolean)
    /** the video's own sound quieter, under the voice-over */
    fun setDuck(on: Boolean) {}
    /** the title for the notification, the media keys and the cast, when the watch page brings one in the app's
     *  language after the video started (#384); players that can't change it keep the one [load] gave */
    fun setTitle(title: String) {}
    /** the sound's pitch moves, in semitones (0 = as it is), apart from the speed; kept for the next videos too */
    val canPitch: Boolean get() = false
    fun setPitch(semitones: Float) {}
    /** full screen on a phone: the picture fills the screen, its edges cut (a pinch out), or fits whole (a pinch in) */
    fun setZoom(on: Boolean) {}
    /** full screen: the picture stretched to the screen's shape, nothing cut off (VLC's "fill") */
    fun setStretch(on: Boolean) {}
    /** full screen: the picture shown in this shape (width / height) whatever the video's own; 0 = its own */
    fun setAspect(ratio: Float) {}
    /** read about 20 minutes ahead instead of 5 */
    fun setReadAhead(long: Boolean) {}
    /** Android: video over QUIC (Cronet) or OkHttp only */
    fun setQuic(on: Boolean) {}
    /** players whose memory for the video can be set exactly (the desktop's mpv) */
    val memoryLimit: Boolean get() = false
    /** that memory in MB; 0 = automatic */
    fun setBufferMb(mb: Int) {}
    /** Settings → captions: text size in %, the box behind them in % opacity (0 = an outline instead), 0 bottom / 1 higher / 2 top */
    fun setCaptionStyle(size: Int, bg: Int, pos: Int) {}
    /** the player's controls are up: captions at the bottom move above them instead of under the buttons (YouTube's) */
    fun setCaptionLift(up: Boolean) {}
    /** the desktop: the sound outputs to choose from, as (name, description); empty where the system picks */
    fun audioDevices(): List<Pair<String, String>> = emptyList()
    /** one of [audioDevices]; "" = the system's default */
    fun setAudioDevice(name: String) {}
    /** the desktop draws each frame on the processor: [setLightPicture] makes that cheaper */
    val canLightPicture: Boolean get() = false
    fun setLightPicture(on: Boolean) {}
    /** the desktop: the decoder and the frames dropped, for Stats for nerds (English, as tr's keys); kept by the player, so cheap to read */
    fun nerdStats(): List<Pair<String, String>> = emptyList()
    /**
     * A small, already softened picture of the frame showing now, for the glow around the video
     * in the dark theme (Ambient mode); null where the platform can't take one
     */
    suspend fun frame(): androidx.compose.ui.graphics.ImageBitmap? = null
    /** [frame] works here, so Ambient mode is offered */
    val canFrame: Boolean get() = false
    fun stop()

    /** players that apply a [SoundFx] (loudness matching, the equalizer and effects) */
    val canSound: Boolean get() = false
    fun setSound(fx: SoundFx) {}
    /** players that leave out the quiet parts of the sound (Android's ExoPlayer); only songs ask for it (#491) */
    val canSkipSilence: Boolean get() = false
    fun setSkipSilence(on: Boolean) {}

    /** phones use the system volume; the desktop has a slider of its own */
    val hasVolume: Boolean get() = false
    /** the extra buttons on the video (PlayerExtras.kt), each one where the player can do it */
    val canScreenshot: Boolean get() = false
    val canBoost: Boolean get() = false
    val canPicture: Boolean get() = false
    /** louder than 100 %: 1, 1.25, 1.5 or 2 times the volume slider */
    fun setBoost(x: Float) {}
    /** brightness, contrast, saturation and sharpness ([app.tubehaus.data.PictureFx]) */
    fun setPicture(fx: app.tubehaus.data.PictureFx) {}
    /** the frame showing now, at the video's own size, as a PNG in [path]; false when there is none */
    suspend fun screenshot(path: String): Boolean = false
    fun setVolume(v: Float) {}
    fun setMuted(on: Boolean) {}

    /** Just the picture: the controls on top of it are drawn in Compose (PlayerControls.kt). */
    @Composable
    fun View(modifier: Modifier)
}

val LocalPlatform = staticCompositionLocalOf<Platform> { error("no platform") }
