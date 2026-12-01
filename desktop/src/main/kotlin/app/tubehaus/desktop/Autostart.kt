package app.tubehaus.desktop

import java.io.File

/**
 * Windows: TubeHaus starts when you sign in to Windows, in the tray (Settings → Start with Windows), so the
 * new video notifications can come without opening it first. A value under the user's own Run key
 * (no administrator needed) that starts the installed TubeHaus.exe with [FLAG]; only the installed app can,
 * not one run from Gradle.
 */
object Autostart {
    private const val KEY = """HKCU\Software\Microsoft\Windows\CurrentVersion\Run"""
    private const val NAME = "TubeHaus"
    /** started by Windows: the window stays in the tray */
    const val FLAG = "--tray"

    /** the TubeHaus.exe this is running from: the launcher runs Java inside its own process */
    val exe: String? by lazy {
        (System.getProperty("jpackage.app-path") ?: ProcessHandle.current().info().command().orElse(null))
            ?.takeIf { it.endsWith(".exe", ignoreCase = true) && !File(it).name.startsWith("java", ignoreCase = true) && File(it).isFile }
    }

    fun on(): Boolean = reg("query", KEY, "/v", NAME) == 0

    fun set(on: Boolean): Boolean {
        val e = exe ?: return false
        return if (on) reg("add", KEY, "/v", NAME, "/t", "REG_SZ", "/d", "\"$e\" $FLAG", "/f") == 0
        else reg("delete", KEY, "/v", NAME, "/f") == 0
    }

    private fun reg(vararg args: String): Int = runCatching {
        ProcessBuilder(listOf("reg") + args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
    }.getOrDefault(-1)
}
