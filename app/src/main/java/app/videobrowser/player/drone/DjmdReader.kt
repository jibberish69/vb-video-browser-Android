package app.videobrowser.player.drone

/**
 * 🛩 The flight data newer DJI drones put inside the video itself, in a `djmd` track (docs/ROADMAP-5.md
 * §6.3, source 3). **Experimental:** DJI doesn't say what is where in it, and it differs by
 * model, so nothing is read unless the model is in [KNOWN], and a model is added there only once files
 * from the owner's own drone pass as test fixtures. None is yet: every such track is left alone.
 */
object DjmdReader {
    /** Where one model keeps its figures: each a path of protobuf field numbers from the top of a sample. */
    class Layout(val lat: IntArray, val lon: IntArray, val height: IntArray? = null, val pitch: IntArray? = null, val radians: Boolean = false)

    /** By the name of the model's own description, as its first sample gives it (`dvtm_….proto`). */
    val KNOWN: Map<String, Layout> = emptyMap()

    private val MODEL = Regex("dvtm_[A-Za-z0-9_]{1,48}\\.proto")

    /** The model named in a track's first sample, or null. */
    fun model(sample: ByteArray): String? = MODEL.find(String(sample, 0, minOf(sample.size, 4096), Charsets.ISO_8859_1))?.value

    /** Two samples a second, or null: no such track, a model not known, or nothing in it. */
    fun read(mp4: Mp4Boxes, known: Map<String, Layout> = KNOWN, stop: () -> Boolean = { false }): List<FlightSample>? {
        val t = mp4.djmd?.takeIf { known.isNotEmpty() } ?: return null
        var layout: Layout? = null
        val out = ArrayList<FlightSample>()
        mp4.samples(t, SrtParser.STEP_MS) { ms, b ->
            val l = layout ?: model(b)?.let { known[it] }?.also { layout = it }
            if (l == null || stop() || ms >= SrtParser.MAX_MS || out.size >= FlightCodec.MAX_SAMPLES) false
            else { sample(ms, b, l)?.let { if (out.isEmpty() || it.t > out.last().t) out += it }; true }
        }
        return out.takeIf { it.any { s -> s.hasFix } }
    }

    private fun sample(ms: Long, b: ByteArray, l: Layout): FlightSample? {
        fun angle(p: IntArray) = Proto.number(b, p)?.let { if (l.radians) Math.toDegrees(it) else it }
        val at = FlightSample.place(angle(l.lat) ?: Double.NaN, angle(l.lon) ?: Double.NaN)
        val s = FlightSample(ms, at?.first ?: FlightSample.NONE, at?.second ?: FlightSample.NONE,
            FlightSample.number(l.height?.let { Proto.number(b, it) }, 10, 3_000.0), pitch = FlightSample.number(l.pitch?.let { Proto.number(b, it) }, 10, 180.0))
        return s.takeIf { it.hasFix || it.height != FlightSample.NONE }
    }

    /** Protobuf's wire format, just enough to find one number. */
    internal object Proto {
        /** The first number at [path] (a varint, float or double), or null. */
        fun number(b: ByteArray, path: IntArray): Double? {
            var from = 0
            var to = b.size
            for ((depth, want) in path.withIndex()) {
                val last = depth == path.lastIndex
                var at = from
                var found = false
                while (at < to) {
                    val (key, a) = varint(b, at, to) ?: return null
                    val field = (key ushr 3).toInt()
                    when ((key and 7).toInt()) {
                        0 -> {
                            val (v, n) = varint(b, a, to) ?: return null
                            if (field == want) return if (last) v.toDouble() else null
                            at = n
                        }
                        1 -> {
                            if (to - a < 8) return null
                            if (field == want) return if (last) Double.fromBits(little(b, a, 8)).takeIf { it.isFinite() } else null
                            at = a + 8
                        }
                        5 -> {
                            if (to - a < 4) return null
                            if (field == want) return if (last) Float.fromBits(little(b, a, 4).toInt()).toDouble().takeIf { it.isFinite() } else null
                            at = a + 4
                        }
                        2 -> {
                            val (n, s) = varint(b, a, to) ?: return null
                            if (n < 0 || n > to - s) return null
                            if (field == want) { if (last) return null; from = s; to = s + n.toInt(); found = true; break }
                            at = s + n.toInt()
                        }
                        else -> return null
                    }
                }
                if (!found) return null
            }
            return null
        }

        private fun little(b: ByteArray, at: Int, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
            return v
        }

        /** A varint and where it ends; null when it doesn't. */
        private fun varint(b: ByteArray, from: Int, to: Int): Pair<Long, Int>? {
            var v = 0L
            for (i in 0 until 10) {
                if (from + i >= to) return null
                val x = b[from + i].toInt()
                v = v or ((x and 0x7F).toLong() shl (7 * i))
                if (x >= 0) return v to from + i + 1
            }
            return null
        }
    }
}
