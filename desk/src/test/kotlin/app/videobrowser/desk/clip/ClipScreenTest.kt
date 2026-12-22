package app.videobrowser.desk.clip

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import app.videobrowser.desk.DeskLibrary
import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.OpsQueue
import app.videobrowser.desk.PhoneClient
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.VideoRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ✂ The panel under the video, drawn without a window: keys, clicks on the strip, and the line about the phone. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ClipScreenTest {
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val q = OpsQueue(DeskLibrary.PUBLIC, { _, _ -> PhoneClient.Answer(503, emptyMap(), ByteArray(0)) }, { null })
    private val p = FakePlayer().apply { shownMs = 12_000 }
    private val video = DeskVideo(
        mid, VideoRef(uri = "vbdesk:$mid", name = "a.mp4", size = 1_000, durationMs = 60_000),
        clips = listOf(Clip("c1", 5_000, 15_000, name = "Goal", rating = 3), Clip("c2", 40_000, 70_000)), marks = listOf(20_000),
    )
    private val s = ClipSession(mid, p, video, { q })
    private val marking = object : Marking {
        override val queue get() = q
        override val waiting get() = q.waiting
        override val queueNotice: String? = null
        override fun heard() {}
        override val refused: String? = null
        override val rev = "r"
        override fun video(mid: String) = video
        override fun thumb(mid: String, atMs: Long): ByteArray? = null
        override fun showing(session: ClipSession?, strip: Filmstrip?) {}
        override suspend fun follow() {}
    }

    @Test fun `keys reach the session before a focused button, and a click on the strip goes there`() {
        val strip = Filmstrip(60_000, { ByteArray(1) }, { ImageBitmap(16, 9).also { it.asSkiaBitmap().erase(0xFF446688.toInt()) } })
        runBlocking { strip.load() }
        assertEquals(40, strip.size)
        var clicks = 0
        val focus = FocusRequester()
        val keys = KeyMap()
        val scene = ImageComposeScene(1200, 420) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.fillMaxSize().background(Color(0xFF101010)).onPreviewKeyEvent { clipKey(it, keys, s, p) }) {
                    ClipPanel(s, strip, marking, p, Look(), 60_000)
                    Button(onClick = { clicks++ }, Modifier.focusRequester(focus)) { Text("a button") }
                    if (s.helpShown) Box(Modifier.focusable()) { KeysTable() }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            }
        }
        try {
            var t = 0L
            fun frame() = scene.render(t.also { t += 16_000_000 })
            fun tap(key: Key, code: Int = 0, shift: Boolean = false) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, code, isShiftPressed = shift))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, code, isShiftPressed = shift))
                frame()
            }
            repeat(3) { frame() }
            tap(Key.I, 'i'.code)
            assertEquals(12_000L, s.a)
            p.shownMs = 18_000
            tap(Key.O, 'o'.code)
            tap(Key.Enter)
            assertEquals("Enter loops, and the focused button isn't pressed", 0, clicks)
            assertTrue(s.looping)
            tap(Key.S, 's'.code)
            assertEquals(3, s.clips.size)
            tap(Key.Tab)
            assertEquals("the clip just made: looping went back to its start", 12_000L, s.a)
            tap(Key.Tab)
            assertEquals(40_000L, s.a)
            // The strip is as long as the longest clip on it (70 s), past the phone's 60 s.
            scene.sendPointerEvent(PointerEventType.Press, Offset(600f, 30f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(600f, 30f))
            frame()
            assertTrue("${p.shownMs}", p.shownMs in 34_900..35_100)
            tap(Key.Slash, '?'.code, shift = true)
            assertTrue(s.helpShown)
            val png = frame().encodeToData()!!.bytes
            System.getenv("VBDESK_SHOTS")?.let { java.io.File(it, "clip-panel.png").writeBytes(png) }
        } finally { scene.close() }
    }

    @Test fun `the keyboard stays with the player when the clip just clicked is deleted`() {
        val one = DeskVideo(mid, video.ref, clips = listOf(Clip("c1", 5_000, 15_000)))
        val s = ClipSession(mid, p, one, { q })
        var there by mutableStateOf(true)
        val scene = ImageComposeScene(1200, 420) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.fillMaxSize().clipKeys(s, p, remember { FocusRequester() })) {
                    ClipPanel(s, null, marking, p, Look(), 60_000)
                    // Any other button that takes the focus and goes.
                    if (there) Button(onClick = {}) { Text("a button on its own") }
                }
            }
        }
        try {
            var t = 0L
            fun frames() = repeat(5) { scene.render(t.also { t += 16_000_000 }) }
            fun tap(key: Key, code: Int = 0, ctrl: Boolean = false) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, code, isCtrlPressed = ctrl))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, code, isCtrlPressed = ctrl))
                frames()
            }
            fun click(at: Offset) {
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
                frames()
            }
            frames()
            // The strip is 64 dp, the line of buttons under it 56; the clips come next.
            click(CHIP)
            assertEquals("the clip's button was clicked", "c1", s.selected?.id)
            tap(Key.Delete)
            assertTrue(s.clips.isEmpty())
            tap(Key.Z, 'z'.code, ctrl = true)
            assertEquals("Ctrl+Z brings it back", 1, s.clips.size)
            // The same when the phone deletes it.
            click(CHIP)
            s.sync(DeskVideo(mid, video.ref), "r2")
            frames()
            tap(Key.I, 'i'.code)
            assertEquals(p.shownMs, s.a)
            // And when another button with the focus goes.
            click(CHIP) // the clips' row is gone: it's where they were
            there = false
            frames()
            p.shownMs = 21_000
            tap(Key.I, 'i'.code)
            assertEquals(21_000L, s.a)
        } finally { scene.close() }
    }

    private companion object { val CHIP = Offset(50f, 145f) }
}
