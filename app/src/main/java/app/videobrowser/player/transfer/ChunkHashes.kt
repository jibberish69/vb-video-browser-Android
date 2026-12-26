package app.videobrowser.player.transfer

import app.videobrowser.player.transfer.core.TransferMath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 💾 One `fileId`, one plaintext (docs/ROADMAP-5.md §1.5.1). Sealing is deterministic, so sealing
 * different plaintext under the same `fileId` would reuse GCM nonces under one key. The first time
 * a file is sealed, the SHA-256 of each 1 MiB plaintext chunk is recorded here; every later seal
 * under that id (a resume, a resend, a re-pack, a verify challenge) hashes each chunk before
 * sealing it and compares, and stops before any byte of a changed chunk goes out. The same record
 * keeps the hash of each 1 MiB slice of what was sent (a segment, or a single sealed file), so the
 * whole-file hash of a resumed send needs no re-read (`TransferMath.listHash`).
 *
 * One file per id in [dir] (`noBackupFilesDir/transfer/chunks/`), named `HMAC(Dk, id)` so its name
 * says nothing: an append-only log of fixed-size entries, each sealed with AES-GCM under a key
 * made from `Dk` for that id ([dk], the derived-data key of docs/ROADMAP-5.md §0.5, itself kept
 * wrapped by the Keystore), with a random nonce of its own. An entry is written before the bytes
 * it records leave the phone. A torn last entry (the phone died while writing it) is left out; any
 * other entry that doesn't open makes the record [Log.damaged], which the caller treats as "this
 * file changed" (a new `fileId`), never as "seal again under the same id". Plain-chunk and meta
 * entries are synced to the disk before the call that makes them returns, so no power cut can
 * lose one whose chunk was already sealed and sent; slice entries are synced now and then, as a
 * lost one only makes a resume past it fail (the phone answers `416` to it).
 *
 * The rule holds across instances: any number of them may be made over one [dir] in a process
 * (last night's offers and tonight's). Every record's state is guarded by one lock per file for
 * the whole process, and before each read or write a [Log] makes sure it holds what the file
 * holds now (nothing was appended, cut or deleted since it last looked, by this instance or any
 * other), reading it again when it doesn't. So two instances can never both record chunk i.
 *
 * Plain Java I/O and crypto: tested on the computer.
 */
class ChunkHashes(private val dir: File, dk: ByteArray, private val random: SecureRandom = SecureRandom()) {
    private val dk = dk.copyOf()
    private val logs = HashMap<String, Log>()
    /** How many times a record was synced to the disk (tests). */
    @Volatile internal var syncs = 0L
        private set

    init { require(dk.size == 32) { "Dk is 32 bytes" } }

    /** A chunk was not what was sealed before under this id (or isn't recorded where it must be). */
    class Changed(val id: ByteArray, val chunk: Long) : Exception("changed")

    /** The record of [id] (a `fileId` or `segId`, 16 bytes), read from its file once and then kept. */
    fun log(id: ByteArray): Log = synchronized(logs) {
        require(id.size == 16)
        logs.getOrPut(TransferMath.hex(id)) { Log(id) }
    }

    /** Is anything recorded for [id]? */
    fun has(id: ByteArray): Boolean = file(id).exists()

    /** Forgets [id]'s record (the file was deleted on the PC, or given a new id). */
    fun delete(id: ByteArray) {
        synchronized(logs) { logs.remove(TransferMath.hex(id)) }
        val f = file(id)
        val lock = lockFor(f)
        synchronized(lock) { f.delete(); lock.gen++ }
    }

    /** The record's file: its name is `HMAC(Dk, id)`, so it can't be matched to the id without `Dk`. */
    fun file(id: ByteArray): File = File(dir, TransferMath.hex(mac(dk, NAME, id)) + ".bin")

    /** What is recorded for one id, in order. Thread-safe. */
    inner class Log internal constructor(private val id: ByteArray) {
        private val key = mac(dk, ENTRY_KEY, id)
        private val f = file(id)
        /** The process's one lock for this file, whichever instance reads or writes it. */
        private val lock = lockFor(f)
        private val plain = ArrayList<ByteArray>()
        private val slices = ArrayList<ByteArray>()
        private var meta: ByteArray? = null
        private var bad = false
        private var appended = 0
        /** The file's length, and the lock's [FileLock.gen], when this last matched the file. */
        private var known = 0L
        private var seen = 0L

        init { synchronized(lock) { load() } }

        /** Something in the file didn't open, or was out of order: nothing in it can be trusted. */
        val damaged: Boolean get() = held { bad }
        val plainCount: Long get() = held { plain.size.toLong() }
        val sliceCount: Long get() = held { slices.size.toLong() }
        fun plain(i: Long): ByteArray? = held { plain.getOrNull(i.toInt())?.copyOf() }
        fun slice(i: Long): ByteArray? = held { slices.getOrNull(i.toInt())?.copyOf() }
        fun slices(): List<ByteArray> = held { slices.map { it.copyOf() } }

        /** [block] under the file's lock, on what the file holds now. */
        private inline fun <T> held(block: () -> T): T = synchronized(lock) { fresh(); block() }

        /**
         * Reads the file again when anything wrote, cut or deleted it since this last looked
         * (another instance, or another process): what is kept here must be what is on the disk
         * before anything is compared or appended.
         */
        private fun fresh() {
            if (lock.gen == seen && f.length() == known) return
            plain.clear(); slices.clear(); meta = null; bad = false; appended = 0
            load()
        }

        /**
         * Plain chunk [i] of the file hashes to [hash]. The next chunk after those recorded is
         * recorded (and synced to the disk before this returns); one recorded already must match.
         * Throws [Changed] on a mismatch, for a chunk past the next one (nothing recorded to
         * compare with), and for a damaged record; [java.io.IOException] when the entry can't be
         * written and synced.
         *
         * [sync] false leaves the sync to a later [sync] call: only for a record made before any
         * byte it covers is sealed to go anywhere (`SealedSource.SealedFile.recordAll`).
         */
        fun checkPlain(i: Long, hash: ByteArray, sync: Boolean = true) = held {
            require(hash.size == 32)
            if (bad) throw Changed(id, i)
            when {
                i < plain.size -> if (!MessageDigest.isEqual(plain[i.toInt()], hash)) throw Changed(id, i)
                i == plain.size.toLong() -> { append(KIND_PLAIN, i, hash, sync); plain += hash.copyOf() }
                else -> throw Changed(id, i)
            }
        }

        /**
         * The file's plain meta hashes to [hash]: recorded the first time, compared after (the
         * meta is sealed under its own nonce, so it too may never change under one id), and
         * synced like a plain chunk's. Throws [Changed] (chunk -1) on a mismatch or a damaged
         * record. [sync] as for [checkPlain].
         */
        fun checkMeta(hash: ByteArray, sync: Boolean = true) = held {
            require(hash.size == 32)
            if (bad) throw Changed(id, -1)
            val m = meta
            if (m == null) { append(KIND_META, 0, hash, sync); meta = hash.copyOf() }
            else if (!MessageDigest.isEqual(m, hash)) throw Changed(id, -1)
        }

        /** Everything written so far, synced to the disk (after [checkPlain] or [checkMeta] with `sync = false`). */
        fun sync() = synchronized(lock) {
            if (f.exists()) FileOutputStream(f, true).use { o -> o.fd.sync(); syncs++ }
        }

        /**
         * Slice [i] of what was sent hashes to [hash]: recorded when it's the next one, compared
         * when it's known. False when it differs from what was recorded, or comes out of order.
         */
        fun recordSlice(i: Long, hash: ByteArray): Boolean = held {
            require(hash.size == 32)
            if (bad) return false
            when {
                i < slices.size -> MessageDigest.isEqual(slices[i.toInt()], hash)
                i == slices.size.toLong() -> { append(KIND_SLICE, i, hash); slices += hash.copyOf(); true }
                else -> false
            }
        }

        /** The whole-file hash of what was sent, once every one of its [count] slices is recorded; null before. */
        fun sentSha(count: Long): String? = held {
            if (bad || slices.size.toLong() != count) null else TransferMath.listHashHex(slices)
        }

        /** Reads the file (under [lock]); [known] and [seen] then say what it was read at. */
        private fun load() {
            seen = lock.gen
            known = f.length()
            if (!f.exists()) return
            val b = runCatching { f.readBytes() }.getOrElse { bad = true; return }
            known = b.size.toLong()
            val whole = b.size / ENTRY * ENTRY
            var at = 0
            while (at < whole) {
                val e = open(b, at) ?: run { bad = true; return }
                val (kind, index, hash) = e
                if (kind == KIND_META) {
                    if (index != 0L || meta != null) { bad = true; return }
                    meta = hash
                } else {
                    val list = if (kind == KIND_PLAIN) plain else slices
                    if (index != list.size.toLong() || (kind != KIND_PLAIN && kind != KIND_SLICE)) { bad = true; return }
                    list += hash
                }
                at += ENTRY
            }
            // A torn last entry (cut short as it was written) goes, so the next one lines up.
            if (b.size != whole) {
                runCatching { java.io.RandomAccessFile(f, "rw").use { it.setLength(whole.toLong()) } }
                    .onSuccess { known = whole.toLong(); lock.gen++; seen = lock.gen }
                    .onFailure { bad = true }
            }
            appended = whole / ENTRY
        }

        private fun open(b: ByteArray, at: Int): Triple<Int, Long, ByteArray>? = runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, b, at, NONCE))
            c.updateAAD(id)
            val p = c.doFinal(b, at + NONCE, ENTRY - NONCE)
            val bb = ByteBuffer.wrap(p)
            val kind = bb.get().toInt()
            val index = bb.long
            val hash = ByteArray(32).also { bb.get(it) }
            Triple(kind, index, hash)
        }.getOrNull()

        /**
         * Adds one entry. [sync]: on the disk before this returns (a failed sync throws). Without
         * it, slice entries are still synced now and then (and at the start).
         */
        private fun append(kind: Int, index: Long, hash: ByteArray, sync: Boolean = false) {
            val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
            val p = ByteBuffer.allocate(PLAIN).put(kind.toByte()).putLong(index).put(hash).array()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(id)
            val entry = ByteArrayOutputStream(ENTRY).apply { write(nonce); write(c.doFinal(p)) }.toByteArray()
            check(entry.size == ENTRY)
            dir.mkdirs()
            // Whatever fails from here on, the next call reads the file again rather than trust this.
            seen = -1
            lock.gen++
            FileOutputStream(f, true).use { o ->
                o.write(entry)
                o.flush()
                appended++
                known += ENTRY
                // flush() hands it to the kernel, so a process that dies keeps it. A plain or meta
                // entry must also outlive a power cut, as the chunk it records may go out next.
                if (sync) { o.fd.sync(); syncs++ }
                else if (kind == KIND_SLICE && appended % SYNC_EVERY == 1) runCatching { o.fd.sync(); syncs++ }
            }
            seen = lock.gen
        }
    }

    companion object {
        private const val KIND_PLAIN = 1
        private const val KIND_SLICE = 2
        private const val KIND_META = 3
        private const val NONCE = 12
        /** kind (1) · index (8) · SHA-256 (32). */
        private const val PLAIN = 1 + 8 + 32
        /** nonce · sealed entry · tag. */
        const val ENTRY = NONCE + PLAIN + 16
        private const val SYNC_EVERY = 64
        private val NAME = "vb chunk hashes name".toByteArray()
        private val ENTRY_KEY = "vb chunk hashes key".toByteArray()

        private fun mac(key: ByteArray, label: ByteArray, id: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")); update(label); update(id) }.doFinal()

        /** One per record file in the process; [gen] goes up each time anything writes, cuts or deletes it. */
        private class FileLock { var gen = 0L }
        private val locks = HashMap<String, FileLock>()

        private fun lockFor(f: File): FileLock {
            val path = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            return synchronized(locks) { locks.getOrPut(path) { FileLock() } }
        }

        /** The folder the phone keeps them in: `noBackupFilesDir/transfer/chunks/`. */
        fun dirIn(noBackupFilesDir: File) = File(noBackupFilesDir, "transfer/chunks")
    }
}
