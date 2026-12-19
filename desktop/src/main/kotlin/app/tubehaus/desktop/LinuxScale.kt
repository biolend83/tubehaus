package app.tubehaus.desktop

import java.io.File

/**
 * Linux: Java draws at 100% unless told the desktop's scale, so on a HiDPI screen with GNOME or KDE scaling
 * (175%, 200%...) the whole app came out tiny (discussion #195). Before the window system starts, the scale is
 * read from what the desktop left behind and handed to Java as sun.java2d.uiScale:
 * TUBEHAUS_SCALE (to set it by hand), GDK_SCALE, X's Xft.dpi, KDE's kwinoutputconfig.json and kdeglobals,
 * and GNOME's monitors.xml when GNOME leaves the scaling of X apps to them. A scale given to Java already
 * (-Dsun.java2d.uiScale, J2D_UISCALE) wins.
 */
object LinuxScale {
    fun apply() {
        if (!System.getProperty("os.name").startsWith("Linux")) return
        if (System.getProperty("sun.java2d.uiScale") != null || System.getenv("J2D_UISCALE") != null) return
        val s = runCatching { find() }.getOrNull() ?: return
        if (s !in 1.05..4.0) return
        // Java on X11 only scales by whole numbers (1.5 came out as 1, KDE report): Java gets the whole part,
        // and the rest is drawn by Compose through [extra]
        val whole = kotlin.math.floor(s).coerceAtLeast(1.0)
        if (whole > 1.0) System.setProperty("sun.java2d.uiScale", whole.toInt().toString())
        extra = (s / whole).toFloat()
    }

    /** the part of the desktop's scale Java can't do (1.5 → 1.5, 2.5 → 1.25), applied to the app's density */
    @Volatile var extra = 1f
        private set

    private fun num(s: String?): Double? = s?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }

    private fun find(): Double? {
        num(System.getenv("TUBEHAUS_SCALE"))?.let { return it }
        num(System.getenv("GDK_SCALE"))?.let { g -> return g * (num(System.getenv("GDK_DPI_SCALE")) ?: 1.0) }
        // what X apps that scale themselves are told: KDE (Legacy apps: apply scaling themselves) and GNOME on X11 set it
        xftDpi()?.takeIf { it > 100 }?.let { return it / 96.0 }
        val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.config")
        val desktop = (System.getenv("XDG_CURRENT_DESKTOP") ?: "").uppercase()
        if ("KDE" in desktop) {
            return File(config, "kwinoutputconfig.json").takeIf { it.isFile }?.let { kdeScale(it.readText()) }
                ?: File(config, "kdeglobals").takeIf { it.isFile }?.let { kdeGlobals(it.readText()) }
        }
        // GNOME on Wayland upscales X apps itself, unless Xwayland native scaling is on: only then is it ours to do
        if ("GNOME" in desktop && gnomeNativeX()) return File(config, "monitors.xml").takeIf { it.isFile }?.let { gnomeScale(it.readText()) }
        return null
    }

    private fun run(vararg cmd: String): String? = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { p.destroy(); null } else out
    }.getOrNull()

    private fun gnomeNativeX(): Boolean =
        run("gsettings", "get", "org.gnome.mutter", "experimental-features")?.contains("xwayland-native-scaling") == true

    /** the largest scale of the monitors in use in the newest configuration GNOME saved */
    internal fun gnomeScale(xml: String): Double? {
        val conf = Regex("<configuration>(.*?)</configuration>", RegexOption.DOT_MATCHES_ALL).findAll(xml).lastOrNull()?.groupValues?.get(1) ?: xml
        return Regex("<logicalmonitor>(.*?)</logicalmonitor>", RegexOption.DOT_MATCHES_ALL).findAll(conf)
            .mapNotNull { m -> Regex("<scale>([0-9.]+)</scale>").find(m.groupValues[1])?.groupValues?.get(1)?.toDoubleOrNull() }
            .maxOrNull()
    }

    /** KDE Plasma 6 keeps each output's scale in kwinoutputconfig.json as "scale": 1.5 */
    internal fun kdeScale(json: String): Double? =
        Regex("\"scale\"\\s*:\\s*([0-9.]+)").findAll(json).mapNotNull { it.groupValues[1].toDoubleOrNull() }.maxOrNull()

    /** older Plasma: [KScreen] ScaleFactor=1.5 in kdeglobals */
    internal fun kdeGlobals(ini: String): Double? =
        Regex("(?m)^ScaleFactor=([0-9.]+)").find(ini)?.groupValues?.get(1)?.toDoubleOrNull()

    private fun xftDpi(): Double? =
        run("xrdb", "-query")?.let { Regex("(?m)^Xft\\.dpi:\\s*([0-9.]+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
}
