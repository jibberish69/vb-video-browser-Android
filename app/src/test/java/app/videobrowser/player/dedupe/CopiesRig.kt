package app.videobrowser.player.dedupe

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.clips.FrameSource
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.SceneMath
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin

/** 🛩 What the copy tests share: made-up films, videos of them, and a clean phone. */
internal object CopiesRig {
    val app: Application get() = ApplicationProvider.getApplicationContext()

    /** `Dk` kept without the Keystore, which the computer doesn't have. */
    private val plain = object : DerivedKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.map { (it.toInt() xor 0x55).toByte() }.toByteArray()
        override fun unwrap(wrapped: ByteArray) = wrap(wrapped)
    }

    /** A picture of film [seed] at [ms], [w] × [h]: smooth shapes that drift and change, as red, green and blue values. */
    fun picture(seed: Int, ms: Long, w: Int, h: Int, noise: Int = 0): IntArray {
        val t = ms / 1000.0
        val r = java.util.Random(seed * 1_000L)
        val waves = List(6) { DoubleArray(5) { r.nextDouble() } }
        val n = java.util.Random(ms + seed * 31L + w)
        val out = IntArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val u = (x + 0.5) / w; val v = (y + 0.5) / h
            var s = 0.0
            for (k in waves) s += sin(6.28 * (u * (1 + 3 * k[0]) + v * (3 * k[1] - 1.5) + k[2] + t * (0.05 + 0.22 * k[3])))
            val c = (128 + s * 30).toInt().coerceIn(0, 255)
            for (i in 0..2) out[(y * w + x) * 3 + i] = (c + (if (noise > 0) n.nextInt(2 * noise + 1) - noise else 0)).coerceIn(0, 255)
        }
        return out
    }

    /** A video of film [seed]; what it shows at a moment is what the film shows [late] later. [dark]: nothing but black. */
    class Film(val seed: Int, val late: Long = 0, val dark: Boolean = false, val broken: Boolean = false, val readTo: Long = Long.MAX_VALUE, val frozenAt: Long = Long.MAX_VALUE,
        /** Drawn on it, seen by a close look only: the colour at a moment and a place (0 to 1 across and down), or null for the film's own. */
        val drawn: ((Long, Double, Double) -> Int?)? = null, /** Black and white. */ val grey: Boolean = false)

    val films = HashMap<String, Film>()
    /** What is in a file besides its pictures (none: silent). */
    val contents = HashMap<String, CopyContents.Source>()
    val silent = object : CopyContents.Source {
        override val audio = emptyList<CopyContents.Audio>(); override val pictures = 1; override val hdr = false; override val fps = 30; override val words = 0
        override fun sound(track: Int, fromMs: Long, toMs: Long, stop: () -> Boolean): FloatArray? = null
    }
    val opened = AtomicInteger()
    /** Ran on every picture read. */
    @Volatile var onRead: () -> Unit = {}

    class Frames(private val f: Film) : FrameSource {
        override fun at(ms: Long, exact: Boolean): IntArray? {
            onRead()
            if (ms >= f.readTo) return null
            val at = minOf(if (exact) ms else ms / 500 * 500, f.frozenAt) + f.late
            return if (f.dark) IntArray(SceneMath.W * SceneMath.H * 3) { 4 } else picture(f.seed, at, SceneMath.W, SceneMath.H, noise = 3)
        }
    }

    /** The same film as [PictureMatch] sees it: full of small squares, each of another colour. */
    class Close(private val f: Film) : PictureMatch.Source {
        override fun at(ms: Long): FloatArray? {
            onLook()
            if (f.broken || ms >= f.readTo) return null
            val at = minOf(ms, f.frozenAt) + f.late
            val w = PictureMatch.W; val h = PictureMatch.H
            val c = PictureMatch.Cells(w, h)
            val base = if (f.dark) null else picture(f.seed, at, w / 4, h / 4)
            val line = IntArray(w)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val v = base?.get((y / 4 * (w / 4) + x / 4) * 3) ?: 4
                    var r = (v + (x * 7 + y * 13) % 30).coerceIn(0, 255); var g = v; var b = (v - 25).coerceIn(0, 255)
                    f.drawn?.invoke(at, (x + .5) / w, (y + .5) / h)?.let { p -> r = p shr 16 and 255; g = p shr 8 and 255; b = p and 255 }
                    if (f.grey) { g = (r + g + b) / 3; r = g; b = g }
                    line[x] = (r shl 16) or (g shl 8) or b
                }
                c.line(y, line, 0)
            }
            return c.done()
        }
    }

    /** Ran on every close look at a picture. */
    @Volatile var onLook: () -> Unit = {}

    fun video(n: Int, name: String, w: Int, h: Int, ms: Long = 60_000, size: Long = w.toLong() * h * 10 + n, folder: String = "Camera") =
        VideoRef("content://media/external/video/media/$n", name, size, ms, w, h, folder, 1_780_000_000_000 + n, n.toLong())

    @Volatile var library: List<VideoRef> = emptyList()

    fun setUp() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        CopiesStep.resetForTest()
        CopiesTask.resetForTest()
        PrivacyShift.resetForTest()
        DerivedKey.wrap = plain
        DerivedKey.resetForTest()
        DerivedKey.file(app).delete()
        Store.resetForTest()
        File(app.filesDir, "videos.json").delete()
        Store.init(app)
        CopyPairs.resetForTest(app)
        File(app.filesDir, "phash").deleteRecursively()
        films.clear(); contents.clear(); opened.set(0); library = emptyList(); onRead = {}; onLook = {}
        CopiesTask.videos = { library }
        CopiesTask.allSeen = { true }
        CopiesTask.recorded = { _, _ -> null }
        CopiesTask.facts = { _, _ -> null }
        CopiesTask.nowMs = { CopiesTask.WORK_MS }
        KeepCheck.tail = { _, _ -> true }
        CopyContents.open = { _, v -> contents[v.key] ?: silent }
        PictureMatch.open = { _, v -> Close(films.getValue(v.key)) }
        CopiesTask.frames = { _, r ->
            opened.incrementAndGet()
            val f = films.getValue(r.key)
            if (f.broken) throw java.io.IOException("broken")
            Frames(f)
        }
    }

    fun tearDown() {
        CopiesStep.resetForTest()
        CopiesTask.resetForTest()
        PrivacyShift.resetForTest()
        CopyPairs.resetForTest(app)
        File(app.filesDir, "phash").deleteRecursively()
        Store.resetForTest()
        Privacy.resetForTest()
        DerivedKey.resetForTest()
        DerivedKey.file(app).delete()
        DerivedKey.wrap = DerivedKey.Keystore
    }

    fun idle() = repeat(2) {
        shadowOf(Looper.getMainLooper()).idle()
        PrivacyShift.awaitIdle()
        CopiesStep.awaitForTest()
        CopiesTask.awaitForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Everything the copy finder keeps in plain sight: the public pairs, and the names of the public prints. */
    fun publicText(): String = CopyPairs.publicPairs(app).toString() + File(app.filesDir, "phash").listFiles().orEmpty().filter { it.isFile }.map { it.name } +
        File(app.dataDir, "shared_prefs").listFiles().orEmpty().joinToString { it.readText() }
}
