package app.tubehaus.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.awt.Frame

/**
 * The bits of the Windows window the JVM doesn't reach: a dark title bar (Windows 10 20H1+ / 11),
 * and real full screen, which takes the title bar and borders off the window and covers the
 * whole monitor (Java's own full screen leaves the title bar on a decorated window).
 */
object WinFrame {
    @Suppress("FunctionName")
    private interface User32 : Library {
        fun GetWindowLongPtrW(hwnd: Pointer, index: Int): Long
        fun SetWindowLongPtrW(hwnd: Pointer, index: Int, value: Long): Long
        fun SetWindowPos(hwnd: Pointer, after: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Boolean
        fun GetWindowRect(hwnd: Pointer, rect: Memory): Boolean
        fun MonitorFromWindow(hwnd: Pointer, flags: Int): Pointer?
        fun GetMonitorInfoW(monitor: Pointer, info: Memory): Boolean
        fun GetWindowPlacement(hwnd: Pointer, wp: Memory): Boolean
        fun SetWindowPlacement(hwnd: Pointer, wp: Memory): Boolean
    }

    @Suppress("FunctionName")
    private interface Dwm : Library {
        fun DwmSetWindowAttribute(hwnd: Pointer, attribute: Int, value: IntByReference, size: Int): Int
    }

    @Suppress("FunctionName")
    private interface Ole32 : Library {
        fun CoInitializeEx(reserved: Pointer?, flags: Int): Int
        fun CoCreateInstance(clsid: Memory, outer: Pointer?, context: Int, iid: Memory, out: com.sun.jna.ptr.PointerByReference): Int
    }

    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val user32 by lazy { runCatching { Native.load("user32", User32::class.java) }.getOrNull() }
    private val dwm by lazy { runCatching { Native.load("dwmapi", Dwm::class.java) }.getOrNull() }

    private const val GWL_STYLE = -16
    private const val WS_CAPTION = 0x00C00000L
    private const val WS_THICKFRAME = 0x00040000L
    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_NOZORDER = 0x0004
    private const val SWP_NOACTIVATE = 0x0010
    private const val SWP_FRAMECHANGED = 0x0020
    private const val SWP_NOOWNERZORDER = 0x0200
    private const val MONITOR_DEFAULTTONEAREST = 2

    private var savedStyle = 0L
    private var savedRect: IntArray? = null

    private fun hwnd(f: Frame): Pointer? = if (windows && f.isDisplayable) Native.getComponentPointer(f) else null

    /**
     * The size and place the window takes when it is no longer maximized ([w]×[h] in the scaled units, centred
     * on its screen), it is (or becomes) maximized. Opened straight over the whole screen, it would otherwise
     * stay that big when un-maximized.
     */
    fun normalBounds(f: Frame, w: Int, h: Int) {
        val hw = hwnd(f) ?: return
        val u = user32 ?: return
        val scale = f.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
        val area = f.graphicsConfiguration?.bounds ?: return
        // WINDOWPLACEMENT: length, flags, showCmd, ptMinPosition, ptMaxPosition, rcNormalPosition (physical pixels)
        val wp = Memory(44).apply { clear(); setInt(0, 44) }
        if (!u.GetWindowPlacement(hw, wp)) return
        val pw = (w * scale).toInt(); val ph = (h * scale).toInt()
        val left = ((area.x + (area.width - w) / 2) * scale).toInt().coerceAtLeast(0)
        val top = ((area.y + (area.height - h) / 2) * scale).toInt().coerceAtLeast(0)
        wp.setInt(28, left); wp.setInt(32, top); wp.setInt(36, left + pw); wp.setInt(40, top + ph)
        // shown maximized (SW_SHOWMAXIMIZED), whether or not it is yet: this only sets where it goes back to
        wp.setInt(8, 3)
        u.SetWindowPlacement(hw, wp)
    }

    /** a title bar that matches the app instead of a white one */
    fun darkTitleBar(f: Frame) = titleBar(f, 0x0F, 0x0F, 0x0F)

    /**
     * The title bar in the app's background colour: Windows 10/11 dark or light title bar (and the
     * exact colour on Windows 11); macOS the dark or light window appearance.
     */
    fun titleBar(f: Frame, r: Int, g: Int, b: Int) {
        val dark = (r * 299 + g * 587 + b * 114) / 1000 < 128
        if (isMacOs) {
            // the title bar see-through over the window's own colour, which is the app's: one surface, as Safari's
            (f as? javax.swing.JFrame)?.rootPane?.apply {
                putClientProperty("apple.awt.windowAppearance", if (dark) "NSAppearanceNameDarkAqua" else "NSAppearanceNameAqua")
                putClientProperty("apple.awt.transparentTitleBar", true)
            }
            f.background = java.awt.Color(r, g, b)
            return
        }
        val h = hwnd(f) ?: return
        val d = dwm ?: return
        d.DwmSetWindowAttribute(h, 20, IntByReference(if (dark) 1 else 0), 4)              // DWMWA_USE_IMMERSIVE_DARK_MODE
        d.DwmSetWindowAttribute(h, 35, IntByReference((b shl 16) or (g shl 8) or r), 4)     // DWMWA_CAPTION_COLOR (Windows 11), 0x00BBGGRR
        d.DwmSetWindowAttribute(h, 34, IntByReference((b shl 16) or (g shl 8) or r), 4)     // DWMWA_BORDER_COLOR (Windows 11): no light edge round a dark app
    }

    private val isMacOs = System.getProperty("os.name").startsWith("Mac")

    /** false where it can't be done (not Windows): the caller falls back to Java's full screen */
    fun fullscreen(f: Frame, on: Boolean): Boolean {
        val h = hwnd(f) ?: return false
        val u = user32 ?: return false
        if (on) {
            if (savedRect != null) return true
            val r = Memory(16)
            u.GetWindowRect(h, r)
            savedRect = intArrayOf(r.getInt(0), r.getInt(4), r.getInt(8), r.getInt(12))
            savedStyle = u.GetWindowLongPtrW(h, GWL_STYLE)
            u.SetWindowLongPtrW(h, GWL_STYLE, savedStyle and (WS_CAPTION or WS_THICKFRAME).inv())
            // MONITORINFO: cbSize, rcMonitor, rcWork, dwFlags
            val m = u.MonitorFromWindow(h, MONITOR_DEFAULTTONEAREST) ?: return false
            val info = Memory(40).apply { clear(); setInt(0, 40) }
            u.GetMonitorInfoW(m, info)
            val l = info.getInt(4); val t = info.getInt(8); val rr = info.getInt(12); val b = info.getInt(16)
            // with OpenGL (only when asked for, -Dskiko.renderApi=OPENGL), one pixel taller than the monitor: a window drawn with OpenGL that covers the monitor exactly is taken
            // over by Windows as an exclusive full-screen one, and each switch into and out of that flashed black and
            // showed frames of the old size (the flicker in full screen). The extra row is off the screen
            // except with a taskbar that hides itself: Windows lets it slide up over a window it doesn't take for a
            // full-screen one, right where the player's controls are, and a click on them went to the taskbar
            // (its search opened and took the app's place). The exact size makes Windows keep it down
            val extra = if (System.getProperty("skiko.renderApi") == "OPENGL" && !autoHideTaskbar()) 1 else 0
            u.SetWindowPos(h, null, l, t, rr - l, b - t + extra, SWP_NOZORDER or SWP_NOOWNERZORDER or SWP_FRAMECHANGED)
            // the taskbar went on showing over it: being a pixel bigger than the monitor, Windows didn't take the
            // window for a full-screen one. Told so outright, the taskbar steps back while it is in front
            markFullscreen(h, true)
            // and kept above the taskbar while it is the window in use: an auto-hiding taskbar slid up over the
            // video each time the pointer reached the controls at the bottom, and the two took turns in front
            // (the flicker); another app in front takes it back below, so nothing is stuck over the desktop
            onTop(h, f.isFocused)
            watchFocus(f)
            relayout(f)
        } else {
            val r = savedRect ?: return true
            savedRect = null
            markFullscreen(h, false)
            onTop(h, false)
            u.SetWindowLongPtrW(h, GWL_STYLE, savedStyle)
            u.SetWindowPos(h, null, r[0], r[1], r[2] - r[0], r[3] - r[1], SWP_NOZORDER or SWP_NOOWNERZORDER or SWP_FRAMECHANGED)
            relayout(f)
        }
        return true
    }

    @Suppress("FunctionName")
    private interface Shell32 : Library {
        fun SHAppBarMessage(msg: Int, data: Memory): Long
    }

    /** Settings > Personalization > Taskbar > Automatically hide the taskbar */
    private fun autoHideTaskbar(): Boolean = runCatching {
        // APPBARDATA (64-bit): cbSize, hWnd, uCallbackMessage, uEdge, rc, lParam = 48 bytes; ABM_GETSTATE = 4, ABS_AUTOHIDE = 1
        val d = Memory(48).apply { clear(); setInt(0, 48) }
        Native.load("shell32", Shell32::class.java).SHAppBarMessage(4, d) and 1L != 0L
    }.getOrDefault(false)

    private fun onTop(h: Pointer, on: Boolean) {
        // HWND_TOPMOST / HWND_NOTOPMOST
        user32?.SetWindowPos(h, Pointer(if (on) -1L else -2L), 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOACTIVATE or SWP_NOOWNERZORDER)
    }

    private val watched = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Frame, Boolean>())

    /** in full screen: above the taskbar while in use, an ordinary window again when another app is */
    private fun watchFocus(f: Frame) {
        if (!watched.add(f)) return
        f.addWindowFocusListener(object : java.awt.event.WindowFocusListener {
            override fun windowGainedFocus(e: java.awt.event.WindowEvent) { if (savedRect != null) hwnd(f)?.let { onTop(it, true); markFullscreen(it, true) } }
            override fun windowLostFocus(e: java.awt.event.WindowEvent) {
                // focus moving to one of the app's own windows (a menu, a dialog) keeps it where it is
                if (savedRect != null && e.oppositeWindow == null) hwnd(f)?.let { onTop(it, false) }
            }
        })
    }

    /** ITaskbarList2::MarkFullscreenWindow: the taskbar hides while [h] is in front (or shows again) */
    private fun markFullscreen(h: Pointer, on: Boolean) {
        runCatching {
            val ole = Native.load("ole32", Ole32::class.java)
            ole.CoInitializeEx(null, 2)          // COINIT_APARTMENTTHREADED; already done on this thread is fine
            val out = com.sun.jna.ptr.PointerByReference()
            val clsid = guid(0x56FDF344, 0xFD6D, 0x11D0, longArrayOf(0x95, 0x8A, 0x00, 0x60, 0x97, 0xC9, 0xA0, 0x90))
            val iid = guid(0x602D4995, 0xB13A, 0x429B, longArrayOf(0xA6, 0x6E, 0x19, 0x35, 0xE4, 0x4F, 0x43, 0x17))
            if (ole.CoCreateInstance(clsid, null, 1 /* CLSCTX_INPROC_SERVER */, iid, out) != 0) return
            val tb = out.value
            fun fn(i: Int) = com.sun.jna.Function.getFunction(tb.getPointer(0).getPointer(i.toLong() * Native.POINTER_SIZE))
            fn(3).invokeInt(arrayOf(tb))                                   // HrInit
            fn(8).invokeInt(arrayOf(tb, h, if (on) 1 else 0))              // MarkFullscreenWindow
            fn(2).invokeInt(arrayOf(tb))                                   // Release
        }
    }

    private fun guid(a: Long, b: Int, c: Int, d: LongArray) = Memory(16).apply {
        setInt(0, a.toInt()); setShort(4, b.toShort()); setShort(6, c.toShort())
        d.forEachIndexed { i, x -> setByte(8L + i, x.toByte()) }
    }

    /**
     * The title bar came off (or back) behind Java's back: Java still laid the page out for the old borders,
     * so for a moment the page was drawn at the old size and place inside the new window. Laid out again now.
     */
    private fun relayout(f: Frame) {
        javax.swing.SwingUtilities.invokeLater {
            f.invalidate()
            f.validate()
            f.repaint()
        }
    }
}
