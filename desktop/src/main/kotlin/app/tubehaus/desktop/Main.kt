package app.tubehaus.desktop

import app.tubehaus.ui.tr
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import java.awt.GraphicsEnvironment
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.tubehaus.data.Store
import app.tubehaus.ui.App
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Platform
import app.tubehaus.ui.Screen
import app.tubehaus.ui.playerKey
import app.tubehaus.ui.playerSpeedChar
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Point
import java.awt.image.BufferedImage
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import okio.Path
import okio.Path.Companion.toOkioPath
import java.net.URI
import kotlin.concurrent.thread

private val home = System.getProperty("user.home")
val isMac = System.getProperty("os.name").startsWith("Mac")
val isWindows = System.getProperty("os.name").startsWith("Windows")

/** picture in picture: the small window's size (dp) */
private const val PIP_W = 480
private const val PIP_H = 300

/** Linux: $XDG_CONFIG_HOME or ~/.config (in the Flatpak, ~/.var/app/<id>/config: the sandbox can't write to ~/.config) */
private val linuxConfig = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.startsWith("/") } ?: "$home/.config"

/**
 * The window's size on the first start (1440×900) and the smallest it can be made (1200×750, dp): below that
 * the pages don't fit. Neither more than 90% of the screen's usable area, so a small laptop screen still holds it.
 */
private fun fitted(w: Int, h: Int): java.awt.Dimension {
    val area = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull()
    return java.awt.Dimension(minOf(w, ((area?.width ?: w) * 0.9).toInt()), minOf(h, ((area?.height ?: h) * 0.9).toInt()))
}
private val firstSize by lazy { fitted(1440, 900) }
private val minSize by lazy { fitted(1200, 750) }
/** the screen's usable area (without the taskbar), in the scaled units of dp */
private val maxArea: java.awt.Rectangle by lazy {
    runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull() ?: java.awt.Rectangle(0, 0, 1440, 900)
}
private val LINUX = System.getProperty("os.name").startsWith("Linux")
private val MIN_W get() = minSize.width
private val MIN_H get() = minSize.height
private val linuxCache = System.getenv("XDG_CACHE_HOME")?.takeIf { it.startsWith("/") } ?: "$home/.cache"

class DesktopPlatform : Platform {
    override val name = "desktop"
    // Windows: %APPDATA%; macOS: ~/Library/Application Support (and Caches); Linux: XDG config and cache folders
    override val dataDir: Path = File(System.getenv("APPDATA") ?: if (isMac) "$home/Library/Application Support" else linuxConfig, "TubeHaus").toOkioPath()
    override val cacheDir: Path = File(System.getenv("LOCALAPPDATA") ?: if (isMac) "$home/Library/Caches" else linuxCache, "TubeHaus").toOkioPath()
    override val touch = false
    /** Pretendard, one variable font file for every weight (resources: common/fonts) */
    override val font: androidx.compose.ui.text.font.FontFamily? by lazy {
        val data = DesktopPlatform::class.java.getResourceAsStream("/PretendardVariable.ttf")?.use { it.readBytes() } ?: return@lazy null
        runCatching {
            androidx.compose.ui.text.font.FontFamily(listOf(400, 500, 600, 700, 800).map { w ->
                androidx.compose.ui.text.platform.Font("Pretendard-$w", data, androidx.compose.ui.text.font.FontWeight(w),
                    variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(androidx.compose.ui.text.font.FontVariation.weight(w)))
            })
        }.getOrNull()
    }
    // TUBEHAUS_TV=1: the TV layout on a computer, driven with the arrow keys, Enter and Escape (to try it without a TV)
    // Settings → TV mode (#422): a mini PC under the TV with a remote; the screen is drawn again when it changes
    override val tv: Boolean get() = System.getenv("TUBEHAUS_TV") == "1" || appState?.store?.settings?.value?.tvMode == 1
    override val offersGpuVideo get() = GpuWindow.supported
    val mpv = MpvPlayer()
    override val player get() = mpv
    private var preview: MpvPlayer? = null
    private var shutdown: Thread? = null
    override val previewPlayer: MpvPlayer?
        get() {
            if (tv || shutdown != null) return null
            return preview ?: MpvPlayer().also { it.hoverPreview = true; preview = it }
        }

    /** Called on the window thread. Quit can arrive while a child is still shutting down.
     * Reuse that worker and keep the drawing surface alive until both players are done. */
    internal fun closeWindow(state: AppState, closed: () -> Unit = {}): Thread {
        shutdown?.let { return it }
        val hover = preview
        val worker = thread(start = false, isDaemon = true, name = "mpv-shutdown") {
            try {
                if (hover != null) {
                    runCatching { hover.stop() }
                    runCatching { hover.shutdown() }
                }
                runCatching { mpv.shutdown() }
            } finally {
                java.awt.EventQueue.invokeLater(closed)
            }
        }
        shutdown = worker
        preview = null
        onNewWindow = null
        restoring?.stop()
        try {
            state.playback.close()
        } finally {
            state.gone()
            frame?.isVisible = false
            worker.start()
        }
        return worker
    }

    override val caster: app.tubehaus.ui.Caster by lazy {
        app.tubehaus.cast.GoogleCast(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main))
    }
    override val nearby: app.tubehaus.ui.Nearby by lazy { app.tubehaus.cast.Lan() }
    override val hasTray: Boolean get() = isWindows
    override val canAutostart: Boolean get() = isWindows && Autostart.exe != null
    override fun autostartOn() = isWindows && Autostart.on()
    override fun setAutostart(on: Boolean) = isWindows && Autostart.set(on)
    var window: WindowState? = null
    var frame: Frame? = null
    /** this window's pages and player, for picture in picture */
    var appState: AppState? = null
    /** opens another window of the app with a video (set by [startApp]) */
    var onNewWindow: ((app.tubehaus.engine.Video, List<app.tubehaus.engine.Video>) -> Boolean)? = null
    override fun newWindow(v: app.tubehaus.engine.Video, queue: List<app.tubehaus.engine.Video>) = onNewWindow?.invoke(v, queue) ?: false

    override fun share(title: String, url: String): Boolean {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(url), null)
        return false
    }

    override fun installUpdate(url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit) = WinUpdate.install(url, progress, done)

    override fun openExternal(url: String) {
        // Linux: through xdg-open, only http(s) links (see LinuxOpen); Desktop if xdg-open can't open it
        if (!isMac && !isWindows) {
            val u = LinuxOpen.webLink(url) ?: return
            return LinuxOpen.open(u) { browse(url) }
        }
        browse(url)
    }

    private fun browse(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }
    }

    override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        val d = FileDialog(frame, "Save", FileDialog.SAVE).apply { file = name; isVisible = true }
        val f = d.file ?: return done(false)
        done(runCatching { File(d.directory, f).writeBytes(bytes) }.isSuccess)
    }

    override val canPickFolder get() = true

    override fun pickFolder(start: String, done: (String?) -> Unit) {
        val c = javax.swing.JFileChooser(File(start).takeIf { it.isDirectory } ?: File(System.getProperty("user.home"))).apply {
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            dialogTitle = tr("Download folder")
        }
        done(if (c.showOpenDialog(frame) == javax.swing.JFileChooser.APPROVE_OPTION) c.selectedFile.absolutePath else null)
    }

    override fun openFolder(path: String) {
        val dir = File(path).absoluteFile
        runCatching { dir.mkdirs() }
        if (!isMac && !isWindows) LinuxOpen.open(dir.path) { showFolder(dir) } else showFolder(dir)
    }

    private fun showFolder(dir: File) {
        runCatching { Desktop.getDesktop().open(dir) }
    }

    override fun openTextFile(done: (String?) -> Unit) {
        val d = FileDialog(frame, "Open", FileDialog.LOAD).apply { isVisible = true }
        val f = d.file ?: return done(null)
        done(runCatching { File(d.directory, f).readText() }.getOrNull())
    }

    override val canPickPicture get() = true
    override fun pickPicture(size: Int, done: (Result<ByteArray>?) -> Unit) {
        val d = FileDialog(frame, "Open", FileDialog.LOAD).apply { isVisible = true }
        val f = File(d.directory ?: return done(null), d.file ?: return done(null))
        // a big camera photo takes a moment to read: off the UI thread, as on Android, and the answer back on it
        thread(isDaemon = true, name = "person-picture") {
            val r = runCatching { squareJpeg(f, size) }
            java.awt.EventQueue.invokeLater { done(r) }
        }
    }

    // a whole Google Takeout: its folder, or the .zip Google hands out as it is
    override val canOpenFolderFiles: Boolean get() = !tv
    override fun openFolderFiles(done: (List<Pair<String, String>>) -> Unit) {
        val ch = javax.swing.JFileChooser(File(home, "Downloads")).apply {
            fileSelectionMode = javax.swing.JFileChooser.FILES_AND_DIRECTORIES
            dialogTitle = "Google Takeout"
        }
        if (ch.showOpenDialog(frame) != javax.swing.JFileChooser.APPROVE_OPTION) return done(emptyList())
        val picked = ch.selectedFile ?: return done(emptyList())
        fun wanted(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("csv", "json", "html")
        val files = runCatching {
            if (picked.isFile && picked.name.endsWith(".zip", true)) java.util.zip.ZipFile(picked).use { z ->
                z.entries().asSequence().filter { !it.isDirectory && wanted(it.name) }.take(2000)
                    .map { e -> e.name to z.getInputStream(e).bufferedReader().readText() }.toList()
            } else picked.walkTopDown().maxDepth(8).filter { it.isFile && wanted(it.name) }.take(2000)
                .map { f -> f.relativeTo(picked).path to f.readText() }.toList()
        }.getOrDefault(emptyList())
        done(files)
    }

    override fun openTextFiles(done: (List<Pair<String, String>>) -> Unit) {
        val d = FileDialog(frame, "Open", FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
        done(d.files.mapNotNull { f -> runCatching { f.name to f.readText() }.getOrNull() })
    }

    // how the window was before full screen (maximized, most of the time): it goes back to that, not to a small window (#133).
    // Its size and place too: on Linux some window managers leave a window that left full screen as big as the screen
    // and without its title bar (#260)
    private var beforeFull: Triple<WindowPlacement, DpSize, WindowPosition>? = null
    /** leaving full screen: waits for the window to be out of it before giving it back its size and maximizing it */
    private var restoring: javax.swing.Timer? = null
    /** the window itself is in full screen, whatever its WindowState says (Esc always gets it out) */
    /** F11: the whole app over the screen, as a browser's F11 does; a video plays in the page as before (#317) */
    var interfaceFull = false
        private set
    fun interfaceFullscreen(on: Boolean) {
        interfaceFull = on
        setFullscreen(on)
    }
    val windowFullscreen: Boolean get() = (frame as? androidx.compose.ui.awt.ComposeWindow)?.placement == WindowPlacement.Fullscreen

    // picture in picture: the window itself becomes a small one at the bottom right, over every other window,
    // with only the video in it (libmpv draws into this window, so the video can't move to another one).
    // Leaving full screen (Esc, the button, a double click) brings the window back as it was.
    override val canPip: Boolean get() = !tv
    override val canStayOnTop: Boolean get() = !tv
    /** Settings → System → Always on top; picture in picture is on top anyway and leaves it as this says */
    @Volatile var keepOnTop = false
    override fun setOnTop(on: Boolean) {
        keepOnTop = on
        if (!pipOn) frame?.isAlwaysOnTop = on
    }
    /** Pictures › TubeHaus, and the clipboard */
    override fun saveScreenshot(png: String, name: String): String? = runCatching {
        val dir = File(home, "Pictures${File.separator}TubeHaus").apply { mkdirs() }
        val out = File(dir, "$name.png")
        File(png).copyTo(out, overwrite = true)
        File(png).delete()
        copyImage(out)
        dir.path
    }.getOrNull()
    override fun openScreenshot(at: String) = openFolder(at)
    private fun copyImage(file: File) {
        runCatching {
            val img = javax.imageio.ImageIO.read(file) ?: return
            Toolkit.getDefaultToolkit().systemClipboard.setContents(object : java.awt.datatransfer.Transferable {
                override fun getTransferDataFlavors() = arrayOf(java.awt.datatransfer.DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(f: java.awt.datatransfer.DataFlavor) = f == java.awt.datatransfer.DataFlavor.imageFlavor
                override fun getTransferData(f: java.awt.datatransfer.DataFlavor): Any = img
            }, null)
        }
    }
    private var beforePip: Triple<WindowPlacement, DpSize, WindowPosition>? = null
    private var pipOn by androidx.compose.runtime.mutableStateOf(false)
    /** where the small window was moved and how big it was made (#194): the next one opens there, while TubeHaus runs */
    private var lastPip: Pair<DpSize, WindowPosition>? = null
    override val inPip: Boolean get() = pipOn

    override fun startPip() {
        val w = window ?: return
        val a = appState ?: return
        if (beforePip != null) return
        stopRestoring()   // else it would make the small window big again
        if (a.fullscreen) a.setFull(false)
        beforePip = Triple(w.placement, w.size, w.position)
        val area = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        // the small window is the one thing allowed below the window's smallest size
        frame?.minimumSize = java.awt.Dimension(PIP_W, PIP_H)
        if (w.placement == WindowPlacement.Fullscreen && beforeFull != null) beforePip = beforeFull!!.also { beforeFull = null }
        w.placement = WindowPlacement.Floating
        val last = lastPip?.takeIf { (_, at) ->
            // still on a screen (a monitor may have been unplugged since)
            area.contains(at.x.value.toInt() + 40, at.y.value.toInt() + 40) ||
                GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { it.defaultConfiguration.bounds.contains(at.x.value.toInt() + 40, at.y.value.toInt() + 40) }
        }
        w.size = last?.first ?: DpSize(PIP_W.dp, PIP_H.dp)
        w.position = last?.second ?: WindowPosition((area.x + area.width - PIP_W - 24).dp, (area.y + area.height - PIP_H - 24).dp)
        frame?.isAlwaysOnTop = true
        pipOn = true
        a.fullscreen = true
    }

    /** back from picture in picture to the window as it was; false when it wasn't in it */
    private fun endPip(): Boolean {
        val (placement, size, position) = beforePip ?: return false
        beforePip = null
        pipOn = false
        window?.let { w -> lastPip = w.size to w.position }
        frame?.isAlwaysOnTop = keepOnTop
        frame?.minimumSize = java.awt.Dimension(MIN_W, MIN_H)
        window?.let { w ->
            w.placement = WindowPlacement.Floating
            // a moment later, once the window manager has let go of the small window (Linux: #260)
            java.awt.EventQueue.invokeLater {
                w.size = size
                w.position = position
                if (placement != WindowPlacement.Floating) w.placement = placement
            }
        }
        return true
    }

    override fun setFullscreen(on: Boolean) {
        if (endPip() && !on) return
        // a video out of full screen while F11 has the app full screen: the window stays so
        if (!on && interfaceFull) return
        // the title bar and borders come off and the window covers the monitor; Java's own full screen keeps the title bar
        val f = frame
        if (f != null && WinFrame.fullscreen(f, on)) return
        val w = window ?: return
        if (on) {
            // full screen again before the last one was left all the way: that one's maximizing would come after this
            stopRestoring()
            if (w.placement != WindowPlacement.Fullscreen) beforeFull = Triple(w.placement, w.size, w.position)
            w.placement = WindowPlacement.Fullscreen
        } else leaveFullscreen()
    }

    /** the window as it was before full screen (the app's or the window manager's own) */
    fun leaveFullscreen() {
        interfaceFull = false
        val w = window ?: return
        // not from the app's full screen (the window manager's own, or Esc getting a window out that its state lost
        // track of): back to maximized when that is what the state says
        val (placement, size, position) = beforeFull ?: Triple(
            if (w.placement == WindowPlacement.Maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            DpSize(1280.dp, 800.dp), WindowPosition.PlatformDefault)
        beforeFull = null
        stopRestoring()
        if (LINUX) frame?.isResizable = false   // [onceOut]
        if (placement == WindowPlacement.Maximized) {
            // the window manager kept the window maximized under the full screen: ending just the full screen gives
            // the maximized window back at once (#133). It used to take two steps through Compose, Floating and then
            // Maximized, and Compose hands the state to the window once a frame: Maximized could beat Floating, which
            // left the window full screen over the taskbar while its state said maximized (Esc no longer took it out),
            // or the window manager's answer to Floating came after Maximized and undid it (KDE). Compose's own
            // switch for full screen, so its record of it stays right
            val layer = skiaLayer(frame)
            if (layer != null) layer.fullscreen = false
            else frame?.let { f -> f.graphicsConfiguration.device.let { d -> if (d.fullScreenWindow === f) d.fullScreenWindow = null } }
            w.placement = WindowPlacement.Maximized
            if (LINUX) onceOut { f -> f.extendedState = Frame.MAXIMIZED_BOTH }
            return
        }
        w.placement = WindowPlacement.Floating
        // then its size and place again, once the window is out of full screen (Compose hands the placement to the
        // window once a frame; on Linux some window managers leave the window as big as the screen, #260)
        var waited = 0
        val t = javax.swing.Timer(16, null)
        t.addActionListener {
            // up to a second; a window that left full screen some other way goes on at once
            if (windowFullscreen && ++waited < 60) return@addActionListener
            t.stop()
            if (restoring === t) restoring = null
            w.size = size
            if (position is WindowPosition.Absolute) w.position = position
            if (LINUX) onceOut { f ->
                // the window itself: its state may say this size already, and setting that again does nothing
                f.setSize(size.width.value.toInt(), size.height.value.toInt())
                if (position is WindowPosition.Absolute) f.setLocation(position.x.value.toInt(), position.y.value.toInt())
            }
        }
        restoring = t
        t.start()
    }

    /** a window on its way out of full screen is as it should be at once: full screen again, or picture in picture */
    private fun stopRestoring() {
        restoring?.stop(); restoring = null
        if (LINUX) frame?.isResizable = true
    }

    /**
     * Linux: Java asks for the full screen's size once more when the title bar comes back, and Cinnamon's window manager
     * takes a window that asks for the whole screen for an old program going full screen, so it stayed there without a
     * title bar (#260); others left it as big as the screen. One that can't be resized isn't taken for that: so it
     * can't until the title bar is back, and then gets [then].
     */
    private fun onceOut(then: (Frame) -> Unit) {
        val f = frame ?: return
        val t = javax.swing.Timer(300, null)
        t.isRepeats = false
        t.addActionListener {
            if (restoring === t) restoring = null
            f.isResizable = true
            then(f)
        }
        restoring = t
        t.start()
    }

    /** the layer Compose draws the window into; its full screen switch is the one Compose's Fullscreen placement uses */
    private fun skiaLayer(c: java.awt.Component?): org.jetbrains.skiko.SkiaLayer? = when (c) {
        is org.jetbrains.skiko.SkiaLayer -> c
        is java.awt.Container -> c.components.firstNotNullOfOrNull { skiaLayer(it) }
        else -> null
    }

    override fun titleBar(background: androidx.compose.ui.graphics.Color) {
        val f = frame ?: return
        WinFrame.titleBar(f, (background.red * 255).toInt(), (background.green * 255).toInt(), (background.blue * 255).toInt())
    }

    // the window's drawing surface, which has the keyboard focus, takes keys with or without the input method
    // (the one turned off is remembered: by the time it is turned back on the focus may be elsewhere)
    private var plain: java.awt.Component? = null
    override fun plainKeys(on: Boolean) {
        if (on) {
            plain = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.apply { enableInputMethods(false) }
        } else {
            plain?.enableInputMethods(true)
            plain = null
        }
    }

    private val translator = Translator(File(cacheDir.toString(), "translate"))
    override val canTranslate get() = translator.available
    override suspend fun translate(text: String, target: String) = translator.translate(text, target)

    // Initialize AWT on the startup thread so Linux gets the correct window class.
    override val blankPointer = if (GraphicsEnvironment.isHeadless()) null else PointerIcon(
        Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "none"),
    )
}

// a crash (also one before the window opens) is written to crash.log in the data folder and shown,
// so that "it closes right after start" comes with a reason that can be sent in
private var shown = false

fun crashed(where: String, e: Throwable) {
    val dir = File(System.getenv("APPDATA") ?: if (isMac) "$home/Library/Application Support" else linuxConfig, "TubeHaus")
    val log = File(dir, "crash.log")
    val text = buildString {
        append("TubeHaus ").append(System.getProperty("jpackage.app-version") ?: "dev").append(" — ").append(java.time.LocalDateTime.now()).append('\n')
        append(System.getProperty("os.name")).append(' ').append(System.getProperty("os.version")).append(' ').append(System.getProperty("os.arch"))
        append(", Java ").append(System.getProperty("java.version")).append(", ").append(where).append("\n\n")
        append(e.stackTraceToString()).append("\n")
    }
    runCatching { dir.mkdirs(); log.appendText(text) }
    System.err.print(text)
    // a message only when nothing of the app is on screen any more (a hiccup in a running window is just logged)
    if (shown || java.awt.Frame.getFrames().any { it.isVisible }) return
    shown = true
    runCatching {
        javax.swing.JOptionPane.showMessageDialog(
            null,
            "TubeHaus stopped because of an error:\n${e.javaClass.simpleName}: ${e.message ?: ""}\n\nThe details are in\n${log.absolutePath}\nPlease attach that file to a report at github.com/biolend83/tubehaus/issues",
            "TubeHaus",
            javax.swing.JOptionPane.ERROR_MESSAGE,
        )
    }
}

/** started by Windows at sign-in (Autostart): the window waits in the tray until it is opened */
private var startInTray = false

fun main(args: Array<String>) {
    safeSocketDir()
    startInTray = isWindows && Autostart.FLAG in args
    LinkHandler.link.value = LinkHandler.fromArgs(args)
    Thread.setDefaultUncaughtExceptionHandler { t, e -> crashed("thread " + t.name, e) }
    try {
        startApp()
    } catch (e: Throwable) {
        crashed("start", e)
        Runtime.getRuntime().halt(1)
    }
}

/**
 * Windows: Java's Selector (the local server, OkHttp) talks to itself over a socket file in the temp folder, and
 * that fails ("Unable to establish loopback connection") when the user's folder has a space or an apostrophe
 * (C:\Users\kjw's laptop). Before anything uses it, a plain folder is picked for that file.
 */
private fun safeSocketDir() {
    if (!System.getProperty("os.name").startsWith("Windows") || System.getProperty("jdk.net.unixdomain.tmpdir") != null) return
    val plain = Regex("""^[A-Za-z]:[\\/][A-Za-z0-9_.\\/-]*$""")
    if (plain.matches(System.getProperty("java.io.tmpdir").trimEnd('\\', '/'))) return
    val dir = listOfNotNull(System.getenv("PUBLIC"), System.getenv("ProgramData"), "C:\\Users\\Public")
        .map { File(it, "TubeHaus") }
        .firstOrNull { plain.matches(it.path) && (it.isDirectory || it.mkdirs()) && it.canWrite() } ?: return
    System.setProperty("jdk.net.unixdomain.tmpdir", dir.path)
}

private fun startApp() {
    // Linux: fontconfig without bitmap-only fonts, before anything starts it: Skia crashed when one was the fallback (see LinuxFonts)
    LinuxFonts.apply(File(linuxCache, "TubeHaus"))
    // Windows: a window that grows is not painted white first (the flash while it opened maximized)
    System.setProperty("sun.awt.noerasebackground", "true")
    // Linux: the desktop's scale (200% on a HiDPI screen), before the window system starts (#195)
    LinuxScale.apply()
    // Linux: the window is known by the installed app's name, so the dock shows its icon (#694)
    LinuxIcon.apply()
    // Windows: drawn with Direct3D, Skia's own choice there. OpenGL (used before, against a white flash while the
    // window grew, which the line above already stops) went black in full screen on some laptops' graphics
    // (Intel, Galaxy Book): the whole screen stayed dark until full screen was left. -Dskiko.renderApi=OPENGL still picks it
    // macOS: the title bar's light or dark look is fixed when the window system starts, so it is
    // chosen here from the saved theme (dark and black: dark; light: light; otherwise the system's)
    if (isMac) {
        val dir = File("$home/Library/Application Support", "TubeHaus")
        val theme = runCatching { Regex(""""dark"\s*:\s*(\d)""").find(File(dir, "settings.json").readText())?.groupValues?.get(1) }.getOrNull()
        System.setProperty("apple.awt.application.appearance", when (theme) { "2", "3" -> "NSAppearanceNameDarkAqua"; "1" -> "NSAppearanceNameAqua"; else -> "system" })
    }
    // libmpv-2.dll: next to the installed app, or in desktop/resources/windows when run from Gradle;
    // on macOS the libmpv inside the app first, else Homebrew's mpv (Apple Silicon /opt/homebrew, Intel /usr/local)
    // or MacPorts' (/opt/local), which aren't on the default search path
    val bundled = System.getProperty("compose.application.resources.dir") ?: File("resources/windows").absolutePath
    System.setProperty("jna.library.path", if (isMac) "$bundled:/opt/homebrew/lib:/usr/local/lib:/opt/local/lib" else bundled)
    val platform = DesktopPlatform()
    // TubeHaus already open (in the tray too): its window comes forward, and this start ends here
    if (!SingleInstance.claim(File(platform.dataDir.toString()))) kotlin.system.exitProcess(0)
    LinkHandler.register()
    // what nothing else plays: SABR in a small JavaScript engine of the app's own (QuickJS, no browser), its formats
    // kept in the cache while they play. TUBEHAUS_SABR=browser: the way before, a hidden Edge or Chrome page.
    // last run's pieces go in the background (tens of MB took their time before the window showed): moved aside first
    app.tubehaus.engine.Sabr.dir = File(platform.cacheDir.toString(), "sabr").apply {
        if (exists() && !renameTo(File(parentFile, "sabr-old-" + System.currentTimeMillis()))) deleteRecursively()
        val cache = parentFile
        Thread({ cache?.listFiles { f -> f.name.startsWith("sabr-old-") }?.forEach { it.deleteRecursively() } }, "sabr-clean")
            .apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }
    app.tubehaus.engine.Sabr.host = if (System.getenv("TUBEHAUS_SABR") == "browser" && BrowserSabr.browser() != null)
        BrowserSabr(File(platform.cacheDir.toString(), "sabr-browser"))
    // QuickJS, and the browser page where QuickJS can't run on this machine
    else app.tubehaus.engine.Fallback(app.tubehaus.engine.JsSabr({ name -> DesktopPlatform::class.java.getResourceAsStream("/$name")?.use { it.readBytes().decodeToString() } },
        File(platform.cacheDir.toString(), "sabr-js"))) { if (BrowserSabr.browser() != null) BrowserSabr(File(platform.cacheDir.toString(), "sabr-browser")) else null }
    app.tubehaus.engine.YouTube.prewarm(4_000)
    app.tubehaus.engine.Sabr.only = System.getenv("TUBEHAUS_SABR_ONLY") != null
    val state = AppState(platform, Store(platform.dataDir))
    platform.appState = state
    // macOS Control Center and the media keys: what plays and its buttons
    MacMediaControls(state, File(platform.cacheDir.toString(), "nowplaying")).start()
    // Windows: the keyboard's media keys (play/pause, next, previous)
    WindowsMediaKeys(state).start()
    // Windows: the media panel (volume flyout, lock screen): what plays and its buttons
    WindowsMediaSession(state) { platform.frame }.start()
    // Windows: Discord Rich Presence (watching TubeHaus / listening to TubeHaus)
    DiscordPresence(state).start()
    // more windows: a video opened with a middle click, each with its own player, the library shared
    val extras = androidx.compose.runtime.mutableStateListOf<Extra>()
    var open: ((app.tubehaus.engine.Video, List<app.tubehaus.engine.Video>) -> Boolean)? = null
    open = { v, q ->
        val p = DesktopPlatform().also { it.onNewWindow = open }
        extras.add(Extra(p, AppState(p, state.store, state).also { p.appState = it }, v, q))
        true
    }
    platform.onNewWindow = open
    application {
        val s0 = state.store.settings.value
        val ws = rememberWindowState(
            // the first start: firstSize; afterwards the size it was left at, never below the smallest, and never
            // bigger than this screen (left on a larger monitor, it hung off the edge and over the taskbar)
            // left maximized: it opens over the whole screen at once, not small first and then growing
            size = if (s0.winMax) maxArea.let { DpSize(it.width.dp, it.height.dp) }
                else if (s0.winW >= 400 && s0.winH >= 300) fitted(maxOf(s0.winW, MIN_W), maxOf(s0.winH, MIN_H)).let { DpSize(it.width.dp, it.height.dp) } else DpSize(firstSize.width.dp, firstSize.height.dp),
            position = if (s0.winMax) maxArea.let { WindowPosition(it.x.dp, it.y.dp) } else WindowPosition.PlatformDefault,
            placement = if (s0.winMax) WindowPlacement.Maximized else WindowPlacement.Floating,
        )
        platform.window = ws
        // closing the window keeps TubeHaus in the tray when Settings → Close button minimizes to the tray is on (Windows)
        var shown by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(!startInTray) }
        val quit = {
            val max = ws.placement == WindowPlacement.Maximized
            val sz = ws.size
            state.store.settings.update { it.copy(winMax = max, winW = if (max || ws.placement == WindowPlacement.Fullscreen) it.winW else sz.width.value.toInt(), winH = if (max || ws.placement == WindowPlacement.Fullscreen) it.winH else sz.height.value.toInt()) }
            // the music queue stays for the next start (#491); closing the window finds nothing playing then
            state.playback.close(keep = true)
            val workers = extras.map { it.platform.closeWindow(it.state) } + platform.closeWindow(state)
            state.store.flush()
            // nothing more is written from here: a TubeHaus opened again right away starts as usual, instead of
            // asking this one, on its way out, to show its window
            SingleInstance.release()
            // A single deadline for all the hidden windows, including any already closing (#212).
            val deadline = System.nanoTime() + 4_000_000_000L
            for (worker in workers) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                worker.join(left)
            }
            Thread { Thread.sleep(6000); Runtime.getRuntime().halt(0) }.apply { isDaemon = true; start() }
            exitWatch()
            exitApplication()
        }
        // Settings → System → Always on top
        val onTop = state.store.settings.state.collectAsState().value.onTop
        androidx.compose.runtime.LaunchedEffect(onTop) { platform.setOnTop(onTop) }
        // TubeHaus opened again: this window shows, out of the tray or the taskbar, in front of the others
        val wake = SingleInstance.wakes.collectAsState().value
        // a YouTube link TubeHaus was opened with (tubehaus://, the command line): it opens here (#187)
        val link = LinkHandler.link.collectAsState().value
        androidx.compose.runtime.LaunchedEffect(link) { if (link != null) { LinkHandler.link.value = null; state.openLink(link) } }
        androidx.compose.runtime.LaunchedEffect(wake) {
            if (wake == 0) return@LaunchedEffect
            shown = true
            ws.isMinimized = false
            kotlinx.coroutines.delay(50)
            platform.frame?.let { f ->
                // Windows lets only the app in front bring a window forward; on top for a moment, it comes anyway
                val top = f.isAlwaysOnTop
                f.isAlwaysOnTop = true
                f.toFront()
                // the keyboard to the page inside, not to the frame: with the frame itself holding it, every
                // key (the player's too) did nothing until a click. A window that has it already gives it
                // back to the page by itself
                if (!f.isFocused) (f.mostRecentFocusOwner ?: f).requestFocus()
                f.isAlwaysOnTop = top
            }
        }
        // in the background (tray, or minimized and not playing): the cached pictures are let go and the
        // memory nobody uses goes back to Windows; back in front, what's needed loads again
        val playingNow = androidx.compose.runtime.remember { state.player.state.map { it.playing }.distinctUntilChanged() }.collectAsState(state.player.state.value.playing).value
        androidx.compose.runtime.LaunchedEffect(shown, ws.isMinimized, playingNow) {
            if (shown && !ws.isMinimized) return@LaunchedEffect
            if (shown && playingNow) return@LaunchedEffect
            kotlinx.coroutines.delay(5_000)
            Background.trim()
        }
        AppWindow(state, platform, ws, "TubeHaus", visible = shown, onQuit = quit) {
            // to the tray only when Settings says so; otherwise the close button quits, playing or not (#344)
            if (isWindows && state.store.settings.value.closeToTray) shown = false else quit()
        }
        if (isWindows) AppTray(state, platform, title = "TubeHaus", onOpen = { shown = true }, onQuit = quit)
        for (x in extras) androidx.compose.runtime.key(x) {
            val xs = rememberWindowState(size = DpSize(1100.dp, 720.dp))
            x.platform.window = xs
            AppWindow(x.state, x.platform, xs, x.video.title.ifEmpty { "TubeHaus" }, onQuit = quit) {
                x.platform.closeWindow(x.state) { extras.remove(x) }
            }
            androidx.compose.runtime.LaunchedEffect(x) {
                x.state.playback.holdNext = state.store.settings.value.newWindowPaused
                x.state.watch(x.video, x.queue)
            }
        }
    }
}

/**
 * Linux: the process ends within 5 s from here, everything being saved and the players gone. Now and then (about one
 * close in thirty) the exit itself hung for good: Java's X11 thread, given an X error for a window being taken down,
 * waited for Java while holding Xlib's lock, as Java stopped for the exit; and the exit, running libGLX's clean-up,
 * waited for that lock. The process stayed in the background with all its memory, and the watchdog above, a Java
 * thread, was stopped with the rest of Java. So the one that ends it is outside: a shell that waits 5 s and kills
 * this process if it is still there (the same process: its start time is checked, not only its number). A normal
 * exit is untouched, Java's shutdown hooks included, and finds the shell nothing to do.
 */
private fun exitWatch() {
    if (System.getProperty("os.name") != "Linux") return
    runCatching {
        val pid = ProcessHandle.current().pid()
        // /proc/<pid>/stat: field 22 is the start time; the name before it, in brackets, may hold spaces
        val start = File("/proc/self/stat").readText().substringAfterLast(") ").split(" ")[19]
        val check = "s=\$(cat /proc/$pid/stat 2>/dev/null) || exit 0; s=\${s##*) }; set -- \$s; [ \"\${20}\" = $start ] && kill -9 $pid"
        ProcessBuilder("sh", "-c", "sleep 5; $check").redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }
}

/** another window: its own player and page, the first window's library */
private class Extra(val platform: DesktopPlatform, val state: AppState, val video: app.tubehaus.engine.Video, val queue: List<app.tubehaus.engine.Video>)

/**
 * Whether a text box has the keyboard. Compose opens a text input session for the focused text box, and every
 * session of the window passes through here ([InterceptPlatformTextInput] around the window's content). The
 * window's onPreviewKeyEvent sees each key before the box does, so while a session is open it leaves letters,
 * Space, the arrows and Esc to the box instead of taking them as the player's keys or Back.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private class TypingKeys : PlatformTextInputInterceptor {
    private val open = java.util.concurrent.atomic.AtomicInteger()
    /** the window's focus, for Esc to leave a text box that doesn't take Esc itself */
    var focus: FocusManager? = null
    val typing get() = open.get() > 0

    override suspend fun interceptStartInputMethod(request: PlatformTextInputMethodRequest, nextHandler: PlatformTextInputSession): Nothing {
        // a box taking over from another can open its session before the other's has closed: count them
        open.incrementAndGet()
        try { nextHandler.startInputMethod(request) } finally { open.decrementAndGet() }
    }
}

/** one window of the app: [state]'s pages, the keys and the mouse's side buttons */
@androidx.compose.runtime.Composable
private fun AppWindow(state: AppState, platform: DesktopPlatform, ws: WindowState, title: String, visible: Boolean = true, onQuit: () -> Unit, onClose: () -> Unit) {
        val keys = androidx.compose.runtime.remember { TypingKeys() }
        val pageKeys = androidx.compose.runtime.remember { app.tubehaus.ui.KeyScroll() }
        // minimized or in the tray: nobody sees the video, so its frames aren't painted (mpv plays on, see MpvPlayer.hidden)
        androidx.compose.runtime.LaunchedEffect(visible, ws.isMinimized) { platform.mpv.hidden = !visible || ws.isMinimized }
        Window(
            // the close button of picture in picture only closes it: the window comes back as it was
            onCloseRequest = { if (platform.inPip) state.setFull(false) else onClose() },
            state = ws,
            visible = visible,
            title = title,
            icon = androidx.compose.ui.res.painterResource("icon.png"),
            onPreviewKeyEvent = { e ->
                if (e.type != KeyEventType.KeyDown) false
                // Ctrl+Q (Cmd+Q on a Mac) quits TubeHaus, every window (#260)
                else if (e.key == Key.Q && (if (isMac) e.isMetaPressed else e.isCtrlPressed)) { onQuit(); true }
                else when (e.key) {
                    // Esc leaves the window's own full screen too (macOS's green button) before it goes back
                    // the TV layout (TUBEHAUS_TV) takes Esc as the remote's Back, and the arrows itself
                    Key.Escape -> if (platform.tv) false else if (!state.fullscreen && platform.interfaceFull) {
                        platform.interfaceFullscreen(false); true
                    } else if (!state.fullscreen && (ws.placement == WindowPlacement.Fullscreen || platform.windowFullscreen)) {
                        platform.leaveFullscreen(); true
                    // in a text box Esc is the box's (the search box closes its suggestions); onKeyEvent then leaves the box
                    } else if (keys.typing) false else state.back()
                    // F11 is the app's full screen, F (or the player's button) the video's (#317)
                    Key.F11 -> { if (state.fullscreen) state.setFull(false) else platform.interfaceFullscreen(!platform.interfaceFull); true }
                    Key.F5 -> { state.reload.value++; true }
                    // back and forward as in a browser: Alt+Left/Right, on a Mac also Cmd+[ and Cmd+]
                    Key.DirectionLeft, Key.DirectionRight, Key.LeftBracket, Key.RightBracket -> {
                        val arrow = e.key == Key.DirectionLeft || e.key == Key.DirectionRight
                        val back = e.key == Key.DirectionLeft || e.key == Key.LeftBracket
                        when {
                            !platform.tv && (if (arrow) e.isAltPressed else e.isMetaPressed) -> { if (back) state.back() else state.forward(); true }
                            platform.tv -> false
                            // in a text box the arrows move the cursor
                            keys.typing -> false
                            state.current is Screen.Shorts -> state.shortsKeys?.invoke(e.key) ?: false
                            state.fullscreen || state.current is Screen.Watch ->
                                // Ctrl+Left/Right: the chapter before or after, as on YouTube
                                arrow && e.isCtrlPressed && state.playback.chapterStep(if (back) -1 else 1) || playerKey(state, e.key)
                            else -> false
                        }
                    }
                    // the player's keys (space, arrows, J/K/L, F, M) where a video is on screen
                    else -> when {
                        platform.tv -> false
                        // in a text box, Space, F, M, K... are typing, and Page Up/Down move in the box
                        keys.typing -> false
                        // Page Up/Down move the page before what has the focus can take them (a clicked chip's row moved
                        // sideways, the side menu down) (#442)
                        (e.key == Key.PageUp || e.key == Key.PageDown) && !state.fullscreen && state.current !is Screen.Watch &&
                            state.current !is Screen.Shorts && !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed -> pageKeys.key(e.key, false)
                        state.current is Screen.Shorts -> state.shortsKeys?.invoke(e.key) ?: false
                        state.fullscreen || state.current is Screen.Watch ->
                            // < and > by the character (an AZERTY or AltGr layout puts them elsewhere), then the keys by place
                            playerSpeedChar(state, e.utf16CodePoint) ||
                                !e.isCtrlPressed && !e.isMetaPressed && !e.isAltPressed && playerKey(state, e.key, e.isShiftPressed)
                        else -> false
                    }
                }
            },
            // the page's other keys, as in a browser: the arrows, Space, Home (#128) and End move its list (#442);
            // here, after the page had its turn, so in a text box they still move the cursor, and on the watch page and
            // Shorts they stay the player's
            onKeyEvent = { e ->
                if (e.type == KeyEventType.KeyDown && !platform.tv && !state.fullscreen && state.current !is Screen.Watch &&
                    state.current !is Screen.Shorts && !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed && !keys.typing &&
                    pageKeys.key(e.key, e.isShiftPressed)) true
                // Esc that the text box didn't take: leave the box (the next Esc goes back)
                else if (e.type == KeyEventType.KeyDown && e.key == Key.Escape && keys.typing && !platform.tv) {
                    keys.focus?.clearFocus(force = true); true
                } else false
            },
        ) {
            MacMenuBar(state, platform, ws, onQuit, onClose)
            if (platform.frame !== window) {
                platform.frame = window
                if (platform.keepOnTop) window.isAlwaysOnTop = true
                // AWT's sizes are the scaled ones, as Compose's dp
                window.minimumSize = java.awt.Dimension(MIN_W, MIN_H)
                // until the first frame is drawn the window shows its own colour: the app's, not white
                val bg = if (state.store.settings.value.dark == 1) java.awt.Color.WHITE else java.awt.Color(0x0F, 0x0F, 0x0F)
                window.background = bg
                // every layer inside too (Compose's drawing surface among them): what shows of a growing window
                // before the app has drawn it is this colour, not white
                fun paint(c: java.awt.Component) { c.background = bg; (c as? java.awt.Container)?.components?.forEach(::paint) }
                paint(window.rootPane)
                // opened over the whole screen: un-maximized, it goes back to the size it was left at
                val s0 = state.store.settings.value
                if (s0.winMax && !platform.tv) WinFrame.normalBounds(window, maxOf(s0.winW, MIN_W).takeIf { s0.winW >= 400 } ?: firstSize.width,
                    maxOf(s0.winH, MIN_H).takeIf { s0.winH >= 300 } ?: firstSize.height)
                WinFrame.darkTitleBar(window)
            }
            // Skiko needs to draw once before its GL context exists. Pin the setting
            // to this window's lifetime so an edit never interrupts a playing video.
            val gpuVideo = androidx.compose.runtime.remember(window) {
                platform.offersGpuVideo && state.store.settings.value.gpuVideo
            }
            if (gpuVideo && visible && platform.mpv.available) {
                // Also retry after a first-run library download or a slow first paint.
                androidx.compose.runtime.LaunchedEffect(window, state.playback.video?.id) {
                    platform.mpv.prepareGpu(window)
                }
            }
            // the first opening too (a second start already does this): the keyboard to the page inside, not to the frame,
            // where every key did nothing until a click
            androidx.compose.runtime.LaunchedEffect(window, visible) {
                if (!visible) return@LaunchedEffect
                for (wait in longArrayOf(150, 600, 1500)) {
                    kotlinx.coroutines.delay(wait)
                    val owner = window.focusOwner
                    if (window.isActive && (owner == null || owner === window || owner is javax.swing.JRootPane))
                        (window.focusTraversalPolicy?.getDefaultComponent(window) ?: window.mostRecentFocusOwner)?.requestFocusInWindow()
                }
            }
            keys.focus = LocalFocusManager.current
            // a page opened with a click leaves the keyboard's focus on what was clicked (the side menu's entry), and that
            // took the page keys: Space clicked it again, Page Down moved the side menu. A new page starts with nothing
            // focused, as in a browser (#442); not a text box being typed in, nor the empty search page, whose box takes the keys
            androidx.compose.runtime.LaunchedEffect(state.current) {
                if (!platform.tv && !keys.typing && state.current != Screen.Search()) keys.focus?.clearFocus()
            }
            // every text box's input session passes through [keys], so the keys above know when one has the keyboard
            @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
            InterceptPlatformTextInput(keys) {
                // the mouse's side buttons go back and forward
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier.nestedScroll(NoWheelGlide).onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { ev ->
                        // on Linux (X11) Java numbers the side buttons after the four wheel ones, so they come as 6 and 7 (#278);
                        // some mice send forward as X button 10, not 9, so it comes as 8
                        val linux = System.getProperty("os.name").orEmpty().startsWith("Linux")
                        when {
                            ev.button == PointerButton.Back || linux && ev.button?.index == 5 -> { state.back(); ev.changes.forEach { it.consume() } }
                            ev.button == PointerButton.Forward || linux && ev.button?.index in 6..7 -> { state.forward(); ev.changes.forEach { it.consume() } }
                            else -> {}
                        }
                    },
                ) {
                    // the TV layout's lists move with the remote's focus: the keys above leave it alone (it can be switched at any time)
                    val d = androidx.compose.ui.platform.LocalDensity.current
                    androidx.compose.runtime.CompositionLocalProvider(
                        app.tubehaus.ui.LocalKeyScroll provides pageKeys,
                        androidx.compose.ui.platform.LocalDensity provides (if (LinuxScale.extra == 1f) d else androidx.compose.ui.unit.Density(d.density * LinuxScale.extra, d.fontScale)),
                    ) { App(state) }
                }
            }
        }
}

/**
 * The mouse wheel scrolls smoothly, as in a browser, but stops when the wheel stops: Compose throws the page
 * on after the last notch, with the wheel's speed, as a phone does after a swipe. Taken at the window's root,
 * before any list gets it, so every list scrolls the same.
 */
private object NoWheelGlide : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
    override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity) = available
}
