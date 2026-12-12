package app.tubehaus.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// a dropped connection or a 502 is asked again; a 404 or a third dropped connection is not
class BackoffTest {
    @Test fun aDroppedConnectionIsAskedAgain() = runBlocking {
        var n = 0
        val r = Backoff.retry { if (++n < 3) throw okio.IOException("reset") else "ok" }
        assertEquals("ok", r); assertEquals(3, n)
    }

    @Test fun threeDroppedConnectionsGiveUp() = runBlocking {
        var n = 0
        val e = runCatching { Backoff.retry<String> { n++; throw okio.IOException("reset") } }.exceptionOrNull()
        assertTrue(e is okio.IOException); assertEquals(3, n)
    }

    @Test fun a502IsAskedOnceMore() = runBlocking {
        var n = 0
        assertEquals("ok", Backoff.retry { if (++n == 1) throw HttpError(502, "bad gateway") else "ok" })
        assertEquals(2, n)
    }

    @Test fun a404IsAnAnswer() = runBlocking {
        var n = 0
        val e = runCatching { Backoff.retry<String> { n++; throw HttpError(404, "not found") } }.exceptionOrNull()
        assertTrue(e is HttpError); assertEquals(1, n)
    }
}
