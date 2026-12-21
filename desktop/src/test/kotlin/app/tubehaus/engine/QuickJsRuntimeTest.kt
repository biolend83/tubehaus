package app.tubehaus.engine

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import javax.management.ObjectName
import kotlin.random.Random

/**
 * [QuickJsRuntime] on this computer's QuickJS: bytes from Kotlin reach the page whole, every value of a byte, and
 * nothing is left behind: quickjs-kt 1.0.5 kept a copy of each ByteArray it gave to JavaScript, and each answer of an
 * async function, as much as SABR downloaded (#651). The native memory comes from the JVM's tracking
 * (build.gradle.kts turns it on for the tests).
 */
class QuickJsRuntimeTest {
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val js = QuickJsRuntime(thread, 16L shl 20, 8L shl 20)

    @After fun close() { js.close(); thread.close() }

    /** the JVM's native memory of kind "Internal" in KB (where a JNI copy of a Java array lives), or null without tracking */
    private fun internalKb(): Long? {
        val summary = runCatching {
            ManagementFactory.getPlatformMBeanServer().invoke(ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
                arrayOf<Any>(arrayOf("summary")), arrayOf(Array<String>::class.java.name)) as String
        }.getOrNull() ?: return null
        return Regex("""Internal \(reserved=\d+KB, committed=(\d+)KB""").find(summary)?.groupValues?.get(1)?.toLong()
    }

    @Test
    fun bytesReachThePageWhole() = runBlocking {
        // an odd length: most network pieces are not a whole number of ints
        val all = ByteArray(256) { it.toByte() } + Random(1).nextBytes(69_745)
        val got = ArrayList<Any?>()
        js.function("bytes") { all }
        js.asyncFunction("later") { all }
        js.function("none") { ByteArray(0) }
        js.function("text") { "plain, ä" }
        js.function("number") { 5 }
        js.function("nothing") { null }
        js.function("back") { a -> got.add(a[0]); Unit }
        js.await("""(async () => {
            const a = bytes(), b = await later(), c = none()
            if (!(a instanceof Uint8Array) || !(b instanceof Uint8Array) || !(c instanceof Uint8Array)) throw new Error("not bytes")
            back(a); back(b); back(c.length); back(text()); back(number()); back(nothing())
        })()""", "bytes.js")
        assertArrayEquals(all, got[0] as ByteArray)
        assertArrayEquals(all, got[1] as ByteArray)
        assertEquals(0, (got[2] as Number).toInt())
        assertEquals("plain, ä", got[3])
        assertEquals(5, (got[4] as Number).toInt())
        assertEquals(null, got[5])
    }

    @Test
    fun bytesOfEveryLengthKeepTheirLength() = runBlocking {
        val sizes = listOf(1, 2, 3, 4, 5, 6, 7, 9, 4097, 65_537)
        val pieces = sizes.map { Random(it).nextBytes(it) }
        val got = ArrayList<ByteArray>()
        js.function("piece") { a -> pieces[(a[0] as Number).toInt()] }
        js.asyncFunction("later") { a -> pieces[(a[0] as Number).toInt()] }
        js.function("back") { a -> got.add(a[0] as ByteArray); Unit }
        js.await("""(async () => {
            for (let i = 0; i < ${sizes.size}; i++) {
                const a = piece(i), b = await later(i)
                if (a.length !== b.length || a.byteLength !== a.buffer.byteLength || b.byteLength !== b.buffer.byteLength) throw new Error("view at " + i)
                back(a); back(b)
            }
            for (const c of await Promise.all(${sizes.indices.toList()}.map(i => later(i)))) back(c)
        })()""", "lengths.js")
        sizes.indices.forEach { i ->
            assertArrayEquals("sync, ${sizes[i]} bytes", pieces[i], got[2 * i])
            assertArrayEquals("async, ${sizes[i]} bytes", pieces[i], got[2 * i + 1])
            assertArrayEquals("together, ${sizes[i]} bytes", pieces[i], got[2 * sizes.size + i])
        }
    }

    @Test
    fun bytesForThePageLeaveNothingBehind() = runBlocking {
        val before = internalKb()
        assumeTrue("the JVM tracks no native memory here", before != null)
        // SABR's body pieces as JsSabr's __read gives them, 32 MB of them
        val piece = Random(2).nextBytes(64 shl 10)
        js.asyncFunction("__read") { piece }
        js.await("""(async () => {
            let n = 0
            for (let i = 0; i < 512; i++) n += (await __read()).length
            if (n !== 512 * 65536) throw new Error("short: " + n)
        })()""", "read.js")
        val grown = internalKb()!! - before!!
        assertTrue("native memory grew by $grown KB for 32 MB to the page", grown < 8 * 1024)
    }

    @Test
    fun answersOfAsyncFunctionsDoNotPileUp() = runBlocking {
        // 32 MB of answers in an engine of 16 MB
        val text = "x".repeat(64 shl 10)
        js.asyncFunction("__next") { text }
        js.asyncFunction("__read") { text.encodeToByteArray() }
        js.await("""(async () => {
            let n = 0
            for (let i = 0; i < 512; i++) n += (await __next()).length + (await __read()).length
            if (n !== 2 * 512 * 65536) throw new Error("short: " + n)
        })()""", "answers.js")
    }
}
