package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.videobrowser.desk.background.Background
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
import java.io.IOException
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
 *
 * Changes made here go to the phone through [ops], the public ops queue (ROADMAP-5 §1.2), kept
 * sealed on disk ([PendingOps]) so a crash or a quit loses nothing, and wiped when the phone is
 * forgotten. [background] (ROADMAP-5 §1.7) follows the phone VB Desk talks to.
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
    enum class Tab { VIDEOS, CLIPS, WALL, PRIVATE, BACKUPS, JOBS, STORE }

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

    /** ⚙ What the owner chose for the screens. */
    val prefs = DeskPrefs(home)
    /** 🎭 What is on besides the lists. */
    val stage = Stage()
    /** ✏ Favorites, tags, playlists and clips changed in the lists. */
    val editor = LibraryEditor({ library }, { if (features.isNotEmpty() && "ops" !in features) null else ops })

    /** 🙋 What is asked of the phone about its public files. */
    val asks = PhoneAsk(
        scope, io, DeskLibrary.PUBLIC,
        call = { method, path, body -> (client ?: throw IOException("Not connected")).call(method, path, body, timeoutMs = 10_000) },
        first = { ops?.sendAll() },
        // The phone's gallery may take a moment to settle: read now, and once more a little later.
        changed = { refreshNow(); scope.launch { delay(AGAIN_MS); if (!loading) refreshNow() } },
    )

    /** 😴 When everything stops by itself (the clock's ms; 0: never). */
    var sleepAt by mutableStateOf(0L)

    /** 😴 The time is up: the players stop, and the private area locks. */
    fun sleep() {
        sleepAt = 0
        playing = null
        stage.side.clear()
        if (tab == Tab.WALL) tab = Tab.VIDEOS
        priv.lockByOwner()
    }

    /** Read by the ops queue's own thread too. */
    @Volatile var client: PhoneClient? = null; private set
    var thumbs: Thumbs? = null; private set
    private var links: LoopbackProxy? = null
    private var poll: Job? = null
    private var manual: Job? = null
    private var helloChecked = false
    private val tiles = LinkedHashSet<VlcTile>()
    /** What the phone's hello said it serves. */
    var features by mutableStateOf<List<String>>(emptyList()); private set

    /**
     * 📤 The public ops queue of the phone open now (ROADMAP-5 §1.2): every change made here goes
     * through it. Read from disk when the phone opens (null until then, and with no phone). It
     * stays the same across a new address or a new client for the same phone, and sends through
     * whichever client is in use for that phone.
     */
    @Volatile var ops: OpsQueue? = null; private set
    /** Which phone [ops] is for. */
    private var opsFp: String? = null
    private var opsJob: Job? = null
    private var opsLoad: Job? = null
    /** How many changes wait for the phone ("⏳ 3 changes waiting for the phone"); 0: all saved there. */
    var opsWaiting by mutableStateOf(0); private set
    /** What the queue last had to say ("1 change couldn't be made on the phone"); the screen clears it. */
    var opsNotice by mutableStateOf<String?>(null)

    /** 🌙 VB Desk in the background ([Background], ROADMAP-5 §1.7), given by the application before [start]. */
    @Volatile var background: Background? = null; private set

    /** Holds [bg] and has it follow the phone open now (and every one opened or forgotten later). */
    fun useBackground(bg: Background) {
        background = bg
        bg.attach(client, phone)
    }

    /** 🔒 The private area. */
    val priv = PrivateArea(
        scope, io, client = { client }, features = { features }, publicRev = { library.rev },
        // Asked again every second or so while the area is open: a read under way is let finish.
        publicChanged = { if (!loading) refreshNow() }, guard = guard, decode = decode, art = art, capMs = privateCapMs,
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
        val q = dropOps(null)
        val r = withContext(io) {
            runCatching {
                (sealer as? Sealer.Unavailable)?.let { throw Sealer.Broken(it.reason) }
                DesktopIdentity.forget(home)
                phones.forgetAll()
                // Every phone must pair again: no change kept for any of them goes anywhere.
                runCatching { q?.wipe() }
                PendingOps(home, "", sealer).delete()
            }
        }
        r.onFailure { identityTrouble = identityMessage(it); storeBroken = it is Sealer.Broken; return@launch }
        phone = null
        background?.attach(null, null)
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
        // Its home network and mailbox progress go too.
        background?.attach(null, null)
        val q = dropOps(p.fp)
        val r = withContext(io) {
            // What was queued for it goes, from memory and from disk.
            runCatching { q?.wipe() }
            runCatching { PendingOps(home, p.fp, sealer).delete() }
            runCatching { phones.forget(p.fp) }
        }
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
        background?.attach(c, p)
        openOps(p)
    }

    /* ---------- 📤 the public ops queue ---------- */

    /** [p]'s queue sends again (the one already here, or read from disk first). */
    private fun openOps(p: PairedPhone) {
        val same = ops?.takeIf { opsFp == p.fp }
        if (same != null) { opsJob = same.launchIn(scope, io); return }
        dropOps(null)
        opsLoad = scope.launch {
            // Reading and unsealing the saved queue is file work.
            val q = withContext(io) { runCatching { opsFor(p) }.getOrNull() } ?: return@launch
            // Forgotten, or another phone opened, meanwhile: not used.
            if (phone?.fp != p.fp || client == null || ops != null) return@launch
            ops = q
            opsFp = p.fp
            opsWaiting = q.waiting
            opsJob = q.launchIn(scope, io)
        }
    }

    /**
     * Stops the queue (of [fp] only, or whichever with null) and lets it go; it's given back so the
     * caller can wipe it. What it saved on disk stays unless the caller deletes it.
     */
    private fun dropOps(fp: String?): OpsQueue? {
        if (fp != null && opsFp != fp) return null
        opsLoad?.cancel(); opsLoad = null
        opsJob?.cancel(); opsJob = null
        val q = ops
        ops = null
        opsFp = null
        opsWaiting = 0
        opsNotice = null
        return q
    }

    /** A queue for [p], read from its saved file; it sends through [client] only while that is [p]'s. */
    private fun opsFor(p: PairedPhone): OpsQueue {
        fun mine(): PhoneClient = client?.takeIf { it.phone.fp == p.fp && !it.isClosed } ?: throw IOException("Not talking to this phone")
        val q = OpsQueue(
            DeskLibrary.PUBLIC,
            send = { body, timeout -> mine().call("POST", "/v1/ops", body, timeoutMs = timeout) },
            fetch = { (mine().library(null) as? PhoneClient.LibraryAnswer.Changed)?.library },
            disk = PendingOps(home, p.fp, sealer),
        )
        // Told on the sending thread: the screens' state is changed on the window's.
        q.onChange = { scope.launch { if (ops === q) opsWaiting = q.waiting } }
        q.onNotice = { text -> scope.launch { if (ops === q) opsNotice = text } }
        q.onStale = { scope.launch { if (ops === q) refreshNow() } }
        // The phone's library moved on with the batch: read it (an unchanged one costs a 304).
        q.onResults = { scope.launch { if (ops === q && q.rev != library.rev) refreshNow() } }
        return q
    }

    /**
     * Asks the phone for its library again (nothing comes back when it hasn't changed). An answer
     * is used only while the client that asked is still the one in use.
     */
    suspend fun refresh() {
        val c = client ?: return
        loading = true
        try {
            // Asked again while the phone lacks something VB Desk knows: it may have been updated meanwhile.
            val check = !helloChecked || !features.containsAll(NEWEST)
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
        stage.leaveNow()
        asks.stop()
        client?.let { priv.dropClient(it, reason) }
        poll?.cancel(); poll = null
        // The queue stops sending; what it holds stays (in memory and on disk) for the next open.
        opsLoad?.cancel(); opsLoad = null
        opsJob?.cancel(); opsJob = null
        manual?.cancel(); manual = null
        loading = false
        playing = null
        stage.clear()
        for (t in tiles.toList()) t.close()
        tiles.clear()
        links?.close(); links = null
        client?.close(); client = null
        thumbs?.clear(); thumbs = null
    }

    fun quit() { close("quit"); session.stop(); scope.cancel() }

    companion object {
        const val POLL_MS = 30_000L
        /** What the newest VB Player serves that an older one doesn't. */
        private val NEWEST = listOf(PhoneAsk.FEATURE, Ops.OPS2)
        /** After files changed on the phone, its library is read again this much later. */
        const val AGAIN_MS = 4_000L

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
