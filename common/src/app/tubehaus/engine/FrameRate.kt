package app.tubehaus.engine

/**
 * Settings → Frame rate (#411): which video tracks the player may choose from, under the quality limit [cap].
 * "" (Auto) leaves them as they are. "res": the highest resolution first, and at that resolution 60 fps when there is
 * one (a 30 fps track is dropped where the same size comes at 60 in the same codec), so 1440p30 beats 1080p60.
 * "fps": 60 fps first, then the highest resolution with it: 30 fps tracks at or above the smallest 60 fps size are
 * dropped, so 1080p60 beats 1440p30; smaller 30 fps tracks stay for a slow connection to fall back on.
 * Only drops tracks, never adds any: a video without 60 fps plays as before, at the frame rate it has.
 */
object FrameRate {
    private fun high(f: Format) = f.fps >= 48

    fun filter(video: List<Format>, cap: Int, pref: String): List<Format> {
        if (pref.isEmpty() || video.none(::high)) return video
        val out = when (pref) {
            "res" -> video.filter { f -> high(f) || video.none { o -> high(o) && o.height == f.height && o.codecFamily == f.codecFamily } }
            "fps" -> {
                val min60 = video.filter { high(it) && it.height <= cap }.minOfOrNull { it.height } ?: return video
                video.filter { high(it) || it.height < min60 }
            }
            else -> video
        }
        return out.ifEmpty { video }
    }
}
