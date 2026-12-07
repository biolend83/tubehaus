package app.tubehaus.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary

/** Giving memory back while the window is out of sight (the tray, or minimized). */
object Background {
    private interface Psapi : StdCallLibrary { fun EmptyWorkingSet(process: Pointer): Boolean }
    private interface Kernel32 : StdCallLibrary { fun GetCurrentProcess(): Pointer }
    private val win = System.getProperty("os.name").startsWith("Windows")
    private val psapi by lazy { runCatching { Native.load("psapi", Psapi::class.java) }.getOrNull() }
    private val kernel by lazy { runCatching { Native.load("kernel32", Kernel32::class.java) }.getOrNull() }

    fun trim() {
        // the decoded thumbnails (up to a quarter of the heap): they load again from the disk cache
        runCatching { coil3.SingletonImageLoader.get(coil3.PlatformContext.INSTANCE).memoryCache?.clear() }
        System.gc()
        // Windows: the pages not touched lately leave RAM (Task Manager's number); they come back when used
        if (win) runCatching { val k = kernel ?: return; psapi?.EmptyWorkingSet(k.GetCurrentProcess()) }
    }
}
