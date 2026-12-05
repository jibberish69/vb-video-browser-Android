package app.videobrowser.player.edits

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.StaticLayout
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.CanvasOverlay
import app.videobrowser.player.BuildConfig

@OptIn(UnstableApi::class)
internal class TimelineText(private val titleText: String, private val schedule: CaptionSchedule) : CanvasOverlay(true) {
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(184, 14, 14, 18) }
    private data class LayoutKey(val width: Int, val height: Int, val title: String, val caption: String)
    private var previous: LayoutKey? = null
    private var titleLayout: StaticLayout? = null
    private var captionLayout: StaticLayout? = null

    override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
        val inside = presentationTimeUs >= 0 && presentationTimeUs < schedule.plan.totalUs
        val title = titleText.takeIf { inside && presentationTimeUs < 3_000_000L }.orEmpty()
        val active = schedule.activeAt(presentationTimeUs)
        if (BuildConfig.DEBUG) observer?.invoke(presentationTimeUs, active.map { it.cueId })
        val caption = active.joinToString("\n") { it.text }
        val key = LayoutKey(canvas.width, canvas.height, title, caption)
        val scale = minOf(canvas.width, canvas.height).toFloat()
        if (key != previous) {
            titleLayout = CaptionLayout.layout(title, canvas.width, canvas.height, title = true)
            captionLayout = CaptionLayout.layout(caption, canvas.width, canvas.height)
            previous = key
        }
        // CanvasOverlay reuses its bitmap between frames. Clear any earlier title or caption.
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        fun draw(block: StaticLayout?, top: Float) {
            block ?: return
            val x = (canvas.width - block.width) / 2f
            val pad = scale * .014f
            canvas.drawRoundRect(x - pad, top - pad, x + block.width + pad, top + block.height + pad, pad, pad, backing)
            canvas.save()
            canvas.translate(x, top)
            block.draw(canvas)
            canvas.restore()
        }
        draw(titleLayout, canvas.height * .09f)
        draw(captionLayout, canvas.height * .91f - (captionLayout?.height ?: 0))
    }

    companion object {
        /** Instrumentation diagnostics only; the nondebug Preview never emits or stores them. */
        @Volatile internal var observer: ((Long, List<String>) -> Unit)? = null
    }
}
