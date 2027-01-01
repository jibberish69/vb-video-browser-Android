package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import java.security.MessageDigest

/**
 * 🖥 A PC as the transfer tests need it, over a [DeskRig]: it reads its mailbox, posts bytes to
 * `/v1/put`, reports `/v1/stored` and answers `/v1/verify` from the bytes it holds.
 */
class TransferPc(val rig: DeskRig, val id: DeskIdentity = rig.desktop) {
    private val poll = rig.conn(id)
    private var run: String? = null
    private var after = 0L

    /** One `/v1/events` answer: the events after the last handled. */
    fun events(): List<JSONObject> {
        val q = run?.let { "?run=$it&after=$after" } ?: ""
        val r = poll.request("GET", "/v1/events$q")
        check(r.code == 200) { "events: ${r.code}" }
        val o = r.json
        run = o.getString("run")
        after = o.getLong("next")
        val a = o.getJSONArray("events")
        return List(a.length()) { a.getJSONObject(it) }
    }

    /** Waits for an event of [type] (polling), up to [ms]. */
    fun next(type: String, ms: Long = 10_000): JSONObject {
        val until = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < until) events().firstOrNull { it.getString("type") == type }?.let { return it.getJSONObject("body") }
        throw AssertionError("no $type event")
    }

    fun put(reqId: String, body: ByteArray, total: Long, extra: Map<String, String> = emptyMap()): DeskRig.Response =
        rig.conn(id).request("POST", "/v1/put/$reqId", mapOf("X-VB-Total" to "$total") + extra, body)

    fun stored(store: String, fileId: String, size: Long, sha: String): DeskRig.Response =
        rig.conn(id).request("POST", "/v1/stored", mapOf("Content-Type" to "application/json"),
            JSONObject().put("store", store).put("fileId", fileId).put("size", size).put("sha256", sha).toString().toByteArray())

    /** What an honest PC answers a `verify` event with, from the bytes [held] on its disk. */
    fun answer(body: JSONObject, held: ByteArray, nonceOverride: ByteArray? = null): JSONObject {
        val nonce = nonceOverride ?: java.util.Base64.getUrlDecoder().decode(body.getString("nonce"))
        val ranges = body.getJSONArray("ranges")
        val hashes = JSONArray()
        for (i in 0 until ranges.length()) {
            val r = ranges.getJSONArray(i)
            val a = r.getLong(0).toInt(); val b = r.getLong(1).toInt()
            hashes.put(if (b < held.size) TransferMath.challengeHash(nonce, held, a, b - a + 1) else "00")
        }
        return JSONObject().put("sha256", listHash(held)).put("ranges", hashes)
    }

    fun verify(reqId: String, answer: JSONObject): DeskRig.Response =
        rig.conn(id).request("POST", "/v1/verify/$reqId", mapOf("Content-Type" to "application/json"), answer.toString().toByteArray())

    companion object {
        /** The whole-file hash a PC computes from its disk. */
        fun listHash(b: ByteArray): String {
            val n = TransferMath.slices(b.size.toLong())
            return TransferMath.listHashHex((0 until n).map { i ->
                val r = TransferMath.slice(i, b.size.toLong())
                MessageDigest.getInstance("SHA-256").apply { update(b, r.first.toInt(), (r.last - r.first + 1).toInt()) }.digest()
            })
        }

        /** Opens [kind] (REAL or DECOY) for [who] on [rig], as a right PIN and the owner's Allow would. */
        fun openScope(rig: DeskRig, kind: PinKind, who: DeskIdentity = rig.desktop) {
            val d = rig.device(who)
            val p = rig.scopes.begin(d.fp, d.id, kind)!!
            assertTrue(rig.scopes.confirm(p.token))
        }
    }
}
