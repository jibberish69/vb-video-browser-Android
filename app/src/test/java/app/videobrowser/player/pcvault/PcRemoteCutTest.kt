package app.videobrowser.player.pcvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.edits.VideoFiles
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcRemoteCutTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val video = ByteArray(5432) { (it % 71).toByte() }

    private fun container(sizeInMeta: Long = video.size.toLong()): ByteArray {
        val metadata = JSONObject().put("name", "../Cut.mp4").put("size", sizeInMeta).put("durationMs", 1200)
        return ByteArrayOutputStream().also { out ->
            VaultCrypto.seal(key, metadata.toString().toByteArray(), video.inputStream(), out)
        }.toByteArray()
    }

    @Test fun lockedAndDecoySessionsCannotOpenTheRemoteEditor() {
        Prefs.init(app)
        val privacy = Privacy
        privacy.lock()
        val locked = org.robolectric.Robolectric.buildActivity(PcRemoteCutActivity::class.java).create()
        assertTrue(locked.get().isFinishing)
        locked.destroy()
        privacy.unlock(decoy = true)
        try {
            val decoy = org.robolectric.Robolectric.buildActivity(PcRemoteCutActivity::class.java).create()
            assertTrue(decoy.get().isFinishing)
            decoy.destroy()
        } finally { privacy.lock() }
    }

    @Test fun acceptsMillisecondBoundariesWithoutRounding() {
        assertEquals(1234L, PcCutRequest.milliseconds("1.234"))
        assertEquals(65_500L, PcCutRequest.milliseconds("65,5"))
        assertEquals(65_500L, PcCutRequest.milliseconds("1:05,5"))
        assertEquals(3_805_007L, PcCutRequest.milliseconds("1:03:25.007"))
        assertEquals(999_999_999_999L, PcCutRequest.milliseconds("277777:46:39.999"))
        for (bad in listOf("1:60", "2:60:00", "00::03", "1:2:3:4", "1e3", "1:05.0001", "277777:46:40")) {
            assertNull(bad, PcCutRequest.milliseconds(bad))
        }
        assertNull(PcCutRequest.milliseconds("1.2345"))
        assertNull(PcCutRequest.milliseconds("-0.1"))
    }

    @Test fun authenticatesBeforePublishingAndImportsTheSameResultOnlyOnce() {
        val wire = container()
        val dir = VideoFiles.fromAppsDir(app).apply { deleteRecursively(); mkdirs() }
        val ref = PcRemoteCut.importVideo(app, key, wire.inputStream(), wire.size.toLong())
        val stored = File(android.net.Uri.parse(ref.uri).path!!)
        assertEquals(dir.canonicalFile, stored.parentFile!!.canonicalFile)
        assertArrayEquals(video, stored.readBytes())
        assertEquals(1200L, ref.durationMs)
        assertEquals(ref.uri, PcRemoteCut.importVideo(app, key, wire.inputStream()).uri)
        assertEquals(1, dir.listFiles()!!.size)

        fun rejected(bytes: ByteArray, proof: Boolean = true, length: Long = bytes.size.toLong()) {
            assertTrue(runCatching { PcRemoteCut.importVideo(app, key, bytes.inputStream(), length) { proof } }.isFailure)
            assertEquals(listOf(stored.name), dir.list()!!.toList())
            assertArrayEquals(video, stored.readBytes())
        }
        rejected(wire, proof = false)
        rejected(wire.copyOf(wire.size - 6))
        rejected(wire, length = wire.size.toLong() + 1)
        rejected(container(sizeInMeta = video.size + 1L))
        rejected(wire.copyOf().apply { this[lastIndex] = (last() + 1).toByte() })

        val existing = "already present".toByteArray()
        stored.writeBytes(existing)
        assertTrue(runCatching { PcRemoteCut.importVideo(app, key, wire.inputStream()) }.isFailure)
        assertArrayEquals(existing, stored.readBytes())
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun concurrentPrivatePublisherKeepsItsFile() {
        val context = app
        val wire = container()
        val dir = VideoFiles.fromAppsDir(context).apply { mkdirs() }
        val id = VaultCrypto.hex(wire.copyOfRange(4, 20))
        val target = File(dir, "Cut-$id.mp4")
        val original = "another publisher's video".toByteArray()
        val attempt = FutureTask<Throwable?> { runCatching { PcRemoteCut.importVideo(context, key, wire.inputStream()) }.exceptionOrNull() }
        val worker = Thread(attempt).apply { isDaemon = true }
        try {
            // The trusted-app importer has selected this free name and still owns the private publication lock.
            synchronized(VideoFiles) {
                assertFalse(target.exists())
                worker.start()
                fun waitingForPublication() = worker.state == Thread.State.BLOCKED &&
                    worker.stackTrace.any { it.className.endsWith(".PcRemoteCut") && it.methodName.contains("publishVerified") }
                for (i in 0 until 1000) {
                    if (attempt.isDone || waitingForPublication()) break
                    Thread.sleep(10)
                }
                assertTrue("PC import must wait until the other publisher releases its selected name", waitingForPublication())
                target.writeBytes(original)
            }
            assertTrue(attempt.get(10, TimeUnit.SECONDS) is IOException)
            assertArrayEquals(original, target.readBytes())
        } finally { target.delete() }
    }

    @Test fun resumesTheSameRequestBodyAfterRestart() {
        val job = PcCutRequest("http://pc:8788", "a".repeat(32), 1001L, 2500L, "b".repeat(32))
        val saved = job.json().put("server", job.server)
        val restored = PcCutRequest.fromJson(JSONObject(saved.toString()))
        assertEquals(job, restored)
        assertEquals(job.json().toString(), restored.json().toString())
    }
}
