package app.videobrowser.player.data

/**
 * 🎭 What a decoy session keeps (ROADMAP-5 §0.4 rule 2): every entry of the private area's menu is
 * there under the decoy PIN too, and what it is used for there lives here, in memory only, for that
 * one session. A key made on the PC-vault screen, a folder added, a rule typed: kept while the decoy
 * session is open, dropped when it locks, never written anywhere and never read under REAL.
 *
 * Each kind of thing has its own [Slot], declared by whoever uses it (`PcVaultActivity` keeps the
 * decoy vault key in one). Outside a decoy session a slot reads as new and keeps nothing.
 */
object DecoyMemory {
    /**
     * One kind of thing kept for the session. [fresh] makes its empty value (what a REAL private
     * area with nothing in it would show); [drop] runs on a value as it is let go (zero a key).
     */
    class Slot<T : Any>(val name: String, val fresh: () -> T, val drop: (T) -> Unit = {})

    private val values = HashMap<Slot<*>, Any>()

    /** Told on every lock; a PIN change without locking leaves the session (and what it keeps) as it is. */
    private val onLock: (LockCause) -> Unit = { cause -> if (cause != LockCause.PIN_CHANGED) clear() }

    init { Privacy.lockHooks += onLock }

    /**
     * Open with the decoy PIN now. Reading [Privacy.unlocked] may lock (the lock timer), which clears
     * this. The lock hook is put back first if something emptied the list of hooks, so a value kept
     * from here on is always let go at the next lock.
     */
    private fun inSession(): Boolean {
        if (onLock !in Privacy.lockHooks) Privacy.lockHooks.addIfAbsent(onLock)
        return Privacy.unlocked && Privacy.decoy
    }

    /** The slot's value for this decoy session, made on first use; a fresh one (kept nowhere) outside it. */
    fun <T : Any> get(slot: Slot<T>): T {
        if (!inSession()) { clear(); return slot.fresh() }
        synchronized(this) {
            @Suppress("UNCHECKED_CAST")
            return values.getOrPut(slot) { slot.fresh() } as T
        }
    }

    /** Keeps [value] for this decoy session. False, and nothing kept, outside one. */
    fun <T : Any> set(slot: Slot<T>, value: T): Boolean {
        if (!inSession()) { clear(); slot.drop(value); return false }
        val old = synchronized(this) { values.put(slot, value) }
        @Suppress("UNCHECKED_CAST")
        if (old != null && old !== value) runCatching { slot.drop(old as T) }
        return true
    }

    /** Changes the slot's value with [f] and keeps the result; returns what is kept now (outside a decoy session: a fresh value). */
    fun <T : Any> update(slot: Slot<T>, f: (T) -> T): T {
        val next = f(get(slot))
        return if (set(slot, next)) next else slot.fresh()
    }

    /** Whether anything is kept now (for tests). */
    @Synchronized fun isEmpty(): Boolean = values.isEmpty()

    /** Lets everything go (on lock; tests call it too). */
    fun clear() {
        val gone = synchronized(this) { values.entries.map { it.key to it.value }.also { values.clear() } }
        for ((slot, value) in gone) {
            @Suppress("UNCHECKED_CAST")
            runCatching { (slot as Slot<Any>).drop(value) }
        }
    }
}
