package app.tubehaus.android

import java.io.File

/**
 * A folder picked in the system's picker, as a file path. The phone's own storage gives "primary:Movies", a card
 * "1A2B-3C4D:Videos", the Documents shortcut "home:Notes"; picked through Downloads it is the downloads provider's,
 * "raw:/storage/emulated/0/Download/Youtube" (a path already) or "downloads" (Downloads itself). Its "msf:123" ids
 * name no path: [name] (the folder's own name, asked of the provider) under Downloads is the best guess, then null.
 */
object TreePath {
    const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"

    fun of(authority: String?, id: String, storage: File, downloads: File, name: () -> String? = { null }): String? {
        if (id.startsWith("raw:")) return id.removePrefix("raw:").takeIf { it.startsWith("/") }
        if (authority == DOWNLOADS_AUTHORITY) {
            if (id == "downloads") return downloads.path
            val n = name()?.takeIf { it.isNotBlank() && '/' !in it } ?: return null
            return File(downloads, n).path
        }
        val volume = id.substringBefore(':')
        val rel = id.substringAfter(':', "")
        val base = when {
            volume.equals("primary", ignoreCase = true) -> storage
            volume.equals("home", ignoreCase = true) -> File(storage, "Documents")
            volume.isEmpty() || '/' in volume -> return null
            else -> File("/storage/$volume")
        }
        return if (rel.isEmpty()) base.path else File(base, rel).path
    }
}
