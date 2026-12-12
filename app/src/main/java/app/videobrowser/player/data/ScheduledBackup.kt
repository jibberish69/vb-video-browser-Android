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
        val folder = DocumentFile.fromTreeUri(c, tree) ?: return false
        if (!folder.canWrite() || !folder.canRead()) return false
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
        val result = runCatching {
            Store.init(c)
            val prepared = BackupWriter.prepare(withPrivate = false)
            if (stopped() || !current(c, generation)) return true
            val folder = DocumentFile.fromTreeUri(c, Uri.parse(tree)) ?: error("Folder unavailable")
            val name = "VB-Player-${stamp.format(now)}-${UUID.randomUUID().toString().take(6)}.json"
            val doc = folder.createFile("application/json", name) ?: error("Could not create backup")
            created = doc
            check(!stopped() && current(c, generation))
            BackupWriter.write(c.contentResolver, doc.uri, prepared)
            synchronized(mutex) {
                check(!stopped() && current(c, generation))
                prefs(c).edit().putString("status", verifiedStatus(prepared.report, now)).apply()
                created = null
            }
        }
        val failure = result.exceptionOrNull() ?: return true
        val problem = (failure as? BackupWriter.Failure)?.problem
        // Read permission can fail after a successful upload. Keep that copy for inspection.
        if (problem != BackupWriter.Problem.READ) runCatching { created?.delete() }
        val status = when (problem) {
            BackupWriter.Problem.EMPTY -> "Last backup skipped. No public items were available."
            BackupWriter.Problem.READ -> "Last backup unverified. Choose a folder that allows reading and writing."
            BackupWriter.Problem.TOO_LARGE -> "Last backup skipped. Public records exceed the 32 MiB restore limit."
            null -> if (failure is Store.PersistenceException) "Last backup skipped. The library needs attention."
                else "Last backup failed. Check folder access and free space."
            else -> "Last backup failed. ${problem.explanation}"
        }
        synchronized(mutex) {
            if (!stopped() && current(c, generation))
                prefs(c).edit().putString("status", status).apply()
        }
        // Retrying an empty or oversize export immediately cannot help. Try the next interval.
        return problem == BackupWriter.Problem.EMPTY || problem == BackupWriter.Problem.TOO_LARGE ||
            problem == BackupWriter.Problem.INVALID || problem == BackupWriter.Problem.ALL_OMITTED ||
            failure is Store.PersistenceException
    }

    internal fun verifiedStatus(report: BackupWriter.Report, now: Instant): String = buildString {
        if (report.omitted > 0) append("Partial backup. ${report.omissions} omitted. ")
        append("Last verified ${stamp.format(now)} UTC. ")
        append(report.summary)
        if (report.mended > 0) append(" Corrected ${report.mended} timeline ${if (report.mended == 1) "duration" else "durations"}.")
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
