package app.videobrowser.player.edits

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.CanvasOverlay
import app.videobrowser.player.data.TimelineLayers

@OptIn(UnstableApi::class)
internal class TimelineText(private val layers: TimelineLayers) : CanvasOverlay(true) {
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(184, 14, 14, 18) }
    private var previous = Triple(-1, "", "")
    private var titleLayout: StaticLayout? = null
    private var captionLayout: StaticLayout? = null

    override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
        val ms = presentationTimeUs / 1000
        val title = layers.title.takeIf { ms < 3000 }.orEmpty()
        val caption = layers.captions.filter { ms >= it.startMs && ms < it.endMs }.joinToString("\n") { it.text }
        val key = Triple(canvas.width, title, caption)
        val scale = minOf(canvas.width, canvas.height).toFloat()
        if (key != previous) {
            fun layout(text: String, size: Float, bold: Boolean): StaticLayout? {
                if (text.isEmpty()) return null
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = size
                    typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                return StaticLayout.Builder.obtain(text, 0, text.length, paint, (canvas.width * .82f).toInt().coerceAtLeast(1))
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
                    .setMaxLines(if (bold) 2 else 4).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
            }
            titleLayout = layout(title, scale * .069f, true)
            captionLayout = layout(caption, scale * .048f, false)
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
}
