package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import java.io.IOException

/**
 * 🙋 What this PC asks the phone to do to the video files themselves (docs/DESK.md §8.24): delete
 * them, move them into the vault, put them back in the gallery, or rename one. The phone asks its
 * owner before it touches a file (a rename it may make at once: it can be undone), so [now] says
 * what it waits for until it's answered there, and [said] how it went.
 *
 * One request at a time. The very same request (its id) goes again when the phone couldn't be
 * reached, and the phone takes it once. State is the window's thread's; the calls run on [io]. The
 * private area's lives in a slot of the [PrivateMirror] and goes with it on every lock: the phone
 * ends the request itself then.
 */
class PhoneAsk(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val area: String,
    /** A call to the phone; blocks. */
    private val call: (method: String, path: String, body: ByteArray?) -> PhoneClient.Answer,
    /** Sends the changes still queued; blocks. A renamed video goes by another id on the phone. */
    private val first: () -> Unit,
    /** The files changed: the library is to be read again. */
    private val changed: () -> Unit,
    private val everyMs: Long = EVERY_MS,
) : PrivateMirror.Wipeable {
    enum class Kind(val doing: String, val undone: String) {
        DELETE("delete", "Nothing was deleted."), HIDE("move into the vault", "Nothing was moved."),
        UNHIDE("put back in the gallery", "Nothing was moved."), RENAME("rename", "Nothing was renamed.");

        val wire: String get() = name.lowercase()
        /** "delete 3 videos", "move 1 video into the vault". */
        fun of(n: Int): String { val v = videos(n); return when (this) { DELETE -> "delete $v"; HIDE -> "move $v into the vault"; UNHIDE -> "put $v back in the gallery"; RENAME -> "rename $v" } }
    }

    /** A request under way. [working]: the owner said yes, and [done] of its videos are done. */
    class Now(val kind: Kind, val total: Int, val waiting: Boolean, val working: Boolean, val done: Int) {
        val text: String get() = when {
            waiting -> "📱 Say yes on your phone to ${kind.of(total)}. Nothing changes until you do."
            working -> "📱 The phone is working on it" + if (total > 1) ": $done of $total" else "…"
            else -> "📱 Asking your phone…"
        }
    }

    var now by mutableStateOf<Now?>(null); private set
    /** How it went, until the owner has read it. */
    var said by mutableStateOf<String?>(null)
    private var job: Job? = null
    private var id = ""
    private var dead = false

    /** Asks the phone; [name] is the new one for a rename (of one video). False when nothing was asked, with why in [said]. */
    fun ask(kind: Kind, videos: List<DeskVideo>, name: String = ""): Boolean {
        if (dead || videos.isEmpty()) return false
        if (now != null) { said = "Your phone is still asking about the last one. Answer it there, or cancel it here."; return false }
        val list = videos.distinctBy { it.mid }.filter { it.storeId.isEmpty() }
        if (list.isEmpty()) { said = "That's kept only on this PC. Bring it back to the phone first."; return false }
        if (list.size > MAX_ITEMS) { said = "That's more than $MAX_ITEMS videos. Pick fewer at a time."; return false }
        said = null
        now = Now(kind, list.size, waiting = false, working = false, done = 0)
        val mine = Ops.newId()
        id = mine
        val body = J.obj(
            "v" to 1, "area" to area, "id" to mine, "kind" to kind.wire,
            "items" to JsonArray(list.map { v -> if (kind == Kind.RENAME) J.obj("mid" to v.mid, "name" to name) else J.obj("mid" to v.mid) }),
        ).toString().toByteArray(Charsets.UTF_8)
        job = scope.launch { follow(kind, list, mine, body) }
        return true
    }

    private suspend fun follow(kind: Kind, list: List<DeskVideo>, mine: String, body: ByteArray) {
        var a = withContext(io) {
            runCatching(first)
            var r: PhoneClient.Answer? = null
            for (i in 0 until TRIES) {
                r = try { call("POST", PATH, body) } catch (e: IOException) { null }
                if (r != null && r.status != 503) break
                if (i < TRIES - 1) delay(everyMs)
            }
            r
        }
        if (a == null) return end("Your phone didn't answer. If it asks you about this, say No there, or say yes and it's done.")
        if (a.status != 200) return end(refusal(kind, list, a))
        var missed = 0
        while (true) {
            if (a != null) {
                val o = J.parse(a.text)
                val done = o?.int("done") ?: 0
                when (o?.str("state")) {
                    "waiting" -> {
                        if (!o.bool("canAsk", true)) {
                            withContext(io) { runCatching { call("POST", "$PATH/$mine/cancel", null) } }
                            return end("Your phone can't ask you: notifications are off for VB Player there. Turn them on in Android's settings, then try again.")
                        }
                        now = Now(kind, list.size, waiting = true, working = false, done = done)
                    }
                    "working" -> now = Now(kind, list.size, waiting = false, working = true, done = done)
                    "done" -> { changed(); return end(outcome(kind, done, o.int("failed"))) }
                    "denied" -> { if (done > 0) changed(); return end("You said no on the phone. " + if (done > 0) "$done of ${list.size} were done before that." else kind.undone) }
                    else -> { if (done > 0) changed(); return end("The phone stopped waiting for an answer. " + kind.undone) }
                }
            }
            delay(everyMs)
            a = withContext(io) { try { call("GET", "$PATH/$mine", null) } catch (e: IOException) { null } }
            if (a != null && a.status == 200) { missed = 0; continue }
            // Not there any more (VB Player was closed on the phone, say): what was done, the library tells.
            if (a?.status == 404) { changed(); return end("The phone doesn't know about this any more. Look at the list to see what was done.") }
            a = null
            if (++missed >= MAX_MISSED) { changed(); return end("Your phone stopped answering. Look at the list once it's back to see what was done.") }
        }
    }

    private fun end(text: String) {
        now = null
        id = ""
        job = null
        if (!dead) said = text
    }

    private fun refusal(kind: Kind, list: List<DeskVideo>, a: PhoneClient.Answer): String {
        val o = J.parse(a.text)
        if (a.status == 422) {
            val v = list.getOrNull(o?.int("failed", -1) ?: -1)?.let { "“${it.ref.name}”" } ?: "one of them"
            if (o?.str("opCode") == "not_found") { changed(); return "$v isn't on the phone any more. ${kind.undone}" }
            return when (kind) {
                Kind.RENAME -> "The phone can't rename $v. Another app may have hidden it, or the name can't be used."
                else -> "The phone can't ${kind.doing}: $v. ${kind.undone}"
            }
        }
        return when (a.status) {
            503 -> "The phone is busy with something else. Try again in a moment."
            404 -> "Update VB Player on your phone to ${kind.of(list.size)} from here."
            else -> "The phone didn't take it (${o?.obj("error")?.str("code") ?: a.status}). ${kind.undone}"
        }
    }

    private fun outcome(kind: Kind, done: Int, failed: Int): String {
        if (done == 0) return kind.undone + " The phone couldn't, or you said no when Android asked."
        val v = videos(done)
        val ok = when (kind) {
            Kind.DELETE -> "🗑 $v deleted."
            Kind.HIDE -> "🔒 $v moved into the vault."
            Kind.UNHIDE -> "🔓 $v back in the gallery."
            Kind.RENAME -> "✏ $v renamed."
        }
        return if (failed == 0) ok else "$ok ${if (failed == 1) "1 wasn't" else "$failed weren't"}."
    }

    /** ✕ Takes the request back while the phone still waits. One the owner has said yes to is finished there. */
    fun cancel() {
        val n = now ?: return
        val mine = id
        if (!n.waiting || mine.isEmpty()) return
        scope.launch {
            val a = withContext(io) { try { call("POST", "$PATH/$mine/cancel", null) } catch (e: IOException) { null } }
            // Answered meanwhile, on the phone or here: how it went is said as usual.
            if (dead || id != mine) return@launch
            if (a?.status == 200 && J.parse(a.text)?.str("state") == "ended") { job?.cancel(); end("Taken back. ${n.kind.undone}") }
            else if (a == null) said = "Your phone didn't answer. Say No there."
        }
    }

    /** Stops looking (another phone, or VB Desk closes); the phone goes on waiting for its owner a while. */
    fun stop() {
        job?.cancel(); job = null
        now = null
        said = null
        id = ""
    }

    override fun wipe() { dead = true; stop() }

    companion object {
        const val FEATURE = "ask"
        const val PATH = "/v1/ask"
        const val EVERY_MS = 1_500L
        const val MAX_ITEMS = 500
        /** The request goes again this often when the phone doesn't answer, or is busy. */
        private const val TRIES = 3
        /** After this many looks in a row without an answer (each may take its whole timeout), it's given up. */
        private const val MAX_MISSED = 20

        fun videos(n: Int): String = if (n == 1) "1 video" else "$n videos"
    }
}
