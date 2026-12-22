package app.tubehaus.desktop

import java.awt.Frame
import java.awt.GraphicsEnvironment
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** the window's class is the installed entry's name, so the desktop finds its icon (#694); needs an X display and xprop */
class LinuxIconTest {
    @Test
    fun theWindowHasTheInstalledAppsName() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux") && !GraphicsEnvironment.isHeadless())
        assumeTrue(runCatching { ProcessBuilder("xprop", "-version").start().waitFor() == 0 }.getOrDefault(false))
        LinuxIcon.apply()
        val f = Frame("tubehaus icon test")
        try {
            f.setSize(200, 100)
            f.isVisible = true
            Thread.sleep(500)
            val p = ProcessBuilder("xprop", "-name", "tubehaus icon test", "WM_CLASS").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(out, "\"${LinuxIcon.CLASS}\"" in out)
        } finally {
            f.dispose()
        }
    }
}
