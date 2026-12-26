package app.videobrowser.player

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.ui.StatsActivity
import app.videobrowser.player.ui.UpdateActivity
import app.videobrowser.player.update.AfterUpdate
import app.videobrowser.player.update.ApkCheck
import app.videobrowser.player.update.UpdateInstaller
import app.videobrowser.player.update.UpdateState
import app.videobrowser.player.update.UpdateStatusReceiver
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBuild
import java.io.File

/** ⬆ Updating from an APK file: the install, Auto Blocker's step, and the one reminder afterwards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class UpdateInstallTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val pm get() = shadowOf(app.packageManager)
    private val state get() = UpdateState(app)
    private val installer get() = app.packageManager.packageInstaller
    private val cert = Signature(byteArrayOf(1, 2, 3))
    private var now = 0L

    @Before fun setUp() {
        Prefs.init(app)
        ShadowBuild.setManufacturer("samsung")
        pm.addActivityIfNotPresent(ComponentName(app, UpdateActivity::class.java))
        pm.getInternalMutablePackageInfo(app.packageName).sign(cert)
        pm.setCanRequestPackageInstalls(true)
        now = ApkCheck.installed(app).versionCode
        UpdateInstaller.listener = null
        UpdateInstaller.abandonOld(app)
        state.clear()
    }

    @After fun tearDown() { UpdateInstaller.listener = null; UpdateInstaller.abandonOld(app); state.clear() }

    private fun PackageInfo.sign(s: Signature) {
        val info = Shadow.newInstanceOf(SigningInfo::class.java)
        shadowOf(info).setSignatures(arrayOf(s))
        signingInfo = info
    }

    /** A copy in the app's storage that Android reads as [version] of [pkg]. */
    private fun apk(version: Long = now + 1, pkg: String = app.packageName, by: Signature = cert): File {
        val f = File(ApkCheck.dir(app).apply { mkdirs() }, "picked7.apk")
        f.writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(5000))
        pm.setPackageArchiveInfo(f.path, PackageInfo().apply { packageName = pkg; longVersionCode = version; versionName = "9.9"; sign(by) })
        return f
    }

    private fun setVersion(v: Long) { pm.getInternalMutablePackageInfo(app.packageName).longVersionCode = v }

    private fun status(session: Int, status: Int, ask: Intent? = null) = UpdateStatusReceiver().onReceive(app,
        Intent(UpdateInstaller.ACTION_STATUS).putExtra(PackageInstaller.EXTRA_SESSION_ID, session)
            .putExtra(PackageInstaller.EXTRA_STATUS, status).apply { if (ask != null) putExtra(Intent.EXTRA_INTENT, ask) })

    private fun nextStarted(): String? = shadowOf(app).nextStartedActivity?.action

    // ---- Reading an APK

    @Test fun theArchivesOwnPackageSignerAndVersionAreRead() {
        val v = ApkCheck.verify(app, apk()) as ApkCheck.Verdict.Update
        assertEquals(now + 1, v.apk.versionCode)
        assertEquals("9.9", v.apk.versionName)
        fun why(f: File) = (ApkCheck.verify(app, f) as ApkCheck.Verdict.Refused).reason
        assertEquals(ApkCheck.Reason.DIFFERENT_SIGNER, why(apk(by = Signature(byteArrayOf(9)))))
        assertEquals(ApkCheck.Reason.WRONG_APP, why(apk(pkg = "some.other.app")))
        assertEquals(ApkCheck.Reason.SAME_VERSION, why(apk(version = now)))
        assertEquals(ApkCheck.Reason.UNREADABLE, why(File(ApkCheck.dir(app), "damaged.apk").apply { writeText("PK no") }))
    }

    // ---- The record

    @Test fun theRecordIsKeptUntilClearedAndOnlyItsOwnInstallEndsIt() {
        assertNull(state.record)
        state.started(83, 5)
        assertEquals(UpdateState.Record(83, 5), UpdateState(app).record)
        state.ended(4)
        assertNotNull("an earlier try's end leaves it", state.record)
        state.ended(5)
        assertNull(state.record)
    }

    @Test fun whatTheRecordMeans() {
        val r = UpdateState.Record(83, 5)
        fun does(r: UpdateState.Record?, now: Long, alive: Boolean = false, samsung: Boolean = true) = AfterUpdate.decide(r, now, alive, samsung)
        assertEquals("never without a record", AfterUpdate.Do.NOTHING, does(null, 84))
        assertEquals(AfterUpdate.Do.REMIND, does(r, 84))
        assertEquals("no Auto Blocker on other phones", AfterUpdate.Do.FORGET, does(r, 84, samsung = false))
        assertEquals("still being installed", AfterUpdate.Do.NOTHING, does(r, 83, alive = true))
        assertEquals("it ended without updating", AfterUpdate.Do.FORGET, does(r, 83))
        assertEquals(AfterUpdate.Do.FORGET, does(r, 82))
    }

    // ---- The reminder

    @Test fun theReminderShowsOnceAfterAnUpdateStartedHere() {
        val a = Robolectric.buildActivity(StatsActivity::class.java).setup().get()
        assertNull("nothing was updated", AfterUpdate.check(a))
        state.started(now, 5)
        setVersion(now + 1)
        val left = apk()
        val d = AfterUpdate.check(a)!!
        assertEquals("Update installed. Turn Auto Blocker back on: Settings > Security and privacy > Auto Blocker.", d.findViewById<TextView>(android.R.id.message)!!.text.toString())
        assertFalse("the copy the update left is gone", left.exists())
        assertNull("not a second one over it", AfterUpdate.check(a))
        // Turned sideways before an answer: the new screen shows it still.
        val b = Robolectric.buildActivity(StatsActivity::class.java).setup().get()
        val again = AfterUpdate.check(b)!!
        again.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, nextStarted())
        assertNull(state.record)
        assertNull("answered: never again", AfterUpdate.check(b))
        setVersion(now + 2)
        assertNull("nor for an update made some other way", AfterUpdate.check(Robolectric.buildActivity(StatsActivity::class.java).setup().get()))
    }

    // ---- Settings

    @Test fun settingsFallsBackWhenNoScreenHasTheSecurityPage() {
        assertTrue(UpdateInstaller.openSecuritySettings(app))
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, nextStarted())
        // Only the ordinary Settings screen here.
        shadowOf(app).checkActivities(true)
        val settings = ComponentName("com.android.settings", "Settings")
        pm.addActivityIfNotPresent(settings)
        pm.addIntentFilterForActivity(settings, android.content.IntentFilter(Settings.ACTION_SETTINGS).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        assertTrue(UpdateInstaller.openSecuritySettings(app))
        assertEquals(Settings.ACTION_SETTINGS, nextStarted())
        pm.removeActivity(settings)
        assertFalse("nothing at all: said, never a crash", UpdateInstaller.openSecuritySettings(app))
    }

    @Test fun samsungPhonesByTheirMaker() {
        for (m in listOf("samsung", "Samsung", "SAMSUNG")) assertTrue(m, UpdateInstaller.isSamsung(m))
        for (m in listOf("Google", "", null, "samsungish")) assertFalse("$m", UpdateInstaller.isSamsung(m))
    }

    // ---- Android's answers

    @Test fun autoBlockerIsNamedOnlyForWhatItMayHaveCaused() {
        fun f(status: Int, samsung: Boolean = true, message: String? = null) = UpdateInstaller.failure(status, message, samsung)
        for (s in listOf(PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE)) {
            assertTrue(f(s).autoBlocker)
            assertFalse(f(s, samsung = false).autoBlocker)
            assertFalse(f(s, samsung = false).text.contains("Auto Blocker"))
        }
        for (s in listOf(PackageInstaller.STATUS_FAILURE_STORAGE, PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, 8))
            assertFalse(f(s).autoBlocker)
        assertTrue("Android said so itself", f(PackageInstaller.STATUS_FAILURE_INVALID, message = "Blocked by Auto Blocker").autoBlocker)
    }

    @Test fun theInstallIsRecordedThenHandedOverAndItsFailureForgetsIt() {
        UpdateInstaller.install(app, apk())
        val r = state.record!!
        assertEquals(now, r.from)
        assertTrue(UpdateInstaller.alive(app, r.session))
        assertEquals(app.packageName, installer.getSessionInfo(r.session)!!.appPackageName)
        // Android's question waits for the screen to be in front.
        status(r.session, PackageInstaller.STATUS_PENDING_USER_ACTION, Intent("confirm"))
        val got = ArrayList<UpdateInstaller.Event>()
        UpdateInstaller.listener = { got += it }
        assertEquals("confirm", (got.single() as UpdateInstaller.Event.Confirm).intent.action)
        // An earlier try's late answer is nobody's.
        status(r.session + 50, PackageInstaller.STATUS_FAILURE_ABORTED)
        assertEquals(1, got.size)
        assertNotNull(state.record)
        status(r.session, PackageInstaller.STATUS_FAILURE_BLOCKED)
        assertTrue((got.last() as UpdateInstaller.Event.Failed).failure.autoBlocker)
        assertNull("not updated: no reminder later", state.record)
    }

    @Test fun successKeepsTheRecordForTheNewVersion() {
        UpdateInstaller.install(app, apk())
        val s = state.record!!.session
        status(s, PackageInstaller.STATUS_SUCCESS)
        assertNotNull(state.record)
        // Even with Android's session gone, once the new version is in.
        setVersion(now + 1)
        UpdateInstaller.abandonOld(app)
        assertNotNull(state.record)
    }

    @Test fun anInstallThatCantBeHandedOverLeavesNoRecordAndNoSession() {
        assertTrue(runCatching { UpdateInstaller.install(app, File(ApkCheck.dir(app), "gone.apk")) }.isFailure)
        assertNull(state.record)
        assertTrue(installer.mySessions.isEmpty())
    }

    // ---- The screen

    private fun View.words(): String = when (this) {
        is ViewGroup -> (0 until childCount).joinToString("\n") { getChildAt(it).words() }
        is TextView -> text.toString()
        else -> ""
    }

    private fun Activity.root(): View = findViewById(android.R.id.content)
    private fun Activity.tap(name: String) { root().findNamed(name)!!.performClick() }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ok()) return
            check(System.currentTimeMillis() < end) { "timed out: $what" }
            Thread.sleep(10)
        }
    }

    /** The screen with a checked copy, as when Android made it anew. */
    private fun ready(): ActivityController<UpdateActivity> {
        val f = apk()
        val c = Robolectric.buildActivity(UpdateActivity::class.java)
        c.create(Bundle().apply { putString("copy", f.name) }).start().resume().visible()
        waitFor("checked") { c.get().root().findNamed("update:install") != null }
        return c
    }

    @Test fun theScreenWalksThroughAutoBlockerPermissionAndInstall() {
        pm.setCanRequestPackageInstalls(false)
        val c = ready()
        val a = c.get()
        var words = a.root().words()
        assertTrue(words, words.contains("Ready to install: VB Player 9.9") && words.contains("Build ${now + 1}"))
        assertTrue(words, words.contains("Turn off Auto Blocker for the install: Settings > Security and privacy > Auto Blocker."))
        assertTrue(words, words.contains("can't see whether Auto Blocker is on"))
        a.tap("update:security")
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, nextStarted())
        // Not allowed to ask yet: Install opens that setting, for this app, and installs nothing.
        a.tap("update:install")
        val i = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, i.action)
        assertEquals(Uri.parse("package:${app.packageName}"), i.data)
        assertNull(state.record)
        c.pause()
        pm.setCanRequestPackageInstalls(true)
        c.resume()
        assertNull(a.root().findNamed("update:unknown"))
        a.tap("update:install")
        waitFor("handed over") { state.record != null }
        val s = state.record!!.session
        status(s, PackageInstaller.STATUS_PENDING_USER_ACTION, Intent("confirm"))
        assertEquals("confirm", nextStarted())
        // Blocked: said, and Auto Blocker's step again, the copy still there to try again.
        status(s, PackageInstaller.STATUS_FAILURE_BLOCKED)
        words = a.root().words()
        assertTrue(words, words.contains("Auto Blocker does that while it's on"))
        assertNotNull(a.root().findNamed("update:autoblocker"))
        assertNotNull(a.root().findNamed("update:install"))
        // Left: the copy goes, and nothing is waiting.
        a.finish()
        c.pause().stop().destroy()
        assertEquals(0, ApkCheck.dir(app).listFiles()!!.size)
        assertTrue(installer.mySessions.isEmpty())
        assertFalse(UpdateActivity.open)
    }

    /** Android ended the app to replace it, then made the screen anew in the new version. */
    private fun madeAnewUpdated(): ActivityController<UpdateActivity> {
        val f = apk()
        state.started(now, 5)
        setVersion(now + 1)
        val c = Robolectric.buildActivity(UpdateActivity::class.java)
        c.create(Bundle().apply { putString("copy", f.name) }).start().resume().visible()
        // Long enough for a check of the copy, were one started, to answer.
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("the installed copy is gone", f.exists())
        return c
    }

    private fun Activity.saysUpdated() {
        assertNotNull(root().words(), root().findNamed("update:done"))
        assertNull(root().words(), root().findNamed("update:problem"))
        assertNull(root().findNamed("update:pick"))
        assertTrue(root().words(), root().words().contains("already running"))
    }

    @Test fun theScreenMadeAnewAfterTheUpdateSaysItWentThroughAndReminds() {
        val c = madeAnewUpdated()
        c.get().saysUpdated()
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing)
        assertEquals(AfterUpdate.TEXT, d.findViewById<TextView>(android.R.id.message)!!.text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(state.record)
        // Turned sideways once answered: still done, not reminded again.
        c.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        c.get().saysUpdated()
        assertFalse((org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
        c.get().finish(); c.pause().stop().destroy()
    }

    @Test fun theScreenMadeAnewAfterTheUpdateOnOtherPhonesOnlySaysSo() {
        ShadowBuild.setManufacturer("Google")
        org.robolectric.shadows.ShadowDialog.reset()
        val c = madeAnewUpdated()
        c.get().saysUpdated()
        assertNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
        assertNull("nothing left to remind of", state.record)
        c.get().finish(); c.pause().stop().destroy()
    }

    @Test fun comingBackBeforeAndroidsAnswerArrivesKeepsTheRecordForIt() {
        val c = ready()
        val a = c.get()
        c.pause()
        // Cancelled: Android's session is gone before it says so.
        state.started(now, 5)
        assertFalse(UpdateInstaller.alive(app, 5))
        c.resume()
        assertNotNull(state.record)
        status(5, PackageInstaller.STATUS_FAILURE_ABORTED)
        assertNotNull(a.root().findNamed("update:problem"))
        a.finish(); c.pause().stop().destroy()
    }

    @Test fun otherPhonesSeeNoAutoBlockerStep() {
        ShadowBuild.setManufacturer("Google")
        val c = ready()
        assertNull(c.get().root().findNamed("update:autoblocker"))
        assertFalse(c.get().root().words().contains("Auto Blocker"))
        c.get().finish(); c.pause().stop().destroy()
    }

    @Test fun aPickedFileThatIsNoUpdateIsRefusedAndNothingKept() {
        val c = Robolectric.buildActivity(UpdateActivity::class.java).setup()
        val a = c.get()
        fun pick(bytes: ByteArray, says: String) {
            val uri = Uri.parse("content://downloads/${bytes.size}")
            shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
            a.picked(uri)
            waitFor(says) { a.root().words().contains(says) }
            assertEquals(0, ApkCheck.dir(app).listFiles()!!.size)
            assertNull(a.root().findNamed("update:install"))
        }
        pick("a picture".toByteArray(), "isn't an app file")
        pick("PK\u0003\u0004 damaged".toByteArray(), "can't read that file as an app")
        a.finish(); c.pause().stop().destroy()
    }
}
