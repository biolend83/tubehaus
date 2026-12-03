package app.tubehaus.data

import app.tubehaus.engine.Video

/** Pure watched-state helpers scoped to explicit Mark as watched / Mark as not watched actions and card watched badges. */
object Watched {
    const val RATIO = 0.93
    private const val MAX_POS = 5000
    /** how many videos the watch history keeps */
    const val MAX_HIST = 20000
    private val VID = Regex("^[\\w-]{11}$")

    fun isValidVideoId(id: String): Boolean = VID.matches(id)

    fun isWatchedPos(pos: List<Long>?): Boolean {
        val t = pos?.getOrNull(0) ?: return false
        val len = pos.getOrNull(1) ?: return false
        return len > 0L && t.toDouble() / len.toDouble() >= RATIO
    }

    fun isWatched(lib: Library, id: String): Boolean {
        if (!isValidVideoId(id)) return false
        val p = lib.pos[id]
        if (p != null && p.size >= 2 && p[1] > 0L) return isWatchedPos(p)
        return lib.hist.any { it.id == id }
    }

    fun progressFraction(pos: List<Long>?): Float? {
        val t = pos?.getOrNull(0) ?: return null
        val len = pos.getOrNull(1) ?: return null
        if (len <= 0L) return null
        return (t.toFloat() / len.toFloat()).coerceIn(0f, 1f)
    }

    fun resolveLength(meta: Meta?, oldHist: Meta?, oldPos: List<Long>?): Pair<Int, Long> {
        val metaLen = meta?.len?.takeIf { it > 0 } ?: 0
        val histLen = oldHist?.len?.takeIf { it > 0 } ?: 0
        val oldPosLen = oldPos?.getOrNull(1)?.takeIf { it > 1L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        val len = when {
            metaLen > 0 -> metaLen
            histLen > 0 -> histLen
            oldPosLen > 0 -> oldPosLen
            else -> 0
        }
        return len to (if (len > 0) len.toLong() else 1L)
    }

    fun mergeHistoryMeta(old: Meta?, meta: Meta?, id: String, nowSec: Long): Meta = Meta(
        id = id,
        title = meta?.title?.takeIf { it.isNotEmpty() } ?: old?.title.orEmpty(),
        author = meta?.author?.takeIf { it.isNotEmpty() } ?: old?.author.orEmpty(),
        authorId = meta?.authorId?.takeIf { it.isNotEmpty() } ?: old?.authorId.orEmpty(),
        len = meta?.len?.takeIf { it > 0 } ?: old?.len ?: 0,
        published = meta?.published?.takeIf { it > 0L } ?: old?.published ?: 0L,
        views = meta?.views?.takeIf { it > 0L } ?: old?.views ?: 0L,
        live = (meta?.live == true) || (old?.live == true),
        at = nowSec,
    )

    fun trimPos(pos: Map<String, List<Long>>): Map<String, List<Long>> =
        if (pos.size <= MAX_POS) pos
        else pos.entries.sortedByDescending { it.value.getOrNull(2) ?: 0L }.take(MAX_POS).associate { it.key to it.value }

    fun applyWatched(
        lib: Library,
        video: Video,
        watched: Boolean,
        nowSec: Long,
        serverPos: Pair<Long, Long>? = null,
    ): Library {
        if (!isValidVideoId(video.id)) return lib
        if (!watched) {
            return lib.copy(
                hist = lib.hist.filter { it.id != video.id },
                pos = lib.pos - video.id,
            )
        }
        val oldHist = lib.hist.firstOrNull { it.id == video.id }
        val oldPos = lib.pos[video.id]
        val vMeta = video.meta(nowSec)
        val (resolvedLen, defaultPosLen) = resolveLength(vMeta, oldHist, oldPos)
        val posEntry = if (serverPos != null && serverPos.second > 0L) {
            listOf(serverPos.first, serverPos.second, nowSec)
        } else {
            listOf(defaultPosLen, defaultPosLen, nowSec)
        }
        val merged = mergeHistoryMeta(oldHist, vMeta, video.id, nowSec)
        val histEntry = if (resolvedLen > 0 && merged.len <= 0) merged.copy(len = resolvedLen) else merged
        val hist = (listOf(histEntry) + lib.hist.filter { it.id != video.id }).take(MAX_HIST)
        val pos = trimPos(lib.pos + (video.id to posEntry))
        return lib.copy(hist = hist, pos = pos)
    }
}
