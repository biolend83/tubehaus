package app.tubehaus.engine

/**
 * Whether YouTube's RSS feeds are worth asking (times in ms). YouTube takes them down for hours now and then:
 * after several failures in a row none is asked for an hour. One alone used to do that for every channel, and
 * it may be a deleted channel or a moment without a network: [failed] is only for a channel whose page still
 * had its videos.
 */
internal class RssState {
    private var fails = 0
    private var downUntil = 0L

    @Synchronized fun down(now: Long) = now < downUntil

    @Synchronized fun ok() { fails = 0 }

    @Synchronized fun failed(now: Long) {
        // feeds asked before the last failure still come in: they don't count for the next hour
        if (now < downUntil || ++fails < DOWN_AFTER) return
        fails = 0
        downUntil = now + 3_600_000
    }

    private companion object {
        /** as the TubeHaus server (RSS_DOWN_AFTER) */
        const val DOWN_AFTER = 8
    }
}
