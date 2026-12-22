package app.videobrowser.desk.screens

import app.videobrowser.desk.background.BackupWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** 🖥 What the Backups screen says. */
class BackupTextTest {
    private val utc = ZoneId.of("UTC")
    private fun at(y: Int, m: Int, d: Int) = ZonedDateTime.of(y, m, d, 3, 12, 0, 0, utc).toInstant().toEpochMilli()

    @Test fun `a backup is its date, with the year only when it's another`() {
        assertEquals("Sun 20 Dec, 03:12", BackupText.date(at(2026, 12, 20), at(2026, 12, 21), utc))
        assertEquals("Sat 20 Dec 2025, 03:12", BackupText.date(at(2025, 12, 20), at(2026, 12, 21), utc))
    }

    @Test fun `no text mentions the private area, and none has an em dash`() {
        val views = BackupWorker.Trouble.entries.map { BackupWorker.View(trouble = it) } + BackupWorker.View(working = true) +
            BackupWorker.View() + BackupWorker.View(sets = listOf(BackupWorker.Line("s", 1)))
        for (t in views.map(BackupText::status) + BackupText.ADOPT + BackupText.MOVE + BackupText.DELETE) {
            assertFalse(t, t.contains("private", ignoreCase = true) || t.contains('\u2014') || t.contains("segment"))
        }
    }
}
