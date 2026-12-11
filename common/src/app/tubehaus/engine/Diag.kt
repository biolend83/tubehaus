package app.tubehaus.engine

import kotlin.concurrent.Volatile

/**
 * The last errors the app caught and carried on from, newest last, kept in memory only (nothing is sent
 * anywhere): Settings > Copy error log puts them in a bug report.
 */
object Diag {
    private const val KEEP = 120
    @Volatile private var lines: List<String> = emptyList()

    fun note(where: String, e: Throwable) {
        val head = e::class.simpleName + ": " + (e.message ?: "").take(300)
        val at = e.stackTraceToString().lineSequence().drop(1).map { it.trim() }
            .filter { it.startsWith("at app.tubehaus") }.take(4).joinToString(" < ")
        note(where, if (at.isEmpty()) head else "$head [$at]")
    }

    fun note(where: String, what: String) {
        lines = (lines + "${Sys.shortTime(Sys.nowMs())} $where: $what").takeLast(KEEP)
    }

    fun text(): String = lines.joinToString("\n")
}
