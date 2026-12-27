package app.videobrowser.player.offload

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

/**
 * 📲 Brings a video kept only on the PC back to the phone (docs/ROADMAP-5.md §13.1). Off the main thread.
 *
 * It is written where nobody sees it yet (a gallery entry still pending; a hidden file on Android 9 and
 * earlier; the vault for one that is private by now), synced, and read whole again. Only bytes that are
 * exactly those that once went are shown, and only once the record names the new file on disk does the
 * video count as back. The PC keeps its copy until the owner says otherwise ([deletePcCopy]).
 * Stopped, it goes on where it was.
 */
class BringBack(private val hub: OffloadHub) {
    enum class End { DONE, STOPPED, UNREACHABLE, NO_SPACE, /** The PC's bytes aren't the ones that went, twice. */ DAMAGED, /** The PC can't find it now. */ MISSING, FAILED }

    private val c: Context = hub.c
    private val index = hub.index

    /** For tests: the room left where the phone keeps its videos. */
    @Volatile internal var free: () -> Long = { runCatching { @Suppress("DEPRECATION") Environment.getExternalStorageDirectory().usableSpace }.getOrDefault(0L) }

    /** A file read and written at places of its own. */
    private class Rw(private val from: FileChannel, private val to: FileChannel, private val done: Closeable) : Closeable {
        val size: Long get() = to.size()
        fun cut(at: Long) { if (to.size() > at) to.truncate(at) }
        fun read(b: ByteBuffer, pos: Long) = from.read(b, pos)
        fun write(b: ByteBuffer, pos: Long) = to.write(b, pos)
        fun sync() = to.force(true)
        override fun close() { runCatching { done.close() } }
    }

    /** Somewhere a video is written before anybody sees it. */
    private interface Place {
        fun open(): Rw
        /** Shows it, whole: the video at its new address. Throws when it can't. */
        fun show(): VideoRef
        fun drop()
    }

    /** Brings [id] back. [progress]: bytes that have come. */
    fun bring(id: String, stop: () -> Boolean, progress: (Long) -> Unit = {}): End {
        val e = index.get(id)
        val at = Store.storedAt(VideoRef.STORED_SCHEME + id)
        if (e != null && e.state != State.MOVED) return if (e.state == State.BACK) End.DONE else End.FAILED
        val ref = at?.ref ?: e?.ref ?: return End.FAILED
        val d = (if (e != null) hub.device(e.fp) else hub.pc()) ?: return End.UNREACHABLE
        hub.come(d, stop)?.let { return if (it == OffloadHub.End.STOPPED) End.STOPPED else End.UNREACHABLE }
        // The phone's own hash of what went, or what the PC says when this phone's list was lost.
        val sha = e?.sha?.ifEmpty { null } ?: hub.listed(d.fp)?.files?.firstOrNull { it.id == id && it.state == OffloadInventory.OK }?.sha ?: return End.FAILED
        val private = Store.isPrivate(ref.key)
        val place = runCatching { if (private) InVault(ref) else gallery(id, ref) }.getOrNull() ?: return End.FAILED
        val end = runCatching { fill(place, d, id, ref.size, sha, stop, progress) }.getOrDefault(End.FAILED)
        if (end != End.DONE) { if (end == End.DAMAGED || private) { place.drop(); index.edit { update(id) { it.copy(into = "") } } }; return end }
        // Hidden while it came: nothing of it is shown. It goes to the vault instead, from the start.
        if (Store.isPrivate(ref.key) != private) { place.drop(); index.edit { update(id) { it.copy(into = "") } }; return if (private) End.FAILED else bring(id, stop, progress) }
        val now = runCatching { place.show() }.getOrElse { place.drop(); index.edit { update(id) { it.copy(into = "") } }; return End.FAILED }
        val stored = ref.asStored(id)
        val ok = Store.batch {
            if (Store.isPrivate(ref.key) != private) false
            else { Store.relocate(Store.get(ref.key)?.ref?.takeIf { it.storedId == id } ?: stored, now, private); true }
        }
        if (!ok || !Store.saveNow()) {
            if (ok) Store.batch { Store.relocate(now, now.copy(uri = stored.uri, name = ref.name, mediaId = -1), Store.isPrivate(now.key)) }
            place.drop(); index.edit { update(id) { it.copy(into = "") } }
            return End.FAILED
        }
        index.edit {
            val x = (this[id] ?: if (private) null else OffloadIndex.Entry(id, ref, d.fp, d.name, sha = sha))
            when {
                // 🔒 The vault has it now: the PC's plain copy goes, as for any video hidden while the phone has it.
                private -> put(OffloadIndex.Drop(id, d.fp, sha, ref.size, hub.now(), quiet = true))
                x != null -> put(x.copy(ref = now, state = State.BACK, stamp = OffloadFiles.stamp(c, now), proof = "", into = "", problem = null))
            }
        }
        OffloadNotice.update(c, index)
        return End.DONE
    }

    /** The owner said the PC's copy may go too. Only while the phone's file is that very video, read whole now. */
    fun deletePcCopy(id: String): Boolean {
        val e = index.get(id)?.takeIf { it.state == State.BACK } ?: return false
        if (hub.twin(e.ref, e.ref.size, e.sha) == null || !Store.saveNow()) return false
        if (!index.edit { this[id]?.takeIf { it.state == State.BACK }?.let { letGo(it, hub.now(), chosen = false) } }) return false
        hub.pc()?.let { hub.askDrops(it) }
        return true
    }

    /* ---------- the bytes ---------- */

    private fun fill(p: Place, d: DeskPairing.Device, id: String, size: Long, sha: String, stop: () -> Boolean, progress: (Long) -> Unit): End {
        repeat(2) { round ->
            p.open().use { ch ->
                if (round > 0) ch.cut(0)
                var at = minOf(ch.size, size) / TransferMath.CHUNK_REQ * TransferMath.CHUNK_REQ
                ch.cut(at)
                if (free() < size - at + ROOM) return End.NO_SPACE
                while (at < size) {
                    if (stop()) return End.STOPPED
                    val n = piece(d, id, at, size, ch, stop) ?: return when {
                        stop() -> End.STOPPED
                        lastFailure == "missing" -> End.MISSING
                        else -> End.UNREACHABLE
                    }
                    at += n
                    progress(at)
                }
                ch.sync()
            }
            // Read back from the file itself, not from what was written.
            val same = p.open().use { back ->
                val done = ArrayList<ByteArray>()
                val h = TransferMath.SliceHasher { _, b -> done += b }
                val buf = ByteBuffer.allocate(256 * 1024)
                var pos = 0L
                while (pos < size) {
                    if (stop()) return End.STOPPED
                    buf.clear()
                    val n = back.read(buf, pos); if (n <= 0) break
                    h.update(buf.array(), 0, n); pos += n
                }
                h.finish()
                pos == size && back.size == size && TransferMath.sameHex(TransferMath.listHashHex(done), sha)
            }
            if (same) return End.DONE
        }
        return End.DAMAGED
    }

    private var lastFailure: String? = null

    /** The next piece from [at], written to [ch]. How long it was, or null when it didn't come (three times). */
    private fun piece(d: DeskPairing.Device, id: String, at: Long, size: Long, ch: Rw, stop: () -> Boolean): Long? {
        repeat(TRIES) {
            if (stop() || hub.come(d, stop) != null) return null
            val end = minOf(at + TransferMath.CHUNK_REQ, size) - 1
            val f = hub.upload.fetch(d, id, at, end, OffloadHub.STORE, DeskEvents.Kind.SEALED) ?: return@repeat
            val s = f.take(TAKE_MS)
            lastFailure = f.failure
            if (s == null || f.total != size) { f.giveUp(); if (f.failure == "missing") return null; return@repeat }
            val ok = runCatching {
                val b = ByteArray(64 * 1024)
                var pos = at
                while (pos <= end) {
                    if (stop()) return@runCatching false
                    val n = s.read(b, 0, minOf(b.size.toLong(), end + 1 - pos).toInt()); if (n < 0) break
                    val w = ByteBuffer.wrap(b, 0, n)
                    while (w.hasRemaining()) pos += ch.write(w, pos)
                }
                pos == end + 1
            }.getOrDefault(false)
            if (ok && f.done()) return end + 1 - at
            f.giveUp()
        }
        return null
    }

    /* ---------- the places ---------- */

    private fun gallery(id: String, ref: VideoRef): Place {
        val e = index.get(id)
        // Where an earlier try was stopped, if Android still has it pending.
        val had = e?.into?.takeIf { it.isNotEmpty() }
        if (Build.VERSION.SDK_INT >= 29) {
            val u = had?.takeIf { OffloadFiles.row(c, it).where == OffloadFiles.Where.UNKNOWN && runCatching { c.contentResolver.openFileDescriptor(Uri.parse(it), "rw")!!.close() }.isSuccess } ?: insert(ref, e)
            if (u != had && !index.edit { update(id) { it.copy(into = u) } }) { runCatching { c.contentResolver.delete(Uri.parse(u), null, null) }; throw IOException() }
            return InGallery(Uri.parse(u), ref)
        }
        @Suppress("DEPRECATION")
        val movies = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VideoFiles.FOLDER)
        val f = had?.let { File(it) }?.takeIf { it.isFile } ?: run {
            val dir = e?.path?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile }?.takeIf { (it.isDirectory || it.mkdirs()) && it.canWrite() } ?: movies.apply { mkdirs() }
            File(dir, ".vb-$id.part")
        }
        if (f.path != had && !index.edit { update(id) { it.copy(into = f.path) } }) throw IOException()
        return InFolder(f, ref, e?.taken ?: 0)
    }

    @androidx.annotation.RequiresApi(29)
    private fun insert(ref: VideoRef, e: OffloadIndex.Entry?): String {
        val own = e?.path?.takeIf { p -> listOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_PICTURES).any { p.startsWith("$it/") } }
        for (rel in listOfNotNull(own, Environment.DIRECTORY_MOVIES + "/" + VideoFiles.FOLDER + "/")) {
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, ref.name)
                put(MediaStore.Video.Media.MIME_TYPE, e?.mime?.ifEmpty { null } ?: mimeOf(ref.name))
                put(MediaStore.Video.Media.RELATIVE_PATH, rel)
                if ((e?.taken ?: 0) > 0) put(MediaStore.Video.Media.DATE_TAKEN, e!!.taken)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            runCatching { c.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v) }.getOrNull()?.let { return it.toString() }
        }
        throw IOException("Android didn't make room for the video")
    }

    @androidx.annotation.RequiresApi(29)
    private inner class InGallery(private val u: Uri, private val ref: VideoRef) : Place {
        override fun open(): Rw {
            val fd = c.contentResolver.openFileDescriptor(u, "rw") ?: throw IOException()
            val i = java.io.FileInputStream(fd.fileDescriptor); val o = java.io.FileOutputStream(fd.fileDescriptor)
            return Rw(i.channel, o.channel) { runCatching { i.close() }; runCatching { o.close() }; fd.close() }
        }
        override fun show(): VideoRef {
            if (c.contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) <= 0) throw IOException()
            val (name, folder) = c.contentResolver.query(u, arrayOf(MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.BUCKET_DISPLAY_NAME), null, null, null)!!.use { r ->
                check(r.moveToFirst()); (r.getString(0) ?: ref.name) to (r.getString(1) ?: ref.folder)
            }
            val now = ref.copy(uri = u.toString(), name = name, folder = folder, mediaId = runCatching { ContentUris.parseId(u) }.getOrDefault(-1L))
            app.videobrowser.player.dedupe.KeepCheck.fileProblem(c, now)?.let { throw IOException(it) }
            return now
        }
        override fun drop() { runCatching { c.contentResolver.delete(u, null, null) } }
    }

    private fun rw(f: File) = RandomAccessFile(f, "rw").let { Rw(it.channel, it.channel, it) }

    private inner class InFolder(private val part: File, private val ref: VideoRef, private val taken: Long) : Place {
        private var shown: File? = null
        override fun open() = rw(part)
        override fun show(): VideoRef {
            val f = File(part.parentFile, ExportPlan.unique(ref.name) { File(part.parentFile, it).exists() })
            if (!part.renameTo(f)) throw IOException()
            shown = f
            if (taken > 0) f.setLastModified(taken)
            OffloadFiles.syncDir(f.parentFile)
            // The address the gallery gives it, so it can go to the PC again; its own until that is told.
            val u = scan(f)
            val now = ref.copy(uri = u?.toString() ?: Uri.fromFile(f).toString(), name = f.name, folder = f.parentFile!!.name, mediaId = u?.let { runCatching { ContentUris.parseId(it) }.getOrNull() } ?: -1L)
            app.videobrowser.player.dedupe.KeepCheck.fileProblem(c, now)?.let { throw IOException(it) }
            return now
        }
        private fun scan(f: File): Uri? {
            val told = java.util.concurrent.CountDownLatch(1)
            var u: Uri? = null
            android.media.MediaScannerConnection.scanFile(c, arrayOf(f.path), arrayOf(mimeOf(f.name))) { _, x -> u = x; told.countDown() }
            told.await(10, java.util.concurrent.TimeUnit.SECONDS)
            return u?.takeIf { OffloadFiles.inGallery(VideoRef(it.toString(), f.name, f.length())) }
        }
        override fun drop() { part.delete(); shown?.delete() }
    }

    private inner class InVault(private val ref: VideoRef) : Place {
        private val folder = File(Vault.dir(c), UUID.randomUUID().toString().substring(0, 12)).apply { if (!mkdirs()) throw IOException() }
        private val part = File(folder, ".part")
        override fun open() = rw(part)
        override fun show(): VideoRef {
            val f = File(folder, VideoFiles.safeName(ref.name, null))
            if (!part.renameTo(f)) throw IOException()
            val modified = if (ref.modified > 0) ref.modified else System.currentTimeMillis()
            f.setLastModified(modified)
            val tmp = File(folder, "info.json.tmp")
            tmp.writeText(JSONObject().put("file", f.name).put("bytes", f.length()).put("name", ref.name).put("size", ref.size)
                .put("durationMs", ref.durationMs).put("width", ref.width).put("height", ref.height).put("modified", modified).toString())
            if (!OffloadFiles.sync(tmp) || !tmp.renameTo(File(folder, "info.json"))) throw IOException()
            OffloadFiles.syncDir(folder); OffloadFiles.syncDir(folder.parentFile)
            return Vault.entryAt(c, Uri.fromFile(f).toString())?.ref ?: throw IOException()
        }
        override fun drop() { folder.deleteRecursively() }
    }

    companion object {
        /** Room left on the phone after a video came back. */
        const val ROOM = 200L * 1024 * 1024
        private const val TRIES = 3
        private const val TAKE_MS = 60_000L

        internal fun mimeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
            "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "mov" -> "video/quicktime"; "3gp" -> "video/3gpp"; "avi" -> "video/x-msvideo"; "ts", "mts", "m2ts" -> "video/mp2t"
            else -> "video/mp4"
        }
    }
}
