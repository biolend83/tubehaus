package app.tubehaus.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.SwingUtilities

/** the code of the browser sign-in can be copied, on its own, to type it into the page that asks for it (#619) */
class BrowserWaitTest {
    @get:Rule val tmp = TemporaryFolder()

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

    private class Device(dir: File, override val tv: Boolean) : Platform {
        override val name = "desktop"
        override val dataDir = dir.toOkioPath()
        override val cacheDir = dataDir
        override val touch = false
        override val player = Silent
        override fun share(title: String, url: String) = false
        override fun openExternal(url: String) {}
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
        override fun openTextFile(done: (String?) -> Unit) {}
        override fun setFullscreen(on: Boolean) {}
    }

    private class Clip : ClipboardManager {
        val put = ArrayList<String>()
        override fun setText(annotatedString: AnnotatedString) { put += annotatedString.text }
        override fun getText() = put.lastOrNull()?.let { AnnotatedString(it) }
    }

    private fun <T> ui(f: () -> T): T {
        var r: Result<T>? = null
        SwingUtilities.invokeAndWait { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    /** clicks all over the waiting part of the dialog; what went to the clipboard, and the message shown after */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun clickEverywhere(tv: Boolean): Pair<List<String>, String?> {
        val clip = Clip()
        val app = ui { AppState(Device(tmp.newFolder(), tv), Store(tmp.newFolder().toOkioPath())) }
        try {
            ui {
                val scene = ImageComposeScene(600, 240, Density(1f)) {
                    TubeTheme(2) {
                        CompositionLocalProvider(LocalClipboardManager provides clip) {
                            Column { BrowserWait(app, "https://tube.example.com/api/p/auth/app?c=ABCDEFGH", "ABCD-EFGH") }
                        }
                    }
                }
                try {
                    scene.render()
                    for (y in 4 until 240 step 8) for (x in 4 until 600 step 12) {
                        val at = Offset(x.toFloat(), y.toFloat())
                        scene.sendPointerEvent(PointerEventType.Press, at)
                        scene.sendPointerEvent(PointerEventType.Release, at)
                    }
                    scene.render()
                } finally { scene.close() }
            }
            // the message comes up once the main thread gets to it
            var shown: String? = null
            for (n in 1..20) {
                shown = ui { app.snackbar.currentSnackbarData?.visuals?.message }
                if (shown != null || clip.put.isEmpty()) break
                Thread.sleep(50)
            }
            return clip.put.distinct() to shown
        } finally { app.scope.cancel() }
    }

    @Test fun theCodeAloneIsCopied() = assertEquals(listOf("ABCD-EFGH") to tr("Copied"), clickEverywhere(tv = false))

    // nothing to paste it into on a TV: the code is read off the screen and typed on the phone
    @Test fun aTvHasNoCopyButton() = assertEquals(emptyList<String>() to null, clickEverywhere(tv = true))

    // the "Copied" message has the copy icon in every language, not the bell of a plain notice
    @Test fun copiedHasItsIconInEveryLanguage() {
        try {
            val bell = LANGS.map { it.first }.filter { L.lang = it; toastIcon(tr("Copied"), null) != Sym.Share.fill }
            assertEquals(emptyList<String>(), bell)
        } finally { L.lang = "en" }
    }
}
