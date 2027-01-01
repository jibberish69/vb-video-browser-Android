package app.videobrowser.player.ui

import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 💾 The clip info of picked videos (their clips, marks, tags and timelines) kept in a file, and
 * brought back from one: here again, or in another VB Player. The videos themselves aren't in it;
 * they're found again by name and size. Create one per screen as a field (it registers for
 * Android's file pickers, before the screen starts).
 */
class ClipInfoFiles(
    private val activity: AppCompatActivity,
    /** 🔒 The private area's screen: its videos' info, and only while it's open with the real PIN. */
    private val private: Boolean,
    /** Runs just before Android's file picker opens (the private area must not lock for it). */
    private val beforePicker: () -> Unit = {},
    /** The screen's list, once info was brought back. */
    private val onBack: () -> Unit,
) {
    /** The videos the screen has now, for telling how many of a file's are here. */
    var here: () -> List<VideoRef> = { emptyList() }

    private val saver = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val refs = waiting
        waiting = emptyList()
        if (uri != null) write(uri, refs)
    }
    private val opener = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) read(uri) }

    private fun open() = !private || Privacy.unlocked

    /** 💾 Asks where to keep the clip info of [refs]. */
    fun save(refs: List<VideoRef>) {
        if (!open() || (private && Privacy.decoy)) return
        val info = runCatching { Store.clipInfo(refs, private) }.getOrElse { say("Couldn't read the saved clips: ${why(it)}"); return }
        if (info == null) {
            say(if (refs.size == 1) "Nothing is saved for this video yet: no clips, marks or tags" else "Nothing is saved for these ${refs.size} videos yet: no clips, marks or tags")
            return
        }
        fun pick() {
            waiting = refs
            beforePicker()
            runCatching { saver.launch("VB clip info ${java.time.LocalDate.now()} (${count(info.videos)}).json") }
                .onFailure { waiting = emptyList(); say("This phone has no file picker to save with") }
        }
        if (!private) { pick(); return }
        val d = AlertDialog.Builder(activity)
            .setTitle("💾 Save clip info of ${count(info.videos)}")
            .setMessage(
                "The file has their names, clip times (${if (info.clips == 1) "1 clip" else "${info.clips} clips"}), marks and tags, not the videos. " +
                    "It isn't locked: anyone who opens it can read the names. Keep it where only you can.",
            )
            .setPositiveButton("Choose where") { _, _ -> pick() }
            .setNegativeButton("Cancel", null)
            .create()
        PrivacyDialogs.protect(d, activity)
        d.show()
    }

    internal fun write(uri: Uri, refs: List<VideoRef>) {
        val result = runCatching {
            check(open() && !(private && Privacy.decoy)) { "the private area locked meanwhile" }
            val info = Store.clipInfo(refs, private) ?: error("pick the videos again")
            val bytes = info.text.toByteArray()
            activity.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes); it.flush() }
            // Read back: the same bytes, and a file that can be brought back.
            val back = activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            check(back.contentEquals(bytes) && Store.videosIn(String(back, Charsets.UTF_8)) != null) { "the file read back isn't what was written" }
            info
        }
        result.onSuccess { say("💾 Saved: clip info of ${count(it.videos)} (${if (it.clips == 1) "1 clip" else "${it.clips} clips"}). ⋮ → 📥 Bring clip info back reads it.") }
            .onFailure { e ->
                // Nothing usable there: the empty file Android made is taken away again where it allows.
                runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
                say("Couldn't save the clip info: ${why(e)}")
            }
    }

    /** 📥 Asks for a file saved with [save], or a whole VB Player backup. */
    fun bringBack() {
        if (!open()) return
        beforePicker()
        runCatching { opener.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
            .onFailure { say("This phone has no file picker to open one with") }
    }

    private fun read(uri: Uri) {
        Thread({
            val text = runCatching { activity.contentResolver.openInputStream(uri)!!.use { bounded(it) } }.getOrNull()
            activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) add(text) }
        }, "clip-info").start()
    }

    /** Adds what [text] has to what's here, and says how much of it found its video. */
    internal fun add(text: String?) {
        if (!open()) return
        val inFile = text?.let { Store.videosIn(it) }?.takeIf { it.isNotEmpty() }
        if (inFile == null) { say("That file has no VB Player clip info in it"); return }
        // 🎭 The decoy session has no videos, so none of them is here; the real saved data isn't touched.
        if (private && Privacy.decoy) { tell(inFile.size, 0); return }
        val now = here()
        // (Before adding: afterwards the names agree.)
        val keys = now.mapTo(HashSet()) { it.key }
        val found = inFile.count { it.key in keys } + Store.renamedSince(inFile, now).size
        if (Store.bringBackClipInfo(text, now) == null) { say("Couldn't bring it back: ${Store.lastError?.message ?: "the file couldn't be read"}"); return }
        Store.flush()
        onBack()
        tell(inFile.size, found)
    }

    private fun tell(all: Int, found: Int) {
        val rest = all - found
        val d = AlertDialog.Builder(activity)
            .setTitle("📥 Clip info of ${count(all)}")
            .setMessage(
                (if (found > 0) "Added to $found of the videos here. " else "") +
                    (if (rest > 0) "${if (rest == 1) "1 isn't" else "$rest aren't"} in this list: ${if (rest == 1) "its" else "their"} clips are kept and show once ${if (rest == 1) "it is" else "they are"}. " else "") +
                    "Nothing you had was taken away.",
            )
            .setPositiveButton("OK", null)
            .create()
        if (private) PrivacyDialogs.protect(d, activity)
        d.show()
    }

    private fun say(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    private fun why(e: Throwable) = (e as? Store.PersistenceException)?.problem?.message ?: e.message ?: "unknown"
    private fun count(n: Int) = if (n == 1) "1 video" else "$n videos"

    companion object {
        /** Picked for the file being placed; kept while the screen is recreated behind Android's picker. */
        private var waiting: List<VideoRef> = emptyList()

        /** All of [input] as text, or null when it's more than a backup can sensibly be. */
        internal fun bounded(input: InputStream, max: Int = SettingsActivity.MAX_BACKUP_BYTES): String? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toString("UTF-8")
                out.write(buf, 0, n)
                if (out.size() > max) return null
            }
        }
    }
}
