package app.tubehaus.ios

import app.tubehaus.ui.AppState
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.outputVolume
import platform.AVFAudio.setActive
import platform.CoreGraphics.CGRectMake
import kotlinx.coroutines.launch
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.MediaPlayer.MPVolumeView
import platform.Network.nw_path_is_constrained
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.UIKit.UIApplication
import platform.UIKit.UISlider
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.darwin.dispatch_get_main_queue

/**
 * What an iPhone needs that Android has had all along: mobile data known as such (the lower quality on it, no
 * saving ahead), the volume swipe on the player, and playing on after a phone call.
 */
internal object PhoneBits {
    /** on mobile data or Low Data Mode (iOS's own "metered") */
    var metered = false
        private set
    private var monitor: Any? = null

    fun start(app: AppState) {
        watchNetwork()
        resumeAfterCalls(app)
    }

    private fun watchNetwork() {
        if (monitor != null) return
        val m = nw_path_monitor_create()
        nw_path_monitor_set_update_handler(m) { path ->
            metered = path != null && (nw_path_is_expensive(path) || nw_path_is_constrained(path))
        }
        nw_path_monitor_set_queue(m, dispatch_get_main_queue())
        nw_path_monitor_start(m)
        monitor = m
    }

    /**
     * A call or an alarm takes the sound: AVPlayer stops by itself. When iOS says it may go on (the call ended),
     * it does, if it was playing before; a video the person had paused stays paused.
     */
    private fun resumeAfterCalls(app: AppState) {
        var wasPlaying = false
        // the player's state is read on a timer, so by the time iOS says "began" it may already say paused:
        // what counts is whether it played a moment ago
        var lastPlaying = 0.0
        app.scope.launch { app.player.state.collect { if (it.playing) lastPlaying = NSDate().timeIntervalSince1970 } }
        NSNotificationCenter.defaultCenter.addObserverForName(AVAudioSessionInterruptionNotification, null, NSOperationQueue.mainQueue) { n ->
            val info = n?.userInfo ?: return@addObserverForName
            val type = (info[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.unsignedIntegerValue?.toLong() ?: return@addObserverForName
            if (type == 1L) {
                // began
                wasPlaying = app.player.state.value.playing || NSDate().timeIntervalSince1970 - lastPlaying < 1.5
            } else {
                val options = (info[AVAudioSessionInterruptionOptionKey] as? NSNumber)?.unsignedIntegerValue?.toLong() ?: 0L
                runCatching { AVAudioSession.sharedInstance().setActive(true, error = null) }
                if (options and 1L != 0L && wasPlaying && app.playback.video != null) app.player.play()
                wasPlaying = false
            }
        }
    }

    // ------------------------------------------------------------------ volume

    /** iOS lets an app change the volume only through the system's own slider, here kept off screen (no system bubble either) */
    private var volumeView: MPVolumeView? = null

    private fun slider(): UISlider? {
        val v = volumeView ?: MPVolumeView(frame = CGRectMake(-2000.0, -2000.0, 1.0, 1.0)).also { v ->
            v.alpha = 0.01
            v.userInteractionEnabled = false
            val window = UIApplication.sharedApplication.keyWindow ?: UIApplication.sharedApplication.windows.firstOrNull() as? UIWindow ?: return null
            window.addSubview(v)
            volumeView = v
        }
        return findSlider(v)
    }

    private fun findSlider(v: UIView): UISlider? {
        for (s in v.subviews) {
            if (s is UISlider) return s
            (s as? UIView)?.let { findSlider(it) }?.let { return it }
        }
        return null
    }

    fun volume(): Float? {
        // the slider is made first: the swipe that follows needs it there at once
        slider()
        return AVAudioSession.sharedInstance().outputVolume
    }

    fun setVolume(v: Float) {
        slider()?.setValue(v.coerceIn(0f, 1f), animated = false)
    }

    // ------------------------------------------------------------------ haptics

    private val light by lazy { platform.UIKit.UIImpactFeedbackGenerator(platform.UIKit.UIImpactFeedbackStyle.UIImpactFeedbackStyleLight) }
    private val medium by lazy { platform.UIKit.UIImpactFeedbackGenerator(platform.UIKit.UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium) }
    private val heavy by lazy { platform.UIKit.UIImpactFeedbackGenerator(platform.UIKit.UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy) }
    private val select by lazy { platform.UIKit.UISelectionFeedbackGenerator() }
    private val note by lazy { platform.UIKit.UINotificationFeedbackGenerator() }

    /**
     * The Taptic Engine for every kind the app plays, as Android's motor does (Compose's own path on iOS knows
     * only a long press and a text handle): the same weights, iOS's own feel. False: not played.
     */
    fun haptic(t: androidx.compose.ui.hapticfeedback.HapticFeedbackType): Boolean {
        val k = androidx.compose.ui.hapticfeedback.HapticFeedbackType
        return runCatching {
            when (t) {
                k.SegmentFrequentTick, k.TextHandleMove, k.SegmentTick -> select.selectionChanged()
                k.GestureThresholdActivate, k.ContextClick, k.ToggleOff, k.VirtualKey -> light.impactOccurred()
                k.ToggleOn, k.GestureEnd -> medium.impactOccurred()
                k.LongPress -> heavy.impactOccurred()
                k.Confirm -> note.notificationOccurred(platform.UIKit.UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)
                k.Reject -> note.notificationOccurred(platform.UIKit.UINotificationFeedbackType.UINotificationFeedbackTypeError)
                else -> return false
            }
            true
        }.getOrDefault(false)
    }
}
