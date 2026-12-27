package app.videobrowser.player.desk

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.ui.RenameFile
import org.json.JSONObject
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 🙋 `/v1/ask` (docs/DESK.md §8.24): what a paired PC asks to have done to the video files
 * themselves. Deleting, moving into the vault and putting back in the gallery always wait for the
 * owner's tap on the phone ([DeskAskActivity]), whatever Android allows VB Player to do by itself,
 * and then run through the phone's own code (`ui/VideoActions`), Android's questions included. A
 * rename, which can be undone, is made at once where Android lets VB Player do it, and waits for
 * the tap where Android wants to ask.
 *
 * - `POST /v1/ask` `{"v":1,"area":…,"id":<op id>,"kind":"delete|hide|unhide|rename","items":[{"mid":…,"name":…}]}`
 *   answers at once with the request's [Ask.json]; sent again with the same id, the same request.
 * - `GET /v1/ask/<id>`: how it stands. `POST /v1/ask/<id>/cancel`: taken back, while it waits.
 *
 * One request per device waits at a time: a new one takes the place of one still waiting; while one
 * is being done, `503 busy`. In memory only. A private request lives with the scope it was made in:
 * when that ends, one still waiting ends too, and it's an unknown route from then on. Under DECOY no
 * media id is known, so every request gets the answer an empty REAL area gives. The notification
 * never says which videos, and for a private request not even what is asked. Nothing is logged.
 */
class DeskAsks(private val env: Env) : DeskRoute, DeskPerDevice {
    enum class Kind { DELETE, HIDE, UNHIDE, RENAME }
    enum class State { WAITING, WORKING, DONE, DENIED, ENDED }

    /** One video of a request, with its new file name for [Kind.RENAME]. */
    class Item(val ref: VideoRef, val name: String = "")

    class Ask internal constructor(
        val id: String, val device: DeskPairing.Device, val kind: Kind, val private: Boolean, internal val epoch: Long,
        @Volatile var items: List<Item>, val total: Int,
    ) {
        @Volatile var state = State.WORKING
            internal set
        @Volatile var done = 0
            internal set
        @Volatile var failed = 0
            internal set
        /** On the clock of [Env.now]: when it began to wait, or was over. */
        @Volatile internal var at = 0L

        internal fun json(canAsk: Boolean): JSONObject = JSONObject().put("id", id).put("kind", kind.name.lowercase()).put("state", state.name.lowercase())
            .put("total", total).put("done", done).put("failed", failed).apply { if (state == State.WAITING) put("canAsk", canAsk) }
    }

    /** What the route needs of the phone (swapped out in tests). */
    interface Env {
        fun loaded(): Boolean
        fun now(): Long
        fun onMain(task: Runnable)
        /** Can a request reach the owner: are notifications allowed? */
        fun canAsk(): Boolean
        /** [ask] waits for the owner: say so. */
        fun show(ask: Ask)
        /** It doesn't any more. */
        fun hide(ask: Ask)
        /** Can this video be moved into the vault, or out of it? Null for a kind that has no such limit. */
        fun fits(kind: Kind, ref: VideoRef): Boolean
        /** Renames [ref]'s file, off the main thread; what is to be done after, on it. A [SecurityException] when Android wants to ask. */
        fun rename(ref: VideoRef, name: String): Runnable
    }

    override val feature = "ask"
    /** 256 KiB: 500 videos, each with a new name of up to 200 characters. Read as a stream. */
    override val bodyCap = 256L * 1024
    override val storeOnly = false
    override fun matches(method: String, path: String) = when (method) {
        "POST" -> path == PATH || CANCEL.matches(path)
        "GET" -> ONE.matches(path)
        else -> false
    }

    /** The requests by id, oldest first. */
    private val asks = LinkedHashMap<String, Ask>()
    private val renames = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-desk-rename").apply { isDaemon = true } }
    private val watched = Collections.newSetFromMap(WeakHashMap<DeskScopes, Boolean>())

    private fun watch(scopes: DeskScopes) = synchronized(watched) {
        if (watched.add(scopes)) scopes.endedListeners += { fp, ended, _ -> endAll { it.private && it.device.fp == fp && it.epoch == ended } }
    }

    override fun handle(call: DeskCall): Boolean {
        watch(call.scopes)
        ONE.matchEntire(call.path)?.takeIf { call.method == "GET" }?.let { m -> return answer(call, find(call, m.groupValues[1])) }
        CANCEL.matchEntire(call.path)?.let { m ->
            val a = find(call, m.groupValues[1])
            if (a != null) over(a, State.ENDED)
            return answer(call, a)
        }
        return begin(call)
    }

    private fun answer(call: DeskCall, a: Ask?): Boolean {
        if (a == null) return call.notFound()
        return call.json(200, a.json(env.canAsk()))
    }

    /** The device's own request [id], a private one only in the scope it was made in. */
    private fun find(call: DeskCall, id: String): Ask? {
        val a = synchronized(asks) { asks[id] }?.takeIf { it.device.id == call.device.id && it.device.fp == call.device.fp } ?: return null
        if (a.private && !call.scopes.isReal(call.device.fp, a.epoch)) return null
        expire(a)
        return a
    }

    private fun begin(call: DeskCall): Boolean {
        val m = try { DeskBody.read(call.body) } catch (_: Exception) { null }
        fun bad() = call.error(400, "bad_request").also { call.closeAfter() }
        if ((m?.get("v") as? DeskBody.Num)?.long() != 1L) return bad()
        val private = when (m["area"]) { "public" -> false; "private" -> true; else -> return bad() }
        val id = (m["id"] as? String)?.takeIf(DeskOps::validOpId) ?: return bad()
        val kind = Kind.entries.firstOrNull { it.name.lowercase() == m["kind"] } ?: return bad()
        val sent = (m["items"] as? List<*>)?.map { it as? Map<*, *> ?: return bad() } ?: return bad()
        if (sent.isEmpty() || sent.size > MAX_ITEMS) return bad()
        val mids = sent.map { it["mid"] as? String ?: return bad() }
        if (mids.toSet().size != mids.size) return bad()
        val names = if (kind == Kind.RENAME) sent.map { it["name"] as? String ?: return bad() } else emptyList()
        if (!env.loaded()) return call.error(503, "busy", listOf("Retry-After" to "5"))
        val scope = if (private) call.scope()?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY } ?: return call.notFound() else null
        synchronized(asks) { asks[id] }?.let { return answer(call, find(call, id)) }

        fun refuse(i: Int, code: String) = call.json(422, JSONObject()
            .put("error", JSONObject().put("code", "op_failed").put("message", DeskServer.message("op_failed"))).put("failed", i).put("opCode", code))
        val items = mids.mapIndexed { i, mid ->
            val ref = call.video(mid)?.takeIf { it.private == private }?.ref ?: return refuse(i, "not_found")
            if (!ref.onPhone || !env.fits(kind, ref)) return refuse(i, "invalid")
            Item(ref, if (kind == Kind.RENAME) Rename.fileName(names[i], ref.name) ?: return refuse(i, "invalid") else "")
        }
        val a = Ask(id, call.device, kind, private, scope?.epoch ?: 0L, items, items.size)
        val old = synchronized(asks) {
            val mine = asks.values.filter { it.device.id == call.device.id }
            if (mine.any { it.state == State.WORKING }) return call.error(503, "busy", listOf("Retry-After" to "2"))
            // Finished ones are kept a while, for a device that lost the answer.
            mine.filter { it.state != State.WAITING }.dropLast(KEEP).forEach { asks.remove(it.id) }
            asks[id] = a
            mine.filter { it.state == State.WAITING }
        }
        old.forEach { over(it, State.ENDED) }
        if (private && call.header(DeskScopes.BG_HEADER)?.trim() != "1") call.scopes.touch(call.device.fp)
        val open = { !private || call.scopes.isReal(call.device.fp, a.epoch) }
        if (kind == Kind.RENAME) renames.execute { rename(a, open) } else await(a)
        // Its scope ended while it was being made: its end listener may have run before it was there.
        if (!open()) over(a, State.ENDED)
        return answer(call, a)
    }

    /** ✏ Each video renamed where Android allows it; the rest wait for the owner. */
    private fun rename(a: Ask, open: () -> Boolean) {
        val wait = ArrayList<Item>()
        for (x in a.items) {
            if (!open()) break
            if (x.name == x.ref.name) { a.done++; continue }
            try {
                val after = env.rename(x.ref, x.name)
                val made = CountDownLatch(1)
                env.onMain { try { after.run() } finally { made.countDown() } }
                made.await(MAIN_WAIT_MS, TimeUnit.MILLISECONDS)
                a.done++
            } catch (_: SecurityException) {
                wait += x
            } catch (_: Exception) {
                a.failed++
            }
        }
        if (wait.isEmpty() || !open()) { a.failed = a.total - a.done; over(a, State.DONE, from = State.WORKING); return }
        a.items = wait
        await(a)
        if (!open()) over(a, State.ENDED)
    }

    private fun await(a: Ask) {
        a.at = env.now()
        a.state = State.WAITING
        env.show(a)
    }

    /** [a], waiting (or in [from]), is over: [to]. */
    private fun over(a: Ask, to: State, from: State = State.WAITING): Boolean {
        synchronized(asks) {
            if (a.state != from) return false
            a.state = to
            a.at = env.now()
        }
        env.hide(a)
        return true
    }

    private fun expire(a: Ask) { if (a.state == State.WAITING && env.now() - a.at >= WAIT_MS) over(a, State.ENDED) }

    private fun endAll(which: (Ask) -> Boolean) = synchronized(asks) { asks.values.filter(which) }.forEach { over(it, State.ENDED) }

    /* ---------- the phone's side ---------- */

    /** The request [id] while it can still be answered, or is being done; null once it's over. */
    fun live(id: String?): Ask? {
        val a = id?.let { synchronized(asks) { asks[it] } } ?: return null
        expire(a)
        return a.takeIf { it.state == State.WAITING || it.state == State.WORKING }
    }

    /** The owner said yes, on the phone's own screen: true when it was still waiting (then the screen does it, and [report]s). */
    fun allow(a: Ask): Boolean {
        expire(a)
        return over(a, State.WORKING)
    }

    fun deny(id: String?) { live(id)?.let { over(it, State.DENIED) } }

    /** How far it is: [done] of its videos so far, and [failed] that couldn't be; [finished]: nothing more is under way. */
    fun report(a: Ask, done: Int, failed: Int, finished: Boolean) {
        synchronized(asks) {
            if (a.state != State.WORKING && a.state != State.DONE) return
            a.done = done; a.failed = failed
            if (finished) { a.state = State.DONE; a.at = env.now() }
        }
    }

    /** Desktop access went off: nobody waits for an answer any more. */
    fun stopped() = endAll { true }

    override fun deviceIds(): Set<String> = synchronized(asks) { asks.values.mapTo(HashSet()) { it.device.id } }
    override fun forgotten(deviceId: String) {
        endAll { it.device.id == deviceId }
        synchronized(asks) { asks.values.removeAll { it.device.id == deviceId } }
    }

    companion object {
        const val PATH = "/v1/ask"
        const val MAX_ITEMS = 500
        /** How long a request waits for the owner. */
        const val WAIT_MS = 10L * 60_000
        private const val MAIN_WAIT_MS = 10_000L
        private const val KEEP = 20
        private val ONE = Regex("/v1/ask/([A-Za-z0-9_-]{22})")
        private val CANCEL = Regex("/v1/ask/([A-Za-z0-9_-]{22})/cancel")

        val shared: DeskAsks by lazy { DeskAsks(Phone(DeskRoutes.appContext)) }
    }

    /** This phone. */
    class Phone(context: Context) : Env {
        private val app = context.applicationContext
        private val main = Handler(Looper.getMainLooper())
        override fun loaded() = Store.loaded
        override fun now() = android.os.SystemClock.elapsedRealtime()
        override fun onMain(task: Runnable) { main.post(task) }
        override fun canAsk() = DeskConfirm.canAsk(app)
        override fun fits(kind: Kind, ref: VideoRef) = when (kind) {
            // Everything can be hidden, moved or just in VB Player; one in the vault already has nothing to move.
            Kind.HIDE -> Vault.canMoveIn(ref) || !Store.isPrivate(ref.key)
            Kind.UNHIDE -> VideoFiles.isPrivateFile(app, ref.uri) || Vault.canMoveIn(ref)
            Kind.RENAME -> RenameFile.why(app, ref) == null
            Kind.DELETE -> true
        }
        override fun rename(ref: VideoRef, name: String): Runnable {
            val original = RenameFile.original(app, ref)
            val to = RenameFile.file(app, ref, name)
            return Runnable { RenameFile.followed(ref, to, original, log = true) }
        }

        override fun show(ask: Ask) {
            // 🎭 The phone is open with the decoy PIN: a private request says nothing at all.
            if (!canAsk() || (ask.private && Privacy.decoy)) return
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            DeskConfirm.channel(app)
            runCatching { NotificationManagerCompat.from(app).notify(noteId(ask), note(app, ask)) }
        }

        override fun hide(ask: Ask) { runCatching { app.getSystemService(NotificationManager::class.java).cancel(noteId(ask)) } }

        private fun noteId(a: Ask) = 0x5E00_0000 or (a.device.id.hashCode() and 0xFFFF)

        /** Who asks and, unless it's private, what for; never which videos, and nothing at all on the lock screen. */
        internal fun note(context: Context, a: Ask): android.app.Notification {
            val code = a.device.id.hashCode() and 0xFFFF
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(context, 0x10000 + code, DeskAskActivity.intent(context, a.id), flags)
            val no = PendingIntent.getBroadcast(context, 0x10000 + code,
                Intent(context, DeskAskNoReceiver::class.java).setAction(DeskAskNoReceiver.ACTION).putExtra(DeskAskActivity.EXTRA_ID, a.id), flags)
            return NotificationCompat.Builder(context, DeskConfirm.CHANNEL)
                .setSmallIcon(R.drawable.ic_lock)
                .setContentTitle(if (a.private) "Your PC needs your OK" else DeskAskActivity.title(a))
                .setContentText("Asked by ${a.device.label}. Tap to look.")
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(NotificationCompat.Builder(context, DeskConfirm.CHANNEL).setSmallIcon(R.drawable.ic_lock)
                    .setContentTitle("VB Player — Unlock your phone to answer a request").build())
                .setTimeoutAfter(WAIT_MS)
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(0, "Look", open)
                .addAction(0, "No", no)
                .build()
        }
    }
}

/** 🙋 No, from the notification: nothing is changed, so it needs no unlock. */
class DeskAskNoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION) DeskAsks.shared.deny(intent.getStringExtra(DeskAskActivity.EXTRA_ID))
    }

    companion object { const val ACTION = "app.videobrowser.player.desk.ASK_NO" }
}
