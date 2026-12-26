package app.videobrowser.desk.screens

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import app.videobrowser.desk.*
import app.videobrowser.desk.background.Background
import app.videobrowser.desk.background.BackgroundSettings
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.swing.SwingUtilities

/** 💤 A screen nobody touches comes to rest: it isn't drawn again and again. */
class RestTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `every tab comes to rest`() {
        val phone = StubPhone()
        val model = phone.serveOps()
        phone.features = phone.features + "ops"
        repeat(3) { i -> model.clip(model.video(model.pub, "V$i".padEnd(22, 'x'), "video$i.mp4"), 1_000, 3_000) }
        model.publish(phone)
        val app = DeskApp(tmp.root.toPath(), { Sealer.Plain }) { id, p -> PhoneClient(id, p, { true }) }
        fun <T> ui(f: () -> T): T { var r: T? = null; SwingUtilities.invokeAndWait { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }
        fun wait(what: String, f: () -> Boolean) { val end = System.currentTimeMillis() + 8_000; while (!ui(f)) { assertTrue(what, System.currentTimeMillis() < end); Thread.sleep(20) } }
        var scene: ImageComposeScene? = null
        try {
            app.start()
            wait("key") { app.identity != null }
            val p = PhoneClient.Pairing(app.identity!!, "127.0.0.1", phone.port) { true }
            app.paired(p.pair(p.look(), phone.code, "VB Desk on TEST"))
            wait("library") { app.library.videos.isNotEmpty() && !app.loading }
            scene = ui { ImageComposeScene(1280, 820, coroutineContext = kotlinx.coroutines.Dispatchers.Main) {
                MaterialTheme(darkColorScheme()) { Surface { CompositionLocalProvider(LocalFullScreen provides remember { mutableStateOf(false) }) {
                    Shell(app, BackgroundUi(BackgroundSettings.Values(), Background.Status.IDLE, true, true, {}, {}), null, null, null)
                } } }
            } }
            val out = ArrayList<String>()
            for (tab in listOf(DeskApp.Tab.BACKUPS, DeskApp.Tab.VIDEOS, DeskApp.Tab.CLIPS, DeskApp.Tab.PRIVATE)) {
                ui { app.tab = tab }
                fun go(frames: Int) = repeat(frames) { ui { scene!!.render(System.nanoTime()) }; Thread.sleep(16) }
                // Compositions made while nothing happens, after a moment for pictures and animations.
                fun made() = Recomposer.runningRecomposers.value.sumOf { it.changeCount }
                go(60)
                val before = ui(::made)
                go(40)
                out += "$tab ${ui(::made) - before}"
            }
            println("rest: $out")
            assertTrue("drawn while nothing happened (of 40): $out", out.all { it.substringAfter(' ').toInt() <= 3 })
        } finally { ui { scene?.close(); app.quit() }; phone.close() }
    }
}
