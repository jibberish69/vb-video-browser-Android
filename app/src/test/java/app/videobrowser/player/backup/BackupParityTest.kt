package app.videobrowser.player.backup

import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskServerHolder
import app.videobrowser.player.jobs.NightRunner
import app.videobrowser.player.jobs.NightTasks
import app.videobrowser.player.jobs.StoreWindow
import app.videobrowser.player.jobs.UserTransferJob
import app.videobrowser.player.pcvault.DecoyKeyBox
import app.videobrowser.player.pcvault.PcVaultActivity
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.ui.BackupActivity
import app.videobrowser.player.ui.PrivateBackupDialog
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Config

/**
 * 🎭 What is said about backups outside the REAL private area is the same with 50 GB of private
 * video still to send as with none, whichever PIN is open, and the decoy private area's entry is
 * the REAL-empty one (docs/ROADMAP-5.md §3.5, §3.8 `BackupParityTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupParityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val now = 1_765_800_000_000L

    @Before fun setUp() {
        BackupRig.fresh(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        DeskPairing.resetForTest(); DeskPairing.wrap = VaultKey.wrap
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        val p = DeskPairing.get(app); val me = DeskIdentity.software("VB Desk"); val fp = ByteArray(32) { 1 }
        val code = p.newCode()
        val d = (p.tryPair(DeskMath.b64u(DeskMath.desktopProof(code, fp, me.fingerprint)), "VB Desk on DESKTOP-1", fp, me.fingerprint) as DeskPairing.Result.Paired).device
        BackupStatus.setStorePc(app, d, now)
        Privacy.setPin("2468"); Privacy.setDecoyPin("1357")
        BackupNow.start = { UserTransferJob.Companion.Started.JOB }
    }

    @After fun tearDown() {
        Privacy.resetForTest()
        BackupRig.clean(app)
        DeskPairing.resetForTest()
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        app.getSystemService(NotificationManager::class.java).cancelAll()
    }

    /** A private area whose 50 GB are still to be sent, and whose last try failed. */
    private fun fillThePrivateArea() {
        BackupRig.video(app, "secret.mp4", 100)
        BackupRig.include(app)
        PrivateState.edit(app) { it.total = 50L shl 30; it.sent = 12L shl 30; it.pending = true; it.failure = "pc_full"; it.last = now - BackupStatus.NIGHT_MS }
    }

    private fun texts(v: View): List<String> = (if (v is TextView) listOf(v.text.toString()) else emptyList()) +
        (if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList())
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Everything Settings says and does about backups, over the days of a story. */
    private fun outside(): List<Any?> {
        val out = ArrayList<Any?>()
        app.getSharedPreferences("night", 0).edit().clear().commit(); app.getSharedPreferences("backup", 0).edit().remove("told").commit()
        val nm = app.getSystemService(NotificationManager::class.java)
        fun look(at: Long) {
            out.add(BackupStatus.line(app, at))
            out.add(BackupStatus.notice(app, at))
            out.add(shadowOf(nm).allNotifications.map { it.extras.getString("android.title") + it.extras.getString("android.text") })
            val a = Robolectric.buildActivity(BackupActivity::class.java).setup()
            out.add(texts(a.get().window.decorView))
            a.pause().stop().destroy()
        }
        look(now)
        BackupStatus.good(app, now); look(now + 3_600_000)
        for (n in 1..4) { BackupStatus.bad(app, BackupStatus.Failure.UNREACHABLE); look(now + n * BackupStatus.NIGHT_MS) }
        look(now + 12 * BackupStatus.NIGHT_MS)
        BackupStatus.bad(app, BackupStatus.Failure.PC_FULL); look(now + 13 * BackupStatus.NIGHT_MS)
        BackupStatus.good(app, now + 14 * BackupStatus.NIGHT_MS); look(now + 14 * BackupStatus.NIGHT_MS)
        return out
    }

    @Test fun settingsAndTheNotificationSayTheSameWhateverIsPrivate() {
        val none = outside()
        assertTrue(none.contains("Last backup: Mon 15 Dec, 12:00 to VB Desk on DESKTOP-1"))
        assertTrue(none.contains("No backup for 3 nights: your PC wasn't reachable"))
        assertTrue(none.contains("Your PC is out of space for backups"))
        assertTrue(none.any { it == listOf("VB Player couldn't back up for 3 nights" + "null") })
        assertEquals("once a week at most", 2, none.count { it == true })
        fillThePrivateArea()
        assertEquals(none, outside())
        assertTrue(Privacy.open("2468")); assertEquals(none, outside()); Privacy.lock(LockCause.MANUAL)
        assertTrue(Privacy.open("1357")); assertEquals(none, outside()); Privacy.lock(LockCause.MANUAL)
        assertFalse(none.toString().contains("rivate"))
    }

    @Test fun whatIsPrivateUnderWayShowsNowhereOutside() {
        fillThePrivateArea()
        fun screen(): List<String> { val a = Robolectric.buildActivity(BackupActivity::class.java).setup(); return texts(a.get().window.decorView).also { a.pause().stop().destroy() } }
        val before = screen()
        BackupNow.ask(app, BackupNow.Ask.Private); BackupNow.ask(app, BackupNow.Ask.Restore("s", private = true))
        assertEquals(before, screen())
        BackupNow.ask(app, BackupNow.Ask.Public)
        assertTrue(screen().contains("Backing up now…"))
    }

    @Test fun theNightsPublicStateHoldsNothingOfThePrivateChain() {
        fillThePrivateArea()
        val all = listOf("night", "backup", "store_pc").flatMap { f -> app.getSharedPreferences(f, 0).all.map { "$f ${it.key}=${it.value}" } }
        assertFalse(all.joinToString(), all.any { it.contains("rivate") || it.contains("chain") || it.contains("sent") })
    }

    /* ---------- the private area's entry ---------- */

    private val host get() = Robolectric.buildActivity(BackupActivity::class.java).setup().get()

    private fun entry(): Pair<List<String>, String?> {
        val h = host
        shadowOf(app).clearNextStartedActivities(); shadowOf(h).clearNextStartedActivities()
        val d = PrivateBackupDialog.open(h); idle()
        val said = d?.let { texts(it.window!!.decorView) }.orEmpty()
        val next = shadowOf(h).nextStartedActivity?.component?.className
        d?.dismiss()
        return said to next
    }

    @Test fun withoutAKeyTheEntryLeadsToTheKeyScreenUnderBothPins() {
        assertNull("locked: nothing at all", PrivateBackupDialog.open(host))
        assertTrue(Privacy.open("2468"))
        val real = entry()
        assertEquals(PcVaultActivity::class.java.name, real.second)
        // A key whose backup isn't checked isn't enough.
        assertTrue(VaultKey.set(app, BackupRig.K)); assertEquals(PcVaultActivity::class.java.name, entry().second)
        Privacy.lock(LockCause.MANUAL)
        fillThePrivateArea()
        assertTrue(Privacy.open("1357"))
        assertEquals(real, entry())
    }

    @Test fun withADecoyKeyTheEntryIsTheEmptyAreasAndKeepsNothing() {
        assertTrue(Privacy.open("2468"))
        assertTrue(VaultKey.set(app, BackupRig.K)); VaultKey.recordVerified(app)
        val off = entry()
        assertNull(off.second)
        BackupStatus.setIncluded(app, true)
        val on = entry()
        assertTrue(on.first.toString(), on.first.contains("No private backup yet."))
        Privacy.lock(LockCause.MANUAL)
        fillThePrivateArea()
        assertTrue(Privacy.open("1357"))
        assertTrue(DecoyKeyBox.set(ByteArray(32) { 9 })); DecoyKeyBox.recordVerified()
        assertEquals(off, entry())
        val d = PrivateBackupDialog.open(host)!!; idle()
        (d.window!!.decorView.findNamed("pbackup:include") as androidx.appcompat.widget.SwitchCompat).isChecked = true; idle()
        assertEquals(on.first, texts(d.window!!.decorView)); d.dismiss()
        // The real flag was never touched, and the decoy's goes with its session.
        BackupStatus.setIncluded(app, false)
        assertTrue(DecoyMemory.get(PrivateBackupDialog.DECOY).included)
        Privacy.lock(LockCause.MANUAL)
        assertTrue(Privacy.open("1357"))
        assertFalse(DecoyMemory.get(PrivateBackupDialog.DECOY).included)
        assertFalse(BackupStatus.included(app))
    }

    @Test fun insideRealItSaysHowFarItIsAndWhatFailed() {
        fillThePrivateArea()
        assertTrue(Privacy.open("2468"))
        val said = entry().first
        assertTrue(said.toString(), said.contains("Last private backup: Sun 14 Dec, 12:00"))
        assertTrue(said.toString(), said.any { it.contains("sent") && it.contains("50") && it.contains("12") })
        assertTrue(said.contains("Your PC is out of space for the private part."))
    }

    @Test fun aLostKeyLeavesTheWayToGiveTheBackupsUp() {
        fillThePrivateArea()
        BackupIndex.get(app, BackupStatus.storePc(app)!!.fp).apply { segs["0".repeat(32)] = BackupIndex.SegRec(5, VaultKey.generation(app)!!, at = 1) }
        app.getSharedPreferences("pcvault", 0).edit().remove("key").remove("keyDigest").commit()
        assertTrue(Privacy.open("2468"))
        val (said, next) = entry()
        assertNull(next)
        assertTrue(said.toString(), said.any { it.contains("Delete the private backups") } && said.any { it.contains("key isn't ready") })
        Privacy.lock(LockCause.MANUAL)
        assertTrue(Privacy.open("1357"))
        assertEquals("the decoy's is the key screen", PcVaultActivity::class.java.name, entry().second)
    }

    /* ---------- the tasks ---------- */

    @Test fun theNightTaskIsDueWithAStorePcAndAnOldBackupOrMoreToSend() {
        BackupStatus.good(app, now)
        assertFalse(BackupTask.due(app, now + 3_600_000))
        assertTrue(BackupTask.due(app, now + BackupStatus.DUE_MS))
        PrivateState.edit(app) { it.pending = true }
        assertTrue(BackupTask.due(app, now + 3_600_000))
        StoreWindow.setStorePc(app, null)
        assertFalse(BackupTask.due(app, now + 9 * BackupStatus.NIGHT_MS))
        assertEquals(NightRunner.HOME, NightRunner.jobFor(BackupTask))
        assertFalse("only a tap starts it", BackupNow.due(app, now))
    }

    @Test fun anotherStorePcStartsOver() {
        fillThePrivateArea(); BackupStatus.good(app, now)
        BackupIndex.get(app, "x").save(app)
        val p = DeskPairing.get(app); val me = DeskIdentity.software("VB Desk 2"); val fp = ByteArray(32) { 1 }
        val d = (p.tryPair(DeskMath.b64u(DeskMath.desktopProof(p.newCode(), fp, me.fingerprint)), "VB Desk on OTHER", fp, me.fingerprint) as DeskPairing.Result.Paired).device
        BackupStatus.setStorePc(app, d, now)
        assertEquals(0L, BackupStatus.lastGood(app))
        assertFalse(BackupIndex.file(app).exists())
        assertEquals(0L, PrivateState.read(app) { it.last })
        assertTrue("what the owner chose in the private area stays", BackupStatus.included(app))
        assertNotNull(BackupStatus.storePc(app))
    }

    @Test fun backUpNowGoesAheadOfAPrivateOneUnderWay() {
        val r = BackupRig(app, tmp.newFolder())
        val pc = BackupPc(r).start()
        try {
            repeat(2) { BackupRig.video(app, "v$it.mp4", 6 * 1024 * 1024) }
            BackupRig.include(app)
            assertEquals(BackupHub.End.DONE, r.hub.backUp(true, false, true) { false }); pc.settle()
            // Under a private one: the owner taps Back up now while its first segment is on the way.
            pc.before = { n, _ -> if (n == 1) { BackupNow.ask(app, BackupNow.Ask.Public) }; Thread.sleep(150); true }
            BackupNow.ask(app, BackupNow.Ask.Private)
            val sets = pc.sets.size
            assertTrue("it makes way", BackupNow.run(app) { false })
            assertTrue(BackupNow.busy(BackupNow.Ask.Private))
            assertTrue("then the public one", BackupNow.run(app) { false })
            assertEquals(BackupHub.End.DONE, BackupNow.ended(BackupNow.Ask.Public))
            pc.settle(); assertEquals(sets + 1, pc.sets.size)
            assertTrue(pc.chains.isEmpty())
            pc.before = { _, _ -> true }
            assertFalse("then it goes on", BackupNow.run(app) { false })
            assertEquals(BackupHub.End.DONE, BackupNow.ended(BackupNow.Ask.Private))
            // And ends with a set that lists it all.
            assertEquals(r.wall, PrivateState.read(app) { it.last })
            assertFalse(BackupNow.run(app) { false })
        } finally { pc.stop(); r.stop() }
    }

    /* ---------- 🎭 the private area's restore ---------- */

    @Test fun aRestoreInADecoySessionSaysWhatAnEmptyAreaSays() {
        val r = BackupRig(app, tmp.newFolder())
        val pc = BackupPc(r).start()
        fun does(a: BackupNow.Ask) { assertTrue(BackupNow.ask(app, a)); while (BackupNow.run(app) { false }) {}; pc.settle(); r.wall += 3_600_000 }
        /** The steps anyone with a PIN can take, and everything the entry says after each. */
        fun story(real: Boolean): List<String> {
            val out = ArrayList<String>()
            fun say(step: String) { out += "$step: ${entry().first.map { it.replace(Regex("\\w{3} \\d+ \\w{3}, \\d\\d:\\d\\d"), "<date>") }}" }
            fun restore(set: BackupPc.Set, step: String) {
                does(BackupNow.Ask.Restore(set.setId, private = true, decoy = !real)); say(step)
            }
            fun key(b: Byte) {
                if (real) { assertTrue(VaultKey.set(app, ByteArray(32) { b })); VaultKey.recordVerified(app) }
                else { assertTrue(DecoyKeyBox.set(ByteArray(32) { b })); DecoyKeyBox.recordVerified() }
            }
            fun include(on: Boolean) { val d = PrivateBackupDialog.open(host)!!; idle(); (d.window!!.decorView.findNamed("pbackup:include") as androidx.appcompat.widget.SwitchCompat).isChecked = on; idle(); d.dismiss() }
            val before = pc.sets[0]
            key(5); restore(before, "one from before there was a key")
            does(BackupNow.Ask.Public); restore(pc.sets[0], "one without the private area")
            include(true); say("on")
            does(if (real) BackupNow.Ask.Private else BackupNow.Ask.Decoy); say("backed up")
            val mine = pc.sets[0]
            restore(mine, "restored")
            BackupRestore.free = { BackupRestore.ROOM - 1 }; restore(mine, "no space"); BackupRestore.free = { Long.MAX_VALUE }
            does(BackupNow.Ask.Public); restore(pc.sets[0], "one from Settings")
            include(false); does(BackupNow.Ask.Public); restore(pc.sets[0], "one after it was turned off")
            key(6); restore(mine, "with another key")
            key(5); restore(mine, "with the first key again")
            return out
        }
        try {
            BackupRestore.free = { Long.MAX_VALUE }
            does(BackupNow.Ask.Public)
            assertTrue(Privacy.open("2468"))
            val real = story(real = true)
            assertEquals(1, real.count { it.startsWith("restored: ") && it.contains("Restored the private area: 0 videos back") })
            Privacy.lock(LockCause.MANUAL)
            // The same phone, now with something in the real area, under the other PIN.
            BackupStatus.setIncluded(app, false); app.getSharedPreferences("pcvault", 0).edit().clear().commit()
            PrivateState.forget(app); pc.sets.clear(); BackupIndex.forget(app)
            does(BackupNow.Ask.Public)
            assertTrue(Privacy.open("1357"))
            assertEquals(real.joinToString("\n"), story(real = false).joinToString("\n"))
        } finally { pc.stop(); r.stop() }
    }

    /* ---------- a transfer that ends without doing it ---------- */

    private fun later(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    @Test fun whatNoTransferDoesIsSaidToHaveFailed() {
        var alive = true
        BackupNow.alive = { alive }
        assertTrue(Privacy.open("2468"))
        val asks = listOf(BackupNow.Ask.Public, BackupNow.Ask.Private, BackupNow.Ask.Restore("s", private = false))
        asks.forEach { BackupNow.ask(app, it) }
        // The transfer runs, but its window can't open.
        UserTransferJob.tasks = { listOf(BackupNow) }; UserTransferJob.windows = { null }
        try { assertFalse(UserTransferJob.work(app, BackupNow.id) { false }) } finally {
            UserTransferJob.tasks = { NightTasks.all }
            UserTransferJob.windows = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }
        }
        later(60_000); assertTrue("still waiting for Android", asks.all(BackupNow::busy))
        alive = false
        var told = 0; BackupNow.listeners += { told++ }
        later(10_000)
        assertTrue(asks.none(BackupNow::busy)); assertTrue(told > 0)
        assertTrue(asks.all { BackupNow.ended(it) == BackupHub.End.UNREACHABLE })
        assertEquals(BackupRestore.UNREACHABLE, BackupRestore.public!!.text)
        assertEquals(BackupStatus.Failure.UNREACHABLE, BackupStatus.failure(app))
        val a = Robolectric.buildActivity(BackupActivity::class.java).setup()
        assertTrue(texts(a.get().window.decorView).contains("Nothing was backed up: your PC wasn't reachable."))
        a.pause().stop().destroy()
        // Asked again, it is watched again.
        BackupNow.ask(app, BackupNow.Ask.Public); later(10_000)
        assertFalse(BackupNow.busy(BackupNow.Ask.Public))
    }

    @Test fun whatAndroidStoppedGoesOnWhenItRunsTheTransferAgain() {
        val r = BackupRig(app, tmp.newFolder())
        val pc = BackupPc(r).start()
        try {
            var alive = true
            BackupNow.alive = { alive }
            BackupNow.ask(app, BackupNow.Ask.Public)
            BackupNow.run(app) { true }
            assertTrue("kept", BackupNow.busy(BackupNow.Ask.Public)); assertNull(BackupNow.ended(BackupNow.Ask.Public))
            // Stopped and not back in the queue yet, for a moment.
            alive = false; later(3_500); alive = true; later(30_000)
            assertTrue(BackupNow.busy(BackupNow.Ask.Public))
            assertFalse(BackupNow.run(app) { false }); pc.settle()
            assertEquals(1, pc.sets.size); assertEquals(BackupHub.End.DONE, BackupNow.ended(BackupNow.Ask.Public))
            // The owner's own stop: Android doesn't run it again.
            BackupNow.ask(app, BackupNow.Ask.Restore(pc.sets[0].setId, private = false))
            BackupNow.run(app) { true }
            alive = false; later(10_000)
            assertFalse(BackupNow.busyRestore(private = false))
            assertTrue(BackupRestore.public!!.text, BackupRestore.public!!.text.startsWith("Stopped before the end"))
        } finally { pc.stop(); r.stop() }
    }

    @Test fun theOldPcsHashRecordsGoWithIt() {
        val chunks = ChunkHashes.dirIn(app.noBackupFilesDir)
        val r = BackupRig(app, tmp.newFolder())
        val pc = BackupPc(r).start()
        try {
            repeat(2) { BackupRig.video(app, "v$it.mp4", 3 * 1024 * 1024) }
            BackupRig.include(app)
            assertEquals(BackupHub.End.DONE, r.hub.backUp(true, true, false) { false }); pc.settle()
        } finally { pc.stop(); r.stop() }
        val old = chunks.listFiles()!!.map { it.name }.toSet()
        assertTrue("two videos and their segments", old.size >= 4)
        BackupStatus.setIncluded(app, false)
        BackupIndex.forget(app); BackupIndex.resetForTest()
        // The next session with the new PC, long after the last one with the old.
        val b = BackupRig(app, tmp.newFolder())
        val pcB = BackupPc(b).start()
        try {
            assertEquals(BackupHub.End.DONE, b.hub.backUp(true, true, false) { false }); pcB.settle()
            val now = chunks.listFiles()!!.map { it.name }.toSet()
            assertEquals("nothing of the old PC", emptySet<String>(), now intersect old)
            assertEquals("only the new one's sealed records, until its next session", 1, now.size)
            assertTrue(java.io.File(BackupKeys.dir(app), "meta").list().isNullOrEmpty())
        } finally { pcB.stop(); b.stop() }
    }
}
