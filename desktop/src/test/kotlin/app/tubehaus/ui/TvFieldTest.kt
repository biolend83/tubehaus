package app.tubehaus.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import javax.swing.SwingUtilities

/** #531: a remote's Down and Up leave a text field on a TV, and nowhere else */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class TvFieldTest {
    private object Silent : VideoPlayer {
        override val state = MutableStateFlow(PlayerState())
        override fun load(s: Stream, o: PlayOptions) {}
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) {}
        override fun setSpeed(x: Float) {}
        override fun setHeight(h: Int) {}
        override fun setCaptions(c: Caption?, translateTo: String?) {}
        override fun setLoop(on: Boolean) {}
        override fun stop() {}
        @Composable override fun View(modifier: Modifier) {}
    }

    private class Screen(override val tv: Boolean) : Platform {
        override val name = "desktop"
        override val dataDir = File(System.getProperty("java.io.tmpdir")).toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    /** a text field with something above and below it; [keys] pressed in the field; who has the focus after */
    private fun after(tv: Boolean, keys: List<Key>): String {
        var focused = ""
        SwingUtilities.invokeAndWait {
            val scene = ImageComposeScene(400, 400)
            try {
                scene.setContent {
                    CompositionLocalProvider(LocalPlatform provides Screen(tv)) {
                        val field = remember { FocusRequester() }
                        Column {
                            Box(Modifier.size(40.dp).onFocusChanged { if (it.isFocused) focused = "above" }.focusable())
                            OutlinedTextField("abc", {}, Modifier.focusRequester(field).onFocusChanged { if (it.isFocused) focused = "field" }.tvField(),
                                singleLine = true)
                            Box(Modifier.size(40.dp).onFocusChanged { if (it.isFocused) focused = "below" }.focusable())
                        }
                        LaunchedEffect(Unit) { field.requestFocus() }
                    }
                }
                scene.render()
                scene.render()
                for (k in keys) {
                    for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(k, type))
                    scene.render()
                }
            } finally { scene.close() }
        }
        return focused
    }

    @Test fun downLeavesTheFieldOnATv() = assertEquals("below", after(true, listOf(Key.DirectionDown)))

    @Test fun upLeavesTheFieldOnATv() = assertEquals("above", after(true, listOf(Key.DirectionUp)))

    @Test fun leftAndRightStayForTheCursor() = assertEquals("field", after(true, listOf(Key.DirectionLeft, Key.DirectionRight)))

    @Test fun aComputerKeepsTheKeysInTheField() = assertEquals("field", after(false, listOf(Key.DirectionDown, Key.DirectionUp)))
}
