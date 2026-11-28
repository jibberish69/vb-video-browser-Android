package app.videobrowser.player.player

import java.io.OutputStream

/**
 * 🖼 Writes a GIF that loops forever, one picture at a time ([add], then [finish]). Each picture
 * gets its own 256 colours, picked from its own pixels ([GifPalette]), so nothing is kept between
 * pictures and long ones need no more memory than short ones.
 */
class GifEncoder(private val out: OutputStream, private val width: Int, private val height: Int) {
    private var started = false

    /** One picture, [argb] row by row ([width]×[height]), shown for [delayCs] hundredths of a second. */
    fun add(argb: IntArray, delayCs: Int) {
        require(argb.size == width * height) { "a picture of ${argb.size} pixels for $width×$height" }
        if (!started) header()
        val (palette, index) = GifPalette.quantize(argb)
        // Graphic control: shown for delayCs, then left in place under the next one; no see-through colour.
        out.write(0x21); out.write(0xF9); out.write(4); out.write(0x04); short(delayCs.coerceIn(2, 65535)); out.write(0); out.write(0)
        // The picture, the whole width and height, with its own table of 256 colours.
        out.write(0x2C); short(0); short(0); short(width); short(height); out.write(0x87)
        for (i in 0 until 256) {
            val c = if (i < palette.size) palette[i] else 0
            out.write(c shr 16 and 0xFF); out.write(c shr 8 and 0xFF); out.write(c and 0xFF)
        }
        Lzw.write(index, out)
    }

    fun finish() {
        if (!started) header()
        out.write(0x3B)
        out.flush()
    }

    private fun header() {
        started = true
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        short(width); short(height)
        // No colour table for the whole file (each picture has its own); 8 bits of colour.
        out.write(0x70); out.write(0); out.write(0)
        // Loops forever.
        out.write(0x21); out.write(0xFF); out.write(11); out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(3); out.write(1); short(0); out.write(0)
    }

    private fun short(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF) }
}

/** The 256 colours for a picture: median cut over its colours (5 bits each of red, green and blue). */
internal object GifPalette {
    private const val BUCKETS = 32768

    private fun key(p: Int) = (p shr 9 and 0x7C00) or (p shr 6 and 0x3E0) or (p shr 3 and 0x1F)
    private fun part(key: Int, ch: Int) = key shr (10 - 5 * ch) and 31

    /** The colours (RGB, at most 256) and, for each pixel, which of them it is. */
    fun quantize(argb: IntArray): Pair<IntArray, ByteArray> {
        val count = IntArray(BUCKETS)
        val r = IntArray(BUCKETS); val g = IntArray(BUCKETS); val b = IntArray(BUCKETS)
        for (p in argb) {
            val k = key(p)
            count[k]++
            r[k] += p shr 16 and 0xFF; g[k] += p shr 8 and 0xFF; b[k] += p and 0xFF
        }
        var used = 0
        for (c in count) if (c > 0) used++
        val colours = IntArray(used)
        var n = 0
        for (k in 0 until BUCKETS) if (count[k] > 0) colours[n++] = k
        // Boxes of colours: the one spread widest (by how much of the picture it covers) is cut in two
        // where half its pixels are on each side, until there are 256 or none can be cut.
        class Box(val keys: IntArray) {
            var score = 0L
            var ch = 0
            init {
                if (this.keys.size > 1) {
                    var pixels = 0L
                    for (k in this.keys) pixels += count[k]
                    for (c in 0..2) {
                        var lo = 31; var hi = 0
                        for (k in this.keys) { val v = part(k, c); if (v < lo) lo = v; if (v > hi) hi = v }
                        val sc = (hi - lo).toLong() * pixels
                        if (sc > score) { score = sc; ch = c }
                    }
                }
            }
        }
        val boxes = ArrayList<Box>().apply { if (colours.isNotEmpty()) add(Box(colours)) }
        while (boxes.size < 256) {
            var best = -1
            for (i in boxes.indices) if (boxes[i].score > 0 && (best < 0 || boxes[i].score > boxes[best].score)) best = i
            if (best < 0) break
            val ch = boxes[best].ch
            // Sorted by that colour: its value in the high bits, the colour itself below.
            val sorted = IntArray(boxes[best].keys.size) { (part(boxes[best].keys[it], ch) shl 15) or boxes[best].keys[it] }
            sorted.sort()
            for (i in sorted.indices) sorted[i] = sorted[i] and 0x7FFF
            var total = 0L
            for (k in sorted) total += count[k]
            var acc = 0L
            var cut = 1
            for (i in sorted.indices) {
                acc += count[sorted[i]]
                if (acc * 2 >= total) { cut = (i + 1).coerceIn(1, sorted.size - 1); break }
            }
            boxes[best] = Box(sorted.copyOfRange(0, cut))
            boxes += Box(sorted.copyOfRange(cut, sorted.size))
        }
        // Each box's colour: the average of the pixels in it.
        val palette = IntArray(boxes.size)
        val which = IntArray(BUCKETS)
        for ((i, box) in boxes.withIndex()) {
            var c = 0L; var sr = 0L; var sg = 0L; var sb = 0L
            for (k in box.keys) { c += count[k]; sr += r[k]; sg += g[k]; sb += b[k]; which[k] = i }
            palette[i] = if (c > 0) ((sr / c).toInt() shl 16) or ((sg / c).toInt() shl 8) or (sb / c).toInt() else 0
        }
        val index = ByteArray(argb.size)
        for (i in argb.indices) index[i] = which[key(argb[i])].toByte()
        return palette to index
    }
}

/** GIF's LZW compression of a picture's colour numbers, in blocks of up to 255 bytes. */
internal object Lzw {
    private const val MIN = 8
    private const val MAX_CODES = 4096

    fun write(index: ByteArray, out: OutputStream) {
        out.write(MIN)
        val bits = Bits(out)
        val clear = 1 shl MIN
        val end = clear + 1
        var size = MIN + 1
        var next = end + 1
        val table = Table()
        bits.put(clear, size)
        if (index.isNotEmpty()) {
            var prefix = index[0].toInt() and 0xFF
            for (i in 1 until index.size) {
                val c = index[i].toInt() and 0xFF
                val found = table.get(prefix, c)
                if (found >= 0) { prefix = found; continue }
                bits.put(prefix, size)
                if (next < MAX_CODES) {
                    table.put(prefix, c, next++)
                    // The reader, one entry behind, widens as it reaches this many.
                    if (next > (1 shl size) && size < 12) size++
                } else {
                    // The table is full: start it again.
                    bits.put(clear, size)
                    table.clear()
                    size = MIN + 1
                    next = end + 1
                }
                prefix = c
            }
            bits.put(prefix, size)
            // The reader adds an entry for that last code too, and may widen before the end code.
            if (next == (1 shl size) && size < 12) size++
        }
        bits.put(end, size)
        bits.close()
        out.write(0)
    }

    /** Codes packed lowest bit first, written in blocks each led by its length. */
    private class Bits(private val out: OutputStream) {
        private var acc = 0L
        private var n = 0
        private val block = ByteArray(255)
        private var len = 0

        fun put(code: Int, size: Int) {
            acc = acc or (code.toLong() shl n)
            n += size
            while (n >= 8) { byte((acc and 0xFF).toInt()); acc = acc ushr 8; n -= 8 }
        }

        fun close() {
            if (n > 0) { byte((acc and 0xFF).toInt()); acc = 0; n = 0 }
            flush()
        }

        private fun byte(v: Int) {
            block[len++] = v.toByte()
            if (len == block.size) flush()
        }

        private fun flush() {
            if (len == 0) return
            out.write(len)
            out.write(block, 0, len)
            len = 0
        }
    }

    /** Strings seen so far: (the code of all but its last colour, its last colour) to its code. */
    private class Table {
        private val keys = IntArray(SIZE) { -1 }
        private val codes = IntArray(SIZE)

        private fun slot(k: Int) = (k * -0x61c88647) ushr (32 - BITS)

        fun get(prefix: Int, c: Int): Int {
            val k = (prefix shl 8) or c
            var i = slot(k)
            while (true) {
                val at = keys[i]
                if (at == -1) return -1
                if (at == k) return codes[i]
                i = (i + 1) and (SIZE - 1)
            }
        }

        fun put(prefix: Int, c: Int, code: Int) {
            val k = (prefix shl 8) or c
            var i = slot(k)
            while (keys[i] != -1) i = (i + 1) and (SIZE - 1)
            keys[i] = k
            codes[i] = code
        }

        fun clear() = keys.fill(-1)

        private companion object {
            const val BITS = 13
            const val SIZE = 1 shl BITS
        }
    }
}
