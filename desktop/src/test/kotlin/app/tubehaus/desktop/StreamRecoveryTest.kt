package app.tubehaus.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import app.tubehaus.data.Store
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Details
import app.tubehaus.engine.Format
import app.tubehaus.engine.InnerTube
import app.tubehaus.engine.Song
import app.tubehaus.engine.SponsorBlock
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Infos
import app.tubehaus.ui.LocalPlatform
import app.tubehaus.ui.Platform
import app.tubehaus.ui.advancing
import app.tubehaus.ui.playerKey
import app.tubehaus.ui.PlayOptions
import app.tubehaus.ui.PlayerBox
import app.tubehaus.ui.Streams
import app.tubehaus.ui.TvWatch
import app.tubehaus.ui.VideoPlayer
import app.tubehaus.ui.tr
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** Two independent tracks. No YouTube, GPU or installed mpv required. */
class StreamRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x -> x.use { it.sendResponseHeaders(403, -1) } }
        start()
    }
    private val direct = "http://localhost:${server.address.port}"
    private val local = "http://127.0.0.1:${server.address.port}"
    private val core = GpuVideoTest.Core()
    private val scope = CoroutineScope(Job() + Dispatchers.Main)
    private val oldMethod = YouTube.force
    private val oldCut = LocalProxy.isCut
    private val id = "testId${server.address.port.toString().padStart(5, '0')}"
    private val original = streams(direct, "VISIONOS")
    private val other = streams(local, "WEB_SABR")
    private val asks = AtomicInteger()
    private val fresh = FreshStreams { asks.incrementAndGet(); other }
    private var player = MpvPlayer(core.mpv, fresh)
    private val options = PlayOptions(startMs = 629_000, maxHeight = 2160, volume = .4f)

    private fun streams(base: String, client: String) = Stream(
        id, "Test", "QA", "channel", 635, 0, "", emptyList(), false, null,
        listOf(720, 2160).map { Format(it, "$base/video/$it", "video/webm", "vp9", height = it) },
        listOf("en", "de").map { Format(251, "$base/audio/$it", "audio/webm", "opus", audioTrack = "$it.4") },
        listOf(Caption("en", "English", "$base/sub", false)), Long.MAX_VALUE, client,
    )

    @After fun finish() {
        YouTube.force = oldMethod
        LocalProxy.isCut = oldCut
        scope.cancel()
        player.shutdown()
        server.stop(0)
    }

    private fun command(): String = checkNotNull(core.commands.poll(4, TimeUnit.SECONDS))
    private fun reject(address: String, method: String = "GET") {
        val conn = URI(address).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.readTimeout = 3_000
        conn.setRequestProperty("Range", "bytes=900-")
        try { assertTrue(runCatching { conn.inputStream.use { it.readBytes() } }.isFailure) }
        finally { conn.disconnect() }
    }

    private fun begin(o: PlayOptions = options): String {
        player.load(original, o)
        player.bindRecovery(scope) { it }
        return command().also { core.deliver(LibMpv.EVENT_START_FILE) }
    }

    @Test fun failedRangeUsesFullAlternativeOnceAndRestoresLiveChoices() {
        val address = begin(options.copy(captions = original.captions.single(), captionLang = "lt"))
        player.pause()
        player.setSpeed(1.25f)
        player.setMuted(true)
        player.setHeight(720)
        val picture = command()
        assertNotEquals(address, picture)
        player.setAudioTrack("de")
        val track = command()
        core.deliver(LibMpv.EVENT_START_FILE)
        player.pause()
        reject(track)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals("$local/video/720", command())
        assertEquals(1, asks.get())
        assertEquals("yes", core.settings["pause"])
        assertEquals("+629.0", core.settings["start"])
        assertEquals("1.25", core.settings["speed"])
        with(player.state.value) {
            assertEquals(720, height)
            assertEquals("de", audioTrack)
            assertTrue(muted)
            assertEquals(.4f, volume)
            assertEquals(other.captions.single(), captions)
            assertEquals("lt", captionsTranslated)
            assertEquals(629_000L, positionMs)
            assertFalse(ended)
            assertNull(error)
        }
    }

    @Test fun aSecondFailureWaitsForManualRetryAndIgnoresDuplicateClicks() {
        player.shutdown()
        val calls = AtomicInteger()
        val released = CompletableDeferred<Unit>()
        player = MpvPlayer(core.mpv, fresh) { _, _, manual ->
            calls.incrementAndGet()
            if (manual) { released.await(); other } else streams("$direct/retry", "IOS_PRODUCER")
        }
        reject(begin())
        core.deliver(LibMpv.EVENT_END_FILE)
        val second = command()
        core.deliver(LibMpv.EVENT_START_FILE)
        reject(second)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals(1, calls.get())
        assertNotNull(player.state.value.error)
        player.retryPlayback()
        player.retryPlayback()
        player.seekTo(202_300)
        player.pause()
        player.setHeight(720)
        released.complete(Unit)
        assertEquals("$local/video/720", command())
        assertEquals("+202.3", core.settings["start"])
        assertEquals("yes", core.settings["pause"])
        assertEquals(2, calls.get())
        assertTrue(core.commands.isEmpty())
    }

    @Test fun forcedMethodSkipsAutomaticReplacement() {
        YouTube.force = "VISIONOS"
        reject(begin())
        core.deliver(LibMpv.EVENT_END_FILE)
        assertNotNull(player.state.value.error)
        assertTrue(core.commands.isEmpty())
        assertEquals("VISIONOS", YouTube.force)
    }

    @Test fun cancelledLookupCannotResurrectStoppedOrReplacedMedia() {
        for (next in listOf(false, true)) {
            player.shutdown()
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            player = MpvPlayer(core.mpv, fresh) { _, _, _ ->
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            reject(begin())
            core.deliver(LibMpv.EVENT_END_FILE)
            runBlocking { withTimeout(3_000) { entered.await() } }
            if (next) player.load(other.copy(id = "next"), options) else player.stop()
            runBlocking { withTimeout(3_000) { cancelled.await() } }
            if (next) assertEquals("$local/video/2160", command())
            assertEquals(if (next) "next" else null, player.state.value.videoId)
            assertTrue(core.commands.isEmpty())
        }
    }

    @Test fun headProbeAndAnAbandonedRangeCannotPoisonNaturalCompletion() {
        val address = begin()
        reject(address, "HEAD")
        assertFalse(LocalProxy.refused(address))
        player.seekTo(634_000)
        core.endReason = LibMpv.END_FILE_REASON_EOF
        core.deliver(LibMpv.EVENT_END_FILE)
        assertTrue(player.state.value.ended)
        assertTrue(core.commands.isEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> kept(of: Any) = of.javaClass.getDeclaredField("done").apply { isAccessible = true }.get(null) as MutableMap<String, T>

    private suspend fun controller(
        fps: String = "",
        tvMode: Boolean = false,
        local: VideoPlayer = player,
        preferredAudio: String = "",
        test: suspend (AppState) -> Unit,
    ) = withContext(Dispatchers.Main) {
        val dir = tmp.newFolder().toOkioPath()
        val pc = object : Platform {
            override val name = "desktop"
            override val dataDir = dir
            override val cacheDir = dir
            override val touch = false
            override val tv = tvMode
            override val player = local
            override fun share(title: String, url: String) = false
            override fun openExternal(url: String) {}
            override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {}
            override fun openTextFile(done: (String?) -> Unit) {}
            override fun setFullscreen(on: Boolean) {}
        }
        val app = AppState(pc, Store(dir).also { store ->
            store.settings.update { it.copy(sponsor = false, calm = true, autoplay = false, maxHeight = 2160, fpsPref = fps, audioDefault = preferredAudio) }
        })
        val details = kept<Pair<Long, Details>>(Infos)
        val key = "${InnerTube.hl} $id"
        details[key] = System.currentTimeMillis() to Details()
        kept<Stream>(Streams)[id] = original
        try {
            app.playback.open(original.asVideo(), startSec = 629)
            withTimeout(5_000) { while (core.commands.isEmpty()) delay(10) }
            test(app)
        } finally {
            app.playback.close()
            app.gone()
            Streams.forget(id)
            details.remove(key)
        }
    }

    @Test fun controllerAndPlayerAdoptTheSameAlternativeWithoutCompletingHistory() = runBlocking {
        controller { app ->
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            core.endReason = LibMpv.END_FILE_REASON_EOF
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(4_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("$local/video/2160", command())
            assertSame(other, app.playback.stream)
            assertFalse(app.store.isWatched(id))
            assertFalse(player.state.value.ended)
            assertEquals(629_000L, player.state.value.positionMs)
            assertTrue(app.playback.queue.isEmpty())
        }
    }

    @Test fun controllerRetryKeepsPauseAndExactPositionAfterAutomaticFailure() = runBlocking {
        player.shutdown()
        val attempts = AtomicInteger()
        player = MpvPlayer(core.mpv, fresh) { _, _, manual ->
            attempts.incrementAndGet()
            if (manual) other else null
        }
        controller { app ->
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            app.player.pause()
            app.player.seekTo(629_310)
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(4_000) { app.player.state.first { app.playback.playerError(it) != null && attempts.get() == 1 } }
            app.playback.retry()
            withTimeout(4_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("$local/video/2160", command())
            assertSame(other, app.playback.stream)
            assertEquals(629_310L, player.state.value.positionMs)
            assertEquals("yes", core.settings["pause"])
            assertEquals(2, attempts.get())
        }
    }

    @Test fun retryRequiresTheCurrentLocalStream() = runBlocking {
        controller { app ->
            val error = player.state.value.copy(videoId = id, error = "Playback failed")
            assertEquals(error.error, app.playback.playerError(error))
            assertNull(app.playback.playerError(error.copy(videoId = "older")))
            app.player.target.value = object : VideoPlayer by player {}
            assertNull(app.playback.playerError(error))
            app.player.target.value = player
            app.playback.error = "No stream"
            assertNull(app.playback.playerError(error))
        }
    }

    @Test fun aPlainVideoPlayerGetsNoDesktopRetryInEitherLayout() = runBlocking {
        // Expose just the VideoPlayer API, as on Android phones and TVs.
        val plain = object : VideoPlayer by player {}
        for (tv in listOf(false, true)) controller(tvMode = tv, local = plain) { app ->
            command()
            val error = player.state.value.copy(videoId = id, error = "Playback failed")
            assertNotNull(app.playback.stream)
            assertNull(app.playback.playerError(error))
        }
    }

    @Test fun separateMusicHistoryIgnoresConfirmedProgressEvenOnClose() = runBlocking {
        controller { app ->
            command()
            app.playback.close()
            app.store.settings.update { it.copy(musicApart = true) }
            app.playback.playSongs(listOf(Song(id, "Test", "QA")))
            withTimeout(4_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            core.time = { 42.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { app.player.state.first { it.playing && it.positionMs == 42_000L } }
            assertEquals(42_000L, player.historyPosition(id))
            assertNull(app.store.position(id))
            app.playback.close()
            assertNull(app.store.position(id))
        }
    }

    /** Advance the Compose delays on the same thread as the scene, as in ToastTimeoutTest. */
    @OptIn(InternalCoroutinesApi::class)
    private class SceneClock : CoroutineDispatcher(), Delay {
        private var now = 0L
        private val due = ArrayList<Pair<Long, CancellableContinuation<Unit>>>()
        override fun isDispatchNeeded(context: CoroutineContext) = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            due += now + timeMillis to continuation
        }
        fun advance(ms: Long) {
            now += ms
            due.removeAll { !it.second.isActive }
            val ready = due.filter { it.first <= now }.sortedBy { it.first }
            due.removeAll(ready.toSet())
            ready.forEach { (_, c) -> if (c.isActive) c.resume(Unit) }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Test fun tvEnterRetriesAndTheNextEnterResumesPausedPlayback() = runBlocking {
        player.shutdown()
        player = MpvPlayer(core.mpv, fresh) { _, _, manual -> if (manual) other else null }
        controller(tvMode = true) { app ->
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            app.player.pause()
            val clock = SceneClock()
            val scene = ImageComposeScene(1280, 720, Density(1f), clock) {
                CompositionLocalProvider(LocalPlatform provides app.platform) { TvWatch(app) }
            }
            // As in SkipSilenceTest, read the scene's semantics. Wait for actual focus before sending a key.
            fun Any.field(name: String): Any = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
            suspend fun awaitFocus(retry: Boolean) {
                val root = scene.field("scene").field("mainOwner")
                val owner = root.javaClass.getMethod("getSemanticsOwner").invoke(root) as SemanticsOwner
                withTimeout(4_000) {
                    while (true) {
                        Snapshot.sendApplyNotifications()
                        scene.render()
                        clock.advance(16)
                        val focused = owner.getAllSemanticsNodes(mergingEnabled = true)
                            .firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
                        val label = focused?.config?.getOrNull(SemanticsProperties.Text)
                        if (focused != null && label.orEmpty().any { it.text == tr("Try again") } == retry) break
                        delay(1)
                    }
                }
            }
            fun enter() {
                for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(Key.Enter, type))
            }
            try {
                scene.render()
                awaitFocus(retry = false)
                core.deliver(LibMpv.EVENT_END_FILE)
                withTimeout(4_000) { app.player.state.first { app.playback.playerError(it) != null } }
                awaitFocus(retry = true)
                enter()
                withTimeout(4_000) { while (core.commands.isEmpty()) delay(10) }
                assertEquals("$local/video/2160", command())
                assertEquals("yes", core.settings["pause"])
                awaitFocus(retry = false)
                enter()
                assertEquals("Enter should return to playback after Try again disappears", "no", core.settings["pause"])
            } finally { scene.close() }
        }
    }

    @Test fun closeDoesNotCommitAnUnplayedPositionDuringOrAfterLookup() = runBlocking {
        for (loaded in listOf(false, true)) {
            player.shutdown()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            player = MpvPlayer(core.mpv, fresh) { _, _, _ ->
                entered.complete(Unit)
                release.await()
                other
            }
            controller { app ->
                app.store.savePosition(original.asVideo(), 88, 635)
                val old = command()
                core.deliver(LibMpv.EVENT_START_FILE)
                withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
                withTimeout(3_000) { entered.await() }
                if (loaded) {
                    release.complete(Unit)
                    withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
                    command()
                }
                app.playback.close()
                release.complete(Unit)
                assertEquals(0, app.store.stats.value.days.values.sumOf { it.n })
                assertFalse(app.store.isWatched(id))
                assertEquals(88L, app.store.position(id))
            }
        }
    }

    @Test fun unknownLengthRestoresThePrivateStart() {
        player.load(original.copy(lengthSec = 0), options)
        player.bindRecovery(scope) { it }
        val picture = command()
        core.deliver(LibMpv.EVENT_START_FILE)
        reject(picture)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals("$local/video/2160", command())
        assertEquals("+629.0", core.settings["start"])
    }

    @Test fun aThrowingStopDoesNotKillTheRecoveryPath() {
        val picture = begin()
        core.commandResult = { if (it == "stop") throw IllegalStateException("stop") else 0 }
        reject(picture)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals("$local/video/2160", command())
        core.commandResult = { 0 }
        core.deliver(LibMpv.EVENT_START_FILE)
        core.deliver(LibMpv.EVENT_FILE_LOADED)
        assertNull(player.state.value.error)
    }

    @Test fun equalManualAnswerDoesNotBreakFurtherRetries() = runBlocking {
        player.shutdown()
        val calls = AtomicInteger()
        player = MpvPlayer(core.mpv, fresh) { old, _, manual ->
            check(manual)
            if (calls.incrementAndGet() == 1) old.copy() else other
        }
        controller { app ->
            repeat(2) {
                command()
                core.deliver(LibMpv.EVENT_START_FILE)
                core.deliver(LibMpv.EVENT_END_FILE)
                withTimeout(3_000) { app.player.state.first { app.playback.playerError(it) != null } }
                app.playback.retry()
                withTimeout(3_000) { while (core.commands.isEmpty() && player.state.value.error == null) delay(10) }
                assertNull(player.state.value.error)
            }
            assertEquals("$local/video/2160", command())
            assertSame(other, Streams.get(app.streamScope, id))
            assertSame(other, app.playback.stream)
        }
    }

    @Test fun replacementMustHaveAUsableRouteAndBothRequiredTracks() {
        assertFalse(other.copy(live = true, hls = null).canReplace(original, false))
        assertFalse(other.copy(hls = "$local/video", audio = emptyList()).canReplace(original, false))
        assertFalse(other.copy(id = "wrong").canReplace(original, true))
        assertFalse(other.copy(video = emptyList()).canReplace(original, false))
        assertTrue(other.canReplace(original, false))
    }

    @Test fun nativeFailureReleasesTheScreenInhibitor() {
        core.time = { 12.0 }
        fun keptAwake() = synchronized(StayAwake) {
            val owners = StayAwake::class.java.getDeclaredField("playing").apply { isAccessible = true }
            (owners.get(null) as Set<*>).contains(player)
        }
        begin()
        runBlocking { withTimeout(3_000) { while (!keptAwake()) delay(10) } }
        core.deliver(LibMpv.EVENT_END_FILE)
        runBlocking { withTimeout(3_000) { while (keptAwake()) delay(10) } }
        assertFalse(player.state.value.playing)
    }

    @Test fun lateStartAndEofWithoutEntryIdsWaitForTheReplacement() {
        core.identifyEntry = false
        core.endReason = LibMpv.END_FILE_REASON_EOF
        player.load(original, options)
        command()
        player.load(other, options.copy(startMs = 634_000))
        command()
        core.deliver(LibMpv.EVENT_START_FILE, 1)
        core.deliver(LibMpv.EVENT_END_FILE, 1)
        assertFalse("a queued EOF may belong to the previous video", player.state.value.ended)
        core.deliver(LibMpv.EVENT_START_FILE, 2)
        core.deliver(LibMpv.EVENT_FILE_LOADED)
        core.idleAfterError = true
        Thread.sleep(500)
        assertFalse(player.state.value.ended)
        core.deliver(LibMpv.EVENT_END_FILE, 2)
        runBlocking { withTimeout(3_000) { player.state.first { it.ended } } }
        assertTrue(player.state.value.ended)
    }

    @Test fun repeatedEarlyEndsAreAnErrorInsteadOfCompletion() {
        core.endReason = LibMpv.END_FILE_REASON_EOF
        player.load(original, options.copy(startMs = 42_000))
        repeat(4) {
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_END_FILE)
        }
        assertFalse(player.state.value.ended)
        assertNotNull(player.state.value.error)
    }

    @Test fun seekingSamplesMustNotOverwriteAPreviousResumePoint() = runBlocking {
        controller { app ->
            app.store.savePosition(original.asVideo(), 88, 635)
            command()
            val sampled = java.util.concurrent.CountDownLatch(2)
            core.time = { sampled.countDown(); 629.0 }
            core.properties["seeking"] = "yes"
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { assertTrue(sampled.await(3, TimeUnit.SECONDS)) }
            delay(150)
            assertFalse(app.store.isWatched(id))
            assertEquals(88L, app.store.position(id))
            app.playback.close()
            assertEquals(88L, app.store.position(id))
        }
    }

    @Test fun refusalSurvivesARefreshThatFailsBeforeAnyBytesArrive() {
        player.shutdown()
        val calls = AtomicInteger()
        player = MpvPlayer(core.mpv, FreshStreams { throw java.io.IOException("no response") }) { _, _, _ ->
            calls.incrementAndGet()
            other
        }
        core.endReason = LibMpv.END_FILE_REASON_EOF
        reject(begin(options.copy(startMs = 634_000)))
        core.deliver(LibMpv.EVENT_END_FILE)
        assertFalse(player.state.value.ended)
        assertEquals("$local/video/2160", command())
        assertEquals(1, calls.get())
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Test fun theWatchPageOffersRetryForTheSongsSeparateVideo() = runBlocking {
        player.shutdown()
        val mv = original.copy(id = "mv$id")
        player = MpvPlayer(core.mpv, fresh) { _, _, manual -> if (manual) other.copy(id = mv.id) else null }
        controller { app ->
            command()
            val pb = app.playback
            pb.close()
            pb.playSongs(listOf(Song(id, "Test", "QA")))
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            kept<Stream>(Streams)[mv.id] = mv
            pb.musicVideoOf = { mv.id }
            val scene = ImageComposeScene(1280, 720)
            try {
                pb.showVideo()
                withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
                command()
                core.deliver(LibMpv.EVENT_START_FILE)
                core.deliver(LibMpv.EVENT_END_FILE)
                withTimeout(3_000) { app.player.state.first { pb.playerError(it) != null } }
                assertEquals(mv.id, player.state.value.videoId)
                assertEquals(id, pb.video?.id)
                scene.setContent { CompositionLocalProvider(LocalPlatform provides app.platform) { PlayerBox(app, controls = false) } }
                repeat(4) { scene.render() }
                // Centre of the retry button in the 1280 × 720 scene.
                val button = Offset(640f, 377f)
                scene.sendPointerEvent(PointerEventType.Press, button, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
                scene.sendPointerEvent(PointerEventType.Release, button, button = PointerButton.Primary)
                scene.render()
                withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
                assertEquals("$local/video/2160", command())
                assertEquals(id, pb.stream?.id)
            } finally { scene.close(); Streams.forget(mv.id) }
        }
    }

    @Test fun aTrackChangeRetiresTheOldRetryBeforeTheNextNativeStart() = runBlocking {
        player.shutdown()
        val queries = AtomicInteger()
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> queries.incrementAndGet(); null }
        controller { app ->
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_END_FILE)
            withTimeout(3_000) { app.player.state.first { app.playback.playerError(it) != null } }
            player.setHeight(720)
            command()
            assertNull(player.state.value.error)
            player.retryPlayback()
            core.time = { 12.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_FILE_LOADED)
            withTimeout(3_000) { app.player.state.first { it.positionMs == 12_000L } }
            assertEquals(0, queries.get())
            withTimeout(3_000) { while (app.store.stats.value.days.values.sumOf { it.n } != 1) delay(10) }
        }
    }

    @Test fun stalledRecoveryCannotUndoAnExplicitUnwatchedMark() = runBlocking {
        player.shutdown()
        val waiting = CompletableDeferred<Unit>()
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> waiting.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        controller { app ->
            val old = command()
            core.properties["pause"] = "yes"
            player.pause()
            core.time = { 622.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { app.player.state.first { it.positionMs == 622_000L } }
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { waiting.await() }
            player.seekTo(100_000)
            withTimeout(3_000) { app.player.state.first { it.positionMs == 100_000L } }
            app.store.applyWatchedLocal(original.asVideo(), false)
            app.playback.onWatchedChanged(id, false)
            player.play()
            withTimeout(3_000) { app.player.state.first { it.playing && it.buffering } }
            delay(100)
            assertFalse(app.store.isWatched(id))
            app.playback.close()
            assertFalse(app.store.isWatched(id))
        }
    }

    @Test fun directReplacementMissingTheAudioTrackCannotComplete() {
        player.shutdown()
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> other.copy(client = "IOS_PRODUCER") }
        val url = begin(options.copy(startMs = 634_000))
        reject(url)
        core.deliver(LibMpv.EVENT_END_FILE)
        command()
        core.deliver(LibMpv.EVENT_START_FILE)
        core.deliver(LibMpv.EVENT_FILE_LOADED)
        core.properties["vo-configured"] = "yes"
        core.trackCount = 1.0
        core.properties["track-list/0/type"] = "video"
        core.deliver(LibMpv.EVENT_PLAYBACK_RESTART)
        core.endReason = LibMpv.END_FILE_REASON_EOF
        core.deliver(LibMpv.EVENT_END_FILE)
        assertFalse(player.state.value.ended)
        assertNotNull(player.state.value.error)
    }

    @Test fun missingCompanionOnVeryShortReplacementIsNotCompletion() {
        for (missing in listOf(true, false)) {
            player.load(other, options.copy(startMs = 634_000))
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_FILE_LOADED)
            core.properties["vo-configured"] = "yes"
            core.trackCount = if (missing) 1.0 else 2.0
            core.properties["track-list/0/type"] = "video"
            if (!missing) core.properties["track-list/1/type"] = "audio"
            core.deliver(LibMpv.EVENT_PLAYBACK_RESTART)
            core.endReason = LibMpv.END_FILE_REASON_EOF
            core.deliver(LibMpv.EVENT_END_FILE)
            assertEquals(!missing, player.state.value.ended)
            assertEquals(missing, player.state.value.error != null)
        }
    }

    @Test fun automaticHandoffDoesNotTakeAnotherWindowsSabrReader() {
        val otherCore = GpuVideoTest.Core()
        val watching = MpvPlayer(otherCore.mpv)
        try {
            watching.load(other, options)
            assertNotNull(otherCore.commands.poll(4, TimeUnit.SECONDS))
            reject(begin())
            core.deliver(LibMpv.EVENT_END_FILE)
            runBlocking { withTimeout(3_000) { player.state.first { it.error != null } } }
            assertTrue(core.commands.isEmpty())
            assertFalse(watching.state.value.ended)
            assertNull(watching.state.value.error)
        } finally { watching.shutdown() }
    }

    @Test fun failedAlternativeCannotEraseTheRequestedPinOrSubtitle() {
        player.shutdown()
        val limited = other.copy(video = other.video.filter { it.height == 720 }, captions = emptyList())
        player = MpvPlayer(core.mpv, fresh) { _, _, manual -> if (manual) other else limited }
        begin(options.copy(captions = original.captions.single(), captionLang = "lt"))
        player.setHeight(2160)
        val current = command()
        core.deliver(LibMpv.EVENT_START_FILE)
        reject(current)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals("$local/video/720", command())
        core.deliver(LibMpv.EVENT_START_FILE)
        core.deliver(LibMpv.EVENT_END_FILE)
        player.retryPlayback()
        assertEquals("$local/video/2160", command())
        assertEquals(2160, player.state.value.height)
        assertEquals(other.captions.single(), player.state.value.captions)
        assertEquals("lt", player.state.value.captionsTranslated)
    }

    @Test fun pollStartedBeforeMatchingStartCannotPublishThePreviousPosition() {
        val sampled = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val next = java.util.concurrent.CountDownLatch(1)
        core.time = {
            if (sampled.count > 0) {
                sampled.countDown()
                check(finish.await(4, TimeUnit.SECONDS))
                634.0
            } else {
                next.countDown()
                null
            }
        }
        try {
            player.load(original, options.copy(startMs = 88_000))
            command()
            assertTrue(sampled.await(3, TimeUnit.SECONDS))
            core.deliver(LibMpv.EVENT_START_FILE)
            finish.countDown()
            assertTrue(next.await(3, TimeUnit.SECONDS))
            assertEquals(88_000L, player.state.value.positionMs)
            assertNull(player.historyPosition(id))
        } finally { finish.countDown() }
    }

    @Test fun childCancellationLeavesSharedLookupRunningButCannotResumeTheChild() = runBlocking {
        player.shutdown()
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val child = CoroutineScope(Job() + Dispatchers.Main)
        player = MpvPlayer(core.mpv, fresh) { _, _, _ ->
            val lookup = async {
                entered.complete(Unit)
                proceed.await()
                done.complete(Unit)
                other
            }
            lookup.await()
        }
        try {
            player.load(original, options)
            player.bindRecovery(child, scope) { it }
            val addr = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            reject(addr)
            core.deliver(LibMpv.EVENT_END_FILE)
            withTimeout(3_000) { entered.await() }
            child.cancel()
            player.stop()
            proceed.complete(Unit)
            withTimeout(3_000) { done.await() }
            assertNull(player.state.value.videoId)
            assertTrue(core.commands.isEmpty())
        } finally { child.cancel() }
    }

    @Test fun failedRendererDoesNotReserveAnotherPlayersAlternative() {
        val bad = GpuVideoTest.Core().apply { create = { false } }
        val unused = MpvPlayer(bad.mpv)
        try {
            unused.load(other, options)
            runBlocking { withTimeout(3_000) { unused.state.first { it.error != null } } }
            reject(begin())
            core.deliver(LibMpv.EVENT_END_FILE)
            assertEquals("$local/video/2160", command())
        } finally { unused.shutdown() }
    }

    @Test fun lateLoopbackFailureAfterBothTracksStartedCannotCompleteTheVideo() {
        val sabr = app.tubehaus.engine.Sabr
        val before = Triple(sabr.host, sabr.dir, sabr.okAt)
        val runs = java.util.concurrent.LinkedBlockingQueue<Int>()
        val videoId = "late-${server.address.port}"
        sabr.dir = tmp.newFolder()
        sabr.host = object : app.tubehaus.engine.SabrHost {
            override suspend fun prepare(id: String, hl: String, gl: String) =
                """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"contentLength":"32","mimeType":"video/webm"}]}}"""
            override suspend fun caption(id: String, url: String): String? = null
            override fun start(run: Int, id: String, index: Int, startMs: Long) { runs.add(run) }
            override fun allow(run: Int, upTo: Long) {}
            override fun stop(run: Int) {}
        }
        try {
            runBlocking { sabr.prepare(videoId) }
            val picture = other.video.last().copy(url = sabr.url(videoId, 0))
            player.load(other.copy(id = videoId, video = listOf(picture)), options.copy(startMs = 632_000))
            val url = command()
            core.properties["vo-configured"] = "yes"
            core.properties["current-tracks/audio/id"] = "1"
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_FILE_LOADED)
            core.deliver(LibMpv.EVENT_PLAYBACK_RESTART)
            val read = java.util.concurrent.CompletableFuture.supplyAsync {
                val connection = URI(url).toURL().openConnection() as HttpURLConnection
                connection.readTimeout = 5_000
                try { connection.inputStream.use { it.readBytes().size } } finally { connection.disconnect() }
            }
            val run = checkNotNull(runs.poll(3, TimeUnit.SECONDS))
            sabr.piece(run, 0, false, 0, ByteArray(8))
            sabr.end(run, false, "interrupted")
            repeat(5) { sabr.end(checkNotNull(runs.poll(3, TimeUnit.SECONDS)), false, "interrupted") }
            assertEquals(8, read.get(4, TimeUnit.SECONDS))
            core.endReason = LibMpv.END_FILE_REASON_EOF
            core.deliver(LibMpv.EVENT_END_FILE)
            assertFalse(player.state.value.ended)
            assertNotNull(player.state.value.error)
        } finally {
            sabr.host = before.first
            sabr.dir = before.second
            sabr.okAt = before.third
        }
    }

    @Test fun previewCannotStealTheRecoveredWindowsReader() {
        val previewCore = GpuVideoTest.Core()
        val preview = MpvPlayer(previewCore.mpv).apply { hoverPreview = true }
        try {
            reject(begin())
            core.deliver(LibMpv.EVENT_END_FILE)
            assertEquals("$local/video/2160", command())
            preview.load(other, PlayOptions(volume = 0f, loop = true))
            assertNull(preview.state.value.videoId)
            assertTrue(previewCore.commands.isEmpty())
            player.stop()
            preview.load(other, PlayOptions(volume = 0f, loop = true))
            assertNotNull(previewCore.commands.poll(4, TimeUnit.SECONDS))
        } finally { preview.shutdown() }
    }

    @Test fun recoveryUsesANewlyAvailablePreferredDub() = recoveryAudio("es", null, "es-419")

    @Test fun recoveryKeepsAChosenDubAcrossRegionalCodes() = recoveryAudio("en", "de", "de-DE")

    @Test fun recoveryKeepsAnExplicitOverrideOfTheDefault() = recoveryAudio("es", "de", "de-DE")

    private fun recoveryAudio(preferred: String, chosen: String?, expected: String) = runBlocking {
        player.shutdown()
        val dub = other.audio.last()
        val next = other.copy(audio = listOf(other.audio.first(), dub.copy(audioTrack = "es-419.4"), dub.copy(audioTrack = "de-DE.4")))
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> next }
        controller(preferredAudio = preferred) { app ->
            var old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { app.player.state.first { it.audioTracks.size == 2 } }
            if (chosen != null) {
                player.setAudioTrack(chosen)
                old = command()
                core.deliver(LibMpv.EVENT_START_FILE)
            }
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            assertEquals(expected, player.state.value.audioTrack)
        }
    }

    @Test fun controllerRetainsPinWhenLimitedFallbackFailsAndRetryHasDifferentFrameRates() = runBlocking {
        player.shutdown()
        val limited = other.copy(video = other.video.filter { it.height == 720 })
        val both = other.copy(video = other.video.map { it.copy(fps = if (it.height == 720) 60 else 30) })
        player = MpvPlayer(core.mpv, fresh) { _, _, manual -> if (manual) both else limited }
        assertEquals(listOf(720), app.tubehaus.engine.FrameRate.filter(both.video, 2160, "fps").map { it.height })
        controller(fps = "fps") { app ->
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            player.setHeight(2160)
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("$local/video/720", command())
            core.deliver(LibMpv.EVENT_START_FILE)
            core.deliver(LibMpv.EVENT_END_FILE)
            withTimeout(3_000) { app.player.state.first { app.playback.playerError(it) != null } }
            app.playback.retry()
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("$local/video/2160", command())
            player.setHeight(0)
            assertEquals("Auto uses the frame-rate preference again", "$local/video/720", command())
        }
    }

    @Test fun spaceDuringLookupPausesTheIncomingVideo() = runBlocking {
        player.shutdown()
        val release = CompletableDeferred<Unit>()
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> release.await(); other }
        controller { app ->
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { app.player.state.first { it.buffering && it.playing } }
            assertTrue(playerKey(app, Key.Spacebar))
            release.complete(Unit)
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("yes", core.settings["pause"])
        }
    }

    @Test fun aClosedReaderCannotSupersedeTheCurrentOne() = competingReaders(closed = true)

    @Test fun aRecoveryCannotSupersedeAnActiveDownload() = competingReaders(download = true)

    @Test fun playbackTakesPriorityOverAnActiveHoverRequest() = competingReaders(preview = true)

    @Test fun aSecondForegroundReaderDoesNotDisplaceTheFirst() = competingReaders()

    @Test fun stoppingTheWaitingPlayerReleasesItsFetchForReplay() = competingReaders(stopFirst = true)

    @Test fun downloadDisplacingAPlayerIsNotMistakenForNormalCompletion() = competingReaders(laterDownload = true)

    @Test fun cachedReadsKeepAnotherReaderButRetireTheSameReadersOldGet() = competingReaders(cached = true)

    @Test fun closingAfterABoundedGetReleasesTheUnfinishedFetch() = competingReaders(bounded = true)

    private fun competingReaders(bounded: Boolean = false, download: Boolean = false, closed: Boolean = false, preview: Boolean = false,
                                 stopFirst: Boolean = false, laterDownload: Boolean = false, cached: Boolean = false) {
        val sabr = app.tubehaus.engine.Sabr
        val before = Triple(sabr.host, sabr.dir, sabr.okAt)
        val runs = java.util.concurrent.LinkedBlockingQueue<Int>()
        val videoId = "shared-${server.address.port}"
        sabr.dir = tmp.newFolder()
        sabr.host = object : app.tubehaus.engine.SabrHost {
            override suspend fun prepare(id: String, hl: String, gl: String) =
                """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"contentLength":"32","mimeType":"video/webm"}]}}"""
            override suspend fun caption(id: String, url: String): String? = null
            override fun start(run: Int, id: String, index: Int, startMs: Long) { runs.add(run) }
            override fun allow(run: Int, upTo: Long) {}
            override fun stop(run: Int) {}
        }
        val url = sabr.url(videoId, 0)
        val active = sabr.observe(url)!!
        val late = sabr.observe(url)!!
        try {
            runBlocking { sabr.prepare(videoId) }
            active.preview = preview
            if (closed) late.close()
            val read = java.util.concurrent.CompletableFuture.supplyAsync {
                val connection = URI(if (download) url else active.url).toURL().openConnection() as HttpURLConnection
                if (bounded) connection.setRequestProperty("Range", "bytes=0-7")
                connection.readTimeout = 5_000
                try { connection.inputStream.use { it.readBytes().size } } finally { connection.disconnect() }
            }
            val run = checkNotNull(runs.poll(3, TimeUnit.SECONDS))
            if (cached || bounded) {
                sabr.piece(run, 0, false, 0, ByteArray(8))
                fun prefix(address: String) {
                    val connection = URI(address).toURL().openConnection() as HttpURLConnection
                    connection.setRequestProperty("Range", "bytes=0-7")
                    connection.readTimeout = 2_000
                    try { assertEquals(8, connection.inputStream.use { it.readBytes().size }) }
                    finally { connection.disconnect() }
                }
                if (!bounded) {
                    prefix(url)
                    assertFalse(active.failed)
                    assertFalse(read.isDone)
                    prefix(active.url)
                }
                assertEquals(8, read.get(2, TimeUnit.SECONDS))
                assertFalse(active.failed)
                active.close()
                val resumed = java.util.concurrent.CompletableFuture.supplyAsync {
                    val connection = URI(late.url).toURL().openConnection() as HttpURLConnection
                    connection.setRequestProperty("Range", "bytes=8-")
                    connection.readTimeout = 4_000
                    try { connection.inputStream.use { it.readBytes().size } } finally { connection.disconnect() }
                }
                val replay = checkNotNull(runs.poll(2, TimeUnit.SECONDS))
                assertNotEquals(run, replay)
                sabr.piece(replay, 8, false, 0, ByteArray(24))
                assertEquals(24, resumed.get(2, TimeUnit.SECONDS))
                return
            }
            if (stopFirst) {
                active.close()
                assertTrue(runCatching { read.get(2, TimeUnit.SECONDS) }.exceptionOrNull() is java.util.concurrent.ExecutionException)
            }
            val competitor = java.util.concurrent.CompletableFuture.supplyAsync {
                val connection = URI(if (laterDownload) url else late.url).toURL().openConnection() as HttpURLConnection
                connection.readTimeout = 3_000
                try { connection.responseCode } finally { connection.disconnect() }
            }
            if (stopFirst) {
                val restarted = checkNotNull(runs.poll(2, TimeUnit.SECONDS))
                assertNotEquals(run, restarted)
                sabr.piece(restarted, 0, false, 0, ByteArray(32))
                assertEquals(200, competitor.get(2, TimeUnit.SECONDS))
                return
            }
            if (preview || laterDownload) {
                runBlocking { withTimeout(2_000) { while (!active.failed) delay(10) } }
                sabr.piece(run, 0, false, 0, ByteArray(32))
                assertEquals(200, competitor.get(2, TimeUnit.SECONDS))
                assertFalse(late.failed)
                return
            }
            val code = try { competitor.get(2, TimeUnit.SECONDS) } finally { sabr.piece(run, 0, false, 0, ByteArray(32)) }
            assertEquals(if (closed) 410 else 409, code)
            assertEquals(32, read.get(3, TimeUnit.SECONDS))
            assertFalse(active.failed)
            if (!closed) assertTrue(late.failed)
        } finally {
            active.close()
            late.close()
            sabr.host = before.first
            sabr.dir = before.second
            sabr.okAt = before.third
        }
    }

    @Test fun anExistingPreviewCannotBlockTheMainWindowsRecovery() {
        val previewCore = GpuVideoTest.Core()
        val preview = MpvPlayer(previewCore.mpv).apply { hoverPreview = true }
        try {
            preview.load(other, PlayOptions(volume = 0f, loop = true))
            assertNotNull(previewCore.commands.poll(4, TimeUnit.SECONDS))
            reject(begin())
            core.deliver(LibMpv.EVENT_END_FILE)
            assertEquals("$local/video/2160", command())
            assertFalse(player.state.value.ended)
        } finally { preview.shutdown() }
    }

    @Test fun classifiedCutUsesOneLookupAndKeepsTheControllersChoices() = runBlocking {
        player.shutdown()
        val cutLookups = AtomicInteger()
        val fallbackLookups = AtomicInteger()
        val answer = CompletableDeferred<Stream>()
        player = MpvPlayer(core.mpv, fresh, askCut = { cutLookups.incrementAndGet(); answer.await() }) { _, _, _ ->
            fallbackLookups.incrementAndGet()
            null
        }
        LocalProxy.isCut = { url, offset -> url.startsWith(direct) && offset > 0 }
        controller { app ->
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            core.endReason = LibMpv.END_FILE_REASON_EOF
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { while (cutLookups.get() == 0) delay(10) }
            app.player.pause()
            app.player.seekTo(628_200L)
            app.player.setHeight(720)
            answer.complete(other)
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            assertEquals("$local/video/720", command())
            assertEquals("+628.2", core.settings["start"])
            assertEquals("yes", core.settings["pause"])
            assertSame(other, app.playback.stream)
            assertFalse(app.store.isWatched(id))
            assertEquals(1, cutLookups.get())
            assertEquals(0, fallbackLookups.get())
            assertEquals(0, asks.get())
        }
    }

    @Test fun aPickedMethodRetainsTheCutOffExplanation() {
        LocalProxy.isCut = { url, offset -> url.startsWith(direct) && offset > 0 }
        YouTube.force = "VISIONOS"
        reject(begin())
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals(CUT_OFF, player.state.value.error)
        assertFalse(player.state.value.ended)
        assertTrue(core.commands.isEmpty())
        assertEquals(1, asks.get())
    }

    @Test fun aPollWhileSeekingDoesNotReplaceTheRecoveryTarget() {
        val old = begin()
        val sampled = java.util.concurrent.CountDownLatch(2)
        core.properties["seeking"] = "yes"
        core.time = { sampled.countDown(); 12.0 }
        player.seekTo(600_000)
        assertTrue(sampled.await(4, TimeUnit.SECONDS))
        reject(old)
        core.deliver(LibMpv.EVENT_END_FILE)
        assertEquals("$local/video/2160", command())
        assertEquals("+600.0", core.settings["start"])
    }

    @Test fun aPairedVideoUsesThePrivateStartBeforeTheFirstSample() = runBlocking {
        controller { app ->
            command()
            val pb = app.playback
            pb.close()
            val mv = other.copy(id = "mv$id")
            kept<Stream>(Streams)[id] = original.copy(lengthSec = 0)
            kept<Stream>(Streams)[mv.id] = mv
            try {
                pb.playSongs(listOf(Song(id, "Test", "QA")), startSec = 42)
                withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
                command()
                withTimeout(3_000) { app.player.state.first { it.videoId == id && it.durationMs == 0L } }
                pb.musicVideoOf = { mv.id }
                pb.showVideo()
                withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
                command()
                assertEquals("+42.0", core.settings["start"])
            } finally { Streams.forget(mv.id) }
        }
    }

    @Test fun pausingBeforeTheFirstSampleKeepsTheSongsPrivateStart() = waitingSong(null)
    @Test fun aSeekBeforeTheFirstSongSampleIsSavedOnPause() = waitingSong(90L)

    private fun waitingSong(seek: Long?) = runBlocking {
        controller { app ->
            command()
            val pb = app.playback
            pb.close()
            if (seek != null) withTimeout(3_000) { app.player.state.first { it.videoId == null } }
            kept<Stream>(Streams)[id] = original.copy(lengthSec = 0)
            pb.playSongs(listOf(Song(id, "Test", "QA")), startSec = 42)
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            assertEquals(42L, app.store.music.value.queue?.pos)
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { app.player.state.first { it.playing && it.buffering } }
            if (seek != null) player.seekTo(seek * 1000)
            core.properties["pause"] = "yes"
            player.pause()
            withTimeout(3_000) { app.player.state.first { !it.playing && !it.buffering } }
            withTimeout(3_000) { while (app.store.music.value.queue?.pos != (seek ?: 42L)) delay(10) }
            pb.close(keep = true)
            assertEquals(seek ?: 42L, app.store.music.value.queue?.pos)
        }
    }

    private fun setSegment(app: AppState, segment: SponsorBlock.Segment) {
        val pb = app.playback
        pb.javaClass.getDeclaredMethod("setSegments", List::class.java).apply { isAccessible = true }.invoke(pb, listOf(segment))
    }

    @Test fun pausedJumpCannotUseAnOldSkipOrTriggerAnAutomaticOne() = pausedSeek(90_100L)

    @Test fun playingIntoASegmentAfterAPausedSeekStillSkipsIt() = pausedSeek(87_900L)

    private fun pausedSeek(to: Long) = runBlocking {
        controller { app ->
            command()
            val pb = app.playback
            app.store.settings.update { it.copy(sponsor = true, sponsorCats = listOf("intro")) }
            val manual = SponsorBlock.Segment("manual", "sponsor", 10_000, 20_000)
            val jumped = SponsorBlock.Segment("jumped", "intro", 88_000, 100_000)
            setSegment(app, manual)
            core.time = { 12.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { while (pb.skippable != manual) delay(10) }
            player.pause()
            core.properties["pause"] = "yes"
            withTimeout(3_000) { app.player.state.first { !it.playing } }
            setSegment(app, jumped)
            core.time = { to / 1000.0 }
            player.seekTo(to)
            withTimeout(3_000) { app.player.state.first { !it.playing && it.positionMs == to } }
            withTimeout(3_000) { while (pb.skippable == manual) delay(10) }
            core.time = { 90.1 }
            player.play()
            core.properties.remove("pause")
            withTimeout(3_000) { while (pb.skippable == null && pb.justSkipped == null) delay(10) }
            if (to < jumped.startMs) assertEquals(jumped, pb.justSkipped)
            else {
                assertNull(pb.justSkipped)
                assertEquals(jumped, pb.skippable)
            }
        }
    }

    @Test fun aSeekDuringRecoveryRetiresTheOldSponsorButton() = runBlocking {
        player.shutdown()
        val waiting = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Stream>()
        player = MpvPlayer(core.mpv, fresh) { _, _, _ -> waiting.complete(Unit); replacement.await() }
        controller { app ->
            val old = command()
            val pb = app.playback
            app.store.settings.update { it.copy(sponsor = true, sponsorCats = emptyList()) }
            val segment = SponsorBlock.Segment("manual", "sponsor", 10_000, 20_000)
            setSegment(app, segment)
            core.time = { 12.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { while (pb.skippable != segment) delay(10) }
            core.properties["paused-for-cache"] = "yes"
            withTimeout(3_000) { app.player.state.first { it.buffering } }
            delay(50)
            assertEquals(segment, pb.skippable)
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { waiting.await() }
            val jumped = SponsorBlock.Segment("jumped", "intro", 88_000, 100_000)
            app.store.settings.update { it.copy(sponsorCats = listOf("intro")) }
            setSegment(app, jumped)
            player.seekTo(90_000)
            withTimeout(3_000) { app.player.state.first { it.buffering && it.positionMs == 90_000L } }
            withTimeout(3_000) { while (pb.skippable != null) delay(10) }
            replacement.complete(other)
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            core.properties.remove("paused-for-cache")
            core.time = { 90.1 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { while (pb.skippable == null && pb.justSkipped == null) delay(10) }
            assertNull("an explicit jump only offers the skip", pb.justSkipped)
            assertEquals(jumped, pb.skippable)
            pb.skipSegment()
            assertEquals(100_000L, player.state.value.positionMs)
        }
    }

    @Test fun automaticSkipWaitsForANativePositionBeforeSeeking() = runBlocking {
        controller { app ->
            command()
            val pb = app.playback
            pb.close()
            kept<Stream>(Streams)[id] = original.copy(lengthSec = 0)
            pb.open(original.asVideo(), startSec = 629)
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            val old = command()
            app.store.settings.update { it.copy(sponsor = true, sponsorCats = emptyList()) }
            val segment = SponsorBlock.Segment("test", "sponsor", 0, 10_000)
            setSegment(app, segment)
            val sampled = java.util.concurrent.CountDownLatch(3)
            core.time = { sampled.countDown(); null }
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { assertTrue(sampled.await(3, TimeUnit.SECONDS)) }
            assertNull("the visible zero is only a placeholder", pb.skippable)
            app.store.settings.update { it.copy(sponsorCats = listOf("sponsor")) }
            player.setSpeed(1.25f)
            delay(100)
            assertNull(pb.justSkipped)
            assertFalse(app.player.advancing(app.player.state.value))
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            assertEquals("+629.0", core.settings["start"])
            assertNull(pb.justSkipped)
            core.time = { 629.0 }
            core.deliver(LibMpv.EVENT_START_FILE)
            withTimeout(3_000) { app.player.state.first { app.player.advancing(it) } }
            val later = SponsorBlock.Segment("later", "sponsor", 630_000, 634_000)
            setSegment(app, later)
            core.time = { 630.5 }
            withTimeout(3_000) { while (pb.justSkipped != later) delay(10) }
        }
    }

    @Test fun toggleDuringInitialStartupPausesItBeforeTheFirstFrame() = runBlocking {
        controller { app ->
            command()
            val sampled = java.util.concurrent.CountDownLatch(2)
            core.time = { sampled.countDown(); null }
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { assertTrue(sampled.await(3, TimeUnit.SECONDS)) }
            assertTrue(playerKey(app, Key.Spacebar))
            assertEquals("yes", core.settings["pause"])
            assertNull(player.historyPosition(id))
        }
    }

    @Test fun toggleDuringReplacementStartupPausesItBeforeTheFirstFrame() = runBlocking {
        controller { app ->
            val old = command()
            core.deliver(LibMpv.EVENT_START_FILE)
            withContext(Dispatchers.IO) { reject(old); core.deliver(LibMpv.EVENT_END_FILE) }
            withTimeout(3_000) { while (core.commands.isEmpty()) delay(10) }
            command()
            core.deliver(LibMpv.EVENT_START_FILE)
            delay(450)
            assertTrue(playerKey(app, Key.Spacebar))
            assertEquals("yes", core.settings["pause"])
        }
    }

    @Test fun stalledSeekWatchdogUsesTheRequestedTime() {
        begin()
        val sampled = java.util.concurrent.CountDownLatch(3)
        core.properties["seeking"] = "yes"
        core.time = { sampled.countDown(); 12.0 }
        player.seekTo(600_000)
        assertTrue(sampled.await(4, TimeUnit.SECONDS))
        // Advance the watchdog, leaving the native player at the pre-seek time.
        synchronized(player) {
            player.javaClass.getDeclaredField("movedAt").apply { isAccessible = true }.setLong(player, 0)
        }
        command()
        assertEquals("+600.0", core.settings["start"])
    }

    @Test fun stalledStartupKeepsThePrivateResumePointUntilDurationIsKnown() {
        val sampled = java.util.concurrent.CountDownLatch(3)
        core.properties["seeking"] = "yes"
        core.time = { sampled.countDown(); 629.0 }
        player.load(original.copy(lengthSec = 0), options)
        command()
        core.deliver(LibMpv.EVENT_START_FILE)
        assertTrue(sampled.await(4, TimeUnit.SECONDS))
        synchronized(player) {
            player.javaClass.getDeclaredField("movedAt").apply { isAccessible = true }.setLong(player, 0)
        }
        command()
        assertEquals("+629.0", core.settings["start"])
    }

    @Test fun rejectedReloadAfterProgressKeepsThePositionEvenWithoutDuration() = runBlocking {
        player.shutdown()
        player = MpvPlayer(core.mpv, fresh) { _, _, manual -> check(manual); other }
        core.time = { 42.0 }
        player.load(original.copy(lengthSec = 0), options)
        player.bindRecovery(scope) { it }
        command()
        core.deliver(LibMpv.EVENT_START_FILE)
        withTimeout(3_000) { while (player.historyPosition(id) != 42_000L) delay(10) }
        core.commandResult = { if (it == "loadfile") -1 else 0 }
        player.setHeight(720)
        command()
        assertNotNull(player.state.value.error)
        player.setAudioTrack("de")
        command()
        assertEquals("+42.0", core.settings["start"])
        core.commandResult = { 0 }
        player.retryPlayback()
        assertEquals("$local/video/720", command())
        assertEquals("+42.0", core.settings["start"])
    }
}
