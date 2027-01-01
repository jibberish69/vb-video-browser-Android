package app.videobrowser.player.drone

import kotlin.math.min

/** Bytes read from anywhere in a file: how many (at least 1), or -1 at its end. */
interface ByteSource {
    val size: Long
    fun read(at: Long, into: ByteArray, offset: Int, length: Int): Int
}

/**
 * 🛩 As much of an MP4 as drone videos need (docs/ROADMAP-5.md §6.3): its tracks' kinds (is there a
 * `djmd` one?), when it was filmed, where (`©xyz`), and where a data track's samples are.
 *
 * The file is anyone's: every size is checked against the box around it, the number of boxes, the
 * depth and every table are limited, and what doesn't add up ends the reading with what was found before.
 */
class Mp4Boxes private constructor(private val src: ByteSource) {
    /** One track: [handler] ("vide", "soun", "meta"...) and its first sample entry's [format] ("hvc1", "djmd"...). */
    class Track {
        var handler = ""; internal set
        var format = ""; internal set
        var timescale = 0L; internal set
        internal var stts: LongRange? = null
        internal var stsc: LongRange? = null
        internal var stsz: LongRange? = null
        internal var stco: LongRange? = null
        internal var co64 = false
    }

    val tracks = ArrayList<Track>()
    /** When it was filmed, as the camera's clock said (Unix time; 0: not said). */
    var createdMs = 0L; private set
    var durationMs = 0L; private set
    /** Where it was filmed, in 1e-7 degrees. */
    var place: Pair<Int, Int>? = null; private set

    val djmd: Track? get() = tracks.firstOrNull { it.format == "djmd" }

    private var boxes = 0

    /* ---------- reading ---------- */

    private val page = ByteArray(8 * 1024)
    private var pageAt = -1L
    private var pageLen = 0

    private fun byte(at: Long): Int {
        if (at < 0 || at >= src.size) throw Broken()
        if (pageAt < 0 || at < pageAt || at >= pageAt + pageLen) {
            pageAt = -1
            val n = src.read(at, page, 0, page.size)
            if (n <= 0) throw Broken()
            pageAt = at; pageLen = n
        }
        return page[(at - pageAt).toInt()].toInt() and 0xFF
    }

    private fun u16(at: Long) = byte(at) shl 8 or byte(at + 1)
    private fun u32(at: Long) = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
    private fun u64(at: Long): Long = (u32(at) shl 32) or u32(at + 4)
    private fun code(at: Long) = String(CharArray(4) { byte(at + it).toChar() })

    /** The file isn't what it says. */
    private class Broken : Exception() { override fun fillInStackTrace() = this }

    /** Each box in [from] until [to]: its kind, and where its contents start and end. */
    private inline fun each(from: Long, to: Long, f: (String, Long, Long) -> Unit) {
        var at = from
        while (to - at >= 8) {
            if (++boxes > MAX_BOXES) throw Broken()
            var size = u32(at)
            val kind = code(at + 4)
            var head = 8L
            if (size == 1L) { if (to - at < 16) throw Broken(); size = u64(at + 8); head = 16 }
            else if (size == 0L) size = to - at
            if (size < head || size > to - at) throw Broken()
            f(kind, at + head, at + size)
            at += size
        }
    }

    private fun top() = each(0, src.size) { kind, a, b -> if (kind == "moov") moov(a, b) }

    private fun moov(from: Long, to: Long) = each(from, to) { kind, a, b ->
        when (kind) {
            "mvhd" -> {
                val v1 = byte(a) == 1
                val made = if (v1) u64(a + 4) else u32(a + 4)
                val scale = u32(if (v1) a + 20 else a + 12)
                val length = if (v1) u64(a + 24) else u32(a + 16)
                // Seconds since 1904.
                createdMs = if (made in MAC_EPOCH + 1..MAC_EPOCH + 10_000_000_000L) (made - MAC_EPOCH) * 1000 else 0
                durationMs = if (scale > 0 && length in 0..Long.MAX_VALUE / 1000) length * 1000 / scale else 0
            }
            "trak" -> if (tracks.size < MAX_TRACKS) Track().let { tracks += it; trak(it, a, b, 0) }
            "udta" -> udta(a, b)
        }
    }

    private fun trak(t: Track, from: Long, to: Long, depth: Int) {
        each(from, to) { kind, a, b ->
            when (kind) {
                "mdia", "minf", "stbl" -> if (depth < 4) trak(t, a, b, depth + 1)
                "mdhd" -> t.timescale = u32(if (byte(a) == 1) a + 20 else a + 12)
                "hdlr" -> if (t.handler.isEmpty()) t.handler = code(a + 8)
                "stsd" -> if (b - a >= 16 && u32(a + 4) > 0) t.format = code(a + 12)
                "stts" -> t.stts = a until b
                "stsc" -> t.stsc = a until b
                "stsz" -> t.stsz = a until b
                "stco" -> { t.stco = a until b; t.co64 = false }
                "co64" -> { t.stco = a until b; t.co64 = true }
            }
        }
    }

    private fun udta(from: Long, to: Long) = each(from, to) { kind, a, b ->
        if (kind == "\u00a9xyz" && b - a >= 4) {
            val n = min(u16(a).toLong(), b - a - 4).toInt()
            if (n in 1..128) place = iso6709(String(CharArray(n) { byte(a + 4 + it).toChar() }))
        }
    }

    /* ---------- a data track's samples ---------- */

    /**
     * Calls [each] with a sample of [t] and its time, about every [everyMs], until it answers false.
     * Samples over [MAX_SAMPLE] bytes are passed over. False when the tables don't add up.
     */
    fun samples(t: Track, everyMs: Long, each: (Long, ByteArray) -> Boolean): Boolean = try {
        read(t, everyMs, each)
        true
    } catch (_: Broken) { false }

    private fun read(t: Track, everyMs: Long, each: (Long, ByteArray) -> Boolean) {
        val stts = t.stts ?: throw Broken()
        val stsc = t.stsc ?: throw Broken()
        val stsz = t.stsz ?: throw Broken()
        val stco = t.stco ?: throw Broken()
        if (t.timescale <= 0) throw Broken()
        /** How many entries a table has, checked against the room it has for them. */
        fun entries(r: LongRange, at: Long, head: Int, each: Int): Int {
            if (r.last + 1 - r.first < head) throw Broken()
            val n = u32(at)
            if (n > MAX_ENTRIES || n * each > r.last + 1 - r.first - head) throw Broken()
            return n.toInt()
        }
        val times = entries(stts, stts.first + 4, 8, 8)
        val runs = entries(stsc, stsc.first + 4, 8, 12)
        val fixed = u32(stsz.first + 4)
        val total = if (fixed > 0) u32(stsz.first + 8).also { if (it > MAX_ENTRIES) throw Broken() }.toInt() else entries(stsz, stsz.first + 8, 12, 4)
        val chunkSize = if (t.co64) 8 else 4
        val chunks = entries(stco, stco.first + 4, 8, chunkSize)
        if (runs == 0 || times == 0) return
        var sample = 0
        var time = 0L
        var timeRow = 0
        var timeLeft = u32(stts.first + 8)
        var next = 0L
        var run = 0
        for (chunk in 1..chunks) {
            while (run + 1 < runs && u32(stsc.first + 8 + (run + 1) * 12L) <= chunk) run++
            val per = u32(stsc.first + 8 + run * 12L + 4)
            var at = (stco.first + 8 + (chunk - 1L) * chunkSize).let { if (t.co64) u64(it) else u32(it) }
            for (k in 0 until per) {
                if (sample >= total) return
                val size = if (fixed > 0) fixed else u32(stsz.first + 12 + sample * 4L)
                val ms = time * 1000 / t.timescale
                if (ms >= next && size in 1..MAX_SAMPLE.toLong()) {
                    if (at < 0 || at > src.size - size) throw Broken()
                    if (!each(ms, bytes(at, size.toInt()))) return
                    next = ms - ms % everyMs + everyMs
                }
                at += size
                sample++
                while (timeLeft == 0L) { if (++timeRow >= times) return; timeLeft = u32(stts.first + 8 + timeRow * 8L) }
                time += u32(stts.first + 8 + timeRow * 8L + 4)
                timeLeft--
                if (time > MAX_TIME) throw Broken()
            }
        }
    }

    private fun bytes(at: Long, n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = src.read(at + got, out, got, n - got)
            if (r <= 0) throw Broken()
            got += r
        }
        return out
    }

    companion object {
        private const val MAX_BOXES = 20_000
        private const val MAX_TRACKS = 32
        private const val MAX_ENTRIES = 4_000_000L
        const val MAX_SAMPLE = 256 * 1024
        private const val MAX_TIME = Long.MAX_VALUE / 2000
        private const val MAC_EPOCH = 2_082_844_800L

        /** What [src] says of itself; what came before a part that doesn't add up stands. */
        fun read(src: ByteSource): Mp4Boxes = Mp4Boxes(src).apply { try { top() } catch (_: Broken) {} }

        private val ISO = Regex("^([+-]\\d{1,6}(?:\\.\\d{1,10})?)([+-]\\d{1,7}(?:\\.\\d{1,10})?)")

        /** "+47.1234+008.1234/" (ISO 6709: degrees, or degrees with minutes, or with seconds too) in 1e-7 degrees. Degrees alone may lack their zeros ("+8.1234"), as Android itself writes them. */
        fun iso6709(s: String): Pair<Int, Int>? {
            val m = ISO.find(s.trim()) ?: return null
            fun degrees(v: String, deg: Int): Double? {
                val whole = v.drop(1).substringBefore('.')
                val rest = v.substringAfter('.', "").let { if (it.isEmpty()) "" else ".$it" }
                val d = whole.take(deg).toDouble()
                val out = when (whole.length) {
                    in 1..deg -> (whole + rest).toDouble()
                    deg + 2 -> d + (whole.drop(deg) + rest).toDouble() / 60
                    deg + 4 -> d + whole.substring(deg, deg + 2).toDouble() / 60 + (whole.drop(deg + 2) + rest).toDouble() / 3600
                    else -> return null
                }
                return if (v[0] == '-') -out else out
            }
            return FlightSample.place(degrees(m.groupValues[1], 2) ?: return null, degrees(m.groupValues[2], 3) ?: return null)
        }
    }
}
