package app.videobrowser.player

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.edits.ExportService
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.Walkthroughs
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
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
import java.time.Duration

/**
 * 4.20.1: the owner's "the part ends after its known source duration". A gallery, vault or
 * hidden-file length that is a little short of what the player really plays (97.000 s recorded,
 * 97.290 s played) made every timeline part ending in the last fraction of a second unsaveable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class ShortSourceLengthTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val players = mutableListOf<ActivityController<PlayerActivity>>()
    private val timelines = mutableListOf<ActivityController<TimelineActivity>>()

    /** As the gallery lists the DJI video: 1:37.000, while the player plays 1:37.290. */
    private val gallery = VideoRef(Uri.fromFile(File("/missing/dji_fly_video_cache.mp4")).toString(), "dji_fly_video_cache.mp4",
        size = 123_456, durationMs = 97_000, width = 1920, height = 1080)
    private val real = 97_290L

    @Before fun setup() {
        Privacy.resetForTest()
        Store.resetForTest()
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear()
            .putBoolean("helpSeen", true).putBoolean("tips", false)
            .putLong("seenVersion", Long.MAX_VALUE).commit()
        Prefs.compactClips = false
        Store.init(app)
        Walkthroughs.stop()
        ShadowToast.reset()
    }

    @After fun cleanup() {
        ShadowDialog.getShownDialogs().forEach { runCatching { it.dismiss() } }
        players.forEach { runCatching { it.pause().stop().destroy() } }
        timelines.forEach { runCatching { it.pause().stop().destroy() } }
        Store.resetForTest()
        Privacy.resetForTest()
        Exports.resetForTest()
        PlayQueue.resetForTest()
    }

    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun all(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()

    private fun toast(): String? = ShadowToast.getTextOfLatestToast()?.toString()

    /* ---------- Store, directly ---------- */

    @Test fun aClipEndingAtThePlayersEndSavesAsATimelinePart() {
        Store.addClip(gallery, 90_000, real, 1, 0, null)
        Store.addClip(gallery, 96_000, 97_150, 1, 0, null) // B inside the last second
        val clips = Store.allClips()
        val e = Edit(Store.newEditId(), "Clips", clips.map { EditPart(it.video, it.clip.start, it.clip.end) }, loop = false)
        val result = Store.trySaveEdit(e)
        assertTrue("$result", result is Store.SaveEditResult.Saved)
        val saved = (result as Store.SaveEditResult.Saved).edit
        assertTrue(saved.parts.all { it.end <= it.video.durationMs })
        // Written and read back: the document is valid.
        Store.flush(); Store.awaitWritesForTest()
        assertNull(Store.lastError)
    }

    @Test fun theDirectGalleryReferenceAlsoSavesAndALongerRecordedLengthNeverRegresses() {
        // The clip tools build parts from the tile's own (gallery) reference.
        val part = EditPart(gallery, 95_000, real)
        assertTrue(Store.trySaveEdit(Edit("a", "A", listOf(part))) is Store.SaveEditResult.Saved)
        // Recorded longer than the video really is: B is the player's end, well inside it.
        val long = gallery.copy(name = "long.mp4", durationMs = 120_000)
        val saved = Store.trySaveEdit(Edit("b", "B", listOf(EditPart(long, 95_000, real))))
        assertTrue(saved is Store.SaveEditResult.Saved)
        assertEquals(120_000, (saved as Store.SaveEditResult.Saved).edit.parts.single().video.durationMs)
    }

    @Test fun anOvershootFarBeyondAnyKnownLengthSavesWithThePartsEndAsItsLength() {
        // 4.21.1: B was set in the player there, so the video is at least that long.
        val part = EditPart(gallery, 95_000, 110_000)
        val saved = Store.trySaveEdit(Edit("far", "Far", listOf(EditPart(gallery, 0, 5_000), part)))
        assertTrue("$saved", saved is Store.SaveEditResult.Saved)
        val e = (saved as Store.SaveEditResult.Saved).edit
        assertEquals(listOf(110_000L, 110_000L), e.parts.map { it.video.durationMs })
        assertEquals(listOf(5_000L, 110_000L), e.parts.map { it.end })
        assertEquals(e, Store.edit("far"))
        // Written and read back: the document is valid.
        Store.flush(); Store.awaitWritesForTest()
        assertNull(Store.lastError)
    }

    @Test fun aCaptionPastItsPartAndEveryKnownLengthIsStillRefusedWithAPlainExplanation() {
        val cue = ClipCaption("late", 96_000, 120_000, "Too late")
        val result = Store.trySaveEdit(Edit("cap", "Cap", listOf(EditPart(gallery, 0, 5_000), EditPart(gallery, 95_000, 110_000, clipCaptions = listOf(cue)))))
        assertTrue(result is Store.SaveEditResult.Rejected)
        val problem = (result as Store.SaveEditResult.Rejected).problem
        assertEquals("CUE_SOURCE_BOUNDS", problem.code)
        assertEquals(1, problem.partIndex)
        assertEquals("Part 2 has a caption ending after the end of its video as VB Player knows it (1:50.0). " +
            "Play that video once so VB Player can measure its full length, or set the end earlier, then try again.", problem.message)
        assertNull(Store.edit("cap"))
    }

    /* ---------- the Timeline tab, in Private mode, a new timeline ---------- */

    private fun openTimeline(private: Boolean): TimelineActivity {
        val c = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, private)).setup()
        timelines += c
        val a = c.get()
        val root = a.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 1920)
        idle()
        return a
    }

    private fun clickShelf(a: TimelineActivity, label: (app.videobrowser.player.data.ClipRef) -> Boolean) {
        val i = a.shelfForTest().indexOfFirst(label)
        assertTrue("no such clip on the shelf", i >= 0)
        a.window.decorView.findNamed("timeline:clip$i")!!.performClick()
        idle()
    }

    private fun summary(a: TimelineActivity) = (a.window.decorView.findNamed("timeline:summary") as TextView).text.toString()

    @Test fun privateClipsOfAShortRecordedVaultAndHiddenVideoAddToANewPrivateTimeline() {
        // A vault file (its length from the vault's own record) and a video hidden where it is
        // (its length read by the hidden-file metadata cache): both 40 ms to 290 ms short.
        val vault = VideoRef(Uri.fromFile(File(app.filesDir, "vault/a/clip360.mp4")).toString(), "clip360.mp4", 5_000, durationMs = 17_000, width = 640, height = 360)
        val hidden = VideoRef("content://media/external/video/media/77", "hidden360.mp4", 6_000, durationMs = 14_000, width = 640, height = 360)
        Store.setPrivate(listOf(vault, hidden), true)
        Privacy.unlock()
        Store.addClip(vault, 0, 17_290, 1, 0, null)      // 17 s: the whole video, B at the player's end
        Store.addClip(hidden, 0, 14_040, 1, 0, null)     // 14 s
        Store.addClip(hidden, 2_000, 6_000, 1, 0, null)  // an ordinary one
        val a = openTimeline(private = true)
        assertEquals("Nothing in it yet", summary(a))
        clickShelf(a) { it.video.key == vault.key }
        assertTrue(toast(), toast()!!.startsWith("Added"))
        clickShelf(a) { it.video.key == hidden.key && it.clip.start == 0L }
        clickShelf(a) { it.video.key == hidden.key && it.clip.start == 2_000L }
        assertEquals(3, a.blocksForTest().size)
        assertEquals(3, Store.edit(a.editIdForTest())!!.parts.size)
        assertTrue(summary(a), summary(a).startsWith("3 clips"))
    }

    @Test fun aClipFarPastItsListedLengthAddsToANewTimelineEveryTime() {
        // 4.21.1: far beyond any known length, and still the owner's clip: it is added each time.
        val v = gallery.copy(name = "far.mp4", durationMs = 10_000)
        Store.setPrivate(listOf(v), true)
        Privacy.unlock()
        Store.addClip(v, 0, 20_000, 1, 0, null)
        Store.addClip(v, 1_000, 3_000, 1, 0, null)
        val a = openTimeline(private = true)
        repeat(3) { k ->
            ShadowToast.reset()
            clickShelf(a) { it.clip.end == 20_000L }
            assertTrue(toast(), toast()!!.startsWith("Added"))
            assertEquals(2 * k + 1, a.blocksForTest().size)
            assertEquals(2 * k + 1, Store.edit(a.editIdForTest())!!.parts.size)
            clickShelf(a) { it.clip.end == 3_000L }
            assertEquals(2 * k + 2, Store.edit(a.editIdForTest())!!.parts.size)
        }
        assertEquals(6, a.blocksForTest().size)
        assertTrue(Store.edit(a.editIdForTest())!!.parts.all { it.end <= it.video.durationMs })
    }

    @Test fun aRefusedAddAfterAnAcceptedOneKeepsJustTheAcceptedOneAndSaysNotAdded() {
        val v = gallery.copy(name = "far.mp4", durationMs = 10_000)
        Store.setPrivate(listOf(v), true)
        Privacy.unlock()
        Store.addClip(v, 0, 20_000, 1, 0, null)
        Store.addClip(v, 1_000, 3_000, 1, 0, null)
        val a = openTimeline(private = true)
        clickShelf(a) { it.clip.end == 3_000L }
        assertEquals(1, Store.edit(a.editIdForTest())!!.parts.size)
        // Saving refused from here on: the saved file was found unreadable (a failed load).
        Store.flush(); Store.awaitWritesForTest()
        File(app.filesDir, "videos.json").writeText("{ not json")
        Store.resetForTest(); Store.init(app)
        assertTrue(Store.writeBlocked)
        Store.setPrivate(listOf(v), true)
        Store.addClip(v, 0, 20_000, 1, 0, null)
        repeat(3) {
            ShadowToast.reset()
            clickShelf(a) { it.clip.end == 20_000L }
            assertEquals(1, ShadowToast.shownToastCount())
            assertTrue(toast(), toast()!!.startsWith("The saved document could not be read."))
            assertEquals(1, a.blocksForTest().size)
            assertTrue(summary(a), summary(a).startsWith("1 clip "))
        }
        File(app.filesDir, "videos.json").delete()
    }

    /* ---------- what the player measures ---------- */

    @Test fun thePlayersLengthRaisesTheRecordAndTimelinesButNeverLowersThem() {
        val short = gallery.copy(name = "measured.mp4", durationMs = 90_000)
        Store.addClip(short, 80_000, real, 1, 0, null)
        // 7.29 s past the recorded length: B there says the video is that long (4.21.1).
        val first = Store.trySaveEdit(Edit("m", "M", listOf(EditPart(short, 80_000, real))))
        assertEquals(real, (first as Store.SaveEditResult.Saved).edit.parts.single().video.durationMs)
        // Only that part's copy: the record keeps what was listed or measured.
        assertEquals(90_000, Store.get(short.key)!!.ref.durationMs)
        val earlier = Store.saveEdit(Edit("e", "E", listOf(EditPart(short, 0, 5_000))))
        assertEquals(90_000, earlier.parts.single().video.durationMs)
        Store.learnLength(short, real)
        assertEquals(real, Store.get(short.key)!!.ref.durationMs)
        // A saved timeline's copy is left as it was (no "changed elsewhere"); its next save raises it.
        assertEquals(90_000, Store.edit("e")!!.parts.single().video.durationMs)
        assertTrue(Store.trySaveEdit(Edit("m", "M", listOf(EditPart(short, 80_000, real)))) is Store.SaveEditResult.Saved)
        assertEquals(real, (Store.trySaveEdit(Store.edit("e")!!) as Store.SaveEditResult.Saved).edit.parts.single().video.durationMs)
        // A shorter guess, or the gallery's length again, never lowers it.
        Store.learnLength(short, 60_000)
        Store.touch(short)
        Store.savePosition(short, 1_000, 90_000)
        assertEquals(real, Store.get(short.key)!!.ref.durationMs)
        assertEquals(real, Store.allClips().single().video.durationMs)
        // Moved into the vault: the same bytes keep the measured length.
        val vault = short.copy(uri = Uri.fromFile(File(app.filesDir, "vault/x/measured.mp4")).toString())
        Store.relocate(short, vault, private = true)
        assertEquals(real, Store.get(vault.key)!!.ref.durationMs)
        assertTrue(Store.edit("m")!!.parts.all { it.video.durationMs == real && it.video.uri == vault.uri })
    }

    @Test fun aMeasuredLengthWithoutARecordStillCountsAtSave() {
        val v = gallery.copy(name = "unrecorded.mp4", durationMs = 50_000)
        Store.learnLength(v, 58_000)
        assertNull(Store.get(v.key))
        val saved = Store.trySaveEdit(Edit("u", "U", listOf(EditPart(v, 50_000, 58_000))))
        assertTrue("$saved", saved is Store.SaveEditResult.Saved)
        assertEquals(58_000, (saved as Store.SaveEditResult.Saved).edit.parts.single().video.durationMs)
    }

    @Test fun thePlayersLengthOutlivesARestartAndAMoveOfTheSameBytes() {
        val short = gallery.copy(name = "measured.mp4", durationMs = 90_000)
        Store.addView(short)
        Store.learnLength(short, real)
        Store.saveEdit(Edit("e", "E", listOf(EditPart(short, 0, 5_000))))
        // VB Player closed and opened again: this run's measures are gone, the record's is not.
        Store.flush(); Store.awaitWritesForTest()
        Store.resetForTest(); Store.init(app)
        assertEquals(real, Store.get(short.key)!!.played)
        assertEquals(real, Store.knownLength(short))
        // Into the vault, which lists the same bytes 90 s long again.
        val vault = short.copy(uri = Uri.fromFile(File(app.filesDir, "vault/x/measured.mp4")).toString())
        Store.relocate(short, vault, private = true)
        Privacy.unlock()
        assertEquals(real, Store.get(vault.key)!!.ref.durationMs)
        assertTrue(Store.edit("e")!!.parts.all { it.video.durationMs == real && it.video.uri == vault.uri })
        val saved = Store.trySaveEdit(Edit("v", "V", listOf(EditPart(vault, 80_000, real))))
        assertTrue("$saved", saved is Store.SaveEditResult.Saved)
        // Renamed (new bytes would have a new size): carried again, after another restart.
        Store.flush(); Store.awaitWritesForTest()
        Store.resetForTest(); Store.init(app)
        val renamed = vault.copy(name = "renamed.mp4")
        Store.relocate(vault, renamed, private = true)
        assertEquals(real, Store.get(renamed.key)!!.ref.durationMs)
        // A different file in its place (another size) starts from its own length.
        val other = renamed.copy(name = "other.mp4", size = 999, durationMs = 30_000)
        Store.relocate(renamed, other, private = true)
        assertEquals(30_000, Store.get(other.key)!!.ref.durationMs)
    }

    @Test fun videosOfOneNameWithNoKnownSizeDoNotShareALength() {
        // Two links named alike, neither with a size: one key ("stream.mp4|-1"), two videos.
        val shortLink = VideoRef("https://one.example/stream.mp4", "stream.mp4", -1, durationMs = 60_000)
        val longLink = VideoRef("https://two.example/stream.mp4", "stream.mp4", -1, durationMs = 600_000)
        assertEquals(shortLink.key, longLink.key)
        Store.addView(shortLink)
        Store.saveEdit(Edit("s", "S", listOf(EditPart(shortLink, 0, 10_000))))
        Store.newPlaylist("L", listOf(shortLink), private = false)
        Store.learnLength(longLink, 600_000)
        assertEquals(60_000, Store.get(shortLink.key)!!.ref.durationMs)
        assertEquals(60_000, Store.knownLength(shortLink))
        assertEquals(60_000, Store.playlists().single().videos.single().durationMs)
        // A part of the short one far past its end saves with its own end as the length; the
        // record, and the other video's measure, stay as they were.
        val far = Store.trySaveEdit(Edit("s", "S", listOf(EditPart(shortLink, 0, 300_000))))
        assertEquals(300_000, (far as Store.SaveEditResult.Saved).edit.parts.single().video.durationMs)
        assertEquals(60_000, Store.knownLength(shortLink))
        // The long one's own measure still counts for it, and a shorter listed one replaces the length, as before.
        assertEquals(600_000, Store.knownLength(longLink))
        Store.touch(longLink.copy(durationMs = 0))
        Store.touch(shortLink)
        assertEquals(60_000, Store.get(shortLink.key)!!.ref.durationMs)
        // Its own player's measure raises it, by its address.
        Store.learnLength(shortLink, 60_400)
        assertEquals(60_400, Store.get(shortLink.key)!!.ref.durationMs)
    }

    @Test fun theTimelineKeepsItsUndoWhenThePlayerMeasuresOneOfItsVideos() {
        val short = gallery.copy(name = "undo.mp4", durationMs = 90_000)
        Store.addClip(short, 1_000, 3_000, 1, 0, null)
        Store.addClip(short, 5_000, 8_000, 1, 0, null)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Undo me", listOf(EditPart(short, 1_000, 3_000))))
        val c = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, editId = e.id)).setup()
        timelines += c
        val a = c.get()
        idle()
        clickShelf(a) { it.clip.start == 5_000L }
        assertEquals(2, Store.edit(e.id)!!.parts.size)
        // The source video played meanwhile (picture-in-picture, or away and back).
        c.pause().stop()
        Store.learnLength(short, real)
        c.restart().start().resume(); idle()
        ShadowToast.reset()
        Store.learnLength(short, real + 10)
        idle()
        a.undoChange(); idle()
        assertNull(toast(), toast())
        assertEquals(1, Store.edit(e.id)!!.parts.size)
        a.redoChange(); idle()
        assertEquals(2, Store.edit(e.id)!!.parts.size)
        // Trimmed on the Timeline tab, a part can now reach the measured end.
        a.trimTo(1, 80_000, real)
        assertEquals(real, Store.edit(e.id)!!.parts.last().end)
    }

    /* ---------- files made from the clip tools ---------- */

    private fun runJob(job: Exports.Job): String? {
        val sc = Robolectric.buildService(ExportService::class.java, Intent(app, ExportService::class.java).setAction(ExportService.ACTION_START))
            .create().startCommand(0, 1)
        idle()
        val done = Exports.last?.takeIf { it.editId == job.editId }
        val error = done?.error
        Exports.cancel(app, job.editId)
        sc.destroy()
        return error
    }

    @Test fun filesTrimmedOrCutToThePlayersEndAreNotRefused() {
        // ✂ Keep the Main part for good / Trim the file to this clip: B at the player's end.
        val trim = Exports.startFile(app, Exports.Made.TRIM, "trimmed", gallery, listOf(EditPart(gallery, 90_000, real)), replace = true)
        runJob(trim).let { assertTrue("$it", it?.contains("could not be prepared") != true) }
        // ✂ A stretch removed From the file: the kept tail ends at the player's length.
        val cut = Exports.startFile(app, Exports.Made.CUT, "cut", gallery,
            listOf(EditPart(gallery, 0, 40_000), EditPart(gallery, 50_000, real)), replace = true)
        runJob(cut).let { assertTrue("$it", it?.contains("could not be prepared") != true) }
        // 🧩 The grid, the shortest's end at the player's length.
        val grid = Exports.startGrid(app, "grid", listOf(EditPart(gallery, 0, real), EditPart(gallery.copy(name = "b.mp4"), 0, real)), 0, false)
        runJob(grid).let { assertTrue("$it", it?.contains("could not be prepared") != true) }
        // Far past every known length: queued and started too (4.21.1). The file's own end is
        // where it stops (Exporter.fitToFiles); this test's file can't be read at all.
        val far = Exports.startFile(app, Exports.Made.TRIM, "far", gallery, listOf(EditPart(gallery, 90_000, 110_000)))
        val error = runJob(far)
        assertTrue("$error", error?.contains("could not be prepared") != true)
    }

    /* ---------- the clip tools: Save clip, Quick, Build ---------- */

    private data class Screen(val activity: PlayerActivity, val tile: VideoTile, val panel: ClipPanel)

    private fun openPlayer(ref: VideoRef): Screen {
        val intent = PlayerActivity.intent(app, listOf(ref))
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).also { players += it }
        val activity = controller.setup().get()
        idle()
        val tile = activity.tiles.single()
        tile.player.pause()
        activity.onClips(tile)
        idle()
        val panel = all(activity.window.decorView).filterIsInstance<ClipPanel>().single()
        return Screen(activity, tile, panel)
    }

    @Test fun clipsMarkedToThePlayersEndBuildATimelineInTheClipTools() {
        val s = openPlayer(gallery)
        s.panel.setMarksForTest(80_000, 90_000)
        s.panel.findNamed("clip:save")!!.performClick(); idle()
        s.panel.setMarksForTest(96_000, 97_150)
        s.panel.findNamed("clip:save")!!.performClick(); idle()
        s.panel.setMarksForTest(95_000, real)
        s.panel.findNamed("clip:save")!!.performClick(); idle()
        assertEquals(3, Store.clips(gallery.key).size)
        s.panel.findNamed("clips:tab:build")!!.performClick(); idle()
        for (k in 0..2) {
            ShadowToast.reset()
            s.panel.findNamed("build:add$k")!!.performClick(); idle()
            assertNull(toast(), toast())
        }
        val e = s.panel.buildForTest()!!
        assertEquals(listOf(90_000L, real, 97_150L), e.parts.map { it.end }) // in clip order (by A)
        // The clips the owner marked are all still there.
        assertEquals(3, Store.clips(gallery.key).size)
    }
}
