package app.tubehaus.data

import app.tubehaus.engine.Video
import kotlinx.serialization.Serializable

// The whole library lives in one JSON file on this device. Its shape matches the TubeHaus
// server's ytlib.json, so a "tubehaus-backup" file moves between the app and any TubeHaus
// server (or its public instances) unchanged.

@Serializable
data class Meta(
    val id: String,
    val title: String = "",
    val author: String = "",
    val authorId: String = "",
    val len: Int = 0,
    val published: Long = 0,
    val views: Long = 0,
    val live: Boolean = false,
    /** when it was watched (history only), epoch seconds */
    val at: Long = 0,
) {
    fun video() = Video(id, title, author, authorId, len, views = views, publishedAt = published, live = live)
}

fun Video.meta(at: Long = 0) = Meta(id, title, author, channelId, lengthSec, publishedAt, views, live, at)

@Serializable
data class Sub(val name: String = "", val thumb: String = "", val at: Long = 0)

@Serializable
/** [music]: made or imported in Music, listed there apart from the video playlists */
data class PlaylistData(val title: String, val items: List<Meta> = emptyList(), val updated: Long = 0, val music: Boolean = false)

/** A named set of subscribed channels (like PocketTube's), shown as its own tab in Subscriptions. */
@Serializable
data class SubGroup(val name: String, val channels: List<String> = emptyList())

@Serializable
data class Library(
    val subs: Map<String, Sub> = emptyMap(),
    val hist: List<Meta> = emptyList(),
    /** id -> [seconds, length, when] */
    val pos: Map<String, List<Long>> = emptyMap(),
    val wl: List<Meta> = emptyList(),
    val likes: List<Meta> = emptyList(),
    val dislikes: List<String> = emptyList(),
    val playlists: Map<String, PlaylistData> = emptyMap(),
    /** subscription groups, in the order of their tabs (kept on this device; a server doesn't have them) */
    val groups: List<SubGroup> = emptyList(),
)

/** What the recommenders learned. Everything here can be seen and wiped in Settings. */
@Serializable
data class Taste(
    /** channel id -> affinity, about -10..10 */
    val ch: Map<String, Double> = emptyMap(),
    /** keyword -> affinity */
    val kw: Map<String, Double> = emptyMap(),
    /** videos already shown as Shorts, id -> when */
    val seen: Map<String, Long> = emptyMap(),
    val names: Map<String, String> = emptyMap(),
    val decayed: Long = 0,
    /** related videos of recently watched ones, the home feed's main candidates */
    val related: Map<String, List<Meta>> = emptyMap(),
    /** "not interested": hidden videos and channels */
    val hiddenVideos: List<String> = emptyList(),
    val hiddenChannels: List<String> = emptyList(),
    /** keyword -> affinity by the time it was watched ("wdm" weekday morning ... "wen" weekend night) */
    val kwTime: Map<String, Map<String, Double>> = emptyMap(),
    /** while synced with your server's account: the words you searched for here, which it doesn't learn (data/RecSync) */
    val searched: Map<String, Double> = emptyMap(),
    /** while synced: when the account last started over, as of the last sync (-1: not synced yet) */
    val resetAt: Long = -1,
    /**
     * A profile waiting in store.profiles: its own watch history and resume points (the one in use has them in
     * the library). ownHist false: put away before profiles had their own, so it takes the history as it is.
     */
    val hist: List<Meta> = emptyList(),
    val pos: Map<String, List<Long>> = emptyMap(),
    val ownHist: Boolean = false,
)

/** the picture's look: each -100..100, 0 as the video is; sharpness 0..100 */
@Serializable
data class PictureFx(val brightness: Int = 0, val contrast: Int = 0, val saturation: Int = 0, val gamma: Int = 0, val sharpness: Int = 0) {
    val plain get() = this == PictureFx()
}

/** a feed of your own (YouTube's "custom feed"): a name and, in your words, what it should show */
@Serializable
data class CustomFeed(val name: String, val prompt: String)

@Serializable
data class Settings(
    /** interface language, "" until chosen (then English is used) */
    val lang: String = "",
    val region: String = "",
    /** highest video height to play, 0 = no limit: the best there is until a limit is chosen in Settings, on any
     *  connection (there is no separate one for mobile data any more: it played everything at 480p there, #644) */
    val maxHeight: Int = 0,
    /** Settings → Frame rate (#411): "" automatic, "res" resolution first (60 fps at the same size), "fps" 60 fps first */
    val fpsPref: String = "",
    /** Home → Focused (#410): no starter topics, no exploration slots or limit per topic; Discover is one tap away */
    val homeFocused: Boolean = false,
    /** full screen's picture when it starts: "fit", "zoom", "stretch", "16:9", "4:3" (Discord: a default, not the menu each time) */
    val fitDefault: String = "fit",
    val autoplay: Boolean = true,
    /** Next and Previous by a video's chapters (an album's tracks): Next twice within [chapterDoubleMs] goes on to the
     *  next video; Previous more than [chapterBackMs] into a chapter goes back to its start, nearer it to the one before */
    val chapterSkip: Boolean = false,
    val chapterDoubleMs: Int = 500,
    val chapterBackMs: Int = 4000,
    /** Previous in a video's first seconds opens the video watched before it, where it was left (#544) */
    val prevVideo: Boolean = false,
    /** a computer: a video opened in a window of its own waits, paused, for Play (#526) */
    val newWindowPaused: Boolean = false,
    /** a video left partway through opens where it was left; off, from the start (#589). A start time given with it
     *  (a cast, Nearby, Android Auto, Ask), Previous, Home's Continue and the car's "play the last thing" still say where */
    val resume: Boolean = true,
    val captions: Boolean = false,
    val captionLang: String = "",
    /** captions: text size in % (50..200), the box behind them in % opacity (0 = no box, an outline instead),
     *  and where they sit: 0 at the bottom, 1 a little higher, 2 at the top (#54) */
    val captionSize: Int = 100,
    val captionBg: Int = 75,
    val captionPos: Int = 0,
    /** player gestures on touch screens, each its own switch (#57): double-tap the sides to skip 10 s; swipe for brightness and volume */
    val doubleTapSeek: Boolean = true,
    /** how far each double tap skips, in seconds (#545) */
    val doubleTapSec: Int = 10,
    val swipeGestures: Boolean = true,
    /** touch screens: a sideways swipe over the picture moves through the video; off, only the bar does (#356) */
    val swipeSeek: Boolean = true,
    /** touch screens: the open video pulled down goes full screen upright; off (the default), into the mini player (#639) */
    val pullDownFull: Boolean = false,
    /** the audio track picked last when it was not the original: a video that has it starts in it (#355); "" = original */
    val audioLang: String = "",
    /** what a video with several audio tracks starts in: "" the track picked last ([audioLang]), "channel" the one picked
     *  last on its channel, "original", or a language ("es") (Discord: a pick on one video changed all the next ones) */
    val audioDefault: String = "",
    /** channel id -> the audio track picked there, when it was not the original */
    val channelAudio: Map<String, String> = emptyMap(),
    /** the player's clock counts down what is left */
    val timeLeft: Boolean = false,
    /** channels whose sponsors and other marked parts are not skipped by themselves */
    val sponsorKeep: List<String> = emptyList(),
    /** songs from the Music tab stay out of the watch history, the liked videos and what Home learns (rec/Recommend.kt Songs) */
    val musicApart: Boolean = false,
    /** Voice-over: the captions read aloud in this language ("" the app's), and how fast */
    val voiceLang: String = "",
    /** touch screens: a small vibration on gestures and toggles (jumps, likes, the player sheet landing) */
    val haptics: Boolean = true,
    /** phones: turning sideways while a video plays goes full screen, upright leaves it (#58) */
    val rotateFull: Boolean = true,
    /** hidden by choice (#57): the Music tab, the AirPlay/cast button on the player, the logo in the top bar */
    val hideMusicTab: Boolean = false,
    val hideCastButton: Boolean = false,
    val hideLogo: Boolean = false,
    /** the opening animation (the house and the name, about two seconds over the page) is left out: the app opens
     *  straight on its page */
    val noIntro: Boolean = false,
    /** the computer: pages added to the side menu below its tabs, in RAIL_EXTRAS' order ("wl", "history", ...) */
    val railExtra: List<String> = emptyList(),
    val speed: Float = 1f,
    val backgroundPlay: Boolean = true,
    /** Android phone or tablet: a video playing when you leave the app goes on in a small window; off, it doesn't (#385) */
    val pipOnLeave: Boolean = true,
    /** Android: swiped away from recent apps while playing, the video goes on in the background; off, it stops and the app closes */
    val playAfterSwipe: Boolean = false,
    /** calm mode: no view counts, no Shorts tab, no autoplay of the next video */
    val calm: Boolean = false,
    /** how much the app moves: 0 all of it, 1 less (pages and sheets, no lists coming in or bursts), 2 none */
    val motion: Int = 0,
    val dark: Int = 0,            // 0 follow system, 1 light, 2 dark
    /** following the system: the dark theme it switches to, 2 dark or 3 black (#78) */
    val nightTheme: Int = 2,
    val historyOff: Boolean = false,
    /** the taste profile in use (rec/Profiles): "" = the main one */
    val profile: String = "",
    /** the desktop player's own volume, 0..1 */
    val volume: Float = 1f,
    /** the first-start screen that offers to bring subscriptions over has been seen */
    val welcomed: Boolean = false,
    /** the invitation to the Discord server was shown (once) */
    val discordAsked: Boolean = false,
    /** Windows: share the current playback in Discord Rich Presence */
    val discordRpc: Boolean = false,
    // focus: take away the parts of YouTube that pull you in, one switch each
    val hideThumbs: Boolean = false,
    /** a Short opened on a channel goes on with that channel's Shorts (off: the usual mix) */
    val shortsSameChannel: Boolean = true,
    val hideComments: Boolean = false,
    val homeOff: Boolean = false,
    /** watched videos drawn faded in Subscriptions */
    val dimWatched: Boolean = false,
    /** how far back a subscription group's feed goes, in days */
    val groupDays: Int = 7,
    /** nothing is learned from what you watch (no taste profile) */
    val learnOff: Boolean = false,
    /** leaving the video page: 0 the mini player, 1 pause, 2 stop */
    val leaveVideo: Int = 0,
    /** Windows: the window's close button always leaves TubeHaus in the tray, not only while something plays */
    val closeToTray: Boolean = false,
    /** Home opens with the video you left in the middle, if the last one was (ui/Components.kt ResumeCard) */
    val continueHome: Boolean = true,
    /** Settings → Home page: the parts of Home switched off (ui/Home2.kt HOME_PARTS: "shorts", "interests", "subs"...) */
    val homeHidden: List<String> = emptyList(),
    /** the video whose Continue card was closed with ×: not offered again */
    val resumeHidden: String = "",
    /** the Ko-fi word (ui/Kofi.kt): when it was last shown, and "Don't show again" */
    val kofiShown: Long = 0,
    val kofiNever: Boolean = false,
    /** the computer: a system notification when a subscription uploads, while the window is hidden or in the background */
    val uploadAlerts: Boolean = true,
    /** videos watched to the end are left out of Home, Subscriptions, search and related videos */
    val hideWatched: Boolean = false,
    /** videos for a channel's paying members (they don't play without their account) are left out of the same lists (#720) */
    val hideMembers: Boolean = false,
    /** words (or channel names) whose videos are left out of Home, Subscriptions, search and related videos */
    val blockWords: List<String> = emptyList(),
    /** AiSList's AI-made channels left out of Home, search and related videos (engine/AiSlop.kt) */
    val aiSlop: Boolean = false,
    /** the computer: the window stays over the other windows, not only in picture in picture */
    val onTop: Boolean = false,
    /** the computer: buttons on the video's bar, each switched on in Settings → Player & playback */
    val btnSpeed: Boolean = false,
    val btnShot: Boolean = false,
    val btnPicture: Boolean = false,
    val btnBoost: Boolean = false,
    /** the picture's look, the Picture button's sliders (kept until set back) */
    val picture: PictureFx = PictureFx(),
    /** videos watched for a while, counted up to the one-time GitHub star note */
    val watchedCount: Int = 0,
    /** the GitHub star note was shown (once, ever) */
    val starAsked: Boolean = false,
    /** the playback method picked in the player: "" the usual order, else a client (YouTube.methods) */
    val playMethod: String = "",
    /** the desktop window as it was left: size in dp, maximised */
    val winW: Int = 0,
    val winH: Int = 0,
    val winMax: Boolean = false,
    val subsFeedOff: Boolean = false,
    /** the bell at the top (new uploads from subscriptions) is hidden */
    val bellOff: Boolean = false,
    /** when the bell's page was last opened, epoch seconds; uploads after it count as new */
    val notifSeen: Long = 0,
    /** channels whose uploads the bell leaves out (their "None" in the Subscribed menu) */
    val bellMuted: List<String> = emptyList(),
    /** after a double tap forward, a button to the most replayed part ahead */
    val jumpAhead: Boolean = true,
    /** keep Watch later and new subscription videos downloaded, [smartCount] of them */
    val smartDownloads: Boolean = false,
    val smartCount: Int = 5,
    /** of those, how many new uploads: -1 what the list leaves free, else a number of their own */
    val smartNew: Int = -1,
    /** at most this many of one channel's new videos; 0 any */
    val smartPerChannel: Int = 0,
    /** how many days back an upload counts as new */
    val smartDays: Int = 3,
    /** how many videos from Home, by your interests; 0 none */
    val smartHome: Int = 0,
    /** what is no longer wanted: 0 goes at once, else after this many days; -1 only once watched */
    val smartDelete: Int = 0,
    /** a playlist to watch again: all of it is kept, watched or not; "" none */
    val smartKeep: String = "",
    /** only from this hour (-1 any time) until [smartUntil] */
    val smartFrom: Int = -1,
    val smartUntil: Int = 6,
    /** the ones it took from Home, still on the device */
    val smartPicks: List<String> = emptyList(),
    /** the list smart downloads keeps ready: "wl" (Watch later) or one of your playlists' ids (Discord) */
    val smartList: String = "wl",
    /** the downloads smart downloads made itself (the only ones it ever takes away) */
    val smartIds: List<String> = emptyList(),
    /** the subscriptions whose new videos it keeps (empty: all of them) */
    val smartChannels: List<String> = emptyList(),
    /** only while the device is charging */
    val smartCharging: Boolean = false,
    /** the picture height it downloads at */
    val smartHeight: Int = 720,
    /** with groups: Subscriptions shows only the groups' tabs, not the feed of every channel */
    val subsHideAll: Boolean = false,
    /** the tab Subscriptions opens on: a group's name, "" = all */
    val subsGroup: String = "",
    /** what you searched for lately, newest first (none kept while history is off) */
    val recentSearches: List<String> = emptyList(),
    val hideShorts: Boolean = false,
    val hideRelated: Boolean = false,
    /** phones: what comes next under the video as big cards (as YouTube's app), not rows with a small picture */
    val relatedCards: Boolean = false,
    /** how round the corners are, in percent of the usual: 0 square ... 200 twice as round (Theme.Corners) */
    val corners: Int = 100,
    /** the chip Home opens on: 0 All, 1 Discover, 2 New to you */
    val homeStart: Int = 0,
    /** a TubeHaus server the library syncs with ("" = none, see ServerSync), and its login if it has one */
    val server: String = "",
    val serverUser: String = "",
    val serverPass: String = "",
    /** a sign-in from the server's page in the browser (single sign-on), used instead of a password */
    val serverToken: String = "",
    /** extra headers for every request to the server, one "Name: value" a line (a proxy's own sign-in, as Cloudflare Access) */
    val serverHeaders: String = "",
    /** videos come through the server (true), or straight from YouTube with the server only for the library (#206) */
    val serverPlayback: Boolean = true,
    /** the server is a public instance (tube.haus): its account only lets videos through, the library stays here */
    val serverPublic: Boolean = false,
    /** the name and picture its owner gave the server (HT_NAME, HT_LOGO): shown in place of TubeHaus' own, as on its website */
    val serverName: String = "",
    val serverLogo: String = "",
    /** the connected server's account: "Personal recommendations" (home) and "Learn from what I watch" (learn), as it last said (data/RecSync) */
    val recHome: Boolean = false,
    val recLearn: Boolean = true,
    /** while [recHome] is on: Home's list is the one the server makes for its web page, too (#622) */
    val serverHome: Boolean = false,
    /** this device's own taste went to the account once (or there was nothing to send) since recHome came on */
    val recMerged: Boolean = false,
    /** whose these are: the account as the server names it ("" on one without accounts); null while not known */
    val recAccount: String? = null,
    /** the server that has the channels hidden here (data/ServerSync): they went up once, from then on its list wins (#622) */
    val blockedSentTo: String = "",
    /** the server whose list of videos marked "Not interested" was read, the ones here went up to it (data/ServerSync, #622) */
    val hiddenSentTo: String = "",
    /** once a day: a newer app version, and the stream client list (engine/Remote.kt) */
    val checkUpdates: Boolean = true,
    /** text size: 1 normal, up to 1.5 */
    val textScale: Float = 1f,
    /** search results as a grid of cards on wide screens (a list by default) */
    val searchGrid: Boolean = false,
    /** search: YouTube's own suggestion shelves ("People also watched"...) left out of the results (#409) */
    val searchHideSuggested: Boolean = false,
    /** phones: videos in the feeds as small rows (the picture beside its title), not one full-width card each (#342) */
    val compactList: Boolean = false,
    /** Android: hide the status and navigation bars everywhere, not only in full screen */
    val hideBars: Boolean = false,
    /** phones: the bottom tabs slide away while scrolling down and come back scrolling up */
    val autoHideNav: Boolean = true,
    /** phones: the mini player floats over the page as the video alone (YouTube's), instead of the bar above the tabs */
    val miniFloat: Boolean = true,
    /** the floating mini player's width in dp (0 = its usual size), set by pulling its corner or a pinch */
    val miniWidth: Int = 0,
    /** the floating mini player shows the title and buttons under the video; off: the video alone, buttons on it */
    val miniDetails: Boolean = true,
    /** touch screens: a tap on the video plays or pauses it (else it shows the controls) */
    val tapToPause: Boolean = false,
    /** read about 20 minutes ahead instead of 5 (more memory) */
    val longBuffer: Boolean = false,
    /** the desktop player's memory for the video in MB, ahead and behind together; 0 = automatic */
    val bufferMb: Int = 0,
    /** what the panel beside the video shows first on wide screens: "next" or "comments" */
    val sideTab: String = "next",
    /** phones: the tab bar floating as a capsule (""), or Material's, flat across the bottom edge ("m3", Discord) */
    val phoneBar: String = "",
    /** phones: the search box at the bottom, within reach of a thumb */
    val searchAtBottom: Boolean = false,
    /** the desktop's theater mode: the video across the window, its details and the side panel under it (T) */
    val theater: Boolean = false,
    /** the desktop's watch page with only the video and its title: no up next beside it, the comments behind a button (#434) */
    val watchFocus: Boolean = false,
    /** under the video: 0 everything, 1 only the title, 2 nothing (just the player) */
    val underVideo: Int = 0,
    /** with "everything" under the video: the parts switched off one by one (see UNDER_PARTS) */
    val hideUnder: List<String> = emptyList(),
    /** desktop and tablets: the side menu folded into a small button */
    val railCollapsed: Boolean = false,
    /** the quality a download is saved in (the last one chosen) */
    val offlineHeight: Int = 720,
    /** downloads in H.264 only (up to 1080p), which plays smoothly anywhere */
    val offlineH264: Boolean = false,
    /** downloads: the sound's quality in kbps, about (0 = the best there is) */
    val offlineAudioKbps: Int = 0,
    /** where this person's downloads were kept up to 2.9.0; the folder is the device's since, as their list always
     *  was (ui/Offline: OfflineIndex.dir), and this is only read to find them */
    val offlineDir: String = "",
    /** desktop: the sound output mpv plays to (a name from its list); "" = the system's default */
    val audioDevice: String = "",
    /** desktop: a lighter picture for an older processor: drawn at most 1280x720 with a quicker scaler */
    val lightPicture: Boolean = false,
    /** Linux desktop: opt in to sharing OpenGL textures between mpv and Compose. */
    val gpuVideo: Boolean = false,
    /** the TV layout and remote keys: Android 0 when the device is a TV, 1 always, 2 never; a computer only with 1 (#422) */
    val tvMode: Int = 0,
    /** dark theme: the video's colours glow softly around it, as on YouTube */
    val ambient: Boolean = true,
    /** the same on a computer, where it is off until it's switched on: the glow is one more thing to draw for every
     *  frame, and older ones are busy enough with the video (#742) */
    val ambientPc: Boolean = false,
    /** the video playing, in the list box beside the video: a plain highlight instead of the neon frame */
    val noNeon: Boolean = false,
    /** Android: video bytes over Chrome's network stack (Cronet, QUIC) instead of OkHttp; off = OkHttp only */
    val noQuic: Boolean = false,
    /** the "Most replayed" wave over the seek bar */
    val heatmap: Boolean = true,
    /** dots on the seek bar where the top comments mention a time, and chapters from a comment that lists them (ui/Moments) */
    val commentMoments: Boolean = true,
    /** the thin progress line under the video while its controls are hidden; null is the default, on for a touch
     *  screen (YouTube's app) and off with a mouse (YouTube's website) (ui/PlayerControls.kt progressLine, #327) */
    val progressLine: Boolean? = null,
    /** DeArrow: titles (and with [dearrowThumbs] thumbnails) people chose instead of clickbait */
    val dearrow: Boolean = true,
    val dearrowThumbs: Boolean = true,
    /** your own AI for asking about a video (#314): an OpenAI-style chat address, its key and model; "" = off (engine/AiAssist.kt) */
    val aiUrl: String = "",
    val aiKey: String = "",
    val aiModel: String = "",
    /** the dislike count under a video (Return YouTube Dislike's estimate) */
    val showDislikes: Boolean = true,
    /** SponsorBlock: the parts people marked in videos; the kinds in [sponsorCats] are skipped by themselves */
    val sponsor: Boolean = true,
    val sponsorCats: List<String> = listOf("sponsor", "selfpromo", "interaction"),
    /** the kinds not shown at all: no skip button, no mark on the seek bar (#316) */
    val sponsorIgnore: List<String> = emptyList(),
    val checkedAt: Long = 0,
    val skipVersion: String = "",
    /** the version last opened: when the app opens on a newer one, it shows what's new */
    val seenVersion: String = "",
    /** the speed you chose for a channel (id -> speed): its videos start at it while [speedPerChannel] is on */
    val channelSpeed: Map<String, Float> = emptyMap(),
    /** a speed changed while watching is kept for that channel (else it's for that video only; [speed] changes only in Settings) */
    val speedPerChannel: Boolean = true,
    /** the video codec the player prefers: "" automatic, "h264", "vp9" or "av1" */
    val codec: String = "",
    /** sound (#175): "" the best there is, "opus" or "m4a" the best of that kind, "low" the smallest */
    val audioQuality: String = "",
    /** music: only the sound is downloaded (less data), the picture comes back with "Watch video" */
    val musicAudioOnly: Boolean = true,
    /** where the sung line sits, percent from the top of the lyrics */
    val lyricsAt: Int = 45,
    /** lyrics earlier (+) or later (-) than the song says, ms: a Bluetooth headset's delay (#562) */
    val lyricsShift: Int = 0,
    /** lyrics: each line's translation into the app's language under it */
    val lyricsTranslate: Boolean = false,
    /** feeds made from a few words each, in the top row's "More" (and as tabs on a TV) */
    val feeds: List<CustomFeed> = emptyList(),
    /** wellbeing: a reminder after this many minutes of watching in a row; 0 off */
    val breakMinutes: Int = 0,
    /** wellbeing: a reminder once a day past this many minutes; 0 off */
    val dailyMinutes: Int = 0,
    /** the bedtime reminder: from this hour (-1 off) to [bedEnd], local time */
    val bedStart: Int = -1,
    val bedEnd: Int = 6,
    /** Settings → Display → Design: 0 classic, 3 TubeHaus 1.5, 4 YouTube (Classic's layout, YouTube's red); 1 and 2 were the big cards and glass looks, shown as 3 (ui/Theme.kt, Components.kt) */
    // YouTube's look by default (its colours, flat tab bar, cards); TubeHaus 1.5 and Classic stay in Settings
    val look: Int = 4,
    /** kids mode (ui/Kids.kt): only [kidsChannels], [kidsMinutes] a day (0 no limit), [kidsPin] to leave it;
     *  [kidsSaved] the Music tab, Shorts and comments switches as they were before it */
    val kids: Boolean = false,
    /** simple mode (ui/SimpleMode.kt): three big tabs, big cards, a plain video page */
    val simple: Boolean = false,
    val kidsPin: String = "",
    val kidsChannels: List<String> = emptyList(),
    val kidsMinutes: Int = 0,
    val kidsSaved: List<Boolean> = emptyList(),
    /** "This video at a glance" under the video (ui/Smart.kt) */
    val smart: Boolean = true,
    /** nearby devices (ui/Nearby.kt): on, this device's id and name, the devices allowed to steer it */
    val nearby: Boolean = false,
    val nearId: String = "",
    val nearName: String = "",
    val nearAllowed: List<String> = emptyList(),
    /** a sync phrase (no account): the devices on this Wi-Fi that know the same one sync their libraries by themselves */
    val syncPhrase: String = "",
    /** send to TV through the server (ui/ServerCast.kt): every account on it may send videos here, not only
     *  this one's; null is the default, on for a TV (the household's shared screen) and off elsewhere */
    val castFromAll: Boolean? = null,
    /** channels whose new videos are saved by themselves (ui/AutoSave.kt): channel id → from when (epoch s) */
    val autoSave: Map<String, Long> = emptyMap(),
    /** extra CA / server certificates (PEM) trusted when connecting to a TubeHaus server over HTTPS,
     *  for self-hosted instances with their own certificate authority (internal / local SSL) */
    val serverCerts: List<String> = emptyList(),
    /** the sound (ui/Sound.kt): loudness matching; the equalizer and effects, for music and (with [soundVideo]) videos */
    val soundNorm: Boolean = true,
    val soundVideo: Boolean = false,
    val eqOn: Boolean = false,
    val eqGains: List<Float> = emptyList(),
    val soundWidth: Int = 100,
    val soundBalance: Int = 0,
    val nightSound: Boolean = false,
    /** Settings → Music → Skip silence (#491): songs leave out their quiet parts, where the player can (Android) */
    val skipSilence: Boolean = false,
    /** Settings → TubeHaus server (#714): Share gives youtube.com's address, not the connected server's */
    val shareYouTube: Boolean = false,
)

/** One day of watching, kept on this device only: seconds of video and music, per channel and artist. */
@Serializable
data class DayStats(
    val video: Long = 0,
    val music: Long = 0,
    /** channel id -> seconds (videos) */
    val ch: Map<String, Long> = emptyMap(),
    /** artist -> seconds (music) */
    val art: Map<String, Long> = emptyMap(),
    /** how many videos and songs were started */
    val n: Int = 0,
)

/** Watch time by day ("2026-11-07"), for Settings → Wellbeing and the monthly recap; a year is kept. */
@Serializable
data class WatchStats(
    val days: Map<String, DayStats> = emptyMap(),
    /** channel id -> its name, for the lists */
    val names: Map<String, String> = emptyMap(),
    /** the day the daily reminder was last shown */
    val remindedOn: String = "",
)

/** a song as the music tab remembers it */
@Serializable
data class SongMeta(
    val id: String,
    val title: String = "",
    val artist: String = "",
    val artistId: String = "",
    val album: String = "",
    val albumId: String = "",
    val len: Int = 0,
    val art: String = "",
)

/** an album or an artist as the music tab remembers it */
@Serializable
data class CardMeta(val id: String, val title: String = "", val subtitle: String = "", val art: String = "", val kind: String = "")

/** the music queue kept across restarts (#491): its songs, the one playing ([at]), where in it (s), shuffle, repeat and radio */
@Serializable
data class KeptQueue(
    val songs: List<SongMeta> = emptyList(),
    val at: Int = 0,
    val pos: Long = 0,
    val shuffle: Boolean = false,
    val repeat: Int = 0,
    val radio: Boolean = false,
)

/** The music tab's memory, on this device: songs played, searches, albums and artists opened, newest first. */
@Serializable
data class MusicData(
    val recent: List<SongMeta> = emptyList(),
    val searches: List<String> = emptyList(),
    val opened: List<CardMeta> = emptyList(),
    /** songs liked in the music player (also in Liked videos) */
    val liked: List<SongMeta> = emptyList(),
    /** songs saved for offline from the music tab: they sit in its library, apart from the downloaded videos */
    val saved: List<SongMeta> = emptyList(),
    /** the songs saved before that list (2.2.0) moved into it */
    val savedSorted: Boolean = false,
    /** true when the last playback session was Music (for Android Auto playback resumption) */
    val lastWasMusic: Boolean = false,
    /** the music queue as it was left, for the next start (#491); null: none (stopped, or a video played since) */
    val queue: KeptQueue? = null,
    /** the server that has these lists (data/ServerSync): they went up once, and from then on only what changes does */
    val sentTo: String = "",
)
