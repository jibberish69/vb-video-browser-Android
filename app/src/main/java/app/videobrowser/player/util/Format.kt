package app.videobrowser.player.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/** Short, plain formats for the screen. */
object Format {
    /** 1:05, 12:30, 1:02:03 */
    fun dur(ms: Long): String {
        val total = (maxOf(ms, 0L) / 1000)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /**
     * ✏ A time typed in: "2:48.8", "1:02:03.5", "168.8" (seconds), "2:48"; a comma works as the
     * decimal point. Null if it isn't one.
     */
    fun parseTime(text: String): Long? {
        val t = text.trim().replace(',', '.')
        if (t.isEmpty()) return null
        val parts = t.split(':')
        if (parts.size > 3 || parts.any { it.isEmpty() }) return null
        val secs = parts.last().toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() } ?: return null
        val whole = parts.dropLast(1).map { p -> p.toLongOrNull()?.takeIf { it >= 0 } ?: return null }
        // After the first part, minutes and seconds go up to 59.
        if (whole.isNotEmpty() && secs >= 60) return null
        if (whole.size == 2 && whole[1] >= 60) return null
        val total = whole.fold(0.0) { acc, v -> acc * 60 + v } * 60 + secs
        return Math.round(total * 1000)
    }

    /** 1:05.3, for clip marks where tenths matter. */
    /** To the hundredth: "1:23.45" (stepping frame by frame). */
    fun hundredths(ms: Long): String = dur(ms) + "." + String.format(java.util.Locale.US, "%02d", (maxOf(ms, 0L) % 1000) / 10)

    fun precise(ms: Long): String {
        val tenths = (maxOf(ms, 0L) % 1000) / 100
        return dur(ms) + "." + tenths
    }

    /** Editable time: keep every millisecond while omitting unneeded trailing zeroes. */
    fun exact(ms: Long): String {
        val fraction = String.format(Locale.US, "%03d", maxOf(ms, 0L) % 1000).trimEnd('0').ifEmpty { "0" }
        return dur(ms) + "." + fraction
    }

    /** "+30 s", "−10 s", "+1 min 30 s" */
    fun jump(seconds: Int): String {
        val sign = if (seconds < 0) "−" else "+"
        val a = abs(seconds)
        return when {
            a >= 60 && a % 60 == 0 -> "$sign${a / 60} min"
            a >= 60 -> "$sign${a / 60} min ${a % 60} s"
            else -> "$sign$a s"
        }
    }

    /** A clip as it's listed: its name if it has one, else its times. */
    fun clipTitle(c: app.videobrowser.player.data.Clip): String = c.name.ifBlank { "${precise(c.start)}–${precise(c.end)}" }

    fun size(bytes: Long): String {
        if (bytes < 0) return ""
        val kb = 1024.0
        return when {
            bytes >= kb * kb * kb -> String.format(Locale.US, "%.1f GB", bytes / (kb * kb * kb))
            bytes >= kb * kb -> String.format(Locale.US, "%.0f MB", bytes / (kb * kb))
            else -> String.format(Locale.US, "%.0f KB", bytes / kb)
        }
    }

    /** "1080p" from the shorter side, the way Video Browser shows it. */
    fun res(width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return ""
        val p = min(width, height)
        return when {
            p >= 2000 -> "4K"
            else -> "${p}p"
        }
    }

    fun date(epochMs: Long): String {
        if (epochMs <= 0) return ""
        return SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(epochMs))
    }

    /** "2×", "1.5×", "0.25×" */
    fun speed(s: Float): String {
        val r = Math.round(s * 100) / 100f
        return (if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()) + "×"
    }

    /** A subtitle shift: "In step", "+0.5 s (later)", "−1.2 s (earlier)". */
    fun shift(ms: Long): String = when {
        ms == 0L -> "In step"
        ms > 0 -> String.format(java.util.Locale.US, "+%.1f s (later)", ms / 1000.0)
        else -> String.format(java.util.Locale.US, "−%.1f s (earlier)", -ms / 1000.0)
    }

    fun stars(n: Int): String = if (n <= 0) "" else "★".repeat(n.coerceAtMost(5))
}
