package app.videobrowser.player.edits

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.C
import androidx.media3.common.Metadata
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.XmpData
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.DefaultMuxer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.LookMath
import com.google.common.collect.ImmutableList
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 🗺 How every video VB Player makes here is written: as Media3 writes it, but without where it was filmed
 * (docs/ROADMAP-5.md §6.7). Media3 takes the place from the first video it's made from into the new file,
 * also when the picture is made anew. Android blanks it in what it hands an app that isn't let read
 * places, but not on Android 8 and 9, nor in a video from the PC or one VB Player keeps itself.
 */
@OptIn(UnstableApi::class)
internal fun mp4Transformer(context: Context): Transformer.Builder = Transformer.Builder(context).setMuxerFactory(NoPlaceMuxer.Factory())

/** Media3's own file writer, told nothing of the place: not the MP4's own box for it, nor a tag for one, nor an XMP packet (which can hold one). */
@OptIn(UnstableApi::class)
internal class NoPlaceMuxer(private val to: Muxer) : Muxer by to {
    class Factory(private val made: Muxer.Factory = DefaultMuxer.Factory()) : Muxer.Factory {
        override fun create(path: String): Muxer = NoPlaceMuxer(made.create(path))
        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> = made.getSupportedSampleMimeTypes(trackType)
        override fun supportsWritingNegativeTimestampsInEditList() = made.supportsWritingNegativeTimestampsInEditList()
    }

    override fun addMetadataEntry(metadataEntry: Metadata.Entry) { if (!tellsPlace(metadataEntry)) to.addMetadataEntry(metadataEntry) }

    private fun tellsPlace(e: Metadata.Entry) = when (e) {
        is Mp4LocationData, is XmpData -> true
        is MdtaMetadataEntry -> listOf("location", "gps", "latitude", "longitude").any { e.key.contains(it, ignoreCase = true) }
        else -> false
    }
}

/**
 * ⬇ Makes a video file from an edit with Media3's Transformer: each part clipped from its video,
 * at its speed and with its framing, every part fitted to one picture size, one after another,
 * as H.264 video and AAC sound in an MP4 (the kind every phone, TV and Google Drive plays).
 * Use from the main thread: Transformer reports there.
 */
/** Something making a file in the background: how far it has got (0–100, or −1), and a way to stop it. */
interface Maker {
    fun progress(): Int
    fun cancel()
}

@OptIn(UnstableApi::class)
class Exporter(private val context: Context) : Maker {
    interface Listener {
        fun onDone(result: ExportResult)
        fun onError(message: String)
    }

    private var transformer: Transformer? = null
    private var preparing: Thread? = null
    private var generation = 0
    private val main = Handler(Looper.getMainLooper())
    private val holder = ProgressHolder()

    /**
     * ⏱ The timeline as this file was made from it (set once its sources are read): a part that
     * ran past its file's real end ends there ([fitToFiles]). What the new file's clips, marks and
     * log go by ([ExportService]), as the file holds nothing past that end.
     */
    @Volatile internal var made: AcceptedRender? = null
        private set

    /**
     * Starts making [out] from [e], at [size] (from [ExportPlan.outputSize]); [bitrate]: bits a
     * second of picture asked of the encoder ([ExportPlan.videoBitrate]), 0 for its own choice.
     */
    fun start(e: Edit, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int = 0) {
        start(AcceptedRender.capture(e), size, out, listener, bitrate)
    }

    internal fun start(accepted: AcceptedRender, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int = 0) {
        out.parentFile?.mkdirs()
        out.delete()
        val attempt = ++generation
        made = null
        // Resolve every source off the UI thread. Newly known bounds must reject an impossible
        // saved cut/caption, and finite music must stop at the accepted composition's endpoint.
        preparing = Thread {
            val result = runCatching { prepareSources(accepted) }
            main.post {
                if (attempt != generation) return@post
                preparing = null
                result.onSuccess { prepared ->
                    made = prepared.accepted
                    val durations = prepared.sources.mapValues { it.value.durationMs }
                    var reported = false
                    val once = object : Listener {
                        override fun onDone(result: ExportResult) {
                            if (reported || attempt != generation) return
                            reported = true
                            listener.onDone(result)
                        }

                        override fun onError(message: String) {
                            if (reported || attempt != generation) return
                            reported = true
                            listener.onError(message)
                        }
                    }
                    try {
                        startPrepared(prepared.accepted, size, out, once, bitrate, durations)
                    } catch (_: Exception) {
                        // start() already returned before this callback. Invalid composition or
                        // encoder setup must finish the job, rather than escape the main looper.
                        if (!reported && attempt == generation) {
                            reported = true
                            val partial = transformer
                            transformer = null
                            runCatching { partial?.cancel() }
                            out.delete()
                            listener.onError("the video couldn't be prepared for export")
                        }
                    }
                }.onFailure {
                    listener.onError(if (it is PastEnd) it.message.orEmpty() else "a source file could not be read, or its saved cut/caption times exceed its duration")
                }
            }
        }.apply { name = "export-source-metadata"; start() }
    }

    private fun startPrepared(accepted: AcceptedRender, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int, sourceDurationsMs: Map<String, Long>) {
        val t = mp4Transformer(context)
            .apply {
                if (bitrate > 0) setEncoderFactory(
                    DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                        .build(),
                )
            }
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    listener.onDone(exportResult)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    out.delete()
                    listener.onError(explain(exportException))
                }
            })
            .build()
        transformer = t
        t.start(composition(accepted, size, sourceDurationsMs), out.path)
    }

    /** How far it has got, 0–100, or −1 while that isn't known. */
    override fun progress(): Int {
        val t = transformer ?: return -1
        return if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress else -1
    }

    override fun cancel() {
        ++generation
        preparing?.interrupt()
        preparing = null
        transformer?.cancel()
        transformer = null
    }

    internal fun composition(e: Edit, size: Pair<Int, Int>, sourceDurationsMs: Map<String, Long> = emptyMap(), preview: Boolean = false): Composition {
        return composition(AcceptedRender.capture(e), size, sourceDurationsMs, preview)
    }

    internal fun composition(accepted: AcceptedRender, size: Pair<Int, Int>, sourceDurationsMs: Map<String, Long> = emptyMap(), preview: Boolean = false): Composition {
        val e = accepted.edit
        require(e.parts.isNotEmpty()) { "The timeline is empty" }
        accepted.validateSourceDurations(sourceDurationsMs)
        if (e.blend && e.fadeMs > 0 && e.parts.size > 1) return blended(accepted, size, sourceDurationsMs, preview)
        val items = accepted.plan.spans.map { span ->
            val p = span.part
            item(p, size, span.index, e.parts.size, e.fadeMs, durationMs = sourceDurationsMs[p.video.uri],
                preview = preview, look = accepted.looks[p.video.key] ?: Look(), outputDurationUs = span.durationUs)
        }
        // Picture and sound, said up front (Media3 1.9): parts without sound get silence, so the
        // file has sound all the way through.
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(items)
            .build()
        return finishComposition(accepted, listOf(sequence), sourceDurationsMs).build()
    }

    /**
     * CompositionPlayer needs the duration of each complete source, before clipping or speed
     * changes. Transformer reads those itself. Resolve them off the UI thread, once per URI,
     * including the music: giving it the edit's length would loop the song at the wrong point.
     */
    internal fun preparePreview(e: Edit): () -> Composition {
        return preparePreview(AcceptedRender.capture(e))
    }

    internal fun preparePreview(given: AcceptedRender): () -> Composition {
        val prepared = prepareSources(given)
        val accepted = prepared.accepted
        val e = accepted.edit
        val sources = prepared.sources
        val first = e.parts.first().video
        val source = sources.getValue(first.uri)
        val shown = LookMath.shownSize(source.width, source.height, accepted.looks[first.key] ?: Look())
        val size = ExportPlan.outputSize(shown.first, shown.second, ExportPlan.Options(720, ExportPlan.STANDARD))
        val durations = sources.mapValues { it.value.durationMs }
        // Effects/audio processors belong to one player. A fresh graph after a blend seek gets
        // fresh instances while reusing the source metadata, including any PC network reads.
        return { composition(accepted, size, durations, preview = true) }
    }

    /** What a video is made of once its files are read: the timeline as the files allow it, and each file's length and size. */
    private class Prepared(val accepted: AcceptedRender, val sources: Map<String, SourceInfo>)

    private fun prepareSources(accepted: AcceptedRender): Prepared {
        val e = accepted.edit
        val uris = e.parts.map { it.video.uri } + listOfNotNull(e.layers.music.takeIf { it.isNotBlank() })
        val read = uris.distinct().associateWith { uri ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            readSource(context, uri).also { require(it.durationMs > 0) { "The source has no readable duration" } }
        }
        // ⏱ The file's header length can be a little short of what the player plays (1:37.000 read,
        // 1:37.290 played): a part ending in that last stretch, or within what the player measured,
        // plays to its end. One reaching further than that ends at the file's end (fitToFiles): a
        // length VB Player had short let it be saved, and here is where the file's real end is known.
        // A part reaching further than both is no proof the file is short: the header can be off by
        // more (VB Player measures only what plays in the player, and keeps it for this run when the
        // video has no record), so the file is read as Media3 plays it, the length Transformer makes.
        val byUri = e.parts.groupBy { it.video.uri }
        val sources = read.mapValues { (uri, info) ->
            val parts = byUri[uri] ?: return@mapValues info
            val reach = parts.maxOf { it.end }
            if (reach <= info.durationMs) return@mapValues info
            val measured = parts.maxOf { Store.knownLength(it.video) }
            if (reach - info.durationMs <= Store.LENGTH_SLACK_MS || reach <= measured) return@mapValues info.copy(durationMs = reach)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val played = runCatching { playedLengthMs(context, uri) }.getOrElse { if (it is InterruptedException) throw it else 0L }
            if (played <= info.durationMs) return@mapValues info
            // Known from here on, as if the player had measured it (its record and timelines' copies too).
            val ref = parts.first().video
            main.post { Store.learnLength(ref, played) }
            info.copy(durationMs = played)
        }
        val lengths = sources.mapValues { it.value.durationMs }
        val fitted = fitToFiles(e, lengths)
        val made = if (fitted === e) accepted else AcceptedRender.capture(fitted, accepted.looks)
        made.validateSourceDurations(lengths)
        return Prepared(made, sources)
    }

    internal fun previewComposition(e: Edit): Composition = preparePreview(e).invoke()

    /** The timeline as a file would be made from it here ([made]), its sources read as [start] reads them. Off the main thread. */
    internal fun madeFrom(accepted: AcceptedRender): AcceptedRender = prepareSources(accepted).accepted

    /**
     * 🔀 Parts blended one into the next: they overlap by the edit's fade time. The even parts go in
     * one sequence and the odd ones in another, each waiting (a gap) until its turn; Media3 lays
     * the first over the second, and the first's parts show as much as their blend weight says
     * (none in its gaps), so the second's come through as each blend goes on. The sound crossfades
     * with the same weights.
     */
    private fun blended(accepted: AcceptedRender, size: Pair<Int, Int>, sourceDurationsMs: Map<String, Long>, preview: Boolean): Composition {
        val plan = accepted.plan
        val sequences = (0..1).map { k ->
            val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            var atUs = 0L
            plan.spans.forEach { span ->
                if (span.index % 2 != k) return@forEach
                val p = span.part
                if (span.startUs > atUs) b.addGap(span.startUs - atUs)
                b.addItem(item(p, size, sound = BlendSound { ms -> span.blendWeightAtLocalUs(ms * 1000) },
                    durationMs = sourceDurationsMs[p.video.uri], preview = preview,
                    look = accepted.looks[p.video.key] ?: Look(), outputDurationUs = span.durationUs))
                atUs = span.endUs
            }
            if (plan.totalUs > atUs) b.addGap(plan.totalUs - atUs)
            b.build()
        }
        val places = object : androidx.media3.common.VideoCompositorSettings {
            override fun getOutputSize(inputSizes: List<androidx.media3.common.util.Size>) = androidx.media3.common.util.Size(size.first, size.second)

            override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): androidx.media3.common.OverlaySettings {
                if (inputId != 0) return androidx.media3.effect.StaticOverlaySettings.Builder().build()
                val span = plan.spans.firstOrNull { it.index % 2 == 0 && presentationTimeUs >= it.startUs && presentationTimeUs < it.endUs }
                val alpha = span?.blendWeightAtLocalUs(presentationTimeUs - span.startUs) ?: 0f
                return androidx.media3.effect.StaticOverlaySettings.Builder().setAlphaScale(alpha).build()
            }
        }
        return finishComposition(accepted, sequences, sourceDurationsMs).setVideoCompositorSettings(places).build()
    }

    private fun finishComposition(accepted: AcceptedRender, video: List<EditedMediaItemSequence>, sourceDurationsMs: Map<String, Long>): Composition.Builder {
        val layers = accepted.edit.layers
        val sequences = video.toMutableList()
        if (layers.music.isNotBlank()) {
            val durationMs = requireNotNull(sourceDurationsMs[layers.music]) { "Music duration must be prepared before building the composition" }
            require(durationMs > 0)
            val durationUs = CaptionClock.msToUs(durationMs, "music duration")
            var leftUs = accepted.plan.totalUs
            val music = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            while (leftUs > 0) {
                val takeUs = minOf(leftUs, durationUs)
                val media = MediaItem.Builder().setUri(layers.music)
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionUs(takeUs).build()).build()
                music.addItem(EditedMediaItem.Builder(media).setRemoveVideo(true).setDurationUs(durationUs)
                    .setEffects(Effects(listOf(BlendSound { layers.musicVolume }), emptyList())).build())
                leftUs -= takeUs
            }
            sequences += music.build()
        }
        return Composition.Builder(sequences).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).apply {
            if (layers.title.isNotBlank() || accepted.captions.cues.isNotEmpty()) {
                setEffects(Effects(emptyList(), listOf(androidx.media3.effect.OverlayEffect(listOf(TimelineText(layers.title, accepted.captions))))))
            }
        }
    }

    private fun item(p: EditPart, size: Pair<Int, Int>, index: Int = 0, count: Int = 1, fadeMs: Long = 0, sound: AudioProcessor? = null, durationMs: Long? = null, preview: Boolean = false, look: Look = Look(), outputDurationUs: Long): EditedMediaItem {
        val media = MediaItem.Builder()
            .setUri(Uri.parse(p.video.uri))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(p.start)
                    .setEndPositionMs(p.end)
                    .build(),
            )
            .build()
        val audio = ArrayList<AudioProcessor>()
        val video = ArrayList<Effect>()
        if (!preview && p.speed != 1f) {
            // This established export path avoids the 1.9.4 Transformer TimestampAdjustment
            // stall seen between speed-changing clips. CompositionPlayer needs setSpeed below.
            audio += SonicAudioProcessor().apply { setSpeed(p.speed); setPitch(1f) }
            video += SpeedChangeEffect(p.speed)
        }
        video += partPictureEffects(look, p.zoom)
        // Every part the same size: fitted in, with black bars if its shape differs from the first.
        video += Presentation.createForWidthAndHeight(size.first, size.second, Presentation.LAYOUT_SCALE_TO_FIT)
        sound?.let { audio += it }
        // 🔊 This part louder, quieter or silent.
        if (p.volume != 1f) audio += LevelSound { p.volume }
        // 🌗 Fades through black (and quiet) into and out of the parts next to it.
        if (fadeMs > 0 && count > 1) {
            // Gain/fade adapters sample milliseconds; placement remains in the shared us plan.
            val len = outputDurationUs / 1000 + if (outputDurationUs % 1000 > 0) 1 else 0
            video += FadeMatrix(index, count, len, fadeMs)
            audio += FadeSound(index, count, len, fadeMs)
        }
        return EditedMediaItem.Builder(media).apply {
            durationMs?.let { setDurationUs(it * 1000) }
            // CompositionPlayer rejects export's separate Sonic/SpeedChangeEffect pipelines.
            // Both adapters use the same source cuts and speed, with pitch-preserving audio.
            if (preview && p.speed != 1f) setSpeed(object : SpeedProvider {
                override fun getSpeed(timeUs: Long) = p.speed
                override fun getNextSpeedChangeTimeUs(timeUs: Long) = C.TIME_UNSET
            })
        }.setEffects(Effects(audio, video)).build()
    }

    private fun explain(e: ExportException): String = when (e.errorCode) {
        ExportException.ERROR_CODE_IO_FILE_NOT_FOUND, ExportException.ERROR_CODE_IO_NO_PERMISSION ->
            "a video in the edit can't be read (moved or deleted?)"
        ExportException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, ExportException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        ExportException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "a video from the PC couldn't be reached (is the PC on, and the phone on the home Wi-Fi?)"
        ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, ExportException.ERROR_CODE_DECODING_FAILED ->
            "this phone can't decode a video in the edit"
        ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED, ExportException.ERROR_CODE_ENCODING_FAILED ->
            "this phone's video encoder refused (try again with fewer apps open)"
        else -> "${e.errorCodeName} (${e.message ?: "no details"})"
    }

    /** A part that starts at or after the end of its file: nothing of it is there to make. Its message says which. */
    internal class PastEnd(message: String) : IllegalArgumentException(message)

    companion object {
        private data class SourceInfo(val durationMs: Long, val width: Int, val height: Int)

        /**
         * ⏱ How long Media3 plays the file at an address (its own reading of it, which the player
         * shows and Transformer makes), or 0 when it can't tell. Asked only for a part that reaches
         * further past the file's header length than [Store.LENGTH_SLACK_MS] and every length the
         * player measured. Tests replace it.
         */
        @Volatile internal var playedLengthMs: (Context, String) -> Long = ::readPlayedLength

        private fun readPlayedLength(context: Context, uri: String): Long = try {
            MetadataRetriever.Builder(context, MediaItem.fromUri(uri)).apply {
                if (uri.startsWith(app.videobrowser.player.data.VideoRef.STORED_SCHEME)) setMediaSourceFactory(app.videobrowser.player.data.MediaOpener.mediaSourceFactory(context))
            }.build().use { r ->
                val us = r.retrieveDurationUs().get(PLAYED_LENGTH_WAIT_S, TimeUnit.SECONDS)
                if (us == C.TIME_UNSET || us <= 0) 0L else us / 1000
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            0L
        }

        private const val PLAYED_LENGTH_WAIT_S = 15L

        /**
         * ⏱ [e] with each part that runs past its file's end ([lengthsMs], by address) ending there,
         * and its captions with it (one starting after it goes), or [e] itself when every part fits.
         * Only the times past the file's end change. A part starting at or after it (less than
         * [EditPlan.MIN_PART_MS] of it left) has nothing to make: [PastEnd], naming it.
         */
        internal fun fitToFiles(e: Edit, lengthsMs: Map<String, Long>): Edit {
            var changed = false
            val parts = e.parts.mapIndexed { i, p ->
                val length = lengthsMs[p.video.uri]?.takeIf { it > 0 } ?: return@mapIndexed p
                val reach = maxOf(p.end, p.clipCaptions.maxOfOrNull { it.sourceEndMs } ?: 0L)
                if (reach <= length) return@mapIndexed p
                if (length - p.start < EditPlan.MIN_PART_MS) throw PastEnd(
                    "part ${i + 1} starts at ${app.videobrowser.player.util.Format.exact(p.start)}, but its video ends at " +
                        "${app.videobrowser.player.util.Format.exact(length)}, so nothing of it can be made. Set that part earlier, then try again",
                )
                changed = true
                p.copy(
                    end = minOf(p.end, length),
                    clipCaptions = p.clipCaptions.filter { it.sourceStartMs < length }
                        .map { if (it.sourceEndMs > length) it.copy(sourceEndMs = length) else it },
                )
            }
            return if (changed) e.copy(parts = parts) else e
        }

        private fun readSource(context: Context, uri: String): SourceInfo {
            val r = MediaMetadataRetriever()
            return try {
                app.videobrowser.player.data.MediaOpener.setSource(r, context, uri)
                val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot == 90 || rot == 270) SourceInfo(duration, h, w) else SourceInfo(duration, w, h)
            } finally {
                runCatching { r.release() }
            }
        }

        /** The shown picture size of a video (turned upright as it plays), or 0×0 if it can't be read. */
        fun shownSize(context: Context, uri: String): Pair<Int, Int> {
            return try {
                readSource(context, uri).let { it.width to it.height }
            } catch (_: Exception) {
                0 to 0
            }
        }
    }
}

/**
 * 🌗 A part's picture fading to black at its ends ([EditPlan.fadeLevel]). Its time is counted from
 * its own first picture, whatever offset Media3 gives the part's pictures in the whole file.
 */
@OptIn(UnstableApi::class)
internal class FadeMatrix(private val index: Int, private val count: Int, private val lengthMs: Long, private val fadeMs: Long) : RgbMatrix {
    private var firstUs = Long.MIN_VALUE

    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        if (firstUs == Long.MIN_VALUE) firstUs = presentationTimeUs
        val l = EditPlan.fadeLevel(index, count, (presentationTimeUs - firstUs) / 1000, lengthMs, fadeMs)
        return floatArrayOf(l, 0f, 0f, 0f, 0f, l, 0f, 0f, 0f, 0f, l, 0f, 0f, 0f, 0f, 1f)
    }
}

/** 🔀 A blended part's sound, as loud as its blend weight says at each moment ([level], by ms into the part). */
@OptIn(UnstableApi::class)
internal class BlendSound(level: (Long) -> Float) : LevelSound(level)

/** 🌗 A part's sound fading out and in with its picture ([FadeMatrix]). */
@OptIn(UnstableApi::class)
internal class FadeSound(index: Int, count: Int, lengthMs: Long, fadeMs: Long) :
    LevelSound({ ms -> EditPlan.fadeLevel(index, count, ms, lengthMs, fadeMs) })

/** A part's sound at [level] (0 silent, 1 as it is, above 1 louder; by ms into the part): 16-bit sound, counted in samples. */
@OptIn(UnstableApi::class)
internal open class LevelSound(private val level: (Long) -> Float) : BaseAudioProcessor() {
    private var frames = 0L
    private var positionOffsetUs = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val rate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        val out = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2 * channels) {
            val g = level((positionOffsetUs + frames * 1_000_000 / rate) / 1000)
            for (c in 0 until channels) {
                val v = inputBuffer.getShort()
                out.putShort(scaled(v, g))
            }
            frames++
        }
        // A piece of a sample left over (never, for whole frames) goes through as it is.
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        frames = 0
        // Media3 supplies the item's seek position after any preceding speed processor. Starting
        // a new preview graph mid-clip must retain that fade/blend gain instead of fading from 0.
        positionOffsetUs = streamMetadata.positionOffsetUs
    }

    override fun onReset() { frames = 0; positionOffsetUs = 0 }

    companion object {
        /** One sample at gain [g]: louder ones are held at the loudest a sample can be, not wrapped round. */
        fun scaled(v: Short, g: Float): Short =
            if (g == 1f) v else (v * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

/**
 * 🖼 A video's picture as VB Player shows it ([Store.look]): its forced shape, turn and mirror, as
 * Media3 effects (for saved edits and 🧩 saved grids alike).
 */
@OptIn(UnstableApi::class)
internal fun lookEffects(key: String): List<Effect> {
    return lookEffects(Store.look(key))
}

@OptIn(UnstableApi::class)
internal fun lookEffects(look: Look): List<Effect> {
    val out = ArrayList<Effect>()
    LookMath.aspect(1f, look.copy(turn = 0)).takeIf { look.shape.isNotEmpty() && look.shape != "stretch" }?.let { a ->
        out += Presentation.createForAspectRatio(a, Presentation.LAYOUT_STRETCH_TO_FIT)
    }
    // Media3 turns counterclockwise; the look turns clockwise.
    if (look.turn % 360 != 0) out += ScaleAndRotateTransformation.Builder().setRotationDegrees(-look.turn.toFloat()).build()
    if (look.mirror) out += ScaleAndRotateTransformation.Builder().setScale(-1f, 1f).build()
    return out
}

/** The part's crop is in the picture coordinates after applying the source's saved look. */
@OptIn(UnstableApi::class)
internal fun partPictureEffects(look: Look, zoom: Zoom?): List<Effect> = buildList {
    addAll(lookEffects(look))
    zoom?.takeIf { it.isZoomed }?.let {
        val crop = ExportPlan.crop(it)
        add(Crop(crop[0], crop[1], crop[2], crop[3]))
    }
}
