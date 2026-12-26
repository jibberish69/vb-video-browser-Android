package app.videobrowser.desk.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.background.OffloadWorker
import app.videobrowser.desk.store.Kept
import app.videobrowser.player.util.Format
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** The screen's words, apart from the composables so they can be tested. */
object StoreText {
    const val ONLY = "These are the only copies. Your phone no longer has these videos, and the backups on this PC don't hold them. " +
        "If this folder is deleted or its drive fails, they are gone for good. A copy of the folder on another drive is a good idea."
    const val FILES = "They are ordinary video files with codes for names, so they open in any video player, also without VB Desk. Please don't move or rename them."
    const val DELETE = "To delete a video, or bring it back, use VB Player on your phone. VB Desk never deletes one by itself."
    const val EMPTY = "No videos are kept here. On your phone: Settings, Free up space, and pick the videos to keep only on this PC."
    const val GONE_1 = "Look for the drive or the folder first. As long as it exists, the videos are safe on it, and VB Desk finds them when it's back."
    const val GONE_2 = "These are the only copies. VB Desk stops waiting for them. Give them up on your phone too: until then no more videos are moved here."

    fun videos(n: Int): String = if (n == 1) "1 video" else "$n videos"
    private fun are(n: Int): String = if (n == 1) "is" else "are"

    /** "12 videos (34.5 GB) are kept only on this PC", or null when there are none. */
    fun total(v: OffloadWorker.View): String? {
        val here = v.videos.filter { it.place == Kept.Place.HERE }
        return if (here.isEmpty()) null else "${videos(here.size)} (${Format.size(here.sumOf { it.size })}) ${are(here.size)} kept only on this PC"
    }

    /** What is wrong, the worst first; nothing when all is well. */
    fun troubles(v: OffloadWorker.View): List<String> {
        val out = ArrayList<String>()
        val away = v.videos.filter { it.place == Kept.Place.AWAY }
        if (away.isNotEmpty()) {
            val dirs = away.map { it.dir }.filter { it.isNotEmpty() }.distinct()
            out += "${videos(away.size)} (${Format.size(away.sumOf { it.size })}) can't be found now. Last seen in ${dirs.joinToString(" and ").ifEmpty { "another folder" }}. " +
                "Plug that drive in. If you moved the folder, choose where it is now in Backups, Change folder. No more videos are moved here until then."
        }
        val missing = v.videos.count { it.place == Kept.Place.MISSING }
        if (missing > 0) out += "${videos(missing)} ${are(missing)} missing from the folder. If you moved or deleted files there, put them back, also from the Recycle Bin."
        val bad = v.videos.count { it.state == "damaged" }
        if (bad > 0) out += "${videos(bad)} ${are(bad)} damaged. The drive may be failing: bring the other videos back to your phone or copy the folder to another drive soon."
        val found = v.videos.count { it.found && it.place == Kept.Place.HERE }
        if (found > 0) out += "${videos(found)} you had given up ${are(found)} here again. VB Desk keeps ${if (found == 1) "it" else "them"}."
        if (v.elsewhere > 0) out += "${videos(v.elsewhere)} your phone keeps on this PC ${are(v.elsewhere)} in the folder of a phone you paired before. " +
            "In Backups, restore that phone's backups and move them to this phone. No more videos are moved here until then."
        if (v.unknown > 0) out += "Your phone counts on ${videos(v.unknown)} that VB Desk can't find. If they are on another drive or in another folder, choose it in Backups, Change folder. " +
            "No more videos are moved here until they are found, or you give them up on your phone."
        if (v.brokenList.isNotEmpty()) out += "VB Desk's own list of these videos can't be read: ${v.brokenList}. The videos stay as they are, and no more are moved here. " +
            "If this doesn't go away, move that file somewhere else, and tap Look again: VB Desk makes a new list from the folder."
        if (v.folderTrouble.isNotEmpty()) out += v.folderTrouble
        if (v.trouble != OffloadWorker.Trouble.NONE) out += v.trouble.text
        return out
    }

    /** One video's line under its name. */
    fun line(k: Kept, now: Long = System.currentTimeMillis()): String = Format.size(k.size) + ", " + when (k.state) {
        "away" -> "not found now"
        "missing" -> "missing"
        "damaged" -> "damaged"
        "unchecked" -> "to be checked"
        else -> "checked " + BackupText.date(k.checked, now)
    }

    /** The name the phone gives it, or when it came while the phone's list isn't known. */
    fun name(k: Kept, names: Map<String, String>, now: Long = System.currentTimeMillis()): String =
        names[k.id]?.ifBlank { null } ?: "Video moved here ${BackupText.date(k.stored, now)}"

    fun others(n: Int): String = "This folder also holds ${videos(n)} of another phone you paired before. ${if (n == 1) "It stays" else "They stay"} there, and may be the only ${if (n == 1) "copy" else "copies"}."
}

/**
 * 📦 The videos kept only on this PC: how many, where, whether they are all right, and what it means
 * that there are no others. [names] are the phone's names for them by id (from its library; empty while it
 * isn't known). There is no way to delete one here, on purpose: only the phone can ask for that.
 */
@Composable
fun StoreScreen(worker: OffloadWorker, names: Map<String, String>) {
    val v by worker.view.collectAsState()
    LaunchedEffect(worker) { withContext(Dispatchers.IO) { worker.refresh() } }
    var asking by remember { mutableStateOf(0) }
    val away = v.videos.any { it.place == Kept.Place.AWAY }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val total = StoreText.total(v)
        if (total != null) Text(total, style = MaterialTheme.typography.titleLarge)
        if (v.videos.isEmpty()) Text(StoreText.EMPTY, style = MaterialTheme.typography.bodyLarge)
        else Text("⚠ ${StoreText.ONLY}", style = MaterialTheme.typography.bodyLarge)
        for (t in StoreText.troubles(v)) Text("⚠ $t", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
        if (away || v.unknown > 0 || v.brokenList.isNotEmpty() || v.folderTrouble.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = worker::lookAgain) { Text("🔍 Look again") }
            if (away) TextButton(onClick = { asking = 1 }) { Text("That drive is gone for good") }
        }
        if (v.coming > 0) Text("Moving videos here now: ${v.coming} to go. Each stays on your phone until its copy here is checked.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Folder: ${v.folder}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (total != null) {
                OutlinedButton(onClick = { Explorer.open(Path.of(v.folder)) }) { Text("📂 Open") }
                OutlinedButton(onClick = worker::checkNow) { Text("🔍 Check all now") }
            }
        }
        if (total != null) Text(StoreText.FILES + " " + StoreText.DELETE, style = MaterialTheme.typography.bodySmall)
        if (v.others > 0) Text(StoreText.others(v.others), style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            // What needs the owner's eyes comes first.
            items(v.videos.sortedBy { it.state == "ok" || it.state == "unchecked" }, key = { it.id }) { k ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(StoreText.name(k, names), maxLines = 1)
                        val bad = k.state != "ok" && k.state != "unchecked"
                        Text(StoreText.line(k), style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (k.place == Kept.Place.HERE) TextButton(onClick = { Explorer.show(Path.of(v.folder).resolve(k.name)) }) { Text("📂 Show the file") }
                }
            }
        }
    }
    val n = v.videos.count { it.place == Kept.Place.AWAY }
    if (asking == 1) Sure("Is the drive with ${StoreText.videos(n)} gone for good?", StoreText.GONE_1, "It's gone", { asking = 0 }) { asking = 2 }
    if (asking == 2) Sure("Give up ${StoreText.videos(n)}?", StoreText.GONE_2, "Give up", { asking = 0 }) { asking = 0; worker.giveUp() }
}

@Composable
private fun Sure(question: String, text: String, yes: String, close: () -> Unit, go: () -> Unit) = AlertDialog(
    onDismissRequest = close,
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(question, style = MaterialTheme.typography.titleLarge)
            Text(text)
        }
    },
    confirmButton = { TextButton(onClick = go) { Text(yes) } },
    dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
)

/** Windows' Explorer on a folder, or with one file picked out in it. */
private object Explorer {
    fun open(dir: Path) { runCatching { if (Files.isDirectory(dir)) java.awt.Desktop.getDesktop().open(dir.toFile()) } }

    fun show(file: Path) {
        if (!DeskFiles.isWindows) return open(file.parent)
        runCatching { ProcessBuilder("explorer.exe", "/select,$file").start() }.onFailure { open(file.parent) }
    }
}
