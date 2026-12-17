package app.tubehaus.ui

import app.tubehaus.engine.Sys

/**
 * When a channel uploads, from the exact times its videos came out in the subscriptions feed: the days of the
 * week it keeps to, the hour, or how many days apart. Shown under the channel's name; nothing for a channel
 * with too few videos known or without a pattern.
 */
object Rhythm {
    private val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    /** the device's offset from UTC in seconds, to the hour (as dayOf works it out) */
    fun localOffset(): Long {
        val now = Sys.nowMs() / 1000
        val p = Sys.today().split('-').mapNotNull { it.toIntOrNull() }
        if (p.size != 3) return 0
        val localNow = daysFromCivil(p[0], p[1], p[2]) * 86400 + Sys.hour() * 3600L + now % 3600
        val d = localNow - now
        val r = d.mod(3600L)
        return if (r * 2 >= 3600) d - r + 3600 else d - r
    }

    /** the line for uploads at [times] (epoch seconds) in a zone [offset] seconds from UTC, or null */
    fun line(times: List<Long>, offset: Long): String? {
        val t = times.filter { it > 0 }.distinct().sorted()
        if (t.size < 5) return null
        val local = t.map { it + offset }
        val parts = ArrayList<String>()
        // days of the week: the ones that have most of the uploads between them
        val byDay = IntArray(7)
        for (x in local) byDay[((x.floorDiv(86400L) % 7 + 7 + 3) % 7).toInt()]++
        val gaps = t.zipWithNext { a, b -> b - a }.sorted()
        val gapDays = gaps[gaps.size / 2] / 86400.0
        val days = byDay.indices.filter { byDay[it] * 7 >= t.size * 2 }       // at least 2/7 of them on that day
        if (gapDays <= 1.3) parts += tr("Uploads almost every day")
        else if (days.isNotEmpty() && days.size <= 3 && days.sumOf { byDay[it] } * 4 >= t.size * 3)
            parts += tr("Usually uploads on {d}").replace("{d}", days.joinToString(", ") { tr(DAYS[it]) })
        else if (gapDays <= 45) parts += tr("Uploads about every {n} days").replace("{n}", "${kotlin.math.round(gapDays).toInt().coerceAtLeast(2)}")
        // the hour: three hours that have at least half of them
        val byHour = IntArray(24)
        for (x in local) byHour[((x.mod(86400L)) / 3600).toInt()]++
        val window = { h: Int -> byHour[(h + 23) % 24] + byHour[h] + byHour[(h + 1) % 24] }
        // windows that hold the same uploads: the one whose own hour has the most (all of them at 18:xx: the windows
        // round 17, 18 and 19 hold the same, and 18 is the one; before, the first of them, 17, an hour early)
        val best = (0 until 24).maxWithOrNull(compareBy<Int>({ window(it) }, { byHour[it] }))!!
        if (window(best) * 2 >= t.size)
            parts += tr(if (parts.isEmpty()) "Usually uploads around {t}" else "around {t}").replace("{t}", "${best.toString().padStart(2, '0')}:00")
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
