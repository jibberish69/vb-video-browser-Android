package app.videobrowser.player.util

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * If VB Player stops with an error, what went wrong is kept in a small file inside the app, with
 * the last few things done just before (how many videos, what was opened from where; no names).
 * The next time the library opens it offers the report, to share or copy, and then deletes it.
 * Nothing is sent anywhere unless the person shares it.
 */
object CrashLog {
    private const val FILE = "last-crash.txt"
    private const val MAX_STEPS = 40
    private const val MAX_CHARS = 24_000

    private val steps = ArrayDeque<String>()
    private var installed = false

    /** Catches an error that would close the app and writes it down first (Android then closes the app as usual). */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, thread.name, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** One of the last things done, kept for a report (short, and with no video names). */
    @Synchronized
    fun note(what: String) {
        val at = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        steps.addLast("$at $what")
        while (steps.size > MAX_STEPS) steps.removeFirst()
    }

    @Synchronized
    private fun recent(): List<String> = steps.toList()

    internal fun record(context: Context, thread: String, error: Throwable) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
        val text = buildString {
            appendLine("VB Player $version stopped")
            appendLine("When: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
            appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Thread: $thread")
            appendLine()
            appendLine("Just before:")
            recent().forEach { appendLine("  $it") }
            appendLine()
            append(Log.getStackTraceString(error).ifEmpty { error.toString() })
        }.let(::withoutNames).take(MAX_CHARS)
        File(context.filesDir, FILE).writeText(text)
    }

    /**
     * An error's message can quote a video's address or path: those are left out of the report,
     * to the end of the line (names have spaces; a stack trace's own lines don't start with them).
     */
    internal fun withoutNames(text: String): String = text
        .replace(Regex("""\b(content|file|https?)://[^\n\r]*"""), "<$1 address>")
        .replace(Regex("""(/storage|/sdcard|/mnt|/data/user|/data/data|/data/media)/[^\n\r]*"""), "<a file>")

    /** The report of the last time VB Player stopped, if it hasn't been dealt with. */
    fun pending(context: Context): String? = runCatching { File(context.filesDir, FILE).takeIf { it.isFile }?.readText() }.getOrNull()?.takeIf { it.isNotBlank() }

    fun clear(context: Context) { runCatching { File(context.filesDir, FILE).delete() } }

    /** Offers last time's report, once. */
    fun offer(activity: Activity): AlertDialog? {
        val report = pending(activity) ?: return null
        val first = report.lineSequence().firstOrNull { it.startsWith("\tat ") || it.contains("Exception") || it.contains("Error") }
        return AlertDialog.Builder(activity)
            .setTitle("VB Player closed unexpectedly last time")
            .setMessage(
                "A report of what went wrong was kept. Sharing it (a message or an email to whoever helps you with " +
                    "VB Player) helps to fix it. It says which phone and which part of VB Player, not which videos.\n\n" +
                    (first?.trim()?.take(160) ?: ""),
            )
            .setPositiveButton("Share the report") { _, _ ->
                clear(activity)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "VB Player crash report")
                    .putExtra(Intent.EXTRA_TEXT, report)
                runCatching { activity.startActivity(Intent.createChooser(send, "Share the report")) }
            }
            .setNeutralButton("Copy it") { _, _ ->
                clear(activity)
                runCatching {
                    (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("VB Player crash report", report))
                    Toast.makeText(activity, "Copied. Paste it into a message or an email.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Delete it") { _, _ -> clear(activity) }
            .setCancelable(false)
            .show()
    }
}
