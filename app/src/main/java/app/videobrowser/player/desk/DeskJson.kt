package app.videobrowser.player.desk

import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A route's JSON body read as a stream, strictly: valid UTF-8, one object, no name twice, nothing
 * after it. A number comes as its text ([Num]), so "1.0" or "1e3" is never taken for a whole one.
 */
internal object DeskJson {
    class Num(val text: String) {
        fun int(): Int? = if (INT.matches(text)) text.toIntOrNull() else null
    }

    private val INT = Regex("-?(0|[1-9][0-9]*)")
    private const val MAX_DEPTH = 6

    /** Null for anything else. */
    fun read(body: InputStream): Map<String, Any?>? = runCatching {
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val r = JsonReader(InputStreamReader(body, dec))
        r.isLenient = false
        @Suppress("UNCHECKED_CAST")
        val top = value(r, 0) as? Map<String, Any?>
        top.takeIf { r.peek() == JsonToken.END_DOCUMENT }
    }.getOrNull()

    private fun value(r: JsonReader, depth: Int): Any? {
        require(depth <= MAX_DEPTH)
        return when (r.peek()) {
            JsonToken.BEGIN_OBJECT -> LinkedHashMap<String, Any?>().also { m ->
                r.beginObject()
                while (r.hasNext()) { val k = r.nextName(); require(!m.containsKey(k)); m[k] = value(r, depth + 1) }
                r.endObject()
            }
            JsonToken.BEGIN_ARRAY -> ArrayList<Any?>().also { l ->
                r.beginArray()
                while (r.hasNext()) l += value(r, depth + 1)
                r.endArray()
            }
            JsonToken.STRING -> r.nextString()
            JsonToken.NUMBER -> Num(r.nextString())
            JsonToken.BOOLEAN -> r.nextBoolean()
            JsonToken.NULL -> { r.nextNull(); null }
            else -> throw IllegalArgumentException("not a value")
        }
    }

    /** `area`: true for private, false for public; null: neither. */
    fun private(m: Map<String, Any?>): Boolean? = when (m["area"]) { "public" -> false; "private" -> true; else -> null }
}

/** The phone's main thread, as the desk's routes use it. */
internal object DeskMain {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** How long a request waits for the main thread. */
    const val WAIT_MS = 8_000L

    fun post(delayMs: Long = 0, task: () -> Unit) { main.postDelayed(task, delayMs) }

    /** What [task] gives on the main thread; null when that is too busy, and then [task] never runs later. */
    fun <T : Any> run(task: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return task()
        val taken = AtomicBoolean(false)
        val done = CountDownLatch(1)
        var out: T? = null
        var failed: Throwable? = null
        main.post { if (taken.compareAndSet(false, true)) { try { out = task() } catch (e: Exception) { failed = e } finally { done.countDown() } } }
        if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
            if (taken.compareAndSet(false, true)) return null
            // Under way already: its answer is worth the wait.
            done.await()
        }
        failed?.let { throw it }
        return out
    }
}
