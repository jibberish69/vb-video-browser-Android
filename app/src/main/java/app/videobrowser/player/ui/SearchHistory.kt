package app.videobrowser.player.ui

/**
 * 🔍 Recent searches in the library, plain to test. The search box is also where the private
 * area's PIN is typed, so nothing made only of digits is ever kept, nor anything from the private
 * area or while watch history is off (the caller checks those).
 */
object SearchHistory {
    /** How many are kept, the newest first. */
    const val MAX = 8

    /** Whether [query] may be kept: two characters or more, and not only digits (a PIN, or part of one). */
    fun keepable(query: String): Boolean {
        val q = query.trim()
        return q.length >= 2 && !q.all { it.isDigit() || it.isWhitespace() }
    }

    /** [history] with [query] first, once (whatever its case), at most [MAX]. */
    fun add(history: List<String>, query: String): List<String> {
        val q = query.trim()
        if (!keepable(q)) return history
        return (listOf(q) + history.filter { !it.equals(q, ignoreCase = true) }).take(MAX)
    }

    fun encode(history: List<String>): String = history.joinToString("\n")

    fun decode(text: String?): List<String> = text.orEmpty().split('\n').map { it.trim() }.filter { keepable(it) }.take(MAX)
}
