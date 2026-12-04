package app.videobrowser.player.catalog

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.nio.FloatBuffer

/** 🔎 Finds body regions in one frame of a video. */
interface Detector : AutoCloseable {
    /** The regions in [frame] (taken at [atMs]), as parts of the frame. */
    fun regions(frame: Bitmap, atMs: Long): List<CatalogMath.Region>
}

/**
 * 🔎 The body-region detector (NudeNet's small model) run on the phone by ONNX Runtime: the frame
 * is fitted into a 320×320 square (grey bars around it), and the boxes found are mapped back.
 */
class OnnxDetector(model: File) : Detector {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(model.absolutePath, OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) })
    private val input = session.inputNames.first()
    private val size = CatalogMath.SIZE
    private val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(square)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pixels = IntArray(size * size)
    private val data = FloatBuffer.allocate(3 * size * size)

    override fun regions(frame: Bitmap, atMs: Long): List<CatalogMath.Region> {
        val fit = CatalogMath.fit(frame.width, frame.height)
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(frame, null, Rect(fit.padX, fit.padY, fit.padX + fit.w, fit.padY + fit.h), paint)
        square.getPixels(pixels, 0, size, 0, 0, size, size)
        data.clear()
        val plane = size * size
        for (i in 0 until plane) {
            val p = pixels[i]
            data.put(i, ((p shr 16) and 0xff) / 255f)
            data.put(plane + i, ((p shr 8) and 0xff) / 255f)
            data.put(2 * plane + i, (p and 0xff) / 255f)
        }
        data.rewind()
        OnnxTensor.createTensor(env, data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
            session.run(mapOf(input to t)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val rows = (result[0].value as Array<Array<FloatArray>>)[0]
                val count = rows[0].size
                val flat = FloatArray(rows.size * count)
                rows.forEachIndexed { r, row -> System.arraycopy(row, 0, flat, r * count, count) }
                return CatalogMath.regions(flat, count).map { CatalogMath.inFrame(it, fit) }
            }
        }
    }

    override fun close() {
        runCatching { session.close() }
    }
}
