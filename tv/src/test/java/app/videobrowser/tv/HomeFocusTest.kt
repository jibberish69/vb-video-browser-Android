package app.videobrowser.tv

import android.view.View
import android.widget.Button
import androidx.recyclerview.widget.RecyclerView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import android.view.WindowManager

/** 🎯 The Videos grid moves with the remote: right goes to the next card, down a row below. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class HomeFocusTest {
    @After fun tearDown() = TvSession.clear()

    @Test fun gridFocusOrderAndPrivateIsOff() {
        TvSession.library = TvLibrary("r", (0 until 12).map { i ->
            TvVideo("A".repeat(21) + "ABCDEFGHIJKL"[i], "v$i.mp4", 1000L * i, 1920, 1080, emptyList())
        })
        val activity = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val grid = activity.findViewById<RecyclerView>(R.id.videos)
        grid.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        grid.layout(0, 0, 1920, 800)
        fun card(i: Int) = grid.findViewHolderForAdapterPosition(i)!!.itemView

        assertSame(card(1), card(0).focusSearch(View.FOCUS_RIGHT))
        assertSame(card(HomeActivity.COLUMNS), card(0).focusSearch(View.FOCUS_DOWN))
        assertSame(card(HomeActivity.COLUMNS + 2), card(2).focusSearch(View.FOCUS_DOWN))
        assertSame(card(3), card(4).focusSearch(View.FOCUS_LEFT))

        val priv = activity.findViewById<Button>(R.id.private_area)
        assertFalse(priv.isEnabled)
        assertFalse(priv.isFocusable)
        assertEquals(WindowManager.LayoutParams.FLAG_SECURE, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }

    @Test fun forgetPhoneTakesASecondOk() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        PairedPhone.save(context, PairedPhone("ab".repeat(32), "VB-TEST", "192.168.1.20", 39418))
        TvSession.library = TvLibrary("r", emptyList())
        val activity = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        val forget = activity.findViewById<Button>(R.id.forget)

        forget.performClick()
        assertTrue(activity.forgetArmed)
        assertEquals(activity.getString(R.string.tab_forget_confirm), forget.text.toString())
        assertNotNull(PairedPhone.load(context))
        assertFalse(activity.isFinishing)

        // Moving away, or waiting, puts it back: the next OK only arms it again.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(HomeActivity.FORGET_WINDOW_MS + 1))
        assertFalse(activity.forgetArmed)
        assertEquals(activity.getString(R.string.tab_forget), forget.text.toString())
        forget.performClick()
        assertNotNull(PairedPhone.load(context))

        forget.performClick()
        assertNull(PairedPhone.load(context))
        assertTrue(activity.isFinishing)
    }

    @Test fun backOutOfHomeDropsTheLibrary() {
        TvSession.library = TvLibrary("r", emptyList())
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        controller.get().finish()
        controller.pause().stop().destroy()
        assertNull(TvSession.library)
    }
}
