package app.tubehaus.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LanSyncTest {
    @Test
    fun bothSidesGetTheOther() {
        val lan = Lan()
        val a = ByteArray(300_000) { (it % 251).toByte() }
        val b = "the other library".encodeToByteArray()
        var got: ByteArray? = null
        val done = CountDownLatch(1)
        val port = lan.openDoor("tok", a) { got = it; done.countDown() }
        // a wrong token is turned away, and the door stays open for the right one
        assertNull(lan.knock("127.0.0.1", port, "nope", b))
        val back = lan.knock("127.0.0.1", port, "tok", b)
        assertArrayEquals(a, back)
        done.await(5, TimeUnit.SECONDS)
        assertArrayEquals(b, got)
    }
}
