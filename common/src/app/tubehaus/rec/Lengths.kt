package app.tubehaus.rec

import app.tubehaus.engine.Diag
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import app.tubehaus.engine.ChannelPage
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * The lengths the subscription feed lacks (#131): it comes from each channel's RSS, which has none. A channel's
 * Videos tab lists its recent videos with their lengths, and its Live tab the streams that ended, so they are asked
 * when one of that channel's videos without a length is on screen, never for channels nobody scrolls to.
 */
object Lengths {
    /** video id → seconds, for the cards to read (they redraw when one arrives) */
    val known = mutableStateMapOf<String, Int>()
    /** goes up with each read of the subscription feed: cards still without a length [want] it again */
    var round by mutableIntStateOf(0)
        private set
    private class Asked { val lock = Mutex(); val answers = LengthAnswers() }
    private val channels = Sys.concurrentMap<String, Asked>()
    private val gate = Semaphore(3)
    private val scope = CoroutineScope(SupervisorJob() + Sys.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Diag.note("lengths", e) })

    fun of(v: Video): Int = v.lengthSec.takeIf { it > 0 } ?: known[v.id] ?: 0

    /** the lengths in a list that was read anyway */
    fun learn(videos: List<Video>) {
        val found = videos.filter { it.lengthSec > 0 }.associate { it.id to it.lengthSec }
        if (found.isNotEmpty()) known.putAll(found)
    }

    fun feedRead() { round++ }

    /** looks up [v]'s channel when the video has no length yet and asking can bring one ([LengthAnswers]) */
    fun want(v: Video) {
        if (v.lengthSec > 0 || v.live || v.short || v.channelId.isEmpty() || v.id in known) return
        val c = channels.getOrPut(v.channelId) { Asked() }
        scope.launch {
            // one at a time for a channel: its other videos on screen mostly find their length in the same answer
            c.lock.withLock {
                while (v.id !in known) {
                    val tab = c.answers.next(v.id, v.publishedAt * 1000, Sys.nowMs()) ?: break
                    val page = gate.withPermit {
                        try { YouTube.channel(v.channelId, tab) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    }
                    c.answers.got(tab, page, Sys.nowMs())
                    page?.let { learn(it.videos()) }
                }
            }
        }
    }
}

private fun ChannelPage.videos() = items.items.filterIsInstance<Video>()

/**
 * What one channel's tabs answered, and so which of them to ask for a video still without a length (times in ms).
 * A tab is asked again only when that can help: after a failure, for a video newer than its answer, and, less often,
 * for one it listed without a length (a stream that was on or still to come).
 */
internal class LengthAnswers {
    /** [without]: the videos listed without a length; null when the tab couldn't be read */
    private class Answer(val at: Long, val without: Set<String>?)
    private val answers = HashMap<YouTube.Tab, Answer>()
    private var streams = false

    fun next(id: String, publishedAt: Long, now: Long): YouTube.Tab? = when {
        due(YouTube.Tab.VIDEOS, id, publishedAt, now) -> YouTube.Tab.VIDEOS
        // streams are only in the Live tab, and not every channel has one. A video without a date isn't from the feed
        // but from an imported history, and mostly too old for either tab
        streams && publishedAt > 0 && answers[YouTube.Tab.VIDEOS]?.without?.contains(id) == false && due(YouTube.Tab.LIVE, id, publishedAt, now) -> YouTube.Tab.LIVE
        else -> null
    }

    fun got(tab: YouTube.Tab, page: ChannelPage?, now: Long) {
        answers[tab] = Answer(now, page?.videos()?.filter { it.lengthSec <= 0 }?.map { it.id }?.toSet())
        if (page != null) streams = page.tabs.any { it.kind == "streams" }
    }

    private fun due(tab: YouTube.Tab, id: String, publishedAt: Long, now: Long): Boolean {
        val a = answers[tab] ?: return true
        val age = now - a.at
        return when {
            a.without == null || publishedAt > a.at - LAG -> age >= SOON
            id in a.without -> age >= LATER
            else -> false
        }
    }

    private companion object {
        const val SOON = 2 * 60_000L
        const val LATER = 30 * 60_000L
        /** a new video can be in the RSS feed some minutes before it is in its channel's tab */
        const val LAG = 5 * 60_000L
    }
}
