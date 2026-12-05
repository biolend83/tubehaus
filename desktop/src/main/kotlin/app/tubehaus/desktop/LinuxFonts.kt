package app.tubehaus.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Linux: the app crashed at start (SIGSEGV in libskiko, SkTypeface_fontconfig::onOpenStream) when fontconfig's
 * fallback for a character Pretendard lacks was a bitmap-only font (PCF/BDF, e.g. xorg-fonts-misc or terminus):
 * Skia's FreeType can't open those and the Skia in skiko 0.9.4 doesn't check for it (fixed in Skia 2654546a /
 * e1f426da, i.e. skiko 0.9.24 or Compose 1.10, which still draw that text as boxes). So, before anything starts
 * fontconfig, this process gets a fontconfig file that includes the usual one and hides non-scalable fonts
 * (FONTCONFIG_FILE; one that was set already and exists is included, not replaced). A user's own <acceptfont> for
 * such fonts (e.g. 70-yes-bitmaps.conf) wins over the reject, so there the crash stays until a skiko with the Skia
 * fix. Can go once Skia skips such fonts and falls back to the next one. If anything fails, FONTCONFIG_FILE stays
 * as it was.
 */
object LinuxFonts {
    private interface LibC : Library { fun setenv(name: String, value: String, overwrite: Int): Int }

    fun apply(cacheDir: File) {
        if (!System.getProperty("os.name").startsWith("Linux")) return
        val own = File(cacheDir, "fontconfig.conf")
        // ours under another spelling (a symlinked folder) is ours too: included, it would include itself (no fonts)
        val given = System.getenv("FONTCONFIG_FILE")?.let { if (File(it).isAbsolute && sameFile(it, own)) own.path else it }
        val base = base(given, given != null && File(given).isFile, System.getenv("FONTCONFIG_PATH"), own.path,
            File("/etc/fonts/fonts.conf").isFile) ?: return
        runCatching {
            val text = config(base)
            if (!own.isFile || own.readText() != text) {
                cacheDir.mkdirs()
                // written whole, then renamed: a second instance starting at the same time never reads half of it
                val tmp = File(cacheDir, "fontconfig.conf." + ProcessHandle.current().pid())
                try {
                    tmp.writeText(text)
                    Files.move(tmp.toPath(), own.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    tmp.delete()
                }
            }
            // native, so fontconfig sees it (System.getenv doesn't); no other thread reads the environment yet
            Native.load("c", LibC::class.java).setenv("FONTCONFIG_FILE", own.path, 1)
        }
    }

    /** the file ours includes; null when FONTCONFIG_FILE is ours and exists (TubeHaus started by TubeHaus) */
    internal fun base(given: String?, givenExists: Boolean, path: String?, own: String, etcExists: Boolean): String? = when {
        given == own && givenExists -> null
        // a FONTCONFIG_FILE that doesn't exist (a stale path, or ours after the cache was wiped) counts as unset
        given != own && givenExists -> given
        path.isNullOrBlank() && etcExists -> "/etc/fonts/fonts.conf"
        // found by fontconfig on its own config path (FONTCONFIG_PATH, Flatpak and Snap, another sysconfdir)
        else -> "fonts.conf"
    }

    internal fun sameFile(path: String, file: File): Boolean =
        runCatching { File(path).canonicalFile == file.canonicalFile }.getOrDefault(false)

    internal fun config(base: String): String {
        val b = base.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return """
            |<?xml version="1.0"?>
            |<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            |<!-- TubeHaus: the usual fonts without bitmap-only ones, which crash Skia (LinuxFonts.kt) -->
            |<fontconfig>
            |  <include ignore_missing="yes">$b</include>
            |  <selectfont>
            |    <rejectfont>
            |      <pattern><patelt name="scalable"><bool>false</bool></patelt></pattern>
            |    </rejectfont>
            |  </selectfont>
            |</fontconfig>
            |""".trimMargin()
    }
}
