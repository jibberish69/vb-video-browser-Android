package app.videobrowser.player

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.LibraryBackupInput
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.SettingsActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryRecoveryTest {
    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val ref = VideoRef("content://videos/1", "Study.mp4", 123456, 36000)

    @Before fun setUp() {
        Store.resetForTest()
        File(app.filesDir, "videos.json").delete()
        Store.init(app)
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true)
            .putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        Privacy.resetForTest()
    }

    @After fun tearDown() { Store.resetForTest(); Privacy.resetForTest() }

    private fun rejects(contents: ByteArray, expected: String) {
        val e = assertThrows(LibraryBackupInput.Problem::class.java) {
            LibraryBackupInput.read(contents.inputStream())
        }
        assertTrue(e.hint, e.hint.contains(expected, ignoreCase = true))
    }

    @Test fun identifiesEmptyFilesKeysMediaAndArchivesWithoutEchoingInput() {
        rejects(byteArrayOf(), "empty")
        rejects(" \n\t".toByteArray(), "empty")
        rejects(byteArrayOf(0xC0.toByte(), 0xAA.toByte()), "UTF-8")
        rejects("""{"format":"vbkey1","key":"private"}""".toByteArray(), ".vbkey")
        rejects("VBV1".toByteArray(), ".vbv")
        rejects("PK\u0003\u0004xxxxxxxx".toByteArray(), "ZIP")
        rejects("0000ftypisom".toByteArray(), "video")
        for (v in listOf("17", "1.0", "1e0", "\"1\"")) {
            rejects("""{"videos":{},"version":$v}""".toByteArray(), "different backup version")
        }
    }

    @Test fun rejectsTruncationConcatenationDuplicateFieldsAndExcessiveNesting() {
        listOf("""{"videos":""", """{"videos":{}}{}""", """{"videos":{},"videos":{}}""",
            """{"videos":{"a":1,"a":2}}""", """{"videos":""" + "[".repeat(100) + "]".repeat(100) + "}"
        ).forEach { rejects(it.toByteArray(), "damaged") }
    }

    @Test fun readsShortStreamsWithBomAndStopsAtLimitPlusOne() {
        val text = """{"videos":{},"playlists":[],"edits":[]}"""
        val data = ("\uFEFF" + text).toByteArray()
        val input = object : java.io.FilterInputStream(data.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 2))
        }
        assertEquals(text, LibraryBackupInput.read(input, data.size))
        var count = 0
        val infinite = object : InputStream() { override fun read(): Int { count++; return 32 } }
        assertThrows(LibraryBackupInput.Problem::class.java) { LibraryBackupInput.read(infinite, 1024) }
        assertEquals(1025, count)
    }

    private fun text(v: View): String = when (v) {
        is TextView -> v.text.toString()
        is ViewGroup -> (0 until v.childCount).joinToString(" ") { text(v.getChildAt(it)) }
        else -> ""
    }

    private fun dialogWith(phrase: String): AlertDialog {
        val end = System.nanoTime() + 8_000_000_000L
        var last = ""
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            val d = ShadowDialog.getLatestDialog() as? AlertDialog
            if (d != null && d.isShowing) {
                last = text(d.window!!.decorView)
                if (last.contains(phrase)) return d
            }
            Thread.sleep(10)
        }
        error("Expected $phrase, saw $last")
    }

    private fun choose(host: SettingsActivity, file: File) {
        host.window.decorView.findNamed("settings:restore")!!.performClick()
        val ask = shadowOf(host).nextStartedActivityForResult
        shadowOf(host).receiveResult(ask.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun checkingAndClosingDoesNotImportAndRestoreUsesTheReviewedSnapshot() {
        Store.addClip(ref, 2000, 5400, 1, 0, null)
        val file = File(app.cacheDir, "sample.json").apply { writeText(Store.backupText(false)) }
        Store.resetForTest()
        File(app.filesDir, "videos.json").delete()
        Store.init(app)
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        choose(a, file)
        dialogWith("Review backup").getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(Store.clips(ref.key).isEmpty())
        choose(a, file)
        val checked = dialogWith("Review backup")
        file.writeText("a provider changed the file")
        checked.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        dialogWith("Library saved")
        assertEquals(2000L, Store.clips(ref.key).single().start)
        assertEquals("a provider changed the file", file.readText())
        Store.resetForTest()
        Store.init(app)
        assertEquals(5400L, Store.clips(ref.key).single().end)
        a.finish()
    }

    @Test fun leavingSettingsInvalidatesThePendingReview() {
        Store.addClip(ref, 2000, 5400, 1, 0, null)
        val file = File(app.cacheDir, "review.json").apply { writeText(Store.backupText(false)) }
        Store.resetForTest()
        File(app.filesDir, "videos.json").delete()
        Store.init(app)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        choose(controller.get(), file)
        val review = dialogWith("Review backup")
        val button = review.getButton(DialogInterface.BUTTON_POSITIVE)
        controller.pause().stop()
        assertFalse(review.isShowing)
        button.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        Store.awaitWritesForTest()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(Store.clips(ref.key).isEmpty())
        controller.destroy()
    }

    @Test fun emptyPickerFileExplainsWhyAndKeepsTheLibrary() {
        val clip = Store.addClip(ref, 4000, 5300, 1, 0, null)
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        choose(a, File(app.cacheDir, "empty.json").apply { writeText("") })
        dialogWith("This file is empty")
        assertEquals(listOf(clip), Store.clips(ref.key))
        a.finish()
    }
}
