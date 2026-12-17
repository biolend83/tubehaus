package app.tubehaus.rec

import app.tubehaus.engine.Video

/** the app's Lengths (rec/Lengths.kt) keeps its answers in Compose state for the cards; here only what Recommend calls */
object Lengths {
    private val known = HashMap<String, Int>()
    fun of(v: Video): Int = v.lengthSec.takeIf { it > 0 } ?: known[v.id] ?: 0
    fun learn(videos: List<Video>) { videos.filter { it.lengthSec > 0 }.forEach { known[it.id] = it.lengthSec } }
    fun feedRead() {}
}
