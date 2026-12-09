package app.tubehaus.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Screen
import app.tubehaus.ui.Sym
import app.tubehaus.ui.TubeTheme
import app.tubehaus.ui.tr
import java.awt.KeyboardFocusManager
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.imageio.ImageIO

/** how often the subscriptions are asked for new uploads, for the notifications */
private const val ALERT_EVERY_MS = 15 * 60_000L
/** uploads older than this when first seen are not news */
private const val ALERT_MAX_AGE_SEC = 2 * 86400L
private const val ALERT_MANY = "many"

/**
 * New video notifications (Settings → New video notifications): every 15 minutes the subscriptions' feeds are
 * read again, and an upload not seen before shows as a system notification, while TubeHaus is in the tray or
 * another app is in front (in front, the bell already counts it). What was there at start-up isn't news; the
 * channels muted in the bell and Shorts are left out. One upload says its channel and title, several how many.
 */
private suspend fun uploadAlerts(state: AppState, icon: TrayIcon, onAlert: (Video?) -> Unit) {
    val known = HashSet<String>()
    var ready = false
    kotlinx.coroutines.delay(30_000)
    while (true) {
        val set = state.store.settings.value
        if (set.uploadAlerts && !set.subsFeedOff && state.store.lib.value.subs.isNotEmpty()) {
            val all = runCatching { state.feed.all(force = true) }.getOrNull().orEmpty()
            if (all.isNotEmpty()) {
                val muted = set.bellMuted.toSet()
                val from = Sys.nowMs() / 1000 - ALERT_MAX_AGE_SEC
                val fresh = all.filter { it.id !in known && !it.short && it.channelId !in muted && it.publishedAt > from }
                known += all.map { it.id }
                val inFront = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow != null
                if (ready && fresh.isNotEmpty() && !inFront) {
                    if (fresh.size == 1) {
                        val v = fresh[0]
                        onAlert(v)
                        icon.actionCommand = ""
                        icon.displayMessage(v.author.ifEmpty { "TubeHaus" }, v.title, TrayIcon.MessageType.NONE)
                    } else {
                        onAlert(null)
                        icon.actionCommand = ALERT_MANY
                        icon.displayMessage(tr("{n} new videos").replace("{n}", "${fresh.size}"),
                            fresh.take(3).joinToString("\n") { it.author + ": " + it.title }, TrayIcon.MessageType.NONE)
                    }
                }
                ready = true
            }
        }
        kotlinx.coroutines.delay(ALERT_EVERY_MS)
    }
}

private const val MENU_W = 260
private const val ROW_H = 40
private const val HEAD_H = 54

/**
 * TubeHaus's icon by the clock (Windows): a click brings the window back, a right click opens a menu drawn
 * like the app (its theme and font, rounded) instead of the system's plain one: play or pause, next, open, quit.
 * The window closed while something plays leaves the app here, still playing, until Quit.
 */
@Composable
fun ApplicationScope.AppTray(state: AppState, platform: DesktopPlatform, title: String, onOpen: () -> Unit, onQuit: () -> Unit) {
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    val open by rememberUpdatedState(onOpen)
    var tray by remember { mutableStateOf<TrayIcon?>(null) }
    // what a click on the last notification opens: its video, or the bell's page for several
    var alerted by remember { mutableStateOf<Video?>(null) }
    DisposableEffect(Unit) {
        val img = if (SystemTray.isSupported()) javaClass.getResourceAsStream("/icon.png")?.use { ImageIO.read(it) } else null
        if (img == null) return@DisposableEffect onDispose { }
        val icon = TrayIcon(img, title).apply { isImageAutoSize = true }
        icon.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                when (e.button) {
                    MouseEvent.BUTTON3 -> menuAt = IntOffset(e.xOnScreen, e.yOnScreen)
                    MouseEvent.BUTTON1 -> { menuAt = null; open() }
                }
            }
        })
        icon.addActionListener {
            // the notification (or a double click on the icon) brings the window back, at the video it was about
            open()
            alerted?.let { state.watch(it) } ?: run { if (it.actionCommand == ALERT_MANY) state.go(Screen.Notifications) }
            alerted = null
        }
        SystemTray.getSystemTray().add(icon)
        tray = icon
        onDispose { tray = null; SystemTray.getSystemTray().remove(icon) }
    }
    tray?.let { icon -> LaunchedEffect(icon) { uploadAlerts(state, icon) { alerted = it } } }
    menuAt?.let { at ->
        TrayMenu(state, platform, at,
            onOpen = { menuAt = null; open() },
            onQuit = { menuAt = null; onQuit() },
            onDismiss = { menuAt = null })
    }
}

@Composable
private fun TrayMenu(state: AppState, platform: DesktopPlatform, at: IntOffset, onOpen: () -> Unit, onQuit: () -> Unit, onDismiss: () -> Unit) {
    val settings by state.store.settings.state.collectAsState()
    val st by state.player.state.collectAsState()
    val pb = state.playback
    val loaded = pb.video != null || pb.song != null
    val nowTitle = pb.song?.title ?: pb.details?.title?.ifEmpty { null } ?: pb.video?.title
    val nowBy = pb.song?.artist ?: pb.details?.author?.ifEmpty { null } ?: pb.video?.author
    // the size is known before the window opens: a header while something is loaded, the rows, a divider
    val rows = if (loaded) 4 else 2
    val height = 8 + 8 + (if (loaded) HEAD_H + 9 else 0) + rows * ROW_H + 9 + 8
    val dismiss by rememberUpdatedState(onDismiss)
    // AWT's screen coordinates are already the scaled ones Compose's dp are: beside the pointer, above the taskbar
    val screen = Toolkit.getDefaultToolkit().screenSize
    val x = (if (at.x + MENU_W > screen.width) at.x - MENU_W else at.x).coerceAtLeast(0)
    val y = (at.y - height).coerceAtLeast(0)
    Window(
        visible = true,
        onPreviewKeyEvent = { e -> if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) { dismiss(); true } else false },
        create = {
            ComposeWindow().apply {
                isUndecorated = true
                isTransparent = true
                // a utility window: no button of its own on the taskbar
                type = java.awt.Window.Type.UTILITY
                isAlwaysOnTop = true
                isResizable = false
                setBounds(x, y, MENU_W, height)
                // a click anywhere else closes it, as a menu does
                addWindowFocusListener(object : WindowAdapter() {
                    override fun windowLostFocus(e: WindowEvent) { dismiss() }
                })
            }
        },
        dispose = { it.dispose() },
        update = { w -> if (!w.isFocused) { w.toFront(); w.requestFocus() } },
    ) {
        // the menu is a window of its own, outside App: it mirrors in Arabic like the rest of the app (#390)
        CompositionLocalProvider(
            LocalLayoutDirection provides if (settings.lang == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current,
        ) {
            TubeTheme(settings.dark, null, platform.font, look = settings.look, night = settings.nightTheme) {
                val c = MaterialTheme.colorScheme
                Box(Modifier.fillMaxSize().padding(8.dp)) {
                    Column(
                        Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)).background(c.surfaceContainer)
                            .border(1.dp, c.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(14.dp)).padding(vertical = 8.dp, horizontal = 6.dp),
                    ) {
                        if (loaded) {
                            Column(Modifier.fillMaxWidth().height(HEAD_H.dp).padding(horizontal = 10.dp), verticalArrangement = Arrangement.Center) {
                                Text(nowTitle.orEmpty(), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!nowBy.isNullOrEmpty()) Text(nowBy, fontSize = 12.sp, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Divider()
                            MenuRow(Sym.SkipPrevious.fill, tr("Previous")) { pb.previous() }
                            MenuRow(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play")) {
                                if (st.playing) state.player.pause() else state.player.play()
                            }
                            MenuRow(Sym.SkipNext.fill, tr("Next"), enabled = pb.canNext) { pb.skipNext() }
                        }
                        MenuRow(Sym.Home.outline, tr("Open TubeHaus"), onClick = onOpen)
                        Divider()
                        MenuRow(Sym.Close.fill, tr("Quit"), onClick = onQuit)
                    }
                }
            }
        }
    }
}

@Composable
private fun Divider() {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 8.dp).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
}

@Composable
private fun MenuRow(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().height(ROW_H.dp).clip(RoundedCornerShape(8.dp))
            .background(if (hovered && enabled) c.onSurface.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent)
            .hoverable(src).clickable(src, null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp).alpha(if (enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
        Text(label, Modifier.padding(start = 14.dp), fontSize = 14.sp, color = c.onSurface)
    }
}
