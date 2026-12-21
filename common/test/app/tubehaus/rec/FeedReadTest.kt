package app.tubehaus.rec

import app.tubehaus.data.Store
import app.tubehaus.data.Sub
import app.tubehaus.engine.ChannelPage
import app.tubehaus.engine.Video
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** The subscriptions' feeds read once for everyone asking at the same time, and gently on a weak device (#626). */
class FeedReadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val reads = ConcurrentHashMap<String, AtomicInteger>()
    private val liveTabs = AtomicInteger()
    private val now = AtomicInteger()
    private val most = AtomicInteger()

    private fun store(n: Int) = Store(tmp.newFolder().toOkioPath()).also { s ->
        s.lib.update { it.copy(subs = (1..n).associate { i -> "UC$i" to Sub("Channel $i") }) }
    }

    private fun feed(store: Store, weak: Boolean, go: CompletableDeferred<Unit>? = null) = Feed(store, weak,
        readFeed = { cid ->
            reads.getOrPut(cid) { AtomicInteger() }.incrementAndGet()
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            try { go?.await(); delay(5) } finally { now.decrementAndGet() }
            listOf(Video("$cid-v", "upload", channelId = cid, publishedAt = 1))
        },
        readLiveTab = { liveTabs.incrementAndGet(); throw IllegalStateException("no live tab here") },
    )

    @Test fun readsAtTheSameTimeShareOne() = runBlocking {
        val go = CompletableDeferred<Unit>()
        val feed = feed(store(50), weak = false, go = go)
        // all four have asked before any feed is in
        val asks = (1..4).map { async(start = CoroutineStart.UNDISPATCHED) { feed.all() } }
        go.complete(Unit)
        val lists = withTimeout(10_000) { asks.awaitAll() }
        assertEquals(50, reads.size)
        assertTrue("each feed once: $reads", reads.values.all { it.get() == 1 })
        assertEquals(20, liveTabs.get())
        assertTrue("the same list for all", lists.all { it == lists[0] } && lists[0].size == 50)
    }

    @Test fun aWeakDeviceReadsThreeAtATimeAndTheLiveTabsLater() = runBlocking {
        val feed = feed(store(30), weak = true)
        assertEquals(30, withTimeout(10_000) { feed.all() }.size)
        assertEquals(3, most.get())
        assertEquals(0, liveTabs.get())
        // the next read asks the live tabs; the feeds read a moment ago aren't asked again
        withTimeout(10_000) { feed.all() }
        assertEquals(20, liveTabs.get())
        assertEquals(3, most.get())
        assertTrue("each feed once: $reads", reads.values.all { it.get() == 1 })
    }

    @Test fun aForcedReadOrAnotherPersonsDoesNotJoin() = runBlocking {
        val go = CompletableDeferred<Unit>()
        val feed = feed(store(5), weak = false, go = go)
        val asks = listOf(
            async(start = CoroutineStart.UNDISPATCHED) { feed.all() },
            // pull to refresh doesn't take up a read that may use older feeds
            async(start = CoroutineStart.UNDISPATCHED) { feed.all(force = true) },
            // but a normal read takes up a forced one
            async(start = CoroutineStart.UNDISPATCHED) { feed.all() },
        ) + run {
            feed.startOver()
            // another person's read doesn't hand over the previous one's feed
            listOf(async(start = CoroutineStart.UNDISPATCHED) { feed.all() })
        }
        // every read asks all five at once and waits; then none of them can take another's feeds
        withTimeoutOrNull(10_000) { while (reads.values.sumOf { it.get() } < 15) delay(1) }
        go.complete(Unit)
        withTimeout(10_000) { asks.awaitAll() }
        assertTrue("three reads of each feed: $reads", reads.size == 5 && reads.values.all { it.get() == 3 })
    }

    @Test fun otherDevicesReadEightAtATimeWithTheLiveTabs() = runBlocking {
        val feed = feed(store(30), weak = false)
        withTimeout(10_000) { feed.all() }
        assertEquals(8, most.get())
        assertEquals(20, liveTabs.get())
    }
}
