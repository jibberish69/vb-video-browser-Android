package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.str
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList

/** 🙋 The phone's side of `/v1/ask` (docs/DESK.md §8.24) for [StubPhone], over [model]'s videos. */
class StubAsks(private val phone: StubPhone, private val model: StubOps) {
    class Ask(val id: String, val private: Boolean, val kind: String, val items: List<JsonObject>) {
        @Volatile var state = "waiting"
        @Volatile var done = 0
        @Volatile var failed = 0
    }

    val asks = LinkedHashMap<String, Ask>()
    /** Every body sent to `POST /v1/ask`. */
    val bodies = CopyOnWriteArrayList<String>()
    @Volatile var canAsk = true
    /** A rename is made at once, as where Android allows it. */
    @Volatile var renamesAtOnce = true
    /** Answers `POST /v1/ask` this many times with 503 first. */
    @Volatile var busy = 0
    /** Shuts the connection this many times instead of answering. */
    @Volatile var silent = 0
    /** Says this instead ("not_found", "invalid") about the first video. */
    @Volatile var refuse = ""
    val waiting: Ask? get() = synchronized(asks) { asks.values.lastOrNull { it.state == "waiting" } }

    init {
        phone.features = phone.features + "ask"
        phone.extra += { c -> if (c.path.startsWith("/v1/ask")) serve(c) else null }
    }

    private fun serve(c: StubPhone.Call): StubPhone.Reply = synchronized(asks) {
        if (silent > 0) { silent--; throw java.io.IOException("gone quiet") }
        val rest = c.path.removePrefix("/v1/ask").trim('/').split('/')
        if (rest[0].isEmpty()) {
            bodies += c.text
            if (busy > 0) { busy--; return StubPhone.Reply.error(503, "busy") }
            val o = J.parse(c.text)!!
            val private = o.str("area") == "private"
            if (private && phone.scopeOf(c.clientHex) != StubPhone.Scope.REAL) return StubPhone.Reply.error(404, "not_found")
            asks[o.str("id")]?.let { return answer(it) }
            val items = o.arr("items").map { it as JsonObject }
            val why = refuse.ifEmpty { if (items.any { it.str("mid") !in area(private).videos }) "not_found" else "" }
            if (why.isNotEmpty()) return StubPhone.Reply.json(422, """{"error":{"code":"op_failed","message":"Not applied"},"failed":0,"opCode":"$why"}""")
            val a = Ask(o.str("id"), private, o.str("kind"), items)
            asks[a.id] = a
            if (a.kind == "rename" && renamesAtOnce) make(a)
            return answer(a)
        }
        val a = asks[rest[0]]?.takeIf { !it.private || phone.scopeOf(c.clientHex) == StubPhone.Scope.REAL } ?: return StubPhone.Reply.error(404, "not_found")
        if (rest.getOrNull(1) == "cancel" && a.state == "waiting") a.state = "ended"
        return answer(a)
    }

    private fun answer(a: Ask) = StubPhone.Reply.json(200, """{"id":"${a.id}","kind":"${a.kind}","state":"${a.state}","total":${a.items.size},"done":${a.done},"failed":${a.failed}""" + (if (a.state == "waiting") ""","canAsk":$canAsk}""" else "}"))

    private fun area(private: Boolean) = if (private) model.priv else model.pub

    /** The owner taps yes ([fail] of the videos can't be done), and the phone does it. */
    fun yes(fail: Int = 0) = synchronized(asks) { make(waiting!!, fail) }
    fun no() = synchronized(asks) { waiting!!.state = "denied" }

    private fun make(a: Ask, fail: Int = 0) {
        val here = area(a.private)
        model.phoneEdit(here) {
            for (i in a.items.drop(fail)) {
                val v = here.videos.remove(i.str("mid"))!!
                fun copy(mid: String, name: String) = StubOps.Video(mid, name, v.durationMs).also { n -> n.size = v.size; n.fav = v.fav; n.tags = v.tags; n.modified = v.modified; n.clips += v.clips }
                when (a.kind) {
                    // The phone knows a file by its name and size: it goes by another id now.
                    "rename" -> copy(("N" + v.mid).take(22), i.str("name") + "." + v.name.substringAfterLast('.')).let { here.videos[it.mid] = it }
                    "hide", "unhide" -> { val to = area(!a.private); to.videos[v.mid] = copy(v.mid, v.name); to.rev++ }
                }
                val files = if (a.private) phone.privateFiles else phone.files
                files.remove(v.mid)?.let { b -> when (a.kind) { "rename" -> files[("N" + v.mid).take(22)] = b; "hide" -> phone.privateFiles[v.mid] = b; "unhide" -> phone.files[v.mid] = b } }
            }
        }
        a.done = a.items.size - fail; a.failed = fail; a.state = "done"
        model.publish(phone)
    }
}
