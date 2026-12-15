package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** ⏯ The player picks up where it stopped, and the wall waits for the library instead of saying "no clips". */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class PlayerAndWallTest {
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val lib = """{"area":"public","rev":"r1","videos":[{"mid":"$mid","name":"v.mp4","durationMs":60000,
        "clips":[{"id":"c1","start":1000,"end":5000,"name":"","on":true}]}]}"""

    @After fun tearDown() = TvSession.clear()

    private fun phone() = FakePhone { r ->
        if (r.path.startsWith("/v1/library")) FakePhone.Response(200, lib) else FakePhone.Response(404, """{"error":{"code":"not_found"}}""")
    }

    private fun link(p: FakePhone) = TvSession.use(PhoneLink(TvIdentity.software(), p.phone(), FakePhone.loopbackOk))

    private fun playerIntent() = Intent(ApplicationProvider.getApplicationContext(), PlayerActivity::class.java)
        .putExtra(PlayerActivity.MID, mid).putExtra(PlayerActivity.START, -1L).putExtra(PlayerActivity.END, -1L)

    @Test fun playerResumesAfterStopAndRecreation() = phone().use { p ->
        link(p)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, playerIntent()).setup()
        val activity = controller.get()
        activity.player!!.seekTo(25_000)
        activity.player!!.playWhenReady = false

        // Home and back: a new player, at the same place, still paused.
        controller.pause().stop().restart().start().resume()
        assertEquals(25_000, activity.player!!.currentPosition)
        assertFalse(activity.player!!.playWhenReady)

        // Ended by Android meanwhile: the saved state carries the position (a number, nothing else).
        val saved = Bundle()
        controller.saveInstanceState(saved)
        controller.pause().stop().destroy()
        val again = Robolectric.buildActivity(PlayerActivity::class.java, playerIntent()).setup(saved).get()
        assertEquals(25_000, again.player!!.currentPosition)
    }

    @Test fun wallOpenedBeforeTheLibraryWaitsForIt() = phone().use { p ->
        link(p)
        val wall = Robolectric.buildActivity(WallActivity::class.java).setup().get()
        val osd = wall.findViewById<TextView>(R.id.osd)

        val until = System.currentTimeMillis() + 10_000
        val tiles = wall.findViewById<LinearLayout>(R.id.tiles)
        while (tiles.childCount == 0 && System.currentTimeMillis() < until) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue(osd.text.toString(), tiles.childCount > 0)
        assertNotEquals("No public clips yet. Save some clips on the phone first.", osd.text.toString())
    }
}
