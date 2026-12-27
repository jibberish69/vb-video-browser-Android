package app.videobrowser.desk.screens

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.test.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import app.videobrowser.desk.*
import app.videobrowser.desk.background.Background
import app.videobrowser.desk.background.BackgroundSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 🖥 The whole window's content, with a pretend phone behind it: the buttons are pressed as the
 * owner would, and the phone must end up with the change. With `-Pvbdesk.realvlc`, real videos play
 * too. Pictures of the screens go to `build/screens` to look at.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ShellTest {
    @get:Rule val tmp = TemporaryFolder()
    private val phone = StubPhone()
    private val model = phone.serveOps()
    private lateinit var app: DeskApp
    private val full = mutableStateOf(false)
    private fun mid(i: Int) = ("V" + i.toString().padStart(3, '0')).padEnd(22, 'x')
    private val names = listOf("Beach day.mp4", "Skiing.mp4", "Birthday.mp4", "Zoo.mp4", "Garden.mp4", "City walk.mp4")

    private fun jpeg(mid: String, atMs: Long): ByteArray {
        val i = mid.substring(1, 4).toInt()
        val img = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply {
            color = Color.getHSBColor(i / 6f, 0.5f, 0.6f); fillRect(0, 0, 320, 180)
            color = Color.WHITE; font = Font(Font.SANS_SERIF, Font.BOLD, 40); drawString("$i" + if (atMs >= 0) " @ ${atMs / 1000}s" else "", 40, 110)
        }
        return ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    private fun fill(area: StubOps.Area, data: ByteArray, into: MutableMap<String, ByteArray>) {
        names.forEachIndexed { i, n ->
            val v = model.video(area, mid(i), n, if (data.size > 100) 8_000 else (i + 1) * 200_000L)
            v.size = data.size.toLong()
            v.modified = 1_767_225_600_000 - i * 20 * 86_400_000L
            v.views = i
            if (i < 4) { model.clip(v, 1_000, 3_000); model.clip(v, 4_000, 5_500).apply { rating = i; name = "Clip of $n" } }
            into[mid(i)] = data
        }
        phone.picture = ::jpeg
        model.publish(phone)
    }

    @After fun tearDown() { if (::app.isInitialized) javax.swing.SwingUtilities.invokeAndWait { app.quit() }; phone.close() }

    private fun ComposeUiTest.open(real: Boolean = false) {
        if (real) phone.features = phone.features + "ops"
        mainClock.autoAdvance = false
        app = DeskApp(tmp.root.toPath(), { Sealer.Plain }) { id, p -> PhoneClient(id, p, { true }) }
        app.start()
        until("the key") { app.identity != null }
        val p = PhoneClient.Pairing(app.identity!!, "127.0.0.1", phone.port) { true }
        app.paired(p.pair(p.look(), phone.code, "VB Desk on TEST"))
        val ui = BackgroundUi(BackgroundSettings.Values(), Background.Status.IDLE, true, true, {}, {})
        setContent {
            MaterialTheme(darkColorScheme()) { Surface { CompositionLocalProvider(LocalFullScreen provides full) { Shell(app, ui, null, null, null) } } }
        }
        until("the library") { app.library.videos.isNotEmpty() && app.ops != null }
    }

    /** Frame by frame, about as fast as a window: a playing video never "comes to rest", which the test clock waits for by itself. */
    private fun ComposeUiTest.frames(n: Int) = repeat(n) { mainClock.advanceTimeByFrame(); Thread.sleep(8) }

    private fun ComposeUiTest.until(what: String, ms: Long = 8_000, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!f()) {
            if (System.currentTimeMillis() > end) { runCatching { shot("failed") }; throw AssertionError("Never: $what") }
            frames(2)
        }
    }

    private fun ComposeUiTest.shot(name: String) {
        val b = onAllNodes(isRoot()).onFirst().captureToImage().asSkiaBitmap()
        File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(org.jetbrains.skia.Image.makeFromBitmap(b).encodeToData()!!.bytes)
    }

    private fun ComposeUiTest.press(text: String, at: Int = 0, part: Boolean = false) {
        until("a button: $text") { onAllNodesWithText(text, substring = part).fetchSemanticsNodes().size > at }
        onAllNodesWithText(text, substring = part)[at].performClick()
        frames(12)
    }

    private fun ComposeUiTest.there(text: String) = onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun pub(i: Int) = model.pub.videos[mid(i)]!!

    @Test fun `picked videos are made favorites, tagged and put in a new playlist, on the phone too`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops"
        fill(model.pub, ByteArray(10), phone.files)
        open()
        until("the grid") { there("Beach day.mp4") }
        press("☐", 0); press("☐", 0)
        until("two picked") { there("2 picked") }
        shot("videos-picked")
        press("★ Favorite")
        assertEquals("shown at once", 2, app.editor.library.videos.count { it.fav })
        until("the phone has it") { pub(0).fav && pub(1).fav }
        press("🏷 Tags")
        onNode(hasSetTextAction() and hasText("New tags", substring = true)).performTextInput("Snow, sun")
        press("Save")
        until("tags on the phone") { pub(0).tags == listOf("snow", "sun") && pub(1).tags == listOf("snow", "sun") }
        press("📃 Add to playlist ▾"); press("＋ New playlist…")
        onAllNodes(hasSetTextAction()).onLast().performTextInput("Winter")
        press("Make it")
        until("the playlist on the phone") { model.pub.playlists.values.singleOrNull()?.let { it.name == "Winter" && it.mids == listOf(mid(0), mid(1)) } == true }
        until("its own id here") { app.editor.library.playlists.single().id == model.pub.playlists.keys.single() && !app.editor.busy }
        press("📃 Winter")
        until("only its videos") { there("2 videos") }
        press("✏ Rename")
        onAllNodes(hasSetTextAction()).onLast().performTextInput("Our ")
        press("Save")
        until("renamed") { model.pub.playlists.values.single().name.let { it.contains("Our") && it.contains("Winter") } }
        shot("playlist")
        press("🗑 Delete playlist"); press("Delete")
        until("gone") { model.pub.playlists.isEmpty() }
        assertEquals("the videos stay", 6, model.pub.videos.size)
        press("★ Favorites")
        until("only favorites") { there("2 videos") }
    }

    @Test fun `videos are renamed, moved into the vault and deleted once the phone's owner says yes`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops" + "ops2"
        val asked = StubAsks(phone, model)
        fill(model.pub, ByteArray(10), phone.files)
        open()
        until("the phone's features") { app.features.isNotEmpty() }
        press("⋯", 1)
        until("the menu") { there("Move into the vault") }
        shot("video-menu")
        press("✏ Rename…")
        until("its name without its kind") { onAllNodes(hasSetTextAction() and hasText("Beach day")).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasSetTextAction()).onLast().performTextReplacement("Sea")
        shot("rename-video")
        press("Rename")
        until("renamed on the phone") { model.pub.videos.values.any { it.name == "Sea.mp4" } }
        until("and here, by its new id") { there("Sea.mp4") && there("✏ 1 video renamed.") && !there("Beach day.mp4") }
        press("OK")
        press("☐", 1); press("☐", 1)
        press("📱 On the phone ▾"); press("🔒 Move into the vault…")
        until("what happens is said") { there("WhatsApp") }
        shot("move-into-the-vault")
        press("Ask my phone")
        until("waiting for the phone") { there("Say yes on your phone to move 2 videos into the vault") }
        shot("waiting-for-the-phone")
        assertEquals("nothing is moved yet", 6, model.pub.videos.size)
        asked.yes()
        until("moved") { there("🔒 2 videos moved into the vault.") && there("4 videos") && !there("2 picked") }
        assertEquals(2, model.priv.videos.size)
        press("OK")
        press("⋯", 1); press("🗑 Delete from the phone…"); press("Ask my phone")
        until("waiting again") { there("Say yes on your phone to delete 1 video") }
        press("✕ Take it back")
        until("taken back") { there("Taken back. Nothing was deleted.") && asked.waiting == null }
        assertEquals(4, model.pub.videos.size)
    }

    @Test fun `a playlist is put in another order, and an older phone says it needs its update`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops"
        fill(model.pub, ByteArray(10), phone.files)
        model.pub.playlists["p1"] = StubOps.Playlist("p1", "Trip", listOf(0, 1, 2, 3).map(::mid), 5)
        model.publish(phone)
        open()
        until("the phone's features") { app.features.isNotEmpty() }
        press("📃 Trip"); until("its videos") { there("4 videos") }
        press("⋯", 1); press("🗑 Delete from the phone…")
        until("told") { there("Update VB Player on your phone to delete 1 video from here") }
        press("⋯", 1); press("▶ Later")
        until("told again") { there("Update VB Player on your phone to put playlists in another order from here") }
        press("OK")
        phone.features = phone.features + "ops2"
        press("⟳")
        until("the phone was updated meanwhile") { "ops2" in app.features }
        fun order() = model.pub.playlists.getValue("p1").mids.map { it.substring(3, 4) }.joinToString("")
        press("⋯", 1); press("▶ Later")
        until("one later") { order() == "1023" }
        press("⋯", 4); press("⏮ To the start")
        until("the last one first") { order() == "3102" }
        press("☐", 1); press("☐", 1)
        press("⇅ Move ▾"); press("⏭ To the end")
        until("two together to the end") { order() == "3210" || order() == "3201" }
        shot("playlist-order")
    }

    @Test fun `private videos go in folders and back to the gallery, with nothing typed into a text field`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops" + "ops2"
        val asked = StubAsks(phone, model)
        fill(model.priv, ByteArray(10), phone.privateFiles)
        model.video(model.pub, "P".padEnd(22, 'x'), "Public.mp4"); model.publish(phone)
        open()
        until("the phone's features") { app.features.isNotEmpty() }
        press("🔒 Private"); press("🔒 Unlock")
        for (d in phone.realPin) press("$d")
        press("OK")
        until("open") { app.priv.isOpen && there("Beach day.mp4") }
        fun noText() = assertEquals("no text fields", 0, onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        fun type(k: List<Key>) { onAllNodes(isRoot()).onLast().performKeyInput { for (x in k) pressKey(x) }; frames(12) }
        press("☐", 0); press("☐", 0)
        press("📁 Folder ▾"); press("＋ New folder…"); noText()
        shot("new-private-folder")
        type(listOf(Key.S, Key.E, Key.A))
        press("Make it")
        until("on the phone") { model.priv.folders.size == 1 && model.priv.videos.values.count { it.vaultFolder.isNotEmpty() } == 2 }
        val sea = model.priv.folders.single()
        press("📁 $sea"); until("only its videos") { there("2 videos") }
        press("✏ Rename folder"); noText()
        type(listOf(Key.Backspace, Key.Backspace, Key.Backspace, Key.S, Key.U, Key.N))
        press("Save")
        until("renamed, and still open") { model.priv.folders.singleOrNull()?.equals("sun", true) == true && there("2 videos") }
        shot("private-folder")
        press("⋯", 2); press("Out of its folder")
        until("one left") { there("1 videos") && model.priv.videos.values.count { it.vaultFolder.isNotEmpty() } == 1 }
        press("🗑 Delete folder"); press("Delete")
        until("the folder is gone, the videos stay") { model.priv.folders.isEmpty() && there("6 videos") }
        press("⋯", 2); press("🔓 Put back in the gallery…"); press("Ask my phone")
        until("waiting") { there("Say yes on your phone to put 1 video back in the gallery") }
        asked.yes()
        until("back") { there("🔓 1 video back in the gallery.") && there("5 videos") }
        until("in the public list too") { app.library.videos.size == 2 }
        press("⋯", 2); press("✏ Rename…"); noText()
        press("Cancel")
        press("⋯", 2); press("🗑 Delete from the phone…"); press("Ask my phone")
        until("waiting again") { asked.waiting != null && app.priv.asks()?.now?.waiting == true }
        app.priv.lockByOwner()
        until("locked: nothing is said of it any more") { !app.priv.isOpen && !there("Say yes on your phone") }
    }

    @Test fun `clips are rated, named, turned off and deleted from their own tab`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops"
        fill(model.pub, ByteArray(10), phone.files)
        open()
        press("✂ Clips")
        until("the clips") { there("8 clips") }
        press("⇅ Newest first ▾"); press("By video")
        until("sorted") { there("⇅ By video") }
        shot("clips")
        press("☑ All"); until("all") { there("8 picked") }
        press("★ Stars ▾"); press("★★★★")
        until("four stars on the phone") { model.pub.videos.values.flatMap { it.clips }.all { it.rating == 4 } }
        press("Turn off")
        until("off on the phone") { model.pub.videos.values.flatMap { it.clips }.none { it.on } }
        press("Turn on")
        until("on again") { model.pub.videos.values.flatMap { it.clips }.all { it.on } }
        press("✕ Done")
        press("⋯", 1); press("✏ Name…")
        onAllNodes(hasSetTextAction()).onLast().performTextReplacement("The wave")
        press("Save")
        until("named") { model.pub.videos.values.flatMap { it.clips }.count { it.name == "The wave" } == 1 }
        press("⋯", 1); press("🗑 Delete…"); press("Delete")
        until("deleted") { model.pub.videos.values.sumOf { it.clips.size } == 7 }
        until("here too") { there("7 clips") }
    }

    @Test fun `settings, help and the sleep timer`() = runDesktopComposeUiTest(1280, 820) {
        fill(model.pub, ByteArray(10), phone.files)
        open()
        press("⋯"); press("⚙ Settings")
        until("settings") { there("VB Desk $VERSION") }
        shot("settings")
        onAllNodes(isToggleable()).onFirst().performClick()
        frames(12)
        assertTrue(!app.prefs.values.muted)
        press("Done")
        press("⋯"); press("❓ Help and keys")
        until("help") { there("Fill the screen") }
        shot("help")
        press("OK")
        press("⋯"); press("😴 Stop everything in 30 min")
        until("the timer") { app.sleepAt > System.currentTimeMillis() + 29 * 60_000L && there("😴") }
        app.sleepAt = System.currentTimeMillis() + 50
        app.stage.side.add(mid(1))
        until("stopped") { app.sleepAt == 0L && app.stage.side.isEmpty() }
    }

    /* ---------- with real videos ---------- */

    private fun video(): ByteArray {
        assumeTrue("needs -Pvbdesk.realvlc", System.getProperty("vbdesk.realvlc") != null)
        assumeTrue("needs VLC", Vlc.factory.isSuccess)
        val f = tmp.newFile("v.mp4")
        val ok = ProcessBuilder(
            "ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=25:duration=8", "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-c:a", "aac", "-movflags", "+faststart", f.path,
        ).start().waitFor()
        assumeTrue("needs ffmpeg", ok == 0)
        Vlc.warmUp()
        return f.readBytes()
    }

    private fun ComposeUiTest.key(k: Key, char: Char = 0.toChar()) {
        onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(k) }
        frames(12)
    }

    @Test fun `a video plays, goes on to the next, fills the screen, and its clip loops`() = runDesktopComposeUiTest(1280, 820) {
        fill(model.pub, video(), phone.files)
        open(real = true)
        until("VLC") { Vlc.ready }
        press("Beach day.mp4")
        until("a picture and time") { there("0:01.") || there("0:02.") }
        until("the seek bar's length") { there("0:08") }
        shot("player")
        assertTrue("sound off at first", there("🔇 Sound off"))
        press("🔇 Sound off"); until("sound") { there("🔊 100%") }
        press("⏩ 1× ▾"); press("2×"); until("twice as fast") { there("⏩ 2×") }
        press("⏭"); until("the next video") { app.playing?.mid == mid(1) && there("2 of 6") }
        until("it plays") { there("0:01.") || there("0:02.") }
        key(Key.F); until("full screen") { full.value }
        shot("player-full")
        key(Key.F); until("and back") { !full.value }
        key(Key.Spacebar); until("paused") { there("▶") }
        press("☆"); until("a favorite on the phone") { pub(1).fav }
        press("← Back"); until("the list") { app.playing == null && there("Beach day.mp4") }
        press("✂ Clips"); press("✂ Clip of Skiing.mp4")
        until("the clip, looping") { there("🔁 A–B") }
        Thread.sleep(2_500)
        until("still inside it") { there("0:04.") || there("0:05.") }
        shot("clip-loop")
        press("← Back")
    }

    @Test fun `several side by side, and the wall with its own buttons`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops2"
        fill(model.pub, video(), phone.files)
        open(real = true)
        until("VLC") { Vlc.ready }
        until("the grid") { there("Zoo.mp4") }
        repeat(4) { press("☐", 0) }
        press("⊞ Side by side")
        until("four") { there("⊞ 4 videos") }
        Thread.sleep(1_200)
        onAllNodesWithText("Skiing.mp4")[0].performMouseInput { moveTo(center) }
        until("its buttons") { there("⤢ Big") }
        press("🔇", 0)
        until("one has sound") { there("🔊 Skiing.mp4") }
        shot("side-by-side")
        press("⏸ All"); until("paused") { there("▶ All") }
        press("▶ All"); until("going") { there("⏸ All") }
        onAllNodesWithText("Skiing.mp4", substring = true)[0].performMouseInput { moveTo(center) }
        press("✕", 0); until("three") { there("⊞ 3 videos") && app.stage.side.size == 3 }
        press("← Back")
        until("still picked after coming back") { there("4 picked") }
        press("✕ Done")
        press("▦ Wall")
        until("tiles") { there("8 clips") && there("⏸ All") }
        Thread.sleep(1_000)
        shot("wall")
        press("★ Any stars ▾"); press("★★ and up"); until("fewer") { there("2 clips") }
        onAllNodesWithText("Clip of", substring = true)[0].performMouseInput { moveTo(center) }
        press("✕ Off the wall")
        press("✕ For now"); until("one less") { there("↩ Bring back 1") }
        press("↩ Bring back 1"); until("back") { app.stage.offWall.isEmpty() }
        press("✕ All clips"); until("all") { there("8 clips") }
        // For good: gone from the phone's wall too, while the other tiles play on.
        val players = app.stage
        onAllNodesWithText("Clip of", substring = true)[0].performMouseInput { moveTo(center) }
        press("✕ Off the wall"); shot("off-the-wall"); press("✕ For good", part = true)
        fun off() = model.pub.videos.values.sumOf { v -> v.clips.count { it.offWall } }
        until("on the phone") { off() == 1 && there("↩ Bring back 1") }
        until("the library says so too") { app.library.videos.sumOf { v -> v.clips.count { it.offWall } } == 1 && !app.editor.busy }
        assertTrue(players.offWall.size == 1)
        press("↩ Bring back 1"); until("back on the phone's wall") { off() == 0 && there("8 clips") }
    }

    @Test fun `a turned picture and the place a video was left at are kept on the phone`() = runDesktopComposeUiTest(1280, 820) {
        phone.features = phone.features + "ops2"
        fill(model.pub, video(), phone.files)
        open(real = true)
        until("VLC") { Vlc.ready }
        until("the phone's features") { app.features.isNotEmpty() }
        press("Beach day.mp4")
        until("it plays") { there("0:02.") }
        press("🖼 Picture ▾"); shot("picture-menu"); press("↻ Turn right")
        until("turned on the phone") { pub(0).look?.toString()?.contains("90") == true }
        press("🖼 Picture ▾"); press("4:3")
        until("its shape too") { pub(0).look.toString().contains("4:3") && pub(0).look.toString().contains("90") }
        shot("player-turned")
        press("← Back")
        until("its place on the phone") { pub(0).pos > 1_500 }
        val at = pub(0).pos
        assertTrue("$at", at < 8_000)
    }

    @Test fun `the private area has the same screens, with nothing typed into a text field`() = runDesktopComposeUiTest(1280, 820) {
        fill(model.priv, video(), phone.privateFiles)
        model.video(model.pub, "P".padEnd(22, 'x'), "Public.mp4")
        model.publish(phone)
        open(real = true)
        until("VLC") { Vlc.ready }
        until("the phone's features") { app.features.isNotEmpty() }
        press("🔒 Private"); press("🔒 Unlock")
        for (d in phone.realPin) press("$d")
        press("OK")
        until("open") { app.priv.isOpen && there("Beach day.mp4") }
        fun noText() = assertEquals("no text fields", 0, onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        noText()
        press("☐", 0); press("🏷 Tags"); noText()
        onNode(hasText("🏷 New tags", substring = true)).performClick()
        onNode(hasText("🏷", substring = true) and isFocused()).performKeyInput { pressKey(Key.S); pressKey(Key.K); pressKey(Key.I) }
        press("Save")
        until("the private tag on the phone") { model.priv.videos[mid(0)]!!.tags.size == 1 }
        press("✕ Done")
        // The second one: the first is the public tab, above it.
        press("✂ Clips", 1); until("private clips") { there("8 clips") }; noText()
        press("✂ Clip of Skiing.mp4"); until("plays") { there("🔁 A–B") }
        assertTrue("no picture of a private video can be saved", !there("📷"))
        shot("private-player")
        press("← Back")
        app.priv.stage.side.addAll(listOf(mid(0), mid(1)))
        until("side by side") { there("⊞ 2 videos") }
        app.priv.lockByOwner()
        until("locked: everything is gone") { !app.priv.isOpen && app.priv.stage.side.isEmpty() && app.priv.stage.startOf(DeskVideo(mid(1), app.library.videos[0].ref)) == 0L && !there("Skiing") }
    }
}
