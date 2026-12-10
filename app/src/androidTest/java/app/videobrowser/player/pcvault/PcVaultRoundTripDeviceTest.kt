package app.videobrowser.player.pcvault

import android.content.Context
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class PcVaultRoundTripDeviceTest {
    @Test fun privateSourceIsRenderedByTheDesktopAndPlayableInThePhoneVault() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Start the companion fixture with ci/pc-vault-device-test.sh", args.getString("vbVaultFixture") == "1")
        val nonce = requireNotNull(args.getString("vbVaultNonce"))
        require(Regex("[0-9a-f]{32}").matches(nonce))
        val port = requireNotNull(args.getString("vbVaultPort")).toInt()
        require(port in 1..65535)
        val base = "http://127.0.0.1:$port"
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        // Public, deterministic instrumentation fixture. No keys from the user's vault are read or replaced.
        val key = ByteArray(32) { it.toByte() }
        val dir = VideoFiles.privateDir(app).apply { mkdirs() }
        val original = File.createTempFile("fixture-$nonce-", ".mp4", dir)
        val ref = try {
            inst.context.assets.open("red.mp4").use { input -> original.outputStream().use { input.copyTo(it) } }
            VideoRef(Uri.fromFile(original).toString(), original.name, original.length(), durationMs = 20_000)
        } catch (e: Exception) {
            original.delete()
            throw e
        }
        val prefs = app.getSharedPreferences("pcvault", Context.MODE_PRIVATE)
        val fingerprint = VaultCrypto.fingerprint(key)
        val keys = listOf("lastSent_$fingerprint", "lastSource_$fingerprint", "recentSources_$fingerprint")
        val oldPrefs = keys.associateWith { prefs.getString(it, null) }
        var imported: File? = null
        try {
            val originalHash = digest(original)
            inst.runOnMainSync {
                Store.init(app)
                Store.setPrivate(listOf(ref), true)
                val selected = Store.addClip(ref, 1250, 3750, 1, 0, null)
                Store.updateClip(ref.key, selected.copy(name = "Acceptance clip"))
                val disabled = Store.addClip(ref, 4000, 4800, 1, 0, null)
                Store.updateClip(ref.key, disabled.copy(name = "Disabled clip", on = false))
            }
            val job = requireNotNull(PcVaultExport.start(app, listOf(ref), key, base = base))
            val deadline = SystemClock.elapsedRealtime() + 120_000
            while (!job.finished && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
            assertTrue("PC upload did not finish", job.finished)
            assertTrue("Phone upload failed: ${job.failed}", job.failed.isEmpty())
            assertEquals(1, job.sent)
            val id = requireNotNull(prefs.getString("lastSent_$fingerprint", null))
            // Only this key and PC can match the actual upload receipt to this private video.
            inst.runOnMainSync { Privacy.unlock() }
            val request = try {
                val uploaded = PcVaultExport.recentSources(app, key, base).single { it.id == id }
                assertEquals(ref.uri, uploaded.ref.uri)
                assertTrue(PcVaultExport.recentSources(app, key, "http://127.0.0.2:$port").isEmpty())
                val clip = PcCutClipPicker.savedClips(uploaded.ref).single()
                assertEquals("Acceptance clip", clip.name)
                inst.runOnMainSync { Privacy.unlock(decoy = true) }
                assertTrue(PcVaultExport.recentSources(app, key, base).isEmpty())
                PcCutRequest(base, uploaded.id, clip.start, clip.end, nonce)
            } finally { inst.runOnMainSync { Privacy.lock() } }
            val result = PcRemoteCut.run(app, key, request)
            val movie = File(requireNotNull(Uri.parse(result.uri).path))
            imported = movie
            assertEquals(VideoFiles.fromAppsDir(app).canonicalFile, movie.parentFile!!.canonicalFile)
            assertTrue("Private video list must discover the returned file",
                VideoFiles.privateVideos(app) { 0L }.any { it.uri == result.uri })
            assertTrue(result.size > 0L)
            assertEquals(result.size, movie.length())
            assertEquals("Source bytes changed", originalHash.toList(), digest(original).toList())

            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(movie.absolutePath)
                assertEquals("yes", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                assertEquals("yes", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                val duration = requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                assertTrue("Expected a 2.5 s cut, got ${duration} ms", abs(duration - 2500L) <= 80L)
                assertEquals(result.width.toString(), reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                assertEquals(result.height.toString(), reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                val frame = requireNotNull(reader.getFrameAtTime(900_000, MediaMetadataRetriever.OPTION_CLOSEST))
                try {
                    val pixel = frame.getPixel(frame.width / 2, frame.height / 2)
                    assertTrue("Returned H.264 frame should contain the red fixture",
                        Color.red(pixel) > 180 && Color.green(pixel) < 60 && Color.blue(pixel) < 60)
                } finally { frame.recycle() }
            } finally { reader.release() }

            val resultHash = digest(movie)
            val retry = PcRemoteCut.run(app, key, request)
            assertEquals("A retry must resolve to the same private video", result.uri, retry.uri)
            assertArrayEquals(resultHash, digest(movie))
            inst.sendStatus(2, Bundle().apply { putString("vbVaultPassed", nonce) })
        } finally {
            imported?.delete()
            original.delete()
            inst.runOnMainSync { Store.forget(listOf(ref)) }
            prefs.edit().apply { oldPrefs.forEach { (k, v) -> if (v == null) remove(k) else putString(k, v) } }.commit()
        }
    }

    private fun digest(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest()
    }
}
