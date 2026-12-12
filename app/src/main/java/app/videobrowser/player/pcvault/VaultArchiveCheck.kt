package app.videobrowser.player.pcvault

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest

/** Authenticate a complete exported file, discarding the media as each chunk is checked. */
internal object VaultArchiveCheck {
    class Result(val metadata: ByteArray, val mediaBytes: Long, val archiveDigest: ByteArray)

    fun verify(
        key: ByteArray,
        input: InputStream,
        cancelled: () -> Boolean,
        progress: (Long) -> Unit,
    ): Result = read(key, input, null, null, cancelled, progress)

    /** The provider may serve a different, even independently authentic file the second time. */
    fun copyVerified(
        key: ByteArray, input: InputStream, out: OutputStream, expected: Result,
        cancelled: () -> Boolean, progress: (Long) -> Unit,
    ) {
        val actual = read(key, input, out, expected.mediaBytes, cancelled, progress)
        if (actual.mediaBytes != expected.mediaBytes ||
            !MessageDigest.isEqual(actual.archiveDigest, expected.archiveDigest)) {
            throw VaultCrypto.Damaged("The selected archive changed")
        }
    }

    private fun read(
        key: ByteArray, input: InputStream, out: OutputStream?, expectedBytes: Long?,
        cancelled: () -> Boolean, progress: (Long) -> Unit,
    ): Result {
        fun checkActive() { if (cancelled()) throw VaultCrypto.Cancelled() }
        val digest = MessageDigest.getInstance("SHA-256")
        // Document providers can return short reads. Also check cancellation within a large chunk.
        val stream = object : FilterInputStream(DigestInputStream(input, digest)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                checkActive()
                val n = super.read(bytes, offset, minOf(length, 64 * 1024))
                if (n == 0 && length > 0) throw IOException("Archive read stalled")
                return n
            }
        }
        var checked = 0L
        val sink = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                checkActive()
                checked += length
                if (expectedBytes != null && checked > expectedBytes) throw VaultCrypto.Damaged("Archive changed")
                out?.write(bytes, offset, length)
                progress(checked)
            }
        }
        // VB Player and the PC companion both write 1 MiB chunks. Bound phone memory even
        // for a document with a malformed chunk-size field.
        val archive = VaultCrypto.open(key, stream, sink, maxChunkBytes = VaultCrypto.CHUNK)
        checkActive()
        return Result(archive.meta, checked, digest.digest())
    }
}
