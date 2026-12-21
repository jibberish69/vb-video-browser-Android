package app.videobrowser.player

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.AcceptedRender
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.Walkthroughs
import app.videobrowser.player.util.findNamed
import org.json.JSONObject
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
 * 4.21.1: the owner's "Not saved: Part N ends at ..., after the end of its video" on every clip
 * and timeline save, private videos mostly. Synthetic videos, records and clips only.
 *
 * Two causes. (1) A timeline saved by a build before the whole-edit check (4.14 and earlier)
 * with a part a little past its video's recorded length made the load fail: saving was then
 * paused for the whole app, and every save (any clip, any video) was refused with that old
 * part's words. (2) With saving working, a part ending past every length VB Player held for its
 * video (a header or listed length short of the real one) was refused, and with it every save of
 * the timeline, clip list or edit it was in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class ClipSaveFixTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val file get() = File(app.filesDir, "videos.json")
    private val players = mutableListOf<ActivityController<PlayerActivity>>()
    private val timelines = mutableListOf<ActivityController<TimelineActivity>>()

    /** A video moved into the vault: its length as the gallery listed it, 1:37.0. */
    private fun vault(name: String, dur: Long = 97_000, size: Long = 4_000_000L + name.length) = VideoRef(
        Uri.fromFile(File(app.filesDir, "vault/${name.hashCode()}/$name")).toString(), name, size, durationMs = dur, width = 1280, height = 720,
    )

    /** A video hidden where it is: its length from the hidden-file header cache. */
    private fun hidden(name: String, dur: Long, id: Int) =
        VideoRef("content://media/external/video/media/$id", name, 3_000_000L + id, durationMs = dur, width = 1280, height = 720)

    @Before fun setup() {
        Privacy.resetForTest()
        Store.resetForTest()
        file.delete()
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear()
            .putBoolean("helpSeen", true).putBoolean("tips", false)
            .putLong("seenVersion", Long.MAX_VALUE).commit()
        Prefs.compactClips = false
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
        file.delete()
    }

    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun all(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()

    /** Every toast shown since the last reset, in order (Robolectric keeps each one's text in its shadow). */
    private fun toasts(): List<String> = shadowOf(app).shownToasts.mapNotNull { t ->
        val shadow: ShadowToast = shadowOf(t)
        ShadowToast::class.java.getDeclaredField("text").apply { isAccessible = true }.get(shadow) as String?
    }
    private fun notSaved() = toasts().filter { it.startsWith("Not saved") || it.contains("after the end of its video") }

    private fun saved(r: Store.SaveEditResult): Edit {
        assertTrue("$r", r is Store.SaveEditResult.Saved)
        return (r as Store.SaveEditResult.Saved).edit
    }

    /* ---------- (1) a timeline saved by an older build ---------- */

    private val dji = vault("dji_fly_cache.mp4")
    private val other = hidden("beach.mp4", 60_000, 41)

    /**
     * The document as 4.14 wrote it (no whole-edit check then): private videos with clips, and a
     * private timeline of six clips whose part 6 ends at the player's end, 290 ms past the
     * gallery's length. A second timeline has a part well past its recorded length.
     */
    private fun writeOldDocument() {
        val records = linkedMapOf(
            dji.key to VideoRecord(dji, clips = mutableListOf(Clip("c1", 90_000, 97_290), Clip("c2", 10_000, 14_000))),
            other.key to VideoRecord(other, clips = mutableListOf(Clip("c3", 1_000, 3_000))),
        )
        val parts = (0 until 5).map { EditPart(other, it * 5_000L, it * 5_000L + 2_000) } + EditPart(dji, 90_000, 97_000)
        val text = Store.Codec.encode(records, setOf(dji.key, other.key), listOf(
            Edit("old6", "Timeline 1", parts, loop = false, created = 1, updated = 1),
            Edit("far", "Beach", listOf(EditPart(other, 0, 2_000)), loop = false, created = 2, updated = 2),
        ))
        val root = JSONObject(text)
        val eds = root.getJSONArray("edits")
        eds.getJSONObject(0).getJSONArray("parts").getJSONObject(5).put("end", 97_290)
        eds.getJSONObject(1).getJSONArray("parts").getJSONObject(0).put("end", 75_000)
        file.writeText(root.toString())
    }

    @Test fun aTimelineSavedByAnOlderBuildWithAPartPastItsLengthLoadsAndEverythingSaves() {
        writeOldDocument()
        Store.init(app)
        assertFalse("saving must not be paused: ${Store.lastError?.message}", Store.writeBlocked)
        assertNull(Store.lastError)
        Privacy.unlock()
        // Everything is there: private marks, clips and both timelines, the parts as they were.
        assertEquals(3, Store.allClips(private = true).size)
        val old = Store.edit("old6")!!
        assertEquals(6, old.parts.size)
        assertEquals(97_290, old.parts[5].end)
        assertTrue(old.parts.all { it.end <= it.video.durationMs })
        assertEquals(75_000, Store.edit("far")!!.parts.single().end)
        // A very short clip of another video saves, and so does a change to the old timeline.
        val tiny = saved(Store.trySaveEdit(Edit("new", "New", listOf(EditPart(vault("fresh.mp4", 60_000), 1_000, 1_400)))))
        assertEquals(1, tiny.parts.size)
        saved(Store.trySaveEdit(old.copy(parts = old.parts + EditPart(other, 20_000, 20_500))))
        // And it reaches the file: still there after a restart.
        Store.addClip(other, 30_000, 31_000, 1, 0, null)
        Store.flush(); Store.awaitWritesForTest()
        Store.resetForTest(); Store.init(app); Privacy.unlock()
        assertFalse(Store.writeBlocked)
        assertEquals(7, Store.edit("old6")!!.parts.size)
        assertNotNull(Store.edit("new"))
        assertEquals(4, Store.allClips(private = true).size)
    }

    @Test fun theFileAsItWasIsKeptOnceBeforeTheFirstHealingWrite() {
        writeOldDocument()
        val original = file.readBytes()
        val kept = File(file.parentFile, Store.KEPT_COPY)
        kept.delete()
        Store.init(app)
        Privacy.unlock()
        Store.addClip(other, 30_000, 31_000, 1, 0, null)
        Store.flush(); Store.awaitWritesForTest()
        assertFalse("the saved file was rewritten", original.contentEquals(file.readBytes()))
        assertArrayEquals("the copy is the file as it was", original, kept.readBytes())
        // Never replaced by later loads.
        Store.resetForTest(); Store.init(app)
        assertArrayEquals(original, kept.readBytes())
        kept.delete()
    }

    @Test fun theOlderTimelineOpensOnTheTimelineTabAndTakesMoreClips() {
        writeOldDocument()
        Store.init(app)
        Privacy.unlock()
        val c = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, private = true, editId = "old6")).setup()
        timelines += c
        val a = c.get()
        idle()
        val summary = (a.window.decorView.findNamed("timeline:summary") as TextView).text.toString()
        assertTrue(summary, summary.startsWith("6 clips"))
        val i = a.shelfForTest().indexOfFirst { it.clip.id == "c3" }
        a.window.decorView.findNamed("timeline:clip$i")!!.performClick(); idle()
        assertTrue(notSaved().toString(), notSaved().isEmpty())
        assertEquals(7, Store.edit("old6")!!.parts.size)
    }

    /* ---------- (2) a part past every length VB Player holds ---------- */

    @Test fun aClipPastTheListedLengthSavesAndThePartTakesItsEndAsTheLength() {
        // The header said 1:37.0; the player played on to 2:32 (the clip was marked there).
        val v = vault("long_take.mp4")
        Store.setPrivate(listOf(v), true)
        Store.addClip(v, 150_000, 152_000, 1, 0, null)
        Store.savePosition(v, 152_000, 97_000)
        val clip = Store.allClips(private = true).single()
        val e = saved(Store.trySaveEdit(Edit("t", "T", listOf(EditPart(clip.video, clip.clip.start, clip.clip.end)))))
        assertEquals(152_000, e.parts.single().video.durationMs)
        // A very short clip inside that clip, as Keep A to B makes it.
        val inner = EditPlan.keep(e.parts, EditPlan.Mark(0, 150_500), EditPlan.Mark(0, 150_900))
        assertEquals(listOf(150_500L to 150_900L), inner.map { it.start to it.end })
        saved(Store.trySaveEdit(e.copy(parts = inner)))
        // Nothing impossible gets in.
        assertTrue(Store.trySaveEdit(Edit("bad", "Bad", listOf(EditPart(v, 5_000, 5_000)))) is Store.SaveEditResult.Rejected)
        assertTrue(Store.trySaveEdit(Edit("neg", "Neg", listOf(EditPart(v, -10, 2_000)))) is Store.SaveEditResult.Rejected)
    }

    @Test fun oneOldClipPastItsLengthNeverBlocksTheRestOfATimeline() {
        // Six good clips and one that ends past what the vault lists after a move.
        val g = VideoRef("content://media/external/video/media/9", "trip.mp4", 5_000_000, durationMs = 97_000)
        val others = (1..5).map { vault("part$it.mp4", 60_000) }
        Store.setPrivate(others, true)
        val build = saved(Store.trySaveEdit(Edit("build", "Build", others.map { EditPart(it, 1_000, 3_000) } + EditPart(g, 90_000, 97_000), loop = false)))
        val moved = g.copy(uri = Uri.fromFile(File(app.filesDir, "vault/t/trip.mp4")).toString(), size = g.size + 1, durationMs = 60_000)
        Store.relocate(g, moved, private = true)
        // No disk write in between: the stored timeline still holds a length its part 6 fits in.
        assertTrue(Store.edit("build")!!.parts.all { it.end <= it.video.durationMs })
        val added = saved(Store.trySaveEdit(build.copy(parts = Store.edit("build")!!.parts + EditPart(others[0], 10_000, 10_500))))
        assertEquals(7, added.parts.size)
        assertEquals(97_000, added.parts[5].video.durationMs)
    }

    @Test fun aLinkWhoseAddressChangesKeepsSaving() {
        val a = VideoRef("http://127.0.0.1:5000/net/a.mp4", "a.mp4", -1, durationMs = 97_000)
        Store.learnLength(a, 120_000)
        val b = a.copy(uri = "http://127.0.0.1:5001/net/a.mp4")
        saved(Store.trySaveEdit(Edit("l", "L", listOf(EditPart(b, 100_000, 100_500)))))
    }

    @Test fun aTimelineOfManyPrivateClipsWithOnePastItsLengthTakesThemAll() {
        val v = vault("holiday.mp4", 10_000)
        val h = hidden("hidden.mp4", 14_000, 77)
        Store.setPrivate(listOf(v, h), true)
        Privacy.unlock()
        Store.addClip(v, 0, 20_000, 1, 0, null)        // B well past the listed 0:10.0
        for (k in 0 until 6) Store.addClip(h, k * 2_000L, k * 2_000L + 1_000, 1, 0, null)
        val c = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, true)).setup()
        timelines += c
        val a = c.get()
        idle()
        for (k in a.shelfForTest().indices) {
            a.window.decorView.findNamed("timeline:clip$k")!!.performClick(); idle()
        }
        assertTrue(notSaved().toString(), notSaved().isEmpty())
        assertEquals(7, Store.edit(a.editIdForTest())!!.parts.size)
    }

    /* ---------- making a video file: the file's own end ---------- */

    @Test fun aVideoMadeFromAPartPastTheFilesRealEndEndsItThere() {
        val v = vault("made.mp4")
        val kept = ClipCaption("kept", 96_000, 151_000, "To the end")
        val gone = ClipCaption("gone", 120_000, 121_000, "Past the end")
        // Saved with the part's end as the length (the header said 1:37.0; the file is 1:37.0).
        val e = saved(Store.trySaveEdit(Edit("made", "Made", listOf(
            EditPart(v, 90_000, 152_000, clipCaptions = listOf(kept, gone)),
            EditPart(v, 10_000, 12_000),
        ))))
        val fitted = Exporter.fitToFiles(e, mapOf(v.uri to 97_000L))
        assertEquals(listOf(90_000L to 97_000L, 10_000L to 12_000L), fitted.parts.map { it.start to it.end })
        assertEquals(listOf(kept.copy(sourceEndMs = 97_000)), fitted.parts[0].clipCaptions)
        AcceptedRender.capture(fitted).validateSourceDurations(mapOf(v.uri to 97_000L))
        // Everything inside the file: left exactly as it is.
        assertSame(e, Exporter.fitToFiles(e, mapOf(v.uri to 160_000L)))
        // A part that starts after the file's end has nothing to make, and says which one.
        val late = Edit("late", "Late", listOf(EditPart(v, 1_000, 2_000), EditPart(v, 150_000, 152_000)))
        val error = assertThrows(Exporter.PastEnd::class.java) { Exporter.fitToFiles(late, mapOf(v.uri to 97_000L)) }
        assertTrue(error.message, error.message!!.startsWith("part 2 starts at 2:30.0, but its video ends at 1:37.0"))
    }

    /* ---------- the clip tools and the edit tools, on a private video ---------- */

    private data class Screen(val activity: PlayerActivity, val tile: VideoTile, val panel: ClipPanel)

    private fun openPlayer(ref: VideoRef): Screen {
        val intent = PlayerActivity.intent(app, listOf(ref)).putExtra(PlayerActivity.EXTRA_PRIVATE, Store.isPrivate(ref.key))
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

    @Test fun clipsMarkedPastAPrivateVideosListedLengthBuildATimelineInTheClipTools() {
        Store.init(app)
        val v = vault("vault_clip.mp4")
        Store.setPrivate(listOf(v), true)
        Privacy.unlock()
        val s = openPlayer(v)
        val marks = listOf(1_000L to 2_000L, 10_000L to 10_400L, 20_000L to 22_000L, 30_000L to 31_000L,
            40_000L to 41_000L, 96_000L to 97_290L, 150_000L to 152_000L)
        for ((x, y) in marks) {
            s.panel.setMarksForTest(x, y)
            s.panel.findNamed("clip:save")!!.performClick(); idle()
        }
        assertEquals(7, Store.clips(v.key).size)
        s.panel.findNamed("clips:tab:build")!!.performClick(); idle()
        for (k in marks.indices) {
            s.panel.findNamed("build:add$k")!!.performClick(); idle()
        }
        assertTrue(notSaved().toString(), notSaved().isEmpty())
        assertEquals(7, s.panel.buildForTest()!!.parts.size)
    }

    @Test fun editThisClipCutsAndKeepsAShortPieceOfAClipPastTheListedLength() {
        Store.init(app)
        val v = vault("edit_me.mp4")
        Store.setPrivate(listOf(v), true)
        Privacy.unlock()
        Store.addClip(v, 90_000, 99_000, 1, 0, null)
        val s = openPlayer(v)
        s.activity.editClip(s.tile, Store.clips(v.key).single()); idle()
        assertEquals(VideoTile.Mode.EDIT, s.tile.mode)
        val root = s.activity.window.decorView
        fun mark(name: String, ms: Long) { s.tile.seekEdit(EditPlan.Mark(0, ms), exact = true); idle(); root.findNamed(name)!!.performClick(); idle() }
        mark("edit:a", 92_000); mark("edit:b", 94_000)
        root.findNamed("edit:cut")!!.performClick(); idle()
        assertTrue(notSaved().toString(), notSaved().isEmpty())
        val id = s.tile.edit!!.id
        assertEquals(listOf(90_000L to 92_000L, 94_000L to 99_000L), Store.edit(id)!!.parts.map { it.start to it.end })
        fun markIn(name: String, part: Int, ms: Long) { s.tile.seekEdit(EditPlan.Mark(part, ms), exact = true); idle(); root.findNamed(name)!!.performClick(); idle() }
        markIn("edit:a", 1, 95_000); markIn("edit:b", 1, 95_400)
        root.findNamed("edit:keep")!!.performClick(); idle()
        assertTrue(notSaved().toString(), notSaved().isEmpty())
        assertEquals(listOf(95_000L to 95_400L), Store.edit(id)!!.parts.map { it.start to it.end })
    }

    @Test fun aRefusedChangeInTheEditToolsDoesNotAlsoSaySaved() {
        // Saving paused (a saved file that cannot be read at all): every change is refused.
        file.writeText("{ not json")
        Store.init(app)
        assertTrue(Store.writeBlocked)
        val v = VideoRef("content://media/external/video/media/5", "plain.mp4", 9_000, durationMs = 60_000)
        val s = openPlayer(v)
        s.activity.editClip(s.tile, Clip("x", 10_000, 20_000)); idle()
        val root = s.activity.window.decorView
        fun mark(name: String, ms: Long) { s.tile.seekEdit(EditPlan.Mark(0, ms), exact = true); idle(); root.findNamed(name)!!.performClick(); idle() }
        ShadowToast.reset()
        mark("edit:a", 12_000); mark("edit:b", 15_000)
        root.findNamed("edit:keep")!!.performClick(); idle()
        assertTrue(toasts().toString(), toasts().any { it.startsWith("Not saved") })
        assertTrue(toasts().toString(), toasts().none { it.contains("Saved as") })
    }
}
