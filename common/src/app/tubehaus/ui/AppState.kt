package app.tubehaus.ui

import kotlin.concurrent.Volatile
import app.tubehaus.engine.TvAccount
import app.tubehaus.engine.Sys
import app.tubehaus.engine.readTextOrNull
import app.tubehaus.engine.YouTube
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tubehaus.data.Settings
import app.tubehaus.data.Store
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Remote
import app.tubehaus.engine.Video
import app.tubehaus.engine.urlDecode
import app.tubehaus.rec.Feed
import app.tubehaus.rec.Recommender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

sealed interface Screen {
    data object Home : Screen
    data object Shorts : Screen
    data object Subs : Screen
    data object Library : Screen
    data object Settings : Screen
    data object Learned : Screen
    /** Settings → Home page → Your interests: the topic picker of the first start, again */
    data object Interests : Screen
    /** one of Settings.feeds, by its name */
    data class Feed(val name: String) : Screen
    data object History : Screen
    /** every playlist (Library's "View all") */
    data object Playlists : Screen
    data class Search(val query: String = "") : Screen
    data class Watch(val id: String) : Screen
    data class Channel(val id: String, val name: String = "") : Screen
    /** [seed]: a Mix's video (engine.Playlist.seed), which YouTube needs to list it */
    data class Playlist(val id: String, val title: String = "", val seed: String = "") : Screen
    /** a list kept on this device: "wl", "likes" or one of your playlists (HP...) */
    data class Local(val key: String) : Screen
    /** the subscribed channels, to remove some or all */
    data object ManageSubs : Screen
    /** videos saved on this device */
    data object Downloads : Screen
    /** one of YouTube's topic pages (TOPICS): Music, Live, News... */
    data class Topic(val key: String) : Screen
    /** the music tab: search, recent songs, albums and artists */
    data object Music : Screen
    /** the music tab's search on a page of its own (the phone's opened-up bar) */
    data object MusicSearch : Screen
    /** the songs you liked and played, the albums and artists you opened */
    data object MusicLibrary : Screen
    /** what is playing as music: the cover, the lyrics, the queue */
    data object NowPlaying : Screen
    data class Album(val id: String, val title: String = "") : Screen
    data class Artist(val id: String, val name: String = "") : Screen
    /** one category of Settings ("display", "player"...); a search through all of them when [query] is set */
    data class SettingsPage(val key: String) : Screen
    /** Settings → Wellbeing: watch time by day, channel and month */
    data object Stats : Screen
    /** the TV home's recommendations as a page of their own, more coming as you go down */
    data object Recommended : Screen
    /** the bell: new uploads from the subscriptions since it was last opened */
    data object Notifications : Screen
    /** what a paid YouTube plan sells and TubeHaus does for free, each with its switch */
    data object Perks : Screen
}

/** the screens a tab opens: going to one starts over from it (Music and Live are tabs at the top on phones) */
val TABS = listOf(Screen.Home, Screen.Shorts, Screen.Subs, Screen.Library, Screen.Music) + TOP_TOPICS.map { Screen.Topic(it) }

/** [parent]: the app's first window, when this is another one (a video opened with a middle click) */
class AppState(val platform: Platform, val store: Store, private val parent: AppState? = null) {
    /** another window of the app: the library is the first one's, the start-up things (updates, sync, who is watching) are left to it */
    val extra get() = parent != null
    /** the app's first window: this one, or the one it was opened from */
    val first: AppState get() = parent?.first ?: this
    /** the other windows open now (kept by the first one) */
    private val others: MutableList<AppState> = parent?.others ?: ArrayList()
    init { if (parent != null) others += this }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + Quiet)
    /** Final window close, after playback saved its position. The store has its own scope. */
    fun gone() {
        others.remove(this)
        // These connections own sockets and workers outside the window's scope.
        runCatching { casting.close() }
        runCatching { near.sync(false) }
        scope.cancel()
    }

    /** One request can have waiters in several windows. Only the fetch belongs to the first window. */
    internal val streamScope get() = first.scope
    /** F5: bumped to build the page again, which loads it afresh */
    val reload = androidx.compose.runtime.mutableIntStateOf(0)
    val stack = mutableStateListOf<Screen>(if (store.settings.value.homeOff) Screen.Subs else Screen.Home)
    private val homeRoot: Screen get() = if (store.settings.value.homeOff) Screen.Subs else Screen.Home
    val current: Screen get() = stack.last()
    val translations = CommentTranslations()
    init {
        // the YouTube visitor identity is kept with the app's data (never in backups or exports)
        InnerTube.identityFile = platform.dataDir / "identity.json"
        Remote.clientsFile = platform.dataDir / "clients.json"
        Remote.restoreClients()
        if (parent == null) TvAccount.load((platform.dataDir / "tv-account.json").toString())
        // not only once a window draws: the upload alerts and the car read the same feeds without one
        useLanguage(store.settings.value)
    }

    /** the language of the app's words, and the language and region YouTube is asked in */
    fun useLanguage(s: Settings) {
        val lang = s.lang.ifEmpty { "en" }
        L.lang = lang
        InnerTube.hl = if (lang == "zh") "zh-CN" else lang
        InnerTube.gl = InnerTube.region(s.region.ifEmpty { platform.deviceRegion() })
        InnerTube.timeZone = Sys.timeZone(); InnerTube.utcOffset = Sys.utcOffsetMinutes()
    }

    @Volatile private var filling = false

    /**
     * Subscriptions imported from Google Takeout and other apps come without channel pictures
     * (and some without names): look each one up, four at a time.
     */
    fun fillSubInfo() {
        if (filling) return
        val missing = store.lib.value.subs.filter { (cid, s) -> s.thumb.isEmpty() || s.name.isEmpty() || s.name == cid }.keys.take(500)
        if (missing.isEmpty()) return
        filling = true
        scope.launch {
            try {
                val gate = kotlinx.coroutines.sync.Semaphore(4)
                kotlinx.coroutines.coroutineScope {
                    for (cid in missing) launch {
                        gate.acquire()
                        try {
                            val c = YouTube.channel(cid)
                            store.updateSub(cid, c.name, c.avatar)
                        } catch (_: Exception) {
                        } finally { gate.release() }
                    }
                }
            } finally { filling = false }
        }
    }

    /** full screen on a wide screen: the comments beside the video */
    var fsComments by mutableStateOf(false)
    /** Home shows things outside what you usually watch */
    var discover by mutableStateOf(store.settings.value.homeStart == 1)
    /** Home leaves out subscribed channels and what was watched ("New to you", as YouTube's chip) */
    var newToYou by mutableStateOf(store.settings.value.homeStart == 2)

    /** the library shared with a TubeHaus server, when one is connected in Settings */
    val sync: app.tubehaus.data.ServerSync by lazy { parent?.sync ?: app.tubehaus.data.ServerSync(store, scope) }
    private val watchedBusy = HashSet<String>()

    fun setWatched(v: Video, watched: Boolean) {
        if (!app.tubehaus.data.Watched.isValidVideoId(v.id)) return
        if (!watchedBusy.add(v.id)) return
        val knownLen = app.tubehaus.rec.Lengths.of(v).takeIf { it > 0 }
            ?: playback.video?.takeIf { it.id == v.id && it.lengthSec > 0 }?.lengthSec
            ?: playback.stream?.takeIf { it.id == v.id && it.lengthSec > 0 }?.lengthSec
            ?: (if (playback.video?.id == v.id) (player.state.value.durationMs / 1000).toInt().takeIf { it > 0 } else null)
            ?: 0
        val target = if (v.lengthSec > 0 || knownLen <= 0) v else v.copy(lengthSec = knownLen)
        // The library change outlives this window. Only its feedback belongs to the caller.
        val owner = first
        val person = store.people.value.current
        val change = owner.scope.async {
            if (owner.store.people.value.current != person) throw kotlinx.coroutines.CancellationException()
            val err = owner.sync.setWatched(target, watched)
            if (err == null) {
                owner.playback.onWatchedChanged(target.id, watched)
                for (other in owner.others) other.playback.onWatchedChanged(target.id, watched)
            }
            err
        }
        scope.launch {
            try {
                val err = change.await()
                if (store.people.value.current != person) return@launch
                if (err == null) {
                    toast(tr(if (watched) "Marked as watched" else "Marked as not watched"))
                } else {
                    toast(serverProblem(err))
                }
            } finally {
                watchedBusy.remove(v.id)
            }
        }
    }

    /** a newer version to offer, found by [checkForUpdates] */
    var update by mutableStateOf<Remote.Release?>(null)

    /** each time the app opens (at most every 10 minutes) unless [now]; [quiet]: say nothing when there is nothing new */
    fun checkForUpdates(now: Boolean = false, quiet: Boolean = true) {
        val set = store.settings.value
        // iOS: installed by hand (Sideloadly, AltStore), so a newer version opens its release page; the engine's fixes come here too
        if (!now && (!set.checkUpdates || Sys.nowMs() - set.checkedAt < 10 * 60_000L)) return
        scope.launch {
            store.settings.update { it.copy(checkedAt = Sys.nowMs()) }
            Remote.refreshClients()
            if (!platform.updates) return@launch
            val os = Sys.osName()
            // Linux: the release page, to pick deb/rpm/tar.gz
            // macOS: the Apple Silicon or the Intel build, whichever this Mac runs
            val mac = if (Sys.osArch() == "aarch64") "-mac-arm64.dmg" else "-mac-x64.dmg"
            val desktopFile = when { os.startsWith("Windows") -> ".msi"; os.startsWith("Mac") -> mac; else -> null }
            // one release per version (app-v*) carries every platform's file
            // Android: the APK signed with the same key as this one, or the system refuses it
            // ("App not installed"): TubeHaus-release-*.apk for the release key, TubeHaus-*.apk otherwise
            val pick: ((String) -> Boolean)? = when {
                platform.name != "android" -> desktopFile?.let { f -> { n: String -> n.endsWith(f) } }
                platform.releaseKey -> { n: String -> n.startsWith("TubeHaus-release-") && n.endsWith(".apk") }
                else -> { n: String -> n.endsWith(".apk") && !n.startsWith("TubeHaus-release-") }
            }
            val r = Remote.newerReleaseWhere("app-v", VERSION, pick)
            if (r != null && (now || r.version != store.settings.value.skipVersion)) update = r
            else if (!quiet) toast(tr("TubeHaus is up to date"))
        }
    }

    /** a Wellbeing reminder on screen (a break, today's amount) */
    var reminder by mutableStateOf<String?>(null)
    /** files picked to import: what they hold, on screen for a yes or no before anything is added (importFiles) */
    var importAsk by mutableStateOf<ImportAsk?>(null)
    /** the one-time invitation to the Discord server is up */
    var discord by mutableStateOf(false)
    /**
     * What ended the app last time, when it closed on an error (Android writes it to crash.txt as it ends):
     * offered once, to copy into a bug report, then deleted
     */
    var crash by mutableStateOf(runCatching {
        val f = platform.dataDir / "crash.txt"
        f.readTextOrNull()?.also { okio.FileSystem.SYSTEM.delete(f) }?.takeIf { it.isNotBlank() }
    }.getOrNull())

    /**
     * Once ever, a minute after the app opens: the Discord server, for someone who has used the app a while
     * (ten videos watched or ten subscriptions), not on a TV (no browser to open it in) or in kids mode, and
     * not over another dialog.
     */
    fun inviteToDiscordSoon() {
        val s = store.settings.value
        if (s.discordAsked || s.kids || platform.tv) return
        scope.launch {
            kotlinx.coroutines.delay(60_000)
            val l = store.lib.value
            val now = store.settings.value
            if (now.discordAsked || now.kids || (l.hist.size < 10 && l.subs.size < 10)) return@launch
            if (update != null || whatsNew != null || reminder != null) return@launch
            discord = true
        }
    }

    /** the release notes on screen (WhatsNewDialog); empty while they load */
    var whatsNew by mutableStateOf<List<Remote.Notes>?>(null)

    /** Settings → What's new: the last few versions */
    fun showWhatsNew() {
        whatsNew = emptyList()
        scope.launch {
            val all = Remote.releaseNotes()
            if (all == null) { whatsNew = null; toast(tr("Couldn't reach GitHub")); return@launch }
            whatsNew = all.filter { !Remote.newer(it.version, VERSION) }.take(6).ifEmpty { null }
        }
    }

    /**
     * Once after an update: what changed since the version opened before (only this one's when
     * that's unknown, coming from 0.5.14 or older). Not on a new install, and only with the update
     * check on, which is what lets the app look at GitHub.
     */
    fun whatsNewAfterUpdate() {
        val s = store.settings.value
        if (s.seenVersion == VERSION) return
        val used = s.welcomed || store.lib.value.subs.isNotEmpty()
        if (!used || !s.checkUpdates || !platform.updates || (s.seenVersion.isNotEmpty() && !Remote.newer(VERSION, s.seenVersion))) {
            store.settings.update { it.copy(seenVersion = VERSION) }
            return
        }
        scope.launch {
            // no answer from GitHub: try again next time the app opens
            val all = Remote.releaseNotes() ?: return@launch
            store.settings.update { it.copy(seenVersion = VERSION) }
            val since = s.seenVersion
            val list = all.filter { !Remote.newer(it.version, VERSION) && (if (since.isEmpty()) it.version == VERSION else Remote.newer(it.version, since)) }.take(5)
            if (list.isNotEmpty()) whatsNew = list
        }
    }

    val feed = Feed(store, platform.weak)
    val rec = Recommender(store, feed)
    val near by lazy { NearbyHub(this) }
    /** send to TV through the connected TubeHaus server */
    val serverCast by lazy { ServerCast(this) }
    /** the player in use: this device's own, or a TV's while casting. Every Play goes through it, so a song waiting
     *  unloaded (#491) loads then. Made on first use, never while this is made: Android's player asks for this then */
    val player by lazy { SwitchPlayer(platform.player, scope).also { it.playUnloaded = { playback.playUnloaded() } } }
    /** the speed < and >, the wheel over the speed button and its click last asked for, while the player catches up to it */
    internal var speedAsk: SpeedAsk? = null
    val casting by lazy { Casting(this) }
    val playback = Playback(this)
    /** videos saved to watch without internet */
    val offline by lazy { Offline(this) }
    val snackbar = SnackbarHostState()

    var fullscreen by mutableStateOf(false)
    /** each search as it was left (its filters, results and scroll), by its words, for when Back returns to it:
     *  a new search is a page of its own, so Back goes to the one before (Discord: as YouTube does) */
    internal val searchMemos = Capped<String, SearchMemo>(8)
    /** counts searches made (not Back to one): a search made again, the same words or not, starts fresh at the top */
    internal var searchRun by mutableStateOf(0)
    /** the top bar searched the words the search page already shows: that page starts them again */
    internal var searchAgain by mutableStateOf<Pair<String, Int>?>(null)
    /** a channel tab's loaded videos and where it was scrolled, for Back from a video opened there (Discord: it started
     *  over at the top); a channel opened anew starts fresh */
    internal val keptPages = Capped<Any, Any>(24)
    /** the sound's pitch in semitones (Speed page), for this session */
    var pitch by mutableStateOf(0f)
    /** Android picture-in-picture: only the video is drawn */
    var pip by mutableStateOf(false)
    /** the Shorts screen's keys while it is open (up and down change the Short) */
    var shortsKeys: ((androidx.compose.ui.input.key.Key) -> Boolean)? = null

    /** Shorts are hidden everywhere: by their own switch or by calm mode */
    val noShorts: Boolean get() = store.settings.value.let { it.calm || it.hideShorts }

    /** how the last page change went, for its animation: 1 forward, -1 back, 0 to a tab */
    var lastMove = 0
    /** Android 14+'s back gesture under way (predictive back): 0..1 how far, and from which side; the page shrinks to it */
    var backPeek by mutableStateOf(0f)
    var backFromRight by mutableStateOf(false)
    /** counts taps on the tab that is already open: its list goes back to the top (Refreshable) */
    var reselect by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** the pages Back left, newest last: Forward opens them again; going anywhere else forgets them */
    val ahead = mutableStateListOf<Screen>()

    /** there is a page to go back to (the side menu's Back button) */
    val canBack: Boolean get() = stack.size > 1 || stack.lastOrNull() != homeRoot

    fun forward(): Boolean {
        if (fullscreen || ahead.isEmpty()) return false
        val s = ahead.removeAt(ahead.size - 1)
        lastMove = 1
        // a video that was closed meanwhile is opened again
        if (s is Screen.Watch && playback.video?.id != s.id) playback.open(Video(s.id, ""))
        if (s is Screen.Watch) stack.removeAll { it is Screen.Watch }
        stack.add(s)
        return true
    }

    /** the tab open on a channel's page, kept while that page is in the stack: back from a short or a
     *  video opened from its Shorts or Videos tab lands on the same tab */
    val channelTabs = mutableMapOf<String, String?>()

    /** the pages each tab was left on (Library → a playlist, say), opened again when that tab is chosen */
    private val tabPages = mutableMapOf<Screen, List<Screen>>()

    fun go(s: Screen) {
        ahead.clear()
        // a channel opened anew starts on its first tab
        if (s is Screen.Channel) { channelTabs.remove(s.id); keptPages.keys.removeAll { k -> ((k as? Pair<*, *>)?.second as? Triple<*, *, *> ?: k as? Triple<*, *, *>)?.first == s.id } }
        if (s in TABS) {
            if (stack.size == 1 && stack[0] == s) { reselect++; return }
            lastMove = 0
            val from = stack[0]
            // its own tab again: back to the top of it. Another: this one's pages wait for the way back,
            // and that one opens on the page it was left on (as YouTube's app)
            if (from == s) tabPages.remove(s)
            else if (from in TABS) tabPages[from] = stack.filter { it !is Screen.Watch }
            val saved = if (from == s) null else tabPages.remove(s)?.takeIf { it.size > 1 && it[0] == s }
            stack.clear()
            if (saved != null) stack.addAll(saved) else stack.add(s)
            return
        }
        lastMove = 1
        // opening the video that is already open just returns to it
        if (s is Screen.Watch) stack.removeAll { it is Screen.Watch }
        stack.add(s)
    }

    /**
     * Opens [s] as one of the pages of the tab [root] (the phone's opened-up bar): the tab stays
     * underneath, so Back from it returns to the tab.
     */
    fun goUnder(root: Screen, s: Screen) {
        if (s == root) { go(root); return }
        ahead.clear()
        lastMove = if (stack.firstOrNull() == root) 1 else 0
        stack.clear(); stack.add(root); stack.add(s)
    }

    /** false when there is nowhere to go back to (the app may close) */
    /** the TV's pages: Back first moves to the menu, and on Home asks to be pressed again (TvApp) */
    var tvBack: (() -> Boolean)? = null
    /** what's open on the page in front (a panel, lyrics...): Back closes the newest one first; see BackHook */
    val backHooks = mutableListOf<() -> Boolean>()

    fun back(hooks: Boolean = true): Boolean {
        if (hooks) {
            for (h in backHooks.toList().asReversed()) if (h()) return true
            tvBack?.let { if (it()) return true }
        }
        if (fullscreen) { setFull(false); return true }
        if (stack.size > 1) { lastMove = -1; ahead.add(stack.removeAt(stack.size - 1)); return true }
        if (stack.last() != homeRoot) { lastMove = 0; stack[0] = homeRoot; return true }
        return false
    }

    /** [portrait]: stay upright whatever the video's shape (pulled down on the watch page) */
    fun setFull(on: Boolean, portrait: Boolean = false) {
        fullscreen = on
        if (on) platform.fullscreenPortrait(portrait || playback.stream?.video?.maxByOrNull { it.height }?.let { it.height > it.width } == true)
        platform.setFullscreen(on)
    }

    /** the TV has asked "Who's watching?" since it opened (or there is only one person) */
    var whoAsked by mutableStateOf(parent != null)
    /** the TV's menu asks it again, to switch people (#671); Back leaves everything as it was */
    var whoAgain by mutableStateOf(false)

    /** the list of chapters is open (kept here, not in the player's controls: they hide while the video plays) */
    var chaptersOpen by mutableStateOf(false)

    /** someone else uses the app now: their library, recommendations, settings and server login. False, with a message,
     *  when this person's things couldn't be put away (a full disk, a file held by another program): they stay then */
    fun switchPerson(id: String): Boolean {
        if (id == store.people.value.current) return true
        // in every window: what plays on would go into the next person's history. Their music queue stays theirs (#491)
        val windows = listOf(parent ?: this) + others
        for (w in windows) { w.playback.close(keep = true); if (w.fullscreen) w.setFull(false) }
        sync.personLeaves()
        try { store.switchPerson(id) } catch (e: Exception) {
            app.tubehaus.engine.Diag.note("person", e)
            // the video is closed by now: its page would be empty
            for (w in windows) {
                w.stack.removeAll { it is Screen.Watch || it is Screen.NowPlaying }
                if (w.stack.isEmpty()) w.stack.add(homeRoot)
            }
            // the music that stays is theirs: back, paused (#491)
            (parent ?: this).playback.resumeQueue()
            sync.syncNow()
            toast(tr("Something went wrong"))
            return false
        }
        sync.personChanged()
        forgetHome(); forgetTvHome(); forgetMusicSearch(); forgetTalks()
        for (w in windows) w.startOver()
        // and theirs comes back, paused where they left it
        (parent ?: this).playback.resumeQueue()
        sync.syncNow()
        return true
    }

    /** for someone else: nothing of what the last person opened, searched or was shown is left in this window */
    private fun startOver() {
        // "Undo" would put it into the next person's library
        toastJob?.cancel()
        tabPages.clear(); ahead.clear(); channelTabs.clear(); searchMemos.clear(); keptPages.clear()
        searchAgain = null; shortFirst = null; channelShorts = emptyList(); shortsNext = emptyList()
        feed.startOver(); rec.startOver(); serverHome = emptyList()
        discover = store.settings.value.homeStart == 1
        newToYou = store.settings.value.homeStart == 2
        stack.clear(); stack.add(homeRoot)
        // the page may be the same one: built again all the same
        reload.value++
    }

    /** the server's Home as it last came: more of it shows as the page goes down */
    private var serverHome: List<Video> = emptyList()

    /**
     * Home's next [n] videos: made on this device, or with Settings → Home from the server the list the account's web
     * page shows (#622), without what is hidden here. Once all of that is shown, and when the server has none or doesn't
     * answer, this device goes on with its own.
     */
    suspend fun homeFeed(n: Int, skip: Set<String> = emptySet()): List<Video> {
        val s = store.settings.value
        if (s.serverHome && app.tubehaus.data.RecSync.on(s)) {
            if (skip.isEmpty()) serverHome = sync.home().orEmpty()
            val t = store.taste.value
            val not = t.hiddenVideos.toSet() + store.lib.value.dislikes + skip
            val got = serverHome.filter { it.id !in not && it.channelId !in t.hiddenChannels }.let(rec::withoutSongs).take(n)
            if (got.isNotEmpty()) return got
        }
        return rec.home(n, skip)
    }

    /** a Short opened from a list: the Shorts player starts on it (then goes on with others) */
    var shortFirst: Video? = null
    /** the Shorts of the channel page last open (its Shorts tab), and the ones the Shorts player plays after [shortFirst] */
    var channelShorts: List<Video> = emptyList()
    var shortsNext: List<Video> = emptyList()

    /** [title]: the name of the list [queue] comes from, shown above it on the watch page; [before]: the videos ahead of
     *  [v] in that list (one picked from the middle of it), there in the list's box too */
    fun watch(v: Video, queue: List<Video> = emptyList(), title: String? = null, before: List<Video> = emptyList(), startSec: Long? = null) {
        // a middle click: in a window of its own
        if (NewWindow.next && !v.short) { NewWindow.next = false; if (platform.newWindow(v, queue)) return }
        // a Short plays upright in the Shorts player, as on YouTube, not in the wide video page
        if (v.short && !noShorts) {
            playback.close()
            shortFirst = v
            // opened on a channel: that channel's next Shorts come first
            shortsNext = if (current is Screen.Channel && store.settings.value.shortsSameChannel) {
                val src = if (channelShorts.any { it.id == v.id }) channelShorts.dropWhile { it.id != v.id }.drop(1) else queue
                src.filter { it.short && it.id != v.id }.take(60)
            } else emptyList()
            // on top of where it was tapped, so Back returns there (the Shorts tab itself starts over)
            ahead.clear(); lastMove = 1
            if (current != Screen.Shorts) stack.add(Screen.Shorts)
            return
        }
        // the video already playing (the mini player's): its page opens where it is, not from the start (Discord, as YouTube)
        if (playback.video?.id == v.id && !playback.music && playback.stream?.id == v.id) { go(Screen.Watch(v.id)); return }
        playback.open(v, queue, startSec, title = title, before = before)
        go(Screen.Watch(v.id))
    }

    /** a downloader app (YTDLnis, Seal) takes the link; without one, say which to get */
    fun download(v: Video) {
        if (!platform.externalDownload("https://www.youtube.com/watch?v=${v.id}")) toast(tr("Install YTDLnis or Seal to download videos"))
    }

    /** A link in a description or a post: YouTube's own (videos, channels, playlists, #tags) open here, the rest in the browser. */
    fun openLink(url: String) {
        val u = if (url.startsWith("www.")) "https://$url" else url
        if (!Regex("^https?://([\\w-]+\\.)?(youtube\\.com|youtu\\.be)/", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
            platform.openExternal(u); return
        }
        Regex("/hashtag/([^/?#]+)").find(u)?.let { go(Screen.Search("#" + urlDecode(it.groupValues[1]))); return }
        scope.launch {
            val r = runCatching { YouTube.resolve(u) }.getOrNull()
            when (r?.first) {
                "video" -> watch(Video(r.second, ""), startSec = linkTime(u))
                "playlist" -> go(Screen.Playlist(r.second))
                "channel" -> go(Screen.Channel(r.second))
                else -> platform.openExternal(u)
            }
        }
    }

    /** a video's link to share: on the TubeHaus server the library syncs with, if there is one (as its web page does), else YouTube's */
    fun videoLink(id: String): String = linkServer()?.let { "$it/watch?v=$id" } ?: "https://youtu.be/$id"

    /** the server the library syncs with, as links to it begin; null without one, or with YouTube's own links chosen (#714) */
    private fun linkServer(): String? = store.settings.value.takeIf { !it.shareYouTube }?.server?.trim()?.trimEnd('/')?.takeIf { it.startsWith("http") }

    /** a Short's link, on the server as for a video */
    fun shortsLink(id: String): String = linkServer()?.let { "$it/shorts/$id" } ?: "https://youtube.com/shorts/$id"

    /** a channel's link: the server's page of it, else YouTube's by its handle */
    fun channelLink(id: String, handle: String): String =
        linkServer()?.let { "$it/channel/$id" } ?: ("https://www.youtube.com/" + (handle.takeIf { it.startsWith("@") } ?: "channel/$id"))

    /** a playlist's link; a Mix opens from its video ([seed]) */
    fun playlistLink(id: String, seed: String?): String {
        val srv = linkServer()
        return if (id.startsWith("RD") && seed != null) (srv?.let { "$it/watch?v=$seed&list=$id" } ?: "https://www.youtube.com/watch?v=$seed&list=$id")
        else srv?.let { "$it/playlist?list=$id" } ?: "https://www.youtube.com/playlist?list=$id"
    }

    fun share(title: String, url: String) {
        if (!platform.share(title, url)) toast(tr("Link copied"))
    }

    /** a short message at the bottom; a newer one replaces the one showing (quick key presses don't queue up, #107) */
    private var toastJob: kotlinx.coroutines.Job? = null
    fun toast(msg: String) {
        // cancelling the last one takes it off the screen, or out of the queue if it hasn't shown yet
        toastJob?.cancel()
        toastJob = scope.launch { snackbar.showSnackbar(msg) }
    }

    /** a message with a button (Undo, ...), shown a little longer; [onAction] runs when the button is pressed */
    fun toast(msg: String, action: String, onAction: () -> Unit) {
        toastJob?.cancel()
        toastJob = scope.launch {
            val r = snackbar.showSnackbar(msg, actionLabel = action, duration = androidx.compose.material3.SnackbarDuration.Long)
            if (r == androidx.compose.material3.SnackbarResult.ActionPerformed) onAction()
        }
    }

    /**
     * Once, ever: after the fifth video watched for a while, or the first cast to a TV, a small note
     * with a link to star the project on GitHub. Not on TVs (no browser to open it), never again after.
     */
    fun starNote(cast: Boolean = false) {
        val s = store.settings.value
        if (s.starAsked || platform.tv) return
        if (!cast) {
            store.settings.update { it.copy(watchedCount = it.watchedCount + 1) }
            if (s.watchedCount + 1 < 5) return
        }
        store.settings.update { it.copy(starAsked = true) }
        scope.launch {
            val r = snackbar.showSnackbar(tr("Enjoying TubeHaus? A star on GitHub helps others find it."), actionLabel = tr("Star"),
                withDismissAction = true, duration = androidx.compose.material3.SnackbarDuration.Long)
            if (r == androidx.compose.material3.SnackbarResult.ActionPerformed) platform.openExternal("https://github.com/biolend83/tubehaus")
        }
    }
}

/** a map that keeps only its newest entries (Kotlin/Native's LinkedHashMap can't be extended) */
internal class Capped<K, V>(private val max: Int, private val m: LinkedHashMap<K, V> = LinkedHashMap()) : MutableMap<K, V> by m {
    override fun put(key: K, value: V): V? {
        val old = m.remove(key); m[key] = value
        while (m.size > max) m.remove(m.keys.first())
        return old
    }
}

/** the second a video's link starts at: t=300, t=300s, t=1h2m3s (also #t=, start=); null: from the start, or where it was left */
fun linkTime(url: String): Long? {
    val t = Regex("[?&#](?:t|start|time_continue)=([0-9hms]+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.lowercase() ?: return null
    val m = Regex("(?:(\\d{1,3})h)?(?:(\\d{1,4})m)?(?:(\\d{1,6})s?)?").matchEntire(t) ?: return null
    fun n(i: Int) = m.groupValues[i].toLongOrNull() ?: 0L
    return (n(1) * 3600 + n(2) * 60 + n(3)).takeIf { it > 0 }
}
