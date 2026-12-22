package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DecoyKey
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 🔑 `POST /v1/filekey` (docs/ROADMAP-5.md §9.3): a new file's key and no other's, and a decoy that looks the same. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileKeyTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: JobsRig
    private val k = ByteArray(32) { (it * 7).toByte() }

    @Before fun setUp() { rig = JobsRig(tmp.root) }
    @After fun tearDown() = rig.stop()

    private fun ask(body: ByteArray? = null) = rig.send("POST", "/v1/filekey", body)
    private fun key(r: JobsRig.Response) = DeskMath.unb64u(r.json.getString("key"))!!

    @Test fun insideThePrivateAreaEachKeyIsANewFilesOwn() {
        assertTrue(VaultKey.set(rig.ctx, k))
        rig.open(PinKind.REAL)
        val a = ask(); val b = ask()
        assertEquals(200, a.code)
        assertNotEquals(a.json.getString("fileId"), b.json.getString("fileId"))
        for (r in listOf(a, b)) {
            assertEquals(setOf("fileId", "key"), r.json.keys().asSequence().toSet())
            assertArrayEquals(VaultCrypto.fileKey(k, VaultCrypto.unhex(r.json.getString("fileId"))!!), key(r))
        }
        assertNotEquals("a key given out needs the vault key from now on", null, VaultKey.refusal(rig.ctx, null))
    }

    @Test fun aRequestThatNamesAFileGetsAnUnknownRoutesBytes() {
        assertTrue(VaultKey.set(rig.ctx, k))
        rig.open(PinKind.REAL)
        for (body in listOf("""{"fileId":"00112233445566778899aabbccddeeff"}""", "x", "x".repeat(100_000)))
            assertEquals(rig.unknown(), ask(body.toByteArray()).seen)
    }

    @Test fun theDecoyAnswersAsAnEmptyPrivateAreaWithAKeyThatOpensNothing() {
        rig.open(PinKind.REAL)
        val none = ask()
        assertEquals(409, none.code)
        assertEquals("no_vault_key", none.json.getJSONObject("error").getString("code"))
        rig.lock(); rig.open(PinKind.DECOY)
        assertEquals(none.seen, ask().seen)
        assertTrue(VaultKey.set(rig.ctx, k))
        val r = ask()
        assertEquals(200, r.code)
        assertEquals(setOf("fileId", "key"), r.json.keys().asSequence().toSet())
        val id = VaultCrypto.unhex(r.json.getString("fileId"))!!
        assertFalse("never the vault's", VaultCrypto.fileKey(k, id).contentEquals(key(r)))
        assertArrayEquals(VaultCrypto.fileKey(DecoyKey.get(rig.ctx), id), key(r))
        rig.lock(); rig.open(PinKind.REAL)
        val real = ask()
        assertEquals(real.headers, r.headers)
        assertEquals(real.body.size, r.body.size)
    }

    @Test fun withoutAnOpenPrivateAreaTheRouteIsUnknown() {
        assertTrue(VaultKey.set(rig.ctx, k))
        assertEquals(rig.unknown(), ask().seen)
        rig.pending()
        assertEquals(rig.unknown(), ask().seen)
        rig.scopes.endAll(app.videobrowser.player.desk.EndReason.DENIED)
        rig.open(PinKind.REAL); rig.lock()
        assertEquals(rig.unknown(), ask().seen)
    }

    @Test fun sixtyAMinuteAndNoMoreUnderEitherPin() {
        assertTrue(VaultKey.set(rig.ctx, k))
        val said = listOf(PinKind.REAL, PinKind.DECOY).map { kind ->
            rig.clock += 60_000
            rig.open(kind)
            repeat(60) { assertEquals(200, ask().code) }
            val r = ask()
            assertEquals(429, r.code)
            rig.clock += 60_000
            assertEquals(200, ask().code)
            rig.lock()
            r.seen
        }
        assertEquals(said[0], said[1])
    }

    @Test fun theDecoysKeyIsMadeWithTheServerAndStays() {
        val f = DecoyKey.file(rig.ctx)
        f.delete()
        DecoyKey.ensure(rig.ctx)
        assertTrue(f.isFile)
        val d = DecoyKey.get(rig.ctx)
        assertFalse("wrapped", f.readBytes().copyOfRange(1, 33).contentEquals(d))
        val at = f.readBytes()
        DecoyKey.resetForTest(); DecoyKey.ensure(rig.ctx)
        assertArrayEquals(d, DecoyKey.get(rig.ctx))
        assertArrayEquals(at, f.readBytes())
        // One that can't be read any more is made again.
        f.writeBytes(byteArrayOf(9, 9))
        assertEquals(32, DecoyKey.get(rig.ctx).size)
        assertTrue(f.length() > 32)
    }
}
