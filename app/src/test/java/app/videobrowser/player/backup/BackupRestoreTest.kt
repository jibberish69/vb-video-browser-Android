package app.videobrowser.player.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 📂 Restoring from the PC, public and private, on this phone and on another (docs/ROADMAP-5.md §3.3, §3.6, §3.8 `BackupRestoreTest`, `AdoptRestoreTest`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRestoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var r: BackupRig
    private lateinit var pc: BackupPc
    private val never = { false }

    @Before fun setUp() { BackupRig.fresh(ctx); r = BackupRig(ctx, tmp.newFolder()); pc = BackupPc(r).start() }
    @After fun tearDown() { pc.stop(); r.stop(); BackupRig.clean(ctx) }

    private fun night() { r.wall += BackupStatus.NIGHT_MS; assertEquals(BackupHub.End.DONE, r.hub.backUp(true, true, urgent = false, stop = never)); pc.settle() }
    private fun restore(set: BackupPc.Set, private: Boolean = false, hub: BackupHub = r.hub): BackupRestore.Outcome {
        BackupRestore.run(ctx, hub, BackupNow.Ask.Restore(set.setId, private), never)
        return (if (private) BackupRestore.private else BackupRestore.public)!!
    }
    /** The phone as it is after a reinstall: nothing saved, no key, no Bk. */
    private fun wipe() { Store.resetForTest(); java.io.File(ctx.filesDir, "videos.json").delete(); Store.init(ctx) }
    private fun privates() = Store.all(Store.Viewer(private = true, decoy = false))
    private lateinit var beach: VideoRef

    private fun twoNights() {
        beach = BackupRig.video(ctx, "beach.mp4", 10, private = false)
        Store.addClip(beach, Clip("c1", 0, 1000, name = "first"))
        night()
        Store.addClip(beach, Clip("c2", 2000, 3000, name = "second"))
        night()
    }

    @Test fun theNewestComesBackWithoutAnyKey() {
        twoNights(); wipe(); BackupKeys.dir(ctx).deleteRecursively()
        val o = restore(pc.sets[0])
        assertTrue(o.text, o.ok)
        assertEquals(setOf("first", "second"), Store.clips(beach.key).map { it.name }.toSet())
        assertTrue("the sealed one wasn't needed", pc.seen.filter { it.getString("type") == "fetch" }.none { it.getJSONObject("body").getString("fileId") == pc.sets[0].sealedId })
    }

    @Test fun anOlderOneOpensWithThePhonesOwnKeyOrTheVaultKeyAndSaysSoOtherwise() {
        twoNights(); wipe()
        assertTrue(restore(pc.sets[1]).ok)
        assertEquals("the older version", listOf("first"), Store.clips(beach.key).map { it.name })
        // On a phone without that key.
        wipe(); BackupKeys.dir(ctx).deleteRecursively()
        assertEquals(BackupRestore.NEEDS_KEY, restore(pc.sets[1]).text)
        assertTrue(Store.all(Store.Viewer(false, false)).isEmpty())
        // Sealed with the vault key: that opens it.
        assertTrue(VaultKey.set(ctx, BackupRig.K))
        night(); night()
        wipe()
        assertTrue(restore(pc.sets[1]).ok)
    }

    @Test fun aNewestFileThatIsntWhatThePcSaidIsNotUsed() {
        twoNights()
        val id = pc.sets[0].records.getString("fileId")
        pc.disk[id] = String(pc.disk.getValue(id)).replace("second", "forged").toByteArray()
        wipe()
        // The sealed records of the same set stand in for it.
        assertTrue(restore(pc.sets[0]).ok)
        assertEquals(setOf("first", "second"), Store.clips(beach.key).map { it.name }.toSet())
    }

    private val sizes = mapOf("Secret one.mp4" to 6 * 1024 * 1024 + 5, "Secret two.mp4" to 3_000, "empty.mp4" to 0)
    private fun privateNights(): Map<String, ByteArray> {
        val vs = sizes.map { (n, s) -> BackupRig.video(ctx, n, s) }
        Store.addClip(vs[0], Clip("p1", 0, 1000, name = "hush"))
        beach = BackupRig.video(ctx, "beach.mp4", 10, private = false)
        BackupRig.include(ctx)
        night(); night()
        return vs.associate { it.name to BackupRig.file(it).readBytes() }.also { vs.forEach { v -> BackupRig.file(v).delete() } }
    }

    private fun assertBack(was: Map<String, ByteArray>) {
        assertEquals(was.keys, privates().map { it.ref.name }.toSet())
        for (v in privates()) {
            assertArrayEquals(v.ref.name, was.getValue(v.ref.name), BackupRig.file(v.ref).readBytes())
            assertTrue("in the vault", Vault.entryAt(ctx, v.ref.uri) != null)
        }
        assertEquals(listOf("hush"), privates().first { it.ref.name == "Secret one.mp4" }.clips.map { it.name })
    }

    @Test fun thePrivateAreaComesBackWhole() {
        val was = privateNights(); wipe()
        val o = restore(pc.sets[0], private = true)
        assertTrue(o.text, o.ok)
        assertEquals("Restored the private area: 3 videos back", o.text)
        assertBack(was)
        assertFalse("nothing private is in the library", Store.all(Store.Viewer(false, false)).any { it.ref.name in was })
        // Tapped again: all of it is here.
        assertEquals("Restored the private area: 0 videos back, 3 already here", restore(pc.sets[0], private = true).text)
        // Every fetch event was a sealed one: ids and ranges.
        for (e in pc.seen.filter { it.getString("type") == "fetch" }.map { it.getJSONObject("body") }) assertEquals(setOf("reqId", "fileId", "start", "end", "store"), e.keys().asSequence().toSet())
    }

    @Test fun fromSettingsAPrivatePartIsLeftUntouchedAndNeverSpokenOf() {
        privateNights(); wipe()
        // An older one, from its sealed records, with the key there and without it.
        assertTrue(restore(pc.sets[1]).ok)
        assertTrue(privates().isEmpty())
        assertFalse(BackupRestore.public!!.text.contains("rivate"))
        VaultKey.forget(ctx, evenIfSent = true); ctx.getSharedPreferences("pcvault", 0).edit().clear().commit()
        assertEquals(BackupRestore.NEEDS_KEY, restore(pc.sets[1]).text)
    }

    @Test fun aFlippedByteInASegmentIsRefusedAndTheOthersComeBack() {
        val was = privateNights(); wipe()
        val h = app.videobrowser.player.data.DerivedKey.name(ctx, "secret one.mp4|${sizes["Secret one.mp4"]}")!!
        val p = r.index.committed!!.files.getValue(h).pieces.first()
        pc.disk.getValue(p.segId).let { it[(p.offset + p.length / 2).toInt()] = (it[(p.offset + p.length / 2).toInt()] + 1).toByte() }
        val o = restore(pc.sets[0], private = true)
        assertFalse(o.ok)
        assertTrue(o.text, o.text.contains("1 couldn't be restored"))
        assertEquals(2, Vault.entries(ctx).size)
        assertTrue("no half of it stays", Vault.dir(ctx).listFiles()!!.size == 2)
        assertEquals(was.keys, privates().map { it.ref.name }.toSet())
    }

    @Test fun notEnoughSpaceIsSaidBeforeAnythingIsFetched() {
        privateNights(); wipe()
        BackupRestore.free = { BackupRestore.ROOM + 1000 }
        assertEquals(BackupRestore.NO_SPACE, restore(pc.sets[0], private = true).text)
        assertTrue(Vault.entries(ctx).isEmpty())
    }

    @Test fun aBackupWithoutThePrivateAreaSaysSo() {
        BackupRig.video(ctx, "beach.mp4", 10, private = false); night()
        assertTrue(VaultKey.set(ctx, BackupRig.K)); night()
        assertEquals(BackupRestore.NOT_IN, restore(pc.sets[0], private = true).text)
        assertEquals("one sealed with the phone's own key", BackupRestore.NOT_IN, restore(pc.sets[1], private = true).text)
    }

    @Test fun aLostPhonesBackupsAreRestoredOnTheNewOne() {
        val was = privateNights()
        val words = VaultCrypto.toWords(BackupRig.K).joinToString(" ")
        val old = pc
        r.stop()
        // The new phone: nothing of the old one on it, another identity, the same PC program.
        BackupRig.fresh(ctx)
        val b = BackupRig(ctx, tmp.newFolder())
        val pcB = BackupPc(b).start()
        try {
            pcB.adopted = "Pixel 7" to old
            assertTrue(b.hub.session(true, never) { d, h -> assertTrue(b.hub.ask(d, h)); BackupHub.End.DONE } == BackupHub.End.DONE)
            assertEquals("Pixel 7", b.hub.other!!.adopted)
            assertTrue(b.hub.own!!.sets.isEmpty())
            // The public records: no key. The dates here stay this phone's own.
            assertTrue(restore(old.sets[0], hub = b.hub).ok)
            assertTrue(BackupStatus.dates(ctx).isEmpty())
            assertTrue(Store.get(beach.key) != null)
            assertEquals("no key yet", BackupRestore.NEEDS_KEY, restore(old.sets[0], private = true, hub = b.hub).text)
            assertTrue(VaultKey.set(ctx, VaultCrypto.fromWords(words)!!))
            val o = restore(old.sets[0], private = true, hub = b.hub)
            assertTrue(o.text, o.ok)
            assertBack(was)
        } finally { pcB.stop(); b.stop(); r = b }
    }

    @Test fun aRestoreCutShortGoesOnWhereItWas() {
        val was = privateNights(); wipe()
        var stop = false
        BackupRestore.free = { Vault.freeBytes(it) }
        val t = Thread { while (Vault.entries(ctx).isEmpty()) Thread.sleep(5); stop = true }.apply { start() }
        BackupRestore.run(ctx, r.hub, BackupNow.Ask.Restore(pc.sets[0].setId, true)) { stop }
        t.join()
        assertNull(BackupRestore.private)
        assertTrue(restore(pc.sets[0], private = true).ok)
        assertBack(was)
    }
}
