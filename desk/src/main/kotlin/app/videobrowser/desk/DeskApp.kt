package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * 🖥 What VB Desk holds while it runs: this PC's identity, the paired phone, the client and the
 * loopback links, and the phone's public library (in memory only). The screens read it; changes
 * go through here, off the window's thread.
 */
class DeskApp(private val home: Path = DeskFiles.home()) {
    enum class Tab { VIDEOS, WALL }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val phones = PhoneBook(home)

    var identity by mutableStateOf<DesktopIdentity?>(null); private set
    var identityTrouble by mutableStateOf<String?>(null); private set
    var phone by mutableStateOf<PairedPhone?>(null); private set
    var library by mutableStateOf(DeskLibrary.EMPTY); private set
    var trouble by mutableStateOf<String?>(null); private set
    var loading by mutableStateOf(false); private set
    var tab by mutableStateOf(Tab.VIDEOS)
    var playing by mutableStateOf<DeskVideo?>(null)

    var client: PhoneClient? = null; private set
    var proxy: LoopbackProxy? = null; private set
    var thumbs: Thumbs? = null; private set
    private var poll: Job? = null

    /** Reads (or makes) this PC's key, then opens the first paired phone. */
    fun start() = scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { DesktopIdentity.loadOrCreate(DeskFiles.privateDir(home)) to phones.all() } }
        r.onSuccess { (id, list) ->
            identity = id
            list.firstOrNull()?.let(::open)
        }.onFailure { identityTrouble = "This PC's VB Desk key can't be read (it may come from another Windows user). Make a new key and pair again." }
    }

    /** 🗝 Makes a new key: every phone must pair again. */
    fun newKey() = scope.launch {
        withContext(Dispatchers.IO) { DesktopIdentity.forget(home); phones.all().forEach { phones.forget(it.fp) } }
        identityTrouble = null
        start()
    }

    /** Paired just now: keep the phone (pinned), and open it. */
    fun paired(p: PairedPhone) = scope.launch {
        withContext(Dispatchers.IO) { phones.save(p) }
        open(p)
    }

    /** The phone's address changed (a new DHCP lease): same phone, same pin, new address. */
    fun moveTo(host: String) {
        val p = phone ?: return
        val moved = p.copy(host = host.trim())
        runCatching { PhoneClient.baseUrl(moved.host, moved.port, app.videobrowser.player.desk.DeskMath::bindable) }
            .onFailure { trouble = phoneTrouble(it); return }
        scope.launch { withContext(Dispatchers.IO) { phones.save(moved) }; open(moved) }
    }

    /** 🗑 Forgets the phone here (the phone keeps its own list: forget this PC there too). */
    fun forget() = scope.launch {
        val p = phone ?: return@launch
        close()
        withContext(Dispatchers.IO) { phones.forget(p.fp) }
        phone = null
        library = DeskLibrary.EMPTY
    }

    private fun open(p: PairedPhone) {
        close()
        val id = identity ?: return
        phone = p
        trouble = null
        val c = runCatching { PhoneClient(id, p) }.getOrElse { trouble = phoneTrouble(it); return }
        client = c
        proxy = LoopbackProxy(c).also { it.start() }
        thumbs = Thumbs(c)
        poll = scope.launch { while (isActive) { refresh(); delay(POLL_MS) } }
    }

    /** Asks the phone for its library again (nothing comes back when it hasn't changed). */
    suspend fun refresh() {
        val c = client ?: return
        loading = true
        val r = withContext(Dispatchers.IO) { runCatching { c.library(library.rev.ifEmpty { null }) } }
        loading = false
        r.onSuccess { a ->
            trouble = null
            if (a is PhoneClient.LibraryAnswer.Changed) library = a.library
        }.onFailure { trouble = phoneTrouble(it) }
    }

    fun refreshNow() { scope.launch { refresh() } }

    /** Stops talking to the phone (the links stop working). */
    fun close() {
        poll?.cancel(); poll = null
        playing = null
        proxy?.close(); proxy = null
        client?.close(); client = null
        thumbs?.clear(); thumbs = null
    }

    fun quit() { close(); scope.cancel() }

    companion object {
        const val POLL_MS = 30_000L

        /** How this PC is named to the phone ("VB Desk on DESKTOP-1"); shown there only. */
        fun pcName(): String {
            val n = System.getenv("COMPUTERNAME") ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
            return if (n.isNullOrBlank()) "VB Desk" else "VB Desk on ${n.take(40)}"
        }
    }
}
