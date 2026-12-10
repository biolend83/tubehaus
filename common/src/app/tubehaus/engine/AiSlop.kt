package app.tubehaus.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.FileSystem
import okio.Path

/**
 * Hide AI-made channels: AiSList (github.com/Override92/AiSList, CC BY-NC 4.0), a community list of
 * channels that post AI-generated videos, by channel ID (github.com/theSiegs/aislist-channel-ids).
 * Fetched only when the setting is on, at most once a day, and kept for the next start; nothing is sent.
 * Blocklist channels leave Home, search and related videos (not your subscriptions); warnlist ones are marked.
 */
object AiSlop {
    private const val BASE = "https://raw.githubusercontent.com/theSiegs/aislist-channel-ids/main/lists/"
    private const val BLOCK = "aislist_blocklist_ids.txt"
    private const val WARN = "aislist_warnlist_ids.txt"
    private const val DAY = 86_400_000L

    private val _block = MutableStateFlow<Set<String>>(emptySet())
    private val _warn = MutableStateFlow<Set<String>>(emptySet())
    val block: StateFlow<Set<String>> = _block
    val warn: StateFlow<Set<String>> = _warn
    private val lock = Mutex()

    /** the lists from [dir], then a fresh copy when the kept one is a day old or missing */
    suspend fun ensure(dir: Path) = lock.withLock {
        val fs = FileSystem.SYSTEM
        for ((name, flow) in listOf(BLOCK to _block, WARN to _warn)) {
            val f = dir / name
            if (flow.value.isEmpty()) f.readTextOrNull()?.let { flow.value = ids(it) }
            val age = runCatching { fs.metadata(f).lastModifiedAtMillis }.getOrNull()?.let { Sys.nowMs() - it }
            if (age != null && age < DAY && flow.value.isNotEmpty()) continue
            val text = runCatching { Net.get(BASE + name) }.getOrNull() ?: continue
            val set = ids(text)
            if (set.isEmpty()) continue
            flow.value = set
            runCatching { f.writeText(text) }
        }
    }

    /** a channel ID a line, "!" starts a comment */
    private fun ids(text: String): Set<String> = text.lineSequence()
        .map { it.substringBefore('!').trim().substringBefore(' ') }
        .filter { it.startsWith("UC") && it.length == 24 }
        .toHashSet()
}
