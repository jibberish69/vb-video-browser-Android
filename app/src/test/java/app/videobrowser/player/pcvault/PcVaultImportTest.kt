package app.videobrowser.player.pcvault

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.util.findNamed
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 📥 Videos back from the encrypted files saved to a folder ([PcVaultImport]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcVaultImportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val key = VaultCrypto.newKey()
    private val oldWrap = VaultKey.wrap

    @Before fun setUp() {
        Prefs.init(app); Store.init(app); Store.resetForTest(); Privacy.resetForTest()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        PcVaultImport.resetForTest()
        PcVaultImport.free = { 10L shl 30 }
        VideoFiles.privateDir(app).deleteRecursively()
        Folder.files = emptyList(); Folder.loadingAnswers = 0
    }

    @After fun tearDown() {
        PcVaultImport.resetForTest()
        VaultKey.forget(app, evenIfSent = true); VaultKey.wrap = oldWrap
        Privacy.resetForTest(); Store.resetForTest()
        VideoFiles.privateDir(app).deleteRecursively()
    }

    private fun bytes(n: Int, seed: Int = 7) = ByteArray(n).also { java.util.Random(seed.toLong()).nextBytes(it) }

    /** The video [ref] of [content] as the other app's export writes it, with what is saved for it here. */
    private fun export(ref: VideoRef, content: ByteArray, with: ByteArray = key): File =
        tmp.newFile("${VaultCrypto.hex(VaultCrypto.randomBytes(16))}.vbv").also { f ->
            f.outputStream().use { VaultCrypto.seal(with, PcVaultExport.meta(ref, content.size.toLong()), content.inputStream(), it) }
        }

    private fun old(name: String, content: ByteArray) =
        VideoRef("file:///data/user/0/app.videobrowser.player/files/moved/ab/$name", name, content.size.toLong(), durationMs = 60_000, width = 1920, height = 1080, modified = 1_790_000_000_000)

    private fun finish(job: PcVaultImport.Job?): PcVaultImport.Job {
        assertNotNull(job)
        val until = System.currentTimeMillis() + 20_000
        while (!job!!.finished && System.currentTimeMillis() < until) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue("it ends", job.finished)
        shadowOf(Looper.getMainLooper()).idle()
        return job
    }

    private fun run(vararg files: File, with: ByteArray = key) = finish(PcVaultImport.start(app, listOf(with), files = files.map { Uri.fromFile(it) }))

    private fun nothingLeft() {
        assertEquals(emptyList<Any>(), Vault.entries(app))
        assertTrue(Vault.dir(app).listFiles().isNullOrEmpty())
        assertFalse(File(VideoFiles.privateDir(app), "bringing").exists())
    }

    @Test fun aVideoComesBackPrivateWithAllThatWasSavedWithIt() {
        val content = bytes(3 * VaultCrypto.CHUNK + 1234)
        val ref = old("Lake.mp4", content)
        Store.addClip(ref, 1_000, 5_000, 2, 4, null)
        Store.addMark(ref, 9_000); Store.setFavorite(ref, true); Store.setTags(ref, listOf("summer"))
        val f = export(ref, content)
        val sealed = f.readBytes()
        Store.resetForTest()

        val job = run(f)
        assertEquals(1, job.back); assertEquals(0, job.here); assertTrue(job.problems.isEmpty())
        val e = Vault.entries(app).single()
        assertArrayEquals(content, e.file.readBytes())
        assertEquals("Lake.mp4", e.ref.name); assertEquals(60_000L, e.ref.durationMs); assertEquals(1920, e.ref.width)
        assertEquals(1_790_000_000_000, e.ref.modified)
        val r = Store.get(ref.key)!!
        assertEquals(e.ref.uri, r.ref.uri)
        assertTrue(Store.isPrivate(ref.key))
        assertEquals(listOf(1_000L to 5_000L), r.clips.map { it.start to it.end })
        assertEquals(2, r.clips[0].repeat); assertEquals(4, r.clips[0].rating)
        assertEquals(listOf(9_000L), r.marks); assertTrue(r.fav); assertEquals(listOf("summer"), r.tags)
        assertArrayEquals("the encrypted file is only read", sealed, f.readBytes())

        // Again: it's here, so nothing is copied and nothing doubled.
        val again = run(f)
        assertEquals(0, again.back); assertEquals(1, again.here)
        assertEquals(1, Vault.entries(app).size); assertEquals(1, Store.get(ref.key)!!.clips.size)
    }

    @Test fun afterABackupTheVideoJoinsItsOwnRecord() {
        val content = bytes(50_000)
        val ref = old("River.mp4", content)
        Store.addClip(ref, 1_000, 5_000, 1, 0, null)
        Store.setPrivate(listOf(ref), true)
        val f = export(ref, content)
        // Saved after the export: only the backup has it.
        Store.addClip(ref, 7_000, 8_000, 1, 0, null)
        val backup = Store.backupText(withPrivate = true)
        Store.resetForTest()
        assertNotNull(Store.restore(backup))

        assertEquals(1, run(f).back)
        val r = Store.get(ref.key)!!
        assertEquals(Vault.entries(app).single().ref.uri, r.ref.uri)
        assertEquals(listOf(1_000L, 7_000L), r.clips.map { it.start }.sorted())
        assertTrue(Store.isPrivate(ref.key))
        assertEquals(1, Store.all(private = true).size)
    }

    @Test fun filesThatCantBeOpenedAreToldApartAndLeaveNothing() {
        val a = bytes(2 * VaultCrypto.CHUNK + 5)
        val other = export(old("Other.mp4", a), a, with = VaultCrypto.newKey())
        val whole = export(old("Cut.mp4", a), a).readBytes()
        val cut = tmp.newFile("cut.vbv").apply { writeBytes(whole.copyOf(whole.size - 40_000)) }
        val empty = tmp.newFile("empty.vbv")
        val noVideo = tmp.newFile("notes.txt").apply { writeText("not a vault file") }
        val gone = File(tmp.root, "gone.vbv")
        val good = bytes(900, seed = 3)
        val fine = export(old("Fine.mp4", good), good)
        val job = run(other, cut, empty, noVideo, gone, fine)
        assertEquals("the others don't stop it", 1, job.back)
        assertEquals(2, job.problems[PcVaultImport.Problem.KEY])
        assertEquals(1, job.problems[PcVaultImport.Problem.DAMAGED])
        assertEquals(1, job.problems[PcVaultImport.Problem.READ])
        assertEquals(1, job.problems[PcVaultImport.Problem.EMPTY] ?: 0)
        assertEquals("Fine.mp4", Vault.entries(app).single().ref.name)
        assertEquals(1, Vault.dir(app).listFiles()!!.size)
        assertFalse(File(VideoFiles.privateDir(app), "bringing").exists())
        assertNull(Store.get(old("Cut.mp4", a).key))
    }

    @Test fun filesOfAnEarlierKeyOpenToo() {
        val next = VaultCrypto.newKey()
        val a = bytes(1_000, 1); val b = bytes(2_000, 2)
        val files = listOf(export(old("Before.mp4", a), a), export(old("After.mp4", b), b, with = next)).map { Uri.fromFile(it) }
        val job = finish(PcVaultImport.start(app, listOf(next, key), files = files))
        assertEquals(2, job.back); assertTrue(job.problems.isEmpty())
        assertEquals(setOf("Before.mp4", "After.mp4"), Vault.entries(app).map { it.ref.name }.toSet())
    }

    @Test fun itStopsBeforeThePhoneIsFull() {
        val content = bytes(400_000)
        PcVaultImport.free = { 500L shl 20 }
        val job = run(export(old("Big.mp4", content), content))
        assertEquals(0, job.back); assertTrue(job.short >= 400_000)
        nothingLeft()
    }

    @Test fun stoppingLeavesNoHalfVideo() {
        val content = bytes(VaultCrypto.CHUNK * 9)
        val f = export(old("Long.mp4", content), content)
        // Stopped from inside: the room is asked for once the file has opened.
        PcVaultImport.free = { PcVaultImport.current!!.cancelled = true; 10L shl 30 }
        val job = run(f)
        assertTrue(job.cancelled); assertEquals(0, job.back); assertTrue(job.problems.isEmpty())
        nothingLeft()
    }

    @Test fun aCloudFolderStillLoadingIsWaitedForAndOtherFilesInItAreLeftAlone() {
        Robolectric.setupContentProvider(Folder::class.java, "test.folder")
        val a = bytes(1_000, 1); val b = bytes(2_000, 2)
        Folder.files = listOf(export(old("A.mp4", a), a), tmp.newFile("list.pdf").apply { writeText("x") }, export(old("B.mp4", b), b), tmp.newFile("0.vbv"))
        Folder.loadingAnswers = 2
        val job = finish(PcVaultImport.start(app, listOf(key), tree = DocumentsContract.buildTreeDocumentUri("test.folder", "root")))
        assertEquals(3, job.total); assertEquals(2, job.back)
        assertEquals(mapOf(PcVaultImport.Problem.EMPTY to 1), job.problems.toMap())
        assertEquals(setOf("A.mp4", "B.mp4"), Vault.entries(app).map { it.ref.name }.toSet())
    }

    @Test fun aDecoySessionSavesNothingWhateverOpens() {
        val a = bytes(1_000)
        val job = finish(PcVaultImport.start(app, listOf(key), files = listOf(Uri.fromFile(export(old("A.mp4", a), a))), keep = false))
        assertEquals(0, job.back)
        assertNull("it isn't the real area's", PcVaultImport.current)
        assertNull(Store.get(old("A.mp4", a).key))
        nothingLeft()
    }

    @Test fun theScreenPicksAFolderAndSaysWhatCameBack() {
        Robolectric.setupContentProvider(Folder::class.java, "test.folder")
        Privacy.unlock()
        assertTrue(VaultKey.set(app, key))
        val a = bytes(1_000)
        Folder.files = listOf(export(old("A.mp4", a), a), tmp.newFile("0.vbv"))
        val controller = Robolectric.buildActivity(PcVaultActivity::class.java)
        try {
            val activity = controller.setup().get()
            activity.window.decorView.findNamed("pcv:importFolder")!!.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, request.intent.action)
            activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(DocumentsContract.buildTreeDocumentUri("test.folder", "root")))
            finish(PcVaultImport.current)
            val said = (activity.window.decorView.findNamed("pcv:importResult") as TextView).text.toString()
            assertTrue(said, said.startsWith("1 of 2 brought back") && "1 file empty" in said)
            assertNotNull("ready for another", activity.window.decorView.findNamed("pcv:importFiles"))
        } finally { controller.pause().stop().destroy() }
    }

    /** A folder as a cloud app gives it: the first answers say it's still loading. */
    class Folder : ContentProvider() {
        companion object { var files: List<File> = emptyList(); var loadingAnswers = 0 }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
            val more = loadingAnswers-- > 0
            return MatrixCursor(projection!!).apply {
                for (f in if (more) files.take(1) else files) addRow(projection.map {
                    when (it) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME -> f.name
                        else -> f.length()
                    }
                })
                extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, more) }
            }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files.first { it.name == DocumentsContract.getDocumentId(uri) }, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }
}
