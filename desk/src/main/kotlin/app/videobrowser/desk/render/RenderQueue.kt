package app.videobrowser.desk.render

import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.J
import app.videobrowser.desk.J.str
import app.videobrowser.desk.LoopbackProxy
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.PrivateArea
import app.videobrowser.desk.PrivateClient
import app.videobrowser.desk.PrivateMirror
import app.videobrowser.desk.media.Ffmpeg
import app.videobrowser.desk.media.FfmpegTools
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 🎬 Edits, clips and grids saved as videos on this PC (ROADMAP-5 §9.3), one at a time, off the
 * window's thread.
 *
 * - **Public:** an MP4 in the folder the owner picked, written down in [log]; it can also go to
 *   the phone's gallery ([toPhone]). When a video in it becomes private, all of it here goes from
 *   the public side ([nowPrivate]).
 * - **Private:** only inside the private area. Its rows live in the area's own memory
 *   ([PrivateRenders], a slot of the mirror); the video is sealed as it is made
 *   ([PrivateSealWriter]) with a key the phone gives for that one file, and waits in the store
 *   folder's `render\` for the phone's private area. The moment the area locks, the work is
 *   killed, the key zeroed, the rows gone, and the sealed file deleted unless the owner chose to
 *   keep it ([PrivateRenders.kept]).
 *
 * Its requests while it works are background ones: a render never keeps the private area open.
 * Nothing here is logged. ffmpeg is told no name, cut or caption ([FfmpegPlan]).
 */
class RenderQueue(
    private val tools: FfmpegTools,
    private val log: RenderLog,
    private val client: () -> PhoneClient?,
    /** The private area, for private renders. */
    private val area: () -> PrivateArea?,
    /** What the phone's hello says it serves. */
    private val features: () -> List<String>,
    /** The store folder (`BlobStore.root`), or null when it can't be used now (none, or in a cloud folder). */
    private val store: () -> Path?,
    /** A public video's file on this PC, when that is where it is kept (ROADMAP-5 §13); null: read it from the phone. */
    private val local: (DeskVideo) -> Path? = { null },
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
) : AutoCloseable {
    enum class State { WAITING, WORKING, DONE, SENDING, SENT, FAILED }

    /** A render as the screen shows it; [progress] 0 to 100. [hdr]: it stopped to ask about an HDR source. */
    data class Row(
        val id: Long, val name: String, val state: State = State.WAITING, val progress: Int = 0,
        val message: String = "", val hdr: Boolean = false, val file: Path? = null, val kept: Boolean = false,
    )

    /** What to save, and how. */
    class Ask(
        val name: String,
        internal val edit: Edit?,
        internal val grid: List<EditPart>,
        internal val sound: Int,
        internal val videos: List<DeskVideo>,
        val options: JobOptions,
        /** H.265 instead of H.264: smaller, but not every player opens it. */
        val hevc: Boolean = false,
        /** Keep where it was filmed in the file (public only; ROADMAP-5 §6.7). */
        val keepLocation: Boolean = false,
        /** Private: also keep the sealed copy on this PC once the phone has it. */
        val keepSealed: Boolean = false,
        /** Make it even from HDR videos, whose colours come out flat (§15). */
        val evenHdr: Boolean = false,
    ) {
        fun withHdr() = Ask(name, edit, grid, sound, videos, options, hevc, keepLocation, keepSealed, evenHdr = true)

        companion object {
            fun edit(e: DeskEdit, o: JobOptions, hevc: Boolean = false, keepLocation: Boolean = false, keepSealed: Boolean = false) =
                Ask(e.name.ifBlank { "Edit" }, e.edit, emptyList(), 0, e.videos, o, hevc, keepLocation, keepSealed)

            fun clip(v: DeskVideo, c: Clip, o: JobOptions, hevc: Boolean = false, keepLocation: Boolean = false, keepSealed: Boolean = false): Ask {
                val name = c.name.ifBlank { v.ref.name.substringBeforeLast('.') }
                return Ask(name, Edit(c.id, name, listOf(EditPart(v.ref, c.start, c.end, zoom = c.zoom))), emptyList(), 0, listOf(v), o, hevc, keepLocation, keepSealed)
            }

            /** [videos] side by side, each from its place in [startsMs], at most [lengthMs] long. */
            fun grid(name: String, videos: List<DeskVideo>, startsMs: List<Long>, lengthMs: Long, sound: Int, o: JobOptions, keepSealed: Boolean = false) =
                Ask(name, null, videos.mapIndexed { i, v -> EditPart(v.ref, startsMs[i], startsMs[i] + lengthMs) }, sound, videos, o, keepSealed = keepSealed)
        }
    }

    /** Why a render ended without a video; the text is shown as it is and names nothing. */
    private class Stop(message: String, val hdr: Boolean = false) : Exception(message)

    /** One render under way: everything [stop] has to end. */
    private inner class Job(val id: Long, val ask: Ask, val pc: PrivateClient?, val phone: String, val rows: MutableStateFlow<List<Row>>) {
        @Volatile var stopped = false
        @Volatile var lost = false
        @Volatile var run: Ffmpeg.Run? = null
        @Volatile var writer: PrivateSealWriter? = null
        @Volatile var totalUs = 0L
        /** The sealed file (hex id) or public file this job left behind. */
        @Volatile var made: String? = null
        /** The phone said it couldn't take the finished video in: trying again sends it, and makes nothing new. */
        @Volatile var refused = false

        val mids: List<String> get() = ask.videos.map { it.mid }

        fun show(f: (Row) -> Row) = rows.update { l -> l.map { if (it.id == id) f(it) else it } }

        /** Ends it now, wherever it is. Any thread; quick. */
        fun stop() {
            stopped = true
            run?.kill()
            writer?.close()
        }

        fun check() { if (stopped) throw Stop(CANCELLED); if (lost) throw Stop(LOST) }
    }

    /** 🔒 The private renders of the private area open now, in its own memory. */
    class PrivateRenders internal constructor(private val queue: RenderQueue) : PrivateMirror.Wipeable {
        internal val flow = MutableStateFlow<List<Row>>(emptyList())
        val rows: StateFlow<List<Row>> = flow
        internal val keptFlow = MutableStateFlow<List<Kept>>(emptyList())
        /** The sealed copies the owner chose to keep on this PC, earlier ones too ([readKept]). */
        val kept: StateFlow<List<Kept>> = keptFlow
        internal val jobs = ArrayList<Any>()
        override fun wipe() = queue.wiped(this)
    }

    /** A sealed copy kept on this PC. Its name is sealed inside it: only its size and date can be shown. */
    data class Kept(val id: String, val size: Long, val at: Long, val file: Path)

    private val flow = MutableStateFlow<List<Row>>(emptyList())
    /** The public renders since VB Desk started, newest first. */
    val rows: StateFlow<List<Row>> = flow

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-render").apply { isDaemon = true } }
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-render-tick").apply { isDaemon = true } }
    /** Asks the phone about what it is fetching, and sends again: never behind a render. */
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-render-send").apply { isDaemon = true } }
    private val public = ConcurrentHashMap<Long, Job>()
    @Volatile private var now: Job? = null
    private val ids = java.util.concurrent.atomic.AtomicLong()
    /** The files the phone may fetch from `render\`, by id: this run's only. */
    private val offered = ConcurrentHashMap<String, Offer>()
    private class Offer(val rel: String, val file: Path, val keep: Boolean, val job: Job) {
        /** The phone was (or may have been) told of it: it is never offered under another id, so the phone can't get it twice. */
        @Volatile var told = false
        /** When the phone last asked for a part of it, or was told of it. */
        @Volatile var heard = 0L
    }

    init {
        ticker.scheduleWithFixedDelay({
            val j = now ?: return@scheduleWithFixedDelay
            val r = j.run ?: return@scheduleWithFixedDelay
            if (j.totalUs > 0) (r.progressUs * 100 / j.totalUs).toInt().coerceIn(0, 99).let { p -> j.show { if (it.state == State.WORKING && it.progress != p) it.copy(progress = p) else it } }
        }, 500, 500, TimeUnit.MILLISECONDS)
        ticker.scheduleWithFixedDelay({ runCatching { sender.execute { runCatching { askPhone() } } } }, ASK_MS, ASK_MS, TimeUnit.MILLISECONDS)
        worker.execute { runCatching { log.tidy() } }
    }

    /**
     * The store folder of a phone can be used now (called whenever that changes): what an earlier
     * run left there half done or waiting goes, no use to anyone now; and what it left half made in
     * the owner's folder.
     */
    fun start() = worker.execute { runCatching { sweep() }; runCatching { log.tidy() } }

    /** What makes a public video here now ("your NVIDIA graphics card"); null when there is no ffmpeg. File work. */
    fun maker(private: Boolean = false): String? = tools.find(private)?.can?.best?.said

    /** Saves [ask] on this PC (public). */
    fun start(ask: Ask) {
        val j = Job(ids.incrementAndGet(), ask, null, client()?.phone?.fp.orEmpty(), flow)
        public[j.id] = j
        flow.update { listOf(Row(j.id, ask.name)) + it }
        submit(j)
    }

    /** The private renders' place in the private area open now; null when it isn't open. */
    fun privateRenders(): PrivateRenders? = area()?.privateClient()?.mirror?.slot(KEY) { PrivateRenders(this) }

    /** Saves [ask] from the private area, sealed for the phone; false when the area isn't open. */
    fun startPrivate(ask: Ask): Boolean {
        val pc = area()?.privateClient() ?: return false
        val slot = privateRenders() ?: return false
        val j = Job(ids.incrementAndGet(), ask, pc, "", slot.flow)
        synchronized(slot.jobs) { slot.jobs += j }
        slot.flow.update { listOf(Row(j.id, ask.name)) + it }
        // A wipe that came just before the job was added: the slot is dead, and so is this job.
        if (!pc.alive) { wiped(slot); return false }
        submit(j)
        return true
    }

    private fun submit(j: Job) = worker.execute {
        now = j
        try {
            if (j.stopped) throw Stop(CANCELLED)
            j.show { it.copy(state = State.WORKING, message = "") }
            make(j)
        } catch (e: Stop) { fail(j, e.message!!, e.hdr) } catch (e: PrivateClient.Locked) { fail(j, CANCELLED) } catch (e: Exception) {
            fail(j, if (j.lost) LOST else if (full(j)) FULL else "It didn't work. Save it on the phone instead.")
        } finally { now = null; j.run = null; j.writer?.close(); j.writer = null }
    }

    private fun fail(j: Job, why: String, hdr: Boolean = false) = j.show { it.copy(state = State.FAILED, message = if (j.stopped) CANCELLED else why, hdr = hdr) }

    private fun full(j: Job): Boolean = runCatching {
        (if (j.pc != null) store() else log.folder)?.let { Files.getFileStore(it).usableSpace < 64L shl 20 } == true
    }.getOrDefault(false)

    /* ---------- one render ---------- */

    private fun make(j: Job) {
        runCatching { sweep() }
        val pc = j.pc
        val found = tools.find(pc != null) ?: throw Stop(if (pc != null) NO_FFMPEG_PRIVATE else NO_FFMPEG)
        val dir: Path = if (pc != null) {
            if ("filekey" !in features()) throw Stop("Update VB Player on your phone")
            store()?.resolve(DIR) ?: throw Stop(NO_STORE)
        } else log.folder
        Files.createDirectories(dir)
        if (Files.getFileStore(dir).usableSpace < MIN_FREE) throw Stop(FULL)
        // The private area's own links die with it; a public render's are its own.
        val own = if (pc == null) LoopbackProxy(quiet(client() ?: throw Stop(LOST)), opaque = true).also { it.start() } else null
        val proxy = own ?: area()?.links() ?: throw Stop(CANCELLED)
        val links = ArrayList<String>()
        try {
            fun link(l: String) = l.also { links += it }
            fun input(v: DeskVideo): String = link(if (pc == null) local(v)?.let(proxy::file) ?: proxy.steady(v.mid) { j.lost = true } else proxy.steady(v.mid) { j.lost = true })
            val sources = HashMap<String, FfmpegPlan.Source>()
            for (v in j.ask.videos) {
                if (v.mid in sources) continue
                val l = input(v)
                val format = Ffmpeg.format(head(l)) ?: run { j.check(); throw Stop(NOT_A_VIDEO) }
                j.check()
                sources[v.mid] = runCatching { found.ffmpeg.source(l, format, pc != null) }.getOrNull() ?: run { j.check(); throw Stop(NOT_A_VIDEO) }
                proxy.revoke(l)
            }
            j.check()
            val used = j.ask.videos.map { sources.getValue(it.mid) }
            if (used.any { it.hdr } && !j.ask.evenHdr) throw Stop(HDR, hdr = true)
            val plan = try {
                val looks = j.ask.videos.map { it.look }
                if (j.ask.edit != null) FfmpegPlan.edit(j.ask.edit, used, looks, j.ask.options, keepLocation = j.ask.keepLocation && pc == null)
                else FfmpegPlan.grid(j.ask.grid, used, looks, j.ask.sound, j.ask.options)
            } catch (e: FfmpegPlan.Refused) { throw Stop(e.message!!) }
            j.totalUs = plan.totalUs

            fun once(encoder: FfmpegPlan.Encoder, hwaccel: String?): Boolean {
                val v = found.can.version
                val seeking = FfmpegPlan.seeks(v)
                val captions = plan.captions?.let { link(proxy.document(it.toByteArray())) }
                val graph = link(proxy.document(plan.graph(captions, seeking).toByteArray()))
                val l = FfmpegPlan.Links(
                    plan.inputs.map { input(j.ask.videos[it.part]) },
                    plan.inputs.map { i -> if (seeking && i.seekMs > 0) link(proxy.document(plan.seekText(i).toByteArray())) else null }, graph,
                )
                val args = plan.args(l, v, encoder, if (pc != null) FfmpegPlan.Out.PIPE else FfmpegPlan.Out.FILE, j.ask.hevc, hwaccel)
                return if (pc != null) sealed(j, pc, found.ffmpeg, args, dir, plan) else plain(j, found.ffmpeg, args, dir)
            }
            val encoders = if (j.ask.hevc) found.can.hevc else found.can.h264
            if (encoders.isEmpty()) throw Stop("This PC can't make H.265. Pick H.264.")
            // Too many pictures decoded at once would fill the card's memory.
            val hw = "d3d11va".takeIf { found.can.d3d11va && plan.inputs.size <= MAX_HW }
            // The card failed: once more on the processor, from the start.
            val tries = listOf(encoders.first() to hw) + listOfNotNull((FfmpegPlan.Encoder.CPU to null).takeIf { FfmpegPlan.Encoder.CPU in encoders && (encoders.first().gpu || hw != null) })
            if (tries.none { (e, h) -> once(e, h).also { ok -> if (!ok) j.check() } }) throw Stop("ffmpeg couldn't make it. Save it on the phone instead.")
        } finally {
            for (l in links) proxy.revoke(l)
            own?.close()
        }
    }

    /** The phone's videos read as background work (`X-VB-Bg`): a public render doesn't count as use of anything either. */
    private fun quiet(c: PhoneClient) = LoopbackProxy.Upstream { mid, range, head ->
        val keep = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")
        if (head) {
            val a = c.call("HEAD", "/v1/media/$mid", background = true)
            if (a.status == 404) null else LoopbackProxy.Answer(a.status, keep.mapNotNull { k -> a.header(k)?.let { k to it } }, java.io.InputStream.nullInputStream())
        } else {
            val s = c.stream("/v1/media/$mid", range, background = true)
            if (s.status == 404) { s.close(); null } else LoopbackProxy.Answer(s.status, keep.mapNotNull { k -> s.header(k)?.let { k to it } }, s.body)
        }
    }

    /** A link's first bytes, over the link itself. */
    private fun head(link: String): ByteArray = runCatching {
        val c = java.net.URI(link).toURL().openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
        c.setRequestProperty("Range", "bytes=0-15")
        c.useCaches = false
        c.inputStream.use { it.readNBytes(16) }
    }.getOrDefault(ByteArray(0))

    /** ffmpeg started for [j], unless it was stopped meanwhile (then it's killed at once). */
    private fun begin(j: Job, f: Ffmpeg, args: List<String>, out: Path?): Ffmpeg.Run {
        val r = f.start(args, private = j.pc != null, stdout = out)
        j.run = r
        if (j.stopped) { r.kill(); throw Stop(CANCELLED) }
        return r
    }

    /** A public one: into a file of no name, then named and written down. False when ffmpeg failed. */
    private fun plain(j: Job, f: Ffmpeg, args: List<String>, dir: Path): Boolean {
        val part = dir.resolve(RenderLog.partName())
        log.begin(part)
        try {
            Files.createFile(part)
            val ok = begin(j, f, args, part).use { it.waitFor() == 0 }
            j.check()
            if (!ok) return false
            val made = RenderLog.Entry(part, j.ask.videos.map { it.mid }.distinct(), j.phone, System.currentTimeMillis(), Files.size(part), Ffmpeg.sha256(part))
            j.check()
            val file = name(made, dir, j.ask.name)
            j.show { it.copy(state = State.DONE, progress = 100, file = file) }
            return true
        } finally { runCatching { Files.deleteIfExists(part) }; runCatching { log.ended(part) } }
    }

    /** Gives the finished video [made] a name of its own in [dir], written down first. Never onto another file. */
    private fun name(made: RenderLog.Entry, dir: Path, wanted: String): Path {
        var tries = 0
        while (true) {
            val e = made.copy(file = dir.resolve(ExportPlan.unique(fileName(wanted)) { Files.exists(dir.resolve(it), java.nio.file.LinkOption.NOFOLLOW_LINKS) }))
            log.add(e)
            try { return Files.move(made.file, e.file) } catch (x: IOException) {
                // It isn't there: whatever is at that place isn't VB Desk's.
                log.forget(e)
                if (x !is java.nio.file.FileAlreadyExistsException || ++tries == 20) throw x
            }
        }
    }

    /** A private one: a new key for this one try, and sealed as it comes. False when ffmpeg failed. */
    private fun sealed(j: Job, pc: PrivateClient, f: Ffmpeg, args: List<String>, dir: Path, plan: FfmpegPlan): Boolean {
        val (id, key) = fileKey(pc)
        val w = try { PrivateSealWriter(dir, id, key) } catch (e: Exception) { key.fill(0); throw e }
        j.writer = w
        w.use {
            j.check()
            val ok = begin(j, f, args, null).use { r -> w.write(r.stdout!!); r.waitFor() == 0 }
            j.check()
            if (!ok) return false
            val file = w.finish { size -> meta(j.ask, size, plan) }
            val hex = VaultCrypto.hex(id)
            var rel = "$DIR/$hex.vbv"
            var at = file
            if (j.ask.keepSealed) {
                val kept = dir.resolve(KEPT).resolve("$hex.vbv")
                Files.createDirectories(kept.parent)
                Files.move(file, kept)
                rel = "$DIR/$KEPT/$hex.vbv"
                at = kept
            }
            offered[hex] = Offer(rel, at, j.ask.keepSealed, j)
            j.made = hex
            // Locked while the file was being finished: [wiped] ran before it was on offer.
            if (j.stopped) { withdraw(hex); throw Stop(CANCELLED) }
            j.show { it.copy(state = State.DONE, progress = 100, kept = j.ask.keepSealed) }
            return true
        }
    }

    /** What the vault keeps about the video, as an export from the phone says it (`PcVaultExport`). */
    private fun meta(a: Ask, size: Long, plan: FfmpegPlan): ByteArray {
        // The description has a fixed place of 4 KiB in the file, whatever the name is.
        val name = fileName(a.name)
        return J.obj("name" to name, "size" to size, "durationMs" to (plan.totalUs + 999) / 1000, "width" to plan.width, "height" to plan.height,
            "modified" to System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8)
    }

    /** `POST /v1/filekey`: a new file's id and key. The key is never made into text here, and the answer is zeroed. */
    private fun fileKey(pc: PrivateClient): Pair<ByteArray, ByteArray> {
        val a = pc.call("POST", "/v1/filekey", ByteArray(0), background = true)
        try {
            when (a.status) {
                200 -> Unit
                409 -> throw Stop("Make a PC-vault key on the phone first")
                404 -> throw Stop(CANCELLED)
                429 -> throw Stop("The phone is busy. Try again in a minute.")
                else -> throw Stop(LOST)
            }
            val id = field(a.body, "fileId")?.let { VaultCrypto.unhex(String(it, Charsets.US_ASCII)) }
            val text = field(a.body, "key")
            val key = text?.let { runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull() }
            text?.fill(0)
            if (id?.size != 16 || key?.size != VaultCrypto.KEY_BYTES) { key?.fill(0); throw Stop(LOST) }
            return id to key
        } finally { a.body.fill(0) }
    }

    /* ---------- 📲 to the phone ---------- */

    /**
     * Puts a finished render on the phone: a public one into its gallery, a private one into its
     * private area. The phone fetches it by itself afterwards ([locate]). Null when it took the
     * request, or what to tell the owner. Asked again ([State.SENDING]) it is the same file under
     * the same id, which the phone takes once.
     */
    fun toPhone(id: Long): String? {
        val j = public[id] ?: privateJob(id) ?: return NOT_HERE
        return try { synchronized(j) { send(j) } } catch (e: Stop) { e.message } catch (e: IOException) { "It didn't work. Try again." }
    }

    private fun send(j: Job): String? {
        if ("jobs" !in features()) return "Update VB Player on your phone"
        val hex = if (j.pc != null) j.made else offerPublic(j)
        val o = hex?.let { offered[it] } ?: return NOT_HERE
        if (o.told && mono() - o.heard < RESEND_MS) return "The phone was asked just now. If nothing comes, try again in a minute."
        // A private one's name stays sealed inside it.
        val named = if (j.pc == null) arrayOf<Pair<String, Any?>>("name" to fileName(j.ask.name)) else emptyArray()
        val body = J.obj("fileId" to hex, "store" to DIR, "area" to if (j.pc != null) "private" else "public", *named).toString().toByteArray()
        val before = o.told
        o.told = true
        val status = try {
            // A 404 here can also mean the phone let go of this file's id: that alone doesn't lock the area.
            if (j.pc != null) j.pc.call("POST", "/v1/jobs/import", body, background = false, goneOn404 = false).status
            else (client() ?: throw IOException()).call("POST", "/v1/jobs/import", body).status
        } catch (e: IOException) { return LOST }
        if (status !in 200..299) {
            if (before) return "The phone didn't take it again. Look whether it has it already."
            o.told = false
            if (j.pc == null) withdraw(hex)
            return "The phone didn't take it. Save it again."
        }
        o.heard = mono()
        // The phone may have had it all by now.
        if (offered[hex] === o) { j.refused = false; j.show { it.copy(state = State.SENDING, message = "") } }
        return null
    }

    /**
     * Asks the phone how it goes with each video it was told of and hasn't asked for a part of just
     * now. One it couldn't take in is shown as failed, with why, and can be sent again ([again]).
     * An older VB Player doesn't answer this: the row stays as it is.
     */
    internal fun askPhone() {
        for ((hex, o) in offered) {
            val j = o.job
            fun waiting() = offered[hex] === o && j.rows.value.any { it.id == j.id && it.state == State.SENDING }
            if (!waiting() || mono() - o.heard < ASK_MS) continue
            runCatching {
                val body = J.obj("fileId" to hex, "store" to DIR, "area" to if (j.pc != null) "private" else "public").toString().toByteArray()
                val (status, text) = if (j.pc != null) j.pc.call("POST", IMPORT_STATUS, body, background = true, goneOn404 = false).let { it.status to it.body }
                else (client() ?: return).call("POST", IMPORT_STATUS, body).let { it.status to it.body }
                val a = (if (status == 200) J.parse(String(text, Charsets.UTF_8)) else null) ?: return@runCatching
                synchronized(j) {
                    if (!waiting()) return@synchronized
                    when (a.str("state")) {
                        // It has it: its own word that the copy may go was lost on the way.
                        "done" -> deleted(hex)
                        "failed" -> refused(j, o, said(a.str("reason")))
                        "unknown" -> refused(j, o, "VB Player was closed before it had the video.")
                    }
                }
            }
        }
    }

    private fun refused(j: Job, o: Offer, why: String) {
        j.refused = true
        // It isn't fetching: it can be told again at once.
        o.heard = mono() - RESEND_MS
        j.show { it.copy(state = State.FAILED, message = why) }
    }

    private fun said(reason: String?): String = when (reason) {
        "gone" -> "The phone couldn't get it from VB Desk."
        "unreachable" -> "The phone lost the connection to this PC."
        "room" -> "The phone doesn't have enough free space."
        "bad" -> "The phone couldn't read the video it got."
        else -> "The phone couldn't save it."
    }

    /** A public render under an id of its own in the store folder, where the phone's fetches read (a second name for it, or a copy). */
    private fun offerPublic(j: Job): String? {
        j.made?.takeIf(offered::containsKey)?.let { return it }
        val file = j.rows.value.firstOrNull { it.id == j.id }?.file ?: return null
        val e = log.all().firstOrNull { it.file == file }
        if (e == null || log.look(e) != RenderLog.Now.OURS) throw Stop("The saved video was moved or changed on this PC. Save it again.")
        val root = store() ?: throw Stop(NO_STORE)
        val hex = VaultCrypto.hex(VaultCrypto.randomBytes(16))
        val at = root.resolve(DIR).resolve("$hex.mp4")
        // On offer first, so that nothing takes the file for a leftover while it is made.
        offered[hex] = Offer("$DIR/$hex.mp4", at, false, j)
        try {
            Files.createDirectories(at.parent)
            // A second name costs nothing; onto another disk it takes a copy.
            if (runCatching { Files.createLink(at, file) }.isFailure) {
                if (Files.getFileStore(at.parent).usableSpace < e.size + MIN_LEFT) throw IOException("Full")
                Files.copy(file, at)
            }
        } catch (x: Exception) {
            withdraw(hex)
            throw Stop("VB Desk couldn't make a copy for the phone. Look at the free space where VB Desk keeps the phone's files.")
        }
        j.made = hex
        return hex
    }

    /** Where the phone's `fetch` finds the file it asks for in the store folder (`BackupWorker.serve("render", …)`); null: not offered. */
    fun locate(fileId: String): String? = offered[fileId.lowercase()]?.also { it.heard = mono() }?.rel

    /** The phone has it and is done with it (`store.delete` for `render`): the sealed file goes, unless the owner keeps it. */
    fun deleted(fileId: String) {
        val hex = fileId.lowercase()
        val o = offered[hex] ?: return
        withdraw(hex)
        o.job.show { it.copy(state = State.SENT) }
    }

    private fun withdraw(hex: String) {
        val o = offered.remove(hex) ?: return
        if (o.keep) return
        // By its own place: the phone, and with it the store folder, may be another one by now; or
        // the folder was moved, and the file with it.
        runCatching { Files.deleteIfExists(o.file) }
        runCatching { store()?.let { Files.deleteIfExists(it.resolve(o.rel)) } }
    }

    /* ---------- 🔒 what became private ---------- */

    /** Saved videos that show one that is private by now, by what is at their places. */
    class Stale(val ours: List<RenderLog.Entry> = emptyList(), val other: List<RenderLog.Entry> = emptyList(), val away: List<RenderLog.Entry> = emptyList()) {
        val isEmpty get() = ours.isEmpty() && other.isEmpty() && away.isEmpty()
    }

    /**
     * Asks the phone, through the private area open now, which public saves hold a video that is
     * private by now. Those leave the public screen, stop if they were still being made, and are
     * no longer on offer to the phone. The videos themselves are the owner's to delete ([delete]):
     * the answer is for the private area only. Reads whole files: off the window's thread.
     */
    fun nowPrivate(pc: PrivateClient, phone: String): Stale {
        val saved = log.all().filter { it.phone == phone }
        val going = public.values.filter { it.phone == phone }
        val gone = log.nowPrivate(pc, saved.flatMap { it.mids } + going.flatMap { it.mids })
        if (gone.isEmpty()) return Stale()
        for (j in going) if (j.mids.any { it in gone }) drop(j)
        val by = log.all().filter { e -> e.phone == phone && e.mids.any { it in gone } }.groupBy(log::look)
        return Stale(by[RenderLog.Now.OURS].orEmpty(), by[RenderLog.Now.OTHER].orEmpty(), by[RenderLog.Now.AWAY].orEmpty())
    }

    /** Deletes a saved video, if it still is the one VB Desk wrote ([RenderLog.delete]), and its copy for the phone. */
    fun delete(e: RenderLog.Entry): RenderLog.Now {
        for (j in public.values) if (j.rows.value.any { it.id == j.id && it.file == e.file }) drop(j)
        return log.delete(e)
    }

    /** Ends a public job and everything of it but its saved video. */
    private fun drop(j: Job) {
        j.stop()
        j.rows.update { l -> l.filter { it.id != j.id } }
        public.remove(j.id)
        synchronized(j) { j.made?.let(::withdraw) }
    }

    /* ---------- 🗄 sealed copies kept here ---------- */

    /**
     * Reads the list of sealed copies kept for this phone into the private area open now ([PrivateRenders.kept]).
     *
     * This PC can't tell the real PIN from the decoy, and under the decoy one nothing here may show
     * that copies exist (ROADMAP-5 §0.4, §9.5). But the area shown under the decoy PIN never holds a
     * video. So the copies are listed only while the area open now holds one: under the decoy PIN,
     * and in a real area that is empty, there is nothing to see, the same for both. Disk work.
     */
    fun readKept() {
        val pc = area()?.privateClient() ?: return
        val slot = privateRenders() ?: return
        slot.keptFlow.value = if (pc.mirror.library.videos.isEmpty()) emptyList() else keptFiles()
        if (!pc.alive) slot.keptFlow.value = emptyList()
    }

    private fun keptFiles(): List<Kept> = runCatching {
        val d = store()?.resolve(DIR)?.resolve(KEPT)?.takeIf(Files::isDirectory) ?: return emptyList()
        Files.list(d).use { l -> l.toList() }.filter { KEPT_FILE.matches(it.fileName.toString()) && Files.isRegularFile(it) }
            .map { Kept(it.fileName.toString().take(32), Files.size(it), Files.getLastModifiedTime(it).toMillis(), it) }.sortedByDescending { it.at }
    }.getOrDefault(emptyList())

    /** Deletes a sealed copy on the list now; false when it can't be. */
    fun deleteKept(id: String): Boolean {
        val slot = privateRenders() ?: return false
        val k = slot.kept.value.firstOrNull { it.id == id } ?: return false
        if (runCatching { Files.deleteIfExists(k.file) }.isFailure) return false
        offered.remove(id)
        slot.flow.update { l -> val of = jobs(slot).firstOrNull { it.made == id }?.id; l.map { if (it.id == of) it.copy(kept = false) else it } }
        readKept()
        return true
    }

    /* ---------- ending ---------- */

    @Suppress("UNCHECKED_CAST")
    private fun jobs(s: PrivateRenders): List<Job> = synchronized(s.jobs) { s.jobs.toList() } as List<Job>
    private fun privateJob(id: Long): Job? = area()?.privateClient()?.mirror?.peek(KEY)?.let { s -> jobs(s).firstOrNull { it.id == id } }

    /** Stops a render, or takes a finished one off the list (a saved public video stays where it is). */
    fun cancel(id: Long) {
        val j = public[id] ?: privateJob(id) ?: return
        val state = j.rows.value.firstOrNull { it.id == id }?.state
        j.stop()
        if (state == State.WAITING || state == State.WORKING) { j.show { it.copy(state = State.FAILED, message = CANCELLED) }; return }
        j.made?.let(::withdraw)
        j.rows.update { l -> l.filter { it.id != id } }
        public.remove(id)
    }

    /** Asks again for a render that failed (one the phone couldn't take in is only sent again); [evenHdr]: also from HDR videos. */
    fun again(id: Long, evenHdr: Boolean = false) {
        val j = public[id] ?: privateJob(id) ?: return
        if (j.refused) {
            // It is made: only the phone doesn't have it.
            runCatching { sender.execute { toPhone(id)?.let { why -> if (j.refused) j.show { it.copy(message = why) } } } }
            return
        }
        val ask = if (evenHdr) j.ask.withHdr() else j.ask
        cancel(id)
        j.rows.update { l -> l.filter { it.id != id } }
        if (j.pc != null) startPrivate(ask) else start(ask)
    }

    /** The private area locked: everything of its renders ends here and now. */
    private fun wiped(s: PrivateRenders) {
        val all = jobs(s)
        synchronized(s.jobs) { s.jobs.clear() }
        s.flow.value = emptyList()
        s.keptFlow.value = emptyList()
        for (j in all) { j.stopped = true; j.run?.kill() }
        // Shutting and deleting files is disk work: the window waits for it a moment at most.
        val t = Thread({ for (j in all) { j.stop(); j.made?.let(::withdraw) } }, "vbdesk-render-wipe").apply { isDaemon = true; start() }
        runCatching { t.join(WIPE_MS) }
    }

    /** Files of a run that ended without cleaning up (a crash): half-made ones, and ones nobody can open here. */
    private fun sweep() {
        val d = store()?.resolve(DIR)?.takeIf(Files::isDirectory) ?: return
        Files.list(d).use { l -> l.filter { f -> f.fileName.toString().let { OURS.matches(it) && !offered.containsKey(it.take(32)) } }.forEach { runCatching { Files.delete(it) } } }
    }

    /** Quitting: whatever is being made stops, and nothing half made stays. */
    override fun close() {
        for (j in public.values) j.stop()
        now?.stop()
        ticker.shutdownNow()
        sender.shutdownNow()
        worker.shutdown()
        runCatching { worker.awaitTermination(3, TimeUnit.SECONDS) }
        for (hex in offered.keys.toList()) withdraw(hex)
    }

    companion object {
        /** The store folder's place for renders the phone fetches; [KEPT] inside it: the sealed copies the owner keeps. */
        const val DIR = "render"
        const val KEPT = "kept"
        private const val MIN_FREE = 2L shl 30
        private const val MIN_LEFT = 256L shl 20
        private const val MAX_HW = 8
        /** How long after the phone last asked for a file it may be told of it again. */
        internal const val RESEND_MS = 60_000L
        /** How often the phone is asked about what it doesn't ask for by itself. */
        internal const val ASK_MS = 5_000L
        private const val IMPORT_STATUS = "/v1/jobs/import/status"
        private const val WIPE_MS = 1_500L
        private val KEY = PrivateMirror.Key<PrivateRenders>("renders")
        private val OURS = Regex("^[0-9a-f]{32}\\.(vbv|vbv\\.part|mp4)$")
        private val KEPT_FILE = Regex("^[0-9a-f]{32}\\.vbv$")

        const val CANCELLED = "Cancelled"
        const val LOST = "Lost the phone"
        private const val NOT_HERE = "It isn't here any more"
        const val NO_STORE = "VB Desk's folder for the phone's files can't be used now. Look at the Backups tab."
        const val FULL = "This PC's disk is full"
        const val NO_FFMPEG = "This PC has no ffmpeg yet. Save it on the phone instead."
        const val NO_FFMPEG_PRIVATE = "Private videos need VB Desk's own ffmpeg. Save it on the phone instead."
        const val NOT_A_VIDEO = "A video in it is of a kind VB Desk can't read. Save it on the phone instead."
        const val HDR = "It has HDR video, which comes out flat here. The phone does it better."

        /** The phone's file name rules ([ExportPlan.fileName]), and never one Windows keeps for itself, or too long. */
        internal fun fileName(name: String): String {
            // Cut in the middle of an emoji, half of it is left, which is no name on any disk.
            val f = ExportPlan.fileName(name).let { t -> t.filterIndexed { i, c -> !c.isSurrogate() || (if (c.isHighSurrogate()) t.getOrNull(i + 1)?.isLowSurrogate() == true else t.getOrNull(i - 1)?.isHighSurrogate() == true) } }
            val base = f.removeSuffix(".mp4").trimEnd('.', ' ').ifEmpty { "Edit" }
            return (if (RESERVED.matches(base.substringBefore('.').trim())) "_$base" else base) + ".mp4"
        }
        private val RESERVED = Regex("(?i)CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]|CONIN\\$|CONOUT\\$")

        /** The bytes of a JSON text field, without ever making the answer into text. */
        internal fun field(json: ByteArray, name: String): ByteArray? {
            val want = "\"$name\"".toByteArray(Charsets.US_ASCII)
            var i = (0..json.size - want.size).firstOrNull { o -> want.indices.all { json[o + it] == want[it] } }?.plus(want.size) ?: return null
            while (i < json.size && json[i].toInt().toChar() in " :\t\r\n") i++
            if (i >= json.size || json[i] != '"'.code.toByte()) return null
            val end = (i + 1 until json.size).firstOrNull { json[it] == '"'.code.toByte() } ?: return null
            return json.copyOfRange(i + 1, end)
        }
    }
}
