package app.tubehaus.desktop

import app.tubehaus.engine.Format
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import app.tubehaus.engine.YtError
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Fresh addresses for a video's files, when YouTube refuses the ones a player has: their 6 hours are up, or the
 * network's public address changed (YouTube ties them to it; a 5G connection gets a new one a couple of times a day).
 * The video's streams are asked for again, as the app asks for them, and the same file picked: so the same bytes, and
 * [LocalProxy] carries on from the byte it got to without mpv knowing.
 *
 * One asking serves the video's picture and sound, as they are refused together. [ask] is YouTube's; a test has its own.
 */
internal class FreshStreams(
    /** how long a request waits for the answer (YouTube.stream may try every client, and has no limit of its own) */
    private val waitMs: Long = 30_000,
    /** how long an answer is used again */
    private val keepMs: Long = 60_000,
    /** how long a failure stands before YouTube is asked again: a refused stream is asked for over and over */
    private val failedMs: Long = 30_000,
    private val ask: suspend (String) -> Stream = { YouTube.stream(it) },
) {
    private class Asking(val id: String) {
        val done = CountDownLatch(1)
        @Volatile var streams: Stream? = null
        @Volatile var failure: Exception? = null
        /** when it was asked; once it is answered, when that was */
        @Volatile var at = System.currentTimeMillis()
    }

    private var last: Asking? = null

    /** A full replacement may reuse an answer that could not continue the original byte range. */
    @Synchronized fun replacement(id: String): Stream? =
        last?.takeIf { it.id == id && System.currentTimeMillis() - it.at < keepMs }?.streams

    /**
     * A fresh address for [f], a file of the video [id], YouTube having refused [refused]; null when there is none.
     * An IOException: YouTube couldn't be asked, or hasn't answered yet, and may in a while.
     */
    fun address(id: String, f: Format, refused: String): String? {
        val a = synchronized(this) { last?.takeIf { it.id == id && serves(it, refused) } ?: start(id).also { last = it } }
        if (!a.done.await(waitMs, TimeUnit.MILLISECONDS)) throw IOException("no fresh address yet")
        val s = a.streams ?: a.failure.let { e ->
            // signed out, removed, private ...: asking again brings nothing else (as Streams has it)
            if (e is YtError && e.kind != YtError.Kind.NETWORK && e.kind != YtError.Kind.OTHER) return null
            throw IOException("no fresh address now (${e?.message})")
        }
        // not one of the app's own server on this computer (SABR): its tracks have one reader each, and that is mpv
        return (s.video + s.audio).firstOrNull { it.sameFile(f) && !it.url.startsWith("http://127.0.0.1:") }?.url
    }

    /**
     * Whether [a] does for a request whose address [refused] was refused: not when it is one that [a] brought and the
     * stream then kept. (One refused before it brought a byte isn't told here, and [a] stands: YouTube gives some
     * visitors only such addresses, and asking on and on would end in its bot check.)
     */
    private fun serves(a: Asking, refused: String): Boolean {
        val age = System.currentTimeMillis() - a.at
        if (a.failure != null) return age < failedMs
        val s = a.streams
        return age < keepMs && (s == null || (s.video + s.audio).none { it.url == refused })
    }

    private fun start(id: String) = Asking(id).also { a ->
        thread(isDaemon = true, name = "fresh-streams") {
            try {
                val s = runBlocking { ask(id) }
                a.at = System.currentTimeMillis()
                a.streams = s
            } catch (e: Exception) {
                a.at = System.currentTimeMillis()
                a.failure = e
            } finally {
                System.err.println("mpv: $id asked YouTube for fresh addresses: ${if (a.streams != null) "got them" else "none came (${a.failure?.message})"}")
                a.done.countDown()
            }
        }
    }
}
