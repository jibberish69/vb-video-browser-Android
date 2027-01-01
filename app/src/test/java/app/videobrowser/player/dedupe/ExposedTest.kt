package app.videobrowser.player.dedupe

import android.Manifest
import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.ScreensTest
import app.videobrowser.player.data.Exposed
import app.videobrowser.player.data.Exposed.Kind
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesRig.app
import app.videobrowser.player.dedupe.CopiesRig.video
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.ui.ExposedActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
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

/** 🔍 What other apps can still see of the private area: other copies in the gallery are found, named for what they are, and taken out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class ExposedTest {
    private val secret = video(1, "Trip.mp4", 1920, 1080)
    private val stranger = video(9, "Garden.mp4", 1920, 1080)
    private val open = ArrayList<ActivityController<*>>()
    private val media get() = ScreensTest.FakeMedia

    @Before fun setUp() {
        CopiesRig.setUp()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply { packageName = app.packageName; name = ExposedActivity::class.java.name; theme = R.style.Theme_VBPlayer })
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        ScreensTest.FakeMedia.reset()
        Robolectric.setupContentProvider(ScreensTest.FakeMedia::class.java, "media")
        Vault.resetForTest(); Exposed.resetForTest()
        VideoFiles.privateDir(app).deleteRecursively()
        gallery(secret, stranger)
        CopiesRig.films[secret.key] = CopiesRig.Film(3); CopiesRig.films[stranger.key] = CopiesRig.Film(8)
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
    }

    @After fun tearDown() {
        open.forEach { runCatching { it.pause().stop().destroy() } }
        Exposed.resetForTest(); Vault.resetForTest()
        VideoFiles.privateDir(app).deleteRecursively()
        CopiesRig.tearDown()
    }

    /** Each its own bytes, unless told otherwise. */
    private fun gallery(vararg v: VideoRef) { media.refs = v.toList(); v.forEach { r -> media.dataOf.getOrPut(r.mediaId) { bytes(r.mediaId.toInt()) } } }
    private fun bytes(n: Int) = ByteArray(90_000) { (it * 31 + n * 7).toByte() }

    /** Moves [r] into the vault; [leave]: Android didn't take the gallery's away. */
    private fun hide(r: VideoRef, leave: Boolean = false): VideoRef {
        Vault.start(app, listOf(r), into = true)
        val until = System.currentTimeMillis() + 10_000
        while (Vault.busy() && System.currentTimeMillis() < until) { CopiesRig.idle(); Thread.sleep(5) }
        Vault.take(); CopiesRig.idle()
        if (!leave) media.refs = media.refs.filterNot { it.uri == r.uri }
        return Vault.entries(app).single { it.from == r.uri }.ref
    }

    private fun finds() = Exposed.look(app)!!.finds.map { it.kind to it.copy.name }

    @Test fun aVaultVideoWithNoOtherCopyIsFoundNowhere() {
        hide(secret)
        val r = Exposed.look(app)!!
        assertEquals(emptyList<Any>(), r.finds); assertEquals(1, r.checked); assertTrue(r.done && !r.failed)
    }

    @Test fun theSameFileUnderAnotherNameAndFolderIsFoundByItsBytes() {
        val again = video(2, "VID-0001.mp4", 1920, 1080, size = secret.size, folder = "Download")
        val sameSize = video(3, "Other.mp4", 640, 640, ms = 9_000, size = secret.size)
        media.dataOf[2] = bytes(1)
        gallery(secret, again, sameSize, stranger)
        hide(secret)
        assertEquals("not the one that is only as large", listOf(Kind.SAME to "VID-0001.mp4"), finds())
    }

    @Test fun aSmallerOneAMessagingAppSavedIsFoundByItsPictures() {
        val sent = video(2, "VID-20261226-WA0007.mp4", 848, 478, ms = 60_120, folder = "WhatsApp Video")
        CopiesRig.films[sent.key] = CopiesRig.Film(3)
        gallery(secret, sent, stranger)
        val kept = hide(secret)
        assertEquals("the stranger, as long and the same shape, isn't", listOf(Kind.LOOKS to sent.name), finds())
        // ✕ Not the same: the owner's word stays.
        CopyPairs.put(app, CopyPairs.Entry(sent.key, kept.key, CopyPairs.State.APART))
        assertEquals(emptyList<Any>(), finds())
    }

    @Test fun aRenamedVaultVideosOriginalStillInTheGalleryIsFound() {
        hide(secret, leave = true)
        assertEquals(listOf(Kind.ORIGINAL to "Trip.mp4"), finds())
        val e = Vault.entries(app).single()
        Store.relocate(e.ref, Vault.rename(app, e, "Holiday.mp4"), private = true); CopiesRig.idle()
        assertFalse("known by the old name only", Store.isPrivate(secret.key))
        val f = Exposed.look(app)!!.finds.single()
        assertEquals(Kind.ORIGINAL, f.kind); assertEquals("Holiday.mp4", f.private.name); assertEquals(secret.uri, f.copy.uri)
    }

    @Test fun whatWasMadeFromItIsToldByItsName() {
        for (n in listOf("Trip (1).mp4", "trip clip 2.mp4", "Trip~2.mp4", "Trip_trimmed.mp4")) assertTrue(n, Exposed.namedAfter(n, "Trip.mp4"))
        for (n in listOf("Trip.mp4", "Trips.mp4", "Trip2.mp4", "My Trip.mp4")) assertFalse(n, Exposed.namedAfter(n, "Trip.mp4"))
        assertFalse("too short to say", Exposed.namedAfter("a 1.mp4", "a.mp4"))
        gallery(secret, video(2, "Trip clip 1.mp4", 1920, 1080, ms = 8_000, folder = "VB Player"), stranger)
        hide(secret)
        assertEquals(listOf(Kind.NAMED to "Trip clip 1.mp4"), finds())
    }

    @Test fun noAnswerFromAndroidIsNeverCalledClean() {
        hide(secret)
        media.failQueries = true
        assertTrue(Exposed.look(app)!!.failed)
        media.failQueries = false
        shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        val a = screen()
        assertTrue(a.says(), a.says().contains("can't look in the gallery") && !a.says().contains("✓"))
    }

    @Test fun aLookThatRunsOutOfTimeSaysHowMuchIsLeft() {
        hide(secret)
        var t = 0L
        Exposed.clock = { t += 1_000; t }
        val r = Exposed.look(app, workMs = 500)!!
        assertEquals(1, r.left)
    }

    /* ---------- the screen ---------- */

    private fun settle(a: ExposedActivity) {
        var quiet = 0
        for (i in 0 until 2_000) {
            CopiesRig.idle(); shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)); Thread.sleep(3)
            quiet = if (a.lookingForTest() || Vault.busy()) 0 else quiet + 1
            if (quiet == 30) return
        }
        throw AssertionError("still looking")
    }
    private fun screen(pin: String = "1234"): ExposedActivity {
        assertTrue(Privacy.open(pin))
        val c = Robolectric.buildActivity(ExposedActivity::class.java).also { open += it }
        return c.setup().get().also { settle(it) }
    }
    private fun texts(v: View): String = listOfNotNull((v as? TextView)?.text?.toString()).plus((v as? ViewGroup)?.let { g -> (0 until g.childCount).map { texts(g.getChildAt(it)) } } ?: emptyList()).joinToString("\n")
    private fun ExposedActivity.says() = texts(window.decorView)
    private fun ExposedActivity.named(n: String): View? = window.decorView.findNamed(n)
    private fun yes(a: ExposedActivity) { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick(); settle(a) }

    @Test fun theSameFileLeavesTheGalleryWithoutASecondCopyInTheVaultAndItsClipsCome() {
        val again = video(2, "VID-0001.mp4", 1920, 1080, size = secret.size, folder = "Download")
        media.dataOf[2] = bytes(1)
        gallery(secret, again, stranger)
        val kept = hide(secret)
        Store.addClip(again, 1_000, 5_000, 0, 0, null)
        val a = screen()
        assertTrue(a.says(), a.says().contains("1 copy other apps can see") && a.says().contains("in “Download”"))
        a.named("exposed:out0")!!.performClick(); CopiesRig.idle()
        assertTrue("asked first", media.deleted.isEmpty())
        yes(a)
        assertEquals(listOf(again.uri), media.deleted.map { it.toString() })
        assertEquals("one copy, the one it was", kept.uri, Vault.entries(app).single().ref.uri)
        assertEquals(listOf(1_000L), Store.clips(kept.key).map { it.start })
        assertTrue(a.says(), a.says().contains("✓ No copy found"))
        assertNotNull("the stranger is untouched", media.refs.singleOrNull { it.uri == stranger.uri })
    }

    @Test fun oneThatOnlyLooksTheSameGoesIntoTheVaultAndIsNeverJustDeleted() {
        val sent = video(2, "VID-20261226-WA0007.mp4", 848, 478, folder = "WhatsApp Video")
        CopiesRig.films[sent.key] = CopiesRig.Film(3)
        gallery(secret, sent, stranger)
        hide(secret)
        val a = screen()
        assertTrue(a.says(), a.says().contains("Looks like the same video"))
        assertNull("not one of those to take out at once", a.named("exposed:all"))
        a.named("exposed:out0")!!.performClick(); CopiesRig.idle(); yes(a)
        val e = Vault.entries(app).single { it.from == sent.uri }
        assertTrue("its own file is in the vault", bytes(2).contentEquals(e.file.readBytes()))
        assertEquals(listOf(sent.uri), media.deleted.map { it.toString() })
        assertTrue(Store.isPrivate(sent.key))
    }

    @Test fun aFileThatChangedSinceItWasFoundIsMovedInNotDeleted() {
        val again = video(2, "VID-0001.mp4", 1920, 1080, size = secret.size, folder = "Download")
        media.dataOf[2] = bytes(1)
        gallery(secret, again)
        hide(secret)
        val a = screen()
        media.dataOf[2] = bytes(77)
        a.named("exposed:out0")!!.performClick(); CopiesRig.idle(); yes(a)
        assertTrue("what it holds now is kept", bytes(77).contentEquals(Vault.entries(app).single { it.from == again.uri }.file.readBytes()))
    }

    @Test fun theDecoyPinShowsWhatAnEmptyPrivateAreaDoes() {
        val empty = screen().says()
        open.forEach { it.pause().stop().destroy() }; open.clear()
        Privacy.lock(LockCause.MANUAL)
        hide(secret, leave = true)
        val a = screen("9999")
        assertTrue(Privacy.decoy)
        assertEquals(empty, a.says())
        assertFalse(a.says().contains("Trip"))
    }
}
