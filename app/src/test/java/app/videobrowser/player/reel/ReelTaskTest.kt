package app.videobrowser.player.reel

import android.app.Notification
import android.app.NotificationManager
import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.FoundMath
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightRunner
import app.videobrowser.player.jobs.NightState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.time.LocalDateTime

/** 🌙 The week's reel (docs/ROADMAP-5.md §11.1, §11.4, §11.5, §11.7). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReelTaskTest {
    private val app get() = ReelRig.app
    private val sunday = ReelRig.ms(LocalDateTime.of(2026, 12, 20, 23, 0))
    private val day = 24 * 60 * 60_000L

    @Before fun setUp() {
        ReelRig.setUp()
        ReelTask.clock = { sunday }
        ReelSettings.setSong(app, ReelRig.SONG, "Summer hit")
        ReelSettings.setLength(app, 30_000)
    }
    @After fun tearDown() = ReelRig.tearDown()

    private fun run(stop: () -> Boolean = { false }) = ReelRig.off { ReelTask.run(app, stop) }
    private fun three() = (1..3).map { ReelRig.video("v$it.mp4", sunday - it * day) }
    private fun reel(): Edit? = Store.edit("reel-2026-12-14")
    private fun notes(): List<Notification> = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Test fun itIsAQuietJobTask() {
        assertEquals("reel", ReelTask.id)
        assertEquals(setOf(Need.CHARGING, Need.IDLE), ReelTask.needs)
        assertEquals(NightRunner.QUIET, NightRunner.jobFor(ReelTask))
    }

    @Test fun theWeeksReelIsAnOrdinaryEditCutOnTheSongsBeats() {
        val vs = three()
        val before = vs.map { Store.clips(it.key) }
        assertTrue(ReelTask.due(app, sunday))
        assertFalse(run())
        val e = reel()!!
        assertEquals("🎵 Best of 14–20 Dec", e.name)
        assertEquals(vs.map { it.key }.toSet(), e.parts.map { it.video.key }.toSet())
        assertEquals(ReelRig.SONG, e.layers.music); assertEquals(1f, e.layers.musicVolume)
        assertTrue(e.parts.all { it.volume == 0f }); assertEquals(0L, e.fadeMs); assertFalse(e.blend)
        assertTrue("saving it makes the picture anew", ReelMath.isReel(e) && e.hasLayers)
        // The song's beats: 0.2 s, then every 0.5 s; bars every 2 s.
        val cuts = e.parts.runningFold(0L) { a, p -> a + p.length }.drop(1)
        cuts.forEach { assertEquals("a cut at $it, on a bar", 0.0, ((it - 200 + 1_000) % 2_000 - 1_000).toDouble(), 20.0) }
        assertEquals("the clips are as they were", before, vs.map { Store.clips(it.key) })
        assertFalse(Store.isPrivateEdit(e))
        // It survives being written and read, as any edit does.
        assertEquals(e.parts, Store.Codec.decodeEdits(Store.backup(withPrivate = false).text).single { it.id == e.id }.parts)

        val n = notes().single()
        assertEquals("Your week's reel is ready", n.extras.getString(Notification.EXTRA_TITLE))
        assertFalse("${n.extras}", listOf("v1", "v2", "v3", "Summer", "Best of").any { it in n.extras.getCharSequence(Notification.EXTRA_TEXT).toString() })
        assertNull(NightState.status(app, "reel"))
    }

    @Test fun onlyOnSundayNightAndOncePerWeek() {
        three()
        for (t in listOf(sunday - 6 * 60 * 60_000L, sunday - day, sunday + 12 * 60 * 60_000L)) {
            ReelTask.clock = { t }
            assertFalse(ReelTask.due(app, t)); assertFalse(run()); assertNull(reel())
        }
        ReelTask.clock = { sunday }
        assertFalse(run())
        assertFalse(ReelTask.due(app, sunday)); assertFalse(ReelTask.due(app, sunday + 4 * 60 * 60_000L))
        // The owner deletes it: it isn't made again that week.
        Store.deleteEdit(reel()!!.id)
        run(); assertNull(reel())
        assertTrue("next week's", ReelTask.due(app, sunday + 7 * day))
        // Already there (restored from a backup, say): never written over.
        ReelRig.setUp(); ReelTask.clock = { sunday }; ReelSettings.setSong(app, ReelRig.SONG, "x"); three()
        Store.saveEdit(Edit("reel-2026-12-14", "mine", listOf(EditPart(ReelRig.video("own.mp4", 0), 0, 1_000))))
        run()
        assertEquals("mine", reel()!!.name)
        assertFalse(ReelTask.due(app, sunday))
    }

    @Test fun offOrWithoutASongThereIsNothingToDo() {
        three()
        ReelSettings.setOn(app, false)
        assertFalse(ReelTask.due(app, sunday)); assertFalse(run()); assertNull(reel())
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        assertFalse(ReelTask.due(app, sunday))
        ReelSettings.setOn(app, true)
        assertFalse("nothing to turn on before a song is picked", ReelSettings.on(app))
    }

    @Test fun onlyTheWeeksBestPublicClipsOnThisPhone() {
        val good = three()
        val hidden = ReelRig.video("secret.mp4", sunday - day, private = true)
        val pc = ReelRig.video("pc.mp4", sunday - day, uri = "vbstore:" + "ab".repeat(16))
        val link = ReelRig.video("link.mp4", sunday - day, uri = "http://pc/link.mp4")
        val gone = ReelRig.video("gone.mp4", sunday - day).also { ReelRig.files.remove(it.uri) }
        val dull = ReelRig.video("dull.mp4", sunday - day, stars = 3)
        val old = ReelRig.video("old.mp4", sunday - 8 * day)
        val played = ReelRig.video("played.mp4", sunday - 80 * day).also { Store.get(it.key)!!.last = sunday - day }
        val liked = ReelRig.video("liked.mp4", sunday - day, stars = 0)
        val leftOut = ReelRig.video("work.mp4", sunday - day).also { v -> Store.get(v.key)!!.let { it.ref = it.ref.copy(folder = "Work") } }
        Prefs.hiddenFolders = setOf("Work")
        val main = ReelRig.video("main.mp4", sunday - day, stars = 0).also { Store.updateClip(it.key, Store.clips(it.key)[0].copy(name = "Main part", rating = 5)) }
        Prefs.foundVerdicts = FoundMath.encode(listOf(FoundMath.Verdict(liked.key, 9_000, 17_000, CatalogMath.Kind.values()[0], true, emptyList()),
            FoundMath.Verdict(dull.key, 9_000, 17_000, CatalogMath.Kind.values()[0], false, emptyList())))
        assertFalse(run())
        assertEquals((good + played + liked).map { it.name }.toSet(), reel()!!.parts.map { it.video.name }.toSet())
        for (v in listOf(hidden, pc, link, gone, dull, old, leftOut, main)) assertFalse(v.name, reel()!!.parts.any { it.video.key == v.key })
    }

    @Test fun privateClipsNeitherShowNorCount() {
        repeat(2) { ReelRig.video("v$it.mp4", sunday - day) }
        ReelRig.video("secret.mp4", sunday - day, private = true)
        for (open in listOf(false, true)) {
            if (open) Privacy.unlock()
            ShadowLog.reset()
            assertEquals("never even looked at", setOf("v0.mp4", "v1.mp4"), ReelTask.choose(app, sunday).map { Store.get(it.key)!!.ref.name }.toSet())
            assertFalse(run())
            assertTrue(Store.edits(Store.Viewer(private = false, decoy = false)).isEmpty() && Store.edits(Store.Viewer(private = true, decoy = false)).isEmpty())
            assertTrue(notes().isEmpty()); assertNull(NightState.status(app, "reel"))
            assertFalse(ShadowLog.getLogs().any { "secret" in "${it.msg}${it.throwable}" })
        }
    }

    @Test fun oneHiddenWhileTheSongIsListenedToIsLeftOut() {
        val vs = three() + ReelRig.video("v4.mp4", sunday - day)
        AudioDecode.listen = { _, _, out, _ ->
            Store.setPrivate(listOf(vs[0]), true)
            Sounds().drums(120.0, 40.0).samples.let { out.feed(it, it.size) }
        }
        assertFalse(run())
        assertEquals(vs.drop(1).map { it.key }.toSet(), reel()!!.parts.map { it.video.key }.toSet())
        assertFalse(Store.isPrivateEdit(reel()!!))
    }

    @Test fun fewerThanThreeClipsMakeNoReelAndNoWord() {
        repeat(2) { ReelRig.video("v$it.mp4", sunday - day) }
        // Too short for two beats: not one of three either.
        ReelRig.video("blink.mp4", sunday - day, ms = 600)
        assertFalse(run())
        assertNull(reel()); assertTrue(notes().isEmpty())
        // One more later that night: made then.
        ReelRig.video("v3.mp4", sunday - day)
        assertTrue(ReelTask.due(app, sunday)); run(); assertNotNull(reel())
    }

    @Test fun aSongThatCantBeUsedWaits() {
        three()
        ReelRig.files[ReelRig.SONG] = ReelRig.file("song", "not a song".toByteArray())
        AudioDecode.listen = { _, _, _, _ -> throw java.io.IOException("protected") }
        assertFalse(run())
        assertNull(reel()); assertTrue(notes().isEmpty())
        assertEquals("This song can't be used", NightState.status(app, "reel"))
        assertTrue(ReelTask.due(app, sunday))
        // Another picked: the word goes, and the reel is made.
        AudioDecode.listen = null
        ReelRig.files["content://reel.test/b"] = ReelRig.file("other", Sounds.wav(Sounds().clicks(100.0, 40.0).samples))
        ReelSettings.setSong(app, "content://reel.test/b", "b")
        assertNull(NightState.status(app, "reel"))
        run(); assertEquals("content://reel.test/b", reel()!!.layers.music)
    }

    @Test fun aSongWithNoBeatIsCutEveryTwoSecondsAndSaysSo() {
        three()
        ReelRig.files[ReelRig.SONG] = ReelRig.file("song", Sounds.wav(Sounds(4).loose(40.0)))
        run()
        assertTrue(reel()!!.parts.all { it.length == 2_000L })
        assertEquals("No clear beat; cut every 2 s", NightState.status(app, "reel"))
        assertEquals("Your week's reel is ready", notes().single().extras.getString(Notification.EXTRA_TITLE))
    }

    @Test fun stoppedHalfWayItGoesOnNextTime() {
        three()
        var asked = 0
        assertTrue(run { ++asked > 8 })
        assertNull(reel()); assertTrue(ReelTask.due(app, sunday))
        assertFalse(run()); assertNotNull(reel())
    }

    @Test fun theSongsBeatsAreKeptUnderNoNameAndUsedAgain() {
        three(); run()
        val kept = File(app.filesDir, "beats").listFiles()!!.single()
        assertTrue(kept.name, Regex("[0-9a-f]{64}\\.txt").matches(kept.name))
        assertFalse("Summer" in kept.readText())
        AudioDecode.listen = { _, _, _, _ -> error("listened to again") }
        assertTrue(ReelRig.off { AudioDecode.track(app, ReelRig.SONG, keep = true) { false } } is AudioDecode.Answer.Found)
        // Spoiled: listened to again rather than believed.
        kept.writeText("vb-beats-1\nrubbish")
        assertTrue(ReelRig.off { AudioDecode.track(app, ReelRig.SONG, keep = true) { false } } is AudioDecode.Answer.Unusable)
        kept.delete(); AudioDecode.listen = null
        ReelRig.off { AudioDecode.track(app, ReelRig.SONG, keep = false) { false } }
        assertTrue("a private reel's song leaves nothing", File(app.filesDir, "beats").listFiles()!!.isEmpty())
    }

    @Test fun aClipPastItsVideosKnownLengthIsNoReasonToRefuseTheReel() {
        val vs = three()
        Store.get(vs[0].key)!!.let { it.ref = it.ref.copy(durationMs = 12_000) }
        run()
        assertTrue(reel()!!.parts.any { it.video.key == vs[0].key && it.end <= it.video.durationMs })
    }

    /* ---------- by hand ---------- */

    private val beat = BeatMath.find(Sounds().drums(120.0, 40.0).samples)
    private fun chosen(v: VideoRef, private: Boolean) = ReelMaker.Chosen(v.key, Store.clips(v.key)[0].id, private)
    private fun save(cs: List<ReelMaker.Chosen>, private: Boolean) =
        ReelMaker.save(app, cs, beat, 30_000, ReelRig.SONG, "r", "n", privateToo = private)

    @Test fun aPrivateReelIsMadeOnlyWhileTheRealAreaIsOpen() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        val cs = listOf(chosen(secret, true))
        assertEquals(ReelMaker.Outcome.Locked, save(cs, true))
        Privacy.unlock(decoy = true)
        assertEquals(ReelMaker.Outcome.Locked, save(cs, true))
        Privacy.lock(); Privacy.unlock()
        assertEquals("asked for on a public screen", ReelMaker.Outcome.Locked, save(cs, false))
        val made = save(cs, true) as ReelMaker.Outcome.Made
        assertTrue(made.private)
        assertTrue(Store.edits(Store.Viewer(private = false, decoy = false)).isEmpty())
    }

    @Test fun aClipThatChangedSidesMeanwhileIsLeftOut() {
        val a = ReelRig.video("a.mp4", 0); val b = ReelRig.video("b.mp4", 0); val secret = ReelRig.video("secret.mp4", 0, private = true)
        val public = listOf(chosen(a, false), chosen(b, false)); val private = listOf(chosen(secret, true))
        Privacy.unlock()
        Store.setPrivate(listOf(a), true)
        assertEquals(listOf("b.mp4"), (save(public, false) as ReelMaker.Outcome.Made).edit.parts.map { it.video.name })
        // No longer private (or deleted and forgotten): the reel would have been for everyone to see.
        Store.setPrivate(listOf(secret), false)
        assertEquals(ReelMaker.Outcome.TooFew, save(private, true))
        Store.deleteClip(b.key, Store.clips(b.key)[0].id)
        assertEquals(ReelMaker.Outcome.TooFew, save(listOf(public[1]), false))
    }

    @Test fun aHiddenVideoIsNoSongForAPublicReel() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        assertFalse(ReelMaker.songAllowed(app, secret.uri))
        assertFalse(ReelMaker.songAllowed(app, "file:///x.mp3"))
        assertTrue(ReelMaker.songAllowed(app, ReelRig.SONG))
        val a = ReelRig.video("a.mp4", 0)
        assertTrue(ReelMaker.save(app, listOf(chosen(a, false)), beat, 30_000, secret.uri, "r", "n", false) is ReelMaker.Outcome.Refused)
        assertNull(Store.edit("r"))
    }

    @Test fun whatSettingsSaysIsTheSameWithAndWithoutPrivateVideos() {
        three(); val before = ReelSettings.hint(app)
        ReelRig.video("secret.mp4", sunday, private = true); Privacy.unlock()
        assertEquals(before, ReelSettings.hint(app))
        assertEquals("On Sunday night while charging: 30 s, to Summer hit.", before)
    }
}
