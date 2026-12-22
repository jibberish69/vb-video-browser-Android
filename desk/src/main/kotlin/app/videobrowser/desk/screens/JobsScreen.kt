package app.videobrowser.desk.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.PrivateArea
import app.videobrowser.desk.PrivateClient
import app.videobrowser.desk.media.FfmpegDownload
import app.videobrowser.desk.media.FfmpegTools
import app.videobrowser.desk.render.DeskEdit
import app.videobrowser.desk.render.PhoneJobs
import app.videobrowser.desk.render.RenderLog
import app.videobrowser.desk.render.RenderQueue
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import javax.swing.JFileChooser

/** What the Jobs screens need, made once by the application (ROADMAP-5 §9). */
class Jobs(
    val renders: RenderQueue,
    val phone: PhoneJobs,
    val tools: FfmpegTools,
    val log: RenderLog,
    /** `%LOCALAPPDATA%\VB Desk`, where VB Desk's own ffmpeg goes. */
    val toolsDir: Path = localDir(),
) {
    companion object {
        /** `%LOCALAPPDATA%\VB Desk` on Windows; VB Desk's own folder elsewhere (a development machine). */
        fun localDir(): Path = System.getenv("LOCALAPPDATA")?.takeIf { DeskFiles.isWindows && it.isNotBlank() }?.let { Path.of(it, "VB Desk") } ?: DeskFiles.home()
    }
}

/** The screens' words, apart from the composables so they can be tested. */
object JobsText {
    const val MUSIC = "This edit has music, which only the phone can add."
    const val MUSIC_MAYBE = "If this edit has music, save it on the phone: it can't be added here."

    fun said(r: RenderQueue.Row): String = when (r.state) {
        RenderQueue.State.WAITING -> "Waiting"
        RenderQueue.State.WORKING -> "Saving on this PC, ${r.progress}%"
        RenderQueue.State.DONE -> if (r.file != null) "Saved on this PC" else "Ready for the phone's private area"
        RenderQueue.State.SENDING -> "The phone is fetching it"
        RenderQueue.State.SENT -> "On the phone" + if (r.kept) ", and a sealed copy here" else ""
        RenderQueue.State.FAILED -> r.message
    }

    /** "2 saved videos on this PC show videos that are now private." */
    fun nowPrivate(n: Int): String = if (n == 1) "1 saved video on this PC shows a video that is now private." else "$n saved videos on this PC show videos that are now private."

    fun here(maker: String?): String = when { maker == null -> "This PC (needs ffmpeg)"; maker.isEmpty() -> "This PC"; else ->  "This PC (uses $maker)" }
}

/** 🎬 The public Jobs screen: edits to save, saves on this PC, and saves on the phone. */
@Composable
fun JobsScreen(jobs: Jobs, edits: List<DeskEdit>) {
    val rows by jobs.renders.rows.collectAsState()
    val onPhone = phoneJobs(jobs.phone, null)
    var saving by remember { mutableStateOf<DeskEdit?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    var folder by remember { mutableStateOf(jobs.log.folder) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Saved videos go to $folder", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = {
                pickFolder(folder)?.let { f -> runCatching { jobs.log.folder = f; folder = f }.onFailure { said = "VB Desk couldn't keep that folder." } }
            }) { Text("📁 Change folder") }
        }
        GetFfmpeg(jobs)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            renderRows(jobs, rows) { id -> scope.launch { said = withContext(Dispatchers.IO) { jobs.renders.toPhone(id) } } }
            phoneRows(onPhone) { id -> scope.launch(Dispatchers.IO) { runCatching { jobs.phone.cancel(id) } } }
            if (rows.isEmpty() && onPhone.isEmpty()) item { Text("Nothing is being saved.") }
            editRows(edits) { saving = it }
        }
    }
    saving?.let { e -> SaveVideoDialog(jobs, Save.OfEdit(e), null) { saving = null } }
    said?.let { Note(it) { said = null } }
}

/**
 * 🔒 The same inside the private area: its rows live in the area's own memory and go when it locks.
 * Also offers to delete saved public videos of what has become private since (§0.5).
 */
@Composable
fun PrivateJobs(jobs: Jobs, area: PrivateArea, edits: List<DeskEdit>, phone: String) {
    val pc = area.privateClient() ?: return
    val slot = jobs.renders.privateRenders() ?: return
    val rows by slot.rows.collectAsState()
    val onPhone = phoneJobs(jobs.phone, pc)
    var saving by remember(pc) { mutableStateOf<DeskEdit?>(null) }
    var said by remember(pc) { mutableStateOf<String?>(null) }
    var stale by remember(pc) { mutableStateOf<List<RenderLog.Entry>>(emptyList()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pc) { stale = withContext(Dispatchers.IO) { runCatching { jobs.log.nowPrivate(pc, phone) }.getOrDefault(emptyList()) } }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(PrivateArea.BACKGROUND_NOTE, style = MaterialTheme.typography.bodySmall)
        if (stale.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(JobsText.nowPrivate(stale.size), Modifier.weight(1f))
            Button(onClick = {
                val all = stale
                scope.launch {
                    stale = withContext(Dispatchers.IO) { all.filterNot { e -> runCatching { jobs.log.delete(e) }.getOrDefault(false) } }
                    if (stale.isNotEmpty()) said = "A video couldn't be deleted. Close it in other programs, then try again."
                }
            }) { Text("Delete") }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            renderRows(jobs, rows) { id -> scope.launch { said = withContext(Dispatchers.IO) { runCatching { jobs.renders.toPhone(id) }.getOrNull() } } }
            phoneRows(onPhone) { id -> scope.launch(Dispatchers.IO) { runCatching { jobs.phone.cancel(id, pc) } } }
            if (rows.isEmpty() && onPhone.isEmpty()) item { Text("Nothing is being saved.") }
            editRows(edits) { saving = it }
        }
    }
    saving?.let { e -> SaveVideoDialog(jobs, Save.OfEdit(e), pc) { saving = null } }
    said?.let { Note(it) { said = null } }
}

/** The phone's own jobs, asked for every few seconds while the screen shows. */
@Composable
private fun phoneJobs(phone: PhoneJobs, pc: PrivateClient?): List<PhoneJobs.Job> {
    val list by produceState(emptyList<PhoneJobs.Job>(), phone, pc) {
        while (isActive) {
            withContext(Dispatchers.IO) { runCatching { phone.list(pc) }.getOrNull() }?.let { value = it }
            delay(2_000)
        }
    }
    return list
}

private fun androidx.compose.foundation.lazy.LazyListScope.renderRows(jobs: Jobs, rows: List<RenderQueue.Row>, toPhone: (Long) -> Unit) =
    items(rows, key = { "pc${it.id}" }) { r ->
        val busy = r.state == RenderQueue.State.WAITING || r.state == RenderQueue.State.WORKING
        Line(r.name, JobsText.said(r), if (r.state == RenderQueue.State.WORKING) r.progress else null) {
            if (r.hdr) TextButton(onClick = { jobs.renders.again(r.id, evenHdr = true) }) { Text("Make it here anyway") }
            else if (r.state == RenderQueue.State.FAILED) TextButton(onClick = { jobs.renders.again(r.id) }) { Text("Try again") }
            if (r.state == RenderQueue.State.DONE) TextButton(onClick = { toPhone(r.id) }) {
                Text(if (r.file != null) "Also put it on the phone" else "Send to the phone's private area")
            }
            r.file?.let { f -> TextButton(onClick = { showInFolder(f) }) { Text("Show in folder") } }
            TextButton(onClick = { jobs.renders.cancel(r.id) }) { Text(if (busy) "Cancel" else "✕") }
        }
    }

private fun androidx.compose.foundation.lazy.LazyListScope.phoneRows(list: List<PhoneJobs.Job>, cancel: (String) -> Unit) =
    items(list, key = { "ph${it.id}" }) { j ->
        Line(j.name, "📱 " + j.said, j.progress.takeIf { j.state == "running" && it >= 0 }) {
            if (!j.over) TextButton(onClick = { cancel(j.id) }) { Text("Cancel") }
        }
    }

private fun androidx.compose.foundation.lazy.LazyListScope.editRows(edits: List<DeskEdit>, save: (DeskEdit) -> Unit) {
    if (edits.isEmpty()) return
    item { Text("Edits", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium) }
    items(edits, key = { "ed${it.id}" }) { e ->
        Line(e.name.ifBlank { "Edit" }, "", null) { OutlinedButton(onClick = { save(e) }) { Text("Save as a video") } }
    }
}

@Composable
private fun Line(name: String, said: String, progress: Int?, buttons: @Composable () -> Unit) = Column(Modifier.fillMaxWidth()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name)
            if (said.isNotEmpty()) Text(said, style = MaterialTheme.typography.bodySmall)
        }
        buttons()
    }
    if (progress != null) LinearProgressIndicator({ progress / 100f }, Modifier.fillMaxWidth())
}

/** **Get ffmpeg (once)**, only when there is none and this VB Desk knows which one it may fetch. */
@Composable
private fun GetFfmpeg(jobs: Jobs) {
    var seen by remember { mutableStateOf(0) }
    val maker by produceState<String?>("", seen) { value = withContext(Dispatchers.IO) { jobs.renders.maker() } }
    var done by remember { mutableStateOf<Long?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (maker != null) return
    val pin = FfmpegDownload.PIN
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (pin != null) "Saving on this PC needs ffmpeg, a free program (GPL). Its licence: ${pin.licence}"
            else "Saving on this PC needs ffmpeg 6 or newer. If you have it, show VB Desk its folder. Saves on the phone work without it.",
            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
        )
        if (pin != null) Button(enabled = done == null, onClick = {
            done = 0
            scope.launch {
                said = withContext(Dispatchers.IO) { runCatching { FfmpegDownload(jobs.toolsDir, pin).get({ done = it }) }.exceptionOrNull()?.let { (it as? FfmpegDownload.Failed)?.message ?: "ffmpeg couldn't be fetched" } }
                done = null; seen++
            }
        }) { Text(done?.let { "Getting ffmpeg, ${it * 100 / pin.size}%" } ?: "Get ffmpeg (once)") }
        OutlinedButton(onClick = { pickFolder(null)?.let { f -> scope.launch { withContext(Dispatchers.IO) { jobs.tools.choose(f.toString()) }; seen++ } } }) { Text("📁 I have it") }
    }
    said?.let { Note(it) { said = null } }
}

/** What **Save as a video** was pressed on. */
sealed class Save {
    abstract val name: String
    internal abstract val phone: PhoneJobs.What
    internal abstract fun here(o: JobOptions, hevc: Boolean, place: Boolean, keep: Boolean): RenderQueue.Ask
    /** Whether it has music, which only the phone can add; null: not known. */
    open val music: Boolean? get() = false

    class OfEdit(private val e: DeskEdit) : Save() {
        override val name get() = e.name.ifBlank { "Edit" }
        override val phone get() = PhoneJobs.What.OfEdit(e.id)
        override val music get() = e.music
        override fun here(o: JobOptions, hevc: Boolean, place: Boolean, keep: Boolean) = RenderQueue.Ask.edit(e, o, hevc, place, keep)
    }
    class OfClip(private val v: app.videobrowser.desk.DeskVideo, private val c: app.videobrowser.player.data.Clip) : Save() {
        override val name get() = c.name.ifBlank { v.ref.name }
        override val phone get() = PhoneJobs.What.OfClip(v.mid, c.id)
        override fun here(o: JobOptions, hevc: Boolean, place: Boolean, keep: Boolean) = RenderQueue.Ask.clip(v, c, o, hevc, place, keep)
    }
    class OfGrid(private val videos: List<app.videobrowser.desk.DeskVideo>, private val startsMs: List<Long>, private val lengthMs: Long, private val sound: Int) : Save() {
        override val name get() = "Grid"
        override val phone get() = PhoneJobs.What.OfGrid(videos.map { it.mid }, sound)
        override fun here(o: JobOptions, hevc: Boolean, place: Boolean, keep: Boolean) = RenderQueue.Ask.grid(name, videos, startsMs, lengthMs, sound, o, keep)
    }
}

/** 💾 **Save as a video**: where, how big, how good. [pc]: from the private area. */
@Composable
fun SaveVideoDialog(jobs: Jobs, what: Save, pc: PrivateClient?, close: () -> Unit) {
    val maker by produceState<String?>("") { value = withContext(Dispatchers.IO) { jobs.renders.maker(pc != null) } }
    var here by remember { mutableStateOf(what.music != true) }
    var o by remember { mutableStateOf(JobOptions(1080, ExportPlan.HIGH)) }
    var hevc by remember { mutableStateOf(false) }
    var place by remember { mutableStateOf(false) }
    var keep by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val canHere = maker != null && what.music != true
    val onPc = here && canHere
    AlertDialog(
        onDismissRequest = close,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Save as a video", style = MaterialTheme.typography.titleLarge)
                Text(what.name)
                Text("Where")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(onPc, { here = true }, { Text(JobsText.here(maker)) }, enabled = canHere)
                    FilterChip(!onPc, { here = false }, { Text("The phone") })
                }
                when (what.music) { true -> Text(JobsText.MUSIC); null -> if (onPc) Text(JobsText.MUSIC_MAYBE, style = MaterialTheme.typography.bodySmall); false -> Unit }
                Text("Quality")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((q, t) in listOf(ExportPlan.SOURCE to "⚡ Same as source", ExportPlan.HIGH to "High", ExportPlan.STANDARD to "Standard", ExportPlan.SMALL to "Smaller file"))
                        FilterChip(o.quality == q, { o = o.copy(quality = q) }, { Text(t) })
                }
                if (o.quality != ExportPlan.SOURCE) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (s in JobOptions.SIZES) FilterChip(o.size == s, { o = o.copy(size = s) }, { Text("${s}p") })
                } else if (onPc) Text("Made again at its own size, close to the source's quality.", style = MaterialTheme.typography.bodySmall)
                if (onPc) {
                    Tick("H.265 (a smaller file; some players can't open it)", hevc) { hevc = it }
                    if (pc == null) Tick("Keep the location where it was filmed", place) { place = it }
                    else Tick("Also keep a sealed copy on this PC", keep) { keep = it }
                }
                said?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (onPc) {
                    val ask = what.here(o, hevc, place, keep)
                    if (pc == null) jobs.renders.start(ask) else jobs.renders.startPrivate(ask)
                    close()
                } else scope.launch {
                    said = withContext(Dispatchers.IO) { runCatching { jobs.phone.start(what.phone, o, pc) }.getOrDefault("The phone didn't answer") }
                    if (said == null) close()
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
private fun Tick(text: String, on: Boolean, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(on, set); Text(text) }

@Composable
private fun Note(text: String, close: () -> Unit) = AlertDialog(onDismissRequest = close, confirmButton = { TextButton(onClick = close) { Text("OK") } }, text = { Text(text) })

/** Opens the folder a saved video is in (Windows' own way; no command line). */
private fun showInFolder(f: Path) { runCatching { java.awt.Desktop.getDesktop().open(f.parent.toFile()) } }

private fun pickFolder(now: Path?): Path? {
    val c = JFileChooser(now?.toString()).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Pick a folder" }
    return if (c.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) c.selectedFile?.toPath() else null
}
