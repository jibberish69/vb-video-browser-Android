package app.videobrowser.desk.media

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.render.FfmpegPlan
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 🎬 One ffmpeg on this PC (its program and `ffprobe`), and the only place that starts it
 * (ROADMAP-5 §1.8). It is an outside program: VB Desk looks for one, or fetches its own copy when
 * the owner asks ([FfmpegDownload]).
 *
 * How it is started, always:
 * - the arguments are a list, never a shell line, and every input is a `LoopbackProxy` link
 *   (or ffmpeg's own test picture, for the checks): [checkArgs] refuses anything else;
 * - a clean environment ([clean]): no proxy ever sees what ffmpeg reads;
 * - inputs are held to a demuxer VB Desk chose and to http on this PC ([INPUT_LIMITS]), so a
 *   "video" that is really a playlist can't make it read a file or fetch an address;
 * - for private work, only VB Desk's own copy, whose SHA-256 is checked again each time;
 * - what it writes on its error stream stays in memory, is used for the progress alone, and is
 *   dropped: it can hold what a file says about itself.
 */
class Ffmpeg(
    val exe: Path,
    val probeExe: Path,
    /** The SHA-256s VB Desk's own copy must have (its pin's); null for a copy found on the PC: public work only. */
    private val own: Hashes? = null,
    private val launcher: Launcher = Launcher.Real,
) {
    data class Hashes(val ffmpeg: String, val ffprobe: String)

    /** Starts a program (the tests stand in for it). */
    fun interface Launcher {
        /** [argv] with [env] applied to its environment, writing to [stdout] (null: a pipe). */
        fun start(argv: List<String>, env: (MutableMap<String, String>) -> Unit, stdout: Path?): Process

        object Real : Launcher {
            override fun start(argv: List<String>, env: (MutableMap<String, String>) -> Unit, stdout: Path?): Process {
                val b = ProcessBuilder(argv)
                env(b.environment())
                if (stdout != null) b.redirectOutput(stdout.toFile())
                return b.start()
            }
        }
    }

    /** VB Desk's own copy isn't the one it fetched (or this one isn't its own): not used for private work. */
    class NotTrusted : IOException("This ffmpeg may not be used for private videos")

    /** ffmpeg took too long and was stopped. */
    class TimedOut : IOException("ffmpeg took too long")

    val forPrivate: Boolean get() = own != null

    /**
     * One run, started by [start]: [stdout] to read (when it goes to a pipe), [kill], [waitFor].
     * [progressUs]: how much of the output is made.
     */
    inner class Run internal constructor(private val p: Process, piped: Boolean) : AutoCloseable {
        val stdout: InputStream? = if (piped) p.inputStream else null
        @Volatile var progressUs = 0L; private set
        private val early = ArrayList<String>()
        private var hearer: ((String) -> Unit)? = null

        /** Told every line of the error stream but the progress (the frame grabber reads its times there). */
        internal fun onLine(f: (String) -> Unit) = synchronized(early) { hearer = f; early.forEach(f); early.clear() }

        // Last here: it uses everything above. Lines are read and dropped; only the progress counts.
        private val err = Thread({
            runCatching {
                val line = ByteArray(MAX_LINE)
                var n = 0
                p.errorStream.buffered().use { s ->
                    while (true) {
                        val c = s.read()
                        if (c < 0) break
                        if (c == '\n'.code) { said(String(line, 0, n, Charsets.UTF_8)); n = 0 } else if (n < MAX_LINE) line[n++] = c.toByte()
                    }
                }
                line.fill(0)
            }
        }, "vbdesk-ffmpeg-err").apply { isDaemon = true; start() }

        private fun said(l: String) {
            if (l.startsWith("out_time_us=")) { l.substring(12).trim().toLongOrNull()?.let { if (it > progressUs) progressUs = it }; return }
            synchronized(early) { val f = hearer; if (f != null) f(l) else if (early.size < 64) early += l }
        }

        /** Stops it now (nothing more is read or written). */
        fun kill() { p.destroyForcibly(); runCatching { p.inputStream.close() } }

        /** Waits for the end (at most [ms]; then it is killed) and gives the exit code. */
        fun waitFor(ms: Long = Long.MAX_VALUE): Int {
            if (!p.waitFor(ms, TimeUnit.MILLISECONDS)) { kill(); throw TimedOut() }
            err.join(2_000)
            return p.exitValue()
        }

        override fun close() { if (p.isAlive) kill() }
    }

    /**
     * Starts ffmpeg (or ffprobe) with [args]. [private]: only VB Desk's own copy, checked now
     * ([NotTrusted] otherwise). [stdout]: the file its output goes to, opened by VB Desk (its path
     * is never an argument); null for a pipe.
     */
    fun start(args: List<String>, private: Boolean, probe: Boolean = false, stdout: Path? = null): Run {
        checkArgs(args)
        val program = if (probe) probeExe else exe
        if (private) {
            // Private frames never go into a file ffmpeg writes.
            require(stdout == null) { "A private render goes to a pipe" }
            val want = own?.let { if (probe) it.ffprobe else it.ffmpeg } ?: throw NotTrusted()
            if (!sha256(program).equals(want, true)) throw NotTrusted()
        }
        val p = launcher.start(listOf(program.toString()) + args, ::clean, stdout)
        runCatching { p.outputStream.close() }
        return Run(p, stdout == null)
    }

    /** Runs it to its end and gives its exit code and what it wrote (at most [max] bytes; the rest is dropped). */
    fun read(args: List<String>, private: Boolean, probe: Boolean = false, timeoutMs: Long = 30_000, max: Int = 1 shl 20): Pair<Int, ByteArray> {
        start(args, private, probe).use { run ->
            val cut = WATCH.schedule({ run.kill() }, timeoutMs, TimeUnit.MILLISECONDS)
            try {
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                try {
                    while (true) {
                        val n = run.stdout!!.read(buf)
                        if (n < 0) break
                        if (out.size() + n <= max) out.write(buf, 0, n)
                    }
                } catch (e: IOException) { if (cut.isDone) throw TimedOut(); throw e }
                val code = run.waitFor(timeoutMs)
                if (cut.isDone) throw TimedOut()
                return code to out.toByteArray()
            } finally { cut.cancel(false) }
        }
    }

    /* ---------- 🔎 what it can do ---------- */

    /** What a check of this ffmpeg found: its major [version] (6 or newer), and the picture coders that really work. */
    data class Abilities(val version: Int, val h264: List<FfmpegPlan.Encoder>, val hevc: List<FfmpegPlan.Encoder>, val d3d11va: Boolean) {
        val best: FfmpegPlan.Encoder get() = h264.firstOrNull() ?: FfmpegPlan.Encoder.CPU
    }

    /**
     * Its version, and each graphics-card coder tried for real for a second (a listed one doesn't
     * mean the card and its driver are there). Null when it's too old, can't run, or can't make
     * H.264 at all.
     */
    fun probe(): Abilities? {
        fun text(vararg a: String): String? = runCatching { read(a.toList(), private = false) }.getOrNull()?.takeIf { it.first == 0 }?.second?.toString(Charsets.UTF_8)
        val version = version(text("-version") ?: return null) ?: return null
        if (version < MIN_VERSION) return null
        val listed = encoders(text("-hide_banner", "-encoders") ?: return null)
        fun works(name: String) = name in listed && runCatching {
            read(listOf("-hide_banner", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", TEST_PICTURE, "-t", "1", "-c:v", name, "-f", "null", "-"), private = false, timeoutMs = TRY_MS).first == 0
        }.getOrDefault(false)
        val h264 = FfmpegPlan.Encoder.entries.filter { works(it.h264) }
        if (h264.isEmpty()) return null
        val hevc = FfmpegPlan.Encoder.entries.filter { works(it.hevc) }
        return Abilities(version, h264, hevc, text("-hide_banner", "-hwaccels")?.lines()?.any { it.trim() == "d3d11va" } == true)
    }

    /** What is in the file [link] serves, held to the demuxer [format]; null when it isn't such a file. */
    fun source(link: String, format: String, private: Boolean): FfmpegPlan.Source? {
        val (code, out) = read(listOf("-v", "error") + INPUT_LIMITS + listOf("-f", format, "-show_streams", "-show_format", "-of", "json", "-i", link), private, probe = true, timeoutMs = 60_000)
        try { return if (code == 0) parseSource(out.toString(Charsets.UTF_8), format) else null } finally { out.fill(0) }
    }

    companion object {
        const val MIN_VERSION = 6
        private const val TRY_MS = 15_000L
        private const val TEST_PICTURE = "testsrc2=size=1280x720:rate=30"
        private const val MAX_LINE = 4096
        private val WATCH = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-ffmpeg-watch").apply { isDaemon = true } }

        /** Before every input: http on this PC only, and the few kinds of file VB Desk reads. */
        val INPUT_LIMITS = listOf("-protocol_whitelist", "http,tcp", "-format_whitelist", "mov,mp4,m4a,matroska,webm,mp3,ogg,flac,wav")
        private val FORMATS = setOf("mov", "matroska", "mp3", "ogg", "flac", "wav")

        /** Loopback only, whatever is set on this PC: no proxy gets to see what ffmpeg reads. */
        fun clean(env: MutableMap<String, String>) {
            // By their names in any case: Windows finds a variable whatever its case.
            for (k in env.keys.filter { it.lowercase() in PROXIES }) env.remove(k)
            env["no_proxy"] = "*"
            // Would write a log file next to VB Desk, with the command and what ffmpeg says.
            for (k in env.keys.filter { it.equals("FFREPORT", true) }) env.remove(k)
        }
        private val PROXIES = setOf("http_proxy", "https_proxy", "all_proxy", "no_proxy")

        private val LINK = Regex("^http://127\\.0\\.0\\.1:\\d{1,5}/[A-Za-z0-9_~/-]+$")

        /** Refuses a command line whose inputs aren't links on this PC, or whose words aren't plain. */
        internal fun checkArgs(args: List<String>) {
            for (a in args) require(a.isNotEmpty() && a.all { it.code in 0x21..0x7e }) { "Not a plain argument" }
            for ((i, a) in args.withIndex()) {
                val next = args.getOrNull(i + 1)
                if (a == "-i") {
                    val format = args.getOrNull(i - 1)?.takeIf { args.getOrNull(i - 2) == "-f" }
                    if (format == "lavfi") require(next == TEST_PICTURE) { "Not the test picture" }
                    else require(next != null && LINK.matches(next)) { "Not a link on this PC" }
                }
                if (a == "-filter_complex_script" || a.startsWith("-/")) require(next != null && LINK.matches(next)) { "Not a link on this PC" }
                require("://" !in a || LINK.matches(a)) { "Not a link on this PC" }
            }
        }

        fun sha256(file: Path): String {
            val md = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { s ->
                val b = ByteArray(1 shl 20)
                while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** The major version out of `-version`'s first line ("ffmpeg version 7.1.1-…", "n7.1"); null for a nightly build without one. */
        internal fun version(text: String): Int? =
            Regex("^ffmpeg version n?(\\d{1,2})\\.\\d").find(text.trimStart())?.groupValues?.get(1)?.toInt()

        /** The coders `-encoders` lists. */
        internal fun encoders(text: String): Set<String> =
            text.lines().mapNotNull { Regex("^ [VAS][A-Z.]{5} (\\S+)").find(it)?.groupValues?.get(1) }.toSet()

        /**
         * Which demuxer a file's first bytes ask for, or null when it is none VB Desk reads. A name
         * is never believed: a playlist called `.mp4` is refused here (and by ffmpeg, held to the
         * demuxer named).
         */
        fun format(head: ByteArray): String? {
            fun at(o: Int, s: String) = head.size >= o + s.length && s.indices.all { head[o + it] == s[it].code.toByte() }
            fun byte(i: Int) = head.getOrElse(i) { 0 }.toInt() and 0xff
            return when {
                listOf("ftyp", "moov", "mdat", "wide", "free", "skip").any { at(4, it) } -> "mov"
                byte(0) == 0x1a && byte(1) == 0x45 && byte(2) == 0xdf && byte(3) == 0xa3 -> "matroska"
                at(0, "OggS") -> "ogg"
                at(0, "fLaC") -> "flac"
                at(0, "RIFF") && at(8, "WAVE") -> "wav"
                at(0, "ID3") || (byte(0) == 0xff && byte(1) and 0xe6 == 0xe2) -> "mp3"
                else -> null
            }
        }

        internal fun parseSource(json: String, format: String): FfmpegPlan.Source? {
            require(format in FORMATS)
            val o = J.parse(json) ?: return null
            val streams = o.arr("streams").mapNotNull { it as? JsonObject }
            val v = streams.firstOrNull { it.str("codec_type") == "video" && it.obj("disposition")?.int("attached_pic") != 1 }
            val a = streams.firstOrNull { it.str("codec_type") == "audio" }
            if (v == null && a == null) return null
            fun ratio(s: String, sep: Char) = s.split(sep).mapNotNull { it.toDoubleOrNull() }.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }?.let { it[0] / it[1] }
            val turn = v?.arr("side_data_list")?.mapNotNull { (it as? JsonObject)?.takeIf { d -> "rotation" in d }?.int("rotation") }?.firstOrNull() ?: 0
            val h = v?.int("height") ?: 0
            val w = v?.let { (it.int("width") * (ratio(it.str("sample_aspect_ratio"), ':') ?: 1.0)).toInt() } ?: 0
            val sideways = Math.floorMod(turn, 180) == 90
            val seconds = o.obj("format")?.str("duration")?.toDoubleOrNull() ?: v?.str("duration")?.toDoubleOrNull() ?: 0.0
            return FfmpegPlan.Source(
                format, v?.int("index"), a?.int("index"), if (sideways) h else w, if (sideways) w else h, (seconds * 1000).toLong(),
                v?.let { ratio(it.str("avg_frame_rate"), '/') ?: ratio(it.str("r_frame_rate"), '/') } ?: 30.0,
                v?.str("color_transfer") in setOf("smpte2084", "arib-std-b67"),
            )
        }
    }
}

/**
 * 🧰 The ffmpegs this PC has, in the order ROADMAP-5 §9.4 gives: the one the owner chose, one on
 * `PATH` (both for public work only), then VB Desk's own copy, the only one private work may use.
 * What each can do is kept in `media.json` and checked again when the program, its version or its
 * SHA-256 changes. Everything here is file and process work: never on the window's thread.
 */
class FfmpegTools(
    /** `%LOCALAPPDATA%\VB Desk`. */
    private val dir: Path,
    private val pin: FfmpegDownload.Pin? = FfmpegDownload.PIN,
    private val path: String? = System.getenv("PATH"),
    private val launcher: Ffmpeg.Launcher = Ffmpeg.Launcher.Real,
    private val suffix: String = if (app.videobrowser.desk.DeskFiles.isWindows) ".exe" else "",
) {
    /** A working ffmpeg and what it can do. */
    class Found(val ffmpeg: Ffmpeg, val can: Ffmpeg.Abilities)

    private val file = dir.resolve("media.json")
    private val checked = HashMap<String, Ffmpeg.Abilities?>()

    /** The ffmpeg the owner chose (its folder or `ffmpeg.exe` itself); empty for none. */
    @get:Synchronized val chosen: String get() = read()?.str("chosen").orEmpty()

    @Synchronized fun choose(program: String) { write(J.obj("chosen" to program, "probed" to (read()?.obj("probed") ?: JsonObject(emptyMap())))) }

    /** Whether VB Desk may offer to fetch its own copy: only a VB Desk that knows exactly which. */
    val canDownload: Boolean get() = pin != null

    /** The first ffmpeg that works, for [private] work or any; null when there is none. */
    @Synchronized fun find(private: Boolean): Found? {
        val own = pin?.let { p ->
            val d = dir.resolve("tools").resolve("ffmpeg-${p.version}")
            tool(d.resolve("ffmpeg$suffix"), Ffmpeg.Hashes(p.ffmpegSha256, p.ffprobeSha256))
        }
        val outside = if (private) emptyList() else listOfNotNull(chosen.takeIf { it.isNotEmpty() }?.let(::program)) +
            path.orEmpty().split(java.io.File.pathSeparatorChar).filter { it.isNotBlank() }.mapNotNull { program(it) }
        for (f in outside.mapNotNull { tool(it, null) } + listOfNotNull(own)) {
            val can = abilities(f) ?: continue
            return Found(f, can)
        }
        return null
    }

    private fun program(place: String): Path? = runCatching {
        val p = Path.of(place)
        // A relative entry on PATH could be any folder VB Desk happens to start in.
        if (!p.isAbsolute) null else (if (Files.isDirectory(p)) p.resolve("ffmpeg$suffix") else p).takeIf(Files::isRegularFile)
    }.getOrNull()

    private fun tool(exe: Path, own: Ffmpeg.Hashes?): Ffmpeg? {
        val probe = exe.resolveSibling("ffprobe$suffix")
        return if (Files.isRegularFile(exe) && Files.isRegularFile(probe)) Ffmpeg(exe, probe, own, launcher) else null
    }

    private fun abilities(f: Ffmpeg): Ffmpeg.Abilities? {
        val sha = runCatching { Ffmpeg.sha256(f.exe) }.getOrNull() ?: return null
        val key = "${f.exe}|$sha"
        if (key in checked) return checked[key]
        val old = read()?.obj("probed")?.takeIf { it.str("path") == f.exe.toString() && it.str("sha256") == sha }?.let(::parse)
        val can = old ?: f.probe()
        checked[key] = can
        if (can != null && old == null) write(J.obj("chosen" to chosen, "probed" to J.obj(
            "path" to f.exe.toString(), "sha256" to sha, "version" to can.version,
            "h264" to can.h264.map { it.name }, "hevc" to can.hevc.map { it.name }, "d3d11va" to can.d3d11va,
        )))
        return can
    }

    private fun parse(o: JsonObject): Ffmpeg.Abilities? {
        fun list(k: String) = with(J) { o.strings(k) }.mapNotNull { n -> FfmpegPlan.Encoder.entries.firstOrNull { it.name == n } }
        val v = o.int("version")
        return if (v < Ffmpeg.MIN_VERSION || list("h264").isEmpty()) null else Ffmpeg.Abilities(v, list("h264"), list("hevc"), with(J) { o.bool("d3d11va") })
    }

    /** The card or its driver changed: everything is tried again at the next [find]. */
    @Synchronized fun again() { checked.clear(); write(J.obj("chosen" to chosen)) }

    private fun read(): JsonObject? = runCatching { J.parse(Files.readString(file)) }.getOrNull()
    private fun write(o: JsonObject) { runCatching { app.videobrowser.desk.DeskFiles.writePrivate(file, o.toString().toByteArray()) } }
}
