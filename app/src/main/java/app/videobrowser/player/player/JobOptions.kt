package app.videobrowser.player.player

/**
 * 🎛 How a save asked for from VB Desk is made (docs/ROADMAP-5.md §9.2), as it goes over the wire:
 * `{"size":1080,"quality":"standard","gif":false}`. Plain Kotlin, shared by the phone and VB Desk
 * so both read the same words; each side reads the JSON itself and hands the fields to [of].
 */
data class JobOptions(val size: Int = DEFAULT.size, val quality: Int = DEFAULT.quality, val gif: Boolean = DEFAULT.gif) {
    /** The word for [quality] on the wire. */
    val qualityWord: String get() = QUALITIES.entries.first { it.value == quality }.key

    /** As the phone's own save takes it: 2160 is its "as filmed, up to 4K" ([ExportPlan.Options.size] 0). */
    fun toExport(): ExportPlan.Options = ExportPlan.Options(if (size == 2160) 0 else size, quality, gif)

    /** The saved picture's size for a first part shown at [w]×[h] (never bigger than it, even numbers). */
    fun outputSize(w: Int, h: Int): Pair<Int, Int> {
        if (gif) return ExportPlan.gifSize(w, h, quality)
        val (long, short) = limits(if (quality == ExportPlan.SOURCE) 2160 else size)
        return ExportPlan.outputSize(w, h, long, short)
    }

    companion object {
        private val DEFAULT = ExportPlan.Options()

        /** The short sides that may be asked for. */
        val SIZES = listOf(480, 720, 1080, 1440, 2160)

        /** The words for the qualities, and what they mean here. */
        val QUALITIES = linkedMapOf(
            "source" to ExportPlan.SOURCE, "high" to ExportPlan.HIGH, "standard" to ExportPlan.STANDARD, "small" to ExportPlan.SMALL,
        )

        /** The box (longer side, shorter side) for a [size]. */
        fun limits(size: Int): Pair<Int, Int> = when (size) {
            480 -> 854 to 480
            720 -> 1280 to 720
            1440 -> 2560 to 1440
            2160 -> 3840 to 2160
            else -> 1920 to 1080
        }

        /**
         * The options from the fields as sent (null: missing, so the phone's default), or null when
         * the size or the quality isn't one of these (`400 bad_request`).
         */
        fun of(size: Int?, quality: String?, gif: Boolean?): JobOptions? {
            if (size != null && size !in SIZES) return null
            val q = if (quality == null) DEFAULT.quality else QUALITIES[quality] ?: return null
            return JobOptions(size ?: DEFAULT.size, q, gif ?: DEFAULT.gif)
        }
    }
}
