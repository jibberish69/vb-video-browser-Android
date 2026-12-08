package app.videobrowser.player.edits

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import java.util.Collections
import kotlin.math.floor

/**
 * Shared composition clock. Compile once from the accepted edit snapshot and use
 * this same plan for video, audio, caption preview, seeks and MP4 export.
 *
 * Constant-speed durations follow Media3 1.9.4 SpeedProviderUtil: floor(sourceUs / speed).
 * Saved authoring values stay in milliseconds; derived render values use microseconds.
 * The timing plan never changes saved authoring timestamps.
 */
internal class EditRenderPlan private constructor(
    val edit: Edit,
    val spans: List<PartSpan>,
    val totalUs: Long,
    val requestedBlendUs: Long,
) {
    /** UI label conversion only. Never add these rounded values to place later parts. */
    val durationMs: Long get() = totalUs / 1_000L + if (totalUs % 1_000L == 0L) 0L else 1L

    /** The last whole-millisecond seek position strictly inside this composition. */
    val seekMaxMs: Long get() = if (totalUs == 0L) 0L else (totalUs - 1L) / 1_000L

    data class PartSpan(
        val index: Int,
        val part: EditPart,
        val startUs: Long,
        val durationUs: Long,
        val endUs: Long,
        val overlapInUs: Long,
        val overlapOutUs: Long,
    ) {
        /** Video/audio blend envelope at an output-time offset within this part. */
        fun blendWeightAtLocalUs(localUs: Long): Float {
            if (localUs < 0 || localUs >= durationUs) return 0f
            val rise = if (overlapInUs > 0) localUs.toDouble() / overlapInUs else 1.0
            val fall = if (overlapOutUs > 0) (durationUs - localUs).toDouble() / overlapOutUs else 1.0
            return minOf(rise, fall).coerceIn(0.0, 1.0).toFloat()
        }

        /** Map a source boundary inside this part to its output boundary, inclusive at end. */
        fun mapSourceMsToOutputUs(sourceMs: Long): Long {
            require(sourceMs in part.start..part.end) { "Source boundary is outside part $index" }
            val offsetUs = CaptionClock.msToUs(sourceMs - part.start, "source offset")
            val outputOffsetUs = CaptionClock.scaleUs(offsetUs, part.speed).coerceIn(0, durationUs)
            return CaptionClock.add(startUs, outputOffsetUs, "mapped source boundary")
        }
    }

    companion object {
        fun compile(edit: Edit): EditRenderPlan {
            require(edit.fadeMs in 0L..2_000L) { "Transition must be between 0 and 2000 ms" }
            val savedParts = immutableList(edit.parts.mapIndexed { index, part ->
                require(part.start >= 0 && part.end > part.start) { "Invalid source range at part $index" }
                // Validate absolute source coordinates as well as differences before arithmetic.
                CaptionClock.msToUs(part.start, "part $index source start")
                CaptionClock.msToUs(part.end, "part $index source end")
                require(part.end - part.start >= 200) { "Part $index is shorter than 200 ms" }
                require(part.speed.isFinite() && part.speed in 0.1f..16f) { "Invalid speed at part $index" }
                part.copy(clipCaptions = immutableList(part.clipCaptions))
            })
            val snapshot = edit.copy(
                parts = savedParts,
                layers = edit.layers.copy(captions = immutableList(edit.layers.captions)),
            )
            val blendUs = if (snapshot.blend) CaptionClock.msToUs(snapshot.fadeMs, "blend") else 0L
            val durations = savedParts.map { part ->
                CaptionClock.scaleUs(CaptionClock.msToUs(part.end - part.start, "part length"), part.speed)
            }
            val overlaps = durations.mapIndexed { index, duration ->
                if (index == 0) 0L else minOf(blendUs, durations[index - 1] / 2, duration / 2)
            }
            var previousEndUs = 0L
            val spans = savedParts.mapIndexed { index, part ->
                val startUs = previousEndUs - overlaps[index]
                check(startUs >= 0) { "Invalid overlap at part $index" }
                val endUs = CaptionClock.add(startUs, durations[index], "timeline duration")
                previousEndUs = endUs
                PartSpan(
                    index = index,
                    part = part,
                    startUs = startUs,
                    durationUs = durations[index],
                    endUs = endUs,
                    overlapInUs = overlaps[index],
                    overlapOutUs = overlaps.getOrElse(index + 1) { 0L },
                )
            }
            return EditRenderPlan(snapshot, immutableList(spans), previousEndUs, blendUs)
        }
    }
}

/** Checked conversions reject corrupt/unrepresentable input instead of saturating timestamps. */
internal object CaptionClock {
    fun msToUs(ms: Long, label: String): Long {
        require(ms >= 0) { "$label must not be negative" }
        return try {
            Math.multiplyExact(ms, 1_000L)
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("$label overflows microseconds", error)
        }
    }

    fun scaleUs(sourceUs: Long, speed: Float): Long {
        require(sourceUs >= 0) { "Source offset must not be negative" }
        require(speed.isFinite() && speed in 0.1f..16f) { "Invalid playback speed" }
        val scaled = floor(sourceUs.toDouble() / speed.toDouble())
        // Long.MAX_VALUE.toDouble() rounds to 2^63, which cannot be represented as a Long.
        require(scaled.isFinite() && scaled >= 0 && scaled < Long.MAX_VALUE.toDouble()) {
            "Speed-adjusted duration overflows microseconds"
        }
        return scaled.toLong()
    }

    fun add(a: Long, b: Long, label: String): Long = try {
        Math.addExact(a, b)
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("$label overflows microseconds", error)
    }
}

/** Copy at the boundary: a caller's mutable authoring list cannot change an accepted plan. */
internal fun <T> immutableList(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))
