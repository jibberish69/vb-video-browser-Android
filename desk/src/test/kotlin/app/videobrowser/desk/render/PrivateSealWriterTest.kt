package app.videobrowser.desk.render

import app.videobrowser.player.pcvault.VaultCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 🔏 A private render sealed as it comes (ROADMAP-5 §9.3, §9.5). */
class PrivateSealWriterTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir: Path by lazy { tmp.root.toPath().resolve("render") }
    private val vault = VaultCrypto.newKey()
    private val id = VaultCrypto.randomBytes(16)
    private val video = ByteArray(2_500_000) { (it * 13 % 251).toByte() }
    private val meta = """{"name":"Trip.mp4"}"""
    private fun files() = if (Files.isDirectory(dir)) Files.list(dir).use { l -> l.map { it.fileName.toString() }.sorted().toList() } else emptyList()

    @Test fun `what comes out opens with the vault's key, here and in the PC app's reader`() {
        val key = VaultCrypto.fileKey(vault, id)
        var said = 0L
        val f = PrivateSealWriter(dir, id, key).use { w ->
            assertEquals(video.size.toLong(), w.write(video.inputStream()))
            w.finish { said = it; meta.toByteArray() }
        }
        assertEquals(video.size.toLong(), said)
        assertEquals(listOf("${VaultCrypto.hex(id)}.vbv"), files())
        assertTrue("the key is zeroed", key.all { it == 0.toByte() })
        val out = ByteArrayOutputStream()
        Files.newInputStream(f).use { VaultCrypto.open(vault, it, out) }
        assertArrayEquals(video, out.toByteArray())
        val py = Path.of("..", "desktop", "pcvault_crypto.py").toAbsolutePath().normalize()
        assumeTrue("python with cryptography", runCatching { ProcessBuilder("python3", "-c", "import cryptography").start().waitFor() == 0 }.getOrDefault(false) && Files.exists(py))
        val plain = tmp.root.toPath().resolve("plain")
        val p = ProcessBuilder("python3", "-c", "import sys;sys.dont_write_bytecode=True;sys.path.insert(0,sys.argv[1]);import pcvault_crypto as v;" +
            "i=open(sys.argv[3],'rb');o=open(sys.argv[4],'wb');print(v.open_container(bytes.fromhex(sys.argv[2]),i,o)[1]['name'].strip())",
            py.parent.toString(), VaultCrypto.hex(vault), f.toString(), plain.toString()).redirectErrorStream(true).start()
        val text = String(p.inputStream.readBytes())
        assertEquals(text, 0, p.waitFor())
        assertEquals("Trip.mp4", text.trim())
        assertArrayEquals(video, Files.readAllBytes(plain))
    }

    @Test fun `each number is used once with a key, the description's too, and never before the end`() {
        val used = ArrayList<String>()
        val seals = object : PrivateSealWriter.Seals {
            override fun chunks(key: ByteArray, id: ByteArray, input: InputStream, out: OutputStream, cancelled: () -> Boolean): Long { used += "chunks"; return PrivateSealWriter.Seals.Vault.chunks(key, id, input, out, cancelled) }
            override fun meta(key: ByteArray, id: ByteArray, meta: ByteArray): ByteArray { used += "meta"; return PrivateSealWriter.Seals.Vault.meta(key, id, meta) }
        }
        val w = PrivateSealWriter(dir, id, VaultCrypto.fileKey(vault, id), seals)
        w.write(video.inputStream())
        assertEquals(listOf("chunks"), used)
        val part = Files.readAllBytes(dir.resolve("${VaultCrypto.hex(id)}.vbv.part"))
        assertTrue("its place is empty until then", part.copyOfRange(VaultCrypto.HEADER_BYTES, VaultCrypto.HEADER_BYTES + VaultCrypto.RESERVED_META_LEN).all { it == 0.toByte() })
        try { w.write(video.inputStream()); fail() } catch (_: IllegalStateException) {}
        w.finish { meta.toByteArray() }
        try { w.finish { meta.toByteArray() }; fail() } catch (_: IllegalStateException) {}
        assertEquals(listOf("chunks", "meta"), used)
        // Another writer with the same id is refused before it seals anything.
        val again = PrivateSealWriter(dir, id, VaultCrypto.fileKey(vault, id), seals)
        try { again.write(video.inputStream()); fail() } catch (_: IOException) {}
        again.close()
        assertEquals(2, used.size)
        assertEquals("the first one's file stays", listOf("${VaultCrypto.hex(id)}.vbv"), files())
    }

    @Test fun `closed in the middle, nothing stays and the key is gone at once`() {
        val key = VaultCrypto.fileKey(vault, id)
        val w = PrivateSealWriter(dir, id, key)
        val going = CountDownLatch(1)
        val stop = CountDownLatch(1)
        var sent = 0
        val slow = object : InputStream() {
            override fun read() = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (sent > 1_500_000) { going.countDown(); stop.await(5, TimeUnit.SECONDS) }; val n = minOf(len, 65_536); sent += n; return n }
        }
        var failed: Exception? = null
        val t = Thread { try { w.write(slow) } catch (e: Exception) { failed = e } }.also { it.start() }
        going.await(5, TimeUnit.SECONDS)
        w.close()
        assertTrue(key.all { it == 0.toByte() })
        assertEquals(emptyList<String>(), files())
        stop.countDown(); t.join(5_000)
        assertTrue(failed is IOException)
        assertEquals(emptyList<String>(), files())
        w.close()
    }

    @Test fun `a file that can't be read back is deleted`() {
        val seals = object : PrivateSealWriter.Seals by PrivateSealWriter.Seals.Vault {
            override fun meta(key: ByteArray, id: ByteArray, meta: ByteArray) = PrivateSealWriter.Seals.Vault.meta(key, id, meta).also { it[5] = (it[5] + 1).toByte() }
        }
        PrivateSealWriter(dir, id, VaultCrypto.fileKey(vault, id), seals).use { w ->
            w.write(video.inputStream())
            try { w.finish { meta.toByteArray() }; fail() } catch (_: IOException) {}
        }
        assertFalse(files().any())
    }
}
