package app.videobrowser.player

import android.Manifest
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.ui.Shelves
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.catalog.TasteMath
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.core.os.BundleCompat
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.clips.TrimBar
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.clips.SortActivity
import app.videobrowser.player.player.ZoomState
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.edits.ClipPreview as TimelineClipPreview
import app.videobrowser.player.player.EditPlan as TimelineEditPlan
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.edits.ClipPreview
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.QuickLock
import app.videobrowser.player.data.VaultStorage
import app.videobrowser.player.util.color
import app.videobrowser.player.util.Looks
import app.videobrowser.player.util.buzz
import app.videobrowser.player.ui.Shortcuts
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import app.videobrowser.player.edits.FadeSound
import app.videobrowser.player.edits.FadeMatrix
import app.videobrowser.player.player.GifEncoder
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.data.Exposed
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.ui.LibraryPanel
import app.videobrowser.player.ui.PrivateActivity
import app.videobrowser.player.ui.WallActivity
import app.videobrowser.player.ui.VideoActions
import app.videobrowser.player.ui.Unlock
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Vault
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.player.ScrubPreview
import app.videobrowser.player.player.FineSeekBar
import app.videobrowser.player.player.Frames
import app.videobrowser.player.ui.PicturesActivity
import app.videobrowser.player.data.PrivatePictures
import app.videobrowser.player.edits.JobsActivity
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.util.Format
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.EditPanel
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.edits.ExportStarter
import app.videobrowser.player.edits.FileTools
import app.videobrowser.player.edits.ExportService
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.player.EditPlan.Mark
import app.videobrowser.player.player.KidsLock
import app.videobrowser.player.player.PlaybackService
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayOutcome
import app.videobrowser.player.player.MainBatch
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.player.WallAdvance
import app.videobrowser.player.player.TileGrid
import app.videobrowser.player.ui.ExposedActivity
import app.videobrowser.player.ui.MainActivity
import app.videobrowser.player.pcvault.PcVaultSelection
import app.videobrowser.player.pc.PcActivity
import app.videobrowser.player.net.Dlna
import app.videobrowser.player.catalog.AutoScan
import app.videobrowser.player.catalog.Catalog
import app.videobrowser.player.catalog.CatalogUi
import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.Detector
import app.videobrowser.player.catalog.FoundActivity
import app.videobrowser.player.catalog.FoundMath
import app.videobrowser.player.net.NetActivity
import app.videobrowser.player.net.Shares
import app.videobrowser.player.pc.PcBrowser
import app.videobrowser.player.pc.PcLinks
import app.videobrowser.player.pcvault.PcVaultActivity
import app.videobrowser.player.pcvault.PcVaultExport
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.ui.CleanupActivity
import app.videobrowser.player.ui.PinDialogs
import app.videobrowser.player.ui.ShrinkActivity
import app.videobrowser.player.ui.VaultStorageActivity
import app.videobrowser.player.ui.ContinueWidget
import app.videobrowser.player.ui.LibraryMath
import app.videobrowser.player.ui.StatsActivity
import app.videobrowser.player.ui.DuplicatesActivity
import app.videobrowser.player.player.Gesture
import app.videobrowser.player.player.PracticePlan
import app.videobrowser.player.ui.Walkthroughs
import app.videobrowser.player.ui.Tips
import app.videobrowser.player.ui.Coach
import app.videobrowser.player.ui.Welcome
import app.videobrowser.player.ui.Help
import app.videobrowser.player.data.TrustedApps
import app.videobrowser.player.data.VaultLinks
import app.videobrowser.player.data.VaultProvider
import app.videobrowser.player.player.TrimMath
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.BufferBudget
import app.videobrowser.player.player.BackgroundSound
import app.videobrowser.player.ui.VaultImportActivity
import app.videobrowser.player.ui.VaultShare
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.CrashLog
import app.videobrowser.player.util.findNamed
import app.videobrowser.player.ui.SettingsActivity
import app.videobrowser.player.ui.SideBySide
import app.videobrowser.player.ui.TrashActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream

/**
 * Opens every screen the way the phone would, checks the behaviour that can be checked
 * without real video decoding, and saves a picture of each screen to build/screens/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class ScreensTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val names = listOf(
        "Beach Day 2026.mp4", "Concert - Front Row.mp4", "Kids Soccer Final.mp4", "Lake Sunset.mov",
        "Road Trip Part 2.mp4", "Birthday Cake.mp4", "Snowboarding GoPro.mp4", "Fireworks 4K.mp4",
    )
    private val folders = listOf("Camera", "Camera", "Camera", "Downloads", "Movies", "Camera", "GoPro", "Movies")

    private fun ref(i: Int) = VideoRef(
        uri = "content://media/external/video/media/${i + 1}", name = names[i], size = 50_000_000L * (i + 1),
        durationMs = 60_000L * (i + 3), width = if (i == 7) 3840 else 1920, height = if (i == 7) 2160 else 1080,
        folder = folders[i], modified = 1_790_000_000_000 - i * 86_400_000L, mediaId = (i + 1).toLong(),
    )

    @Before fun setUp() {
        // Load the native graphics engine on this (main) thread first. If its first use is on a
        // background thread (thumbnails, info), it can't find its classes and aborts the test JVM.
        val warm = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        Canvas(warm).drawColor(Color.BLACK)
        // Also its Java-buffer bridge (where the abort happened: "Class not found: java/nio/FloatBuffer"),
        // which is set up lazily and not safely from several thumbnail threads at once.
        val buf = java.nio.ByteBuffer.allocate(warm.byteCount)
        warm.copyPixelsToBuffer(buf)
        buf.rewind()
        warm.copyPixelsFromBuffer(buf)
        val png = java.io.ByteArrayOutputStream().also { warm.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(png)))
        // Android's file provider remembers its folders for the whole process; each test has fresh ones.
        androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            .let { (it.get(null) as java.util.HashMap<*, *>).clear() }
        FakeMedia.refs = names.indices.map { ref(it) }
        FakeMedia.reset()
        Vault.resetForTest()
        Robolectric.setupContentProvider(FakeMedia::class.java, "media")
        Store.resetForTest()
        Store.init(app)
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE)
            // Many of these tests are about sound that's on. That videos start muted has a test of its own.
            .putBoolean("startMuted", false).commit()
        Walkthroughs.stop()
        Privacy.resetForTest()
    }

    private val controllers = mutableListOf<ActivityController<*>>()

    private fun <T : Activity> open(c: ActivityController<T>): T {
        controllers += c
        return c.setup().get()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        Store.resetForTest()
        Taste.resetForTest()
        Exports.resetForTest()
        PlayQueue.resetForTest()
        Prefs.nightSound = false
        VideoFiles.privateDir(app).deleteRecursively()
    }

    private fun idle(rounds: Int = 30) {
        repeat(rounds) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun shot(view: View, name: String) {
        idle(10)
        val dir = File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }
        val bmp = Bitmap.createBitmap(maxOf(1, view.width), maxOf(1, view.height), Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        FileOutputStream(File(dir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shot(a: Activity, name: String) = shot(a.window.decorView, name)

    private fun grant() = shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)

    private fun seedHistory() {
        val r0 = ref(0); val r1 = ref(1); val r7 = ref(7)
        Store.setFavorite(r1, true)
        Store.savePosition(r0, 70_000, r0.durationMs)
        Store.addView(r0)
        Store.addClip(r0, 12_000, 17_500, 1, 4, Zoom(2f, 0.4f, 0.5f))
        Store.addClip(r0, 40_000, 44_000, 2, 3, null)
        Store.addClip(r1, 5_000, 9_000, 1, 5, null)
        Store.addClip(r7, 30_000, 36_000, 1, 2, Zoom(3f, 0.6f, 0.4f))
        Store.addClip(ref(3), 2_000, 6_000, 1, 0, null)
    }

    /** ✂ Where [v] is on screen: fully inside [inside], and not clipped by anything over it. */
    private fun fullyShownIn(v: View, inside: View): Boolean {
        val r = android.graphics.Rect()
        if (!v.isShown || !v.getGlobalVisibleRect(r) || r.width() != v.width || r.height() != v.height) return false
        val box = android.graphics.Rect()
        return inside.getGlobalVisibleRect(box) && box.contains(r)
    }

    /** ✂ The whole time shows: on one line at its size, or (when even the smallest is too wide) all of it on two. */
    private fun wholeTime(v: TextView): Boolean {
        val l = v.layout ?: return false
        val room = v.width - v.paddingLeft - v.paddingRight
        val text = v.text.toString()
        return l.getLineEnd(l.lineCount - 1) == text.length && (0 until l.lineCount).all { l.getEllipsisCount(it) == 0 } &&
            (l.lineCount > 1 || v.paint.measureText(text) <= room + 0.5f)
    }

    private fun clipToolsOnAPhone(shotName: String) {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        a.onVideoReady(t); idle()
        a.onClips(t); idle(10)
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        shot(a, shotName)
        assertTrue("opens on the clipping tools, no start-and-end card first", named(a, "clip:main") == null)
        val px = a.resources.displayMetrics.density
        val landscape = a.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val header = named(a, "clip:header")!!
        assertTrue("one small header row: ${header.height / px} dp", header.height < 48 * px)
        assertNull("no big Compact button in the header", findAll(header).filterIsInstance<TextView>().firstOrNull { it.text.toString() == "Compact" })
        for (icon in listOf("clip:more", "clip:help", "clip:close")) {
            assertTrue("$icon is 48dp wide to tap", named(a, icon)!!.width >= 48 * px - 1)
        }
        fun top(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1]
        fun inView(vararg names: String) {
            for (name in names) {
                val v = named(a, name)
                assertTrue("$shotName: $name in full view without scrolling", v != null && fullyShownIn(v, panel))
            }
            for (name in listOf("clip:timeA", "clip:timeB")) {
                val v = named(a, name) as TextView
                assertTrue("$shotName: $name shows its whole time: ${v.text}", wholeTime(v))
            }
        }
        fun mainButtonWhole(name: String) {
            val save = named(a, name) as TextView
            assertTrue("$name is a big button: ${save.width / px} x ${save.height / px} dp", save.height >= 40 * px && save.width >= 96 * px)
            val words = save.layout
            assertTrue("its words all show: " + save.text, words != null && words.getLineEnd(words.lineCount - 1) == save.text.length &&
                (0 until words.lineCount).all { words.getEllipsisCount(it) == 0 } && words.getLineWidth(words.lineCount - 1) <= save.width)
        }
        val tools = arrayOf("clip:a", "clip:b", "clip:timeA", "clip:timeB", "clip:save", "clip:quick", "clip:trim")
        inView(*tools)
        mainButtonWhole("clip:save")
        for (tab in listOf("clips:tab:mark", "clips:tab:saved", "clips:tab:build")) {
            val l = (named(a, tab) as TextView).layout
            assertTrue("$tab on one line, whole", l != null && l.lineCount == 1 && l.getEllipsisCount(0) == 0)
        }
        assertTrue("the tab showing is selected", named(a, "clips:tab:mark")!!.isSelected && !named(a, "clips:tab:saved")!!.isSelected)
        val tabs = named(a, "clips:tabs")!!
        assertTrue(fullyShownIn(tabs, panel))
        if (landscape) {
            // Low on height: the tabs go beside the title, not in a bar of their own.
            assertTrue("tabs in the header", top(tabs) < top(named(a, "clip:timeA")!!))
        } else {
            // ✂ Mark / ▤ Saved / 🧩 Build: a bar at the bottom, under the tools.
            assertTrue("tabs below the strip", top(tabs) >= top(named(a, "clip:trim")!!) + named(a, "clip:trim")!!.height)
            assertTrue("tabs at the panel's bottom", top(tabs) + tabs.height >= top(panel) + panel.height - panel.paddingBottom - 2)
        }
        // ★ Saved once: the quick categories for it show, and the next A–B and Save clip are still all in view.
        a.setClipMarksForTest(5_000, 20_000); idle()
        named(a, "clip:save")!!.performClick(); idle(10)
        assertTrue("$shotName: the just-saved categories show", named(a, "clip:justSaved")?.isShown == true)
        a.setClipMarksForTest(30_000, 40_000); idle(10)
        shot(a, "$shotName-after-save")
        inView(*tools)
        mainButtonWhole("clip:save")
        // An hour-long video's B time shows whole, however small the room.
        a.setClipMarksForTest(5_000, 5_025_600); idle(10)
        assertTrue((named(a, "clip:timeB") as TextView).text.toString().endsWith("1:23:45.6"))
        inView("clip:timeA", "clip:timeB")
        // ✂ Marking what goes: its button takes Save clip's place, in view.
        a.clipPanelForTest().setRemoveMode(true); idle(10)
        a.setClipMarksForTest(30_000, 40_000); idle(10)
        inView("clip:a", "clip:b", "clip:timeA", "clip:timeB", "clip:remove", "clip:quick", "clip:trim")
        mainButtonWhole("clip:remove")
        a.clipPanelForTest().setRemoveMode(false); idle()
        // The saved clips show above the same bar.
        named(a, "clips:tab:saved")!!.performClick(); idle()
        assertTrue(fullyShownIn(named(a, "clips:tabs")!!, panel) && named(a, "clip:save") == null)
        assertTrue(named(a, "clips:tab:saved")!!.isSelected && !named(a, "clips:tab:mark")!!.isSelected)
        named(a, "clips:tab:mark")!!.performClick(); idle()
        assertTrue(fullyShownIn(named(a, "clip:save")!!, panel))
        a.finish()
    }

    @Test @Config(qualifiers = "w411dp-h914dp-420dpi") fun theClipToolsOpenOnMarkingWithSaveInFullViewAndTheTabsAtTheBottom() {
        clipToolsOnAPhone("clip-panel-after")
    }

    @Test @Config(qualifiers = "w411dp-h914dp-420dpi") fun theClipToolsStillFitWithTheLargestText() {
        // The phone's own large text and VB Player's ⚙ Larger text together.
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        Looks.set(app, textScale = 1.3f)
        try { clipToolsOnAPhone("clip-panel-after-larger-text") } finally { Looks.set(app, textScale = 1f) }
    }

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi") fun theClipToolsFitA720By1600Phone() {
        clipToolsOnAPhone("clip-panel-360")
    }

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi") fun theClipToolsFitA720By1600PhoneAtTheLargestSystemText() {
        // Android's largest font size.
        org.robolectric.RuntimeEnvironment.setFontScale(2.0f)
        clipToolsOnAPhone("clip-panel-360-largest-text")
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi") fun theClipToolsFitAPhoneInLandscape() {
        clipToolsOnAPhone("clip-panel-landscape")
    }

    @Test fun theCompactBarIsInTheClipToolsMenuAndRemembered() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        a.onClips(a.tiles.single()); idle()
        fun pick(label: String) {
            named(a, "clip:more")!!.performClick(); idle()
            val menu = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            val adapter = menu.listView.adapter
            val i = (0 until adapter.count).first { adapter.getItem(it).toString().startsWith(label) }
            shadowOf(menu.listView).performItemClick(i); idle()
        }
        pick("Compact bar")
        assertTrue(Prefs.compactClips && named(a, "clip:save") == null && named(a, "clips:tabs") == null)
        assertTrue("the header stays small, with ⋮", named(a, "clip:more") != null)
        pick("Full clip tools")
        assertTrue(!Prefs.compactClips && named(a, "clip:save")!!.isShown)
        // ⤢ on the compact bar itself brings the full tools back, and that is remembered too.
        pick("Compact bar")
        assertTrue("the compact bar has its own way back", named(a, "clip:full")!!.isShown)
        a.setClipMarksForTest(5_000, 20_000); idle()
        findAll(a.window.decorView).filterIsInstance<TextView>().first { it.isShown && it.text.toString() == "Save" }.performClick(); idle()
        assertTrue("the just-saved categories show under the compact bar", named(a, "clip:justSaved")!!.isShown)
        named(a, "clip:full")!!.performClick(); idle()
        assertTrue(!Prefs.compactClips && named(a, "clip:save")!!.isShown && named(a, "clips:tabs")!!.isShown)
        assertTrue("and in the full tools", named(a, "clip:justSaved")!!.isShown)
        a.finish()
    }

    @Test fun whereItStartsAndEndsSaysToWaitWhileTheLengthIsNotKnown() {
        val unknown = ref(0).copy(durationMs = 0)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(unknown))))
        idle()
        a.onClips(a.tiles.single()); idle()
        a.clipPanelForTest().askMainPart(keepMarks = true); idle()
        assertNull("no card without the length", named(a, "clip:main"))
        assertEquals("Wait until the video has loaded", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        a.finish()
    }

    @Test fun theLookCanBeLightOrTrueBlackWithAnAccentAndLargerTextAndThePlayerStaysDark() {
        grant()
        seedHistory()
        Looks.set(app, theme = Looks.LIGHT, accent = "blue", textScale = 1.3f)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        shot(home, "80-library-light")
        assertEquals("a light library", 0xFFF6F7F9.toInt(), home.color(R.color.bg))
        assertEquals("the accent chosen", 0xFF3B82F6.toInt(), home.color(R.color.accent))
        val title = findAll(home.window.decorView).filterIsInstance<android.widget.TextView>().first { it.text.isNotEmpty() }
        assertEquals("larger text", 1.3f, home.resources.configuration.fontScale, 0.01f)
        assertTrue(title.textSize > 0f)
        // The player stays dark.
        val player = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        assertEquals(app.getColor(R.color.bg), player.color(R.color.bg))
        assertEquals("but takes the accent", 0xFF3B82F6.toInt(), player.color(R.color.accent))
        player.finish()
        // True black; and an open screen is made again when the look changes.
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        Looks.set(app, theme = Looks.BLACK, accent = "green", textScale = 1f)
        val c = Robolectric.buildActivity(SettingsActivity::class.java)
        controllers += c
        val settings = c.setup().get(); idle()
        shot(settings, "81-settings-black")
        assertEquals(0xFF000000.toInt(), settings.color(R.color.bg))
        assertTrue(treeText(settings.window.decorView).contains("Theme") && treeText(settings.window.decorView).contains("True black"))
        Looks.set(app, theme = Looks.DARK)
        assertEquals(0xFF0F1115.toInt(), app.getColor(R.color.bg))
        clips.finish()
    }

    @Test fun theLibraryCanBeInSectionsOrAListAndSortedBySizeOrLength() {
        grant()
        Prefs.libraryGroup = "folder"
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val rows = panel.rowsForTest()
        val headers = rows.filterIsInstance<LibraryMath.Header>()
        assertTrue("$headers", headers.size >= 2)
        assertEquals("every video once", rows.count { it is VideoRef }, headers.sumOf { it.count })
        assertTrue(rows.first() is LibraryMath.Header)
        assertTrue(treeText(home.window.decorView).contains(headers.first().title))
        // ☰ A compact list.
        panel.setListView(true); idle()
        shot(home, "82-library-sections-list")
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        assertEquals(1, (grid.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
        // Smallest first.
        Prefs.libraryGroup = "none"; Prefs.sort = "smallest"; panel.refresh(); idle()
        val sizes = panel.rowsForTest().filterIsInstance<VideoRef>().map { it.size }
        assertEquals(sizes.sorted(), sizes)
        Prefs.sort = "shortest"; panel.refresh(); idle()
        val lengths = panel.rowsForTest().filterIsInstance<VideoRef>().map { it.durationMs }
        assertEquals(lengths.sorted(), lengths)
        panel.setListView(false)
    }

    @Test fun aFolderKeepsItsOwnSortOrder() {
        grant()
        Prefs.libraryGroup = "none"; Prefs.sort = "newest"; Prefs.folderSorts = ""
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        fun menu() = panel.showSort(panel).menu
        fun titles() = menu().let { m -> (0 until m.size()).map { m.getItem(it).title.toString() } }
        fun pick(label: String) {
            val m = menu()
            val item = (0 until m.size()).map { m.getItem(it) }.first { it.title.toString().removePrefix("✓ ") == label }
            m.performIdentifierAction(item.itemId, 0); idle()
        }
        fun names() = panel.shownForTest().map { it.name }
        assertTrue("not in a folder", titles().none { it.startsWith("📁") || it.startsWith("↩") })
        val newest = names()
        // Chosen in Camera: Camera only.
        panel.chooseForTest("folder:Camera"); idle()
        val cameraNewest = names()
        assertTrue(cameraNewest.size > 1)
        assertTrue("${titles()}", titles().first().contains("Camera") && titles().none { it.startsWith("↩") })
        pick("Name")
        val byName = cameraNewest.sortedBy { it.lowercase() }
        assertTrue("a different order", byName != cameraNewest)
        assertEquals(byName, names())
        panel.chooseForTest("all"); idle()
        assertEquals("All videos as they were", newest, names())
        assertEquals("newest", Prefs.sort)
        // The library's order changed: a folder without its own follows, Camera keeps its own.
        pick("Smallest")
        panel.chooseForTest("folder:Movies"); idle()
        assertEquals(panel.shownForTest().map { it.size }.sorted(), panel.shownForTest().map { it.size })
        assertTrue(titles().contains("✓ Smallest"))
        panel.chooseForTest("folder:Camera"); idle()
        assertEquals(byName, names())
        // And back to following the library.
        pick("↩ Same as All videos")
        assertEquals(panel.shownForTest().map { it.size }.sorted(), panel.shownForTest().map { it.size })
        assertEquals("", Prefs.folderSorts)
        home.finish()
    }

    @Test fun draggingAcrossALibraryTileFlipsThroughItsPicturesWithoutOpeningIt() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        val tile = grid.getChildAt(0)
        val y = tile.height * 0.3f
        fun send(act: Int, x: Float) { val e = MotionEvent.obtain(0, 0, act, x, y, 0); tile.dispatchTouchEvent(e); e.recycle() }
        send(MotionEvent.ACTION_DOWN, tile.width * 0.2f)
        for (k in 1..8) send(MotionEvent.ACTION_MOVE, tile.width * (0.2f + k * 0.08f))
        idle()
        val time = tile.findNamed("lib:scrubtime") as android.widget.TextView
        assertTrue(time.text.toString(), time.text.contains(" / "))
        shot(home, "83-library-tile-scrub")
        send(MotionEvent.ACTION_UP, tile.width * 0.84f)
        idle(); tick(1_000); idle()
        assertTrue("the time goes once let go", tile.findNamed("lib:scrubtime") == null)
        assertEquals("nothing opened", null, shadowOf(home).nextStartedActivity)
        assertTrue("nothing picked", !treeText(home.window.decorView).contains("picked"))
        // A tap still plays it.
        tile.performClick(); idle()
        assertEquals(PlayerActivity::class.java.name, shadowOf(home).nextStartedActivity?.component?.className)
    }

    @Test fun libraryWithoutAccess() {
        val a = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        shot(a, "01-library-no-access")
    }

    @Test fun library() {
        grant()
        seedHistory()
        val a = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        shot(a, "02-library")
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi")
    fun libraryWide() {
        grant()
        val a = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        shot(a, "02b-library-wide")
    }

    @Test fun helpOnFirstRun() {
        app.getSharedPreferences("prefs", 0).edit().putBoolean("helpSeen", false).commit()
        grant()
        open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        val d = ShadowDialog.getLatestDialog()
        assertTrue(d.isShowing)
        shot(d.window!!.decorView, "03-how-to")
    }

    private fun player(vararg idx: Int): PlayerActivity {
        val intent = PlayerActivity.intent(app, idx.map { ref(it) })
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, intent))
        idle()
        return a
    }

    @Test fun oneVideo() {
        val a = player(0)
        assertEquals(1, a.tiles.size)
        shot(a, "04-player-one")
        a.finish()
    }

    @Test fun twoVideos() {
        val a = player(0, 1)
        assertEquals(2, a.tiles.size)
        // Sound on the first only.
        assertEquals(1f, a.tiles[0].player.volume, 0f)
        assertEquals(0f, a.tiles[1].player.volume, 0f)
        // The muted one doesn't decode its sound at all (one decoder fewer per muted video).
        fun soundOff(t: app.videobrowser.player.player.VideoTile) =
            androidx.media3.common.C.TRACK_TYPE_AUDIO in t.player.trackSelectionParameters.disabledTrackTypes
        assertTrue(!soundOff(a.tiles[0]) && soundOff(a.tiles[1]))
        a.toggleSound(a.tiles[1])
        assertEquals(0f, a.tiles[0].player.volume, 0f)
        assertEquals(1f, a.tiles[1].player.volume, 0f)
        assertTrue(soundOff(a.tiles[0]) && !soundOff(a.tiles[1]))
        shot(a, "05-player-two")
        a.finish()
    }

    @Test fun playAfterAnErrorTriesAgainAndPlays() {
        val a = player(0)
        val t = a.tiles[0]
        // A failed video sits idle while the player still holds "play" from before.
        t.player.stop()
        assertEquals(androidx.media3.common.Player.STATE_IDLE, t.player.playbackState)
        assertTrue(t.player.playWhenReady)
        t.togglePlay()
        assertTrue("one tap plays again", t.player.playWhenReady)
        assertTrue(t.player.playbackState != androidx.media3.common.Player.STATE_IDLE)
        a.finish()
    }

    @Test fun aDecoderThatCantStartIsTriedAgainBeforeGivingUp() {
        val a = player(0, 1)
        val t = a.tiles[1]
        val busy = androidx.media3.common.PlaybackException("busy", null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        t.handleError(busy)
        assertEquals("no message while trying again", null, t.messageText())
        t.handleError(busy)
        assertEquals(null, t.messageText())
        t.handleError(busy)
        assertTrue("gives up after two tries", t.messageText()!!.contains("this many videos"))
        // Leaving the app while waiting to try again stops waiting and says why it isn't playing.
        val u = a.tiles[0]
        u.handleError(busy)
        assertEquals(null, u.messageText())
        u.pause()
        assertTrue(u.messageText()!!.contains("this many videos"))
        a.finish()
    }

    @Test fun aDecoderThatFailsWhilePlayingIsTriedAgainFromThereBeforeGivingUp() {
        val a = player(0, 1)
        val t = a.tiles[0]
        val failed = androidx.media3.common.PlaybackException("hiccup", null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED)
        t.handleError(failed)
        assertEquals("no message while trying again", null, t.messageText())
        t.handleError(failed)
        assertEquals(null, t.messageText())
        // A third time at the same place: it gives up and says so.
        t.handleError(failed)
        assertTrue(t.messageText() != null)
        // Taken back by the phone: tried again too, and leaving meanwhile says why it isn't playing.
        val u = a.tiles[1]
        val reclaimed = androidx.media3.common.PlaybackException("reclaimed", null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        u.handleError(reclaimed)
        assertEquals(null, u.messageText())
        u.pause()
        assertTrue(u.messageText() != null)
        a.finish()
    }

    @Test fun fourVideosUprightAndWide() {
        val a = player(0, 1, 2, 7)
        assertEquals(4, a.tiles.size)
        assertTrue(a.tiles.all { it.describe().endsWith("compact") })
        shot(a, "06-player-four")
        a.finish()
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi")
    fun fourVideosWide() {
        val a = player(0, 1, 2, 7)
        shot(a, "07-player-four-wide")
        // 2×2 when wide: two tiles side by side in the top row.
        val t = a.tiles
        assertEquals(t[0].top, t[1].top)
        assertTrue(t[2].top > t[0].top)
        a.finish()
    }

    private fun setControls(a: PlayerActivity, show: Boolean) {
        a.javaClass.getDeclaredMethod("setControls", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, show)
        idle()
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi")
    fun controlsAwayVideosGrow() {
        val a = player(0, 1, 2, 7)
        val t = a.tiles[0]
        val shown = t.textureView().layoutParams.width
        val tileW = t.width
        setControls(a, false)
        assertTrue(a.tiles.none { it.controlsVisible() })
        val grown = t.textureView().layoutParams.width
        // 16:9 in a wide 2×2 tile: grows to fill the tile's width.
        assertTrue("picture grows: $shown -> $grown (tile $tileW)", grown > shown * 1.15)
        assertTrue("fills the tile", grown >= t.width - 2)
        shot(a, "07b-player-four-wide-controls-away")
        setControls(a, true)
        assertTrue(a.tiles.all { it.controlsVisible() })
        assertTrue("shrinks back", t.textureView().layoutParams.width <= shown + 2)
        a.finish()
    }

    /** A one-finger drag from (x0, y0) to (x1, y1), sent to [send]: a view, or the screen as a finger's touch comes (window coordinates). */
    private fun drag(send: (MotionEvent) -> Boolean, x0: Float, y0: Float, x1: Float, y1: Float) {
        val t = SystemClock.uptimeMillis()
        send(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y0, 0))
        for (i in 1..10) {
            val f = i / 10f
            send(MotionEvent.obtain(t, t + i * 16L, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0))
        }
        send(MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_UP, x1, y1, 0))
    }

    private fun tapAt(send: (MotionEvent) -> Boolean, x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        send(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        send(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0))
    }

    /** The middle of a view, in its window. */
    private fun middleOf(v: View): Pair<Float, Float> {
        val at = IntArray(2)
        v.getLocationInWindow(at)
        return (at[0] + v.width / 2f) to (at[1] + v.height / 2f)
    }

    @Test fun aFilledPictureCutOffAtItsSidesIsDraggedSidewaysToSeeTheRest() {
        Prefs.fill = true
        // Saved as 3 minutes long, so a swipe that seeks would show (the stand-in media can't open it).
        val long = VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "missing-pan.mp4")).toString(), "pan.mp4", 1, durationMs = 180_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(long))))
        idle()
        val t = a.tiles[0]
        val viewport = t.getChildAt(0)
        val w = viewport.width.toFloat(); val h = viewport.height.toFloat()
        // A wide picture filling an upright screen: its sides are cut off, its top and bottom aren't.
        assertTrue("cut off at the sides: ${t.zoom.slackX}", t.zoom.slackX > w / 4)
        assertEquals(0f, t.zoom.slackY, 0.5f)
        val before = t.player.currentPosition
        drag(viewport::dispatchTouchEvent, w * 0.2f, h / 2, w * 0.8f, h / 2)
        // Moved right with the finger (more of its left side showing), not zoomed in, and the video didn't jump.
        assertEquals(w * 0.6f, t.textureView().translationX, 2f)
        assertEquals(1f, t.zoom.k, 0.001f)
        assertEquals(before.toDouble(), t.player.currentPosition.toDouble(), 1_500.0)
        assertTrue("no seek bubble", t.bubbleText() == null)
        // As far as its edge, and no further.
        repeat(2) { drag(viewport::dispatchTouchEvent, w * 0.1f, h / 2, w * 0.9f, h / 2) }
        assertEquals(t.zoom.slackX, t.textureView().translationX, 1f)
        // Up and down (not cut off that way) still sets the volume.
        val am = app.getSystemService(android.media.AudioManager::class.java)
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 2, 0)
        drag(viewport::dispatchTouchEvent, w * 0.8f, h * 0.8f, w * 0.8f, h * 0.3f)
        assertTrue("volume up", am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) > 2)
        a.finish()
    }

    @Test fun withTheControlsAwayAGrownPictureIsDraggedAndTheyStayAway() {
        val a = player(0, 1, 2, 7)
        // 2×2 upright: tall tiles, so a wide picture grown while the controls are away is cut off at its sides.
        a.toggleGridLayout()
        idle()
        val t = a.tiles[0]
        setControls(a, false)
        val grown = t.textureView().layoutParams.width
        assertTrue("grown past the tile's sides: $grown > ${t.width}", grown > t.width + 4)
        assertTrue(t.zoom.cutOff)
        // Dragged sideways with one finger, the touch coming through the screen as a real one does.
        val (x, y) = middleOf(t)
        drag(a::dispatchTouchEvent, x, y, x - t.width * 0.3f, y)
        idle()
        assertTrue("the controls stay away", a.tiles.none { it.controlsVisible() })
        assertEquals("the picture stays grown", grown, t.textureView().layoutParams.width)
        assertEquals("moved left, as far as its edge", -t.zoom.slackX, t.textureView().translationX, 1f)
        val moved = t.zoom.tx
        assertTrue(moved < -4f)
        // A tap still brings the controls back, without pausing.
        tapAt(a::dispatchTouchEvent, x, y)
        tick(600)
        assertTrue(a.tiles.all { it.controlsVisible() })
        assertTrue("the tap only woke the controls", t.player.playWhenReady)
        // When they drop away again, the picture goes back to where it was moved.
        setControls(a, false)
        assertEquals(moved, t.zoom.tx, 1f)
        a.finish()
    }

    /* ---------- 2.3: organised menus, tabs, settings search, help, tips, tutorials ---------- */

    private fun named(a: Activity, name: String): View? = a.window.decorView.findNamed(name)

    @Test fun theMoreMenuIsInGroupsAndShowsHowThingsAreSet() {
        val a = player(0)
        val t = a.tiles[0]
        named(a, "tile:more")!!.performClick(); idle()
        assertTrue(a.moreShowing())
        val labels = a.morePanelLabels()
        val groups = labels.filter { it.startsWith("# ") }
        assertEquals(listOf("# ✂ Clips and edits", "# ▶ Playback", "# 🖼 Picture", "# ▦ Videos on screen", "# ↗ Share and more", "# ❓ Help"), groups)
        assertTrue("$labels", "Speed [1×]" in labels && "Playback stats [Off]" in labels && "Fill the tiles (crop the edges) [Off]" in labels)
        // Speed is in Playback, Fill in Picture.
        assertTrue(labels.indexOf("Speed [1×]") in labels.indexOf("# ▶ Playback")..labels.indexOf("# 🖼 Picture"))
        assertTrue(labels.indexOf("Fill the tiles (crop the edges) [Off]") > labels.indexOf("# 🖼 Picture"))
        shot(a, "40-more-panel")
        // A row does its thing and the panel closes.
        named(a, "more:22")!!.performClick(); idle()
        assertTrue(!a.moreShowing())
        assertTrue("stats on", t.statsText() != null)
        // Open again: it says so. Back closes it.
        a.onMore(t, t); idle()
        assertTrue("Playback stats [On]" in a.morePanelLabels())
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue(!a.moreShowing() && !a.isFinishing)
        a.finish()
    }

    @Test fun theLibraryHasTabsForVideosClipsAndEdits() {
        grant()
        seedHistory()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        shot(home, "41-library-tabs")
        assertTrue(named(home, "tab:videos")!!.isSelected)
        named(home, "tab:clips")!!.performClick()
        assertEquals(ClipsActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        assertTrue(named(clips, "tab:clips")!!.isSelected)
        shot(clips, "41b-clips-tab")
        // To Edits: this screen makes way, so Back from Edits goes to Videos.
        named(clips, "tab:edits")!!.performClick()
        assertEquals(EditsActivity::class.java.name, shadowOf(clips).nextStartedActivity.component?.className)
        assertTrue(clips.isFinishing)
        val edits = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app)))
        idle()
        named(edits, "tab:videos")!!.performClick()
        assertTrue(edits.isFinishing)
        // 🔒 Private mode: the private area's lists have the tabs too, for the private area, with Lock.
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(ClipsActivity::class.java, Intent(app, ClipsActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        assertTrue(named(priv, "tab:clips")!!.isSelected && named(priv, "tab:lock") != null)
        named(priv, "tab:edits")!!.performClick()
        val next = shadowOf(priv).nextStartedActivity
        assertEquals(EditsActivity::class.java.name, next.component?.className)
        assertTrue("still the private area's", next.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
    }

    @Test fun desktopAccessAsksForNotificationsAndOffersToFixThem() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val s = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        assertNotNull("the hint is a button", named(s, "settings:deskNotes"))
        val sw = findAll(s.window.decorView).filterIsInstance<com.google.android.material.materialswitch.MaterialSwitch>().single { w ->
            findAll(w.parent as View).any { it is TextView && it !is com.google.android.material.materialswitch.MaterialSwitch && it.text.toString() == "🖥 Desktop access" }
        }
        val hint = findAll(sw.parent as View).filterIsInstance<TextView>().joinToString(" ") { it.text.toString() }
        assertFalse("no promise it can't keep: $hint", hint.contains("home Wi-Fi"))
        sw.isChecked = true
        idle()
        assertTrue("asked when it goes on", shadowOf(s).lastRequestedPermission.requestedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS))
        DeskService.stop(s)
    }

    @Test fun settingsCanBeSearchedAndReset() {
        val s = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        val all = s.shownSettings().size
        assertTrue("$all settings", all > 35)
        val search = findAll(s.window.decorView).filterIsInstance<android.widget.EditText>().first()
        search.setText("volume"); idle()
        val found = s.shownSettings()
        assertTrue("$found", found.isNotEmpty() && found.size < 6 && found.all { "volume" in it })
        assertTrue("only the headings with a match", s.shownHeadings() in 1..2)
        shot(s, "42-settings-search")
        search.setText("zzzz"); idle()
        assertTrue(s.shownSettings().isEmpty() && treeText(s.window.decorView).contains("No setting has those words"))
        search.setText(""); idle()
        assertEquals(all, s.shownSettings().size)
        // Reset: the settings go back, privacy and what's saved stay.
        Prefs.skipFwdSecs = 30; Prefs.atEnd = "stop"; Prefs.incognito = true
        Store.setFavorite(ref(1), true)
        click(s.window.decorView, "Reset settings to defaults"); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(10, Prefs.skipFwdSecs)
        assertEquals("repeat", Prefs.atEnd)
        assertTrue("privacy settings are left alone", Prefs.incognito)
        assertTrue(Store.isFavorite(ref(1).key))
    }

    @Test fun helpIsByTopicWithSearchAndEachScreensOwnPage() {
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        val d = Help.show(home); idle()
        val view = d.window!!.decorView
        // Tutorials first, then every topic.
        assertTrue(view.findNamed("help:practice") != null && view.findNamed("help:guide:clip") != null)
        assertTrue(Help.topics.all { view.findNamed("help:${it.id}") != null })
        shot(view, "43-help-topics")
        // A topic opens in place, and goes back.
        view.findNamed("help:clips")!!.performClick(); idle()
        assertTrue(treeText(view).contains("Set A") && view.findNamed("help:private") == null)
        shot(view, "43b-help-topic")
        view.findNamed("help:back")!!.performClick(); idle()
        assertTrue(view.findNamed("help:private") != null)
        // Searching finds pages by their words.
        assertEquals("private", Help.search("pin fingerprint").first().id)
        assertTrue(Help.search("subtitle").any { it.id == "sound" })
        assertTrue(Help.search("zzzz").isEmpty())
        d.dismiss()
        // A screen's "?" opens its own page; the private area's has no tutorials.
        val clipsPage = Help.show(home, "clips"); idle()
        assertTrue(treeText(clipsPage.window!!.decorView).contains("Save clip"))
        clipsPage.dismiss()
        val priv = Help.show(home, tutorials = false); idle()
        assertTrue(priv.window!!.decorView.findNamed("help:practice") == null)
        priv.dismiss()
    }

    @Test fun theFirstStartShowsWelcomeCards() {
        app.getSharedPreferences("prefs", 0).edit().putBoolean("helpSeen", false).commit()
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(30)
        val d = ShadowDialog.getLatestDialog()
        val v = d.window!!.decorView
        assertTrue(d.isShowing && v.findNamed("welcome") != null)
        assertTrue(treeText(v).contains(Welcome.cards[0].title))
        for (i in 1..Welcome.cards.lastIndex) {
            shot(v, "44-welcome-$i")
            v.findNamed("welcome:next")!!.performClick(); idle()
            assertTrue(treeText(v).contains(Welcome.cards[i].title))
        }
        shot(v, "44-welcome-${Welcome.cards.size}")
        // The last card offers the gesture practice, and Start closes the cards.
        assertTrue(v.findNamed("welcome:practice") != null)
        v.findNamed("welcome:next")!!.performClick(); idle()
        assertTrue(!d.isShowing && Prefs.helpSeen)
        // Not again next time.
        val again = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(10)
        assertTrue(ShadowDialog.getLatestDialog() === d)
        again.finish(); home.finish()
    }

    @Test fun eachScreenShowsItsTipsOnce() {
        Prefs.tips = true
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40); tick(1_000); idle()
        val c = Coach.of(home)!!
        assertTrue(c.blocking)
        assertTrue(c.text(), c.text().contains("Tap a video to play it"))
        assertEquals("lib:first", c.target())
        shot(home, "45-tip-library")
        // Next, next… until they're done (a tap anywhere does the same).
        var seen = 1
        while (Coach.of(home) != null && seen < 10) { if (!c.press("Next")) c.press("Got it"); idle(); seen++ }
        assertTrue("several tips, then gone: $seen", seen in 3..6 && Coach.of(home) == null)
        // The library's are done; the player has its own, the first time.
        val a = player(0)
        tick(1_000); idle()
        val pc = Coach.of(a)!!
        assertEquals("tile:more", pc.target())
        shot(a, "45b-tip-player")
        // "No more tips" turns them all off.
        pc.press("No more tips"); idle()
        assertTrue(Coach.of(a) == null && !Prefs.tips)
        a.onClips(a.tiles[0]); idle()
        assertTrue("none for the clip tools now", Coach.of(a) == null)
        a.finish()
        // Shown once each: the library's don't come back.
        Prefs.tips = true
        val home2 = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40); tick(1_000); idle()
        assertTrue(Coach.of(home2) == null)
        // ⚙ "Show the tips again" forgets which were shown.
        val s = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        click(s.window.decorView, "Show the tips again"); idle()
        assertTrue(Prefs.tipsSeen.isEmpty())
    }

    @Test fun theGesturePracticeTicksOffEachGesture() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.practiceIntent(app)))
        idle()
        val card = a.practiceCard()!!
        val t = a.tiles.single()
        assertEquals(Gesture.PAUSE, card.asking())
        shot(a, "46-gesture-practice")
        val viewport = t.getChildAt(0)
        val w = viewport.width.toFloat(); val h = viewport.height.toFloat()
        // A tap waits a moment (it may become a double-tap), and the tick shows for a moment more.
        fun settle() { tick(1_600); idle() }
        // The wrong gesture doesn't count.
        drag(viewport::dispatchTouchEvent, w * 0.2f, h / 2, w * 0.8f, h / 2); settle()
        assertEquals(Gesture.PAUSE, card.asking())
        // Tap to pause, tap to play (each tap waits a moment in case it's a double-tap).
        tapAt(viewport::dispatchTouchEvent, w / 2, h / 2); settle()
        assertEquals(Gesture.PLAY, card.asking())
        tapAt(viewport::dispatchTouchEvent, w / 2, h / 2); settle()
        assertEquals(Gesture.SKIP_AHEAD, card.asking())
        // Double-tap the right side, then the left.
        tapAt(viewport::dispatchTouchEvent, w * 0.9f, h / 2); tapAt(viewport::dispatchTouchEvent, w * 0.9f, h / 2); settle()
        assertEquals(Gesture.SKIP_BACK, card.asking())
        tapAt(viewport::dispatchTouchEvent, w * 0.1f, h / 2); tapAt(viewport::dispatchTouchEvent, w * 0.1f, h / 2); settle()
        assertEquals(Gesture.SEEK, card.asking())
        // Swipes: sideways, up on the right, up on the left.
        drag(viewport::dispatchTouchEvent, w * 0.2f, h / 2, w * 0.8f, h / 2); settle()
        assertEquals(Gesture.VOLUME, card.asking())
        drag(viewport::dispatchTouchEvent, w * 0.8f, h * 0.8f, w * 0.8f, h * 0.4f); settle()
        assertEquals(Gesture.BRIGHTNESS, card.asking())
        drag(viewport::dispatchTouchEvent, w * 0.2f, h * 0.8f, w * 0.2f, h * 0.4f); settle()
        assertEquals(Gesture.HOLD, card.asking())
        // "Skip this one" moves on without doing it; the rest are done on the video.
        named(a, "practice:skip")!!.performClick(); idle()
        assertEquals(Gesture.ZOOM, card.asking())
        t.presetZoom(Zoom(2f, 0.5f, 0.5f)); t.onGesture?.invoke(Gesture.ZOOM); settle()
        assertEquals(Gesture.PAN, card.asking())
        drag(viewport::dispatchTouchEvent, w * 0.5f, h / 2, w * 0.3f, h / 2); settle()
        assertEquals(Gesture.WHOLE, card.asking())
        t.resetZoom(); settle()
        assertTrue(card.finished && card.text().startsWith("✓"))
        // The practice video isn't one of yours: it leaves nothing in the history.
        assertTrue(Store.all().none { it.ref.name == "Gesture practice" })
        named(a, "practice:end")!!.performClick()
        assertTrue(a.isFinishing)
    }

    @Test fun gesturesTurnedOffAreLeftOutOfThePractice() {
        val all = PracticePlan.steps(10, 10, true, true, true, 2f, true)
        assertEquals(11, all.size)
        val few = PracticePlan.steps(0, 0, false, false, false, 0f, false)
        assertEquals(listOf("PAUSE", "PLAY", "ZOOM", "PAN", "WHOLE"), few.map { it.gesture.name })
        assertTrue(few.last().text.contains("zoom number"))
    }

    @Test fun showMeHowWalksThroughSavingAClipAcrossScreens() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        Walkthroughs.start(home, "clip"); idle()
        val first = Coach.of(home)!!
        assertTrue(!first.blocking)
        assertTrue(first.text().contains("Tap a video to play it"))
        assertEquals("lib:first", first.target())
        shot(home, "47-walkthrough-library")
        // In the player, it carries on by itself: ✂ next.
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Trip.mp4")))))
        idle(); tick(700); idle()
        fun now() = Coach.of(a)!!
        assertEquals("tile:clips", now().target())
        named(a, "tile:clips")!!.performClick(); idle(); tick(700); idle()
        assertEquals("clip:a", now().target())
        shot(a, "47b-walkthrough-clip-tools")
        val t = a.tiles[0]
        t.player.seekTo(10_000); idle()
        named(a, "clip:a")!!.performClick(); idle(); tick(700); idle()
        assertEquals("clip:b", now().target())
        t.player.seekTo(20_000); idle()
        named(a, "clip:b")!!.performClick(); idle(); tick(700); idle()
        assertEquals("clip:save", now().target())
        named(a, "clip:save")!!.performClick(); idle(); tick(700); idle()
        assertEquals(1, Store.clips(t.ref!!.key).size)
        assertTrue(now().text(), now().text().startsWith("Saved."))
        assertTrue(now().press("Done"))
        assertTrue(Walkthroughs.active == null && Coach.of(a) == null)
        a.finish()
    }

    @Test fun walkthroughsCanBeSkippedStoppedAndNeedClipsForTheWall() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        // The clip wall with no clips yet: it shows how to save one first.
        Walkthroughs.start(home, "wall"); idle()
        assertEquals("clip", Walkthroughs.active?.guide?.id)
        // With a clip: the wall's own steps.
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Walkthroughs.start(home, "wall"); idle()
        assertEquals("tab:clips", Coach.of(home)!!.target())
        // Skip moves on; Stop ends it.
        Coach.of(home)!!.press("Skip this step"); idle()
        assertEquals(1, Walkthroughs.active?.index)
        Coach.of(home)!!.press("Stop"); idle()
        assertTrue(Walkthroughs.active == null && Coach.of(home) == null)
        // Hiding a video: the long-press is noticed.
        Walkthroughs.start(home, "hide"); idle()
        assertEquals("lib:first", Coach.of(home)!!.target())
        named(home, "lib:first")!!.performLongClick(); idle(); tick(700); idle()
        assertEquals("lib:hide", Coach.of(home)!!.target())
        Walkthroughs.stop(home)
    }

    @Test fun tutorialModeShowsHowDoIAndItsGuidesFollowWhatYouDo() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        assertTrue("off by default: no 🎓", named(home, "lib:howto") == null)
        // ⚙ Settings → 🎓 Tutorial mode.
        val settings = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        assertTrue(treeText(settings.window.decorView).contains("🎓 Tutorial mode"))
        Prefs.tutorialMode = true
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        panel.refresh(); idle()
        // 🎓 → How do I…?, by where you'd use it.
        named(home, "lib:howto")!!.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val t = treeText(d.window!!.decorView)
        assertTrue(t, t.contains("📚 YOUR LIBRARY") && t.contains("Make a playlist") && t.contains("Put Continue watching on the home screen"))
        shot(d.window!!.decorView, "96-how-do-i")
        // 👣 Show only some videos: it notices each step done.
        d.window!!.decorView.findNamed("howto:filter")!!.performClick(); idle()
        assertEquals("filter", Walkthroughs.active?.guide?.id)
        assertEquals("lib:filter", Coach.of(home)!!.target())
        Prefs.libraryFilters = LibraryMath.Filters(length = "short"); panel.refresh(); idle(); tick(700); idle()
        assertEquals(1, Walkthroughs.active?.index)
        assertEquals("chip:filters", Coach.of(home)!!.target())
        named(home, "chip:filters")!!.performClick(); idle(); tick(700); idle()
        assertEquals("the last step", 2, Walkthroughs.active?.index)
        Coach.of(home)!!.press("Done"); idle()
        assertTrue(Walkthroughs.active == null)
        // 👣 Make a playlist: the chip it rings is the new playlist's, whatever it's called.
        Walkthroughs.start(home, "playlist"); idle()
        named(home, "lib:first")!!.performLongClick(); idle(); tick(700); idle()
        assertEquals("lib:pickmore", Coach.of(home)!!.target())
        val made = Store.newPlaylist("Road trip", listOf(ref(0)), private = false); idle(); tick(700); idle()
        assertEquals("chip:list:*", Coach.of(home)!!.target())
        panel.clearSelection(); idle()
        named(home, "chip:list:${made.id}")!!.performClick(); idle(); tick(700); idle()
        assertEquals("lib:listplay", Coach.of(home)!!.target())
        Walkthroughs.stop(home)
        // 👣 One done outside VB Player (the home screen): read each step, then Next.
        Walkthroughs.start(home, "widget"); idle()
        Coach.of(home)!!.press("Next"); idle()
        Coach.of(home)!!.press("Next"); idle()
        assertEquals(2, Walkthroughs.active?.index)
        Coach.of(home)!!.press("Done"); idle()
        assertTrue(Walkthroughs.active == null)
        Prefs.tutorialMode = false
    }

    @Test fun picksCanBeHiddenAndUnhiddenFromTheBar() {
        grant()
        Privacy.setPin("2468")
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        // The bar: how many, 🔒 Hide and ▦ Play side by side.
        val bar = treeText(home.window.decorView)
        assertTrue(bar, bar.contains("2 picked") && bar.contains("🔒 Hide") && bar.contains("▦ Play"))
        shot(home, "62-picked-hide")
        named(home, "lib:hide")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick(); idle()
        assertTrue(Store.isPrivate(ref(0).key) && Store.isPrivate(ref(1).key))
        assertTrue("gone from the library", !treeText(home.window.decorView).contains(names[0]))
        // In the private area the same place says 🔓 Unhide.
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val pgrid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        pgrid.getChildAt(0).performLongClick(); idle()
        assertTrue(treeText(priv.window.decorView).contains("🔓 Unhide"))
        named(priv, "lib:hide")!!.performClick(); idle()
        assertEquals("one back in the library", 1, listOf(ref(0), ref(1)).count { !Store.isPrivate(it.key) })
    }

    /** Runs the main thread until the vault's move has finished copying, then a little more (removing the originals). */
    private fun waitForVault() {
        // A dialog's button runs its action on the next turn of the main thread.
        idle(5)
        val until = System.currentTimeMillis() + 20_000
        while (Vault.busy() && System.currentTimeMillis() < until) idle(2)
        assertTrue("the move finished", !Vault.busy())
        idle(40)
    }

    private fun dialogText(d: android.app.Dialog) = treeText(d.window!!.decorView)

    @Test fun hidingAGalleryVideoMovesItOutOfTheGalleryIntoTheVaultAndUnhidePutsItBack() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(300_000) { (it * 31 % 251).toByte() }
        // A clip and a resume point, which must come along.
        val clip = Store.addClip(ref(0), 5_000, 9_000, 0, 0, null)
        Store.savePosition(ref(0), 42_000, ref(0).durationMs)
        val homeC = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(homeC)
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        named(home, "lib:hide")!!.performClick(); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(dialogText(ask), dialogText(ask).contains("WhatsApp") && dialogText(ask).contains("uninstalling VB Player"))
        shot(ask.window!!.decorView, "63-hide-into-the-vault")
        ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault()
        // In the vault: the same bytes, its own name and size (so the same clips), private.
        val e = Vault.entries(app).single()
        assertTrue("the same video", FakeMedia.data.contentEquals(e.file.readBytes()))
        assertEquals(ref(0).key, e.ref.key)
        assertTrue("inside VB Player's own storage", e.file.canonicalPath.startsWith(app.filesDir.canonicalPath))
        assertEquals("taken out of the gallery", listOf(Uri.parse(ref(0).uri)), FakeMedia.deleted)
        assertTrue(Store.isPrivate(e.ref.key))
        val rec = Store.get(e.ref.key)!!
        assertEquals("the saved data points at the vault's copy", e.ref.uri, rec.ref.uri)
        assertEquals(listOf(clip.id), rec.clips.map { it.id })
        assertEquals(42_000L, rec.pos)
        assertTrue("gone from the library", !treeText(home.window.decorView).contains(names[0].substringBeforeLast('.')))
        // In the private area, with no notice (nothing hidden is left in the gallery).
        // The private area opens over it (the library screen is paused, as on the phone).
        homeC.pause()
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        assertTrue(treeText(priv.window.decorView).contains(Vault.FOLDER))
        assertTrue("no notice", named(priv, "lib:ingallery")?.visibility != View.VISIBLE)
        shot(priv, "64-private-vault")
        // 🔓 Unhide: back in the gallery, in the folder it came from.
        val pgrid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        pgrid.getChildAt(0).performLongClick(); idle()
        named(priv, "lib:hide")!!.performClick(); idle()
        val back = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(dialogText(back), dialogText(back).contains("back in the gallery"))
        back.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault()
        val put = FakeMedia.inserted.single()
        assertEquals("DCIM/Camera/", put.values.getAsString(android.provider.MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(names[0], put.values.getAsString(android.provider.MediaStore.MediaColumns.DISPLAY_NAME))
        assertTrue("the same video", FakeMedia.data.contentEquals(put.file.readBytes()))
        assertTrue("out of the vault", Vault.entries(app).isEmpty())
        assertTrue(!Store.isPrivate(ref(0).key))
        assertEquals(listOf(clip.id), Store.get(ref(0).key)!!.clips.map { it.id })
        assertTrue(Store.get(ref(0).key)!!.ref.uri.startsWith("content://media/"))
    }

    @Test fun whenAndroidWontRemoveTheGallerysCopyTheVaultKeepsItsOwnAndThePrivateAreaSaysSo() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        FakeMedia.deleteAllowed = false
        // One hidden the old way (only in VB Player), still in the gallery.
        Store.setPrivate(listOf(ref(2)), true)
        val homeC = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(homeC)
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        named(home, "lib:hide")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault()
        // Android's own "allow" box can't be shown here, so VB Player says it's still in the gallery.
        val still = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(dialogText(still), dialogText(still).contains("still see it there"))
        still.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); idle()
        assertEquals("the vault has its copy", listOf(ref(0).key), Vault.entries(app).map { it.ref.key })
        assertTrue(FakeMedia.deleted.isEmpty())
        // The private area counts both, once each, and offers to move them.
        // The private area opens over it (the library screen is paused, as on the phone).
        homeC.pause()
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val note = named(priv, "lib:ingallery")!!
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(treeText(note), treeText(note).contains("2 hidden videos are still in the phone's gallery"))
        val shown = treeText(priv.window.decorView)
        assertEquals("the vault's copy shows, not the gallery's too", 1, Regex(Regex.escape(names[0].substringBeforeLast('.'))).findAll(shown).count())
        shot(priv, "65-still-in-the-gallery")
        // Allowed now: both leave the gallery (the one already copied isn't copied again).
        FakeMedia.deleteAllowed = true
        named(priv, "lib:movein")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault()
        assertEquals(setOf(ref(0).uri, ref(2).uri), FakeMedia.deleted.map { it.toString() }.toSet())
        assertEquals(setOf(ref(0).key, ref(2).key), Vault.entries(app).map { it.ref.key }.toSet())
        assertTrue(Store.isPrivate(ref(0).key) && Store.isPrivate(ref(2).key))
        idle(60)
        assertTrue("the notice goes", note.visibility != View.VISIBLE)
    }

    private fun pickedMenu(panel: LibraryPanel, r: VideoRef): String {
        panel.selectForTest(listOf(r))
        panel.selectionMenu(panel); idle()
        val sheet = ShadowDialog.getLatestDialog()
        return dialogText(sheet).also { sheet.dismiss(); idle() }
    }

    /** The vault has a copy of [r], and Android left the gallery's original where it was. */
    private fun copiedButStillInTheGallery(r: VideoRef): VideoRef {
        Store.setPrivate(listOf(r), true)
        Vault.start(app, listOf(r), into = true)
        waitForVault()
        Vault.take()
        return Vault.entries(app).single { it.from == r.uri }.ref
    }

    @Test fun aVideoInTheVaultCanBeTakenOutOfTheGalleryFromInsideTheVault() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        val copy = copiedButStillInTheGallery(ref(0))
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val panel = findView(priv.window.decorView, LibraryPanel::class.java)!!
        // The notice doesn't offer to move in what is in already.
        val note = named(priv, "lib:ingallery")!!
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(treeText(note), treeText(note).contains("The vault has its copy already") && treeText(note).contains("Take it out of the gallery"))
        // Picked in the vault: the way out of the gallery is in its menu.
        assertTrue(pickedMenu(panel, copy).contains("🔒 Take out of the phone's gallery"))
        panel.onSelectionAction(LibraryPanel.MENU_OUT_OF_GALLERY); idle()
        val box = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(dialogText(box), dialogText(box).contains("the only copy"))
        box.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault()
        assertEquals("only the gallery's original goes", listOf(ref(0).uri), FakeMedia.deleted.map { it.toString() })
        val kept = Vault.entries(app).single()
        assertEquals("the vault's copy is the same one, not a second", copy.uri, kept.ref.uri)
        assertTrue("and whole", FakeMedia.data.contentEquals(kept.file.readBytes()))
        assertTrue(Store.isPrivate(ref(0).key))
        idle(60)
        assertTrue("the notice goes", note.visibility != View.VISIBLE)
        val after = pickedMenu(panel, kept.ref)
        assertTrue("nothing left to take out", after.contains("🔓 Unhide") && !after.contains("🔒 Take out"))
    }

    /** The words of the box now open, or nothing. */
    private fun boxNow() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.let { dialogText(it) }.orEmpty()

    @Test fun afterAMoveVBPlayerSaysWhenAnotherCopyIsStillInTheGallery() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        // The same file again, under another name, in Download.
        val again = ref(0).copy(uri = "content://media/external/video/media/70", mediaId = 70, name = "VID-0001.mp4", folder = "Download")
        FakeMedia.refs = FakeMedia.refs + again
        val homeC = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(homeC)
        idle(40)
        home.actionsForTest().confirmHide(listOf(ref(0))) {}; idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault(); Exposed.awaitForTest(); idle(5)
        val said = boxNow()
        assertTrue(said, said.contains("Another copy is still in the gallery") && said.contains("What can other apps see?"))
        assertFalse("no names out here", said.contains("VID-0001") || said.contains(names[0]))
        assertTrue("only the one hidden left", FakeMedia.refs.any { it.uri == again.uri })
        shot(ShadowDialog.getLatestDialog().window!!.decorView, "vault-1-another-copy")
        ShadowDialog.getLatestDialog().dismiss()
        // From the private area: the check shows it, and takes it out.
        homeC.pause()
        Privacy.unlock()
        val check = open(Robolectric.buildActivity(ExposedActivity::class.java))
        fun looked() { for (i in 0 until 600) { idle(2); Exposed.awaitForTest(); if (!check.lookingForTest() && !Vault.busy()) break }; idle(5) }
        looked()
        val shown = treeText(check.window.decorView)
        assertTrue(shown, shown.contains("1 copy other apps can see") && shown.contains("The same file again, in “Download”"))
        shot(check, "vault-2-what-other-apps-see")
        named(check, "exposed:out0")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault(); looked()
        assertTrue("gone from the gallery", FakeMedia.refs.none { it.uri == again.uri })
        assertEquals("the vault still has the one", 1, Vault.entries(app).size)
        assertTrue(treeText(check.window.decorView).contains("✓ No copy found"))
        shot(check, "vault-3-nothing-left")
    }

    @Test fun aMoveWithNoOtherCopySaysNothingMore() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        home.actionsForTest().confirmHide(listOf(ref(0))) {}; idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitForVault(); Exposed.awaitForTest(); idle(5)
        assertEquals("", boxNow())
    }

    @Test fun aVaultVideoRenamedWhileItsOriginalIsStillInTheGalleryKeepsTheNoticeAndStaysOutOfTheLibrary() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        val copy = copiedButStillInTheGallery(ref(0))
        val homeC = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(homeC)
        idle(20)
        homeC.pause()
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        home.actionsForTest().renameNow(copy, "Holiday.mp4", askAgain = false)
        idle(60)
        assertEquals("Holiday.mp4", Vault.entries(app).single().ref.name)
        assertTrue("the gallery's, by its old name, is hidden still", Store.isPrivate(ref(0).key))
        val panel = findView(priv.window.decorView, LibraryPanel::class.java)!!
        // As left by VB Player before 4.26: the old name no longer hidden.
        Store.setPrivate(listOf(ref(0)), false)
        panel.reload(); idle(60)
        val note = named(priv, "lib:ingallery")!!
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(treeText(note), treeText(note).contains("1 hidden video is still in the phone's gallery"))
        assertTrue(Store.isPrivate(ref(0).key))
    }

    @Test fun whenTheOriginalStaysInTheGalleryVBPlayerSaysWhyAndHowToFinish() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(120_000) { 7 }
        FakeMedia.deleteAllowed = false
        copiedButStillInTheGallery(ref(0))
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        fun takeOut(): String {
            named(priv, "lib:movein")!!.performClick(); idle()
            (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            waitForVault()
            return dialogText(ShadowDialog.getLatestDialog())
        }
        // Android gives no question to ask.
        val none = takeOut()
        assertTrue(none, none.contains("wouldn't let VB Player ask") && none.contains("All files access"))
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); idle()
        // Android asks, and the answer is no.
        FakeMedia.trashConfirmation = PendingIntent.getActivity(app, 7, Intent("test.delete"), PendingIntent.FLAG_IMMUTABLE)
        takeOut()
        val asked = shadowOf(priv).lastIntentSenderRequest
        assertNotNull("Android's question opens", asked)
        priv.activityResultRegistry.dispatchResult(asked.requestCode, android.app.Activity.RESULT_CANCELED, null)
        idle()
        val no = dialogText(ShadowDialog.getLatestDialog())
        assertTrue(no, no.contains("the answer wasn't Allow") && no.contains("tap Allow"))
        // “All files access”, turned on in Android's settings: back in VB Player the original goes, with no question.
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(priv).nextStartedActivity.action)
        assertTrue("nothing goes before that", FakeMedia.deleted.isEmpty())
        assertEquals("the vault's copy is safe throughout", 1, Vault.entries(app).size)
    }

    /** Types [name] into the open ✏ box and saves. */
    private fun typeName(name: String) {
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val box = d.window!!.decorView.findNamed("rename:box") as android.widget.EditText
        box.setText(name)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle(40)
    }

    @Test fun videosPickedInTheLibraryGoInAPlaylistThatPlaysThemInOrderInOneTile() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        // Two picked (in the grid's order), then ⋯ → 📃 Add to a playlist → ＋ New.
        grid.getChildAt(1).performLongClick(); idle()
        grid.getChildAt(0).performClick(); idle()
        panel.onSelectionAction(LibraryPanel.MENU_ADD_LIST); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue("only ＋ New so far", ask.listView.adapter.count == 1)
        ask.listView.performItemClick(null, 0, 0); idle()
        typeName("Road trip")
        val made = Store.playlists().single()
        assertEquals("Road trip", made.name)
        assertEquals("in the order picked", listOf(ref(1).name, ref(0).name), made.videos.map { it.name })
        // Its chip shows its videos, in its order, with ▶ and 🔀 over them.
        named(home, "chip:list:${made.id}")!!.performClick(); idle()
        assertEquals(listOf(ref(1).name, ref(0).name), panel.rowsForTest().filterIsInstance<VideoRef>().map { it.name })
        assertTrue(treeText(home.window.decorView).contains("📃 Road trip · 2 videos"))
        shot(home, "90-playlist")
        // A third added from the library: at the end; ⬆ moves it to the top.
        named(home, "chip:all")!!.performClick(); idle()
        grid.getChildAt(2).performLongClick(); idle()
        panel.onSelectionAction(LibraryPanel.MENU_ADD_LIST); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).listView.performItemClick(null, 0, 0); idle()
        assertEquals(listOf(ref(1).name, ref(0).name, ref(2).name), Store.playlist(made.id)!!.videos.map { it.name })
        panel.chooseForTest("list:${made.id}")
        val g2 = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        g2.measure(0, 0); g2.layout(0, 0, 1000, 3000); idle()
        g2.getChildAt(2).performLongClick(); idle()
        panel.onSelectionAction(LibraryPanel.MENU_LIST_TOP); idle()
        assertEquals(listOf(ref(2).name, ref(1).name, ref(0).name), Store.playlist(made.id)!!.videos.map { it.name })
        // ▶ Play: the player, given them as the playlist.
        named(home, "lib:listplay")!!.performClick(); idle()
        val started = shadowOf(home).nextStartedActivity
        assertEquals("Road trip", started.getStringExtra(PlayerActivity.EXTRA_LIST))
        // One tile, each video whole, one after another; it comes back as it was when Android makes the screen again.
        val c = Robolectric.buildActivity(PlayerActivity::class.java, started)
        controllers += c
        c.setup(); idle()
        val a = c.get()
        assertEquals(1, a.tiles.size)
        val t = a.tiles[0]
        assertEquals(VideoTile.Mode.CLIPS, t.mode)
        assertEquals("Road trip", t.listName)
        assertEquals(listOf(ref(2).name, ref(1).name, ref(0).name), t.playlist.map { it.name })
        assertEquals("whole videos, not their clips", 3, t.player.mediaItemCount)
        assertTrue(treeText(a.window.decorView).contains("📃 Road trip · 1/3"))
        c.recreate(); idle()
        val b = c.get().tiles.single()
        assertEquals("Road trip", b.listName)
        assertEquals(3, b.player.mediaItemCount)
        // ✏ and 🗑 from the bar's ⋯; the videos stay.
        panel.onListAction(LibraryPanel.MENU_LIST_RENAME); idle()
        typeName("Summer")
        assertEquals("Summer", Store.playlist(made.id)!!.name)
        panel.onListAction(LibraryPanel.MENU_LIST_DELETE); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(Store.playlists().isEmpty())
        assertTrue("back to all the videos", named(home, "lib:listbar") == null)
    }

    @Test fun theLibraryFiltersByLengthShapeQualityAndWatchedAndOneTapClearsThem() {
        grant()
        // ref(1) was filmed upright: stored wide, turned 90° to be shown.
        FakeMedia.rotations[ref(1).mediaId] = 90
        Store.savePosition(ref(2), 30_000, ref(2).durationMs)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        fun shownNames() = panel.rowsForTest().filterIsInstance<VideoRef>().map { it.name }.toSet()
        val all = shownNames()
        // 🔎 → 4K → Show: only the 4K one.
        named(home, "lib:filter")!!.performClick(); idle()
        var d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        shot(d.window!!.decorView, "91-library-filters")
        d.window!!.decorView.findNamed("filter:quality:4k")!!.performClick()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(setOf(ref(7).name), shownNames())
        assertTrue("the chip says so", treeText(home.window.decorView).contains("🔎 4K"))
        // Remembered, and changed: upright only (by how it's shown, not how it's stored), and started.
        named(home, "lib:filter")!!.performClick(); idle()
        d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        d.window!!.decorView.findNamed("filter:quality:any")!!.performClick()
        d.window!!.decorView.findNamed("filter:shape:tall")!!.performClick()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(setOf(ref(1).name), shownNames())
        Prefs.libraryFilters = LibraryMath.Filters(watched = "started"); panel.refresh(); idle()
        assertEquals(setOf(ref(2).name), shownNames())
        // ✕ on the 🔎 chip: all of them again.
        named(home, "chip:filters")!!.performClick(); idle()
        assertEquals(all, shownNames())
        assertTrue(!Prefs.libraryFilters.any && named(home, "chip:filters") == null)
    }

    /** Two fingers on [v], from [from] px apart to [to] px apart, around its middle, in [steps] moves. */
    private fun pinch(v: View, from: Float, to: Float, steps: Int = 8) {
        val cx = v.width / 2f; val cy = v.height / 2f
        val t0 = android.os.SystemClock.uptimeMillis()
        fun props() = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun coords(gap: Float) = arrayOf(
            MotionEvent.PointerCoords().apply { x = cx - gap / 2; y = cy; pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { x = cx + gap / 2; y = cy; pressure = 1f; size = 1f },
        )
        fun ev(action: Int, n: Int, gap: Float, dt: Long) =
            MotionEvent.obtain(t0, t0 + dt, action, n, props().copyOf(n).requireNoNulls(), coords(gap).copyOf(n).requireNoNulls(), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        v.dispatchTouchEvent(ev(MotionEvent.ACTION_DOWN, 1, from, 0))
        v.dispatchTouchEvent(ev(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, from, 10))
        for (i in 1..steps) v.dispatchTouchEvent(ev(MotionEvent.ACTION_MOVE, 2, from + (to - from) * i / steps, 10L + i * 16))
        v.dispatchTouchEvent(ev(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, to, 20L + steps * 16))
        v.dispatchTouchEvent(ev(MotionEvent.ACTION_UP, 1, to, 30L + steps * 16))
        idle()
    }

    @Test fun pinchingTheLibraryMakesTheTilesBiggerOrSmaller() {
        grant()
        Prefs.columns = 2
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        fun across() = (grid.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount
        val start = across()
        // Fingers spread: bigger tiles, fewer across; together: smaller, more across.
        pinch(panel, 200f, 520f)
        assertEquals(1, Prefs.columns)
        assertEquals(start - 1, across())
        pinch(panel, 600f, 150f)
        assertTrue("smaller again: ${Prefs.columns}", Prefs.columns >= 2)
        assertTrue(across() > start - 1)
        // No video opened, and nothing picked, by the fingers.
        assertEquals(null, shadowOf(home).nextStartedActivity)
        assertTrue(!panel.picking())
    }

    @Test fun marksAreMadeWhileWatchingShowOnTheBarAndJumpBackAndForth() {
        val v = longRef("Lecture.mp4", 200_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles.single()
        // ⋯ → 📍 Mark this moment, twice.
        t.player.seekTo(50_000); idle()
        a.onMoreItem(t, 47, t); idle()
        t.player.seekTo(150_000); idle()
        a.onMoreItem(t, 47, t); idle()
        assertEquals(listOf(50_000L, 150_000L), Store.marks(v.key))
        // Ticks on the bar, where they are in the video.
        a.onUserActivity(); idle(); tick(300); idle()
        val bar = findAll(t).filterIsInstance<app.videobrowser.player.player.FineSeekBar>().single()
        assertEquals(listOf(0.25f, 0.75f), bar.marks.toList())
        // The list: ⏮ from 2:40 goes to 2:30's mark, again to 0:50's.
        t.player.seekTo(160_000); idle()
        var d = a.showMarks(t); idle()
        shot(d.window!!.decorView, "92-marks")
        d.window!!.decorView.findNamed("marks:prev")!!.performClick(); idle()
        assertEquals(150_000L, t.player.currentPosition)
        assertTrue(t.toMark(next = false)); idle()
        assertEquals(50_000L, t.player.currentPosition)
        assertTrue("none before the first", !t.toMark(next = false))
        assertTrue(t.toMark(next = true)); idle()
        assertEquals(150_000L, t.player.currentPosition)
        // ✕ deletes one; it comes off the bar.
        d = a.showMarks(t); idle()
        d.window!!.decorView.findNamed("marks:del0")!!.performClick(); idle()
        assertEquals(listOf(150_000L), Store.marks(v.key))
        tick(300); idle()
        assertEquals(listOf(0.75f), bar.marks.toList())
        a.finish()
    }

    @Test fun aHighlightReelIsMadeFromAVideosMarks() {
        val v = longRef("Match.mp4", 600_000)
        Store.addMark(v, 60_000); Store.addMark(v, 62_000); Store.addMark(v, 300_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles.single()
        // 📍 Marks → ✨ Highlight reel: how long each moment, then it's in 🧩 Timeline.
        val d = a.showMarks(t); idle()
        d.window!!.decorView.findNamed("marks:reel")!!.performClick(); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val first = ask.listView.adapter.getItem(0).toString()
        assertTrue(first, first.startsWith("5 s around each mark: 2 moments"))
        shadowOf(ask.listView).performItemClick(0); idle()
        val reel = Store.edits().single { it.name == "✨ Match highlights" }
        assertEquals("the two close marks joined", listOf(58_000L to 65_000L, 298_000L to 303_000L), reel.parts.map { it.start to it.end })
        assertTrue(reel.parts.all { it.video.key == v.key })
        val next = shadowOf(a).nextStartedActivity
        assertEquals(TimelineActivity::class.java.name, next.component?.className)
        assertEquals(reel.id, next.getStringExtra(TimelineActivity.EXTRA_EDIT))
        a.finish()
        // No marks: nothing to make.
        val plain = longRef("Plain.mp4", 60_000)
        val b = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(plain))))
        idle()
        val d2 = b.showMarks(b.tiles.single()); idle()
        assertTrue("no reel without marks", d2.window!!.decorView.findNamed("marks:reel") == null)
        b.finish()
    }

    @Test fun theGridIsSavedAsOneVideoWithTheSoundChosen() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Left.mp4", 120_000), longRef("Right.mp4", 90_000)))))
        idle()
        val (left, right) = a.tiles
        left.player.seekTo(20_000); right.player.seekTo(5_000); idle()
        // ⋯ offers it with two videos or more.
        assertTrue(a.moreMenu(left).find(PlayerActivity.MORE_GRID) != null)
        val d = a.showSaveGrid()!!; idle()
        assertTrue(said(d), said(d).contains("side by side (in a row)"))
        d.window!!.decorView.findNamed("grid:len10000")!!.performClick()
        d.window!!.decorView.findNamed("grid:sound1")!!.performClick()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val job = (Exports.waitingJobs() + listOfNotNull(Exports.current)).single { it.grid != null }
        assertEquals("from where each was, 10 s", listOf(20_000L to 30_000L, 5_000L to 15_000L), job.grid!!.map { it.start to it.end })
        assertEquals("the second one's sound", 1, job.sound)
        assertTrue(job.name, job.name.startsWith("🧩 Left + Right"))
        Exports.cancel(a, job.editId)
        a.finish()
        // One video: not offered.
        val one = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Solo.mp4", 60_000)))))
        idle()
        assertTrue(one.moreMenu(one.tiles.single()).find(PlayerActivity.MORE_GRID) == null)
        one.finish()
    }

    @Test fun aVideoIsTurnedOrTrimmedAsANewFileAndTheOriginalCanBeReplaced() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val v = longRef("Sideways.mp4", 120_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val starter = a.javaClass.getDeclaredField("export").apply { isAccessible = true }.get(a) as ExportStarter
        // 🔄 The way chosen; copied as it is.
        val d = FileTools.askTurn(a, starter, v); idle()
        shadowOf(d.listView).performItemClick(0); idle()
        fun jobs() = Exports.waitingJobs() + listOfNotNull(Exports.current)
        val turn = jobs().single { it.made == Exports.Made.TURN }
        assertEquals(90, turn.turn)
        assertEquals(v.key, turn.original!!.key)
        assertEquals("Sideways (turned)", turn.name)
        // ✂ From a clip: just that part.
        a.trimFile(v, 30_000, 45_000); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val trim = jobs().single { it.made == Exports.Made.TRIM }
        assertEquals(listOf(30_000L to 45_000L), trim.source!!.map { it.start to it.end })
        assertEquals("copied as it is", ExportPlan.SOURCE, trim.options.quality)
        jobs().forEach { Exports.cancel(a, it.editId) }
        a.finish()
        // Saved: ⬇ Jobs offers ↩ Replace the original.
        // The new file is there (↩ Replace checks before deleting the original).
        val madeFile = File(app.filesDir, "Sideways (turned).mp4").apply { writeBytes(ByteArray(64)) }
        val made = VideoRef(android.net.Uri.fromFile(madeFile).toString(), "Sideways (turned).mp4", 64, durationMs = 120_000)
        Exports.last = Exports.Done("file-x", "Sideways (turned)", false, made, null, original = v, made = Exports.Made.TURN)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        assertTrue(jobs.window.decorView.findNamed("jobs:replace") != null)
        jobs.window.decorView.findNamed("jobs:replace")!!.performClick(); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(said(ask), said(ask).contains("Sideways.mp4"))
        ask.dismiss(); idle()
        // The new file deleted meanwhile: the original stays, and the button goes.
        madeFile.delete()
        jobs.window.decorView.findNamed("jobs:replace")!!.performClick(); idle()
        assertTrue("no delete question", ShadowDialog.getLatestDialog() === ask || !ShadowDialog.getLatestDialog().isShowing)
        assertTrue("file-x" in Exports.replaced)
        Exports.clearHistory()
    }

    @Test fun videosQueuedFromTheLibraryPlayNextInOrder() {
        grant()
        // The player first, nothing queued yet: its video plays again by itself, then is paused, so it
        // never reaches its end and takes a queued video while the test looks (the stand-in plays in real time).
        Prefs.atEnd = "repeat"
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, t.player.repeatMode)
        t.pause(); idle()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        // Long-press ref(1) → ⏭ Play next; then ref(2) → ➕ Add to the queue; then ref(3) → ⏭ Play next.
        fun pick(r: VideoRef, id: Int) { panel.selectForTest(listOf(r)); panel.onSelectionAction(id); idle() }
        pick(ref(1), LibraryPanel.MENU_PLAY_NEXT)
        pick(ref(2), LibraryPanel.MENU_QUEUE)
        pick(ref(3), LibraryPanel.MENU_PLAY_NEXT)
        val q = PlayQueue
        assertEquals(listOf(ref(3).key, ref(1).key, ref(2).key), q.list(false).map { it.key })
        assertTrue("never in the private area's queue", q.list(true).isEmpty())
        // The player: with others waiting, a video doesn't play again by itself; the next one comes.
        assertEquals(ref(0).key, t.ref?.key)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, t.player.repeatMode)
        assertEquals(ref(3).key, a.nextInQueue(t)!!.key)
        // ⋯ → Up next: ⬆ moves one up, ✕ takes one off.
        assertTrue(a.moreMenu(t).find(PlayerActivity.MORE_QUEUE) != null)
        val d = a.showQueue(); idle()
        d.window!!.decorView.findNamed("queue:up1")!!.performClick(); idle()
        assertEquals(listOf(ref(2).key, ref(1).key), q.list(false).map { it.key })
        d.window!!.decorView.findNamed("queue:del0")!!.performClick(); idle()
        assertEquals(listOf(ref(1).key), q.list(false).map { it.key })
        d.window!!.decorView.findNamed("queue:clear")!!.performClick(); idle()
        assertTrue(q.list(false).isEmpty())
        assertEquals("nothing waiting: it repeats again", androidx.media3.common.Player.REPEAT_MODE_ONE, t.player.repeatMode)
        a.finish()
    }

    @Test fun miniLibrarySelectionDoesNotOpenTheMainPartToolsOverTheVideo() {
        grant()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val tile = a.tiles.single()
        a.onMoreItem(tile, 80, tile)
        idle()
        assertNotNull(a.window.decorView.findNamed("mini:controls"))
        val picker = findView(a.window.decorView, LibraryPanel::class.java)!!
        picker.selectForTest(listOf(ref(1)))
        picker.findNamed("lib:addpicked")!!.performClick()
        idle()
        assertEquals(ref(1).key, a.tiles.single().ref!!.key)
        // Robolectric does not decode video; deliver the actual host callback for the selected video.
        a.onVideoReady(a.tiles.single())
        idle()
        assertEquals(View.GONE, findView(a.window.decorView, ClipPanel::class.java)!!.visibility)
        assertNotNull(a.window.decorView.findNamed("mini:controls"))

        a.onClips(a.tiles.single())
        idle()
        assertNull(a.window.decorView.findNamed("mini:controls"))
        assertEquals(View.VISIBLE, findView(a.window.decorView, ClipPanel::class.java)!!.visibility)
        assertEquals(View.GONE, (picker.parent as View).visibility)
    }

    @Test fun cuttingFromTheMiniPlayerExpandsTheEditTools() {
        grant()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val tile = a.tiles.single()
        a.onMoreItem(tile, 80, tile)
        idle()
        assertNotNull(a.window.decorView.findNamed("mini:controls"))
        assertTrue(a.cutAsEdit(tile, 20_000L, 30_000L))
        idle()
        assertEquals(VideoTile.Mode.EDIT, tile.mode)
        assertNull(a.window.decorView.findNamed("mini:controls"))
        assertEquals(View.VISIBLE, findView(a.window.decorView, EditPanel::class.java)!!.visibility)
        val grid = findView(a.window.decorView, TileGrid::class.java)!!
        // (The grid shares its place with the wall's All tiles strip; the player's column is around both.)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, (grid.parent.parent as View).layoutParams.height)
    }

    @Test fun privateFolderChooserAndRenameKeepThePanicGestureAndScreenshotBlock() {
        Privacy.unlock()
        Prefs.panicTouch = true
        Prefs.quickLock = QuickLock.OFF
        Store.setPrivate(listOf(ref(0)), true)
        Store.fileInVaultFolder(listOf(ref(0)), "Final cuts")
        val a = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        val panel = findView(a.window.decorView, LibraryPanel::class.java)!!
        panel.selectForTest(listOf(ref(0)))
        panel.onSelectionAction(LibraryPanel.MENU_VAULT_FOLDER)
        idle()
        val chooser = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        assertTrue(chooser.window!!.attributes.flags and secure != 0)
        chooser.listView.performItemClick(chooser.listView.getChildAt(0), 0, 0)
        idle()
        val rename = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertNotNull(rename.window!!.decorView.findNamed("rename:box"))
        assertTrue(rename.window!!.attributes.flags and secure != 0)
        val properties = Array(3) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coordinates = Array(3) { i -> MotionEvent.PointerCoords().apply { x = 30f + i * 30f; y = 90f; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(0, 10, MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            3, properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { rename.window!!.callback.dispatchTouchEvent(event) } finally { event.recycle() }
        idle()
        assertFalse(Privacy.unlocked)
        assertTrue(a.isFinishing)
        assertFalse(rename.isShowing)
        Privacy.unlock()
        assertEquals(listOf("Final cuts"), Store.vaultFolders())
    }

    @Test fun trimPreviewFollowsPositionAndStopsWhenTheTailWrapsAtEnd() {
        // Without video bytes FakeMedia returns its PNG thumbnail, which Media3 treats as a
        // very short still image and clamps a 1-second seek to 9 ms. Supply the real 45-second
        // practice source, then stop its decoder so this test can drive playback positions.
        FakeMedia.dataOf[ref(0).mediaId] = app.resources.openRawResource(R.raw.practice).use { it.readBytes() }
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val tile = a.tiles.single()
        assertTrue("the fixture covers both preview ends", tile.player.duration >= 10_000L)
        tile.player.stop()
        a.onClips(tile)
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        panel.askMainPart()
        panel.setMarksForTest(1_000, 10_000)
        tile.setSpeed(0.5f)
        panel.findNamed("clip:mainPreview")!!.performClick()
        // With playback stopped, advancing the clock alone must not skip to the closing seconds.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250))
        assertEquals(1_000L, tile.player.currentPosition)
        tile.player.seekTo(4_000)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
        assertEquals(7_000L, tile.player.currentPosition)
        // Simulate the source's repeat boundary between polls. The preview holds its last frame.
        tile.player.seekTo(0)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
        assertFalse(tile.player.playWhenReady)
        assertEquals(9_999L, tile.player.currentPosition)
    }

    @Test fun trimPreviewNeverSeeksTheNextVideoWithThePreviousVideosMarks() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val tile = a.tiles.single()
        a.onClips(tile)
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        panel.askMainPart()
        panel.setMarksForTest(10_000, 60_000)
        panel.findNamed("clip:mainPreview")!!.performClick()
        // The same tile receives a different video while its preview callback is pending.
        tile.open(ref(1))
        tile.player.seekTo(2_000)
        tile.player.pause()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250))
        assertEquals(ref(1).key, tile.ref!!.key)
        // The old preview never takes the new video to its A (10 s) or B. (Where a seek lands while the
        // new video is still loading is the player's own business, so the exact 2 s isn't asserted.)
        assertTrue("${tile.player.currentPosition}", tile.player.currentPosition < 9_000)
        assertFalse(tile.player.playWhenReady)
    }

    @Test fun nightSoundIsOneSwitchForEveryVideo() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        assertEquals("Off", a.moreMenu(t).find(PlayerActivity.MORE_NIGHT)!!.state)
        a.onMoreItem(t, PlayerActivity.MORE_NIGHT, t); idle()
        assertTrue(Prefs.nightSound)
        assertEquals("On", a.moreMenu(t).find(PlayerActivity.MORE_NIGHT)!!.state)
        a.finish()
        val settings = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        assertTrue(treeText(settings.window.decorView).contains("🌙 Night sound"))
        Prefs.nightSound = false
    }

    @Test fun sideBySideIsOnUntilTurnedOffInSettings() {
        assertTrue("on by default", Prefs.sideBySide)
        val settings = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        assertTrue(treeText(settings.window.decorView).contains("📱 Side by side on wide screens"))
        Prefs.sideBySide = false
        SideBySide.apply(app)
        assertTrue("no rules: the player covers the screen", androidx.window.embedding.RuleController.getInstance(app).getRules().isEmpty())
        Prefs.sideBySide = true
        settings.finish()
    }

    @Test fun aFolderLeftOutOfTheLibraryComesBackFromSettings() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        fun shownFolders() = panel.rowsForTest().filterIsInstance<VideoRef>().map { it.folder }.toSet()
        assertTrue("Downloads" in shownFolders())
        // Hold its chip: 🙈 Leave out.
        named(home, "chip:folder:Downloads")!!.performLongClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue("its videos", "Downloads" !in shownFolders())
        assertTrue("and its chip", named(home, "chip:folder:Downloads") == null)
        assertEquals(setOf("Downloads"), Prefs.hiddenFolders)
        // ⚙ Settings → Library → Show again.
        val settings = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        shot(settings, "93-hidden-folders")
        named(settings, "settings:unhide:Downloads")!!.performClick(); idle()
        assertTrue(Prefs.hiddenFolders.isEmpty())
        panel.refresh(); idle()
        assertTrue("Downloads" in shownFolders())
    }

    /** On Android 9, so VB Player may delete the gallery's copy itself (11+ asks Android first, as other tests cover). */
    @Test @Config(sdk = [28])
    fun theSameVideoKeptTwiceInTheLibraryIsFoundAndTheExtraCopyDeleted() {
        grant()
        val same = ByteArray(300_000) { (it % 199).toByte() }
        val other = ByteArray(300_000) { (it % 197).toByte() }
        val a = ref(0).copy(size = 300_000, folder = "Camera", modified = 1_000_000)
        val b = ref(3).copy(size = 300_000, folder = "WhatsApp Video", modified = 2_000_000)
        val c = ref(4).copy(size = 300_000, folder = "Movies")
        FakeMedia.refs = listOf(a, b, c, ref(5))
        FakeMedia.dataOf[a.mediaId] = same; FakeMedia.dataOf[b.mediaId] = same; FakeMedia.dataOf[c.mediaId] = other
        FakeMedia.dataOf[ref(5).mediaId] = same
        Store.addMark(b, 20_000)
        val d = open(Robolectric.buildActivity(DuplicatesActivity::class.java))
        val end = System.currentTimeMillis() + 5_000
        while (d.groupsForTest() == null && System.currentTimeMillis() < end) { Thread.sleep(20); idle() }
        assertEquals("same size and bytes: one group, oldest first", listOf(listOf(a.uri, b.uri)), d.groupsForTest()!!.map { g -> g.map { it.uri } })
        shot(d, "94-duplicates")
        // Keep the WhatsApp copy instead, then delete the other.
        named(d, "dupes:copy0.1")!!.performClick(); idle()
        named(d, "dupes:delete0")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        val end2 = System.currentTimeMillis() + 5_000
        while (FakeMedia.deleted.isEmpty() && System.currentTimeMillis() < end2) { Thread.sleep(20); idle() }
        assertEquals(listOf(android.net.Uri.parse(a.uri)), FakeMedia.deleted)
        assertEquals("the kept copy's mark stays", listOf(20_000L), Store.marks(b.key))
    }

    @Test fun watchStatsShowTodayTheWeekAndTheMostWatchedButNothingPrivate() {
        Store.addPlayTime(ref(0), 50 * 60_000L)
        Store.addPlayTime(ref(1), 5 * 60_000L)
        Store.setPrivate(listOf(ref(2)), true)
        Store.addPlayTime(ref(2), 90 * 60_000L)
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.addMark(ref(1), 30_000)
        val a = open(Robolectric.buildActivity(StatsActivity::class.java))
        idle()
        shot(a, "95-watch-stats")
        val t = treeText(a.window.decorView)
        // Play time is split at midnight: just after it, only the minutes since count as today.
        val sinceMidnight = java.time.Duration.between(java.time.LocalDate.now().atStartOfDay(), java.time.LocalDateTime.now()).toMinutes()
        val today = minOf(50L, sinceMidnight) + minOf(5L, sinceMidnight)
        assertTrue(t, t.contains("Today: $today min") || t.contains("Today: ${today + 1} min") || t.contains("Today: ${today - 1} min"))
        assertTrue(t.contains("In all: 55 min"))
        assertTrue("most watched first", treeText(named(a, "stats:top0")!!).contains(ref(0).name))
        assertTrue(!t.contains(ref(2).name) && !t.contains("2 h"))
        assertTrue(treeText(named(a, "stats:saved")!!).contains("✂ 1 clip · 📍 1 mark"))
        // Tap one: it plays.
        named(a, "stats:top0")!!.performClick()
        assertEquals(PlayerActivity::class.java.name, shadowOf(a).nextStartedActivity.component?.className)
    }

    @Test fun theHomeScreenWidgetShowsWhatWasLeftPartWayAndNeverAPrivateVideo() {
        val awm = android.appwidget.AppWidgetManager.getInstance(app)
        val id = shadowOf(awm).createWidget(ContinueWidget::class.java, R.layout.widget_continue)
        // What shows: the text of the views not hidden (rows not in use are hidden, not taken out).
        fun visibleText(v: View): String = when {
            v.visibility != View.VISIBLE -> ""
            v is android.view.ViewGroup -> (0 until v.childCount).joinToString(" ") { visibleText(v.getChildAt(it)) }
            v is android.widget.TextView -> v.text.toString()
            else -> ""
        }
        fun shown() = visibleText(shadowOf(awm).getViewFor(id))
        assertTrue("nothing yet", shown().contains("Videos you stop part way show here"))
        for (i in listOf(0, 1, 2)) { Store.addView(ref(i)); Store.savePosition(ref(i), 70_000L + i, ref(i).durationMs); Thread.sleep(2) }
        Store.setPrivate(listOf(ref(2)), true); idle()
        ContinueWidget.update(app); idle()
        val t = shown()
        assertTrue(t, t.contains(ref(0).name.substringBeforeLast('.')) && t.contains(ref(1).name.substringBeforeLast('.')))
        assertTrue("never private", !t.contains(ref(2).name.substringBeforeLast('.')))
        // Hidden meanwhile: gone from the widget at once.
        Store.setPrivate(listOf(ref(0)), true); idle()
        assertTrue(!shown().contains(ref(0).name.substringBeforeLast('.')))
        assertTrue(shown().contains(ref(1).name.substringBeforeLast('.')))
        // 🖼 A row taken over by another video: the picture before goes at once, so none is left
        // showing while the new one loads (or if it can't be had).
        val pic = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        val row = listOf(Store.get(ref(1).key)!!)
        val v = ContinueWidget.views(app, row, listOf(pic)).apply(app, android.widget.FrameLayout(app))
        val thumb = v.findViewById<android.widget.ImageView>(R.id.widget_thumb1)
        assertTrue(thumb.drawable is android.graphics.drawable.BitmapDrawable)
        ContinueWidget.views(app, row, null).reapply(app, v)
        assertTrue("cleared", thumb.drawable !is android.graphics.drawable.BitmapDrawable)
        ContinueWidget.views(app, row, listOf(pic)).reapply(app, v)
        ContinueWidget.views(app, row, listOf(null)).reapply(app, v)
        assertTrue("none to be had: cleared too", thumb.drawable !is android.graphics.drawable.BitmapDrawable)
    }

    @Test fun theWidgetsRowsAndAFinishedExportsNotificationEachOpenTheirOwnVideo() {
        val awm = android.appwidget.AppWidgetManager.getInstance(app)
        val id = shadowOf(awm).createWidget(ContinueWidget::class.java, R.layout.widget_continue)
        for (i in listOf(0, 1, 2)) { Store.addView(ref(i)); Store.savePosition(ref(i), 70_000L + i, ref(i).durationMs); Thread.sleep(2) }
        ContinueWidget.update(app); idle()
        fun uris(i: Intent) = androidx.core.content.IntentCompat.getParcelableArrayListExtra(i, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!.map { it.uri }
        // A video saved meanwhile: its notification opens it (made as ExportService makes it, request code 3).
        val note = android.app.PendingIntent.getActivity(app, 3, PlayerActivity.intent(app, listOf(ref(5))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        // Each of the widget's rows still opens the video it shows.
        val shown = ContinueWidget.picks().map { it.ref.uri }
        assertEquals(3, shown.size)
        val v = shadowOf(awm).getViewFor(id)
        for ((i, row) in listOf(R.id.widget_item1, R.id.widget_item2, R.id.widget_item3).withIndex()) {
            v.findViewById<View>(row).performClick(); idle()
            assertEquals("row ${i + 1}", listOf(shown[i]), uris(shadowOf(app).nextStartedActivity))
        }
        // And the widget brought up to date again: the notification still opens what was saved.
        ContinueWidget.update(app); idle()
        assertEquals(listOf(ref(5).uri), uris(shadowOf(note).savedIntent))
    }

    @Test fun theAppIconsShortcutsCarryOnAndNeverShowAPrivateVideo() {
        Store.addView(ref(0)); Store.savePosition(ref(0), 70_000, ref(0).durationMs)
        Shortcuts.update(app)
        fun dynamic() = androidx.core.content.pm.ShortcutManagerCompat.getDynamicShortcuts(app)
        assertEquals(listOf(Shortcuts.CONTINUE, "wall", "clips"), dynamic().sortedBy { it.rank }.map { it.id })
        val cont = dynamic().first { it.id == Shortcuts.CONTINUE }
        assertTrue(cont.longLabel.toString(), cont.longLabel.toString().contains(ref(0).name.substringBeforeLast('.')))
        assertEquals("never taken for an open with", Shortcuts.ACTION, cont.intent.action)
        // Tapped: the library plays it.
        val home = open(Robolectric.buildActivity(MainActivity::class.java, cont.intent))
        idle(20)
        val started = shadowOf(home).nextStartedActivity
        assertEquals(ref(0).uri, androidx.core.content.IntentCompat.getParcelableArrayListExtra(started, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!.single().uri)
        // Hidden: Continue goes at once (the wall and clips stay).
        Store.setPrivate(listOf(ref(0)), true); idle()
        assertEquals(listOf("wall", "clips"), dynamic().sortedBy { it.rank }.map { it.id })
        // One pinned before: tapped now, it doesn't play the private video.
        assertEquals(null, Shortcuts.continueFrom(cont.intent))
    }

    @Test fun aContinueShortcutPinnedToTheHomeScreenLosesThePrivateVideosName() {
        Store.addView(ref(0)); Store.savePosition(ref(0), 70_000, ref(0).durationMs)
        Shortcuts.update(app)
        val sm = app.getSystemService(android.content.pm.ShortcutManager::class.java)
        shadowOf(sm).setIsRequestPinShortcutSupported(true)
        assertTrue(sm.requestPinShortcut(sm.dynamicShortcuts.single { it.id == Shortcuts.CONTINUE }, null))
        val name = ref(0).name.substringBeforeLast('.')
        assertTrue(sm.pinnedShortcuts.single().longLabel.toString().contains(name))
        // Hidden, with nothing else to carry on with: the pinned copy stays, greyed out and nameless.
        Store.setPrivate(listOf(ref(0)), true); idle()
        val pinned = sm.pinnedShortcuts.single { it.id == Shortcuts.CONTINUE }
        // (Greyed out too, by disableShortcuts; Robolectric doesn't mark that on the shortcut itself.)
        assertTrue(pinned.shortLabel.toString(), !pinned.shortLabel.toString().contains(name))
        assertTrue(pinned.longLabel.toString(), !pinned.longLabel.toString().contains(name))
        assertTrue("it no longer leads to the video", pinned.intent?.getStringExtra(Shortcuts.EXTRA_CONTINUE) == null)
    }

    @Test fun theWallpapersColoursAreAnAccentOnAndroid12AndAVibrationCanBeTurnedOff() {
        assertTrue(Looks.accents.any { it.first == Looks.WALLPAPER })
        Looks.set(app, accent = Looks.WALLPAPER)
        assertEquals(R.style.Accent_Wallpaper, Looks.accentStyle(app))
        assertEquals(app.getColor(android.R.color.system_accent1_300), Looks.accentColor(app))
        Looks.set(app, accent = "red")
        // 📳 On by default; off in ⚙ Settings, nothing buzzes.
        val v = View(app)
        v.buzz()
        assertEquals(android.view.HapticFeedbackConstants.KEYBOARD_TAP, shadowOf(v).lastHapticFeedbackPerformed())
        val settings = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        assertTrue(treeText(settings.window.decorView).contains("Vibrate on taps"))
        Prefs.haptics = false
        val w = View(app)
        w.buzz()
        assertEquals(-1, shadowOf(w).lastHapticFeedbackPerformed())
        Prefs.haptics = true
    }

    @Test @Config(sdk = [30])
    fun beforeAndroid12ThereIsNoWallpaperAccent() {
        assertTrue(Looks.accents.none { it.first == Looks.WALLPAPER })
    }

    @Test fun aPlaylistWithAHiddenVideoIsOnlyInThePrivateArea() {
        grant()
        val trip = Store.newPlaylist("Secret trip", listOf(ref(0), ref(1)), private = false)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        assertTrue(named(home, "chip:list:${trip.id}") != null)
        Store.setPrivate(listOf(ref(1)), true); idle()
        assertTrue("its chip goes", named(home, "chip:list:${trip.id}") == null)
        assertTrue(!treeText(home.window.decorView).contains("Secret trip"))
        assertEquals(listOf(trip.id), Store.playlists(private = true).map { it.id })
    }

    @Test fun aGalleryVideoCanBeRenamedAndKeepsItsClipsAndPlace() {
        grant()
        seedHistory() // ref(0): two clips, watched to 1:10
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        findView(home.window.decorView, LibraryPanel::class.java)!!.onSelectionAction(LibraryPanel.MENU_RENAME); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("the name without its type", "Beach Day 2026", (d.window!!.decorView.findNamed("rename:box") as android.widget.EditText).text.toString())
        shot(d.window!!.decorView, "66-rename-video")
        typeName("Beach day with Sam")
        val now = VideoRef.keyOf("Beach day with Sam.mp4", ref(0).size)
        assertEquals("renamed in the phone's library", "Beach day with Sam.mp4", FakeMedia.refs.first { it.mediaId == 1L }.name)
        assertEquals("its clips came along", 2, Store.clips(now).size)
        assertEquals(70_000L, Store.position(now))
        assertTrue("nothing left under the old name", Store.get(ref(0).key) == null)
        assertTrue(treeText(home.window.decorView).contains("Beach day with Sam"))
    }

    @Test fun aRenameOutlivesItsScreen() {
        grant()
        seedHistory() // ref(0): two clips
        val c = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(c)
        idle(40)
        val field = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
        val actions = field.get(home) as VideoActions
        // Finished after the screen closed: the clips still follow the new name.
        actions.renameNow(ref(0), "Beach, renamed.mp4", askAgain = false)
        c.pause().stop().destroy()
        idle(40)
        assertEquals(2, Store.clips(VideoRef.keyOf("Beach, renamed.mp4", ref(0).size)).size)
        // Waiting for Android's OK while the screen is recreated: still waiting on the new one.
        val c2 = Robolectric.buildActivity(MainActivity::class.java)
        val a2 = open(c2)
        idle(20)
        val waiting = VideoActions::class.java.getDeclaredField("renameWaiting").apply { isAccessible = true }
        waiting.set(field.get(a2), ref(1) to "Concert, renamed.mp4")
        val saved = Bundle()
        c2.saveInstanceState(saved).pause().stop().destroy()
        val c3 = Robolectric.buildActivity(MainActivity::class.java)
        controllers += c3
        c3.setup(saved); idle(20)
        assertEquals(ref(1) to "Concert, renamed.mp4", waiting.get(field.get(c3.get())))
    }

    @Test fun aClipCanBeNamedFoundByItsNameAndShowsIt() {
        grant()
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        val grid = findView(clips.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        named(clips, "clips:more0")!!.performClick(); idle()
        val menu = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        shadowOf(menu).onMenuItemClickListener.onMenuItemClick(menu.menu.findItem(9)); idle()
        typeName("Best wave")
        val named = Store.allClips().single { it.clip.name == "Best wave" }
        assertTrue(treeText(clips.window.decorView), treeText(clips.window.decorView).contains("Best wave"))
        shot(clips, "67-named-clip")
        // Search finds it by its name.
        val search = findView(clips.window.decorView, android.widget.EditText::class.java)!!
        search.setText("wave"); idle()
        assertEquals(1, grid.adapter!!.itemCount)
        // Kept in the saved file; a cleared name shows the times again.
        assertEquals("Best wave", Store.Codec.decode(Store.Codec.encode(mapOf(named.video.key to Store.get(named.video.key)!!)))[named.video.key]!!.clips.single { it.id == named.clip.id }.name)
        Store.updateClip(named.video.key, named.clip.copy(name = ""))
        assertEquals("${Format.precise(named.clip.start)}–${Format.precise(named.clip.end)}",
            Format.clipTitle(Store.clips(named.video.key).single { it.id == named.clip.id }))
    }

    @Test fun theWallTabStartsTheClipWallAndPlaysPlaylistsAsAWallAGridOrInTurn() {
        grant()
        seedHistory()
        val c0 = Store.allClips().first()
        Store.updateClip(c0.video.key, c0.clip.copy(tags = listOf("doggy")))
        val list = Store.savePlaylist(Store.newPlaylist("Favourites", listOf(ref(0), ref(1), ref(2)), private = false))
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        named(home, "tab:wall")!!.performClick(); idle()
        val wall = open(Robolectric.buildActivity(WallActivity::class.java, shadowOf(home).nextStartedActivity))
        idle()
        assertTrue(named(wall, "tab:wall")!!.isSelected)
        assertTrue(treeText(wall.window.decorView).contains("📃 Favourites"))
        shot(wall, "68d-wall-tab")
        fun started() = shadowOf(wall).nextStartedActivity
        // The clip wall, and one category's.
        named(wall, "wall:shuffle")!!.performClick(); idle()
        assertEquals(PlayerActivity.MODE_WALL, started().getStringExtra(PlayerActivity.EXTRA_MODE))
        named(wall, "wall:tag:doggy")!!.performClick(); idle()
        assertEquals("doggy", started().getStringExtra(PlayerActivity.EXTRA_TAG))
        // A playlist: a wall of its clips, its videos side by side, or one after another.
        named(wall, "wall:list0:wall")!!.performClick(); idle()
        assertEquals(list.id, started().getStringExtra(PlayerActivity.EXTRA_PLAYLIST))
        named(wall, "wall:list0:grid")!!.performClick(); idle()
        @Suppress("DEPRECATION")
        assertEquals(3, started().getParcelableArrayListExtra<VideoRef>(PlayerActivity.EXTRA_REFS)!!.size)
        named(wall, "wall:list0:play")!!.performClick(); idle()
        assertEquals("Favourites", started().getStringExtra(PlayerActivity.EXTRA_LIST))
    }

    @Test fun wallTilesSkipBySwipeStayPinnedAndTheWallSwitchesCategoryAndRemembersItsTiles() {
        grant()
        seedHistory()
        val r7clip = Store.clips(ref(7).key).single()
        Store.updateClip(ref(7).key, r7clip.copy(tags = listOf("doggy")))
        val list = Store.savePlaylist(Store.newPlaylist("Evening", listOf(ref(0), ref(1)), private = false))
        Prefs.setWallTilesFor(list.id, 2)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.wallIntent(app, 0, "", false).putExtra(PlayerActivity.EXTRA_PLAYLIST, list.id)))
        idle(); tick(700); idle()
        // ▦ As many tiles as this playlist's wall had last time.
        assertEquals(2, a.tiles.size)
        val (t0, t1) = a.tiles[0] to a.tiles[1]
        // 👉 A sideways swipe moves a tile on to its next clip.
        val before = t0.wallClip!!.clip.id
        drag({ t0.dispatchTouchEvent(it) }, t0.width * 0.8f, t0.height / 2f, t0.width * 0.1f, t0.height / 2f)
        idle()
        // Which clip comes next is the wall's own choice (it can be the same one again): the swipe skipped on.
        assertEquals("swiped on", 1, t0.skips)
        assertTrue(t0.wallClip != null && before.isNotEmpty())
        // 📌 Pinned: it keeps its clip.
        val anchor = View(a)
        assertTrue(a.moreMenu(t1).find(PlayerActivity.MORE_PIN) != null)
        a.onMoreItem(t1, PlayerActivity.MORE_PIN, anchor); idle()
        assertTrue(t1.pinned)
        assertTrue(treeText(t1).contains("📌"))
        val kept = t1.wallClip!!.clip.id
        // One more tile, then 🏷 a category: the tile count is remembered for the playlist, the unpinned tiles switch.
        a.onMoreItem(t0, 43, anchor); idle(); tick(300); idle()
        assertEquals(3, a.tiles.size)
        a.showOnWall("doggy", null); idle(); tick(300); idle()
        assertEquals(3, Prefs.wallTilesFor(list.id))
        assertEquals(kept, t1.wallClip!!.clip.id)
        assertTrue(a.tiles.filter { !it.pinned }.all { it.wallClip!!.video.key == ref(7).key })
        shot(a, "68e-wall-pinned")
        a.finish()
    }

    @Test fun aSecondScreenAskingForAVideoBeingScannedHearsItFinish() {
        val (realDetector, realFrames) = Catalog.detector to Catalog.frames
        Catalog.detector = {
            object : Detector {
                override fun regions(frame: android.graphics.Bitmap, atMs: Long) = emptyList<CatalogMath.Region>()
                override fun close() {}
            }
        }
        val gate = java.util.concurrent.CountDownLatch(1)
        Catalog.frames = { _, _ ->
            object : Catalog.Frames {
                override fun at(ms: Long): android.graphics.Bitmap { gate.await(); return android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888) }
                override fun close() {}
            }
        }
        try {
            val r = ref(1)
            Catalog.forget(app, r.key)
            var first = 0; var second = 0
            val a = Catalog.scan(app, r) { if (it.done) first++ }
            // The library asks for the same video while the player's scan is still going: it joins it.
            val b = Catalog.scan(app, r) { if (it.done) second++ }
            assertTrue("the same scan", a === b)
            gate.countDown()
            val until = System.currentTimeMillis() + 20_000
            while ((first == 0 || second == 0) && System.currentTimeMillis() < until) idle(2)
            assertEquals(1, first); assertEquals(1, second)
            assertTrue(Catalog.looks(app, r.key) != null)
            // Another video asked for while one is being looked at: the first stops, and says it has ended.
            val gate2 = java.util.concurrent.CountDownLatch(1)
            Catalog.frames = { _, _ ->
                object : Catalog.Frames {
                    override fun at(ms: Long): android.graphics.Bitmap { gate2.await(); return android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888) }
                    override fun close() {}
                }
            }
            val (r2, r3) = ref(2) to ref(3)
            Catalog.forget(app, r2.key); Catalog.forget(app, r3.key)
            var stopped: Catalog.Scan? = null; var other = 0
            Catalog.scan(app, r2) { if (it.done) stopped = it }
            Catalog.scan(app, r3) { if (it.done) other++ }
            gate2.countDown()
            val until2 = System.currentTimeMillis() + 20_000
            while ((stopped == null || other == 0) && System.currentTimeMillis() < until2) idle(2)
            assertTrue("the first scan ended", stopped != null && stopped!!.cancelled && stopped!!.failed == Catalog.STOPPED)
            assertEquals(1, other)
            assertTrue(Catalog.looks(app, r2.key) == null && Catalog.looks(app, r3.key) != null)
        } finally {
            gate.countDown()
            Catalog.detector = realDetector; Catalog.frames = realFrames
        }
    }

    @Test fun newVideosAreLookedThroughWhileChargingAndAScanByHandGoesFirst() {
        val (realDetector, realFrames) = Catalog.detector to Catalog.frames
        val (realVideos, realReady) = AutoScan.videos to AutoScan.modelReady
        Catalog.detector = {
            object : Detector {
                override fun regions(frame: android.graphics.Bitmap, atMs: Long) = emptyList<CatalogMath.Region>()
                override fun close() {}
            }
        }
        var gate: java.util.concurrent.CountDownLatch? = null
        Catalog.frames = { _, _ ->
            object : Catalog.Frames {
                override fun at(ms: Long): android.graphics.Bitmap { gate?.await(); return android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888) }
                override fun close() {}
            }
        }
        val refs = (0..3).map { ref(it) }
        refs.forEach { Catalog.forget(app, it.key) }
        Store.setPrivate(listOf(refs[3]), true)
        AutoScan.videos = { refs }
        AutoScan.modelReady = { true }
        /** Runs it off the main thread (as Android does), the main thread kept going meanwhile. */
        fun runIt(): Int {
            var n = -1
            val t = Thread { n = AutoScan.run(app) { false } }.apply { start() }
            val until = System.currentTimeMillis() + 30_000
            while (t.isAlive && System.currentTimeMillis() < until) idle(2)
            assertFalse("finished", t.isAlive)
            return n
        }
        try {
            // Off: nothing.
            Prefs.autoScan = false
            assertEquals(0, runIt())
            // On: the three on the phone, not the private one.
            Prefs.autoScan = true
            assertEquals(3, runIt())
            assertTrue(refs.take(3).all { Catalog.looks(app, it.key) != null })
            assertNull("the private area's isn't looked at", Catalog.looks(app, refs[3].key))
            // Nothing new: nothing to do.
            assertEquals(0, runIt())
            // ✋ A scan started by hand is going: this one steps aside and leaves it running.
            refs.take(3).forEach { Catalog.forget(app, it.key) }
            gate = java.util.concurrent.CountDownLatch(1)
            var byHand: Catalog.Scan? = null
            Catalog.scan(app, refs[0]) { if (it.done) byHand = it }
            assertEquals(0, runIt())
            gate!!.countDown()
            val until = System.currentTimeMillis() + 20_000
            while (byHand == null && System.currentTimeMillis() < until) idle(2)
            assertTrue("the one by hand finished, not stopped", byHand?.looks != null && byHand?.cancelled == false)
            /** Starts it off the main thread with the frames held back; returns the thread and its count. */
            fun startHeld(stop: () -> Boolean = { false }): Pair<Thread, IntArray> {
                val n = intArrayOf(-1)
                gate = java.util.concurrent.CountDownLatch(1)
                // The scan before may not have wound up yet (cancelled, its thread still finishing): wait for a new one.
                val before = Catalog.current
                val t = Thread { n[0] = AutoScan.run(app, stop) }.apply { start() }
                val until2 = System.currentTimeMillis() + 10_000
                while (Catalog.current?.let { it !== before && !it.done && !it.cancelled } != true && System.currentTimeMillis() < until2) idle(2)
                assertTrue("a new scan started", Catalog.current !== before)
                return t to n
            }
            fun finish(t: Thread) {
                val until2 = System.currentTimeMillis() + 30_000
                while (t.isAlive && System.currentTimeMillis() < until2) idle(2)
                assertFalse("finished", t.isAlive)
            }
            // 🔒 Hidden while an earlier one is being looked at: it's passed over, not looked at.
            refs.take(3).forEach { Catalog.forget(app, it.key) }
            val (t1, n1) = startHeld()
            val first = Catalog.current!!.key
            val later = refs.take(3).first { it.key != first && refs.take(3).sortedByDescending { r -> r.modified }.indexOf(it) == 1 }
            Store.setPrivate(listOf(later), true)
            gate!!.countDown(); finish(t1)
            assertNull("hidden meanwhile: not looked at", Catalog.looks(app, later.key))
            assertEquals(2, n1[0])
            Store.setPrivate(listOf(later), false)
            // ⚙ Turned off (or reset) mid-video: that video's scan stops at once.
            refs.take(3).forEach { Catalog.forget(app, it.key) }
            val (t2, _) = startHeld()
            val running = Catalog.current!!
            Prefs.autoScan = false
            finish(t2); idle(5)
            assertTrue("stopped", running.cancelled)
            Prefs.autoScan = true
            // ✋ Asked for by hand meanwhile, then the charger comes out: the one asked for by hand goes on.
            gate!!.countDown()
            refs.take(3).forEach { Catalog.forget(app, it.key) }
            var stop = false
            val (t3, _) = startHeld { stop }
            val shared = Catalog.current!!
            var heard: Catalog.Scan? = null
            Catalog.scan(app, refs.first { it.key == shared.key }) { if (it.done) heard = it }
            stop = true
            finish(t3); idle(5)
            assertFalse("not stopped: it was asked for by hand", shared.cancelled)
            gate!!.countDown()
            val until3 = System.currentTimeMillis() + 20_000
            while (heard == null && System.currentTimeMillis() < until3) idle(2)
            assertTrue("finished for the one who asked", heard?.looks != null)
        } finally {
            gate?.countDown()
            Prefs.autoScan = false
            Store.setPrivate(listOf(refs[3]), false)
            Catalog.detector = realDetector; Catalog.frames = realFrames
            AutoScan.videos = realVideos; AutoScan.modelReady = realReady
        }
    }

    @Test fun theCatalogFindsTheActionKeepsItAndSavesCloseUpsAsClips() {
        grant()
        // The tests can't run the real detector: a stand-in sees hips close up from 0:20 to 1:20,
        // something small from 1:40 to 2:20, and only faces otherwise.
        val (realDetector, realFrames) = Catalog.detector to Catalog.frames
        Catalog.detector = {
            object : Detector {
                override fun regions(frame: android.graphics.Bitmap, atMs: Long) = when (atMs) {
                    in 20_000..80_000 -> listOf(CatalogMath.Region("BUTTOCKS_EXPOSED", 0.9f, 0.1f, 0.1f, 0.9f, 0.9f))
                    in 100_000..140_000 -> listOf(CatalogMath.Region("FEMALE_GENITALIA_EXPOSED", 0.8f, 0.4f, 0.4f, 0.6f, 0.6f))
                    else -> listOf(CatalogMath.Region("FACE_FEMALE", 0.9f, 0.4f, 0.1f, 0.6f, 0.3f))
                }
                override fun close() {}
            }
        }
        Catalog.frames = { _, _ ->
            object : Catalog.Frames {
                override fun at(ms: Long): android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                override fun close() {}
            }
        }
        try {
            val r = ref(0)
            Catalog.forget(app, r.key)
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(r))))
            idle(); tick(700); idle()
            val t = a.tiles.single()
            assertTrue(a.moreMenu(t).find(PlayerActivity.MORE_CATALOG) != null)
            a.catalogNeedsModel = false
            a.onMoreItem(t, PlayerActivity.MORE_CATALOG, View(a))
            val until = System.currentTimeMillis() + 20_000
            while (Catalog.looks(app, r.key) == null && System.currentTimeMillis() < until) idle(2)
            idle(10)
            val s = Catalog.stretches(app, r)!!
            assertEquals("two stretches of action", 2, s.count { it.kind == CatalogMath.Kind.ACTION })
            assertEquals(1, s.count { it.kind == CatalogMath.Kind.CLOSE_HIPS })
            assertEquals(0, s.count { it.kind == CatalogMath.Kind.CLOSE_GENITALS })
            // The band under the seek bar: both stretches of action, and the close-up over the first.
            val spans = t.spansForTest()
            assertEquals(3, spans.size)
            assertTrue(spans.count { it.third == CatalogMath.ACTION_COLOUR } == 2 && spans.count { it.third == CatalogMath.CLOSE_COLOUR } == 1)
            val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(treeText(d.window!!.decorView), treeText(d.window!!.decorView).contains("Close-ups: 0 of the groin, 1 of the hips"))
            /** Taps the choice in the results list that says [what]. */
            fun choose(d: androidx.appcompat.app.AlertDialog, what: String) {
                val lv = d.listView
                val i = (0 until lv.adapter.count).first { lv.adapter.getItem(it).toString().contains(what) }
                shadowOf(lv).performItemClick(i); idle()
            }
            // 🏷 The close-up becomes a clip in its categories, once.
            choose(d, "Save the close-ups as clips")
            assertEquals(listOf(listOf("close-up", "hips")), Store.clips(r.key).map { it.tags })
            assertEquals(0, a.saveCloseUps(r, s))
            // ⏭ Skip the breaks: turned on and off from the same list.
            Prefs.skipBreaks = false
            choose(a.showFound(t, r)!!, "Skip the breaks while watching: off")
            assertTrue(Prefs.skipBreaks)
            a.showFound(t, r)!!.listView.adapter.let { ad -> assertTrue((0 until ad.count).any { ad.getItem(it).toString() == "⏭ Skip the breaks while watching: on" }) }
            Prefs.skipBreaks = false
            // 🎯 Only the close-up: an edit of that one part.
            choose(a.showFound(t, r)!!, "Keep only the close-ups")
            assertEquals(VideoTile.Mode.EDIT, t.mode)
            assertEquals(1, t.editParts.size)
            assertEquals("Beach Day 2026 (close-ups)", t.edit!!.name)
            // ✂ Keep the action: an edit of the two stretches, opened to check.
            choose(a.showFound(t, r)!!, "Keep the action")
            assertEquals(VideoTile.Mode.EDIT, t.mode)
            assertEquals(2, t.editParts.size)
            assertTrue("the break between is gone", t.editParts[0].end < t.editParts[1].start)
            assertEquals("Beach Day 2026 (action)", t.edit!!.name)
            assertTrue("shown found next time", a.moreMenu(t).find(PlayerActivity.MORE_CATALOG) == null || Catalog.looks(app, r.key) != null)
            shot(a, "70-catalog-keep-action")
            a.finish()
        } finally {
            Catalog.detector = realDetector; Catalog.frames = realFrames
            CatalogUi.needsModel = true
        }
    }

    @Test fun aVideoOpenedFromTheLibraryIsFollowedByTheNextOneThere() {
        grant()
        val atEnd = Prefs.atEnd
        try {
            Prefs.atEnd = "next"
            val i = PlayerActivity.intent(app, listOf(ref(0)))
                .putParcelableArrayListExtra(PlayerActivity.EXTRA_UP_NEXT, arrayListOf(ref(1), ref(2)))
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, i))
            idle(); tick(700); idle()
            val t = a.tiles.single()
            assertEquals(listOf(ref(1), ref(2)), a.upNextForTest())
            assertEquals(ref(1), a.nextUp(t))
            // No longer next when the countdown ends (here: Play the next video turned off meanwhile): it stays.
            t.showUpNext(ref(1))
            Prefs.atEnd = "stop"
            assertEquals("only with Play the next video", null, a.nextUp(t))
            tick(5100); idle()
            assertEquals(ref(0).key, t.ref?.key)
            assertEquals(listOf(ref(1), ref(2)), a.upNextForTest())
            // The card counts down; ▶ Play now plays the next video and Up next moves on. (The stand-in videos here
            // end at once: the setting is on only while asking, so they don't chain by themselves.)
            t.showUpNext(ref(1))
            assertEquals("⏭ Up next in 5\nConcert - Front Row", t.upNextText())
            tick(2000); idle()
            assertEquals("⏭ Up next in 3\nConcert - Front Row", t.upNextText())
            Prefs.atEnd = "next"
            findAll(t).first { it.getTag(R.id.guide_tag) == "tile:upNextPlay" }.performClick()
            Prefs.atEnd = "stop"
            idle()
            assertEquals(ref(1).key, t.ref?.key)
            assertEquals(null, t.upNextText())
            assertEquals(listOf(ref(2)), a.upNextForTest())
            // ✕ Cancel stays.
            t.showUpNext(ref(2))
            findAll(t).first { it.getTag(R.id.guide_tag) == "tile:upNextCancel" }.performClick(); idle()
            tick(6000); idle()
            assertEquals(ref(1).key, t.ref?.key)
            assertEquals(null, t.upNextText())
            // A video from the list that came another way (the queue): Up next carries on after it there.
            Prefs.atEnd = "next"
            a.upNextForTest().let { assertEquals(listOf(ref(2)), it) }
            t.open(ref(2)); t.player.playWhenReady = false; idle()
            assertEquals("ref(2) itself isn't offered again", null, a.nextUp(t))
            assertTrue(a.upNextForTest().isEmpty())
            Prefs.atEnd = "stop"
            // Paused, or the screen left, during the countdown: nothing starts by itself.
            t.showUpNext(ref(3))
            t.pause(); idle()
            assertEquals(null, t.upNextText())
            tick(6000); idle()
            assertEquals(ref(2).key, t.ref?.key)
            a.finish()
        } finally {
            Prefs.atEnd = atEnd
        }
    }

    @Test fun aVideoPickedUpPartWayOffersToStartOver() {
        grant()
        Prefs.atEnd = "stop"
        Store.savePosition(ref(0), 75_000, ref(0).durationMs)
        assertEquals(75_000L, Store.position(ref(0).key))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        val t = a.tiles.single()
        t.player.playWhenReady = false
        idle()
        // Offered once the video is ready. The stand-in files here can't be played, so being ready is told
        // to the player as it would be (unless it got there by itself already).
        fun offerChip() = findAll(t).firstOrNull { it.getTag(R.id.guide_tag) == "tile:offer" && it.visibility == View.VISIBLE } as android.widget.TextView?
        if (offerChip() == null) { a.onVideoReady(t); idle() }
        val chip = offerChip()
        assertTrue("offered: " + treeText(t), chip != null)
        chip!!
        assertEquals("⏮ Start over (was at 1:15)", chip.text.toString())
        assertEquals(View.VISIBLE, chip.visibility)
        chip.performClick(); idle()
        assertTrue("back at the start", t.player.currentPosition < 1_000)
        assertEquals(View.GONE, chip.visibility)
        a.finish()
        // Near the start: nothing offered.
        Store.savePosition(ref(1), 4_000, ref(1).durationMs)
        val b = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(1)))))
        b.tiles.single().player.playWhenReady = false
        idle()
        b.onVideoReady(b.tiles.single()); idle()
        assertTrue(findAll(b.tiles.single()).none { it.getTag(R.id.guide_tag) == "tile:offer" && it.visibility == View.VISIBLE })
        b.finish()
    }

    @Test fun upNextPassesOverDeletedVideosAndLetsTheQueueGoFirst() {
        grant()
        val atEnd = Prefs.atEnd
        try {
            Prefs.atEnd = "stop"
            val i = PlayerActivity.intent(app, listOf(ref(0)))
                .putParcelableArrayListExtra(PlayerActivity.EXTRA_UP_NEXT, arrayListOf(ref(1), ref(2)))
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, i))
            val t = a.tiles.single()
            t.player.playWhenReady = false
            idle()
            // Deleted elsewhere (the library beside it) since the list was shown: passed over.
            PlayQueue.drop(setOf(ref(1).key))
            assertTrue(PlayQueue.isGone(ref(1).key))
            // Brought back from Recently deleted: offered again in lists made after.
            Store.fromBin(listOf(ref(1)))
            assertTrue(!PlayQueue.isGone(ref(1).key))
            PlayQueue.drop(setOf(ref(1).key))
            Prefs.atEnd = "next"
            assertEquals(ref(2), a.nextUp(t))
            // Queued during the countdown: the queue goes first.
            Prefs.atEnd = "stop"
            t.showUpNext(ref(2))
            PlayQueue.add(listOf(ref(3)), private = false, next = true)
            Prefs.atEnd = "next"
            findAll(t).first { it.getTag(R.id.guide_tag) == "tile:upNextPlay" }.performClick()
            Prefs.atEnd = "stop"
            idle()
            assertEquals(ref(3).key, t.ref?.key)
            assertEquals("the list still waits after it", listOf(ref(2)), a.upNextForTest())
            a.finish()
        } finally {
            Prefs.atEnd = atEnd
        }
    }

    @Test fun whatYouUsuallySkipIsLearnedShownAndYoursToOverrule() {
        grant()
        val r = ref(0) // 3 minutes
        // Looked through: talking for the first minute, then the action.
        Catalog.save(app, r.key, (0 until 180).map { i -> CatalogMath.Look(i * 1000L, if (i >= 60) 0.9f else 0f, 0f, 0f, faceOnly = i < 60) })
        try {
            Prefs.taste = ""; Prefs.tasteChoices = ""; Prefs.skipLearned = false; Taste.resetForTest()
            // Jumped over the talking twice, watched a minute of the action.
            Taste.record(app, r, TasteMath.Seen(0, 60_000, skipped = true))
            Taste.record(app, r, TasteMath.Seen(0, 60_000, skipped = true))
            Taste.record(app, r, TasteMath.Seen(60_000, 120_000, skipped = false))
            Taste.save()
            val talk = TasteMath.Scene.TALK
            assertEquals(120_000L, TasteMath.decode(Prefs.taste)[talk]!!.skippedMs)
            assertEquals(setOf(talk), Taste.toSkip(app))
            assertEquals(listOf(0L to 60_000L), Taste.skipStretches(app, r).map { it.startMs to it.endMs })
            // A 1-star clip of the action counts against it, but not enough yet to judge.
            val c = Store.addClip(r, 60_000, 90_000, 1, 1, null)
            assertEquals(30_000L, Taste.evidence(app, fresh = true)[TasteMath.Scene.ACTION]!!.dislikedMs)
            assertEquals(setOf(talk), Taste.toSkip(app))
            Store.deleteClip(r.key, c.id)

            // The screen: each scene with what was learned, and skipping turned on from it.
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(r))))
            idle(); tick(700); idle()
            var d = CatalogUi.showTaste(a)
            fun rows(d: androidx.appcompat.app.AlertDialog) = (0 until d.listView.adapter.count).map { d.listView.adapter.getItem(it).toString() }
            assertTrue(rows(d).toString(), rows(d).any { it.startsWith("⏭ Talking") && it.contains("You usually skip it (100 % of 2:00)") })
            assertTrue(rows(d).toString(), rows(d).any { it.startsWith("▶ The action") && it.contains("Not enough seen yet (1:00 of 2:00)") })
            shadowOf(d.listView).performItemClick(rows(d).indexOfFirst { it.startsWith("🧠 Skip these while watching: off") }); idle()
            assertTrue(Prefs.skipLearned)
            // What's in this video says how much of it would be skipped.
            val t = a.tiles.single()
            val found = a.showFound(t, r)!!
            assertTrue(treeText(found.window!!.decorView), treeText(found.window!!.decorView).contains("You usually skip 1:00 of it (skipped as it plays)"))
            assertTrue(rows(found).any { it.startsWith("🧠 What you usually skip") })
            found.dismiss()

            // Never skip it: the owner's choice wins over what was learned.
            Taste.choose(talk, TasteMath.Choice.NEVER)
            assertTrue(Taste.skipStretches(app, r).isEmpty())
            d = CatalogUi.showTaste(a)
            assertTrue(rows(d).toString(), rows(d).any { it.startsWith("▶ Talking") && it.contains("Never skipped (your choice)") })
            Taste.choose(talk, TasteMath.Choice.LEARN)

            // Not learned from: the private area's videos, or anything while watch history is off.
            val before = Prefs.taste
            Store.setPrivate(listOf(r), true)
            Taste.record(app, r, TasteMath.Seen(60_000, 120_000, skipped = true)); Taste.save()
            Store.setPrivate(listOf(r), false)
            Prefs.incognito = true
            Taste.record(app, r, TasteMath.Seen(60_000, 120_000, skipped = true)); Taste.save()
            Prefs.incognito = false
            assertEquals(before, Prefs.taste)

            // Forgetting clears what watching taught.
            Taste.forget()
            assertTrue(Taste.toSkip(app).isEmpty())
            a.finish()
        } finally {
            Catalog.forget(app, r.key)
            Prefs.taste = ""; Prefs.tasteChoices = ""; Prefs.skipLearned = false; Prefs.incognito = false
        }
    }

    @Test fun foundListsWhatEveryVideoHoldsToPlayKeepClipAndTurnDown() {
        grant()
        val r0 = ref(0) // 3 minutes, the newest
        val r1 = ref(1) // 4 minutes
        // r0: the action from 0:20 to 2:00, a close-up of the groin at 0:30–0:40 and of the hips at 1:00–1:10.
        Catalog.save(app, r0.key, (0 until 180).map { i ->
            CatalogMath.Look(i * 1000L, if (i in 20 until 120) 0.9f else 0f, if (i in 30 until 40) 0.4f else 0f, if (i in 60 until 70) 0.4f else 0f, faceOnly = false)
        })
        // r1: the action from 0:10 to 0:50, a close-up of the groin at 0:20–0:26.
        Catalog.save(app, r1.key, (0 until 240).map { i ->
            CatalogMath.Look(i * 1000L, if (i in 10 until 50) 0.9f else 0f, if (i in 20 until 26) 0.4f else 0f, 0f, faceOnly = false)
        })
        val groin0 = CatalogMath.Stretch(30_000, 40_000, CatalogMath.Kind.CLOSE_GENITALS)
        val groin1 = CatalogMath.Stretch(20_000, 26_000, CatalogMath.Kind.CLOSE_GENITALS)
        try {
            Prefs.foundShow = ""; Prefs.foundOrder = ""; Prefs.foundVerdicts = ""; Prefs.skipLearned = false; Taste.resetForTest()
            val a = open(Robolectric.buildActivity(FoundActivity::class.java, FoundActivity.intent(app)))
            idle(); idle()
            fun named(n: String) = findAll(a.window.decorView).first { it.getTag(R.id.guide_tag) == n }
            fun chip(s: FoundMath.Show) = (named("found:show:${s.name}") as TextView).text.toString()
            assertEquals("🎯 Close-ups (3)", chip(FoundMath.Show.CLOSE_UPS))
            assertEquals("Groin (2)", chip(FoundMath.Show.GROIN))
            assertEquals("Hips (1)", chip(FoundMath.Show.HIPS))
            assertEquals("Action (2)", chip(FoundMath.Show.ACTION))
            // The newest video's first, each in time order.
            assertEquals(listOf(r0.key to 30_000L, r0.key to 60_000L, r1.key to 20_000L), a.shownForTest().map { it.video.key to it.stretch.startMs })
            shot(a, "found")

            // A tap plays it round and round.
            named("found:tile0").performClick()
            val play = shadowOf(a).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, play.component?.className)
            assertEquals(30_000L, play.getLongExtra(PlayerActivity.EXTRA_LOOP_START, -1))
            assertEquals(40_000L, play.getLongExtra(PlayerActivity.EXTRA_LOOP_END, -1))

            // ▶ Those shown, one after another: an edit to check, not saved until it's saved.
            named("found:play").performClick()
            val p = open(Robolectric.buildActivity(PlayerActivity::class.java, shadowOf(a).nextStartedActivity))
            idle(); tick(700); idle()
            val pt = p.tiles.single()
            assertEquals(VideoTile.Mode.EDIT, pt.mode)
            val e = pt.edit!!
            assertEquals("Close-ups", e.name)
            assertEquals(listOf(29_700L to 40_300L, 59_700L to 70_300L, 19_700L to 26_300L), e.parts.map { it.start to it.end })
            assertEquals(null, Store.edit(e.id))
            p.finish()

            // 👎 Less like this: off the list, out of ✂ Keep only the close-ups and of saved close-ups,
            // and jumped over while watching (with 🧠 skipping on).
            named("found:down0").performClick(); idle()
            assertEquals(false, Taste.verdictFor(r0, groin0))
            assertEquals(listOf(r0.key to 60_000L, r1.key to 20_000L), a.shownForTest().map { it.video.key to it.stretch.startMs })
            assertEquals("🎯 Close-ups (2)", chip(FoundMath.Show.CLOSE_UPS))
            assertEquals("👎 Show the turned down (1)", (named("found:down") as TextView).text.toString())
            assertEquals(listOf(30_000L to 40_000L), Taste.skipStretches(app, r0).map { it.startMs to it.endMs })
            val s0 = Catalog.stretches(app, r0)!!
            val pl = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(r0))))
            idle(); tick(700); idle()
            val t0 = pl.tiles.single()
            val d = pl.showFound(t0, r0)!!
            assertTrue(treeText(d.window!!.decorView), treeText(d.window!!.decorView).contains("👎 1 part turned down in 🔎 Found"))
            d.dismiss()
            pl.keepAction(t0, r0, s0, closeUps = true)
            assertEquals("only the hips' close-up is kept", listOf(59_500L to 70_500L), t0.edit!!.parts.map { it.start to it.end })
            pl.finish()
            assertEquals(1, CatalogUi.saveCloseUps(r0, s0))
            assertEquals(listOf(60_000L), Store.clips(r0.key).map { it.start })

            // 🏷 Those shown as clips: the hips' is saved already, so one more.
            named("found:clips").performClick(); idle()
            val sd = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(treeText(sd.window!!.decorView), treeText(sd.window!!.decorView).contains("Save 1 as clips?"))
            sd.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            assertEquals(listOf(listOf("close-up", "groin")), Store.clips(r1.key).map { it.tags })

            // 👍 More like this teaches 🧠, like 5 stars (and 👎 like 1).
            named("found:up1").performClick(); idle()
            assertEquals(true, Taste.verdictFor(r1, groin1))
            val ev = Taste.evidence(app, fresh = true)[TasteMath.Scene.CLOSE_GENITALS]!!
            assertEquals(6_000L, ev.likedMs)
            assertEquals(10_000L, ev.dislikedMs)
            // The turned down can be listed again.
            named("found:down").performClick(); idle()
            assertEquals(3, a.shownForTest().size)
            a.finish()

            // Hidden in the private area: listed only in the private area's own list, with no 👍 or 👎.
            Store.setPrivate(listOf(r1), true)
            val again = open(Robolectric.buildActivity(FoundActivity::class.java, FoundActivity.intent(app)))
            idle(); idle()
            assertTrue(again.shownForTest().none { it.video.key == r1.key })
            again.finish()
            Privacy.setPin("2468")
            Privacy.unlock()
            val priv = open(Robolectric.buildActivity(FoundActivity::class.java, FoundActivity.intent(app, private = true)))
            idle(); idle()
            assertEquals(listOf(r1.key to 20_000L), priv.shownForTest().map { it.video.key to it.stretch.startMs })
            assertEquals(View.GONE, findAll(priv.window.decorView).first { it.getTag(R.id.guide_tag) == "found:up0" }.visibility)
            assertTrue("the private video's 👍 isn't learned from", Taste.evidence(app, fresh = true)[TasteMath.Scene.CLOSE_GENITALS]!!.likedMs == 0L)
            priv.finish()
        } finally {
            Catalog.forget(app, r0.key); Catalog.forget(app, r1.key)
            Prefs.foundVerdicts = ""; Prefs.skipLearned = false
            Taste.resetForTest()
        }
    }

    @Test fun foundListsAPrivateFoldersVideosAndFollowsARename() {
        grant()
        Robolectric.setupContentProvider(FakeDocs::class.java, "fake.docs")
        val folder = "content://fake.docs/tree/primary%3AHidden/document/primary%3AHidden%2F"
        val inFolder = VideoRef(folder + "a.mp4", "a.mp4", 7_000_000, durationMs = 60_000, modified = 5)
        val gone = VideoRef(folder + "gone.mp4", "gone.mp4", 8_000_000, durationMs = 60_000, modified = 4)
        val renamed = inFolder.copy(uri = folder + "b.mp4", name = "b.mp4")
        val groin = CatalogMath.Stretch(10_000, 20_000, CatalogMath.Kind.CLOSE_GENITALS)
        fun looks() = (0 until 60).map { i -> CatalogMath.Look(i * 1000L, 0.9f, if (i in 10 until 20) 0.4f else 0f, 0f, faceOnly = false) }
        FakeDocs.present.clear()
        FakeDocs.present += inFolder.uri
        Catalog.save(app, inFolder.key, looks())
        Catalog.save(app, gone.key, looks())
        try {
            Prefs.foundVerdicts = ""; Taste.resetForTest()
            // Found in a folder added to the private area (a document, not in Android's media index).
            Store.setPrivate(listOf(inFolder, gone), true)
            Privacy.setPin("2468")
            Privacy.unlock()
            val priv = open(Robolectric.buildActivity(FoundActivity::class.java, FoundActivity.intent(app, private = true)))
            idle(); idle()
            assertEquals("the folder's video is listed, the one gone from it isn't", listOf(inFolder.key), priv.shownForTest().map { it.video.key })
            priv.finish()

            // 👎 while it was an ordinary video; then hidden, and renamed in the private area.
            Store.setPrivate(listOf(inFolder), false)
            Taste.judge(app, inFolder, groin, up = false)
            assertEquals(10_000L, Taste.evidence(app, fresh = true)[TasteMath.Scene.CLOSE_GENITALS]!!.dislikedMs)
            Store.setPrivate(listOf(inFolder), true)
            Store.relocate(inFolder, renamed, private = true)
            idle()
            // Its 👎 and what was found follow it: still private, so nothing is learned from it.
            assertEquals(listOf(renamed.key), Taste.verdicts().map { it.key })
            assertEquals(0L, Taste.evidence(app, fresh = true)[TasteMath.Scene.CLOSE_GENITALS]!!.dislikedMs)
            assertNotNull(Catalog.looks(app, renamed.key))
            assertNull(Catalog.looks(app, inFolder.key))
            // Deleted for good in the private area: its 👎 goes with it (no longer marked private, it would count again).
            Store.forget(listOf(renamed))
            idle()
            assertTrue(Taste.verdicts().isEmpty())
            assertEquals(0L, Taste.evidence(app, fresh = true)[TasteMath.Scene.CLOSE_GENITALS]!!.dislikedMs)
        } finally {
            Catalog.forget(app, inFolder.key); Catalog.forget(app, gone.key); Catalog.forget(app, renamed.key)
            FakeDocs.present.clear()
            Prefs.foundVerdicts = ""
            Taste.resetForTest()
        }
    }

    @Test fun severalVideosAreLookedThroughOneAfterAnotherAndTheirCloseUpsSavedInOneTap() {
        grant()
        val (realDetector, realFrames) = Catalog.detector to Catalog.frames
        // A stand-in: hips close up from 0:20 to 1:20 in every video, faces otherwise.
        Catalog.detector = {
            object : Detector {
                override fun regions(frame: android.graphics.Bitmap, atMs: Long) =
                    if (atMs in 20_000..80_000) listOf(CatalogMath.Region("BUTTOCKS_EXPOSED", 0.9f, 0.1f, 0.1f, 0.9f, 0.9f))
                    else listOf(CatalogMath.Region("FACE_FEMALE", 0.9f, 0.4f, 0.1f, 0.6f, 0.3f))
                override fun close() {}
            }
        }
        Catalog.frames = { _, _ ->
            object : Catalog.Frames {
                override fun at(ms: Long): android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                override fun close() {}
            }
        }
        CatalogUi.needsModel = false
        try {
            val refs = listOf(ref(0), ref(1))
            refs.forEach { Catalog.forget(app, it.key) }
            val home = open(Robolectric.buildActivity(MainActivity::class.java))
            idle()
            var done = false
            CatalogUi.scanAll(home, refs) { done = true }
            val until = System.currentTimeMillis() + 30_000
            while (!done && System.currentTimeMillis() < until) idle(2)
            assertTrue("both looked through", done && refs.all { Catalog.looks(app, it.key) != null })
            val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(treeText(d.window!!.decorView), treeText(d.window!!.decorView).contains("2 videos looked through: the action found in 2, 2 close-ups"))
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            assertTrue(refs.all { r -> Store.clips(r.key).map { it.tags } == listOf(listOf("close-up", "hips")) })
            home.finish()
        } finally {
            Catalog.detector = realDetector; Catalog.frames = realFrames
            CatalogUi.needsModel = true
        }
    }

    @Test fun autoFrameFillsTheTileAndGivesWayToAPinch() {
        grant()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle(); tick(700); idle()
        val t = a.tiles.single()
        val anchor = View(a)
        assertTrue(a.moreMenu(t).find(PlayerActivity.MORE_AUTOFRAME) != null)
        a.onMoreItem(t, PlayerActivity.MORE_AUTOFRAME, anchor); idle()
        assertTrue(t.autoFrame)
        tick(2000); idle()
        val fill = ZoomState.coverRatio(t.width, t.height, t.shownAspect().takeIf { it > 0f } ?: 16f / 9f)
        assertTrue("fills the tile: ${t.currentZoom().s} vs $fill", kotlin.math.abs(t.currentZoom().s - fill) < 0.05f)
        // Off again from ⋯: it stays where it was, and pinching works as before.
        a.onMoreItem(t, PlayerActivity.MORE_AUTOFRAME, anchor); idle()
        assertTrue(!t.autoFrame)
        a.finish()
    }

    @Test fun clipsGetQuickCategoriesInOneTapAndCustomOnesJoinTheQuickList() {
        grant()
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        fun dialog() = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val first = clips.shownForTest()[0]
        fun now() = Store.clips(first.video.key).single { it.id == first.clip.id }
        // 🏷 on the clip: the quick list, one tap each, saved at once.
        named(clips, "clips:tags0")!!.performClick(); idle()
        val d = dialog()
        shot(clips, "68b-clip-quick-tags")
        (d.window!!.decorView.findNamed("tag:doggy") as android.widget.CheckBox).performClick(); idle()
        assertEquals(listOf("doggy"), now().tags)
        (d.window!!.decorView.findNamed("tag:anal") as android.widget.CheckBox).performClick(); idle()
        assertEquals(listOf("doggy", "anal"), now().tags)
        (d.window!!.decorView.findNamed("tag:doggy") as android.widget.CheckBox).performClick(); idle()
        assertEquals(listOf("anal"), now().tags)
        // A custom one: ➕ ticks it and puts it on the quick list for next time.
        (d.window!!.decorView.findNamed("tag:new") as android.widget.EditText).setText("Shower")
        d.window!!.decorView.findNamed("tag:add")!!.performClick(); idle()
        assertEquals(listOf("anal", "shower"), now().tags)
        assertTrue("shower" in Prefs.quickTags)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(treeText(clips.window.decorView).contains("#anal #shower"))
        // The chips above the clips sort by category.
        named(clips, "clips:tag:anal")!!.performClick(); idle()
        assertEquals(1, clips.shownForTest().size)
    }

    @Test fun untaggedClipsAreSortedOneTapEachAndTheClipJustSavedGetsQuickChips() {
        grant()
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        named(clips, "clips:sort")!!.performClick(); idle()
        val started = shadowOf(clips).nextStartedActivity
        assertEquals(SortActivity::class.java.name, started.component!!.className)
        clips.finish()
        val s = open(Robolectric.buildActivity(SortActivity::class.java, started))
        idle()
        assertTrue(treeText(s.window.decorView).contains("5 left"))
        shot(s, "68c-sort-clips")
        fun tagsOf(c: ClipRef) = Store.clips(c.video.key).single { it.id == c.clip.id }.tags
        // One tap: that category, and the next clip plays.
        val first = s.onShowForTest()!!
        named(s, "sort:tag:doggy")!!.performClick(); idle()
        assertEquals(listOf("doggy"), tagsOf(first))
        val second = s.onShowForTest()!!
        assertTrue(second != first)
        assertTrue(treeText(s.window.decorView).contains("4 left"))
        // ↩ takes it back; ⏭ leaves one for later.
        named(s, "sort:undo")!!.performClick(); idle()
        assertEquals(emptyList<String>(), tagsOf(first))
        assertEquals(first, s.onShowForTest())
        named(s, "sort:skip")!!.performClick(); idle()
        assertEquals(second, s.onShowForTest())
        repeat(4) { named(s, "sort:tag:anal")!!.performClick(); idle() }
        assertEquals(View.VISIBLE, named(s, "sort:done")!!.visibility)
        assertEquals(1, SortActivity.untagged(private = false))
        s.finish()
        // In the player: after ✂ saving a clip, the quick chips tag it.
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Trip.mp4")))))
        idle(); tick(700); idle()
        assertNotNull("clips button", named(a, "tile:clips"))
        named(a, "tile:clips")!!.performClick(); idle()
        val t = a.tiles[0]
        assertNull("no quick chips before a save", named(a, "clip:justSaved"))
        tick(700); idle()
        t.player.seekTo(10_000); idle()
        named(a, "clip:a")!!.performClick(); idle(); tick(700); idle()
        t.player.seekTo(20_000); idle()
        named(a, "clip:b")!!.performClick(); idle(); tick(700); idle()
        named(a, "clip:save")!!.performClick(); idle(); tick(700); idle()
        assertEquals("saved", 1, Store.clips(t.ref!!.key).size)
        assertNotNull("quick chips after a save", named(a, "clip:justSaved"))
        (named(a, "clip:justSaved:cowgirl") as android.widget.CheckBox).performClick(); idle()
        assertEquals(listOf("cowgirl"), Store.clips(t.ref!!.key).single().tags)
        shot(a, "68d-just-saved-chips")
        a.finish()
    }

    @Test fun clipsCanBeTaggedFoundByTagAndChangedSeveralAtATime() {
        Prefs.clipStars = true
        grant()
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        val grid = findView(clips.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        fun dialog() = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun save() { dialog().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle(40) }
        fun clipAt(i: Int) = clips.shownForTest()[i]
        fun now(c: ClipRef) = Store.clips(c.video.key).single { it.id == c.clip.id }
        // 🏷 One clip's tags, typed (a # and capitals are tidied away).
        assertTrue("no tags yet: no tag row", named(clips, "clips:tagrow") == null)
        val first = clipAt(0)
        named(clips, "clips:more0")!!.performClick(); idle()
        val menu = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        shadowOf(menu).onMenuItemClickListener.onMenuItemClick(menu.menu.findItem(10)); idle()
        (dialog().window!!.decorView.findNamed("tag:new") as android.widget.EditText).setText("Goals, #Funny")
        save()
        assertEquals(listOf("goals", "funny"), now(first).tags)
        assertTrue(treeText(clips.window.decorView).contains("#goals #funny"))
        // A chip for each tag shows only its clips; so does #tag in the search.
        val all = grid.adapter!!.itemCount
        named(clips, "clips:tag:goals")!!.performClick(); idle()
        assertEquals(1, grid.adapter!!.itemCount)
        shot(clips, "68-clip-tags")
        named(clips, "clips:tag:all")!!.performClick(); idle()
        assertEquals(all, grid.adapter!!.itemCount)
        val search = findView(clips.window.decorView, android.widget.EditText::class.java)!!
        search.setText("#funny"); idle()
        assertEquals(1, grid.adapter!!.itemCount)
        search.setText(""); idle()
        assertEquals(all, grid.adapter!!.itemCount)
        // A long press picks a clip, then taps pick more.
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        assertTrue(treeText(clips.window.decorView).contains("2 picked"))
        assertEquals(View.VISIBLE, named(clips, "clips:pickbar")!!.visibility)
        shot(clips, "69-clips-picked")
        val second = clipAt(1)
        // 🏷 for both: a tag ticked goes on both; the first keeps its own other tag.
        named(clips, "clips:picktags")!!.performClick(); idle()
        (dialog().window!!.decorView.findNamed("tag:goals") as android.widget.CheckBox).isChecked = true
        save()
        assertEquals(listOf("goals", "funny"), now(first).tags)
        assertEquals(listOf("goals"), now(second).tags)
        assertTrue("the pick bar goes once done", named(clips, "clips:pickbar") == null)
        // ...and unticking a tag both have takes it off both.
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        named(clips, "clips:picktags")!!.performClick(); idle()
        val box = dialog().window!!.decorView.findNamed("tag:goals") as android.widget.CheckBox
        assertTrue("both have it, so it starts ticked", box.isChecked)
        box.isChecked = false
        save()
        assertEquals(listOf("funny"), now(first).tags)
        assertEquals(emptyList<String>(), now(second).tags)
        // ★ for both.
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        named(clips, "clips:pickstars")!!.performClick(); idle()
        dialog().listView.performItemClick(dialog().listView, 4, 4); idle()
        assertEquals(4, now(first).rating)
        assertEquals(4, now(second).rating)
        // 🧩 Both, in the order picked, into a new timeline, which opens.
        grid.getChildAt(1).performLongClick(); idle()
        grid.getChildAt(0).performClick(); idle()
        named(clips, "clips:picktimeline")!!.performClick(); idle()
        dialog().listView.performItemClick(dialog().listView, 0, 0); idle()
        val timeline = Store.edits().single()
        assertEquals(listOf(second.video.key, first.video.key), timeline.parts.map { it.video.key })
        assertEquals(listOf(second.clip.start, first.clip.start), timeline.parts.map { it.start })
        assertEquals(TimelineActivity::class.java.name, shadowOf(clips).nextStartedActivity.component?.className)
        // 🗑 Both.
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        named(clips, "clips:pickdelete")!!.performClick(); idle()
        save()
        assertEquals(all - 2, grid.adapter!!.itemCount)
        assertTrue(Store.clips(first.video.key).none { it.id == first.clip.id })
        assertTrue(Store.clips(second.video.key).none { it.id == second.clip.id })
    }

    @Test fun twoDifferentVideosWithTheSameNameAndSizeEachGetTheirOwnVaultCopy() {
        // The same name and size in two folders, but different videos.
        val a = ref(0)
        val b = a.copy(uri = "content://media/external/video/media/77", folder = "Download", mediaId = 77)
        FakeMedia.refs = FakeMedia.refs + b
        FakeMedia.dataOf[a.mediaId] = ByteArray(40_000) { 1 }
        FakeMedia.dataOf[b.mediaId] = ByteArray(40_000) { 2 }
        Vault.copyIn(app, a)
        Vault.copyIn(app, b)
        val copies = Vault.entries(app)
        assertEquals("one copy each", 2, copies.size)
        assertTrue("the second keeps its own bytes", copies.single { it.from == b.uri }.file.readBytes().all { it == 2.toByte() })
        // A copy is reused only for its own gallery entry, while that still holds the same bytes.
        assertEquals(copies.single { it.from == a.uri }.file, Vault.copyOf(app, a)!!.file)
        FakeMedia.dataOf[a.mediaId] = ByteArray(40_000) { 9 }
        assertTrue("changed since: not the same video", Vault.copyOf(app, a) == null)
        // Edited in place since in the middle only (same size, same first and last megabyte):
        // still not the same video, so a move copies it afresh instead of removing the edit.
        val big = ByteArray(3 shl 20) { (it % 251).toByte() }
        FakeMedia.dataOf[a.mediaId] = big
        val fresh = Vault.copyIn(app, a)
        assertEquals(fresh.uri, Vault.copyOf(app, a)!!.ref.uri)
        FakeMedia.dataOf[a.mediaId] = big.copyOf().also { it[(3 shl 20) / 2] = 77 }
        assertTrue("one byte changed in the middle", Vault.copyOf(app, a) == null)
    }

    @Test fun aVaultVideoKeepsItsNewNameWhenItGoesBack() {
        FakeMedia.data = ByteArray(50_000) { 3 }
        val moved = Vault.copyIn(app, ref(1))
        Store.relocate(ref(1), moved, private = true)
        val e = Vault.entries(app).single()
        val renamed = Vault.rename(app, e, "Concert, our seats.mp4")
        Store.relocate(moved, renamed, private = true)
        assertEquals("Concert, our seats.mp4", Vault.entries(app).single().ref.name)
        assertEquals("the file inside the vault stays put", e.file, Vault.entries(app).single().file)
        assertTrue(Store.isPrivate(renamed.key))
        val back = Vault.putBack(app, renamed)
        assertEquals("Concert, our seats.mp4", FakeMedia.inserted.single().values.getAsString("_display_name"))
        assertEquals("Concert, our seats.mp4", back.name)
    }

    @Test fun hidingWithoutAPinAsksForOneFirst() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!.getChildAt(0).performLongClick(); idle()
        named(home, "lib:hide")!!.performClick(); idle()
        assertTrue("asks for a PIN", ShadowDialog.getLatestDialog()?.isShowing == true)
        assertTrue(!Store.isPrivate(ref(0).key))
    }

    /** Types into the clip-times box and presses Save. */
    private fun typeTimes(start: String, end: String): androidx.appcompat.app.AlertDialog {
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val v = d.window!!.decorView
        (v.findNamed("times:start") as android.widget.EditText).setText(start)
        (v.findNamed("times:end") as android.widget.EditText).setText(end)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        return d
    }

    @Test fun clipTimesCanBeTyped() {
        val v = longRef("Closet.mp4", 266_000)
        val c = Store.addClip(v, 168_800, 173_800, 1, 3, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        a.onClips(a.tiles[0]); idle()
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        // A saved clip: ⋯ → ✏ Edit start and end times. Filled in as it is.
        panel.editTimes(v.key, c); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("2:48.8", (d.window!!.decorView.findNamed("times:start") as android.widget.EditText).text.toString())
        shot(d.window!!.decorView, "49-clip-times")
        // Something that isn't right: it says so and stays open.
        typeTimes("2:55", "2:50")
        assertTrue(d.isShowing)
        assertTrue(treeText(d.window!!.decorView).contains("The end must come after the start"))
        // Revised: saved in place, keeping its stars.
        typeTimes("2:47.5", "2:56")
        assertTrue(!d.isShowing)
        val saved = Store.clips(v.key).single()
        assertEquals(167_500L, saved.start)
        assertEquals(176_000L, saved.end)
        assertEquals(3, saved.rating)
        // A and B in the clip tools: a tap on their time types them, and the picture goes to A.
        named(a, "clip:timeA")!!.performClick(); idle()
        typeTimes("1:00", "1:04.5")
        assertEquals(60_000L to 64_500L, panel.marks())
        assertEquals(60_000L, a.tiles[0].player.currentPosition)
        a.finish()
    }

    @Test fun privateClipsShowInTheClipsTabOnceUnlocked() {
        // The PIN box first (face or fingerprint unlock is turned off here).
        Prefs.fingerprint = false
        Privacy.setPin("2468")
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.addClip(ref(2), 2_000, 6_000, 1, 0, null)
        Store.setPrivate(listOf(ref(2)), true)
        val c = Robolectric.buildActivity(ClipsActivity::class.java)
        controllers += c
        val clips = c.setup().get()
        idle()
        assertTrue("only the ordinary clip", treeText(clips.window.decorView).contains("(1)"))
        val toggle = named(clips, "clips:private")!!
        // The PIN first.
        toggle.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("2468")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(clips.showingPrivate())
        val text = treeText(clips.window.decorView)
        assertTrue(text, text.contains("(2)") && text.contains("🔒 ") && text.contains(ref(2).name) && text.contains("Hide private clips"))
        assertTrue("no screenshots while they show", clips.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        shot(clips, "48-clips-with-private")
        // A private clip plays in the private player; an ordinary one in the ordinary player.
        val grid = findView(clips.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.measure(0, 0); grid.layout(0, 0, 1000, 2000); idle()
        for (i in 0 until grid.childCount) {
            grid.getChildAt(i).performClick()
            val started = shadowOf(clips).nextStartedActivity
            val isPrivateClip = treeText(grid.getChildAt(i)).contains("🔒")
            assertEquals(isPrivateClip, started.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
        }
        // The clip wall takes them all, in the private player.
        click(clips.window.decorView, "▦ Clip wall")
        val wall = shadowOf(clips).nextStartedActivity
        assertTrue(wall.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) && wall.getBooleanExtra(PlayerActivity.EXTRA_ALL_CLIPS, false))
        // Leaving VB Player locks the private area; back, they're hidden again.
        c.pause().stop(); idle()
        assertTrue(!Privacy.unlocked)
        c.restart().start().resume(); idle()
        assertTrue(!clips.showingPrivate())
        assertTrue(treeText(clips.window.decorView).contains("(1)"))
        assertTrue(clips.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0)
    }

    @Test fun aTagWithSpacesChosenInClipsIsWhatTheWallPlays() {
        val best = Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.updateClip(ref(0).key, best.copy(tags = listOf("best of")))
        Store.addClip(ref(2), 2_000, 6_000, 1, 0, null)
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        named(clips, "clips:tag:best of")!!.performClick(); idle()
        // ▶ in order and the wall: the tag goes as it is, apart from the search words.
        click(clips.window.decorView, "▶ Play these in order")
        val inOrder = shadowOf(clips).nextStartedActivity
        assertEquals("best of", inOrder.getStringExtra(PlayerActivity.EXTRA_TAG))
        assertEquals("", inOrder.getStringExtra(PlayerActivity.EXTRA_QUERY))
        click(clips.window.decorView, "▦ Clip wall")
        assertEquals("best of", shadowOf(clips).nextStartedActivity.getStringExtra(PlayerActivity.EXTRA_TAG))
        // The player finds the clip with that tag, and only it.
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, inOrder))
        idle()
        assertTrue("it plays", !wall.isFinishing && wall.tiles.isNotEmpty())
        assertTrue(wall.tiles.all { it.wallClip?.clip?.id == best.id })
    }

    @Test fun aWallWithTheirPrivateClipsPlaysThemAll() {
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.addClip(ref(2), 2_000, 6_000, 1, 0, null)
        Store.setPrivate(listOf(ref(2)), true)
        Privacy.unlock()
        val intent = PlayerActivity.wallIntent(app, 0, "", inOrder = true)
            .putExtra(PlayerActivity.EXTRA_PRIVATE, true).putExtra(PlayerActivity.EXTRA_ALL_CLIPS, true)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, intent))
        idle()
        val t = a.tiles.single()
        val seen = mutableSetOf(t.wallClip?.video?.key)
        t.next(); idle()
        seen += t.wallClip?.video?.key
        assertEquals(setOf(ref(0).key, ref(2).key), seen)
        a.finish()
    }

    @Test fun fourUprightSwitchToTwoByTwo() {
        val a = player(0, 1, 2, 7)
        assertTrue("rows first", a.tiles.map { it.top }.distinct().size == 4)
        a.toggleGridLayout()
        idle()
        val t = a.tiles
        assertEquals(t[0].top, t[1].top)
        assertTrue(t[2].top > t[0].top)
        shot(a, "06b-player-four-grid-upright")
        a.toggleGridLayout()
        idle()
        assertTrue("rows again", a.tiles.map { it.top }.distinct().size == 4)
        a.finish()
    }

    @Test fun longPressPicksFourToPlayTogether() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick()
        idle()
        assertTrue(treeText(home.window.decorView).contains("1 picked"))
        for (i in 1..3) { grid.getChildAt(i).performClick(); idle() }
        assertTrue(treeText(home.window.decorView).contains("4 picked"))
        shot(home, "02c-library-picked")
        val play = findAll(home.window.decorView).first { it is android.widget.TextView && it.text.toString() == "▦ Play" }
        play.performClick()
        val started = shadowOf(home).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, started.component?.className)
        val refs = androidx.core.content.IntentCompat.getParcelableArrayListExtra(started, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!
        assertEquals(4, refs.size)
    }

    private fun findAll(v: View): List<View> =
        listOf(v) + if (v is android.view.ViewGroup) (0 until v.childCount).flatMap { findAll(v.getChildAt(it)) } else emptyList()

    private fun <T : View> findView(root: View, type: Class<T>): T? = findAll(root).firstOrNull { type.isInstance(it) }?.let { type.cast(it) }

    private fun treeText(v: View): String = findAll(v).filterIsInstance<android.widget.TextView>().joinToString(" ") { it.text.toString() }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi")
    fun twoVideosWide() {
        val a = player(3, 6)
        shot(a, "05b-player-two-wide")
        assertEquals(a.tiles[0].top, a.tiles[1].top)
        a.finish()
    }

    @Test fun addingPastTwelveReplacesTheLast() {
        val a = player(0, 1, 2, 3)
        a.onAdd(a.tiles[0])
        idle(40)
        shot(a, "11-add-a-video")
        val pick = a.javaClass.getDeclaredMethod("picked", VideoRef::class.java).apply { isAccessible = true }
        // A fifth is added beside the four, and so on up to twelve.
        pick.invoke(a, ref(6))
        idle()
        assertEquals(5, a.tiles.size)
        for (i in 0 until 7) { a.onAdd(a.tiles[0]); idle(); pick.invoke(a, ref(i % 8)); idle() }
        assertEquals(12, a.tiles.size)
        // The thirteenth replaces the last.
        a.onAdd(a.tiles[0]); idle()
        pick.invoke(a, ref(7))
        idle()
        assertEquals(12, a.tiles.size)
        assertEquals(ref(7).name, a.tiles.last().ref?.name)
        repeat(9) { a.onClose(a.tiles[0]) }
        assertEquals(3, a.tiles.size)
        a.onSolo(a.tiles[0])
        assertEquals(1, a.tiles.size)
        a.onClose(a.tiles[0])
        assertTrue(a.isFinishing)
    }

    @Test fun sideDoubleTapJumps() {
        Prefs.skipBackSecs = 10; Prefs.skipFwdSecs = 10
        val a = player(0)
        val tile = a.tiles[0]
        val viewport = tile.getChildAt(0)
        fun tap(x: Float, at: Long) {
            val y = viewport.height / 2f
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0))
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at + 40, MotionEvent.ACTION_UP, x, y, 0))
        }
        val t0 = SystemClock.uptimeMillis()
        val right = viewport.width * 0.9f
        tap(right, t0)
        tap(right, t0 + 150)
        assertEquals("+10 s", tile.bubbleText())
        tap(right, t0 + 400)
        tap(right, t0 + 700)
        assertEquals("+30 s", tile.bubbleText())
        // ⏩ Shown as the ripple on that side (not the old bubble), and gone a moment after the last tap.
        assertEquals("+30 s", tile.rippleShown())
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_000))
        assertEquals(null, tile.rippleShown())
        tap(viewport.width * 0.1f, t0 + 3000)
        tap(viewport.width * 0.1f, t0 + 3150)
        assertEquals("−10 s", tile.bubbleText())
        shot(a, "04b-player-jump")
        // Middle double-tap zooms instead.
        val mid = viewport.width / 2f
        tap(mid, t0 + 6000)
        tap(mid, t0 + 6150)
        assertEquals(2.5f, tile.zoom.k, 0.01f)
        a.finish()
    }

    @Test fun eachSideJumpsItsOwnAmount() {
        Prefs.skipBackSecs = 5; Prefs.skipFwdSecs = 30
        val a = player(0)
        val tile = a.tiles[0]
        val viewport = tile.getChildAt(0)
        fun tap(x: Float, at: Long) {
            val y = viewport.height / 2f
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0))
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at + 40, MotionEvent.ACTION_UP, x, y, 0))
        }
        val t0 = SystemClock.uptimeMillis()
        tap(viewport.width * 0.9f, t0); tap(viewport.width * 0.9f, t0 + 150)
        assertEquals("+30 s", tile.bubbleText())
        tap(viewport.width * 0.1f, t0 + 3000); tap(viewport.width * 0.1f, t0 + 3150)
        assertEquals("−5 s", tile.bubbleText())
        // The buttons use the same amounts.
        assertTrue(findAll(tile).any { it is android.widget.TextView && it.text.toString() == "−5" })
        assertTrue(findAll(tile).any { it is android.widget.TextView && it.text.toString() == "+30" })
        // Middle double-tap set to play/pause.
        Prefs.middleDoubleTap = "play"
        assertTrue(tile.player.playWhenReady)
        tap(viewport.width / 2f, t0 + 6000); tap(viewport.width / 2f, t0 + 6150)
        assertTrue("paused by the double-tap", !tile.player.playWhenReady)
        assertEquals("no zoom", 1f, tile.zoom.k, 0.01f)
        a.finish()
    }

    @Test fun touchAndHoldPlaysFastUntilLetGo() {
        Prefs.holdSpeed = 2f
        val a = player(0)
        val tile = a.tiles[0]
        val viewport = tile.getChildAt(0)
        val x = viewport.width / 2f; val y = viewport.height / 2f
        val t0 = SystemClock.uptimeMillis()
        viewport.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        assertTrue(tile.holdingFast())
        assertEquals(2f, tile.player.playbackParameters.speed, 0.001f)
        assertEquals("2× ▶▶", tile.bubbleText())
        viewport.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 900, MotionEvent.ACTION_UP, x, y, 0))
        assertTrue(!tile.holdingFast())
        assertEquals("back to normal", 1f, tile.player.playbackParameters.speed, 0.001f)
        assertTrue("letting go isn't a tap (still playing)", tile.player.playWhenReady)
        a.finish()
    }

    @Test fun swipesSeekAndSetVolumeAndBrightness() {
        // A video the stand-in media can't open, so its length is the 3 minutes it was saved with
        // (the stand-in files are only a few milliseconds long): a swipe across the whole width moves 2 minutes.
        val long = VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "missing-long.mp4")).toString(), "long.mp4", 1, durationMs = 180_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(long))))
        idle()
        val tile = a.tiles[0]
        val viewport = tile.getChildAt(0)
        val w = viewport.width.toFloat(); val h = viewport.height.toFloat()
        fun swipe(x0: Float, y0: Float, x1: Float, y1: Float) {
            val t = SystemClock.uptimeMillis()
            viewport.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y0, 0))
            for (i in 1..10) {
                val f = i / 10f
                viewport.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16L, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0))
            }
            viewport.dispatchTouchEvent(MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_UP, x1, y1, 0))
        }
        // Left to right across 60 % of the width: 72 seconds ahead.
        val before = tile.player.currentPosition
        swipe(w * 0.2f, h / 2, w * 0.8f, h / 2)
        assertEquals((before + 72_000).toDouble(), tile.player.currentPosition.toDouble(), 1_500.0)
        assertTrue("+1:12 shown", tile.bubbleText()!!.startsWith("+1:12"))
        assertTrue("a swipe isn't a tap", tile.player.playWhenReady)
        // Up on the right half: louder.
        val am = app.getSystemService(android.media.AudioManager::class.java)
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 2, 0)
        swipe(w * 0.8f, h * 0.8f, w * 0.8f, h * 0.3f)
        assertTrue("volume up", am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) > 2)
        // Up a quarter of the height on the left half: 25 % brighter.
        a.setBrightness(0.5f)
        swipe(w * 0.2f, h * 0.7f, w * 0.2f, h * 0.45f)
        assertEquals(0.75f, a.window.attributes.screenBrightness, 0.03f)
        // Turned off: nothing happens.
        Prefs.swipeSeek = false
        val pos = tile.player.currentPosition
        swipe(w * 0.2f, h / 2, w * 0.8f, h / 2)
        assertEquals(pos, tile.player.currentPosition)
        a.finish()
    }

    @Test fun swipingThePhonesTopVolumeOnBoostsIt() {
        val long = VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "missing-loud.mp4")).toString(), "loud.mp4", 1, durationMs = 180_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(long))))
        idle()
        val tile = a.tiles[0]
        val viewport = tile.getChildAt(0)
        val w = viewport.width.toFloat(); val h = viewport.height.toFloat()
        val am = app.getSystemService(android.media.AudioManager::class.java)
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        fun swipeUp(fraction: Float) {
            val t = SystemClock.uptimeMillis()
            val x = w * 0.8f; val y0 = h * 0.8f; val y1 = y0 - h * fraction
            viewport.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y0, 0))
            for (i in 1..10) viewport.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16L, MotionEvent.ACTION_MOVE, x, y0 + (y1 - y0) * i / 10f, 0))
            viewport.dispatchTouchEvent(MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_UP, x, y1, 0))
        }
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, max, 0)
        // Off (the default): the top is the top.
        swipeUp(0.5f)
        assertEquals(100, tile.boost)
        // On: past the top, louder.
        Prefs.swipeBoost = true
        swipeUp(0.5f)
        assertEquals(200, tile.boost)
        assertTrue(tile.bubbleText()!!.contains("Boost 200 %"))
        // ⋯ → 🔊 Volume boost sets it too.
        tile.setBoost(125)
        assertEquals(125, tile.boost)
        a.finish()
    }

    @Test fun playbackSettingsApplyWhenAVideoOpens() {
        Prefs.defaultSpeed = 1.5f
        Prefs.atEnd = "repeat"
        Prefs.maxZoom = 4f
        val a = player(0)
        val tile = a.tiles[0]
        assertEquals(1.5f, tile.player.playbackParameters.speed, 0.001f)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, tile.player.repeatMode)
        assertEquals(4f, tile.zoom.maxK, 0.001f)
        // 📊 Playback stats.
        a.toggleStats()
        idle()
        assertTrue(tile.statsText()!!, tile.statsText()!!.contains("speed 1.5×"))
        a.toggleStats()
        assertEquals(null, tile.statsText())
        // 🌙 Sleep timer pauses everything.
        a.setSleep(15)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(15).plusSeconds(1))
        assertTrue(a.tiles.none { it.player.playWhenReady })
        a.finish()
    }

    @Test fun clipTools() {
        seedHistory()
        val a = player(0)
        a.onClips(a.tiles[0])
        idle()
        shot(a, "08-clip-tools")
        a.finish()
    }

    @Test fun myClipsAndWall() {
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(60)
        shot(clips, "09-my-clips")

        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertEquals(4, wall.tiles.size)
        assertTrue(wall.tiles.all { it.mode == VideoTile.Mode.WALL })
        // Four different videos have clips, so the four tiles show four different videos.
        assertEquals(4, wall.tiles.mapNotNull { it.wallClip?.video?.key }.toSet().size)
        shot(wall, "12-clip-wall")
        wall.finish()

        // ★ With ratings on, a wall asked for 4★ gets only the 4★ and 5★ clips (off: stars aren't counted).
        Prefs.clipStars = true
        val starred = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 4, "", inOrder = false)))
        idle()
        assertEquals(2, starred.tiles.size)
        starred.finish()
    }

    @Test fun wallTilesRepeatTheirClipUntilNext() {
        seedHistory()
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertTrue("each clip repeats", wall.tiles.all { it.player.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE })
        assertTrue("nothing queued after it", wall.tiles.all { it.player.mediaItemCount == 1 })
        // ⏭ still moves a tile on, and the new clip repeats too. (The tile showing ref(0), which has a
        // second clip; with every other video on screen, a one-clip video's tile replays its clip.)
        val t = wall.tiles.first { it.wallClip?.video?.key == ref(0).key }
        val before = t.wallClip!!.clip.id
        t.next()
        idle()
        assertTrue(t.wallClip!!.clip.id != before)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, t.player.repeatMode)
        // Turned off: tiles move on by themselves again.
        Prefs.wallRepeat = false
        wall.tiles.forEach { it.wallAdvanceChanged() }
        idle()
        assertTrue(wall.tiles.all { it.player.repeatMode == androidx.media3.common.Player.REPEAT_MODE_OFF })
        assertTrue("next clips queued", wall.tiles.all { it.player.mediaItemCount == 2 })
        wall.finish()
    }

    /* ---------- ▦ wall controls: ⏮, ▤ pick, 🎞 same video, all tiles, ⏱ moving on ---------- */

    /** ref(0) has three clips, ref(1) two, ref(2) to ref(7) one each. */
    private fun wallOf(tiles: Int, clips: Int = 8): PlayerActivity {
        for (at in listOf(20_000L, 1_000L, 10_000L)) Store.addClip(ref(0), at, at + 4_000, 1, 0, null)
        for (at in listOf(1_000L, 9_000L)) Store.addClip(ref(1), at, at + 4_000, 1, 0, null)
        for (i in 2 until clips) Store.addClip(ref(i), 1_000, 5_000, 1, 0, null)
        Prefs.wallTiles = tiles
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle(); tick(300); idle()
        assertEquals(tiles, a.tiles.size)
        return a
    }
    private fun VideoTile.at() = wallClip!!.let { it.video.key to it.clip.start }
    private fun clipAt(i: Int, start: Long) = Store.allClips().single { it.video.key == ref(i).key && it.clip.start == start }

    @Test fun aWallTileGoesBackToTheClipsItShowedAndForwardAgain() {
        val a = wallOf(2)
        val t = a.tiles[0]
        val first = t.at()
        assertFalse("nothing before the first", t.previous())
        assertEquals(first, t.at())
        t.next(); idle(); val second = t.at()
        t.next(); idle(); val third = t.at()
        assertEquals(3, setOf(first, second, third).size)
        // ⏮ the button, then a swipe to the right.
        (t.findNamed("tile:wallprev") ?: t.findNamed("tile:prev"))!!.performClick(); idle()
        assertEquals(second, t.at())
        drag({ t.dispatchTouchEvent(it) }, t.width * 0.1f, t.height / 2f, t.width * 0.8f, t.height / 2f); idle()
        assertEquals(first, t.at())
        // Forward: the same clips again, in order. The player holds just the one clip.
        t.next(); idle(); assertEquals(second, t.at())
        drag({ t.dispatchTouchEvent(it) }, t.width * 0.8f, t.height / 2f, t.width * 0.1f, t.height / 2f); idle()
        assertEquals(third, t.at())
        assertEquals(1, t.player.mediaItemCount)
        // A swipe too short to count changes nothing.
        drag({ t.dispatchTouchEvent(it) }, t.width * 0.4f, t.height / 2f, t.width * 0.55f, t.height / 2f); idle()
        assertEquals(third, t.at())
        a.finish()
    }

    @Test fun goingBackOnTheWallLeavesOutDeletedAndHiddenVideosAndFollowsRenames() {
        val a = wallOf(1)
        val t = a.tiles[0]
        for ((i, at) in listOf(2 to 1_000L, 3 to 1_000L, 4 to 1_000L, 5 to 1_000L)) { t.playWallClip(clipAt(i, at)); idle() }
        // The one before (4) is renamed, 3 deleted, 2 hidden in the private area.
        val now = ref(4).copy(uri = "file:///data/moved/Four.mp4", name = "Four, renamed.mp4")
        Store.relocate(ref(4), now, private = false)
        a.javaClass.getDeclaredMethod("renamed", VideoRef::class.java, VideoRef::class.java).apply { isAccessible = true }.invoke(a, ref(4), now)
        a.onVideosDeleted(listOf(ref(3))); idle()
        Store.setPrivate(listOf(ref(2)), true); idle()
        assertTrue(t.previous()); idle()
        assertEquals(now.uri, t.wallClip!!.video.uri)
        // Before that only the clip the wall began with is left, if that wasn't one of them.
        t.previous(); idle()
        assertTrue("${t.at()}", t.wallClip!!.video.key != ref(3).key && t.wallClip!!.video.key != ref(2).key)
        a.finish()
    }

    @Test fun deletingTheVideoShowingOnTheWallNeverLeadsBackToIt() {
        val a = wallOf(1)
        val t = a.tiles[0]
        t.playWallClip(clipAt(2, 1_000)); idle()
        t.playWallClip(clipAt(0, 10_000)); idle()
        t.sameVideo = true
        a.onVideosDeleted(listOf(ref(0))); idle()
        assertTrue(t in a.tiles)
        assertTrue(t.wallClip!!.video.key != ref(0).key)
        assertFalse("its video is gone: clips of the others again", t.sameVideo)
        repeat(6) { t.previous(); idle(); assertTrue(t.wallClip!!.video.key != ref(0).key) }
        a.finish()
    }

    @Test fun aWallTileKeptToItsVideoStepsThroughThatVideosClips() {
        val a = wallOf(2)
        val t = a.tiles[0]
        t.playWallClip(clipAt(0, 10_000)); idle()
        val item = a.moreMenu(t).find(PlayerActivity.MORE_SAME_VIDEO)!!
        assertTrue(item.label, item.label.contains("3 clips"))
        a.onMoreItem(t, PlayerActivity.MORE_SAME_VIDEO, View(a)); idle()
        assertTrue(t.sameVideo)
        assertTrue(treeText(t).contains("🎞"))
        // In time order, round and round, either way.
        fun starts(n: Int, step: () -> Unit) = List(n) { step(); idle(); assertEquals(ref(0).key, t.at().first); t.at().second }
        assertEquals(listOf(20_000L, 1_000L, 10_000L, 20_000L), starts(4) { t.next() })
        assertEquals(listOf(10_000L, 1_000L, 20_000L), starts(3) { t.previous() })
        // Moving on by itself stays with the video too.
        Prefs.wallRepeat = false
        t.wallAdvanceChanged(); idle()
        assertEquals(ref(0).key, t.upcomingClip()!!.video.key)
        assertEquals(1_000L, t.upcomingClip()!!.clip.start)
        // Off again: other videos' clips come, and the way back still works.
        a.onMoreItem(t, PlayerActivity.MORE_SAME_VIDEO, View(a)); idle()
        assertFalse(t.sameVideo)
        val seen = List(8) { t.next(); idle(); t.at().first }
        assertTrue("$seen", seen.any { it != ref(0).key })
        // A one-clip video has nothing to step through: not offered.
        t.playWallClip(clipAt(5, 1_000)); idle()
        assertTrue(a.moreMenu(t).find(PlayerActivity.MORE_SAME_VIDEO) == null)
        a.finish()
    }

    @Test fun aClipPickedFromTheWallPlaysInThatTile() {
        val a = wallOf(2)
        val (t, other) = a.tiles
        // (Not the clip picked below, which a shuffled wall may begin with: then there'd be nothing to go back to.)
        t.playWallClip(clipAt(4, 1_000)); idle()
        val before = t.at(); val others = other.at()
        a.onMoreItem(t, PlayerActivity.MORE_WALL_PICK, View(a)); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val list = d.window!!.decorView.findNamed("wallpick:list") as androidx.recyclerview.widget.RecyclerView
        assertEquals("every clip of the wall", 11, list.adapter!!.itemCount)
        // Search: the tag, or a word of a name.
        Store.updateClip(ref(0).key, clipAt(0, 20_000).clip.copy(tags = listOf("goals"), name = "The last one"))
        d.dismiss()
        val d2 = a.pickWallClip(t)!!; idle()
        val list2 = d2.window!!.decorView.findNamed("wallpick:list") as androidx.recyclerview.widget.RecyclerView
        (d2.window!!.decorView.findNamed("wallpick:search") as android.widget.EditText).setText("#goals"); idle()
        assertEquals(1, list2.adapter!!.itemCount)
        list2.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        list2.layout(0, 0, 800, 800)
        assertTrue(treeText(list2), treeText(list2).contains("The last one"))
        list2.getChildAt(0).performClick(); idle()
        assertFalse(d2.isShowing)
        assertEquals(ref(0).key to 20_000L, t.at())
        assertEquals("only that tile", others, other.at())
        // ⏮ leads back to what it showed.
        assertTrue(t.previous()); idle()
        assertEquals(before, t.at())
        a.finish()
    }

    @Test fun allTilesStepAndPauseTogetherAndPinnedOnesKeepTheirClip() {
        val a = wallOf(4)
        val bar = a.findViewById<View>(android.R.id.content).findNamed("wall:bar")!!
        assertEquals(View.VISIBLE, bar.visibility)
        val pinned = a.tiles[1]
        a.onMoreItem(pinned, PlayerActivity.MORE_PIN, View(a)); idle()
        // One tile loops one video's clips instead: it steps with the others.
        val loop = a.tiles[2]
        loop.openClips(listOf(ref(0)))
        // Paused: the stand-in video is shorter than its clips, so they'd end at once and the loop go on by itself.
        loop.player.playWhenReady = false; idle()
        shot(a, "72-wall-all-tiles")
        fun part() = loop.player.currentMediaItem!!.clippingConfiguration.startPositionMs
        val kept = pinned.at()
        val before = listOf(a.tiles[0].at(), a.tiles[3].at()); val part0 = part()
        bar.findNamed("wall:allnext")!!.performClick(); idle()
        assertEquals(kept, pinned.at())
        assertTrue(a.tiles[0].at() != before[0] && a.tiles[3].at() != before[1])
        assertEquals(1_000L, part0)
        assertEquals(10_000L, part())
        bar.findNamed("wall:allprev")!!.performClick(); idle()
        assertEquals(before, listOf(a.tiles[0].at(), a.tiles[3].at()))
        assertEquals(part0, part())
        assertEquals(kept, pinned.at())
        // ⏯ all of them, the pinned one too.
        a.tiles.forEach { it.player.playWhenReady = false }
        a.playPauseAll(); idle()
        assertTrue(a.tiles.all { it.player.playWhenReady })
        // Down to one tile: its own buttons do.
        a.tiles.drop(1).forEach { a.onClose(it) }; idle()
        assertEquals(View.GONE, bar.visibility)
        a.finish()
    }

    @Test fun wallTilesMoveOnAfterSoManyPlaysOrSeconds() {
        val a = wallOf(2)
        val (t, pinned) = a.tiles
        a.onMoreItem(pinned, PlayerActivity.MORE_PIN, View(a)); idle()
        val one = androidx.media3.common.Player.REPEAT_MODE_ONE
        val off = androidx.media3.common.Player.REPEAT_MODE_OFF
        // ⏱ After 3 plays: it repeats, and on the third the next clip is ready behind it.
        a.onMoreItem(t, 21, View(a)); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val at = WallAdvance.choices.indexOf(WallAdvance(plays = 3))
        d.listView.performItemClick(d.listView.adapter.getView(at, null, d.listView), at, at.toLong()); idle()
        assertEquals(WallAdvance(plays = 3), Prefs.wallAdvance)
        assertEquals(one, t.player.repeatMode)
        t.wallClipAgain(); idle()
        assertEquals("the second play", one, t.player.repeatMode); assertEquals(1, t.player.mediaItemCount)
        t.wallClipAgain(); idle()
        assertEquals("the last play", off, t.player.repeatMode); assertEquals(2, t.player.mediaItemCount)
        val coming = t.upcomingClip()!!
        t.next(); idle()
        assertEquals(coming.clip.id, t.wallClip!!.clip.id)
        assertEquals("the new clip's first play", one, t.player.repeatMode)
        repeat(5) { pinned.wallClipAgain() }; idle()
        assertEquals("📌 stays", one, pinned.player.repeatMode); assertEquals(1, pinned.player.mediaItemCount)
        // ⏱ After 10 seconds of playing.
        a.setWallAdvance(WallAdvance(secs = 10)); idle()
        assertEquals(one, t.player.repeatMode)
        val now = t.at()
        t.wallPlayed(9_900, 10); idle()
        assertEquals(now, t.at())
        t.wallPlayed(200, 10); idle()
        assertTrue(t.at() != now)
        // Counted afresh for the new clip.
        val then = t.at()
        t.wallPlayed(9_900, 10); idle()
        assertEquals(then, t.at())
        // Reset to defaults: repeats again.
        Prefs.resetSettings()
        assertTrue(Prefs.wallAdvance.never)
        Prefs.wallRepeat = false
        assertEquals(WallAdvance.ONCE, Prefs.wallAdvance)
        a.finish()
    }

    @Test fun aSmallWallTileHasRoomForTheClipBefore() {
        val upright = Prefs.gridUpright
        Prefs.gridUpright = true
        val a = wallOf(4)
        idle(); tick(300); idle()
        val t = a.tiles[1]
        shot(a, "73-wall-2x2")
        // ⏮ ▶ ⏭ ✕ ⋯ in one row, 🔊 with the jumps below: nothing squeezed, nothing left out.
        for (n in listOf("tile:wallprev", "tile:wallplay", "tile:wallnext", "tile:close", "tile:more", "tile:back", "tile:ahead")) {
            val b = t.findNamed(n)!!
            assertTrue("$n is ${b.width} wide", b.width >= 30 * a.resources.displayMetrics.density)
        }
        // A tile with no room below leaves ⏮ to ⋯ and the swipe.
        assertTrue(a.moreMenu(t).find(PlayerActivity.MORE_PREV) != null)
        a.finish()
        Prefs.gridUpright = upright
    }

    private fun PlayerActivity.showControls(show: Boolean) =
        javaClass.getDeclaredMethod("setControls", Boolean::class.java).apply { isAccessible = true }.invoke(this, show)

    /** Where every tile is, with the controls away and with them (and the All tiles strip) showing. */
    private fun theStripMovesNoTile(tiles: Int, shot: String) {
        // (More clips than tiles: 11 of wallOf's, and these.)
        for (i in 2 until 8) Store.addClip(ref(i), 9_000, 12_000, 1, 0, null)
        val a = wallOf(tiles)
        val bar = a.findViewById<View>(android.R.id.content).findNamed("wall:bar")!!
        fun places() = a.tiles.map { listOf(it.left, it.top, it.width, it.height) }
        a.showControls(false); idle(); tick(400); idle()
        assertEquals(View.GONE, bar.visibility)
        val away = places()
        a.showControls(true); idle(); tick(400); idle()
        assertEquals(View.VISIBLE, bar.visibility)
        shot(a, shot)
        // (The gap between tiles is a few pixels wider while the controls show.)
        val slack = 4 * a.resources.displayMetrics.density
        places().zip(away).forEachIndexed { i, (now, was) ->
            now.zip(was).forEach { (x, y) -> assertTrue("tile $i went from $was to $now", kotlin.math.abs(x - y) <= slack) }
        }
        // The bottom tiles' buttons are above the strip, and none is taller than its tile.
        val top = middleOf(bar).second - bar.height / 2f
        for (t in a.tiles) {
            val more = t.findNamed("tile:more")!!
            assertTrue(middleOf(more).second + more.height / 2f <= maxOf(top, middleOf(t).second + t.height / 2f) + 1)
            if (middleOf(t).second + t.height / 2f > top + 1) assertTrue(middleOf(more).second + more.height / 2f <= top + 1)
        }
        a.finish()
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi") fun theAllTilesStripMovesNoTileOfEightSideways() = theStripMovesNoTile(8, "74-wall-8-sideways")
    @Test @Config(qualifiers = "w891dp-h411dp-land-xhdpi") fun theAllTilesStripMovesNoTileOfFourSideways() = theStripMovesNoTile(4, "75-wall-4-sideways")
    @Test fun theAllTilesStripMovesNoTileOfFourUpright() = theStripMovesNoTile(4, "76-wall-4-upright")
    @Test @Config(qualifiers = "w360dp-h780dp-xhdpi") fun theAllTilesStripMovesNoTileOfTwelveUpright() = theStripMovesNoTile(12, "77-wall-12-upright")

    @Test @Config(qualifiers = "w360dp-h780dp-xxhdpi") fun aNarrowWallTilesJumpsStayOnOneLine() {
        val upright = Prefs.gridUpright
        Prefs.gridUpright = true
        val a = wallOf(4)
        idle(); tick(300); idle()
        shot(a, "78-wall-2x2-narrow")
        for (n in listOf("tile:back", "tile:ahead")) {
            val b = a.tiles[0].findNamed(n) as android.widget.TextView
            val room = b.width - b.paddingLeft - b.paddingRight
            assertEquals(1, b.lineCount)
            assertTrue("$n needs ${b.paint.measureText(b.text.toString())} and has $room", b.paint.measureText(b.text.toString()) <= room)
        }
        a.finish()
        Prefs.gridUpright = upright
    }

    @Test fun theOpenClipPickerFollowsWhatsHiddenAndDeleted() {
        val a = wallOf(2)
        val t = a.tiles[0]
        val d = a.pickWallClip(t)!!; idle()
        val list = d.window!!.decorView.findNamed("wallpick:list") as androidx.recyclerview.widget.RecyclerView
        assertEquals(11, list.adapter!!.itemCount)
        Store.setPrivate(listOf(ref(5)), true); idle()
        assertEquals("hidden: gone from the list", 10, list.adapter!!.itemCount)
        a.onVideosDeleted(listOf(ref(6))); idle()
        assertEquals("deleted too", 9, list.adapter!!.itemCount)
        // What was typed still counts.
        (d.window!!.decorView.findNamed("wallpick:search") as android.widget.EditText).setText(ref(1).name.lowercase()); idle()
        val found = list.adapter!!.itemCount
        assertTrue("$found", found in 1..8)
        Store.setPrivate(listOf(ref(7)), true); idle()
        assertEquals(found, list.adapter!!.itemCount)
        // Nothing left to pick: it closes.
        a.onVideosDeleted((0 until 8).map { ref(it) }); idle()
        assertFalse(d.isShowing)
        a.finish()
    }

    @Test fun afterSoManyPlaysCountsFromWhenItsChosen() {
        val a = wallOf(2)
        val (t, pinned) = a.tiles
        a.onMoreItem(pinned, PlayerActivity.MORE_PIN, View(a)); idle()
        val one = androidx.media3.common.Player.REPEAT_MODE_ONE
        val off = androidx.media3.common.Player.REPEAT_MODE_OFF
        repeat(15) { t.wallClipAgain(); pinned.wallClipAgain() }; idle()
        a.setWallAdvance(WallAdvance(plays = 3)); idle()
        assertEquals("the play under way is the first of three", one, t.player.repeatMode)
        t.wallClipAgain(); idle(); assertEquals(one, t.player.repeatMode)
        t.wallClipAgain(); idle(); assertEquals(off, t.player.repeatMode)
        // 📌 off: counted from then.
        repeat(5) { pinned.wallClipAgain() }
        a.onMoreItem(pinned, PlayerActivity.MORE_PIN, View(a)); idle()
        assertEquals(one, pinned.player.repeatMode)
        a.setWallAdvance(WallAdvance.ONCE); idle()
        assertEquals(off, pinned.player.repeatMode)
        a.finish()
    }

    @Test fun aClipThatFailsAfterGoingBackLosesNoClipOfTheWay() {
        val a = wallOf(1)
        val t = a.tiles[0]
        t.playWallClip(clipAt(2, 1_000)); idle()
        t.playWallClip(clipAt(3, 1_000)); idle()
        a.setWallAdvance(WallAdvance.ONCE); idle()
        assertTrue(t.previous()); idle()
        assertEquals(ref(2).key, t.at().first)
        assertEquals("the clip it came from is ready behind it", ref(3).key, t.upcomingClip()!!.video.key)
        // As a failure leaves the player: stopped where it is, meaning to play. (The next clip then repeats, or
        // the stand-in video, shorter than its clips, would go on by itself.)
        t.player.stop()
        Prefs.wallAdvance = WallAdvance.NEVER
        t.handleError(androidx.media3.common.PlaybackException("busy", null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        tick(1_600); idle()
        assertEquals("on to the clip it came from, not past it", ref(3).key, t.at().first)
        a.finish()
    }

    @Test fun aPinnedTileGivenAnotherVideoStepsWithTheOthersAgain() {
        val a = wallOf(2)
        val t = a.tiles[0]
        a.onMoreItem(t, PlayerActivity.MORE_PIN, View(a)); idle()
        a.onMoreItem(a.tiles[1], PlayerActivity.MORE_PIN, View(a)); idle()
        a.stepAll(1); idle()
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("pinned"))
        t.openClips(listOf(ref(0)))
        t.player.playWhenReady = false; idle()
        assertFalse(t.pinned)
        assertEquals(1_000L, t.player.currentMediaItem!!.clippingConfiguration.startPositionMs)
        a.stepAll(1); idle()
        assertEquals(10_000L, t.player.currentMediaItem!!.clippingConfiguration.startPositionMs)
        // Whole videos in every tile: nothing to step, and it says so.
        a.tiles.toList().forEach { it.open(ref(4)) }; idle()
        assertFalse(a.tiles[1].pinned)
        a.stepAll(1); idle()
        assertEquals("No tile is playing clips now", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        a.finish()
    }

    @Test fun theWayBackFollowsClipsDeletedSwitchedOffAndChanged() {
        val a = wallOf(1)
        val t = a.tiles[0]
        for (i in 2..5) { t.playWallClip(clipAt(i, 1_000)); idle() }
        Store.updateClip(ref(4).key, clipAt(4, 1_000).clip.copy(start = 2_000))
        Store.deleteClip(ref(3).key, clipAt(3, 1_000).clip.id)
        Store.updateClip(ref(2).key, clipAt(2, 1_000).clip.copy(on = false)); idle()
        assertTrue(t.previous()); idle()
        assertEquals("its new start", ref(4).key to 2_000L, t.at())
        t.previous(); idle()
        assertTrue("${t.at()}", t.at().first != ref(3).key && t.at().first != ref(2).key)
        a.finish()
    }

    @Test fun aClipPickedOnAWallPlayedInOrderGoesOnFromThere() {
        for (i in 0 until 8) Store.addClip(ref(i), 1_000, 5_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = true)))
        idle(); tick(300); idle()
        val t = a.tiles.single()
        val order = Store.allClips().sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start })).map { it.video.key }
        t.player.playWhenReady = false
        a.pickWallClip(t)!!.let { d ->
            idle()
            val list = d.window!!.decorView.findNamed("wallpick:list") as androidx.recyclerview.widget.RecyclerView
            list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(4_000, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 800, 4_000)
            list.getChildAt(5).performClick(); idle()
        }
        assertEquals(order[5], t.at().first)
        t.next(); idle(); assertEquals(order[6], t.at().first)
        t.next(); idle(); assertEquals(order[7], t.at().first)
        a.finish()
    }

    @Test fun aPinnedTileKeptToItsVideoDropsTheOldCategorysClips() {
        val a = wallOf(2)
        val t = a.tiles[0]
        Store.updateClip(ref(0).key, clipAt(0, 10_000).clip.copy(tags = listOf("goals")))
        Store.updateClip(ref(5).key, clipAt(5, 1_000).clip.copy(tags = listOf("goals", "five")))
        a.setWallAdvance(WallAdvance.ONCE)
        t.playWallClip(clipAt(0, 1_000)); idle()
        a.onMoreItem(t, PlayerActivity.MORE_SAME_VIDEO, View(a)); idle()
        assertNotNull(t.upcomingClip())
        a.onMoreItem(t, PlayerActivity.MORE_PIN, View(a)); idle()
        a.showOnWall("goals", null); idle()
        assertTrue(t.pinned && t.sameVideo)
        t.next(); idle()
        assertEquals("only that category's clip of the video", ref(0).key to 10_000L, t.at())
        // A category without its video: not kept to it any more.
        a.showOnWall("five", null); idle()
        assertFalse(t.sameVideo)
        assertFalse(treeText(t).contains("🎞"))
        t.next(); idle()
        assertEquals(ref(5).key, t.at().first)
        a.finish()
    }

    @Test fun aZoomedInClipsLoopOnTheWallIsMovedNotSkipped() {
        val a = wallOf(2)
        val t = a.tiles[0]
        t.openClips(listOf(ref(0)))
        t.player.playWhenReady = false; idle(); tick(300); idle()
        fun part() = t.player.currentMediaItem!!.clippingConfiguration.startPositionMs
        fun swipeOn() { drag({ t.dispatchTouchEvent(it) }, t.width * 0.8f, t.height / 2f, t.width * 0.1f, t.height / 2f); idle() }
        val first = part()
        val (x, y) = t.width / 2f to t.height * 0.4f
        tapAt({ t.dispatchTouchEvent(it) }, x, y); tick(100); tapAt({ t.dispatchTouchEvent(it) }, x, y); idle()
        assertTrue("${t.zoom.k}", t.zoom.k > 1.01f)
        val was = t.zoom.tx
        swipeOn()
        assertEquals("the same clip", first, part())
        assertTrue("moved", t.zoom.tx != was)
        t.resetZoom(); idle()
        t.player.playWhenReady = false
        swipeOn()
        assertTrue(part() != first)
        a.finish()
    }

    @Test fun aWallWithOneClipKeepsPlayingIt() {
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Prefs.wallTiles = 1
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        val t = a.tiles[0]
        val item = t.player.currentMediaItem!!.mediaId
        t.wallPlayed(60_000, 10); idle()
        assertEquals("not started over half way", item, t.player.currentMediaItem!!.mediaId)
        assertFalse(t.previous())
        t.next(); idle()
        assertFalse("the same clip isn't one to go back to", t.hasPrevious())
        a.finish()
    }

    @Test fun loopingAVideosClipsPlaysThemInOrderAndIsRemembered() {
        seedHistory() // ref(0) has 12–17.5 s (plays 1×) and 40–44 s (plays 2×)
        val a = player(0)
        val t = a.tiles[0]
        a.loopClipsOf(t)
        idle()
        assertEquals(VideoTile.Mode.CLIPS, t.mode)
        assertEquals("A–B once, C–D twice", 3, t.player.mediaItemCount)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ALL, t.player.repeatMode)
        assertEquals(12_000L, t.segment?.clip?.start)
        assertTrue(Store.loopsClips(ref(0).key))
        val chip = findAll(t).filterIsInstance<android.widget.TextView>().first { it.text.startsWith("🔁") }
        assertTrue(chip.text.toString(), chip.text.contains("Clip 1/2"))
        shot(a, "16-clips-loop")
        // ⏭ goes to the next clip, not to the same one again.
        t.next(); idle()
        assertEquals(40_000L, t.segment?.clip?.start)
        t.next(); idle()
        assertEquals("round again", 12_000L, t.segment?.clip?.start)
        a.finish()
        // Opening the video again plays its clips.
        val again = player(0)
        assertEquals(VideoTile.Mode.CLIPS, again.tiles[0].mode)
        // ▶ Play normally: the whole video, and no longer remembered.
        again.tiles[0].stopClips(); idle()
        assertEquals(VideoTile.Mode.NORMAL, again.tiles[0].mode)
        assertTrue(!Store.loopsClips(ref(0).key))
        again.finish()
    }

    @Test fun playNextQueuesAnotherVideoAfterThisOne() {
        seedHistory() // ref(0): two clips (3 parts); ref(2): no clips
        val a = player(0)
        val t = a.tiles[0]
        // ⋯ → Play next, then pick a video in the library picker.
        a.pickNext(t)
        idle()
        shot(a, "17-play-next-picker")
        a.javaClass.getDeclaredMethod("picked", VideoRef::class.java).apply { isAccessible = true }.invoke(a, ref(2))
        idle()
        assertEquals("still one tile", 1, a.tiles.size)
        assertEquals(VideoTile.Mode.CLIPS, t.mode)
        assertEquals(listOf(ref(0).name, ref(2).name), t.playlist.map { it.name })
        assertEquals("ref(0)'s three parts, then ref(2) whole", 4, t.player.mediaItemCount)
        // And a third, queued on the loop that's already running.
        t.playNext(ref(1)); idle()
        assertEquals(3, t.playlist.size)
        assertEquals("ref(1)'s one clip", 5, t.player.mediaItemCount)
        a.finish()
    }

    private fun pick(a: PlayerActivity, r: VideoRef) =
        a.javaClass.getDeclaredMethod("picked", VideoRef::class.java).apply { isAccessible = true }.invoke(a, r)

    @Test fun eachVideoInAQueueCountsAsWatchedOnce() {
        seedHistory() // ref(0): two clips (three parts); ref(2): no clips, plays whole
        val a = player(0)
        val t = a.tiles[0]
        t.playNext(ref(2)); idle()
        fun toRef2() = repeat(6) { if (t.segment?.video?.key != ref(2).key) { t.next(); idle() } }
        toRef2()
        assertEquals(ref(2).key, t.segment?.video?.key)
        assertEquals("counted when the loop came to it", 1, Store.get(ref(2).key)?.views)
        assertTrue("now in Recently watched", (Store.get(ref(2).key)?.last ?: 0) > 0)
        // Coming round again doesn't count it twice.
        t.next(); idle()
        toRef2()
        assertEquals(1, Store.get(ref(2).key)?.views)
        a.finish()
    }

    @Test fun playNextClosesTheClipTools() {
        seedHistory()
        val a = player(0)
        val t = a.tiles[0]
        a.onClips(t); idle()
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        assertEquals(View.VISIBLE, panel.visibility)
        a.pickNext(t); idle()
        pick(a, ref(2)); idle()
        assertEquals(VideoTile.Mode.CLIPS, t.mode)
        assertEquals("marks would be clip-relative in a loop", View.GONE, panel.visibility)
        a.finish()
    }

    @Test fun aDeletedVideoLeavesTheQueues() {
        seedHistory()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.loopIntent(app, listOf(ref(0), ref(2)))))
        idle()
        val t = a.tiles[0]
        a.onVideosDeleted(listOf(ref(2)))
        assertEquals("the tile stays", 1, a.tiles.size)
        assertEquals(listOf(ref(0).name), t.playlist.map { it.name })
        assertEquals("only ref(0)'s three parts", 3, t.player.mediaItemCount)
        // With nothing left to play, the tile closes.
        a.onVideosDeleted(listOf(ref(0)))
        assertTrue(a.isFinishing)
    }

    @Test fun aWallTileWhoseVideoIsDeletedClosesWhenNoOtherClipIsLeft() {
        // The wall's only clips are of one video: deleting it leaves nothing for its tiles to show.
        Store.addClip(ref(0), 12_000, 17_500, 1, 0, null)
        Store.addClip(ref(0), 40_000, 44_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = true)))
        idle()
        assertTrue(a.tiles.isNotEmpty() && a.tiles.all { it.mode == VideoTile.Mode.WALL && it.wallClip?.video?.key == ref(0).key })
        a.onVideosDeleted(listOf(ref(0))); idle()
        assertTrue("no tile goes on showing the deleted video", a.tiles.none { it.wallClip?.video?.key == ref(0).key })
        assertTrue("with nothing left to play, the player closes", a.isFinishing)
    }

    @Test fun playTheWholeVideoOverridesItsRememberedLoop() {
        seedHistory()
        Store.setLoopClips(ref(0), true)
        val looped = player(0)
        assertEquals(VideoTile.Mode.CLIPS, looped.tiles[0].mode)
        looped.finish()
        val whole = open(Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.intent(app, listOf(ref(0))).putExtra(PlayerActivity.EXTRA_WHOLE, true)))
        idle()
        assertEquals(VideoTile.Mode.NORMAL, whole.tiles[0].mode)
        assertTrue("the remembered loop is kept for next time", Store.loopsClips(ref(0).key))
        whole.finish()
    }

    @Test fun theScreenComesBackAsItWasWhenAndroidRecreatesIt() {
        seedHistory()
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        controllers += c
        c.setup(); idle()
        val a = c.get()
        pick(a, ref(1)); idle()          // a second video
        a.tiles[0].playNext(ref(2)); idle() // and one queued after the first
        a.toggleSound(a.tiles[1])
        c.recreate(); idle()
        val b = c.get()
        assertTrue(b !== a)
        assertEquals(2, b.tiles.size)
        assertEquals(VideoTile.Mode.CLIPS, b.tiles[0].mode)
        assertEquals(listOf(ref(0).name, ref(2).name), b.tiles[0].playlist.map { it.name })
        assertEquals(ref(1).name, b.tiles[1].ref?.name)
        assertTrue("sound stays on the second", b.isAudible(b.tiles[1]))
    }

    @Test fun aLoopingClipComesBackLoopingWhenAndroidRecreatesThePlayer() {
        seedHistory() // ref(0): 12–17.5 s, saved at 2× zoom
        val clip = Store.clips(ref(0).key).first { it.start == 12_000L }
        val c = Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.clipIntent(app, ClipRef(ref(0), clip), -1))
        controllers += c
        c.setup(); idle()
        assertEquals(12_000L, c.get().tiles[0].loop?.start)
        c.recreate(); idle()
        val t = c.get().tiles.single()
        assertEquals(VideoTile.Mode.NORMAL, t.mode)
        assertEquals("still looping the clip", 12_000L, t.loop?.start)
        assertEquals(17_500L, t.loop?.end)
        assertEquals("until stopped", -1, t.loop?.remaining)
        assertEquals("with its framing", 2f, t.zoom.k, 0.05f)
    }

    /** A video the stand-in media can't open, so its length is the one it was saved with (the stand-in files are a few milliseconds long). */
    private fun longRef(name: String, ms: Long = 180_000) =
        VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "missing-$name")).toString(), name, ms / 1000, durationMs = ms)

    private fun click(root: View, label: String) {
        val v = findAll(root).filterIsInstance<android.widget.TextView>().firstOrNull { it.text.toString() == label }
            ?: throw AssertionError("no “$label” in: ${treeText(root)}")
        v.performClick()
        idle(5)
    }

    @Test fun cuttingOutABoringPartMakesAnEditThatSkipsIt() {
        val v = longRef("Beach walk.mp4")
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        t.player.seekTo(30_000); idle()
        a.makeEdit(t); idle()
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        assertTrue("not saved until the first change", t.editDraft && Store.edits().isEmpty())
        assertEquals("carries on where it was", 30_000L, t.editPosition())
        val panel = findView(a.window.decorView, EditPanel::class.java)!!
        assertEquals(View.VISIBLE, panel.visibility)
        // A where the boring part starts, B where it ends, ✂ Cut.
        t.seekEdit(Mark(0, 40_000)); idle()
        click(panel, "Set A")
        t.seekEdit(Mark(0, 70_000)); idle()
        click(panel, "Set B")
        shot(a, "30-edit-tools")
        click(panel, "✂ Cut A–B")
        val e = Store.edits().single()
        assertEquals("Beach walk (edit)", e.name)
        assertEquals(listOf(EditPart(v, 0, 40_000), EditPart(v, 70_000, 180_000)), e.parts)
        assertTrue(!t.editDraft)
        assertEquals("plays on right after the cut", 1, t.editIndex())
        assertEquals(40_000L, t.editPosition())
        assertEquals(2, t.player.mediaItemCount)
        assertEquals(70_000L, t.player.getMediaItemAt(1).clippingConfiguration.startPositionMs)
        assertTrue("one seek bar over the whole edit: 2:30 long", treeText(t).contains("/ 2:30"))
        // ⟦ Start part here: the second part now starts 10 s later.
        t.seekEdit(Mark(1, 80_000)); idle()
        click(panel, "[ Start here")
        assertEquals(EditPart(v, 80_000, 180_000), Store.edit(e.id)?.parts?.get(1))
        // ↩ Undo, twice: back to the whole video.
        click(panel, "↩ Undo")
        click(panel, "↩ Undo")
        assertEquals(listOf(EditPart(v, 0, 180_000)), Store.edit(e.id)?.parts)
        // ✕ on the chip leaves the edit: the video plays whole from where it was.
        t.stopLoop(); idle()
        assertEquals(VideoTile.Mode.NORMAL, t.mode)
        assertEquals(View.GONE, panel.visibility)
        a.finish()
    }

    @Test fun anEditPlaysItsPartsAsOneVideo() {
        val one = longRef("One.mp4")
        val two = longRef("Two.mp4", 60_000)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Best bits", listOf(
            EditPart(one, 10_000, 20_000),
            EditPart(two, 0, 8_000, speed = 2f, zoom = Zoom(2f, 0.5f, 0.5f)),
        )))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles.single()
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        assertEquals(2, t.player.mediaItemCount)
        assertEquals(10_000L, t.player.getMediaItemAt(0).clippingConfiguration.startPositionMs)
        assertEquals(20_000L, t.player.getMediaItemAt(0).clippingConfiguration.endPositionMs)
        assertEquals("round and round", androidx.media3.common.Player.REPEAT_MODE_ALL, t.player.repeatMode)
        assertTrue(treeText(t), treeText(t).contains("🎬 Best bits · part 1/2"))
        assertTrue("14 s long: 10 s, then 8 s at 2×", treeText(t).contains("/ 0:14"))
        // ⏭: the second part, at its speed and with its framing.
        t.next(); idle()
        assertEquals(1, t.editIndex())
        assertEquals(2f, t.player.playbackParameters.speed, 0.001f)
        assertEquals(2f, t.zoom.k, 0.05f)
        assertEquals(two.name, t.ref?.name)
        // Jumps move along the whole edit: 3 s back from the start of part 2 is 7 s into part 1.
        t.seekBy(-3_000); idle()
        assertEquals(0, t.player.currentMediaItemIndex)
        assertEquals(7_000L, t.player.currentPosition)
        assertEquals(1f, t.player.playbackParameters.speed, 0.001f)
        // ⋯ → This part's speed, and → Loop the edit, are kept in the edit.
        t.setPartSpeed(1.5f); idle()
        assertEquals(1.5f, Store.edit(e.id)!!.parts[0].speed, 0.001f)
        t.setEditLoop(false)
        assertEquals(false, Store.edit(e.id)?.loop)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, t.player.repeatMode)
        // Adding a video puts it at the end: its clips, or all of it.
        a.addToEdit(t, longRef("Three.mp4", 30_000)); idle()
        assertEquals(EditPart(longRef("Three.mp4", 30_000), 0, 30_000), Store.edit(e.id)!!.parts.last())
        assertEquals(3, t.player.mediaItemCount)
        a.finish()
    }

    @Test fun savingAClipsLoopAsAnEditKeepsWhatItPlays() {
        seedHistory() // ref(0): 12–17.5 s at 2× zoom, and 40–44 s that plays twice
        val a = player(0)
        val t = a.tiles[0]
        a.loopClipsOf(t); idle()
        a.saveLoopAsEdit(t); idle()
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        val e = Store.edits().single()
        assertEquals(listOf(12_000L to 17_500L, 40_000L to 44_000L, 40_000L to 44_000L), e.parts.map { it.start to it.end })
        assertEquals(Zoom(2f, 0.4f, 0.5f), e.parts[0].zoom)
        assertEquals(e.id, t.edit?.id)
        a.finish()
    }

    @Test fun aClipCanBeAddedToAnEditFromMyClips() {
        seedHistory()
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(30)
        val c = Store.allClips().first { it.video.key == ref(1).key }
        clips.javaClass.getDeclaredMethod("addToEdit", ClipRef::class.java).apply { isAccessible = true }.invoke(clips, c)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.listView.performItemClick(dialog.listView, 0, 0) // ➕ New edit
        idle()
        val e = Store.edits().single()
        assertEquals(listOf(EditPart(ref(1), 5_000, 9_000)), e.parts)
        assertEquals("Concert - Front Row (edit)", e.name)
    }

    @Test fun myEditsListsEditsAndKeepsPrivateOnesApart() {
        Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000), EditPart(ref(2), 3_000, 9_000))))
        val secret = Store.saveEdit(Edit(Store.newEditId(), "Secret", listOf(EditPart(ref(1), 0, 5_000))))
        Store.setPrivate(listOf(ref(1)), true)
        val list = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app)))
        idle(60)
        val text = treeText(list.window.decorView)
        assertTrue(text, text.contains("Holiday") && text.contains("2 parts") && text.contains("2 videos"))
        assertTrue(!text.contains("Secret"))
        shot(list, "31-my-edits")
        // A private edit doesn't play outside the private area.
        val outside = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, secret.id)))
        idle()
        assertTrue(outside.isFinishing)
        // The private area's list has it.
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private = true)))
        idle(60)
        assertTrue(treeText(priv.window.decorView).contains("Secret"))
        assertTrue(priv.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
    }

    @Test fun aPrivateVideoSavedDuringADecoySessionIsNotAnnounced() {
        // Started with the real PIN, then the area locked and opened with the decoy PIN.
        Privacy.unlock(decoy = true)
        val priv = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private = true)))
        idle()
        org.robolectric.shadows.ShadowToast.reset()
        Exports.last = Exports.Done("e1", "Secret trip", true, ref(4).copy(name = "Secret trip.mp4"), null)
        Exports.changed(); idle()
        Exports.last = Exports.Done("e2", "Secret night", true, null, "no room")
        Exports.changed(); idle()
        assertEquals("nothing said of either", 0, org.robolectric.shadows.ShadowToast.shownToastCount())
        // The real PIN: told as usual.
        priv.finish(); Privacy.lock(); Privacy.unlock()
        open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private = true)))
        idle()
        Exports.last = Exports.Done("e3", "Secret trip", true, ref(4).copy(name = "Secret trip.mp4"), null)
        Exports.changed(); idle()
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("Secret trip"))
        Privacy.lock()
    }

    @Test fun aDeletedVideoLeavesThePlayingEdit() {
        val one = longRef("One.mp4")
        val two = longRef("Two.mp4", 60_000)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(EditPart(one, 0, 5_000), EditPart(two, 0, 5_000), EditPart(one, 9_000, 12_000))))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles.single()
        // Deleting tells the screens first, then forgets the video (so a closing tile can't save it back).
        a.onVideosDeleted(listOf(two)); idle()
        Store.forget(listOf(two))
        assertEquals(1, a.tiles.size)
        assertEquals(2, t.player.mediaItemCount)
        assertTrue(t.editParts.none { it.video.key == two.key })
        assertEquals(t.editParts, Store.edit(e.id)?.parts)
        // ↩ Undo can't bring the deleted video back.
        assertTrue(!t.canUndoEdit())
        a.onVideosDeleted(listOf(one))
        Store.forget(listOf(one))
        assertTrue("nothing left to play", a.isFinishing)
    }

    @Test fun undoDoesNotBringBackADeletedVideoTakenOutOfTheEditBefore() {
        val one = longRef("One.mp4")
        val two = longRef("Two.mp4", 60_000)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(EditPart(one, 0, 5_000), EditPart(two, 0, 5_000))))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles.single()
        // Two's part is taken out with the edit tools (so Undo could bring it back)...
        t.changeEdit(e.copy(parts = e.parts.filter { it.video.key != two.key }), 0); idle()
        assertTrue(t.canUndoEdit())
        // ...then Two is deleted (from another tile, say).
        a.onVideosDeleted(listOf(two)); idle()
        Store.forget(listOf(two))
        // ↩ Undo doesn't bring it back, in the tile or in the saved edit.
        while (t.canUndoEdit()) { t.undoEdit(); idle() }
        assertTrue(t.editParts.none { it.video.key == two.key })
        assertTrue(Store.edit(e.id)!!.parts.none { it.video.key == two.key })
        a.finish()
    }

    @Test fun undoDoesNotBringBackAVideoHiddenSinceItWasTakenOut() {
        val one = longRef("One.mp4")
        val two = longRef("Two.mp4", 60_000)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(EditPart(one, 0, 5_000), EditPart(two, 0, 5_000))))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles.single()
        t.changeEdit(e.copy(parts = e.parts.filter { it.video.key != two.key }), 0); idle()
        // Two is hidden in VB Player (from the library) while this player stays open.
        Store.setPrivate(listOf(two), true)
        t.undoEdit(); idle()
        assertTrue("not back in the ordinary player", t.editParts.none { it.video.key == two.key })
        assertTrue(Store.edit(e.id)!!.parts.none { it.video.key == two.key })
        assertTrue(t.editParts.any { it.video.key == one.key })
        a.finish()
    }

    /** Moves the main thread's clock on, running what was waiting for that long (the subtitle ticker). */
    private fun tick(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    @Test fun aSubtitleFileShowsInStepAndCanBeMoved() {
        val v = longRef("Talk.mp4")
        val f = File(app.cacheDir, "Talk.srt").apply {
            writeText("1\n00:00:02,000 --> 00:00:04,000\nHello there\n\n2\n00:00:10,000 --> 00:00:12,000\nGoodbye\n")
        }
        val uri = android.net.Uri.fromFile(f)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        t.player.seekTo(2_500); idle()
        var problem: String? = "not answered"
        t.loadSubtitleFile(uri, "Talk.srt") { problem = it }
        repeat(100) { if (problem == "not answered") { Thread.sleep(20); idle(1) } }
        assertEquals(null, problem)
        tick(100)
        assertEquals("Hello there", t.subtitleText())
        assertEquals("Talk.srt", t.subtitleFileName())
        shot(a, "33-subtitles")
        // Moved a second later: at 2.5 s the file is at 1.5 s, before its first line.
        t.shiftSubtitles(1_000); tick(100)
        assertEquals("", t.subtitleText())
        t.player.seekTo(3_500); tick(100)
        assertEquals("Hello there", t.subtitleText())
        assertEquals(uri.toString() to 1_000L, Store.subtitles(v.key))
        a.finish()
        // Remembered: the video opens with them, moved as they were.
        val again = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t2 = again.tiles[0]
        t2.player.seekTo(11_500); tick(100)
        assertEquals("Goodbye", t2.subtitleText())
        // ⋯ → 💬 → Off: none, also next time.
        t2.subtitlesOff(); tick(100)
        assertEquals("", t2.subtitleText())
        assertEquals(VideoRecord.SUBS_OFF, Store.subtitles(v.key).first)
        again.finish()
    }

    @Test fun aPictureCanBeReshapedTurnedAndMirroredAndIsRememberedThatWay() {
        val a = player(0) // 1920×1080
        val t = a.tiles[0]
        val texture = t.textureView()
        val wideW = texture.layoutParams.width
        val wideH = texture.layoutParams.height
        assertTrue("wide as filmed", wideW > wideH)
        // 🔄 A quarter turn: the picture view is laid out the other way round, and turned.
        t.setLook(Look(turn = 90)); idle()
        assertEquals(90f, texture.rotation, 0.01f)
        // Still laid out in the video's own (wide) shape; turned, its height is the width shown.
        assertTrue("laid out wide", texture.layoutParams.width > texture.layoutParams.height)
        assertEquals(texture.layoutParams.height.toFloat(), t.pictureWidth(), 1f)
        assertTrue("shown upright, so it fills the upright screen's width", texture.layoutParams.height >= wideW - 1)
        // ⇋ Mirrored: turned sideways, that's the picture's own up-down.
        t.setLook(t.look.copy(mirror = true)); idle()
        assertTrue(texture.scaleY < 0 && texture.scaleX > 0)
        shot(a, "35-picture-turned")
        // Remembered: the video opens turned and mirrored.
        a.finish()
        val again = player(0)
        val t2 = again.tiles[0]
        assertEquals(Look(turn = 90, mirror = true), t2.look)
        assertEquals(90f, t2.textureView().rotation, 0.01f)
        // Stretched: the picture covers the whole tile.
        t2.setLook(Look(shape = "stretch")); idle()
        assertEquals(t2.width, t2.textureView().layoutParams.width)
        assertEquals(t2.height, t2.textureView().layoutParams.height)
        assertEquals(0f, t2.textureView().rotation, 0.01f)
        // 4:3: narrower than as filmed.
        t2.setLook(Look(shape = "4:3")); idle()
        val lp = t2.textureView().layoutParams
        assertEquals(4f / 3f, lp.width.toFloat() / lp.height, 0.02f)
        again.finish()
    }

    @Test fun theKidsLockIgnoresTouchesAndBackUntilItsButtonIsHeld() {
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        controllers += c
        c.setup(); idle()
        val a = c.get()
        val t = a.tiles[0]
        a.lockForKids(); idle()
        assertTrue(a.kidsLocked())
        val playing = t.player.playWhenReady
        // A tap in the middle (it would pause) and a double tap on the right (a jump): nothing happens.
        val at = IntArray(2).also { t.getLocationInWindow(it) }
        fun tapAt(x: Float, y: Float) {
            val now = SystemClock.uptimeMillis()
            a.window.decorView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0))
            a.window.decorView.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0))
        }
        val pos = t.player.currentPosition
        tapAt(at[0] + t.width / 2f, at[1] + t.height / 2f); tick(500)
        tapAt(at[0] + t.width * 0.9f, at[1] + t.height / 2f); tapAt(at[0] + t.width * 0.9f, at[1] + t.height / 2f); tick(500)
        assertEquals(playing, t.player.playWhenReady)
        assertEquals(pos, t.player.currentPosition)
        // Back: still here.
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue(!a.isFinishing)
        shot(a, "34-kids-lock")
        // Locked it stays when Android recreates the screen.
        c.recreate(); idle()
        val b = c.get()
        assertTrue(b.kidsLocked())
        val lock = findView(b.window.decorView, KidsLock::class.java)!!
        val button = lock.getChildAt(0)
        fun press(ms: Long) {
            val now = SystemClock.uptimeMillis()
            button.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 5f, 5f, 0))
            tick(ms)
            if (b.kidsLocked()) button.dispatchTouchEvent(MotionEvent.obtain(now, now + ms, MotionEvent.ACTION_UP, 5f, 5f, 0))
        }
        // A short press isn't enough; holding for a moment unlocks.
        press(600)
        assertTrue(b.kidsLocked())
        press(1_700)
        assertTrue(!b.kidsLocked())
        b.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue("Back works again", b.isFinishing)
    }

    @Test fun withBackgroundSoundTheVideoWithSoundPlaysOnWhenLeft() {
        Prefs.backgroundSound = true
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0), ref(1))))
        controllers += c
        c.setup(); idle()
        val a = c.get()
        assertEquals(PlaybackService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        assertTrue("the media controls reach the video with sound", a.sessionPlayer() === a.tiles[0].player)
        a.toggleSound(a.tiles[1]); idle()
        assertTrue("and follow the sound", a.sessionPlayer() === a.tiles[1].player)
        // Leaving: the one with sound plays on, sound only; the other pauses.
        c.pause().stop(); idle()
        assertTrue(a.tiles[1].player.playWhenReady)
        assertTrue(androidx.media3.common.C.TRACK_TYPE_VIDEO in a.tiles[1].player.trackSelectionParameters.disabledTrackTypes)
        assertTrue(!a.tiles[0].player.playWhenReady)
        // Back: the pictures again.
        c.start().resume(); idle()
        assertTrue(androidx.media3.common.C.TRACK_TYPE_VIDEO !in a.tiles[1].player.trackSelectionParameters.disabledTrackTypes)
    }

    @Test fun withoutBackgroundSoundOrInThePrivateAreaLeavingPausesEverything() {
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        controllers += c
        c.setup(); idle()
        assertTrue(c.get().sessionPlayer() == null)
        c.pause().stop(); idle()
        assertTrue(!c.get().tiles[0].player.playWhenReady)
        // On, but in the private area: no media controls (they'd show the video's name), and it pauses.
        Prefs.backgroundSound = true
        Privacy.unlock()
        val p = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(2))).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        controllers += p
        p.setup(); idle()
        assertTrue(p.get().sessionPlayer() == null)
        p.pause().stop(); idle()
        assertTrue(!p.get().tiles[0].player.playWhenReady)
    }

    @Test fun pausedTilesStayPausedWhenAndroidRecreatesThePlayer() {
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0), ref(1))))
        controllers += c
        c.setup(); idle()
        c.get().tiles[0].player.pause(); idle()
        c.recreate(); idle()
        val b = c.get()
        assertEquals(2, b.tiles.size)
        assertTrue("the paused one stays paused", !b.tiles[0].player.playWhenReady)
        assertTrue("the other plays on", b.tiles[1].player.playWhenReady)
    }

    @Test fun playingClipsInOrderMovesOnFromEachClip() {
        seedHistory()
        assertTrue("wall tiles repeat their clip by default", Prefs.wallRepeat)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = true)))
        idle()
        val t = a.tiles.single()
        assertEquals("moves on when a clip ends", androidx.media3.common.Player.REPEAT_MODE_OFF, t.player.repeatMode)
        assertEquals("with the next clip queued", 2, t.player.mediaItemCount)
        a.finish()
    }

    @Test fun anEditComesBackWhenAndroidRecreatesThePlayer() {
        val one = longRef("One.mp4")
        val e = Store.saveEdit(Edit(Store.newEditId(), "Keep", listOf(EditPart(one, 0, 5_000), EditPart(one, 9_000, 12_000))))
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id))
        controllers += c
        c.setup(); idle()
        c.get().tiles[0].seekEdit(Mark(1, 10_000)); idle()
        c.recreate(); idle()
        val t = c.get().tiles.single()
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        assertEquals(e.id, t.edit?.id)
        assertEquals(1, t.editIndex())
        assertEquals(1_000L, t.player.currentPosition)
    }

    /** Everything an export dialog says (its own layout, not a plain message). */
    private fun said(d: android.app.Dialog) = treeText(d.window!!.decorView)

    private fun askToExport(a: android.app.Activity, e: Edit) {
        val starter = a.javaClass.getDeclaredField("export").apply { isAccessible = true }.get(a) as app.videobrowser.player.edits.ExportStarter
        starter.ask(e)
        idle()
    }

    @Test fun savingAsksTheSizeAndQualityOrAGifAndSaysAboutHowBig() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val long = Store.saveEdit(Edit(Store.newEditId(), "Long one", listOf(EditPart(ref(0), 0, 60_000))))
        val short = Store.saveEdit(Edit(Store.newEditId(), "Moment", listOf(EditPart(ref(0), 2_000, 6_000), EditPart(ref(2), 0, 3_000))))
        val list = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app)))
        idle(30)
        askToExport(list, long)
        var d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun chip(name: String) = d.window!!.decorView.findNamed(name) as com.google.android.material.chip.Chip
        fun estimate() = (d.window!!.decorView.findNamed("export:estimate") as android.widget.TextView).text.toString()
        // ⚡ Same as source unless chosen otherwise: the videos' own size, nothing to pick.
        assertTrue(chip("export:q${ExportPlan.SOURCE}").isChecked)
        assertTrue("no size to pick", d.window!!.decorView.findNamed("export:size1080") == null)
        assertTrue(estimate(), estimate().startsWith("About ") && estimate().contains("as filmed"))
        assertTrue("a minute is too long for a GIF", !chip("export:gif").isEnabled)
        assertTrue(said(d), said(d).contains("A GIF is for short moments"))
        // Another quality: then the size can be picked, 1080p unless chosen before.
        chip("export:q${ExportPlan.STANDARD}").performClick(); idle()
        assertTrue("1080p unless chosen otherwise", chip("export:size1080").isChecked)
        val before = estimate()
        chip("export:size720").performClick(); idle()
        chip("export:q${ExportPlan.HIGH}").performClick(); idle()
        assertNotEquals(before, estimate())
        assertTrue(estimate(), estimate().startsWith("About ") && estimate().contains("MB"))
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(ExportPlan.Options(720, ExportPlan.HIGH, false), Exports.job(long.id)!!.options)
        assertEquals("remembered for next time", 720, Prefs.exportSize)
        // A short one can be a GIF: no picture size to choose, and it goes in Pictures.
        askToExport(list, short)
        d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue("Same as source again: the default every time", chip("export:q${ExportPlan.SOURCE}").isChecked)
        chip("export:q${ExportPlan.STANDARD}").performClick(); idle()
        assertTrue("the size chosen last time", chip("export:size720").isChecked)
        chip("export:gif").performClick(); idle()
        assertTrue("a GIF is always made anew", !chip("export:q${ExportPlan.SOURCE}").isEnabled)
        assertTrue(said(d), said(d).contains("Pictures/VB Player") && said(d).contains("A GIF from its 2 parts"))
        assertTrue(d.window!!.decorView.findNamed("export:size720") == null)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val job = Exports.job(short.id)!!
        assertTrue(job.options.gif)
        assertTrue(job.madeName, job.madeName.endsWith(".gif"))
        // ⬇ Jobs shows it as a GIF.
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        Exports.cancel(list, long.id); Exports.cancel(list, short.id)
        Exports.last = Exports.Done(short.id, "Moment", false, null, null, gif = true)
        Exports.changed(); idle()
        assertTrue(treeText(jobs.window.decorView), treeText(jobs.window.decorView).contains("GIF saved in Pictures/VB Player"))
    }

    @Test fun theSaveBoxSaysWhetherAnEditCanBeCopiedAsItIs() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val list = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app)))
        idle(30)
        fun waitFor(d: android.app.Dialog, text: String) {
            val end = System.currentTimeMillis() + 10_000
            while (!said(d).contains(text) && System.currentTimeMillis() < end) { Thread.sleep(20); idle() }
            assertTrue(said(d), said(d).contains(text))
        }
        // Something redrawn (a part at 2×): made anew at the videos' own size and quality.
        val fast = Store.saveEdit(Edit(Store.newEditId(), "Fast", listOf(EditPart(ref(0), 0, 4_000, speed = 2f), EditPart(ref(1), 0, 3_000))))
        askToExport(list, fast)
        var d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        waitFor(d, "can't be copied as it is (something in it is redrawn")
        assertTrue(said(d), said(d).contains("made anew at the videos' own size and quality"))
        d.dismiss()
        // Nothing redrawn, but these made-up videos can't be read: made anew too, and it says why.
        val plain = Store.saveEdit(Edit(Store.newEditId(), "Plain", listOf(EditPart(ref(0), 1_000, 4_000), EditPart(ref(1), 0, 3_000))))
        askToExport(list, plain)
        d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        waitFor(d, "can't be copied as it is (a video in it can't be read)")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals("saved as the source unless changed", ExportPlan.SOURCE, Exports.job(plain.id)!!.options.quality)
        Exports.cancel(list, plain.id)
    }

    @Test fun aPrivateGifIsKeptWithThePrivatePictures() {
        val made = java.io.File(app.cacheDir, "export-x-1.gif").apply {
            val out = java.io.ByteArrayOutputStream()
            GifEncoder(out, 4, 4).apply { add(IntArray(16) { 0xFF00FF00.toInt() }, 10); finish() }
            writeBytes(out.toByteArray())
        }
        val kept = PrivatePictures.keep(app, made, "Secret.gif")
        val again = PrivatePictures.keep(app, made, "Secret.gif")
        assertEquals(setOf("Secret.gif", "Secret (2).gif"), PrivatePictures.list(app).map { it.name }.toSet())
        assertTrue(kept.readBytes().contentEquals(made.readBytes()))
        assertTrue(again.exists())
    }

    @Test fun savingAnEditAsAVideoFileStartsTheExport() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000), EditPart(ref(2), 3_000, 9_000))))
        val list = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app)))
        idle(30)
        askToExport(list, e)
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val says = said(dialog)
        assertTrue(says, says.contains("Movies/VB Player") && says.contains("its 2 parts"))
        shot(list, "32-save-as-video")
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        val started = shadowOf(app).nextStartedService
        assertEquals(ExportService::class.java.name, started?.component?.className)
        assertEquals(ExportService.ACTION_START, started?.action)
        assertTrue(Exports.isWaiting(e.id))
        assertTrue("shown on the edit", treeText(list.window.decorView).contains("⬇ waiting"))
        // ⏹ Stop saving it takes it off the list.
        Exports.cancel(list, e.id); idle()
        assertTrue(Exports.job(e.id) == null)
    }

    @Test fun aHiddenFileOpenedByItsPathFromAnotherAppStaysPrivate() {
        // A file on the phone's storage, hidden in VB Player under its name and real size.
        val dir = File(android.os.Environment.getExternalStorageDirectory(), ".hidden").apply { mkdirs() }
        val f = File(dir, "Secret.mp4").apply { writeBytes(ByteArray(8192)) }
        Store.setPrivate(listOf(VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length())), true)
        // A file manager's "Open with": only the file's path.
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java,
            Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.fromFile(f), "video/mp4").setClass(app, PlayerActivity::class.java)))
        idle()
        assertTrue(a.isFinishing && a.tiles.isEmpty())
    }

    @Test fun aHiddenPcVideoOpenedByAFreshLinkStaysPrivate() {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            runCatching {
                while (true) {
                    server.accept().use { sock ->
                        sock.getInputStream().bufferedReader().readLine()
                        sock.getOutputStream().apply {
                            write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/7340032\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            // Hidden in VB Player when it was opened by yesterday's link (play links change; name and size don't).
            Store.setPrivate(listOf(VideoRef("http://127.0.0.1:${server.localPort}/play/old/Holiday%20Movie.mp4", "Holiday Movie.mp4", 7_340_032)), true)
            val link = Intent(Intent.ACTION_VIEW)
                .setDataAndType(android.net.Uri.parse("http://127.0.0.1:${server.localPort}/play/new/Holiday%20Movie.mp4"), "video/mp4")
                .setClass(app, PlayerActivity::class.java)
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, link))
            // Once the PC says its size, it's known to be the hidden video: it doesn't play here.
            val until = System.currentTimeMillis() + 10_000
            while (!a.isFinishing && System.currentTimeMillis() < until) idle(2)
            assertTrue(a.isFinishing)
            assertTrue(a.tiles.isEmpty())
        } finally {
            server.close()
        }
    }

    @Test fun aSubtitleFileStillBeingReadDoesNotUndoANewerChoice() {
        val v = longRef("Lecture.mp4")
        val f = File(app.cacheDir, "Lecture-${System.nanoTime()}.srt").apply { writeText("1\n00:00:00,000 --> 00:00:30,000\nWelcome\n") }
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        t.player.seekTo(1_000); idle()
        t.loadSubtitleFile(android.net.Uri.fromFile(f), f.name) {}
        // Turned off before the file has been read (the answer waits for the screen's thread).
        t.subtitlesOff()
        repeat(40) { Thread.sleep(20); idle(1) }
        tick(100)
        assertEquals("", t.subtitleText())
        assertEquals(null, t.subtitleFile())
        assertEquals(VideoRecord.SUBS_OFF, Store.subtitles(v.key).first)
    }

    @Test fun videosNamedByTheirPathCanBeShared() {
        val f = File(android.os.Environment.getExternalStorageDirectory(), "Movies/VB Player/Saved.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }
        val v = VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 5_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        a.javaClass.getDeclaredMethod("share", VideoRef::class.java).apply { isAccessible = true }.invoke(a, v)
        val chooser = shadowOf(a).nextStartedActivity
        val send = androidx.core.content.IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        val stream = androidx.core.content.IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, android.net.Uri::class.java)!!
        assertEquals("content", stream.scheme)
        assertEquals("${app.packageName}.files", stream.authority)
    }

    @Test fun aCrashIsOfferedAsAReportNextTimeWithoutNames() {
        val crash = CrashLog
        crash.clear(app)
        crash.note("player: video 2 added")
        crash.record(app, "main", IllegalStateException("can't open content://media/external/video/media/42 or /storage/emulated/0/Movies/Secret party.mp4"))
        val report = crash.pending(app)!!
        assertTrue(report, "player: video 2 added" in report && "IllegalStateException" in report)
        assertTrue(report, "Secret" !in report && "party" !in report && "media/42" !in report)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(d.isShowing)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val chooser = shadowOf(home).nextStartedActivity
        val send = androidx.core.content.IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(report, send.getStringExtra(Intent.EXTRA_TEXT))
        // Dealt with: not offered again.
        assertEquals(null, crash.pending(app))
        assertEquals(null, crash.offer(home))
    }

    /** An app installed on the test phone, signed with a certificate of [cert] (its bytes). */
    private fun installSigned(pkg: String, cert: ByteArray, providers: Array<android.content.pm.ProviderInfo>? = null) {
        val sig = android.content.pm.Signature(cert)
        val si = org.robolectric.util.ReflectionHelpers.callConstructor(android.content.pm.SigningInfo::class.java)
        org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowSigningInfo>(si).setSignatures(arrayOf(sig))
        val pi = android.content.pm.PackageInfo().apply {
            packageName = pkg
            signingInfo = si
            @Suppress("DEPRECATION")
            signatures = arrayOf(sig)
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = pkg }
            this.providers = providers
        }
        shadowOf(app.packageManager).installPackage(pi)
    }

    @Test fun aPrivateVideoOpensInATrustedAppThroughALinkOnlyItCanRead() {
        VaultLinks.resetForTest(app)
        Robolectric.setupContentProvider(VaultProvider::class.java, "${app.packageName}.vault")
        File(VideoFiles.privateDir(app).apply { mkdirs() }, "Secret.mp4").writeBytes("secret video bytes".toByteArray())
        // Clip Cutter is installed, but signed with a key VB Player doesn't know.
        installSigned("com.robert.clipcutter", byteArrayOf(1, 2, 3, 4))
        val cutter = TrustedApps.app("com.robert.clipcutter")!!
        assertEquals(TrustedApps.Status.NEW_KEY, TrustedApps.status(app, cutter))
        Privacy.setPin("2468")
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val grid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        // ⋯ → ✂ Open in Clip Cutter (the only trusted app installed).
        findView(priv.window.decorView, LibraryPanel::class.java)!!.onSelectionAction(LibraryPanel.MENU_OPEN_IN)
        idle()
        // A new key: asked first.
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(d.isShowing)
        assertEquals(null, shadowOf(priv).nextStartedActivity)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(TrustedApps.Status.TRUSTED, TrustedApps.status(app, cutter))
        val sent = shadowOf(priv).nextStartedActivity
        assertEquals("only that app", "com.robert.clipcutter", sent.`package`)
        assertEquals(Intent.ACTION_VIEW, sent.action)
        val link = sent.data!!
        assertEquals("${app.packageName}.vault", link.authority)
        assertTrue("read only", sent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 && sent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0)
        assertTrue(sent.getBooleanExtra(VaultShare.EXTRA_VAULT, false))
        assertTrue("no file name in the link", !link.toString().contains("Secret"))
        // The link reads the video, with its name and size.
        assertEquals("secret video bytes", app.contentResolver.openInputStream(link)!!.use { it.readBytes().decodeToString() })
        app.contentResolver.query(link, null, null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Secret.mp4", c.getString(c.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME)))
            assertEquals(18L, c.getLong(c.getColumnIndexOrThrow(android.provider.OpenableColumns.SIZE)))
        }
        // ⏹ Stop sharing: it stops working at once.
        assertEquals(1, VaultLinks.count(app))
        VaultLinks.revokeAll(app)
        val stopped = runCatching { app.contentResolver.openInputStream(link)!!.use { it.read() } }.exceptionOrNull()
        assertTrue("$stopped", stopped is java.io.FileNotFoundException)
        // Another app named Clip Cutter but signed by someone else: refused once a key is pinned, and asked about again.
        assertTrue(!TrustedApps.isTrusted(app, "com.example.other"))
    }

    @Test fun aTrustedAppCanSaveIntoThePrivateAreaAndOthersCant() {
        val auth = "com.robert.clipcutter.files"
        installSigned("com.robert.clipcutter", byteArrayOf(5, 6, 7), arrayOf(android.content.pm.ProviderInfo().apply {
            authority = auth; packageName = "com.robert.clipcutter"; name = "androidx.core.content.FileProvider"
        }))
        TrustedApps.accept(app, TrustedApps.app("com.robert.clipcutter")!!)
        ClipOut.file = File(app.cacheDir, "cut.mp4").apply { writeBytes(ByteArray(3000) { 7 }) }
        Robolectric.setupContentProvider(ClipOut::class.java, auth)
        val dir = VideoFiles.fromAppsDir(app)
        dir.deleteRecursively()
        fun save(uri: String): android.app.Activity {
            val c = Robolectric.buildActivity(VaultImportActivity::class.java, Intent(VaultShare.ACTION_SAVE).setDataAndType(android.net.Uri.parse(uri), "video/mp4"))
            controllers += c
            val a = c.setup().get()
            repeat(100) { if (!a.isFinishing) { Thread.sleep(20); idle() } }
            return a
        }
        val ok = save("content://$auth/out/1")
        assertEquals(android.app.Activity.RESULT_OK, shadowOf(ok).resultCode)
        val saved = File(dir, "Beach clip.mp4")
        assertTrue("saved in VB Player's own storage", saved.isFile && saved.length() == 3000L)
        assertTrue(VideoFiles.isPrivateFile(app, android.net.Uri.fromFile(saved).toString()))
        // It shows in the private area, under "Saved from other apps".
        Privacy.setPin("2468")
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val text = treeText(priv.window.decorView)
        assertTrue(text, text.contains("Beach clip.mp4") && text.contains("Saved from other apps"))
        // An app VB Player doesn't trust can't put videos there.
        Robolectric.setupContentProvider(ClipOut::class.java, "com.example.files")
        val no = save("content://com.example.files/out/1")
        assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(no).resultCode)
        assertEquals(1, dir.listFiles()!!.count { it.isFile })
    }

    @Test fun namesOfVideosHandedBackKeepTheirExtensionAndFramesAreSmall() {
        val long = VideoFiles.safeName("Holiday ".repeat(30) + "clip.mp4", "video/mp4")
        assertTrue(long, long.endsWith(".mp4") && long.length <= 124)
        assertEquals("Party.mov", VideoFiles.safeName("../../Party", "video/quicktime"))
        assertEquals("Video.mp4", VideoFiles.safeName(null, null))
        assertEquals("Beach clip.mp4", VideoFiles.safeName("Beach clip.mp4", "video/mp4"))
        // Android 8.0's full-size frames are shrunk for the strip, and the big one let go.
        val full = android.graphics.Bitmap.createBitmap(3840, 2160, android.graphics.Bitmap.Config.ARGB_8888)
        val small = TrimBar.small(full, 92, 52)
        assertTrue("${small.width}×${small.height}", small.width <= 92 && small.height <= 52 && full.isRecycled)
    }

    @Test fun aSaveIntoThePrivateAreaAnswersEvenIfItsScreenIsMadeAgain() {
        val auth = "com.robert.clipcutter.files"
        installSigned("com.robert.clipcutter", byteArrayOf(5, 6, 7), arrayOf(android.content.pm.ProviderInfo().apply {
            authority = auth; packageName = "com.robert.clipcutter"; name = "androidx.core.content.FileProvider"
        }))
        TrustedApps.accept(app, TrustedApps.app("com.robert.clipcutter")!!)
        ClipOut.file = File(app.cacheDir, "cut.mp4").apply { writeBytes(ByteArray(5000) { 3 }) }
        Robolectric.setupContentProvider(ClipOut::class.java, auth)
        val dir = VideoFiles.fromAppsDir(app).apply { deleteRecursively(); mkdirs() }
        // A halfway file from a copy Android stopped with VB Player.
        File(dir, ".in-123.part").writeBytes(ByteArray(10))
        val c = Robolectric.buildActivity(VaultImportActivity::class.java, Intent(VaultShare.ACTION_SAVE).setDataAndType(android.net.Uri.parse("content://$auth/out/2"), "video/mp4"))
        controllers += c
        ClipOut.gate = java.util.concurrent.CountDownLatch(1)
        c.setup()
        // Made again (Android brought it back) while the copy is still going.
        c.recreate()
        ClipOut.gate!!.countDown()
        ClipOut.gate = null
        val a = c.get()
        repeat(100) { if (!a.isFinishing) { Thread.sleep(20); idle() } }
        assertTrue("answers", a.isFinishing)
        assertEquals(android.app.Activity.RESULT_OK, shadowOf(a).resultCode)
        val files = dir.listFiles()!!.map { it.name }
        assertEquals("one copy, no halfway file: $files", listOf("Beach clip.mp4"), files)
    }

    @Test fun theBackgroundSoundServiceFollowsTheNewestPlayerScreen() {
        val p1 = androidx.media3.exoplayer.ExoPlayer.Builder(app).build()
        val p2 = androidx.media3.exoplayer.ExoPlayer.Builder(app).build()
        val s1 = androidx.media3.session.MediaSession.Builder(app, p1).setId("one").build()
        val s2 = androidx.media3.session.MediaSession.Builder(app, p2).setId("two").build()
        try {
            BackgroundSound.session = s1
            val sc = Robolectric.buildService(PlaybackService::class.java).create().startCommand(0, 1)
            assertEquals(listOf(s1), sc.get().sessions)
            // A second player screen makes its own session and starts the service again.
            BackgroundSound.session = s2
            sc.startCommand(0, 2)
            assertEquals(listOf(s2), sc.get().sessions)
            sc.destroy()
        } finally {
            BackgroundSound.session = null
            s1.release(); s2.release(); p1.release(); p2.release()
        }
    }

    @Test fun twelveVideosPlayAtOnceInAGrid() {
        val refs = (0 until 8).map { ref(it) } + (0 until 4).map { longRef("Extra $it.mp4") }
        val before = BufferBudget.players()
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, refs))
        controllers += c
        val a = c.setup().get()
        idle(20)
        assertEquals(12, a.tiles.size)
        assertEquals("each player shares the read-ahead budget", before + 12, BufferBudget.players())
        val boxes = a.tiles.map { val at = IntArray(2); it.getLocationInWindow(at); android.graphics.Rect(at[0], at[1], at[0] + it.width, at[1] + it.height) }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) assertTrue("${boxes[i]} ${boxes[j]}", !android.graphics.Rect.intersects(boxes[i], boxes[j]))
        shot(a, "63-twelve-videos")
        // ＋ with twelve: the picker replaces the last; no thirteenth.
        a.onAdd(a.tiles[0]); idle()
        c.pause().stop().destroy()
        controllers -= c
        assertEquals("released with the screen", before, BufferBudget.players())
    }

    @Test fun twelveVideosCanBePickedInTheLibrary() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        for (i in 1 until 8) { grid.layoutManager!!.scrollToPosition(i); idle(); grid.findViewHolderForAdapterPosition(i)!!.itemView.performClick(); idle() }
        val text = treeText(home.window.decorView)
        assertTrue(text, text.contains("8 picked") && text.contains("Tap more"))
        named(home, "lib:playpicked")!!.performClick(); idle()
        val started = shadowOf(home).nextStartedActivity
        val refs = androidx.core.content.IntentCompat.getParcelableArrayListExtra(started, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!
        assertEquals(8, refs.size)
    }

    /** [n] videos on the phone, small ones. */
    private fun many(n: Int): List<VideoRef> = (0 until n).map { i ->
        VideoRef("content://media/external/video/media/${i + 1}", "clip %02d.mp4".format(i + 1), 1_000L * (i + 1), 60_000, 1920, 1080,
            folder = "Camera", modified = 1_790_000_000_000 - i * 60_000L, mediaId = (i + 1).toLong())
    }.also { FakeMedia.refs = it }

    private fun gridOf(a: Activity) = findView(a.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
    /** The bar for picked videos is there. */
    private fun barShows(a: Activity) = named(a, "lib:pickclear").let { v -> v != null && generateSequence(v as View?) { it.parent as? View }.all { it.visibility == View.VISIBLE } }
    private fun pickAll(a: Activity) { gridOf(a).getChildAt(0).performLongClick(); idle(5); named(a, "lib:pickall")!!.performClick(); idle(5) }
    /** The latest dialog's list, and a tap on one of its rows. */
    private fun choices() = (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).listView.let { l -> (0 until l.adapter.count).map { l.adapter.getItem(it).toString() } }
    private fun choose(i: Int) { (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).listView.let { it.performItemClick(it, i, i.toLong()) }; idle(5) }
    private fun press(which: Int) { (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(which).performClick(); idle(5) }

    @Test fun anyNumberCanBePickedAndPickedVideosStayPickedUntilTheyPlayed() {
        grant()
        many(15)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        val home = open(c)
        idle(40)
        pickAll(home)
        assertTrue(treeText(home.window.decorView), treeText(home.window.decorView).contains("15 picked"))
        shot(home, "95-picked-all")
        // More than fit side by side: the first twelve, or all of them in a row.
        named(home, "lib:playpicked")!!.performClick(); idle(5)
        val ask = choices()
        assertEquals(2, ask.size)
        assertTrue("$ask", ask[0].contains("12") && ask[1].contains("15"))
        choose(1)
        val started = shadowOf(home).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, started.component!!.className)
        // Back from a play that failed: still picked. From one that worked: done with.
        c.pause().stop()
        PlayOutcome.failed()
        c.start().resume(); idle()
        home.window.decorView.dispatchWindowVisibilityChanged(View.VISIBLE); idle(5)
        assertTrue("still picked", treeText(home.window.decorView).contains("15 picked"))
        named(home, "lib:playpicked")!!.performClick(); idle(5)
        choose(0)
        assertEquals(12, androidx.core.content.IntentCompat.getParcelableArrayListExtra(shadowOf(home).nextStartedActivity, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!.size)
        PlayOutcome.started()
        home.window.decorView.dispatchWindowVisibilityChanged(View.VISIBLE); idle(5)
        assertFalse("played, so unpicked", barShows(home))
    }

    @Test fun aBatchGoesIntoTheVaultWithItsClipsAndTheOnesThatFailStayPickedAndPublic() {
        grant()
        Privacy.setPin("2468")
        val all = many(15)
        val bytes = ByteArray(20_000) { (it * 31 % 251).toByte() }
        // Two of them can't be read.
        for (r in all) if (r.mediaId != 3L && r.mediaId != 9L) FakeMedia.dataOf[r.mediaId] = bytes
        val clips = all.associate { it.key to Store.addClip(it, 1_000, 4_000, 1, 0, null).id }
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        pickAll(home)
        named(home, "lib:hide")!!.performClick(); idle(5)
        press(android.content.DialogInterface.BUTTON_POSITIVE)
        waitForVault()
        val bad = all.filter { it.mediaId == 3L || it.mediaId == 9L }
        assertEquals((all - bad.toSet()).map { it.key }.toSet(), Vault.entries(app).map { it.ref.key }.toSet())
        for (r in all) {
            assertEquals(r.name, r !in bad, Store.isPrivate(r.key))
            assertEquals("${r.name}: its clip came along", listOf(clips[r.key]), Store.clips(r.key).map { it.id })
        }
        val said = dialogText(ShadowDialog.getLatestDialog())
        assertTrue(said, said.contains("Moved 13 of 15") && said.contains("2 videos couldn't be moved") && said.contains("still picked"))
        val text = treeText(home.window.decorView)
        assertTrue(text, text.contains("2 picked") && bad.all { text.contains(it.name.substringBeforeLast('.')) })
        // They can be read now: the same picks, tried again.
        bad.forEach { FakeMedia.dataOf[it.mediaId] = bytes }
        FakeMedia.refs = bad
        named(home, "lib:hide")!!.performClick(); idle(5)
        press(android.content.DialogInterface.BUTTON_POSITIVE)
        waitForVault()
        assertTrue(all.all { Store.isPrivate(it.key) })
        assertEquals(15, Vault.entries(app).size)
        assertFalse("nothing left to pick", barShows(home))
    }

    @Test fun clipInfoIsSavedToAFileAndBroughtBackInTheVault() {
        grant()
        Privacy.setPin("2468")
        FakeMedia.data = ByteArray(50_000) { (it % 113).toByte() }
        Store.setPrivate(listOf(ref(0), ref(1)), true)
        Store.addClip(ref(0), 1_000, 4_000, 1, 0, null)
        Store.addClip(ref(1), 2_000, 5_000, 1, 0, null)
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(40)
        val file = File(app.cacheDir, "info.json")
        shadowOf(app.contentResolver).registerOutputStreamSupplier(Uri.fromFile(file)) { file.outputStream() }
        shadowOf(app.contentResolver).registerInputStreamSupplier(Uri.fromFile(file)) { file.inputStream() }
        priv.clipInfo.write(Uri.fromFile(file), listOf(ref(0), ref(1)))
        val text = file.readText()
        assertTrue(text, text.contains(ref(0).name) && text.contains(ref(1).name))
        Store.clips(ref(0).key).forEach { Store.deleteClip(ref(0).key, it.id) }
        priv.clipInfo.add(text); idle(5)
        assertEquals("its clip is back", listOf(1_000L), Store.clips(ref(0).key).map { it.start })
        assertEquals("not twice", 1, Store.clips(ref(1).key).size)
        assertTrue("still private", Store.isPrivate(ref(0).key) && Store.isPrivate(ref(1).key))
        val said = dialogText(ShadowDialog.getLatestDialog())
        assertTrue(said, said.contains("Added to 2 of the videos here"))
        // 🎭 Under the decoy PIN nothing is written and nothing is added.
        Privacy.unlock(decoy = true)
        file.delete()
        priv.clipInfo.save(listOf(ref(0))); idle(5)
        assertFalse(file.exists())
        Store.clips(ref(0).key).forEach { Store.deleteClip(ref(0).key, it.id) }
        priv.clipInfo.add(text); idle(5)
        assertTrue("the real clips aren't touched", Store.clips(ref(0).key).isEmpty())
    }

    @Test fun vaultFoldersAreMadeFilledRenamedAndDeletedAndShowFirst() {
        Privacy.setPin("2468")
        Store.setPrivate(listOf(ref(0), ref(1), ref(2)), true)
        grant()
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(40)
        fun type(text: String) {
            val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            findView(d.window!!.decorView, android.widget.EditText::class.java)!!.setText(text)
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle(5)
        }
        named(priv, "chip:newfolder")!!.performClick(); idle(5)
        type("Trips")
        assertEquals(listOf("Trips"), Store.vaultFolders())
        var text = treeText(priv.window.decorView)
        assertTrue(text, text.contains("📂 Trips · 0 videos") && text.contains("This folder is empty"))
        // Two videos into it.
        named(priv, "chip:all")!!.performClick(); idle(5)
        gridOf(priv).getChildAt(0).performLongClick(); idle(5)
        gridOf(priv).getChildAt(1).performClick(); idle(5)
        named(priv, "lib:tofolder")!!.performClick(); idle(5)
        assertEquals(listOf("＋ New folder…", "🗃 No folder", "📂 Trips"), choices())
        choose(2)
        assertEquals(2, listOf(ref(0), ref(1), ref(2)).count { Store.get(it.key)?.vaultFolder == "Trips" })
        text = treeText(priv.window.decorView)
        assertTrue(text, text.contains("📂 Trips (2)") && text.contains("🗃 In no folder (1)") && text.contains("📂 Folders"))
        shot(priv, "96-vault-folders")
        assertTrue("under the shelf", gridOf(priv).top > 0)
        // In sections by folder: its own folders, what's in none last.
        Prefs.libraryGroup = "folder"
        val library = findView(priv.window.decorView, LibraryPanel::class.java)!!
        library.refresh(); idle(5)
        assertEquals(listOf("Trips", "In no folder"), library.rowsForTest().filterIsInstance<LibraryMath.Header>().map { it.title })
        Prefs.libraryGroup = "none"
        named(priv, "chip:vaultfolder:Trips")!!.performClick(); idle(5)
        assertTrue(treeText(priv.window.decorView).contains("📂 Trips · 2 videos"))
        shot(priv, "97-vault-folder-open")
        assertEquals("no gap where the shelf was", 0, gridOf(priv).top)
        library.onFolderAction(LibraryPanel.MENU_FOLDER_RENAME, "Trips"); idle(5)
        type("Holidays")
        assertEquals(listOf("Holidays"), Store.vaultFolders())
        assertTrue(treeText(priv.window.decorView).contains("📂 Holidays · 2 videos"))
        library.onFolderAction(LibraryPanel.MENU_FOLDER_DELETE, "Holidays"); idle(5)
        press(android.content.DialogInterface.BUTTON_POSITIVE)
        assertTrue(Store.vaultFolders().isEmpty())
        assertTrue("its videos stay, private", listOf(ref(0), ref(1), ref(2)).all { Store.isPrivate(it.key) })
        assertTrue(treeText(priv.window.decorView).contains("All private (3)"))
    }

    @Test fun videosStartMutedUntilTheirSoundIsTurnedOn() {
        app.getSharedPreferences("prefs", 0).edit().remove("startMuted").commit()
        assertTrue("the default", Prefs.startMuted)
        val a = player(0)
        assertEquals(0f, a.tiles[0].player.volume, 0f)
        a.toggleSound(a.tiles[0])
        assertEquals("🔊 turns it on", 1f, a.tiles[0].player.volume, 0f)
        a.finish()
        // Two, muted: closing one, or keeping only one, doesn't start sound nobody asked for.
        val two = player(0, 1)
        two.onSolo(two.tiles[1])
        assertEquals(1, two.tiles.size)
        assertEquals(0f, two.tiles[0].player.volume, 0f)
        two.finish()
    }

    @Test fun clipsAndVideosCanBeTakenOffTheWallAndPutBack() {
        val a = wallOf(4)
        val t = a.tiles[0]
        val c = t.wallClip!!
        assertEquals("Take this clip off the wall", a.moreMenu(t).find(PlayerActivity.MORE_WALL_OFF)?.label)
        a.onMoreItem(t, PlayerActivity.MORE_WALL_OFF, t); idle(5)
        assertTrue("saved as off", Store.clips(c.video.key).first { it.id == c.clip.id }.offWall)
        assertEquals("the tile goes on with another", 4, a.tiles.size)
        assertTrue(a.tiles.none { it.wallClip?.clip?.id == c.clip.id })
        assertTrue("still loops with its video", Store.loopableClips(c.video.key).any { it.id == c.clip.id })
        repeat(20) { a.stepAll(1) }; idle(5)
        assertTrue("never comes back round", a.tiles.none { it.wallClip?.clip?.id == c.clip.id })
        // The whole of a video with several clips.
        a.pickWallClip(t)!!.dismiss()
        t.playWallClip(ClipRef(ref(0), Store.wallClips(ref(0).key).first())); idle(5)
        a.onMoreItem(t, PlayerActivity.MORE_WALL_VIDEO_OFF, t); idle(5)
        assertTrue(Store.wallClips(ref(0).key).isEmpty())
        repeat(20) { a.stepAll(1) }; idle(5)
        assertTrue(a.tiles.none { it.wallClip?.video?.key == ref(0).key })
        // ↩ Back, from the wall's ⋯.
        a.onMoreItem(t, PlayerActivity.MORE_WALL_BACK, t); idle(5)
        val list = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val row = list.window!!.decorView.findNamed("wallpick:0")!!
        val before = Store.wallClips(ref(0).key).size + Store.wallClips(c.video.key).size
        row.performClick(); idle(5)
        assertTrue("one back", Store.wallClips(ref(0).key).size + Store.wallClips(c.video.key).size > before)
        assertEquals("the list stays open while there are more", a.moreMenu(t).find(PlayerActivity.MORE_WALL_BACK) != null, list.isShowing)
        list.dismiss()
        a.finish()
        // The Wall tab counts what the wall has, and brings the rest back.
        val left = Store.allClips().count { it.clip.offWall }
        val tab = open(Robolectric.buildActivity(WallActivity::class.java))
        idle(5)
        if (left > 0) assertTrue(treeText(tab.window.decorView).contains("Taken off the wall ($left)"))
    }

    @Test fun withFewerClipsThanTilesATakenOffClipsTileCloses() {
        for (i in 0 until 3) Store.addClip(ref(i), 1_000, 5_000, 1, 0, null)
        Prefs.wallTiles = 3
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertEquals(3, a.tiles.size)
        val t = a.tiles[1]
        val gone = t.wallClip!!
        a.onMoreItem(t, PlayerActivity.MORE_WALL_OFF, t); idle(5)
        assertEquals("two clips, two tiles", 2, a.tiles.size)
        assertEquals(2, a.tiles.mapNotNull { it.wallClip?.clip?.id }.toSet().size)
        a.putOnWall(listOf(gone)); idle(5)
        assertFalse(Store.clips(gone.video.key).single().offWall)
        a.finish()
    }

    @Test fun theClipWallStartsWithTheNumberOfTilesChosen() {
        for (i in 0 until 8) Store.addClip(ref(i), 1_000, 4_000, 1, 0, null)
        Prefs.wallTiles = 6
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertEquals(6, a.tiles.size)
        a.finish()
    }

    @Test fun smallWallTilesGetBigButtonsInsteadOfASeekBar() {
        for (i in 0 until 8) Store.addClip(ref(i), 1_000, 4_000, 1, 0, null)
        Prefs.wallTiles = 4
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle(); tick(500); idle()
        assertEquals(4, a.tiles.size)
        for (t in a.tiles) {
            // ▶ ⏭ 🔊 ✕ ⋯ spread across the tile; no seek bar too small to use.
            assertTrue("big play", t.findNamed("tile:wallplay") != null && t.findNamed("tile:wallnext") != null)
            assertTrue("close", t.findNamed("tile:close") != null)
        }
        val t = a.tiles[0]
        t.findNamed("tile:wallplay")!!.performClick(); idle()
        assertFalse("paused by the big button", t.player.playWhenReady)
        assertEquals("Play", t.findNamed("tile:wallplay")!!.contentDescription)
        shot(a, "71-wall-big-buttons")
        a.finish()
    }

    @Test fun loopedClipsCanBeSavedAsANewVideoFile() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val v = ref(0)
        Store.addClip(v, 1_000, 4_000, 2, 3, Zoom(2f, 0.3f, 0.3f))
        Store.addClip(v, 10_000, 15_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        a.loopClipsOf(t); idle()
        val editsBefore = Store.edits(false).size
        // ⋯ → ⬇ Save these clips as a video file.
        a.onMoreItem(t, 42, t); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val says = said(d)
        assertTrue(says, says.contains("its 2 parts") && says.contains("Beach Day 2026 (clips)"))
        assertEquals("nothing kept until Save", editsBefore, Store.edits(false).size)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val e = Store.edits(false).first { it.name == "Beach Day 2026 (clips)" }
        assertEquals("each clip once, with its zoom", listOf(1_000L to 4_000L, 10_000L to 15_000L), e.parts.map { it.start to it.end })
        assertEquals(2f, e.parts[0].zoom!!.s, 0.01f)
        assertTrue("being saved", Exports.job(e.id) != null)
        Exports.cancel(app, e.id)
        a.finish()
    }

    @Test fun theClipsTabSavesTheClipsShownAsOneVideo() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Store.addClip(ref(1), 5_000, 9_000, 1, 5, null)
        Store.addClip(ref(0), 1_000, 3_000, 1, 2, null)
        Store.addClip(ref(0), 20_000, 22_000, 1, 0, null)
        Prefs.clipStars = true
        Prefs.clipMinStars = 2
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(20)
        named(clips, "clips:save")!!.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val e = Store.edits(false).first { it.name.startsWith("★★ clips") }
        // The 2★-and-up clips, in play-in-order order (by video name, then time).
        assertEquals(listOf(names[0] to 1_000L, names[1] to 5_000L), e.parts.map { it.video.name to it.start })
        Exports.cancel(app, e.id)
        Prefs.clipMinStars = 0
    }

    @Test fun anEditsExportIsSetUpWithPictureAndSound() {
        // Media3 1.9 wants the kinds of track said up front; a sequence without them threw on export.
        val e = Edit(Store.newEditId(), "Mix", listOf(EditPart(ref(0), 0, 5_000), EditPart(ref(1), 2_000, 6_000, speed = 2f)))
        val c = Exporter(app).composition(e, 1280 to 720)
        assertEquals(1, c.sequences.size)
        assertEquals(2, c.sequences[0].editedMediaItems.size)
    }

    @Test fun anABLoopGoesRoundAtBEvenWhenVideosPlayAgainAtTheEnd() {
        Prefs.atEnd = "repeat"
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Walk.mp4", 120_000)))))
        idle()
        val t = a.tiles[0]
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, t.player.repeatMode)
        // A loop ending at the very end: the whole video doesn't repeat by itself meanwhile.
        t.startLoop(1_000, t.duration(), -1, "A–B")
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, t.player.repeatMode)
        t.stopLoop()
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, t.player.repeatMode)
        a.finish()
    }

    @Test fun closingAnOlderPlayerLeavesTheNewerOnesBackgroundSound() {
        Prefs.backgroundSound = true
        val c1 = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        controllers += c1
        c1.setup(); idle()
        val c2 = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(1))))
        controllers += c2
        c2.setup(); idle()
        assertTrue("the newer screen's session", BackgroundSound.session != null && BackgroundSound.session!!.player === c2.get().sessionPlayer())
        while (shadowOf(app).nextStoppedService != null) Unit
        // Android closes the older screen: the service keeps playing the newer one's sound.
        c1.pause().stop().destroy()
        controllers -= c1
        assertEquals(null, shadowOf(app).nextStoppedService)
        assertTrue(BackgroundSound.session != null)
        c2.pause().stop().destroy()
        controllers -= c2
        assertEquals(PlaybackService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
        Prefs.backgroundSound = false
    }

    @Test fun backToAnOlderPlayerItsBackgroundSoundComesBack() {
        Prefs.backgroundSound = true
        val c1 = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        controllers += c1
        c1.setup(); idle()
        // A second player screen on top takes the sound; then it's closed.
        c1.pause().stop()
        val c2 = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(1))))
        controllers += c2
        c2.setup(); idle()
        c2.pause().stop().destroy()
        controllers -= c2
        assertEquals(null, BackgroundSound.session)
        while (shadowOf(app).nextStartedService != null) Unit
        // Back to the first: its session is the one the service plays again.
        c1.start().resume(); idle()
        assertTrue(BackgroundSound.session != null && BackgroundSound.session!!.player === c1.get().sessionPlayer())
        assertEquals(PlaybackService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        Prefs.backgroundSound = false
    }

    @Test @Config(sdk = [35])
    fun savingAVideoFileRunsAsMediaProcessingOnAndroid15AndLater() {
        // AndroidX's helper turned this type into "none" on Android 15+, which Android refuses (a crash).
        val e = Store.saveEdit(Edit(Store.newEditId(), "Trip", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e)
        val sc = Robolectric.buildService(ExportService::class.java, Intent(app, ExportService::class.java).setAction(ExportService.ACTION_START)).create().startCommand(0, 1)
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, sc.get().foregroundServiceType)
        Exports.cancel(app, e.id)
        sc.destroy()
    }

    @Test fun aVeryShortOrUnmeasuredVideoIsTurnedForGoodWithoutTheTimelineCheck() {
        // 🔄 A whole file is copied: no 200 ms timeline minimum, and its length needn't be known.
        val v = VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "missing-Blink.mp4")).toString(), "Blink.mp4", 7, durationMs = 0)
        val job = Exports.startFile(app, Exports.Made.TURN, "Blink (turned)", v, EditPart(v, 0, v.durationMs.coerceAtLeast(1)), turn = 90)
        val sc = Robolectric.buildService(ExportService::class.java, Intent(app, ExportService::class.java).setAction(ExportService.ACTION_START)).create().startCommand(0, 1)
        idle(10)
        val done = Exports.last?.takeIf { it.editId == job.editId }
        assertTrue("started as a whole-file turn, not refused: ${done?.error}", done?.error?.contains("could not be prepared") != true)
        assertTrue("it got as far as copying the file", Exports.current === job || done != null)
        Exports.cancel(app, job.editId)
        sc.destroy()
    }

    @Test fun anEditStartsWithTrimmingItsStartAndEndThenSavesAsAVideo() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val v = longRef("Holiday.mp4", 120_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        // ⋯ → 🎬 Cut out boring parts: the edit tools, trimming first.
        a.onMoreItem(t, 29, t); idle(10)
        val panel = findView(a.window.decorView, EditPanel::class.java)!!
        val bar = panel.trimBar()
        assertEquals(View.VISIBLE, bar.visibility)
        assertTrue(treeText(panel), treeText(panel).contains("1 · Trim the start and end") && treeText(panel).contains("2 · Cut out parts inside"))
        val left = bar.dp(14).toFloat(); val right = bar.width - left
        fun xAt(f: Float) = left + (right - left) * f
        fun drag(from: Float, to: Float) {
            for ((act, x) in listOf(MotionEvent.ACTION_DOWN to from, MotionEvent.ACTION_MOVE to (from + to) / 2, MotionEvent.ACTION_MOVE to to, MotionEvent.ACTION_UP to to)) {
                val ev = MotionEvent.obtain(0, 0, act, xAt(x), bar.dp(20).toFloat(), 0); bar.dispatchTouchEvent(ev); ev.recycle()
            }
            idle()
        }
        shot(a, "64-edit-trim")
        // The start handle to 0:12, the end handle to 1:48.
        drag(0f, 0.10f)
        drag(1f, 0.90f)
        val e = t.edit!!
        assertEquals(12_000.0, e.parts.single().start.toDouble(), 1_500.0)
        assertEquals(108_000.0, e.parts.single().end.toDouble(), 1_500.0)
        assertTrue("saved as an edit", !t.editDraft && Store.edit(e.id) != null)
        // ⬇ Save as a video, right there.
        named(a, "edit:save")!!.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(said(d).contains("its part"))
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(Exports.job(e.id) != null)
        Exports.cancel(app, e.id)
        a.finish()
    }

    @Test fun oneSavedClipCanBeSavedAsAVideoFileOfItsOwn() {
        val v = ref(0)
        Store.addClip(v, 3_000, 9_000, 1, 0, null)
        val a = player(0)
        a.saveClipAsVideo(v, Store.clips(v.key).single()); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val says = said(d)
        assertTrue(says, says.contains("its part") && says.contains("0:06"))
        a.finish()
    }

    @Test fun withSeveralVideosTheMoreMenuStartsWithAddingThem() {
        val one = player(0)
        assertEquals("✂ Clips and edits", one.moreMenu(one.tiles[0]).filled().first().title)
        one.finish()
        val two = player(0, 1)
        val first = two.moreMenu(two.tiles[0]).filled().first()
        assertEquals("▦ Videos on screen", first.title)
        assertEquals(6, first.items.first().id)
        two.finish()
    }

    @Test fun onAClipWallPlusAddsSeveralPickedVideos() {
        grant()
        for (i in 0 until 4) Store.addClip(ref(i), 1_000, 4_000, 1, 0, null)
        Store.addClip(ref(5), 2_000, 6_000, 1, 0, null)
        Prefs.wallTiles = 4
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle(); idle(10)
        assertEquals(4, a.tiles.size)
        // ＋ shows on the first tile, even with the small tiles' controls.
        val plus = named(a, "tile:add")
        assertTrue("＋ in sight", plus != null && plus.isShown)
        assertEquals("⋯ starts with adding", 6, a.moreMenu(a.tiles[0]).filled().first().items.first().id)
        // ＋ opens the list; long-press one, tap another, then ＋ Add 2.
        plus!!.performClick(); idle(20)
        val picker = findAll(a.window.decorView).filterIsInstance<LibraryPanel>().first { it.isShown }
        val grid = findView(picker, androidx.recyclerview.widget.RecyclerView::class.java)!!
        idle(20)
        fun item(i: Int): View { grid.scrollToPosition(i); idle(); return grid.findViewHolderForAdapterPosition(i)!!.itemView }
        item(5).performLongClick(); idle()
        item(6).performClick(); idle()
        assertTrue(treeText(picker), treeText(picker).contains("＋ Add 2") && treeText(picker).contains("Tap up to 6 more"))
        shot(a, "65-wall-add-several")
        named(a, "lib:addpicked")!!.performClick(); idle()
        assertEquals(6, a.tiles.size)
        // One with clips loops them; one without plays whole.
        val added = a.tiles.takeLast(2)
        assertEquals(setOf(names[5], names[6]), added.map { it.ref?.name }.toSet())
        assertEquals(VideoTile.Mode.CLIPS, added.first { it.ref?.name == names[5] }.mode)
        assertEquals(VideoTile.Mode.NORMAL, added.first { it.ref?.name == names[6] }.mode)
        // ⋯ → another clip tile, as before.
        a.onMoreItem(a.tiles[0], 43, a.tiles[0]); idle()
        assertEquals(7, a.tiles.size)
        a.finish()
    }

    @Test fun aTapInTheListStillAddsOneAtOnce() {
        grant()
        val a = player(0)
        a.onAdd(a.tiles[0]); idle(20)
        val picker = findAll(a.window.decorView).filterIsInstance<LibraryPanel>().first { it.isShown }
        val grid = findView(picker, androidx.recyclerview.widget.RecyclerView::class.java)!!
        idle(20)
        grid.findViewHolderForAdapterPosition(3)!!.itemView.performClick(); idle()
        assertEquals(2, a.tiles.size)
        assertEquals(names[3], a.tiles[1].ref?.name)
        a.finish()
    }

    @Test fun savedClipsEachHaveATimelineToFineTune() {
        val v = longRef("Match.mp4", 600_000)
        // Twelve clips, 40 s apart, 6 s long.
        for (i in 0 until 12) Store.addClip(v, 20_000L + i * 40_000L, 26_000L + i * 40_000L, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        a.onClips(t); idle()
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        assertTrue(treeText(panel), treeText(panel).contains("▤ Saved (12)"))
        named(a, "clips:tab:saved")!!.performClick(); idle(10)
        val bars = panel.clipBars()
        assertEquals(12, bars.size)
        // Each timeline shows its own clip, close up, with a little either side.
        for ((i, bar) in bars.withIndex()) {
            val w = bar.window()
            assertTrue("$i: $w", w.first < 20_000L + i * 40_000L && w.last > 26_000L + i * 40_000L && w.last - w.first < 8_000)
            assertEquals(20_000L + i * 40_000L, bar.a)
        }
        shot(a, "66-saved-clips")
        // Fine-tune the third clip's end: drag its B handle a second later.
        val bar = bars[2]
        val w = bar.window()
        val left = bar.dp(14).toFloat(); val right = bar.width - left
        fun x(ms: Long) = TrimMath.xAt(ms, left, right, w.first, w.last)
        for ((act, ms) in listOf(MotionEvent.ACTION_DOWN to 106_000L, MotionEvent.ACTION_MOVE to 106_500L, MotionEvent.ACTION_UP to 107_000L)) {
            val e = MotionEvent.obtain(0, 0, act, x(ms), bar.dp(14).toFloat(), 0); bar.dispatchTouchEvent(e); e.recycle()
        }
        idle()
        val third = Store.clips(v.key).sortedBy { it.start }[2]
        assertEquals(100_000L, third.start)
        assertEquals(107_000.0, third.end.toDouble(), 300.0)
        assertEquals("the video shows the new end", third.end.toDouble(), t.position().toDouble(), 300.0)
        // Its strip follows the clip as it is now: the clip fills it, a tenth either side.
        val after = bar.window()
        assertTrue("$after", after.first < third.start && after.last > third.end && after.last - after.first < (third.end - third.start) * 13 / 10)
        // Outside the clip is shaded lightly on these strips, so the pictures there still show.
        assertTrue(bar.shade < 0xA6)
        // Back to marking a new clip.
        named(a, "clips:tab:mark")!!.performClick(); idle()
        assertTrue(named(a, "clip:save")!!.isShown)
        a.finish()
    }

    @Test fun screenshotsCanBeAllowedInThePrivateArea() {
        Privacy.setPin("2468")
        Privacy.unlock()
        val blocked = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        assertTrue("blocked unless allowed", blocked.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        blocked.finish()
        Prefs.privateScreenshots = true
        Privacy.unlock()
        val allowed = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        assertTrue(allowed.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0)
        val player = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        assertTrue(player.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0)
        Prefs.privateScreenshots = false
    }

    @Test fun aVideosClipsCanBePickedToPlayFromTheLibrary() {
        grant()
        val v = ref(0)
        // A missing source triggers the player's skip-on-error behavior during this selection test.
        FakeMedia.dataOf[v.mediaId] = app.resources.openRawResource(R.raw.practice).use { it.readBytes() }
        Store.addClip(v, 10_000, 15_000, 1, 0, null)
        Store.addClip(v, 30_000, 36_000, 1, 3, null)
        Store.addClip(v, 38_000, 44_000, 1, 0, null)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        // The ✂ 3 badge on the video lists its clips.
        findAll(grid.getChildAt(0)).filterIsInstance<android.widget.TextView>().first { it.text.toString() == "✂ 3" }.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val list = d.window!!.decorView
        assertTrue(treeText(list), treeText(list).contains("All 3 clips") && treeText(list).contains("0:30.0–0:36.0") && treeText(list).contains("The whole video"))
        list.findNamed("chooser:clip1")!!.performClick(); idle()
        val started = shadowOf(home).nextStartedActivity
        assertTrue(started.getBooleanExtra(PlayerActivity.EXTRA_LOOP_CLIPS, false))
        val second = Store.clips(v.key).sortedBy { it.start }[1]
        assertEquals(second.id, started.getStringExtra(PlayerActivity.EXTRA_START_CLIP))
        // The player starts the clips playlist at that clip, and goes round them all.
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, started))
        idle()
        val t = a.tiles.single()
        assertEquals(VideoTile.Mode.CLIPS, t.mode)
        assertEquals(1, t.player.currentMediaItemIndex)
        assertEquals(3, t.player.mediaItemCount)
        // In the player, ⋯ → ▤ Pick a clip to play, any time.
        a.onMoreItem(t, 44, t); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).window!!.decorView.findNamed("chooser:clip2")!!.performClick(); idle()
        assertEquals(2, t.player.currentMediaItemIndex)
        a.finish()
    }

    @Test fun aClipCanBeEditedOnItsOwnKeptCutOrSplitIntoSmallerClips() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // A 20-minute video; its first 4 minutes saved as a clip.
        val v = longRef("Match.mp4", 1_200_000)
        Store.addClip(v, 0, 240_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        // The clip's ⋯ → 🎬 Edit this clip: just those 4 minutes, in the edit tools.
        a.editClip(t, Store.clips(v.key).single()); idle(10)
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        assertEquals(listOf(0L to 240_000L), t.editParts.map { it.start to it.end })
        val panel = findView(a.window.decorView, EditPanel::class.java)!!
        assertTrue("the strip shows the clip close up", panel.trimBar().zoomed && panel.trimBar().window().last < 1_200_000)
        shot(a, "67-edit-a-clip")
        fun mark(name: String, ms: Long) { t.seekEdit(EditPlan.Mark(0, ms), exact = true); idle(); named(a, name)!!.performClick(); idle() }
        // ★ 1:00–2:00 as a clip of its own (the edit stays as it is).
        mark("edit:a", 60_000); mark("edit:b", 120_000)
        named(a, "edit:asclip")!!.performClick(); idle()
        assertEquals(listOf(0L to 240_000L, 60_000L to 120_000L), Store.clips(v.key).sortedBy { it.start }.map { it.start to it.end }.sortedBy { it.second - it.first }.reversed())
        assertEquals(listOf(0L to 240_000L), t.editParts.map { it.start to it.end })
        // ▣ Keep only 0:30–3:00.
        mark("edit:a", 30_000); mark("edit:b", 180_000)
        named(a, "edit:keep")!!.performClick(); idle()
        assertEquals(listOf(30_000L to 180_000L), t.editParts.map { it.start to it.end })
        // ✂ Cut 1:00–1:30 out of it.
        mark("edit:a", 60_000); mark("edit:b", 90_000)
        named(a, "edit:cut")!!.performClick(); idle()
        assertEquals(listOf(30_000L to 60_000L, 90_000L to 180_000L), t.editParts.map { it.start to it.end })
        // ⬇ Save as a video: its own file.
        named(a, "edit:save")!!.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(said(d).contains("its 2 parts"))
        a.finish()
    }

    @Test fun tipsShowOnlyWhenAskedForOrTurnedOn() {
        app.getSharedPreferences("prefs", 0).edit().remove("tips").commit()
        assertTrue("off unless turned on", !Prefs.tips)
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40); tick(1_000); idle()
        assertEquals("none by themselves", null, Coach.of(home))
        // ? on the library: what its buttons do.
        home.window.decorView.findNamed("lib:help")!!.performClick(); idle()
        val c = Coach.of(home)!!
        assertTrue(c.text(), c.text().contains("Tap a video to play it"))
        assertTrue("asked for: no “No more tips”", !c.press("No more tips"))
        var n = 0
        while (Coach.of(home) != null && n < 10) { if (!c.press("Next")) c.press("Got it"); idle(); n++ }
        assertEquals(null, Coach.of(home))
        // And again whenever ? is tapped.
        home.window.decorView.findNamed("lib:help")!!.performClick(); idle()
        assertTrue(Coach.of(home) != null)
        // The player: none by themselves; its ? (next to ♡ on the first video) shows them.
        val a = player(0)
        tick(1_000); idle()
        assertEquals(null, Coach.of(a))
        a.window.decorView.findNamed("tile:help")!!.performClick(); idle()
        assertEquals("tile:more", Coach.of(a)!!.target())
        a.finish()
    }

    @Test fun whatsNewShowsOnceAfterAnUpdate() {
        app.getSharedPreferences("prefs", 0).edit().putLong("seenVersion", 1).commit()
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(20)
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(d.isShowing)
        assertTrue(treeText(d.window!!.decorView), treeText(d.window!!.decorView).contains("Recent searches: tap the empty search box"))
        shot(home, "60-whats-new")
        // Show me the buttons: the library's tips.
        d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick(); idle(10)
        assertTrue(Coach.of(home) != null)
        home.finish()
        // Not again.
        val again = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(20)
        assertTrue(ShadowDialog.getLatestDialog() === d)
        again.finish()
    }

    @Test fun theClipStripsHandlesMoveAAndB() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Walk.mp4", 120_000)))))
        idle()
        val t = a.tiles[0]
        a.onClips(t); idle()
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        val bar = panel.trimBar()
        idle(10)
        val d = t.duration()
        assertTrue("$d", d > 0 && bar.width > 0)
        val left = bar.dp(14).toFloat(); val right = bar.width - left
        fun xAt(f: Float) = left + (right - left) * f
        fun touch(action: Int, x: Float) {
            val e = MotionEvent.obtain(0, 0, action, x, bar.dp(20).toFloat(), 0)
            bar.dispatchTouchEvent(e); e.recycle()
        }
        fun drag(from: Float, to: Float) {
            touch(MotionEvent.ACTION_DOWN, xAt(from)); touch(MotionEvent.ACTION_MOVE, xAt((from + to) / 2)); touch(MotionEvent.ACTION_MOVE, xAt(to)); touch(MotionEvent.ACTION_UP, xAt(to)); idle()
        }
        // A tap on the strip goes there.
        drag(0.25f, 0.25f)
        assertEquals(d / 4.0, t.position().toDouble(), d * 0.02)
        click(panel, "Set A")
        t.player.seekTo(d / 2); idle()
        click(panel, "Set B")
        shot(a, "61-clip-strip")
        // The handles move A and B.
        drag(0.25f, 0.10f)
        assertEquals(d * 0.10, panel.marks().first.toDouble(), d * 0.02)
        assertEquals("the picture shows A", panel.marks().first.toDouble(), t.position().toDouble(), d * 0.01)
        drag(0.50f, 0.75f)
        assertEquals(d * 0.75, panel.marks().second.toDouble(), d * 0.02)
        // A can't go past B.
        drag(0.10f, 0.95f)
        assertEquals(panel.marks().second - TrimMath.MIN_MS, panel.marks().first)
        // 🔍 Close up on the clip.
        a.window.decorView.findNamed("clip:zoom")!!.performClick(); idle()
        val w = bar.window()
        assertTrue("$w", w.last - w.first < d && bar.zoomed)
        a.finish()
    }

    @Test fun aSaveWaitingForAPermissionAnswerSurvivesTheScreenBeingRecreated() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000))))
        val c = Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app))
        controllers += c
        c.setup(); idle(30)
        askToExport(c.get(), e)
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        // Android asks whether VB Player may show notifications; the screen is recreated meanwhile (turned).
        val asked = shadowOf(c.get()).lastRequestedPermission
        assertTrue(asked.requestedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue("not started before the answer", Exports.job(e.id) == null)
        c.recreate(); idle()
        c.get().onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        idle()
        assertTrue("started once answered, on the recreated screen", Exports.isWaiting(e.id))
    }

    private fun parcelled(state: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(state)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(javaClass.classLoader))
        } finally {
            parcel.recycle()
        }
    }

    @Test @Config(sdk = [28, 34])
    fun fileJobsKeepTheirOriginalsAndCutsAcrossThePermissionPrompt() {
        val first = ref(0)
        val second = ref(1)
        val firstCut = EditPart(first, 1_000, 3_000, speed = 1.25f, zoom = Zoom(2f, .4f, .5f),
            volume = .4f, clipCaptions = listOf(ClipCaption("caption", 1_500, 2_500, "Kept with the cut")))
        val secondCut = EditPart(second, 5_000, 5_125)
        val jobs = listOf(Triple(first, "First cut", listOf(firstCut)), Triple(second, "Second cut", listOf(secondCut)))
        val needsStorage = Build.VERSION.SDK_INT <= 28
        val permission = if (needsStorage) Manifest.permission.WRITE_EXTERNAL_STORAGE else Manifest.permission.POST_NOTIFICATIONS
        shadowOf(app).denyPermissions(permission)
        val intent = PlayerActivity.intent(app, listOf(first))
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        val activity = open(controller)
        val starter = activity.javaClass.getDeclaredField("export").apply { isAccessible = true }.get(activity) as ExportStarter
        starter.saveFilesParts(jobs, Exports.Made.CUT)
        idle()
        val asked = shadowOf(activity).lastRequestedPermission
        assertTrue(permission in asked.requestedPermissions)
        assertTrue(Exports.waitingJobs().isEmpty())

        val saved = Bundle()
        controller.pause().saveInstanceState(saved).stop().destroy()
        val restored = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += restored
        restored.setup(parcelled(saved)); idle()
        restored.recreate(); idle()
        val result = if (needsStorage) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        restored.get().onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(result))
        idle()

        val queued = Exports.waitingJobs()
        assertEquals(jobs, queued.map { Triple(it.original, it.name, it.source) })
        assertTrue(queued.all { it.made == Exports.Made.CUT && it.editId in Exports.autoReplace })
    }

    @Test fun deletingFromTrashKeepsTheConfirmedSelectionAcrossRecreation() {
        val first = ref(0)
        val second = ref(1)
        FakeMedia.refs = listOf(first, second)
        FakeMedia.trashConfirmation = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        for (video in FakeMedia.refs) Store.setFavorite(video, true)
        Store.toBin(FakeMedia.refs)
        val controller = Robolectric.buildActivity(TrashActivity::class.java)
        val activity = open(controller)
        idle()
        activity.window.decorView.findNamed("trash:delete0")!!.performClick()
        val request = shadowOf(activity).lastIntentSenderRequest
        assertTrue(Store.inBin(first.key))
        assertTrue(Store.inBin(second.key))

        controller.recreate(); idle()
        FakeMedia.refs = listOf(second)
        assertTrue(controller.get().activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, null))
        assertFalse(Store.inBin(first.key))
        assertTrue(Store.inBin(second.key))
    }

    @Test fun permissionPromptsRestoreStateWrittenBeforeCaptionValidation() {
        val original = ref(0)
        val cut = EditPart(original, 2_000, 2_125)
        fun legacyEdit(id: String, parts: List<EditPart>): String {
            val entries = JSONArray()
            for (part in parts) entries.put(JSONObject().put("v", Store.Codec.putRef(JSONObject(), part.video))
                .put("start", part.start).put("end", part.end))
            return JSONObject().put("edits", JSONArray().put(JSONObject().put("id", id).put("parts", entries))).toString()
        }
        val legacyJob = Bundle().apply {
            putString("name", "Keep the cut")
            putString("made", Exports.Made.TRIM.name)
            putBoolean("hasOriginal", true)
            putString("parts", legacyEdit("pending", listOf(cut, EditPart(original, 0, 1))))
        }
        val job = requireNotNull(ExportStarter.PendingJob.from(legacyJob))
        assertEquals(original, job.original)
        assertEquals(listOf(cut), job.parts)

        val refs = listOf(original, ref(1))
        val legacyTrash = Bundle().apply {
            putBoolean("trash:askRestore", true)
            putString("trash:askRefs", legacyEdit("asking", refs.map { EditPart(it, 0, 1) }))
        }
        val trash = Robolectric.buildActivity(TrashActivity::class.java)
        controllers += trash
        trash.setup(legacyTrash)
        val migrated = Bundle()
        trash.saveInstanceState(migrated)
        assertTrue(migrated.getBoolean("trash:askRestore"))
        assertEquals(refs, BundleCompat.getParcelableArrayList(parcelled(migrated), "trash:askVideos", VideoRef::class.java))
    }

    @Test fun aPrivateEditIsSavedPrivately() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Store.setPrivate(listOf(ref(1)), true)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Secret", listOf(EditPart(ref(1), 0, 5_000))))
        Privacy.unlock()
        val list = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private = true)))
        idle(30)
        askToExport(list, e)
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val says = said(dialog)
        assertTrue(says, says.contains("stays private") && !says.contains("Movies/"))
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(Exports.job(e.id)?.private == true)
    }

    @Test fun privateVideosMadeFromEditsShowOnlyInThePrivateArea() {
        val f = File(VideoFiles.privateDir(app).apply { mkdirs() }, "Secret (edit).mp4").apply { writeBytes(ByteArray(4096)) }
        val made = VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 42_000)
        Store.setPrivate(listOf(made), true)
        assertTrue(VideoFiles.isPrivateFile(app, made.uri))
        assertTrue(!VideoFiles.isPrivateFile(app, android.net.Uri.fromFile(File(app.filesDir, "videos.json")).toString()))
        Privacy.setPin("2468")
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val text = treeText(priv.window.decorView)
        assertTrue(text, text.contains("Secret (edit)") && text.contains("Made in VB Player"))
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        assertTrue(!treeText(home.window.decorView).contains("Secret (edit)"))
        // From the private area's player it can be shared (through VB Player's file provider).
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.intent(app, listOf(made)).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        a.javaClass.getDeclaredMethod("share", VideoRef::class.java).apply { isAccessible = true }.invoke(a, made)
        val chooser = shadowOf(a).nextStartedActivity
        val send = androidx.core.content.IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        val stream = androidx.core.content.IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, android.net.Uri::class.java)!!
        assertEquals("content", stream.scheme)
        assertEquals("${app.packageName}.files", stream.authority)
    }

    @Test fun otherAppsCantOpenPrivateVideosVBPlayerMade() {
        val f = File(VideoFiles.privateDir(app).apply { mkdirs() }, "Secret (edit).mp4").apply { writeBytes(ByteArray(4096)) }
        val made = VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 42_000)
        Store.setPrivate(listOf(made), true)
        // Its link through VB Player's file provider, or its file path, as another app could send them.
        val provider = android.net.Uri.parse("content://${app.packageName}.files/private/Secret%20(edit).mp4")
        val asks = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(provider, "video/mp4"),
            Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.fromFile(f), "video/mp4"),
            Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, provider),
            // Or asked for directly, outside the private area.
            PlayerActivity.intent(app, listOf(made)),
        )
        for (i in asks) {
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, i.setClass(app, PlayerActivity::class.java)))
            idle()
            assertTrue("refused: $i", a.isFinishing && a.tiles.isEmpty())
        }
        // A video hidden in VB Player doesn't play outside the private area either.
        Store.setPrivate(listOf(ref(3)), true)
        val hidden = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(3)))))
        idle()
        assertTrue(hidden.isFinishing && hidden.tiles.isEmpty())
        // The private area's player opens nothing while the area is locked...
        val asPrivate = PlayerActivity.intent(app, listOf(made)).putExtra(PlayerActivity.EXTRA_PRIVATE, true)
        val locked = open(Robolectric.buildActivity(PlayerActivity::class.java, asPrivate))
        idle()
        assertTrue(locked.isFinishing && locked.tiles.isEmpty())
        // ...and plays it once unlocked.
        Privacy.unlock()
        val unlocked = open(Robolectric.buildActivity(PlayerActivity::class.java, Intent(asPrivate)))
        idle()
        assertEquals(1, unlocked.tiles.size)
    }

    @Test fun theDecoyPinNeverPlaysAPrivateVideo() {
        // A gallery video hidden with "Only hide in VB Player", known to another app by its address.
        Store.setPrivate(listOf(ref(3)), true)
        val asPrivate = Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.parse(ref(3).uri), "video/mp4")
            .setClass(app, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true)
        // The area open with the 🎭 decoy PIN: another app asking for a private player gets nothing.
        Privacy.unlock(decoy = true)
        val asked = open(Robolectric.buildActivity(PlayerActivity::class.java, Intent(asPrivate)))
        idle()
        assertTrue("refused", asked.isFinishing && asked.tiles.isEmpty())
        val inApp = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(3))).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        assertTrue("nor asked for as VB Player does", inApp.isFinishing && inApp.tiles.isEmpty())
        // A private player left open from a real session, picked from Recents after the decoy PIN.
        Privacy.lock(); Privacy.unlock()
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(3))).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        controllers += c
        c.setup(); idle()
        assertEquals("the real PIN plays it", 1, c.get().tiles.size)
        val saved = android.os.Bundle()
        c.pause().saveInstanceState(saved).stop(); idle()
        Privacy.lock(); Privacy.unlock(decoy = true)
        c.restart().start(); idle()
        assertTrue("back from Recents: closed", c.get().isFinishing)
        assertTrue(c.get().tiles.none { it.player.playWhenReady })
        // Or recreated by Android from what it remembered: nothing comes back.
        val again = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(3))).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        controllers += again
        again.setup(saved); idle()
        assertTrue("restored: closed", again.get().isFinishing && again.get().tiles.isEmpty())
        Privacy.lock()
    }

    @Test fun aVaultMoveFromTheRealSessionIsNotShownUnderTheDecoyPin() {
        // A big move into the vault started with the real PIN, still copying.
        val job = Vault.Job(into = true, refs = listOf(ref(3).copy(name = "Secret beach.mp4")), total = 1_000_000)
        Vault.currentForTest(job)
        Privacy.unlock(decoy = true)
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        val d = ShadowDialog.getLatestDialog()
        assertTrue("no progress box, no name, no Stop", d == null || !d.isShowing)
        // Finished meanwhile: it waits for the real PIN (the decoy session neither takes nor reports it).
        job.finished = true
        priv.finish(); idle()
        val again = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        assertTrue(!job.taken && !job.cancelled)
        again.finish()
        // The real PIN: the box shows while it copies, with its name.
        Privacy.lock(); Privacy.unlock()
        job.finished = false
        open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        val box = ShadowDialog.getLatestDialog()
        assertTrue(box != null && box.isShowing && treeText(box.window!!.decorView).contains("Secret beach"))
        box.dismiss()
        Vault.resetForTest()
        Privacy.lock()
    }

    @Test fun aVideoHiddenWhileAnExportWaitsIsSavedPrivately() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000), EditPart(ref(2), 0, 5_000))))
        Exports.start(app, e)
        assertTrue("an ordinary edit, when asked for", Exports.job(e.id)?.private == false)
        // One of its videos is hidden before its turn comes.
        Store.setPrivate(listOf(ref(2)), true)
        // Live private access is required when an accepted job starts.
        Privacy.unlock()
        val service = Robolectric.buildService(ExportService::class.java, Intent(app, ExportService::class.java).setAction(ExportService.ACTION_START))
        service.create().startCommand(0, 1)
        assertEquals(e.id, Exports.current?.editId)
        assertTrue("saved privately", Exports.current?.private == true)
        // It never goes back to public, even if the video is shown again.
        Store.setPrivate(listOf(ref(2)), false)
        assertTrue(Exports.stillPrivate(Exports.current!!, e.parts))
        // (Robolectric can't make the video: stop before it tries.)
        Exports.resetForTest()
        service.destroy()
    }

    @Test fun aVideoHiddenWhileThePlayerWasSetAsideDoesNotComeBackOutsideThePrivateArea() {
        // Two videos playing; Android sets the screen aside, keeping what was on it.
        val intent = PlayerActivity.intent(app, listOf(ref(0), ref(1)))
        val c = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += c
        c.setup(); idle()
        assertEquals(2, c.get().tiles.size)
        val saved = android.os.Bundle()
        c.saveInstanceState(saved).pause().stop().destroy()
        // Meanwhile one of them is hidden in VB Player (from the library, say).
        Store.setPrivate(listOf(ref(1)), true)
        val again = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += again
        again.setup(saved); idle()
        assertEquals("only the video still ordinary comes back", listOf(ref(0).key), again.get().tiles.map { it.ref?.key })
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("private area"))
        // Both hidden by the next time: nothing comes back, and the screen closes.
        val saved2 = android.os.Bundle()
        again.saveInstanceState(saved2).pause().stop().destroy()
        Store.setPrivate(listOf(ref(0)), true)
        val third = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += third
        third.setup(saved2); idle()
        assertTrue(third.get().isFinishing && third.get().tiles.isEmpty())
    }

    @Test fun aVideoHiddenWhileThePlayerWasInTheBackgroundIsClosedWhenItReturns() {
        // Two videos playing in a player left open in the background (opened from another app, say).
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0), ref(1))))
        controllers += c
        c.setup(); idle()
        c.pause().stop(); idle()
        // One of them is hidden in VB Player from the library meanwhile; then the player is picked from Recents.
        Store.setPrivate(listOf(ref(1)), true)
        c.restart().start().resume(); idle()
        assertEquals("only the video still ordinary plays on", listOf(ref(0).key), c.get().tiles.map { it.ref?.key })
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("private area"))
        // The other too: nothing is left, and the screen closes.
        c.pause().stop(); idle()
        Store.setPrivate(listOf(ref(0)), true)
        c.restart().start().resume(); idle()
        assertTrue(c.get().isFinishing && c.get().tiles.isEmpty())
    }

    @Test fun anEditWithAVideoHiddenSinceDoesNotComeBackOutsideThePrivateArea() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(EditPart(ref(0), 0, 2_000), EditPart(ref(2), 0, 2_000))))
        val intent = PlayerActivity.editIntent(app, e.id)
        val c = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += c
        c.setup(); idle()
        assertEquals(1, c.get().tiles.size)
        val saved = android.os.Bundle()
        c.saveInstanceState(saved).pause().stop().destroy()
        // The video of its second part (not the one showing) is hidden meanwhile: the edit is private now.
        Store.setPrivate(listOf(ref(2)), true)
        val again = Robolectric.buildActivity(PlayerActivity::class.java, intent)
        controllers += again
        again.setup(saved); idle()
        assertTrue(again.get().isFinishing && again.get().tiles.isEmpty())
    }

    @Test fun aWaitingJobShowsItsTimelineAndItsFileCanBeRenamed() {
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "Beach clips", listOf(EditPart(ref(0), 0, 5_000))))
        val e2 = Store.saveEdit(Edit(Store.newEditId(), "Concert best bits", listOf(EditPart(ref(1), 2_000, 12_000), EditPart(ref(0), 0, 4_000), EditPart(ref(1), 30_000, 36_000))))
        Exports.start(app, e1); Exports.start(app, e2)
        Exports.current = Exports.next()!!.also { it.progress = 10 }
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        // 🧩 Its parts as a strip, with how many and how long.
        assertTrue(named(jobs, "jobs:timeline1") != null)
        assertEquals("3 parts · 0:20 in all  ▼ tap for the parts", (named(jobs, "jobs:summary1") as android.widget.TextView).text.toString())
        named(jobs, "jobs:timeline1")!!.performClick(); idle()
        assertTrue((named(jobs, "jobs:part1:1") as android.widget.TextView).text.toString().startsWith("▶ 2. ${ref(0).name}  0:00–0:04"))
        shot(jobs, "68b-jobs-timeline")
        // ✏ Renamed while it waits: the file gets the new name when it's saved.
        named(jobs, "jobs:rename1")!!.performClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("the panic touch and screenshot rules reach it", "PanicCallback", d.window!!.callback.javaClass.simpleName)
        (d.window!!.decorView.findNamed("jobs:renameField") as android.widget.EditText).setText("Concert final cut")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals("Concert final cut", Exports.waitingJobs().single().name)
        assertTrue(treeText(jobs.window.decorView).contains("1. Concert final cut"))
        // And the one being made.
        assertTrue(Exports.rename(Exports.current!!.editId, "Beach day"))
        assertEquals("Beach day", Exports.current!!.name)
        assertTrue("blank: not renamed", !Exports.rename(Exports.current!!.editId, "  "))
        Exports.cancelAll(app)
    }

    @Test fun waitingJobsCanBePreviewedAndAFinishedOneMarkedForPartsToRemove() {
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "Beach clips", listOf(EditPart(ref(0), 0, 5_000))))
        val e2 = Store.saveEdit(Edit(Store.newEditId(), "Concert best bits", listOf(EditPart(ref(1), 2_000, 12_000), EditPart(ref(0), 0, 4_000))))
        Exports.start(app, e1); Exports.start(app, e2)
        Exports.current = Exports.next()!!.also { it.progress = 10 }
        val made = ref(3).copy(name = "Concert best bits.mp4", durationMs = 180_000L)
        // Real video bytes: FakeMedia's default thumbnail otherwise plays as a 10-ms still picture.
        FakeMedia.dataOf[made.mediaId] = requireNotNull(javaClass.getResourceAsStream("/fixtures/trim-three-minutes.mp4"))
            .use { it.readBytes() }
        Exports.last = Exports.Done("done-1", "Concert best bits", false, made, null)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        // ▶ A waiting job's parts, played in turn in its card, before it's made.
        named(jobs, "jobs:preview1")!!.performClick(); idle()
        assertEquals(e2.id, jobs.previewJobForTest())
        assertTrue(named(jobs, "jobs:preview")!!.isShown)
        // 🔇 Previews start silent; the corner button turns the sound on.
        val sound = named(jobs, "preview:sound") as android.widget.TextView
        assertEquals("🔇", sound.text.toString())
        sound.performClick(); idle()
        assertEquals("🔊", sound.text.toString())
        assertTrue(treeText(jobs.window.decorView).contains("⏹ Stop the preview"))
        // One part on its own: tap it in the list of parts.
        named(jobs, "jobs:timeline1")!!.performClick(); idle()
        named(jobs, "jobs:part1:1")!!.performClick(); idle()
        assertTrue(treeText(jobs.window.decorView).contains("Part 2 of 2"))
        shot(jobs, "68c-jobs-preview")
        named(jobs, "jobs:preview1")!!.performClick(); idle()
        assertNull(jobs.previewJobForTest())
        // ✂ A finished one: watch it with the clip tools marking parts to remove.
        named(jobs, "jobs:remove0")!!.performClick(); idle()
        val started = shadowOf(jobs).nextStartedActivity
        assertTrue(started.getBooleanExtra(PlayerActivity.EXTRA_MARK_REMOVE, false))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, started))
        idle(20)
        val t = a.tiles.single()
        for (attempt in 0 until 50) {
            if (t.player.duration == 180_000L) break
            idle(2)
        }
        a.onVideoReady(t); idle()
        assertTrue(treeText(a.window.decorView).contains("Marking: ✂ parts to remove"))
        a.setClipMarksForTest(1_000, 2_000); idle()
        named(a, "clip:remove")!!.performClick(); idle()
        // Kept with the video: still there next time, and counted on the job.
        assertEquals(listOf(1_000L..2_000L), Store.removals(made.key))
        a.finish(); idle()
        val again = open(Robolectric.buildActivity(PlayerActivity::class.java, started))
        idle(20)
        again.onVideoReady(again.tiles.single()); idle()
        assertEquals(listOf(1_000L..2_000L), again.clipPanelForTest().removalsForTest())
        assertTrue(treeText(again.window.decorView).contains("1 part to remove"))
        again.finish()
        // Switching back to clips: ✓ Save clip is the main button again.
        again.clipPanelForTest().setRemoveMode(false); idle()
        assertTrue(treeText(again.window.decorView).contains("Marking: 🎬 clips"))
        Exports.cancelAll(app)
    }

    @Test fun clipsShowSaveAndEditToolsUnlessStarsAreTurnedOnInSettings() {
        Store.addClip(ref(0), 1_000, 6_000, 1, 3, null)
        assertTrue("stars off by default", !Prefs.clipStars)
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        val t = treeText(clips.window.decorView)
        assertTrue(t, named(clips, "clips:save0")!!.visibility == View.VISIBLE && named(clips, "clips:edit0")!!.visibility == View.VISIBLE)
        assertTrue("no stars filter", !t.contains("★★★+"))
        assertTrue("named by resolution, length and video", t.contains(ClipNames.auto(ref(0), Store.clips(ref(0).key).single())))
        // ⬇ One tap: the save box for just that clip.
        named(clips, "clips:save0")!!.performClick(); idle()
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        ShadowDialog.getLatestDialog().dismiss()
        clips.finish()
        // ⚙ Ratings back on: stars, no tools.
        Prefs.clipStars = true
        val again = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle()
        assertTrue(named(again, "clips:save0").let { it == null || it.visibility != View.VISIBLE })
        assertTrue(treeText(again.window.decorView).contains("★★★+"))
        Prefs.clipStars = false
        again.finish()
    }

    @Test fun aWaitingSaveCanBeCancelledFromItsRenameBox() {
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "One", listOf(EditPart(ref(0), 0, 5_000))))
        val e2 = Store.saveEdit(Edit(Store.newEditId(), "Two", listOf(EditPart(ref(1), 0, 5_000))))
        Exports.start(app, e1); Exports.start(app, e2)
        Exports.current = Exports.next()
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        named(jobs, "jobs:rename1")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick(); idle()
        assertTrue("Two is off the list", Exports.waitingJobs().isEmpty())
        Exports.cancelAll(app)
    }

    @Test fun aQueuedVideoFollowsARenameAndLeavesTheLibraryQueueWhenHidden() {
        PlayQueue.resetForTest()
        PlayQueue.add(listOf(ref(0), ref(1)), private = false, next = false)
        val renamed = ref(0).copy(uri = ref(0).uri + "-renamed", name = "Renamed.mp4")
        Store.relocate(ref(0), renamed, private = false); idle()
        assertEquals(listOf("Renamed.mp4", ref(1).name), PlayQueue.list(false).map { it.name })
        // Moved into the private area: not in the library's queue any more.
        val vaulted = ref(1).copy(uri = "file:///vault/" + ref(1).name)
        Store.relocate(ref(1), vaulted, private = true); idle()
        assertEquals(listOf("Renamed.mp4"), PlayQueue.list(false).map { it.name })
        PlayQueue.resetForTest()
    }

    @Test fun aSaveIsntRenamedOnceItsFileIsBeingPutInPlace() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Late", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e)
        Exports.current = Exports.next()
        assertTrue(Exports.rename(e.id, "Still in time"))
        Exports.current!!.named = true
        assertTrue("too late now", !Exports.rename(e.id, "Too late"))
        assertEquals("Still in time", Exports.current!!.name)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        assertTrue("no ✏ once it's being put in place", named(jobs, "jobs:rename0") == null)
        Exports.cancelAll(app)
    }

    @Test fun theFaceOrFingerprintPromptFallsBackToThePinUnlessYouBackOut() {
        assertTrue("on unless turned off", Prefs.fingerprint)
        assertTrue(Unlock.pinAfter(androidx.biometric.BiometricPrompt.ERROR_NEGATIVE_BUTTON))
        assertTrue("locked out: the PIN", Unlock.pinAfter(androidx.biometric.BiometricPrompt.ERROR_LOCKOUT))
        assertTrue("timed out: the PIN", Unlock.pinAfter(androidx.biometric.BiometricPrompt.ERROR_TIMEOUT))
        assertTrue("no face set up any more: the PIN", Unlock.pinAfter(androidx.biometric.BiometricPrompt.ERROR_NO_BIOMETRICS))
        assertTrue("backed out: nothing", !Unlock.pinAfter(androidx.biometric.BiometricPrompt.ERROR_USER_CANCELED))
    }

    /** ✂ The clip tools' ⋮ → where the video really starts and ends (the Trim the video / Clip only card). */
    private fun askWhereItStartsAndEnds(a: PlayerActivity) {
        if (!a.clipToolsShowing()) { a.onClips(a.tiles.single()); idle() }
        named(a, "clip:more")!!.performClick(); idle()
        val menu = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val adapter = menu.listView.adapter
        val i = (0 until adapter.count).first { adapter.getItem(it).toString().startsWith("Where it really starts and ends") }
        shadowOf(menu.listView).performItemClick(i); idle()
    }

    @Test fun whereAVideoReallyStartsAndEndsIsAskedOnlyFromTheClipToolsMenu() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        a.onVideoReady(t); idle()
        assertTrue("never by itself", !a.clipToolsShowing())
        a.onClips(t); idle()
        assertTrue("the clip tools open on marking", named(a, "clip:main") == null && named(a, "clip:save")!!.isShown)
        askWhereItStartsAndEnds(a)
        assertTrue("the question, when asked for", named(a, "clip:main") != null)
        assertTrue(treeText(a.window.decorView).contains("A 0:00.0") && treeText(a.window.decorView).contains("B 3:00.0"))
        shot(a, "40b-main-part")
        named(a, "clip:mainKeep")!!.performClick(); idle()
        val main = Store.clips(ref(0).key).single()
        assertEquals(ClipNames.MAIN, main.name)
        assertEquals(0L to 180_000L, main.start to main.end)
        assertTrue("the card goes; the tools stay", named(a, "clip:main") == null && a.clipToolsShowing())
        a.hideClips(); idle()
        a.onVideoReady(t); idle()
        assertTrue(!a.clipToolsShowing())
        a.finish()
        // Skip: back to the clip tools, with nothing saved; marks already set are where it starts from.
        val b = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(1)))))
        idle()
        b.onClips(b.tiles.single()); idle()
        b.setClipMarksForTest(5_000, 20_000); idle()
        askWhereItStartsAndEnds(b)
        assertEquals(5_000L to 20_000L, b.clipPanelForTest().marks())
        b.setClipMarksForTest(8_000, 30_000); idle()
        named(b, "clip:mainSkip")!!.performClick(); idle()
        assertTrue(b.clipToolsShowing() && named(b, "clip:main") == null && Store.clips(ref(1).key).isEmpty())
        assertEquals("Skip puts back the A–B marked before the card", 5_000L to 20_000L, b.clipPanelForTest().marks())
        // Nothing marked before: nothing marked after Skip.
        b.setClipMarksForTest(-1, -1); idle()
        askWhereItStartsAndEnds(b)
        named(b, "clip:mainSkip")!!.performClick(); idle()
        assertEquals(-1L to -1L, b.clipPanelForTest().marks())
        b.finish()
    }

    @Test fun holdingASavedFileInJobsRenamesItFirstOrMovesIt() {
        Privacy.unlock()
        val file = File(app.filesDir, "private-videos/Night walk.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(64)) }
        val made = VideoRef(android.net.Uri.fromFile(file).toString(), "Night walk.mp4", 64, durationMs = 60_000)
        Store.setPrivate(listOf(made), true)
        Exports.last = Exports.Done("file-n", "Night walk", true, made, null)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app, private = true)))
        idle()
        named(jobs, "jobs:done0")!!.performLongClick(); idle()
        val menu = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().menu
        assertEquals("✏ Rename…", menu.getItem(0).title.toString())
        assertTrue("a private file can go to the gallery", (0 until menu.size()).any { menu.getItem(it).title.toString().startsWith("🔓 Move to the phone's gallery") })
        // ✏ Renamed (as VideoActions does once the file has its new name): the row follows it.
        val renamed = made.copy(uri = made.uri.replace("Night%20walk", "Moonlight"), name = "Moonlight.mp4")
        Store.relocate(made, renamed, private = true); idle()
        assertEquals("Moonlight", Exports.history().first().name)
        assertEquals(renamed.uri, Exports.history().first().video!!.uri)
        Exports.clearHistory()
    }

    @Test fun thePrivateAreaSortsDownloadedVideosFromOnesMadeInVBPlayer() {
        File(VideoFiles.privateDir(app).apply { mkdirs() }, "Combined cut.mp4").writeBytes(ByteArray(100))
        File(VideoFiles.fromAppsDir(app).apply { deleteRecursively(); mkdirs() }, "Downloaded clip.mp4").writeBytes(ByteArray(100))
        Privacy.setPin("2468")
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val t = treeText(priv.window.decorView)
        assertTrue(t, t.contains("⬇ Downloaded (1)") && t.contains("🧩 Made in VB Player (1)"))
        named(priv, "chip:source:DOWNLOADED")!!.performClick(); idle(10)
        val down = treeText(priv.window.decorView)
        assertTrue(down, down.contains("Downloaded clip.mp4") && !down.contains("Combined cut.mp4"))
        named(priv, "chip:source:MADE")!!.performClick(); idle(10)
        val made = treeText(priv.window.decorView)
        assertTrue(made, made.contains("Combined cut.mp4") && !made.contains("Downloaded clip.mp4"))
        shot(priv, "96b-private-sources")
    }

    @Test fun theClipToolsBuildATimelineFromClipsInAnyOrderWithRepeats() {
        Store.addClip(ref(0), 1_000, 6_000, 1, 0, null)
        Store.addClip(ref(0), 20_000, 30_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        a.onClips(a.tiles.single()); idle()
        named(a, "clips:tab:build")!!.performClick(); idle()
        assertTrue(named(a, "build:empty") != null)
        // ＋ the second, then the first: out of order is fine.
        named(a, "build:add1")!!.performClick(); idle()
        named(a, "build:add0")!!.performClick(); idle()
        val panel = a.window.decorView.findNamed("build:title")!!.rootView
        fun starts() = Store.edit(Prefs.timelineEdit)!!.parts.map { it.start }
        assertEquals(listOf(20_000L, 1_000L), starts())
        // ⧉ the first block, then move the last one earlier.
        named(a, "build:part0")!!.performClick(); idle()
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().let { m -> shadowOf(m).onMenuItemClickListener.onMenuItemClick(m.menu.getItem(0)) }; idle()
        assertEquals(listOf(20_000L, 20_000L, 1_000L), starts())
        named(a, "build:part2")!!.performClick(); idle()
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().let { m -> shadowOf(m).onMenuItemClickListener.onMenuItemClick(m.menu.getItem(1)) }; idle()
        assertEquals(listOf(20_000L, 1_000L, 20_000L), starts())
        assertTrue(treeText(panel).contains("3 parts"))
        shot(a, "40c-clip-build")
        // ✋ The last block dragged onto the first: it goes there, the rest shift.
        findView(a.window.decorView, ClipPanel::class.java)!!.moveBuild(2, 0); idle()
        assertEquals(listOf(20_000L, 20_000L, 1_000L), starts())
        assertTrue("▶ plays it", named(a, "build:play") != null)
        // ⏩ 🔊 A part's speed and how loud it is.
        findView(a.window.decorView, ClipPanel::class.java)!!.setPart(0) { it.copy(speed = 2f, volume = 0f) }; idle()
        Store.edit(Prefs.timelineEdit)!!.parts[0].let { assertEquals(2f to 0f, it.speed to it.volume) }
        assertTrue(treeText(a.window.decorView).contains("⏩2.0×") && treeText(a.window.decorView).contains("🔇"))
        // The same timeline in the 🧩 Timeline tab.
        named(a, "build:open")!!.performClick(); idle()
        assertEquals(TimelineActivity::class.java.name, shadowOf(a).nextStartedActivity.component?.className)
        a.finish()
    }

    @Test fun clipsTurnOnOrOffForTheVideosMadeFromThem() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val first = Store.addClip(ref(0), 1_000, 3_000, 1, 0, null)
        Store.addClip(ref(1), 5_000, 9_000, 1, 0, null)
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(20)
        // ☐ The first one out: it still shows (dimmed), and can come back.
        val tile = (0..1).first { i -> treeText(named(clips, "clips:tile$i")!!).contains("01:3") || treeText(named(clips, "clips:tile$i")!!).contains("00:02") }
        named(clips, "clips:use$tile")!!.performClick(); idle()
        assertTrue(!Store.clips(ref(0).key).single { it.id == first.id }.on)
        assertTrue("still listed", treeText(clips.window.decorView).contains("☐"))
        // ⬇ Save as one video: only the clips that are on.
        named(clips, "clips:save")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val e = Store.edits(false).first { it.name.startsWith("My clips") }
        assertEquals(listOf(ref(1).key), e.parts.map { it.video.key })
        Exports.cancel(app, e.id)
        named(clips, "clips:use$tile")!!.performClick(); idle()
        assertTrue("back on", Store.clips(ref(0).key).single { it.id == first.id }.on)
    }

    @Test fun nudgeStepsCanBeChangedAndAreFinerInsideAClip() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        a.onClips(a.tiles.single()); idle()
        fun label(i: Int) = (named(a, "clip:nudge$i") as android.widget.TextView).text.toString()
        assertEquals("−1 s", label(0))
        // Hold −1 s: 3 seconds from now on.
        named(a, "clip:nudge0")!!.performLongClick(); idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        (d.window!!.decorView.findNamed("clip:stepField") as android.widget.EditText).setText("3")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals("−3 s", label(0))
        assertEquals(listOf(3_000L, 100L, 100L, 1_000L), Prefs.nudgeSteps(fine = false))
        // 🔍 Closed up on part of the video: the finer steps.
        named(a, "clip:zoom")!!.performClick(); idle()
        assertEquals("−0.5", label(0))
        assertEquals("+0.05", label(2))
        a.finish()
    }

    @Test fun buildNeverShowsATimelineThatWentPrivateOutsideThePrivateArea() {
        val secret = Store.saveEdit(Edit(Store.newEditId(), "Secret timeline", listOf(EditPart(ref(2), 0, 5_000))))
        Prefs.timelineEdit = secret.id
        Store.setPrivate(listOf(ref(2)), true)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        a.onClips(a.tiles.single()); idle()
        named(a, "clips:tab:build")!!.performClick(); idle()
        val t = treeText(a.window.decorView)
        assertTrue(t, !t.contains("Secret timeline") && named(a, "build:empty") != null)
        a.finish()
    }

    @Test fun aWaitingFileJobFollowsItsVideoWhenItIsRenamed() {
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "First", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e1)
        Exports.current = Exports.next()
        val j = Exports.startFile(app, Exports.Made.TRIM, "Trim", ref(1), EditPart(ref(1), 1_000, 4_000))
        val renamed = ref(1).copy(uri = ref(1).uri + "-new", name = "New.mp4")
        Store.relocate(ref(1), renamed, private = false); idle()
        assertEquals(renamed.uri, j.original!!.uri)
        assertEquals(renamed.uri, j.source!!.single().video.uri)
        Exports.cancelAll(app)
    }

    @Test fun theQueueCanBePausedResumedAndReordered() {
        val a = Exports.startFile(app, Exports.Made.TRIM, "First", ref(0), EditPart(ref(0), 1_000, 4_000))
        Exports.current = Exports.next()
        val b = Exports.startFile(app, Exports.Made.TRIM, "Second", ref(1), EditPart(ref(1), 1_000, 4_000))
        val c = Exports.startFile(app, Exports.Made.TRIM, "Third", ref(2), EditPart(ref(2), 1_000, 4_000))
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        jobs.window.decorView.findNamed("jobs:up2")!!.performClick(); idle()
        assertEquals(listOf(c.editId, b.editId), Exports.waitingJobs().map { it.editId })
        jobs.window.decorView.findNamed("jobs:pause")!!.performClick(); idle()
        assertTrue(Exports.paused && Exports.next() == null)
        assertTrue(treeText(jobs.window.decorView).contains("PAUSED"))
        assertEquals(2, Exports.waitingJobs().size)
        jobs.window.decorView.findNamed("jobs:pause")!!.performClick(); idle()
        assertFalse(Exports.paused)
        assertEquals(c.editId, Exports.next()!!.editId)
        Exports.cancelAll(app)
        repeat(35) { i ->
            Exports.autoReplace += "file-many$i"
            Exports.last = Exports.Done("file-many$i", "T$i", false, null, "no room", original = ref(0), made = Exports.Made.TRIM)
        }
        assertEquals(35, Exports.pendingReplace.size)
        assertTrue(Exports.history().size < 35)
        Exports.changed(); idle()
        assertTrue("every failed replacement was handled", Exports.pendingReplace.isEmpty() && Exports.autoReplace.none { it.startsWith("file-many") })
        jobs.finish()
        assertTrue(a.editId.isNotEmpty())
    }

    @Test fun anOlderPendingReplacementFollowsHiddenAndRelocatedFiles() {
        val original = ref(0)
        val made = ref(1)
        val id = "file-pending-private"
        Store.touch(original); Store.touch(made)
        Exports.autoReplace += id
        Exports.last = Exports.Done(id, "Waiting cut", false, made, null, original = original, made = Exports.Made.TRIM)
        repeat(35) { i -> Exports.last = Exports.Done("ordinary-$i", "Other", false, null, "cancelled") }
        assertTrue(Exports.history().none { it.editId == id })

        // Hide the original while no export screen is open, then move both files.
        Store.setPrivate(listOf(original), true)
        val movedOriginal = original.copy(uri = "content://media/external/video/media/50", name = "Private renamed.mp4")
        val movedResult = made.copy(uri = "content://media/external/video/media/51", name = "Renamed cut.mp4")
        Store.relocate(original, movedOriginal, private = true)
        Store.relocate(made, movedResult, private = false)
        idle()

        // MainActivity's real AutoReplace observer must leave this private original waiting.
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        val pending = Exports.pendingReplace.single { it.editId == id }
        assertEquals(movedOriginal, pending.original)
        assertEquals(movedResult, pending.video)
        assertTrue(pending.private)
        assertTrue(id in Exports.autoReplace)
        assertFalse(id in Exports.replaced)
        assertTrue(Exports.takeName.isEmpty())
        home.finish()
    }

    @Test fun aSavedFileHiddenFromJobsDisappearsFromThePublicList() {
        val made = ref(3)
        Exports.last = Exports.Done("file-h", "Holiday cut", false, made, null)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        assertTrue(treeText(jobs.window.decorView).contains("Holiday cut"))
        // Hidden in VB Player only (no move): the row turns private, its name and actions go.
        Store.setPrivate(listOf(made), true)
        jobs.recreate(); idle()
        val t = treeText(jobs.window.decorView)
        assertTrue(t, !t.contains("Holiday cut") && t.contains("🔒 A private video"))
        assertTrue("no file actions here", named(jobs, "jobs:done0") == null)
        Exports.clearHistory()
    }

    @Test fun aCategoryChosenInTheClipToolsGoesOnEachClipSavedAndCombinesIntoATimeline() {
        Store.addClip(ref(1), 3_000, 8_000, 1, 0, null).let { Store.updateClip(ref(1).key, it.copy(tags = listOf("goals"))) }
        Store.addClip(ref(0), 1_000, 6_000, 1, 0, null).let { Store.updateClip(ref(0).key, it.copy(tags = listOf("goals"))) }
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(20)
        val d = clips.combineByCategory()!!
        shadowOf(d.listView).performItemClick(0); idle()
        val made = Store.edits(false).single { it.name == "goals" }
        assertEquals("from both videos, by video name", listOf(ref(0).key, ref(1).key), made.parts.map { it.video.key })
        assertEquals(TimelineActivity::class.java.name, shadowOf(clips).nextStartedActivity.component?.className)
    }

    @Test fun videosPickedForTheirMainPartAreGoneThroughOneAfterAnother() {
        MainBatch.stop()
        val first = MainBatch.start(listOf(ref(0), ref(1)), private = false)!!
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(first))))
        idle()
        val t = a.tiles.single()
        a.onVideoReady(t); idle()
        assertTrue(treeText(a.window.decorView).contains("Video 1 of 2"))
        named(a, "clip:mainKeep")!!.performClick(); idle()
        assertEquals("on to the second", ref(1).key, t.ref!!.key)
        a.onVideoReady(t); idle()
        assertTrue(treeText(a.window.decorView).contains("Video 2 of 2"))
        named(a, "clip:mainSkip")!!.performClick(); idle()
        assertTrue("done", !MainBatch.active && !a.clipToolsShowing())
        assertEquals(ClipNames.MAIN, Store.clips(ref(0).key).single().name)
        a.finish()
    }

    @Test fun aSeriesGetsTheSameTrimOnEveryVideo() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val d = panel.askSeriesTrim(listOf(ref(0), ref(1)))!!
        (d.window!!.decorView.findNamed("series:start") as android.widget.EditText).setText("45")
        (d.window!!.decorView.findNamed("series:end") as android.widget.EditText).setText("1:20")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val m0 = Store.clips(ref(0).key).single()
        assertEquals(ClipNames.MAIN, m0.name)
        assertEquals(45_000L to 100_000L, m0.start to m0.end) // 3:00 long, less 1:20
        assertEquals(45_000L to 160_000L, Store.clips(ref(1).key).single().let { it.start to it.end })
    }

    /** A stand-in for the PC vault program: the same protocol, holding [key]. What it stored, decrypted, by item tag. */
    private class FakePcVault(val key: ByteArray) {
        val versions = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ByteArray>>()
        val stored = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ByteArray>>()
        private val net = VaultCrypto.netKey(key)
        private val socket = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val base get() = "http://127.0.0.1:${socket.localPort}"
        fun stop() = socket.close()

        init {
            Thread {
                while (!socket.isClosed) {
                    val c = try { socket.accept() } catch (_: Exception) { break }
                    Thread { runCatching { c.use { serve(it) } } }.start()
                }
            }.start()
        }

        private fun line(i: java.io.InputStream): String {
            val b = java.io.ByteArrayOutputStream()
            while (true) { val x = i.read(); if (x < 0 || x == '\n'.code) break; if (x != '\r'.code) b.write(x) }
            return b.toString("ISO-8859-1")
        }

        private fun serve(c: java.net.Socket) {
            val i = java.io.BufferedInputStream(c.getInputStream())
            val (method, target) = line(i).split(' ').let { it[0] to it[1] }
            val headers = HashMap<String, String>()
            while (true) { val l = line(i); if (l.isEmpty()) break; headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim() }
            fun reply(code: Int, body: String = "") {
                val b = body.toByteArray()
                c.getOutputStream().apply { write("HTTP/1.1 $code X\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray()); if (method != "HEAD") write(b); flush() }
            }
            val path = target.substringBefore('?')
            when {
                path == "/vbv/1/hello" -> {
                    val nonce = VaultCrypto.unhex(target.substringAfter("nonce="))!!
                    reply(200, """{"name":"Test PC","proof":"${VaultCrypto.hex(VaultCrypto.hmac(net, "server".toByteArray(), nonce))}"}""")
                }
                path.startsWith("/vbv/1/item/") -> reply(if (stored.containsKey(path.substringAfterLast('/'))) 200 else 404)
                path.startsWith("/vbv/1/file/") && method == "PUT" -> {
                    val id = VaultCrypto.unhex(path.substringAfterLast('/'))!!
                    val item = headers["x-vbv-item"]!!; val time = headers["x-vbv-time"]!!
                    val want = VaultCrypto.hex(VaultCrypto.hmac(net, "put".toByteArray(), id, item.toByteArray(), time.toByteArray()))
                    val body = ByteArray(headers["content-length"]!!.toInt())
                    var n = 0
                    while (n < body.size) { val r = i.read(body, n, body.size - n); if (r < 0) break; n += r }
                    val plain = java.io.ByteArrayOutputStream()
                    val ok = want == headers["x-vbv-auth"] && n == body.size && runCatching {
                        val o = VaultCrypto.open(key, java.io.ByteArrayInputStream(body), plain)
                        val version = String(o.meta) to plain.toByteArray()
                        versions[path.substringAfterLast('/')] = version
                        stored[item] = version
                    }.isSuccess
                    if (ok) reply(201, """{"proof":"${VaultCrypto.hex(VaultCrypto.hmac(net, "stored".toByteArray(), id))}"}""") else reply(403, "{}")
                }
                else -> reply(404)
            }
        }
    }

    private fun privateFile(name: String, bytes: ByteArray): VideoRef {
        val f = File(app.filesDir, name).apply { writeBytes(bytes) }
        val v = VideoRef(android.net.Uri.fromFile(f).toString(), name, bytes.size.toLong(), durationMs = 60_000)
        Store.setPrivate(listOf(v), true)
        return v
    }

    @Test fun privateVideosAreSentEncryptedToThePcVaultOverTheNetwork() {
        val key = VaultCrypto.newKey()
        val pc = FakePcVault(key)
        try {
            val a = privateFile("Secret one.mp4", kotlin.random.Random(1).nextBytes(300_000))
            val b = privateFile("Secret two.mp4", kotlin.random.Random(2).nextBytes(VaultCrypto.CHUNK + 77))
            val public = VideoRef(a.uri, "Not private.mp4", 5, durationMs = 1_000)
            Store.setTags(a, listOf("keep"))
            assertEquals("Test PC", PcVaultExport.hello(pc.base, key))
            // A PC vault with another key is told apart before anything is sent.
            assertTrue(runCatching { PcVaultExport.hello(pc.base, VaultCrypto.newKey()) }.exceptionOrNull() is PcVaultExport.Refused)
            val job = PcVaultExport.start(app, listOf(a, public, b), key, base = pc.base)!!
            val until = System.currentTimeMillis() + 20_000
            while (!job.finished && System.currentTimeMillis() < until) idle(2)
            assertTrue("done: ${job.failed}", job.finished && job.failed.isEmpty())
            assertEquals(2, job.sent)
            assertEquals("one that isn't private never leaves this way", 1, job.skipped)
            val gotA = pc.stored[PcVaultExport.itemTag(VaultCrypto.netKey(key), a)]!!
            assertTrue(gotA.first.contains("Secret one.mp4") && gotA.first.contains("keep"))
            assertTrue(gotA.second.contentEquals(File(android.net.Uri.parse(a.uri).path!!).readBytes()))
            assertEquals(VaultCrypto.CHUNK + 77, pc.stored[PcVaultExport.itemTag(VaultCrypto.netKey(key), b)]!!.second.size)
            val firstReceipt = app.getSharedPreferences("pcvault", android.content.Context.MODE_PRIVATE)
                .getString("lastSent_" + VaultCrypto.fingerprint(key), null)!!
            Privacy.unlock()
            assertEquals(b, PcVaultExport.lastSource(app, key, pc.base, firstReceipt))
            assertEquals(null, PcVaultExport.lastSource(app, key, "http://other:8788", firstReceipt))
            Privacy.unlock(decoy = true)
            assertEquals(null, PcVaultExport.lastSource(app, key, pc.base, firstReceipt))
            Privacy.unlock()
            // The v1 name/size tag stays the same for revised metadata or changed bytes.
            // Both have to reach the receiver before it can report verified storage.
            Store.setTags(a, listOf("revised"))
            val newClip = Store.addClip(a, 500, 800, 2, 4, null)
            val changedBytes = kotlin.random.Random(3).nextBytes(a.size.toInt())
            val otherPath = File(app.cacheDir, a.name).apply { writeBytes(changedBytes) }
            val sameNameAndSize = a.copy(uri = android.net.Uri.fromFile(otherPath).toString())
            PcVaultExport.resetForTest()
            val again = PcVaultExport.start(app, listOf(a, sameNameAndSize), key, base = pc.base)!!
            val secondDeadline = System.currentTimeMillis() + 20_000
            while (!again.finished && System.currentTimeMillis() < secondDeadline) idle(2)
            assertTrue("second upload finished", again.finished)
            assertEquals(2 to 0, again.sent to again.skipped)
            assertEquals(0, again.remaining)
            val sentId = app.getSharedPreferences("pcvault", android.content.Context.MODE_PRIVATE)
                .getString("lastSent_" + VaultCrypto.fingerprint(key), null)!!
            val other = pc.versions[sentId]!!
            assertTrue(other.second.contentEquals(changedBytes))
            assertFalse("no annotations inherited from a different URI", other.first.contains("revised"))
            val updated = pc.versions.values.single { it.first.contains("revised") && it.second.contentEquals(gotA.second) }
            val clip = org.json.JSONObject(updated.first).getJSONArray("clips").getJSONObject(0)
            assertEquals(newClip.id, clip.getString("id"))
            assertEquals(2, clip.getInt("repeat"))
            assertEquals(4, clip.getInt("rating"))
            Privacy.unlock()
            assertEquals("an ambiguous same-name Store record cannot supply another video's clips", null,
                PcVaultExport.lastSource(app, key, pc.base, sentId))
        } finally {
            pc.stop()
            PcVaultExport.resetForTest()
        }
        assertEquals("http://192.168.1.20:8788", PcVaultExport.base(" 192.168.1.20 "))
        assertEquals("http://pc.local:9000", PcVaultExport.base("http://pc.local:9000/"))
        assertEquals(null, PcVaultExport.base("not an address"))
    }

    @Test fun pcVaultSelectionSurvivesRecreationWithoutPuttingPrivateItemsInTheIntent() {
        val refs = (0..420).map { n -> VideoRef("file:///private/$n.mp4", "$n.mp4", n.toLong()) }
        val intent = PcVaultActivity.intent(app, refs)
        assertEquals(setOf(PcVaultActivity.EXTRA_SELECTION), intent.extras!!.keySet())
        val id = intent.getStringExtra(PcVaultActivity.EXTRA_SELECTION)!!
        val selections = PcVaultSelection
        try {
            assertEquals(refs, selections.read(app, id))
            assertEquals(refs, selections.read(app, id))
            val second = selections.write(app, refs.takeLast(2))
            try {
                assertEquals(refs.takeLast(2), selections.read(app, second))
                assertEquals(refs.size, selections.read(app, id).size)
            } finally {
                selections.discard(app, second)
            }
        } finally {
            selections.discard(app, id)
        }
        assertTrue(runCatching { selections.read(app, id) }.isFailure)
    }

    @Test fun networkVideosComeFromMediaServersAndSharedFoldersAndPlayThroughTheBridge() {
        // The computer's tests have no Android Keystore: the password is kept as it is here.
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        // Never the real network here: what the screen reads comes from stand-ins.
        val (browser, discoverer, serverBrowser) = Triple(Shares.browser, Shares.discoverer, Shares.serverBrowser)
        Shares.browser = { _, _, _ -> emptyList() }
        Shares.discoverer = { _ -> emptyList() }
        Shares.serverBrowser = { _, _ -> emptyList() }
        try {
            assertTrue("help explains it", Help.topic("network") != null)
            val a = open(Robolectric.buildActivity(NetActivity::class.java, NetActivity.intent(app)))
            idle()
            assertEquals("home", a.placeForTest())
            assertTrue(named(a, "net:look") != null && named(a, "net:add") != null)
            // ＋ A shared folder: typed as Windows shows it, with a DOMAIN\user sign-in.
            val d = a.editShare(null); idle()
            (d.window!!.decorView.findNamed("net:address") as android.widget.EditText).setText("\\\\127.0.0.1\\Videos\\Films")
            (d.window!!.decorView.findNamed("net:user") as android.widget.EditText).setText("HOME\\bob")
            (d.window!!.decorView.findNamed("net:password") as android.widget.EditText).setText("pw")
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            val s = Shares.list(app).single()
            assertEquals(listOf("127.0.0.1", "Videos", "Films", "bob", "HOME"), listOf(s.host, s.share, s.path, s.user, s.domain))
            assertEquals("Videos", s.name)
            assertTrue("the password is kept locked", app.getSharedPreferences("netshares", 0).contains("pw:${s.id}"))
            // Its folder: folders first, then videos; long-press picks several to play together.
            a.showFolderForTest(s, "", listOf(
                Shares.Entry("2024", "2024", isFolder = true),
                Shares.Entry("Trip.mp4", "Trip.mp4", isFolder = false, size = 1000),
                Shares.Entry("Beach.mkv", "Beach.mkv", isFolder = false, size = 2000),
            )); idle()
            assertTrue(treeText(a.window.decorView).contains("Trip.mp4") && treeText(a.window.decorView).contains("2024"))
            named(a, "net:video0")!!.performLongClick(); idle()
            assertTrue("picked", named(a, "net:playpicked") != null)
            // A shared-folder video plays through the bridge on this phone, with a secret in its link.
            val ref = Shares.ref(app, s, Shares.Entry("Trip.mp4", "Trip.mp4", isFolder = false, size = 1000))
            val port = Shares.bridge(app).port
            assertTrue(ref.uri, ref.isRemote && ref.uri.startsWith("http://127.0.0.1:$port/net/") && ref.uri.endsWith("/${s.id}/Trip.mp4"))
            assertEquals("🗂 Videos", ref.folder)
            assertFalse("not a PC link to renew", PcBrowser.stale(app, ref))
            // 🔌 Saved with a clip, then the bridge had to take another port: the saved link follows it.
            Store.addClip(ref, 1_000, 5_000, 1, 0, null)
            Shares.moveLinks(port, port + 1)
            assertEquals(ref.uri.replace(":$port/", ":${port + 1}/"), Store.get(ref.key)!!.ref.uri)
            assertEquals(1, Store.clips(ref.key).size)
            // 📡 A media server's video plays from its own link.
            val server = Dlna.Server("Living room NAS", "http://192.168.1.20:8200/ctl/ContentDir", "http://192.168.1.20:8200/rootDesc.xml")
            a.showServerForTest(server, listOf(
                Dlna.Entry("64$1", "Films", isFolder = true, children = 3),
                Dlna.Entry("64$2", "Beach day", isFolder = false, url = "http://192.168.1.20:8200/MediaItems/22.mp4", durationMs = 62_500, size = 1_048_576, width = 1920, height = 1080),
            )); idle()
            assertTrue(treeText(a.window.decorView).contains("Beach day") && treeText(a.window.decorView).contains("1080p"))
            assertNull("a shared folder still opening doesn't say so over the media server", named(a, "net:busy"))
            named(a, "net:video0")!!.performClick(); idle()
            val started = shadowOf(a).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, started?.component?.className)
            shot(a, "69-network-videos")
            // 🗑 Removed: the share and its password go.
            Shares.remove(app, s.id)
            assertTrue(Shares.list(app).isEmpty() && !app.getSharedPreferences("netshares", 0).contains("pw:${s.id}"))
            a.finish()
        } finally {
            VaultKey.wrap = VaultKey.Keystore
            Shares.browser = browser; Shares.discoverer = discoverer; Shares.serverBrowser = serverBrowser
        }
    }

    @Test fun thePcVaultKeyIsMadeBackedUpAsWordsAndRestored() {
        // The computer's tests have no Android Keystore: the key is kept as it is here.
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        VaultKey.forget(app)
        Privacy.setPin("2468"); Privacy.open("2468")
        val v = privateFile("Vault.mp4", ByteArray(1000))
        val a = open(Robolectric.buildActivity(PcVaultActivity::class.java, PcVaultActivity.intent(app, listOf(v))))
        idle()
        assertTrue("no key yet", named(a, "pcv:make") != null && named(a, "pcv:wifi") == null)
        assertTrue(VaultKey.set(app, VaultCrypto.newKey()))
        val key = VaultKey.get(app)!!
        a.finish()
        val b = open(Robolectric.buildActivity(PcVaultActivity::class.java, PcVaultActivity.intent(app, listOf(v))))
        idle()
        assertTrue(treeText(b.window.decorView).contains("Key ${VaultCrypto.fingerprint(key)}") && treeText(b.window.decorView).contains("not backed up"))
        assertTrue("the picked video can be sent", named(b, "pcv:wifi") != null && named(b, "pcv:folder") != null)
        named(b, "pcv:words")!!.performClick(); idle()
        val words = VaultCrypto.toWords(key)
        val shown = (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
        assertTrue(treeText(shown.window!!.decorView).contains("1. ${words[0]}"))
        assertFalse("viewing the words does not verify recovery", VaultKey.backedUp(app))
        // Another phone: the words bring the same key back.
        VaultKey.forget(app)
        assertTrue(key.contentEquals(VaultCrypto.fromWords(words.joinToString(" "))!!))
        b.finish()
        VaultKey.forget(app)
        VaultKey.wrap = VaultKey.Keystore
        Privacy.lock()
    }

    /** A stand-in for Video Browser on the PC: sign-in, one library, play links with a new token each time. */
    private class FakeVideoBrowser(val files: Map<String, ByteArray>) {
        private val socket = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val address get() = "127.0.0.1:${socket.localPort}"
        @Volatile var links = 0
        @Volatile var signedIn = true
        /** 🔒 The PC's private mode: everything but the PIN question waits until "4321" is entered. */
        @Volatile var pinOn = false
        @Volatile var locks = 0
        fun stop() = socket.close()

        init {
            Thread {
                while (!socket.isClosed) {
                    val c = try { socket.accept() } catch (_: Exception) { break }
                    Thread { runCatching { c.use { serve(it) } } }.start()
                }
            }.start()
        }

        private fun line(i: java.io.InputStream): String {
            val b = java.io.ByteArrayOutputStream()
            while (true) { val x = i.read(); if (x < 0 || x == '\n'.code) break; if (x != '\r'.code) b.write(x) }
            return b.toString("UTF-8")
        }

        private fun serve(c: java.net.Socket) {
            val i = java.io.BufferedInputStream(c.getInputStream())
            val (method, target) = line(i).split(' ').let { it[0] to it[1] }
            val h = HashMap<String, String>()
            while (true) { val l = line(i); if (l.isEmpty()) break; h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim() }
            val body = ByteArray(h["content-length"]?.toIntOrNull() ?: 0).also { var n = 0; while (n < it.size) { val r = i.read(it, n, it.size - n); if (r < 0) break; n += r } }
            fun reply(code: Int, type: String, bytes: ByteArray, extra: String = "") {
                c.getOutputStream().apply { write("HTTP/1.1 $code X\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n${extra}Connection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            }
            fun json(code: Int, o: org.json.JSONObject, extra: String = "") = reply(code, "application/json", o.toString().toByteArray(), extra)
            val path = java.net.URLDecoder.decode(target.substringBefore('?'), "UTF-8")
            val ok = signedIn && h["cookie"]?.contains("vb_session=abc") == true
            val open = !pinOn || h["cookie"]?.contains("vb_open=open1") == true
            when {
                ok && method == "POST" && path == "/api/appunlock" -> {
                    if (org.json.JSONObject(String(body)).optString("pin") == "4321") json(200, org.json.JSONObject().put("ok", true), "Set-Cookie: vb_open=open1; Path=/; HttpOnly\r\n")
                    else json(403, org.json.JSONObject().put("error", "Wrong PIN."))
                }
                ok && method == "POST" && path == "/api/applock" -> { locks++; json(200, org.json.JSONObject().put("ok", true)) }
                ok && !open && path == "/api/config" -> json(200, org.json.JSONObject().put("locked", true))
                ok && !open && path.startsWith("/api/") -> json(423, org.json.JSONObject().put("error", "Locked: enter your PIN.").put("locked", true))
                method == "POST" && path == "/api/login" -> {
                    val o = org.json.JSONObject(String(body))
                    if (o.optString("user") == "robert" && o.optString("password") == "pw") { signedIn = true; json(200, org.json.JSONObject().put("ok", true), "Set-Cookie: vb_session=abc; Path=/; HttpOnly\r\n") }
                    else json(401, org.json.JSONObject().put("error", "Wrong name or password"))
                }
                path.startsWith("/api/") && !ok -> json(401, org.json.JSONObject().put("error", "Sign in"))
                path == "/api/config" -> json(200, org.json.JSONObject().put("libraries", org.json.JSONArray().put(org.json.JSONObject().put("id", "lib1").put("name", "Films"))))
                path == "/api/list" -> json(200, org.json.JSONObject().put("items", org.json.JSONArray().apply {
                    if (target.contains("lib=lib1")) files.keys.forEach { p -> put(org.json.JSONObject().put("name", p.substringAfterLast('\\')).put("path", p).put("folder", "Videos").put("duration", 120.0).put("height", 720)) }
                }))
                method == "POST" && path == "/api/playlink" -> {
                    links++
                    json(200, org.json.JSONObject().put("path", "/media/tok$links/" + org.json.JSONObject(String(body)).getString("path").substringAfterLast('\\')))
                }
                path.startsWith("/media/") -> {
                    val bytes = files.entries.firstOrNull { it.key.endsWith("\\" + path.substringAfterLast('/')) }?.value
                    if (bytes == null) reply(404, "text/plain", ByteArray(0))
                    else if (h["range"] != null) reply(206, "video/mp4", bytes.copyOfRange(0, 1), "Content-Range: bytes 0-0/${bytes.size}\r\n")
                    else reply(200, "video/mp4", bytes)
                }
                else -> reply(404, "text/plain", ByteArray(0))
            }
        }
    }

    @Test fun thePcsVideosAreBrowsedPlayedAndKeepTheirClipsAcrossNewLinks() {
        val pc = FakeVideoBrowser(mapOf("D:\\Films\\Holiday in Rome.mp4" to ByteArray(5_000), "D:\\Films\\Wedding.mp4" to ByteArray(7_000)))
        try {
            PcBrowser.resetForTest(app)
            assertEquals("http://192.168.1.10:8787", PcBrowser.normalizeServer(" 192.168.1.10/ "))
            assertEquals("http://pc:9000", PcBrowser.normalizeServer("pc:9000"))
            // A wrong password is refused, with the PC's own words.
            val refused = runCatching { PcBrowser.signIn(app, pc.address, "robert", "nope") }.exceptionOrNull()
            assertTrue("$refused", refused?.message?.contains("Wrong name") == true)
            assertTrue(!PcBrowser.isSignedIn(app))
            PcBrowser.signIn(app, pc.address, "robert", "pw")
            val a = open(Robolectric.buildActivity(PcActivity::class.java))
            val until = System.currentTimeMillis() + 15_000
            while ((a.itemsForTest() == null || a.busyForTest() != null) && System.currentTimeMillis() < until) idle(2)
            assertEquals(listOf("Holiday in Rome.mp4", "Wedding.mp4"), a.itemsForTest()!!.map { it.name }.sorted())
            assertTrue(treeText(a.window.decorView).contains("Films") && treeText(a.window.decorView).contains("Wedding.mp4"))
            // 🔎 Search narrows the list.
            (named(a, "pc:search") as android.widget.EditText).setText("rome"); idle()
            assertTrue(treeText(a.window.decorView).contains("Holiday in Rome.mp4") && !treeText(a.window.decorView).contains("Wedding.mp4"))
            // A PC video as VB Player plays it: a link, its real size, its length.
            val item = a.itemsForTest()!!.first { it.name.startsWith("Holiday") }
            val first = PcBrowser.toRef(app, item)
            assertTrue("$first", first.isRemote && first.uri.contains("/media/tok1/") && first.size == 5_000L && first.durationMs == 120_000L)
            // ✂ A clip saved for it follows a new link to the same video.
            Store.addClip(first, 10_000, 20_000, 1, 0, null)
            val second = PcBrowser.toRef(app, item)
            assertTrue(second.uri != first.uri && second.key == first.key)
            assertEquals(second.uri, Store.get(first.key)!!.ref.uri)
            assertEquals(1, Store.clips(second.key).size)
            // Played again later from the library: a fresh link is asked for by its remembered path.
            assertTrue(PcBrowser.knows(app, second) && !PcBrowser.stale(app, second))
            assertTrue("old enough to have run out", PcBrowser.stale(app, second, now = System.currentTimeMillis() + PcBrowser.LINK_MAX_AGE_MS + 1))
            val third = PcBrowser.fresh(app, second)
            assertTrue(third.uri.contains("/media/tok3/") && Store.get(first.key)!!.ref.uri == third.uri)
            // ⏳ Hours later its link has run out: a clip of it, a loop of its clips and an edit of it all get a new link before the player opens.
            val clip = Store.clips(third.key).single()
            val edit = Store.saveEdit(Edit(Store.newEditId(), "PC cut", listOf(EditPart(third, 0, 30_000))))
            assertTrue("fresh links are left alone", !PcLinks.needed(a, PlayerActivity.intent(app, listOf(third))))
            PcBrowser.ageForTest(app, third, PcBrowser.LINK_MAX_AGE_MS + 60_000)
            assertTrue(PcLinks.needed(a, PlayerActivity.clipIntent(app, ClipRef(third, clip), 1)))
            assertTrue(PcLinks.needed(a, PlayerActivity.loopIntent(app, listOf(third))))
            assertTrue(PcLinks.needed(a, PlayerActivity.editIntent(app, edit.id)))
            // ⬇ A saving job that waited: its PC video gets a fresh link before it's made.
            val renewed = PcLinks.renewParts(app, edit.parts)
            assertTrue("renewed for the job", renewed.single().video.uri.contains("/media/tok4/") && renewed.single().video.key == third.key)
            // A second job that waited with the same old link: the one just fetched is used (the PC isn't asked again).
            assertTrue("an older link than the newest is out of date", PcBrowser.stale(app, third))
            assertEquals(renewed.single().video.uri, PcBrowser.latest(app, third).uri)
            assertEquals(renewed.single().video.uri, PcLinks.renewParts(app, listOf(EditPart(third, 0, 5_000))).single().video.uri)
            idle()
            assertEquals("what was saved follows it", renewed.single().video.uri, Store.get(third.key)!!.ref.uri)
            PcBrowser.ageForTest(app, third, PcBrowser.LINK_MAX_AGE_MS + 60_000)
            assertTrue("other screens' launches are not touched", !PcLinks.needed(a, Intent(app, SettingsActivity::class.java)))
            var launched: Intent? = null
            PcLinks.renewThen(a, PlayerActivity.editIntent(app, edit.id)) { launched = it }
            val wait = System.currentTimeMillis() + 10_000
            while (launched == null && System.currentTimeMillis() < wait) idle(2)
            val fourth = Store.get(third.key)!!.ref
            assertTrue("a new link", launched != null && fourth.uri != third.uri && fourth.uri.contains("/media/tok5/"))
            assertEquals("the edit plays the new link", fourth.uri, Store.edit(edit.id)!!.parts.single().video.uri)
            assertTrue(!PcLinks.needed(a, PlayerActivity.editIntent(app, edit.id)))
            Store.deleteEdit(edit.id)
            // 🔒 Hidden in VB Player: it has no row here any more (and comes back when unhidden).
            (named(a, "pc:search") as android.widget.EditText).setText(""); idle()
            assertTrue(treeText(a.window.decorView).contains("Holiday in Rome.mp4"))
            Store.setPrivate(listOf(Store.get(third.key)!!.ref), true); idle()
            assertTrue(!treeText(a.window.decorView).contains("Holiday in Rome.mp4") && treeText(a.window.decorView).contains("Wedding.mp4"))
            Store.setPrivate(listOf(Store.get(third.key)!!.ref), false); idle()
            assertTrue(treeText(a.window.decorView).contains("Holiday in Rome.mp4"))
            // 🔒 The PC's own private mode: its PIN first (a wrong one says so), then the libraries; 🔒 Lock locks it again.
            pc.pinOn = true
            assertTrue(runCatching { PcBrowser.libraries(app) }.exceptionOrNull() is PcBrowser.PinNeeded)
            assertTrue(runCatching { PcBrowser.list(app, "lib=lib1") }.exceptionOrNull() is PcBrowser.PinNeeded)
            assertTrue(runCatching { PcBrowser.unlock(app, "1111") }.exceptionOrNull()!!.message!!.contains("Wrong PIN"))
            PcBrowser.unlock(app, "4321")
            assertTrue(PcBrowser.pcUnlocked() && PcBrowser.libraries(app).any { it.name == "Films" })
            PcBrowser.lockPc(app)
            assertTrue(!PcBrowser.pcUnlocked() && pc.locks == 1)
            assertTrue(runCatching { PcBrowser.libraries(app) }.exceptionOrNull() is PcBrowser.PinNeeded)
            // On the screen: the PIN question, then the list.
            val b = open(Robolectric.buildActivity(PcActivity::class.java))
            val w = System.currentTimeMillis() + 10_000
            while (named(b, "pc:retry") == null && System.currentTimeMillis() < w) idle(2)
            val pinBox = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            (pinBox.window!!.decorView.findNamed("pc:pin") as android.widget.EditText).setText("4321")
            pinBox.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            while ((b.itemsForTest() == null || b.busyForTest() != null) && System.currentTimeMillis() < w + 10_000) idle(2)
            assertEquals(2, b.itemsForTest()!!.size)
            assertTrue(named(b, "pc:lock") != null)
            b.finish()
            pc.pinOn = false
            // The sign-in run out on the PC: asked for again.
            pc.signedIn = false
            assertTrue(runCatching { PcBrowser.libraries(app) }.exceptionOrNull() is PcBrowser.SignInNeeded)
            assertTrue(!PcBrowser.isSignedIn(app))
            a.finish()
        } finally {
            pc.stop()
            PcBrowser.resetForTest(app)
        }
    }

    @Test fun wrongPinsAreNotedAndShownWhenThePrivateAreaReallyOpens() {
        Privacy.setPin("2468")
        Prefs.wrongPinTimes = emptyList(); Prefs.wrongPinSeen = 0
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        PinDialogs.askPin(home) {}; idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().first().setText("1111")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(1, Prefs.wrongPinTimes.size)
        // The owner is told the next time it really opens; once.
        Privacy.open("2468")
        val p = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        assertTrue(treeText((ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).window!!.decorView).contains("Wrong PIN tried 1 time"))
        assertTrue(Prefs.wrongPinSeen > 0 && Prefs.wrongPinTimes.none { it > Prefs.wrongPinSeen })
        p.finish(); home.finish()
        Privacy.lock()
        Prefs.wrongPinTimes = emptyList(); Prefs.wrongPinSeen = 0
    }

    @Test fun videosCanBeTaggedFoundByTagClipNameAndSmartLists() {
        grant()
        val c = Store.addClip(ref(2), 1_000, 5_000, 1, 0, null)
        Store.updateClip(ref(2).key, c.copy(name = "Winning goal"))
        Store.addLog(ref(3), "✂ Trimmed to 0:10–2:00")
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        // 🏷 Two videos tagged together: a chip for the tag, showing just those.
        val d = panel.askTags(listOf(ref(0), ref(1)))!!
        (findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().first()).setText("Holiday")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(listOf("holiday"), Store.tags(ref(1).key))
        panel.chooseForTest("tag:holiday"); idle()
        assertEquals(setOf(ref(0).key, ref(1).key), panel.shownForTest().map { it.key }.toSet())
        // 🧠 The library's own lists.
        panel.chooseForTest("smart:clips"); idle()
        assertEquals(listOf(ref(2).key), panel.shownForTest().map { it.key })
        panel.chooseForTest("smart:changed"); idle()
        assertEquals(listOf(ref(3).key), panel.shownForTest().map { it.key })
        // 🔎 Search finds a video by a clip's name, or by its tag.
        panel.chooseForTest("all"); idle()
        panel.searchForTest("winning"); idle()
        assertEquals(listOf(ref(2).key), panel.shownForTest().map { it.key })
        panel.searchForTest("holiday"); idle()
        assertEquals(2, panel.shownForTest().size)
        home.finish()
    }

    @Test fun aVideoOpensAtItsOwnSpeedAndOffersToSkipItsIntro() {
        Store.setSpeed(ref(0), 1.5f)
        val c = Store.addClip(ref(0), 30_000, 170_000, 1, 0, null)
        Store.updateClip(ref(0).key, c.copy(name = ClipNames.MAIN))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        a.onVideoReady(t); idle()
        assertEquals(1.5f, t.player.playbackParameters.speed)
        val offer = named(a, "tile:offer") as android.widget.TextView
        assertTrue(offer.text.toString().contains("Skip intro"))
        offer.performClick(); idle()
        assertTrue("taken: gone", offer.visibility != View.VISIBLE)
        a.finish()
    }

    @Test fun aSeriesCanBeReallyTrimmedEachFileReplacingItsOriginal() {
        grant()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val d = panel.askSeriesTrim(listOf(ref(0), ref(1)))!!
        (d.window!!.decorView.findNamed("series:start") as android.widget.EditText).setText("45")
        (d.window!!.decorView.findNamed("series:forgood") as android.widget.CheckBox).isChecked = true
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val jobs = Exports.waitingJobs() + listOfNotNull(Exports.current)
        assertEquals(listOf(45_000L to 180_000L, 45_000L to 240_000L), jobs.map { it.source!!.single().let { p -> p.start to p.end } })
        assertTrue(jobs.all { it.made == Exports.Made.TRIM && it.editId in Exports.autoReplace })
        assertTrue("no clips made instead", Store.clips(ref(0).key).isEmpty())
        jobs.forEach { Exports.cancel(home, it.editId) }
        Exports.autoReplace.clear()
        home.finish()
    }

    @Test fun aVideoBeingTrimmedSaysSoOnItsTile() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val j = Exports.startFile(app, Exports.Made.TRIM, "T", ref(0), listOf(EditPart(ref(0), 5_000, 60_000)), replace = true)
        idle()
        val note = named(a, "tile:job") as android.widget.TextView
        assertTrue(note.text.toString(), note.visibility == View.VISIBLE && note.text.startsWith("✂"))
        Exports.cancel(a, j.editId); Exports.changed(); idle()
        assertTrue(note.visibility != View.VISIBLE)
        Exports.autoReplace.clear()
        a.finish()
    }

    @Test fun aBatchVideoHiddenMeanwhileIsNeverOpenedInThePublicPlayer() {
        MainBatch.stop()
        val first = MainBatch.start(listOf(ref(0), ref(2), ref(1)), private = false)!!
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(first))))
        idle()
        val t = a.tiles.single()
        a.onVideoReady(t); idle()
        Store.setPrivate(listOf(ref(2)), true)
        named(a, "clip:mainSkip")!!.performClick(); idle()
        assertEquals("the hidden one is passed over", ref(1).key, t.ref!!.key)
        MainBatch.stop()
        a.finish()
    }

    @Test fun trimmingTheStartAndEndReallyTrimsTheFileAndReplacesTheOriginal() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // Match ref(0)'s duration with real video bytes. FakeMedia's default PNG thumbnail
        // otherwise becomes a 10-ms still image, so no minute-long removal can be valid.
        FakeMedia.dataOf[ref(0).mediaId] = requireNotNull(javaClass.getResourceAsStream("/fixtures/trim-three-minutes.mp4"))
            .use { it.readBytes() }
        fun jobs() = Exports.waitingJobs() + listOfNotNull(Exports.current)
        fun dialog() = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        for (attempt in 0 until 50) {
            if (t.player.duration == 180_000L) break
            idle(2)
        }
        assertEquals("the parsed video matches the three-minute source", 180_000L, t.player.duration)
        askWhereItStartsAndEnds(a)
        // A and B still the whole video: nothing to trim.
        named(a, "clip:mainTrim")!!.performClick(); idle()
        assertTrue(jobs().isEmpty())
        a.setClipMarksForTest(20_000, 180_000); idle()
        // Explained the first time; then the file is trimmed, to take the original's place.
        named(a, "clip:mainTrim")!!.performClick(); idle()
        dialog().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val trim = jobs().single { it.made == Exports.Made.TRIM }
        assertEquals(listOf(20_000L to 180_000L), trim.source!!.map { it.start to it.end })
        assertTrue("replaces the original by itself", trim.editId in Exports.autoReplace)
        assertEquals(ref(0).key, trim.original!!.key)
        assertTrue("not asked again", named(a, "clip:main") == null)
        jobs().forEach { Exports.cancel(a, it.editId) }
        // ✂ Remove: A–B out of the file (what's before and after it stays), or only skipped, as an edit.
        a.setClipMarksForTest(60_000, 90_000); idle()
        named(a, "clip:remove")!!.performClick(); idle()
        // Several stretches, taken out together as one new file; ↩ takes the last one back.
        a.setClipMarksForTest(120_000, 130_000); idle()
        named(a, "clip:remove")!!.performClick(); idle()
        a.setClipMarksForTest(150_000, 160_000); idle()
        named(a, "clip:remove")!!.performClick(); idle()
        named(a, "clip:removeUndo")!!.performClick(); idle()
        assertTrue(treeText(a.window.decorView).contains("2 parts to remove"))
        named(a, "clip:removeApply")!!.performClick(); idle()
        dialog().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val cut = jobs().single { it.made == Exports.Made.CUT }
        assertEquals(listOf(0L to 60_000L, 90_000L to 120_000L, 130_000L to 180_000L), cut.source!!.map { it.start to it.end })
        assertTrue("nothing left marked", named(a, "clip:removeApply")?.isShown != true)
        assertTrue(cut.editId in Exports.autoReplace)
        jobs().forEach { Exports.cancel(a, it.editId) }
        a.setClipMarksForTest(60_000, 90_000); idle()
        named(a, "clip:remove")!!.performClick(); idle()
        named(a, "clip:removeApply")!!.performClick(); idle()
        dialog().getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick(); idle()
        assertEquals(VideoTile.Mode.EDIT, t.mode)
        assertEquals(listOf(0L to 60_000L, 90_000L to 180_000L), t.edit!!.parts.map { it.start to it.end })
        assertTrue("the file is left alone", jobs().isEmpty())
        a.finish()
        Exports.autoReplace.clear()
    }

    @Test fun aTrimmedFileTakesItsOriginalsPlaceInThePlayerWhenItsSaved() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0)))))
        idle()
        val t = a.tiles.single()
        val madeFile = File(app.filesDir, "Trimmed.mp4").apply { writeBytes(ByteArray(64)) }
        val made = VideoRef(android.net.Uri.fromFile(madeFile).toString(), "Trimmed.mp4", 64, durationMs = 160_000)
        // A failed one leaves everything as it is.
        Exports.autoReplace += "file-bad"
        Exports.last = Exports.Done("file-bad", "Trimmed", false, null, "no room", original = ref(0), made = Exports.Made.TRIM)
        Exports.changed(); idle()
        assertEquals(ref(0).key, t.ref!!.key)
        assertTrue("file-bad" !in Exports.autoReplace && "file-bad" !in Exports.replaced)
        // 🎭 A private one, under the decoy PIN: left for a real session.
        Exports.autoReplace += "file-priv"
        Exports.last = Exports.Done("file-priv", "Trimmed", true, made, null, original = ref(0), made = Exports.Made.TRIM)
        Exports.changed(); idle()
        assertTrue("a public player leaves private ones alone", "file-priv" in Exports.autoReplace)
        Exports.autoReplace -= "file-priv"
        Exports.autoReplace += "file-ok"
        Exports.last = Exports.Done("file-ok", "Trimmed", false, made, null, original = ref(0), made = Exports.Made.TRIM, source = listOf(EditPart(ref(0), 20_000, 180_000)))
        Exports.changed(); idle()
        assertTrue("the tile plays the new file", t.ref!!.uri.startsWith("file:") && t.ref!!.size == 64L)
        assertEquals("which takes the original's name once it's gone", ref(0).name, t.ref!!.name)
        assertTrue("done once", "file-ok" in Exports.replaced && "file-ok" !in Exports.autoReplace)
        File(android.net.Uri.parse(t.ref!!.uri).path!!).delete()
        a.finish()
        madeFile.delete()
    }

    @Test fun freeUpSpaceListsWatchedVideosToTickAndDelete() {
        Store.addView(ref(2)); Store.savePosition(ref(2), ref(2).durationMs - 1_000, ref(2).durationMs)
        // Seen only as a clip loop: a view, no resume point, never finished.
        Store.addView(ref(7))
        Store.addView(ref(3)); Store.savePosition(ref(3), 30_000, ref(3).durationMs)
        val c = open(Robolectric.buildActivity(CleanupActivity::class.java))
        idle()
        c.setVideosForTest(listOf(ref(2), ref(3), ref(7))); idle()
        assertTrue("the finished one is listed", treeText(c.window.decorView).contains(ref(2).name))
        assertTrue("one stopped part-way isn't", !treeText(c.window.decorView).contains(ref(3).name))
        assertTrue("nor one only seen through its clips", !treeText(c.window.decorView).contains(ref(7).name))
        assertTrue(!named(c, "cleanup:delete")!!.isEnabled)
        named(c, "cleanup:tick0")!!.performClick(); idle()
        assertTrue((named(c, "cleanup:delete") as android.widget.TextView).text.toString().contains("Delete 1"))
        // 🐘 Biggest: every video, the biggest on top; the ticks start again.
        named(c, "cleanup:kind:BIGGEST")!!.performClick(); idle()
        assertEquals(ref(7).name, (named(c, "cleanup:name0") as android.widget.TextView).text.toString())
        assertTrue(!named(c, "cleanup:delete")!!.isEnabled)
        // Hidden from another screen: gone from here at once.
        Store.setPrivate(listOf(ref(7)), true); idle()
        assertTrue(!treeText(c.window.decorView).contains(ref(7).name))
        Store.setPrivate(listOf(ref(7)), false)
        c.finish()
    }

    @Test fun oneHandModePutsBackAndFavoriteInThePlayersBottomRow() {
        Prefs.oneHand = true
        val a = player(0)
        idle()
        assertTrue(named(a, "tile:backlow") != null)
        named(a, "tile:favlow")!!.performClick(); idle()
        assertTrue(Store.isFavorite(ref(0).key))
        Prefs.oneHand = false
        a.finish()
        val b = player(0)
        idle()
        assertTrue(named(b, "tile:backlow") == null)
        b.finish()
    }

    @Test fun oneHandModePutsTheLibrarysToolsUnderTheVideos() {
        Prefs.oneHand = true
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle()
        val menu = named(home, "lib:menu")!!
        val at = IntArray(2).also { menu.getLocationInWindow(it) }
        assertTrue("the tools are in the lower half", at[1] > home.window.decorView.height / 2)
        Prefs.oneHand = false
        home.finish()
    }

    @Test fun aVideoHiddenWhileShrinkIsOpenLeavesItsList() {
        val shrink = open(Robolectric.buildActivity(ShrinkActivity::class.java))
        idle()
        val big = ref(7)
        ShrinkActivity::class.java.getDeclaredField("videos").apply { isAccessible = true }.set(shrink, listOf(big, ref(6)))
        Store.setPrivate(listOf(ref(6)), false); idle()
        assertTrue(treeText(shrink.window.decorView).contains(big.name))
        // Hidden in VB Player only, from another screen: gone from here at once, and after coming back.
        Store.setPrivate(listOf(big), true); idle()
        assertTrue(!treeText(shrink.window.decorView).contains(big.name))
        MainBatch.stop()
        MainBatch.start(listOf(ref(0), ref(1)), private = false)
        val renamed = ref(1).copy(uri = ref(1).uri + "-r", name = "Renamed.mp4")
        Store.relocate(ref(1), renamed, private = false); idle()
        assertEquals("the batch follows a rename", "Renamed.mp4", MainBatch.next()!!.name)
        MainBatch.stop()
    }

    @Test fun theJobsTabShowsWhatsSavingWaitingAndDoneAndCancelsThem() {
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "Beach clips", listOf(EditPart(ref(0), 0, 5_000))))
        val e2 = Store.saveEdit(Edit(Store.newEditId(), "Concert best bits", listOf(EditPart(ref(1), 0, 5_000))))
        Store.setPrivate(listOf(ref(2)), true)
        val e3 = Store.saveEdit(Edit(Store.newEditId(), "Secret", listOf(EditPart(ref(2), 0, 5_000))))
        Privacy.unlock() // Accept the private job with access, then test the public Jobs screen after locking.
        Exports.start(app, e1); Exports.start(app, e2); Exports.start(app, e3)
        Privacy.lock()
        // The first is being made (as the service does), 40 % along.
        Exports.current = Exports.next()!!.also { it.progress = 40 }
        Exports.last = Exports.Done("old", "Lake sunset", false, ref(3), null)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        val t = treeText(jobs.window.decorView)
        assertTrue(t, t.contains("SAVING NOW") && t.contains("Beach clips") && t.contains("40 %") && t.contains("WAITING (2)") && t.contains("Concert best bits"))
        assertTrue("a private one shows without its name here", t.contains("🔒 A private video") && !t.contains("Secret"))
        assertTrue(t.contains("Lake sunset") && t.contains("Saved in Movies"))
        assertTrue("the tab counts them", t.contains("Jobs (3)"))
        shot(jobs, "68-jobs")
        // ✕ on a waiting one takes it off the list.
        named(jobs, "jobs:cancel1")!!.performClick(); idle()
        assertEquals(listOf("Secret"), Exports.waitingJobs().map { it.name })
        // ⏹ on the one being made asks, then tells the service to stop that attempt.
        named(jobs, "jobs:cancel0")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val sent = generateSequence { shadowOf(app).nextStartedService }.toList().last()
        assertEquals(ExportService.ACTION_CANCEL, sent.action)
        assertEquals(Exports.current!!.madeName, sent.getStringExtra(ExportService.EXTRA_JOB))
    }

    @Test fun framesFromPrivateVideosStayPrivateAndShowInPictures() {
        Privacy.setPin("2468")
        Privacy.unlock()
        // The private player offers 📷, kept private.
        val player = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        named(player, "tile:more")!!.performClick(); idle()
        assertTrue(player.morePanelLabels().toString(), player.morePanelLabels().any { it.startsWith("Save this frame (kept private)") })
        player.finish(); idle()
        // Saved in VB Player's own storage, not the gallery.
        val b = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val f = PrivatePictures.save(app, b, "Beach Day 0-12.jpg")
        assertTrue(f.canonicalPath.startsWith(VideoFiles.privateDir(app).canonicalPath))
        val pics = open(Robolectric.buildActivity(PicturesActivity::class.java))
        idle(20)
        val grid = named(pics, "pictures:grid") as androidx.recyclerview.widget.RecyclerView
        assertEquals(1, grid.adapter!!.itemCount)
        grid.getChildAt(0).performClick(); idle(20)
        assertEquals(View.VISIBLE, named(pics, "pictures:big")!!.visibility)
        shot(pics, "69-private-pictures")
        named(pics, "pictures:delete")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(PrivatePictures.list(app).isEmpty())
    }

    @Test fun theTimelineBuildsASequenceOfClipsInAnyOrderWithRepeats() {
        grant()
        val c0 = Store.addClip(ref(0), 10_000, 15_000, 1, 0, null)
        val c1 = Store.addClip(ref(1), 20_000, 24_000, 1, 0, null)
        val c2 = Store.addClip(ref(2), 30_000, 36_000, 1, 0, null)
        Store.updateClip(ref(2).key, c2.copy(name = "The goal"))
        val a = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        val shelf = named(a, "timeline:clips") as androidx.recyclerview.widget.RecyclerView
        assertEquals(3, shelf.adapter!!.itemCount)
        fun tapClip(video: VideoRef) {
            val i = a.shelfForTest().indexOfFirst { it.video.key == video.key }
            shelf.scrollToPosition(i); idle()
            shelf.findViewHolderForAdapterPosition(i)!!.itemView.performClick(); idle()
        }
        tapClip(ref(0)); tapClip(ref(1)); tapClip(ref(2))
        // + twice on the second: it plays three times in a row.
        named(a, "timeline:more1")!!.performClick(); idle()
        named(a, "timeline:more1")!!.performClick(); idle()
        // "The goal" first, the first clip out, and "The goal" again at the end.
        a.moveAndKeep(2, 0); idle()
        named(a, "timeline:drop1")!!.performClick(); idle()
        tapClip(ref(2))
        val blocks = a.blocksForTest()
        assertEquals(listOf(ref(2).key to 1, ref(1).key to 3, ref(2).key to 1), blocks.map { it.part.video.key to it.repeat })
        // Kept as an edit: its parts repeat, in that order (it shows in Edits too).
        val e = Store.edit(a.editIdForTest())!!
        assertEquals(listOf(ref(2).key, ref(1).key, ref(1).key, ref(1).key, ref(2).key), e.parts.map { it.video.key })
        assertEquals(c1.start, e.parts[1].start)
        val t = treeText(a.window.decorView)
        assertTrue(t, t.contains("The goal") && t.contains("×3") && t.contains("3 clips · 5 plays"))
        shot(a, "70-timeline")
        // ▶ plays it as an edit.
        named(a, "timeline:play")!!.performClick(); idle()
        val started = shadowOf(a).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, started.component?.className)
        assertEquals(e.id, started.getStringExtra(PlayerActivity.EXTRA_EDIT))
        // Opened again later: the same timeline, as it was left.
        val again = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        assertEquals(e.id, again.editIdForTest())
        assertEquals(blocks, again.blocksForTest())
        assertTrue(c0.id.isNotEmpty())
    }

    @Test fun aTimelineFadesBetweenClipsShowsItsWholeStripAndTrimsAClipInPlace() {
        grant()
        val c0 = Store.addClip(ref(0), 10_000, 15_000, 1, 0, null)
        val c1 = Store.addClip(ref(1), 20_000, 24_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        a.add(ClipRef(ref(0), c0)); a.add(ClipRef(ref(1), c1)); a.add(ClipRef(ref(0), c0)); idle()
        named(a, "timeline:more1")!!.performClick(); idle()
        // The strip: a picture for each play, as wide as it plays.
        val strip = named(a, "timeline:strip") as android.widget.LinearLayout
        assertEquals(4, strip.childCount)
        assertEquals(listOf(5_000f, 4_000f, 4_000f, 5_000f), (0 until 4).map { (strip.getChildAt(it).layoutParams as android.widget.LinearLayout.LayoutParams).weight })
        // A tap plays from there.
        strip.getChildAt(2).performClick(); idle()
        val started = shadowOf(a).nextStartedActivity
        assertEquals(a.editIdForTest(), started.getStringExtra(PlayerActivity.EXTRA_EDIT))
        assertEquals(9_000L, started.getLongExtra(PlayerActivity.EXTRA_EDIT_AT, -1))
        // 🌗 A quick fade between clips.
        named(a, "timeline:fade")!!.performClick(); idle()
        val f = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        f.listView.performItemClick(f.listView, 1, 1); idle()
        assertEquals(400L, Store.edit(a.editIdForTest())!!.fadeMs)
        assertTrue(treeText(a.window.decorView).contains("Fade: quick"))
        // ✂ The second clip trimmed: both its plays, and (ticked) the saved clip too.
        named(a, "timeline:trim1")!!.performClick(); idle()
        val t = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val bar = t.window!!.decorView.findNamed("trim:bar") as TrimBar
        assertEquals(20_000L to 24_000L, bar.a to bar.b)
        shot(a, "72-timeline-trim")
        bar.setMarks(21_000, 23_500, emptyList())
        (t.window!!.decorView.findNamed("trim:clip") as android.widget.CheckBox).isChecked = true
        t.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val e = Store.edit(a.editIdForTest())!!
        assertEquals(listOf(10_000L to 15_000L, 21_000L to 23_500L, 21_000L to 23_500L, 10_000L to 15_000L), e.parts.map { it.start to it.end })
        assertEquals("the saved clip too", 21_000L to 23_500L, Store.clips(ref(1).key).single { it.id == c1.id }.let { it.start to it.end })
        assertEquals("the fade stays", 400L, e.fadeMs)
        shot(a, "71-timeline-strip-fade")
        // The video file fades too: picture and sound, into and out of each part.
        val c = Exporter(app).composition(e, 1280 to 720)
        val items = c.sequences[0].editedMediaItems
        assertTrue(items.all { item -> item.effects.videoEffects.any { it is FadeMatrix } })
        assertTrue(items.all { item -> item.effects.audioProcessors.any { it is FadeSound } })
        val plain = Exporter(app).composition(e.copy(fadeMs = 0), 1280 to 720).sequences[0].editedMediaItems
        assertTrue(plain.none { item -> item.effects.videoEffects.any { it is FadeMatrix } })
    }

    @Test fun aPartsPreviewPlaysAtItsOwnSpeedAndVolume() {
        grant()
        val preview = ClipPreview(app)
        preview.playParts(listOf(EditPart(ref(0), 1_000, 5_000, speed = 2f, volume = 0.5f)))
        idle()
        assertEquals(1_000L to 5_000L, preview.a to preview.b)
        assertEquals(2f to 0f, preview.playingForTest())
        preview.muted = false
        assertEquals(2f to 0.5f, preview.playingForTest())
        // 🖼 A video shown turned a quarter and mirrored, and a part zoomed in on it: the preview gets
        // the export's own effects (the turn and mirror, then the crop), in that order.
        Store.setLook(ref(0), Look(turn = 90, mirror = true))
        val zoomed = EditPart(ref(0), 1_000, 5_000, zoom = Zoom(2f, 0.75f, 0.5f))
        val fx = preview.pictureEffects(zoomed)
        assertEquals(listOf("ScaleAndRotateTransformation", "ScaleAndRotateTransformation", "Crop"), fx.map { it.javaClass.simpleName })
        val crop = fx.last()
        preview.playParts(listOf(zoomed), ClipPreview.currentLooks(listOf(zoomed))); idle()
        assertTrue("${preview.shownLookForTest()}", preview.shownLookForTest()!!.contains("turn=90") && preview.shownLookForTest()!!.contains("x=0.75"))
        assertTrue("the crop the export makes", crop.javaClass.simpleName == "Crop")
        Store.setLook(ref(0), Look())
        preview.release()
    }

    @Test fun theTimelineLetsClipsBeWatchedBeforeAddingAndTrimmedWhileWatching() {
        grant()
        val c0 = Store.addClip(ref(0), 10_000, 15_000, 1, 0, null)
        val c1 = Store.addClip(ref(1), 20_000, 24_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        val shelf = named(a, "timeline:clips") as androidx.recyclerview.widget.RecyclerView
        // ▶ on a clip's picture plays it above, without adding it; ➕ there adds it.
        named(a, "timeline:look-clip1")!!.performClick(); idle()
        assertEquals(c1.id, (a.previewingForTest() as ClipRef).clip.id)
        assertTrue(a.blocksForTest().isEmpty())
        val box = named(a, "timeline:preview") as TimelineClipPreview
        assertTrue(box.isShown)
        assertEquals(20_000L to 24_000L, box.a to box.b)
        assertTrue(treeText(a.window.decorView).contains("➕ Add"))
        named(a, "timeline:preview-action")!!.performClick(); idle()
        assertEquals(listOf(ref(1).key), a.blocksForTest().map { it.part.video.key })
        shot(a, "73-timeline-preview")
        // A tap elsewhere on a tile still adds it straight away.
        shelf.findViewHolderForAdapterPosition(0)!!.itemView.performClick(); idle()
        assertEquals(listOf(ref(1).key, ref(0).key), a.blocksForTest().map { it.part.video.key })
        // A block's picture plays that block; ✂ there opens its trim.
        named(a, "timeline:look1")!!.performClick(); idle()
        assertEquals(1, a.previewingForTest())
        assertEquals(10_000L to 15_000L, box.a to box.b)
        named(a, "timeline:preview-close")!!.performClick(); idle()
        assertNull(a.previewingForTest())
        assertFalse(box.isShown)
        // ═ More room for the clips: kept for next time, and ⤢ gives them nearly all of it.
        a.setShelfShare(0.8f); idle()
        assertEquals(0.8f, Prefs.timelineShelf, 0.001f)
        named(a, "timeline:expand")!!.performClick(); idle()
        assertEquals(Prefs.TIMELINE_SHELF_MAX, (shelf.layoutParams as android.widget.LinearLayout.LayoutParams).weight, 0.001f)
        named(a, "timeline:expand")!!.performClick(); idle()
        assertEquals(0.75f, (shelf.layoutParams as android.widget.LinearLayout.LayoutParams).weight, 0.001f)
        // ✂ Trim shows the video: nudges move A and B by a tenth or a whole second, never past each other.
        named(a, "timeline:trim1")!!.performClick(); idle()
        val t = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val root = t.window!!.decorView
        assertNotNull(root.findNamed("trim:preview"))
        val bar = root.findNamed("trim:bar") as TrimBar
        root.findNamed("trim:a+")!!.performClick(); idle()
        root.findNamed("trim:b-1s")!!.performClick(); idle()
        assertEquals(10_100L to 14_000L, bar.a to bar.b)
        repeat(10) { root.findNamed("trim:b-1s")!!.performClick() }; idle()
        assertEquals("B stays after A", 10_100L + TimelineEditPlan.MIN_PART_MS, bar.b)
        root.findNamed("trim:play")!!.performClick(); idle()
        shot(a, "74-timeline-trim-preview")
        t.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertEquals(10_100L, a.blocksForTest()[1].part.start)
        assertTrue(c0.id.isNotEmpty())
    }

    @Test fun aClipTrimmedIntoTheOneBeforeItChangesItsOwnSavedClip() {
        grant()
        val c0 = Store.addClip(ref(0), 10_000, 15_000, 1, 0, null)
        val c1 = Store.addClip(ref(0), 20_000, 24_000, 1, 0, null)
        val c2 = Store.addClip(ref(1), 30_000, 34_000, 1, 0, null)
        val a = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        a.add(ClipRef(ref(0), c0)); a.add(ClipRef(ref(0), c1)); a.add(ClipRef(ref(1), c2)); idle()
        // The second trimmed to just what the first is: they join (one block, played twice).
        a.trimTo(1, 10_000, 15_000, clipToo = true); idle()
        assertEquals(listOf(ref(0).key to 2, ref(1).key to 1), a.blocksForTest().map { it.part.video.key to it.repeat })
        assertEquals("its own saved clip", 10_000L to 15_000L, Store.clips(ref(0).key).single { it.id == c1.id }.let { it.start to it.end })
        assertEquals("not the one after it", 30_000L to 34_000L, Store.clips(ref(1).key).single { it.id == c2.id }.let { it.start to it.end })
    }

    @Test fun aTimelineReopensRightAfterItsEditWasRemovedTurnedPrivateOrTheScreenRecreated() {
        grant()
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.addClip(ref(1), 2_000, 6_000, 1, 0, null)
        val e1 = Store.saveEdit(Edit(Store.newEditId(), "First", listOf(EditPart(ref(0), 1_000, 5_000))))
        val e2 = Store.saveEdit(Edit(Store.newEditId(), "Second", listOf(EditPart(ref(1), 2_000, 6_000))))
        // Opened from the Edits tab with the first, then switched to the second: turned, it stays on the second.
        val c = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, editId = e1.id))
        val a = open(c)
        idle(20)
        assertEquals(e1.id, a.editIdForTest())
        named(a, "timeline:menu")!!.performClick(); idle()
        val sheet = ShadowDialog.getLatestDialog().window!!.decorView
        val second = sheet.findNamed("sheet:100") as android.widget.TextView
        assertTrue(second.text.toString().contains("Second"))
        second.performClick(); idle()
        assertEquals(e2.id, a.editIdForTest())
        val saved = Bundle()
        c.saveInstanceState(saved).pause().stop().destroy()
        val again = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, editId = e1.id))
        controllers += again
        again.setup(saved); idle(20)
        assertEquals("the one it was showing", e2.id, again.get().editIdForTest())
        // Its edit removed meanwhile (its video deleted): back here, its clips aren't kept or saved back.
        again.pause().stop()
        Store.deleteEdit(e2.id)
        again.restart().start().resume(); idle(20)
        assertTrue(again.get().editIdForTest() != e2.id)
        assertTrue(Store.edit(e2.id) == null)
        // Its video hidden meanwhile: the main Timeline doesn't show it any more.
        val shown = again.get().editIdForTest()
        again.pause().stop()
        Store.setPrivate(listOf(Store.edit(shown)!!.parts.first().video), true)
        again.restart().start().resume(); idle(20)
        assertTrue(again.get().editIdForTest() != shown)
        assertTrue(again.get().blocksForTest().none { Store.isPrivate(it.part.video.key) })
    }

    @Test fun aJobWhoseVideoIsHiddenStopsShowingItsName() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Beach clips", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e)
        Store.setPrivate(listOf(ref(0)), true)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        val t = treeText(jobs.window.decorView)
        assertTrue(t, t.contains("🔒 A private video") && !t.contains("Beach clips"))
        assertTrue(Exports.job(e.id)!!.private)
    }

    @Test fun aRunningJobWhoseEditWasDeletedStillHidesItsNameOnceItsVideoIsHidden() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Beach clips", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e)
        // Being made, as the export service starts it: what it's made from stays with it.
        Exports.current = Exports.next()!!.also { it.parts = e.parts }
        // Its edit deleted: the export goes on.
        Store.deleteEdit(e.id)
        val jobs = open(Robolectric.buildActivity(JobsActivity::class.java, JobsActivity.intent(app)))
        idle()
        assertTrue(treeText(jobs.window.decorView).contains("Beach clips"))
        Store.setPrivate(listOf(ref(0)), true); idle()
        val t = treeText(jobs.window.decorView)
        assertTrue(t, t.contains("🔒 A private video") && !t.contains("Beach clips"))
        assertTrue(Exports.current!!.private)
    }

    @Test fun watchStatsAndTheDuplicateFinderFollowBlockScreenshotsEverywhere() {
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        Prefs.secureEverywhere = true
        for (c in listOf(Robolectric.buildActivity(StatsActivity::class.java), Robolectric.buildActivity(DuplicatesActivity::class.java))) {
            val a = open(c)
            idle()
            assertTrue(a.javaClass.simpleName, a.window.attributes.flags and secure != 0)
            // Turned off meanwhile: allowed again on return.
            c.pause(); Prefs.secureEverywhere = false; c.resume(); idle()
            assertTrue(a.javaClass.simpleName, a.window.attributes.flags and secure == 0)
            Prefs.secureEverywhere = true
            a.finish()
        }
        Prefs.secureEverywhere = false
    }

    @Test fun aPlayerComingBackFollowsTheScreenshotSettingAsItIsNow() {
        Prefs.secureEverywhere = false
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0))))
        val a = open(c)
        idle()
        assertTrue(a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0)
        c.pause(); Prefs.secureEverywhere = true; c.resume(); idle()
        assertTrue("blocked now", a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        Prefs.secureEverywhere = false
        a.finish()
    }

    @Test fun theLockTimerKeepsThePrivateAreaOpenForAWhileAfterLeaving() {
        Privacy.setPin("2468")
        // At once (as before): leaving locks it.
        Privacy.unlock()
        val c1 = Robolectric.buildActivity(PrivateActivity::class.java)
        open(c1); idle(20)
        c1.pause().stop(); idle()
        assertTrue(!Privacy.unlocked)
        // Five minutes: still open after leaving, until the five minutes are up.
        Prefs.lockAfterMs = 5 * 60_000L
        Privacy.unlock()
        val c2 = Robolectric.buildActivity(PrivateActivity::class.java)
        open(c2); idle(20)
        c2.pause().stop(); idle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(4))
        assertTrue("4 minutes later: still open", Privacy.unlocked)
        c2.restart().start().resume(); idle()
        assertTrue("back in it: still open, and the timer starts again", Privacy.unlocked && !c2.get().isFinishing)
        c2.pause().stop(); idle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(6))
        assertTrue("6 minutes away: locked", !Privacy.unlocked)
        // The screen turning off locks it at once, whatever the timer.
        Privacy.unlock()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
        assertTrue(!Privacy.unlocked)
        Prefs.lockAfterMs = 0
    }

    @Test fun leftForASystemScreenThePrivateAreaStaysOpenOnlyAWhile() {
        Privacy.setPin("2468")
        Privacy.unlock()
        val c = Robolectric.buildActivity(PrivateActivity::class.java)
        open(c); idle(20)
        // Off to the folder picker (or Android's settings): not locked on the way out…
        val guard = PrivateActivity::class.java.getDeclaredField("guard").apply { isAccessible = true }.get(c.get()) as Privacy.Guard
        guard.expectReturn()
        c.pause().stop(); idle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(1))
        assertTrue("a minute in the picker: still open", Privacy.unlocked)
        // …but Home from there and away for longer: locked, though the lock timer is "at once".
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3))
        assertTrue("away past the grace: locked", !Privacy.unlocked)
        c.restart().start(); idle()
        assertTrue("coming back closes it (the PIN again)", c.get().isFinishing)
    }

    @Test fun aSaveUnderWayStaysPrivateWhenItsVideoIsRenamedThenHidden() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Trip", listOf(EditPart(ref(0), 0, 5_000))))
        val job = Exports.Job(e.id, e.name, false)
        val parts = e.parts // as the save took them, before the rename
        // Renamed in the middle of the save (a new name: a new key), then hidden.
        val renamed = ref(0).copy(name = "Trip, renamed.mp4", uri = "file:///data/moved/Trip.mp4")
        Store.relocate(ref(0), renamed, private = false)
        assertTrue("not private yet", !Exports.stillPrivate(job, parts))
        Store.setPrivate(listOf(renamed), true)
        assertTrue("found through where it went", Exports.stillPrivate(job, parts))
        assertTrue(Store.isPrivateNow(ref(0)))
        assertTrue(!Store.isPrivateNow(ref(1)))
    }

    @Test fun videosPlayInSyncFollowingTheOneLastTouched() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Left.mp4", 600_000), longRef("Right.mp4", 600_000)))))
        idle()
        val (t0, t1) = a.tiles[0] to a.tiles[1]
        assertEquals("Play in sync (as they are now)", a.moreMenu(t0).find(45)?.label)
        a.onMoreItem(t0, 46, t0); idle()
        assertTrue("in sync", a.syncLeaderForTest() != null)
        // The second one touched leads: paused and moved on, the first follows.
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5f, 5f, 0)
        t1.dispatchTouchEvent(down); down.recycle()
        assertTrue(a.syncLeaderForTest() === t1)
        t1.player.playWhenReady = false
        t1.player.seekTo(30_000); idle(); tick(400); idle()
        assertTrue("paused too", !t0.player.playWhenReady)
        assertEquals(30_000.0, t0.player.currentPosition.toDouble(), 50.0)
        // Off again; with only one video left it ends by itself.
        a.onMoreItem(t0, 45, t0); idle()
        assertTrue(a.syncLeaderForTest() == null)
        a.onMoreItem(t0, 45, t0); idle()
        a.onClose(t1); idle(); tick(400); idle()
        assertTrue(a.syncLeaderForTest() == null)
        a.finish()
    }

    @Test fun aVideoHiddenWhileItPlaysInTheBackgroundIsClosedAtOnce() {
        Prefs.backgroundSound = true
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(ref(0), ref(1))))
        controllers += c
        val a = c.setup().get(); idle()
        a.tiles.forEach { it.player.playWhenReady = true }
        c.pause().stop(); idle()
        // Hidden from the library meanwhile: its tile goes now, not when the player comes back.
        Store.setPrivate(listOf(ref(0)), true); idle()
        assertEquals(listOf(ref(1).key), a.tiles.map { it.ref?.key })
        // The last one hidden too: the screen ends, and with it the session and its notification.
        Store.setPrivate(listOf(ref(1)), true); idle()
        assertTrue(a.isFinishing)
        Prefs.backgroundSound = false
    }

    @Test fun inSyncTheSpeedChosenStaysWhoeverLeads() {
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(longRef("Left.mp4", 600_000), longRef("Right.mp4", 600_000)))))
        idle()
        val (t0, t1) = a.tiles[0] to a.tiles[1]
        a.onMoreItem(t0, 46, t0); idle()
        // The follower is being nudged slower just as it's touched: it leads at the speed chosen.
        t1.setSpeed(0.92f); idle()
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5f, 5f, 0)
        t1.dispatchTouchEvent(down); down.recycle()
        // Let go at once (held, it would play fast until let go).
        val up = MotionEvent.obtain(0, 10, MotionEvent.ACTION_UP, 5f, 5f, 0)
        t1.dispatchTouchEvent(up); up.recycle()
        tick(600); idle()
        assertEquals(1f, a.syncSpeedForTest()!!, 0.001f)
        assertEquals(1f, t1.player.playbackParameters.speed, 0.001f)
        assertEquals(1f, t0.player.playbackParameters.speed, 0.001f)
        // A speed chosen on the leader is for all of them, and stays once sync ends.
        t1.setSpeed(1.5f); tick(600); idle()
        assertEquals(1.5f, a.syncSpeedForTest()!!, 0.001f)
        assertEquals(1.5f, t0.player.playbackParameters.speed, 0.001f)
        a.stopSync()
        assertEquals(listOf(1.5f, 1.5f), a.tiles.map { it.player.playbackParameters.speed })
        a.finish()
    }

    @Test fun aPlayingVideoRenamedToANewPlaceKeepsPlayingFromThere() {
        val old = longRef("Made.mp4", 600_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(old))))
        idle()
        val t = a.tiles[0]
        t.player.seekTo(42_000); idle()
        val now = old.copy(uri = android.net.Uri.fromFile(File(app.cacheDir, "missing-Renamed.mp4")).toString(), name = "Renamed.mp4")
        t.renamed(old, now); idle()
        assertEquals(now.uri, t.player.currentMediaItem?.localConfiguration?.uri?.toString())
        assertEquals(42_000.0, t.player.currentPosition.toDouble(), 50.0)
        assertEquals("Renamed.mp4", t.ref?.name)
        a.finish()
    }

    @Test fun whenThePhoneCantKeepUpTheVideosNotWatchedCanPause() {
        val refs = (0 until 3).map { longRef("V$it.mp4", 600_000) }
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, refs)))
        idle()
        a.tiles.forEach { it.player.playWhenReady = true }
        idle()
        // The decoders drop pictures, look after look.
        repeat(4) { a.tiles.forEach { it.dropForTest(30) }; tick(2_000); idle() }
        val bar = named(a, "player:struggle")
        assertTrue("asked", bar != null)
        assertTrue(treeText(bar!!), treeText(bar).contains("can't keep up with 3 videos"))
        shot(a, "84-player-struggling")
        named(a, "player:pauseothers")!!.performClick(); idle()
        assertEquals("only the one watched plays", 1, a.tiles.count { it.player.playWhenReady })
        assertTrue(named(a, "player:struggle") == null)
        a.finish()
        // In sync: pausing the others ends sync first (or sync would play them again with the leader).
        val s = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, refs)))
        idle()
        s.onMoreItem(s.tiles[0], 46, s.tiles[0]); idle()
        s.tiles.forEach { it.player.playWhenReady = true }
        repeat(4) { s.tiles.forEach { it.dropForTest(30) }; tick(2_000); idle() }
        named(s, "player:pauseothers")!!.performClick(); idle(); tick(1_000); idle()
        assertTrue("not in sync any more", s.syncLeaderForTest() == null)
        assertEquals("still only the one watched plays", 1, s.tiles.count { it.player.playWhenReady })
        s.finish()
        // Set to do it by itself: no question.
        Prefs.smartMulti = "pause"
        val b = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, refs)))
        idle()
        b.onMoreItem(b.tiles[0], 46, b.tiles[0]); idle()
        b.tiles.forEach { it.player.playWhenReady = true }
        repeat(4) { b.tiles.forEach { it.dropForTest(30) }; tick(2_000); idle() }
        tick(1_000); idle()
        assertTrue(named(b, "player:struggle") == null)
        assertTrue("sync ended by itself too", b.syncLeaderForTest() == null)
        assertEquals(1, b.tiles.count { it.player.playWhenReady })
        b.finish()
    }

    @Test fun pausedTheTimeStepsAFrameAndDraggingUpOffTheBarScrubsFinely() {
        val v = longRef("Match.mp4", 600_000)
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        t.player.playWhenReady = false; idle()
        val ahead = named(a, "tile:frameahead")!!
        assertEquals("frame steps show while paused", View.VISIBLE, ahead.visibility)
        t.player.seekTo(10_000); idle()
        ahead.performClick(); idle()
        assertEquals(10_033L, t.position())
        named(a, "tile:frameback")!!.performClick(); named(a, "tile:frameback")!!.performClick(); idle()
        assertEquals(9_967L, t.position())
        assertTrue(treeText(t), treeText(t).contains("0:09.96"))
        // Playing: no frame steps.
        t.player.playWhenReady = true; idle()
        assertEquals(View.GONE, ahead.visibility)
        t.player.playWhenReady = false; idle()
        // Dragging the bar, then up off it: a quarter as fast, with the picture's time over the thumb.
        val bar = findAll(t).filterIsInstance<FineSeekBar>().single()
        val preview = findAll(t).filterIsInstance<ScrubPreview>().single()
        val y0 = bar.height / 2f
        val x0 = bar.width / 2f
        val dpx = app.resources.displayMetrics.density
        fun send(act: Int, x: Float, y: Float) { val e = MotionEvent.obtain(0, 0, act, x, y, 0); bar.dispatchTouchEvent(e); e.recycle() }
        send(MotionEvent.ACTION_DOWN, x0, y0)
        assertEquals(View.VISIBLE, preview.visibility)
        val start = bar.progress
        send(MotionEvent.ACTION_MOVE, x0, -120 * dpx)
        assertEquals(0.25f, bar.fineness)
        assertTrue(treeText(preview), treeText(preview).contains("Quarter-speed"))
        send(MotionEvent.ACTION_MOVE, x0 + 100 * dpx, -120 * dpx)
        val track = bar.width - bar.paddingLeft - bar.paddingRight
        val want = start + (100 * dpx / track * bar.max * 0.25f)
        assertEquals(want.toDouble(), bar.progress.toDouble(), bar.max * 0.01)
        shot(a, "72-fine-scrub")
        send(MotionEvent.ACTION_UP, x0 + 100 * dpx, -120 * dpx)
        assertEquals(View.GONE, preview.visibility)
        a.finish()
    }

    @Test fun theHomeScreenHasShelvesForWhatYouUseMost() {
        grant()
        seedHistory() // ref(0) watched to 1:10 of 3:00, ref(1) favorite, clips on several
        Store.saveEdit(Edit(Store.newEditId(), "Best bits", listOf(EditPart(ref(0), 12_000, 17_500), EditPart(ref(1), 5_000, 9_000))))
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val lib = findView(home.window.decorView, LibraryPanel::class.java)!!
        assertEquals(4, lib.shelfRows())
        val t = treeText(home.window.decorView)
        assertTrue(t, t.contains("Continue watching") && t.contains("Recent clips") && t.contains("Timelines and edits") && t.contains("Best bits") && t.contains("Favorites"))
        assertTrue(t, t.contains("2 min left"))
        shot(home, "73-home-shelves")
        // A card plays it (from where it was left).
        val row = named(home, "shelf:continue") as android.widget.HorizontalScrollView
        ((row.getChildAt(0) as android.view.ViewGroup).getChildAt(0)).performClick(); idle()
        assertEquals(PlayerActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        // Not over a search or another list.
        named(home, "chip:fav")?.performClick(); idle()
        if (named(home, "chip:fav") != null) assertEquals(0, lib.shelfRows())
    }

    @Test fun recentSearchesShowUnderTheEmptySearchBox() {
        grant()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val lib = findView(home.window.decorView, LibraryPanel::class.java)!!
        val box = findView(home.window.decorView, android.widget.EditText::class.java)!!
        // Searched and asked for with the keyboard: kept.
        box.requestFocus()
        lib.searchForTest("beach"); idle()
        box.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH); idle()
        // Nothing found: not kept. Digits: never kept (the PIN is typed here).
        lib.searchForTest("zzzz nothing"); idle()
        box.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH); idle()
        lib.searchForTest("1357"); idle()
        box.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH); idle()
        lib.searchForTest(""); idle()
        assertEquals(listOf("🕘 beach", "✕ Clear"), lib.recentsForTest())
        // A tap searches again; typing hides them.
        named(home, "lib:recent0")!!.performClick(); idle()
        assertEquals("beach", box.text.toString())
        assertTrue(lib.recentsForTest().isEmpty())
        // Clearing watch history clears them too, also those showing (as when coming back from Settings).
        lib.searchForTest(""); idle()
        assertEquals(listOf("🕘 beach", "✕ Clear"), lib.recentsForTest())
        Store.clearHistory(); idle()
        assertTrue(lib.recentsForTest().isEmpty())
        home.finish()
    }

    @Test fun recentSearchesCanBeFocusedAndActivatedWithTheDpad() {
        grant()
        Prefs.searchHistory = "beach"
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val lib = findView(home.window.decorView, LibraryPanel::class.java)!!
        val box = findView(lib, android.widget.EditText::class.java)!!
        fun activateFocusedButton() {
            home.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            home.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            idle()
        }

        assertTrue(box.requestFocusFromTouch())
        idle()
        val recent = named(home, "lib:recent0")!!
        assertTrue(recent.requestFocus())
        idle()
        assertTrue("A focused search must stay visible", recent.isShown && recent.isFocused)
        lib.refresh(keepScroll = true)
        idle()
        assertTrue("Library updates must preserve the focused search", recent.isShown && recent.isFocused)
        activateFocusedButton()
        assertEquals("beach", box.text.toString())
        assertTrue(lib.recentsForTest().isEmpty())

        assertTrue(box.requestFocus())
        lib.searchForTest("")
        idle()
        val clear = named(home, "lib:recentClear")!!
        assertTrue(clear.requestFocus())
        idle()
        assertTrue(clear.isShown && clear.isFocused)
        assertTrue(named(home, "lib:filter")!!.requestFocus())
        idle()
        assertTrue(lib.recentsForTest().isEmpty())
        assertEquals("beach", Prefs.searchHistory)

        assertTrue(box.requestFocus())
        idle()
        assertTrue(named(home, "lib:recentClear")!!.requestFocus())
        activateFocusedButton()
        assertEquals("", Prefs.searchHistory)
        assertTrue(lib.recentsForTest().isEmpty())
        home.finish()
    }

    @Test fun theNewShelfShowsVideosAddedThisWeekNotOpenedYet() {
        val now = System.currentTimeMillis()
        val fresh = ref(4).copy(modified = now - 86_400_000L)
        val old = ref(5).copy(modified = now - 30 * 86_400_000L)
        var played: List<VideoRef>? = null
        val shelves = Shelves(app, false) { played = it }
        shelves.refresh({ null }, listOf(fresh, old))
        assertEquals(1, shelves.rows)
        val t = treeText(shelves)
        assertTrue(t, t.contains("🆕 New") && t.contains("Road Trip Part 2") && !t.contains("Birthday Cake"))
        val row = findAll(shelves).first { it.getTag(R.id.guide_tag) == "shelf:new" } as android.widget.HorizontalScrollView
        ((row.getChildAt(0) as android.view.ViewGroup).getChildAt(0)).performClick()
        assertEquals(listOf(fresh), played)
        // Opened once: no longer new.
        Store.addView(fresh)
        shelves.refresh({ null }, listOf(fresh, old))
        assertEquals(0, shelves.rows)
        // Turned off with the NEW badge.
        Prefs.newBadge = false
        try {
            val other = ref(6).copy(modified = now - 3_600_000L)
            shelves.refresh({ null }, listOf(other))
            assertEquals(0, shelves.rows)
        } finally { Prefs.newBadge = true }
    }

    @Test fun foundScenesShowAsTicksAndScenesToTapOrSaveAsClips() {
        val v = longRef("Match.mp4", 60_000)
        SceneFinder.knowForTest(v.uri, 60_000, listOf(20_000, 45_000))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        idle()
        val t = a.tiles[0]
        a.onClips(t); idle()
        val panel = findView(a.window.decorView, ClipPanel::class.java)!!
        assertEquals(listOf(0L..20_000L, 20_000L..45_000L, 45_000L..60_000L), panel.scenesForTest())
        assertTrue(treeText(panel), treeText(panel).contains("3 scenes"))
        named(a, "clip:scene1")!!.performClick(); idle()
        assertEquals(20_000L to 45_000L, panel.marks())
        shot(a, "74-scenes")
        named(a, "clip:savescenes")!!.performClick(); idle()
        assertEquals(listOf(0L, 20_000L, 45_000L), Store.clips(v.key).map { it.start }.sorted())
        // Again: none saved twice.
        named(a, "clip:savescenes")!!.performClick(); idle()
        assertEquals(3, Store.clips(v.key).size)
        SceneFinder.resetForTest()
        a.finish()
    }

    @Test fun privateModeHasEveryTabForThePrivateAreaAndLocksFromTheBar() {
        grant()
        Privacy.setPin("2468")
        Privacy.unlock()
        Store.setPrivate(listOf(ref(1)), true)
        Store.addClip(ref(0), 1_000, 5_000, 1, 0, null)
        Store.addClip(ref(1), 2_000, 6_000, 1, 0, null)
        val home = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(40)
        val t = treeText(home.window.decorView)
        assertTrue(t, t.contains("Private mode") && t.contains("Timeline") && t.contains("Clips") && t.contains("Jobs"))
        shot(home, "71-private-mode")
        // A tab opens the private area's own: no unlocking again.
        named(home, "tab:timeline")!!.performClick(); idle()
        val next = shadowOf(home).nextStartedActivity
        assertEquals(TimelineActivity::class.java.name, next.component?.className)
        assertTrue(next.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
        // Its clips to build from are the private ones only; the main timeline has the others only.
        val tl = open(Robolectric.buildActivity(TimelineActivity::class.java, next))
        idle(20)
        assertEquals(listOf(ref(1).key), tl.shelfForTest().map { it.video.key })
        assertTrue(Privacy.unlocked)
        val main = open(Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app)))
        idle(20)
        assertEquals(listOf(ref(0).key), main.shelfForTest().map { it.video.key })
        // 🔒 Lock on the bar: locked, back to the main library.
        named(tl, "tab:lock")!!.performClick(); idle()
        assertTrue(!Privacy.unlocked)
        assertEquals(MainActivity::class.java.name, shadowOf(tl).nextStartedActivity.component?.className)
    }

    @Test fun faceUnlockOpensWithoutAConfirmTap() {
        assertTrue(!Unlock.promptInfo("Private area").isConfirmationRequired)
    }

    @Test fun aRenameReachesAPlayingEditsPartsAndUndoSteps() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(EditPart(ref(0), 0, 5_000), EditPart(ref(1), 0, 5_000), EditPart(ref(0), 10_000, 15_000))))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles[0]
        val now = ref(0).copy(uri = "file:///data/moved/Beach.mp4", name = "Beach, renamed.mp4")
        t.renamed(ref(0), now)
        idle()
        assertEquals(listOf(now.uri, ref(1).uri, now.uri), t.editParts.map { it.video.uri })
        a.finish()
    }

    @Test fun aVideoDeletedDuringTheClipWallLeavesIt() {
        for (i in 0 until 3) Store.addClip(ref(i), 1_000, 5_000, 1, 0, null)
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle(20)
        wall.onVideosDeleted(listOf(ref(0)))
        idle()
        val t = wall.tiles[0]
        val picked = (0 until 30).mapNotNull { wall.nextClip(t)?.video?.key }
        assertTrue(picked.isNotEmpty())
        assertTrue("$picked", ref(0).key !in picked)
        assertTrue(wall.tiles.none { it.wallClip?.video?.key == ref(0).key })
        wall.finish()
    }

    @Test fun aVideoRenamedDuringTheClipWallKeepsItsNewNameInLaterRounds() {
        for (i in 0 until 3) Store.addClip(ref(i), 1_000, 5_000, 1, 0, null)
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle(20)
        val now = ref(1).copy(uri = "file:///data/moved/Party.mp4", name = "Party, renamed.mp4")
        wall.javaClass.getDeclaredMethod("renamed", VideoRef::class.java, VideoRef::class.java).apply { isAccessible = true }.invoke(wall, ref(1), now)
        idle()
        // Round after round, the clips to come are of the video as it's called now.
        val t = wall.tiles[0]
        val picked = (0 until 30).mapNotNull { wall.nextClip(t)?.video }
        assertTrue(picked.any { it.uri == now.uri })
        assertTrue("$picked", picked.none { it.uri == ref(1).uri })
        wall.finish()
    }

    @Test fun inAnEditPartPlayingFastAFrameStepIsOneFrameOfItsVideo() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Fast", listOf(EditPart(longRef("Match.mp4", 600_000), 0, 300_000, speed = 3f))))
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.editIntent(app, e.id)))
        idle()
        val t = a.tiles[0]
        t.player.playWhenReady = false
        t.player.seekTo(0, 9_000); idle()
        t.stepFrames(1); idle()
        assertEquals("one frame of the video (30 a second), not three", 9_033.0, t.player.currentPosition.toDouble(), 3.0)
        t.stepFrames(-1); idle()
        assertEquals(9_000.0, t.player.currentPosition.toDouble(), 3.0)
        a.finish()
    }

    @Test fun aStripShowsOnlyItsOwnVideosPicturesWhileItsOwnAreMade() {
        val bar = TrimBar(app, object : TrimBar.Listener {
            override fun onMark(which: Char, ms: Long, done: Boolean) = Unit
            override fun onScrub(ms: Long, done: Boolean) = Unit
        })
        bar.setVideo("content://test/video/a", 60_000)
        bar.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.AT_MOST))
        bar.layout(0, 0, 1000, bar.measuredHeight)
        val framesField = TrimBar::class.java.getDeclaredField("frames").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val frames = framesField.get(bar) as Array<android.graphics.Bitmap?>
        assertTrue("slots for pictures", frames.isNotEmpty())
        // As if the first video's pictures were made.
        for (i in frames.indices) frames[i] = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        assertEquals(frames.size, bar.framesReady())
        // Another stretch of the same video: its nearest pictures stand in until the new ones come.
        bar.zoomTo(10_000L..20_000L)
        assertEquals(frames.size, bar.framesReady())
        // Another video: none of the first one's pictures.
        bar.setVideo("content://test/video/b", 60_000)
        assertEquals(0, bar.framesReady())
    }

    @Test fun aFrameWhoseVideoWasHiddenMeanwhileNeverReachesTheGallery() {
        val b = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        // Hidden while the picture was being made: it doesn't show up, and the caller keeps it privately.
        val threw = runCatching { Frames.save(app, b, "Beach 0-12.jpg") { true } }.exceptionOrNull()
        assertTrue("$threw", threw is Frames.BecamePrivate)
        val put = FakeMedia.inserted.single()
        assertTrue("the pending picture was taken back out", FakeMedia.deleted.any { it.lastPathSegment == put.values.getAsLong("_id").toString() })
        // Not hidden: it's published.
        Frames.save(app, b, "Lake 0-05.jpg") { false }
        assertEquals(2, FakeMedia.inserted.size)
    }

    @Test fun privatePicturesSavedAtOnceEachGetTheirOwnFile() {
        val pics = (0 until 6).map { k -> Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(k * 40, 0, 0)) } }
        // Warm the image encoder on this thread first (see setUp).
        PrivatePictures.save(app, pics[0], "warm.jpg").delete()
        val start = java.util.concurrent.CountDownLatch(1)
        val saved = java.util.Collections.synchronizedList(ArrayList<File>())
        val threads = pics.map { b -> Thread { start.await(); saved += PrivatePictures.save(app, b, "Same second.jpg") } }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals(6, saved.map { it.name }.toSet().size)
        assertEquals(6, PrivatePictures.list(app).size)
        assertTrue("no half-written files left", PrivatePictures.dir(app).listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun anEditSavedAgainIsMadeInAFileOfItsOwn() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000))))
        Exports.start(app, e)
        val first = Exports.job(e.id)!!
        // Cancelled, then saved again at once: the first attempt may still be being put in place,
        // and when it finishes it deletes its file. That must not be the new attempt's file.
        Exports.cancel(app, e.id)
        Exports.start(app, e)
        val again = Exports.job(e.id)!!
        assertTrue("another attempt", first !== again)
        assertTrue("its own file: ${first.madeName} / ${again.madeName}", first.madeName != again.madeName)
    }

    @Test fun aCancelMeantForAFinishedExportLeavesTheNextOneGoing() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Holiday", listOf(EditPart(ref(0), 0, 5_000))))
        // Being made now (an earlier one, finished, started it).
        val job = Exports.Job(e.id, e.name, false)
        Exports.current = job
        val sc = Robolectric.buildService(ExportService::class.java).create()
        // A cancel for an earlier attempt arrives late: this one goes on.
        sc.withIntent(Intent(app, ExportService::class.java).setAction(ExportService.ACTION_CANCEL).putExtra(ExportService.EXTRA_JOB, "export-old-1.mp4")).startCommand(0, 2)
        assertTrue(Exports.current === job && !job.cancelled)
        // The one for it stops it.
        Exports.cancel(app, e.id)
        val sent = shadowOf(app).nextStartedService
        assertEquals(job.madeName, sent.getStringExtra(ExportService.EXTRA_JOB))
        sc.withIntent(sent).startCommand(0, 3)
        assertTrue(Exports.current == null && job.cancelled)
        sc.destroy()
    }

    @Test fun filesLeftByUnfinishedExportsAreClearedAway() {
        // VB Player was closed while making a video: its file is left in the cache.
        val left = File(app.cacheDir, "export-e1-7.mp4").apply { writeBytes(ByteArray(10)) }
        val mine = File(app.cacheDir, "Holiday.mp4").apply { writeBytes(ByteArray(10)) }
        val service = Robolectric.buildService(ExportService::class.java).create()
        assertTrue("an unfinished export's file is gone", !left.exists())
        assertTrue("nothing else is touched", mine.exists())
        service.destroy()
        mine.delete()
    }

    @Test fun libraryLoopsThePickedVideosClips() {
        grant()
        seedHistory()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        panel.onSelectionAction(LibraryPanel.MENU_LOOP)
        val started = shadowOf(home).nextStartedActivity
        assertTrue(started.getBooleanExtra(PlayerActivity.EXTRA_LOOP_CLIPS, false))
        assertEquals(2, androidx.core.content.IntentCompat.getParcelableArrayListExtra(started, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!.size)
        // The player opens them as one looping tile.
        val p = open(Robolectric.buildActivity(PlayerActivity::class.java, started))
        idle()
        assertEquals(1, p.tiles.size)
        assertEquals(VideoTile.Mode.CLIPS, p.tiles[0].mode)
        assertEquals(2, p.tiles[0].playlist.size)
        p.finish()
    }

    @Test fun wallRespectsStartMuted() {
        seedHistory()
        Prefs.startMuted = true
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertTrue(wall.tiles.all { it.player.volume == 0f })
        wall.finish()
    }

    @Test fun aWallClipFailingAfterLeavingDoesNotRestartTheWall() {
        seedHistory()
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        val t = wall.tiles[0]
        val clip = t.wallClip
        t.pause() // the app goes to the background
        // The clip's loading fails afterwards (a PC link that stopped answering, say).
        t.handleError(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2_000))
        assertTrue("still paused", !t.player.playWhenReady)
        assertTrue("didn't move on in the background", t.wallClip === clip)
        wall.finish()
    }

    @Test fun onlyThisVideoAsksForTheSoundItGets() {
        Prefs.startMuted = true
        val am = app.getSystemService(android.media.AudioManager::class.java)
        val a = player(0, 1)
        idle()
        // (With videos starting muted, the only one left stays muted as well: videosStartMutedUntilTheirSoundIsTurnedOn.)
        Prefs.startMuted = false
        // Another app holds the sound (a call, say) when the muted second video becomes the only one.
        shadowOf(am).setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val t = a.tiles[1]
        a.onSolo(t)
        // Straight away: a player that is already playing may not report anything that would ask later.
        assertTrue("asked for the sound", shadowOf(am).lastAudioFocusRequest != null)
        assertEquals("refused, so it stays muted", 0f, t.player.volume, 0f)
        a.finish()
    }

    /* ---------- private area ---------- */

    @Test fun theDecoyPinOpensThePrivateAreaLookingEmptyAndChangesNothing() {
        grant()
        Privacy.setPin("2468")
        Privacy.setDecoyPin("1357")
        assertTrue("never the real PIN", runCatching { Privacy.setDecoyPin("2468") }.isFailure)
        Store.setPrivate(listOf(ref(1)), true)
        Store.addClip(ref(1), 1_000, 5_000, 1, 0, null)
        Store.saveEdit(Edit(Store.newEditId(), "Secret edit", listOf(EditPart(ref(1), 0, 5_000))))
        PrivatePictures.save(app, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), "Secret 0-01.jpg")
        // The decoy PIN typed in the library's search opens it.
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        findView(home.window.decorView, android.widget.EditText::class.java)!!.setText("1357"); idle()
        assertTrue(Privacy.unlocked && Privacy.decoy)
        // Everything private looks empty.
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(40)
        assertTrue(findView(priv.window.decorView, LibraryPanel::class.java)!!.rowsForTest().isEmpty())
        assertTrue(!treeText(priv.window.decorView).contains(ref(1).name))
        shot(priv, "85-private-decoy")
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java, Intent(app, ClipsActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle(20)
        assertTrue(clips.shownForTest().isEmpty())
        val edits = open(Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private = true)))
        idle(20)
        assertTrue(!treeText(edits.window.decorView).contains("Secret edit"))
        val pics = open(Robolectric.buildActivity(PicturesActivity::class.java))
        idle(20)
        assertEquals(0, (named(pics, "pictures:grid") as androidx.recyclerview.widget.RecyclerView).adapter!!.itemCount)
        // Nothing was changed: the real PIN opens it as it was.
        Privacy.lock()
        assertTrue(Privacy.open("2468") && !Privacy.decoy)
        assertTrue(Store.isPrivate(ref(1).key))
        assertEquals(1, Store.allClips(private = true).size)
        assertEquals(1, Store.edits(private = true).size)
        assertEquals(1, PrivatePictures.list(app).size)
        // Opened with the decoy, the PIN can't be changed without the real one (nor the folders seen).
        Privacy.lock()
        Prefs.privateFolders = setOf("content://com.android.externalstorage.documents/tree/primary%3AHidden")
        assertTrue(Privacy.open("1357") && Privacy.decoy)
        val again = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(20)
        again.onMenu(again.window.decorView)
        val sheet = ShadowDialog.getLatestDialog().window!!.decorView
        assertTrue("no folders shown", sheet.findNamed("sheet:3") == null)
        sheet.findNamed("sheet:5")!!.performClick(); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(said(ask), said(ask).contains("Change the PIN"))
        findAll(ask.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("1357")
        ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue("no new PIN asked for", ShadowDialog.getLatestDialog() === ask)
        assertTrue("the real PIN is still the real PIN", Privacy.check("2468"))
        Prefs.privateFolders = emptySet()
        // A wrong PIN opens nothing; the decoy can be removed.
        Privacy.lock()
        assertTrue(!Privacy.open("9999"))
        Privacy.clearDecoy()
        assertTrue(!Privacy.open("1357"))
    }

    @Test fun privateStorageShowsWhatTakesRoomAndDeletesExtraCopies() {
        Privacy.setPin("2468")
        Privacy.unlock()
        val dir = VideoFiles.privateDir(app).apply { mkdirs() }
        val body = ByteArray(1_500_000) { (it % 251).toByte() }
        val first = File(dir, "Party.mp4").apply { writeBytes(body); setLastModified(1_000_000) }
        val copy = File(dir, "Party (2).mp4").apply { writeBytes(body); setLastModified(2_000_000) }
        File(dir, "Small.mp4").writeBytes(ByteArray(200_000) { 7 })
        PrivatePictures.save(app, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), "Frame 0-01.jpg")
        val a = open(Robolectric.buildActivity(VaultStorageActivity::class.java))
        fun waitScan() { val end = System.currentTimeMillis() + 5_000; while (a.summaryForTest() == null && System.currentTimeMillis() < end) { Thread.sleep(20); idle() } }
        waitScan()
        val s = a.summaryForTest()!!
        assertEquals(3, s.count(VaultStorage.Kind.MADE))
        assertEquals(1, s.count(VaultStorage.Kind.PICTURE))
        assertEquals(listOf("Party.mp4", "Party (2).mp4", "Small.mp4").toSet(), s.videos.map { it.ref!!.name }.toSet())
        assertEquals("biggest first", "Small.mp4", s.videos.last().ref!!.name)
        assertEquals(listOf(listOf("Party.mp4", "Party (2).mp4")), a.duplicatesForTest().map { g -> g.map { it.ref!!.name } })
        assertTrue(treeText(a.window.decorView).contains("2 copies of “Party.mp4”"))
        shot(a, "86-private-storage")
        // 🗑 the extra copy: the first saved stays.
        named(a, "storage:dupe0")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        val end = System.currentTimeMillis() + 5_000
        while (copy.exists() && System.currentTimeMillis() < end) { Thread.sleep(20); idle() }
        assertTrue(!copy.exists() && first.exists())
        // 🎭 In a decoy session: nothing.
        Privacy.lock(); Privacy.setDecoyPin("1357"); Privacy.open("1357")
        assertTrue(VaultStorage.scan(app).items.isEmpty())
    }

    @Test fun deletingAnExtraCopyWithTheSameNameKeepsTheClipsAndTimelinePartsOfTheCopyKept() {
        Privacy.setPin("2468")
        Privacy.unlock()
        // The same video twice, under the same name: one saved record (name and size) for both.
        val body = ByteArray(1_200_000) { (it % 241).toByte() }
        val kept = File(VideoFiles.privateDir(app).apply { mkdirs() }, "Trip.mp4").apply { writeBytes(body); setLastModified(1_000_000) }
        val extra = File(VideoFiles.fromAppsDir(app).apply { deleteRecursively(); mkdirs() }, "Trip.mp4").apply { writeBytes(body); setLastModified(2_000_000) }
        val keptUri = android.net.Uri.fromFile(kept).toString()
        val extraRef = VideoRef(android.net.Uri.fromFile(extra).toString(), "Trip.mp4", body.size.toLong(), durationMs = 60_000, width = 1280, height = 720)
        // Played from the extra copy: its clip, and a timeline part, point there.
        Store.touch(extraRef).pos = 12_000
        Store.setPrivate(listOf(extraRef), true)
        val clip = Store.addClip(extraRef, 5_000, 9_000, 1, 0, null)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Trip bits", listOf(EditPart(extraRef, 5_000, 9_000))))
        val a = open(Robolectric.buildActivity(VaultStorageActivity::class.java))
        fun waitScan() { val end = System.currentTimeMillis() + 5_000; while (a.summaryForTest() == null && System.currentTimeMillis() < end) { Thread.sleep(20); idle() } }
        waitScan()
        assertEquals(listOf(listOf(keptUri, extraRef.uri)), a.duplicatesForTest().map { g -> g.map { it.ref!!.uri } })
        named(a, "storage:dupe0")!!.performClick(); idle()
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(said(ask), said(ask).contains("stay, with the copy kept"))
        ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        val end = System.currentTimeMillis() + 5_000
        while (extra.exists() && System.currentTimeMillis() < end) { Thread.sleep(20); idle() }
        idle()
        assertTrue(!extra.exists() && kept.exists())
        // What was saved stays, on the copy kept, still private; its length is still known for trimming.
        val r = Store.get(extraRef.key)
        assertTrue("record kept", r != null)
        assertEquals(keptUri, r!!.ref.uri)
        assertEquals(60_000L, r.ref.durationMs)
        assertEquals(12_000L, r.pos)
        assertEquals(listOf(clip.id), r.clips.map { it.id })
        assertTrue(Store.isPrivate(extraRef.key))
        val part = Store.edit(e.id)!!.parts.single()
        assertEquals(keptUri, part.video.uri)
        assertEquals(60_000L, part.video.durationMs)
    }

    @Test fun quickLockTurningThePhoneFaceDownOrShakingItLocksAndLeaves() {
        // The detector: face down for half a second; three hard jolts.
        val flip = QuickLock.Detector(flip = true, shake = false)
        assertTrue("face up", !flip.sample(0, 0f, 0f, 9.8f))
        assertTrue("just turned over", !flip.sample(100, 0f, 0.5f, -9.7f))
        assertTrue("not yet half a second", !flip.sample(400, 0f, 0.5f, -9.7f))
        assertTrue(flip.sample(620, 0.2f, 0.3f, -9.8f))
        assertTrue("held upright, then down only briefly: no", !flip.sample(700, 0f, 9.8f, 0f) && !flip.sample(800, 0f, 0f, -9.8f) && !flip.sample(1_000, 0f, 9.8f, 0f))
        val shake = QuickLock.Detector(flip = false, shake = true)
        assertTrue("one jolt", !shake.sample(0, 30f, 0f, 9.8f))
        assertTrue("the same jolt, a moment later, counts once", !shake.sample(50, 30f, 0f, 9.8f))
        assertTrue(!shake.sample(300, -30f, 0f, 9.8f))
        assertTrue(shake.sample(600, 30f, 0f, 9.8f))
        assertTrue("walking along: never", (0 until 100).none { shake.sample(2_000L + it * 20, 3f, 2f, 11f) })
        // On a private screen: locks, closes it, and goes to the phone's home screen.
        Privacy.setPin("2468")
        Privacy.unlock()
        val c = Robolectric.buildActivity(PrivateActivity::class.java)
        val priv = open(c); idle(20)
        shadowOf(app).clearNextStartedActivities()
        for (t in 0L..700L step 50) QuickLock.feed(t, 0f, 0f, -9.8f)
        idle()
        assertTrue(!Privacy.unlocked)
        assertTrue(priv.isFinishing)
        val home = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_MAIN, home?.action)
        assertTrue(home!!.hasCategory(Intent.CATEGORY_HOME))
        // Off in ⚙: nothing happens.
        Prefs.quickLock = QuickLock.OFF
        Privacy.unlock()
        val again = open(Robolectric.buildActivity(PrivateActivity::class.java)); idle(20)
        for (t in 0L..700L step 50) QuickLock.feed(t, 0f, 0f, -9.8f)
        assertTrue(Privacy.unlocked && !again.isFinishing)
        Prefs.quickLock = QuickLock.FLIP
    }

    @Test fun typingThePinInSearchOpensThePrivateArea() {
        grant()
        Privacy.resetForTest()
        Privacy.setPin("2468")
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(40)
        val search = findAll(home.window.decorView).filterIsInstance<android.widget.EditText>().first()
        search.setText("246")
        idle()
        assertEquals(null, shadowOf(home).nextStartedActivity) // not yet
        search.setText("2468")
        idle()
        val started = shadowOf(home).nextStartedActivity
        assertEquals(PrivateActivity::class.java.name, started.component?.className)
        assertTrue(Privacy.unlocked)
        assertEquals("", search.text.toString()) // the PIN doesn't stay on screen
    }

    @Test fun hiddenVideosLeaveTheLibraryAndShowInThePrivateArea() {
        grant()
        seedHistory() // ref(0) watched, ref(1) favorite, clips on several
        Privacy.resetForTest()
        Privacy.setPin("2468")
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        assertEquals(8, grid.adapter!!.itemCount)
        // Pick "Beach Day" (newest, first) and "Concert", then the lock.
        grid.getChildAt(0).performLongClick(); idle()
        grid.getChildAt(1).performClick(); idle()
        findView(home.window.decorView, LibraryPanel::class.java)!!
            .onSelectionAction(LibraryPanel.MENU_PRIVATE)
        idle(20)
        // Kept in the gallery here (moving into the vault has its own tests).
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        idle(20)
        assertEquals(6, grid.adapter!!.itemCount)
        assertTrue(!treeText(home.window.decorView).contains("Beach Day 2026.mp4"))
        // Their clips leave My clips, and they leave Recent and Favorites.
        assertTrue(Store.allClips().none { it.video.name == "Beach Day 2026.mp4" || it.video.name == "Concert - Front Row.mp4" })
        assertTrue(Store.all().none { it.ref.name == "Beach Day 2026.mp4" })
        assertEquals(3, Store.allClips(private = true).size)

        // The private area: only those two.
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(80)
        val pgrid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        assertEquals(2, pgrid.adapter!!.itemCount)
        assertTrue(treeText(priv.window.decorView).contains("Beach Day 2026.mp4"))
        assertTrue("no screenshots", priv.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        shot(priv, "13-private-area")
    }

    @Test fun clipsOfHiddenVideosStayHidden() {
        val r = ref(2)
        Store.setPrivate(listOf(r), true)
        Store.addClip(r, 10_000, 15_000, 1, 5, null) // a clip made while watching it in the private area
        Store.addClip(ref(3), 1_000, 4_000, 1, 0, null) // and an ordinary one
        assertEquals(listOf("Lake Sunset.mov"), Store.allClips().map { it.video.name })
        assertEquals(listOf("Kids Soccer Final.mp4"), Store.allClips(private = true).map { it.video.name })
        // The normal clip wall only ever gets the ordinary clip.
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        idle()
        assertEquals(listOf("Lake Sunset.mov"), wall.tiles.mapNotNull { it.wallClip?.video?.name })
        // My clips: the ordinary list doesn't show it; the private one does (when unlocked).
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        idle(30)
        assertTrue(!treeText(clips.window.decorView).contains("Kids Soccer"))
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(ClipsActivity::class.java, android.content.Intent(app, ClipsActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle(30)
        assertTrue(treeText(priv.window.decorView).contains("Kids Soccer"))
        assertTrue(priv.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
    }

    @Test fun deleteAHiddenFileAndForgetIt() {
        grant()
        val f = File(app.cacheDir, "hidden-test.mp4").apply { writeBytes(ByteArray(100_000)) }
        val r = VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length())
        Store.setPrivate(listOf(r), true)
        Store.addClip(r, 0, 2_000, 1, 0, null)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(30)
        val actions = home.javaClass.getDeclaredField("actions").apply { isAccessible = true }.get(home) as VideoActions
        // It asks first.
        actions.confirmDelete(listOf(r))
        idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertTrue(d.isShowing)
        shot(d.window!!.decorView, "14-delete-confirm")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle(40)
        assertTrue("file deleted", !f.exists())
        assertEquals(null, Store.get(r.key))
        assertTrue(Store.allClips(private = true).isEmpty())
    }

    @Test fun deletingFromThePlayerLeavesNoSavedRecordBehind() {
        val f = File(app.cacheDir, "player-delete-test.mp4").apply { writeBytes(ByteArray(100_000)) }
        // A known length, so closing the tile saves its place.
        val r = VideoRef(android.net.Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 60_000)
        Privacy.setPin("2468")
        Store.setPrivate(listOf(r), true)
        Privacy.unlock()
        val a = open(Robolectric.buildActivity(PlayerActivity::class.java,
            PlayerActivity.intent(app, listOf(r)).putExtra(PlayerActivity.EXTRA_PRIVATE, true)))
        idle()
        val actions = a.javaClass.getDeclaredField("actions").apply { isAccessible = true }.get(a) as VideoActions
        actions.deleteNow(listOf(r))
        idle(40)
        assertTrue("file deleted", !f.exists())
        assertTrue("its tile closed", a.tiles.isEmpty())
        assertEquals("no record brought back by the closing tile", null, Store.get(r.key))
    }

    @Test fun aPickThatBecamePrivateIsDroppedFromTheMainLibrary() {
        grant()
        seedHistory()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        val picked = panel.javaClass.getDeclaredField("selectedRefs").apply { isAccessible = true }
            .get(panel).let { @Suppress("UNCHECKED_CAST") (it as Map<String, VideoRef>).values.single() }
        // Its folder is added to the private area meanwhile; back in the main library the list is refreshed.
        Privacy.setPin("2468")
        Store.setPrivate(listOf(picked), true)
        panel.refresh(keepScroll = true)
        idle()
        assertTrue("selection bar gone", findAll(home.window.decorView).none { it is android.widget.TextView && it.text.toString().contains("picked") && it.isShown })
        // Play together has nothing left to open in an unlocked player.
        findAll(home.window.decorView).filterIsInstance<android.widget.TextView>().firstOrNull { it.text.toString() == "▦ Play" }?.performClick()
        idle()
        assertEquals(null, shadowOf(home).nextStartedActivity)
    }

    @Test fun infoShowsTheDetails() {
        grant()
        seedHistory()
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val panel = findView(home.window.decorView, LibraryPanel::class.java)!!
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        panel.onSelectionAction(LibraryPanel.MENU_INFO)
        idle(40)
        val d = ShadowDialog.getLatestDialog()
        assertTrue(d.isShowing)
        val text = treeText(d.window!!.decorView)
        assertTrue(text, text.contains("Beach Day 2026.mp4") && text.contains("Size") && text.contains("Clips"))
        shot(d.window!!.decorView, "15-info")
    }

    @Test fun infoForAScreenTurnedWhileReadingIsNotShownOnTheOldScreen() {
        grant()
        seedHistory()
        val c = Robolectric.buildActivity(MainActivity::class.java)
        controllers += c
        c.setup()
        idle(60)
        val panel = findView(c.get().window.decorView, LibraryPanel::class.java)!!
        val grid = findView(c.get().window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        val before = ShadowDialog.getLatestDialog()
        panel.onSelectionAction(LibraryPanel.MENU_INFO)
        // Turning the phone destroys this screen before the file has been read.
        c.saveInstanceState(android.os.Bundle()).pause().stop().destroy()
        idle(40)
        assertTrue("no dialog on the destroyed screen", ShadowDialog.getLatestDialog() === before)
    }

    @Test fun changingThePinNeedsTheCurrentOne() {
        Privacy.setPin("2468")
        val a = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        findAll(a.window.decorView).first { it is android.widget.TextView && it.text.toString() == "Change the PIN" }.performClick()
        idle()
        var d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val field = findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().single()
        assertEquals("Current PIN", field.hint.toString())
        field.setText("1111") // wrong
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue("no way to set a new PIN", ShadowDialog.getLatestDialog() === d)
        assertTrue(Privacy.check("2468"))
        // Right PIN: then the new-PIN dialog.
        findAll(a.window.decorView).first { it is android.widget.TextView && it.text.toString() == "Change the PIN" }.performClick()
        idle()
        d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("2468")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        val next = ShadowDialog.getLatestDialog()
        assertTrue(next !== d)
        assertEquals(2, findAll(next.window!!.decorView).filterIsInstance<android.widget.EditText>().size) // new PIN, twice
    }

    @Test fun turningOnFingerprintUnlockNeedsThePin() {
        // The PIN box first (face or fingerprint unlock is turned off here).
        Prefs.fingerprint = false
        Privacy.setPin("2468")
        // A phone with a fingerprint set up (anyone's).
        org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowBiometricManager>(
            app.getSystemService(android.hardware.biometrics.BiometricManager::class.java),
        ).apply {
            setCanAuthenticate(true)
            setAuthenticatorType(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG)
        }
        val a = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        fun row() = findAll(a.window.decorView).first { it is android.widget.TextView && it.text.toString() == "Unlock with face or fingerprint" }.parent.parent as View
        val before = ShadowDialog.getLatestDialog()
        row().performClick()
        idle()
        val d = ShadowDialog.getLatestDialog()
        assertTrue("asks for the PIN before any finger", d != null && d !== before)
        val field = findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().single()
        assertEquals("Current PIN", field.hint.toString())
        field.setText("1111") // wrong
        (d as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue("still off", !Prefs.fingerprint)
        assertTrue("and nothing was unlocked", !Privacy.unlocked)
        val sw = findAll(row()).filterIsInstance<com.google.android.material.materialswitch.MaterialSwitch>().single()
        assertTrue("the switch shows off", !sw.isChecked)
    }

    @Test fun pickedPcLinksSurviveSwitchingLists() {
        grant()
        val link = VideoRef("http://192.168.1.10:8787/play/t/Holiday.mp4", "Holiday.mp4", 5_000_000)
        Store.setFavorite(link, true)
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val chips = findAll(home.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>()
        chips.first { it.tag == "fav" }.performClick(); idle()
        val grid = findView(home.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle() // the PC link
        chips.first { it.tag == "all" }.performClick(); idle()
        grid.getChildAt(0).performClick(); idle() // a phone video
        findAll(home.window.decorView).first { it is android.widget.TextView && it.text.toString() == "▦ Play" }.performClick()
        val started = shadowOf(home).nextStartedActivity
        val refs = androidx.core.content.IntentCompat.getParcelableArrayListExtra(started, PlayerActivity.EXTRA_REFS, VideoRef::class.java)!!
        assertEquals(listOf("Holiday.mp4", "Beach Day 2026.mp4"), refs.map { it.name })
    }

    @Test fun hiddenPcLinksCanComeBackOut() {
        val link = VideoRef("http://192.168.1.10:8787/play/t/Holiday.mp4", "Holiday.mp4", 5_000_000)
        Store.setFavorite(link, true)
        Privacy.setPin("2468")
        Store.setPrivate(listOf(link), true)
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        findAll(priv.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>().first { it.tag == "fav" }.performClick(); idle()
        val grid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        findView(priv.window.decorView, LibraryPanel::class.java)!!.onSelectionAction(LibraryPanel.MENU_PRIVATE)
        idle()
        assertTrue(!Store.isPrivate(link.key))
    }

    @Test fun aResetZoomStaysResetWhenTheControlsFade() {
        val a = player(0)
        val t = a.tiles[0]
        t.presetZoom(Zoom(2.5f, 0.3f, 0.3f))
        assertEquals(2.5f, t.zoom.k, 0.01f)
        t.resetZoom()
        t.setIdle(true)
        idle()
        assertEquals(1f, t.zoom.k, 0.01f)
        a.finish()
    }

    @Test fun filesOpenedFromThePickerStayInTheLists() {
        // No library access: only a file opened with "Open a file" (its read access kept).
        val doc = android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fparty.mp4")
        app.contentResolver.takePersistableUriPermission(doc, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val r = VideoRef(doc.toString(), "party.mp4", 7_000_000)
        Store.setFavorite(r, true)
        val gone = VideoRef("content://com.android.externalstorage.documents/document/primary%3Aold.mp4", "old.mp4", 1_000)
        Store.setFavorite(gone, true) // no access kept: left out
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(30)
        // As after Android's permission dialog is answered "Don't allow".
        findView(home.window.decorView, LibraryPanel::class.java)!!.reload()
        idle(30)
        findAll(home.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>().first { it.tag == "fav" }.performClick()
        idle()
        val text = treeText(home.window.decorView)
        assertTrue(text, text.contains("party.mp4") && !text.contains("old.mp4"))
    }

    @Test @Config(sdk = [28])
    fun aSourceHiddenWhileTheFileIsCopiedOutKeepsItBack() {
        val movies = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES), VideoFiles.FOLDER)
        fun made() = File(app.cacheDir, "export-x-1.mp4").apply { writeBytes(ByteArray(4_000)) }
        // Hidden meanwhile: nothing shows up in Movies (not even a leftover), and the made file is kept for private storage.
        val m = made()
        val r = runCatching { VideoFiles.publish(app, m, "Trip.mp4", 5_000, 320, 180, staysPrivate = { true }) }
        assertTrue("${r.exceptionOrNull()}", r.exceptionOrNull() is VideoFiles.BecamePrivate)
        assertTrue(movies.listFiles().isNullOrEmpty())
        assertTrue(m.exists())
        // Cancelled: the same.
        val c = runCatching { VideoFiles.publish(app, m, "Trip.mp4", 5_000, 320, 180, cancelled = { true }) }
        assertTrue(c.exceptionOrNull() is java.util.concurrent.CancellationException && movies.listFiles().isNullOrEmpty())
        // Otherwise it's put out under its name.
        val ref = VideoFiles.publish(app, m, "Trip.mp4", 5_000, 320, 180)
        assertEquals(listOf("Trip.mp4"), movies.listFiles()!!.map { it.name })
        assertTrue(!m.exists() && ref.name == "Trip.mp4")
        // Two attempts at once (one cancelled but still copying, and the next): each copies into a
        // file of its own, so the cancelled one cleaning up takes nothing from the other.
        val first = made()
        val second = File(app.cacheDir, "export-x-2.mp4").apply { writeBytes(ByteArray(6_000)) }
        var other: VideoRef? = null
        val stopped = runCatching {
            VideoFiles.publish(app, first, "Trip.mp4", 5_000, 320, 180, cancelled = {
                // While the first is still being put in place, the second goes all the way.
                if (other == null) other = VideoFiles.publish(app, second, "Trip.mp4", 5_000, 320, 180)
                true
            })
        }
        assertTrue(stopped.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals("Trip (2).mp4", other?.name)
        assertEquals(listOf("Trip (2).mp4", "Trip.mp4"), movies.listFiles()!!.map { it.name }.sorted())
        assertEquals(6_000L, File(movies, "Trip (2).mp4").length())
        movies.deleteRecursively()
    }

    @Test fun thePictureOnShowStaysTheOneDeletedWhenANewerOneIsSavedWhileAway() {
        Privacy.setPin("2468")
        Privacy.unlock()
        Prefs.lockAfterMs = 5 * 60_000L
        val beach = PrivatePictures.save(app, Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }, "Beach 0-12.jpg").apply { setLastModified(1_000_000) }
        val c = Robolectric.buildActivity(PicturesActivity::class.java)
        val pics = open(c)
        idle(20)
        (named(pics, "pictures:grid") as androidx.recyclerview.widget.RecyclerView).getChildAt(0).performClick(); idle(20)
        assertTrue(treeText(pics.window.decorView).contains("1 of 1 · Beach 0-12.jpg"))
        // Away (the lock timer keeps the private area open): a newer one is saved, first in the list.
        c.pause().stop(); idle()
        val party = PrivatePictures.save(app, Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }, "Party 0-03.jpg").apply { setLastModified(2_000_000) }
        c.restart().start().resume(); idle(20)
        assertTrue(Privacy.unlocked)
        val t = treeText(pics.window.decorView)
        assertTrue(t, t.contains("2 of 2 · Beach 0-12.jpg"))
        // 🗑 deletes the one on show, not the one now at its old place.
        named(pics, "pictures:delete")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertTrue(!beach.exists() && party.exists())
        assertTrue("the next one is shown", named(pics, "pictures:big") != null && treeText(pics.window.decorView).contains("1 of 1 · Party 0-03.jpg"))
        // The one on show gone meanwhile: the viewer closes rather than show another.
        c.pause().stop(); idle()
        party.delete()
        c.restart().start().resume(); idle(20)
        assertTrue("viewer closed", named(pics, "pictures:big") == null)
        Prefs.lockAfterMs = 0
    }

    @Test @Config(sdk = [28])
    fun onAndroid9TurningThePhoneWhileAskedForStorageStillCopiesThePicture() {
        Privacy.setPin("2468")
        Privacy.unlock()
        PrivatePictures.save(app, Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }, "Beach 0-12.jpg")
        val c = Robolectric.buildActivity(PicturesActivity::class.java)
        val pics = open(c)
        idle(20)
        (named(pics, "pictures:grid") as androidx.recyclerview.widget.RecyclerView).getChildAt(0).performClick(); idle(20)
        named(pics, "pictures:gallery")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val asked = shadowOf(pics).lastRequestedPermission
        assertTrue(asked.requestedPermissions.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        // Turned while Android asks: the screen is made again, and the answer comes to the new one.
        c.recreate(); idle(20)
        val again = c.get()
        assertTrue(again !== pics)
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        again.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
        val folder = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "VB Player")
        fun names() = folder.listFiles()?.map { it.name }.orEmpty()
        val end = System.currentTimeMillis() + 5_000
        while (names() != listOf("Beach 0-12.jpg") && System.currentTimeMillis() < end) { Thread.sleep(50); idle() }
        assertEquals("copied all the same", listOf("Beach 0-12.jpg"), names())
        folder.deleteRecursively()
    }

    @Test @Config(sdk = [28])
    fun onAndroid9APrivatePictureAsksForStorageBeforeGoingToTheGallery() {
        Privacy.setPin("2468")
        Privacy.unlock()
        PrivatePictures.save(app, Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }, "Beach 0-12.jpg")
        val pics = open(Robolectric.buildActivity(PicturesActivity::class.java))
        idle(20)
        (named(pics, "pictures:grid") as androidx.recyclerview.widget.RecyclerView).getChildAt(0).performClick(); idle(20)
        named(pics, "pictures:gallery")!!.performClick(); idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val asked = shadowOf(pics).lastRequestedPermission
        assertTrue("asks first", asked.requestedPermissions.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        val folder = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "VB Player")
        assertTrue("nothing copied before the answer", folder.listFiles().isNullOrEmpty())
        // Allowed: the copy goes ahead, and the private area stayed open through the prompt.
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        pics.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
        val end = System.currentTimeMillis() + 5_000
        // Until the copy is in place: it's written to a hidden staging file first, then renamed.
        fun names() = folder.listFiles()?.map { it.name }.orEmpty()
        while (names() != listOf("Beach 0-12.jpg") && System.currentTimeMillis() < end) { Thread.sleep(50); idle() }
        assertEquals(listOf("Beach 0-12.jpg"), names())
        assertTrue(Privacy.unlocked)
        folder.deleteRecursively()
    }

    @Test @Config(sdk = [28])
    fun android9AsksForWriteAccessToDelete() {
        assertTrue(MediaRepo.permissions().contains(android.Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }

    @Test fun privateButtonSitsNextToFavorites() {
        // The PIN box first (face or fingerprint unlock is turned off here).
        Prefs.fingerprint = false
        grant()
        Privacy.setPin("2468")
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        val chips = findAll(home.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>()
        assertEquals(listOf("all", "fav", "private", "recent"), chips.take(4).map { it.tag })
        assertEquals("🔒 Private", chips[2].text.toString())
        shot(home, "02d-library-private-button")
        // It asks for the PIN, then opens the private area.
        chips[2].performClick()
        idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        findAll(d.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("2468")
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(PrivateActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        assertTrue(Privacy.unlocked)
    }

    @Test fun privateButtonCanBeHidden() {
        grant()
        Prefs.showPrivateButton = false
        val home = open(Robolectric.buildActivity(MainActivity::class.java))
        idle(60)
        assertTrue(findAll(home.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>().none { it.tag == "private" })
    }

    @Test fun deletionsWaitingForAndroidSurviveTheScreenBeingRecreated() {
        grant()
        val c = Robolectric.buildActivity(MainActivity::class.java)
        controllers += c
        c.setup()
        idle(20)
        val actions = c.get().javaClass.getDeclaredField("actions").apply { isAccessible = true }.get(c.get()) as VideoActions
        val waitingField = VideoActions::class.java.getDeclaredField("waiting").apply { isAccessible = true }
        waitingField.set(actions, listOf(ref(4)))
        val saved = android.os.Bundle()
        c.saveInstanceState(saved).pause().stop().destroy()
        val again = Robolectric.buildActivity(MainActivity::class.java)
        controllers += again
        again.setup(saved)
        val actions2 = again.get().javaClass.getDeclaredField("actions").apply { isAccessible = true }.get(again.get()) as VideoActions
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf(ref(4)), waitingField.get(actions2) as List<VideoRef>)
    }

    @Test fun pausingCancelsATapThatWouldRestartPlay() {
        val a = player(0)
        val t = a.tiles[0]
        val viewport = t.getChildAt(0)
        val now = SystemClock.uptimeMillis()
        val mid = viewport.width / 2f; val y = viewport.height / 2f
        viewport.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, mid, y, 0))
        viewport.dispatchTouchEvent(MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, mid, y, 0))
        t.pause() // the app goes to the background within the double-tap wait
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        assertTrue("still paused", !t.player.playWhenReady)
        a.finish()
    }

    @Test fun twoQuickTapsFarApartLeaveOnlyOneWaiting() {
        val a = player(0)
        val t = a.tiles[0]
        val viewport = t.getChildAt(0)
        val now = SystemClock.uptimeMillis()
        val mid = viewport.width / 2f
        // Two taps in the middle, well over 80 dp apart, inside the double-tap wait.
        for ((i, y) in listOf(viewport.height * 0.15f, viewport.height * 0.85f).withIndex()) {
            val at = now + i * 100L
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, mid, y, 0))
            viewport.dispatchTouchEvent(MotionEvent.obtain(at, at + 30, MotionEvent.ACTION_UP, mid, y, 0))
        }
        t.pause() // the app goes to the background before either tap counts
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        assertTrue("still paused", !t.player.playWhenReady)
        a.finish()
    }

    @Test fun cancellingADeleteStillLocksWhenLeaving() {
        Privacy.setPin("2468")
        Privacy.unlock()
        val c = Robolectric.buildActivity(PrivateActivity::class.java)
        controllers += c
        c.setup()
        idle(30)
        c.get().onDelete(listOf(VideoRef(android.net.Uri.fromFile(File(app.cacheDir, "x.mp4")).toString(), "x.mp4", 10)))
        idle()
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick() // Keep
        idle()
        c.pause().stop() // home button
        assertTrue("locked after leaving", !Privacy.unlocked)
    }

    @Test fun openedFilesHiddenByTheUserCanComeBackOut() {
        val doc = android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fparty.mp4")
        app.contentResolver.takePersistableUriPermission(doc, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val r = VideoRef(doc.toString(), "party.mp4", 7_000_000)
        Store.setFavorite(r, true)
        Privacy.setPin("2468")
        Store.setPrivate(listOf(r), true)
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        findAll(priv.window.decorView).filterIsInstance<com.google.android.material.chip.Chip>().first { it.tag == "fav" }.performClick(); idle()
        val grid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        grid.getChildAt(0).performLongClick(); idle()
        findView(priv.window.decorView, LibraryPanel::class.java)!!.onSelectionAction(LibraryPanel.MENU_PRIVATE)
        idle()
        assertTrue(!Store.isPrivate(r.key))
    }

    @Test fun hiddenLinksAndOpenedFilesStayInAllPrivateAfterClearingHistory() {
        val doc = android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fbeach.mp4")
        app.contentResolver.takePersistableUriPermission(doc, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val file = VideoRef(doc.toString(), "beach.mp4", 5_000_000)
        val link = VideoRef("http://192.168.1.10:8787/play/abc123/Trip.mp4", "Trip.mp4", 9_000_000)
        val gone = VideoRef("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fold.mp4", "old.mp4", 4_000_000)
        Privacy.setPin("2468")
        Store.setPrivate(listOf(file, link, gone), true)
        Store.clearHistory()
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val grid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        assertEquals("the link and the readable file, not the one VB Player lost access to", 2, grid.adapter!!.itemCount)
        assertTrue(Store.isPrivate(file.key) && Store.isPrivate(link.key))
    }

    @Test fun aVideoDeletedFromThePlayerLeavesThePrivateList() {
        val doc = android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fbeach.mp4")
        app.contentResolver.takePersistableUriPermission(doc, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val file = VideoRef(doc.toString(), "beach.mp4", 5_000_000)
        val link = VideoRef("http://192.168.1.10:8787/play/abc123/Trip.mp4", "Trip.mp4", 9_000_000)
        Privacy.setPin("2468")
        Store.setPrivate(listOf(file, link), true)
        Privacy.unlock()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle(60)
        val grid = findView(priv.window.decorView, androidx.recyclerview.widget.RecyclerView::class.java)!!
        assertEquals(2, grid.adapter!!.itemCount)
        // The player's Delete forgets the video; back in the private area the list is refreshed, not searched again.
        Store.forget(listOf(link))
        findView(priv.window.decorView, LibraryPanel::class.java)!!.refresh(keepScroll = true)
        idle()
        assertEquals(1, grid.adapter!!.itemCount)
    }

    @Test fun privateAreaIsLockedUntilThePinIsGiven() {
        Privacy.resetForTest()
        val priv = open(Robolectric.buildActivity(PrivateActivity::class.java))
        assertTrue("closes when locked", priv.isFinishing)
    }

    @Test fun leavingTheAppLocksThePrivateArea() {
        Privacy.resetForTest()
        Privacy.unlock()
        val c = Robolectric.buildActivity(PrivateActivity::class.java)
        controllers += c
        c.setup()
        idle()
        assertTrue(Privacy.unlocked)
        c.pause().stop() // home button, or the screen turning off
        assertTrue(!Privacy.unlocked)
        c.restart().start()
        assertTrue("asks for the PIN again", c.get().isFinishing)
    }

    @Test fun emptyWallClosesWithAMessage() {
        val wall = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.wallIntent(app, 0, "", inOrder = false)))
        assertTrue(wall.isFinishing)
    }

    @Test fun openWithFromAnotherApp() {
        // A stand-in for Video Browser on the PC, so the size check gets a quick answer on any machine
        // (an unreachable address can take the whole connect timeout on one machine and fail at once on another).
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            runCatching {
                while (true) {
                    server.accept().use { sock ->
                        sock.getInputStream().bufferedReader().readLine()
                        sock.getOutputStream().apply {
                            write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/7340032\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val link = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("http://127.0.0.1:${server.localPort}/play/abc123/Holiday%20Movie.mp4"), "video/mp4")
                .setClass(app, PlayerActivity::class.java)
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, link))
            // The tile opens once the size check (on its own thread) is back.
            val until = System.currentTimeMillis() + 10_000
            while (a.tiles.firstOrNull()?.ref == null && System.currentTimeMillis() < until) idle(2)
            val ref = a.tiles[0].ref
            assertEquals("Holiday Movie.mp4", ref?.name)
            assertTrue(ref!!.isRemote)
            assertEquals("size from the PC, so saved data stays apart for same-named videos", 7_340_032L, ref.size)
            a.finish()
        } finally {
            server.close()
        }
    }

    @Test fun soundRefusedByAndroidMutesTheVideos() {
        val am = app.getSystemService(android.media.AudioManager::class.java)
        // Another app holds the sound (a call, say).
        shadowOf(am).setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val a = player(0)
        idle()
        val t = a.tiles[0]
        assertTrue("asked for the sound", shadowOf(am).lastAudioFocusRequest != null)
        assertEquals("muted rather than play over it", 0f, t.player.volume, 0f)
        assertTrue("still playing", t.player.playWhenReady)
        // Giving it sound again asks again; this time Android says yes.
        shadowOf(am).setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        a.toggleSound(t)
        idle()
        assertEquals(1f, t.player.volume, 0f)
        a.finish()
    }

    @Test fun soundTakenForAWhileIsAskedForAgainOnPlay() {
        val am = app.getSystemService(android.media.AudioManager::class.java)
        val a = player(0)
        idle()
        val t = a.tiles[0]
        val asked = shadowOf(am).lastAudioFocusRequest!!
        // Another app takes the sound for a while (a voice note): the video pauses.
        asked.listener.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        idle()
        assertTrue(!t.player.playWhenReady)
        // Play before it gives the sound back: asked again, and while Android says no, muted.
        shadowOf(am).setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        t.player.play()
        idle()
        assertTrue("asked again", shadowOf(am).lastAudioFocusRequest !== asked)
        assertEquals("muted rather than play over it", 0f, t.player.volume, 0f)
        a.finish()
    }

    @Test fun mutedVideosLeaveOtherAppsSoundAlone() {
        Prefs.startMuted = true
        val am = app.getSystemService(android.media.AudioManager::class.java)
        val a = player(0, 1)
        idle()
        assertEquals("no sound, so no asking other apps to stop theirs", null, shadowOf(am).lastAudioFocusRequest)
        a.finish()
    }

    @Test fun aLateSizeAnswerDoesNotReplaceANewerChoice() {
        // A slow stand-in for the PC: the size check takes a while.
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val answered = java.util.concurrent.CountDownLatch(1)
        Thread {
            runCatching {
                server.accept().use { sock ->
                    sock.getInputStream().bufferedReader().readLine()
                    Thread.sleep(800)
                    sock.getOutputStream().apply {
                        write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/7340032\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                        flush()
                    }
                }
                answered.countDown()
            }
        }.apply { isDaemon = true; start() }
        try {
            val link = VideoRef("http://127.0.0.1:${server.localPort}/play/abc123/Old.mp4", "Old.mp4")
            val a = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(link))))
            idle()
            val t = a.tiles[0]
            // Meanwhile the user picks another video for this tile.
            val newer = ref(1)
            t.open(newer)
            assertTrue("the PC answered", answered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            idle(20)
            assertEquals("the newer choice stays", newer.uri, t.ref?.uri)
            a.finish()
        } finally {
            server.close()
        }
    }

    @Test fun aVideoDeletedWhileRecentlyDeletedIsReadKeepsWhatWasSavedForIt() {
        grant()
        seedHistory()
        val r = ref(7)
        assertTrue(Store.clips(r.key).isNotEmpty())
        val readsBegan = System.currentTimeMillis() - 1
        Store.toBin(listOf(r))
        // Neither read saw it (it went meanwhile): what was set aside for it stays.
        Store.keepInBinOnly(emptySet(), binnedBefore = readsBegan)
        assertTrue(Store.inBin(r.key))
        // Set aside before the reads and gone from both: it goes.
        Store.keepInBinOnly(emptySet(), binnedBefore = System.currentTimeMillis() + 1)
        assertFalse(Store.inBin(r.key))
    }

    @Test fun aLibraryReadThatFailsIsNotMistakenForAnEmptyLibrary() {
        grant()
        assertEquals(names.size, MediaRepo.loadOrNull(app)!!.size)
        FakeMedia.failQueries = true
        try {
            assertNull("failed, not empty", MediaRepo.loadOrNull(app))
            assertTrue(MediaRepo.load(app).isEmpty())
        } finally {
            FakeMedia.failQueries = false
        }
    }

    @Test fun settings() {
        val a = open(Robolectric.buildActivity(SettingsActivity::class.java))
        idle()
        shot(a, "10-settings")
    }

    /** A stand-in for a folder added to the private area: its documents, there or gone. */
    class FakeDocs : ContentProvider() {
        companion object { val present = HashSet<String>() }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf("document_id")).apply { if (uri.toString() in present) addRow(arrayOf<Any>(uri.lastPathSegment ?: "")) }
        override fun getType(uri: Uri): String = "video/mp4"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    /** A stand-in for Android's media index, with made-up pictures for thumbnails. */
    class FakeMedia : ContentProvider() {
        companion object {
            var refs: List<VideoRef> = emptyList()
            /** What a video's file holds, when read (made up); [dataOf] for one video in particular. */
            var data: ByteArray = ByteArray(0)
            val dataOf = HashMap<Long, ByteArray>()
            /** How far each video is turned to be shown (Android 10+), by id. */
            val rotations = HashMap<Long, Int>()
            /** Off: Android doesn't let VB Player remove videos other apps made (it has to ask). */
            var deleteAllowed = true
            val deleted = mutableListOf<Uri>()
            /** Videos put in: what was asked for, and the file written. */
            class Put(val values: ContentValues, val file: File)
            val inserted = mutableListOf<Put>()
            /** On: Android's media index fails to answer (as it can while busy). */
            var failQueries = false
            var trashConfirmation: PendingIntent? = null
            /** The requests [trashConfirmation] answers. */
            var confirms = setOf("create_delete_request")
            /** Off: Android doesn't let VB Player rename videos other apps made, or put them in Recently deleted (it has to ask). */
            var changeAllowed = true
            fun reset() { data = ByteArray(0); dataOf.clear(); rotations.clear(); deleteAllowed = true; deleted.clear(); inserted.clear(); failQueries = false; trashConfirmation = null; confirms = setOf("create_delete_request"); changeAllowed = true }
        }

        override fun onCreate() = true

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
            if (method in confirms) trashConfirmation?.let { Bundle().apply { putParcelable("result", it) } }
            else super.call(method, arg, extras)

        private fun idOf(uri: Uri) = uri.lastPathSegment?.toLongOrNull()

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            if (failQueries) throw IllegalStateException("the media index is busy")
            val cols = projection ?: arrayOf("_id")
            val c = MatrixCursor(cols)
            val one = idOf(uri)
            for (r in refs) {
                if (one != null && r.mediaId != one) continue
                c.addRow(cols.map { col ->
                    when (col) {
                        "_id" -> r.mediaId
                        "_display_name" -> r.name
                        "bucket_display_name" -> r.folder
                        "duration" -> r.durationMs
                        "_size" -> r.size
                        "date_modified" -> r.modified / 1000
                        "width" -> r.width
                        "height" -> r.height
                        "orientation" -> rotations[r.mediaId] ?: 0
                        "mime_type" -> "video/mp4"
                        "datetaken" -> r.modified
                        "relative_path" -> if (r.folder == "Camera") "DCIM/Camera/" else "${r.folder}/"
                        else -> null
                    }
                }.toTypedArray())
            }
            return c
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val id = idOf(uri) ?: throw java.io.FileNotFoundException(uri.toString())
            inserted.firstOrNull { it.values.getAsLong("_id") == id }?.let {
                return ParcelFileDescriptor.open(it.file, if (mode.contains("w")) ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE else ParcelFileDescriptor.MODE_READ_ONLY)
            }
            if ((dataOf[id] ?: data).isEmpty() || refs.none { it.mediaId == id }) throw java.io.FileNotFoundException(uri.toString())
            val f = File(context!!.cacheDir, "video$id.mp4")
            synchronized(FakeMedia::class.java) { f.writeBytes(dataOf[id] ?: data) }
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
            // The video itself, when a test gave it bytes (Android's thumbnails ask for a picture).
            if ((data.isNotEmpty() || dataOf.isNotEmpty()) && !mimeTypeFilter.startsWith("image/")) return openAssetFile(uri, "r")
            val id = uri.lastPathSegment?.toIntOrNull() ?: return null
            val f = File(context!!.cacheDir, "thumb$id.png")
            // Several thumbnail threads can ask at once: write whole files only (a half-written
            // file makes Robolectric's native image decoder abort the test process).
            synchronized(FakeMedia::class.java) { if (!f.exists()) {
                val bmp = Bitmap.createBitmap(384, 216, Bitmap.Config.ARGB_8888)
                val hue = (id * 47) % 360f
                val p = Paint().apply {
                    shader = LinearGradient(0f, 0f, 384f, 216f,
                        Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.85f)), Color.HSVToColor(floatArrayOf((hue + 60) % 360, 0.7f, 0.35f)), Shader.TileMode.CLAMP)
                }
                Canvas(bmp).drawRect(0f, 0f, 384f, 216f, p)
                val tmp = File(f.path + ".tmp")
                FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                tmp.renameTo(f)
            } }
            return AssetFileDescriptor(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY), 0, f.length())
        }

        override fun getType(uri: Uri): String = "video/mp4"
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val id = 1000L + inserted.size
            val v = ContentValues(values).apply { put("_id", id) }
            inserted += Put(v, File(context!!.cacheDir, "put$id.mp4"))
            refs = refs + VideoRef("content://media/external/video/media/$id", v.getAsString("_display_name"), 0, folder = "Camera", mediaId = id)
            return Uri.parse("content://media/external_primary/video/media/$id")
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = idOf(uri) ?: return 0
            if (refs.none { it.mediaId == id }) return 0
            if (!deleteAllowed) throw SecurityException("VB Player doesn't own this video")
            deleted += uri
            refs = refs.filterNot { it.mediaId == id }
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = idOf(uri) ?: return 0
            if (!changeAllowed) throw SecurityException("VB Player doesn't own this video")
            val name = values?.getAsString("_display_name") ?: return 1
            if (refs.none { it.mediaId == id }) return 0
            refs = refs.map { if (it.mediaId == id) it.copy(name = name) else it }
            return 1
        }
    }
}

/** Stands in for another app's file provider: one cut clip. */
class ClipOut : android.content.ContentProvider() {
    companion object {
        var file: File? = null
        /** While set, reading waits for it (a copy still going). */
        var gate: java.util.concurrent.CountDownLatch? = null
    }
    override fun onCreate() = true
    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor =
        android.database.MatrixCursor(arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("Beach clip.mp4", file!!.length())) }
    override fun getType(uri: android.net.Uri) = "video/mp4"
    override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor {
        gate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
