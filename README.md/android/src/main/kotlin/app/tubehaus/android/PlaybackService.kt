package app.tubehaus.android

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Puts the app's one player in a media session: notification, lock screen, headset buttons, background play,
 * and Android Auto, which browses the lists [CarLibrary] gives it.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val scope = MainScope()

    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_notification) })
        val car = CarLibrary(this)
        val carPlayer = CarPlayer(this, tube.platform.androidPlayer.exo, car)
        session = MediaLibrarySession.Builder(this, carPlayer, car).setSessionActivity(open).build()
        // the car and notification controls follow what plays, what is liked, and music shuffle/repeat
        val app = tube.state
        scope.launch {
            combine(
                app.player.state.map { it.videoId }.distinctUntilChanged(),
                app.store.lib.state.map { l -> l.likes.map { it.id } }.distinctUntilChanged(),
                app.store.music.state.map { m -> m.liked.map { it.id } }.distinctUntilChanged(),
                app.playback.controls,
            ) { _, _, _, ctrl -> car.liked() to ctrl }
                .distinctUntilChanged().collect {
                    carPlayer.notifyMusicControlsChanged()
                    session?.setMediaButtonPreferences(car.mediaButtons())
                }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // swiped away from recents while paused, or while playing unless Settings says to go on: stop and close
        val p = session?.player
        val goOn = tube.state.store.settings.value.playAfterSwipe
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || !goOn) {
            p?.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session?.run { release() }   // the player itself belongs to the app and stays
        session = null
        super.onDestroy()
    }
}
