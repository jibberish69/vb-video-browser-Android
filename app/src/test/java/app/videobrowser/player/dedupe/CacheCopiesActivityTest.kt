package app.videobrowser.player.dedupe

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.ScreensTest
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesRig.app
import app.videobrowser.player.dedupe.CopiesRig.video
import app.videobrowser.player.dedupe.CopyPairs.State
import app.videobrowser.player.ui.CacheCopiesActivity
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
import org.robolectric.shadows.ShadowToast
import java.io.File

/** 🛩 The screen (docs/ROADMAP-5.md §7.1, §7.4): nothing moves or goes without the owner's tap, and nothing private shows outside. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CacheCopiesActivityTest {
    private val big = video(1, "Trip.mp4", 3840, 2160)
    private val small = video(2, "Trip small.mp4", 1280, 720)
    private val open = ArrayList<ActivityController<*>>()

    @Before fun setUp() {
        CopiesRig.setUp()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
            packageName = app.packageName
            name = CacheCopiesActivity::class.java.name
            theme = R.style.Theme_VBPlayer
        })
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        ScreensTest.FakeMedia.reset()
        ScreensTest.FakeMedia.refs = listOf(big, small)
        TrashMedia.trashed.clear(); TrashMedia.savedThen = null; TrashMedia.atTrash = { "" }
        Robolectric.setupContentProvider(TrashMedia::class.java, "media")
        CacheCopiesActivity.readable = { _, _ -> true }
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
        Store.addClip(small, 1_000, 5_000, 1, 0, null)
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, 750))
    }

    @After fun tearDown() {
        open.forEach { runCatching { it.pause().stop().destroy() } }
        CacheCopiesActivity.readable = CacheCopiesActivity::canRead
        CopiesRig.tearDown()
    }

    private fun settle(a: CacheCopiesActivity) {
        repeat(40) { CopiesRig.idle(); shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200)); Thread.sleep(5) }
        assertFalse(a.workingForTest())
    }

    private fun screen(private: Boolean = false): CacheCopiesActivity {
        val c = Robolectric.buildActivity(CacheCopiesActivity::class.java, CacheCopiesActivity.intent(app, private)).also { open += it }
        val a = c.setup().get()
        if (!a.isFinishing) settle(a)
        return a
    }

    private fun CacheCopiesActivity.named(n: String): View? = window.decorView.findNamed(n)
    private fun CacheCopiesActivity.tap(n: String) { named(n)!!.performClick(); settle(this) }
    private fun texts(v: View): List<String> = listOfNotNull((v as? TextView)?.text?.toString(), v.contentDescription?.toString()) +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())
    private fun CacheCopiesActivity.says() = texts(window.decorView)
    private fun yes(a: CacheCopiesActivity) { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick(); settle(a) }

    @Test fun showsAPublicPairAndMovesOnlyWhenTapped() {
        val a = screen()
        assertEquals("Trip small.mp4", (a.named("copies:copy0") as TextView).text)
        assertEquals("Trip.mp4", (a.named("copies:original0") as TextView).text)
        assertTrue(a.says().any { it.startsWith("2160p · ") })
        assertEquals("only shown so far", 1, Store.clips(small.key).size)
        a.tap("copies:move0")
        assertEquals(listOf(1_750L to 5_750L), Store.clips(big.key).map { it.start to it.end })
        assertTrue(Store.clips(small.key).isEmpty())
        assertTrue(ScreensTest.FakeMedia.deleted.isEmpty())
        assertNull("done with", a.named("copies:card0"))
        a.tap("copies:undo0")
        assertEquals(listOf(1_000L), Store.clips(small.key).map { it.start }); assertTrue(Store.clips(big.key).isEmpty())
        assertNotNull("offered again", a.named("copies:card0"))
    }

    @Test fun moveAndDeleteAsksFirstThenDeletesOnlyOnceTheClipsAreWritten() {
        TrashMedia.atTrash = { File(app.filesDir, "videos.json").readText() }
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick()
        assertEquals("asked, nothing done", 1, Store.clips(small.key).size)
        assertTrue(TrashMedia.trashed.isEmpty())
        yes(a)
        assertEquals(listOf(small.mediaId), TrashMedia.trashed.map { it.mediaId })
        assertTrue("written before the file went", TrashMedia.savedThen!!.contains("\"merges\""))
        assertEquals(1, Store.clips(big.key).size)
        assertTrue(Store.inBin(small.key))
        assertNull(a.named("copies:card0"))
        // Undo, a day long: the file comes back too, and its clips with it.
        a.tap("copies:undo0")
        assertTrue(TrashMedia.trashed.isEmpty())
        assertEquals(listOf(1_000L), Store.clips(small.key).map { it.start }); assertTrue(Store.clips(big.key).isEmpty())
        assertFalse(Store.inBin(small.key))
    }

    @Test fun whenTheClipsCantBeWrittenTheCopyIsNotDeleted() {
        val f = File(app.filesDir, "videos.json")
        val a = screen()
        f.delete(); f.mkdirs(); File(f, "in the way").writeText("x")
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertTrue(TrashMedia.trashed.isEmpty()); assertTrue(ScreensTest.FakeMedia.deleted.isEmpty()); assertFalse(Store.inBin(small.key))
        assertEquals(1, Store.clips(big.key).size)
        f.deleteRecursively()
    }

    @Test fun nothingMovesWhenTheOriginalCantBeRead() {
        CacheCopiesActivity.readable = { _, v -> v.key != big.key }
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertEquals(1, Store.clips(small.key).size)
        assertTrue(ShadowToast.getTextOfLatestToast().startsWith("Nothing was moved"))
        assertNotNull(a.named("copies:card0"))
    }

    @Test fun aCopyStillNeededIsNotDeleted() {
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, -2_000))
        Store.addClip(small, 0, 2_100, 1, 0, null)
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertEquals("the one with no place in the original stays with the copy", 1, Store.clips(small.key).size)
        assertFalse(Store.inBin(small.key)); assertTrue(TrashMedia.trashed.isEmpty())
        assertTrue(ShadowToast.getTextOfLatestToast().startsWith("The copy wasn't deleted"))
    }

    @Test fun notTheSameTakesItAwayForGood() {
        val a = screen()
        a.tap("copies:apart0")
        assertNull(a.named("copies:card0"))
        assertEquals(State.APART, CopyPairs.find(app, small.key, big.key)!!.state)
        assertEquals(1, Store.clips(small.key).size)
        assertNull(screen().named("copies:card0"))
    }

    @Test fun hiddenWhileItShowsItGoesAtOnceAndATapDoesNothing() {
        val a = screen()
        val button = a.named("copies:move0")!!
        Store.setPrivate(listOf(big), true)
        button.performClick(); settle(a)
        assertEquals(1, Store.clips(small.key).size); assertTrue(Store.clips(big.key).isEmpty())
        assertFalse(a.says().any { "Trip" in it })
    }

    @Test fun aPublicCopyOfAPrivateVideoIsSaidInTheRealPrivateAreaOnly() {
        CopiesStep.start(app)
        Store.setPrivate(listOf(big), true); CopiesRig.idle()
        CopyPairs.becamePrivate(app, setOf(big.key))
        val outside = screen().says()
        assertFalse(outside.any { "Trip" in it })

        assertTrue(Privacy.open("9999"))
        val decoy = screen(private = true)
        assertNotNull(decoy.named("copies:none"))
        assertEquals("the same words as an empty one outside", outside, decoy.says())
        open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
        Privacy.lock()

        assertTrue(Privacy.open("1234"))
        val a = screen(private = true)
        assertEquals("A public copy of this private video is still in your gallery", (a.named("copies:leak0") as TextView).text)
        assertNotNull(a.named("copies:hide0")); assertNotNull(a.named("copies:delete0"))
        assertNull("clips never cross the line", a.named("copies:move0")); assertNull(a.named("copies:moveDelete0"))
    }

    @Test fun aPrivatePairAndItsUndoShowInTheRealPrivateAreaOnly() {
        Store.setPrivate(listOf(big, small), true)
        CopyPairs.becamePrivate(app, setOf(big.key, small.key))
        assertTrue(Privacy.open("1234"))
        val a = screen(private = true)
        a.tap("copies:move0")
        assertEquals(1, Store.clips(big.key).size)
        assertNotNull(a.named("copies:undo0"))
        Privacy.lock()
        assertFalse(screen().says().any { "Trip" in it })
        assertTrue(Privacy.open("9999"))
        assertFalse(screen(private = true).says().any { "Trip" in it })
        Privacy.lock()
        assertTrue("locked: it doesn't open", screen(private = true).isFinishing)
    }

    /** [ScreensTest.FakeMedia] with a Recently deleted that works. */
    class TrashMedia : ContentProvider() {
        companion object {
            val trashed = java.util.concurrent.CopyOnWriteArrayList<VideoRef>()
            /** Asked as a file goes in: what is saved at that moment. */
            var atTrash: () -> String = { "" }
            var savedThen: String? = null
        }

        private val media = ScreensTest.FakeMedia()
        override fun onCreate() = true
        override fun attachInfo(context: Context, info: ProviderInfo?) { super.attachInfo(context, info); media.attachInfo(context, info) }
        override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancel: CancellationSignal?): Cursor = synchronized(trashed) {
            if (queryArgs?.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) != MediaStore.MATCH_ONLY) return media.query(uri, projection, null, null, null)
            val all = ScreensTest.FakeMedia.refs
            ScreensTest.FakeMedia.refs = trashed.toList()
            try { media.query(uri, projection, null, null, null) } finally { ScreensTest.FakeMedia.refs = all }
        }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor = synchronized(trashed) { media.query(uri, p, s, a, o) }
        override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?) = media.openTypedAssetFile(uri, mimeTypeFilter, opts)
        override fun getType(uri: Uri) = "video/mp4"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = media.insert(uri, values)
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = media.delete(uri, s, a)
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = synchronized(trashed) {
            val id = uri.lastPathSegment!!.toLong()
            when (values?.getAsInteger(MediaStore.MediaColumns.IS_TRASHED)) {
                1 -> ScreensTest.FakeMedia.refs.first { it.mediaId == id }.let { savedThen = atTrash(); ScreensTest.FakeMedia.refs -= it; trashed += it; 1 }
                0 -> trashed.first { it.mediaId == id }.let { trashed -= it; ScreensTest.FakeMedia.refs += it; 1 }
                else -> media.update(uri, values, s, a)
            }
        }
    }
}
