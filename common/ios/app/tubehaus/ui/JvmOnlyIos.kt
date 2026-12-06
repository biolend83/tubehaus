package app.tubehaus.ui

import app.tubehaus.engine.Lyrics
import kotlinx.coroutines.flow.MutableStateFlow

/** Lyrics translation runs on the JVM apps only (its translator lives there): on iPad the button says it couldn't. */
object LyricsTranslate {
    suspend fun of(id: String, lines: List<Lyrics.Line>, to: String): List<Lyrics.Line>? = null
}

/** yt-dlp is a computer's program: never offered on iPad. */
object YtDlpExt {
    val version = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow("")
    fun available(app: AppState) = false
    fun installed(app: AppState) = false
    fun check(app: AppState) {}
    fun install(app: AppState) {}
    fun update(app: AppState) {}
    fun remove(app: AppState) {}
    fun download(app: AppState, id: String, title: String, height: Int = 0) {}
}
