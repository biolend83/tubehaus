package app.tubehaus.ios

import androidx.compose.runtime.snapshotFlow
import app.tubehaus.engine.Video
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Screen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSURL
import platform.Foundation.NSUserActivity

/**
 * Handoff: the video playing here shows up on your other iPhone, iPad or Mac (same Apple ID, Bluetooth and Wi-Fi on),
 * at the second it is at. Another TubeHaus takes it in the app; a Mac or a device without TubeHaus opens it in
 * Safari, on YouTube, at the same second. Nothing goes anywhere but your own devices; off while history is off.
 */
internal object Handoff {
    const val TYPE = "app.tubehaus.watch"
    private var act: NSUserActivity? = null

    fun start(app: AppState) {
        app.scope.launch { snapshotFlow { app.playback.video?.id }.collect { update(app) } }
        // where it is: every 15 seconds while it plays, so the other device starts close to here
        app.scope.launch {
            while (true) {
                delay(15_000)
                if (app.player.state.value.playing) update(app)
            }
        }
    }

    /** now, as the app goes to the background (where Handoff is mostly picked up from) */
    fun update(app: AppState) {
        val v = app.playback.video
        if (v == null || v.live || app.store.noHistory) {
            act?.invalidate(); act = null
            return
        }
        val sec = (app.player.state.value.positionMs / 1000).coerceAtLeast(0)
        val a = act ?: NSUserActivity(TYPE).also { act = it }
        a.title = v.title
        a.webpageURL = NSURL(string = "https://www.youtube.com/watch?v=${v.id}" + (if (sec > 5) "&t=${sec}s" else ""))
        a.userInfo = mapOf<Any?, Any?>("id" to v.id, "t" to sec, "len" to v.lengthSec.toLong(), "title" to v.title, "author" to v.author)
        a.eligibleForHandoff = true
        a.eligibleForSearch = false
        a.eligibleForPublicIndexing = false
        a.becomeCurrent()
    }

    /** a video handed over from another device: on at its second (kept as this video's resume point) */
    fun take(app: AppState, id: String, seconds: Long, length: Long, title: String, author: String) {
        val v = Video(id, title, author, lengthSec = length.toInt())
        if (seconds > 5 && !app.store.noHistory) app.store.savePosition(v, seconds, length)
        app.watch(v)
    }

    /** a quick action of the app's icon on the home screen (Info.plist's UIApplicationShortcutItems) */
    fun quick(app: AppState, type: String) {
        when (type.substringAfterLast('.')) {
            "search" -> app.go(Screen.Search())
            "subs" -> app.go(Screen.Subs)
            "downloads" -> app.go(Screen.Downloads)
            "resume" -> app.store.lib.value.hist.firstOrNull()?.let { app.watch(it.video()) } ?: app.go(Screen.History)
        }
    }
}
