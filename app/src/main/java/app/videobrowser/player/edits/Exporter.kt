package app.videobrowser.player.edits

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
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
    private val holder = ProgressHolder()

    /**
     * Starts making [out] from [e], at [size] (from [ExportPlan.outputSize]); [bitrate]: bits a
     * second of picture asked of the encoder ([ExportPlan.videoBitrate]), 0 for its own choice.
     */
    fun start(e: Edit, size: Pair<Int, Int>, out: File, listener: Listener, bitrate: Int = 0) {
        out.parentFile?.mkdirs()
        out.delete()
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
        t.start(composition(e, size), out.path)
    }

    /** How far it has got, 0–100, or −1 while that isn't known. */
    override fun progress(): Int {
        val t = transformer ?: return -1
        return if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress else -1
    }

    override fun cancel() {
        transformer?.cancel()
        transformer = null
    }

    internal fun composition(e: Edit, size: Pair<Int, Int>): Composition {
        val items = e.parts.mapIndexed { i, p -> item(p, size, i, e.parts.size, e.fadeMs) }
        // Picture and sound, said up front (Media3 1.9): parts without sound get silence, so the
        // file has sound all the way through.
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(items)
            .build()
        return Composition.Builder(sequence)
            // HDR videos (newer phones film in HDR) are turned into ordinary colour for H.264.
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    private fun item(p: EditPart, size: Pair<Int, Int>, index: Int = 0, count: Int = 1, fadeMs: Long = 0): EditedMediaItem {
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
        if (p.speed != 1f) {
            audio += SonicAudioProcessor().apply { setSpeed(p.speed); setPitch(1f) }
            video += SpeedChangeEffect(p.speed)
        }
        // 🖼 The video's picture as VB Player shows it: in its forced shape, turned, mirrored
        // (the zoom below is of the picture as shown).
        val look = Store.look(p.video.key)
        LookMath.aspect(1f, look.copy(turn = 0)).takeIf { look.shape.isNotEmpty() && look.shape != "stretch" }?.let { a ->
            video += Presentation.createForAspectRatio(a, Presentation.LAYOUT_STRETCH_TO_FIT)
        }
        if (look.turn % 360 != 0) {
            // Media3 turns counterclockwise; the look turns clockwise.
            video += ScaleAndRotateTransformation.Builder().setRotationDegrees(-look.turn.toFloat()).build()
        }
        if (look.mirror) video += ScaleAndRotateTransformation.Builder().setScale(-1f, 1f).build()
        p.zoom?.takeIf { it.isZoomed }?.let { z ->
            val c = ExportPlan.crop(z)
            video += Crop(c[0], c[1], c[2], c[3])
        }
        // Every part the same size: fitted in, with black bars if its shape differs from the first.
        video += Presentation.createForWidthAndHeight(size.first, size.second, Presentation.LAYOUT_SCALE_TO_FIT)
        // 🌗 Fades through black (and quiet) into and out of the parts next to it.
        if (fadeMs > 0 && count > 1) {
            val len = EditPlan.playMs(p)
            video += FadeMatrix(index, count, len, fadeMs)
            audio += FadeSound(index, count, len, fadeMs)
        }
        return EditedMediaItem.Builder(media).setEffects(Effects(audio, video)).build()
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
        /** The shown picture size of a video (turned upright as it plays), or 0×0 if it can't be read. */
        fun shownSize(context: Context, uri: String): Pair<Int, Int> {
            val r = MediaMetadataRetriever()
            return try {
                val u = Uri.parse(uri)
                if (u.scheme == "http" || u.scheme == "https") r.setDataSource(uri, HashMap()) else r.setDataSource(context, u)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot == 90 || rot == 270) h to w else w to h
            } catch (_: Exception) {
                0 to 0
            } finally {
                runCatching { r.release() }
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

/** 🌗 A part's sound fading out and in with its picture ([FadeMatrix]): 16-bit sound, counted in samples. */
@OptIn(UnstableApi::class)
internal class FadeSound(private val index: Int, private val count: Int, private val lengthMs: Long, private val fadeMs: Long) : BaseAudioProcessor() {
    private var frames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val rate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        val out = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2 * channels) {
            val g = EditPlan.fadeLevel(index, count, frames * 1000 / rate, lengthMs, fadeMs)
            for (c in 0 until channels) {
                val v = inputBuffer.getShort()
                out.putShort(if (g >= 1f) v else (v * g).toInt().toShort())
            }
            frames++
        }
        // A piece of a sample left over (never, for whole frames) goes through as it is.
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }

    override fun onFlush() { frames = 0 }

    override fun onReset() { frames = 0 }
}
