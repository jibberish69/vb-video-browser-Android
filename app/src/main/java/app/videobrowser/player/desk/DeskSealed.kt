package app.videobrowser.player.desk

import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.Verifier
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.SecureRandom

/**
 * 🔐 Sending and checking whole files (docs/ROADMAP-5.md §1.5), feature `sealed`:
 *
 * - `GET /v1/sealed/{id}?store=backup|offload`: a segment or a sealed records file, made as it's
 *   sent ([SealedSource]). `Range` only from a 1 MiB boundary (`bytes=<n·1 MiB>-`) no further
 *   than the slices recorded as sent ([SealedSource.resumable]), `416` otherwise: that is all a
 *   resume needs, and the PC then pulls from 0. `404 not_found` for any id the phone didn't hand
 *   to **this** device in a plan ([offer]), so a device that only guesses gets nothing, and for
 *   one whose own record is damaged (its state fails `changed`, naming that id: it needs a new one).
 * - `POST /v1/stored` (`{"store","fileId","size","sha256"}`, at most 4 KiB): the PC wrote the file,
 *   read it back from its disk and hashed it. `200 {"ok":true}` when size and whole hash
 *   (`listHash`) match what was sent, compared in constant time; `409 conflict` otherwise (the PC
 *   deletes it and pulls again, [MAX_TRIES] times at most) or while not all of it has gone yet.
 *   `{"error":"pc_full"}` instead of a hash: `204`, and the file fails with `pc_full`.
 * - `POST /v1/verify/{reqId}` (`{"sha256","ranges":[…]}`, at most 4 KiB): the PC's answer to a
 *   [challenge]. `204` when its whole hash and every range's hash are right; `409 conflict`
 *   otherwise. The `reqId` is checked before the body is read: unknown, used, run out or another
 *   device's is `404`, closed. It lives [verifyMs] (60 s plus the file read at 50 MB/s), as the
 *   PC reads the whole file again first.
 *
 * A file counts as stored and checked only when [State.stored] and [State.verified] both hold
 * and [State.failure] isn't `changed` (a segment the PC kept from an earlier night needs only
 * [State.verified]). Every event about
 * sealed data is a sealed event. Nothing is logged.
 */
class DeskSealed(
    private val events: DeskEvents,
    /** A clock that never jumps. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val random: SecureRandom = SecureRandom(),
) {
    /**
     * A file this device may pull and must then prove it holds: [id] (32 hex: a `segId`, or a
     * `fileId`) in its [store] folder, [size] bytes. With a [source] it is served at `/sealed`;
     * without one it is pulled from another route (`/media`, `/backup/records`) and [sha256] is
     * its whole hash, known before the plan. [check] answers challenges (by default: the source
     * made again). [kind] is the class of its `verify` event. [onChange] hears every change of its
     * [State] (on a server or task thread).
     */
    class Offer(
        val id: String,
        val store: String,
        val size: Long,
        val source: SealedSource? = null,
        val sha256: String? = null,
        val check: Verifier.Source? = source?.let { Verifier.sealed(it) },
        val kind: DeskEvents.Kind = if (source != null) DeskEvents.Kind.SEALED else DeskEvents.Kind.PUBLIC,
        val onChange: ((State) -> Unit)? = null,
    ) {
        init {
            require(TransferMath.validId(id) && store in STORES && size >= 0)
            require(source == null || (TransferMath.hex(source.id) == id && source.size == size)) { "the source is this file" }
            require(source != null || sha256 != null) { "a whole hash, or a source that records it" }
            require(kind != DeskEvents.Kind.PRIVATE) { "files are sent sealed or public" }
        }
        /** What it must hash to as a whole: given, or recorded as it went. */
        fun whole(): String? = sha256 ?: source?.sentSha()
    }

    /** Where a file is: [stored] (the PC's read-back matched), [verified] (a challenge passed), or why it failed. */
    data class State(
        val stored: Boolean = false,
        val verified: Boolean = false,
        /**
         * `pc_full`, `failed` (too many bad `stored`), `challenge` (a wrong answer), `changed`
         * (changed in place on the phone), `unsent`, `unreadable`, `unreachable` (an offloaded
         * file's slice didn't come from the PC: ask again later), `mismatch` (it came, and isn't
         * what was sent), `gone` (the PC lost one that was only named, not served). `changed` stays, with [changed], whatever comes after (a matching
         * `stored`, a passed challenge, another failure) until the offer is replaced.
         */
        val failure: String? = null,
        /** How many `stored` didn't match. */
        val tries: Int = 0,
        /**
         * With [failure] `changed`: the `fileId` (hex) of the file that changed in place (one of
         * the segment's files, or the file itself), which gets a new `fileId` (§1.5.1).
         */
        val changed: String? = null,
    )

    private class Entry(val deviceId: String, val offer: Offer) {
        @Volatile var state = State()
    }

    private class Pending(val reqId: String, val deviceId: String, val fp: String, val key: String, val challenge: Verifier.Challenge, val expires: Long)

    private val offers = HashMap<String, Entry>()
    private val challenges = HashMap<String, Pending>()

    private fun key(deviceId: String, store: String, id: String) = "$deviceId|$store|$id"

    /** Hands [offer] to [device] (in a plan the phone made). One of the same store and id is replaced, with a fresh state. */
    fun offer(device: DeskPairing.Device, offer: Offer) {
        synchronized(this) { offers[key(device.id, offer.store, offer.id)] = Entry(device.id, offer) }
    }

    /** Takes an offer back: `/sealed`, `/stored` and challenges answer 404 for it from now on. */
    fun withdraw(deviceId: String, store: String, id: String) = synchronized(this) {
        val k = key(deviceId, store, id)
        offers.remove(k)
        challenges.values.removeAll { it.key == k }
        Unit
    }

    /** Takes back every offer of [deviceId] (its plan ended, or it was forgotten). */
    fun withdrawAll(deviceId: String) = synchronized(this) {
        offers.keys.removeAll { it.startsWith("$deviceId|") }
        challenges.values.removeAll { it.deviceId == deviceId }
        Unit
    }

    /** Every device with an offer or an open challenge now. */
    fun deviceIds(): Set<String> = synchronized(this) { offers.values.mapTo(HashSet()) { it.deviceId } + challenges.values.map { it.deviceId } }

    /** What the server asks each of the three routes ([DeskPerDevice]): all of them are this one's. */
    private val perDevice = object : DeskPerDevice {
        override fun deviceIds(): Set<String> = this@DeskSealed.deviceIds()
        override fun forgotten(deviceId: String) = withdrawAll(deviceId)
    }

    /** Where [id] stands for [deviceId], or null when it isn't offered. */
    fun state(deviceId: String, store: String, id: String): State? = synchronized(this) { offers[key(deviceId, store, id)]?.state }

    private fun entry(deviceId: String, store: String, id: String): Entry? = synchronized(this) { offers[key(deviceId, store, id)] }

    private fun update(e: Entry, f: (State) -> State) {
        val s = synchronized(e) {
            val old = e.state
            var new = f(old)
            // A file changed in place needs a new id (§1.5.1): nothing that comes later may hide which.
            if (old.failure == "changed" && new.failure != "changed") new = new.copy(failure = "changed", changed = old.changed)
            new.also { e.state = it }
        }
        e.offer.onChange?.let { l -> runCatching { l(s) } }
    }

    /**
     * Asks [device] to prove it holds [id]: works out [count] ranges and their answers from the
     * phone's own source (it may read and seal up to [count] MiB, so not on the main thread), then
     * queues the `verify` event. False when it couldn't be asked (the [State] says why).
     */
    fun challenge(device: DeskPairing.Device, store: String, id: String, count: Int = TransferMath.CHALLENGES): Boolean {
        val e = entry(device.id, store, id) ?: return false
        val o = e.offer
        val whole = o.whole() ?: run { update(e) { it.copy(failure = "unsent") }; return false }
        val src = o.check ?: run { update(e) { it.copy(failure = "unreadable") }; return false }
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        val c = when (val p = Verifier.prepare(src, whole, nonce, random, count)) {
            is Verifier.Prepared.Failed -> { update(e) { it.copy(verified = false, failure = p.why, changed = p.changed) }; return false }
            is Verifier.Prepared.Ready -> p.challenge
        }
        val reqId = DeskMath.b64u(ByteArray(16).also { random.nextBytes(it) })
        val valid = verifyMs(o.size)
        synchronized(this) {
            if (offers[key(device.id, store, id)] !== e) return false
            sweep()
            challenges[reqId] = Pending(reqId, device.id, device.fp, key(device.id, store, id), c, clock() + valid)
        }
        val ranges = JSONArray()
        c.ranges.forEach { ranges.put(JSONArray().put(it.first).put(it.last)) }
        val body = JSONObject().put("reqId", reqId).put("fileId", id).put("store", store)
            .put("nonce", DeskMath.b64u(nonce)).put("ranges", ranges)
        if (events.post(device, "verify", body, o.kind, valid, key = "verify:$reqId") < 0) {
            synchronized(this) { challenges.remove(reqId) }
            return false
        }
        return true
    }

    private fun sweep() {
        val now = clock()
        challenges.values.removeAll { now >= it.expires }
    }

    /* ---------- the routes ---------- */

    /** `GET /v1/sealed/{id}?store=…`. */
    val sealed: DeskRoute = object : DeskRoute, DeskPerDevice by perDevice {
        override val feature = FEATURE
        override val bodyCap = 0L
        override val storeOnly = true
        override fun matches(method: String, path: String) = (method == "GET" || method == "HEAD") && path.startsWith(SEALED)

        override fun handle(call: DeskCall): Boolean {
            events.attach(call.scopes)
            val id = call.path.removePrefix(SEALED)
            val q = call.query ?: return call.error(400, "bad_request")
            val store = q["store"]
            if (store !in STORES) return call.error(400, "bad_request")
            if (!TransferMath.validId(id)) return call.notFound()
            val e = entry(call.device.id, store!!, id)
            // Only named in the plan, as the phone can't make it now: the PC asks because it lost it.
            if (e != null && e.offer.source == null && e.offer.kind == DeskEvents.Kind.SEALED) update(e) { it.copy(failure = "gone") }
            val src = e?.offer?.source ?: return call.notFound()
            if (src.damaged) {
                // Its slices can't be recorded or checked: never served under this id again.
                update(e) { it.copy(stored = false, verified = false, failure = "changed", changed = src.idHex) }
                return call.notFound()
            }
            return call.serveComputed(object : DeskCall.Computed {
                override val size = src.size
                override fun accepts(from: Long) = src.resumable(from)
                override fun open(from: Long): InputStream = Watched(src.open(from), e)
            }, "application/octet-stream", keepGoing = { entry(call.device.id, store, id) === e })
        }
    }

    /**
     * A sealed stream that ends early, and tells its file's state, when a plaintext changed in
     * place under it: what was made before the changed chunk goes, the answer comes up short, and
     * the connection closes.
     */
    private inner class Watched(private val inner: InputStream, private val e: Entry) : InputStream() {
        @Volatile private var stopped = false
        override fun read(): Int = guard { inner.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = guard { inner.read(b, off, len) }
        override fun close() = inner.close()
        private inline fun guard(f: () -> Int): Int {
            if (stopped) return -1
            return try { f() } catch (x: ChunkHashes.Changed) {
                stopped = true
                update(e) { it.copy(stored = false, verified = false, failure = "changed", changed = TransferMath.hex(x.id)) }
                -1
            }
        }
    }

    /** `POST /v1/stored`. */
    val stored: DeskRoute = object : DeskRoute, DeskPerDevice by perDevice {
        override val feature = FEATURE
        override val bodyCap = DeskCall.SMALL_BODY
        override val storeOnly = true
        override fun matches(method: String, path: String) = method == "POST" && path == STORED

        override fun handle(call: DeskCall): Boolean {
            events.attach(call.scopes)
            val body = call.readBody() ?: return false
            val o = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return call.error(400, "bad_request")
            val store = o.opt("store") as? String
            val id = o.opt("fileId") as? String
            if (store !in STORES || !TransferMath.validId(id)) return call.error(400, "bad_request")
            val e = entry(call.device.id, store!!, id!!) ?: return call.notFound()
            (o.opt("error") as? String)?.let { why ->
                update(e) { it.copy(stored = false, failure = if (why == "pc_full") "pc_full" else "failed") }
                return call.send(204)
            }
            val size = (o.opt("size") as? Number)?.toLong()
            val sha = o.opt("sha256") as? String
            if (size == null || sha == null || sha.length != 64) return call.error(400, "bad_request")
            val whole = e.offer.whole() ?: return call.error(409, "conflict")
            // Both compared, whatever the first gives.
            val ok = TransferMath.sameHex(sha, whole) and (size == e.offer.size)
            if (ok) {
                update(e) { it.copy(stored = true, failure = null, changed = null) }
                return call.json(200, JSONObject().put("ok", true))
            }
            update(e) { val t = it.tries + 1; it.copy(stored = false, verified = false, tries = t, failure = if (t >= MAX_TRIES) "failed" else it.failure) }
            return call.error(409, "conflict")
        }
    }

    /** `POST /v1/verify/{reqId}`. */
    val verify: DeskRoute = object : DeskRoute, DeskPerDevice by perDevice {
        override val feature = FEATURE
        override val bodyCap = DeskCall.SMALL_BODY
        override val storeOnly = true
        override fun matches(method: String, path: String) = method == "POST" && path.startsWith(VERIFY)

        /** The challenge [call] answers, taken (once) if it's this device's and still good. */
        private fun take(call: DeskCall): Pending? = synchronized(this@DeskSealed) {
            sweep()
            val p = challenges[call.path.removePrefix(VERIFY)] ?: return null
            if (p.deviceId != call.device.id || p.fp != call.device.fp) return null
            challenges.remove(p.reqId)
            p
        }

        private fun failed(p: Pending) {
            val e = synchronized(this@DeskSealed) { offers[p.key] } ?: return
            update(e) { it.copy(verified = false, failure = "challenge") }
        }

        override fun tooLarge(call: DeskCall): Boolean {
            events.attach(call.scopes)
            val p = take(call)
            call.closeAfter()
            if (p == null) { call.notFound(); return false }
            failed(p)
            call.error(413, "too_large")
            return false
        }

        override fun handle(call: DeskCall): Boolean {
            events.attach(call.scopes)
            // Checked from the headers alone: nothing of the body is read for an id that isn't good.
            val p = take(call) ?: run { call.closeAfter(); call.notFound(); return false }
            val body = call.readBody() ?: return false
            val o = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            val arr = o?.opt("ranges") as? JSONArray
            val answers = arr?.let { a -> List(a.length()) { a.opt(it) as? String ?: "" } }
            if (o == null || answers == null || o.opt("sha256") !is String) { failed(p); return call.error(400, "bad_request") }
            val ok = Verifier.check(p.challenge, o.optString("sha256"), answers)
            val e = synchronized(this@DeskSealed) { offers[p.key] }
            if (e == null) return call.notFound()
            if (!ok) { failed(p); return call.error(409, "conflict") }
            update(e) { it.copy(verified = true, failure = null, changed = null) }
            return call.send(204)
        }
    }

    /** The three routes, in the order they go in the registry. */
    val routes: List<DeskRoute> get() = listOf(sealed, stored, verify)

    companion object {
        const val FEATURE = "sealed"
        const val SEALED = "/v1/sealed/"
        const val STORED = "/v1/stored"
        const val VERIFY = "/v1/verify/"
        /** The PC's folders a file sent this way is kept in. */
        val STORES = setOf("backup", "offload")
        /** How many `stored` may fail before the file fails for the night. */
        const val MAX_TRIES = 3
        /** The slowest disk read a challenge allows for (50 MB/s), in bytes per millisecond. */
        const val READ_BYTES_PER_MS = 50_000L

        /**
         * How long a `verify` event and its `reqId` live for a file of [size] bytes: the PC must
         * read the whole file again from its disk for its `sha256` before it answers, so 60 s
         * ([DeskUpload.VALID_MS]) plus that read at 50 MB/s. A 256 MiB segment gets about 65 s;
         * a 10 GB public offload about 4 minutes 20 s.
         */
        fun verifyMs(size: Long): Long = DeskUpload.VALID_MS + maxOf(0L, size) / READ_BYTES_PER_MS

        /** The phone's one, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskSealed by lazy { DeskSealed(DeskEvents.shared) }
    }
}
