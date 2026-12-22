package app.videobrowser.player.offload

import android.net.Uri
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.offload.GalleryFake.Companion.there
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.offload.OffloadPc.Companion.until
import app.videobrowser.player.offload.OffloadRig.Companion.BIG
import app.videobrowser.player.offload.OffloadRig.Companion.bytes
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 📲 Playing from the PC, and coming back from it: only whole and right, and the PC's copy goes only on the owner's word. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BringBackTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var r: OffloadRig
    private lateinit var pc: OffloadPc
    private lateinit var v: VideoRef
    private lateinit var id: String
    private val a = bytes(9 * (1 shl 20) + 77, 1)
    private val go = { false }

    @Before fun setUp() {
        OffloadRig.fresh(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        r = OffloadRig(tmp.newFolder()); pc = OffloadPc(r).start()
        v = GalleryFake.add(1, "Lake.mp4", a, "DCIM/Trips/")
        Store.touch(v); Store.addClip(v, 1_000, 5_000, 1, 0, null)
        r.hub.choose(listOf(v)); r.hub.copy(go)
        val e = r.entry(v)!!; id = e.id
        r.hub.index.edit { put(e.copy(state = State.MOVED)) }
        Store.relocate(v, v.asStored(id), false); Store.saveNow(); GalleryFake.delete(1)
        r.hub.back.free = { Long.MAX_VALUE / 2 }
    }
    @After fun tearDown() { pc.stop(); r.stop() }

    private fun now() = Store.get(v.key)!!.ref
    private fun onPcOnly(why: String) {
        assertEquals(why, v.asStored(id).uri, now().uri); assertEquals(why, State.MOVED, r.hub.index.get(id)!!.state)
        assertTrue(why, GalleryFake.items.values.none { !it.pending }); assertTrue(why, id in pc.disk)
    }

    @Test fun itComesBackWholeWhereItWasWithItsClipsAndThePcKeepsItsCopy() {
        var most = 0L
        assertEquals(BringBack.End.DONE, r.hub.back.bring(id, go) { most = it })
        assertEquals(a.size.toLong(), most)
        val n = now(); val i = GalleryFake.items.getValue(n.mediaId)
        assertTrue(there(n)); assertArrayEquals(a, GalleryFake.file(n.mediaId).readBytes()); assertEquals("DCIM/Trips/", i.path); assertEquals(1_750_000_000_000, i.taken)
        assertEquals(1, Store.clips(v.key).size); assertEquals(State.BACK, r.hub.index.get(id)!!.state)
        assertTrue(n.uri in File(r.c.filesDir, "videos.json").readText().replace("\\/", "/"))
        r.hub.copy(go)
        assertTrue("the PC's copy stays till the owner says", id in pc.disk); assertTrue(id in r.hub.plan(r.d).getJSONArray("expect").toString())
        assertTrue(r.hub.back.deletePcCopy(id)); r.hub.copy(go)
        assertFalse(id in pc.disk); assertTrue(there(now())); assertTrue(r.hub.index.all().isEmpty() && r.hub.index.drops().isEmpty())
    }

    @Test fun thePcCopyStaysWhenThePhoneFileIsntThatVideoAnyMore() {
        r.hub.back.bring(id, go)
        GalleryFake.change(now().mediaId, bytes(a.size, 5), quiet = true)
        assertFalse(r.hub.back.deletePcCopy(id)); r.hub.copy(go)
        assertTrue(id in pc.disk); assertFalse("store.delete" in pc.types())
        GalleryFake.delete(now().mediaId); assertFalse(r.hub.back.deletePcCopy(id))
    }

    @Test fun aDamagedCopyIsNeverShownAndNothingOfThePcsGoes() {
        pc.disk[id] = a.copyOf().also { it[a.size - 5]++ }
        assertEquals(BringBack.End.DAMAGED, r.hub.back.bring(id, go))
        onPcOnly("damaged"); assertTrue(GalleryFake.items.isEmpty())
        pc.disk[id] = a.copyOf(a.size - 1); assertEquals(BringBack.End.UNREACHABLE, r.hub.back.bring(id, go)); onPcOnly("shorter")
    }

    @Test fun noErrorOfAFetchMeansLost() {
        for ((e, end) in listOf("away" to BringBack.End.UNREACHABLE, "io" to BringBack.End.UNREACHABLE, "missing" to BringBack.End.MISSING)) {
            pc.fetchError = e
            assertEquals(end, r.hub.back.bring(id, go)); onPcOnly(e); assertFalse(r.hub.index.get(id)!!.givenUp)
        }
    }

    @Test fun stoppedItGoesOnWhereItWas() {
        var came = 0L
        assertEquals(BringBack.End.STOPPED, r.hub.back.bring(id, { came > 0 }) { came = it })
        onPcOnly("stopped"); assertTrue(came in 1 until a.size)
        val into = r.hub.index.get(id)!!.into; assertTrue(into.isNotEmpty())
        val h = r.restart(); h.back.free = { Long.MAX_VALUE / 2 }
        val before = pc.types().count { it == "fetch" }
        assertEquals(BringBack.End.DONE, h.back.bring(id, go))
        assertEquals("only the rest", 1, pc.types().count { it == "fetch" } - before)
        assertEquals(1, GalleryFake.items.size); assertArrayEquals(a, GalleryFake.file(now().mediaId).readBytes())
    }

    @Test fun aHalfThatIsWrongIsWrittenAgainFromTheStart() {
        var came = 0L
        r.hub.back.bring(id, { came > 0 }) { came = it }
        val f = GalleryFake.file(GalleryFake.items.keys.single()); f.writeBytes(f.readBytes().also { it[9]++ })
        assertEquals(BringBack.End.DONE, r.hub.back.bring(id, go)); assertArrayEquals(a, GalleryFake.file(now().mediaId).readBytes())
    }

    @Test fun withoutRoomOrWithoutThePcNothingChanges() {
        r.hub.back.free = { a.size + BringBack.ROOM - 1 }
        assertEquals(BringBack.End.NO_SPACE, r.hub.back.bring(id, go)); onPcOnly("no room")
        r.hub.back.free = { Long.MAX_VALUE / 2 }; pc.stop(); r.skip += 31_000
        assertEquals(BringBack.End.UNREACHABLE, r.hub.back.bring(id, go)); onPcOnly("nobody there")
    }

    @Test fun savedDataThatCantBeWrittenTakesItBack() {
        val f = File(r.c.filesDir, "videos.json"); f.delete(); f.mkdirs(); File(f, "x").writeText("x")
        val end = r.hub.back.bring(id, go)
        f.deleteRecursively()
        assertEquals(BringBack.End.FAILED, end); onPcOnly("not written down"); assertEquals(1, Store.clips(v.key).size)
    }

    @Test fun aPrivateOneComesBackIntoTheVaultAndNowhereElse() {
        Store.setPrivate(listOf(v.asStored(id)), true)
        assertEquals(BringBack.End.DONE, r.hub.back.bring(id, go))
        assertTrue("nothing in the gallery", GalleryFake.items.isEmpty())
        assertTrue(now().uri.startsWith(Uri.fromFile(Vault.dir(r.c)).toString())); assertTrue(Store.isPrivate(v.key)); assertEquals(1, Store.clips(v.key).size)
        assertArrayEquals(a, File(Uri.parse(now().uri).path!!).readBytes())
        r.hub.copy(go); assertFalse("the PC's plain copy goes: the phone has the video (D1a)", id in pc.disk)
    }

    @Test fun hiddenWhileItComesItIsNotShown() {
        var done = false
        val end = r.hub.back.bring(id, go) { if (!done) { done = true; Store.setPrivate(listOf(v.asStored(id)), true) } }
        assertEquals(BringBack.End.DONE, end); assertTrue(GalleryFake.items.isEmpty()); assertTrue(Store.isPrivate(v.key)); assertTrue(now().uri.startsWith("file:"))
    }

    @Test @Config(sdk = [28]) fun onOlderPhonesItIsAFileNobodySeesUntilItIsWhole() {
        // (Android's gallery isn't told in this test: the file is used by its own address.)
        val dir = tmp.newFolder("DCIM"); r.hub.index.edit { update(id) { it.copy(path = File(dir, "Lake.mp4").path) } }
        var hidden = false
        assertEquals(BringBack.End.DONE, r.hub.back.bring(id, go) { hidden = dir.list()!!.single().startsWith(".") })
        assertTrue(hidden); assertEquals(listOf("Lake.mp4"), dir.list()!!.toList()); assertArrayEquals(a, File(dir, "Lake.mp4").readBytes())
    }

    /* ---------- playing ---------- */

    @Test fun itPlaysFromThePcFromAnyPlace() {
        MediaOpener.stored.open(id, false).use { m ->
            assertEquals(a.size.toLong(), m.size)
            val b = ByteArray(300_000)
            for (at in listOf(0L, 5_000_000L, 200L, a.size - 40L, (1L shl 20) - 3, a.size - 1L)) {
                var got = 0
                while (got < b.size) { val n = m.readAt(at + got, b, got, b.size - got); if (n < 0) break; got += n }
                assertEquals(minOf(b.size.toLong(), a.size - at).toInt(), got)
                assertArrayEquals("$at", a.copyOfRange(at.toInt(), at.toInt() + got), b.copyOf(got))
            }
            assertEquals(-1, m.readAt(a.size.toLong(), b, 0, 10))
        }
        assertTrue(pc.seen.filter { it.getString("type") == "fetch" }.all { it.getJSONObject("body").let { b -> b.getLong("end") - b.getLong("start") < 8 shl 20 && b.getString("store") == "offload" } })
    }

    @Test fun readFromStartToEndItAsksForFewPieces() {
        val before = pc.types().count { it == "fetch" }
        MediaOpener.stored.open(id, false).use { m ->
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(64 * 1024)
            while (true) { val n = m.readAt(out.size().toLong(), b, 0, b.size); if (n < 0) break; out.write(b, 0, n) }
            assertArrayEquals(a, out.toByteArray())
        }
        assertTrue("${pc.types().count { it == "fetch" } - before}", pc.types().count { it == "fetch" } - before <= 5)
    }

    @Test fun aPrivateVideoIsntReadFromThePc() {
        val n = pc.types().size
        assertThrows(StoredUnavailable::class.java) { MediaOpener.stored.open(id, true) }
        Thread.sleep(300); assertEquals("the PC hears nothing of it", n, pc.types().size)
    }

    @Test fun aPcThatIsGoneOrHasntGotItSaysSoAndChangesNothing() {
        pc.fetchError = "missing"
        MediaOpener.stored.open(id, false).use { m -> assertThrows(StoredUnavailable::class.java) { m.readAt(0, ByteArray(10), 0, 10) } }
        pc.fetchError = null; pc.stop(); r.skip += 31_000; OffloadLink.waitMs = 200
        assertThrows(StoredUnavailable::class.java) { MediaOpener.stored.open(id, false) }
        onPcOnly("away"); assertNotNull(Store.get(v.key))
    }

    @Test fun theWindowClosesSoonAfterTheLastReader() {
        var open = 0
        OffloadLink.windows = { open++; AutoCloseable { open-- } }
        Thread.sleep(200)
        val x = MediaOpener.stored.open(id, false); val y = MediaOpener.stored.open(id, false)
        assertEquals(1, open); x.close(); x.close(); Thread.sleep(200); assertEquals(1, open)
        y.close(); until { open == 0 }
    }
}
