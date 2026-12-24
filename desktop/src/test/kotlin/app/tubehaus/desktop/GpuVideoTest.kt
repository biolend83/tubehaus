package app.tubehaus.desktop

import androidx.compose.ui.unit.IntSize
import app.tubehaus.data.Settings
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Format
import app.tubehaus.engine.Stream
import app.tubehaus.ui.PlayOptions
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.DoubleByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.net.httpserver.HttpServer
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuVideoTest {
    @Test fun openGlInitCoversBothLibMpvLayouts() {
        val word = Native.POINTER_SIZE.toLong()
        val lookup = Pointer(1)
        glInitParams(lookup).use {
            assertEquals(3 * word, it.size())
            assertEquals(lookup, it.getPointer(0))
            assertNull(it.getPointer(word))
            assertNull(it.getPointer(2 * word)) // libmpv 1 extra_exts
        }
    }

    // No installed mpv, internet or display required. Hold the native entry points at
    // specific transitions, including cancellation before the first frame.
    internal class Core {
        val attempts = AtomicInteger()
        val commands = LinkedBlockingQueue<String>()
        val stops = AtomicInteger()
        val event = AtomicInteger()
        private val delivered = LinkedBlockingQueue<Int>()
        private val reason = Memory(32).apply { clear() }
        private val start = Memory(8).apply { clear() }
        val entry = AtomicInteger()
        var endReason = LibMpv.END_FILE_REASON_ERROR
        var identifyEntry = true
        var startData = true
        @Volatile var idleAfterError = false
        private val yes = LibMpv.cString("yes")

        fun deliver(code: Int, id: Int = entry.get()) {
            start.setLong(0, id.toLong())
            reason.setInt(0, endReason)
            reason.setLong(8, id.toLong())
            event.set(code)
            awaitEvent(code)
        }

        fun awaitEvent(code: Int) {
            assertEquals(code, delivered.poll(5, TimeUnit.SECONDS))
        }
        val properties = ConcurrentHashMap<String, String>()
        @Volatile var trackCount: Double? = null
        val settings = ConcurrentHashMap<String, String>()
        val freed = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        var screenshot: () -> Unit = {}
        var commandResult: (String) -> Int = { 0 }
        var time: () -> Double? = { null }
        val idle = Memory(32).apply { clear() }
        var create: (Int) -> Boolean = { true }
        var update: () -> Long = { 0L }
        val mpv = Proxy.newProxyInstance(LibMpv::class.java.classLoader, arrayOf(LibMpv::class.java)) { _, method, args ->
            when (method.name) {
                "mpv_create" -> Pointer(1)
                "mpv_terminate_destroy" -> destroyed.countDown()
                "mpv_wait_event" -> {
                    idle.getInt(0).takeIf { it != 0 }?.let { delivered.add(it) }
                    Thread.sleep(5)
                    idle.setInt(0, event.getAndSet(0))
                    idle.setPointer(16, if (idle.getInt(0) == LibMpv.EVENT_START_FILE) start.takeIf { startData } else reason)
                    idle
                }
                "mpv_set_property_string" -> { settings[args[1] as String] = args[2] as String; 0 }
                "mpv_get_property_string" -> when (args[1]) {
                    "playlist/0/id" -> if (identifyEntry) LibMpv.cString(entry.get().toString()) else null
                    "idle-active" -> if (idleAfterError) yes else null
                    else -> properties[args[1]]?.let { LibMpv.cString(it) }
                }
                "mpv_get_property" -> {
                    val value = when (args[1]) {
                        "time-pos" -> time()
                        "track-list/count" -> trackCount
                        else -> null
                    }
                    if (value == null) -1 else { (args[3] as DoubleByReference).value = value; 0 }
                }
                "mpv_render_context_update" -> update()
                "mpv_render_context_free" -> freed.countDown()
                "mpv_render_context_create" -> if (!create(attempts.incrementAndGet())) -1 else {
                    (args[0] as PointerByReference).value = Pointer(2)
                    0
                }
                "mpv_command" -> {
                    val command = args[1] as Array<*>
                    if (command.first() == "screenshot-to-file") screenshot()
                    if (command.first() == "stop") stops.incrementAndGet()
                    if (command.first() == "loadfile") {
                        entry.incrementAndGet()
                        commands.add(command[1] as String)
                    }
                    commandResult(command.first() as String)
                }
                else -> 0
            }
        } as LibMpv
    }

    private fun video(id: String) = Stream(id, "Test", "Channel", "id", 30, 0, "", emptyList(), false,
        "file:///$id.mp4", emptyList(), emptyList(), emptyList(), Long.MAX_VALUE, "file")

    @Test fun failedSoftwareContextCanBeRetriedByTheNextLoad() {
        val core = Core().apply { create = { it != 1 } }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(video("first"), PlayOptions())
            runBlocking { withTimeout(5_000) { player.state.first { it.error == "Playback failed" } } }
            assertTrue(core.commands.isEmpty())
            player.load(video("second"), PlayOptions())
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS).endsWith("second.mp4"))
            assertEquals(2, core.attempts.get())
            assertNull(player.state.value.error)
        } finally {
            player.shutdown()
        }
    }

    @Test fun slowInitializationDoesNotBlockTheUiOrResurrectAnOldLoad() {
        val release = CountDownLatch(1)
        val core = Core().apply { create = { release.await(5, TimeUnit.SECONDS) } }
        val player = MpvPlayer(core.mpv)
        val returned = CountDownLatch(1)
        try {
            SwingUtilities.invokeLater {
                player.load(video("first"), PlayOptions())
                player.stop()
                player.load(video("second"), PlayOptions())
                player.load(video("third"), PlayOptions())
                returned.countDown()
            }
            assertTrue("UI blocked on renderer", returned.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS).endsWith("third.mp4"))
            SwingUtilities.invokeAndWait {}
            assertTrue(core.commands.isEmpty())
            assertEquals(1, core.attempts.get())
        } finally {
            release.countDown()
            SwingUtilities.invokeAndWait { player.stop() }
            player.shutdown()
        }
    }

    @Test fun aSoftwareWorkerThatDiesAfterStartupIsReplaced() {
        val fail = AtomicBoolean()
        val core = Core().apply { update = { check(!fail.getAndSet(false)); 0L } }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(video("first"), PlayOptions())
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS).endsWith("first.mp4"))
            fail.set(true)
            assertTrue(core.freed.await(5, TimeUnit.SECONDS))
            player.load(video("second"), PlayOptions())
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS).endsWith("second.mp4"))
            assertEquals(2, core.attempts.get())
        } finally {
            player.shutdown()
        }
    }

    private fun song() = video("music").copy(hls = null,
            video = listOf(Format(18, "file:///picture.mp4", "video/mp4", "avc1")),
            audio = listOf(Format(140, "file:///song.m4a", "audio/mp4", "mp4a")))

    // The fake core records the proxy address but does not make a network request.
    private fun remoteSong() = song().let { it.copy(audio = listOf(it.audio.single().copy(url = "http://localhost/song"))) }

    private fun openings() = (LocalProxy::class.java.getDeclaredField("openings")
        .apply { isAccessible = true }.get(null) as Map<*, *>).keys.toSet()

    @Test fun failedStopStillRetiresThePlayerOpening() {
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val before = openings()
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            assertEquals(1, (openings() - before).size)
            core.commandResult = { if (it == "stop") error("failed stop") else 0 }
            assertTrue(runCatching { player.stop() }.isFailure)
            assertEquals(before, openings())
        } finally {
            player.shutdown()
        }
    }

    @Test fun aRejectedReplacementReleasesBothAddressesAndAllowsRetry() {
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val before = openings()
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            assertEquals(1, (openings() - before).size)
            core.commandResult = { if (it == "loadfile") -1 else 0 }
            player.load(remoteSong().copy(id = "failed", lengthSec = 300), PlayOptions(startMs = 42_000, audioOnly = true))
            assertEquals(before, openings())
            assertEquals(1, core.stops.get())
            assertEquals("Playback failed", player.state.value.error)
            core.deliver(LibMpv.EVENT_START_FILE, 1) // delayed events from the previous file
            core.deliver(LibMpv.EVENT_FILE_LOADED)
            assertEquals("Playback failed", player.state.value.error)
            assertEquals(42_000L, player.state.value.positionMs)
            assertEquals(300_000L, player.state.value.durationMs)
            core.commandResult = { 0 }
            player.load(remoteSong().copy(id = "retry"), PlayOptions(audioOnly = true))
            assertEquals(1, (openings() - before).size)
            assertNull(player.state.value.error)
        } finally {
            player.shutdown()
        }
        assertEquals(before, openings())
    }

    @Test fun failedSongStopDuringVideoSwitchReleasesTheOldOpening() {
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val before = openings()
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            core.commandResult = { if (it == "stop") error("failed stop") else 0 }
            assertTrue(runCatching { player.load(video("next"), PlayOptions()) }.isFailure)
            assertEquals(before, openings())
        } finally {
            player.shutdown()
        }
    }

    @Test fun anUnrecoverableVideoRangeMustNotMarkTheLastSecondsAsWatched() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger()
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.use { it.sendResponseHeaders(410, -1) }
        }
        server.start()
        val core = Core().apply { endReason = LibMpv.END_FILE_REASON_EOF }
        val player = MpvPlayer(core.mpv, FreshStreams { song() })
        val picture = Format(136, "http://localhost:${server.address.port}/v", "video/mp4", "avc1", height = 720)
        try {
            player.load(song().copy(lengthSec = 65, video = listOf(picture)), PlayOptions(startMs = 62_000))
            val address = core.commands.poll(5, TimeUnit.SECONDS)!!
            core.deliver(LibMpv.EVENT_START_FILE)
            val conn = java.net.URI(address).toURL().openConnection().apply {
                setRequestProperty("Range", "bytes=900-")
                readTimeout = 3_000
            }
            assertTrue(runCatching { conn.getInputStream().use { it.readBytes() } }.isFailure)
            assertTrue(hits.get() > 0)
            core.deliver(LibMpv.EVENT_END_FILE)
            assertFalse("a failed video track looked like a natural end", player.state.value.ended)
            assertEquals("Playback failed", player.state.value.error)
            assertEquals(62_000L, player.state.value.positionMs)
        } finally {
            player.shutdown()
            server.stop(0)
        }
    }

    @Test fun staleProxiedStartAndEndDoNotEndALoopbackReplacement() {
        val core = Core().apply { endReason = LibMpv.END_FILE_REASON_EOF }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            val local = song().let { it.copy(audio = listOf(it.audio.single().copy(url = "http://127.0.0.1:1234/sabr"))) }
            player.load(local, PlayOptions(audioOnly = true, startMs = 29_000))
            core.deliver(LibMpv.EVENT_START_FILE, 1)
            core.deliver(LibMpv.EVENT_END_FILE, 1)
            assertFalse("old finish leaked into a different playlist entry", player.state.value.ended)
            core.deliver(LibMpv.EVENT_START_FILE, 2)
            core.deliver(LibMpv.EVENT_END_FILE, 2)
            assertTrue(player.state.value.ended)
        } finally {
            player.shutdown()
        }
    }

    @Test fun aTerminalPlaybackErrorRetiresOnlyTheFailedOpening() {
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val before = openings()
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            core.deliver(LibMpv.EVENT_START_FILE)
            assertEquals(1, (openings() - before).size)
            core.deliver(LibMpv.EVENT_END_FILE)
            assertEquals("Playback failed", player.state.value.error)
            assertEquals(before, openings())
            player.load(remoteSong().copy(id = "next"), PlayOptions(audioOnly = true))
            // The old start and error were both queued behind the replacement.
            core.deliver(LibMpv.EVENT_START_FILE, 1)
            core.deliver(LibMpv.EVENT_END_FILE, 1)
            assertNull(player.state.value.error)
            assertEquals(1, (openings() - before).size)
        } finally {
            player.shutdown()
        }
    }

    @Test fun aFailedReplayKeepsTheRequestedStartInsteadOfTheOldEnd() {
        for (start in listOf(0L, 23_000L)) for (immediate in listOf(true, false)) {
            val core = Core().apply { endReason = LibMpv.END_FILE_REASON_EOF }
            val sampled = CountDownLatch(1)
            val publish = CountDownLatch(1)
            val nextPoll = CountDownLatch(1)
            // Hold the old file's position until the same Stream has been reopened.
            if (!immediate) core.time = {
                if (sampled.count > 0) {
                    sampled.countDown()
                    publish.await(5, TimeUnit.SECONDS)
                    299.0
                } else {
                    nextPoll.countDown()
                    null
                }
            }
            val player = MpvPlayer(core.mpv)
            val before = openings()
            try {
                player.load(remoteSong().copy(lengthSec = 300), PlayOptions(startMs = 299_000, audioOnly = true))
                core.deliver(LibMpv.EVENT_START_FILE)
                if (!immediate) assertTrue(sampled.await(5, TimeUnit.SECONDS))
                core.deliver(LibMpv.EVENT_END_FILE)
                assertTrue(player.state.value.ended)
                if (immediate) core.commandResult = { if (it == "loadfile") -1 else 0 }
                if (start == 0L) player.play() else player.seekTo(start)
                if (!immediate) {
                    core.endReason = LibMpv.END_FILE_REASON_ERROR
                    core.deliver(LibMpv.EVENT_START_FILE)
                    core.deliver(LibMpv.EVENT_END_FILE)
                    publish.countDown()
                    assertTrue(nextPoll.await(5, TimeUnit.SECONDS))
                }
                assertEquals(start, player.state.value.positionMs)
                assertEquals(300_000L, player.state.value.durationMs)
                assertEquals("Playback failed", player.state.value.error)
                assertEquals(before, openings())
            } finally {
                publish.countDown()
                player.shutdown()
            }
        }
    }

    @Test fun unidentifiedFailureWaitsForIdleAndDoesNotAffectTheReplacement() {
        for (missingId in listOf(true, false)) {
            val core = Core().apply { identifyEntry = !missingId; startData = missingId }
            val player = MpvPlayer(core.mpv)
            val before = openings()
            try {
                player.load(remoteSong(), PlayOptions(audioOnly = true))
                core.deliver(LibMpv.EVENT_START_FILE)
                core.deliver(LibMpv.EVENT_END_FILE)
                assertEquals(1, (openings() - before).size)
                core.idleAfterError = true
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (openings() != before && System.nanoTime() < limit) Thread.sleep(10)
                assertEquals(before, openings())
                player.load(remoteSong().copy(id = "next"), PlayOptions(audioOnly = true))
                core.deliver(LibMpv.EVENT_END_FILE)
                assertEquals(1, (openings() - before).size)
                assertNull(player.state.value.error)
            } finally {
                player.shutdown()
            }
        }
    }

    @Test fun aLoadExceptionDoesNotLeavePartialProxyAddresses() {
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val before = openings()
        try {
            player.load(remoteSong(), PlayOptions(audioOnly = true))
            core.commandResult = { if (it == "loadfile") error("native exception") else 0 }
            assertTrue(runCatching { player.load(remoteSong().copy(id = "failed"), PlayOptions(audioOnly = true)) }.isFailure)
            assertEquals(before, openings())
            assertEquals(1, core.stops.get())
        } finally {
            player.shutdown()
        }
    }

    @Test fun delayedVideoInitializationStopsThePreviousSongAndKeepsTheResumePoint() {
        val gate = CountDownLatch(1)
        val core = Core().apply { create = { gate.await(6, TimeUnit.SECONDS) } }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(song(), PlayOptions(audioOnly = true))
            assertTrue(core.commands.poll(2, TimeUnit.SECONDS)?.endsWith("song.m4a") == true)
            player.load(video("next"), PlayOptions(startMs = 42_000L))
            assertEquals(1, core.stops.get())
            assertEquals(42_000L, player.state.value.positionMs)
            player.pause()
            player.seekTo(12_000)
            player.setHeight(360)
            player.setAudioTrack("en")
            gate.countDown()
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS)?.endsWith("next.mp4") == true)
            assertEquals("+12.0", core.settings["start"])
            assertEquals("yes", core.settings["pause"])
        } finally {
            gate.countDown()
            player.shutdown()
        }
    }

    @Test fun aBlockedScreenshotDoesNotLockTheUiOrDestroyAnInUseCore() {
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        val core = Core().apply {
            screenshot = { started.countDown(); release.await(8, TimeUnit.SECONDS) }
        }
        val player = MpvPlayer(core.mpv)
        val shot = Thread { runBlocking { player.screenshot("synthetic-shot.png") } }
        val quit = Thread { player.shutdown() }
        try {
            player.load(video("frame"), PlayOptions())
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS)?.endsWith("frame.mp4") == true)
            shot.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            SwingUtilities.invokeLater { player.stop(); stopped.countDown() }
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            quit.start()
            assertTrue(core.freed.await(5, TimeUnit.SECONDS))
            assertFalse(core.destroyed.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            shot.join(5_000)
            if (quit.state == Thread.State.NEW) quit.start()
            quit.join(5_000)
        }
        assertEquals(0L, core.destroyed.count)
    }

    @Test fun pendingResumeHasItsKnownDurationOnClose() {
        val gate = CountDownLatch(1)
        val core = Core().apply { create = { gate.await(6, TimeUnit.SECONDS) } }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(video("resume").copy(lengthSec = 300), PlayOptions(startMs = 42_000L))
            assertEquals(42_000L, player.state.value.positionMs)
            assertEquals(300_000L, player.state.value.durationMs)
            player.stop()
        } finally {
            gate.countDown()
            player.shutdown()
        }
        assertTrue(core.commands.isEmpty())
    }

    @Test fun shutdownCancelsAStalledCaptionBeforeJoiningTheEventThread() = stalledCaption(false)

    @Test fun qualityChangeCancelsAStalledCaptionBeforeTheNextStart() = stalledCaption(true)

    @Test fun changingQualityWhileEnablingCaptionsKeepsThemVisible() = stalledCaption(true, selectLater = true)

    private fun stalledCaption(changeQuality: Boolean, selectLater: Boolean = false) {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                received.countDown()
                release.await(8, TimeUnit.SECONDS)
                val bytes = "WEBVTT\n\n00:00:00.000 --> 00:00:03.000\nTest\n".toByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        val core = Core()
        val player = MpvPlayer(core.mpv)
        val caption = Caption("en", "Test", "http://127.0.0.1:${server.address.port}/?track=en", false)
        val quit = Thread { player.shutdown() }
        try {
            player.load(video("subs"), PlayOptions(captions = caption.takeUnless { selectLater }))
            assertTrue(core.commands.poll(5, TimeUnit.SECONDS)?.endsWith("subs.mp4") == true)
            core.deliver(LibMpv.EVENT_START_FILE)
            if (selectLater) {
                core.deliver(LibMpv.EVENT_FILE_LOADED)
                player.setCaptions(caption, null)
            } else core.event.set(LibMpv.EVENT_FILE_LOADED)
            assertTrue(received.await(5, TimeUnit.SECONDS))
            if (changeQuality) {
                player.setHeight(720)
                assertTrue(core.commands.poll(3, TimeUnit.SECONDS) != null)
                if (!selectLater) core.awaitEvent(LibMpv.EVENT_FILE_LOADED)
                core.deliver(LibMpv.EVENT_START_FILE)
                assertEquals(1L, release.count)
                release.countDown()
                core.deliver(LibMpv.EVENT_FILE_LOADED)
                assertEquals(caption, player.state.value.captions)
                assertEquals("yes", core.settings["sub-visibility"])
            } else {
                quit.start()
                quit.join(2_000)
                assertFalse("shutdown waited for the caption server", quit.isAlive)
            }
        } finally {
            release.countDown()
            server.stop(0)
            if (quit.state == Thread.State.NEW) quit.start()
            quit.join(5_000)
        }
    }

    @Test fun audioOnlyDoesNotDependOnVideoOutput() {
        val core = Core().apply { create = { false } }
        val player = MpvPlayer(core.mpv)
        try {
            player.load(song(), PlayOptions(audioOnly = true))
            assertTrue(core.commands.poll(2, TimeUnit.SECONDS)?.endsWith("song.m4a") == true)
            assertEquals(0, core.attempts.get())
        } finally {
            player.shutdown()
        }
    }

    @Test fun existingProfilesKeepTheSoftwareRenderer() {
        val before = Json.decodeFromString<Settings>("""{"lightPicture":true}""")
        assertFalse(before.gpuVideo)
        val optedIn = before.copy(gpuVideo = true)
        assertEquals(optedIn, Json.decodeFromString<Settings>(Json.encodeToString(optedIn)))
    }

    @Test fun requireDesktopGlWithSyncObjects() {
        assertTrue(hardwareGl("4.6.0 NVIDIA 620.85.02", "NVIDIA GeForce RTX 5090"))
        assertTrue(hardwareGl("3.2 (Core Profile) Mesa", "AMD Radeon"))
        assertFalse(hardwareGl("3.1 Mesa", "Intel"))
        assertFalse(hardwareGl("OpenGL ES 3.2", "Mesa"))
        assertFalse(hardwareGl("4.5 Mesa", "llvmpipe (LLVM)"))
        assertFalse(hardwareGl("4.6", ""))
        assertFalse(hardwareGl("", "NVIDIA"))
    }

    @Test fun sizeLimitsFollowTheRendererAndTheUsersPreference() {
        val fourK = IntSize(3840, 2160)
        assertEquals(3840 to 2160, videoTarget(fourK, gpu = true, light = false))
        assertEquals(1920 to 1080, videoTarget(fourK, gpu = false, light = false))
        for (gpu in listOf(false, true)) {
            assertEquals(1280 to 720, videoTarget(fourK, gpu, light = true))
            assertEquals(480 to 270, videoTarget(IntSize(480, 270), gpu, light = false))
            assertNull(videoTarget(IntSize.Zero, gpu, light = false))
            assertNull(videoTarget(IntSize(1, 600), gpu, light = false))
        }
        assertEquals(1215 to 2160, videoTarget(IntSize(2160, 3840), gpu = true, light = false))
        assertEquals(3840 to 1600, videoTarget(IntSize(7680, 3200), gpu = true, light = false))
    }

    @Test fun onlyNormalGpuPlaybackCanRelyOnMpvPacing() {
        assertFalse(limitVideoRate(gpu = true, speed = 1f, hz = 60))
        assertTrue(limitVideoRate(gpu = true, speed = 1f, hz = 30))
        assertTrue(limitVideoRate(gpu = true, speed = 3f, hz = 60))
        assertTrue(limitVideoRate(gpu = false, speed = 1f, hz = 60))
    }
}
