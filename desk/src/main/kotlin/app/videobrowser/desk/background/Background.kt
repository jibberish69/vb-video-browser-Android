package app.videobrowser.desk.background

import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.store.SyncFolders
import java.nio.file.Path

/**
 * 🌙 VB Desk in the background (ROADMAP-5 §1.7): while a phone is paired and the PC is on the
 * home network, one mailbox poll stays open ([Mailbox]) and the [Finder] keeps track of where the
 * phone is; away from home, and before any home is recorded, nothing is sent at all. Items that work while nobody looks (backups,
 * videos moved off the phone) [own] their event types here and check [storeAllowed] before they
 * touch the store folder.
 *
 * [attach] follows the client VB Desk uses (a new phone, a new address, none). [tick] runs the
 * finder and starts or stops the mailbox; [start] calls it on a daemon thread. Each phone's
 * mailbox [Mailbox.Progress] (its `run`, `after` and owners' lanes) is kept here, so a mailbox made
 * again (away and home again, a new client) resumes where the last one got to. Every mailbox
 * polls only while [mayTalk] says so, checked right before each poll.
 */
class Background(
    private val finder: Finder,
    /** A mailbox for a client, resuming a phone's progress, polling only while the gate allows. */
    private val mailboxFor: (PhoneClient, Mailbox.Progress, () -> Boolean) -> Mailbox = { c, progress, gate -> Mailbox.forPhone(c, progress, gate) },
    private val sync: SyncFolders = SyncFolders(),
    /** The phone answered at another address (found by the sweep): VB Desk should move there. */
    private val onMoved: (PairedPhone, String) -> Unit = { _, _ -> },
    /** Start the mailbox's own polling thread (the tests poll it by hand). */
    private val autoPoll: Boolean = true,
) {
    /** What the background is doing, for the tray's tooltip and the status line (no names). */
    enum class Status(val text: String) {
        IDLE(""), CONNECTED("Connected"), LOOKING("Looking for the phone"), AWAY("Away from home");
    }

    @Volatile var status: Status = Status.IDLE; private set
    @Volatile var onStatus: (Status) -> Unit = {}
    private val owners = LinkedHashMap<String, (Mailbox.Event) -> Unit>()
    private var client: PhoneClient? = null
    private var phone: PairedPhone? = null
    @Volatile var mailbox: Mailbox? = null; private set
    private var thread: Thread? = null
    /** Each phone's mailbox progress (by fingerprint), kept across mailboxes. */
    private val progress = HashMap<String, Mailbox.Progress>()

    /** [owner] gets [type]'s events from every mailbox from now on. */
    @Synchronized fun own(type: String, owner: (Mailbox.Event) -> Unit) { owners[type] = owner; mailbox?.own(type, owner) }

    /**
     * VB Desk now talks to [phone] through [client]. Both null means no phone: the phone was
     * forgotten (VB Desk drops its phone only then), so what VB Desk kept about it goes too ([forget]).
     */
    @Synchronized fun attach(client: PhoneClient?, phone: PairedPhone?) {
        if (client === this.client && phone == this.phone) return
        val was = this.phone
        mailbox?.stop()
        mailbox = null
        this.client = client
        this.phone = phone
        if (phone == null && was != null) forget(was.fp)
        set(Status.IDLE)
    }

    /** A phone forgotten: its home network and its mailbox progress go (its lanes stop). */
    @Synchronized fun forget(fp: String) {
        progress.remove(fp)?.close()
        finder.forget(fp)
    }

    /**
     * True while VB Desk's own requests may go to [phone] (ROADMAP-5 §1.7): on its home network,
     * or, before one is recorded, to its last address only (that first contact records home).
     * Background work asks the stricter [Finder.atHome]: it sends nothing until home is recorded.
     */
    fun mayTalk(phone: PairedPhone): Boolean = finder.mayTalk(phone)

    /** [phone] answered (to anything): this network is its home, and the finder rests. */
    fun reached(phone: PairedPhone) = finder.reached(phone)

    /**
     * [Finder.atHome] (the background's own rule) as a gate for [phone]'s client, asked before
     * every request: looked up again at most every [everyMs] of wall time (which runs on while
     * the PC sleeps), so hundreds of pictures don't each read the network.
     */
    fun gateFor(phone: PairedPhone, everyMs: Long = GATE_MS, now: () -> Long = System::currentTimeMillis): () -> Boolean {
        var at = Long.MIN_VALUE
        var open = false
        val lock = Any()
        return {
            synchronized(lock) {
                val t = now()
                if (at == Long.MIN_VALUE || t - at >= everyMs || t < at) { open = finder.atHome(phone); at = t }
                open
            }
        }
    }

    /** [reached] for every answer [phone]'s client hears, at most every [everyMs]. */
    fun answersFrom(phone: PairedPhone, everyMs: Long = REACHED_MS, now: () -> Long = System::currentTimeMillis): () -> Unit {
        var at = Long.MIN_VALUE
        val lock = Any()
        return {
            val due = synchronized(lock) {
                val t = now()
                (at == Long.MIN_VALUE || t - at >= everyMs || t < at).also { if (it) at = t }
            }
            if (due) reached(phone)
        }
    }

    /** One look: at home the mailbox runs, away it stops (and nothing is sent). */
    fun tick() {
        val (c, p) = synchronized(this) { client to phone }
        if (c == null || p == null) { set(Status.IDLE); return }
        if (!finder.recorded(p)) {
            // No home yet: nothing in the background until VB Desk itself has reached the phone.
            stopMailbox()
            finder.tick(p) // sends nothing
            set(Status.IDLE)
            return
        }
        if (!finder.atHome(p)) {
            stopMailbox()
            finder.tick(p) // records AWAY; sends nothing
            set(Status.AWAY)
            return
        }
        val m = synchronized(this) {
            if (this.client !== c) return
            val m = mailbox ?: mailboxFor(c, progress.getOrPut(p.fp) { Mailbox.Progress() }, { finder.atHome(p) }).also { nm ->
                for ((t, o) in owners) nm.own(t, o)
                nm.onPoll = { ok -> if (ok) finder.reached(p) }
                mailbox = nm
            }
            // Started under the lock, and only while it is still the current one: an attach or a
            // stop on another thread can't leave a dropped mailbox polling.
            if (autoPoll && !m.running) m.start()
            m
        }
        // While the mailbox answers, the phone is where VB Desk thinks; otherwise look for it.
        if (m.failures == 0 && finder.state == Finder.State.FOUND) { set(Status.CONNECTED); return }
        val r = finder.tick(p)
        when {
            r.state == Finder.State.FOUND && r.moved && r.host != null -> { stopMailbox(); onMoved(p, r.host) }
            r.state == Finder.State.FOUND -> set(Status.CONNECTED)
            r.state == Finder.State.AWAY -> { stopMailbox(); set(Status.AWAY) }
            r.probed -> set(Status.LOOKING)
        }
    }

    /**
     * True when [folder] may hold the store now. Checked at every start and at the start of every
     * window: a folder that has become synced pauses backups and moving videos off.
     */
    fun storeAllowed(folder: Path): Boolean = sync.allowed(folder)

    @Synchronized private fun stopMailbox() { mailbox?.stop(); mailbox = null }

    private fun set(s: Status) { if (status != s) { status = s; onStatus(s) } }

    /** Ticks every [everyMs] on a daemon thread until [stop]. */
    @Synchronized fun start(everyMs: Long = 5_000) {
        if (thread?.isAlive == true) return
        thread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                runCatching { tick() }
                try { Thread.sleep(everyMs) } catch (_: InterruptedException) { return@Thread }
            }
        }, "vbdesk-background").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() {
        thread?.interrupt(); thread = null
        mailbox?.stop(); mailbox = null
    }

    companion object {
        /** How long [gateFor] keeps its answer. */
        const val GATE_MS = 2_000L
        /** How often [answersFrom] records home at most. */
        const val REACHED_MS = 10_000L
    }
}

/**
 * 🚪 Which of VB Desk's own requests may go (ROADMAP-5 §1.7), for the client of each phone.
 *
 * - **While the window is [shown]** the owner is using VB Desk, and sees "Away from home" in the
 *   top bar: the window's requests go, as they always have, and the phone's answer there records
 *   that network as home (a new router or a first run heal themselves the moment the owner looks).
 * - **While VB Desk runs hidden** (in the tray, as after Start with Windows): its requests follow
 *   the background's rule exactly. Only on the recorded home network, and nothing at all before
 *   one is recorded, so a laptop opened in a cafe sends nothing.
 */
class OwnRequests(private val bg: Background) {
    @Volatile var shown: Boolean = true

    /** The gate for [phone]'s client. */
    fun gate(phone: PairedPhone): () -> Boolean {
        val home = bg.gateFor(phone)
        return { shown || home() }
    }

    /** What [phone]'s client calls on each answer. */
    fun answers(phone: PairedPhone): () -> Unit = bg.answersFrom(phone)

    /** A client for [phone] with this gate ([addressAllowed]: the tests allow loopback). */
    fun client(
        identity: app.videobrowser.desk.DesktopIdentity,
        phone: PairedPhone,
        addressAllowed: (java.net.InetAddress) -> Boolean = app.videobrowser.player.desk.DeskMath::bindable,
    ): PhoneClient = PhoneClient(identity, phone, addressAllowed, gate = gate(phone), onAnswer = answers(phone))
}
