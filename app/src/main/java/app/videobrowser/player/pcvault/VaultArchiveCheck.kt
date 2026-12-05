package app.videobrowser.player.pcvault

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/** Authenticate a complete exported file, discarding the media as each chunk is checked. */
internal object VaultArchiveCheck {
    class Result(val metadata: ByteArray, val mediaBytes: Long)

    fun verify(
        key: ByteArray,
        input: InputStream,
        cancelled: () -> Boolean,
        progress: (Long) -> Unit,
    ): Result {
        fun checkActive() { if (cancelled()) throw VaultCrypto.Cancelled() }
        // Document providers can return short reads. Also check cancellation within a large chunk.
        val stream = object : FilterInputStream(input) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                checkActive()
                return super.read(bytes, offset, minOf(length, 64 * 1024))
            }
        }
        var checked = 0L
        val discard = object : OutputStream() {
            override fun write(value: Int) { checked++ }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                checkActive()
                checked += length
                progress(checked)
            }
        }
        // VB Player and the PC companion both write 1 MiB chunks. Bound phone memory even
        // for a document with a malformed chunk-size field.
        val archive = VaultCrypto.open(key, stream, discard, maxChunkBytes = VaultCrypto.CHUNK)
        checkActive()
        return Result(archive.meta, checked)
    }
}
