package app.videobrowser.player.ui

import java.security.MessageDigest

/**
 * 📁 The sort order chosen inside a folder, for that folder only; one without its own follows the
 * library's. Kept as text, each folder as a hash of its name (a private folder's name isn't written
 * into the settings), the private area's apart from ordinary folders of the same name, and the 🎭 decoy's from both.
 */
object FolderSort {
    /** The library's [filter] as a folder to keep an order for, or null when it isn't a folder. */
    fun key(filter: String, private: Boolean, decoy: Boolean = false): String? {
        if (!filter.startsWith("folder:") && !filter.startsWith("vaultfolder:")) return null
        val digest = MessageDigest.getInstance("SHA-256").digest("${if (decoy) "decoy" else if (private) "private" else "public"}|$filter".toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun get(text: String, key: String): String? = decode(text)[key]

    /** [text] with [key]'s order set to [sort], or forgotten when null. */
    fun set(text: String, key: String, sort: String?): String {
        val all = LinkedHashMap(decode(text))
        if (sort == null) all.remove(key) else all[key] = sort
        return all.entries.joinToString(";") { "${it.key}=${it.value}" }
    }

    /** The private folder [from] is called [to] now: its order follows, unless [to] has one already. Null: [from] is gone. */
    fun vaultFolderMoved(text: String, from: String, to: String?, decoy: Boolean = false): String {
        if (from == to) return text
        val old = key("vaultfolder:$from", private = true, decoy)!!
        val sort = get(text, old) ?: return text
        val left = set(text, old, null)
        val new = to?.let { key("vaultfolder:$it", private = true, decoy)!! } ?: return left
        return if (get(left, new) != null) left else set(left, new, sort)
    }

    private fun decode(text: String): Map<String, String> = text.split(';').mapNotNull { p ->
        val kv = p.split('=')
        if (kv.size == 2 && kv.all { it.isNotEmpty() }) kv[0] to kv[1] else null
    }.toMap()
}
