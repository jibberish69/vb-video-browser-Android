package app.videobrowser.player.backup

import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskRoute
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * 💾 The store PC's routes for the backups (docs/ROADMAP-5.md §3.3), feature `backup`:
 *
 * - `GET /v1/backup/plan?setId=…`: the plan the phone made ([BackupPlan]); 404 for any other id.
 * - `GET /v1/backup/records?setId=…`: that plan's public records, JSON, `Range` at any offset.
 * - `POST /v1/backup/commit` (at most 4 KiB): the PC has checked in every file of a part. `200`
 *   when the phone agrees, `409 conflict` while something isn't verified yet.
 * - `POST /v1/backup/inventory`: which backups the PC keeps. `204`. Its cap is 64 KiB, over the
 *   usual 4 KiB, as it lists up to 30 sets; it is read as a stream and no further than that.
 *
 * Only the store PC gets them: another paired device is told `409 not_store`. No scope is needed
 * or looked at: what goes is public records and sealed bytes, the same under any PIN state.
 */
class BackupRoutes(private val hub: BackupHub) {
    private abstract inner class Route(val method: String, val path: String, override val bodyCap: Long) : DeskRoute {
        override val feature = FEATURE
        override val storeOnly = true
        override fun matches(method: String, path: String) = method == this.method && path == this.path
        final override fun handle(call: DeskCall): Boolean {
            hub.events.attach(call.scopes)
            if (call.device.id != hub.storePcId()) { if (call.contentLength > 0) call.closeAfter(); return call.error(409, "not_store") }
            return answer(call)
        }
        abstract fun answer(call: DeskCall): Boolean

        /** The plan the query names, when it's the one made for this device now. */
        protected fun planOf(call: DeskCall): BackupPlan? = call.query?.get("setId")?.let { hub.planFor(call.device.id, it) }
    }

    val plan: DeskRoute = object : Route("GET", PLAN, 0) {
        override fun answer(call: DeskCall): Boolean {
            val p = planOf(call) ?: return call.notFound()
            return call.json(200, p.json())
        }
    }

    val records: DeskRoute = object : Route("GET", RECORDS, 0) {
        override fun answer(call: DeskCall): Boolean {
            val b = planOf(call)?.public?.records ?: return call.notFound()
            return call.serveComputed(object : DeskCall.Computed {
                override val size = b.size.toLong()
                override fun accepts(from: Long) = true
                override fun open(from: Long) = ByteArrayInputStream(b, from.toInt(), b.size - from.toInt())
            }, "application/json; charset=utf-8")
        }
    }

    val commit: DeskRoute = object : Route("POST", COMMIT, DeskCall.SMALL_BODY) {
        override fun answer(call: DeskCall): Boolean {
            val o = body(call, bodyCap) ?: return call.error(400, "bad_request")
            val setId = o.opt("setId") as? String ?: return call.error(400, "bad_request")
            val answer = when (o.opt("part")) {
                "public" -> hub.commitPublic(call.device, setId)
                "private" -> hub.commitChain(call.device, o.opt("chainId") as? String ?: return call.error(400, "bad_request"))
                else -> return call.error(400, "bad_request")
            }
            return when (answer) {
                true -> call.json(200, JSONObject().put("ok", true).put("keep", hub.keep()))
                false -> call.error(409, "conflict")
                null -> call.notFound()
            }
        }
    }

    val inventory: DeskRoute = object : Route("POST", INVENTORY, INVENTORY_CAP) {
        override fun answer(call: DeskCall): Boolean {
            val list = body(call, bodyCap)?.let { runCatching { BackupHub.Inventory.parse(it) }.getOrNull() } ?: return call.error(400, "bad_request")
            hub.inventory(call.device, list)
            return call.send(204)
        }
    }

    /** The four routes, in the order they go in the registry. */
    val all: List<DeskRoute> get() = listOf(plan, records, commit, inventory)

    /** The JSON body, read as a stream and never past [cap]. */
    private fun body(call: DeskCall, cap: Long): JSONObject? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        while (out.size() < call.contentLength) {
            val n = call.body.read(buf); if (n < 0) return null
            out.write(buf, 0, n)
            if (out.size() > cap) return null
        }
        return runCatching { JSONObject(out.toString("UTF-8")) }.getOrNull()
    }

    companion object {
        const val FEATURE = "backup"
        const val PLAN = "/v1/backup/plan"
        const val RECORDS = "/v1/backup/records"
        const val COMMIT = "/v1/backup/commit"
        const val INVENTORY = "/v1/backup/inventory"
        const val INVENTORY_CAP = 64L * 1024
    }
}
