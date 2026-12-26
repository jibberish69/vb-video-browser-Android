package app.videobrowser.player

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.ExportService
import app.videobrowser.player.edits.Exports
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 🔔 A save asked for from a PC's private area says nothing private on the phone, not even that it is one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JobsNotificationTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: JobsRig
    private val hid = VideoRef("content://media/external/video/media/3", "Secret.mp4", 3000, 9_000, 1920, 1080, "Camera")

    @Before fun setUp() {
        rig = JobsRig(tmp.root, mutableListOf(hid))
        Store.touch(hid); Store.setPrivate(listOf(hid), true)
        Store.saveEdit(Edit("prvedit1", "Hidden bits", listOf(EditPart(hid, 0, 2000))))
    }
    @After fun tearDown() = rig.stop()

    private fun said(n: Notification) = "${n.extras.getCharSequence(Notification.EXTRA_TITLE)}|${n.extras.getCharSequence(Notification.EXTRA_TEXT)}"
    private fun shown() = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>().getSystemService(NotificationManager::class.java)).allNotifications

    /** The service with [job] under way (what it shows first), and then whatever it shows when the job ends in an error. */
    private fun notes(job: Exports.Job): Pair<Notification, List<Notification>> {
        Exports.current = job
        val c = Robolectric.buildService(ExportService::class.java, Intent()).create()
        val s = c.get()
        // Under way: nothing else is started, and nothing is really made.
        ExportService::class.java.getDeclaredField("working").apply { isAccessible = true }.setBoolean(s, true)
        s.onStartCommand(Intent(), 0, 1)
        val going = shadowOf(s).lastForegroundNotification
        Exports.current = job
        ExportService::class.java.declaredMethods.first { it.name == "rejectAccess" }.apply { isAccessible = true }.invoke(s, job, "gone")
        return going to shown().filter { it !== going }
    }

    @Test fun aSaveFromAPcsPrivateAreaIsNamedNowhere() {
        rig.open(PinKind.REAL)
        val r = rig.post("/v1/jobs", JSONObject().put("v", 1).put("area", "private").put("kind", "edit").put("editId", "prvedit1"))
        assertEquals(r.text, 201, r.code)
        val (going, after) = notes(Exports.next()!!)
        assertFalse(said(going), Regex("(?i)private|hidden|secret").containsMatchIn(said(going)))
        assertTrue(said(going), "Saving edits as videos" in said(going))
        assertEquals(Notification.VISIBILITY_PRIVATE, going.visibility)
        assertFalse("a tap opens nothing private", "PrivateActivity" in "${shadowOf(going.contentIntent).savedIntent.component}")
        assertEquals(emptyList<String>(), after.map(::said))
    }

    @Test fun thePhonesOwnPrivateSaveSaysWhatItAlwaysDid() {
        val e = Store.edit("prvedit1")!!
        val (going, after) = notes(Exports.Job(e.id, e.name, true, app.videobrowser.player.player.ExportPlan.Options()).apply { parts = e.parts })
        assertTrue(said(going), "private" in said(going))
        assertEquals(Notification.VISIBILITY_SECRET, going.visibility)
        assertTrue(after.any { "private" in said(it) })
    }
}
