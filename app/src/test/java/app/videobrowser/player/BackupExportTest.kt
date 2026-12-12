package app.videobrowser.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.ui.ManualBackup
import app.videobrowser.player.ui.SettingsActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * 💾 Settings → Backup → Save a backup, the way the phone runs it: the file Android's picker
 * made, then what VB Player writes into it. Stand-in videos, clips, marks, a playlist and a
 * saved multi-part timeline; never anyone's real vault.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupExportTest {
    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun ref(i: Int, private: Boolean = false) = VideoRef(
        uri = if (private) "file:///data/user/0/app.videobrowser.player/files/private-videos/p$i.mp4" else "content://media/external/video/media/$i",
        name = (if (private) "Private $i" else "Public $i") + ".mp4", size = 10_000_000L + i, durationMs = 60_000, width = 1920, height = 1080,
    )

    @Before fun setUp() {
        Store.resetForTest(); Store.init(app); Prefs.init(app); Privacy.resetForTest()
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
    }

    @After fun tearDown() { Store.resetForTest(); Privacy.resetForTest() }

    private fun idle() = repeat(20) { shadowOf(Looper.getMainLooper()).idle() }

    /** Await each background operation, then deliver its result on the UI thread. */
    private fun drain(a: SettingsActivity) {
        val task = ViewModelProvider(a)[ManualBackup::class.java]
        repeat(5) {
            idle()
            if (!task.busy) return
            task.awaitForTest()
        }
        error("The backup operation did not finish")
    }

    /** The work to save: private and public clips (with a zoom), marks, a playlist and a timeline from two videos. */
    private fun seed() {
        val p1 = ref(1, private = true); val p2 = ref(2, private = true); val pub = ref(3)
        Store.setPrivate(listOf(p1, p2), true)
        Store.addClip(p1, 5_000, 9_000, 1, 4, Zoom(2f, 0.4f, 0.5f))
        Store.addClip(p2, 20_000, 26_000, 1, 0, null)
        Store.addClip(pub, 1_000, 3_000, 1, 0, null)
        Store.addMark(p1, 12_000); Store.addMark(pub, 2_000)
        Store.newPlaylist("Favs", listOf(p1, p2), private = true)
        Store.saveEdit(Edit(Store.newEditId(), "Timeline", listOf(EditPart(p1, 5_000, 9_000), EditPart(p2, 20_000, 26_000), EditPart(p1, 40_000, 50_000))))
    }

    /** Taps 💾 Save a backup, answers the picker with a new empty file (as Android makes it), returns what's in it. */
    private fun save(a: SettingsActivity): File {
        val out = File(app.cacheDir, "VB Player backup.json").apply { delete(); createNewFile() }
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        val asked = shadowOf(a).nextStartedActivityForResult
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out)))
        drain(a)
        return out
    }

    private fun settings() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get().also { idle() }

    private fun dialogText(): String {
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val v = d.window!!.decorView
        fun all(x: android.view.View): List<android.view.View> = listOf(x) + if (x is android.view.ViewGroup) (0 until x.childCount).flatMap { all(x.getChildAt(it)) } else emptyList()
        return all(v).filterIsInstance<android.widget.TextView>().joinToString(" ") { it.text.toString() }
    }

    /** The file as the newer app would read it: restored into an empty VB Player. */
    private fun restoreIntoEmpty(text: String): Store.BackupCount {
        Store.resetForTest(); File(app.filesDir, "videos.json").delete(); Store.init(app)
        return Store.restore(text)!!
    }

    @Test fun noPickerForAnEmptyPublicSelection() {
        Store.setPrivate(listOf(ref(1, private = true)), true)
        Privacy.setPin("2468")
        val a = settings()
        a.window.decorView.findNamed("settings:backup")!!.performClick(); idle()
        val prompt = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        prompt.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); drain(a)
        assertTrue(dialogText(), dialogText().contains("no videos, timelines or playlists"))
        assertNull(shadowOf(a).nextStartedActivityForResult)
    }

    @Test fun onePickerForRepeatedTapsAndNoStaleDataIfSelectionChanges() {
        val v = ref(8)
        Store.addMark(v, 2_000)
        val a = settings()
        val button = a.window.decorView.findNamed("settings:backup")!!
        button.performClick(); button.performClick(); drain(a)
        val asked = shadowOf(a).nextStartedActivityForResult
        assertNull(shadowOf(a).nextStartedActivityForResult)
        Store.setPrivate(listOf(v), true)
        val out = File(app.cacheDir, "changed.json").apply { delete(); createNewFile() }
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out)))
        drain(a)
        assertTrue(dialogText(), dialogText().contains("no videos, timelines or playlists"))
        assertEquals(0L, out.length())
    }

    @Test fun everythingIsSavedWhileUnlockedAndRestoresWhole() {
        seed()
        Privacy.setPin("2468"); Privacy.unlock()
        val f = save(settings())
        assertTrue(dialogText(), dialogText().contains("The saved file matches the checked records"))
        assertTrue(dialogText(), dialogText().contains("3 videos (2 private), 3 clips, 2 marks, 1 timeline and 1 playlist"))
        // Kept for checking against newer versions' restore (stand-in data only).
        f.copyTo(File(System.getProperty("user.dir"), "build/backup-sample.json"), overwrite = true)
        val got = restoreIntoEmpty(f.readText())
        assertEquals(3, got.videos); assertEquals(1, got.edits); assertEquals(1, got.playlists)
        assertTrue(Store.isPrivate(ref(1, true).key))
        assertEquals(2, Store.clips(ref(1, true).key).size + Store.clips(ref(2, true).key).size)
        assertEquals(listOf(12_000L), Store.get(ref(1, true).key)!!.marks.toList())
        assertEquals(3, Store.edits(true).single().parts.size)
    }

    @Test fun aTimelineWhoseVideoNowMeasuresShorterIsMendedNotLost() {
        seed()
        val p1 = ref(1, private = true)
        // The video as recorded now (read again, renamed or moved): shorter than the timeline's last part.
        val renamed = p1.copy(name = "Private 1 renamed.mp4", durationMs = 45_000)
        Store.relocate(p1, renamed, private = true)
        idle()
        // The phone's own saved data is written again (4.16.0 stopped saving here).
        Store.flush(); Store.awaitWritesForTest(); idle()
        assertTrue(File(app.filesDir, "videos.json").readText().contains("Private 1 renamed"))
        // Mended by raising the recorded length to the part's end; the parts themselves are as they were.
        assertEquals(50_000L, Store.edits(true).single().parts.last().video.durationMs)
        Privacy.setPin("2468"); Privacy.unlock()
        val f = save(settings())
        assertTrue(f.length() > 0)
        assertTrue(dialogText(), dialogText().contains("The saved file matches the checked records"))
        val e = Store.Codec.decodeEdits(f.readText()).single()
        assertEquals(listOf(5_000L to 9_000L, 20_000L to 26_000L, 40_000L to 50_000L), e.parts.map { it.start to it.end })
        assertEquals(1, restoreIntoEmpty(f.readText()).edits)
    }

    @Test fun lockedPrivateAreaIsAskedForNotSilentlyLeftOut() {
        seed()
        Privacy.setPin("2468")
        Privacy.unlock(); Privacy.lock()
        val a = settings()
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        assertTrue(dialogText(), dialogText().contains("Include the private area?"))
        // Saved without it: the report says so.
        (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); drain(a)
        val out = File(app.cacheDir, "public.json").apply { delete(); createNewFile() }
        val asked = shadowOf(a).nextStartedActivityForResult
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out))); drain(a)
        assertTrue(dialogText(), dialogText().contains("Private records were excluded"))
        assertEquals(false, out.readText().contains("Private 1"))
    }

    @Test fun aLockWhileThePickerIsOpenIsHonouredAndTheBackupUnlockEnds() {
        seed()
        Privacy.setPin("2468"); Privacy.unlock()
        val a = settings()
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        val asked = shadowOf(a).nextStartedActivityForResult
        // The screen goes off while the picker is open.
        Privacy.lock()
        val out = File(app.cacheDir, "locked-meanwhile.json").apply { delete(); createNewFile() }
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out))); drain(a)
        assertTrue(dialogText(), dialogText().contains("The private area locked"))
        (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); drain(a)
        assertEquals("nothing private written without unlocking again", false, out.readText().contains("Private 1"))
        assertTrue(out.length() > 0)
    }

    @Test fun anUnlockForTheBackupIsClosedWhenItsDone() {
        seed()
        Privacy.setPin("2468")
        val a = settings()
        // As "Unlock and include it" does once the PIN is right.
        Privacy.unlock()
        val f = a.javaClass.getDeclaredField("unlockedForBackup").apply { isAccessible = true }
        f.setBoolean(a, true)
        a.javaClass.getDeclaredField("backupPrivate").apply { isAccessible = true }.setBoolean(a, true)
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        val asked = shadowOf(a).nextStartedActivityForResult
        val out = File(app.cacheDir, "with-private.json").apply { delete(); createNewFile() }
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out))); drain(a)
        assertTrue(out.readText().contains("Private 1"))
        assertEquals("locked again after the backup", false, Privacy.unlocked)
    }

    @Test fun aBackupUnlockSurvivesTurningThePhoneWhileThePickerIsOpen() {
        seed()
        Privacy.setPin("2468")
        val c = Robolectric.buildActivity(SettingsActivity::class.java).setup(); idle()
        val a = c.get()
        Privacy.unlock()
        a.javaClass.getDeclaredField("unlockedForBackup").apply { isAccessible = true }.setBoolean(a, true)
        a.javaClass.getDeclaredField("backupPrivate").apply { isAccessible = true }.setBoolean(a, true)
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        // Turned sideways with the picker open; then the picker is cancelled.
        val b = c.recreate().get(); idle()
        assertEquals(true, b.javaClass.getDeclaredField("unlockedForBackup").apply { isAccessible = true }.getBoolean(b))
        b.javaClass.getDeclaredMethod("endBackupUnlock").apply { isAccessible = true }.invoke(b)
        assertEquals("locked again", false, Privacy.unlocked)
    }

    @Test fun aLongStayAwayInThePickerLocksTheBackupUnlock() {
        seed()
        Privacy.setPin("2468")
        val c = Robolectric.buildActivity(SettingsActivity::class.java).setup(); idle()
        val a = c.get()
        Privacy.unlock()
        a.javaClass.getDeclaredField("unlockedForBackup").apply { isAccessible = true }.setBoolean(a, true)
        a.javaClass.getDeclaredField("backupPrivate").apply { isAccessible = true }.setBoolean(a, true)
        a.window.decorView.findNamed("settings:backup")!!.performClick(); drain(a)
        val asked = shadowOf(a).nextStartedActivityForResult
        // The picker covers Settings; Home is pressed and the phone left on, for longer than a system screen is allowed.
        c.pause().stop()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(Privacy.SYSTEM_SCREEN_MS + 1_000))
        assertEquals("The timer locks it even if the picker never returns", false, Privacy.unlocked)
        c.start().resume()
        val out = File(app.cacheDir, "late.json").apply { delete(); createNewFile() }
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(out))); drain(a)
        assertEquals(false, Privacy.unlocked)
        assertTrue(dialogText(), dialogText().contains("The private area locked"))
        assertEquals(0L, out.length())
    }
}
