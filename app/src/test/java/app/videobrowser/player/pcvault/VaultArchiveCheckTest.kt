package app.videobrowser.player.pcvault

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class VaultArchiveCheckTest {
    private val key = ByteArray(VaultCrypto.KEY_BYTES) { it.toByte() }
    private val metadata = """{"name":"Example.mp4"}""".toByteArray()
    private fun export(size: Int): ByteArray = ByteArrayOutputStream().use { buffer ->
        VaultCrypto.seal(key, metadata, ByteArray(size) { it.toByte() }.inputStream(), buffer)
        buffer.toByteArray()
    }

    @Test fun checksTheFinalChunkAndReturnsMetadataAndExactSize() {
        for (size in listOf(0, VaultCrypto.CHUNK, VaultCrypto.CHUNK + 43)) {
            val counts = mutableListOf<Long>()
            val result = VaultArchiveCheck.verify(key, export(size).inputStream(), { false }) { counts += it }
            assertArrayEquals(metadata, result.metadata)
            assertEquals(size.toLong(), result.mediaBytes)
            assertEquals(size.toLong(), counts.last())
        }
    }

    @Test fun aCorruptTailOrAnotherKeyCannotReturnAVerifiedResult() {
        val good = export(VaultCrypto.CHUNK + 32)
        val corrupt = good.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        for ((bytes, candidate) in listOf(corrupt to key, good.copyOf(good.size - 1) to key, good to ByteArray(32))) {
            assertThrows(VaultCrypto.Damaged::class.java) {
                VaultArchiveCheck.verify(candidate, bytes.inputStream(), { false }) {}
            }
        }
    }

    @Test fun cancellingAfterAChunkDiscardsThePendingResult() {
        var stopped = false
        var lastCount = 0L
        assertThrows(VaultCrypto.Cancelled::class.java) {
            VaultArchiveCheck.verify(key, export(2 * VaultCrypto.CHUNK + 7).inputStream(), { stopped }) {
                lastCount = it
                stopped = true
            }
        }
        assertEquals(VaultCrypto.CHUNK.toLong(), lastCount)
    }

    @Test fun theHeaderCannotRequestA64MiBBufferOnThePhone() {
        val archive = export(1)
        ByteBuffer.wrap(archive).putInt(20, 64 shl 20)
        assertThrows(VaultCrypto.UnsupportedChunkSize::class.java) {
            VaultArchiveCheck.verify(key, archive.inputStream(), { false }) {}
        }
    }
}
