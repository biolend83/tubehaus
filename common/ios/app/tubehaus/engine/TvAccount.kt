package app.tubehaus.engine

/** Signing in the YouTube TV way is on Android and computers only: here nobody is signed in */
object TvAccount {
    data class Code(val user: String, val url: String, val intervalMs: Long, val untilMs: Long)

    const val supported = false
    val signedIn: Boolean get() = false

    fun load(path: String) {}
    fun signOut() {}
    suspend fun start(): Code = throw YtError("Not on this device", YtError.Kind.OTHER)
    suspend fun poll(c: Code): Boolean = false
    suspend fun bearer(): String? = null
}
