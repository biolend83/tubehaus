package app.tubehaus.android

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.mkv.MatroskaExtractor
import app.tubehaus.engine.Format
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A SABR video played as YouTube's own player plays it: one conversation (in [WebSabr]'s page) for its sound and
 * picture, told where the player is, sending what is wanted next. Each track's segments wait in a queue that its
 * ExoPlayer loader reads as one endless file. A seek reaches the conversation through the byte position the
 * loader opens at (see [Seekable]): that track's queue is emptied and the page asked for the new place.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SabrPlay(
    private val host: WebSabr,
    val videoId: String,
    val audio: Format,
    val video: Format?,
    private val audioIndex: Int,
    private val videoIndex: Int,
    private val durationMs: Long,
    startMs: Long,
) {
    val sid = ids.incrementAndGet()
    private val sound = Queue()
    private val picture = Queue()
    @Volatile var failed: String? = null
        private set
    @Volatile private var closed = false

    init {
        plays[sid] = this
        host.playOpen(sid, videoId, audioIndex, if (video != null) videoIndex else -1, startMs.coerceAtLeast(0))
    }

    private fun queue(a: Boolean) = if (a) sound else picture

    /** a loader opened its track at [ms] (a seek), or at the start again ([ms] < 0: its whole file again, header first) */
    fun seek(a: Boolean, ms: Long, fresh: Boolean) {
        if (closed) return
        val ep = queue(a).reset()
        host.playSeek(sid, a, ms, ep, fresh)
    }

    fun playhead(ms: Long) { if (!closed) host.playHead(sid, ms) }
    /** sound only (behind other apps) or the picture again: what the picture's queue held is dropped either way */
    fun audioOnly(on: Boolean) { if (!closed && video != null) host.playTracks(sid, on, picture.reset()) }

    fun close() {
        if (closed) return
        closed = true
        plays.remove(sid)
        sound.close(); picture.close()
        host.playClose(sid)
    }

    /** ExoPlayer's source: picture and sound as two endless files, merged */
    fun source(item: MediaItem): MediaSource {
        val extractors = extractors(if (durationMs > 0) Util.msToUs(durationMs) else C.TIME_UNSET)
        fun track(a: Boolean, f: Format): MediaSource {
            val b = item.buildUpon().setUri(Uri.parse("sabr://$videoId/${if (a) "audio" else "video"}")).setSubtitleConfigurations(emptyList())
            mime(f, a)?.let { b.setMimeType(it) }
            // a loader stops every so many bytes until the player asks again, and the merged source asks only the one
            // furthest behind: with the sound waiting for the server, the picture's loader stayed stopped with segments
            // waiting. The server paces what it sends, so neither stops.
            return ProgressiveMediaSource.Factory({ Loader(this, a) }, extractors)
                .setContinueLoadingCheckIntervalBytes(Int.MAX_VALUE)
                .createMediaSource(b.build())
        }
        val parts = listOfNotNull(video?.let { track(false, it) }, track(true, audio))
        return MergingMediaSource(true, true, *parts.toTypedArray())
    }

    private fun mime(f: Format, a: Boolean) = when {
        f.mime.contains("webm") -> if (a) MimeTypes.AUDIO_WEBM else MimeTypes.VIDEO_WEBM
        f.mime.contains("mp4") -> if (a) MimeTypes.AUDIO_MP4 else MimeTypes.VIDEO_MP4
        else -> null
    }

    /** one track's segments as they come, read as one file */
    private inner class Queue {
        private val q = LinkedBlockingQueue<ByteArray>()
        private var cur: ByteArray? = null
        private var off = 0
        private val epoch = AtomicInteger(0)
        @Volatile private var shut = false
        /** opened before: a loader at the start again wants the header again */
        @Volatile var opened = false

        fun epoch() = epoch.get()

        @Synchronized fun reset(): Int {
            q.clear(); cur = null; off = 0
            return epoch.incrementAndGet()
        }
        @Synchronized fun put(ep: Int, data: ByteArray) { if (!shut && ep == epoch.get() && data.isNotEmpty()) q.put(data) }
        @Synchronized fun end(ep: Int) { if (!shut && ep == epoch.get()) q.put(END) }
        fun close() { shut = true; q.clear(); q.put(END) }

        fun read(buf: ByteArray, at: Int, len: Int): Int {
            if (len == 0) return 0
            var n = 0
            while (n < len) {
                val c = cur
                if (c == null || off >= c.size) {
                    val next = (if (n > 0) q.poll() else {
                        var got: ByteArray? = null
                        while (got == null) {
                            if (shut) return C.RESULT_END_OF_INPUT
                            failed?.let { throw IOException("SABR: $it") }
                            got = try { q.poll(250, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt(); throw java.io.InterruptedIOException()
                            }
                        }
                        got
                    }) ?: return n
                    if (next === END) { q.put(END); return if (n > 0) n else C.RESULT_END_OF_INPUT }
                    synchronized(this) { cur = next; off = 0 }
                    continue
                }
                val k = minOf(c.size - off, len - n)
                System.arraycopy(c, off, buf, at + n, k)
                off += k; n += k
            }
            return n
        }
    }

    /** a track's loader: it opens the track (at a seek's position, see [Seekable]) and reads its queue */
    private class Loader(private val play: SabrPlay, private val a: Boolean) : BaseDataSource(true) {
        private var uri: Uri? = null
        private var open = false
        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            val q = play.queue(a)
            val ms = targetMs(dataSpec.position)
            when {
                ms != null -> play.seek(a, ms, false)
                // its file from the start once more (the player prepared again): the header first
                dataSpec.position == 0L && q.opened -> play.seek(a, -1, true)
            }
            q.opened = true
            open = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!open) return C.RESULT_END_OF_INPUT
            val n = play.queue(a).read(buffer, offset, length)
            if (n > 0) bytesTransferred(n)
            return n
        }
        override fun getUri() = uri
        override fun close() { if (open) { open = false; transferEnded() } }
    }

    companion object {
        private val ids = AtomicInteger(0)
        private val plays = ConcurrentHashMap<Int, SabrPlay>()
        private val END = ByteArray(0)

        // from the page
        fun seg(sid: Int, a: Boolean, ep: Int, data: ByteArray) { plays[sid]?.queue(a)?.put(ep, data) }
        fun eos(sid: Int, a: Boolean, ep: Int) { plays[sid]?.queue(a)?.end(ep) }
        fun fail(sid: Int, error: String?) { plays[sid]?.failed = error ?: "failed" }
        /** the page is gone (closed or ended by Android): its conversations with it */
        fun hostGone() { for (p in plays.values) p.failed = "page gone" }

        // A seek point's byte position carries the time it seeks to, in a range no real file reaches: opened there,
        // the loader asks the conversation for that time. Positions past it (a load going on after an error) are not seeks.
        private const val SEEK = 1L shl 62
        private const val STEP = 1L shl 32
        fun positionOf(ms: Long) = SEEK + ms.coerceAtLeast(0) * STEP
        fun targetMs(position: Long): Long? {
            if (position < SEEK) return null
            val o = position - SEEK
            return if (o % STEP == 0L) o / STEP else null
        }

        /** the usual extractors, each saying its file can seek anywhere (a SABR track has no index); Matroska not
         *  looking for its cues, which are at a byte no conversation sends */
        fun extractors(durationUs: Long): ExtractorsFactory {
            val all = DefaultExtractorsFactory().setMatroskaExtractorFlags(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
            return object : ExtractorsFactory {
                override fun createExtractors(): Array<Extractor> = all.createExtractors().map { Seekable(it, durationUs) }.toTypedArray()
                override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                    all.createExtractors(uri, responseHeaders).map { Seekable(it, durationUs) }.toTypedArray()
            }
        }
    }

    private class Seekable(private val inner: Extractor, private val durationUs: Long) : Extractor {
        override fun sniff(input: ExtractorInput) = inner.sniff(input)
        override fun init(output: ExtractorOutput) {
            inner.init(object : ExtractorOutput by output {
                override fun seekMap(seekMap: SeekMap) {
                    val d = seekMap.durationUs.takeIf { it != C.TIME_UNSET } ?: durationUs
                    output.seekMap(object : SeekMap {
                        override fun isSeekable() = true
                        override fun getDurationUs() = d
                        override fun getSeekPoints(timeUs: Long) = SeekMap.SeekPoints(SeekPoint(timeUs, positionOf(timeUs / 1000)))
                    })
                }
            })
        }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = inner.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) = inner.seek(position, timeUs)
        override fun release() = inner.release()
        override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
    }
}
