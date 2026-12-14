package app.tubehaus.engine

import kotlin.concurrent.Volatile

/**
 * SABR (YouTube's own streaming) is not in the C library yet: it is never available, so videos play from their
 * plain formats. Same names as common/jvm's Sabr, for YouTube.kt.
 */
object Sabr {
    @Volatile var host: SabrHost? = null
    @Volatile var only = false
    @Volatile var first = false
    val available: Boolean get() = false
    val warm: Boolean get() = false
    fun cool() {}
    suspend fun prepare(id: String): kotlinx.serialization.json.JsonElement? = null
    fun url(id: String, index: Int) = ""
    fun captionUrl(id: String, url: String) = url
    fun translatedUrl(url: String, to: String) = url
}

object SabrLive {
    fun master(id: String): String? = null
}

/** a live stream's past (DVR) through the app: not in the C library yet */
object LiveDvr {
    suspend fun master(url: String): String? = null
}
