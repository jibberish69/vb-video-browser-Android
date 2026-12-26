package app.videobrowser.player.pcvault

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import app.videobrowser.player.backup.Sources
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 📥 The way back of [PcVaultExport]'s folder: encrypted `.vbv` files (in Google Drive, on a USB
 * drive, on the phone) opened with the vault key and put in the private area, each with the clips,
 * marks, tags and favorite saved inside it. For a new phone, a reinstall, or VB Player 2.
 *
 * A video is only ever added: one that is on this phone already is left as it is, so running it
 * again goes on where it stopped. The encrypted files are read, never changed or deleted.
 */
object PcVaultImport {
    private class Item(val uri: Uri, val size: Long)

    /** Why a file gave no video. */
    enum class Problem {
        /** Nothing in the file: its upload or export didn't finish. */
        EMPTY,
        /** Not locked with this key (or not a vault file at all). */
        KEY,
        /** Opened, but changed or cut short further on. */
        DAMAGED,
        /** Couldn't be read or saved (no internet for a cloud folder, say). */
        READ,
    }

    class Job {
        /** Files found; 0 while the folder is still being read. */
        @Volatile var total = 0
        @Volatile var index = 0
        @Volatile var name = ""
        @Volatile var bytes = 0L
        @Volatile var size = 0L
        /** Videos brought back, and ones that were on the phone already. */
        @Volatile var back = 0
        @Volatile var here = 0
        val problems = ConcurrentHashMap<Problem, Int>()
        /** The room still missing when it stopped for want of space; 0: it didn't. */
        @Volatile var short = 0L
        /** The folder itself couldn't be read. */
        @Volatile var unreadable = false
        @Volatile var finished = false
        @Volatile var cancelled = false
        internal fun count(p: Problem) { problems.merge(p, 1, Int::plus) }
    }

    @Volatile var current: Job? = null
        private set
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun tell() = main.post { listeners.forEach { it() } }
    fun busy() = current?.finished == false

    /** Kept free on the phone. */
    private const val ROOM = 500L shl 20
    /** Room left on the phone (a test puts its own). */
    internal var free: (Context) -> Long = Vault::freeBytes
    fun resetForTest() { current = null; listeners.clear(); free = Vault::freeBytes }

    /**
     * Brings back every `.vbv` in the folder [tree], or the [files] picked, with whichever of [keys]
     * opens each. Null when one is going already.
     *
     * 🎭 [keep] false (a decoy session): the files are read and tried the same way with that session's
     * own key, and nothing is ever saved; the job is the caller's alone, never [current].
     */
    @Synchronized
    fun start(context: Context, keys: List<ByteArray>, tree: Uri? = null, files: List<Uri> = emptyList(), keep: Boolean = true): Job? {
        if ((keep && busy()) || keys.isEmpty() || (tree == null) == files.isEmpty()) return null
        val app = context.applicationContext
        val own = keys.map { it.copyOf() }
        val job = Job()
        if (keep) current = job
        Thread({
            val wake = runCatching {
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vbplayer:pcvault-in").apply { acquire(6 * 60 * 60_000L) }
            }.getOrNull()
            // Made here in full, then moved into the vault in one step: never half a video there.
            val making = File(VideoFiles.privateDir(app), if (keep) "bringing" else "trying")
            try {
                making.deleteRecursively()
                val items = try {
                    // The small ones first: the most videos back soonest, and a wrong key shows at once.
                    (if (tree != null) inFolder(app, tree, job) else files.map { picked(app, it) }).sortedBy { if (it.size < 0) Long.MAX_VALUE else it.size }
                } catch (_: Exception) { job.unreadable = true; emptyList() }
                job.total = items.size
                for ((i, item) in items.withIndex()) {
                    if (job.cancelled) break
                    job.index = i; job.name = ""; job.bytes = 0; job.size = 0; tell()
                    try {
                        if (item.size == 0L) throw Failed(Problem.EMPTY)
                        if (bring(app, item, own, making, job, keep)) job.back++ else job.here++
                    } catch (_: VaultCrypto.Cancelled) {
                        break
                    } catch (e: NoRoom) {
                        job.short = e.missing
                        break
                    } catch (e: Failed) {
                        job.count(e.why)
                    } catch (_: Exception) {
                        if (job.cancelled) break
                        job.count(Problem.READ)
                    } finally {
                        making.deleteRecursively()
                    }
                }
            } finally {
                own.forEach { it.fill(0) }
                if (keep) runCatching { Store.flush() }
                runCatching { wake?.release() }
                job.name = ""
                job.finished = true
                tell()
            }
        }, "pcvault-import").start()
        tell()
        return job
    }

    private class Failed(val why: Problem) : Exception()
    private class NoRoom(val missing: Long) : Exception()
    private class Here : Exception()

    private fun inFolder(c: Context, tree: Uri, job: Job): List<Item> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
        var found = emptyList<Item>()
        // A cloud folder can answer with what it has so far, and "still loading".
        repeat(LOADING_TRIES) {
            if (job.cancelled) return emptyList()
            val loading = (c.contentResolver.query(kids, cols, null, null, null) ?: throw IOException("the folder can't be read")).use { q ->
                found = buildList {
                    while (q.moveToNext()) {
                        if (!q.getString(1).orEmpty().endsWith(".vbv", ignoreCase = true)) continue
                        add(Item(DocumentsContract.buildDocumentUriUsingTree(tree, q.getString(0)), if (q.isNull(2)) -1L else q.getLong(2)))
                    }
                }
                q.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true
            }
            if (!loading) return found
            Thread.sleep(LOADING_WAIT_MS)
        }
        return found
    }
    private const val LOADING_TRIES = 60
    private const val LOADING_WAIT_MS = 500L

    private fun picked(c: Context, uri: Uri): Item {
        val size = runCatching {
            c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { q -> if (q.moveToFirst() && !q.isNull(0)) q.getLong(0) else null }
        }.getOrNull()
        return Item(uri, size ?: -1L)
    }

    /** True once the video in [item] is in the vault; false when it was on the phone already. */
    private fun bring(c: Context, item: Item, keys: List<ByteArray>, making: File, job: Job, keep: Boolean): Boolean {
        val folder = File(making, UUID.randomUUID().toString().substring(0, 12))
        if (!folder.mkdirs()) throw IOException("no folder")
        val part = File(folder, ".part")
        var about: JSONObject? = null
        for (key in keys) {
            var from: Stoppable? = null
            try {
                // A provider opens its file anew for each key: only a file of an earlier key needs a second.
                val input = c.contentResolver.openInputStream(item.uri) ?: throw IOException("can't be read")
                Stoppable(input, job).also { from = it }.use { sealed ->
                    FileOutputStream(part).use { to ->
                        VaultCrypto.open(key, sealed, Counted(to, job), maxChunkBytes = VaultCrypto.CHUNK) { opened ->
                            val o = runCatching { JSONObject(String(opened.meta, Charsets.UTF_8)) }.getOrDefault(JSONObject())
                            about = o
                            // 🎭 Nothing of a decoy session is kept, whatever opened.
                            if (!keep) throw IOException("not kept")
                            val name = nameIn(o)
                            job.name = name; job.size = maxOf(o.optLong("size"), 0L); tell()
                            if (onPhone(c, name, o.optLong("size", -1))) throw Here()
                            val missing = maxOf(o.optLong("size"), item.size) + ROOM - free(c)
                            if (missing > 0) throw NoRoom(missing)
                        }
                        to.fd.sync()
                    }
                }
                break
            } catch (_: Here) {
                return false
            } catch (_: VaultCrypto.UnsupportedChunkSize) {
                throw Failed(Problem.KEY)
            } catch (_: VaultCrypto.Damaged) {
                if (about != null) throw Failed(Problem.DAMAGED)
                // (Not every provider tells a file's size beforehand.)
                if (from?.any == false) throw Failed(Problem.EMPTY)
            }
        }
        val o = about ?: throw Failed(Problem.KEY)
        val bytes = part.length()
        if (bytes == 0L) throw Failed(Problem.EMPTY)
        settle(c, o, folder, part, bytes)
        return true
    }

    private fun nameIn(o: JSONObject) = o.optString("name").filterNot { it.isISOControl() }.trim().ifEmpty { "Video.mp4" }

    /** Is the video of this name and size on the phone, wherever its record says (or in the vault without one)? */
    private fun onPhone(c: Context, name: String, size: Long): Boolean {
        val key = VideoRef.keyOf(name, size)
        val ref = Store.get(key)?.ref
        if (ref != null && ref.onPhone && Sources.measure(c, ref)?.first == size) return true
        return Vault.entries(c).any { it.ref.key == key }
    }

    /** The opened video, named and described, moved into the vault and given what was saved with it. */
    private fun settle(c: Context, o: JSONObject, folder: File, part: File, bytes: Long) {
        val name = nameIn(o)
        val f = File(folder, VideoFiles.safeName(name, null))
        if (!part.renameTo(f)) throw IOException("couldn't name the video")
        val modified = o.optLong("modified").takeIf { it > 0 } ?: System.currentTimeMillis()
        f.setLastModified(modified)
        File(folder, "info.json").writeText(
            JSONObject().put("file", f.name).put("bytes", bytes).put("name", name).put("size", bytes)
                .put("durationMs", o.optLong("durationMs")).put("width", o.optInt("width")).put("height", o.optInt("height"))
                .put("modified", modified).toString(),
        )
        Vault.dir(c).mkdirs()
        val home = File(Vault.dir(c), folder.name)
        if (!folder.renameTo(home)) throw IOException("the vault didn't take it")
        try {
            val now = Vault.entryAt(c, Uri.fromFile(File(home, f.name)).toString())?.ref ?: throw IOException("the vault didn't take it")
            Store.broughtBack(now, saved(o, now))
        } catch (e: Exception) { home.deleteRecursively(); throw e }
    }

    /** What the file says was saved for its video. Anything unreadable in it is left out: the video still comes back. */
    private fun saved(o: JSONObject, ref: VideoRef): VideoRecord {
        val clips = runCatching { Store.Codec.clipsOf(o.optJSONArray("clips")) }.getOrDefault(emptyList())
            .filter { it.start >= 0 && it.end > it.start }
            .map { if (it.id.isEmpty()) it.copy(id = UUID.randomUUID().toString()) else it }
        return VideoRecord(ref, fav = o.optBoolean("fav"), tags = strings(o.optJSONArray("tags")), clips = clips.toMutableList(),
            marks = o.optJSONArray("marks").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optLong(it, -1) }.filter { it >= 0 }.toMutableList() })
    }

    private fun strings(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }.filter { it.isNotBlank() }

    /** Reads on until the job is stopped, in small steps (a provider can take long over a big one). */
    private class Stoppable(input: InputStream, private val job: Job) : FilterInputStream(input) {
        /** Did it hold anything at all? */
        var any = false
            private set
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (job.cancelled) throw VaultCrypto.Cancelled()
            return super.read(b, off, minOf(len, 64 * 1024)).also { if (it > 0) any = true }
        }
    }

    private class Counted(private val out: OutputStream, private val job: Job) : OutputStream() {
        private var told = 0L
        init { job.bytes = 0 }
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            job.bytes += len
            if (job.bytes - told >= (4 shl 20)) { told = job.bytes; tell() }
        }
        override fun flush() = out.flush()
    }
}
