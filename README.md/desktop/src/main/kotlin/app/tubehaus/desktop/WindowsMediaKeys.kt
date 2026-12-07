package app.tubehaus.desktop

import app.tubehaus.ui.AppState
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.launch

/**
 * The keyboard's media keys (play/pause, next, previous, stop) on Windows. Windows sends them to the window in
 * front, and the app's window (drawn by Compose, the picture by libmpv) doesn't answer them, so they did
 * nothing. A low-level keyboard hook on a thread of its own sees them. While TubeHaus is in front and a video or
 * song is loaded the app answers them; otherwise they pass on (to its media session too, see WindowsMediaSession).
 */
class WindowsMediaKeys(private val app: AppState) {
    private interface User32 : Library {
        fun SetWindowsHookExW(idHook: Int, fn: Hook, module: Pointer?, threadId: Int): Pointer?
        fun CallNextHookEx(hook: Pointer?, code: Int, wParam: Long, lParam: Pointer?): Long
        fun GetMessageW(msg: Pointer, window: Pointer?, min: Int, max: Int): Int
        fun GetForegroundWindow(): Pointer?
        fun GetWindowThreadProcessId(window: Pointer?, pid: Pointer?): Int
    }

    private interface Kernel32 : Library {
        fun GetModuleHandleW(name: String?): Pointer?
    }

    /** WH_KEYBOARD_LL's callback; the 64-bit Windows the app is built for passes WPARAM and LRESULT as 64 bits */
    fun interface Hook : Callback {
        fun invoke(code: Int, wParam: Long, lParam: Pointer?): Long
    }

    private var user32: User32? = null
    private var hook: Pointer? = null
    // JNA keeps only a weak reference to a callback: held here for as long as the app runs
    private val proc = Hook { code, wParam, lParam -> onKey(code, wParam, lParam) }

    fun start() {
        if (!System.getProperty("os.name").startsWith("Windows") || System.getProperty("os.arch") !in setOf("amd64", "x86_64")) return
        Thread({
            runCatching {
                val u = Native.load("user32", User32::class.java)
                val module = Native.load("kernel32", Kernel32::class.java).GetModuleHandleW(null)
                user32 = u
                hook = u.SetWindowsHookExW(WH_KEYBOARD_LL, proc, module, 0)
                if (hook == null) { System.err.println("media keys: couldn't hook the keyboard"); return@runCatching }
                // a hook is called from the message loop of the thread that set it
                val msg = Memory(64)
                while (u.GetMessageW(msg, null, 0, 0) > 0) { }
            }.onFailure { System.err.println("media keys: ${it.message}") }
        }, "media-keys").apply { isDaemon = true }.start()
    }

    private fun onKey(code: Int, wParam: Long, lParam: Pointer?): Long {
        val next = { user32?.CallNextHookEx(hook, code, wParam, lParam) ?: 0L }
        if (code != HC_ACTION || lParam == null) return next()
        val key = lParam.getInt(0)         // KBDLLHOOKSTRUCT.vkCode
        if (key != VK_NEXT && key != VK_PREV && key != VK_STOP && key != VK_PLAY_PAUSE) return next()
        // nothing loaded: the keys stay for whatever else plays
        if (app.playback.video == null && app.playback.song == null) return next()
        // another app in front: the keys go on to Windows, which hands them to the player that played last
        // (TubeHaus too, through its media session); taking them here paused TubeHaus while music played elsewhere
        if (!inFront()) return next()
        if (wParam == WM_KEYDOWN.toLong()) app.scope.launch { pressed(key) }
        return 1L                          // taken (the key's release too)
    }

    private val pid = ProcessHandle.current().pid().toInt()
    private val pidOut = Memory(4)

    /** the window in front is one of TubeHaus's own */
    private fun inFront(): Boolean {
        val u = user32 ?: return false
        val w = u.GetForegroundWindow() ?: return false
        u.GetWindowThreadProcessId(w, pidOut)
        return pidOut.getInt(0) == pid
    }

    private fun pressed(key: Int) {
        val p = app.player
        when (key) {
            VK_PLAY_PAUSE -> if (p.state.value.playing) p.pause() else p.play()
            VK_STOP -> p.pause()
            VK_NEXT -> app.playback.skipNext()
            VK_PREV -> app.playback.previous()
        }
    }

    private companion object {
        const val WH_KEYBOARD_LL = 13
        const val HC_ACTION = 0
        const val WM_KEYDOWN = 0x0100
        const val VK_NEXT = 0xB0
        const val VK_PREV = 0xB1
        const val VK_STOP = 0xB2
        const val VK_PLAY_PAUSE = 0xB3
    }
}
