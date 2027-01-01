package app.videobrowser.desk.media

import java.io.IOException
import java.io.InputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.zip.ZipInputStream

/**
 * ⬇ **Get ffmpeg (once)** (ROADMAP-5 §9.4): one fixed release, from one fixed address, only when
 * the owner asks. Its size and SHA-256 are written in VB Desk ([PIN]) and checked before anything
 * is unpacked; then only `ffmpeg.exe` and `ffprobe.exe` are kept, each checked too. A mismatch
 * deletes everything.
 *
 * The request is a plain GET: no cookies, no sign-in, Java's own `User-Agent`, nothing about the
 * owner, the PC or the phone. At most [MAX_REDIRECTS] redirects, over HTTPS, to the pin's hosts only.
 */
class FfmpegDownload(
    /** `%LOCALAPPDATA%\VB Desk`; the copy goes to `tools\ffmpeg-<version>\`. */
    private val dir: Path,
    private val pin: Pin,
    /** Whether an address may be asked (the tests' own server is plain http on this machine). */
    private val allowed: (URI) -> Boolean = { it.scheme == "https" && it.host in pin.hosts && it.port in setOf(-1, 443) && it.userInfo == null },
) {
    /** Exactly one build: where it is, what it must be, and what it must hold. */
    data class Pin(
        val version: String,
        /** A `.zip` of a numbered release (never a nightly build: those links end). */
        val url: String,
        val size: Long,
        val sha256: String,
        /** The two programs inside it, checked again before every private use. */
        val ffmpegSha256: String,
        val ffprobeSha256: String,
        /** The only hosts it may come from (the release's own, and where that one sends to). */
        val hosts: Set<String> = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"),
        /** ffmpeg is GPL software: the licence shown next to the button. */
        val licence: String = "https://www.ffmpeg.org/legal.html",
    )

    /** It couldn't be fetched or isn't the build it should be. Nothing of it is kept. */
    class Failed(message: String) : IOException(message)

    /**
     * Fetches, checks and unpacks it; gives the folder. [progress]: bytes so far; [cancelled] stops
     * it (then, as after any failure, nothing is left behind). File and network work.
     */
    fun get(progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): Path {
        val tools = dir.resolve("tools")
        Files.createDirectories(tools)
        val work = Files.createTempDirectory(tools, ".ffmpeg")
        try {
            val zip = work.resolve("ffmpeg.zip")
            fetch(zip, progress, cancelled)
            unpack(zip, work)
            Files.delete(zip)
            val target = tools.resolve("ffmpeg-${pin.version}")
            wipe(target)
            Files.move(work, target, StandardCopyOption.ATOMIC_MOVE)
            return target
        } catch (e: Failed) { throw e } catch (e: IOException) {
            throw Failed("ffmpeg couldn't be fetched. Check the internet connection and the free space, then try again.")
        } finally { wipe(work) }
    }

    private fun fetch(to: Path, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(20))
            .proxy(ProxySelector.getDefault() ?: HttpClient.Builder.NO_PROXY).build()
        var at = URI.create(pin.url)
        var redirects = 0
        while (true) {
            if (!allowed(at)) throw Failed("ffmpeg's address led somewhere unexpected. Nothing was kept.")
            val r = http.send(HttpRequest.newBuilder(at).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            r.body().use { body ->
                when (r.statusCode()) {
                    200 -> return save(body, to, progress, cancelled)
                    301, 302, 303, 307, 308 -> {
                        if (++redirects > MAX_REDIRECTS) throw Failed("ffmpeg's address led somewhere unexpected. Nothing was kept.")
                        at = runCatching { at.resolve(r.headers().firstValue("Location").get()) }.getOrElse { throw IOException("No address") }
                    }
                    else -> throw IOException("Status ${r.statusCode()}")
                }
            }
        }
    }

    private fun save(body: InputStream, to: Path, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        Files.newOutputStream(to).use { out ->
            val b = ByteArray(256 * 1024)
            while (true) {
                if (cancelled()) throw Failed("Stopped. Nothing was kept.")
                val r = body.read(b)
                if (r < 0) break
                n += r
                if (n > pin.size) throw Failed(WRONG)
                md.update(b, 0, r)
                out.write(b, 0, r)
                progress(n)
            }
        }
        if (n != pin.size || !hex(md).equals(pin.sha256, true)) throw Failed(WRONG)
    }

    /** Only the two programs, whatever folder of the zip they're in; their own names, never the zip's paths. */
    private fun unpack(zip: Path, into: Path) {
        val want = mapOf("ffmpeg.exe" to pin.ffmpegSha256, "ffprobe.exe" to pin.ffprobeSha256)
        val got = HashSet<String>()
        ZipInputStream(Files.newInputStream(zip).buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.replace('\\', '/').substringAfterLast('/')
                val sha = want[name] ?: continue
                if (e.isDirectory || !got.add(name)) throw Failed(WRONG)
                val f = into.resolve(name)
                Files.copy(z, f)
                if (!Ffmpeg.sha256(f).equals(sha, true)) throw Failed(WRONG)
            }
        }
        if (got != want.keys) throw Failed(WRONG)
    }

    companion object {
        /**
         * The build VB Desk fetches. **Null: not chosen yet**, so VB Desk never offers the download
         * (§9.4): whoever sets it MUST fetch that build once, run it on Windows, see `h264_nvenc`,
         * `h264_qsv` and `h264_amf` in its list, and write down the values it really has.
         */
        val PIN: Pin? = null

        const val MAX_REDIRECTS = 2
        private const val WRONG = "What came isn't the ffmpeg VB Desk expects. Nothing was kept."

        private fun hex(md: MessageDigest) = md.digest().joinToString("") { "%02x".format(it) }

        private fun wipe(d: Path) {
            if (Files.exists(d)) runCatching { Files.walk(d).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } } } }
        }
    }
}
