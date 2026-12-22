package app.videobrowser.desk.screens

import androidx.compose.ui.ImageComposeScene
import app.videobrowser.desk.DeskLibrary
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.media.FfmpegTools
import app.videobrowser.desk.render.DeskEdit
import app.videobrowser.desk.render.PhoneJobs
import app.videobrowser.desk.render.RenderLog
import app.videobrowser.desk.render.RenderQueue
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 🎬 The Jobs screen's words, and that it and its dialog draw. */
class JobsScreenTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `each state in plain words, without a dash`() {
        fun r(s: RenderQueue.State, kept: Boolean = false) = JobsText.said(RenderQueue.Row(1, "n", s, 40, "why", kept = kept))
        assertEquals("Saving on this PC, 40%", r(RenderQueue.State.WORKING))
        assertEquals("On the phone, and a sealed copy here", r(RenderQueue.State.SENT, true))
        assertEquals("why", r(RenderQueue.State.FAILED))
        assertEquals("This PC (needs ffmpeg)", JobsText.here(null))
        assertEquals("This PC (uses your NVIDIA graphics card)", JobsText.here("your NVIDIA graphics card"))
        assertEquals("1 saved video on this PC shows a video that is now private.", JobsText.nowPrivate(1))
        for (t in RenderQueue.State.entries.map { r(it) } + JobsText.MUSIC + JobsText.nowPrivate(3)) assertTrue(t, '\u2014' !in t)
    }

    @Test fun `the screen and the dialog draw with nothing set up`() {
        val lib = DeskLibrary.parse("""{"area":"public","rev":"r","videos":[{"mid":"pT0wq2vX8sY1nC4dE5fG6h","name":"a.mp4","size":1}]}""")!!
        val v = lib.videos.single()
        val e = DeskEdit(Edit("e", "Mine", listOf(EditPart(v.ref, 0, 1_000))), listOf(v), null)
        val home = tmp.root.toPath()
        val log = RenderLog(home) { Sealer.Plain }
        val tools = FfmpegTools(home, null, "")
        RenderQueue(tools, log, { null }, { null }, { emptyList() }, { null }).use { q ->
            val jobs = Jobs(q, PhoneJobs { null }, tools, log, home)
            for (screen in listOf(false, true)) {
                val s = ImageComposeScene(900, 600) { if (screen) SaveVideoDialog(jobs, Save.OfEdit(e), null) {} else JobsScreen(jobs, listOf(e)) }
                try { for (i in 0..5) { s.render(i * 100_000_000L).close(); Thread.sleep(50) } } finally { s.close() }
            }
            assertNull(q.maker())
        }
    }
}
