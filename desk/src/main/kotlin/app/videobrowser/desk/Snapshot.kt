package app.videobrowser.desk

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.videobrowser.player.data.Look
import app.videobrowser.player.util.Format
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import java.nio.file.Files
import java.nio.file.Path

/** 📷 A picture of a public video as a PNG file, turned and mirrored as it was on screen. */
object Snapshot {
    fun folder(): Path = Path.of(System.getProperty("user.home"), "Pictures", "VB Desk")

    fun save(frame: ImageBitmap, aspect: Float, look: Look, video: String, atMs: Long, dir: Path = folder()): Path {
        val bytes = png(frame, aspect, look)
        Files.createDirectories(dir)
        val base = video.substringBeforeLast('.').replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(80).trim(' ', '.').ifEmpty { "video" } +
            " " + Format.hundredths(atMs).replace(':', '.')
        // Never over a picture that's there already.
        for (n in 1..999) {
            val f = dir.resolve(if (n == 1) "$base.png" else "$base ($n).png")
            try { return Files.write(f, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE) } catch (_: java.nio.file.FileAlreadyExistsException) {}
        }
        throw java.io.IOException("Too many pictures of this moment")
    }

    fun png(frame: ImageBitmap, aspect: Float, look: Look): ByteArray {
        // As many dots as the frame has across; "stretch" means the window, which a file doesn't have.
        val across = frame.width.toFloat()
        val (w, h) = shownSize(frame, aspect, if (look.shape == "stretch") look.copy(shape = "") else look, if (look.sideways) Float.MAX_VALUE else across, if (look.sideways) across else Float.MAX_VALUE)
        val (dw, dh) = if (look.sideways) h.toFloat() to w.toFloat() else w.toFloat() to h.toFloat()
        Surface.makeRasterN32Premul(w, h).use { s ->
            val c = s.canvas
            c.translate(w / 2f, h / 2f)
            if (look.mirror) c.scale(-1f, 1f)
            c.rotate(look.turn.toFloat())
            Image.makeFromBitmap(frame.asSkiaBitmap()).use { c.drawImageRect(it, org.jetbrains.skia.Rect.makeXYWH(-dw / 2, -dh / 2, dw, dh)) }
            return s.makeImageSnapshot().use { i -> i.encodeToData(EncodedImageFormat.PNG)!!.bytes }
        }
    }
}
