package app.videobrowser.desk.store

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.background.Mailbox
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * 🗄 The PC's store folder for files the phone sends (ROADMAP-5 §1.5, §3.4): sealed records,
 * segments, and later videos moved off the phone. The PC only ever holds what it is given: it
 * never gets a key for any of it.
 *
 * - **Writing:** into `<name>.part`; [Writer.commit] flushes it to disk (`force(true)`), renames
 *   it into place, then **reads it back from disk** and computes its whole-file hash
 *   ([TransferMath.listHash] of its 1 MiB slices). A file whose read-back differs from what was
 *   written is deleted ([Corrupt]). A crash before the rename leaves only the `.part`, which no
 *   reader sees and which a later pull resumes from its last whole MiB.
 * - **Checking:** [rangeHashes] reads the asked ranges again, for the phone's challenge.
 * - **Space:** a write is refused ([Full]) unless [MIN_FREE] plus what is still to come is free.
 * - **One VB Desk per folder:** [open] takes a lock on the folder; a second process (or a second
 *   store on the same folder) gets [Locked].
 *
 * Paths are relative to [root], made of plain names only (letters, digits, `.`, `_`, `-`).
 * Nothing about any file is logged.
 */
class BlobStore private constructor(
    val root: Path,
    /** Null for a [reader]. */
    private val lockChannel: FileChannel?,
    private val lock: FileLock?,
    private val freeSpace: (Path) -> Long,
    /** Called between the rename and the read-back (the tests flip a byte there). */
    internal val beforeReadBack: (Path) -> Unit,
) : Closeable {
    class Locked : IOException("Another VB Desk is using this store folder")
    class Full : IOException("pc_full")
    class Corrupt : IOException("The file read back from disk isn't what was written")

    /** A file as stored: its size and whole-file hash (hex), read back from disk. */
    data class Stored(val size: Long, val sha256: String)

    fun path(rel: String): Path {
        require(validRel(rel)) { "Not a store path" }
        return root.resolve(rel.replace('/', java.io.File.separatorChar))
    }

    fun exists(rel: String): Boolean = Files.isRegularFile(path(rel))
    fun size(rel: String): Long? = path(rel).takeIf(Files::isRegularFile)?.let(Files::size)

    /** How far a half-written `.part` got, on the 1 MiB grid (where a pull may resume). */
    fun partSize(rel: String): Long {
        val p = part(rel)
        if (!Files.isRegularFile(p)) return 0
        return Files.size(p) / TransferMath.SLICE * TransferMath.SLICE
    }

    /**
     * Starts (or resumes, at [from], which must be on the 1 MiB grid and at most [partSize]) the
     * file [rel], which will be [size] bytes. Refused with [Full] when the disk can't take it.
     */
    fun writer(rel: String, size: Long, from: Long = 0): Writer {
        if (lock == null) throw IOException("This folder is open for reading only")
        require(size >= 0 && from >= 0 && from <= size && from % TransferMath.SLICE == 0L) { "Not a resume point" }
        val target = path(rel)
        Files.createDirectories(target.parent)
        val part = part(rel)
        if (from > 0 && partSize(rel) < from) throw IOException("Nothing to resume from there")
        if (freeSpace(target.parent) < MIN_FREE + (size - from)) throw Full()
        return Writer(rel, target, part, size, from)
    }

    /** One file being written. Not thread-safe; [close] without [commit] keeps the `.part` for a resume. */
    inner class Writer internal constructor(
        val rel: String, private val target: Path, private val part: Path, val size: Long, from: Long,
    ) : Closeable {
        private val ch: FileChannel = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ)
        private val slices = ArrayList<ByteArray>()
        private val hasher = TransferMath.SliceHasher(0) { _, h -> slices += h }
        var written: Long = from; private set

        init {
            try {
                ch.truncate(from)
                // The part already there is hashed again from disk, so the whole hash covers it.
                if (from > 0) readInto(ch, 0, from, hasher::update)
                ch.position(from)
            } catch (e: IOException) { ch.close(); throw e }
        }

        fun write(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
            if (written + len > size) throw IOException("More than the file's size")
            val buf = ByteBuffer.wrap(b, off, len)
            while (buf.hasRemaining()) ch.write(buf)
            hasher.update(b, off, len)
            written += len
        }

        /** Copies [input] to the end of the file (at most what is still missing); the bytes taken. */
        fun copy(input: InputStream): Long {
            val buf = ByteArray(256 * 1024)
            var n = 0L
            while (written < size) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), size - written).toInt())
                if (r < 0) break
                write(buf, 0, r); n += r
            }
            return n
        }

        /** Flushes, renames into place, reads back and checks. The file is then visible. */
        fun commit(): Stored {
            if (written != size) throw IOException("Short file")
            hasher.finish()
            val sent = TransferMath.listHashHex(slices)
            ch.force(true)
            ch.close()
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            beforeReadBack(target)
            val back = hashOf(rel)
            if (back.size != size || !TransferMath.sameHex(back.sha256, sent)) { Files.deleteIfExists(target); throw Corrupt() }
            return back
        }

        /** Drops the file being written, `.part` and all. */
        fun abort() { runCatching { ch.close() }; Files.deleteIfExists(part) }

        override fun close() { runCatching { ch.close() } }
    }

    /** [rel]'s size and whole-file hash, read from disk now. */
    fun hashOf(rel: String): Stored {
        val p = path(rel)
        FileChannel.open(p, StandardOpenOption.READ).use { ch ->
            val size = ch.size()
            val slices = ArrayList<ByteArray>()
            val h = TransferMath.SliceHasher(0) { _, s -> slices += s }
            readInto(ch, 0, size, h::update)
            h.finish()
            return Stored(size, TransferMath.listHashHex(slices))
        }
    }

    /** A challenge's answers: SHA-256(nonce ‖ bytes) of each inclusive range, read from disk again. */
    fun rangeHashes(rel: String, nonce: ByteArray, ranges: List<LongRange>): List<String> {
        FileChannel.open(path(rel), StandardOpenOption.READ).use { ch ->
            val size = ch.size()
            return ranges.map { r ->
                require(r.first >= 0 && r.last >= r.first && r.last < size && r.last - r.first < MAX_RANGE) { "Not a range of this file" }
                val md = java.security.MessageDigest.getInstance("SHA-256")
                md.update(nonce)
                readInto(ch, r.first, r.last - r.first + 1) { b, o, l -> md.update(b, o, l) }
                TransferMath.hex(md.digest())
            }
        }
    }

    /** The bytes [start] to [end] (inclusive; cut at the file's end) of [rel], as a stream. */
    fun open(rel: String, start: Long, end: Long): InputStream {
        val ch = FileChannel.open(path(rel), StandardOpenOption.READ)
        ch.position(start)
        val len = minOf(end, ch.size() - 1) - start + 1
        val inner = java.nio.channels.Channels.newInputStream(ch)
        return object : java.io.FilterInputStream(inner) {
            private var left = len.coerceAtLeast(0)
            override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
            override fun read(b: ByteArray, off: Int, l: Int): Int {
                if (left <= 0) return -1
                val n = super.read(b, off, minOf(l.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
        }
    }

    fun delete(rel: String) {
        if (lock == null) throw IOException("This folder is open for reading only")
        Files.deleteIfExists(path(rel)); Files.deleteIfExists(part(rel))
    }

    /** The store folder's free space. */
    fun free(): Long = freeSpace(root)

    private fun part(rel: String): Path = path(rel).let { it.resolveSibling(it.fileName.toString() + PART) }

    private val key: Any? = if (lockChannel == null) null else keyOf(root)

    /**
     * False when the folder went from under this store (its drive was pulled out, or it was moved), also when
     * one is in its place again: the lock is dead then, and the folder must be opened anew.
     */
    fun alive(): Boolean = lockChannel != null && Files.isRegularFile(root.resolve(LOCK)) && keyOf(root) == key && runCatching { lockChannel!!.size() }.isSuccess

    override fun close() { runCatching { lock?.release() }; runCatching { lockChannel?.close() } }

    companion object {
        /** Kept free on the PC's disk beyond each file (§1.5). */
        const val MIN_FREE = 2L shl 30
        const val PART = ".part"
        const val LOCK = ".vbdesk-lock"
        /** No challenge range is larger than a few slices. */
        const val MAX_RANGE = 16L shl 20

        private val NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{0,127}$")

        /** Plain names joined by `/`: no `..`, nothing absolute, no `.part` (that's ours). */
        fun validRel(rel: String): Boolean {
            val parts = rel.split('/')
            return parts.size in 1..6 && parts.all { NAME.matches(it) && it != "." && it != ".." } && !rel.endsWith(PART)
        }

        /** Opens the store at [root] (made if missing) and locks it for this VB Desk. */
        fun open(root: Path, freeSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace }, beforeReadBack: (Path) -> Unit = {}): BlobStore {
            Files.createDirectories(root)
            val ch = FileChannel.open(root.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try { ch.tryLock() } catch (e: OverlappingFileLockException) { null } catch (e: IOException) { null }
            if (lock == null) { ch.close(); throw Locked() }
            return BlobStore(root, ch, lock, freeSpace, beforeReadBack)
        }

        /**
         * [root] for reading only, without its lock: when it can't be opened (a drive that takes no writes, another VB
         * Desk that has it), its files can still be played. Files only ever appear in it whole, by a rename.
         */
        fun reader(root: Path): BlobStore = BlobStore(root, null, null, { Files.getFileStore(it).usableSpace }, {})

        /** Which file [root]'s lock is (null on Windows, where an open lock keeps the folder from being renamed). */
        private fun keyOf(root: Path): Any? = runCatching { Files.readAttributes(root.resolve(LOCK), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey() }.getOrNull()

        private fun readInto(ch: FileChannel, from: Long, len: Long, sink: (ByteArray, Int, Int) -> Unit) {
            val buf = ByteBuffer.allocate(1 shl 20)
            var pos = from
            val end = from + len
            while (pos < end) {
                buf.clear()
                buf.limit(minOf(buf.capacity().toLong(), end - pos).toInt())
                val n = ch.read(buf, pos)
                if (n < 0) throw IOException("Short read")
                sink(buf.array(), 0, n)
                pos += n
            }
        }
    }
}

/**
 * 🔁 The PC's half of moving files with the phone (ROADMAP-5 §1.4, §1.5): pulling a file into the
 * [store] and reporting it (`/v1/stored`), answering the phone's challenges (`/v1/verify`), and
 * sending bytes the phone asks for (`fetch` events, answered by `POST /v1/put`). [locate] maps a
 * `store` and `fileId` from the phone to the file's path in the store (null: not here); which
 * folder holds what is the owning item's business (backups, offload).
 *
 * Every request is a background one; nothing here is logged or shown (these are sealed events).
 */
class BlobLink(
    private val client: PhoneClient,
    private val store: BlobStore,
    private val locate: (store: String, fileId: String) -> String?,
) {
    /** What a pull came to. */
    sealed class Pulled {
        /** Stored, read back, and the phone agreed with its size and hash. */
        class Verified(val stored: BlobStore.Stored) : Pulled()
        /** The phone said the hash is wrong every time ([MAX_PULLS]); the file is gone. */
        object Refused : Pulled()
        /** No room on this PC: reported to the phone as `pc_full`. */
        object Full : Pulled()
        /** The phone has no such file for this PC (404), or answered something else. */
        class Failed(val status: Int) : Pulled()
    }

    /**
     * Pulls `GET [path]` into [rel] ([size] bytes), resuming a `.part` from its last whole MiB,
     * then reports it with `POST /v1/stored` for [storeName] and [fileId]. A 409 deletes it and
     * pulls again, at most [MAX_PULLS] times in all. I/O failures throw (the next window resumes).
     * A file already in place at its full size (stored before, its report never answered) is read
     * back and reported again, not pulled again. A resume the phone refuses (`416`: it didn't
     * record that much as sent, or the file is another one now) deletes the `.part` and pulls
     * from byte 0 at once (docs/DESK.md §8.18); that restart isn't counted as a pull.
     */
    fun pull(path: String, rel: String, size: Long, storeName: String, fileId: String): Pulled {
        if (store.size(rel) == size) {
            val st = store.hashOf(rel)
            when (stored(storeName, fileId, st, full = false)) {
                200 -> return Pulled.Verified(st)
                409 -> store.delete(rel)
                else -> return Pulled.Failed(0)
            }
        }
        var pulls = 0
        while (pulls < MAX_PULLS) {
            val from = store.partSize(rel).coerceAtMost(size).let { it - it % TransferMath.SLICE }
            val w = try { store.writer(rel, size, from) } catch (e: BlobStore.Full) {
                stored(storeName, fileId, null, full = true); return Pulled.Full
            }
            try {
                if (w.written < size) {
                    val refused = client.stream(path, range = if (from > 0) "bytes=$from-" else null).use { s ->
                        // Not resumable from there: what the .part holds is dropped, and the pull starts again from 0.
                        if (s.status == 416 && from > 0) { w.abort(); return@use true }
                        if (s.status != 200 && s.status != 206) { w.close(); return Pulled.Failed(s.status) }
                        if (s.status == 200 && from > 0) throw IOException("The phone didn't resume")
                        w.copy(s.body)
                        false
                    }
                    if (refused) continue
                }
                pulls++
                if (w.written != size) { w.close(); throw IOException("Short pull") }
                val st = w.commit()
                when (stored(storeName, fileId, st, full = false)) {
                    200 -> return Pulled.Verified(st)
                    409 -> store.delete(rel)
                    else -> return Pulled.Failed(0)
                }
            } catch (e: BlobStore.Corrupt) {
                store.delete(rel)
            } finally { w.close() }
        }
        return Pulled.Refused
    }

    /** `POST /v1/stored`; the status. */
    fun stored(storeName: String, fileId: String, st: BlobStore.Stored?, full: Boolean): Int {
        val body = if (full || st == null) J.obj("store" to storeName, "fileId" to fileId, "error" to "pc_full")
        else J.obj("store" to storeName, "fileId" to fileId, "size" to st.size, "sha256" to st.sha256)
        return client.call("POST", "/v1/stored", body.toString().toByteArray(Charsets.UTF_8), background = true).status
    }

    /**
     * A `verify` event: the whole hash and each range's hash, read from disk again, to
     * `POST /v1/verify/{reqId}`. A file not here gets hashes of nothing, so the phone's check fails.
     */
    fun verify(e: Mailbox.Event): Int {
        val b = e.body
        val reqId = b.str("reqId").takeIf(::validReqId) ?: return 0
        val rel = locate(b.str("store"), b.str("fileId"))?.takeIf(store::exists)
        val nonce = DeskMath.unb64u(b.str("nonce")) ?: return 0
        val ranges = b.arr("ranges").mapNotNull { r ->
            val a = r as? JsonArray ?: return@mapNotNull null
            val x = (a.getOrNull(0) as? JsonPrimitive)?.content?.toLongOrNull()
            val y = (a.getOrNull(1) as? JsonPrimitive)?.content?.toLongOrNull()
            if (x == null || y == null) null else x..y
        }
        val (whole, hashes) = if (rel == null) "" to ranges.map { "" } else {
            val st = store.hashOf(rel)
            st.sha256 to runCatching { store.rangeHashes(rel, nonce, ranges) }.getOrElse { ranges.map { "" } }
        }
        val body = J.obj("sha256" to whole, "ranges" to hashes).toString().toByteArray(Charsets.UTF_8)
        return client.call("POST", "/v1/verify/$reqId", body, background = true).status
    }

    /**
     * A `fetch` event: the bytes `start..end` of the file, to `POST /v1/put/{reqId}` with
     * `X-VB-Total`; never more than [TransferMath.CHUNK_REQ]. A missing file or a disk error
     * posts nothing but `X-VB-Error`; [lacking] says which, for a file or range that can't be had.
     */
    fun fetch(e: Mailbox.Event, lacking: () -> String = { "missing" }): Int {
        val b = e.body
        val reqId = b.str("reqId").takeIf(::validReqId) ?: return 0
        val start = b.long("start", -1)
        val end = b.long("end", -1)
        val rel = locate(b.str("store"), b.str("fileId"))
        val total = rel?.let { runCatching { store.size(it) }.getOrNull() }
        if (rel == null || total == null) return error(reqId, lacking())
        if (start < 0 || end < start || end - start + 1 > TransferMath.CHUNK_REQ || start >= total) return error(reqId, lacking())
        val len = minOf(end, total - 1) - start + 1
        // Every stream handed to the upload is closed here, whatever happened: the JDK closes one
        // only when it has read it to the end, so a phone that answers or hangs up early would
        // leave the file open (and on Windows, an open file can't be deleted or packed again).
        val opened = java.util.concurrent.CopyOnWriteArrayList<java.io.InputStream>()
        return try {
            client.upload("/v1/put/$reqId", len, { store.open(rel, start, end).also { opened += it } }, listOf("X-VB-Total" to "$total")).status
        } catch (x: IOException) {
            // A body that couldn't be read: the phone gets told, when it still listens.
            runCatching { error(reqId, "io") }.getOrDefault(0)
        } finally {
            for (s in opened) runCatching { s.close() }
        }
    }

    private fun error(reqId: String, what: String): Int =
        client.call("POST", "/v1/put/$reqId", ByteArray(0), headers = listOf("X-VB-Error" to what), contentType = "application/octet-stream", background = true).status

    companion object {
        const val MAX_PULLS = 3
        private val REQ_ID = Regex("^[A-Za-z0-9_-]{22}$")
        fun validReqId(s: String): Boolean = REQ_ID.matches(s)
    }
}
