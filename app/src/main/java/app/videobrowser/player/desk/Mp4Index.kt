package app.videobrowser.player.desk

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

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
 * What the file says is never trusted with memory: its index is read where it is, and what is kept
 * of it is bounded for all tracks together ([MAX_SAMPLES], [MAX_INDEX], [MAX_BOXES]) and by the
 * file's own size. Ten hours of video at 60 frames a second, or six at 120, both with sound, fit.
 *
 * Plain Java, tested on the computer against ffmpeg's own files.
 */
object Mp4Index {
    /** What the file says of itself. */
    class Info(val durationMs: Long, val width: Int, val height: Int)

    /**
     * Checks [f] and, when it's fragmented, gives it one index. Null: it is not a whole MP4 with a
     * picture, or not one this can look through; it is then as it came. The only whole files that
     * stay without an index are the ones [Unindexed] names. The new index is read back and held against
     * the samples ([check]) before the file counts as good. Throws an [java.io.IOException] when it
     * can't be read or written (no room, say). Only for a file nobody else has open.
     */
    fun finish(f: File): Info? = try {
        RandomAccessFile(f, "rw").use(::finish)
    } catch (e: java.io.IOException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun finish(r: RandomAccessFile): Info {
        val before = read(r)
        if (!before.fragmented) return before.info()
        // Every sample is looked at here: anything wrong with one, and the file is refused.
        val samples = samples(r, before)
        val end = r.length()
        try {
            Out(r, end).run { movie(before, samples); flush() }
            r.fd.sync()
            r.seek(before.moov.start)
            r.write(ByteBuffer.allocate(16).putInt(1).putInt(MDAT).putLong(end - before.moov.start).array())
            r.fd.sync()
            val after = read(r)
            check(before, samples, after)
            return after.info()
        } catch (e: Throwable) {
            // As it was: the old header, and nothing after the old end.
            r.seek(before.moov.start); r.write(before.head)
            r.setLength(end); r.fd.sync()
            if (e is Unindexed) return before.info(samples)
            throw e
        }
    }

    /**
     * What was written, read back as a player reads it: every track shows from the same moment, for as
     * long as its samples say, and has all of them. Whatever shape a file had, it is refused otherwise.
     */
    private fun check(before: Read, samples: Map<Int, Samples>, after: Read) {
        need(!after.fragmented && after.tracks.size == before.tracks.size, "still in pieces")
        for ((was, now) in before.tracks.zip(after.tracks)) {
            val s = samples.getValue(was.id)
            val a = edits(before, was); val b = edits(after, now)
            val (n, end) = timed(after, now)
            need(now.id == was.id && n == s.n.toLong() && end == s.end(), "not the same samples")
            need(b?.delay == a?.delay && b?.start == a?.start, "shown at another time")
            if (a == null || b == null || s.n == 0) continue
            need(end > a.start && now.timescale > 0 && now.timescale == was.timescale, "nothing to show")
            // What of the edit's length there is something for, in the track's own time.
            val shown = minOf(units(b.length, now.timescale, after.scale), end - b.start)
            need(shown == s.end() - a.start, "not shown to its end")
        }
    }

    /** How many samples the tables of an ordinary track name, and when the last of them is over. */
    private fun timed(f: Read, t: Track): Pair<Long, Long> {
        val b = f.b
        val stbl = boxes(b, boxes(b, boxes(b, boxes(b, t.box, f.left).one("mdia"), f.left).one("minf"), f.left).one("stbl"), f.left)
        /** The rows of a table of (how many, which), one sample after another. */
        class Rows(box: Box?) {
            private var at = box?.let { it.body.toInt() + 8 } ?: 0
            private var rows = box?.let { b.getInt(it.body.toInt() + 4).also { n -> need(n >= 0 && n * 8L <= it.end - it.body - 8, "bad table") } } ?: 0
            private var many = 0
            private var value = 0
            fun more(): Boolean {
                while (many == 0) { if (rows-- <= 0) return false; many = b.getInt(at); value = b.getInt(at + 4); at += 8; need(many >= 0, "bad table") }
                return true
            }
            fun next(): Int { need(more(), "bad table"); many--; return value }
        }
        val durations = Rows(stbl.one("stts")); val shifts = stbl.maybe("ctts")?.let(::Rows)
        val count = b.getInt(stbl.one("stsz").body.toInt() + 8)
        var at = 0L; var end = 0L; var n = 0L
        while (n <= count && durations.more()) {
            val d = durations.next()
            end = maxOf(end, at + d + if (shifts == null) 0 else shifts.next())
            at += d; n++
        }
        need(n == count.toLong() && shifts?.more() != true, "bad table")
        return n to end
    }

    /* ---------- the limits ---------- */

    /** Samples of all tracks together. */
    internal const val MAX_SAMPLES = 4_000_000
    /** Bytes of index read, the first one's and the fragments' together. */
    private const val MAX_INDEX = 128L shl 20
    /** One fragment's index (a few seconds of video). */
    private const val MAX_FRAGMENT = 16L shl 20
    /** Boxes looked at, at every depth. */
    private const val MAX_BOXES = 2_000_000
    /** Boxes directly inside one other: they are held as a list. */
    private const val MAX_INSIDE = 20_000
    private const val MAX_TRACKS = 64

    /** What may still be looked at of one file. */
    private class Left { var boxes = MAX_BOXES; var index = MAX_INDEX; var samples = MAX_SAMPLES; var media = 0L }

    /* ---------- reading ---------- */

    private fun type(s: String) = (s[0].code shl 24) or (s[1].code shl 16) or (s[2].code shl 8) or s[3].code
    private val MDAT = type("mdat"); private val MOOV = type("moov"); private val MOOF = type("moof")
    private val VIDE = type("vide"); private val SOUN = type("soun")

    private class Box(val type: Int, val start: Long, val body: Long, val end: Long)

    private class Track(val box: Box, val id: Int, val kind: Int, val timescale: Long, val duration: Long, val width: Int, val height: Int)

    /** [b]: the `moov` where it is in the file; its first 16 bytes are [head]. */
    private class Read(val moov: Box, val b: ByteBuffer, val inside: List<Box>, val head: ByteArray, val moofs: Longs, val fragmented: Boolean, val tracks: List<Track>, /** Movie time: units a second. */ val scale: Long, val movieMs: Long, val left: Left) {
        fun info(samples: Map<Int, Samples>? = null): Info = tracks.first { it.kind == VIDE }.let { v ->
            val units = samples?.get(v.id)?.next ?: v.duration
            Info(if (units > 0 && v.timescale > 0) maxOf(ms(units, v.timescale), movieMs) else movieMs, v.width, v.height)
        }
    }

    private class Bad(why: String) : Exception(why, null, false, false)

    /** Why a whole file, every sample of which was found, has no place for one index: it plays from its start, as it came. */
    internal enum class Why { STARTS_TOO_LATE, TOO_LONG_FOR_ITS_HEADER }
    private class Unindexed(why: Why) : Exception(why.name, null, false, false)

    private fun need(ok: Boolean, why: String) { if (!ok) throw Bad(why) }
    private fun ms(units: Long, scale: Long) = units / scale * 1000 + units % scale * 1000 / scale

    /** The headers of a file, a page at a time. */
    private class Pages(val r: RandomAccessFile, val length: Long) {
        private val page = ByteArray(4096)
        private val b = ByteBuffer.wrap(page)
        private var from = 0L
        private var have = 0
        /** Where in the buffer the [n] bytes at [at] are. */
        fun at(at: Long, n: Int): Int {
            need(length - at >= n, "cut short")
            if (at < from || at + n > from + have) {
                have = minOf(page.size.toLong(), length - at).toInt()
                from = at
                r.seek(at); r.readFully(page, 0, have)
            }
            return (at - from).toInt()
        }
        fun int(i: Int) = b.getInt(i)
        fun long(i: Int) = b.getLong(i)
    }

    private fun read(r: RandomAccessFile): Read {
        val left = Left()
        val length = r.length()
        var moov: Box? = null
        var media = false
        val moofs = Longs()
        // The boxes of the whole file: each inside it, the last ending exactly at its end.
        val pages = Pages(r, length)
        var at = 0L
        while (at < length) {
            need(--left.boxes >= 0, "too many boxes")
            val h = pages.at(at, 8)
            val size32 = pages.int(h).toLong() and 0xFFFFFFFFL
            val type = pages.int(h + 4)
            val head = if (size32 == 1L) 16 else 8
            val size = when (size32) { 1L -> pages.long(pages.at(at, 16) + 8); 0L -> length - at; else -> size32 }
            need(size >= head && size <= length - at, "cut short")
            when (type) {
                MOOV -> { need(moov == null, "two indexes"); moov = Box(type, at, at + head, at + size) }
                MOOF -> { moofs.add(at); moofs.add(at + head); moofs.add(at + size) }
                MDAT -> media = true
            }
            at += size
        }
        val m = moov ?: throw Bad("no moov")
        val n = m.end - m.start
        left.index -= n
        need(n >= 16 && left.index >= 0, "an index too big")
        val b = r.channel.map(FileChannel.MapMode.READ_ONLY, m.start, n)
        val inside = boxes(b, (m.body - m.start).toInt(), n.toInt(), left)
        val fragmented = inside.any { it.type == type("mvex") } && moofs.n > 0
        val mvhd = inside.one("mvhd")
        val v = mvhd.body.toInt()
        val (scale, movie) = if (version(b, mvhd) == 1) u32(b, v + 20) to b.getLong(v + 24) else u32(b, v + 12) to u32(b, v + 16)
        val traks = inside.filter { it.type == type("trak") }
        need(traks.size <= MAX_TRACKS, "too many tracks")
        val tracks = traks.map { track(b, it, fragmented, length, left) }
        need(tracks.any { it.kind == VIDE }, "no picture")
        need(fragmented || media, "no pictures")
        return Read(m, b, inside, ByteArray(16) { b.get(it) }, moofs, fragmented, tracks, scale, if (scale > 0 && movie in 0 until (1L shl 50)) ms(movie, scale) else 0, left)
    }

    /** The boxes inside [b] from [from] to [to]. */
    private fun boxes(b: ByteBuffer, from: Int, to: Int, left: Left): List<Box> {
        val out = ArrayList<Box>()
        var at = from
        while (at < to) {
            // Some writers end a container with four zero bytes.
            if (to - at < 8) break
            need(--left.boxes >= 0 && out.size < MAX_INSIDE, "too many boxes")
            val size = u32(b, at)
            val (n, head) = if (size == 1L) { need(to - at >= 16, "bad box"); b.getLong(at + 8) to 16 } else (if (size == 0L) (to - at).toLong() else size) to 8
            need(n >= head && n <= to - at, "bad box")
            out += Box(b.getInt(at + 4), at.toLong(), (at + head).toLong(), at + n)
            at += n.toInt()
        }
        return out
    }
    private fun boxes(b: ByteBuffer, box: Box, left: Left) = boxes(b, box.body.toInt(), box.end.toInt(), left)
    private fun List<Box>.maybe(name: String): Box? = type(name).let { t -> firstOrNull { it.type == t } }
    private fun List<Box>.one(name: String): Box = maybe(name) ?: throw Bad("no $name")
    private fun version(b: ByteBuffer, box: Box) = b.get(box.body.toInt()).toInt() and 0xFF
    private fun u32(b: ByteBuffer, at: Int) = b.getInt(at).toLong() and 0xFFFFFFFFL

    /** One track of a file [length] bytes long: not [fragmented], its samples must all lie inside it (and there must be some). */
    private fun track(b: ByteBuffer, trak: Box, fragmented: Boolean, length: Long, left: Left): Track {
        val kids = boxes(b, trak, left)
        val tkhd = kids.one("tkhd")
        val t = tkhd.body.toInt()
        val id = b.getInt(t + if (version(b, tkhd) == 1) 20 else 12)
        val dims = tkhd.end.toInt() - 8
        need(dims - 36 >= t, "bad track")
        var w = b.getInt(dims) ushr 16; var h = b.getInt(dims + 4) ushr 16
        // The matrix turns the picture on its side.
        if (b.getInt(dims - 36) == 0 && b.getInt(dims - 32) != 0) { val x = w; w = h; h = x }
        val mdia = boxes(b, kids.one("mdia"), left)
        val mdhd = mdia.one("mdhd")
        val m = mdhd.body.toInt()
        val (scale, duration) = if (version(b, mdhd) == 1) u32(b, m + 20) to b.getLong(m + 24) else u32(b, m + 12) to u32(b, m + 16)
        val kind = b.getInt(mdia.one("hdlr").body.toInt() + 8)
        val stbl = boxes(b, boxes(b, mdia.one("minf"), left).one("stbl"), left)
        stbl.one("stsd")
        // Pictures both here and in fragments: VB Desk never writes such a file, and one index would lose some.
        if (fragmented) need(stbl.maybe("stsz")?.let { b.getInt(it.body.toInt() + 8) } ?: 0 == 0, "two kinds in one")
        else if (kind == VIDE || kind == SOUN) inside(b, stbl, length, kind == VIDE)
        return Track(trak, id, kind, scale, if (duration in 1 until (1L shl 50) && duration != 0xFFFFFFFFL) duration else 0, w, h)
    }

    /** What a track shows: from [start] in its own time, for [length] in the movie's (0: to its end), after waiting for [delay]. */
    private class Edits(val delay: Long, val start: Long, val length: Long, val box: Box)

    /**
     * The edit list of [t], null when it has none. Only waiting and then one stretch at normal speed
     * is something this can carry over exactly; any other list, and the file is refused.
     */
    private fun edits(f: Read, t: Track): Edits? {
        val b = f.b
        val edts = boxes(b, t.box, f.left).filter { it.type == type("edts") }
        if (edts.isEmpty()) return null
        val x = boxes(b, edts.single(), f.left).filter { it.type == type("elst") }.also { need(edts.size == 1 && it.size <= 1, "two edit lists") }.firstOrNull() ?: return null
        val wide = version(b, x) == 1
        val each = if (wide) 20 else 12
        val n = b.getInt(x.body.toInt() + 4)
        need(n >= 0 && n.toLong() * each <= x.end - x.body - 8, "bad edit list")
        if (n == 0) return null
        var delay = 0L
        for (i in 0 until n) {
            val a = x.body.toInt() + 8 + i * each
            val length = if (wide) b.getLong(a) else u32(b, a)
            val start = if (wide) b.getLong(a + 8) else b.getInt(a + 4).toLong()
            need(length in 0 until (1L shl 50) && b.getInt(a + each - 4) == 0x10000, "an edit of another kind")
            if (i == n - 1) { need(start in 0 until (1L shl 50), "an edit of another kind"); return Edits(delay, start, length, x) }
            need(start == -1L, "more than one stretch")
            delay += length
            need(delay < 1L shl 50, "bad edit list")
        }
        return null
    }

    /** [n] of time counted [from] a second, counted [to] a second: rounded up. */
    private fun units(n: Long, to: Long, from: Long): Long { need(from > 0, "no clock"); return Math.addExact(Math.multiplyExact(n / from, to), (n % from * to + from - 1) / from) }

    /** Every sample of a track is inside a file [length] bytes long. */
    private fun inside(b: ByteBuffer, stbl: List<Box>, length: Long, some: Boolean) {
        val sizes = stbl.one("stsz"); val stsz = sizes.body.toInt()
        val fixed = u32(b, stsz + 4); val count = b.getInt(stsz + 8)
        need(count >= 0 && (count > 0 || !some), "no samples")
        val stsc = stbl.one("stsc"); val runs = b.getInt(stsc.body.toInt() + 4)
        val wide = stbl.maybe("co64") != null
        val stco = stbl.one(if (wide) "co64" else "stco"); val chunks = b.getInt(stco.body.toInt() + 4)
        need(runs >= 0 && chunks in 0 until Int.MAX_VALUE && runs * 12L <= stsc.end - stsc.body - 8 && chunks.toLong() * (if (wide) 8 else 4) <= stco.end - stco.body - 8, "bad table")
        need(fixed != 0L || count * 4L <= sizes.end - sizes.body - 12, "bad table")
        var sample = 0L
        for (i in 0 until runs) {
            val at = stsc.body.toInt() + 8 + i * 12
            val first = b.getInt(at); val per = b.getInt(at + 4)
            val until = if (i + 1 < runs) b.getInt(at + 12) else chunks + 1
            need(first >= 1 && until >= first && until <= chunks + 1 && per > 0, "bad table")
            for (c in first until until) {
                val o = stco.body.toInt() + 8 + (c - 1) * if (wide) 8 else 4
                val pos = if (wide) b.getLong(o) else u32(b, o)
                need(pos in 0..length && sample + per <= count, "bad table")
                val n = if (fixed != 0L) fixed * per else { var n = 0L; for (s in 0 until per) n += u32(b, stsz + 12 + (sample.toInt() + s) * 4); n }
                need(n <= length - pos, "cut short")
                sample += per
            }
        }
        need(sample == count.toLong(), "bad table")
    }

    /* ---------- the samples of a fragmented file ---------- */

    /** A long list of numbers, never copied while it grows. */
    private class Ints {
        private val blocks = ArrayList<IntArray>(); var n = 0; private set
        fun add(v: Int) { if (n % BLOCK == 0) blocks.add(IntArray(BLOCK)); blocks[n / BLOCK][n % BLOCK] = v; n++ }
        operator fun get(i: Int) = blocks[i / BLOCK][i % BLOCK]
        operator fun set(i: Int, v: Int) { blocks[i / BLOCK][i % BLOCK] = v }
    }
    private class Longs {
        private val high = Ints(); private val low = Ints(); val n get() = low.n
        fun add(v: Long) { high.add((v ushr 32).toInt()); low.add(v.toInt()) }
        operator fun get(i: Int) = (high[i].toLong() shl 32) or (low[i].toLong() and 0xFFFFFFFFL)
    }
    private const val BLOCK = 2048

    /** What the fragments say of one track, put end to end. */
    private class Samples(val description: Int, val duration: Long, val size: Long, val flags: Int) {
        val durations = Ints()
        /** Each one's size, with [ALONE] when it can be shown without another. */
        private val sizes = Ints()
        val n get() = sizes.n
        /** Offsets from its time: none are kept while every one is 0. */
        private val shifts = Ints()
        /** Samples that need another one. */
        var leaning = 0; private set
        /** One chunk per run: where it is, how many samples, which description. */
        val chunks = Longs(); val per = Ints(); val described = Ints()
        /** When its first sample starts, and where the next one would. */
        var first = -1L; var next = 0L
        /** Samples with an offset before their time (version 1 tables). */
        var negative = false; private set

        fun add(duration: Int, size: Int, alone: Boolean, shift: Int) {
            if (shift != 0) { while (shifts.n < n) shifts.add(0); shifts.add(shift); if (shift < 0) negative = true } else if (shifts.n > 0) shifts.add(0)
            durations.add(duration); sizes.add(if (alone) size or ALONE else size)
            if (!alone) leaning++
            next += duration
        }
        fun size(i: Int) = sizes[i] and ALONE.inv()
        fun alone(i: Int) = sizes[i] < 0
        fun shift(i: Int) = if (shifts.n == 0) 0 else shifts[i]
        val shifted get() = shifts.n > 0
        /** When the last one shown is over. (Pictures out of order: later than [next].) */
        fun end(): Long {
            var at = maxOf(first, 0); var end = 0L
            for (i in 0 until n) { end = maxOf(end, at + shift(i) + durations[i]); at += durations[i] }
            return end
        }
    }
    private const val ALONE = Int.MIN_VALUE

    private fun samples(r: RandomAccessFile, f: Read): Map<Int, Samples> {
        need(f.tracks.distinctBy { it.id }.size == f.tracks.size, "two tracks with one name")
        val tracks = HashMap<Int, Samples>()
        for (x in boxes(f.b, f.inside.one("mvex"), f.left).filter { it.type == type("trex") }) {
            val a = x.body.toInt() + 4
            tracks[f.b.getInt(a)] = Samples(f.b.getInt(a + 4), u32(f.b, a + 8), u32(f.b, a + 12), f.b.getInt(a + 16))
            need(tracks.size <= MAX_TRACKS, "too many tracks")
        }
        val length = r.length()
        var bytes = ByteArray(0)
        for (i in 0 until f.moofs.n step 3) {
            val start = f.moofs[i]
            val n = f.moofs[i + 2] - start
            f.left.index -= n
            need(n <= MAX_FRAGMENT && f.left.index >= 0, "an index too big")
            if (bytes.size < n) bytes = ByteArray(maxOf(n.toInt(), minOf(bytes.size * 2, MAX_FRAGMENT.toInt())))
            r.seek(start); r.readFully(bytes, 0, n.toInt())
            val b = ByteBuffer.wrap(bytes, 0, n.toInt())
            boxes(b, (f.moofs[i + 1] - start).toInt(), n.toInt(), f.left).filter { it.type == type("traf") }.forEachIndexed { k, traf -> fragment(b, traf, start, k == 0, tracks, length, f.left) }
        }
        for (t in f.tracks) need((tracks[t.id] ?: throw Bad("a track with no defaults")).n > 0 || t.kind != VIDE, "no pictures")
        return tracks
    }

    private fun fragment(b: ByteBuffer, traf: Box, moof: Long, firstTrack: Boolean, tracks: Map<Int, Samples>, length: Long, left: Left) {
        val kids = boxes(b, traf, left)
        val h = kids.one("tfhd").body.toInt()
        val flags = b.getInt(h) and 0xFFFFFF
        val t = tracks[b.getInt(h + 4)] ?: throw Bad("an unknown track")
        var at = h + 8
        val base = if (flags and 0x1 != 0) b.getLong(at).also { at += 8 } else { need(flags and 0x20000 != 0 || firstTrack, "no start"); moof }
        need(base in 0..length, "cut short")
        val described = if (flags and 0x2 != 0) b.getInt(at).also { at += 4 } else t.description
        val duration = if (flags and 0x8 != 0) u32(b, at).also { at += 4 } else t.duration
        val size = if (flags and 0x10 != 0) u32(b, at).also { at += 4 } else t.size
        val usual = if (flags and 0x20 != 0) b.getInt(at).also { at += 4 } else t.flags
        kids.maybe("tfdt")?.let { d ->
            val a = d.body.toInt()
            val start = if (version(b, d) == 1) b.getLong(a + 4) else u32(b, a + 4)
            need(start in 0 until (1L shl 50), "bad time")
            if (t.first < 0) { t.first = start; t.next = start }
            else if (start != t.next) {
                need(t.n > 0, "times out of order")
                // The last sample before it lasts until this one: a gap, or a length guessed a little off.
                val last = t.durations[t.n - 1] + (start - t.next)
                need(last in 0..Int.MAX_VALUE, "times out of order")
                t.durations[t.n - 1] = last.toInt()
                t.next = start
            }
        }
        if (t.first < 0) t.first = 0
        var pos = -1L
        for (run in kids) {
            if (run.type != type("trun")) continue
            var a = run.body.toInt()
            val rf = b.getInt(a) and 0xFFFFFF
            val signed = version(b, run) == 1
            val count = b.getInt(a + 4)
            a += 8
            if (rf and 0x1 != 0) { pos = base + b.getInt(a); a += 4 }
            need(pos in 0..length && count >= 0, "no start")
            val first = if (rf and 0x4 != 0) b.getInt(a).also { a += 4 } else null
            val each = (if (rf and 0x100 != 0) 4 else 0) + (if (rf and 0x200 != 0) 4 else 0) + (if (rf and 0x400 != 0) 4 else 0) + (if (rf and 0x800 != 0) 4 else 0)
            need(count.toLong() * each <= run.end - a, "bad table")
            if (count == 0) continue
            // A run that names no sizes says how many in four bytes: never more than the file has bytes for.
            need(rf and 0x200 != 0 || (size > 0 && count <= (length - pos) / size), "cut short")
            left.samples -= count
            need(left.samples >= 0, "too long")
            t.chunks.add(pos); t.per.add(count); t.described.add(described)
            val was = pos
            for (i in 0 until count) {
                val d = if (rf and 0x100 != 0) u32(b, a).also { a += 4 } else duration
                val n = if (rf and 0x200 != 0) u32(b, a).also { a += 4 } else size
                val fl = if (rf and 0x400 != 0) b.getInt(a).also { a += 4 } else if (i == 0 && first != null) first else usual
                val shift = if (rf and 0x800 != 0) b.getInt(a).also { a += 4 } else 0
                need(d <= Int.MAX_VALUE && n <= Int.MAX_VALUE && (signed || shift >= 0), "bad sample")
                t.add(d.toInt(), n.toInt(), fl and 0x10000 == 0, shift)
                pos += n
            }
            need(pos <= length, "cut short")
            // No byte is two samples': together they are never more than the file.
            left.media += pos - was
            need(left.media <= length, "samples twice")
        }
    }

    /* ---------- one index for it ---------- */

    /** Boxes written from [start] on, a box's size put in once it is known; nothing is held but one buffer. */
    private class Out(private val r: RandomAccessFile, start: Long) {
        private val buf = ByteBuffer.allocate(64 * 1024)
        private var from = start
        val at get() = from + buf.position()
        private fun room(n: Int) { if (buf.remaining() < n) flush() }
        fun int(v: Int) { room(4); buf.putInt(v) }
        fun long(v: Long) { room(8); buf.putLong(v) }
        fun flush() { r.seek(from); r.write(buf.array(), 0, buf.position()); from += buf.position(); buf.clear() }
        fun patch(where: Long, v: ByteArray) { flush(); r.seek(where); r.write(v) }
        fun patch(where: Long, v: Int) = patch(where, ByteBuffer.allocate(4).putInt(v).array())
        inline fun box(name: String, body: Out.() -> Unit) {
            val start = at
            int(0); int(type(name))
            body()
            need(at - start <= Int.MAX_VALUE, "an index too big")
            patch(start, (at - start).toInt())
        }
        fun raw(b: ByteBuffer, box: Box) {
            var i = box.start.toInt()
            while (i < box.end) { room(1); val n = minOf(buf.remaining(), box.end.toInt() - i); for (k in 0 until n) buf.put(b.get(i + k)); i += n }
        }
        /** A whole box with its duration, at [v0] (32 bits) or [v1] (64) into its body, set to [length]. */
        fun timed(b: ByteBuffer, box: Box, v0: Int, v1: Int, length: Long) {
            val wide = version(b, box) == 1
            val into = box.body - box.start + if (wide) v1 else v0
            need(into + (if (wide) 8 else 4) <= box.end - box.start, "bad box")
            if (!wide && length >= 0xFFFFFFFFL) throw Unindexed(Why.TOO_LONG_FOR_ITS_HEADER)
            val start = at
            raw(b, box)
            patch(start + into, if (wide) ByteBuffer.allocate(8).putLong(length).array() else ByteBuffer.allocate(4).putInt(length.toInt()).array())
        }
        /** A table whose [rows] say how many they are. */
        inline fun table(name: String, flags: Int = 0, rows: Out.() -> Int) = box(name) {
            int(flags)
            val count = at
            int(0)
            patch(count, rows())
        }
        /** The first [n] values [of] gives, as (how many in a row, which). */
        inline fun runs(n: Int, of: (Int) -> Int): Int {
            var rows = 0; var many = 0; var value = 0
            for (i in 0 until n) {
                val v = of(i)
                if (many > 0 && v == value) { many++; continue }
                if (many > 0) { int(many); int(value); rows++ }
                many = 1; value = v
            }
            if (many > 0) { int(many); int(value); rows++ }
            return rows
        }
    }

    private fun Out.movie(f: Read, samples: Map<Int, Samples>) {
        val b = f.b
        val mvhd = f.inside.one("mvhd")
        val scale = u32(b, mvhd.body.toInt() + if (version(b, mvhd) == 1) 20 else 12)
        need(scale > 0, "no clock")
        val edits = f.tracks.associateWith { edits(f, it) }
        /** How long the one stretch of [t] is: to the end of its samples, which is what a length of 0 says in a file in pieces. */
        fun stretch(t: Track, e: Edits): Long = samples.getValue(t.id).let { s ->
            if (s.n == 0) return e.length
            val rest = s.end() - e.start
            need(rest > 0, "nothing to show")
            units(rest, scale, t.timescale).also { need(e.length == 0L || e.length == it, "an edit that ends early") }
        }
        fun length(t: Track) = edits.getValue(t)?.let { it.delay + stretch(t, it) } ?: if (t.timescale > 0) units(samples.getValue(t.id).next, scale, t.timescale) else 0L
        box("moov") {
            for (x in f.inside) when (x.type) {
                type("mvex") -> {}
                type("mvhd") -> timed(b, x, 16, 24, f.tracks.maxOf(::length))
                type("trak") -> f.tracks.first { it.box === x }.let { t -> box("trak") { trak(f, x, samples.getValue(t.id), length(t), edits.getValue(t)?.let { it to stretch(t, it) }) } }
                else -> raw(b, x)
            }
        }
    }

    private fun Out.trak(f: Read, trak: Box, s: Samples, movieLength: Long, edit: Pair<Edits, Long>?) {
        val b = f.b
        for (x in boxes(b, trak, f.left)) when (x.type) {
            type("tkhd") -> timed(b, x, 20, 28, movieLength)
            type("edts") -> if (edit != null) box("edts") { edits(b, edit.first, edit.second) }
            type("mdia") -> box("mdia") {
                for (y in boxes(b, x, f.left)) when (y.type) {
                    type("mdhd") -> timed(b, y, 16, 24, s.next)
                    type("minf") -> box("minf") {
                        for (z in boxes(b, y, f.left)) if (z.type != type("stbl")) raw(b, z) else box("stbl") {
                            for (o in boxes(b, z, f.left)) if (o.type !in OWN) raw(b, o)
                            tables(s)
                        }
                    }
                    else -> raw(b, y)
                }
            }
            else -> raw(b, x)
        }
    }

    /** The list [e] with its one stretch [length] long, in 64 bits when 32 can't say it. */
    private fun Out.edits(b: ByteBuffer, e: Edits, length: Long) = box("elst") {
        val at = e.box.body.toInt()
        val was = version(b, e.box) == 1
        val n = b.getInt(at + 4)
        val wide = was || length > 0xFFFFFFFFL
        int(if (wide) 1 shl 24 else 0); int(n)
        for (i in 0 until n) {
            val a = at + 8 + i * if (was) 20 else 12
            val time = if (i == n - 1) length else if (was) b.getLong(a) else u32(b, a)
            val start = if (was) b.getLong(a + 8) else b.getInt(a + 4).toLong()
            if (wide) { long(time); long(start) } else { int(time.toInt()); int(start.toInt()) }
            int(0x10000)
        }
    }

    private val OWN = setOf("stts", "ctts", "stss", "stsc", "stsz", "stz2", "stco", "co64").mapTo(HashSet(), ::type)

    private fun Out.tables(s: Samples) {
        val n = s.n
        table("stts") { runs(n) { s.durations[it] } }
        // A track that starts late (the sound's lead-in): its samples are shown that much later, as before.
        if (s.first > Int.MAX_VALUE / 2) throw Unindexed(Why.STARTS_TOO_LATE)
        val late = maxOf(s.first, 0).toInt()
        if (late > 0 || s.shifted) table("ctts", if (s.negative) 1 shl 24 else 0) { runs(n) { Math.addExact(s.shift(it), late) } }
        if (s.leaning > 0) table("stss") { for (i in 0 until n) if (s.alone(i)) int(i + 1); n - s.leaning }
        table("stsc") {
            var rows = 0
            for (i in 0 until s.chunks.n) if (i == 0 || s.per[i] != s.per[i - 1] || s.described[i] != s.described[i - 1]) { int(i + 1); int(s.per[i]); int(s.described[i]); rows++ }
            rows
        }
        box("stsz") { int(0); int(0); int(n); for (i in 0 until n) int(s.size(i)) }
        table("co64") { for (i in 0 until s.chunks.n) long(s.chunks[i]); s.chunks.n }
    }
}
