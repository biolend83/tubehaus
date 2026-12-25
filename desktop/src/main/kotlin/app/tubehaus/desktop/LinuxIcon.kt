package app.tubehaus.desktop

/**
 * Linux: the dock showed a grey gear for the open window (#694). The desktop finds a window's icon by its class, and
 * Java names that after the main class (app-tubehaus-desktop-MainKt), which no installed app has. This is the name of
 * the .deb's and .rpm's entry, tubehaus-TubeHaus.desktop. Before the first window, once the toolkit is made
 * (it sets its own name then); needs --add-opens java.desktop/sun.awt.X11.
 */
object LinuxIcon {
    const val CLASS = "tubehaus-TubeHaus"

    fun apply() {
        if (!System.getProperty("os.name").startsWith("Linux")) return
        runCatching {
            val kit = java.awt.Toolkit.getDefaultToolkit()
            if (kit.javaClass.name != "sun.awt.X11.XToolkit") return
            kit.javaClass.getDeclaredField("awtAppClassName").apply { isAccessible = true }.set(null, CLASS)
        }.onFailure { System.err.println("[linux] window class: $it") }
    }
}
