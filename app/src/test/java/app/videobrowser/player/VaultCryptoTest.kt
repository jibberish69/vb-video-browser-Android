package app.videobrowser.player

import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.Words
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultCryptoTest {
    private val key = ByteArray(32) { (it * 7 + 3).toByte() }

    private fun seal(plain: ByteArray, meta: String = """{"name":"A.mp4"}"""): ByteArray =
        ByteArrayOutputStream().also { VaultCrypto.seal(key, meta.toByteArray(), ByteArrayInputStream(plain), it) }.toByteArray()

    private fun open(sealed: ByteArray, k: ByteArray = key): ByteArray =
        ByteArrayOutputStream().also { VaultCrypto.open(k, ByteArrayInputStream(sealed), it) }.toByteArray()

    private fun damaged(sealed: ByteArray, k: ByteArray = key) =
        runCatching { open(sealed, k) }.exceptionOrNull() is VaultCrypto.Damaged

    @Test fun aVideoComesBackExactlyWhateverItsLength() {
        val c = VaultCrypto.CHUNK
        for (n in listOf(0, 1, 1000, c - 1, c, c + 1, 2 * c, 2 * c + 12345)) {
            val plain = Random(n).nextBytes(n)
            val s = seal(plain)
            assertEquals("the size said beforehand, for $n", VaultCrypto.sealedSize(n.toLong(), """{"name":"A.mp4"}""".length), s.size.toLong())
            assertArrayEquals("length $n", plain, open(s))
        }
    }

    @Test fun itsDescriptionComesBackAndNothingReadableIsInTheFile() {
        val plain = "this is the secret video".repeat(50).toByteArray()
        val out = ByteArrayOutputStream()
        val id = VaultCrypto.seal(key, """{"name":"Holiday in Rome.mp4"}""".toByteArray(), ByteArrayInputStream(plain), out)
        val s = out.toByteArray()
        val text = String(s, Charsets.ISO_8859_1)
        assertTrue(!text.contains("Holiday") && !text.contains("secret video"))
        val got = VaultCrypto.open(key, ByteArrayInputStream(s), ByteArrayOutputStream())
        assertEquals("""{"name":"Holiday in Rome.mp4"}""", String(got.meta))
        assertArrayEquals(id, got.fileId)
        // The same video sealed twice is two different files.
        assertTrue(!seal(plain).contentEquals(seal(plain)))
    }

    @Test fun aWrongKeyOrAChangedCutOrLengthenedFileIsRefused() {
        val c = VaultCrypto.CHUNK
        val plain = Random(1).nextBytes(2 * c + 500)
        val s = seal(plain)
        assertTrue("another key", damaged(s, ByteArray(32) { 9 }))
        assertTrue("one byte of the video changed", damaged(s.copyOf().also { it[s.size - 100] = (it[s.size - 100] + 1).toByte() }))
        assertTrue("one byte of the description changed", damaged(s.copyOf().also { it[30] = (it[30] + 1).toByte() }))
        assertTrue("its last chunk missing", damaged(s.copyOf(s.size - 500 - VaultCrypto.TAG_BYTES)))
        assertTrue("cut in the middle of a chunk", damaged(s.copyOf(s.size - 7)))
        assertTrue("something added at the end", damaged(s + ByteArray(40)))
        assertTrue("not such a file", damaged("hello there, this is not a vault file at all".toByteArray()))
        // Two whole chunks swapped.
        val head = s.size - (2 * c + 500 + 3 * VaultCrypto.TAG_BYTES)
        val sw = s.copyOf(); val size = c + VaultCrypto.TAG_BYTES
        System.arraycopy(s, head + size, sw, head, size); System.arraycopy(s, head, sw, head + size, size)
        assertTrue("chunks in another order", damaged(sw))
        // A file that ends exactly on a full chunk, with that chunk taken off.
        val full = seal(Random(2).nextBytes(2 * c))
        assertTrue("a full last chunk missing", damaged(full.copyOf(full.size - size)))
    }

    @Test fun theKeyIsBackedUpAsALockedFileAndAsWords() {
        val file = VaultCrypto.lockKey(key, "correct horse".toCharArray(), iterations = 2_000)
        assertTrue(!file.contains(VaultCrypto.hex(key)))
        assertArrayEquals(key, VaultCrypto.unlockKey(file, "correct horse".toCharArray()))
        assertNull("the wrong passphrase", VaultCrypto.unlockKey(file, "correct horses".toCharArray()))
        assertNull("not a key file", VaultCrypto.unlockKey("{}", "x".toCharArray()))
        assertTrue(file.contains(VaultCrypto.fingerprint(key)))
        // 🔤 Words: 34 of them, typed back in any case and spacing.
        assertEquals(256, Words.list.toSet().size)
        assertTrue(Words.list.all { w -> w.all { it in 'a'..'z' } })
        val words = VaultCrypto.toWords(key)
        assertEquals(34, words.size)
        assertArrayEquals(key, VaultCrypto.fromWords(words.joinToString("  \n") { it.uppercase() }))
        assertNull("one word wrong", VaultCrypto.fromWords((listOf(if (words[0] == "acid") "actor" else "acid") + words.drop(1)).joinToString(" ")))
        assertNull("one missing", VaultCrypto.fromWords(words.drop(1).joinToString(" ")))
        assertNull("not a word of the list", VaultCrypto.fromWords((listOf("xylophone") + words.drop(1)).joinToString(" ")))
        assertNotNull(VaultCrypto.unhex("0aFF"))
        assertNull(VaultCrypto.unhex("0g"))
    }

    @Test fun derivedKeysDifferAndMatchTheStandard() {
        // HKDF-SHA256, RFC 5869 test case 1 (first 32 bytes of the output).
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val prk = VaultCrypto.hmac(salt, ikm)
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", VaultCrypto.hex(prk))
        val net = VaultCrypto.netKey(key); val f1 = VaultCrypto.fileKey(key, ByteArray(16) { 1 }); val f2 = VaultCrypto.fileKey(key, ByteArray(16) { 2 })
        assertTrue(!net.contentEquals(f1) && !f1.contentEquals(f2) && !net.contentEquals(key))
        assertEquals(8, VaultCrypto.fingerprint(key).length)
    }
}
