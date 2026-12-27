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
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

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

    /* ---------- the file-key forms (docs/ROADMAP-5.md §9.3) ---------- */

    private val fileId = ByteArray(16) { (it * 5 + 1).toByte() }

    /** A file made the way a PC that holds only the file key makes it, meta first. */
    private fun sealWithFileKey(fk: ByteArray, plain: ByteArray, meta: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val m = VaultCrypto.sealMeta(fk, fileId, meta)
        out.write(VaultCrypto.header(fileId, m.size)); out.write(m)
        assertEquals(plain.size.toLong(), VaultCrypto.sealChunks(fk, fileId, ByteArrayInputStream(plain), out))
        return out.toByteArray()
    }

    /**
     * A file whose meta is reserved: the header and a zero-filled meta area, the chunks after it,
     * then the meta sealed once at the end into that area (as a render streamed from ffmpeg is).
     */
    private fun sealReserved(fk: ByteArray, plain: ByteArray, meta: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(VaultCrypto.reservedHeader(fileId))
        out.write(ByteArray(VaultCrypto.RESERVED_META_LEN))
        // Chunk by chunk with sealChunk, as a writer that reads one chunk ahead does.
        val c = VaultCrypto.CHUNK
        var pos = 0; var counter = 0
        while (true) {
            val len = minOf(c, plain.size - pos)
            val last = pos + len >= plain.size
            out.write(VaultCrypto.sealChunk(fk, fileId, counter++, last, plain, pos, len))
            pos += len
            if (last) break
        }
        val file = out.toByteArray()
        val sealedMeta = VaultCrypto.sealReservedMeta(fk, fileId, meta)
        assertEquals(VaultCrypto.RESERVED_META_LEN, sealedMeta.size)
        System.arraycopy(sealedMeta, 0, file, VaultCrypto.HEADER_BYTES, sealedMeta.size)
        return file
    }

    @Test fun aFileSealedWithTheFileKeyFormsOpensWithTheVaultKey() {
        val fk = VaultCrypto.fileKey(key, fileId)
        val meta = """{"name":"Render.mp4"}""".toByteArray()
        for (n in listOf(0, 1, VaultCrypto.CHUNK, VaultCrypto.CHUNK + 7, 2 * VaultCrypto.CHUNK + 99)) {
            val plain = Random(n + 11).nextBytes(n)
            val s = sealWithFileKey(fk, plain, meta)
            // Byte for byte what seal(K, …) makes for the same fileId: the very same file.
            val byVaultKey = ByteArrayOutputStream().also { VaultCrypto.seal(key, meta, ByteArrayInputStream(plain), it, fileId.copyOf()) }.toByteArray()
            assertArrayEquals("length $n", byVaultKey, s)
            val got = ByteArrayOutputStream()
            val opened = VaultCrypto.open(key, ByteArrayInputStream(s), got)
            assertArrayEquals(plain, got.toByteArray())
            assertArrayEquals(fileId, opened.fileId)
            assertEquals("""{"name":"Render.mp4"}""", String(opened.meta))
            // And back with the file key alone.
            val again = ByteArrayOutputStream()
            VaultCrypto.openWithFileKey(fk, ByteArrayInputStream(s), again)
            assertArrayEquals(plain, again.toByteArray())
        }
        assertTrue("the caller's file key is left as it was", fk.contentEquals(VaultCrypto.fileKey(key, fileId)))
    }

    @Test fun theFileKeyFormsRefuseWhatTheyMust() {
        val fk = VaultCrypto.fileKey(key, fileId)
        val s = sealWithFileKey(fk, Random(3).nextBytes(5000), "{}".toByteArray())
        val otherFile = VaultCrypto.fileKey(key, ByteArray(16) { 9 })
        assertTrue("another file's key", runCatching { VaultCrypto.openWithFileKey(otherFile, ByteArrayInputStream(s), ByteArrayOutputStream()) }.exceptionOrNull() is VaultCrypto.Damaged)
        assertTrue("one byte changed", runCatching { VaultCrypto.openWithFileKey(fk, ByteArrayInputStream(s.copyOf().also { it[it.size - 3] = (it[it.size - 3] + 1).toByte() }), ByteArrayOutputStream()) }.exceptionOrNull() is VaultCrypto.Damaged)
        // A chunk that isn't the last must be whole; a meta can't outgrow its reserved area.
        assertTrue(runCatching { VaultCrypto.sealChunk(fk, fileId, 0, false, ByteArray(10)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { VaultCrypto.sealChunk(fk, fileId, 0, true, ByteArray(VaultCrypto.CHUNK + 1)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { VaultCrypto.sealReservedMeta(fk, fileId, ByteArray(VaultCrypto.RESERVED_META + 1)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { VaultCrypto.sealMeta(ByteArray(16), fileId, ByteArray(1)) }.exceptionOrNull() is IllegalArgumentException)
        // The reserved area as it is before the end (zeros, not sealed) never opens.
        val reserved = sealReserved(fk, ByteArray(100), "{}".toByteArray())
        val unfinished = reserved.copyOf().also { it.fill(0, VaultCrypto.HEADER_BYTES, VaultCrypto.HEADER_BYTES + VaultCrypto.RESERVED_META_LEN) }
        assertTrue(runCatching { VaultCrypto.open(key, ByteArrayInputStream(unfinished), ByteArrayOutputStream()) }.exceptionOrNull() is VaultCrypto.Damaged)
    }

    @Test fun aPaddedMetaFileOpensOnThePhone() {
        val fk = VaultCrypto.fileKey(key, fileId)
        val plain = Random(7).nextBytes(VaultCrypto.CHUNK * 2 + 321)
        val meta = """{"name":"Clip in Rome.mp4","size":${plain.size},"durationMs":42000}"""
        val s = sealReserved(fk, plain, meta.toByteArray())
        assertEquals(VaultCrypto.sealedSize(plain.size.toLong(), VaultCrypto.RESERVED_META), s.size.toLong())
        val got = ByteArrayOutputStream()
        val opened = VaultCrypto.open(key, ByteArrayInputStream(s), got)
        assertArrayEquals(plain, got.toByteArray())
        assertEquals(VaultCrypto.RESERVED_META, opened.meta.size)
        assertEquals(meta, String(opened.meta).trimEnd(' '))
        // As the phone reads a meta: the same JSON, padding and all.
        val o = org.json.JSONObject(String(opened.meta, Charsets.UTF_8))
        assertEquals("Clip in Rome.mp4", o.getString("name"))
        assertEquals(42000L, o.getLong("durationMs"))
        assertTrue(!String(s, Charsets.ISO_8859_1).contains("Rome"))
    }

    @Test fun aPaddedMetaFileOpensInThePythonVault() {
        val desktop = listOf(File("../desktop"), File("desktop")).firstOrNull { File(it, "pcvault_crypto.py").isFile }
        assumeTrue("the Python PC vault is beside the app", desktop != null)
        val python = listOf("python3", "python").firstOrNull { cmd ->
            runCatching {
                val p = ProcessBuilder(cmd, "-c", "import cryptography").redirectErrorStream(true).start()
                p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
        }
        assumeTrue("Python with the cryptography package", python != null)
        val fk = VaultCrypto.fileKey(key, fileId)
        val plain = Random(8).nextBytes(VaultCrypto.CHUNK + 4321)
        val s = sealReserved(fk, plain, """{"name":"Säntis.mp4","durationMs":9000}""".toByteArray())
        val dir = kotlin.io.path.createTempDirectory("vbv").toFile()
        try {
            val vbv = File(dir, "${VaultCrypto.hex(fileId)}.vbv").apply { writeBytes(s) }
            val keyFile = File(dir, "key.hex").apply { writeText(VaultCrypto.hex(key)) }
            val script = """
                import io, json, sys
                sys.path.insert(0, sys.argv[1])
                import pcvault_crypto as c
                key = bytes.fromhex(open(sys.argv[2]).read())
                out = io.BytesIO()
                with open(sys.argv[3], "rb") as f:
                    fid, meta = c.open_container(key, f, out)
                with open(sys.argv[3], "rb") as f:
                    assert c.read_metadata(key, f) == meta
                print(json.dumps({"id": fid.hex(), "name": meta["name"], "ms": meta["durationMs"], "size": len(out.getvalue())}))
                sys.stdout.flush()
                sys.stdout.buffer.write(out.getvalue()[:64].hex().encode())
            """.trimIndent()
            val p = ProcessBuilder(python, "-I", "-B", "-c", script, desktop!!.absolutePath, keyFile.path, vbv.path).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            assertTrue("python finished", p.waitFor(60, TimeUnit.SECONDS))
            assertEquals(text, 0, p.exitValue())
            val lines = text.trim().lines()
            val o = org.json.JSONObject(lines[0])
            assertEquals(VaultCrypto.hex(fileId), o.getString("id"))
            assertEquals("Säntis.mp4", o.getString("name"))
            assertEquals(9000, o.getInt("ms"))
            assertEquals(plain.size, o.getInt("size"))
            assertEquals(VaultCrypto.hex(plain.copyOf(64)), lines[1].trim())
        } finally {
            dir.deleteRecursively()
        }
    }
}
