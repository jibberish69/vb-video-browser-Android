package app.videobrowser.player.edits

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.player.ExportPlan
import java.io.File

/**
 * 🧩 Saves 2–4 videos side by side as one MP4, as the player's grid shows them: each in its own
 * place, fitted in with black bars, all playing at once, with the sound of the one chosen
 * ([sound]). Use from the main thread, like [Exporter].
 */
@OptIn(UnstableApi::class)
class GridMaker(private val context: Context) : Maker {
    private var transformer: Transformer? = null
    private val holder = ProgressHolder()

    fun start(parts: List<EditPart>, sound: Int, out: File, listener: Exporter.Listener) {
        out.parentFile?.mkdirs()
        out.delete()
        val c = composition(parts, sound)
        val (cols, rows) = ExportPlan.gridLayout(parts.size)
        val cell = cell(parts)
        val t = Transformer.Builder(context)
            .setEncoderFactory(
                DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder().setBitrate(ExportPlan.videoBitrate(cols * cell.first, rows * cell.second, ExportPlan.HIGH)).build(),
                    )
                    .build(),
            )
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
                    listener.onError("${exportException.errorCodeName} (${exportException.message ?: "no details"})")
                }
            })
            .build()
        transformer = t
        t.start(c, out.path)
    }

    override fun progress(): Int {
        val t = transformer ?: return -1
        return if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress else -1
    }

    override fun cancel() {
        transformer?.cancel()
        transformer = null
    }

    /** Upright places when every video shows upright (as VB Player shows it: a saved turn counts). */
    /** The places' size, worked out once per grid (it reads the files). */
    private var cellFor: Pair<List<EditPart>, Pair<Int, Int>>? = null

    private fun cell(parts: List<EditPart>): Pair<Int, Int> =
        cellFor?.takeIf { it.first == parts }?.second ?: findCell(parts).also { cellFor = parts to it }

    private fun findCell(parts: List<EditPart>) = ExportPlan.gridCell(parts.all { p ->
        // The file's own turn first (a phone films upright videos as wide pictures turned a quarter), then
        // VB Player's. A video from the PC isn't opened for it (never over the network on the main thread).
        val (fw, fh) = (if (!p.video.onPhone) null else Exporter.shownSize(context, p.video.uri).takeIf { it.first > 0 }) ?: (p.video.width to p.video.height)
        val (w, h) = app.videobrowser.player.player.LookMath.shownSize(fw, fh, app.videobrowser.player.data.Store.look(p.video.key))
        h > w && w > 0
    })

    internal fun composition(parts: List<EditPart>, sound: Int): Composition {
        val (cols, rows) = ExportPlan.gridLayout(parts.size)
        val cell = cell(parts)
        val sequences = parts.mapIndexed { i, p ->
            val media = MediaItem.Builder()
                .setUri(Uri.parse(p.video.uri))
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(p.start).setEndPositionMs(p.end).build())
                .build()
            // Each fitted in its place; only the chosen one's sound is kept.
            // Turned, mirrored and shaped as VB Player shows it, then fitted in its place.
            val video = lookEffects(p.video.key) + Presentation.createForWidthAndHeight(cell.first, cell.second, Presentation.LAYOUT_SCALE_TO_FIT)
            val item = EditedMediaItem.Builder(media).setRemoveAudio(i != sound).setEffects(Effects(emptyList(), video)).build()
            // The one with the sound gets silence where its video has none, so the file has sound all through.
            EditedMediaItemSequence.Builder(if (i == sound) setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO) else setOf(C.TRACK_TYPE_VIDEO))
                .addItem(item).build()
        }
        val places = object : VideoCompositorSettings {
            override fun getOutputSize(inputSizes: List<Size>) = Size(cols * cell.first, rows * cell.second)

            override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                val (x, y) = ExportPlan.gridAnchor(inputId, cols, rows)
                // Its top left corner on its place's top left corner.
                return StaticOverlaySettings.Builder().setOverlayFrameAnchor(-1f, 1f).setBackgroundFrameAnchor(x, y).build()
            }
        }
        return Composition.Builder(sequences)
            .setVideoCompositorSettings(places)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }
}
