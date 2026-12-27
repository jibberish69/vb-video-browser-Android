package app.videobrowser.desk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ✏ Changes from the lists: shown at once, sent as ops, and let go once the phone's library has them. */
class LibraryEditorTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val model = phone.serveOps()
    private val a = "A".padEnd(22, 'x')
    private val b = "B".padEnd(22, 'x')
    private var clock = 1_000L

    init {
        model.video(model.pub, a, "a.mp4").also { it.tags = listOf("old", "sun"); model.clip(it, 1_000, 3_000) }
        model.video(model.pub, b, "b.mp4").tags = listOf("old")
        model.publish(phone)
        phone.paired += me.fingerprintHex
    }

    private val client = PhoneClient(me, phone.phone(), { true })
    private var lib = read()
    private val queue = OpsQueue.forPhone(client, DeskLibrary.PUBLIC)
    private val ed = LibraryEditor({ lib }, { queue }, { clock })

    @After fun tearDown() { client.close(); phone.close() }

    private fun read() = (client.library(null) as PhoneClient.LibraryAnswer.Changed).library

    @Test fun `a change shows at once, and stays until the phone's library has it`() {
        assertTrue(ed.favorite(listOf(a, b, "gone"), true))
        assertTrue(ed.library.videos.all { it.fav })
        assertTrue(lib.videos.none { it.fav })
        ed.settle()
        assertTrue("still waiting to be sent", ed.busy)
        assertEquals(OpsQueue.Sent.ACKED, queue.pump(force = true))
        assertTrue(model.pub.videos.values.all { it.fav })
        ed.settle()
        assertTrue("the library here is still the old one", ed.busy && ed.library.videos.all { it.fav })
        lib = read()
        ed.settle()
        assertFalse(ed.busy)
        assertTrue(ed.library.videos.all { it.fav })
        assertFalse("nothing to change", ed.favorite(listOf(a), true))
    }

    @Test fun `what the phone refused isn't shown for ever`() {
        ed.tagVideos(listOf(a), setOf("old", "sun"), setOf("new"))
        model.pub.videos.remove(a)
        model.phoneEdit(model.pub) {}
        model.publish(phone)
        queue.pump(force = true)
        ed.settle()
        // While the library is still being read, it isn't given up.
        clock += LibraryEditor.SETTLE_MS * 2
        ed.settle(reading = true)
        assertTrue(ed.busy)
        clock += LibraryEditor.SETTLE_MS
        ed.settle()
        assertFalse(ed.busy)
        assertEquals(listOf("old", "sun"), ed.library.byMid[a]!!.tags)
    }

    @Test fun `tags for several videos keep what only some of them have`() {
        ed.tagVideos(listOf(a, b), setOf("old"), setOf("trip"))
        queue.pump(force = true)
        assertEquals(setOf("sun", "trip"), model.pub.videos[a]!!.tags.toSet())
        assertEquals(listOf("trip"), model.pub.videos[b]!!.tags)
    }

    @Test fun `a new playlist waits for its own id, and none is ever left empty`() {
        assertFalse(ed.newPlaylist("  ", listOf(a)))
        assertTrue(ed.newPlaylist(" Trip ", listOf(a, a, b)))
        val fresh = ed.library.playlists.single()
        assertEquals(listOf(a, b), fresh.mids)
        assertFalse(ed.rename(fresh, "Other"))
        assertNotNull(ed.notice)
        queue.pump(force = true)
        lib = read()
        assertEquals("shown once, not twice", 1, ed.library.playlists.size)
        ed.settle()
        val p = ed.library.playlists.single()
        assertFalse(p.id.startsWith(LibraryEditor.NEW))
        assertFalse(ed.takeOut(p, listOf(a, b)))
        assertTrue(ed.takeOut(p, listOf(a)))
        assertEquals(listOf(b), ed.library.playlists.single().mids)
        queue.pump(force = true)
        assertEquals(listOf(b), model.pub.playlists.values.single().mids)
        lib = read(); ed.settle()
        assertTrue(ed.delete(ed.library.playlists.single()))
        assertTrue(ed.library.playlists.isEmpty())
        queue.pump(force = true)
        assertTrue(model.pub.playlists.isEmpty())
    }

    @Test fun `two changes to one clip both arrive, and a wipe ends everything`() {
        fun row() = ed.library.videos.first { it.mid == a }.let { v -> ClipRow(v, v.clips.single()) }
        ed.changeClips(listOf(row())) { it.copy(rating = 4) }
        ed.changeClips(listOf(row())) { it.copy(name = "Best", on = false) }
        assertEquals(4, row().clip.rating)
        queue.pump(force = true); queue.pump(force = true)
        model.pub.videos[a]!!.clips.single().let { c -> assertEquals(listOf(4, "Best", false), listOf(c.rating, c.name, c.on)) }
        ed.deleteClips(listOf(row()))
        assertTrue(ed.library.byMid[a]!!.clips.isEmpty())
        ed.notice = "x"
        ed.wipe()
        assertNull(ed.notice)
        assertFalse(ed.busy)
        assertFalse(ed.favorite(listOf(a), true))
    }

    @Test fun `a turned picture, a place and a playlist's order are kept on the phone`() {
        phone.features = phone.features + "ops2"
        val turned = app.videobrowser.player.data.Look("", 90, true)
        assertTrue(ed.look(a, turned))
        assertFalse("nothing changed", ed.look(a, turned))
        assertTrue(ed.left(b, 30_000))
        assertFalse("still there", ed.left(b, 31_000))
        assertFalse(ed.left("gone", 9_000))
        assertNull(ed.notice)
        assertEquals(turned, ed.library.byMid[a]!!.look)
        assertEquals(30_000L, ed.library.byMid[b]!!.pos)
        ed.newPlaylist("Trip", listOf(a, b))
        queue.pump(force = true)
        lib = read(); ed.settle()
        assertEquals("the phone has them too", turned to 30_000L, lib.byMid[a]!!.look to lib.byMid[b]!!.pos)
        val p = ed.library.playlists.single()
        assertFalse("never loses a video", ed.order(p, listOf(b)))
        assertTrue(ed.order(p, listOf(b, a)))
        assertEquals(listOf(b, a), ed.library.playlists.single().mids)
        queue.pump(force = true)
        assertEquals(listOf(b, a), model.pub.playlists.values.single().mids)
    }

    @Test fun `private videos go in folders, by the capitals a folder has`() {
        phone.features = phone.features + "ops2"
        phone.scopes[me.fingerprintHex] = StubPhone.Scope.REAL
        val v = listOf("a.mp4", "b.mp4", "c.mp4").mapIndexed { i, n -> model.video(model.priv, "P$i".padEnd(22, 'x'), n) }
        val (x, y, z) = v.map { it.mid }
        model.publish(phone)
        fun now() = (client.privateLibrary(null) as PhoneClient.PrivateAnswer.Changed).library
        var private = now()
        val q = OpsQueue.forPhone(client, DeskLibrary.PRIVATE)
        val e = LibraryEditor({ private }, { q }, { clock })
        fun sync() { q.sendAll(); private = now(); e.settle(); assertFalse(e.busy) }
        fun where(l: DeskLibrary) = listOf(x, y, z).map { l.byMid[it]!!.vaultFolder }
        assertEquals("Trips", e.putInFolder(listOf(x, y), " Trips "))
        assertEquals(listOf("Trips"), e.library.folders)
        assertEquals("Trips", e.putInFolder(listOf(z), "trips"))
        assertNull("already there", e.putInFolder(listOf(z), "TRIPS"))
        assertEquals("Art", e.putInFolder(listOf(z), "Art"))
        assertEquals(listOf("Art", "Trips"), e.library.folders)
        assertEquals(listOf("Trips", "Trips", "Art"), where(e.library))
        sync()
        assertEquals(listOf("Trips", "Trips", "Art"), where(private))
        assertEquals(listOf("Art", "Trips"), private.folders)
        assertEquals("Journeys", e.renameFolder("Trips", "Journeys"))
        assertEquals(listOf("Journeys", "Journeys", "Art"), where(e.library))
        assertEquals("the two become one", "Art", e.renameFolder("Journeys", "art"))
        assertEquals(listOf("Art"), e.library.folders)
        sync()
        assertEquals(listOf("Art", "Art", "Art"), where(private))
        assertEquals("", e.putInFolder(listOf(x), ""))
        assertTrue(e.deleteFolder("Art"))
        assertTrue(e.library.folders.isEmpty())
        sync()
        assertEquals(listOf("", "", ""), where(private))
        assertTrue("the videos stay", private.folders.isEmpty() && private.videos.size == 3)
    }

    @Test fun `without the phone, the owner is told and nothing changes`() {
        val alone = LibraryEditor({ lib }, { null })
        assertFalse(alone.favorite(listOf(a), true))
        assertNotNull(alone.notice)
        assertTrue(alone.library.videos.none { it.fav })
    }
}
