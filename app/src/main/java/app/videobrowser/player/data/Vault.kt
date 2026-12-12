package app.videobrowser.player.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.player.ExportPlan
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

/**
 * 🔒 The vault: hidden phone videos moved out of the phone's gallery into VB Player's own storage,
 * where no other app can see them (WhatsApp, Photos, the Files picker, a share sheet). Each one
 * sits in its own folder with a note of where it came from, so 🔓 Unhide can put it back there.
 * Like VB Player's other private videos, they stay out of Google's cloud backup, and uninstalling
 * VB Player (or clearing its storage) deletes them.
 *
 * Moving in copies the video, checks the copy, and only then is the gallery's original removed
 * (by the screen, as Android asks the user's OK for videos other apps made). A move that stops
 * halfway leaves the original where it was.
 */
object Vault {
    /** The private area's folder name for them. */
    const val FOLDER = "Moved out of the gallery"
    private const val INFO = "info.json"
    private const val PART = ".part"
    private const val PENDING_ARCHIVE = ".restoring"
    private val imports = Collections.synchronizedSet(mutableSetOf<File>())

    fun dir(context: Context) = File(VideoFiles.privateDir(context), "moved")

    /** A video in the vault: [file] in its own [folder]; [ref] keeps its name and size from the gallery, so its clips and history stay with it. */
    class Entry(
        val folder: File,
        val file: File,
        val ref: VideoRef,
        /** Where in the phone's storage it was: "DCIM/Camera/" (Android 10 and later) or a path (Android 8 and 9). */
        val relativePath: String?,
        val path: String?,
        val taken: Long,
        val mime: String,
        /** The gallery entry it was copied from. */
        val from: String?,
    )

    /** A video in the phone's media library: it can be moved in. */
    fun canMoveIn(ref: VideoRef) = ref.uri.startsWith("content://media/")

    fun entries(context: Context): List<Entry> = (dir(context).listFiles() ?: emptyArray()).mapNotNull { read(it) }

    /**
     * The vault's copy of the gallery video [ref], if it has one: copied from that very gallery
     * entry, and still the same bytes, every one of them. Two different videos can share a name and
     * size, and an original edited in place since can keep its size and both ends, so nothing less
     * decides it: reusing an out-of-date copy would remove the edited original's footage.
     */
    fun copyOf(context: Context, ref: VideoRef): Entry? {
        // (An older copy of it from before an edit can be there too: any one that matches will do.)
        return entries(context).filter { it.from == ref.uri }.firstOrNull { sameBytes(context, Uri.parse(ref.uri), it.file) }
    }

    private fun sameBytes(context: Context, src: Uri, f: File): Boolean = runCatching {
        val pfd = context.contentResolver.openFileDescriptor(src, "r") ?: return false
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { a ->
            java.io.FileInputStream(f).use { b ->
                if (pfd.statSize >= 0 && pfd.statSize != f.length()) return false
                sameStreams(a, b)
            }
        }
    }.getOrDefault(false)

    /** Whether [a] and [b] give the same bytes to the end; stops at the first difference. */
    internal fun sameStreams(a: java.io.InputStream, b: java.io.InputStream): Boolean {
        val x = ByteArray(1 shl 16)
        val y = ByteArray(1 shl 16)
        while (true) {
            val n = fill(a, x)
            if (n != fill(b, y)) return false
            if (n == 0) return true
            if (java.nio.ByteBuffer.wrap(x, 0, n) != java.nio.ByteBuffer.wrap(y, 0, n)) return false // (Arrays.equals with ranges needs Android 13)
        }
    }

    /** Reads until [buf] is full or the stream ends; how many bytes it holds. */
    private fun fill(input: java.io.InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    fun entryAt(context: Context, uri: String): Entry? = entries(context).firstOrNull { it.ref.uri == uri }

    private fun read(folder: File, staging: Boolean = false): Entry? {
        if (!folder.isDirectory) return null
        val o = runCatching { JSONObject(File(folder, INFO).readText()) }.getOrNull() ?: return null
        val file = File(folder, o.optString("file").ifEmpty { return null })
        // Complete: every byte copied.
        if (!file.isFile || file.length() != o.optLong("bytes", -1)) return null
        // A crash just after the library was committed can leave this marker behind.
        // Until that commit a scan must never publish an unregistered archive copy.
        if (!staging && folder.name.startsWith("archive-") && File(folder, PENDING_ARCHIVE).exists() &&
            !Store.isPrivateUri(Uri.fromFile(file).toString())) return null
        val ref = VideoRef(
            uri = Uri.fromFile(file).toString(),
            name = o.optString("name").ifEmpty { file.name },
            size = o.optLong("size", file.length()),
            durationMs = o.optLong("durationMs"),
            width = o.optInt("width"),
            height = o.optInt("height"),
            folder = FOLDER,
            modified = o.optLong("modified", file.lastModified()),
        )
        return Entry(
            folder, file, ref,
            relativePath = o.optString("relativePath").ifEmpty { null },
            path = o.optString("path").ifEmpty { null },
            taken = o.optLong("taken"),
            mime = o.optString("mime").ifEmpty { "video/mp4" },
            from = o.optString("from").ifEmpty { null },
        )
    }

    /** Folders left by a move that stopped halfway (VB Player closed meanwhile): the original is still in the gallery. */
    fun tidy(context: Context) {
        for (f in dir(context).listFiles() ?: emptyArray()) {
            if (!f.isDirectory || f in imports || (f.name.startsWith("archive-") && Store.writeBlocked)) continue
            if (read(f) == null) f.deleteRecursively()
        }
    }

    internal class PendingArchive(private val folder: File, val ref: VideoRef) {
        fun finish(saved: Boolean) {
            try {
                if (saved) File(folder, PENDING_ARCHIVE).delete() else folder.deleteRecursively()
            } finally {
                imports.remove(folder)
            }
        }
    }

    /** The original name is for display and backup matching only. This creates neither a
     * public file nor a path from metadata. The caller must finish once Store has decided. */
    internal fun stageArchive(context: Context, video: VideoRef, write: (FileOutputStream) -> Unit): PendingArchive {
        require(video.uri.isEmpty() && video.size > 0)
        val root = dir(context)
        val privateRoot = File(context.filesDir.canonicalFile, "private-videos/moved")
        if (root.canonicalFile != privateRoot || (!root.isDirectory && !root.mkdirs())) throw IOException()
        val folder = File(root, "archive-" + UUID.randomUUID())
        check(imports.add(folder))
        if (!folder.mkdir()) {
            imports.remove(folder)
            throw IOException()
        }
        try {
            if (!File(folder, PENDING_ARCHIVE).createNewFile()) throw IOException()
            val media = File(folder, UUID.randomUUID().toString())
            FileOutputStream(media).use { out ->
                write(out)
                out.fd.sync()
            }
            if (media.length() != video.size) throw IOException()
            val description = JSONObject()
                .put("file", media.name).put("bytes", video.size)
                .put("name", video.name).put("size", video.size)
                .put("durationMs", video.durationMs).put("width", video.width).put("height", video.height)
                .put("modified", video.modified.takeIf { it > 0 } ?: media.lastModified())
                .put("mime", mimeOf(video.name))
            FileOutputStream(File(folder, INFO)).use {
                it.write(description.toString().toByteArray())
                it.fd.sync()
            }
            val ref = read(folder, staging = true)?.ref ?: throw IOException()
            return PendingArchive(folder, ref)
        } catch (failure: Throwable) {
            folder.deleteRecursively()
            imports.remove(folder)
            throw failure
        }
    }

    /** Bytes still to be copied for these videos (at most: ones already copied in need none). */
    fun bytesToCopy(context: Context, refs: List<VideoRef>): Long {
        val have = entries(context).mapNotNullTo(HashSet()) { it.from }
        return refs.filter { canMoveIn(it) && it.uri !in have }.sumOf { maxOf(0L, it.size) }
    }

    /** The gallery entries the vault has copies of (their originals may still be in the gallery). */
    fun copiedFrom(context: Context): Set<String> = entries(context).mapNotNullTo(HashSet()) { it.from }

    /** Room left in VB Player's storage (the same space the gallery uses, on most phones). */
    fun freeBytes(context: Context): Long = runCatching { VideoFiles.privateDir(context).apply { mkdirs() }.usableSpace }.getOrDefault(0L)

    private class Details(val relativePath: String?, val path: String?, val taken: Long, val mime: String?)

    private fun details(context: Context, uri: Uri): Details {
        val cols = ArrayList<String>().apply {
            add(MediaStore.Video.Media.MIME_TYPE)
            add(MediaStore.Video.Media.DATE_TAKEN)
            if (Build.VERSION.SDK_INT >= 29) add(MediaStore.Video.Media.RELATIVE_PATH)
            else @Suppress("DEPRECATION") add(MediaStore.Video.Media.DATA)
        }
        return runCatching {
            context.contentResolver.query(uri, cols.toTypedArray(), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                fun s(i: Int) = if (i < c.columnCount && !c.isNull(i)) c.getString(i) else null
                Details(
                    relativePath = if (Build.VERSION.SDK_INT >= 29) s(2) else null,
                    path = if (Build.VERSION.SDK_INT < 29) s(2) else null,
                    taken = if (!c.isNull(1)) c.getLong(1) else 0L,
                    mime = s(0),
                )
            }
        }.getOrNull() ?: Details(null, null, 0L, null)
    }

    /**
     * Copies a gallery video into the vault and gives the vault's copy (the same name and size, so
     * the same saved clips and history). The gallery's original is left for the screen to remove.
     */
    fun copyIn(context: Context, ref: VideoRef, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): VideoRef {
        require(canMoveIn(ref)) { "not a video in the phone's library" }
        // Already copied from this very gallery entry (Android wasn't allowed to remove it then).
        copyOf(context, ref)?.let { return it.ref }
        val src = Uri.parse(ref.uri)
        val d = details(context, src)
        val folder = File(dir(context), UUID.randomUUID().toString().substring(0, 12))
        try {
            if (!folder.mkdirs()) throw IOException("couldn't make room in VB Player's storage")
            val part = File(folder, PART)
            val pfd = context.contentResolver.openFileDescriptor(src, "r") ?: throw IOException("Android didn't open the video")
            val expected = pfd.statSize.takeIf { it >= 0 } ?: ref.size
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) throw CancellationException("stopped")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        progress(n.toLong())
                    }
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            }
            val bytes = part.length()
            if (bytes == 0L || (expected > 0 && bytes != expected)) throw IOException("the copy came out ${bytes} of $expected bytes")
            val f = File(folder, VideoFiles.safeName(ref.name, d.mime))
            if (!part.renameTo(f)) throw IOException("couldn't name the copy")
            val modified = if (ref.modified > 0) ref.modified else if (d.taken > 0) d.taken else System.currentTimeMillis()
            runCatching { f.setLastModified(modified) }
            val o = JSONObject()
                .put("file", f.name).put("bytes", bytes)
                .put("name", ref.name).put("size", ref.size)
                .put("durationMs", ref.durationMs).put("width", ref.width).put("height", ref.height)
                .put("modified", modified).put("taken", d.taken)
                .put("mime", d.mime ?: "video/mp4")
                .put("from", ref.uri)
            d.relativePath?.let { o.put("relativePath", it) }
            d.path?.let { o.put("path", it) }
            // Written last, and in one step: a folder without it is a copy that didn't finish.
            val tmp = File(folder, "$INFO.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(File(folder, INFO))) throw IOException("couldn't finish the copy")
            return read(folder)?.ref ?: throw IOException("the copy didn't check out")
        } catch (e: Throwable) {
            folder.deleteRecursively()
            throw e
        }
    }

    /** Folders the gallery accepts videos in (Android 10 and later). */
    private fun videoFolderOk(rel: String?) =
        rel != null && listOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_PICTURES).any { rel.startsWith("$it/") || rel == it }

    /**
     * 🔓 Puts a vault video (or another private video VB Player keeps, like one it made) back in
     * the phone's gallery: in the folder it came from where Android allows, else Movies/VB Player.
     * Gives the gallery's new entry; the vault's copy is deleted once it's there.
     */
    fun putBack(context: Context, ref: VideoRef, progress: (Long) -> Unit = {}): VideoRef {
        require(VideoFiles.isPrivateFile(context, ref.uri)) { "not one of VB Player's private videos" }
        val e = entryAt(context, ref.uri)
        val file = e?.file ?: File(Uri.parse(ref.uri).path!!)
        if (!file.isFile) throw IOException("the video isn't there any more")
        val name = e?.ref?.name ?: file.name
        val mime = e?.mime ?: mimeOf(file.name)
        val out: VideoRef
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val folders = listOfNotNull(e?.relativePath?.takeIf { videoFolderOk(it) }, Environment.DIRECTORY_MOVIES + "/" + VideoFiles.FOLDER + "/").distinct()
            var uri: Uri? = null
            var lastProblem: Exception? = null
            for (rel in folders) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, mime)
                    put(MediaStore.Video.Media.RELATIVE_PATH, rel)
                    if (e != null && e.taken > 0) put(MediaStore.Video.Media.DATE_TAKEN, e.taken)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                uri = runCatching { resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }
                    .onFailure { lastProblem = it as? Exception }.getOrNull()
                if (uri != null) break
            }
            val u = uri ?: throw (lastProblem ?: IOException("Android didn't make room for the video"))
            try {
                resolver.openOutputStream(u)?.use { o -> file.inputStream().use { copy(it, o, progress) } }
                    ?: throw IOException("Android didn't open the new video for writing")
                resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } catch (x: Exception) {
                runCatching { resolver.delete(u, null, null) }
                throw x
            }
            // Android may have renamed it ("name (1).mp4") if the name was taken there.
            val shown = runCatching {
                resolver.query(u, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: name
            out = (e?.ref ?: ref).copy(uri = u.toString(), name = shown, folder = "", mediaId = runCatching { android.content.ContentUris.parseId(u) }.getOrDefault(-1L))
        } else {
            @Suppress("DEPRECATION")
            val movies = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VideoFiles.FOLDER)
            val dir = e?.path?.let { File(it).parentFile }?.takeIf { (it.isDirectory || it.mkdirs()) && it.canWrite() } ?: movies.apply { mkdirs() }
            val f = File(dir, ExportPlan.unique(name) { File(dir, it).exists() })
            try {
                f.outputStream().use { o -> file.inputStream().use { copy(it, o, progress) } }
                if (f.length() != file.length()) throw IOException("the copy came out short")
            } catch (x: Exception) {
                f.delete()
                throw x
            }
            if (e != null && e.taken > 0) runCatching { f.setLastModified(e.taken) }
            MediaScannerConnection.scanFile(context, arrayOf(f.path), arrayOf(mime), null)
            out = (e?.ref ?: ref).copy(uri = Uri.fromFile(f).toString(), name = f.name, folder = dir.name)
        }
        if (e != null) e.folder.deleteRecursively() else file.delete()
        return out
    }

    /**
     * ✏ A vault video's new name: kept in its note (the file inside the vault keeps its own name,
     * which nobody sees), and used when it's put back in the gallery.
     */
    fun rename(context: Context, e: Entry, name: String): VideoRef {
        val note = File(e.folder, INFO)
        val o = JSONObject(note.readText()).put("name", name)
        val tmp = File(e.folder, "$INFO.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(note)) throw IOException("couldn't rename it")
        return read(e.folder)?.ref ?: throw IOException("couldn't rename it")
    }

    /** Deletes a vault video and its note (🗑 Delete in the private area). */
    fun delete(context: Context, ref: VideoRef): Boolean {
        val e = entryAt(context, ref.uri) ?: return false
        return e.folder.deleteRecursively()
    }

    private fun copy(input: java.io.InputStream, out: java.io.OutputStream, progress: (Long) -> Unit) {
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            progress(n.toLong())
        }
    }

    private fun mimeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        else -> "video/mp4"
    }

    /* ---------- moving several, in the background ---------- */

    /**
     * Moving videos in (or back out) one after another, on its own thread, so it carries on when
     * the screen is turned or left; the screen showing when it's done takes the result.
     */
    class Job(val into: Boolean, val refs: List<VideoRef>, val total: Long) {
        @Volatile var copied = 0L
        @Volatile var index = 0
        @Volatile var cancelled = false
        @Volatile var finished = false
        /** (before, after): the gallery's video and the vault's copy, or the other way round. */
        val done: MutableList<Pair<VideoRef, VideoRef>> = Collections.synchronizedList(ArrayList())
        val failed: MutableList<VideoRef> = Collections.synchronizedList(ArrayList())
        @Volatile var problem: String? = null
        /** A screen has taken the finished job (to remove the gallery's originals and report). */
        var taken = false
    }

    @Volatile var current: Job? = null
        private set
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-vault").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = Collections.synchronizedSet(LinkedHashSet<() -> Unit>())

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun tell() = main.post { listeners.toList().forEach { it() } }

    /** A job still copying. */
    fun busy() = current?.let { !it.finished } == true

    /** The finished job no screen has taken yet, taken now (main thread). */
    fun take(): Job? {
        val j = current ?: return null
        if (!j.finished || j.taken) return null
        j.taken = true
        current = null
        return j
    }

    /**
     * Starts moving [refs] into the vault ([into]) or back to the gallery. Call on the main thread;
     * null if a move is already going. Saved data follows each video as it moves.
     */
    fun start(context: Context, refs: List<VideoRef>, into: Boolean): Job? {
        if (busy()) return null
        val app = context.applicationContext
        val list = if (into) refs.filter { canMoveIn(it) } else refs.filter { VideoFiles.isPrivateFile(app, it.uri) }
        val job = Job(into, list, list.sumOf { maxOf(0L, it.size) })
        current = job
        if (into) Store.setPrivate(list, true)
        io.execute {
            if (into) tidy(app)
            var lastTold = 0L
            val step: (Long) -> Unit = { n ->
                job.copied += n
                val now = System.currentTimeMillis()
                if (now - lastTold > 250) { lastTold = now; tell() }
            }
            for ((i, r) in list.withIndex()) {
                if (job.cancelled) break
                job.index = i
                try {
                    val after = if (into) copyIn(app, r, step) { job.cancelled } else putBack(app, r, step)
                    job.done += r to after
                    // Its clips, edits and history follow it (on the main thread, like all saved-data changes).
                    main.post { Store.relocate(r, after, private = into) }
                } catch (_: CancellationException) {
                    break
                } catch (e: Exception) {
                    job.failed += r
                    job.problem = e.message ?: e.javaClass.simpleName
                }
                tell()
            }
            main.post {
                job.finished = true
                tell()
            }
        }
        tell()
        return job
    }

    /** For tests: waits for the move to finish copying. */
    fun awaitIdleForTest(timeoutMs: Long = 30_000): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (busy() && System.currentTimeMillis() < until) Thread.sleep(20)
        return !busy()
    }

    /** For tests: no move going. */
    fun resetForTest() { current = null }

    /** For tests: a move under way (or done) as if started. */
    internal fun currentForTest(j: Job?) { current = j }
}
