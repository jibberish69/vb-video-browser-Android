package app.videobrowser.desk.media

import app.videobrowser.desk.LoopbackProxy
import app.videobrowser.player.net.BridgeMath
import org.junit.Assume.assumeTrue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The ffmpeg of this machine for the tests that really run one (skipped without it), and videos made with it. */
object TestFfmpeg {
    private fun which(n: String): Path? = System.getenv("PATH").orEmpty().split(':').map { Path.of(it, n) }.firstOrNull { Files.isExecutable(it) }
    val exe: Path? = which("ffmpeg")
    val probe: Path? = which("ffprobe")

    fun need() = assumeTrue("ffmpeg is on this machine", exe != null && probe != null)

    /** Runs a command of the test's own (making inputs, looking at outputs). */
    fun sh(vararg a: String): ByteArray {
        val p = ProcessBuilder(*a).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.readBytes()
        check(p.waitFor() == 0) { a.joinToString(" ") }
        return out
    }

    /**
     * [secs] of a picture whose brightness says the time (16 + 20 a second), with a steady tone
     * unless [silent]; it carries a location, a chapterless title and a data-like second sound.
     */
    fun clock(to: Path, secs: Int, w: Int = 320, h: Int = 180, silent: Boolean = false, more: List<String> = emptyList()): Path {
        val a = mutableListOf(exe.toString(), "-loglevel", "error", "-y", "-f", "lavfi", "-i", "color=c=gray:s=${w}x$h:r=30,geq=lum='16+T*20':cb=128:cr=128")
        if (!silent) a += listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100")
        a += listOf("-t", "$secs", "-c:v", "libx264", "-preset", "ultrafast", "-qp", "10", "-g", "30", "-pix_fmt", "yuv420p")
        if (!silent) a += listOf("-c:a", "aac")
        a += listOf("-metadata", "location=+37.0000-122.0000/", "-metadata", "title=secret title") + more + to.toString()
        sh(*a.toTypedArray())
        return to
    }

    /** The mean brightness of each picture of [f], in a band [from] to [to] of its height. */
    fun brightness(f: Path, from: Double = 0.0, to: Double = 1.0): List<Double> {
        val raw = sh(exe.toString(), "-loglevel", "error", "-i", f.toString(), "-vf", "crop=iw:ih*${to - from}:0:ih*$from,scale=8:8,format=gray", "-fps_mode", "passthrough", "-f", "rawvideo", "-")
        return raw.toList().chunked(64) { b -> b.sumOf { (it.toInt() and 0xff).toDouble() } / 64 }
    }

    /** The loudest sample (0 to 1) of [f]'s sound in each tenth of a second. */
    fun loudness(f: Path): List<Double> {
        val raw = sh(exe.toString(), "-loglevel", "error", "-i", f.toString(), "-ac", "1", "-ar", "8000", "-f", "s16le", "-")
        return (0 until raw.size / 2).map { kotlin.math.abs(((raw[it * 2 + 1].toInt() shl 8) or (raw[it * 2].toInt() and 0xff)) / 32768.0) }.chunked(800) { it.max() }
    }

    fun look(f: Path): String = String(sh(probe.toString(), "-v", "error", "-show_streams", "-show_format", "-show_chapters", "-of", "json", f.toString()))
}

/** Records every command line, and may stand in for ffmpeg altogether. */
class Recorder(private val real: Ffmpeg.Launcher = Ffmpeg.Launcher.Real) : Ffmpeg.Launcher {
    val argv = CopyOnWriteArrayList<List<String>>()
    val envs = CopyOnWriteArrayList<Map<String, String>>()
    /** Set in the environment before VB Desk cleans it. */
    val dirty = HashMap<String, String>()
    override fun start(argv: List<String>, env: (MutableMap<String, String>) -> Unit, stdout: Path?): Process {
        this.argv += argv
        return real.start(argv, { m -> m.putAll(dirty); env(m); envs += HashMap(m) }, stdout)
    }
}

/**
 * ffmpeg 6 acting as 7: this machine has 6, so `-/ss <link>` and `-/filter_complex <link>` are
 * turned into what 7 makes of them. It shows the times and the graph are right, not that a real 7
 * reads them so (docs: the Windows checks).
 */
object SevenBySix : Ffmpeg.Launcher {
    override fun start(argv: List<String>, env: (MutableMap<String, String>) -> Unit, stdout: Path?): Process {
        val a = ArrayList<String>()
        var i = 0
        while (i < argv.size) {
            when (argv[i]) {
                "-/ss" -> { a += "-ss"; a += URI(argv[++i]).toURL().openConnection(java.net.Proxy.NO_PROXY).getInputStream().use { String(it.readBytes()) } }
                "-/filter_complex" -> a += "-filter_complex_script"
                else -> a += argv[i]
            }
            i++
        }
        return Ffmpeg.Launcher.Real.start(a, env, stdout)
    }
}

/** A made-up process: writes [out] and [err], then exits with [code] after [holdMs] (or when killed). */
class FakeProcess(private val out: InputStream, private val err: InputStream, private val code: Int, private val holdMs: Long = 0) : Process() {
    constructor(out: String = "", code: Int = 0, err: String = "", holdMs: Long = 0) : this(ByteArrayInputStream(out.toByteArray()), ByteArrayInputStream(err.toByteArray()), code, holdMs)
    private val start = System.nanoTime()
    @Volatile var killed = false
    private fun over() = killed || (System.nanoTime() - start) / 1_000_000 >= holdMs
    override fun getOutputStream() = ByteArrayOutputStream()
    override fun getInputStream() = out
    override fun getErrorStream() = err
    override fun waitFor(): Int { while (!over()) Thread.sleep(5); return exitValue() }
    override fun exitValue(): Int { if (!over()) throw IllegalThreadStateException(); return if (killed) 137 else code }
    override fun destroy() { killed = true; runCatching { out.close() } }
    override fun destroyForcibly(): Process { destroy(); return this }
}

/** Files by mid, answered in ranges as the phone does. */
class FakePhone(private val files: Map<String, ByteArray>) : LoopbackProxy.Upstream {
    val calls = CopyOnWriteArrayList<String>()
    override fun open(mid: String, range: String?, head: Boolean): LoopbackProxy.Answer? {
        calls += "$mid $range $head"
        val b = files[mid] ?: return null
        if (head) return LoopbackProxy.Answer(200, listOf("Content-Length" to "${b.size}"), ByteArrayInputStream(ByteArray(0)))
        val (x, y) = BridgeMath.range(range, b.size.toLong())!!
        return LoopbackProxy.Answer(206, listOf("Content-Length" to "${y - x + 1}", "Content-Range" to "bytes $x-$y/${b.size}"), ByteArrayInputStream(b, x.toInt(), (y - x + 1).toInt()))
    }
}
