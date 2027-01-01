package app.videobrowser.player

import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 🎛 The options of a save, as VB Desk and the phone both read them (ROADMAP-5 §9.2). Runs on both sides. */
class JobOptionsTest {
    @Test fun `missing fields take the phone's defaults`() {
        val d = ExportPlan.Options()
        assertEquals(JobOptions(d.size, d.quality, d.gif), JobOptions.of(null, null, null))
        assertEquals(d, JobOptions().toExport())
    }

    @Test fun `the four words, and no others`() {
        for ((word, q) in listOf("source" to ExportPlan.SOURCE, "high" to ExportPlan.HIGH, "standard" to ExportPlan.STANDARD, "small" to ExportPlan.SMALL)) {
            val o = JobOptions.of(720, word, true)!!
            assertEquals(ExportPlan.Options(720, q, true), o.toExport())
            assertEquals(word, o.qualityWord)
        }
        for (bad in listOf("", "High", "best")) assertNull(bad, JobOptions.of(720, bad, false))
        for (bad in listOf(0, 360, 4320, -1)) assertNull("$bad", JobOptions.of(bad, "high", false))
    }

    @Test fun `the picture fits the size asked for and never grows`() {
        fun size(s: Int, q: String, w: Int, h: Int) = JobOptions.of(s, q, false)!!.outputSize(w, h)
        assertEquals(1280 to 720, size(720, "standard", 3840, 2160))
        assertEquals(1440 to 2560, size(1440, "standard", 2160, 3840))
        assertEquals(3840 to 2160, size(2160, "high", 3840, 2160))
        assertEquals(640 to 360, size(1080, "high", 640, 360))
        // Same as source: its own size, whatever size came with it.
        assertEquals(3840 to 2160, size(480, "source", 3840, 2160))
        assertEquals(0, JobOptions.of(2160, "high", false)!!.toExport().size)
    }
}
