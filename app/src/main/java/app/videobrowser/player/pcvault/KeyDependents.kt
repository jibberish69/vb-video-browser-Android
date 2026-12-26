package app.videobrowser.player.pcvault

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🔑 What on the PC can only be opened with the vault key on this phone (ROADMAP-5 §16, decision 2).
 * While something is, [VaultKey.set] and [VaultKey.forget] refuse to let that key go: a new key
 * would leave those files locked for good.
 *
 * Whoever keeps such files registers a [Source] when the app starts, and records
 * [VaultKey.generation] with each file. It writes that record inside [whileInstalled], before the
 * first byte is sealed for the PC, so a key can't change between the two.
 *
 * **Moving to a new key** ([Reseal]) keeps the earlier key beside the installed one, so a [Source] whose
 * files can be sealed again while the old ones stay ([Source.moves]) doesn't hold it up. Any other
 * is given up or brought back first, as [What.wayOut] says.
 *
 * Only the REAL private area ever shows any of this: a decoy session has its own key ([DecoyKeyBox]),
 * which nothing depends on.
 */
object KeyDependents {
    /** The kinds of file that keep a key in place, as they are named to the owner. */
    enum class What(internal val words: String, internal val wayOut: String) {
        BACKUPS("the private part of your PC backups", "delete the private backups"),
        STORED_VIDEOS("private videos kept only on your PC", "bring those videos back to the phone"),
    }

    interface Source {
        val what: What

        /**
         * Every [VaultKey.generation] some file of this kind still needs; empty when there is none.
         * Quick (an index read), from any thread, and it must not call [VaultKey.set],
         * [VaultKey.forget] or [whileInstalled]. If the index can't be read, throw: the key then stays.
         */
        fun generations(context: Context): Set<String>

        /**
         * After a move to a new key it seals every file again by itself, and lets an old one go only once
         * the new one is safely on the PC; until then it opens each with whichever key does
         * ([VaultKey.openers]).
         */
        val moves: Boolean get() = false

        /** The installed key is about to change, or just has: what [moves] is to be done soon. Called twice; quick. */
        fun moving(context: Context) {}

        /**
         * Does any file still there open only with the key named [generation]? As [generations], and also what
         * is only kept as history. The earlier key is never let go while one does. Throws as it does.
         */
        fun holds(context: Context, generation: String): Boolean = generation in generations(context)

        /** 🎭 [holds] for a decoy session's key, as a real private area with nothing in it would answer. */
        fun holdsDecoy(context: Context, generation: String): Boolean = false
    }

    private val sources = CopyOnWriteArrayList<Source>()

    /** Adds a source (once; again does nothing more). */
    fun register(source: Source) { sources.addIfAbsent(source) }

    internal fun unregister(source: Source) { sources.remove(source) }

    /** Can every kind of file follow a move to a new key? */
    internal fun canMove(): Boolean = sources.all { it.moves }

    /** Tells every source that the key is about to change, or just has. */
    internal fun moving(context: Context) = sources.forEach { runCatching { it.moving(context) } }

    /** Was anything recorded under the key named [generation] (or can't that be told)? */
    internal fun names(context: Context, generation: String): Boolean =
        sources.any { s -> runCatching { generation in s.generations(context) }.getOrDefault(true) }

    /** What still opens only with the key named [generation]; a source that can't tell counts as one that does. */
    internal fun holding(context: Context, generation: String, decoy: Boolean = false): Set<What> =
        sources.mapNotNullTo(sortedSetOf()) { s ->
            s.what.takeIf { runCatching { if (decoy) s.holdsDecoy(context, generation) else s.holds(context, generation) }.getOrDefault(true) }
        }

    /**
     * Runs [record] while the key named [generation] is certain to be the installed one, and says
     * whether it ran. False: the key has changed since it was read, so nothing may be sealed with
     * it for the PC. Call it without holding a lock [Source.generations] takes.
     */
    fun whileInstalled(context: Context, generation: String, record: () -> Unit): Boolean =
        synchronized(VaultKey.changing) {
            if (VaultKey.generation(context) != generation) false else { record(); true }
        }

    /** Why the installed key can't be let go. */
    class Refusal internal constructor(
        /** What needs it. Empty when only [sentFiles] is true. */
        val neededBy: Set<What>,
        /** Videos already sent to the PC vault open only with it: the owner may still choose to go on. */
        val sentFiles: Boolean,
        /** The key they need is not on the phone any more: it has to be restored first. */
        val keyGone: Boolean = false,
        /** There is an installed key, but this phone can't read it any more: it can't be backed up from here. */
        val keyUnreadable: Boolean = false,
    ) {
        /** Nothing but videos sent to the PC vault: `evenIfSent = true` goes on, once the owner has said so. */
        val canGoOn get() = neededBy.isEmpty()

        /** For a dialog in the REAL private area only, when another key was about to be installed. */
        val title get() = when {
            canGoOn && keyUnreadable -> "Is this the right key?"
            canGoOn -> "Replace the vault key?"
            keyGone -> "Restore your earlier key"
            else -> "This vault key is still needed"
        }
        val message: String get() =
            if (canGoOn && keyUnreadable) "This is not the key your videos were sent to the PC vault with. Restore that one from its backup file or its words, or those videos stay locked."
            else if (canGoOn) "Videos you sent to the PC vault open only with the key you have now. Keep a backup of it, or nobody can open them again."
            else if (keyGone) "Only the key you had before opens " + neededBy.joinToString(" and ") { it.words } +
                ". Restore it from its backup file or its words."
            else "Only this key opens " + neededBy.joinToString(" and ") { it.words } +
                ". To use another key, first " + neededBy.joinToString(" and ") { it.wayOut } + "."
    }

    /**
     * What a change to [next] (null: no key at all) would strand, with [installed] on the phone now
     * (null: none, or an old one that can't be named). [VaultKey] has already ruled out the same key.
     * [earlier] names the key kept beside it, which stays whatever happens: its files lose nothing.
     */
    internal fun neededBy(context: Context, installed: String?, next: String?, earlier: String? = null): Set<What> =
        sources.mapNotNullTo(sortedSetOf()) { s ->
            val needs = runCatching { s.generations(context) }.getOrNull()?.let { if (earlier == null || earlier == installed) it else it - earlier }
            val held = when {
                // With no key to lose, an unreadable index is no reason to refuse one being restored.
                needs == null -> installed != null
                installed != null -> installed in needs
                // The key these need is gone from the phone: only that one may come back.
                else -> next != null && needs.isNotEmpty() && next !in needs
            }
            s.what.takeIf { held }
        }
}
