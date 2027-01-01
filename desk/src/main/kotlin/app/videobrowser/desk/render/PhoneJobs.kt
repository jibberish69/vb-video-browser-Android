package app.videobrowser.desk.render

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.PrivateClient
import app.videobrowser.player.player.JobOptions
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/**
 * 📱 Saves made on the phone for VB Desk (`/v1/jobs`, ROADMAP-5 §9.2): asked for, listed and
 * cancelled here. Everything is a request to the phone; nothing is kept. Private jobs go through
 * the private area's own client and only ever to its screen.
 */
class PhoneJobs(private val client: () -> PhoneClient?) {
    /** A job as the phone lists it; [progress] 0 to 100, or -1 when it isn't known. */
    data class Job(val id: String, val name: String, val state: String, val progress: Int) {
        val over: Boolean get() = state in setOf("done", "failed", "cancelled")
        /** What the screen says about it. */
        val said: String get() = when (state) {
            "waiting" -> "Waiting"
            "needs_phone" -> "Open VB Player on the phone to start"
            "running" -> if (progress >= 0) "Saving on the phone, $progress%" else "Saving on the phone"
            "paused" -> "Paused on the phone"
            "done" -> "Saved on the phone"
            "cancelled" -> "Cancelled"
            else -> "Didn't work"
        }
    }

    /** What to save. */
    sealed class What {
        class OfEdit(val id: String) : What()
        class OfClip(val mid: String, val clipId: String) : What()
        class OfGrid(val mids: List<String>, val sound: Int) : What()
    }

    private fun call(pc: PrivateClient?, method: String, path: String, body: ByteArray? = null): PhoneClient.Answer =
        if (pc != null) pc.call(method, path, body, background = method == "GET", goneOn404 = false)
        else (client() ?: throw IOException("No phone")).call(method, path, body, background = method == "GET")

    /** Asks the phone to save [what]; null when it took it, or what to tell the owner. [pc]: a private save. */
    fun start(what: What, o: JobOptions, pc: PrivateClient? = null): String? {
        val target = when (what) {
            is What.OfEdit -> arrayOf("kind" to "edit", "editId" to what.id)
            is What.OfClip -> arrayOf("kind" to "clip", "mid" to what.mid, "clipId" to what.clipId)
            is What.OfGrid -> arrayOf("kind" to "grid", "mids" to what.mids, "sound" to what.sound)
        }
        val body = J.obj("v" to 1, "area" to if (pc != null) "private" else "public", *target,
            "options" to J.obj("size" to o.size, "quality" to o.qualityWord, "gif" to o.gif))
        val a = try { call(pc, "POST", "/v1/jobs", body.toString().toByteArray()) } catch (e: PrivateClient.Locked) { throw e } catch (e: IOException) { return "The phone didn't answer" }
        return when (a.status) {
            200, 201 -> null
            404 -> "The phone doesn't have it any more"
            409 -> "The phone is already saving it another way, or as it was before. Try again when that's done."
            429, 503 -> "The phone is busy. Try again in a moment."
            else -> "The phone couldn't start it"
        }
    }

    /** The jobs this PC started there, of one area only. */
    fun list(pc: PrivateClient? = null): List<Job> {
        val a = call(pc, "GET", "/v1/jobs")
        if (a.status != 200) return emptyList()
        val area = if (pc != null) "private" else "public"
        return J.parse(a.text)?.arr("jobs").orEmpty().mapNotNull { it as? JsonObject }.filter { it.str("area") == area && ID.matches(it.str("jobId")) }.map {
            Job(it.str("jobId"), it.str("name"), it.str("state"), it.int("progress", -1).coerceIn(-1, 100))
        }
    }

    fun cancel(id: String, pc: PrivateClient? = null) { if (ID.matches(id)) call(pc, "POST", "/v1/jobs/$id/cancel", ByteArray(0)) }

    private companion object { val ID = Regex("^[A-Za-z0-9_-]{1,64}$") }
}
