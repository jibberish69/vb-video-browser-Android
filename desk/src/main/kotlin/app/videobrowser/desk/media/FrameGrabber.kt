package app.videobrowser.desk.media

import app.videobrowser.desk.LoopbackProxy
import java.io.DataInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 🖼 Small pictures out of a **public video already on this PC** (ROADMAP-5 §1.8, for item 8): one
 * ffmpeg per video and one pass from start to end, reading key frames only, the pixels straight
 * into memory. Never a file. (Pictures of videos on the phone are made on the phone.)
 */
class FrameGrabber(private val ffmpeg: Ffmpeg, private val version: Int, private val links: LoopbackProxy) {
    /** A picture [side] by [side], 3 bytes a pixel (red, green, blue), of the moment [timeMs]. */
    class Frame(val timeMs: Long, val side: Int, val rgb: ByteArray)

    /**
     * The first key frame at or after each of [timesMs], cropped to a square around the middle and
     * made [side] pixels wide, in order to [each], which returns false to stop. Two times before
     * the same key frame share it. False when the file isn't a video VB Desk reads. [cancelled] is
     * looked at between pictures.
     */
    fun grab(video: Path, timesMs: List<Long>, side: Int, cancelled: () -> Boolean = { false }, each: (Frame) -> Boolean): Boolean {
        require(side in 16..1024 && timesMs.size <= MAX_TIMES && timesMs.all { it >= 0 })
        val head = Files.newInputStream(video).use { it.readNBytes(16) }
        val format = Ffmpeg.format(head)?.takeIf { it == "mov" || it == "matroska" } ?: return false
        if (timesMs.isEmpty()) return true
        val input = links.file(video)
        val source = runCatching { ffmpeg.source(input, format, private = false) }.getOrNull()
        val stream = source?.video ?: return false.also { links.revoke(input) }
        val graph = links.document(graph(stream, timesMs.distinct().sorted(), side).toByteArray())
        try {
            val args = listOf("-hide_banner", "-nostdin", "-nostats", "-loglevel", "error", "-skip_frame", "nokey") + Ffmpeg.INPUT_LIMITS +
                listOf("-f", format, "-i", input, if (version >= 7) "-/filter_complex" else "-filter_complex_script", graph) +
                listOf("-map", "[v]", "-an", "-dn", "-sn", "-fps_mode", "passthrough", "-c:v", "rawvideo", "-f", "rawvideo", "pipe:1")
            ffmpeg.start(args, private = false).use { run ->
                val times = LinkedBlockingQueue<Long>()
                run.onLine { l -> TIME.find(l)?.let { times += (it.groupValues[1].toDouble() * 1000).toLong() } }
                val from = DataInputStream(run.stdout!!)
                while (!cancelled()) {
                    val rgb = ByteArray(side * side * 3)
                    val n = from.readNBytes(rgb, 0, rgb.size)
                    if (n < rgb.size) {
                        if (n == 0 && run.waitFor(10_000) == 0) return true
                        throw IOException("ffmpeg stopped early")
                    }
                    val at = times.poll(10, TimeUnit.SECONDS) ?: throw IOException("No time for a picture")
                    if (!each(Frame(at, side, rgb))) return true
                }
                return true
            }
        } finally { links.revoke(graph); links.revoke(input) }
    }

    internal companion object {
        /** One pass can't take more: the times are all in one expression. */
        const val MAX_TIMES = 1_000
        private val TIME = Regex("pts_time:([0-9.]+)")

        /** Counts the times gone by at each key frame, and takes it when that is more than at the last one taken. */
        fun graph(stream: Int, timesMs: List<Long>, side: Int): String {
            val gone = timesMs.joinToString("+") { "gte(t\\,${it / 1000}.${(it % 1000).toString().padStart(3, '0')})" }
            return "[0:$stream]select=e=if(gt($gone\\,ld(0))\\,st(0\\,$gone)\\,0)," +
                "metadata=mode=add:key=vb:value=1,metadata=mode=print:key=vb:file=pipe\\\\:2:direct=1," +
                "scale=w=$side:h=$side:force_original_aspect_ratio=increase,crop=w=$side:h=$side,format=rgb24[v]"
        }
    }
}
