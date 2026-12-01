package app.videobrowser.player.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.documentfile.provider.DocumentFile
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors

/** A user-selected document tree holds dated, independently restorable public-library snapshots. */
object ScheduledBackup {
    private const val JOB = 45109
    private const val PREF = "scheduled-library-backup"
    private val mutex = Any()
    private val stamp = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss").withZone(ZoneOffset.UTC)
    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    fun days(c: Context) = prefs(c).getInt("days", 0)
    fun last(c: Context) = prefs(c).getString("status", null)

    fun configure(c: Context, tree: Uri, days: Int): Boolean = synchronized(mutex) {
        require(days == 1 || days == 7)
        val folder = DocumentFile.fromTreeUri(c, tree)
        if (folder?.canWrite() != true) return false
        val token = UUID.randomUUID().toString()
        val extras = android.os.PersistableBundle().apply { putString("generation", token) }
        val job = JobInfo.Builder(JOB, ComponentName(c, BackupJob::class.java))
            .setPeriodic(days * 86_400_000L).setPersisted(true).setExtras(extras).build()
        val scheduler = c.getSystemService(JobScheduler::class.java) ?: return false
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) return false
        prefs(c).edit().putString("tree", tree.toString()).putInt("days", days)
            .putString("generation", token).remove("status").apply()
        true
    }

    fun disable(c: Context) = synchronized(mutex) {
        c.getSystemService(JobScheduler::class.java)?.cancel(JOB)
        prefs(c).edit().clear().apply()
    }

    internal fun current(c: Context, generation: String?) =
        generation != null && prefs(c).getString("generation", null) == generation

    internal fun write(c: Context, generation: String?, stopped: () -> Boolean): Boolean {
        val tree = synchronized(mutex) {
            if (!current(c, generation)) return true
            prefs(c).getString("tree", null) ?: return true
        }
        var created: DocumentFile? = null
        val now = Instant.now()
        val ok = runCatching {
            Store.init(c)
            val bytes = Store.backupText(withPrivate = false).toByteArray(Charsets.UTF_8)
            check(bytes.size <= app.videobrowser.player.ui.SettingsActivity.MAX_BACKUP_BYTES) { "Backup exceeds the restore limit" }
            if (stopped() || !current(c, generation)) return true
            val folder = DocumentFile.fromTreeUri(c, Uri.parse(tree)) ?: error("Folder unavailable")
            val name = "VB-Player-${stamp.format(now)}-${UUID.randomUUID().toString().take(6)}.json"
            val doc = folder.createFile("application/json", name) ?: error("Could not create backup")
            created = doc
            requireNotNull(c.contentResolver.openOutputStream(doc.uri, "w")).use { it.write(bytes) }
            synchronized(mutex) {
                check(!stopped() && current(c, generation))
                prefs(c).edit().putString("status", "Last saved " + stamp.format(now) + " UTC").apply()
                created = null
            }
        }.isSuccess
        if (!ok) {
            runCatching { created?.delete() }
            synchronized(mutex) {
                if (!stopped() && current(c, generation))
                    prefs(c).edit().putString("status", "Last backup failed. Check folder access and free space.").apply()
            }
        }
        return ok
    }
}

class BackupJob : JobService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val generation = params.extras.getString("generation")
        if (!ScheduledBackup.current(this, generation)) return false
        active = params
        worker.execute {
            val ok = ScheduledBackup.write(this, generation) { active !== params }
            main.post { if (active === params) { active = null; jobFinished(params, !ok) } }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) active = null
        return ScheduledBackup.current(this, params.extras.getString("generation"))
    }

    override fun onDestroy() {
        active = null
        worker.shutdown()
        super.onDestroy()
    }
}
