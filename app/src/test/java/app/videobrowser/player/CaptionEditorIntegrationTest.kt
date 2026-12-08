package app.videobrowser.player

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.*
import app.videobrowser.player.edits.*
import app.videobrowser.player.player.TimelineMath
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class CaptionEditorIntegrationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val controllers = mutableListOf<ActivityController<TimelineActivity>>()
    private val dialogs = mutableListOf<AlertDialog>()
    private val source = VideoRef("content://caption-fixture/one", "Practice.mp4", 100, durationMs = 30_000, width = 1280, height = 720)
    private val other = VideoRef("content://caption-fixture/two", "Other.mp4", 200, durationMs = 30_000, width = 1280, height = 720)
    private val cue = ClipCaption("original-cue", 12_000, 14_000, "  Focus | 日本語 👁\nsecond line  ")
    private val part = EditPart(source, 10_000, 16_000, speed = 2f)

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).commit()
        Store.resetForTest(); Store.awaitWritesForTest()
        File(app.filesDir, "videos.json").delete()
        File(app.filesDir, "videos.json.tmp").delete()
        Privacy.resetForTest(); Exports.resetForTest(); Store.init(app)
    }

    @After fun cleanup() {
        dialogs.forEach { it.dismiss() }
        ShadowDialog.getLatestDialog()?.dismiss()
        controllers.forEach { it.pause().stop().destroy() }
        Exports.resetForTest(); Store.resetForTest(); Store.awaitWritesForTest(); Privacy.resetForTest()
        File(app.filesDir, "videos.json").delete()
        File(app.filesDir, "videos.json.tmp").delete()
    }

    private fun edit(parts: List<EditPart> = List(3) { part }, fixed: List<TimedCaption> = emptyList()) =
        Edit("caption-editor", "Practice cut", parts, layers = TimelineLayers(captions = fixed))

    private fun open(edit: Edit = edit(), private: Boolean = false): ActivityController<TimelineActivity> {
        if (private) { Store.setPrivate(edit.parts.map { it.video }, true); Privacy.unlock() }
        val saved = Store.saveEdit(edit)
        return Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, private, saved.id)).setup().also {
            controllers += it
            val root = it.get().window.decorView
            root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1080, 1920)
            idle()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun latest(): AlertDialog = (ShadowDialog.getLatestDialog() as AlertDialog).also { dialogs += it }
    private fun view(dialog: AlertDialog, tag: String) = dialog.window!!.decorView.findNamed(tag) ?: error("Missing $tag")
    private fun input(dialog: AlertDialog, tag: String, value: String) { (view(dialog, tag) as EditText).setText(value) }
    private fun save(dialog: AlertDialog) { dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle() }
    private fun choose(dialog: AlertDialog, index: Int) { dialog.listView.performItemClick(dialog.listView, index, index.toLong()); idle() }
    private fun stored(a: TimelineActivity) = Store.edit(a.editIdForTest())!!
    private fun noUndo(a: TimelineActivity) = assertFalse(a.window.decorView.findNamed("timeline:undo")!!.isEnabled)

    @Test fun addingFollowCaptionChangesEveryRepeatInOneUndoableMutation() {
        val a = open().get()
        val before = stored(a)
        a.openClipCaptions(0)
        val dialog = latest()
        view(dialog, "clip-caption:add").performClick()
        input(dialog, "clip-caption:0:start", "0:02.000")
        input(dialog, "clip-caption:0:end", "0:04.000")
        input(dialog, "clip-caption:0:text", cue.text)
        save(dialog)
        assertFalse(dialog.isShowing)
        val after = stored(a)
        val authored = after.parts.map { it.clipCaptions.single() }
        assertEquals(1, authored.map { it.id }.distinct().size)
        assertEquals(12_000L, authored.first().sourceStartMs)
        assertEquals(14_000L, authored.first().sourceEndMs)
        assertEquals(cue.text, authored.first().text)
        assertEquals(listOf(1_000_000L, 4_000_000L, 7_000_000L), CaptionResolver.compile(after).cues.map { it.startUs })
        a.undoChange(); assertEquals(before.parts, stored(a).parts); noUndo(a)
        a.redoChange(); assertEquals(after.parts, stored(a).parts)
    }

    @Test fun unchangedSaveAndCancelPreserveIdsContentTimestampAndHistory() {
        val a = open(edit(List(3) { part.copy(clipCaptions = listOf(cue)) })).get()
        val before = stored(a)
        a.openClipCaptions(0); save(latest())
        assertEquals(before, stored(a)); noUndo(a)
        a.openClipCaptions(0)
        val dialog = latest()
        view(dialog, "clip-caption:add").performClick()
        input(dialog, "clip-caption:0:text", "Unsaved edit")
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(before, stored(a)); noUndo(a)
    }

    @Test fun dormantOffsetsRemainFullSourceAnchorsWhenOnlyTextChanges() {
        val trimmed = part.copy(start = 15_000, clipCaptions = listOf(cue))
        val a = open(edit(listOf(trimmed))).get()
        a.openClipCaptions(0)
        val dialog = latest()
        assertEquals("−0:03.000", (view(dialog, "clip-caption:0:start") as EditText).text.toString())
        assertEquals("−0:01.000", (view(dialog, "clip-caption:0:end") as EditText).text.toString())
        input(dialog, "clip-caption:0:text", "Dormant, with new text")
        save(dialog)
        val changed = stored(a).parts.single().clipCaptions.single()
        assertEquals(cue.sourceStartMs, changed.sourceStartMs)
        assertEquals(cue.sourceEndMs, changed.sourceEndMs)
        assertNotEquals(cue.id, changed.id)
        assertTrue(CaptionResolver.compile(stored(a)).cues.isEmpty())
        a.trimTo(0, 10_000, 16_000)
        assertEquals(changed.id, CaptionResolver.compile(stored(a)).cues.single().cueId)
    }

    @Test fun changingOneSplitChildForksIdentityWithoutChangingItsSibling() {
        val captioned = part.copy(clipCaptions = listOf(cue))
        val a = open(edit(listOf(captioned.copy(end = 13_000), captioned.copy(start = 13_000)))).get()
        a.openClipCaptions(0)
        val dialog = latest()
        input(dialog, "clip-caption:0:text", "Only left child")
        save(dialog)
        val parts = stored(a).parts
        assertNotEquals(cue.id, parts[0].clipCaptions.single().id)
        assertEquals(cue, parts[1].clipCaptions.single())
        assertEquals(CaptionAuthoring.Result.Valid, CaptionAuthoring.validate(stored(a)))
        a.undoChange(); assertEquals(listOf(cue, cue), stored(a).parts.map { it.clipCaptions.single() })
    }

    @Test fun fixedDormantCaptionKeepsItsEndpointsAndExactTextOnNoOpAndTextEdit() {
        val fixed = TimedCaption(20_000, 22_000, cue.text)
        val a = open(edit(listOf(part), listOf(fixed))).get()
        val before = stored(a)
        a.openFixedCaptions(); save(latest())
        assertEquals(before, stored(a)); noUndo(a)
        a.openFixedCaptions()
        val dialog = latest()
        input(dialog, "fixed-caption:0:text", "Changed outside timeline")
        save(dialog)
        assertEquals(fixed.copy(text = "Changed outside timeline"), stored(a).layers.captions.single())
        a.undoChange(); assertEquals(fixed, stored(a).layers.captions.single())
    }

    @Test fun invalidCaptionLeavesTheDialogAndStoreUnchanged() {
        val a = open().get()
        val before = stored(a)
        a.openClipCaptions(0)
        val dialog = latest()
        view(dialog, "clip-caption:add").performClick()
        input(dialog, "clip-caption:0:start", "0:03.000")
        input(dialog, "clip-caption:0:end", "0:01.000")
        input(dialog, "clip-caption:0:text", "Bad interval")
        save(dialog)
        assertTrue(dialog.isShowing)
        assertTrue((view(dialog, "clip-caption:0:error") as TextView).text.isNotEmpty())
        assertEquals(before, stored(a)); noUndo(a)
    }

    @Test fun aStaleClipDialogCannotAttachToTheBlockNowAtItsIndex() {
        val captioned = part.copy(clipCaptions = listOf(cue))
        val a = open(edit(listOf(captioned, EditPart(other, 0, 4000)))).get()
        a.openClipCaptions(0)
        val dialog = latest()
        input(dialog, "clip-caption:0:text", "Stale input")
        a.reverseOrder()
        val current = stored(a)
        save(dialog)
        assertFalse(dialog.isShowing)
        assertEquals(current, stored(a))
        assertTrue(stored(a).parts.first().clipCaptions.isEmpty())
    }

    @Test fun aFixedDialogCannotOverwriteAnExternalEditOrResurrectADeletedEdit() {
        val a = open(edit(fixed = listOf(TimedCaption(0, 1000, "Before")))).get()
        a.openFixedCaptions()
        val dialog = latest()
        input(dialog, "fixed-caption:0:text", "Stale")
        val external = Store.saveEdit(stored(a).copy(name = "Externally changed"))
        save(dialog)
        assertEquals(external, Store.edit(external.id))
        a.openFixedCaptions()
        val deletedDialog = latest()
        Store.deleteEdit(external.id)
        save(deletedDialog)
        assertNull(Store.edit(external.id))
        assertFalse(deletedDialog.isShowing)
    }

    @Test fun changingToAnotherEditMakesBothOldCaptionEditorsStale() {
        val a = open(edit(fixed = listOf(TimedCaption(0, 1000, "Before")))).get()
        val original = stored(a)
        a.openFixedCaptions()
        val dialog = latest()
        input(dialog, "fixed-caption:0:text", "Wrong edit")
        val copy = a.makeVersion("Version two")!!
        save(dialog)
        assertEquals(copy, Store.edit(copy.id)); assertEquals(original, Store.edit(original.id))
        noUndo(a)
    }

    @Test fun privateCaptionDialogsInheritSecureWindowAndRejectLockOrDecoySave() {
        val original = edit(listOf(part.copy(clipCaptions = listOf(cue))))
        val a = open(original, private = true).get()
        val before = stored(a)
        a.openClipCaptions(0)
        val dialog = latest()
        assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        input(dialog, "clip-caption:0:text", "Must not save")
        Privacy.lock(); save(dialog)
        assertEquals(before, Store.edit(before.id))
        assertFalse(dialog.isShowing)
        Privacy.unlock(decoy = true)
        a.openFixedCaptions()
        assertEquals(before, Store.edit(before.id))
        assertTrue(a.blocksForTest().isEmpty())
    }

    @Test fun captionHistorySurvivesActivityRecreationAndPreservesExactCueIdentity() {
        val controller = open()
        var a = controller.get()
        a.openClipCaptions(0)
        val dialog = latest()
        view(dialog, "clip-caption:add").performClick()
        input(dialog, "clip-caption:0:text", "Remember me")
        save(dialog)
        val saved = stored(a)
        controller.recreate(); a = controller.get(); idle()
        assertEquals(saved.parts, stored(a).parts)
        a.undoChange(); assertFalse(stored(a).hasClipCaptions)
        a.redoChange(); assertEquals(saved.parts, stored(a).parts)
    }

    @Test fun fixedConversionChoosesOneOccurrenceThenAppliesItsSourceAnchorsToEveryRepeat() {
        val before = edit(fixed = listOf(TimedCaption(4000, 5000, "Follow")))
        val proposal = CaptionEditorActions.fixedToFollowPreview(before, 0, 1)
        assertEquals(12_000L, proposal.sourceStartMs)
        assertEquals(14_000L, proposal.sourceEndMs)
        assertEquals(3, proposal.repeats)
        var allocated = 0
        val converted = CaptionEditorActions.fixedToFollow(before, proposal) { "new-${++allocated}" }
        assertEquals(1, allocated)
        assertTrue(converted.layers.captions.isEmpty())
        assertEquals(1, converted.parts.flatMap { it.clipCaptions }.map { it.id }.distinct().size)
        assertEquals(3, CaptionResolver.compile(converted).cues.size)
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.fixedToFollowPreview(before, 0, 0) }
    }

    @Test fun aBlendedCaptionRequiresChoosingBetweenItsTwoContainingOccurrences() {
        val before = edit(List(2) { part }, listOf(TimedCaption(2500, 2900, "Choose the source"))).copy(blend = true, fadeMs = 1000)
        val outgoing = CaptionEditorActions.fixedToFollowPreview(before, 0, 0)
        val incoming = CaptionEditorActions.fixedToFollowPreview(before, 0, 1)
        assertEquals(15_000L, outgoing.sourceStartMs)
        assertEquals(11_000L, incoming.sourceStartMs)
        val crossing = before.copy(layers = TimelineLayers(captions = listOf(TimedCaption(1500, 3500, "Crosses both"))))
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.fixedToFollowPreview(crossing, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.fixedToFollowPreview(crossing, 0, 1) }
    }

    @Test fun followConversionCanFreezeOneOrEveryOccurrenceWithoutDoubleRendering() {
        val before = edit(List(3) { part.copy(clipCaptions = listOf(cue)) })
        val all = CaptionEditorActions.followToFixed(before, cue.id, null)
        assertFalse(all.hasClipCaptions)
        assertEquals(listOf(1000L, 4000L, 7000L), all.layers.captions.map { it.startMs })
        assertEquals(3, CaptionResolver.compile(all).cues.size)
        val one = CaptionEditorActions.followToFixed(before, cue.id, 2)
        assertFalse(one.hasClipCaptions)
        assertEquals(listOf(TimedCaption(7000, 8000, cue.text)), one.layers.captions)
    }

    @Test fun conversionsRejectDormantOrSubMillisecondOccurrencesInsteadOfDroppingOrStretchingThem() {
        val dormant = edit(listOf(part.copy(start = 15_000, clipCaptions = listOf(cue))))
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.followToFixed(dormant, cue.id, null) }
        val tiny = cue.copy(sourceStartMs = 10_000, sourceEndMs = 10_001)
        val fast = edit(listOf(part.copy(speed = 16f, clipCaptions = listOf(tiny))))
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.followToFixed(fast, cue.id, null) }
        assertEquals(tiny, fast.parts.single().clipCaptions.single())
    }

    @Test fun authoredLimitsAndFixedConversionCapsFailBeforeGeneratingIdsOrMutatingTheEdit() {
        val cues = List(200) { cue.copy(id = "cue-$it", text = "Cue $it") }
        val before = edit(listOf(part.copy(clipCaptions = cues), EditPart(other, 0, 5000)))
        var allocated = 0
        assertThrows(IllegalArgumentException::class.java) {
            CaptionEditorActions.editClip(before, 1, listOf(CaptionEditorActions.Draft(null, 0, 1000, "201st"))) { "new-${++allocated}" }
        }
        assertEquals(0, allocated)
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.copyBlock(before, 0) { "copy-${++allocated}" } }
        assertEquals(0, allocated)
        assertEquals(200, before.parts.first().clipCaptions.size)
        val repeated = edit(List(99) { part.copy(clipCaptions = listOf(cue)) }, List(102) { TimedCaption(0, 100, "Fixed $it") })
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.followToFixed(repeated, cue.id, null) }
        assertTrue(repeated.hasClipCaptions)
    }

    @Test fun noOpAuthoringDoesNotAskForCueIdsAndNewCopyGetsOneIndependentIdAcrossRepeats() {
        val before = edit(List(3) { part.copy(clipCaptions = listOf(cue)) })
        val drafts = listOf(CaptionEditorActions.Draft(cue.id, cue.sourceStartMs, cue.sourceEndMs, cue.text))
        var allocated = 0
        assertSame(before, CaptionEditorActions.editClip(before, 0, drafts) { "id-${++allocated}" })
        assertEquals(0, allocated)
        val copied = CaptionEditorActions.copyBlock(before, 0) { "id-${++allocated}" }
        assertEquals(1, allocated)
        assertEquals(listOf(cue.id, "id-1"), TimelineMath.blocks(copied.parts).map { it.part.clipCaptions.single().id })
        assertEquals(listOf(3, 3), TimelineMath.blocks(copied.parts).map { it.repeat })
    }

    @Test fun largeDormantMillisecondAnchorsRoundTripExactlyWithoutRemintingOnSave() {
        val start = 9_000_000_000_000_001L
        val end = start + 3
        assertEquals(start, CaptionEditorActions.parseTimeMs(TimelineCaptionEditor.time(start)))
        val distant = source.copy(durationMs = end + 1000)
        val dormant = cue.copy(sourceStartMs = start, sourceEndMs = end)
        val shortPart = EditPart(distant, 0, 1000, clipCaptions = listOf(dormant))
        val before = edit(listOf(shortPart), listOf(TimedCaption(start, end, cue.text)))
        val draft = CaptionEditorActions.draft(shortPart, cue.id, CaptionEditorActions.signedTime(start), CaptionEditorActions.signedTime(end), cue.text)
        var allocated = 0
        assertSame(before, CaptionEditorActions.editClip(before, 0, listOf(draft)) { "id-${++allocated}" })
        assertEquals(0, allocated)
        assertEquals(before.layers.captions.single(), CaptionEditorActions.fixed(TimelineCaptionEditor.time(start), TimelineCaptionEditor.time(end), cue.text,
            before.layers.captions.single(), EditRenderPlan.compile(before)))
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.parseTimeMs("1.0001") }
        assertThrows(IllegalArgumentException::class.java) { CaptionEditorActions.parseTimeMs("9223372036854775807") }
    }

    @Test fun followOnlyEditsAreSearchableAndLayeredAndReviewSeparatesAuthoredFromOccurrences() {
        val before = edit(List(3) { part.copy(clipCaptions = listOf(cue)) })
        assertEquals(listOf(before), EditLibrary.show(listOf(before), "日本語 practice", EditLibrary.Sort.RECENT, EditLibrary.Filter.LAYERS))
        assertEquals(CaptionEditorActions.Counts(0, 1, 3, 0), CaptionEditorActions.counts(before))
        val fractional = before.copy(parts = List(99) { EditPart(source, 0, 1001, speed = 3f) })
        assertEquals(33_033L, TimelineCommands.duration(fractional))
        assertEquals(33_033L, EditLibrary.duration(fractional))
        assertEquals(33_033L, TimelineCaptionEditor.duration(fractional))
    }

    @Test fun fixedToFollowConfirmationIsOneHistoryStepAndCancelIsNoChange() {
        val a = open(edit(fixed = listOf(TimedCaption(4000, 5000, "Converted")))).get()
        val before = stored(a)
        fun confirmation(): AlertDialog {
            a.openCaptionOverview()
            view(latest(), "caption-overview:to-follow").performClick()
            choose(latest(), 0)
            choose(latest(), 0)
            return latest()
        }
        val cancelled = confirmation()
        cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(before, stored(a)); noUndo(a)
        save(confirmation())
        val converted = stored(a)
        assertTrue(converted.hasClipCaptions)
        assertTrue(converted.layers.captions.isEmpty())
        a.undoChange()
        assertEquals(before.parts, stored(a).parts)
        assertEquals(before.layers, stored(a).layers)
        noUndo(a)
    }
}
