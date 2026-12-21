package app.tubehaus.ui

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * A saved video's two files (YouTube's DASH: picture and sound apart) put into one file that any
 * player opens, without re-encoding and without ffmpeg: fragmented MP4 + M4A into one MP4, WebM +
 * WebM into one WebM. The pieces are copied as they are and laid out in time order.
 */
object Mux {
    fun join(video: File, audio: File, out: File) {
        val webm = video.name.endsWith(".webm")
        val tmp = File(out.path + ".part")
        try {
            tmp.outputStream().buffered(1 shl 20).use { o -> if (webm) webm(video, audio, o) else mp4(video, audio, o) }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) error("rename")
        } finally { tmp.delete() }
        // and the index that lets a player jump in it
        if (MuxIndex.ensure(out) && out.parentFile?.name == out.nameWithoutExtension) runCatching { File(out.parentFile, ".seekable").createNewFile() }
    }

    /**
     * A part of a video (#650): fragmented MP4 picture and sound (whole, or only the pieces around the part) into one
     * ordinary MP4 from [from] to [to] seconds. The picture starts on the key frame at or before [from] (nothing is
     * re-encoded), and the sound is cut to start with it.
     */
    fun clip(video: File, audio: File, out: File, from: Double, to: Double) {
        val tmp = File(out.path + ".part")
        try {
            RandomAccessFile(video, "r").use { vf -> RandomAccessFile(audio, "r").use { af ->
                val (vt, vm) = track(vf)
                val (at, am) = track(af)
                // the last key frame at or before the start
                var start = vt.runs.firstOrNull()?.time ?: error("no samples")
                for (r in vt.runs) { var t = r.time; for (s in r.samples) { if (t > from + 1e-6) break; if (s.sync) start = t; t += s.dur.toDouble() / vt.scale } }
                fun cut(t: Track): Track {
                    val runs = ArrayList<Run>()
                    val nt = Track(t.f, t.trak, t.scale, t.video, runs)
                    for (r in t.runs) {
                        var time = r.time
                        var first = -1.0
                        val keep = ArrayList<Sample>()
                        for (s in r.samples) {
                            if (time >= start - 1e-6 && time < to) { if (keep.isEmpty()) first = time; keep += s }
                            else if (keep.isNotEmpty()) break
                            time += s.dur.toDouble() / t.scale
                        }
                        if (keep.isNotEmpty()) runs += Run(nt, keep, first)
                    }
                    return nt
                }
                tmp.outputStream().buffered(1 shl 20).use { o -> mp4(listOf(cut(vt) to vm, cut(at) to am), o) }
            } }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) error("rename")
        } finally { tmp.delete() }
        MuxIndex.ensure(out)
    }

    /** where each piece of a fragmented MP4 is, from its sidx box: (time in seconds, byte offset, size) */
    fun pieces(head: ByteArray, sidxAt: Int): List<Triple<Double, Long, Long>> {
        val b = head
        var p = sidxAt
        val size = u32(b, p).toInt()
        require(String(b, p + 4, 4, Charsets.ISO_8859_1) == "sidx")
        val end = sidxAt + size
        val v1 = b[p + 8].toInt() == 1
        p += 16 // header, version/flags, reference_ID
        val scale = u32(b, p).coerceAtLeast(1); p += 4
        var time = if (v1) u64(b, p).also { p += 8 } else u32(b, p).also { p += 4 }
        val firstOff = if (v1) u64(b, p).also { p += 8 } else u32(b, p).also { p += 4 }
        p += 2
        val n = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff); p += 2
        var off = end + firstOff
        val out = ArrayList<Triple<Double, Long, Long>>(n)
        repeat(n) {
            val ref = u32(b, p) and 0x7fffffffL
            val dur = u32(b, p + 4)
            out += Triple(time.toDouble() / scale, off, ref)
            off += ref; time += dur; p += 12
        }
        return out
    }

    /** a song's name, artist and cover, written into the file so music apps show them (#506) */
    class Tags(val title: String, val artist: String, val cover: ByteArray? = null)

    /** one track alone (a song's sound) as an ordinary MP4: the index at the front, the samples after it */
    fun single(input: File, out: File, tags: Tags? = null) {
        val tmp = File(out.path + ".part")
        try {
            tmp.outputStream().buffered(1 shl 20).use { o -> RandomAccessFile(input, "r").use { f -> mp4(listOf(track(f)), o, tags?.let(::udta)) } }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) error("rename")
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
    private fun put32(b: ByteArray, i: Int, v: Long) { for (k in 0..3) b[i + k] = (v shr (24 - 8 * k)).toByte() }
    private fun u64(b: ByteArray, i: Int) = (u32(b, i) shl 32) or u32(b, i + 4)

    // ------------------------------------------------------------------ MP4

    private class Box(val type: String, val at: Long, val size: Long, val head: Int)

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
            l += Box(type, p, size, head); p += size
        }
        return l
    }

    /** children of a box held in memory: (type, start, end) */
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

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val n = 8 + parts.sumOf { it.size }
        val b = ByteArray(n); put32(b, 0, n.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(b, 4)
        var p = 8
        for (x in parts) { x.copyInto(b, p); p += x.size }
        return b
    }

    /** one sample: where it is in its file, its size, length in the track's ticks, key frame, composition offset */
    private class Sample(val off: Long, val size: Int, val dur: Long, val sync: Boolean, val cto: Int)
    /** one run of samples lying together in the source file: copied as one chunk */
    private class Run(val t: Track, val samples: List<Sample>, val time: Double) {
        val from get() = samples.first().off
        val len get() = samples.sumOf { it.size.toLong() }
    }
    private class Track(val f: RandomAccessFile, val trak: ByteArray, val scale: Long, val video: Boolean, val runs: List<Run>)

    private fun track(f: RandomAccessFile): Pair<Track, ByteArray> {
        val top = boxes(f, 0, f.length())
        val moovBox = top.first { it.type == "moov" }
        val moov = f.bytes(moovBox.at, moovBox.size.toInt())
        val mk = kids(moov, 8, moov.size)
        val trakR = mk.first { it.first == "trak" }
        val trak = moov.copyOfRange(trakR.second, trakR.third)
        val mvhdR = mk.first { it.first == "mvhd" }
        val mvhd = moov.copyOfRange(mvhdR.second, mvhdR.third)
        // the defaults the fragments fall back on
        var dDur = 0L; var dSize = 0L; var dFlags = 0L
        mk.firstOrNull { it.first == "mvex" }?.let { mvex ->
            kids(moov, mvex.second + 8, mvex.third).firstOrNull { it.first == "trex" }?.let { (_, s, _) ->
                dDur = u32(moov, s + 20); dSize = u32(moov, s + 24); dFlags = u32(moov, s + 28)
            }
        }
        var scale = 1000L
        var video = false
        for ((t, s, e) in kids(trak, 8, trak.size)) if (t == "mdia") for ((t2, s2, _) in kids(trak, s + 8, e)) {
            if (t2 == "mdhd") scale = u32(trak, s2 + 12 + if (trak[s2 + 8].toInt() == 1) 16 else 8)
            if (t2 == "hdlr") video = String(trak, s2 + 16, 4, Charsets.ISO_8859_1) == "vide"
        }
        val runs = ArrayList<Run>()
        val track = Track(f, trak, scale.coerceAtLeast(1), video, runs)
        var moof: Box? = null
        for (b in top) when (b.type) {
            "moof" -> moof = b
            "mdat" -> moof?.let { mf ->
                moof = null
                val m = f.bytes(mf.at, mf.size.toInt())
                for ((k, s, e) in kids(m, 8, m.size)) if (k == "traf") {
                    var base = mf.at
                    var tDur = dDur; var tSize = dSize; var tFlags = dFlags
                    var time = 0L
                    var next = -1L
                    for ((k2, s2, _) in kids(m, s + 8, e)) when (k2) {
                        "tfhd" -> {
                            val fl = u32(m, s2 + 8) and 0xffffff
                            var q = s2 + 16
                            if ((fl and 0x1L) != 0L) { base = u64(m, q); q += 8 }
                            if ((fl and 0x2L) != 0L) q += 4
                            if ((fl and 0x8L) != 0L) { tDur = u32(m, q); q += 4 }
                            if ((fl and 0x10L) != 0L) { tSize = u32(m, q); q += 4 }
                            if ((fl and 0x20L) != 0L) { tFlags = u32(m, q) }
                        }
                        "tfdt" -> time = if (m[s2 + 8].toInt() == 1) u64(m, s2 + 12) else u32(m, s2 + 12)
                        "trun" -> {
                            val v1 = m[s2 + 8].toInt() == 1
                            val fl = u32(m, s2 + 8) and 0xffffff
                            val n = u32(m, s2 + 12).toInt()
                            var q = s2 + 16
                            var at = if ((fl and 0x1L) != 0L) base + u32(m, q).toInt().also { q += 4 } else if (next >= 0) next else b.at + b.head
                            var first = -1L
                            if ((fl and 0x4L) != 0L) { first = u32(m, q); q += 4 }
                            val list = ArrayList<Sample>(n)
                            for (i in 0 until n) {
                                val dur = if ((fl and 0x100L) != 0L) u32(m, q).also { q += 4 } else tDur
                                val size = if ((fl and 0x200L) != 0L) u32(m, q).also { q += 4 } else tSize
                                val sf = if ((fl and 0x400L) != 0L) u32(m, q).also { q += 4 } else if (i == 0 && first >= 0) first else tFlags
                                val cto = if ((fl and 0x800L) != 0L) u32(m, q).let { if (v1) it.toInt() else it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }.also { q += 4 } else 0
                                list += Sample(at, size.toInt(), dur, !video || (sf and 0x10000L) == 0L, cto)
                                at += size
                            }
                            next = at
                            if (list.isNotEmpty()) runs += Run(track, list, time.toDouble() / track.scale)
                            time += list.sumOf { it.dur }
                        }
                    }
                }
            }
        }
        return track to mvhd
    }

    private fun i32(v: Long) = ByteArray(4).also { put32(it, 0, v) }
    private fun i64(v: Long) = i32(v ushr 32) + i32(v and 0xffffffffL)
    private fun full(type: String, version: Int, flags: Int, body: ByteArray) =
        box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()), body)

    /** a box's header fields read as version 0 or 1: (creation, modification, after the times, rest) */
    private fun times(b: ByteArray): Triple<Long, Long, Int> =
        if (b[8].toInt() == 1) Triple(u64(b, 12), u64(b, 20), 28) else Triple(u32(b, 12), u32(b, 16), 20)

    /** the track's table of samples, and its trak with them (its chunks at [offsets]) */
    private fun trak(t: Track, id: Int, movieScale: Long, offsets: List<Long>): ByteArray {
        val samples = t.runs.flatMap { it.samples }
        val total = samples.sumOf { it.dur }
        val parts = ArrayList<ByteArray>()
        for ((k, s, e) in kids(t.trak, 8, t.trak.size)) {
            val b = t.trak.copyOfRange(s, e)
            when (k) {
                "tkhd" -> {
                    val (c, m, p) = times(b)
                    val rest = b.copyOfRange(p + 4 + 4 + if (b[8].toInt() == 1) 8 else 4, b.size)
                    parts += full("tkhd", 1, 3, i64(c) + i64(m) + i32(id.toLong()) + i32(0) + i64(total * movieScale / t.scale) + rest)
                }
                // the edit that skips the picture's first composition delay, with the length it now has
                // (a fragmented file leaves it open or at 0)
                "edts" -> kids(b, 8, b.size).firstOrNull { it.first == "elst" }?.let { (_, es, _) ->
                    if (b[es + 8].toInt() != 0 || u32(b, es + 12) != 1L) return@let
                    val skip = u32(b, es + 20).toInt().toLong()
                    put32(b, es + 16, ((total - maxOf(0L, skip)) * movieScale / t.scale).coerceIn(0L, 0xffffffffL))
                    parts += b
                }
                "mdia" -> parts += mdia(b, t, total, samples, offsets)
                else -> parts += b
            }
        }
        return box("trak", *parts.toTypedArray())
    }

    private fun mdia(b: ByteArray, t: Track, total: Long, samples: List<Sample>, offsets: List<Long>): ByteArray {
        val parts = ArrayList<ByteArray>()
        for ((k, s, e) in kids(b, 8, b.size)) {
            val x = b.copyOfRange(s, e)
            when (k) {
                "mdhd" -> {
                    val (c, m, p) = times(x)
                    val rest = x.copyOfRange(p + 4 + if (x[8].toInt() == 1) 8 else 4, x.size)
                    parts += full("mdhd", 1, 0, i64(c) + i64(m) + i32(t.scale) + i64(total) + rest)
                }
                "minf" -> {
                    val mp = ArrayList<ByteArray>()
                    for ((k2, s2, e2) in kids(x, 8, x.size)) {
                        if (k2 != "stbl") { mp += x.copyOfRange(s2, e2); continue }
                        val stsd = kids(x, s2 + 8, e2).first { it.first == "stsd" }.let { x.copyOfRange(it.second, it.third) }
                        mp += stbl(stsd, t, samples, offsets)
                    }
                    parts += box("minf", *mp.toTypedArray())
                }
                else -> parts += x
            }
        }
        return box("mdia", *parts.toTypedArray())
    }

    private fun stbl(stsd: ByteArray, t: Track, samples: List<Sample>, offsets: List<Long>): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        fun table(entries: List<LongArray>): ByteArray {
            o.reset(); o.write(i32(entries.size.toLong()))
            for (e in entries) for (v in e) o.write(i32(v))
            return o.toByteArray()
        }
        // run-length lists: (count, value)
        fun runs(values: List<Long>): List<LongArray> {
            val l = ArrayList<LongArray>()
            for (v in values) if (l.isNotEmpty() && l.last()[1] == v) l.last()[0]++ else l += longArrayOf(1, v)
            return l
        }
        val parts = ArrayList<ByteArray>()
        parts += stsd
        parts += full("stts", 0, 0, table(runs(samples.map { it.dur })))
        if (samples.any { it.cto != 0 }) {
            val neg = samples.any { it.cto < 0 }
            parts += full("ctts", if (neg) 1 else 0, 0, table(runs(samples.map { it.cto.toLong() and 0xffffffffL })))
        }
        if (t.video && !samples.all { it.sync })
            parts += full("stss", 0, 0, table(samples.withIndex().filter { it.value.sync }.map { longArrayOf(it.index + 1L) }))
        // samples per chunk, run-length by first chunk
        val stsc = ArrayList<LongArray>()
        t.runs.forEachIndexed { i, r -> if (stsc.isEmpty() || stsc.last()[1] != r.samples.size.toLong()) stsc += longArrayOf(i + 1L, r.samples.size.toLong(), 1) }
        parts += full("stsc", 0, 0, table(stsc))
        o.reset(); o.write(i32(0)); o.write(i32(samples.size.toLong())); for (x in samples) o.write(i32(x.size.toLong()))
        parts += full("stsz", 0, 0, o.toByteArray())
        o.reset(); o.write(i32(offsets.size.toLong())); for (x in offsets) o.write(i64(x))
        parts += full("co64", 0, 0, o.toByteArray())
        return box("stbl", *parts.toTypedArray())
    }

    /**
     * An ordinary MP4 (not fragmented): the index of every sample at the front, then the picture and the sound
     * laid out in time order. Gallery apps, VLC and phones' own players open it at once and jump in it; the
     * fragmented one YouTube sends played badly there (slow start, picture or sound gone for a while).
     */
    private fun mp4(video: File, audio: File, o: OutputStream) {
        RandomAccessFile(video, "r").use { vf -> RandomAccessFile(audio, "r").use { af -> mp4(listOf(track(vf), track(af)), o) } }
    }

    /** iTunes-style tags: moov/udta/meta/ilst with the name, artist and cover picture */
    private fun udta(t: Tags): ByteArray {
        fun item(type: String, kind: Int, value: ByteArray) = box(type, box("data", i32(kind.toLong()), i32(0), value))
        val items = listOfNotNull(
            t.title.takeIf { it.isNotBlank() }?.let { item("\u00a9nam", 1, it.toByteArray(Charsets.UTF_8)) },
            t.artist.takeIf { it.isNotBlank() }?.let { item("\u00a9ART", 1, it.toByteArray(Charsets.UTF_8)) },
            t.cover?.takeIf { it.size > 4 }?.let { c ->
                val png = c[0] == 0x89.toByte() && c[1] == 'P'.code.toByte()
                item("covr", if (png) 14 else 13, c)
            },
        )
        val hdlr = full("hdlr", 0, 0, i32(0) + "mdirappl".toByteArray() + ByteArray(9))
        return box("udta", full("meta", 0, 0, hdlr + box("ilst", *items.toTypedArray())))
    }

    private fun mp4(tracks: List<Pair<Track, ByteArray>>, o: OutputStream, udta: ByteArray? = null) {
        run {
            val mvhd = tracks[0].second
            val ts = tracks.map { it.first }
            if (ts.any { it.runs.isEmpty() }) error("no samples")
            val (c, m, p) = times(mvhd)
            val movieScale = u32(mvhd, p)
            val mvRest = mvhd.copyOfRange(p + 4 + if (mvhd[8].toInt() == 1) 8 else 4, mvhd.size)
            put32(mvRest, mvRest.size - 4, ts.size + 1L) // next_track_ID
            fun dur(t: Track) = t.runs.sumOf { r -> r.samples.sumOf { it.dur } } * movieScale / t.scale
            val mv = full("mvhd", 1, 0, i64(c) + i64(m) + i32(movieScale) + i64(ts.maxOf { dur(it) }) + mvRest)
            val ftyp = if (ts.size == 1 && !ts[0].video) box("ftyp", "M4A ".toByteArray(), i32(0), "M4A isomiso2mp41".toByteArray())
                else box("ftyp", "isom".toByteArray(), i32(512), "isomiso2avc1mp41".toByteArray())
            val order = ts.flatMap { it.runs }.sortedBy { it.time }
            fun moov(offs: Map<Run, Long>) = box("moov", mv, *ts.mapIndexed { i, t -> trak(t, i + 1, movieScale, t.runs.map { offs[it] ?: 0L }) }.toTypedArray(), udta ?: ByteArray(0))
            // the index's size doesn't depend on the offsets in it (64-bit each): measure it, then place the data
            val head = ftyp.size + moov(emptyMap()).size + 16L
            val offs = HashMap<Run, Long>()
            var at = head
            for (r in order) { offs[r] = at; at += r.len }
            o.write(ftyp)
            o.write(moov(offs))
            o.write(i32(1)); o.write("mdat".toByteArray()); o.write(i64(at - head + 16))
            for (r in order) copy(r.t.f, r.from, r.len, o)
        }
    }

    // ------------------------------------------------------------------ WebM

    private const val SEGMENT = 0x18538067L
    private const val INFO = 0x1549A966L
    private const val TRACKS = 0x1654AE6BL
    private const val ENTRY = 0xAEL
    private const val NUMBER = 0xD7L
    private const val UID = 0x73C5L
    private const val CLUSTER = 0x1F43B675L
    private const val TIMESTAMP = 0xE7L
    private const val SIMPLE = 0xA3L
    private const val GROUP = 0xA0L
    private const val BLOCK = 0xA1L

    /** an element: id, where its data starts, its data length (-1 unknown), where it ends */
    private class El(val id: Long, val at: Long, val data: Long, val len: Long) { val end get() = data + len }

    private fun vint(f: RandomAccessFile, p: Long, keepMarker: Boolean): Pair<Long, Int> {
        f.seek(p)
        val first = f.read()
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

    /** a TrackEntry with its number and UID changed */
    private fun entry(f: RandomAccessFile, e: El, number: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (c in children(f, e.data, e.end)) when (c.id) {
            NUMBER -> out.write(ebml(NUMBER, byteArrayOf(number.toByte())))
            UID -> out.write(ebml(UID, byteArrayOf(number.toByte())))
            else -> out.write(f.bytes(c.at, (c.end - c.at).toInt()))
        }
        return ebml(ENTRY, out.toByteArray())
    }

    private class Clu(val f: RandomAccessFile, val e: El, val time: Long, val number: Int)

    private fun webm(video: File, audio: File, o: OutputStream) {
        RandomAccessFile(video, "r").use { vf -> RandomAccessFile(audio, "r").use { af ->
            fun parts(f: RandomAccessFile, number: Int): Triple<El, List<El>, ByteArray> {
                val top = children(f, 0, f.length())
                val seg = top.first { it.id == SEGMENT }
                val kids = children(f, seg.data, seg.end)
                val tracks = kids.first { it.id == TRACKS }
                val entryEl = children(f, tracks.data, tracks.end).first { it.id == ENTRY }
                return Triple(top.first(), kids, entry(f, entryEl, number))
            }
            val (head, vk, ve) = parts(vf, 1)
            val (_, ak, ae) = parts(af, 2)
            o.write(vf.bytes(head.at, (head.end - head.at).toInt()))
            o.write(idBytes(SEGMENT)); o.write(byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1)) // size unknown
            vk.firstOrNull { it.id == INFO }?.let { o.write(vf.bytes(it.at, (it.end - it.at).toInt())) }
            o.write(ebml(TRACKS, ve + ae))
            fun clusters(f: RandomAccessFile, k: List<El>, n: Int) = k.filter { it.id == CLUSTER }.map { c ->
                val t = children(f, c.data, c.end).firstOrNull { it.id == TIMESTAMP }?.let { ts ->
                    var v = 0L; f.seek(ts.data); repeat(ts.len.toInt()) { v = (v shl 8) or f.read().toLong() }; v
                } ?: 0L
                Clu(f, c, t, n)
            }
            for (c in (clusters(vf, vk, 1) + clusters(af, ak, 2)).sortedBy { it.time }) {
                val start = c.e.data
                val b = c.f.bytes(start, c.e.len.toInt())
                // every block's track number: one byte (0x81, 0x82), so it changes in place
                fun mark(from: Long, to: Long) {
                    for (x in children(c.f, from, to)) when (x.id) {
                        SIMPLE, BLOCK -> b[(x.data - start).toInt()] = (0x80 or c.number).toByte()
                        GROUP -> mark(x.data, x.end)
                    }
                }
                mark(start, start + c.e.len)
                o.write(ebml(CLUSTER, b))
            }
        } }
    }
}
