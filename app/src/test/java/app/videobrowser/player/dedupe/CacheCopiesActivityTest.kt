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
import org.junit.Assert.assertNotSame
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
    private val small = video(2, "Trip small.mp4", 1280, 720, ms = 59_000)
    private val open = ArrayList<ActivityController<*>>()

    @Before fun setUp() {
        CopiesRig.setUp()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
            packageName = app.packageName
            name = CacheCopiesActivity::class.java.name
            theme = R.style.Theme_VBPlayer
        })
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ScreensTest.FakeMedia.reset()
        ScreensTest.FakeMedia.refs = listOf(big, small)
        TrashMedia.trashed.clear(); TrashMedia.savedThen = null; TrashMedia.atTrash = { "" }
        Robolectric.setupContentProvider(TrashMedia::class.java, "media")
        TrashMedia.pending.clear(); TrashMedia.cut.clear(); TrashMedia.touched.clear(); TrashMedia.asks = false; TrashMedia.deletes.clear()
        CacheCopiesActivity.resetForTest(); ScreensTest.FakeMedia.trashConfirmation = null
        CopiesRig.films[big.key] = CopiesRig.Film(3); CopiesRig.films[small.key] = CopiesRig.Film(3, late = 750)
        CopiesTask.facts = { _, v -> CopiesTask.Facts(v.durationMs, v.width, v.height) }
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
        Store.addClip(small, 1_000, 5_000, 1, 0, null)
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, 750, whole = true))
    }

    @After fun tearDown() {
        open.forEach { runCatching { it.pause().stop().destroy() } }
        CopiesRig.tearDown()
    }

    private fun settle(a: CacheCopiesActivity) {
        // Until it has been quiet for a while: a check goes on in several steps.
        var quiet = 0
        for (i in 0 until 6_000) {
            CopiesRig.idle(); shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200)); Thread.sleep(5)
            quiet = if (a.workingForTest()) 0 else quiet + 1
            if (quiet == 40) break
        }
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

    /* ---------- the last look before a delete ---------- */

    /** What happens as the pictures are read before the delete: the clips have moved, the copy hasn't gone. */
    private fun duringTheCheck(f: () -> Unit) { var done = false; CopiesRig.onRead = { if (!done) { done = true; f() } } }
    private fun offer() = CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, 750, whole = true))
    private fun notDeleted(why: String, a: CacheCopiesActivity) {
        assertTrue(why, TrashMedia.trashed.none { it.key == small.key }); assertTrue(why, ScreensTest.FakeMedia.deleted.isEmpty()); assertFalse(why, Store.inBin(small.key))
        assertTrue("$why: " + ShadowToast.getTextOfLatestToast(), "wasn't deleted" in ShadowToast.getTextOfLatestToast())
        open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
    }

    @Test fun theOriginalIsLookedAtAgainRightBeforeTheDelete() {
        val cases = linkedMapOf<String, () -> Unit>(
            "trashed, though it still opens" to { TrashMedia.trashed += big; ScreensTest.FakeMedia.refs -= big },
            "gone" to { ScreensTest.FakeMedia.refs -= big },
            "being written" to { TrashMedia.pending += big.mediaId },
            "cut short" to { TrashMedia.cut += big.mediaId },
            "another size" to { ScreensTest.FakeMedia.refs = listOf(big.copy(size = big.size - 1), small) },
            "another file of the same size" to { TrashMedia.touched += big.mediaId },
            "the copy another file" to { TrashMedia.touched += small.mediaId },
        )
        for ((why, change) in cases) {
            TrashMedia.trashed.clear(); TrashMedia.pending.clear(); TrashMedia.cut.clear(); TrashMedia.touched.clear(); ScreensTest.FakeMedia.refs = listOf(big, small)
            Store.addClip(small, 9_000, 10_000, 1, 0, null)
            val a = screen()
            duringTheCheck(change)
            a.named("copies:moveDelete0")!!.performClick(); yes(a)
            notDeleted(why, a)
            assertTrue("$why: the clips are with the original", Store.clips(big.key).isNotEmpty())
        }
    }

    @Test fun anOriginalThatDoesntReadToItsEndKeepsItsCopy() {
        for ((why, f) in listOf("from 82 %" to CopiesRig.Film(3, readTo = 49_000), "the last second" to CopiesRig.Film(3, readTo = 59_000), "stands still" to CopiesRig.Film(3, frozenAt = 49_000), "another film" to CopiesRig.Film(8))) {
            CopiesRig.films[big.key] = f
            offer()
            val a = screen()
            a.named("copies:moveDelete0")!!.performClick(); yes(a)
            notDeleted(why, a)
        }
        CopiesRig.films[big.key] = CopiesRig.Film(3); KeepCheck.tail = { _, _ -> false }; offer()
        val a = screen(); a.named("copies:moveDelete0")!!.performClick(); yes(a); notDeleted("its last data isn't there", a)
        // Known already: not offered at all.
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, 750))
        val b = screen()
        assertNull(b.named("copies:moveDelete0")); assertNotNull(b.named("copies:move0")); assertNotNull(b.named("copies:why0"))
    }

    @Test fun aCopyThatWasntDeletedKeepsWhatIsSavedOnItLater() {
        CopiesRig.films[big.key] = CopiesRig.Film(8)
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertFalse(Store.inBin(small.key))
        val n = Store.clips(big.key).size
        // Maybe another video after all: deleting it elsewhere, days or minutes later, moves nothing by itself.
        Store.addClip(small, 20_000, 21_000, 1, 0, null)
        Store.toBin(listOf(small))
        assertEquals(n, Store.clips(big.key).size)
    }

    @Test fun whatIsSavedOnTheCopyMeanwhileGoesToTheOriginalToo() {
        val a = screen()
        duringTheCheck { Store.addClip(small, 20_000, 21_000, 1, 0, null) }
        // And once more, as the file itself goes.
        TrashMedia.atTrash = { Store.addClip(small, 30_000, 31_000, 1, 0, null); "" }
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertEquals(listOf(small.mediaId), TrashMedia.trashed.map { it.mediaId })
        assertEquals(listOf(1_750L, 20_750L, 30_750L), Store.clips(big.key).map { it.start }.sorted())
    }

    @Test fun theLastLookIsRightBeforeTheFileGoes() {
        // All was well in the long look; this is the moment after it.
        for ((why, change) in listOf<Pair<String, () -> Unit>>("gone" to { ScreensTest.FakeMedia.refs -= big }, "another file" to { TrashMedia.touched += big.mediaId })) {
            TrashMedia.touched.clear(); ScreensTest.FakeMedia.refs = listOf(big, small); offer()
            val a = screen()
            var looks = 0
            // (The clips are written once before the look, and nothing is after it: the look's end is seen by the tail being read.)
            KeepCheck.tail = { _, _ -> looks++; true }
            Store.addClip(small, 9_000, 10_000, 1, 0, null)
            val real = CopyContents.open
            CopyContents.open = { c, v -> real(c, v).also { if (v.key == big.key) change() } }
            a.named("copies:moveDelete0")!!.performClick(); yes(a)
            CopyContents.open = real
            assertEquals(1, looks)
            notDeleted(why, a)
        }
    }

    @Test fun aSoundOnlyTheCopyHasIsNeverDeleted() {
        CopiesRig.contents[small.key] = SoundMatchTest.Made(listOf(SoundMatchTest.Sound(2, ms = 59_000) to 2))
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertTrue(TrashMedia.trashed.isEmpty())
        assertNull("nor offered again", a.named("copies:moveDelete0")); assertTrue("sound" in (a.named("copies:why0") as TextView).text)
        assertNotNull(a.named("copies:move0"))
    }

    /** Android's own question, asked and not answered yet. */
    private fun asked(): Pair<CacheCopiesActivity, Int> {
        TrashMedia.asks = true
        ScreensTest.FakeMedia.trashConfirmation = android.app.PendingIntent.getActivity(app, 0, android.content.Intent(app, CacheCopiesActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertTrue(TrashMedia.trashed.isEmpty())
        return a to shadowOf(a).lastIntentSenderRequest.requestCode
    }

    @Test fun androidsQuestionDeclinedLeavesTheCopyItsOwn() {
        val (a, code) = asked()
        val n = Store.clips(big.key).size
        a.activityResultRegistry.dispatchResult(code, android.app.Activity.RESULT_CANCELED, null); settle(a)
        assertFalse(Store.inBin(small.key))
        Store.addClip(small, 20_000, 21_000, 1, 0, null)
        Store.toBin(listOf(small))
        assertEquals("nothing goes to the original by itself any more", n, Store.clips(big.key).size)
        Store.fromBin(listOf(small)); assertEquals(1, Store.clips(small.key).size)
    }

    @Test fun theOriginalChangedWhileAndroidAskedIsSaidEvenOnAScreenMadeAnew() {
        for (anew in listOf(false, true)) {
            TrashMedia.touched.clear(); ScreensTest.FakeMedia.refs = listOf(big, small); TrashMedia.trashed.clear(); offer()
            val (first, code) = asked()
            Store.addClip(small, 30_000, 31_000, 1, 0, null)
            @Suppress("UNCHECKED_CAST") val c = open.last() as ActivityController<CacheCopiesActivity>
            if (anew) { c.recreate(); settle(c.get()) }
            val a = if (anew) c.get() else first
            TrashMedia.touched += big.mediaId
            ScreensTest.FakeMedia.refs -= small; TrashMedia.trashed += small
            assertTrue(a.activityResultRegistry.dispatchResult(code, android.app.Activity.RESULT_OK, null)); settle(a)
            assertTrue(Store.inBin(small.key)); assertTrue("what was saved meanwhile went along", Store.clips(big.key).any { it.start == 30_750L })
            fun shown() = ShadowDialog.getLatestDialog().let { it.isShowing && it.findViewById<TextView>(android.R.id.message)?.text?.contains("its file has changed") == true }
            assertTrue(shown())
            // Turned while it is showing: still there, until it is answered.
            c.recreate(); settle(c.get()); assertTrue(shown())
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick(); settle(c.get())
            c.recreate(); settle(c.get()); assertFalse(shown())
            c.pause().stop().destroy(); open.removeAt(open.lastIndex)
            Store.fromBin(listOf(small)); Store.merges(Store.Viewer(false, false)).forEach { Store.undoMerge(it.id) }
        }
    }

    /* ---------- never for good ---------- */

    /** Nothing on [a] deletes [copy], and it says that the owner can. */
    private fun onlyMoves(what: String, a: CacheCopiesActivity) {
        assertNotNull(what, a.named("copies:card0"))
        assertNull(what, a.named("copies:moveDelete0")); assertNull(what, a.named("copies:delete0"))
        val why = (a.named("copies:why0") as TextView).text
        assertTrue("$what: $why", "gone for good" in why && "you can delete the copy yourself" in why)
        assertFalse(what, a.cardsForTest()!!.single().canDelete)
        if (a.named("copies:move0") != null) {
            a.tap("copies:move0"); assertEquals(what, 1, Store.clips(big.key).size)
            a.tap("copies:undo0"); assertEquals(what, 1, Store.clips(small.key).size)
        }
        nothingGone(what)
        open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
    }
    private fun nothingGone(what: String) { assertTrue(what, TrashMedia.trashed.isEmpty()); assertTrue(what, TrashMedia.deletes.isEmpty()); assertTrue(what, ScreensTest.FakeMedia.deleted.isEmpty()) }

    /** Android 9, 11, 14 and 15, and each side: what can be taken back can be deleted, anything else only moved from. */
    @Test @Config(sdk = [28, 30, 34, 35]) fun deletingIsOnlyOfferedWhereTheCopyCanBeTakenBack() {
        val trash = android.os.Build.VERSION.SDK_INT >= 30
        // Two public ones.
        if (trash) {
            val a = screen()
            a.named("copies:moveDelete0")!!.performClick()
            val said = ShadowDialog.getLatestDialog().findViewById<TextView>(android.R.id.message).text.toString()
            for (s in listOf("Recently deleted for 30 days", "very quiet sound", "very small or faint text", "bring it back")) assertTrue(said, s in said)
            assertFalse(said, "can't be undone" in said)
            (ShadowDialog.getLatestDialog() as AlertDialog).dismiss()
            open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
        } else onlyMoves("public", screen())
        // A public copy of a private one.
        Store.setPrivate(listOf(big), true); offer()
        assertTrue(Privacy.open("1234"))
        if (trash) {
            val a = screen(private = true)
            a.named("copies:delete0")!!.performClick()
            val said = ShadowDialog.getLatestDialog().findViewById<TextView>(android.R.id.message).text.toString()
            assertTrue(said, "Recently deleted for 30 days" in said && "very quiet sound" in said)
            (ShadowDialog.getLatestDialog() as AlertDialog).dismiss()
            open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
        } else onlyMoves("a leak", screen(private = true))
        // Two private ones, still in the gallery.
        Store.setPrivate(listOf(big, small), true); offer()
        Privacy.lock(); assertTrue(Privacy.open("1234"))
        onlyMoves("private", screen(private = true))
        // And under the decoy PIN nothing at all.
        Privacy.lock(); assertTrue(Privacy.open("9999"))
        assertNotNull(screen(private = true).named("copies:none"))
        nothingGone("all of it")
    }

    @Test fun onEachAndroidOnlyAPublicGalleryVideoComesBack() {
        val file = small.copy(uri = "file:///data/x.mp4", mediaId = -1); val document = small.copy(uri = "content://com.android.externalstorage.documents/document/1", mediaId = -1)
        Store.setPrivate(listOf(big), true)
        val real = android.os.Build.VERSION.SDK_INT
        try {
            for (sdk in 26..36) {
                org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", sdk)
                assertEquals("$sdk", sdk >= 30, CopyList.comesBack(small))
                for (v in listOf(big, file, document)) assertFalse("$sdk ${v.uri}", CopyList.comesBack(v))
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", real)
        }
    }

    @Test fun aCopyInsideThePrivateAreaIsOnlyMovedFrom() {
        // Files of their own, as the vault keeps them.
        val o = File(app.filesDir, "o.mp4"); val c = File(app.filesDir, "c.mp4")
        fun make(f: File, v: VideoRef) = f.also { java.io.RandomAccessFile(it, "rw").use { r -> r.setLength(v.size) } }.let { v.copy(uri = "file://" + it.path, mediaId = -1) }
        val big = make(o, big); val small = make(c, small)
        Store.setPrivate(listOf(big, small), true); Store.touch(big); Store.touch(small)
        Store.relocate(this.small, small, true); offer()
        assertTrue(Privacy.open("1234"))
        onlyMoves("in the vault", screen(private = true))
        assertTrue(o.isFile); assertTrue(c.isFile)
        o.delete(); c.delete()
    }

    @Test fun hiddenDuringTheCheckItIsNotDeletedAfterAll() {
        val a = screen()
        duringTheCheck { Store.setPrivate(listOf(big, small), true) }
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        nothingGone("hidden"); assertFalse(Store.inBin(small.key))
    }

    /* ---------- something drawn on the copy ---------- */

    @Test fun aCopyWithTextOrAnotherLookIsNeverDeleted() {
        val edits = linkedMapOf(
            "captions for two seconds" to CopiesRig.Film(3, late = 750, drawn = { t, x, y -> if (t in 30_800..32_800 && y in .8..0.82 && x in .3..0.7 && (x * 400).toInt() % 3 > 0) 0xFFFFFF else null }),
            "a title" to CopiesRig.Film(3, late = 750, drawn = { t, x, y -> if (t < 4_000 && y in .45..0.5 && x in .2..0.8 && (x * 100).toInt() % 3 > 0) 0xFFFFFF else null }),
            "a covered part" to CopiesRig.Film(3, late = 750, drawn = { _, x, y -> if (x in .6..0.64 && y in .6..0.66) 0x808080 else null }),
            "a small sticker" to CopiesRig.Film(3, late = 750, drawn = { _, x, y -> if (x in .1..0.106 && y in .3..0.31) 0xFF0000 else null }),
            "black and white" to CopiesRig.Film(3, late = 750, grey = true),
        )
        for ((what, f) in edits) {
            CopiesRig.films[small.key] = f; offer()
            val a = screen()
            a.named("copies:moveDelete0")!!.performClick(); yes(a)
            notDeleted(what, a)
            val b = screen()
            assertNull("$what: not offered again", b.named("copies:moveDelete0")); assertTrue(what, "text or something else" in (b.named("copies:why0") as TextView).text)
            open.last().pause().stop().destroy(); open.removeAt(open.lastIndex)
        }
    }

    @Test fun aCopyTooLongToBeLookedAtCloselyIsOnlyMovedFrom() {
        val long = big.copy(durationMs = 11 * 60_000L); val cut = small.copy(durationMs = 11 * 60_000L - 1_000)
        ScreensTest.FakeMedia.refs = listOf(long, cut)
        CopyPairs.put(app, CopyPairs.Entry(cut.key, long.key, State.SAME, 750, whole = true))
        Store.addClip(cut, 1_000, 5_000, 1, 0, null)
        val a = screen()
        assertNull(a.named("copies:moveDelete0")); assertNotNull(a.named("copies:move0"))
        assertTrue("more than 10 minutes" in (a.named("copies:why0") as TextView).text)
    }

    @Test fun nothingOnThePublicScreenNamesAHiddenVideo() {
        val secret = video(3, "Secret mid.mp4", 1920, 1080)
        ScreensTest.FakeMedia.refs = listOf(big, small, secret)
        Store.addClip(secret, 1_750, 5_750, 1, 0, null)
        val id = Store.mergeInto(small, big, 750)!!.undoId!!; assertNotNull(Store.mergeInto(secret, big, 0))
        val a = screen()
        assertTrue(a.says().any { "Secret" in it })
        val undoShown = a.named("copies:wait1") as TextView
        // Hidden while the screen shows.
        Store.setPrivate(listOf(secret), true); settle(a)
        fun quiet(what: String, l: List<String>) = assertFalse(what, l.any { "secret" in it.lowercase() || "private" in it.lowercase() || "hidden" in it.lowercase() })
        quiet("the screen", a.says())
        assertNotNull(a.named("copies:wait0")); assertNull(a.named("copies:undo0")); assertNotSame(undoShown, a.named("copies:wait0"))
        a.undoneForTest(id)
        quiet("what it says", listOf(ShadowToast.getTextOfLatestToast()))
        // The same words when nothing is hidden and the later move just can't be undone.
        val words = (a.named("copies:wait0") as TextView).text.toString()
        Store.setPrivate(listOf(secret), false); ScreensTest.FakeMedia.refs = listOf(big, small); settle(a)
        assertEquals(words, (screen().named("copies:wait0") as TextView).text.toString())
        // And nothing of it under the decoy PIN.
        Store.setPrivate(listOf(secret, big, small), true)
        assertTrue(Privacy.open("9999"))
        assertNotNull(screen(private = true).named("copies:none"))
    }

    @Test fun leavingWhileItWorksDeletesNothingAndDoesntCrash() {
        for (at in listOf(0, 1)) {
            Store.addClip(small, 9_000, 10_000, 1, 0, null)
            val a = screen()
            val c = open.last()
            val reached = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
            duringTheCheck { reached.countDown(); go.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            a.named("copies:moveDelete0")!!.performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            for (i in 0 until 500) { if (reached.count == 0L) break; CopiesRig.idle(); Thread.sleep(5) }
            assertEquals(0L, reached.count)
            c.pause().stop(); if (at == 1) c.destroy()
            go.countDown()
            repeat(20) { CopiesRig.idle(); Thread.sleep(10) }
            assertTrue(TrashMedia.trashed.isEmpty()); assertFalse(Store.inBin(small.key))
            assertTrue(Store.clips(small.key).isEmpty()); assertEquals(2, Store.clips(big.key).size)
            if (at == 0) c.destroy()
            open.removeAt(open.lastIndex)
        }
    }

    @Test fun anOlderMoveSaysWhichComesFirst() {
        val other = video(3, "Trip mid.mp4", 1920, 1080)
        ScreensTest.FakeMedia.refs = listOf(big, small, other)
        Store.addClip(other, 1_750, 5_750, 1, 0, null)
        assertNotNull(Store.mergeInto(small, big, 750)); assertNotNull(Store.mergeInto(other, big, 0))
        val a = screen()
        assertNotNull(a.named("copies:undo0")); assertNull(a.named("copies:undo1"))
        assertTrue("Trip mid.mp4" in (a.named("copies:wait1") as TextView).text)
        a.tap("copies:undo0")
        a.tap("copies:undo0")
        assertEquals(listOf(1, 1, 0), listOf(small, other, big).map { Store.clips(it.key).size })
    }

    /** The private area, open for real, with [private] in it and a public copy outside. */
    private fun leak(private: VideoRef, copy: VideoRef): CacheCopiesActivity {
        Store.setPrivate(listOf(private), true)
        val e = CopyPairs.find(app, small.key, big.key)!!
        CopyPairs.put(app, e)
        assertTrue(Privacy.open("1234"))
        return screen(private = true).also { assertEquals(copy.key, it.cardsForTest()!!.single().copy.key) }
    }

    @Test fun theBetterPublicFileCanOnlyBeHidden() {
        val a = leak(small, big)
        assertNotNull(a.named("copies:hide0")); assertNull(a.named("copies:delete0")); assertNotNull(a.named("copies:why0"))
    }

    @Test fun aPublicCopyIsDeletedOnlyForAPrivateFileThatIsWholeAndItsOwnClipsAreSaid() {
        val a = leak(big, small)
        CopiesRig.films[big.key] = CopiesRig.Film(3, readTo = 49_000)
        assertNotNull(a.named("copies:delete0")); a.named("copies:delete0")!!.performClick()
        val text = ShadowDialog.getLatestDialog().findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue(text, "1 clip" in text)
        yes(a)
        assertTrue(TrashMedia.trashed.isEmpty()); assertFalse(Store.inBin(small.key))
        assertNull("not offered again", a.named("copies:delete0")); assertNotNull(a.named("copies:why0"))
        offer(); settle(a); a.reloadForTest(); settle(a)
        CopiesRig.films[big.key] = CopiesRig.Film(3)
        // Something saved for it since the owner was told what it has.
        duringTheCheck { Store.addClip(small, 20_000, 21_000, 1, 0, null) }
        a.named("copies:delete0")!!.performClick(); yes(a)
        assertTrue(TrashMedia.trashed.isEmpty())
        a.named("copies:delete0")!!.performClick(); yes(a)
        assertEquals(listOf(small.mediaId), TrashMedia.trashed.map { it.mediaId })
        assertTrue("nothing crossed", Store.clips(big.key).isEmpty())
    }

    @Test fun nothingMovesWhenTheOriginalCantBeRead() {
        ScreensTest.FakeMedia.refs = listOf(big, small)
        TrashMedia.cut += big.mediaId
        val a = screen()
        a.named("copies:moveDelete0")!!.performClick(); yes(a)
        assertEquals(1, Store.clips(small.key).size)
        assertTrue(ShadowToast.getTextOfLatestToast().startsWith("Nothing was moved"))
        assertNotNull(a.named("copies:card0"))
    }

    @Test fun aCopyStillNeededIsNotDeleted() {
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.SAME, -2_000, whole = true))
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
            /** Files changed since, and still of the same size. */
            val touched = java.util.concurrent.CopyOnWriteArraySet<Long>()
            /** Android asks the owner first. */
            @Volatile var asks = false
            /** Asked to delete something for good. */
            val deletes = java.util.concurrent.CopyOnWriteArrayList<Uri>()
            val pending = java.util.concurrent.CopyOnWriteArraySet<Long>()
            /** Files shorter than Android's index says. */
            val cut = java.util.concurrent.CopyOnWriteArraySet<Long>()
        }

        /** One video by its own address: also from the trash, as on a phone. */
        private fun one(uri: Uri): VideoRef? = uri.lastPathSegment?.toLongOrNull()?.let { id -> (ScreensTest.FakeMedia.refs + trashed).firstOrNull { it.mediaId == id } }
        private fun row(v: VideoRef, cols: Array<out String>): Cursor = android.database.MatrixCursor(cols).apply {
            addRow(cols.map { when (it) { "_size" -> v.size; "is_trashed" -> if (v in trashed) 1 else 0; "is_pending" -> if (v.mediaId in pending) 1 else 0; "date_modified" -> v.modified / 1000 + if (v.mediaId in touched) 5 else 0; else -> null } }.toTypedArray())
        }
        override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
            val v = one(uri) ?: throw java.io.FileNotFoundException()
            val f = File(context!!.cacheDir, "sparse${v.mediaId}")
            java.io.RandomAccessFile(f, "rw").use { it.setLength(if (v.mediaId in cut) v.size / 2 else v.size) }
            return android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }

        private val media = ScreensTest.FakeMedia()
        override fun onCreate() = true
        override fun attachInfo(context: Context, info: ProviderInfo?) { super.attachInfo(context, info); media.attachInfo(context, info) }
        override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancel: CancellationSignal?): Cursor = synchronized(trashed) {
            if (projection != null && ("is_trashed" in projection || projection.contentEquals(arrayOf("date_modified", "_size")))) return one(uri)?.let { row(it, projection) } ?: android.database.MatrixCursor(projection)
            if (queryArgs?.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) != MediaStore.MATCH_ONLY) return media.query(uri, projection, null, null, null)
            val all = ScreensTest.FakeMedia.refs
            ScreensTest.FakeMedia.refs = trashed.toList()
            try { media.query(uri, projection, null, null, null) } finally { ScreensTest.FakeMedia.refs = all }
        }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor =
            if (p != null && p.contentEquals(arrayOf("date_modified", "_size"))) query(uri, p, null as Bundle?, null) else synchronized(trashed) { media.query(uri, p, s, a, o) }
        override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?) = if (mimeTypeFilter.startsWith("image/")) media.openTypedAssetFile(uri, mimeTypeFilter, opts) else openAssetFile(uri, "r")
        override fun getType(uri: Uri) = "video/mp4"
        override fun call(method: String, arg: String?, extras: Bundle?) = media.call(if (method == "create_trash_request") "create_delete_request" else method, arg, extras)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = media.insert(uri, values)
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int { deletes += uri; return media.delete(uri, s, a) }
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = synchronized(trashed) {
            val id = uri.lastPathSegment!!.toLong()
            when (values?.getAsInteger(MediaStore.MediaColumns.IS_TRASHED)) {
                1 -> if (asks) throw SecurityException("ask") else ScreensTest.FakeMedia.refs.first { it.mediaId == id }.let { savedThen = atTrash(); ScreensTest.FakeMedia.refs -= it; trashed += it; 1 }
                0 -> trashed.first { it.mediaId == id }.let { trashed -= it; ScreensTest.FakeMedia.refs += it; 1 }
                else -> media.update(uri, values, s, a)
            }
        }
    }
}
