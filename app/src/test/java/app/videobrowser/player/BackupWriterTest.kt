package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.BackupWriter
import app.videobrowser.player.data.ScheduledBackup
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupWriterTest {
    private fun fixture(private: Boolean = false, omitted: List<String> = emptyList()): Store.Backup {
        val v = VideoRef("content://videos/5", "Café.mp4", 4096)
        return Store.Backup(Store.Codec.encode(
            mapOf(v.key to VideoRecord(v)), if (private) setOf(v.key) else emptySet(),
        ), 0, omitted)
    }

    private fun failsWith(problem: BackupWriter.Problem, block: () -> Unit) {
        val failure = assertThrows(BackupWriter.Failure::class.java) { block() }
        assertEquals(problem, failure.problem)
    }

    @Test fun preflightRejectsEmptyMalformedOrPrivatePublicExports() {
        failsWith(BackupWriter.Problem.EMPTY) {
            BackupWriter.validate(Store.Backup(Store.Codec.encode(emptyMap()), 0, emptyList()), false)
        }
        failsWith(BackupWriter.Problem.ALL_OMITTED) {
            BackupWriter.validate(Store.Backup(Store.Codec.encode(emptyMap()), 0, listOf("Private name")), false)
        }
        failsWith(BackupWriter.Problem.INVALID) {
            BackupWriter.validate(Store.Backup("{", 0, emptyList()), false)
        }
        failsWith(BackupWriter.Problem.INVALID) {
            BackupWriter.validate(Store.Backup(fixture().text + "{}", 0, emptyList()), false)
        }
        failsWith(BackupWriter.Problem.INVALID) { BackupWriter.validate(fixture(private = true), false) }
    }

    @Test fun limitAppliesToUtf8BytesAndIncludesExactBoundary() {
        val backup = fixture()
        val size = backup.text.toByteArray().size
        assertTrue(size > backup.text.length)
        assertEquals(size, BackupWriter.validate(backup, false, size).bytes.size)
        failsWith(BackupWriter.Problem.TOO_LARGE) { BackupWriter.validate(backup, false, size - 1) }
    }

    @Test fun verifiesAcrossShortReadsAndRejectsTruncatedChangedOrLongFiles() {
        val bytes = ByteArray(150_003) { it.toByte() }
        val out = ByteArrayOutputStream()
        val tiny = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 13))
        }
        BackupWriter.transfer(bytes, { out }, { tiny })
        assertArrayEquals(bytes, out.toByteArray())
        val altered = bytes.copyOf().apply { this[lastIndex] = 1 }
        for (other in listOf(byteArrayOf(), bytes.copyOf(bytes.size - 1), altered)) {
            failsWith(BackupWriter.Problem.MISMATCH) {
                BackupWriter.transfer(bytes, { ByteArrayOutputStream() }, { other.inputStream() })
            }
        }
        val long = (bytes + ByteArray(10_000)).inputStream()
        failsWith(BackupWriter.Problem.MISMATCH) {
            BackupWriter.transfer(bytes, { ByteArrayOutputStream() }, { long })
        }
        assertEquals(9_999, long.available())
    }

    @Test fun writeFailureAndInabilityToVerifyAreDifferentOutcomes() {
        val bytes = fixture().text.toByteArray()
        val out = ByteArrayOutputStream()
        failsWith(BackupWriter.Problem.WRITE) {
            BackupWriter.transfer(bytes, { throw IOException("not writable") }, { throw AssertionError("Unexpected read") })
        }
        failsWith(BackupWriter.Problem.READ) {
            BackupWriter.transfer(bytes, { out }, { throw SecurityException("provider denied readback") })
        }
        assertArrayEquals(bytes, out.toByteArray())
        val stalled = object : InputStream() {
            override fun read(): Int = throw AssertionError("Unexpected extra read")
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        failsWith(BackupWriter.Problem.READ) {
            BackupWriter.transfer(bytes, { ByteArrayOutputStream() }, { stalled })
        }
    }

    @Test fun scheduledBackupReportsOmissionsWithoutRevealingNames() {
        val report = BackupWriter.validate(fixture(omitted = listOf("Confidential clip name")), false).report
        val status = ScheduledBackup.verifiedStatus(report, Instant.EPOCH)
        assertTrue(status, status.contains("Partial backup"))
        assertTrue(status, status.contains("omitted"))
        assertFalse(status.contains("Confidential"))
    }

    @Test fun schedulerSkipsAnEmptyPublicSnapshotBeforeTryingTheProvider() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        Store.resetForTest()
        val prefs = app.getSharedPreferences("scheduled-library-backup", 0)
        try {
            prefs.edit().putString("generation", "attempt").putString("tree", "content://unused/tree/1").commit()
            assertTrue(ScheduledBackup.write(app, "attempt") { false })
            val status = ScheduledBackup.last(app).orEmpty()
            assertTrue(status, status.contains("No public items"))
            assertFalse(status.contains("verified"))
        } finally {
            prefs.edit().clear().commit()
            Store.resetForTest()
        }
    }
}
