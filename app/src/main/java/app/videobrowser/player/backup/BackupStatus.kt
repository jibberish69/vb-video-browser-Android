package app.videobrowser.player.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.jobs.NightState
import app.videobrowser.player.jobs.StoreWindow
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 💾 What the owner chose for the PC backups, and how the **public part** last went
 * (docs/ROADMAP-5.md §3.1, §3.4). Everything read or said here is the same whatever is in the
 * private area: Settings' status line, the notification and Back up now come from this alone.
 * The private chain's state is in [PrivateState], read only inside the REAL private area.
 */
object BackupStatus {
    private const val FILE = "backup"
    val KEEPS = listOf(3, 7, 14, 30)
    const val KEEP = 7
    const val NIGHT_MS = 24L * 60 * 60_000
    /** A public part this old is due again. */
    const val DUE_MS = 20L * 60 * 60_000
    /** After this many nights without a public backup the owner is told, once a week at most. */
    const val NIGHTS = 3
    private const val WEEK_MS = 7 * NIGHT_MS
    private const val CHANNEL = "backups"
    const val NOTE = 45140

    /** Why the public part last failed. */
    enum class Failure { UNREACHABLE, PC_FULL, FAILED }

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun night(c: Context) = c.getSharedPreferences(NightState.FILE, Context.MODE_PRIVATE)

    /* ---------- the choices ---------- */

    fun keep(c: Context): Int = prefs(c).getInt("keep", KEEP).takeIf { it in KEEPS } ?: KEEP
    fun setKeep(c: Context, n: Int) { require(n in KEEPS); prefs(c).edit().putInt("keep", n).apply() }

    /** ⚙ Reset to defaults: how many are kept. Which PC keeps the backups is not a setting to reset. */
    fun resetToDefaults(c: Context) { prefs(c).edit().remove("keep").apply() }

    /** The store PC's record, or null: none picked, or no longer paired. */
    fun storePc(c: Context): DeskPairing.Device? {
        val id = StoreWindow.storePcId(c) ?: return null
        return runCatching { DeskPairing.get(c).devices().firstOrNull { it.id == id && it.kind == DeskPairing.PC } }.getOrNull()
    }

    /** The paired PCs one of which may keep the backups. */
    fun pcs(c: Context): List<DeskPairing.Device> =
        runCatching { DeskPairing.get(c).devices().filter { it.kind == DeskPairing.PC } }.getOrDefault(emptyList())

    /**
     * Picks the store PC (null: none, backups are off). Another PC than before starts from
     * nothing: what was recorded of the old one is dropped (§3.4). Not on the main thread's hot path: it deletes files.
     */
    fun setStorePc(c: Context, d: DeskPairing.Device?, now: Long = System.currentTimeMillis()) {
        val before = prefs(c).getString("fp", null)
        StoreWindow.setStorePc(c, d?.id)
        val e = prefs(c).edit()
        if (d == null) { e.remove("since").apply(); return }
        if (d.fp != before) {
            BackupIndex.forget(c)
            PrivateState.forget(c)
            night(c).edit().remove("backup.good").remove("backup.bad").remove("backup.dates").apply()
        }
        e.putString("fp", d.fp).putLong("since", now).apply()
    }

    /* ---------- how the public part went ---------- */

    fun lastGood(c: Context): Long = night(c).getLong("backup.good", 0L)
    fun failure(c: Context): Failure? = night(c).getString("backup.bad", null)?.let { n -> Failure.values().firstOrNull { it.name == n } }

    fun good(c: Context, now: Long) { night(c).edit().putLong("backup.good", now).remove("backup.bad").apply() }
    fun bad(c: Context, why: Failure) { night(c).edit().putString("backup.bad", why.name).apply() }

    /** The dates of the backups on the PC, newest first, as it last said (nothing else of its list is kept). */
    fun dates(c: Context): List<Long> = runCatching {
        JSONArray(night(c).getString("backup.dates", "[]")).let { a -> List(a.length()) { a.getLong(it) } }
    }.getOrDefault(emptyList())
    fun setDates(c: Context, dates: List<Long>) { night(c).edit().putString("backup.dates", JSONArray(dates).toString()).apply() }

    fun publicDue(c: Context, now: Long): Boolean = lastGood(c).let { it == 0L || now - it >= DUE_MS || it > now }

    /** Whole nights without a public backup: since the last one, or since the PC was picked. */
    fun nightsWithout(c: Context, now: Long): Int {
        val from = lastGood(c).takeIf { it > 0 } ?: prefs(c).getLong("since", 0L)
        return if (from <= 0 || now < from) 0 else ((now - from) / NIGHT_MS).toInt()
    }

    fun date(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH).withZone(zone).format(Instant.ofEpochMilli(at))

    /** Settings' one status line: about the public part only. */
    fun line(c: Context, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val pc = storePc(c) ?: return if (pcs(c).isEmpty()) "Pair a PC with VB Desk first." else "Pick the PC that keeps the backups."
        val nights = nightsWithout(c, now)
        val bad = failure(c)
        val good = lastGood(c)
        return when {
            bad == Failure.PC_FULL -> "Your PC is out of space for backups"
            nights >= NIGHTS -> "No backup for $nights nights: " + when (bad) {
                Failure.FAILED -> "the last one didn't finish"
                else -> "your PC wasn't reachable"
            }
            good > 0 -> "Last backup: ${date(good, zone)} to ${pc.name}"
            else -> "No backup yet. The first is made tonight, while the phone charges on your home Wi-Fi."
        }
    }

    /**
     * The notification after [NIGHTS] nights without a public backup, one a week at most: no other
     * detail. Asked on every run of the home job. True when it was shown.
     */
    fun notice(c: Context, now: Long): Boolean {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return false
        if (StoreWindow.storePcId(c) == null || nightsWithout(c, now) < NIGHTS) { nm.cancel(NOTE); return false }
        val told = prefs(c).getLong("told", 0L)
        if (told in 1..now && now - told < WEEK_MS) return false
        prefs(c).edit().putLong("told", now).apply()
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Backups to your PC", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, NOTE, Intent(c, app.videobrowser.player.ui.BackupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        return runCatching {
            nm.notify(NOTE, NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_grid)
                .setContentTitle("VB Player couldn't back up for $NIGHTS nights").setContentIntent(open).setAutoCancel(true).build())
        }.isSuccess
    }

    /* ---------- 🔒 including the private area ---------- */

    /** What the private chain does now. */
    enum class Include {
        /** Not included (never was, or turned off): nothing private is in the next backups. */
        OFF,
        /** Included, but the vault key can't be used now (gone, unreadable, or its backup isn't checked): what is on the PC stays as it is. */
        PAUSED,
        ON,
    }

    private fun vault(c: Context) = c.getSharedPreferences("pcvault", Context.MODE_PRIVATE)

    /** Turned on or off in the REAL private area, and kept with the PC vault's own settings. */
    fun included(c: Context): Boolean = vault(c).getBoolean("backupPrivate", false)
    fun setIncluded(c: Context, on: Boolean) { vault(c).edit().putBoolean("backupPrivate", on).apply(); PrivateState.edit(c) { it.pending = true } }

    /** Are private videos on the PC now, in any backup it keeps (or can't that be told)? They need the vault key. */
    fun privateOnPc(c: Context): Boolean = runCatching { BackupIndex.keyDependents.generations(c).isNotEmpty() }.getOrDefault(true)

    /** The owner gives up the private backups: no longer included, and nothing on the PC needs the vault key any more. */
    fun giveUpPrivate(c: Context) { BackupIndex.giveUp(c); setIncluded(c, false); PrivateState.edit(c) { it.last = 0; it.sentAt = 0; it.sent = 0; it.total = 0; it.damaged = 0; it.failure = null } }

    fun include(c: Context): Include = when {
        !included(c) -> Include.OFF
        VaultKey.backedUp(c) && VaultKey.generation(c) != null -> Include.ON
        else -> Include.PAUSED
    }

    /** ⚙ Clears everything of the backups' own settings (tests). */
    internal fun resetForTest(c: Context) { prefs(c).edit().clear().commit(); PrivateState.resetForTest() }
}

/**
 * 🔒 The private chain's own state (docs/ROADMAP-5.md §3.4), in `noBackupFilesDir/backup/private.bin`,
 * wrapped. Shown only inside the REAL private area; the runner reads it to know whether there is
 * more to send.
 */
class PrivateState private constructor() {
    /** When every private video was last on the PC. */
    var last = 0L
    /** When the last chain was committed: until a set after it lists its videos, they can't be restored. */
    var sentAt = 0L
    /** `pc_full`, `failed`, `unreachable`, or null. */
    var failure: String? = null
    /** How many of the private videos' bytes are on the PC, of how many. */
    var sent = 0L
    var total = 0L
    /** Private videos whose copy on the PC failed a check and that can't be sent again now (their file isn't here, or can't be read). */
    var damaged = 0
    /** More of the chain is to be sent (or the choice changed): the next window goes on with it. */
    var pending = false
    /** Which videos were private at the last public commit (`HMAC(Dk, key)`, cut short): one that isn't among them makes a new one due. */
    var known: Set<String> = emptySet()
    /** A video became private since the last public commit: the PC's plain records still name it (§0.5). */
    var stale = false

    private fun json() = JSONObject().put("last", last).put("sentAt", sentAt).put("fail", failure).put("sent", sent).put("total", total).put("damaged", damaged).put("pending", pending)
        .put("known", JSONArray(known.toList())).put("stale", stale)

    companion object {
        private var shared: PrivateState? = null
        private fun file(c: Context) = File(BackupKeys.dir(c), "private.bin")

        private fun load(c: Context): PrivateState = shared ?: PrivateState().apply {
            runCatching {
                val o = JSONObject(String(BackupKeys.read(file(c))!!, Charsets.UTF_8))
                last = o.optLong("last"); sentAt = o.optLong("sentAt"); failure = o.optString("fail").ifEmpty { null }; sent = o.optLong("sent"); total = o.optLong("total"); damaged = o.optInt("damaged")
                pending = o.optBoolean("pending"); stale = o.optBoolean("stale")
                known = o.optJSONArray("known")?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.getString(it) } }.orEmpty()
            }
        }.also { shared = it }

        /** Reads it with [f]. */
        @Synchronized fun <T> read(c: Context, f: (PrivateState) -> T): T = f(load(c))

        /** Changes it with [f] and keeps it. */
        @Synchronized
        fun edit(c: Context, f: (PrivateState) -> Unit) {
            val s = load(c)
            f(s)
            runCatching { BackupKeys.write(file(c), s.json().toString().toByteArray(Charsets.UTF_8)) }
        }

        @Synchronized fun forget(c: Context) { shared = null; file(c).delete() }
        @Synchronized internal fun resetForTest() { shared = null }

        /** How a private video goes here and in [known]. */
        fun short(h: String) = h.take(16)
    }
}

/**
 * 🔒 A video became private (docs/ROADMAP-5.md §0.5, step 4): the plain records file on the store PC
 * still names it, so the next window makes a new public backup at once, without it, even when
 * one isn't due yet. Run again for the same videos it finds nothing to do.
 */
object BackupPrivacyStep : PrivacyShift.Step {
    override val name = "backup"
    override fun becamePrivate(context: Context, keys: Set<String>) {
        if (BackupStatus.lastGood(context) == 0L) return
        val known = PrivateState.read(context) { if (it.stale) null else it.known } ?: return
        if (keys.any { k -> DerivedKey.name(context, k)?.let { PrivateState.short(it) !in known } != false })
            PrivateState.edit(context) { it.stale = true }
    }

    /** The private videos now, as [PrivateState.known] keeps them. */
    internal fun knownNow(c: Context): Set<String> =
        Store.all(Store.Viewer(private = true, decoy = false)).mapNotNullTo(HashSet()) { r -> DerivedKey.name(c, r.ref.key)?.let(PrivateState::short) }
}
