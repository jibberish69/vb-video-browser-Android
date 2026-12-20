package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.videobrowser.desk.secure.CaptureGuard
import app.videobrowser.desk.secure.SessionWatch
import app.videobrowser.player.desk.DeskMath
import kotlinx.coroutines.CoroutineDispatcher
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
 * 🖥 What VB Desk holds while it runs: this PC's identity, the paired phone, the client, and the
 * phone's public library (in memory only). The screens read it; changes go through here, with
 * file and network work off the window's thread.
 *
 * Every libVLC player made for a screen is [register]ed, so [close] (forget, a new address, quit)
 * stops all of them before the client goes, and nothing keeps streaming from the phone.
 *
 * The private area is [priv] (memory only, docs/DESK.md §8.13). Windows locking, a user switch,
 * sleep and sign-out lock it through [session]; so do quitting, forgetting the phone and a new
 * address.
 */
class DeskApp(
    private val home: Path = DeskFiles.home(),
    /** Picks the sealer; asked again by [start] while the one in use is [Sealer.Unavailable]. */
    private val sealerFor: () -> Sealer = Sealer::forThisPc,
    main: CoroutineDispatcher = Dispatchers.Main,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    guard: CaptureGuard = CaptureGuard.forThisPc(),
    sessionPlatform: SessionWatch.Platform = SessionWatch.forThisPc(),
    decode: (ByteArray) -> ImageBitmap? = PrivateMirror::decodeJpeg,
    /** libVLC's cover-art cache, kept free of private covers (null: left alone, as in most tests). */
    private val art: VlcArtCache? = VlcArtCache.forThisPc(),
    /** The private area's 2 h cap (shorter in tests). */
    privateCapMs: Long = DeskMath.SCOPE_CAP_MS,
    private val clientFor: (DesktopIdentity, PairedPhone) -> PhoneClient = { id, p -> PhoneClient(id, p) },
) : Players {
    enum class Tab { VIDEOS, WALL, PRIVATE }

    val scope = CoroutineScope(SupervisorJob() + main)
    private var sealer: Sealer = sealerFor()
    private var phones = PhoneBook(home, sealer)

    var identity by mutableStateOf<DesktopIdentity?>(null); private set
    var identityTrouble by mutableStateOf<String?>(null); private set
    /** The trouble is the secret store (DPAPI), not the key: try again, never make a new key over it. */
    var storeBroken by mutableStateOf(false); private set
    var phone by mutableStateOf<PairedPhone?>(null); private set
    var library by mutableStateOf(DeskLibrary.EMPTY); private set
    var trouble by mutableStateOf<String?>(null); private set
    var loading by mutableStateOf(false); private set
    var tab by mutableStateOf(Tab.VIDEOS)
    var playing by mutableStateOf<DeskVideo?>(null)

    var client: PhoneClient? = null; private set
    var thumbs: Thumbs? = null; private set
    private var links: LoopbackProxy? = null
    private var poll: Job? = null
    private var manual: Job? = null
    private var helloChecked = false
    private val tiles = LinkedHashSet<VlcTile>()
    /** What the phone's hello said it serves. */
    var features by mutableStateOf<List<String>>(emptyList()); private set

    /** 🔒 The private area. */
    val priv = PrivateArea(
        scope, io, client = { client }, features = { features }, publicRev = { library.rev },
        publicChanged = { refreshNow() }, guard = guard, decode = decode, art = art, capMs = privateCapMs,
    )
    /** Windows locking, a user switch, sleep, sign-out: the private area locks. */
    val session = SessionWatch(sessionPlatform, onLock = { reason -> priv.lockFromAnyThread(reason) })

    /** Reads (or makes) this PC's key, then opens the first paired phone. */
    fun start() = scope.launch {
        session.start()
        val r = withContext(io) {
            // A run that ended while the private area was open (a crash): VLC's art folder comes back.
            art?.recover()
            runCatching {
                // DPAPI failed before: ask Windows again (it may have been still signing in).
                if (sealer is Sealer.Unavailable) {
                    val s = sealerFor()
                    if (s !is Sealer.Unavailable) { sealer = s; phones = PhoneBook(home, s) }
                }
                DesktopIdentity.loadOrCreate(DeskFiles.privateDir(home), sealer) to phones.all()
            }
        }
        r.onSuccess { (id, list) ->
            identity = id
            identityTrouble = null
            storeBroken = false
            list.firstOrNull()?.let(::open)
        }.onFailure { e -> identityTrouble = identityMessage(e); storeBroken = e is Sealer.Broken }
    }

    /** 🗝 Makes a new key: every phone must pair again. Refused (nothing deleted) while sealing doesn't work. */
    fun newKey() = scope.launch {
        close("user")
        val r = withContext(io) {
            runCatching {
                (sealer as? Sealer.Unavailable)?.let { throw Sealer.Broken(it.reason) }
                DesktopIdentity.forget(home)
                phones.forgetAll()
            }
        }
        r.onFailure { identityTrouble = identityMessage(it); storeBroken = it is Sealer.Broken; return@launch }
        phone = null
        identity = null
        identityTrouble = null
        start()
    }

    /** Paired just now: keep the phone (pinned), and open it. When it can't be kept, it's still opened for now. */
    fun paired(p: PairedPhone) = scope.launch {
        val saved = withContext(io) { runCatching { phones.save(p) } }
        open(p)
        saved.onFailure { trouble = "Paired, but this PC couldn't keep the pairing (${it::class.simpleName}). You'll need to pair again next time." }
    }

    /** The phone's address changed (a new DHCP lease): same phone, same pin, new address. */
    fun moveTo(host: String) {
        val p = phone ?: return
        val moved = p.copy(host = host.trim())
        runCatching { PhoneClient.baseUrl(moved.host, moved.port, DeskMath::bindable) }
            .onFailure { trouble = phoneTrouble(it); return }
        scope.launch {
            val saved = withContext(io) { runCatching { phones.save(moved) } }
            open(moved)
            saved.onFailure { trouble = "This PC couldn't keep the new address (${it::class.simpleName})." }
        }
    }

    /** 🗑 Forgets the phone here (the phone keeps its own list: forget this PC there too). */
    fun forget() = scope.launch {
        val p = phone ?: return@launch
        close("user")
        phone = null
        val r = withContext(io) { runCatching { phones.forget(p.fp) } }
        r.onFailure { trouble = "This PC couldn't forget the phone (${it::class.simpleName}). Try again." }
    }

    private fun open(p: PairedPhone) {
        close("stopped")
        val id = identity ?: return
        phone = p
        trouble = null
        library = DeskLibrary.EMPTY
        helloChecked = false
        features = emptyList()
        val c = runCatching { clientFor(id, p) }.getOrElse { trouble = phoneTrouble(it); return }
        client = c
        thumbs = Thumbs(c)
        poll = scope.launch { while (isActive) { refresh(); delay(POLL_MS) } }
    }

    /**
     * Asks the phone for its library again (nothing comes back when it hasn't changed). An answer
     * is used only while the client that asked is still the one in use.
     */
    suspend fun refresh() {
        val c = client ?: return
        loading = true
        try {
            val check = !helloChecked
            val r = withContext(io) {
                runCatching {
                    val h = if (check) c.checkHello() else null
                    h to c.library(library.rev.ifEmpty { null })
                }
            }
            if (client !== c) return
            r.onSuccess { (h, a) ->
                helloChecked = true
                if (h != null) features = h.features
                trouble = null
                if (a is PhoneClient.LibraryAnswer.Changed) library = a.library
                // The phone answers again: a lock that couldn't reach it before goes now.
                priv.flushLock(c)
            }.onFailure { trouble = phoneTrouble(it) }
        } finally {
            if (client === c || client == null) loading = false
        }
    }

    fun refreshNow() {
        manual?.cancel()
        manual = scope.launch { refresh() }
    }

    /** The loopback links (only when [Vlc.useLinks]; made on first use). */
    fun links(): LoopbackProxy? {
        if (!Vlc.useLinks) return null
        val c = client ?: return null
        return links ?: LoopbackProxy(c).also { it.start(); links = it }
    }

    /** A player made for a screen: stopped by [close] if the screen hasn't let it go first. */
    override fun register(t: VlcTile) { if (client == null) t.close() else tiles += t }
    override fun unregister(t: VlcTile) { tiles -= t; t.close() }

    /**
     * Stops talking to the phone: the private area is wiped (and the phone told [reason]), every
     * player stops, every link and stream is cut.
     */
    fun close(reason: String = "quit") {
        client?.let { priv.dropClient(it, reason) }
        poll?.cancel(); poll = null
        manual?.cancel(); manual = null
        loading = false
        playing = null
        for (t in tiles.toList()) t.close()
        tiles.clear()
        links?.close(); links = null
        client?.close(); client = null
        thumbs?.clear(); thumbs = null
    }

    fun quit() { close("quit"); session.stop(); scope.cancel() }

    companion object {
        const val POLL_MS = 30_000L

        fun identityMessage(e: Throwable): String = when (e) {
            is Sealer.Broken -> "Windows couldn't unlock VB Desk's protected key store on this PC (DPAPI). " +
                "Nothing was changed. Try again in a moment; if this keeps happening, sign out of Windows and back in."
            else -> "This PC's VB Desk key can't be read (it may come from another Windows user). Make a new key and pair again."
        }

        /** How this PC is named to the phone ("VB Desk on DESKTOP-1"); shown there only. */
        fun pcName(): String {
            val n = System.getenv("COMPUTERNAME") ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
            return if (n.isNullOrBlank()) "VB Desk" else "VB Desk on ${DeskMath.cleanName(n).take(40)}"
        }
    }
}
