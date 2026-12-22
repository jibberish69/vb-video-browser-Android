package app.videobrowser.player

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.desk.DeskImport
import app.videobrowser.player.edits.VideoFiles
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

/** 🖼 What a public import puts in Android's media library (10 and later), when VB Player is closed in the middle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportGalleryTest {
    @get:Rule val tmp = TemporaryFolder()

    /** The media library: rows with a file each. */
    private class Gallery(val dir: File) : ContentProvider() {
        val rows = LinkedHashMap<Long, ContentValues>()
        private var last = 0L
        fun file(id: Long) = File(dir, "$id")
        private fun id(u: Uri) = u.lastPathSegment!!.toLong()
        override fun onCreate() = true
        override fun getType(uri: Uri) = "video/mp4"
        override fun insert(uri: Uri, values: ContentValues?): Uri { val n = ++last; rows[n] = ContentValues(values); file(n).writeBytes(ByteArray(0)); return Uri.parse("content://media/external_primary/video/media/$n") }
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int { rows.getValue(id(uri)).putAll(values); return 1 }
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int { file(id(uri)).delete(); return if (rows.remove(id(uri)) != null) 1 else 0 }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor =
            MatrixCursor(p!!).also { c -> rows[id(uri)]?.let { r -> c.addRow(p.map { r.get(it) }) } }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (id(uri) !in rows) throw java.io.FileNotFoundException()
            return ParcelFileDescriptor.open(file(id(uri)), ParcelFileDescriptor.parseMode(mode))
        }
    }

    private val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var gallery: Gallery
    private val book get() = ctx.getSharedPreferences("desk_imports", 0)
    @Before fun setUp() { gallery = Gallery(tmp.newFolder()).apply { attachInfo(ctx, android.content.pm.ProviderInfo().apply { authority = "media" }) }; ShadowContentResolver.registerProviderInternal("media", gallery) }
    @After fun tearDown() { book.edit().clear().commit() }

    private fun row(name: String, pending: Int, bytes: Int): Uri = gallery.insert(Uri.EMPTY, ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, name); put(MediaStore.Video.Media.IS_PENDING, pending) })
        .also { gallery.file(it.lastPathSegment!!.toLong()).writeBytes(ByteArray(bytes)) }
    private fun names() = gallery.rows.values.map { it.getAsString(MediaStore.Video.Media.DISPLAY_NAME) }

    @Test fun theAddressIsToldBeforeAnythingIsWrittenInIt() {
        val made = File(tmp.root, "m.mp4").apply { writeBytes(ByteArray(4000) { it.toByte() }) }
        val bytes = made.readBytes()
        val told = ArrayList<String>()
        // (Robolectric gives a stream to nowhere unless told.)
        org.robolectric.Shadows.shadowOf(ctx.contentResolver).registerOutputStreamSupplier(Uri.parse("content://media/external_primary/video/media/1")) { gallery.file(1).outputStream() }
        val ref = VideoFiles.publish(ctx, made, "Trip.mp4", 5000, 320, 180) { at ->
            told += at
            assertEquals(VideoFiles.Left.HALF, VideoFiles.look(ctx, at, 4000))
            assertEquals(0L, gallery.file(1).length())
        }
        assertEquals(listOf(ref.uri), told)
        assertArrayEquals(bytes, gallery.file(1).readBytes())
        assertEquals(VideoFiles.Left.WHOLE, VideoFiles.look(ctx, ref.uri, 4000))
        assertEquals("not all of it", VideoFiles.Left.GONE, VideoFiles.look(ctx, ref.uri, 5000))
        VideoFiles.settle(ctx, ref.uri, 4000)
        assertTrue(runCatching { VideoFiles.settle(ctx, ref.uri, 5000) }.isFailure)
        VideoFiles.discard(ctx, ref.uri)
        assertEquals("a video in its place is never taken away", listOf("Trip.mp4"), names())
    }

    @Test fun onlyTheEntryAnImportLeftHalfMadeGoesAtTheNextStart() {
        val half = row("Half.mp4", 1, 100)
        row("An export's own.mp4", 1, 100)
        val whole = row("Whole.mp4", 0, 100)
        for ((i, u) in listOf(half, whole).withIndex())
            book.edit().putString("$i", JSONObject().put("size", 100).put("at", 1).put("made", JSONArray(listOf("$u"))).toString()).commit()
        DeskImport.discardInterrupted(ctx)
        assertEquals(listOf("An export's own.mp4", "Whole.mp4"), names())
    }
}
