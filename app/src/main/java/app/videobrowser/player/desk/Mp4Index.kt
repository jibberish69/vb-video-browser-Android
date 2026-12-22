package app.videobrowser.player.desk

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * 🎞 An MP4 that came from the PC, looked over before it joins the library (docs/ROADMAP-5.md §9.3).
 *
 * A private save is sealed while ffmpeg writes it to a pipe, so it arrives as a **fragmented** MP4:
 * its index is spread over the file and its length is nowhere, and the player can neither show the
 * length nor seek in it. [finish] gives it one index of the ordinary kind, **in place**: the new
 * `moov` is written after the end, then the first 16 bytes of the old, empty one become the header
 * of one big `mdat` that covers everything between. No picture or sound byte is read or moved, and
 * no second copy of a private video is ever made.
 *
 * Plain Java, tested on the computer against ffmpeg's own files.
 */
object Mp4Index {
    /** What the file says of itself. */
    class Info(val durationMs: Long, val width: Int, val height: Int)

    /**
     * Checks [f] and, when it's fragmented, gives it one index. Null: not a whole MP4 with a picture
     * (cut short, or with samples outside the file). A whole one that can't be given an index for
     * some reason stays as it came. Only for a file nobody else has open.
     */
    fun finish(f: File): Info? = RandomAccessFile(f, "rw").use { r ->
        val before = runCatching { read(r) }.getOrNull() ?: return null
        if (!before.fragmented) return before.info()
        val made = runCatching { index(r, before) }.getOrNull() ?: return before.info()
        val end = r.length()
        try {
            r.seek(end); r.write(made); r.fd.sync()
            r.seek(before.moov.start)
            r.write(ByteBuffer.allocate(16).putInt(1).putInt(MDAT).putLong(end - before.moov.start).array())
            r.fd.sync()
            runCatching { read(r) }.getOrNull()?.takeIf { !it.fragmented }?.let { return it.info() }
        } catch (_: java.io.IOException) {
            // Full, most likely: put back below.
        }
        // As it was: the old header, and nothing after the old end.
        r.seek(before.moov.start); r.write(before.head)
        r.setLength(end); r.fd.sync()
        before.info()
    }

    /* ---------- reading ---------- */

    private const val MDAT = 0x6d646174
    /** An index over this is not one of a video a phone could play. */
    private const val MAX_MOOV = 256L shl 20

    private class Box(val type: String, val start: Long, val body: Long, val end: Long)

    private class Track(val id: Int, val kind: String, val timescale: Long, val duration: Long, val width: Int, val height: Int)

    private class Read(val top: List<Box>, val moov: Box, val bytes: ByteArray, val head: ByteArray, val fragmented: Boolean, val tracks: List<Track>, val movieMs: Long) {
        fun info(): Info = tracks.first { it.kind == "vide" }.let { v ->
            Info(if (v.duration > 0 && v.timescale > 0) maxOf(v.duration * 1000 / v.timescale, movieMs) else movieMs, v.width, v.height)
        }
    }

    private class Bad(why: String) : Exception(why, null, false, false)
    private fun need(ok: Boolean, why: String) { if (!ok) throw Bad(why) }

    /** The boxes of the whole file: each inside it, the last ending exactly at its end. */
    private fun topBoxes(r: RandomAccessFile): List<Box> {
        val len = r.length()
        val out = ArrayList<Box>()
        var at = 0L
        while (at < len) {
            need(len - at >= 8, "cut short")
            r.seek(at)
            val size32 = r.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { r.readFully(it) }.toString(Charsets.ISO_8859_1)
            val (size, head) = when (size32) { 1L -> { need(len - at >= 16, "cut short"); r.readLong() to 16 }; 0L -> (len - at) to 8; else -> size32 to 8 }
            need(size >= head && size <= len - at, "cut short")
            out += Box(type, at, at + head, at + size)
            at += size
        }
        return out
    }

    /** The boxes inside [b] from [from] to [to]. */
    private fun boxes(b: ByteBuffer, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var at = from
        while (at < to) {
            // Some writers end a container with four zero bytes.
            if (to - at < 8) break
            val size = b.getInt(at).toLong() and 0xFFFFFFFFL
            val type = String(ByteArray(4) { b.get(at + 4 + it) }, Charsets.ISO_8859_1)
            val (n, head) = if (size == 1L) { need(to - at >= 16, "bad box"); b.getLong(at + 8) to 16 } else (if (size == 0L) (to - at).toLong() else size) to 8
            need(n >= head && n <= to - at, "bad box")
            out += Box(type, at.toLong(), (at + head).toLong(), at + n)
            at += n.toInt()
        }
        return out
    }
    private fun boxes(b: ByteBuffer, box: Box) = boxes(b, box.body.toInt(), box.end.toInt())
    private fun List<Box>.one(type: String): Box = firstOrNull { it.type == type } ?: throw Bad("no $type")
    private fun version(b: ByteBuffer, box: Box) = b.get(box.body.toInt()).toInt() and 0xFF
    private fun u32(b: ByteBuffer, at: Int) = b.getInt(at).toLong() and 0xFFFFFFFFL

    private fun load(r: RandomAccessFile, box: Box): ByteArray {
        val n = box.end - box.start
        need(n in 8..MAX_MOOV, "an index too big")
        return ByteArray(n.toInt()).also { r.seek(box.start); r.readFully(it) }
    }

    private fun read(r: RandomAccessFile): Read {
        val top = topBoxes(r)
        val moov = top.singleOrNull { it.type == "moov" } ?: throw Bad("no moov")
        need(moov.end - moov.start >= 16, "no index")
        val bytes = load(r, moov)
        val b = ByteBuffer.wrap(bytes)
        val inside = boxes(b, (moov.body - moov.start).toInt(), bytes.size)
        val fragmented = inside.any { it.type == "mvex" } && top.any { it.type == "moof" }
        val mvhd = inside.one("mvhd")
        val at = mvhd.body.toInt()
        val (movieScale, movieLength) = if (version(b, mvhd) == 1) u32(b, at + 20) to b.getLong(at + 24) else u32(b, at + 12) to u32(b, at + 16)
        val tracks = inside.filter { it.type == "trak" }.map { track(b, it, if (fragmented) null else r.length()) }
        need(tracks.any { it.kind == "vide" }, "no picture")
        need(fragmented || top.any { it.type == "mdat" }, "no pictures")
        val head = bytes.copyOf(16)
        return Read(top, moov, bytes, head, fragmented, tracks, if (movieScale > 0 && movieLength in 0 until (1L shl 50)) movieLength * 1000 / movieScale else 0)
    }

    /** One track; [fileLength] given: its samples must all lie inside the file (and there must be some). */
    private fun track(b: ByteBuffer, trak: Box, fileLength: Long?): Track {
        val kids = boxes(b, trak)
        val tkhd = kids.one("tkhd")
        val t = tkhd.body.toInt()
        val id = b.getInt(t + if (version(b, tkhd) == 1) 20 else 12)
        val dims = tkhd.end.toInt() - 8
        var w = b.getInt(dims) ushr 16; var h = b.getInt(dims + 4) ushr 16
        // The matrix turns the picture on its side.
        if (b.getInt(dims - 36) == 0 && b.getInt(dims - 32) != 0) { val x = w; w = h; h = x }
        val mdia = boxes(b, kids.one("mdia"))
        val mdhd = mdia.one("mdhd")
        val m = mdhd.body.toInt()
        val (scale, duration) = if (version(b, mdhd) == 1) u32(b, m + 20) to b.getLong(m + 24) else u32(b, m + 12) to u32(b, m + 16)
        val hdlr = mdia.one("hdlr").body.toInt()
        val kind = String(ByteArray(4) { b.get(hdlr + 8 + it) }, Charsets.ISO_8859_1)
        val stbl = boxes(b, boxes(b, mdia.one("minf")).one("stbl"))
        stbl.one("stsd")
        if (fileLength != null && (kind == "vide" || kind == "soun")) inside(b, stbl, fileLength, kind == "vide")
        return Track(id, kind, scale, if (duration in 1 until (1L shl 50) && duration != 0xFFFFFFFFL) duration else 0, w, h)
    }

    /** Every sample of a track is inside a file [length] bytes long. */
    private fun inside(b: ByteBuffer, stbl: List<Box>, length: Long, some: Boolean) {
        val stsz = stbl.one("stsz").body.toInt()
        val fixed = u32(b, stsz + 4); val count = b.getInt(stsz + 8)
        need(count >= 0 && (count > 0 || !some), "no samples")
        val stsc = stbl.one("stsc"); val runs = b.getInt(stsc.body.toInt() + 4)
        val wide = stbl.any { it.type == "co64" }
        val stco = stbl.one(if (wide) "co64" else "stco"); val chunks = b.getInt(stco.body.toInt() + 4)
        need(runs >= 0 && chunks >= 0 && runs * 12L <= stsc.end - stsc.body - 8 && chunks.toLong() * (if (wide) 8 else 4) <= stco.end - stco.body - 8, "bad table")
        need(fixed != 0L || count * 4L <= stbl.one("stsz").let { it.end - it.body } - 12, "bad table")
        var sample = 0L
        for (i in 0 until runs) {
            val at = stsc.body.toInt() + 8 + i * 12
            val first = b.getInt(at); val per = b.getInt(at + 4)
            val until = if (i + 1 < runs) b.getInt(at + 12) else chunks + 1
            need(first >= 1 && until >= first && until <= chunks + 1 && per > 0, "bad table")
            for (c in first until until) {
                val o = stco.body.toInt() + 8 + (c - 1) * if (wide) 8 else 4
                var pos = if (wide) b.getLong(o) else u32(b, o)
                need(pos >= 0 && sample + per <= count, "bad table")
                pos += if (fixed != 0L) fixed * per else { var n = 0L; for (s in 0 until per) n += u32(b, stsz + 12 + (sample.toInt() + s) * 4); n }
                need(pos <= length, "cut short")
                sample += per
            }
        }
        need(sample == count.toLong(), "bad table")
    }

    /* ---------- one index for a fragmented file ---------- */

    private class Ints { var a = IntArray(1024); var n = 0; fun add(v: Int) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v } }
    private class Longs { var a = LongArray(256); var n = 0; fun add(v: Long) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v } }

    /** What the fragments say of one track, put end to end. */
    private class Samples(val description: Int, val duration: Long, val size: Long, val flags: Int) {
        val sizes = Ints(); val durations = Ints(); val shifts = Ints(); val sync = Ints()
        /** One chunk per run: where it is, how many samples, which description. */
        val chunks = Longs(); val per = Ints(); val described = Ints()
        /** When its first sample starts, and where the next one would. */
        var first = -1L; var next = 0L
        /** Samples with an offset before their time (version 1 tables). */
        var negative = false
    }

    private fun index(r: RandomAccessFile, f: Read): ByteArray {
        val moov = ByteBuffer.wrap(f.bytes)
        val inside = boxes(moov, (f.moov.body - f.moov.start).toInt(), f.bytes.size)
        val tracks = HashMap<Int, Samples>()
        for (x in boxes(moov, inside.one("mvex")).filter { it.type == "trex" }) {
            val a = x.body.toInt() + 4
            tracks[moov.getInt(a)] = Samples(moov.getInt(a + 4), u32(moov, a + 8), u32(moov, a + 12), moov.getInt(a + 16))
        }
        val length = r.length()
        for (m in f.top.filter { it.type == "moof" }) {
            val b = ByteBuffer.wrap(load(r, m))
            boxes(b, (m.body - m.start).toInt(), b.capacity()).filter { it.type == "traf" }.forEachIndexed { i, traf -> fragment(b, traf, m.start, i == 0, tracks, length) }
        }
        return moovWith(moov, inside, tracks)
    }

    private fun fragment(b: ByteBuffer, traf: Box, moof: Long, firstTrack: Boolean, tracks: Map<Int, Samples>, length: Long) {
        val kids = boxes(b, traf)
        val h = kids.one("tfhd").body.toInt()
        val flags = b.getInt(h) and 0xFFFFFF
        val t = tracks[b.getInt(h + 4)] ?: throw Bad("an unknown track")
        var at = h + 8
        val base = if (flags and 0x1 != 0) b.getLong(at).also { at += 8 } else { need(flags and 0x20000 != 0 || firstTrack, "no start"); moof }
        val described = if (flags and 0x2 != 0) b.getInt(at).also { at += 4 } else t.description
        val duration = if (flags and 0x8 != 0) u32(b, at).also { at += 4 } else t.duration
        val size = if (flags and 0x10 != 0) u32(b, at).also { at += 4 } else t.size
        val usual = if (flags and 0x20 != 0) b.getInt(at).also { at += 4 } else t.flags
        kids.firstOrNull { it.type == "tfdt" }?.let { d ->
            val a = d.body.toInt()
            val start = if (version(b, d) == 1) b.getLong(a + 4) else u32(b, a + 4)
            need(start >= 0, "bad time")
            if (t.first < 0) { t.first = start; t.next = start }
            else if (start != t.next) {
                // The last sample before it lasts until this one: a gap, or a length guessed a little off.
                val last = t.durations.a[t.durations.n - 1] + (start - t.next)
                need(last in 0..Int.MAX_VALUE, "times out of order")
                t.durations.a[t.durations.n - 1] = last.toInt()
                t.next = start
            }
        }
        if (t.first < 0) t.first = 0
        var pos = -1L
        for (run in kids.filter { it.type == "trun" }) {
            var a = run.body.toInt()
            val rf = b.getInt(a) and 0xFFFFFF
            val signed = version(b, run) == 1
            val count = b.getInt(a + 4)
            a += 8
            if (rf and 0x1 != 0) { pos = base + b.getInt(a); a += 4 }
            need(pos >= 0 && count >= 0, "no start")
            val first = if (rf and 0x4 != 0) b.getInt(a).also { a += 4 } else null
            val each = (if (rf and 0x100 != 0) 4 else 0) + (if (rf and 0x200 != 0) 4 else 0) + (if (rf and 0x400 != 0) 4 else 0) + (if (rf and 0x800 != 0) 4 else 0)
            need(count.toLong() * each <= run.end - a, "bad table")
            if (count == 0) continue
            need(t.sizes.n.toLong() + count < 50_000_000, "too long")
            t.chunks.add(pos); t.per.add(count); t.described.add(described)
            for (i in 0 until count) {
                val d = if (rf and 0x100 != 0) u32(b, a).also { a += 4 } else duration
                val n = if (rf and 0x200 != 0) u32(b, a).also { a += 4 } else size
                val fl = if (rf and 0x400 != 0) b.getInt(a).also { a += 4 } else if (i == 0 && first != null) first else usual
                val shift = if (rf and 0x800 != 0) b.getInt(a).also { a += 4 } else 0
                need(d <= Int.MAX_VALUE && n <= Int.MAX_VALUE && (signed || shift >= 0), "bad sample")
                t.durations.add(d.toInt()); t.sizes.add(n.toInt()); t.shifts.add(shift)
                if (shift < 0) t.negative = true
                if (fl and 0x10000 == 0) t.sync.add(t.sizes.n)
                t.next += d; pos += n
            }
            need(pos <= length, "cut short")
        }
    }

    private class Out {
        val bytes = ByteArrayOutputStream()
        val o = DataOutputStream(bytes)
        fun box(type: String, body: Out.() -> Unit) {
            val inner = Out().apply(body)
            o.writeInt(inner.bytes.size() + 8); o.write(type.toByteArray(Charsets.ISO_8859_1)); inner.bytes.writeTo(o)
        }
        fun raw(b: ByteBuffer, box: Box) = o.write(b.array(), box.start.toInt(), (box.end - box.start).toInt())
        /** A whole box with its duration, at [v0] (32 bits) or [v1] (64) into its body, set to [length]. */
        fun timed(b: ByteBuffer, box: Box, v0: Int, v1: Int, length: Long) {
            val copy = ByteBuffer.wrap(b.array().copyOfRange(box.start.toInt(), box.end.toInt()))
            val body = (box.body - box.start).toInt()
            if (version(b, box) == 1) copy.putLong(body + v1, length)
            else { need(length < 0xFFFFFFFFL, "too long"); copy.putInt(body + v0, length.toInt()) }
            o.write(copy.array())
        }
        fun table(type: String, count: Int, flags: Int = 0, rows: DataOutputStream.() -> Unit) = box(type) { o.writeInt(flags); o.writeInt(count); o.rows() }
    }

    private fun moovWith(b: ByteBuffer, inside: List<Box>, tracks: Map<Int, Samples>): ByteArray {
        val mvhd = inside.one("mvhd")
        val movieScale = u32(b, mvhd.body.toInt() + if (version(b, mvhd) == 1) 20 else 12)
        need(movieScale > 0, "no clock")
        fun movie(s: Samples, scale: Long) = if (scale > 0) (s.next * movieScale + scale - 1) / scale else 0L
        val scales = inside.filter { it.type == "trak" }.associateWith { track(b, it, null) }
        val longest = scales.values.maxOf { t -> tracks[t.id]?.let { movie(it, t.timescale) } ?: 0L }
        val out = Out()
        out.box("moov") {
            for (x in inside) when (x.type) {
                "mvex" -> {}
                "mvhd" -> timed(b, x, 16, 24, longest)
                "trak" -> {
                    val t = scales.getValue(x)
                    val s = tracks[t.id] ?: throw Bad("a track with no defaults")
                    need(s.sizes.n > 0 || t.kind != "vide", "no pictures")
                    box("trak") { trak(b, x, s, movie(s, t.timescale)) }
                }
                else -> raw(b, x)
            }
        }
        return out.bytes.toByteArray()
    }

    private fun Out.trak(b: ByteBuffer, trak: Box, s: Samples, movieLength: Long) {
        for (x in boxes(b, trak)) when (x.type) {
            "tkhd" -> timed(b, x, 20, 28, movieLength)
            "mdia" -> box("mdia") {
                for (y in boxes(b, x)) when (y.type) {
                    "mdhd" -> timed(b, y, 16, 24, s.next)
                    "minf" -> box("minf") {
                        for (z in boxes(b, y)) if (z.type != "stbl") raw(b, z) else box("stbl") { stbl(b, z, s) }
                    }
                    else -> raw(b, y)
                }
            }
            else -> raw(b, x)
        }
    }

    private val OWN = setOf("stts", "ctts", "stss", "stsc", "stsz", "stz2", "stco", "co64")

    private fun Out.stbl(b: ByteBuffer, old: Box, s: Samples) {
        for (x in boxes(b, old)) if (x.type !in OWN) raw(b, x)
        val n = s.sizes.n
        runs(s.durations.a, n).let { (count, value) -> table("stts", count.n) { for (i in 0 until count.n) { writeInt(count.a[i]); writeInt(value.a[i]) } } }
        // A track that starts late (the sound's lead-in): its samples are shown that much later, as before.
        need(s.first <= Int.MAX_VALUE / 2, "starts too late")
        val late = maxOf(s.first, 0).toInt()
        if (late > 0 || (0 until n).any { s.shifts.a[it] != 0 }) {
            val shown = IntArray(n) { s.shifts.a[it] + late }
            runs(shown, n).let { (count, value) -> table("ctts", count.n, if (s.negative) 1 shl 24 else 0) { for (i in 0 until count.n) { writeInt(count.a[i]); writeInt(value.a[i]) } } }
        }
        if (s.sync.n < n) table("stss", s.sync.n) { for (i in 0 until s.sync.n) writeInt(s.sync.a[i]) }
        val first = Ints(); val per = Ints(); val described = Ints()
        for (i in 0 until s.chunks.n) if (i == 0 || s.per.a[i] != s.per.a[i - 1] || s.described.a[i] != s.described.a[i - 1]) { first.add(i + 1); per.add(s.per.a[i]); described.add(s.described.a[i]) }
        table("stsc", first.n) { for (i in 0 until first.n) { writeInt(first.a[i]); writeInt(per.a[i]); writeInt(described.a[i]) } }
        box("stsz") { o.writeInt(0); o.writeInt(0); o.writeInt(n); for (i in 0 until n) o.writeInt(s.sizes.a[i]) }
        table("co64", s.chunks.n) { for (i in 0 until s.chunks.n) writeLong(s.chunks.a[i]) }
    }

    /** [a]'s first [n] values as (how many in a row, which). */
    private fun runs(a: IntArray, n: Int): Pair<Ints, Ints> {
        val count = Ints(); val value = Ints()
        for (i in 0 until n) if (i > 0 && a[i] == a[i - 1]) count.a[count.n - 1]++ else { count.add(1); value.add(a[i]) }
        return count to value
    }
}
