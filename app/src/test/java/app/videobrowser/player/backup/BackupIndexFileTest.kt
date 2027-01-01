package app.videobrowser.player.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.pcvault.VaultKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import javax.crypto.AEADBadTagException

/** 💾 The private chain's index on the disk (docs/ROADMAP-5.md §3.4): saved from several threads, unreadable for a moment or for good, dropped. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupIndexFileTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    @Before fun setUp() = BackupRig.fresh(ctx)
    @After fun tearDown() = BackupRig.clean(ctx)

    private fun hex(n: Int) = "%032x".format(n)
    private fun seg(i: BackupIndex, n: Int) { i.segs[hex(n)] = BackupIndex.SegRec(5, "g", at = 1) }
    private fun needs() = BackupIndex.keyDependents.generations(ctx)

    /** Two threads doing [work] at the same moment, [rounds] times; what they threw. */
    private fun together(rounds: Int, work: (thread: Int, round: Int) -> Unit, after: () -> Unit): List<Throwable> {
        val bad = CopyOnWriteArrayList<Throwable>()
        repeat(rounds) { n ->
            val at = CyclicBarrier(2)
            (0..1).map { t -> Thread { at.await(); runCatching { work(t, n) }.onFailure { bad += it } }.apply { start() } }.forEach { it.join() }
            after()
        }
        return bad
    }

    @Test fun aFileWrittenByTwoAtOnceIsAlwaysOneOfThem() {
        val f = File(BackupKeys.dir(ctx), "x.bin")
        val bad = together(200, { t, _ -> BackupKeys.write(f, ByteArray(4_000) { t.toByte() }) }) {
            val b = BackupKeys.read(f)!!
            assertEquals(4_000, b.size); assertArrayEquals(ByteArray(4_000) { b[0] }, b)
        }
        assertEquals(emptyList<Throwable>(), bad)
        assertFalse(File(f.path + ".tmp").exists())
    }

    @Test fun twoSavesAtOnceLeaveTheNewestIndexWhole() {
        val i = BackupIndex.get(ctx, "pc")
        val bad = together(150, { t, n -> synchronized(i) { seg(i, n * 2 + t) }; i.save(ctx) }) {
            val read = BackupIndex.parse(org.json.JSONObject(String(BackupKeys.read(BackupIndex.file(ctx))!!)))
            assertEquals(i.segs.keys, read.segs.keys)
        }
        assertEquals(emptyList<Throwable>(), bad)
    }

    /** The Keystore failing [times] times with [e]. */
    private fun failing(times: Int, e: () -> Exception) {
        val was = BackupKeys.wrap; var left = times
        BackupKeys.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = was.wrap(plain)
            override fun unwrap(wrapped: ByteArray): ByteArray { if (left > 0) { left--; throw e() }; return was.unwrap(wrapped) }
        }
    }
    private fun saved() { val i = BackupIndex.get(ctx, "pc"); seg(i, 1); i.save(ctx); BackupIndex.resetForTest() }

    @Test fun aKeystoreThatFailsNowAndThenLosesNothing() {
        saved()
        failing(1) { java.security.ProviderException("busy") }
        assertEquals(setOf(hex(1)), BackupIndex.get(ctx, "pc").segs.keys)
        BackupIndex.resetForTest()
        failing(2) { java.security.ProviderException("busy") }
        assertTrue(runCatching { BackupIndex.get(ctx, "pc") }.isFailure)
        assertEquals("there the next time", setOf(hex(1)), BackupIndex.get(ctx, "pc").segs.keys)
        assertEquals(setOf("g"), needs())
    }

    @Test fun oneThatFailsForDaysOrHasAnotherKeyIsLostAndTheVaultKeyStays() {
        saved()
        failing(1_000) { java.security.ProviderException("busy") }
        assertTrue(runCatching { BackupIndex.get(ctx, "pc") }.isFailure)
        File(BackupKeys.dir(ctx), "index.shut").setLastModified(System.currentTimeMillis() - BackupIndex.SHUT_MS - 1000)
        assertTrue(BackupIndex.get(ctx, "pc").segs.isEmpty())
        assertTrue(runCatching { needs() }.isFailure)

        BackupRig.fresh(ctx); saved()
        failing(1_000) { AEADBadTagException() }
        val i = BackupIndex.get(ctx, "pc")
        assertTrue(i.segs.isEmpty()); i.save(ctx)
        assertTrue(runCatching { needs() }.isFailure)
        // The PC still lists one made before: nothing changes. Without it, the key is free.
        i.addSet(BackupIndex.LastSet("new", 1, hex(7), 1, "s", hex(8), 1), 7)
        BackupIndex.kept(ctx, i, setOf("new", "old")); assertTrue(runCatching { needs() }.isFailure)
        BackupIndex.kept(ctx, i, setOf("new")); assertTrue(needs().isEmpty())
    }

    @Test fun givingUpFreesTheKeyEvenWhenTheIndexCantBeRead() {
        saved()
        failing(1_000) { java.security.ProviderException("busy") }
        BackupStatus.giveUpPrivate(ctx)
        assertTrue(needs().isEmpty())
        assertEquals("the PC is told so", emptySet<String>(), BackupIndex.get(ctx, "pc").chain { hex(9) }!!.segs)
    }

    @Test fun anotherDkStartsTheVideosOverAndKeepsWhatTheKeptBackupsNeed() {
        val i = BackupIndex.get(ctx, "pc")
        i.files["h"] = BackupIndex.FileRec(hex(5), 300_000, 1, 100, "g")
        i.lay(listOf("h"), setOf("h"), "g", 1_000_000, 1_000_000) { hex(6) }
        val c = i.chain { hex(7) }!!
        c.segs.forEach { i.verified(it, 1) }
        assertTrue(i.commit(c.id) { "aa" })
        i.addSet(BackupIndex.LastSet("s", 1, hex(7), 1, "s", hex(8), 1), 7); i.save(ctx)
        BackupIndex.resetForTest()
        DerivedKey.resetForTest(); DerivedKey.file(ctx).delete()
        val n = BackupIndex.get(ctx, "pc")
        assertTrue(n.files.isEmpty())
        assertEquals(setOf("g"), needs())
        assertEquals("the next chain has none of it", emptySet<String>(), n.chain { hex(9) }!!.segs)
    }

    @Test fun oneDroppedIsNeverWrittenAgain() {
        val old = BackupIndex.get(ctx, "pc"); seg(old, 1); old.save(ctx)
        BackupIndex.forget(ctx)
        assertTrue(runCatching { old.save(ctx) }.exceptionOrNull() is BackupIndex.Dropped)
        assertTrue(needs().isEmpty())
        seg(old, 2); BackupIndex.leave(ctx, old)
        val n = BackupIndex.get(ctx, "other")
        assertTrue(n.segs.isEmpty()); assertNull(n.committed)
        assertEquals("only to be deleted", setOf(hex(1), hex(2)), n.trash)
    }
}
