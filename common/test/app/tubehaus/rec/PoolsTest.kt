package app.tubehaus.rec

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/** Shorts were gone for half an hour after one request that failed, or a page left early (Discord) */
class PoolsTest {
    private var clock = 10_000L

    @Test fun aFailureIsAskedAgainSoon() = runBlocking {
        val p = Pools<Int>()
        assertEquals(emptyList<Int>(), p.get("k", 1800, { clock }) { error("no connection") })
        clock += 10
        assertEquals(emptyList<Int>(), p.get("k", 1800, { clock }) { listOf(1) })
        clock += 25
        assertEquals(listOf(1), p.get("k", 1800, { clock }) { listOf(1) })
        clock += 1700
        assertEquals(listOf(1), p.get("k", 1800, { clock }) { listOf(2) })
    }

    @Test fun whatWasThereStaysWhenTheNextOneFails() = runBlocking {
        val p = Pools<Int>()
        p.get("k", 60, { clock }) { listOf(1) }
        clock += 61
        assertEquals(listOf(1), p.get("k", 60, { clock }) { withTimeout(1) { awaitCancellation() } })
    }

    @Test fun aPageLeftEarlyKeepsNothing() = runBlocking {
        val p = Pools<Int>()
        val asked = CompletableDeferred<Unit>()
        val page = launch { p.get("k", 1800, { clock }) { asked.complete(Unit); awaitCancellation() } }
        asked.await(); page.cancel(); page.join()
        assertEquals(listOf(1), p.get("k", 1800, { clock }) { listOf(1) })
    }
}
