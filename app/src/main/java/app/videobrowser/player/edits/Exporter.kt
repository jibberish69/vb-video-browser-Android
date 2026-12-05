package app.videobrowser.player.edits

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.C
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
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SpeedChangeEffect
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
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.LookMath
import java.io.File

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
     * Starts making [out] from [e], at [size] (from [ExportPlan.outputSize]); [bitrate]: bits a
     * second of picture asked of the encoder ([ExportPlan.videoBitrate]), 0 for its own choice.
     */
    fun start(e: Edit, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int = 0) {
        out.parentFile?.mkdirs()
        out.delete()
        val attempt = ++generation
        if (e.layers.music.isBlank()) {
            startPrepared(e, size, out, listener, bitrate, emptyMap())
            return
        }
        // A finite music sequence must end at the edited duration. Media3 1.9.4's looping
        // sequence limit counts source time before speed changes, which can add an audio tail.
        preparing = Thread {
            val result = runCatching {
                readSource(context, e.layers.music).durationMs.also { require(it > 0) }
            }
            main.post {
                if (attempt != generation) return@post
                preparing = null
                result.onSuccess { duration ->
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
                        startPrepared(e, size, out, once, bitrate, mapOf(e.layers.music to duration))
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
                }.onFailure { listener.onError("the music file can't be read or has no duration") }
            }
        }.apply { name = "export-music-metadata"; start() }
    }

    private fun startPrepared(e: Edit, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int, sourceDurationsMs: Map<String, Long>) {
        val t = Transformer.Builder(context)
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
        t.start(composition(e, size, sourceDurationsMs), out.path)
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
        if (e.blend && e.fadeMs > 0 && e.parts.size > 1) return blended(e, size, sourceDurationsMs, preview)
        val items = e.parts.mapIndexed { i, p -> item(p, size, i, e.parts.size, e.fadeMs, durationMs = sourceDurationsMs[p.video.uri], preview = preview) }
        // Picture and sound, said up front (Media3 1.9): parts without sound get silence, so the
        // file has sound all the way through.
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(items)
            .build()
        return finishComposition(e, listOf(sequence), sourceDurationsMs).build()
    }

    /**
     * CompositionPlayer needs the duration of each complete source, before clipping or speed
     * changes. Transformer reads those itself. Resolve them off the UI thread, once per URI,
     * including the music: giving it the edit's length would loop the song at the wrong point.
     */
    internal fun preparePreview(e: Edit): () -> Composition {
        val uris = e.parts.map { it.video.uri } + listOfNotNull(e.layers.music.takeIf { it.isNotBlank() })
        val sources = uris.distinct().associateWith { uri ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            readSource(context, uri).also { require(it.durationMs > 0) { "The source has no readable duration" } }
        }
        val first = e.parts.first().video
        val source = sources.getValue(first.uri)
        val shown = LookMath.shownSize(source.width, source.height, Store.look(first.key))
        val size = ExportPlan.outputSize(shown.first, shown.second, ExportPlan.Options(720, ExportPlan.STANDARD))
        val durations = sources.mapValues { it.value.durationMs }
        // Effects/audio processors belong to one player. A fresh graph after a blend seek gets
        // fresh instances while reusing the source metadata, including any PC network reads.
        return { composition(e, size, durations, preview = true) }
    }

    internal fun previewComposition(e: Edit): Composition = preparePreview(e).invoke()

    /**
     * 🔀 Parts blended one into the next: they overlap by the edit's fade time. The even parts go in
     * one sequence and the odd ones in another, each waiting (a gap) until its turn; Media3 lays
     * the first over the second, and the first's parts show as much as their blend weight says
     * (none in its gaps), so the second's come through as each blend goes on. The sound crossfades
     * with the same weights.
     */
    private fun blended(e: Edit, size: Pair<Int, Int>, sourceDurationsMs: Map<String, Long>, preview: Boolean): Composition {
        val lengths = e.parts.map { EditPlan.playMs(it) }
        val starts = EditPlan.blendStarts(lengths, e.fadeMs)
        val total = EditPlan.blendTotal(lengths, e.fadeMs)
        val sequences = (0..1).map { k ->
            val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            var at = 0L
            e.parts.forEachIndexed { i, p ->
                if (i % 2 != k) return@forEachIndexed
                if (starts[i] > at) b.addGap((starts[i] - at) * 1000)
                b.addItem(item(p, size, sound = BlendSound { ms -> EditPlan.blendWeight(lengths, i, ms, e.fadeMs) }, durationMs = sourceDurationsMs[p.video.uri], preview = preview))
                at = starts[i] + lengths[i]
            }
            if (total > at) b.addGap((total - at) * 1000)
            b.build()
        }
        val places = object : androidx.media3.common.VideoCompositorSettings {
            override fun getOutputSize(inputSizes: List<androidx.media3.common.util.Size>) = androidx.media3.common.util.Size(size.first, size.second)

            override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): androidx.media3.common.OverlaySettings {
                if (inputId != 0) return androidx.media3.effect.StaticOverlaySettings.Builder().build()
                val t = presentationTimeUs / 1000
                val i = e.parts.indices.firstOrNull { it % 2 == 0 && t >= starts[it] && t < starts[it] + lengths[it] }
                val alpha = if (i == null) 0f else EditPlan.blendWeight(lengths, i, t - starts[i], e.fadeMs)
                return androidx.media3.effect.StaticOverlaySettings.Builder().setAlphaScale(alpha).build()
            }
        }
        return finishComposition(e, sequences, sourceDurationsMs).setVideoCompositorSettings(places).build()
    }

    private fun finishComposition(e: Edit, video: List<EditedMediaItemSequence>, sourceDurationsMs: Map<String, Long>): Composition.Builder {
        val layers = e.layers
        val sequences = video.toMutableList()
        if (layers.music.isNotBlank()) {
            val durationMs = requireNotNull(sourceDurationsMs[layers.music]) { "Music duration must be prepared before building the composition" }
            require(durationMs > 0)
            var leftMs = TimelineCaptionEditor.duration(e)
            val music = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            while (leftMs > 0) {
                val takeMs = minOf(leftMs, durationMs)
                val media = MediaItem.Builder().setUri(layers.music)
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(takeMs).build()).build()
                music.addItem(EditedMediaItem.Builder(media).setRemoveVideo(true).setDurationUs(durationMs * 1000)
                    .setEffects(Effects(listOf(BlendSound { layers.musicVolume }), emptyList())).build())
                leftMs -= takeMs
            }
            sequences += music.build()
        }
        return Composition.Builder(sequences).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).apply {
            if (layers.title.isNotBlank() || layers.captions.isNotEmpty()) {
                setEffects(Effects(emptyList(), listOf(androidx.media3.effect.OverlayEffect(listOf(TimelineText(layers))))))
            }
        }
    }

    private fun item(p: EditPart, size: Pair<Int, Int>, index: Int = 0, count: Int = 1, fadeMs: Long = 0, sound: AudioProcessor? = null, durationMs: Long? = null, preview: Boolean = false): EditedMediaItem {
        val media = MediaItem.Builder()
            .setUri(Uri.parse(p.video.uri))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(p.start)
                    .setEndPositionMs(maxOf(p.end, p.start + EditPlan.MIN_PART_MS))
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
        // 🖼 The video's picture as VB Player shows it: in its forced shape, turned, mirrored
        // (the zoom below is of the picture as shown).
        video += lookEffects(p.video.key)
        p.zoom?.takeIf { it.isZoomed }?.let { z ->
            val c = ExportPlan.crop(z)
            video += Crop(c[0], c[1], c[2], c[3])
        }
        // Every part the same size: fitted in, with black bars if its shape differs from the first.
        video += Presentation.createForWidthAndHeight(size.first, size.second, Presentation.LAYOUT_SCALE_TO_FIT)
        sound?.let { audio += it }
        // 🔊 This part louder, quieter or silent.
        if (p.volume != 1f) audio += LevelSound { p.volume }
        // 🌗 Fades through black (and quiet) into and out of the parts next to it.
        if (fadeMs > 0 && count > 1) {
            val len = EditPlan.playMs(p)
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

    companion object {
        private data class SourceInfo(val durationMs: Long, val width: Int, val height: Int)

        private fun readSource(context: Context, uri: String): SourceInfo {
            val r = MediaMetadataRetriever()
            return try {
                val u = Uri.parse(uri)
                if (u.scheme == "http" || u.scheme == "https") r.setDataSource(uri, HashMap()) else r.setDataSource(context, u)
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
    val look = Store.look(key)
    val out = ArrayList<Effect>()
    LookMath.aspect(1f, look.copy(turn = 0)).takeIf { look.shape.isNotEmpty() && look.shape != "stretch" }?.let { a ->
        out += Presentation.createForAspectRatio(a, Presentation.LAYOUT_STRETCH_TO_FIT)
    }
    // Media3 turns counterclockwise; the look turns clockwise.
    if (look.turn % 360 != 0) out += ScaleAndRotateTransformation.Builder().setRotationDegrees(-look.turn.toFloat()).build()
    if (look.mirror) out += ScaleAndRotateTransformation.Builder().setScale(-1f, 1f).build()
    return out
}
