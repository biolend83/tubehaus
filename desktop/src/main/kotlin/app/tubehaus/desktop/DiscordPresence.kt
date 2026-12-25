package app.tubehaus.desktop

import app.tubehaus.engine.Details
import app.tubehaus.engine.Song
import app.tubehaus.engine.Video
import app.tubehaus.ui.AppState
import app.tubehaus.ui.PlayerState
import androidx.compose.runtime.snapshotFlow
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.math.abs

private const val DISCORD_TEXT_LIMIT = 128
private const val TYPE_LISTENING = 2
private const val TYPE_WATCHING = 3
// DISCORD_CLIENT_ID goes here!
private const val DISCORD_CLIENT_ID = "768680278604382238"

internal data class DiscordActivity(
    val type: Int,
    val details: String,
    val state: String,
    val largeImage: String,
    val startSec: Long? = null,
    val endSec: Long? = null,
)

private const val PAUSE_CLEAR_MS = 120_000L // 2 minutes

internal fun discordActivity(
    player: PlayerState,
    video: Video?,
    song: Song?,
    details: Details?,
    previous: DiscordActivity? = null,
    pausedSinceMs: Long? = null,
    nowMs: Long = System.currentTimeMillis(),
): DiscordActivity? {
    if (video == null && song == null) return null
    if (!player.playing && pausedSinceMs != null && nowMs - pausedSinceMs > PAUSE_CLEAR_MS) {
        return null
    }

    val title = song?.title ?: details?.title?.ifEmpty { null } ?: video?.title.orEmpty()
    val by = song?.artist ?: details?.author?.ifEmpty { null } ?: video?.author.orEmpty()
    val state = listOfNotNull(by.ifEmpty { null }, if (player.playing) null else "Paused")
        .joinToString(" • ").limitDiscordText()
    val thumbnail = song?.art?.ifEmpty { null } ?: video?.thumbHigh.orEmpty()
    val type = if (song == null) TYPE_WATCHING else TYPE_LISTENING
    val cleanTitle = title.limitDiscordText()

    val validDuration = player.durationMs.takeIf { it > 0L }
    val (startSec, endSec) = if (player.playing && !player.buffering && validDuration != null) {
        val pos = player.positionMs.coerceIn(0L, validDuration)
        val speed = player.speed.takeIf { it > 0f } ?: 1f
        val calculatedStart = (nowMs - (pos / speed).toLong()) / 1000L
        val calculatedEnd = calculatedStart + (validDuration / speed / 1000f).toLong()

        val sameContext = previous != null &&
            previous.type == type &&
            previous.details == cleanTitle &&
            previous.state == state &&
            previous.startSec != null &&
            previous.endSec != null

        if (sameContext &&
            abs(calculatedStart - previous.startSec) <= 2L &&
            abs(calculatedEnd - previous.endSec) <= 2L
        ) {
            previous.startSec to previous.endSec
        } else {
            calculatedStart to calculatedEnd
        }
    } else {
        null to null
    }

    return DiscordActivity(
        type = type,
        details = cleanTitle,
        state = state,
        largeImage = thumbnail,
        startSec = startSec,
        endSec = endSec,
    )
}

private fun String.limitDiscordText(): String =
    if (codePointCount(0, length) <= DISCORD_TEXT_LIMIT) this
    else substring(0, offsetByCodePoints(0, DISCORD_TEXT_LIMIT))

/**
 * Publishes the current desktop playback over Discord's local IPC connection. The app ID is public,
 * but must belong to a Discord application registered by the project.
 */
class DiscordPresence(private val app: AppState) {
    private val ipc = DiscordIpc()
    private var lastErrorAt = 0L
    private var presenceJob: Job? = null

    fun start() {
        if (!System.getProperty("os.name").orEmpty().let { it.startsWith("Windows") || it.startsWith("Linux") || it.startsWith("Mac") }) return

        app.scope.launch {
            combine(
                app.store.settings.state,
                app.store.incognito
            ) { settings, isIncognito ->
                settings.discordRpc && !isIncognito
            }
                .distinctUntilChanged()
                .collect { enabled ->
                    presenceJob?.cancelAndJoin()
                    presenceJob = null
                    if (enabled) {
                        presenceJob = app.scope.launch { publishPresence() }
                    } else {
                        withContext(NonCancellable + Dispatchers.IO) { ipc.close() }
                    }
                }
        }
    }

    private suspend fun publishPresence() {
        val playback = app.playback
        var lastActivity: DiscordActivity? = null
        var pausedSinceMs: Long? = null

        val retry = flow {
            var turn = 0
            while (true) {
                emit(turn++)
                delay(RETRY_MS)
            }
        }

        val current = combine(
            app.player.state,
            snapshotFlow { PlaybackSnapshot(playback.video, playback.song, playback.details) },
            retry,
        ) { player, now, turn ->
            val hasMedia = now.video != null || now.song != null
            val nowMs = System.currentTimeMillis()
            pausedSinceMs = when {
                !hasMedia || player.playing -> null
                pausedSinceMs != null -> pausedSinceMs
                else -> nowMs
            }

            turn to discordActivity(
                player = player,
                video = now.video,
                song = now.song,
                details = now.details,
                previous = lastActivity,
                pausedSinceMs = pausedSinceMs,
                nowMs = nowMs,
            ).also { lastActivity = it }
        }.distinctUntilChanged()   // the position alone changes nothing: without Discord it was looked for with every report of it

        try {
            current.collect { (_, activity) ->
                withContext(Dispatchers.IO) {
                    if (activity == null) {
                        runCatching { ipc.update(DISCORD_CLIENT_ID, null) }
                        ipc.close()
                    } else {
                        try {
                            ipc.update(DISCORD_CLIENT_ID, activity)
                        } catch (e: Exception) {
                            val now = System.currentTimeMillis()
                            if (now - lastErrorAt >= ERROR_LOG_INTERVAL_MS) {
                                System.err.println("Discord presence: ${e.message ?: e.javaClass.simpleName}; will retry")
                                lastErrorAt = now
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { ipc.close() }
        }
    }

    private data class PlaybackSnapshot(val video: Video?, val song: Song?, val details: Details?)

    private companion object {
        const val RETRY_MS = 15_000L
        const val ERROR_LOG_INTERVAL_MS = 60_000L
    }
}

private class DiscordIpc {
    private interface IpcTransport : Closeable {
        fun write(packet: ByteArray)
        fun readExactly(length: Int): ByteArray
    }

    private class WindowsPipeTransport : IpcTransport {
        private interface Kernel32 : StdCallLibrary {
            fun CreateFileW(
                fileName: WString,
                desiredAccess: Int,
                shareMode: Int,
                securityAttributes: Pointer?,
                creationDisposition: Int,
                flagsAndAttributes: Int,
                template: Pointer?,
            ): Pointer

            fun SetNamedPipeHandleState(
                pipe: Pointer,
                mode: IntByReference,
                maxCollectionCount: IntByReference?,
                collectDataTimeout: IntByReference?,
            ): Boolean

            fun WriteFile(pipe: Pointer, buffer: Pointer, bytesToWrite: Int, written: IntByReference, overlapped: Pointer?): Boolean
            fun ReadFile(pipe: Pointer, buffer: Pointer, bytesToRead: Int, read: IntByReference, overlapped: Pointer?): Boolean
            fun CloseHandle(handle: Pointer): Boolean
        }

        private val kernel: Kernel32 = Native.load("kernel32", Kernel32::class.java)
        private val pipe: Pointer

        init {
            val invalid = Pointer.createConstant(-1L)
            val handle = (0..9).asSequence().mapNotNull { index ->
                val name = WString("\\\\?\\pipe\\discord-ipc-$index")
                val candidate = kernel.CreateFileW(name, GENERIC_READ or GENERIC_WRITE, 0, null, OPEN_EXISTING, 0, null)
                candidate.takeUnless { Pointer.nativeValue(it) == Pointer.nativeValue(invalid) }
            }.firstOrNull() ?: throw IOException("Discord IPC pipe is unavailable")

            val mode = IntByReference(PIPE_NOWAIT)
            if (!kernel.SetNamedPipeHandleState(handle, mode, null, null)) {
                kernel.CloseHandle(handle)
                throw IOException("could not configure Discord IPC")
            }
            pipe = handle
        }

        override fun write(packet: ByteArray) {
            val data = Memory(packet.size.toLong()).apply { write(0, packet, 0, packet.size) }
            var offset = 0
            val deadline = System.nanoTime() + IPC_TIMEOUT_NS
            while (offset < packet.size) {
                val written = IntByReference()
                val ok = kernel.WriteFile(pipe, data.share(offset.toLong()), packet.size - offset, written, null)
                if (ok && written.value > 0) {
                    offset += written.value
                } else {
                    if (System.nanoTime() >= deadline) throw IOException("timed out writing to Discord IPC")
                    Thread.sleep(10)
                }
            }
        }

        override fun readExactly(length: Int): ByteArray {
            val data = Memory(length.coerceAtLeast(1).toLong())
            var offset = 0
            val deadline = System.nanoTime() + IPC_TIMEOUT_NS
            while (offset < length) {
                val read = IntByReference()
                val ok = kernel.ReadFile(pipe, data.share(offset.toLong()), length - offset, read, null)
                if (ok && read.value > 0) {
                    offset += read.value
                } else {
                    if (System.nanoTime() >= deadline) throw IOException("timed out waiting for Discord IPC")
                    Thread.sleep(10)
                }
            }
            return data.getByteArray(0, length)
        }

        override fun close() {
            kernel.CloseHandle(pipe)
        }
    }

    private class UnixSocketTransport : IpcTransport {
        private val channel: SocketChannel

        init {
            val socketPath = findSocketPath() ?: throw IOException("Discord IPC socket is unavailable")
            val opened = SocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                opened.connect(UnixDomainSocketAddress.of(socketPath))
            } catch (e: Exception) {
                runCatching { opened.close() }
                throw IOException("could not connect to Discord IPC socket", e)
            }
            channel = opened
        }

        override fun write(packet: ByteArray) {
            val buffer = ByteBuffer.wrap(packet)
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) {
                    throw IOException("failed writing to Discord IPC socket")
                }
            }
        }

        override fun readExactly(length: Int): ByteArray {
            val buffer = ByteBuffer.allocate(length)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw IOException("Discord IPC socket closed unexpectedly")
                }
            }
            return buffer.array()
        }

        override fun close() {
            runCatching { channel.close() }
        }

        private fun findSocketPath(): Path? {
            val runtimeDirs = listOfNotNull(
                System.getenv("XDG_RUNTIME_DIR"),
                System.getenv("TMPDIR"),
                System.getenv("TMP"),
                System.getenv("TEMP"),
                "/tmp",
            ).distinct()

            val subDirs = listOf(
                "",
                "app/com.discordapp.Discord",
                "app/com.discordapp.DiscordCanary",
                "app/com.discordapp.DiscordPTB",
                "snap.discord",
                "snap.discord-canary",
            )

            for (base in runtimeDirs) {
                for (sub in subDirs) {
                    val dir = if (sub.isEmpty()) Path.of(base) else Path.of(base, sub)
                    for (index in 0..9) {
                        val candidate = dir.resolve("discord-ipc-$index")
                        if (Files.exists(candidate)) return candidate
                    }
                }
            }
            return null
        }
    }

    private var transport: IpcTransport? = null
    private var lastActivity: DiscordActivity? = null

    @Synchronized
    fun update(clientId: String, activity: DiscordActivity?) {
        if (activity == null && transport == null) return
        try {
            if (transport == null) connect(clientId)
            if (activity == lastActivity) return
            sendFrame(OP_FRAME, activityPayload(activity))
            readFrame()
            lastActivity = activity
        } catch (e: Exception) {
            disconnect()
            throw e
        }
    }

    @Synchronized
    fun close() {
        if (transport != null && lastActivity != null) {
            try {
                sendFrame(OP_FRAME, activityPayload(null))
                readFrame()
            } catch (_: Exception) {
                // Discord drops the connection when TubeHaus exits.
            }
        }
        disconnect()
    }

    private fun connect(clientId: String) {
        val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")
        val conn = if (isWindows) WindowsPipeTransport() else UnixSocketTransport()
        transport = conn

        val hello = buildJsonObject {
            put("v", 1)
            put("client_id", clientId)
        }.toString()
        sendFrame(OP_HANDSHAKE, hello)
        val ready = readFrame()
        val event = Json.parseToJsonElement(ready.second).jsonObject["evt"]?.jsonPrimitive?.content
        if (ready.first != OP_FRAME || event != "READY") throw IOException("Discord IPC handshake was rejected")
    }

    private fun activityPayload(activity: DiscordActivity?): String = buildJsonObject {
        put("cmd", "SET_ACTIVITY")
        put("args", buildJsonObject {
            put("pid", ProcessHandle.current().pid())
            put("activity", activity?.let {
                buildJsonObject {
                    put("name", "TubeHaus")
                    put("type", it.type)
                    put("details", it.details)
                    if (it.state.isNotEmpty()) put("state", it.state)
                    if (it.startSec != null && it.endSec != null) {
                        put("timestamps", buildJsonObject {
                            put("start", it.startSec)
                            put("end", it.endSec)
                        })
                    }
                    put("assets", buildJsonObject {
                        if (it.largeImage.isNotEmpty()) put("large_image", it.largeImage)
                    })
                }
            } ?: JsonNull)
        })
        put("nonce", UUID.randomUUID().toString())
    }.toString()

    private fun sendFrame(opcode: Int, payload: String) {
        val conn = transport ?: throw IOException("Discord IPC is not connected")
        val body = payload.toByteArray(Charsets.UTF_8)
        val packet = ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(opcode).putInt(body.size).put(body).array()
        conn.write(packet)
    }

    private fun readFrame(): Pair<Int, String> {
        val conn = transport ?: throw IOException("Discord IPC is not connected")
        val header = conn.readExactly(8)
        val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val opcode = bytes.int
        val length = bytes.int
        if (length !in 0..MAX_FRAME_SIZE) throw IOException("invalid Discord IPC frame length")
        return opcode to conn.readExactly(length).toString(Charsets.UTF_8)
    }

    private fun disconnect() {
        runCatching { transport?.close() }
        transport = null
        lastActivity = null
    }

    private companion object {
        const val GENERIC_READ = 0x80000000.toInt()
        const val GENERIC_WRITE = 0x40000000
        const val OPEN_EXISTING = 3
        const val PIPE_NOWAIT = 1
        const val OP_HANDSHAKE = 0
        const val OP_FRAME = 1
        const val MAX_FRAME_SIZE = 1_048_576
        const val IPC_TIMEOUT_NS = 2_000_000_000L
    }
}
