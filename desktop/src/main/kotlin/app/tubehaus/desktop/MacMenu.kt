package app.tubehaus.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.WindowState
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Screen
import app.tubehaus.ui.tr
import androidx.compose.ui.input.key.KeyShortcut

/** set once, by the first (main) window: the app menu's Settings… (Cmd+,) and Quit go through TubeHaus */
@Volatile private var macHandlers = false

/**
 * A Mac app has its menus in the menu bar at the top of the screen. Without one, TubeHaus showed only the
 * app menu macOS makes up. The keys the window already answers itself (Cmd+[ and Cmd+], Cmd+Q) are listed
 * without a shortcut here, so a press is never taken twice.
 */
@Composable
fun FrameWindowScope.MacMenuBar(state: AppState, platform: DesktopPlatform, ws: WindowState, onQuit: () -> Unit, onClose: () -> Unit) {
    if (!isMac || platform.tv) return
    if (!macHandlers) {
        macHandlers = true
        runCatching {
            val d = java.awt.Desktop.getDesktop()
            if (d.isSupported(java.awt.Desktop.Action.APP_PREFERENCES)) d.setPreferencesHandler { state.go(Screen.Settings) }
            if (d.isSupported(java.awt.Desktop.Action.APP_QUIT_HANDLER)) d.setQuitHandler { _, r -> r.cancelQuit(); onQuit() }
        }
    }
    val settings by state.store.settings.state.collectAsState()
    MenuBar {
        Menu(tr("View")) {
            Item(tr("Back"), onClick = { state.back() })
            Item(tr("Forward"), onClick = { state.forward() })
            Item(tr("Refresh"), shortcut = KeyShortcut(Key.R, meta = true), onClick = { state.reload.value++ })
            Separator()
            Item(tr("Full screen"), shortcut = KeyShortcut(Key.F, ctrl = true, meta = true), onClick = { state.setFull(!state.fullscreen) })
        }
        Menu(tr("Go")) {
            Item(tr("Home"), shortcut = KeyShortcut(Key.One, meta = true), onClick = { state.go(Screen.Home) })
            Item(tr("Subscriptions"), shortcut = KeyShortcut(Key.Two, meta = true), onClick = { state.go(Screen.Subs) })
            Item(tr("Library"), shortcut = KeyShortcut(Key.Three, meta = true), onClick = { state.go(Screen.Library) })
            if (!settings.hideMusicTab) Item(tr("Music"), shortcut = KeyShortcut(Key.Four, meta = true), onClick = { state.go(Screen.Music) })
            Separator()
            Item(tr("Search"), shortcut = KeyShortcut(Key.F, meta = true), onClick = { state.go(Screen.Search()) })
            Item(tr("History"), shortcut = KeyShortcut(Key.Y, meta = true), onClick = { state.go(Screen.History) })
            Item(tr("Downloads"), shortcut = KeyShortcut(Key.L, meta = true, alt = true), onClick = { state.go(Screen.Downloads) })
            Item(tr("Notifications"), onClick = { state.go(Screen.Notifications) })
        }
        Menu(tr("Window")) {
            Item(tr("Minimize"), shortcut = KeyShortcut(Key.M, meta = true), onClick = { ws.isMinimized = true })
            CheckboxItem(tr("Always on top"), checked = settings.onTop, onCheckedChange = { b -> state.store.settings.update { it.copy(onTop = b) } })
            Separator()
            Item(tr("Close window"), shortcut = KeyShortcut(Key.W, meta = true), onClick = onClose)
        }
    }
}
