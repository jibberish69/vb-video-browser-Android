package app.videobrowser.player.edits

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.ExportPlan
import java.io.File

/**
 * ⬇ Same as source: makes the file by copying the videos' picture and sound as they are, without
 * making them anew, so it takes seconds and looks exactly like the videos.
 *
 * A video can only be cut cleanly at a keyframe (a picture complete in itself; phones film about one
 * a second). One part keeps its exact start: Media3 makes anew only the moment up to its first
 * keyframe and copies the rest. Several parts are joined as they are, each starting at its video's
 * keyframe at or before the start chosen ([Plan.shiftMs] says how much earlier at most); their ends
 * are kept. Use from the main thread, like [Exporter].
 */
@OptIn(UnstableApi::class)
class Copier(private val context: Context) : Maker {
    /**
     * A part to copy, in microseconds of its video. [atKeyframe]: [startUs] was moved to a keyframe
     * (several parts), so Media3 copies it from there instead of making it anew.
     */
    class Piece(val uri: String, val startUs: Long, val endUs: Long, val atKeyframe: Boolean = false)

    /**
     * What a copy is made of, worked out from the files ([plan]): the pieces, whether they have sound,
     * and how far the starts moved back to keyframes at most; or [why] it can't be copied.
     */
    class Plan(val pieces: List<Piece>, val sound: Boolean, val shiftMs: Long, val why: String? = null) {
        val ok: Boolean get() = why == null && pieces.isNotEmpty()
    }

    private var transformer: Transformer? = null
    private val holder = ProgressHolder()

    fun start(plan: Plan, out: File, listener: Exporter.Listener) {
        out.parentFile?.mkdirs()
        out.delete()
        val t = Transformer.Builder(context)
            // One part: its start kept exactly, by making anew only the moment up to its first keyframe.
            .experimentalSetTrimOptimizationEnabled(plan.pieces.size == 1)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    listener.onDone(exportResult)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    out.delete()
                    listener.onError("${exportException.errorCodeName} (${exportException.message ?: "no details"})")
                }
            })
            .build()
        transformer = t
        t.start(composition(plan), out.path)
    }

    /**
     * 🔄 [ref] turned [degrees] clockwise for good, copied as it is: Media3 only changes the file's
     * turn setting (a quarter turn needs nothing redrawn), so it takes seconds and loses nothing.
     */
    fun startTurned(ref: app.videobrowser.player.data.VideoRef, degrees: Int, out: File, listener: Exporter.Listener) {
        out.parentFile?.mkdirs()
        out.delete()
        val t = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    listener.onDone(exportResult)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    out.delete()
                    listener.onError("${exportException.errorCodeName} (${exportException.message ?: "no details"})")
                }
            })
            .build()
        transformer = t
        t.start(turned(ref, degrees), out.path)
    }

    internal fun turned(ref: app.videobrowser.player.data.VideoRef, degrees: Int): Composition {
        // Media3 turns counterclockwise; VB Player's turns are clockwise.
        val turn = androidx.media3.effect.ScaleAndRotateTransformation.Builder().setRotationDegrees(-degrees.toFloat()).build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.parse(ref.uri)))
            .setEffects(androidx.media3.transformer.Effects(emptyList(), listOf(turn))).build()
        return Composition.Builder(EditedMediaItemSequence.Builder(item).build()).build()
    }

    override fun progress(): Int {
        val t = transformer ?: return -1
        return if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress else -1
    }

    override fun cancel() {
        transformer?.cancel()
        transformer = null
    }

    internal fun composition(plan: Plan): Composition {
        val items = plan.pieces.map { p ->
            val media = MediaItem.Builder()
                .setUri(Uri.parse(p.uri))
                .setClippingConfiguration(
                    // Media3 makes anew any part that starts after 0 unless told it starts on a keyframe.
                    MediaItem.ClippingConfiguration.Builder().setStartPositionUs(p.startUs).setEndPositionUs(p.endUs)
                        .setStartsAtKeyFrame(p.atKeyframe).build(),
                )
                .build()
            // No effects at all: anything to redraw would mean making the picture anew.
            EditedMediaItem.Builder(media).build()
        }
        val types = if (plan.sound) setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO) else setOf(C.TRACK_TYPE_VIDEO)
        val sequence = EditedMediaItemSequence.Builder(types).addItems(items).build()
        // The pieces' picture and sound are copied as they are (their formats were checked to match).
        // HDR stays HDR: nothing is made anew.
        return Composition.Builder(sequence).setTransmuxVideo(true).setTransmuxAudio(plan.sound).build()
    }

    companion object {
        /**
         * Whether [parts] (with [fadeMs] between them) can be copied, and how: reads each video's
         * formats and keyframes, so not on the main thread. Several parts must come from videos of
         * the same format (as one phone films them), with sound in all or none.
         */
        fun plan(context: Context, parts: List<EditPart>, fadeMs: Long, looks: Map<String, app.videobrowser.player.data.Look>? = null): Plan {
            if (parts.any { it.clipCaptions.isNotEmpty() } || !ExportPlan.copyable(parts, fadeMs) { (looks?.get(it.key) ?: Store.look(it.key)).isPlain }) {
                return Plan(emptyList(), false, 0, "something in it is redrawn (a speed, zoom, turn or fade)")
            }
            val single = parts.size == 1
            val kinds = HashSet<String>()
            var sound = false
            val keyframes = HashMap<Pair<String, Long>, Long>()
            for ((uri, here) in parts.groupBy { it.video.uri }) {
                val starts = if (single) emptyList() else here.map { it.start * 1000 }.distinct()
                val read = read(context, uri, starts) ?: return Plan(emptyList(), false, 0, "a video in it can't be read")
                kinds += read.kind
                sound = read.sound
                read.keyframes.forEach { (at, k) -> keyframes[uri to at] = k }
            }
            if (kinds.size > 1) return Plan(emptyList(), false, 0, "its videos were filmed in different formats")
            var shiftUs = 0L
            val pieces = parts.map { p ->
                val startUs = p.start * 1000
                val endUs = maxOf(p.end, p.start + EditPlan.MIN_PART_MS) * 1000
                val from = if (single) startUs else keyframes[p.video.uri to startUs] ?: startUs
                shiftUs = maxOf(shiftUs, startUs - from)
                Piece(p.video.uri, from, endUs, atKeyframe = !single)
            }
            return Plan(pieces, sound, shiftUs / 1000)
        }

        private class Read(val kind: String, val sound: Boolean, val keyframes: Map<Long, Long>)

        /**
         * A video's format (what must match for its picture and sound to be joined with another's
         * as they are), whether it has sound, and the keyframe at or before each of [startsUs].
         */
        private fun read(context: Context, uri: String, startsUs: List<Long>): Read? = runCatching {
            val x = MediaExtractorCompat(context)
            try {
                x.setDataSource(context, Uri.parse(uri), null)
                var video = -1
                var audio = -1
                for (i in 0 until x.trackCount) {
                    val mime = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("video/") && video < 0) video = i
                    if (mime.startsWith("audio/") && audio < 0) audio = i
                }
                if (video < 0) return@runCatching null
                val kind = describe(x.getTrackFormat(video)) + " / " + (audio.takeIf { it >= 0 }?.let { describe(x.getTrackFormat(it)) } ?: "no sound")
                // Media3's own reading of the file, so these are the keyframes the copy will start at.
                x.selectTrack(video)
                val keyframes = startsUs.associateWith { at ->
                    x.seekTo(at, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                    val t = x.sampleTime
                    // Before the first picture: from the start asked (nothing comes before it).
                    if (t in 0..at) t else at
                }
                Read(kind, audio >= 0, keyframes)
            } finally {
                runCatching { x.release() }
            }
        }.getOrNull()

        /** A track's format as text: its kind, size and turn, and its decoder set-up bytes. */
        private fun describe(f: MediaFormat): String {
            fun int(key: String) = if (f.containsKey(key)) f.getInteger(key).toString() else "-"
            fun bytes(key: String) = f.getByteBuffer(key)?.let { b ->
                val d = b.duplicate().apply { rewind() }
                ByteArray(d.remaining()).also { d.get(it) }.joinToString("") { "%02x".format(it) }
            } ?: "-"
            return listOf(
                f.getString(MediaFormat.KEY_MIME).orEmpty(), int(MediaFormat.KEY_WIDTH), int(MediaFormat.KEY_HEIGHT),
                int("rotation-degrees"), int(MediaFormat.KEY_SAMPLE_RATE), int(MediaFormat.KEY_CHANNEL_COUNT),
                bytes("csd-0"), bytes("csd-1"), bytes("csd-2"),
            ).joinToString(",")
        }
    }
}
