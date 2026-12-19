package app.tubehaus.ui

import app.tubehaus.engine.Page
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** a list loaded page by page ([Pager]) */
class PagerTest {
    @Test fun leftBeforeItCameItIsAskedForAnewOnTheWayBack() = runBlocking {
        var asked = 0
        val never = CompletableDeferred<Unit>()
        val p = Pager<Int>({ if (++asked == 1) never.await(); Page(listOf(1), null) }, { Page(emptyList()) })
        val page = launch { p.load() }
        yield(); page.cancel(); page.join()
        assertFalse("as if it had never been opened", p.started || p.loading)
        assertNull(p.error)
        p.load()
        assertEquals(listOf(1), p.items.toList())
        assertTrue(p.started)
    }

    /** "Try again" after a failure, and the page left before the answer (DrSkyfaR's case, #583) */
    @Test fun aRetryLeftBeforeItCameIsAskedForAnew() = runBlocking {
        var asked = 0
        val never = CompletableDeferred<Unit>()
        val p = Pager<Int>({ when (++asked) { 1 -> throw IllegalStateException("no network"); 2 -> never.await() }; Page(listOf(1), null) }, { Page(emptyList()) })
        p.start()
        assertEquals("no network", p.error)
        val retry = launch { p.load() }
        yield(); retry.cancel(); retry.join()
        p.start()
        assertEquals(listOf(1), p.items.toList())
        assertNull(p.error)
    }

    /** a list that has videos keeps them when a fresh load of it is left */
    @Test fun aRefreshLeftBeforeItCameKeepsWhatWasThere() = runBlocking {
        var asked = 0
        val never = CompletableDeferred<Unit>()
        val p = Pager<Int>({ if (++asked == 2) never.await(); Page(listOf(asked), null) }, { Page(emptyList()) })
        p.start()
        val refresh = launch { p.load() }
        yield(); refresh.cancel(); refresh.join()
        p.start()
        assertEquals("not asked a third time", 2, asked)
        assertEquals(listOf(1), p.items.toList())
    }

    @Test fun thePageThatTakesItOverWaitsForTheLastOneToLetGo() = runBlocking {
        var asked = 0
        val never = CompletableDeferred<Unit>()
        val p = Pager<Int>({ if (++asked == 1) never.await(); Page(listOf(1), null) }, { Page(emptyList()) })
        val last = launch { p.start() }
        yield()
        val next = launch { p.start() }
        yield()
        assertEquals("one request at a time", 1, asked)
        last.cancel(); next.join()
        assertEquals(listOf(1), p.items.toList())
        p.start()
        assertEquals("here already", 2, asked)
    }

    @Test fun leftWhileMoreWasComingTheListGoesOnOnTheWayBack() = runBlocking {
        var asked = 0
        val never = CompletableDeferred<Unit>()
        val p = Pager({ Page(listOf(1), "2") }, { if (++asked == 1) never.await(); Page(listOf(2), null) })
        p.load()
        val page = launch { p.loadMore() }
        yield(); page.cancel(); page.join()
        assertEquals("2", p.next)
        p.loadMore()
        assertEquals(listOf(1, 2), p.items.toList())
    }

    @Test fun aFailureIsSaidAndCanBeTriedAgain() = runBlocking {
        var asked = 0
        val p = Pager({ if (++asked == 1) throw IllegalStateException("no network"); Page(listOf(1), null) }, { Page(emptyList<Int>()) })
        p.load()
        assertEquals("no network", p.error)
        assertTrue(p.started)
        p.load()
        assertNull(p.error)
        assertEquals(listOf(1), p.items.toList())
    }
}
