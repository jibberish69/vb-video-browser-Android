package app.videobrowser.desk.render

import app.videobrowser.desk.media.Ffmpeg
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.edits.CaptionResolver
import app.videobrowser.player.edits.CaptionSchedule
import app.videobrowser.player.edits.EditRenderPlan
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import app.videobrowser.player.player.LookMath
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 🎞 A render as ffmpeg runs it (ROADMAP-5 §9.3): the phone's own timeline ([EditRenderPlan],
 * [CaptionResolver]) as a filter graph, a captions document (ASS), and the inputs it reads.
 *
 * Every time, every caption and the title are in [graph] and [captions], which `LoopbackProxy`
 * serves from memory; [args] holds fixed words, plain numbers about the output, and loopback links
 * only. No name, mid, cut or caption ever reaches the command line (§1.8, §9.5).
 *
 * Pictures are counted on one grid of frames and sound on one grid of samples from the start of
 * the video, so many parts one after another don't drift from the captions.
 */
class FfmpegPlan private constructor(
    /** What to read, in ffmpeg's input order: the parts, then the music. */
    val inputs: List<Input>,
    private val graphOf: (seeking: Boolean, captionsLink: String?) -> String,
    /** The ASS document, or null when nothing is written on the picture. */
    val captions: String?,
    val width: Int,
    val height: Int,
    val fps: Fps,
    val totalUs: Long,
    val quality: Int,
    val keepLocation: Boolean,
) {
    /**
     * The filter graph, given the link to [captions] (needed only when there are some). With
     * [seeking], each input's reading starts at its [Input.seekMs] (the links' [Links.seeks]).
     */
    fun graph(captionsLink: String?, seeking: Boolean): String = graphOf(seeking, captionsLink)

    /** One input: [part] is its place among the parts (-1: the music); reading starts at [seekMs]. */
    class Input(val part: Int, val format: String, val seekMs: Long, val loop: Boolean = false)

    /** A file as `ffprobe` found it: its demuxer, the streams chosen, and its picture as shown (its own turn applied). */
    data class Source(
        val format: String,
        val video: Int?,
        val audio: Int?,
        val width: Int = 0,
        val height: Int = 0,
        val durationMs: Long = 0,
        val rate: Double = 30.0,
        /** HLG or PQ: turning it into normal video needs tone mapping, which this render doesn't do (§15). */
        val hdr: Boolean = false,
    )

    /** The edit's music: its file, and how loud. */
    class Music(val source: Source, val volume: Float)

    data class Fps(val num: Int, val den: Int) {
        fun frame(us: Long): Long = Math.floorDiv(2 * us * num + den * 1_000_000L, 2 * den * 1_000_000L)
        fun seconds(frames: Long): String = sec(frames * den * 1_000_000 / num)
        override fun toString() = "$num/$den"
    }

    /** Which picture coder: the PC's graphics card, or the processor. */
    enum class Encoder(val h264: String, val hevc: String, val said: String) {
        NVENC("h264_nvenc", "hevc_nvenc", "your NVIDIA graphics card"),
        QSV("h264_qsv", "hevc_qsv", "your Intel graphics"),
        AMF("h264_amf", "hevc_amf", "your AMD graphics card"),
        CPU("libx264", "libx265", "the processor");

        val gpu: Boolean get() = this != CPU

        /** Its fixed settings for [quality]; [ExportPlan.STANDARD] is ROADMAP-5 §9.3's. */
        fun args(quality: Int, hevc: Boolean): List<String> {
            val i = when (quality) { ExportPlan.SMALL -> 0; ExportPlan.HIGH -> 2; ExportPlan.SOURCE -> 3; else -> 1 }
            fun pick(vararg q: Int) = q[i].toString()
            return listOf("-c:v", if (hevc) this.hevc else h264) + when (this) {
                NVENC -> listOf("-preset", "p5", "-cq", pick(28, 23, 19, 17))
                QSV -> listOf("-global_quality", pick(28, 23, 19, 17))
                AMF -> pick(27, 22, 19, 17).let { listOf("-quality", "balanced", "-rc", "cqp", "-qp_i", it, "-qp_p", it) }
                CPU -> listOf("-crf", pick(25, 20, 18, 16), "-preset", "medium")
            }
        }
    }

    /** Where the MP4 goes: a pipe VB Desk seals as it comes, or a plain file VB Desk opened. */
    enum class Out {
        /** Fragmented MP4 to a pipe: a private render, never on disk unsealed (§9.3). */
        PIPE,
        /**
         * An ordinary MP4 to the file VB Desk opened as ffmpeg's standard output (ffmpeg's `fd:`
         * can go back and fill in the sizes): a public render. ffmpeg never learns its name.
         */
        FILE,
    }

    /** The links a run needs, from `LoopbackProxy`: [inputs] and [seeks] go with the plan's inputs. */
    class Links(val inputs: List<String>, val seeks: List<String?>, val graph: String)

    /** What starts reading at [Input.seekMs], as the document its link serves. */
    fun seekText(i: Input): String = sec(i.seekMs * 1000)

    /** ffmpeg's arguments (without the program), for [major]'s way of taking a graph. */
    fun args(links: Links, major: Int, encoder: Encoder, out: Out, hevc: Boolean = false, hwaccel: String? = null): List<String> {
        require(links.inputs.size == inputs.size && links.seeks.size == inputs.size)
        val a = ArrayList<String>()
        a += listOf("-hide_banner", "-nostdin", "-nostats", "-loglevel", "error", "-progress", "pipe:2")
        inputs.forEachIndexed { i, input ->
            if (hwaccel != null && input.part >= 0) a += listOf("-hwaccel", hwaccel)
            if (inputs.size > MANY_INPUTS) a += listOf("-threads", "2")
            a += Ffmpeg.INPUT_LIMITS
            if (input.loop) a += listOf("-stream_loop", "-1")
            links.seeks[i]?.let { a += listOf("-/ss", it) }
            a += listOf("-f", input.format, "-i", links.inputs[i])
        }
        a += listOf(if (major >= 7) "-/filter_complex" else "-filter_complex_script", links.graph)
        a += listOf("-map", "[v]", "-map", "[a]")
        // Nothing of the sources but the picture and the sound chosen: no place, no DJI data streams (§6.7).
        a += listOf("-map_metadata", if (keepLocation) "0:g" else "-1", "-map_chapters", "-1", "-dn", "-sn")
        a += encoder.args(quality, hevc)
        if (hevc) a += listOf("-tag:v", "hvc1")
        a += listOf("-g", ((2.0 * fps.num / fps.den).roundToInt()).toString(), "-c:a", "aac", "-b:a", "192k")
        a += when (out) {
            Out.PIPE -> listOf("-f", "mp4", "-movflags", "+frag_keyframe+empty_moov+default_base_moof", "pipe:1")
            Out.FILE -> listOf("-f", "mp4", "-fd", "1", "fd:")
        }
        return a
    }

    /** An edit that can't be made here, with why (shown as it is: it names no video). */
    class Refused(message: String) : IllegalArgumentException(message)

    companion object {
        /** Whether ffmpeg [major] can be told where to start reading without the time on its command line (`-/ss <link>`). */
        fun seeks(major: Int): Boolean = major >= 7

        /** More parts than this would keep too many decoders and files open at once. */
        const val MAX_PARTS = 24
        private const val MANY_INPUTS = 6
        private const val RATE = 48_000
        /** Reading starts this long before a part, so its first pictures decode whole. */
        private const val LEAD_MS = 2_000L
        /** A part this much past the file's stated end plays to the end (as on the phone). */
        private const val SLACK_MS = 1_000L
        private const val AFORMAT = "aformat=sample_fmts=fltp:sample_rates=$RATE:channel_layouts=stereo"

        /**
         * [edit] with [sources] and [looks] for its parts, in their order. A part past its file's
         * end ends there, as on the phone. Throws [Refused] when it can't be made.
         */
        fun edit(
            edit: Edit, sources: List<Source>, looks: List<Look>, options: JobOptions,
            music: Music? = null, keepLocation: Boolean = false,
        ): FfmpegPlan {
            check(edit.parts, sources, looks)
            val plan = try { EditRenderPlan.compile(fit(edit, sources)) } catch (e: IllegalArgumentException) {
                if (e is Refused) throw e
                throw Refused("This edit's times don't add up. Open it on the phone and save it again.")
            }
            val schedule = try { CaptionResolver.compile(plan) } catch (e: IllegalArgumentException) {
                throw Refused("A caption in this edit can't be read. Open the edit on the phone and save it again.")
            }
            val shown = LookMath.shownSize(sources[0].width, sources[0].height, looks[0])
            val (w, h) = options.outputSize(shown.first, shown.second)
            val fps = rate(sources.mapIndexed { i, s -> s.rate * edit.parts[i].speed })
            val captions = ass(schedule, edit.layers.title, w, h)
            val parts = plan.edit.parts
            val inputs = parts.mapIndexed { i, p -> Input(i, sources[i].format, (p.start - LEAD_MS).coerceAtLeast(0)) } +
                listOfNotNull(music?.let { Input(-1, it.source.format, 0, loop = true) })

            fun graph(seeking: Boolean, captionsLink: String?): String {
                val g = ArrayList<String>()
                val frames = plan.spans.map { fps.frame(it.startUs) to fps.frame(it.endUs) }
                val samples = plan.spans.map { sample(it.startUs) to sample(it.endUs) }
                plan.spans.forEachIndexed { i, span ->
                    val p = span.part
                    val off = if (seeking) inputs[i].seekMs else 0
                    val n = (frames[i].second - frames[i].first).coerceAtLeast(1)
                    val count = samples[i].second - samples[i].first
                    // 🌗 Through black: half of the fade on each side of a cut (EditPlan.fadeLevel).
                    val half = if (edit.blend || edit.fadeMs <= 0 || parts.size < 2) 0 else minOf(edit.fadeMs * 500, span.durationUs / 2)
                    val fades = listOfNotNull(
                        "t=in:st=0:d=${sec(half)}".takeIf { half > 0 && i > 0 },
                        "t=out:st=${sec(span.durationUs - half)}:d=${sec(half)}".takeIf { half > 0 && i < parts.lastIndex },
                    )
                    val zoom = p.zoom?.takeIf { it.isZoomed }?.let {
                        val c = ExportPlan.crop(it)
                        "crop=w=iw*${num((c[1] - c[0]) / 2)}:h=ih*${num((c[3] - c[2]) / 2)}:x=iw*${num((c[0] + 1) / 2)}:y=ih*${num((1 - c[3]) / 2)}"
                    }
                    g += "[$i:${sources[i].video}]" + (
                        listOf("trim=start=${sec((p.start - off) * 1000)}:end=${sec((p.end - off) * 1000)}", "setpts=(PTS-${sec((p.start - off) * 1000)}/TB)/${num(p.speed)}") +
                            look(looks[i]) + listOfNotNull(zoom) + fitted(w, h) +
                            listOf("fps=fps=$fps:start_time=0", "tpad=stop_mode=clone:stop=$n", "trim=end_frame=$n") + fades.map { "fade=$it" }
                        ).joinToString(",") + "[v$i]"
                    g += sound(i, sources[i].audio, p, off, count, fades) + "[a$i]"
                }
                g += join("v", parts.size, { i -> frames[i - 1].second - frames[i].first },
                    blend = { i, n -> "xfade=transition=fade:duration=${fps.seconds(n)}:offset=${fps.seconds(frames[i].first)}" },
                    cut = "concat=n=2:v=1:a=0,fps=fps=$fps", all = "concat=n=${parts.size}:v=1:a=0")
                g += join("a", parts.size, { i -> samples[i - 1].second - samples[i].first },
                    blend = { _, n -> "acrossfade=ns=$n:c1=tri:c2=tri" }, cut = "concat=n=2:v=0:a=1", all = "concat=n=${parts.size}:v=0:a=1")
                if (music != null) {
                    val total = sample(plan.totalUs)
                    g += "[${parts.size}:${music.source.audio}]aresample=$RATE:async=1:first_pts=0,$AFORMAT,volume=${num(music.volume)},apad=whole_len=$total,atrim=end_sample=$total,asetpts=N/SR/TB[mu]"
                    g += "[aj][mu]amix=inputs=2:duration=first:normalize=0[a]"
                } else g += "[aj]anull[a]"
                g += "[vj]" + listOfNotNull(captionsLink?.takeIf { captions != null }?.let(::subtitles), "format=yuv420p").joinToString(",") + "[v]"
                return g.joinToString(";\n")
            }
            return FfmpegPlan(inputs, ::graph, captions, w, h, fps, plan.totalUs, options.quality, keepLocation)
        }

        /** 🧩 2 to 4 videos side by side, each from its part's start, with the sound of part [sound] (`GridMaker`). */
        fun grid(parts: List<EditPart>, sources: List<Source>, looks: List<Look>, sound: Int, options: JobOptions): FfmpegPlan {
            if (parts.size !in 2..4 || sound !in parts.indices) throw Refused("A grid takes 2 to 4 videos.")
            check(parts, sources, looks)
            val lengthMs = parts.indices.minOf { i -> minOf(parts[i].end, sources[i].durationMs.takeIf { it > 0 } ?: parts[i].end) - parts[i].start }
            if (lengthMs < 200) throw Refused("A video in this grid ends before it starts.")
            val totalUs = lengthMs * 1000
            val (cols, rows) = ExportPlan.gridLayout(parts.size)
            val (cw, ch) = ExportPlan.gridCell(parts.indices.all { i -> LookMath.shownSize(sources[i].width, sources[i].height, looks[i]).let { (w, h) -> h > w } })
            val fps = rate(sources.map { it.rate })
            val inputs = parts.mapIndexed { i, p -> Input(i, sources[i].format, (p.start - LEAD_MS).coerceAtLeast(0)) }
            fun graph(seeking: Boolean): String {
                val g = ArrayList<String>()
                val n = fps.frame(totalUs)
                parts.forEachIndexed { i, p ->
                    val from = sec((p.start - if (seeking) inputs[i].seekMs else 0) * 1000)
                    g += "[$i:${sources[i].video}]" + (listOf("trim=start=$from", "setpts=PTS-$from/TB") + look(looks[i]) + fitted(cw, ch) +
                        listOf("fps=fps=$fps:start_time=0", "tpad=stop_mode=clone:stop=$n", "trim=end_frame=$n")).joinToString(",") + "[v$i]"
                }
                val places = parts.indices.joinToString("|") { "${it % cols * cw}_${it / cols * ch}" }
                g += parts.indices.joinToString("") { "[v$it]" } + "xstack=inputs=${parts.size}:layout=$places:fill=black,format=yuv420p[v]"
                g += sound(sound, sources[sound].audio, parts[sound].copy(end = parts[sound].start + lengthMs, speed = 1f), if (seeking) inputs[sound].seekMs else 0, sample(totalUs), emptyList()) + "[a]"
                return g.joinToString(";\n")
            }
            return FfmpegPlan(inputs, { seeking, _ -> graph(seeking) }, null, cols * cw, rows * ch, fps, totalUs, options.quality, false)
        }

        private fun check(parts: List<EditPart>, sources: List<Source>, looks: List<Look>) {
            if (parts.isEmpty()) throw Refused("There is nothing in this edit.")
            if (parts.size > MAX_PARTS) throw Refused("This edit has more than $MAX_PARTS parts. Save it on the phone.")
            require(sources.size == parts.size && looks.size == parts.size)
            if (sources.any { it.video == null || it.width <= 0 || it.height <= 0 }) throw Refused("A video in it has no picture VB Desk can read.")
        }

        private fun fit(e: Edit, sources: List<Source>): Edit = e.copy(parts = e.parts.mapIndexed { i, p ->
            val length = sources[i].durationMs
            if (length <= 0 || p.end <= length + SLACK_MS) return@mapIndexed p
            if (length - p.start < 200) throw Refused("Part ${i + 1} starts after its video ends. Set that part earlier, then try again.")
            p.copy(end = length)
        })

        private fun sample(us: Long): Long = Math.floorDiv(us * RATE + 500_000, 1_000_000L)

        /** The usual rate nearest the fastest part's, but never clearly below it (24 to 60 a second). */
        internal fun rate(rates: List<Double>): Fps {
            val most = rates.filter { it.isFinite() && it > 0 }.maxOrNull() ?: 30.0
            return RATES.filter { it.num.toDouble() / it.den >= most * .995 }.minByOrNull { kotlin.math.abs(it.num.toDouble() / it.den - most) } ?: RATES.last()
        }
        private val RATES = listOf(Fps(24000, 1001), Fps(24, 1), Fps(25, 1), Fps(30000, 1001), Fps(30, 1), Fps(48, 1), Fps(50, 1), Fps(60000, 1001), Fps(60, 1))

        /** 🖼 The saved look: square pixels, the forced shape, turned clockwise, then mirrored (`lookEffects`). */
        private fun look(l: Look): List<String> = buildList {
            add("scale=w=max(1\\,iw*sar):h=ih"); add("setsar=1")
            if (l.shape.isNotEmpty() && l.shape != "stretch") LookMath.aspect(1f, l.copy(turn = 0))?.let { add("scale=w=ih*${num(it)}:h=ih"); add("setsar=1") }
            when (Math.floorMod(l.turn, 360)) { 90 -> add("transpose=1"); 180 -> { add("hflip"); add("vflip") }; 270 -> add("transpose=2") }
            if (l.mirror) add("hflip")
        }

        /** Fitted into [w]×[h] with black bars, 8 bits (no H.264 coder on a graphics card takes 10). */
        private fun fitted(w: Int, h: Int) = listOf(
            "scale=w=$w:h=$h:force_original_aspect_ratio=decrease:force_divisible_by=2", "format=yuv420p", "pad=w=$w:h=$h:x=(ow-iw)/2:y=(oh-ih)/2", "setsar=1",
        )

        /** Input [i]'s sound for [p], exactly [count] samples (silence where it has none). */
        private fun sound(i: Int, stream: Int?, p: EditPart, off: Long, count: Long, fades: List<String>): String {
            val chain = if (stream == null) listOf("anullsrc=r=$RATE:cl=stereo", AFORMAT) else buildList {
                val from = sec((p.start - off) * 1000)
                add("atrim=start=$from:end=${sec((p.end - off) * 1000)}"); add("asetpts=PTS-$from/TB")
                add("aresample=$RATE:async=1:first_pts=0"); add(AFORMAT)
                addAll(tempo(p.speed))
                if (p.volume != 1f) add("volume=${num(p.volume)}")
                add("apad=whole_len=$count")
            }
            val end = listOf("atrim=end_sample=$count", "asetpts=N/SR/TB") + (if (stream == null) emptyList() else fades.map { "afade=$it:curve=tri" })
            return (if (stream == null) "" else "[$i:$stream]") + (chain + end).joinToString(",")
        }

        /** `atempo` keeps the pitch between half and twice the speed, so a bigger change is several of them. */
        internal fun tempo(speed: Float): List<String> = buildList {
            var left = speed.toDouble()
            while (left > 2.0) { add("atempo=2"); left /= 2 }
            while (left < 0.5) { add("atempo=0.5"); left *= 2 }
            if (left != 1.0) add("atempo=${String.format(Locale.ROOT, "%.6f", left)}")
        }

        /** The parts `[k0]`, `[k1]`… as one, `[kj]`: cut together, or over [overlap] of each into the next. */
        private fun join(k: String, n: Int, overlap: (Int) -> Long, blend: (Int, Long) -> String, cut: String, all: String): String {
            val none = if (k == "v") "null" else "anull"
            if (n == 1) return "[${k}0]$none[${k}j]"
            if ((1 until n).all { overlap(it) <= 0 }) return (0 until n).joinToString("") { "[$k$it]" } + "$all[${k}j]"
            return (1 until n).joinToString(";\n") { i ->
                val o = overlap(i)
                "[${if (i == 1) "${k}0" else "${k}x${i - 1}"}][$k$i]" + (if (o > 0) blend(i, o) else cut) + "[${if (i == n - 1) "${k}j" else "${k}x$i"}]"
            }
        }

        private fun subtitles(link: String): String {
            require(LINK.matches(link)) { "Not a loopback link" }
            return "subtitles=filename='${link.replace(":", "\\:")}'"
        }
        private val LINK = Regex("^http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_~/-]+$")

        internal fun sec(us: Long): String = String.format(Locale.ROOT, "%d.%06d", us / 1_000_000, us % 1_000_000)
        private fun num(v: Float): String { require(v.isFinite()); return String.format(Locale.ROOT, "%.6f", v) }

        /* ---------- 💬 captions ---------- */

        /**
         * The title (the first 3 seconds, near the top) and the captions (near the bottom, all that
         * are on at once in one block), sized and placed as the phone draws them (`CaptionLayout`,
         * `TimelineText`), on a dark backing. Null when there is nothing to write.
         */
        internal fun ass(schedule: CaptionSchedule, title: String, w: Int, h: Int): String? {
            val total = schedule.plan.totalUs
            val lines = ArrayList<String>()
            if (title.isNotBlank()) lines += line("T", 0, minOf(total, 3_000_000L), shorten(title, w, h, .069, 2))
            val at = (schedule.cues.flatMap { listOf(it.startUs, it.endUs) }).distinct().sorted()
            var from = 0L
            var said = ""
            for (t in at) {
                val now = schedule.activeAt(t).joinToString("\n") { it.text }
                if (now == said) continue
                if (said.isNotEmpty()) lines += line("C", from, t, shorten(said, w, h, .048, 4))
                from = t; said = now
            }
            if (lines.isEmpty()) return null
            val s = minOf(w, h)
            val side = (w * .09).roundToInt()
            fun style(name: String, size: Double, bold: Int, align: Int) =
                "Style: $name,$FONT,${(s * size * LINE).roundToInt()},&H00FFFFFF,&H00FFFFFF,&H47120E0E,&H47120E0E,$bold,0,0,0,100,100,0,0,3,${(s * .014).roundToInt()},0,$align,$side,$side,${(h * .09).roundToInt()},1"
            return "[Script Info]\nScriptType: v4.00+\nPlayResX: $w\nPlayResY: $h\nWrapStyle: 0\nScaledBorderAndShadow: yes\n\n[V4+ Styles]\n" +
                "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                style("T", .069, -1, 8) + "\n" + style("C", .048, 0, 2) + "\n\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" + lines.joinToString("\n") + "\n"
        }

        private const val FONT = "Segoe UI"
        /** An ASS size is the whole line's height; Android's is the letters' em. */
        private const val LINE = 1.2

        private fun line(style: String, fromUs: Long, toUs: Long, text: String) = "Dialogue: 0,${stamp(fromUs)},${stamp(toUs)},$style,,0,0,0,,${escape(text)}"

        private fun stamp(us: Long): String {
            val cs = (us + 5_000) / 10_000
            return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", cs / 360_000, cs / 6_000 % 60, cs / 100 % 60, cs % 100)
        }

        /**
         * Any text as itself: ASS reads `{…}` as commands and `\N`, `\n`, `\h` as breaks, so a brace is
         * escaped, a backslash before one of those is parted from it (an invisible joiner), and line
         * breaks become `\N`. Nothing typed can end the line, start a command or add an event.
         */
        internal fun escape(text: String): String {
            val clean = text.replace("\r\n", "\n").replace('\r', '\n').replace('\u2028', '\n').replace('\u2029', '\n').replace('\u0085', '\n')
            val out = StringBuilder()
            clean.forEachIndexed { i, c ->
                when {
                    c == '\n' -> out.append("\\N")
                    c == '\\' -> { out.append(c); if (clean.getOrNull(i + 1).let { it != null && it in "Nnh{}\n" }) out.append('\u2060') }
                    c == '{' || c == '}' -> out.append('\\').append(c)
                    c.isISOControl() -> out.append(' ')
                    else -> out.append(c)
                }
            }
            return out.toString()
        }

        /** About [max] lines of [text] at [size] of the short side, ending in "…" when there was more (by estimate). */
        internal fun shorten(text: String, w: Int, h: Int, size: Double, max: Int): String {
            val perLine = (w * .82 / (minOf(w, h) * size * .55)).toInt().coerceAtLeast(4)
            var left = max
            val out = StringBuilder()
            for ((i, l) in text.split('\n').withIndex()) {
                if (left <= 0) return out.append('…').toString()
                if (i > 0) out.append('\n')
                if (l.length > perLine * left) {
                    var cut = perLine * left - 1
                    if (l[cut - 1].isHighSurrogate()) cut--
                    return out.append(l, 0, cut).append('…').toString()
                }
                out.append(l)
                left -= ((l.length + perLine - 1) / perLine).coerceAtLeast(1)
            }
            return out.toString()
        }
    }
}
