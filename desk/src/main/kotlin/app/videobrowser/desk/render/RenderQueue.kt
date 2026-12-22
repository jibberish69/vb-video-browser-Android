package app.videobrowser.desk.render

import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.J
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
 *   the phone's gallery ([toPhone]).
 * - **Private:** only inside the private area. Its rows live in the area's own memory
 *   ([PrivateRenders], a slot of the mirror); the video is sealed as it is made
 *   ([PrivateSealWriter]) with a key the phone gives for that one file, and waits in the store
 *   folder's `render\` for the phone's private area. The moment the area locks, the work is
 *   killed, the key zeroed, the rows gone, and the sealed file deleted unless the owner chose to
 *   keep it.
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
        internal val jobs = ArrayList<Any>()
        override fun wipe() = queue.wiped(this)
    }

    private val flow = MutableStateFlow<List<Row>>(emptyList())
    /** The public renders since VB Desk started, newest first. */
    val rows: StateFlow<List<Row>> = flow

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-render").apply { isDaemon = true } }
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-render-tick").apply { isDaemon = true } }
    private val public = ConcurrentHashMap<Long, Job>()
    @Volatile private var now: Job? = null
    private val ids = java.util.concurrent.atomic.AtomicLong()
    /** The files the phone may fetch from `render\`, by id: this run's only. */
    private val offered = ConcurrentHashMap<String, Offer>()
    private class Offer(val rel: String, val file: Path, val keep: Boolean, val job: Job)

    init {
        ticker.scheduleWithFixedDelay({
            val j = now ?: return@scheduleWithFixedDelay
            val r = j.run ?: return@scheduleWithFixedDelay
            if (j.totalUs > 0) (r.progressUs * 100 / j.totalUs).toInt().coerceIn(0, 99).let { p -> j.show { if (it.state == State.WORKING && it.progress != p) it.copy(progress = p) else it } }
        }, 500, 500, TimeUnit.MILLISECONDS)
        worker.execute { runCatching { log.tidy() } }
    }

    /**
     * The store folder of a phone can be used now (called whenever that changes): what an earlier
     * run left there half done or waiting goes. It is sealed, and no use to anyone now.
     */
    fun start() = worker.execute { runCatching { sweep() } }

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
        val pc = j.pc
        val found = tools.find(pc != null) ?: throw Stop(if (pc != null) NO_FFMPEG_PRIVATE else NO_FFMPEG)
        val dir: Path = if (pc != null) {
            if ("filekey" !in features()) throw Stop("Update VB Player on your phone")
            store()?.resolve(DIR) ?: throw Stop("VB Desk's folder for the phone's files can't be used now. Look at the Backups tab.")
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
        val part = Files.createTempFile(dir, ".vbdesk", ".part")
        try {
            val ok = begin(j, f, args, part).use { it.waitFor() == 0 }
            j.check()
            if (!ok) return false
            val name = ExportPlan.unique(fileName(j.ask.name)) { Files.exists(dir.resolve(it)) }
            val file = dir.resolve(name)
            log.add(RenderLog.Entry(file, j.ask.videos.map { it.mid }.distinct(), j.phone, System.currentTimeMillis()))
            Files.move(part, file)
            j.show { it.copy(state = State.DONE, progress = 100, file = file) }
            return true
        } finally { runCatching { Files.deleteIfExists(part) } }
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
     * request, or what to tell the owner.
     */
    fun toPhone(id: Long): String? {
        val j = public[id] ?: privateJob(id) ?: return "It isn't here any more"
        if ("jobs" !in features()) return "Update VB Player on your phone"
        val hex = if (j.pc != null) j.made else offerPublic(j)
        if (hex == null) return "It isn't here any more"
        val body = J.obj("fileId" to hex, "store" to DIR, "area" to if (j.pc != null) "private" else "public").toString().toByteArray()
        val status = try {
            // A 404 here can also mean the phone let go of this file's id: that alone doesn't lock the area.
            if (j.pc != null) j.pc.call("POST", "/v1/jobs/import", body, background = false, goneOn404 = false).status
            else (client() ?: return LOST).call("POST", "/v1/jobs/import", body).status
        } catch (e: IOException) { return LOST }
        if (status !in 200..299) { if (j.pc == null) withdraw(hex); return "The phone didn't take it. Save it again." }
        j.show { it.copy(state = State.SENDING) }
        return null
    }

    /** A public render under an id of its own in the store folder, where the phone's fetches read (a second name for it, or a copy). */
    private fun offerPublic(j: Job): String? {
        j.made?.takeIf(offered::containsKey)?.let { return it }
        val file = j.rows.value.firstOrNull { it.id == j.id }?.file?.takeIf(Files::exists) ?: return null
        val root = store() ?: return null
        val hex = VaultCrypto.hex(VaultCrypto.randomBytes(16))
        val at = root.resolve(DIR).resolve("$hex.mp4")
        Files.createDirectories(at.parent)
        runCatching { Files.createLink(at, file) }.getOrElse { Files.copy(file, at) }
        offered[hex] = Offer("$DIR/$hex.mp4", at, false, j)
        j.made = hex
        return hex
    }

    /** Where the phone's `fetch` finds the file it asks for in the store folder (`BackupWorker.serve("render", …)`); null: not offered. */
    fun locate(fileId: String): String? = offered[fileId.lowercase()]?.rel

    /** The phone has it and is done with it (`store.delete` for `render`): the sealed file goes, unless the owner keeps it. */
    fun deleted(fileId: String) {
        val o = offered[fileId.lowercase()] ?: return
        o.job.show { it.copy(state = State.SENT) }
        withdraw(fileId.lowercase())
    }

    private fun withdraw(hex: String) {
        val o = offered.remove(hex) ?: return
        // By its own place: the phone, and with it the store folder, may be another one by now.
        if (!o.keep) runCatching { Files.deleteIfExists(o.file) }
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

    /** Asks again for a render that failed; [evenHdr]: also from HDR videos. */
    fun again(id: Long, evenHdr: Boolean = false) {
        val j = public[id] ?: privateJob(id) ?: return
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
        worker.shutdown()
        runCatching { worker.awaitTermination(3, TimeUnit.SECONDS) }
        for (hex in offered.keys.toList()) withdraw(hex)
    }

    companion object {
        /** The store folder's place for renders the phone fetches; [KEPT] inside it: the sealed copies the owner keeps. */
        const val DIR = "render"
        const val KEPT = "kept"
        private const val MIN_FREE = 2L shl 30
        private const val MAX_HW = 8
        private const val WIPE_MS = 1_500L
        private val KEY = PrivateMirror.Key<PrivateRenders>("renders")
        private val OURS = Regex("^[0-9a-f]{32}\\.(vbv|vbv\\.part|mp4)$")

        const val CANCELLED = "Cancelled"
        const val LOST = "Lost the phone"
        const val FULL = "This PC's disk is full"
        const val NO_FFMPEG = "This PC has no ffmpeg yet. Save it on the phone instead."
        const val NO_FFMPEG_PRIVATE = "Private videos need VB Desk's own ffmpeg. Save it on the phone instead."
        const val NOT_A_VIDEO = "A video in it is of a kind VB Desk can't read. Save it on the phone instead."
        const val HDR = "It has HDR video, which comes out flat here. The phone does it better."

        /** The phone's file name rules ([ExportPlan.fileName]), and never one Windows keeps for itself, or too long. */
        internal fun fileName(name: String): String {
            val f = ExportPlan.fileName(name)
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
