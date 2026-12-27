package app.videobrowser.player.clips

import app.videobrowser.player.player.SceneMath
import java.io.File
import java.security.MessageDigest

/**
 * 🎬 One look through a video for where its scenes change (docs/ROADMAP-5.md §5.2): a picture
 * every [SceneMath.step], each compared with the one before. Runs on the caller's thread, checks
 * [stop] before every picture, and can carry on where an earlier, stopped look got to.
 *
 * [SceneFinder] (the owner's own scan) and the overnight suggestions both use it; neither knows of
 * the other's.
 */
class SceneScan(private val frames: FrameSource, private val stop: () -> Boolean) {
    /** How far a look got: the first [next] changes are known; the last picture that could be read was number [last] (-1: none). */
    class Progress(val durationMs: Long, val next: Int, val last: Int, val diffs: DoubleArray) {
        val total: Int get() = steps(durationMs)
        val complete: Boolean get() = next >= total
    }

    /** What was found: the change at each step ([diffs], [stepMs] apart) and the [cuts], to the nearest key frame. */
    class Result(val durationMs: Long, val stepMs: Long, val diffs: DoubleArray, val cuts: List<Long>, val anyRead: Boolean)

    /**
     * Looks through a video of [durationMs], from [from] when it fits. [save] gets the progress
     * every [SAVE_EVERY] pictures, when stopped and at the end; [onStep] hears of each picture
     * (done, of). Null when stopped.
     */
    fun run(durationMs: Long, from: Progress? = null, save: ((Progress) -> Unit)? = null, onStep: ((Int, Int) -> Unit)? = null): Result? {
        val step = SceneMath.step(durationMs)
        val n = steps(durationMs)
        val start = from?.takeIf { it.durationMs == durationMs && it.next in 0..n && it.diffs.size >= it.next && it.last < it.next }
        val diffs = DoubleArray(n)
        start?.diffs?.copyInto(diffs, 0, 0, start.next)
        var last = start?.last ?: -1
        // The picture the next one is compared with, read again rather than kept on disk.
        var prev: IntArray? = null
        if (last >= 0 && start != null && start.next < n) {
            if (stop()) { save?.invoke(start); return null }
            prev = frames.at(last * step, exact = false)
        }
        for (i in (start?.next ?: 0) until n) {
            if (stop()) {
                save?.invoke(Progress(durationMs, i, last, diffs.copyOf(i)))
                return null
            }
            val px = frames.at(i * step, exact = false)
            diffs[i] = if (prev != null && px != null) SceneMath.difference(prev, px) else 0.0
            if (px != null) { prev = px; last = i }
            onStep?.invoke(i + 1, n)
            if (save != null && ((i + 1) % SAVE_EVERY == 0 || i + 1 == n)) save(Progress(durationMs, i + 1, last, diffs.copyOf(i + 1)))
        }
        return Result(durationMs, step, diffs, SceneMath.cuts(LongArray(n) { it * step }, diffs), last >= 0)
    }

    companion object {
        /** Progress is kept this often (pictures). */
        const val SAVE_EVERY = 50

        /** How many pictures a video of [durationMs] takes. */
        fun steps(durationMs: Long): Int = (durationMs / SceneMath.step(durationMs)).toInt().coerceAtLeast(2)

        /** The exact frame where the picture changes around [cut] (null if it looks alike on both sides). */
        fun refineCut(frames: FrameSource, cut: Long, durationMs: Long): Long? {
            val step = SceneMath.step(durationMs)
            return refine(frames, maxOf(0L, cut - 2 * step), minOf(durationMs, cut + step))
        }

        /** The exact frame where the picture changes between [lo0] and [hi0] (null if their ends look alike). */
        fun refine(frames: FrameSource, lo0: Long, hi0: Long): Long? {
            var lo = lo0; var hi = hi0
            val a = frames.at(lo, exact = true) ?: return null
            val b = frames.at(hi, exact = true) ?: return null
            if (SceneMath.difference(a, b) < SceneMath.FLOOR) return null
            repeat(6) {
                if (hi - lo <= 40) return hi
                val mid = (lo + hi) / 2
                val m = frames.at(mid, exact = true) ?: return hi
                // Closer to how it starts: the change comes after; else before.
                if (SceneMath.difference(m, a) < SceneMath.difference(m, b)) lo = mid else hi = mid
            }
            return hi
        }
    }
}

/**
 * 🎬 What the overnight looks found in **public** videos, one file each in [dir] (`filesDir/scenes`):
 * `<sha(key)>.txt` when a video was looked through and its suggestions made, `<sha(key)>.part`
 * while a look is under way. A private video never has one: the caller deletes what it wrote if
 * the video became private meanwhile, and `SuggestStep` deletes the rest.
 */
class SceneFiles(private val dir: File) {
    /** [tries]: times a look was started from this place and died there (a video that can't be read is given up on). */
    class Part(val progress: SceneScan.Progress, val tries: Int)

    class Found(val durationMs: Long, val stepMs: Long, val cuts: List<Long>, val diffs: DoubleArray)

    fun name(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    fun doneFile(key: String) = File(dir, name(key) + ".txt")
    fun partFile(key: String) = File(dir, name(key) + ".part")

    /** The [name]s of every video looked through (one listing, for a whole library). */
    fun done(): Set<String> = dir.list().orEmpty().filter { it.endsWith(".txt") }.mapTo(HashSet()) { it.removeSuffix(".txt") }

    fun savePart(key: String, p: Part) = write(partFile(key), listOf(
        "1", p.tries, p.progress.durationMs, p.progress.next, p.progress.last).joinToString(",") + "\n" + p.progress.diffs.joinToString(","))

    fun part(key: String): Part? = runCatching {
        val l = partFile(key).readLines()
        val h = l[0].split(',')
        if (h[0] != "1") return null
        val diffs = doubles(l.getOrElse(1) { "" })
        val p = SceneScan.Progress(h[2].toLong(), h[3].toInt(), h[4].toInt(), diffs)
        if (diffs.size != p.next) null else Part(p, h[1].toInt())
    }.getOrNull()

    /** The look is finished: what it found is kept, and its [part] goes. */
    fun saveDone(key: String, f: Found) {
        write(doneFile(key), "1,${f.durationMs},${f.stepMs}\n${f.cuts.joinToString(",")}\n" +
            f.diffs.joinToString(",") { String.format(java.util.Locale.US, "%.4f", it) })
        partFile(key).delete()
    }

    fun found(key: String): Found? = runCatching {
        val l = doneFile(key).readLines()
        val h = l[0].split(',')
        if (h[0] != "1") return null
        Found(h[1].toLong(), h[2].toLong(), l.getOrElse(1) { "" }.split(',').mapNotNull { it.toLongOrNull() }, doubles(l.getOrElse(2) { "" }))
    }.getOrNull()

    fun delete(key: String) {
        for (f in listOf(partFile(key), doneFile(key))) { f.delete(); File(dir, f.name + ".tmp").delete() }
    }

    /** ✏ The video was renamed or moved, and is still public. */
    fun move(from: String, to: String) {
        if (from == to) return
        partFile(from).let { if (it.exists() && !it.renameTo(partFile(to))) it.delete() }
        doneFile(from).let { if (it.exists() && !it.renameTo(doneFile(to))) it.delete() }
    }

    /** Files of videos not among [keys] go (deleted, or no longer public). */
    fun keepOnly(keys: Collection<String>) {
        val names = keys.mapTo(HashSet()) { name(it) }
        dir.listFiles()?.forEach { if (it.isFile && it.name.substringBefore('.') !in names) it.delete() }
    }

    private fun doubles(line: String) = line.split(',').mapNotNull { it.toDoubleOrNull() }.toDoubleArray()

    /** Whole or not at all. Storage full: nothing is kept, and the look itself goes on. */
    private fun write(f: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        if (runCatching { tmp.writeText(text) }.isFailure || !tmp.renameTo(f)) tmp.delete()
    }
}
