package app.videobrowser.desk.clip

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.videobrowser.desk.DeskApp
import app.videobrowser.desk.DeskLibrary
import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.OpsQueue
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Players
import app.videobrowser.desk.PrivateArea
import app.videobrowser.desk.PrivateClient
import app.videobrowser.desk.PrivateMirror
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.IOException

/**
 * ✂ What marking clips needs around a player (ROADMAP-5 §4), for one area: the library as the
 * phone has it, the ops queue the changes go through, and the filmstrip's pictures.
 */
interface Marking {
    /** The queue changes go to the phone through; null while they can't be made. */
    val queue: OpsQueue?
    /** How many changes the phone hasn't taken yet. */
    val waiting: Int
    /** What the queue had to say ("1 change couldn't be made: …"), until [heard]. */
    val queueNotice: String?
    fun heard()
    /** Why nothing can be marked here at all, or null. */
    val refused: String?
    /** The area's library: its rev ("" when it hasn't been read), and [mid] in it. */
    val rev: String
    /** The library is being read from the phone now. */
    val reading: Boolean get() = false
    fun video(mid: String): DeskVideo?
    /** A filmstrip picture of [mid] (a background request). Blocks. */
    fun thumb(mid: String, atMs: Long): ByteArray?
    /** The session and strip open now (null: the player closed). */
    fun showing(session: ClipSession?, strip: Filmstrip?)
    /** Keeps the area's library up with the phone while a player is open. */
    suspend fun follow()

    companion object {
        const val UPDATE = "Update VB Player on your phone to mark clips here"

        /** The marking for the area [players] belongs to; null where there is none. */
        fun of(players: Players): Marking? = when (players) {
            is DeskApp -> PublicMarks(players)
            is PrivateArea -> PrivateMarks.of(players)
            else -> null
        }
    }
}

/** ✂ Marking public videos: the app's own queue ([DeskApp.ops], sealed on disk) and library. */
class PublicMarks(private val app: DeskApp) : Marking {
    override val queue: OpsQueue? get() = if (refused == null) app.ops else null
    override val waiting: Int get() = app.opsWaiting
    override val queueNotice: String? get() = app.opsNotice
    override fun heard() { app.opsNotice = null }
    // Until the phone's hello is here nothing is known: changes wait in the queue.
    override val refused: String? get() = if (app.features.isNotEmpty() && "ops" !in app.features) Marking.UPDATE else null
    override val rev: String get() = app.library.rev
    override val reading: Boolean get() = app.loading
    override fun video(mid: String): DeskVideo? = app.library.byMid[mid]
    override fun thumb(mid: String, atMs: Long): ByteArray? {
        val c = app.client ?: throw IOException("Not connected")
        return Filmstrip.thumb(mid, atMs) { c.call("GET", it, background = true) }
    }
    override fun showing(session: ClipSession?, strip: Filmstrip?) {}

    /**
     * `/v1/changes` while the player is open: a change made on the phone shows here in a moment.
     * One thing at a time: the phone is asked again only once the library it announced has been
     * read, however long that takes ([DeskApp.refreshNow] would drop the read under way each time).
     */
    override suspend fun follow() {
        var gap = FOLLOW_MS
        while (true) {
            // The open private area waits at `/v1/changes` itself and reads the public library too;
            // the phone keeps one waiter per PC, so a second one would cut it off each time (§8.11).
            if (app.priv.isOpen) { delay(1_000); continue }
            val c = app.client
            if (c == null || "changes" !in app.features || rev.isEmpty()) { delay(1_000); continue }
            val since = rev
            val asked = System.nanoTime()
            val now = try { runInterruptible(Dispatchers.IO) { c.changes(since, "", open = false).rev } } catch (e: CancellationException) { throw e } catch (e: Exception) { delay(10_000); null }
            // The phone's rev also moves every few seconds while it plays a video: an answer that
            // came at once makes the next question wait longer, one the phone waited with doesn't.
            gap = if (now != null && now != since && msSince(asked) < FOLLOW_MS) (gap * 2).coerceAtMost(MAX_FOLLOW_MS) else FOLLOW_MS
            val readAt = System.nanoTime()
            if (now != null && now != since) {
                while (app.loading) delay(100)
                if (now != rev && app.client === c) app.refresh()
            }
            // Never more than half the time spent reading the library.
            delay(maxOf(gap, msSince(readAt)))
        }
    }

    private fun msSince(nanos: Long) = (System.nanoTime() - nanos) / 1_000_000

    private companion object {
        const val FOLLOW_MS = 2_000L
        const val MAX_FOLLOW_MS = 15_000L
    }
}

/**
 * 🔒 Marking private videos (ROADMAP-5 §4.4, §4.5): the queue, the session (A, B, undo) and the
 * filmstrip live only here, in a slot of the [PrivateMirror], and go with it on every lock,
 * silently. On a lock the owner starts, what's queued is sent first ([flush], at most
 * [PrivateArea.FLUSH_MS]). Everything goes through [PrivateClient], so nothing reaches the phone,
 * and no answer is read, once the area has locked.
 */
class PrivateMarks internal constructor(private val mirror: PrivateMirror, private val client: PrivateClient) : Marking, PrivateMirror.Flushable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var features by mutableStateOf<List<String>?>(null)
    @Volatile private var dead = false
    private var session: ClipSession? = null
    private var strip: Filmstrip? = null

    /** The batch sent last: the same one again is a retry nobody pressed a key for. */
    private var lastBatch: ByteArray? = null

    internal val ops = OpsQueue(
        DeskLibrary.PRIVATE,
        send = { body, timeout ->
            // The owner's own change counts as use; sending it again by itself doesn't (§1.9).
            val again = lastBatch?.contentEquals(body) == true
            lastBatch = body
            client.call("POST", "/v1/ops", body, background = again, timeoutMs = timeout)
        },
        fetch = {
            val a = client.call("GET", "/v1/library?area=private", background = true)
            try { if (a.status == 200) DeskLibrary.parse(a.text, DeskLibrary.PRIVATE) else null } finally { a.body.fill(0) }
        },
    )

    override var waiting by mutableStateOf(0); private set
    override var queueNotice by mutableStateOf<String?>(null); private set

    init {
        ops.onChange = { if (!dead) waiting = ops.waiting }
        ops.onNotice = { if (!dead) queueNotice = it }
        ops.launchIn(scope, Dispatchers.IO)
        // A phone without /v1/ops answers 404, which would read as "the area has locked": ask first.
        scope.launch {
            while (isActive && features == null) {
                val f = runCatching {
                    client.call("GET", "/v1/hello", background = true, goneOn404 = false).takeIf { it.status == 200 }
                        ?.let { PhoneClient.parseHello(it.text).features }
                }.getOrNull()
                if (f != null) features = f else delay(2_000)
            }
        }
    }

    override val queue: OpsQueue? get() = if (!dead && features?.contains("ops") == true) ops else null
    override fun heard() { queueNotice = null }
    override val refused: String? get() = if (features?.contains("ops") == false) Marking.UPDATE else null
    override val rev: String get() = mirror.rev
    override fun video(mid: String): DeskVideo? = mirror.library.byMid[mid]
    override fun thumb(mid: String, atMs: Long): ByteArray? = Filmstrip.thumb(mid, atMs) { client.call("GET", it, background = true) }

    override fun showing(session: ClipSession?, strip: Filmstrip?) {
        if (this.session !== session) this.session?.wipe()
        if (this.strip !== strip) this.strip?.wipe()
        this.session = session
        this.strip = strip
        if (dead) { session?.wipe(); strip?.wipe() }
    }

    /** The private area follows the phone itself ([PrivateArea], `/v1/changes`). */
    override suspend fun follow() {}

    override suspend fun flush() = ops.drainThenWipe(PrivateArea.FLUSH_MS)

    override fun wipe() {
        dead = true
        scope.cancel()
        ops.onNotice = {}
        ops.wipe()
        lastBatch?.fill(0)
        lastBatch = null
        session?.wipe()
        strip?.wipe()
        session = null
        strip = null
        waiting = 0
        queueNotice = null
    }

    companion object {
        private val KEY = PrivateMirror.Key<PrivateMarks>("clip marking")

        /** The open private area's marking; null once it has locked. */
        fun of(area: PrivateArea): PrivateMarks? {
            val m = area.mirror ?: return null
            m.peek(KEY)?.let { return it }
            val c = area.privateClient()?.takeIf { it.mirror === m } ?: return null
            return m.slot(KEY) { PrivateMarks(m, c) }
        }
    }
}
