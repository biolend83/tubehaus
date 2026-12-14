package app.tubehaus.ui

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * The index a player needs to jump inside a saved video. [Mux] lays the picture and the sound out in time
 * order but writes no index, and without one ExoPlayer can't seek in the file: a jump starts the video
 * over (the desktop's player reads around it, so it went unseen there). This adds one to a joined file:
 * a `sidx` to an MP4, `Cues` (and the Segment's size) to a WebM. Files that have one are left alone,
 * so it also mends the downloads made before it existed.
 *
 * Every jump point is put where the sound piece that is playing at that moment starts, so a jump never
 * lands with the picture and no sound.
 */
object MuxIndex {
    /** true when [f] now has an index (or already had one); false when it couldn't be given one */
    fun ensure(f: File): Boolean {
        if (!f.isFile) return false
        val tmp = File(f.path + ".idx")
        return try {
            val wrote = RandomAccessFile(f, "r").use { r ->
                tmp.outputStream().buffered(1 shl 20).use { o ->
                    if (f.name.endsWith(".webm")) webm(r, o) else mp4(r, o)
                }
            }
            if (wrote) {
                if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) error("rename") }
            }
            true
        } catch (e: Exception) {
            false
        } finally { tmp.delete() }
    }

    private fun RandomAccessFile.bytes(at: Long, n: Int): ByteArray { seek(at); return ByteArray(n).also { readFully(it) } }

    private fun copy(f: RandomAccessFile, at: Long, len: Long, o: OutputStream) {
        f.seek(at)
        val buf = ByteArray(1 shl 16)
        var left = len
        while (left > 0) {
            val n = f.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) error("short file")
            o.write(buf, 0, n); left -= n
        }
    }

    private fun u32(b: ByteArray, i: Int) = ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or
        ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
    private fun u64(b: ByteArray, i: Int) = (u32(b, i) shl 32) or u32(b, i + 4)
    private fun put32(b: ByteArray, i: Int, v: Long) { for (k in 0..3) b[i + k] = (v shr (24 - 8 * k)).toByte() }
    private fun put64(b: ByteArray, i: Int, v: Long) { put32(b, i, v ushr 32); put32(b, i + 4, v and 0xffffffffL) }

    // ------------------------------------------------------------------ MP4

    private class Box(val type: String, val at: Long, val size: Long)

    private fun boxes(f: RandomAccessFile, from: Long, to: Long): List<Box> {
        val l = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            val h = f.bytes(p, 8)
            var size = u32(h, 0)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var head = 8
            if (size == 1L) { size = u64(f.bytes(p + 8, 8), 0); head = 16 } else if (size == 0L) size = to - p
            if (size < head) break
            l += Box(type, p, size); p += size
        }
        return l
    }

    private fun kids(b: ByteArray, from: Int, to: Int): List<Triple<String, Int, Int>> {
        val l = ArrayList<Triple<String, Int, Int>>()
        var p = from
        while (p + 8 <= to) {
            val size = u32(b, p).toInt()
            if (size < 8 || p + size > to) break
            l += Triple(String(b, p + 4, 4, Charsets.ISO_8859_1), p, p + size); p += size
        }
        return l
    }

    private class TrackInfo(val id: Long, val scale: Long, val video: Boolean, var defaultDuration: Long = 0)

    /** one moof + mdat: its track, start in seconds, end in the track's ticks */
    private class Frag(val at: Long, val end: Long, val track: Long, val start: Double, val startTicks: Long, val endTicks: Long)

    private fun mp4(f: RandomAccessFile, o: OutputStream): Boolean {
        val top = boxes(f, 0, f.length())
        if (top.any { it.type == "sidx" }) return false
        // an ordinary MP4 (Mux writes those now) carries its index in the moov
        if (top.none { it.type == "moof" }) return false
        val moovBox = top.firstOrNull { it.type == "moov" } ?: error("no moov")
        val moov = f.bytes(moovBox.at, moovBox.size.toInt())
        val tracks = HashMap<Long, TrackInfo>()
        for ((t, s, e) in kids(moov, 8, moov.size)) {
            if (t == "trak") {
                var id = 0L; var scale = 1000L; var video = false
                for ((t2, s2, e2) in kids(moov, s + 8, e)) {
                    if (t2 == "tkhd") id = u32(moov, s2 + 12 + if (moov[s2 + 8].toInt() == 1) 16 else 8)
                    if (t2 == "mdia") for ((t3, s3, _) in kids(moov, s2 + 8, e2)) {
                        if (t3 == "mdhd") scale = u32(moov, s3 + 12 + if (moov[s3 + 8].toInt() == 1) 16 else 8)
                        if (t3 == "hdlr") video = String(moov, s3 + 16, 4, Charsets.ISO_8859_1) == "vide"
                    }
                }
                tracks[id] = TrackInfo(id, scale.coerceAtLeast(1), video)
            }
            if (t == "mvex") for ((t2, s2, _) in kids(moov, s + 8, e)) if (t2 == "trex")
                tracks[u32(moov, s2 + 12)]?.defaultDuration = u32(moov, s2 + 20)
        }
        val ref = tracks.values.firstOrNull { it.video } ?: tracks.values.firstOrNull() ?: error("no track")
        val frags = ArrayList<Frag>()
        var moof: Box? = null
        for (b in top) when (b.type) {
            "moof" -> moof = b
            "mdat" -> moof?.let { m -> frags += frag(f, m, b, tracks); moof = null }
        }
        if (frags.isEmpty()) error("not fragmented")
        val refFrags = frags.filter { it.track == ref.id }
        if (refFrags.isEmpty()) error("no picture")

        // where each jump point starts: the first fragment, then each picture fragment right after a sound one
        // (that sound fragment is the one playing then, so it starts the piece)
        val starts = ArrayList<Int>()
        starts += 0
        for (i in 1 until frags.size) if (frags[i].track == ref.id && frags[i - 1].track != ref.id && i - 1 > starts.last()) starts += i - 1
        val refEnd = refFrags.maxOf { it.endTicks }
        fun ticks(fr: Frag) = if (fr.track == ref.id) fr.startTicks else Math.round(fr.start * ref.scale)
        val times = starts.map { i -> minOf(ticks(frags[i]), frags.drop(i).firstOrNull { it.track == ref.id }?.startTicks ?: ticks(frags[i])) }
        val dataEnd = frags.last().end
        val n = starts.size
        val sidx = ByteArray(12 + 4 + 4 + 8 + 8 + 4 + 12 * n)
        put32(sidx, 0, sidx.size.toLong())
        "sidx".toByteArray(Charsets.ISO_8859_1).copyInto(sidx, 4)
        sidx[8] = 1 // version 1: 64-bit times
        put32(sidx, 12, ref.id)
        put32(sidx, 16, ref.scale)
        put64(sidx, 20, times[0])
        put64(sidx, 28, 0) // the first piece follows the sidx
        sidx[38] = (n shr 8).toByte(); sidx[39] = n.toByte()
        for (k in 0 until n) {
            val from = frags[starts[k]].at
            val to = if (k + 1 < n) frags[starts[k + 1]].at else dataEnd
            val dur = (if (k + 1 < n) times[k + 1] else maxOf(refEnd, times[k] + 1)) - times[k]
            val p = 40 + 12 * k
            if (to - from > 0x7fffffffL) error("piece too big")
            put32(sidx, p, to - from)
            put32(sidx, p + 4, dur.coerceIn(1, 0xffffffffL))
            put32(sidx, p + 8, 0x90000000L) // starts with a key frame
        }
        val first = frags[0].at
        copy(f, 0, first, o)
        o.write(sidx)
        copy(f, first, f.length() - first, o)
        return true
    }

    private fun frag(f: RandomAccessFile, moof: Box, mdat: Box, tracks: Map<Long, TrackInfo>): Frag {
        val m = f.bytes(moof.at, moof.size.toInt())
        var track = 0L; var tfdt = 0L; var dur = 0L
        var defDur = -1L
        for ((k, s, e) in kids(m, 8, m.size)) if (k == "traf") for ((k2, s2, _) in kids(m, s + 8, e)) when (k2) {
            "tfhd" -> {
                val flags = u32(m, s2 + 8) and 0xffffff
                track = u32(m, s2 + 12)
                var p = s2 + 16
                if (flags and 0x1 != 0L) p += 8
                if (flags and 0x2 != 0L) p += 4
                if (flags and 0x8 != 0L) defDur = u32(m, p)
            }
            "tfdt" -> tfdt = if (m[s2 + 8].toInt() == 1) u64(m, s2 + 12) else u32(m, s2 + 12)
            "trun" -> {
                val flags = u32(m, s2 + 8) and 0xffffff
                val count = u32(m, s2 + 12).toInt()
                var p = s2 + 16
                if (flags and 0x1 != 0L) p += 4
                if (flags and 0x4 != 0L) p += 4
                val each = listOf(0x100L, 0x200L, 0x400L, 0x800L).count { flags and it != 0L } * 4
                val fallback = if (defDur >= 0) defDur else tracks[track]?.defaultDuration ?: 0
                if (flags and 0x100 != 0L) for (i in 0 until count) dur += u32(m, p + i * each)
                else dur += fallback * count
            }
        }
        val scale = tracks[track]?.scale ?: 1000L
        return Frag(moof.at, mdat.at + mdat.size, track, tfdt.toDouble() / scale, tfdt, tfdt + dur)
    }

    // ------------------------------------------------------------------ WebM

    private const val SEGMENT = 0x18538067L
    private const val INFO = 0x1549A966L
    private const val TRACKS = 0x1654AE6BL
    private const val CUES = 0x1C53BB6BL
    private const val CLUSTER = 0x1F43B675L
    private const val ENTRY = 0xAEL
    private const val NUMBER = 0xD7L
    private const val TYPE = 0x83L
    private const val TIMESTAMP = 0xE7L
    private const val SIMPLE = 0xA3L
    private const val GROUP = 0xA0L
    private const val BLOCK = 0xA1L
    private const val DURATION = 0x4489L
    private const val SCALE = 0x2AD7B1L
    private const val CUE_POINT = 0xBBL
    private const val CUE_TIME = 0xB3L
    private const val CUE_POSITIONS = 0xB7L
    private const val CUE_TRACK = 0xF7L
    private const val CUE_CLUSTER = 0xF1L

    private class El(val id: Long, val at: Long, val data: Long, val len: Long) { val end get() = data + len }

    private fun vint(f: RandomAccessFile, p: Long, keepMarker: Boolean): Pair<Long, Int> {
        f.seek(p)
        val first = f.read()
        if (first < 0) error("short file")
        var n = 1
        while (n <= 8 && first and (0x80 shr (n - 1)) == 0) n++
        var v = if (keepMarker) first.toLong() else (first and (0xff shr n)).toLong()
        var ones = (first and (0xff shr n)) == (0xff shr n)
        for (i in 1 until n) { val b = f.read(); v = (v shl 8) or b.toLong(); if (b != 0xff) ones = false }
        return (if (!keepMarker && ones) -1L else v) to n
    }

    private fun el(f: RandomAccessFile, p: Long): El {
        val (id, a) = vint(f, p, true)
        val (len, b) = vint(f, p + a, false)
        return El(id, p, p + a + b, len)
    }

    private fun children(f: RandomAccessFile, from: Long, to: Long): List<El> {
        val l = ArrayList<El>()
        var p = from
        while (p < to) {
            val e = el(f, p)
            if (e.len < 0) { l += El(e.id, e.at, e.data, to - e.data); break }
            l += e; p = e.end
        }
        return l
    }

    private fun uint(f: RandomAccessFile, e: El): Long { var v = 0L; f.seek(e.data); repeat(e.len.toInt()) { v = (v shl 8) or f.read().toLong() }; return v }

    private fun idBytes(id: Long): ByteArray {
        val n = when { id > 0xFFFFFF -> 4; id > 0xFFFF -> 3; id > 0xFF -> 2; else -> 1 }
        return ByteArray(n) { (id shr (8 * (n - 1 - it))).toByte() }
    }
    private fun sizeBytes(len: Long): ByteArray {
        val b = ByteArray(8); b[0] = 0x01
        for (i in 1..7) b[i] = (len shr (8 * (7 - i))).toByte()
        return b
    }
    private fun ebml(id: Long, data: ByteArray) = idBytes(id) + sizeBytes(data.size.toLong()) + data
    private fun u64el(id: Long, v: Long) = ebml(id, ByteArray(8).also { put64(it, 0, v) })

    private class Clu(val e: El, val time: Long, val track: Long, val last: Long)

    private fun webm(f: RandomAccessFile, o: OutputStream): Boolean {
        val top = children(f, 0, f.length())
        val head = top.first()
        val seg = top.firstOrNull { it.id == SEGMENT } ?: error("no segment")
        val kids = children(f, seg.data, seg.end)
        if (kids.any { it.id == CUES }) return false
        val info = kids.firstOrNull { it.id == INFO } ?: error("no info")
        val tracks = kids.firstOrNull { it.id == TRACKS } ?: error("no tracks")
        var videoNo = 1L
        for (en in children(f, tracks.data, tracks.end)) if (en.id == ENTRY) {
            val c = children(f, en.data, en.end)
            if (c.firstOrNull { it.id == TYPE }?.let { uint(f, it) } == 1L) c.firstOrNull { it.id == NUMBER }?.let { videoNo = uint(f, it) }
        }
        val clusters = kids.filter { it.id == CLUSTER }.map { c ->
            var time = 0L; var track = -1L; var last = 0L
            fun walk(from: Long, to: Long) {
                for (x in children(f, from, to)) when (x.id) {
                    TIMESTAMP -> time = uint(f, x)
                    SIMPLE, BLOCK -> {
                        f.seek(x.data)
                        val t = f.read().toLong() and 0x7f
                        val rel = ((f.read() shl 8) or f.read()).toShort().toLong()
                        if (track < 0) track = t
                        last = maxOf(last, rel)
                    }
                    GROUP -> walk(x.data, x.end)
                }
            }
            walk(c.data, c.end)
            Clu(c, time, track, time + last)
        }
        if (clusters.isEmpty()) error("no clusters")

        // Info, with a Duration when it has none (a player needs one to jump)
        val infoKids = children(f, info.data, info.end)
        var infoBytes = f.bytes(info.at, (info.end - info.at).toInt())
        if (infoKids.none { it.id == DURATION }) {
            val end = clusters.maxOf { it.last }.toDouble()
            val dur = ByteArray(8).also { put64(it, 0, java.lang.Double.doubleToLongBits(end)) }
            infoBytes = ebml(INFO, f.bytes(info.data, info.len.toInt()) + ebml(DURATION, dur))
        }
        val tracksBytes = f.bytes(tracks.at, (tracks.end - tracks.at).toInt())

        // the jump points: the first cluster, then each picture cluster right after a sound one, at that sound cluster
        val starts = ArrayList<Int>()
        starts += 0
        for (i in 1 until clusters.size) if (clusters[i].track == videoNo && clusters[i - 1].track != videoNo && i - 1 > starts.last()) starts += i - 1
        val pointSize = 1 + 8 + (17 + (1 + 8 + 17 + 17))
        val cuesSize = 4 + 8 + pointSize * starts.size
        // where each cluster lands, counted from the Segment's data
        val firstCluster = (infoBytes.size + tracksBytes.size + cuesSize).toLong()
        val pos = LongArray(clusters.size)
        var p = firstCluster
        for (i in clusters.indices) { pos[i] = p; p += clusters[i].e.end - clusters[i].e.at }
        val cues = java.io.ByteArrayOutputStream()
        for (i in starts) {
            val time = minOf(clusters[i].time, clusters.drop(i).firstOrNull { it.track == videoNo }?.time ?: clusters[i].time)
            val positions = ebml(CUE_POSITIONS, u64el(CUE_TRACK, videoNo) + u64el(CUE_CLUSTER, pos[i]))
            cues.write(ebml(CUE_POINT, u64el(CUE_TIME, time) + positions))
        }
        val cuesBytes = ebml(CUES, cues.toByteArray())
        check(cuesBytes.size == cuesSize)

        o.write(f.bytes(head.at, (head.end - head.at).toInt()))
        o.write(idBytes(SEGMENT)); o.write(sizeBytes(p))
        o.write(infoBytes); o.write(tracksBytes); o.write(cuesBytes)
        for (c in clusters) copy(f, c.e.at, c.e.end - c.e.at, o)
        return true
    }
}
