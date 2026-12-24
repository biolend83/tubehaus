package app.tubehaus.desktop

import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread

/** a stream cut off part-way with a playback method picked: that client's fresh addresses are refused too (#651) */
internal const val CUT_OFF = "YouTube stopped this video partway with the playback method you picked. Choose Auto under Playback method to go on."

/** what the player does when YouTube cut a stream of its video off part-way (#651) */
internal enum class AfterCut { NOTHING, ASK_AGAIN, FAIL }

internal fun afterCut(force: String, askedAgain: Boolean): AfterCut = when {
    // a picked method's client is refused again, fresh addresses or not, and SABR comes only without one (Play.stream)
    force != "" -> AfterCut.FAIL
    // asked anew once already for this load: opened again as any stream that broke off
    askedAgain -> AfterCut.NOTHING
    else -> AfterCut.ASK_AGAIN
}

/**
 * YouTube cut off a stream of the playing video part-way (LocalProxy, Play.cut). Opened again it is refused again: it
 * was reopened 3 times, a black picture under the sound that went on (#651). As on Android, the video is asked for
 * anew, now the SABR way, and opened where it is; with a method picked that is the same client, so the player says so.
 *
 * Everything here runs under the player's [lock]. [ask] is YouTube's; a test has its own, and runs [background] at once.
 */
internal class CutOffs(
    private val lock: Any,
    private val player: Player,
    private val ask: suspend (String) -> Stream = { YouTube.stream(it) },
    private val force: () -> String = { YouTube.force },
    /** how long the ask may take (YouTube.stream may try every client, and has no limit of its own) */
    private val askMs: Long = 30_000,
    private val background: (() -> Unit) -> Unit = { thread(isDaemon = true, name = "mpv-cut", block = it) },
) {
    /** the player's side of it */
    interface Player {
        /** the stream playing now */
        val stream: Stream?
        /** the app's kept answer for [id] is the cut one */
        fun forget(id: String)
        /** a method is picked: it stops and says why (once: the picture and the sound are cut off both) */
        fun fail()
        /** [got] replaces the cut stream, opened where it is */
        fun openAnew(got: Stream)
        /** no new stream came: [s] is opened again where it is, as any stream that broke off */
        fun openAgain(s: Stream)
    }

    /** the video asked for anew this load (cut again, it is opened again as any stream that broke off) */
    private var cutFor: String? = null
    /** the stream being replaced meanwhile */
    private var replacing: Stream? = null
    /** the player meant to open [replacing] again meanwhile (it ended early, stood still): done if no new stream comes */
    private var missed = false
    private var generation = 0L

    /** a video loaded (or the same one again): the next cut-off is asked anew */
    fun reset() { synchronized(lock) { generation++; cutFor = null; replacing = null; missed = false } }

    /**
     * Whether [s] is being replaced: the player's own opening again waits for that, as it would open the dead stream.
     * It is remembered: mpv may have hit the cut and ended meanwhile, and nothing else opens it if the ask fails.
     */
    fun replaces(s: Stream): Boolean = synchronized(lock) {
        if (replacing === s) missed = true
        replacing === s
    }

    /** YouTube cut off the stream opened at [opened] (LocalProxy) */
    fun cut(opened: String, stopped: Boolean = false) { synchronized(lock) { cutNow(opened, stopped) } }

    private fun cutNow(opened: String, stopped: Boolean) {
        val s = player.stream ?: return
        // an earlier video's, or one asked anew already
        if (replacing === s || (s.video + s.audio).none { it.url == opened }) return
        when (afterCut(force(), askedAgain = cutFor == s.id)) {
            AfterCut.NOTHING -> {}
            AfterCut.FAIL -> player.fail()
            AfterCut.ASK_AGAIN -> {
                cutFor = s.id
                replacing = s
                missed = stopped
                System.err.println("mpv: ${s.id} cut off, asking YouTube for it anew")
                player.forget(s.id)
                val load = generation
                background { answer(s, load) }
            }
        }
    }

    private fun answer(s: Stream, load: Long) {
        val got = try { runBlocking { withTimeout(askMs) { ask(s.id) } } } catch (e: Exception) {
            System.err.println("mpv: ${s.id} could not be asked for anew: ${e.message}"); null
        }
        synchronized(lock) {
            // another video meanwhile, or this one loaded again
            if (generation != load || replacing !== s || player.stream !== s) return@synchronized
            replacing = null
            val wasMissed = missed.also { missed = false }
            if (got != null) {
                System.err.println("mpv: ${s.id} opened anew the ${got.client} way")
                player.openAnew(got)
            } else if (wasMissed) player.openAgain(s)
            // else mpv still plays what it holds: when that runs out, it is opened again as any stream that broke off
        }
    }
}
