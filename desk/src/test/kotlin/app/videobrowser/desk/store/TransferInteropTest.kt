package app.videobrowser.desk.store

import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * 🤝 VB Desk compiles the phone's own transfer maths and `.vbv` sealing (desk/build.gradle.kts
 * `shared`), so both sides agree byte for byte: sizes, chunk places, padding and file keys.
 */
class TransferInteropTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val fileId = ByteArray(16) { (0xA0 + it).toByte() }

    private fun sealed(plain: ByteArray, meta: ByteArray): ByteArray =
        ByteArrayOutputStream().also { VaultCrypto.seal(k, meta, ByteArrayInputStream(plain), it, fileId) }.toByteArray()

    @Test fun `chunk places agree with the sealed bytes VaultCrypto makes`() {
        val meta = """{"name":"records","kind":"vb-records","v":1}""".toByteArray()
        for (n in listOf(0, 1, VaultCrypto.CHUNK, VaultCrypto.CHUNK + 1, 3 * VaultCrypto.CHUNK + 17)) {
            val plain = ByteArray(n) { (it * 7).toByte() }
            val out = sealed(plain, meta)
            assertEquals(VaultCrypto.sealedSize(n.toLong(), meta.size), out.size.toLong())
            // The sealed meta is its bytes plus a tag.
            val r = TransferMath.sealedRange(n.toLong(), meta.size + VaultCrypto.TAG_BYTES)
            assertEquals(out.size.toLong(), r.total)
            assertEquals(out.size.toLong() - 1, r.end(r.chunks - 1))
        }
    }

    @Test fun `a file sealed with its file key opens with K on the PC as on the phone`() {
        val plain = ByteArray(2 * VaultCrypto.CHUNK + 5) { (it xor 0x55).toByte() }
        val meta = """{"name":"render"}""".toByteArray()
        val out = sealed(plain, meta)
        val back = ByteArrayOutputStream()
        VaultCrypto.open(k, ByteArrayInputStream(out), back)
        assertArrayEquals(plain, back.toByteArray())
        val viaFileKey = ByteArrayOutputStream()
        VaultCrypto.openWithFileKey(VaultCrypto.fileKey(k, fileId), ByteArrayInputStream(out), viaFileKey)
        assertArrayEquals(plain, viaFileKey.toByteArray())
    }

    @Test fun `segment padding recomputes byte for byte`() {
        val segId = ByteArray(16) { it.toByte() }
        val pk = PackMath.padKey(k, segId)
        val a = PackMath.padding(pk, 12345, 5000)
        val b = PackMath.padding(PackMath.padKey(k, segId), 12345, 5000)
        assertArrayEquals(a, b)
        // A part of it from another offset is the same bytes.
        assertArrayEquals(a.copyOfRange(1000, 2000), PackMath.padding(pk, 13345, 1000))
        assertEquals(256L shl 20, PackMath.SEGMENT)
    }

    @Test fun `the whole-file hash the PC reports is the phone's`() {
        val b = ByteArray(TransferMath.SLICE.toInt() * 2 + 9) { it.toByte() }
        val fromParts = ArrayList<ByteArray>()
        val h = TransferMath.SliceHasher { _, s -> fromParts += s }
        h.update(b, 0, 100); h.update(b, 100, b.size - 100); h.finish()
        assertEquals(3, fromParts.size)
        assertEquals(TransferMath.listHashHex(fromParts), TransferMath.listHashHex((0 until 3L).map { i ->
            val r = TransferMath.slice(i, b.size.toLong())
            TransferMath.sliceHash(b, r.first.toInt(), (r.last - r.first + 1).toInt())
        }))
    }
}
