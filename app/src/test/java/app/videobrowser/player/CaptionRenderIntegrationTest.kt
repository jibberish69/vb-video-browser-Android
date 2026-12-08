package app.videobrowser.player

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.*
import app.videobrowser.player.edits.*
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.PlayerActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(UnstableApi::class)
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptionRenderIntegrationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val source = VideoRef("content://fixture/caption", "Caption.mp4", 100, durationMs = 12_000, width = 640, height = 360)
    private val cue = ClipCaption("owned", 1200, 1800, "Follow this action")
    private fun edit() = Edit("caption-render", "Accepted cut", listOf(EditPart(source, 1000, 3000, clipCaptions = listOf(cue))),
        layers = TimelineLayers(captions = listOf(TimedCaption(100, 200, "Fixed"))))

    @Before fun setup() {
        Prefs.init(app)
        Store.resetForTest(); Privacy.resetForTest(); Exports.resetForTest()
        Store.init(app)
    }
    @After fun cleanup() {
        TimelineText.observer = null
        Exports.resetForTest(); Store.resetForTest(); Privacy.resetForTest()
    }

    @Test fun queueKeepsAcceptedCutsCaptionsLookAndOptionsAfterSavedEditChanges() {
        val original = Store.saveEdit(edit())
        val look = Look(turn = 90, mirror = true)
        Store.setLook(source, look)
        val options = ExportPlan.Options(720, ExportPlan.HIGH)
        assertTrue(Exports.start(app, original, options))
        val job = Exports.job(original.id)!!
        val frozen = job.render!!
        val changed = original.copy(parts = listOf(original.parts[0].copy(start = 2000, speed = 2f,
            clipCaptions = listOf(cue.copy(text = "Different")))), layers = TimelineLayers(title = "Changed"))
        Store.saveEdit(changed)
        Store.setLook(source, Look())
        assertEquals(original, frozen.edit)
        assertEquals(look, frozen.looks[source.key])
        assertEquals(options, job.options)
        assertEquals(original.parts, Exports.partsOf(job))
        assertTrue(Exports.rename(original.id, "New output filename"))
        assertEquals("New output filename", job.name)
        assertEquals("Accepted cut", frozen.edit.name)
        Exports.cancel(app, original.id)
        assertTrue(Exports.start(app, Store.edit(original.id)!!, options))
        assertEquals("Different", Exports.job(original.id)!!.render!!.edit.parts[0].clipCaptions.single().text)
    }

    @Test fun captureFreezesMutableCollectionsAndRelinkCannotChangeAnEdit() {
        val cues = mutableListOf(cue)
        val parts = mutableListOf(edit().parts[0].copy(clipCaptions = cues))
        val fixed = mutableListOf(TimedCaption(0, 100, "Fixed"))
        val looks = mutableMapOf(source.key to Look(mirror = true))
        val accepted = AcceptedRender.capture(edit().copy(parts = parts, layers = TimelineLayers(captions = fixed)), looks)
        cues.clear(); parts.clear(); fixed.clear(); looks.clear()
        assertEquals(cue, accepted.edit.parts.single().clipCaptions.single())
        assertEquals(1, accepted.edit.layers.captions.size)
        assertTrue(accepted.looks.getValue(source.key).mirror)
        val relocated = accepted.edit.parts.map { it.copy(video = source.copy(uri = "content://fixture/renewed")) }
        assertEquals(cue, accepted.withSourceReferences(relocated).edit.parts.single().clipCaptions.single())
        assertTrue(runCatching { accepted.withSourceReferences(relocated.map { it.copy(speed = 2f) }) }.isFailure)
    }

    @Test fun privateRelockAndLaterReclassificationRevokeTheCapturedJob() {
        val original = Store.saveEdit(edit())
        assertTrue(Exports.start(app, original))
        val job = Exports.job(original.id)!!
        assertNull(Exports.authorizationError(job, app))
        Store.setPrivate(listOf(source), true)
        assertNotNull(Exports.authorizationError(job, app))
        assertTrue(job.private)
        Privacy.unlock()
        assertNull(Exports.authorizationError(job, app))
        Privacy.lock()
        assertNotNull(Exports.authorizationError(job, app))
        Privacy.unlock(decoy = true)
        assertNotNull(Exports.authorizationError(job, app))
        assertEquals(cue, job.render!!.edit.parts.single().clipCaptions.single())
    }

    @Test fun serviceRejectsAQueuedSourceThatBecamePrivateWhileLockedBeforeReadingIt() {
        val original = Store.saveEdit(edit())
        assertTrue(Exports.start(app, original))
        val job = Exports.job(original.id)!!
        Store.setPrivate(listOf(source), true)
        val service = Robolectric.buildService(ExportService::class.java,
            Intent(app, ExportService::class.java).setAction(ExportService.ACTION_START))
        try {
            service.create().startCommand(0, 1)
            assertNull(Exports.current)
            assertEquals(0, Exports.active())
            assertTrue(Exports.last!!.private)
            assertEquals("Unlock the private area and queue this export again.", Exports.last!!.error)
            assertFalse(java.io.File(app.cacheDir, job.madeName).exists())
            assertEquals(original, Store.edit(original.id))
            assertEquals(cue, job.render!!.edit.parts.single().clipCaptions.single())
        } finally { service.destroy() }
    }

    @Test fun clipOnlyEditUsesCompositionAndCannotDropCaptionsThroughGifOrCopy() {
        val ownedOnly = Store.saveEdit(edit().copy(layers = TimelineLayers()))
        assertTrue(ownedOnly.hasLayers)
        assertFalse(ownedOnly.layers.active)
        assertFalse(Exports.start(app, ownedOnly, ExportPlan.Options(gif = true)))
        assertNull(Exports.job(ownedOnly.id))
        assertFalse(Copier.plan(app, ownedOnly.parts, 0).ok)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.editIntent(app, ownedOnly.id))
        val activity = controller.create().get()
        assertEquals(LayerPreviewActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        controller.destroy()
    }

    @Test fun textRendersOnceAboveVideoAndEachCompositionGetsFreshEffects() {
        val e = edit().copy(parts = List(2) { edit().parts[0] }, blend = true, fadeMs = 500)
        val accepted = AcceptedRender.capture(e)
        val a = Exporter(app).composition(accepted, 640 to 360)
        val b = Exporter(app).composition(accepted, 640 to 360)
        assertEquals(1, a.effects.videoEffects.count { it is OverlayEffect })
        assertTrue(a.sequences.flatMap { it.editedMediaItems }.none { item -> item.effects.videoEffects.any { it is OverlayEffect } })
        assertNotSame(a.effects.videoEffects.single(), b.effects.videoEffects.single())
    }

    @Test fun finiteMusicStopsAtTheUnroundedFractionalTimelineEndpoint() {
        val p = EditPart(source, 0, 1001, speed = 3f, clipCaptions = listOf(cue.copy(sourceStartMs = 100, sourceEndMs = 500)))
        val e = edit().copy(parts = List(99) { p }, layers = TimelineLayers(music = "content://fixture/music"))
        val accepted = AcceptedRender.capture(e)
        val composition = Exporter(app).composition(accepted, 640 to 360, mapOf(e.layers.music to 60_000L))
        val music = composition.sequences.last().editedMediaItems.single()
        assertEquals(33_032_934L, accepted.plan.totalUs)
        assertEquals(accepted.plan.totalUs, music.mediaItem.clippingConfiguration.endPositionUs)
        assertEquals(60_000_000L, music.durationUs)
    }

    @Test fun canvasQueriesMicrosecondsClearsOnBackwardSeekAndIncludesHeightInLayoutCache() {
        val e = edit().copy(layers = TimelineLayers())
        val accepted = AcceptedRender.capture(e)
        val overlay = TimelineText("", accepted.captions)
        val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun pixels() = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }.count { Color.alpha(it) > 0 }
        val observed = mutableListOf<Pair<Long, List<String>>>()
        TimelineText.observer = { t, ids -> observed += t to ids }
        overlay.onDraw(canvas, 199_999)
        assertEquals(0, pixels())
        overlay.onDraw(canvas, 200_000)
        assertTrue(pixels() > 0)
        assertEquals(listOf("owned"), observed.last().second)
        overlay.onDraw(canvas, 800_000)
        assertEquals(0, pixels())
        overlay.onDraw(canvas, 400_000)
        assertTrue(pixels() > 0)
        val field = TimelineText::class.java.getDeclaredField("captionLayout").apply { isAccessible = true }
        val oldLayout = field.get(overlay)
        val taller = Bitmap.createBitmap(640, 720, Bitmap.Config.ARGB_8888)
        overlay.onDraw(Canvas(taller), 400_000)
        assertNotSame(oldLayout, field.get(overlay))
        bitmap.recycle(); taller.recycle()
    }

    @Test fun overflowDiagnosticUsesTheSameFourLineRendererWithoutDeletingText() {
        val long = (1..8).joinToString("\n") { "Line $it" }
        val e = edit().copy(parts = listOf(edit().parts[0].copy(clipCaptions = listOf(cue.copy(text = long)))), layers = TimelineLayers())
        val accepted = AcceptedRender.capture(e)
        assertNotNull(CaptionLayout.diagnostic(accepted.plan, accepted.captions, 640, 360))
        assertEquals(long, accepted.edit.parts.single().clipCaptions.single().text)
    }

    @Test fun metadataLearnedAfterAcceptanceRejectsOutOfSourceAnchorsWithoutTrimmingThem() {
        val unknown = source.copy(durationMs = 0)
        val e = edit().copy(parts = listOf(EditPart(unknown, 0, 2000,
            clipCaptions = listOf(cue.copy(sourceEndMs = 4000)))))
        val accepted = AcceptedRender.capture(e)
        assertTrue(runCatching { accepted.validateSourceDurations(mapOf(unknown.uri to 3000L)) }.isFailure)
        assertEquals(4000L, accepted.edit.parts.single().clipCaptions.single().sourceEndMs)
        accepted.validateSourceDurations(mapOf(unknown.uri to 5000L))
    }
}
