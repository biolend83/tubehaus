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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Sym
import app.tubehaus.ui.TubeTheme
import app.tubehaus.ui.tr
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.imageio.ImageIO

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
        SystemTray.getSystemTray().add(icon)
        onDispose { SystemTray.getSystemTray().remove(icon) }
    }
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
                        MenuRow(if (st.playing) Sym.Pause.fill else Sym.PlayArrow.fill, tr(if (st.playing) "Pause" else "Play")) {
                            if (st.playing) state.player.pause() else state.player.play()
                        }
                        MenuRow(Sym.SkipNext.fill, tr("Next"), enabled = pb.next != null) { pb.skipNext() }
                    }
                    MenuRow(Sym.Home.outline, tr("Open TubeHaus"), onClick = onOpen)
                    Divider()
                    MenuRow(Sym.Close.fill, tr("Quit"), onClick = onQuit)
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
