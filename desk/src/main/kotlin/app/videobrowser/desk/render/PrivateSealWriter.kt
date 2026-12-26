package app.videobrowser.desk.render

import app.videobrowser.player.pcvault.VaultCrypto
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * 🔏 A private render straight from ffmpeg's pipe into a sealed `.vbv` (ROADMAP-5 §9.3): nothing
 * unsealed ever reaches the disk. It goes into `<fileId>.vbv.part`; [finish] seals the
 * description once, renames it, and reads the whole file back.
 *
 * One writer is one try at one new file id: sealing anything else with the same [fileKey] and id
 * would give the encryption away, so a second try MUST ask the phone for another id, and a writer
 * refuses to be used twice or to write over a file with its id. It owns [fileKey] and zeroes it
 * at [finish] and at [close].
 */
class PrivateSealWriter(
    private val dir: Path,
    private val fileId: ByteArray,
    private val fileKey: ByteArray,
    private val seals: Seals = Seals.Vault,
) : AutoCloseable {
    /** The two kinds of sealing it does (the tests count them). */
    interface Seals {
        fun chunks(key: ByteArray, id: ByteArray, input: InputStream, out: OutputStream, cancelled: () -> Boolean): Long
        fun meta(key: ByteArray, id: ByteArray, meta: ByteArray): ByteArray

        object Vault : Seals {
            override fun chunks(key: ByteArray, id: ByteArray, input: InputStream, out: OutputStream, cancelled: () -> Boolean) =
                VaultCrypto.sealChunks(key, id, input, out, cancelled = cancelled)
            override fun meta(key: ByteArray, id: ByteArray, meta: ByteArray) = VaultCrypto.sealReservedMeta(key, id, meta)
        }
    }

    init { require(fileId.size == 16 && fileKey.size == VaultCrypto.KEY_BYTES) }

    private enum class State { NEW, WRITTEN, DONE }
    private val hex = VaultCrypto.hex(fileId)
    val file: Path = dir.resolve("$hex.vbv")
    private val part: Path = dir.resolve("$hex.vbv.part")
    @Volatile private var ch: FileChannel? = null
    private var state = State.NEW
    private var size = 0L
    @Volatile private var closed = false

    /** Seals all of [input] (the MP4 as ffmpeg makes it); gives its size. The end of [input] isn't proof that it is whole: check ffmpeg, then [finish]. */
    fun write(input: InputStream): Long {
        synchronized(this) {
            check(state == State.NEW && !closed) { "Used" }
            state = State.WRITTEN
            Files.createDirectories(dir)
            if (Files.exists(file)) throw IOException("This id was used before")
            ch = FileChannel.open(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        }
        val c = ch!!
        writeAll(c, VaultCrypto.reservedHeader(fileId))
        // The description's place: plain zeros until its one sealing at the end.
        writeAll(c, ByteArray(VaultCrypto.RESERVED_META_LEN))
        size = try {
            seals.chunks(fileKey, fileId, input, Channels.newOutputStream(c)) { closed }
        } catch (e: VaultCrypto.Cancelled) { throw IOException("Stopped") }
        return size
    }

    /** Seals [meta] (given the size) into its place, puts the file where it belongs and reads it back. */
    @Synchronized fun finish(meta: (size: Long) -> ByteArray): Path {
        check(state == State.WRITTEN && !closed) { "Not written" }
        state = State.DONE
        val c = ch!!
        val sealed = seals.meta(fileKey, fileId, meta(size))
        c.position(VaultCrypto.HEADER_BYTES.toLong())
        writeAll(c, sealed)
        c.force(true)
        c.close()
        Files.move(part, file, StandardCopyOption.ATOMIC_MOVE)
        try {
            Checked(Files.newInputStream(file)).buffered(1 shl 20).use { VaultCrypto.openWithFileKey(fileKey, it, OutputStream.nullOutputStream()) }
        } catch (e: Exception) {
            Files.deleteIfExists(file)
            throw IOException("What was written couldn't be read back")
        } finally { fileKey.fill(0) }
        return file
    }

    /** The read-back, stopped at once by [close]. */
    private inner class Checked(private val s: InputStream) : InputStream() {
        override fun read(): Int { if (closed) throw IOException("Stopped"); return s.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (closed) throw IOException("Stopped"); return s.read(b, off, len) }
        override fun close() = s.close()
    }

    /** Done with it: the key is zeroed and an unfinished file deleted. Callable from any thread, more than once. */
    override fun close() {
        closed = true
        // The file is shut first, and only then the key zeroed: a chunk being sealed just now with
        // half a key (or none) can never be written.
        runCatching { ch?.close() }
        synchronized(this) {
            runCatching { ch?.close() }
            fileKey.fill(0)
            if (state != State.NEW) runCatching { Files.deleteIfExists(part) }
        }
    }

    private fun writeAll(c: FileChannel, b: ByteArray) { val buf = ByteBuffer.wrap(b); while (buf.hasRemaining()) c.write(buf) }
}
