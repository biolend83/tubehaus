package app.tubehaus.ui

import app.tubehaus.engine.Chapter
import app.tubehaus.engine.Comment
import app.tubehaus.engine.chaptersIn

/**
 * Moments from comments: the times people write in the video's top comments ("2:31 this part"), as dots
 * on the seek bar with what they said; several near one time count as one, the first (most liked) said.
 * A comment that lists the video's parts, one time a line, gives a video without chapters its chapters.
 */
object Moments {
    data class Moment(val ms: Long, val text: String, val count: Int)

    private val TIME = Regex("""(?<![\d:])(?:(\d{1,2}):)?(\d{1,2}):([0-5]\d)(?![\d:])""")

    private fun ms(m: MatchResult): Long {
        val h = m.groupValues[1].toLongOrNull() ?: 0
        return ((h * 60 + m.groupValues[2].toLong()) * 60 + m.groupValues[3].toLong()) * 1000
    }

    /** the times in [comments] (a comment that lists chapters gives none: that is a list, not a moment) */
    fun of(comments: List<Comment>): List<Moment> {
        val found = ArrayList<Moment>()
        for (c in comments) {
            val times = TIME.findAll(c.text).toList()
            if (times.isEmpty() || times.size > 2) continue
            val words = c.text.replace(Regex("\\s+"), " ").trim()
            val said = if (words.length > 90) words.take(88).trimEnd() + "…" else words
            for (t in times.distinctBy { ms(it) }) found += Moment(ms(t), said, 1)
        }
        // near one another (within 4 s): one dot, the first comment's words (the list comes most liked first)
        val out = ArrayList<Moment>()
        for (m in found.sortedBy { it.ms }) {
            val last = out.lastOrNull()
            if (last != null && m.ms - last.ms <= 4000) out[out.size - 1] = last.copy(count = last.count + 1)
            else out += m
        }
        return out
    }

    /** chapters from a comment that lists the parts (at least three, in order, the first in the first two minutes) */
    fun chapters(comments: List<Comment>): List<Chapter> {
        for (c in comments) {
            if (TIME.findAll(c.text).count() < 3) continue
            chaptersIn(c.text).takeIf { it.isNotEmpty() }?.let { return it }
            // a list that skips 0:00: the start is a part of its own
            val shifted = chaptersIn("0:00 ​\n" + c.text)
            if (shifted.size >= 4 && shifted[1].startMs <= 120_000) return listOf(shifted[0].copy(title = "")) + shifted.drop(1)
        }
        return emptyList()
    }

    /** the moment at [ms] of a video [durationMs] long: within 1.5% of the bar (3 s at least) */
    fun near(list: List<Moment>, ms: Long, durationMs: Long): Moment? {
        val reach = maxOf(3000L, durationMs * 15 / 1000)
        return list.filter { kotlin.math.abs(it.ms - ms) <= reach }.minByOrNull { kotlin.math.abs(it.ms - ms) }
    }
}
