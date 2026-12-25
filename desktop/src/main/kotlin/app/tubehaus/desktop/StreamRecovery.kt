package app.tubehaus.desktop

import app.tubehaus.engine.Caption
import app.tubehaus.engine.Sabr
import app.tubehaus.engine.ServerVideo
import app.tubehaus.engine.Stream
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.WeakHashMap

/** SABR has one reader per video and format. Do not let an automatic
 * handoff invalidate another window's active reader. */
internal object SabrReaders {
    private val current = WeakHashMap<MpvPlayer, String>()

    @Synchronized fun playing(player: MpvPlayer, stream: Stream?) {
        if (stream?.client == "WEB_SABR") current[player] = stream.id
        else current.remove(player)
    }

    @Synchronized fun claim(player: MpvPlayer, stream: Stream): Boolean {
        if (stream.client != "WEB_SABR") return true
        if (current.any { (other, id) ->
                other !== player && id == stream.id && (player.hoverPreview || !other.hoverPreview)
            }) return false
        current[player] = stream.id
        return true
    }
}

internal fun Stream.canReplace(old: Stream, manual: Boolean): Boolean {
    if (id != old.id || (!manual && this == old)) return false
    // Keep this in step with MpvPlayer.loadFile's choice of inputs.
    if (live || video.isEmpty()) return !hls.isNullOrBlank() && (manual || old.live == live)
    return video.all { it.url.isNotBlank() } && (old.audio.isEmpty() || audio.isNotEmpty()) &&
        audio.all { it.url.isNotBlank() }
}

/** A byte range cannot be spliced into another format. After renewal has
 * failed, a full player load can use a different file for the same video. */
internal suspend fun CoroutineScope.replacementStream(old: Stream, renewed: Stream?, manual: Boolean): Stream? {
    if (old.client == "offline" || old.id.startsWith("local:")) return if (manual) old else null
    // The application owns extraction and shared host startup, as in Streams.
    // Stopping the player cancels its wait, not another window's SABR startup.
    if (manual) return async(Dispatchers.IO) { YouTube.stream(old.id) }.await()
    if (YouTube.force.isNotEmpty() || old.live || old.client.startsWith("server") || ServerVideo.plays) return null
    // A successful renewal lookup can already have obtained the complete
    // replacement. Never ask for the same refused ranges indefinitely.
    if (renewed != null && renewed.canReplace(old, manual = false) &&
        (renewed.client != old.client || renewed.video.none { f -> old.video.any { it.sameFile(f) } })) return renewed
    return if (Sabr.available && old.client != "WEB_SABR") async(Dispatchers.IO) { YouTube.sabr(old.id) }.await() else null
}

/** Match a refreshed subtitle by identity, not its temporary network address.
 * An explicitly loaded local file is independent of the remote stream. */
internal fun Caption.onStream(next: Stream): Caption? {
    if (url.startsWith("file:")) return this
    val matches = next.captions.filter { it.lang == lang }
    return matches.firstOrNull { it.auto == auto && it.name == name }
        ?: matches.firstOrNull { it.auto == auto } ?: matches.firstOrNull()
}
