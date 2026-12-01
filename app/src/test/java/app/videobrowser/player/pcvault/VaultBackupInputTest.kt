package app.videobrowser.player.pcvault

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VaultBackupInputTest {
    @Test fun acceptsTheExactLimitAndHandlesShortReads() {
        val bytes = ByteArray(VaultBackupInput.LIMIT) { 65 }
        val tinyReads = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(3, len))
        }
        assertEquals("A".repeat(bytes.size), VaultBackupInput.read(tinyReads))
    }

    @Test fun oversizeInputStopsAfterOneByteBeyondTheLimit() {
        val bytes = ByteArray(VaultBackupInput.LIMIT * 4)
        val input = ByteArrayInputStream(bytes)
        assertThrows(IOException::class.java) { VaultBackupInput.read(input) }
        assertEquals(bytes.size - VaultBackupInput.LIMIT - 1, input.available())
    }
}
