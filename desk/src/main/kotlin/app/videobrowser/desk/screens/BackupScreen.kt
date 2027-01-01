package app.videobrowser.desk.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.background.BackupWorker
import app.videobrowser.desk.store.AdoptFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.JFileChooser

/** The screen's words, apart from the composables so they can be tested. */
object BackupText {
    private val SHORT = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)
    private val LONG = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", Locale.ENGLISH)

    /** "Sun 20 Dec, 03:12", with the year when it isn't this one. */
    fun date(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(at).atZone(zone)
        return t.format(if (t.year == Instant.ofEpochMilli(now).atZone(zone).year) SHORT else LONG)
    }

    /**
     * The status line. About the public part only: the same whether the phone has a private area
     * or not, and whatever that part is doing.
     */
    fun status(v: BackupWorker.View): String = when {
        v.trouble != BackupWorker.Trouble.NONE -> "⚠ ${v.trouble.text}"
        v.working -> "Backing up now…"
        v.sets.isEmpty() -> "No backups yet. On your phone: Settings, Backups to your PC, and pick this PC."
        else -> "Backups happen at night, while your phone charges on your home Wi-Fi and VB Desk is running."
    }

    const val ADOPT = "Your phone will be able to read these backups. Do this only for a phone of your own. Nothing in them changes."
    const val MOVE = "Do this only once your phone shows everything again. The old phone won't have backups here any more."
    const val DELETE = "Your phone can't restore this backup any more. The other backups stay."
}

/** 💾 The phone's backups on this PC: their dates, the folder, and another phone's for a lost phone. No sizes, no counts. */
@Composable
fun BackupScreen(worker: BackupWorker) {
    val v by worker.view.collectAsState()
    LaunchedEffect(worker) { withContext(Dispatchers.IO) { worker.refresh() } }
    var deleting by remember { mutableStateOf<BackupWorker.Line?>(null) }
    var picking by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(BackupText.status(v), style = MaterialTheme.typography.bodyLarge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Folder: ${v.folder}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { chooseFolder(v.folder)?.let(worker::pickFolder) }) { Text("📁 Change folder") }
        }
        Text(
            "VB Desk keeps a fixed 20 GB in this folder for backups. Pick a plain folder on this PC, not one a cloud service copies.",
            style = MaterialTheme.typography.bodySmall,
        )
        v.adopted?.let { name ->
            HorizontalDivider()
            Text("Your phone can read the backups of $name (last ${BackupText.date(v.adoptedLast)}).")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { moving = true }) { Text("Move these backups to this phone") }
                TextButton(onClick = worker::stopAdopting) { Text("Stop") }
            }
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(v.sets, key = { it.setId }) { s ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(BackupText.date(s.created))
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { deleting = s }) { Text("🗑 Delete") }
                }
            }
        }
        TextButton(onClick = { picking = true }) { Text("📱 Restore another phone's backups") }
    }
    deleting?.let { s ->
        Ask("Delete the backup of ${BackupText.date(s.created)}?", BackupText.DELETE, "Delete", { deleting = null }) { worker.delete(s.setId) }
    }
    if (moving) Ask("Move these backups to this phone?", BackupText.MOVE, "Move", { moving = false }) { worker.moveAdopted() }
    if (picking) Others(worker) { picking = false }
    v.notice?.let { n ->
        AlertDialog(onDismissRequest = worker::clearNotice, confirmButton = { TextButton(onClick = worker::clearNotice) { Text("OK") } }, text = { Text(n) })
    }
}

/** The other phones with backups here (name and last date only); picking one asks again. */
@Composable
private fun Others(worker: BackupWorker, close: () -> Unit) {
    val list by produceState<List<AdoptFolder.Other>?>(null) { value = withContext(Dispatchers.IO) { worker.others() } }
    var chosen by remember { mutableStateOf<AdoptFolder.Other?>(null) }
    val c = chosen
    if (c != null) {
        Ask("Restore the backups of ${c.label} onto this phone?", BackupText.ADOPT, "Allow", close) { worker.adopt(c) }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Another phone's backups", style = MaterialTheme.typography.titleLarge)
                when {
                    list == null -> Text("Looking…")
                    list!!.isEmpty() -> Text("There are no other phone's backups in this folder.")
                    else -> for (o in list!!) TextButton(onClick = { chosen = o }) { Text("${o.label}, last backup ${BackupText.date(o.last)}") }
                }
            }
        },
    )
}

@Composable
private fun Ask(question: String, text: String, yes: String, close: () -> Unit, go: () -> Unit) = AlertDialog(
    onDismissRequest = close,
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(question, style = MaterialTheme.typography.titleLarge)
            Text(text)
        }
    },
    confirmButton = { TextButton(onClick = { close(); go() }) { Text(yes) } },
    dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
)

/** Windows' folder picker (on the window's thread); null when cancelled. */
private fun chooseFolder(now: String): Path? {
    val c = JFileChooser(now.ifEmpty { null }).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Folder for backups" }
    return if (c.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) c.selectedFile?.toPath() else null
}
