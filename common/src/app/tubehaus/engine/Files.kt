package app.tubehaus.engine

import okio.FileSystem
import okio.IOException
import okio.Path

// Small files through okio, which works the same on Android, the desktop and iOS.

/** the file's text, or null when there is no such file or it can't be read */
fun Path.readTextOrNull(): String? = try {
    if (FileSystem.SYSTEM.exists(this)) FileSystem.SYSTEM.read(this) { readUtf8() } else null
} catch (_: IOException) { null }

/** writes [text], making the folder first */
fun Path.writeText(text: String) {
    parent?.let { FileSystem.SYSTEM.createDirectories(it) }
    FileSystem.SYSTEM.write(this) { writeUtf8(text) }
}
