package app.videobrowser.player

import android.Manifest
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.media3.common.C
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.catalog.AutoScan
import app.videobrowser.player.catalog.Catalog
import app.videobrowser.player.clips.FrameSource
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.data.Duplicates
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.desk.PhoneLibrary
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.suggest.SuggestTask
import app.videobrowser.player.ui.LibraryPanel
import app.videobrowser.player.ui.MainActivity
import app.videobrowser.player.ui.PrivateActivity
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.util.findNamed
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File

/**
 * 🖥 A video whose file is only on the PC (ROADMAP-5 §13.5, step 3.0): it shows in the library,
 * plays from a stand-in for the PC, keeps its clips, edits and playlists, is in backups, is left
 * alone by everything that reads many frames, and a private one is as hidden as any private video.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class StoredRefTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var data: ByteArray
    private lateinit var local: VideoRef
    private lateinit var stored: VideoRef
    private lateinit var pc: StoredStub
    private val other = VideoRef("content://media/external/video/media/7", "Beach.mp4", 5_000, 60_000, 1920, 1080, "Camera", 1_780_000_000_000, 7)
    private val midKey = ByteArray(32) { it.toByte() }
    private val controllers = mutableListOf<ActivityController<*>>()

    @Before fun setUp() {
        Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).eraseColor(Color.BLACK)
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(app)
        data = StoredStub.video(app)
        local = StoredStub.ref(data)
        stored = local.asStored(StoredStub.ID)
        pc = StoredStub(mapOf(StoredStub.ID to data))
        MediaOpener.stored = pc
        ScreensTest.FakeMedia.reset()
        ScreensTest.FakeMedia.refs = listOf(other)
        Robolectric.setupContentProvider(ScreensTest.FakeMedia::class.java, "media")
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        MediaOpener.resetForTest()
        StoredRepo.resetForTest()
        SceneFinder.resetForTest()
        Exports.resetForTest()
        Store.resetForTest()
        Privacy.resetForTest()
        File(app.noBackupFilesDir, "offload").deleteRecursively()
    }

    private fun idle(rounds: Int = 25) {
        repeat(rounds) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(15) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun <T : Activity> open(c: ActivityController<T>): T { controllers += c; return c.setup().get() }

    /** A picture of the screen, kept with the other screens' (build/screens) to look at. */
    private fun shot(a: Activity, name: String) {
        val v = a.window.decorView
        val b = Bitmap.createBitmap(maxOf(1, v.width), maxOf(1, v.height), Bitmap.Config.ARGB_8888)
        v.draw(android.graphics.Canvas(b))
        File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Its file goes to the PC, as lane 3A will do it. */
    private fun goToPc(v: VideoRef = local, private: Boolean = false) = Store.relocate(v, v.asStored(StoredStub.ID), private)

    private fun seed() {
        Store.setFavorite(local, true)
        Store.addClip(local, 1_000, 3_000, 1, 4, null)
        Store.addMark(local, 2_500)
        Store.saveEdit(Edit("edit0001", "Best of", listOf(EditPart(local, 500, 2_000), EditPart(other, 0, 1_000))))
        Store.newPlaylist("Summer", listOf(local, other), private = false)
    }

    private fun library(a: Activity): LibraryPanel = find(a.window.decorView)!!
    private fun find(v: View): LibraryPanel? = v as? LibraryPanel
        ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
    private fun texts(v: View): List<String> = listOfNotNull((v as? TextView)?.text?.toString()) +
        ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())

    /* ---------- the model ---------- */

    @Test fun theSameVideoAtAnotherAddress() {
        assertEquals(local.key, stored.key)
        assertEquals("vbstore:${StoredStub.ID}", stored.uri)
        assertEquals(StoredStub.ID, stored.storedId)
        assertTrue(stored.isStored); assertFalse(stored.onPhone); assertFalse(stored.isRemote)
        assertTrue(local.onPhone); assertFalse(local.isStored)
        assertEquals(local, stored.copy(uri = local.uri, mediaId = local.mediaId))
        val link = VideoRef("http://10.0.0.2/a.mp4", "a.mp4")
        assertFalse(link.onPhone); assertFalse(link.isStored)
        for (bad in listOf("", "xyz", "../../../../../../etc", StoredStub.ID.uppercase(), "$stored/x")) assertTrue(bad, runCatching { local.asStored(bad) }.isFailure)
    }

    @Test fun clipsEditsAndPlaylistsFollowItAndComeBack() {
        seed()
        goToPc()
        val rec = Store.get(local.key)!!
        assertEquals(stored.uri, rec.ref.uri)
        assertEquals(1, rec.clips.size); assertTrue(rec.fav); assertEquals(listOf(2_500L), Store.marks(local.key))
        assertEquals(stored.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(500L to 2_000L, Store.edit("edit0001")!!.parts[0].let { it.start to it.end })
        assertEquals(stored.uri, Store.playlists().single().videos[0].uri)
        assertEquals(listOf(stored.key), StoredRepo.list(Store.Viewer(false, false)).map { it.key })
        // And back, as a file with another address.
        val back = local.copy(uri = "content://media/external/video/media/99", mediaId = 99)
        Store.relocate(Store.get(local.key)!!.ref, back, private = false)
        assertEquals(back.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(1, Store.clips(local.key).size)
        assertTrue(StoredRepo.list(Store.Viewer(false, false)).isEmpty())
    }

    @Test fun nothingOrdinaryTakesItsRecordAwayOrPointsItAtAGoneFile() {
        goToPc()
        StoredRepo.index = StoredRepo.Index { it == StoredStub.ID }
        // Nothing is saved for it but that it exists.
        Store.clearHistory()
        assertNotNull(Store.get(stored.key))
        // A screen still holding the old address saves where it was.
        Store.savePosition(local, 4_000, 8_000)
        assertEquals(stored.uri, Store.get(stored.key)!!.ref.uri)
        // A list of the phone's videos read just before its file went.
        Store.syncWithLibrary(listOf(local, other))
        assertEquals(stored.uri, Store.get(stored.key)!!.ref.uri)
        // The copy on the phone deleted: the video, and what's saved for it, stay.
        Store.forget(listOf(local))
        assertNotNull(Store.get(stored.key))
        Store.toBin(listOf(local))
        assertNotNull(Store.get(stored.key)); assertFalse(Store.inBin(stored.key))
        // Forgotten as what it is, it goes.
        Store.forget(listOf(stored))
        assertNull(Store.get(stored.key))
    }

    @Test fun withoutItsCopyKnownAFileHereIsTaken() {
        // A backup restored on a new phone, where the file is in the gallery.
        seed()
        goToPc()
        Store.syncWithLibrary(listOf(local, other))
        assertEquals(local.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(local.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(local.uri, Store.playlists().single().videos[0].uri)
    }

    @Test fun aPartPastItsRecordedLengthStillRaisesIt() {
        seed()
        goToPc()
        val e = Store.edit("edit0001")!!
        Store.saveEdit(e.copy(parts = listOf(e.parts[0].copy(end = 9_500), e.parts[1])))
        val saved = Store.edit("edit0001")!!.parts[0]
        assertEquals(9_500, saved.end)
        assertTrue(saved.video.durationMs >= 9_500)
        assertEquals(stored.uri, saved.video.uri)
    }

    /* ---------- saved data ---------- */

    @Test fun savedDataRoundTripsAndOlderDataLoadsUnchanged() {
        seed()
        val file = File(app.filesDir, "videos.json")
        Store.flush(); idle(5)
        val before = file.readText()
        assertFalse("nothing new in data without a stored video", before.contains("stored") || before.contains("vbstore"))
        Store.resetForTest(); Store.init(app)
        assertNull(Store.lastError)
        assertEquals(local.uri, Store.get(local.key)!!.ref.uri)
        goToPc()
        Store.flush(); idle(5)
        Store.resetForTest(); Store.init(app)
        assertNull(Store.lastError)
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(stored.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(1, Store.clips(local.key).size)
    }

    @Test fun aStoredAddressThatNamesNoFileNeverStopsSavedDataFromLoading() {
        Store.touch(stored.copy(uri = "vbstore:not a file"))
        Store.touch(other)
        val text = Store.backupText(withPrivate = false)
        Store.resetForTest(); Store.init(app)
        assertNotNull(Store.restore(text))
        assertNotNull(Store.get(other.key))
        assertEquals(1, StoredRepo.list(Store.Viewer(false, false)).size)
        assertNull(ThumbLoader.poster(app, StoredRepo.list(Store.Viewer(false, false)).single()))
    }

    @Test fun backupsHoldStoredVideos() {
        seed()
        goToPc()
        val text = Store.backupText(withPrivate = false)
        Store.resetForTest(); File(app.filesDir, "videos.json").delete(); Store.init(app)
        Store.forget(Store.all().map { it.ref })
        assertNotNull(Store.restore(text))
        val r = Store.get(local.key)!!
        assertEquals(stored.uri, r.ref.uri)
        assertEquals(1, r.clips.size)
        assertEquals(stored.uri, Store.edit("edit0001")!!.parts[0].video.uri)
    }

    @Test fun anOldBackupRestoresOntoAStoredVideo() {
        seed()
        val old = Store.backupText(withPrivate = false)
        Store.deleteEdit("edit0001")
        Store.playlists().forEach { Store.deletePlaylist(it.id) }
        Store.clips(local.key).forEach { Store.deleteClip(local.key, it.id) }
        goToPc()
        StoredRepo.index = StoredRepo.Index { true }
        assertNotNull(Store.restore(old))
        assertEquals("it stays where it is", stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals("the backup's clip joins it", 1, Store.clips(local.key).size)
        assertEquals("the backup's timeline plays from there too", stored.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(stored.uri, Store.playlists().single().videos[0].uri)
        assertEquals(other.uri, Store.edit("edit0001")!!.parts[1].video.uri)
    }

    @Test fun aPrivateBackupHoldsAPrivateStoredVideo() {
        Store.setPrivate(listOf(local), true)
        Store.addClip(local, 0, 900, 1, 0, null)
        goToPc(private = true)
        assertTrue(Store.privateBackupText().contains(stored.uri))
        assertFalse(Store.backupText(withPrivate = false).contains(stored.uri))
    }

    /* ---------- a phone copy left over, and old addresses ---------- */

    private fun reload() { Store.flush(); idle(5); Store.resetForTest(); Store.init(app) }

    @Test fun aLeftoverCopyRenamedLeavesTheOneOnThePcAsItIs() {
        seed()
        goToPc()
        val renamed = local.copy(name = "Lake.mp4")
        Store.relocate(local, renamed, private = false)
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(1, Store.clips(local.key).size)
        assertEquals(stored.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(stored.uri, Store.playlists().single().videos[0].uri)
        assertEquals("the renamed file has them too", 1, Store.clips(renamed.key).size)
        assertEquals(listOf(2_500L), Store.marks(renamed.key))
        assertFalse(Store.clips(renamed.key)[0].id == Store.clips(local.key)[0].id)
        Store.toBin(listOf(renamed))
        assertEquals("deleting it takes nothing", 1, Store.clips(local.key).size)
        assertEquals(500L, Store.edit("edit0001")!!.parts[0].start)
        reload()
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
    }

    @Test fun aLeftoverCopyHiddenKeepsTheAddressAndLeavesNothingPublic() {
        seed()
        goToPc()
        val vault = local.copy(uri = "file:///data/vault/a/Lake trip.mp4", mediaId = -1)
        Store.setPrivate(listOf(local), true)
        Store.relocate(local, vault, private = true)
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertTrue(Store.isPrivate(local.key))
        // Under another name, as when the vault has one of that name: both are private.
        Store.setPrivate(listOf(local), false)
        val other = vault.copy(name = "Lake trip (1).mp4")
        Store.relocate(local, other, private = true)
        assertTrue(Store.isPrivate(other.key)); assertTrue(Store.isPrivate(local.key))
        assertTrue(Store.all(Store.Viewer(false, false)).none { it.ref.name.startsWith("Lake") })
        assertEquals(1, Store.clips(other.key).size); assertEquals(1, Store.clips(local.key).size)
        // Put back under yet another name: the private clips don't go public with it.
        val out = local.copy(name = "Lake trip (2).mp4")
        Store.relocate(local, out, private = false)
        assertTrue(Store.clips(out.key).isEmpty()); assertFalse(Store.isPrivate(out.key))
        assertTrue(Store.isPrivate(local.key)); assertEquals(1, Store.clips(local.key).size)
    }

    @Test fun extraCopiesDeletedNeverTakeTheAddress() {
        seed()
        goToPc()
        // The leftover copy is the extra one…
        val keptCopy = local.copy(uri = "content://media/external/video/media/50", name = "Copy.mp4", mediaId = 50)
        Store.relocate(local, keptCopy, private = false)
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(1, Store.clips(keptCopy.key).size)
        // …or the one kept.
        Store.addClip(keptCopy, 5_000, 6_000, 1, 0, null)
        Store.saveEdit(Edit("edit0002", "Copy's", listOf(EditPart(keptCopy, 0, 1_000))))
        Store.relocate(keptCopy, local, private = false)
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertTrue(Store.clips(local.key).any { it.start == 5_000L })
        assertEquals(stored.uri, Store.edit("edit0002")!!.parts[0].video.uri)
        // Moved as the video it is, it goes.
        val back = local.copy(uri = "content://media/external/video/media/99", mediaId = 99)
        Store.relocate(Store.get(local.key)!!.ref, back, private = false)
        assertEquals(back.uri, Store.get(local.key)!!.ref.uri)
    }

    @Test fun aStalePlayerNeverPutsAnOldFileIdBack() {
        goToPc()
        val again = local.asStored(StoredStub.ID2)
        Store.relocate(stored, again, private = false)
        Store.savePosition(stored, 4_000, 8_000)
        assertEquals(again.uri, Store.get(local.key)!!.ref.uri)
        // Nor a timeline or a playlist open since then, whatever it held.
        for (old in listOf(stored, local)) {
            Store.saveEdit(Edit("edit0009", "Old", listOf(EditPart(old, 0, 1_000))))
            assertEquals(again.uri, Store.edit("edit0009")!!.parts[0].video.uri)
            assertEquals(again.uri, Store.newPlaylist("Old", listOf(old), private = false).videos[0].uri)
        }
        // Brought back: an old stored address is as dead.
        Store.relocate(again, local, private = false)
        Store.saveEdit(Edit("edit0009", "Old", listOf(EditPart(again, 0, 1_000))))
        assertEquals(local.uri, Store.edit("edit0009")!!.parts[0].video.uri)
    }

    @Test fun aRestoredTimelineWithAnOldFileIdFollows() {
        seed()
        goToPc()
        val old = Store.backupText(withPrivate = false)
        Store.deleteEdit("edit0001"); Store.playlists().forEach { Store.deletePlaylist(it.id) }
        val again = local.asStored(StoredStub.ID2)
        Store.relocate(stored, again, private = false)
        assertNotNull(Store.restore(old))
        assertEquals(again.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(again.uri, Store.edit("edit0001")!!.parts[0].video.uri)
        assertEquals(again.uri, Store.playlists().single().videos[0].uri)
    }

    /** A backup with it on the PC, and saved data here from when it was on the phone. */
    private fun backupOnPcAndOldDataHere(): String {
        seed()
        goToPc()
        val text = Store.backupText(withPrivate = false)
        Store.resetForTest(); File(app.filesDir, "videos.json").delete(); Store.init(app)
        Store.addClip(local, 4_000, 5_000, 1, 0, null)
        Store.saveEdit(Edit("edit0005", "Here", listOf(EditPart(local, 0, 1_000))))
        return text
    }

    @Test fun aRestoreTakesTheAddressOnThePcWhenTheFileIsntHere() {
        val text = backupOnPcAndOldDataHere()
        Store.syncWithLibrary(listOf(other))
        assertNotNull(Store.restore(text))
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(2, Store.clips(local.key).size)
        for (id in listOf("edit0001", "edit0005")) assertEquals(stored.uri, Store.edit(id)!!.parts[0].video.uri)
    }

    @Test fun aRestoreKeepsAFileThatIsHere() {
        val text = backupOnPcAndOldDataHere()
        Store.syncWithLibrary(listOf(other, local))
        assertNotNull(Store.restore(text))
        assertEquals(local.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(local.uri, Store.edit("edit0001")!!.parts[0].video.uri)
    }

    @Test fun aRestoreBeforeTheLibraryIsReadDecidesOnceItIs() {
        val text = backupOnPcAndOldDataHere()
        assertNotNull(Store.restore(text))
        assertEquals("not known yet", local.uri, Store.get(local.key)!!.ref.uri)
        reload()
        // A list that couldn't be read says nothing.
        Store.syncWithLibrary(emptyList())
        assertEquals(local.uri, Store.get(local.key)!!.ref.uri)
        Store.syncWithLibrary(listOf(other))
        assertEquals(stored.uri, Store.get(local.key)!!.ref.uri)
        assertEquals(stored.uri, Store.edit("edit0005")!!.parts[0].video.uri)
    }

    @Test fun aRestoreChangesNothingWhenItCantTell() {
        // A private video in a folder the owner picked: no library lists it, ever.
        val picked = local.copy(uri = "content://com.android.externalstorage.documents/tree/x/document/y", mediaId = -1)
        seed(); goToPc()
        val text = Store.backupText(withPrivate = false)
        fun old(v: VideoRef) { Store.resetForTest(); File(app.filesDir, "videos.json").delete(); Store.init(app); Store.addClip(v, 4_000, 5_000, 1, 0, null) }
        old(picked); Store.setPrivate(listOf(picked, other), true)
        assertNotNull(Store.restore(text))
        Store.syncWithLibrary(listOf(other))
        assertEquals(picked.uri, Store.get(local.key)!!.ref.uri)
        // On a card that isn't in.
        val card = local.copy(uri = "file:///storage/1234-5678/DCIM/x.mp4", mediaId = -1)
        old(card); assertNotNull(Store.restore(text)); Store.syncWithLibrary(listOf(other))
        assertEquals(card.uri, Store.get(local.key)!!.ref.uri)
        // Android shows only the videos the owner chose.
        old(local); assertNotNull(Store.restore(text))
        shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Store.syncWithLibrary(listOf(other))
        assertEquals(local.uri, Store.get(local.key)!!.ref.uri)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        Store.syncWithLibrary(listOf(other))
        assertEquals("told once it can", stored.uri, Store.get(local.key)!!.ref.uri)
    }

    /* ---------- the library ---------- */

    @Test fun theLibraryShowsItWithItsBadgeAndFilter() {
        seed()
        val a = open(Robolectric.buildActivity(MainActivity::class.java)); idle()
        val lib = library(a)
        assertEquals("just the phone's own", setOf(other.key), lib.shownForTest().map { it.key }.toSet())
        assertNull("no filter for what there's none of", lib.findViewWithTag<View>("stored"))
        goToPc()
        lib.refresh(); idle()
        assertEquals(setOf(other.key, stored.key), lib.shownForTest().map { it.key }.toSet())
        assertTrue(texts(lib).any { it.contains("🖥 Only on PC (1)") })
        shot(a, "stored-library")
        assertTrue("the tile says so", texts(lib).any { it.startsWith("🖥 Only on PC · ") })
        lib.chooseForTest("stored")
        assertEquals(listOf(stored.key), lib.shownForTest().map { it.key })
        lib.chooseForTest("fav")
        assertEquals(listOf(stored.key), lib.shownForTest().map { it.key })
        lib.chooseForTest("folder:Camera")
        assertEquals(2, lib.shownForTest().size)
        assertTrue("a tile never reads its file", pc.asks.isEmpty())
    }

    @Test fun aListReadBeforeItsFileWentShowsItOnce() {
        ScreensTest.FakeMedia.refs = listOf(other, local)
        val a = open(Robolectric.buildActivity(MainActivity::class.java)); idle()
        val lib = library(a)
        Store.touch(local)
        goToPc()
        lib.refresh(); idle(5)
        assertEquals(listOf(stored.uri), lib.shownForTest().filter { it.key == local.key }.map { it.uri })
    }

    @Test fun nothingThatNeedsItsFileIsOffered() {
        Privacy.setPin("2468")
        goToPc()
        val a = open(Robolectric.buildActivity(MainActivity::class.java)); idle()
        val lib = library(a)
        fun offered(r: VideoRef): Int {
            lib.selectForTest(listOf(r))
            lib.selectionMenu(lib); idle(3)
            val sheet = ShadowDialog.getLatestDialog()!!
            val labels = texts(sheet.window!!.decorView)
            sheet.dismiss()
            assertTrue(labels.any { it.contains("Tags") })
            return listOf("✏ Rename…", "🗑 Delete from the phone…", "📺 Play on TV…", "🔄 Turn the file for good…", "✂ Set where it really starts and ends…", "✂ Same trim for all (a series' intro and credits)…")
                .count { want -> labels.any { want in it } }
        }
        assertEquals(0, offered(stored))
        assertEquals("a video here has them all", 6, offered(other))
        // Hidden or not is about its file too: refused, whoever asks (nothing may put a private video only on the PC yet).
        lib.selectForTest(listOf(stored))
        lib.onSelectionAction(LibraryPanel.MENU_PRIVATE); idle(3)
        assertFalse(Store.isPrivate(stored.key))
        assertEquals("One video is only on your PC. Bring it back to the phone, then hide it.", ShadowToast.getTextOfLatestToast())
        lib.onSelectionAction(LibraryPanel.MENU_DELETE); idle(3)
        assertNotNull(Store.get(stored.key))
    }

    /* ---------- playing ---------- */

    @Test fun itPlaysFromThePcAndSaysWhenItCant() {
        seed()
        goToPc()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(stored))))
        val t = a.tiles.single()
        val end = System.currentTimeMillis() + 15_000
        while (t.player.duration == C.TIME_UNSET && System.currentTimeMillis() < end) idle(4)
        assertEquals(StoredStub.ID, pc.asks.first().fileId)
        assertTrue("read as a video, its real length known: ${t.player.playerError}", t.player.duration in 1_000..60_000)
        assertEquals(1, Store.clips(stored.key).size)
        assertFalse("no rename, delete, split or TV", a.moreMenu(t).filled().flatMap { it.items }.any { l -> listOf("Rename", "Delete from", "Split into", "Play on TV").any(l.label::startsWith) })

        // The PC off: said in plain words, not "isn't on the phone any more".
        pc.away = true
        val b = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(stored))))
        val u = b.tiles.single()
        val until = System.currentTimeMillis() + 15_000
        while (u.player.playerError == null && System.currentTimeMillis() < until) idle(4)
        shot(b, "stored-pc-away")
        assertTrue(texts(u).contains("This video is on your PC. Open VB Desk there."))
    }

    @Test fun anotherAppCantOpenOneByItsAddress() {
        Store.setPrivate(listOf(local), true)
        goToPc(private = true)
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(stored.uri)).setClass(app, PlayerActivity::class.java)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, i)); idle(5)
        assertTrue(a.tiles.none { it.ref != null })
        assertTrue(pc.asks.isEmpty())
    }

    @Test fun savingATimelineWithOneAsksForItBack() {
        seed()
        goToPc()
        val e = Store.edit("edit0001")!!
        assertFalse(Exports.start(app, e))
        assertEquals("This uses a video that is only on your PC. Bring it back to the phone, then save.", ShadowToast.getTextOfLatestToast())
        assertNull(Exports.onlyOnPc(listOf(e.parts[1])))
    }

    /* ---------- frame-hungry work ---------- */

    @Test fun scansLeaveItAlone() {
        val videos = listOf(stored.copy(durationMs = 600_000), other.copy(durationMs = 600_000))
        assertEquals(listOf(other.key), AutoScan.pick(videos, { false }, { false }).map { it.key })
        assertEquals(listOf(other.key), SuggestTask.pick(videos, { false }, { false }).map { it.key })
        val twin = other.copy(uri = "content://media/external/video/media/8")
        assertEquals(1, Duplicates.find(listOf(other, twin, stored, stored.copy(uri = "vbstore:${StoredStub.ID2}")), { "same" }).size)
        assertTrue(runCatching { FrameSource.Retriever(app, stored.uri) }.exceptionOrNull() is StoredUnavailable)
        Store.touch(stored)
        val scan = Catalog.scan(app, stored) {}
        val end = System.currentTimeMillis() + 5_000
        while (!scan.done && System.currentTimeMillis() < end) idle(2)
        assertNotNull(scan.failed)
        assertNull(Catalog.looks(app, stored.key))
        assertTrue("the PC was never asked", pc.asks.isEmpty())
    }

    @Test fun theClipToolsMarkItButDontLookThroughIt() {
        goToPc()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(stored))))
        val t = a.tiles.single()
        val end = System.currentTimeMillis() + 15_000
        while (t.player.duration == C.TIME_UNSET && System.currentTimeMillis() < end) idle(4)
        a.onClips(t); idle(5)
        val panel = a.clipPanelForTest()
        panel.findNamed("clip:scenes")!!.performClick(); idle(5)
        assertTrue(texts(panel).contains("Bring it back to change the clip's frames"))
        assertNull(SceneFinder.current)
        Store.addClip(t.ref!!, 0, 1_000, 1, 0, null)
        assertEquals("a clip is only saved data: it's made as ever", 1, Store.clips(stored.key).size)
    }

    /* ---------- pictures ---------- */

    @Test fun aPublicVideosPictureIsKeptAndAPrivateOnesNever() {
        PrivacyShift.resetForTest()
        PrivacyShift.start(app)
        StoredRepo.start(app)
        val pic = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val dir = File(app.noBackupFilesDir, "offload/posters")
        Store.touch(local)
        assertTrue(StoredRepo.keepPoster(app, local, pic))
        goToPc()
        assertNotNull(StoredRepo.poster(app, stored))
        assertNotNull("what VB Desk is shown of it", PhoneLibrary(app).thumb(stored, -1, 64))
        assertNull(PhoneLibrary(app).thumb(stored, 1_000, 64))
        assertFalse("its name isn't in the file's", dir.list()!!.any { it.contains("lake", ignoreCase = true) })
        // Private from now on: the picture goes, and none is written again.
        Store.setPrivate(listOf(stored), true)
        idle(3); PrivacyShift.awaitIdle()
        assertTrue(dir.list()!!.isEmpty())
        assertFalse(StoredRepo.keepPoster(app, stored, pic))
        assertNull(StoredRepo.poster(app, stored))
        assertTrue(dir.list()!!.isEmpty())
        PrivacyShift.resetForTest()
    }

    @Test fun picturesNothingNeedsGoAfterADay() {
        val pic = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        Store.touch(local)
        StoredRepo.keepPoster(app, local, pic); StoredRepo.keepPoster(app, other, pic)
        val dir = File(app.noBackupFilesDir, "offload/posters")
        StoredRepo.prune(app)
        assertEquals("kept before its file goes", 2, dir.list()!!.size)
        goToPc()
        StoredRepo.prune(app, System.currentTimeMillis() + 2 * 86_400_000L)
        assertEquals(1, dir.list()!!.size)
        assertNotNull(StoredRepo.poster(app, stored))
    }

    /* ---------- private ---------- */

    @Test fun aPrivateOneShowsOnlyInTheRealPrivateArea() {
        Privacy.setPin("2468"); Privacy.setDecoyPin("1357")
        Store.setPrivate(listOf(local), true)
        goToPc(private = true)
        assertTrue(StoredRepo.list(Store.Viewer(private = false, decoy = false)).isEmpty())
        assertTrue(StoredRepo.list(Store.Viewer(private = true, decoy = true)).isEmpty())
        assertEquals(1, StoredRepo.list(Store.Viewer(private = true, decoy = false)).size)
        val main = library(open(Robolectric.buildActivity(MainActivity::class.java))); idle()
        assertEquals(listOf(other.key), main.shownForTest().map { it.key })
        assertFalse(texts(main).any { it.contains("Only on PC") })

        fun area(pin: String): Pair<List<String>, List<String>> {
            assertTrue(Privacy.open(pin))
            val p = library(open(Robolectric.buildActivity(PrivateActivity::class.java))); idle(40)
            val got = p.shownForTest().map { it.key } to texts(p)
            controllers.removeAt(controllers.lastIndex).let { runCatching { it.pause().stop().destroy() } }
            Privacy.lock(LockCause.MANUAL)
            return got
        }
        val real = area("2468")
        assertEquals(listOf(stored.key), real.first)
        assertTrue(real.second.any { it.contains("🖥 Only on PC (1)") })
        val decoy = area("1357")
        assertTrue(decoy.first.isEmpty())
        // 🎭 The decoy's screen is that of a real, empty private area, word for word.
        Store.forget(listOf(stored))
        assertEquals(area("2468").second, decoy.second)
    }

    /* ---------- VB Desk ---------- */

    private fun videos(s: DeskSnapshot.Snapshot) = JSONObject(String(s.body)).getJSONArray("videos").let { a -> (0 until a.length()).map(a::getJSONObject) }

    @Test fun aPcIsToldItsStoredAndOnlyTheStorePcWhichFile() {
        seed()
        val plain = DeskSnapshot.encode(DeskSnapshot.collect(listOf(other, local)) { false }, midKey, 1)
        assertFalse("nothing new for videos on the phone", String(plain.body).contains("stored"))
        goToPc()
        val pub = DeskSnapshot.collect(listOf(other)) { false }
        val any = DeskSnapshot.encode(pub, midKey, 1)
        val v = videos(any).single { it.getString("name") == local.name }
        assertTrue(v.getBoolean("stored"))
        assertFalse(v.has("storeId"))
        assertEquals("the same video as before", DeskMath.mid(midKey, local.key), v.getString("mid"))
        assertEquals(1, v.getJSONArray("clips").length())
        assertFalse(videos(any).single { it.getString("name") == other.name }.has("stored"))
        assertFalse("its address never leaves the phone", String(any.body).contains(StoredStub.ID))
        val store = DeskSnapshot.encode(pub, midKey, 1, storePc = true)
        assertEquals(StoredStub.ID, videos(store).single { it.has("stored") }.getString("storeId"))
        assertTrue(any.rev != store.rev && any.rev != plain.rev)
    }

    @Test fun aPrivateOneIsOnlyInTheRealScopesAnswer() {
        Store.setPrivate(listOf(local), true)
        goToPc(private = true)
        assertFalse(String(DeskSnapshot.encode(DeskSnapshot.collect(listOf(other)) { false }, midKey, 1, storePc = true).body).contains(local.name))
        fun priv(decoy: Boolean) = DeskSnapshot.encodePrivate(DeskSnapshot.collectPrivate(Store.Viewer(true, decoy), listOf(other)), midKey, 1, storePc = true)
        assertEquals(StoredStub.ID, videos(priv(false)).single().getString("storeId"))
        val decoy = priv(true)
        Store.forget(listOf(stored))
        assertArrayEquals("the decoy's answer is an empty area's", priv(false).body, decoy.body)
    }

    @Test fun vbDeskCanBePassedItsBytes() {
        goToPc()
        PhoneLibrary(app).open(stored)!!.use { s ->
            assertEquals(data.size.toLong(), s.size)
            val b = ByteArray(200)
            assertEquals(200, s.read(1_000, b, 200))
            assertArrayEquals(data.copyOfRange(1_000, 1_200), b)
        }
        pc.away = true
        assertTrue(runCatching { PhoneLibrary(app).open(stored) }.exceptionOrNull() is StoredUnavailable)
    }
}
