package app.videobrowser.player

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesRig
import app.videobrowser.player.dedupe.CopiesRig.app
import app.videobrowser.player.dedupe.CopiesRig.video
import app.videobrowser.player.desk.DeskAskActivity
import app.videobrowser.player.desk.DeskAskNoReceiver
import app.videobrowser.player.desk.DeskAsks
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.util.findNamed
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** 🙋 From a PC's request to the owner's tap: nothing is deleted, moved or put back before it, and the PC hears how it ended. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class DeskAskActivityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val media get() = ScreensTest.FakeMedia
    private val a = video(1, "Trip.mp4", 1920, 1080)
    private val b = video(2, "Garden.mp4", 1280, 720)
    private val open = ArrayList<ActivityController<*>>()
    private lateinit var rig: DeskRig
    private lateinit var k: DeskRig.Conn
    private val pool = Executors.newCachedThreadPool()

    @Before fun setUp() {
        CopiesRig.setUp()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply { packageName = app.packageName; name = DeskAskActivity::class.java.name; theme = R.style.Theme_VBPlayer })
        shadowOf(app).grantPermissions(android.Manifest.permission.READ_MEDIA_VIDEO, android.Manifest.permission.POST_NOTIFICATIONS)
        media.reset()
        Robolectric.setupContentProvider(ScreensTest.FakeMedia::class.java, "media")
        Vault.resetForTest(); VideoFiles.privateDir(app).deleteRecursively()
        media.refs = listOf(a, b)
        for (r in media.refs) { media.dataOf[r.mediaId] = ByteArray(90_000) { (it * 31 + r.mediaId * 7).toByte() }; Store.touch(r) }
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
        rig = DeskRig(tmp.newFolder(), listOf(DeskAsks.shared), StoreLibrary { media.refs + Vault.entries(app).map { it.ref } })
        k = rig.conn()
    }

    @After fun tearDown() {
        DeskAsks.shared.stopped(); DeskAsks.shared.deviceIds().forEach { DeskAsks.shared.forgotten(it) }
        open.forEach { runCatching { it.pause().stop().destroy() } }
        k.close(); rig.stop(); pool.shutdownNow()
        app.getSystemService(NotificationManager::class.java).cancelAll()
        Vault.resetForTest(); VideoFiles.privateDir(app).deleteRecursively()
        CopiesRig.tearDown()
    }

    private fun <T> pumped(block: () -> T): T {
        val f = pool.submit(Callable { block() })
        val until = System.currentTimeMillis() + 20_000
        while (!f.isDone) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(1); check(System.currentTimeMillis() < until) { "no answer" } }
        return f.get()
    }
    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5); check(System.currentTimeMillis() < end) { what } }
    }

    private var n = 0
    /** The PC asks; the request's id. */
    private fun ask(kind: String, items: List<Pair<VideoRef, String?>>, area: String = "public"): String {
        val id = "ask%019d".format(++n)
        val s = JSONObject().put("v", 1).put("area", area).put("id", id).put("kind", kind).put("items", JSONArray(items.map { (r, name) ->
            JSONObject().put("mid", DeskMath.mid(rig.device().midKey, r.key)).apply { name?.let { put("name", it) } }
        })).toString()
        val r = pumped { k.request("POST", "/v1/ask", mapOf("Content-Type" to "application/json"), s.toByteArray()) }
        assertEquals(String(r.body), 200, r.code)
        return id
    }
    private fun ask(kind: String, vararg r: VideoRef, area: String = "public") = ask(kind, r.map { it to null }, area)
    private fun state(id: String) = pumped { k.request("GET", "/v1/ask/$id") }.json.let { "${it.getString("state")} ${it.getInt("done")}/${it.getInt("total")} ${it.getInt("failed")}" }
    private fun scope(kind: PinKind) { val d = rig.device(); assertTrue(rig.scopes.confirm(rig.scopes.begin(d.fp, d.id, kind)!!.token)) }

    private fun screen(id: String): DeskAskActivity = Robolectric.buildActivity(DeskAskActivity::class.java, DeskAskActivity.intent(app, id)).also { open += it }.setup().get()
    private fun Activity.says(): String { val out = StringBuilder(); fun walk(v: View) { if (v is TextView) out.append(v.text).append('\n'); if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }; walk(window.decorView); return out.toString() }
    private fun Activity.tap(name: String) { window.decorView.findNamed(name)!!.performClick(); shadowOf(Looper.getMainLooper()).idle() }
    private fun picture(v: View, name: String) {
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        val bmp = android.graphics.Bitmap.createBitmap(v.width, v.height, android.graphics.Bitmap.Config.ARGB_8888)
        v.draw(android.graphics.Canvas(bmp))
        val dir = java.io.File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }
        java.io.File(dir, "$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun there(r: VideoRef) = media.refs.any { it.uri == r.uri }
    private fun note(): Notification = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun vaulted(r: VideoRef): VideoRef {
        Vault.start(app, listOf(r), into = true); until("moved") { !Vault.busy() }; Vault.take(); shadowOf(Looper.getMainLooper()).idle()
        media.refs = media.refs.filterNot { it.uri == r.uri }
        return Vault.entries(app).single { it.from == r.uri }.ref
    }
    /** Android asks the owner itself, for [requests]. */
    private fun androidAsks(vararg requests: String) {
        media.changeAllowed = false; media.deleteAllowed = false; media.confirms = requests.toSet()
        media.trashConfirmation = android.app.PendingIntent.getActivity(app, 7, Intent("test.ask"), android.app.PendingIntent.FLAG_IMMUTABLE)
    }
    private fun DeskAskActivity.androidSays(ok: Boolean) {
        until("Android asked") { shadowOf(this).lastIntentSenderRequest != null }
        assertTrue(activityResultRegistry.dispatchResult(shadowOf(this).lastIntentSenderRequest.requestCode, if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, null))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun nothingIsDeletedBeforeTheOwnersTap() {
        val id = ask("delete", a, b)
        val nt = note()
        assertEquals("Delete 2 videos?", nt.title())
        assertFalse("no names in it", nt.extras.toString().contains("Trip") || nt.extras.toString().contains("Garden"))
        assertFalse("nothing at all on the lock screen", nt.publicVersion.extras.toString().let { it.contains("Delete") || it.contains("DESKTOP") })
        val s = screen(id)
        val says = s.says()
        for (t in listOf("Delete 2 videos?", "Asked by PC VB Desk on DESKTOP-1", "Trip.mp4", "Garden.mp4", "Recently deleted for 30 days")) assertTrue("$t in $says", says.contains(t))
        assertTrue(there(a) && there(b))
        assertEquals("waiting 0/2 0", state(id))
        picture(s.window.decorView, "ask-1-delete")
        s.tap("ask:no")
        assertEquals("denied 0/2 0", state(id))
        assertTrue(s.isFinishing && there(a) && there(b))
        assertTrue("its notification went", shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test fun yesDeletesThroughAndroidsOwnQuestion() {
        val c = video(3, "Lake.mp4", 640, 480)
        media.refs = media.refs + c; Store.touch(c)
        androidAsks("create_trash_request")
        Store.addClip(a, 0, 1000, 1, 0, null)
        val id = ask("delete", a, b)
        val s = screen(id)
        s.tap("ask:yes")
        assertEquals("working 0/2 0", state(id))
        s.androidSays(ok = true)
        assertEquals("done 2/2 0", state(id))
        assertTrue("done here too", s.isFinishing)
        assertTrue("its clips wait in the bin with it", Store.inBin(a.key))
        // And Android's own no.
        val again = ask("delete", c)
        val t = screen(again)
        t.tap("ask:yes"); t.androidSays(ok = false)
        assertEquals("done 0/1 1", state(again))
        assertTrue(t.says(), t.says().contains("0 deleted. 1 still here."))
        t.tap("ask:close"); assertTrue(t.isFinishing)
    }

    @Test fun yesMovesIntoTheVaultAndOutOfTheGallery() {
        androidAsks("create_delete_request")
        val id = ask("hide", a)
        val s = screen(id)
        assertTrue(s.says(), s.says().contains("Move 1 video into the vault?") && s.says().contains("uninstalling VB Player"))
        picture(s.window.decorView, "ask-2-hide")
        s.tap("ask:yes")
        until("copied") { shadowOf(s).lastIntentSenderRequest != null }
        media.refs = media.refs.filterNot { it.uri == a.uri } // Android's yes takes it away
        s.androidSays(ok = true)
        until("done") { state(id).startsWith("done") }
        assertEquals("done 1/1 0", state(id))
        assertEquals("Trip.mp4", Vault.entries(app).single().ref.name)
        assertTrue(Store.isPrivate(a.key))
        assertTrue(s.says(), s.says().contains("✓ Moved into the vault and out of the gallery."))
        assertFalse("the phone's own private area stays shut", Privacy.unlocked)
    }

    @Test fun aMoveAndroidDidntFinishIsToldAsItIs() {
        androidAsks("create_delete_request")
        val id = ask("hide", a, b)
        val s = screen(id)
        s.tap("ask:yes")
        s.androidSays(ok = false)
        until("done") { state(id).startsWith("done") }
        assertEquals("done 0/2 2", state(id))
        assertTrue(s.says(), s.says().contains("0 moved. 2 still in the phone's gallery, where other apps can see them."))
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
    }

    @Test fun aPrivateRequestSaysNothingOfWhatItIsAboutUntilThePhoneIsUnlocked() {
        val v = vaulted(a)
        scope(PinKind.REAL)
        val id = ask("delete", v, area = "private")
        assertEquals("Your PC needs your OK", note().title())
        val s = screen(id)
        assertTrue(s.says(), s.says().contains("Delete 1 video?") && s.says().contains("It can't be undone") && s.says().contains("aren't shown while the private area is locked"))
        assertFalse(s.says().contains("Trip"))
        assertTrue(s.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        picture(s.window.decorView, "ask-3-private")
        // The decoy open on the phone: a request that has ended.
        Privacy.unlock(decoy = true)
        assertTrue(screen(id).says().contains("This request has ended"))
        Privacy.lock()
        s.tap("ask:yes")
        until("done") { state(id).startsWith("done") }
        assertEquals("done 1/1 0", state(id))
        assertTrue("the file is gone", Vault.entries(app).isEmpty() && Store.get(v.key) == null)
    }

    @Test fun withThePrivateAreaOpenOnThePhoneItsNamesAreShown() {
        val v = vaulted(a)
        scope(PinKind.REAL)
        val id = ask("unhide", v, area = "private")
        Privacy.unlock()
        val s = screen(id)
        assertTrue(s.says(), s.says().contains("Trip.mp4") && s.says().contains("Put 1 video back in the gallery?"))
        s.tap("ask:yes")
        until("done") { state(id).startsWith("done") }
        assertEquals("done 1/1 0", state(id))
        assertEquals("Trip.mp4", media.inserted.single().values.getAsString("_display_name"))
        assertTrue(Vault.entries(app).isEmpty() && !Store.isPrivate(v.key))
        Privacy.lock()
    }

    @Test fun aRenameAsksOnlyWhereAndroidDoes() {
        // VB Player's own videos, and vault files: at once.
        val now = ask("rename", listOf(a to "Holiday"))
        until("renamed") { state(now).startsWith("done") }
        assertEquals("done 1/1 0", state(now))
        assertTrue(media.refs.any { it.name == "Holiday.mp4" })
        assertTrue(shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
        // Another app's: the owner's yes, then Android's.
        androidAsks("create_write_request")
        val id = ask("rename", listOf(b to "Flowers"))
        until("asked") { state(id).startsWith("waiting") }
        assertEquals("Rename 1 video?", note().title())
        val s = screen(id)
        assertTrue(s.says(), s.says().contains("Garden.mp4") && s.says().contains("→ Flowers.mp4"))
        s.tap("ask:yes")
        until("Android asked") { shadowOf(s).lastIntentSenderRequest != null }
        media.changeAllowed = true
        s.androidSays(ok = true)
        until("done") { state(id).startsWith("done") }
        assertEquals("done 1/1 0", state(id))
        assertTrue(media.refs.any { it.name == "Flowers.mp4" })
        assertEquals("its history follows", "Flowers.mp4", Store.get(b.copy(name = "Flowers.mp4").key)!!.ref.name)
    }

    @Test fun noAnswerFromTheLockScreenButNo() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, DeskAskActivity::class.java), 0)
        assertFalse(info.exported)
        assertEquals("never over the lock screen", 0, info.flags and 0x1800000)
        assertFalse(app.packageManager.getReceiverInfo(ComponentName(app, DeskAskNoReceiver::class.java), 0).exported)
        val km = shadowOf(app.getSystemService(KeyguardManager::class.java))
        val id = ask("delete", a)
        km.setKeyguardLocked(true)
        val s = screen(id)
        assertTrue(s.window.decorView.findNamed("ask:yes")!!.filterTouchesWhenObscured)
        s.tap("ask:yes")
        assertEquals("waiting 0/1 0", state(id))
        assertTrue(there(a))
        // No, from the notification.
        val no = shadowOf(note().actions.single { it.title.toString() == "No" }.actionIntent).savedIntent
        DeskAskNoReceiver().onReceive(app, no)
        assertEquals("denied 0/1 0", state(id))
        // Unlocked now: the yes tapped before goes on, and finds it over.
        km.setKeyguardLocked(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("over", s.says().contains("This request has ended") && there(a))
        assertNull(DeskAsks.shared.live(id))
    }
}
