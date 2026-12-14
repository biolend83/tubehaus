package app.tubehaus.engine

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The few things the shared code needs from the system, for the C library (no JVM). The JVM twin is in
 * common/jvm. The language, region and system name come from the app that loads the library (thn_init).
 */
object Sys {
    fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    val IO: CoroutineDispatcher = Dispatchers.IO

    /** "2026-10-28T12:00:00+00:00" → epoch seconds */
    fun isoSeconds(s: String): Long? = runCatching { Instant.parse(s).epochSeconds }.getOrNull()

    private fun here() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())

    /** "2026-10-28", for file names */
    fun today(): String = here().date.toString()
    /** the hour of the day here, 0..23 */
    fun hour(): Int = here().hour

    /** "13:05" */
    fun shortTime(ms: Long): String {
        val t = Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())
        return "${t.hour}:${t.minute.toString().padStart(2, '0')}"
    }

    /** names of countries and languages need the system's tables, which the app has: it fills these (thn_names) */
    val countryNames: MutableMap<String, String> = concurrentMap()
    val languageNames: MutableMap<String, String> = concurrentMap()
    fun countryName(code: String, lang: String): String = countryNames[code] ?: code
    fun languageName(code: String, lang: String): String = languageNames[code] ?: languageNames[code.substringBefore('-')] ?: code

    var language = "en"
    var region = "US"
    var os = ""
    var arch = ""
    fun deviceLanguage(): String = language
    fun deviceRegion(): String = region
    fun osName(): String = os
    fun osArch(): String = arch

    fun <K : Any, V : Any> concurrentMap(): MutableMap<K, V> = LockedMap()
}

/** a lock for a few lines of blocking code (a file write) */
class SysLock {
    private val l = reentrantLock()
    fun <T> run(block: () -> T): T = l.withLock(block)
}

/** a map several threads use at once: every call under one lock (the iterators work on a copy) */
private class LockedMap<K, V> : MutableMap<K, V> {
    private val m = HashMap<K, V>()
    private val l = reentrantLock()
    override val size: Int get() = l.withLock { m.size }
    override fun isEmpty() = l.withLock { m.isEmpty() }
    override fun containsKey(key: K) = l.withLock { m.containsKey(key) }
    override fun containsValue(value: V) = l.withLock { m.containsValue(value) }
    override fun get(key: K): V? = l.withLock { m[key] }
    override fun put(key: K, value: V): V? = l.withLock { m.put(key, value) }
    override fun remove(key: K): V? = l.withLock { m.remove(key) }
    override fun putAll(from: Map<out K, V>) = l.withLock { m.putAll(from) }
    override fun clear() = l.withLock { m.clear() }
    override val keys: MutableSet<K> get() = l.withLock { m.keys.toMutableSet() }
    override val values: MutableCollection<V> get() = l.withLock { m.values.toMutableList() }
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>> get() = l.withLock { HashMap(m).entries }
}
