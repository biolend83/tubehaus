package app.tubehaus.engine

import kotlinx.coroutines.delay
import kotlin.concurrent.Volatile
import kotlin.random.Random

/**
 * When YouTube says "too many requests" (429) or "busy" (503): wait and ask again, longer the
 * second time and never on a fixed beat (1-2 s, then 3-6 s), and hold the other YouTube requests
 * for that long too, so a burst (a page of results, a channel's tabs) doesn't keep knocking.
 * Two retries at most: someone is waiting, and a longer block isn't something waiting fixes.
 * The Apple TV app has the same rule in Swift (tvos/Sources/Engine.swift).
 */
object Backoff {
    @Volatile private var coolUntil = 0L
    private const val RETRIES = 2
    private const val MAX_HOLD_MS = 6000L

    fun busy(code: Int) = code == 429 || code == 503

    /** waits out a pause another request was told to take */
    suspend fun cool() {
        val w = coolUntil - Sys.nowMs()
        if (w > 0) delay(minOf(w, MAX_HOLD_MS))
    }

    private suspend fun pause(attempt: Int) {
        val base = if (attempt == 0) 1000L else 3000L
        val p = base + Random.nextLong(base)
        coolUntil = maxOf(coolUntil, Sys.nowMs() + p)
        delay(p)
    }

    /** a server-side hiccup that a second try usually gets past (yt-dlp asks again on these as well) */
    fun flaky(code: Int) = code == 500 || code == 502 || code == 504

    /**
     * [block] throws [HttpError] on a non-2xx answer (Net.get/post). Besides the waits above, a 500/502/504
     * is asked once more and a dropped connection or a timeout up to twice, after short pauses, as yt-dlp
     * does: on a phone moving between networks the first try often fails where the next one works.
     */
    suspend fun <T> retry(block: suspend () -> T): T {
        var attempt = 0
        var hiccups = 0
        while (true) {
            cool()
            try {
                return block()
            } catch (e: HttpError) {
                if (flaky(e.code) && hiccups == 0) { hiccups++; delay(400L + Random.nextLong(400)); continue }
                if (!busy(e.code) || attempt == RETRIES) throw e
                pause(attempt++)
            } catch (e: okio.IOException) {
                // twice at most, the second wait twice the first and each a little random, so requests that
                // failed together don't all come back at the same moment
                if (hiccups >= 2) throw e
                Diag.note("net", e)
                val base = 500L shl hiccups++
                delay(base + Random.nextLong(base))
            }
        }
    }

    /** [block] gives the HTTP status with the answer (Net.raw) */
    suspend fun <T> retryStatus(block: suspend () -> Pair<Int, T>): Pair<Int, T> {
        var attempt = 0
        while (true) {
            cool()
            val r = block()
            if (!busy(r.first) || attempt == RETRIES) return r
            pause(attempt++)
        }
    }
}
