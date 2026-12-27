package app.videobrowser.desk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** 🪪 This PC's key and its paired phones on disk, on the non-Windows path (and sealing in general). */
class DesktopIdentityTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A stand-in for DPAPI: reversible, and plainly not the plain bytes. */
    private object Xor : Sealer {
        override val suffix = ".x"
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x5a).toByte() }
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    private val isPosix = runCatching { Files.getPosixFilePermissions(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"))) }.isSuccess

    @Test fun `made once, read back the same, owner-only files`() {
        val dir = tmp.root.toPath().resolve("vbdesk")
        val a = DesktopIdentity.loadOrCreate(DeskFiles.privateDir(dir), Sealer.Plain)
        val b = DesktopIdentity.loadOrCreate(dir, Sealer.Plain)
        assertArrayEquals(a.fingerprint, b.fingerprint)
        assertEquals(a.key, b.key)
        assertTrue(Files.exists(dir.resolve("identity.p12")))
        assertEquals(43, Files.readAllBytes(dir.resolve("identity.pw")).size) // b64u of 32 bytes
        if (isPosix) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("identity.p12"))))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("identity.pw"))))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        }
        assertTrue(Files.list(dir).use { s -> s.noneMatch { it.fileName.toString().endsWith(".tmp") } })
    }

    @Test fun `a lost password is unreadable, and forgetting makes a new key`() {
        val dir = tmp.root.toPath()
        val a = DesktopIdentity.loadOrCreate(dir, Sealer.Plain)
        Files.write(dir.resolve("identity.pw"), "wrong".toByteArray())
        try { DesktopIdentity.loadOrCreate(dir, Sealer.Plain); fail() } catch (_: DesktopIdentity.Unreadable) {}
        DesktopIdentity.forget(dir)
        val b = DesktopIdentity.loadOrCreate(dir, Sealer.Plain)
        assertFalse(a.fingerprint.contentEquals(b.fingerprint))
    }

    @Test fun `sealed files, and an older plain password sealed and removed`() {
        val dir = tmp.root.toPath()
        val a = DesktopIdentity.loadOrCreate(dir, Sealer.Plain)
        val plain = Files.readAllBytes(dir.resolve("identity.pw"))
        val b = DesktopIdentity.loadOrCreate(dir, Xor)
        assertArrayEquals(a.fingerprint, b.fingerprint)
        assertFalse(Files.exists(dir.resolve("identity.pw")))
        assertArrayEquals(Xor.seal(plain), Files.readAllBytes(dir.resolve("identity.pw.x")))
    }

    @Test fun `when sealing fails nothing is made, read or deleted`() {
        val dir = tmp.root.toPath()
        DesktopIdentity.loadOrCreate(dir, Xor)
        val before = Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        val broken = Sealer.Unavailable("test")
        try { DesktopIdentity.loadOrCreate(dir, broken); fail() } catch (_: Sealer.Broken) {}
        try { PhoneBook(dir, broken).all(); fail() } catch (_: Sealer.Broken) {}
        assertEquals(before, Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        val empty = tmp.newFolder("empty").toPath()
        try { DesktopIdentity.loadOrCreate(empty, broken); fail() } catch (_: Sealer.Broken) {}
        assertEquals(0L, Files.list(empty).use { it.count() })
    }

    @Test fun `Windows never falls back to plain files`() {
        assertEquals(Sealer.Plain, Sealer.pick(windows = false))
        assertEquals(Xor, Sealer.pick(windows = true, dpapi = Xor))
        val failing = object : Sealer {
            override val suffix = ".dpapi"
            override fun seal(plain: ByteArray): ByteArray = throw UnsatisfiedLinkError("no jnidispatch")
            override fun open(sealed: ByteArray): ByteArray = throw UnsatisfiedLinkError("no jnidispatch")
        }
        val picked = Sealer.pick(windows = true, dpapi = failing)
        assertTrue(picked is Sealer.Unavailable)
        assertEquals(".dpapi", picked.suffix)
    }

    @Test fun `paired phones round trip and are forgotten`() {
        val dir = tmp.root.toPath()
        val book = PhoneBook(dir, Xor)
        val fp1 = "a".repeat(64)
        val fp2 = "b".repeat(64)
        assertTrue(book.all().isEmpty())
        book.save(PairedPhone(fp1, "VB-1", "192.168.1.20", 39418, "d1"))
        book.save(PairedPhone(fp2, "VB-2", "192.168.1.21"))
        book.save(PairedPhone(fp1, "VB-1", "192.168.1.30", 39418, "d1"))
        assertEquals(listOf("192.168.1.21", "192.168.1.30"), book.all().map { it.host })
        assertFalse(String(Files.readAllBytes(dir.resolve("phones.json.x"))).contains("VB-1"))
        book.forget(fp2)
        assertEquals(listOf(fp1), book.all().map { it.fp })
        Files.write(dir.resolve("phones.json"), "{}".toByteArray())
        book.forgetAll()
        assertFalse(Files.exists(dir.resolve("phones.json.x")))
        assertFalse(Files.exists(dir.resolve("phones.json")))
        assertTrue(book.all().isEmpty())
    }

    @Test fun `bad phone entries are skipped`() {
        val dir = tmp.root.toPath()
        Files.write(dir.resolve("phones.json"), """{"v":1,"phones":[{"fp":"xyz","host":"1.2.3.4"},{"fp":"${"c".repeat(64)}","name":"ok","host":"10.0.0.2"},3]}""".toByteArray())
        assertEquals(listOf("ok"), PhoneBook(dir, Sealer.Plain).all().map { it.name })
        Files.write(dir.resolve("phones.json"), "garbage".toByteArray())
        assertTrue(PhoneBook(dir, Sealer.Plain).all().isEmpty())
    }
}
