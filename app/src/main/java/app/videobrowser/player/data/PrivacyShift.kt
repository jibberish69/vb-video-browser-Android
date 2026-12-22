package app.videobrowser.player.data

import android.content.Context
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🔒 When a video becomes private (ROADMAP-5 §0.5): whatever VB Player worked out from it while it
 * was public follows it, so nothing outside the private area still names it.
 *
 * A [Store] listener notices keys entering and leaving the private area (hidden in place, moved
 * into the vault, taken by a private rule, unhidden, deleted) and hands them to each registered
 * [Step] on a background thread. Each kind of derived data registers its own step from its own
 * file (`PrivacyShift.register(...)`): scene cuts, picture prints, flight samples, picture vectors,
 * suggestions, rule and copy memory, backups. Nothing here shows anything, anywhere.
 *
 * Every step is also run over every private video once when the app starts ([start]) and once
 * when it registers, so a shift missed (the app stopped half-way, a step added in an update) is
 * made good on the next start.
 */
object PrivacyShift {
    /** One kind of derived data. Called on PrivacyShift's own thread, one call at a time. */
    interface Step {
        /** For tests and failures; never shown. */
        val name: String

        /**
         * [keys] (`VideoRef.key`) are private now: move every public derived file of theirs to
         * private derived storage (named by [DerivedKey.name]) or delete it. Run again for keys
         * already done, so it must find nothing to do then.
         */
        fun becamePrivate(context: Context, keys: Set<String>)

        /** [keys] left the private area and are still in the library: move their private derived data back. */
        fun becamePublic(context: Context, keys: Set<String>) {}

        /**
         * [keys] left the private area with the video (deleted, set aside in Recently deleted, or
         * moved into the private area under a new name): delete what is kept for them, public and private.
         */
        fun gone(context: Context, keys: Set<String>) {}

        /**
         * A video known as [fromKey] when it was private (or since) is [toKey] now, and nothing is saved
         * under [fromKey] any more: what is kept for it may go along. Without its own answer a step lets go of
         * [fromKey], as if deleted. Told instead of [gone], never after it; it may come twice.
         */
        fun renamed(context: Context, fromKey: String, toKey: String) = gone(context, setOf(fromKey))
    }

    private val steps = CopyOnWriteArrayList<Step>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-privacy-shift").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val pending = AtomicBoolean(false)
    @Volatile private var app: Context? = null
    /** The private keys as last seen (worker thread only, once started). */
    private var last: Set<String> = emptySet()
    private val listener: () -> Unit = { queueCheck() }

    /** Starts listening (main thread, once; [Store] is set up here if it wasn't). Again: nothing more. */
    @Synchronized
    fun start(context: Context) {
        if (app != null) return
        val c = context.applicationContext ?: context
        Store.init(c)
        app = c
        // The baseline now, on this thread. A change made before the listener is added fires no
        // listener, so one check is queued after it: it runs after the baseline and finds the change.
        val now = privateNow()
        worker.execute {
            last = now
            if (now.isNotEmpty()) steps.forEach { run(it) { s -> s.becamePrivate(c, now) } }
        }
        baselineHook?.invoke()
        Store.addListener(listener)
        queueCheck()
    }

    /** Tests only: runs in [start] between the baseline and the listener. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var baselineHook: (() -> Unit)? = null

    /**
     * Adds a step (from its own file). Already started: it is run over every private video now, so
     * what it kept of them before it was registered moves too.
     */
    fun register(step: Step) {
        if (steps.any { it === step }) return
        steps += step
        val c = app ?: return
        worker.execute {
            val now = last
            if (now.isNotEmpty()) run(step) { it.becamePrivate(c, now) }
        }
    }

    fun unregister(step: Step) { steps.removeAll { it === step } }

    /**
     * ✏ A video was renamed or moved ([Store.relocateHook]): moved into (or within) the private area
     * under a new key, what is kept for the old key goes along or goes ([Step.renamed]), and the new
     * key's public files move.
     */
    fun relocated(fromKey: String, toKey: String) {
        val c = app ?: return
        if (fromKey == toKey) return
        worker.execute {
            runCatching {
                // Both read under one hold of the Store, so they describe the same moment.
                val (nowPrivate, oldGone) = synchronized(Store) { Store.isPrivate(toKey) to (Store.get(fromKey) == null) }
                // (Renamed once more by now: not private under this name, but still the private video.)
                if (!nowPrivate && !movedToPrivate(toKey)) return@runCatching
                if (nowPrivate) steps.forEach { run(it) { s -> s.becamePrivate(c, setOf(toKey)) } }
                if (oldGone) steps.forEach { run(it) { s -> s.renamed(c, fromKey, toKey) } }
            }
        }
    }

    private fun queueCheck() {
        if (app == null) return
        if (pending.compareAndSet(false, true)) worker.execute { pending.set(false); runCatching { check() } }
    }

    /** Keys of every private video, as Store holds them now ([Store.all] reads under the Store's lock). */
    private fun privateNow(): Set<String> =
        Store.all(Store.Viewer(private = true, decoy = false)).mapTo(HashSet()) { it.ref.key }

    private fun check() {
        val c = app ?: return
        val now = privateNow()
        val before = last
        last = now
        val entered = now - before
        val left = before - now
        if (entered.isNotEmpty()) steps.forEach { run(it) { s -> s.becamePrivate(c, entered) } }
        if (left.isEmpty()) return
        // Still in the library, out of the private area: back to public. No record left: deleted.
        // Read under one hold of the Store, so every key is judged against the same moment.
        val (back, gone) = synchronized(Store) { left.partition { Store.get(it) != null && !Store.isPrivate(it) } }
        if (back.isNotEmpty()) steps.forEach { run(it) { s -> s.becamePublic(c, back.toSet()) } }
        // Or renamed: this thread hears of it here, before [relocated] is told on the main one, and must not
        // take it for deleted. One renamed twice meanwhile is left to [relocated], told of each step.
        val away = gone.associateWith { Store.renamedTo(it) }
        for ((k, to) in away) if (to != null) steps.forEach { run(it) { s -> s.renamed(c, k, to) } }
        val deleted = away.filterValues { it == null }.keys.filterNotTo(HashSet(), ::movedToPrivate)
        if (deleted.isNotEmpty()) steps.forEach { run(it) { s -> s.gone(c, deleted) } }
    }

    /** Whether the video once known as [key] is private now under another name, however often it was renamed. */
    private fun movedToPrivate(key: String): Boolean {
        val v = VideoRef("vbkey:", key.substringBeforeLast('|'), key.substringAfterLast('|').toLongOrNull() ?: return false)
        return v.key == key && !Store.isPrivate(key) && Store.isPrivateNow(v)
    }

    /** One step's failure never stops the others (and says nothing: it names no video). */
    private inline fun run(step: Step, f: (Step) -> Unit) { runCatching { f(step) } }

    /** Waits until everything queued so far has run (tests). */
    fun awaitIdle(timeoutMs: Long = 10_000): Boolean =
        runCatching { worker.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS); true }.getOrDefault(false)

    /** For tests: stop listening and forget the steps. */
    @Synchronized
    fun resetForTest() {
        Store.removeListener(listener)
        awaitIdle()
        steps.clear()
        baselineHook = null
        app = null
        worker.submit { last = emptySet() }.get()
    }

    /**
     * A step for derived data kept one file per video in one folder ([dir]): public videos' files
     * named by [publicName] (whatever the kind already uses, for example `sha(key) + ".txt"`),
     * private videos' under `dir/priv/` named `HMAC(Dk, key)` + [suffix]. [keepPrivate] false
     * deletes a video's file when it becomes private instead of moving it.
     *
     * `priv/.dk` records which `Dk` named the files there; when `Dk` was replaced they can't be
     * found by any key again, so the folder is emptied first.
     */
    open class FileStep(
        override val name: String,
        private val dir: (Context) -> File,
        private val publicName: (key: String) -> String,
        private val suffix: String = "",
        private val keepPrivate: Boolean = true,
    ) : Step {
        fun publicFile(c: Context, key: String) = File(dir(c), publicName(key))

        /** Where [key]'s file is kept while the video is private (null: no `Dk` on this phone). */
        fun privateFile(c: Context, key: String): File? {
            val folder = privDir(c) ?: return null
            return DerivedKey.name(c, key)?.let { File(folder, it + suffix) }
        }

        private fun privDir(c: Context): File? {
            val folder = File(dir(c), "priv")
            val id = DerivedKey.id(c) ?: return null
            val mark = File(folder, ".dk")
            val had = runCatching { mark.readText() }.getOrNull()
            if (had != id) {
                // Named under a key that is gone (or never marked): nothing in here can be found again.
                folder.listFiles()?.forEach { it.deleteRecursively() }
                folder.mkdirs()
                runCatching { mark.writeText(id) }
            }
            return folder
        }

        override fun becamePrivate(context: Context, keys: Set<String>) {
            for (k in keys) {
                val pub = publicFile(context, k)
                if (!pub.exists()) continue
                val priv = if (keepPrivate) privateFile(context, k) else null
                // The public copy is newer than any private one (it was made while the video was public).
                if (priv == null || !move(pub, priv)) pub.delete()
            }
        }

        override fun becamePublic(context: Context, keys: Set<String>) {
            for (k in keys) {
                val priv = privateFile(context, k) ?: continue
                if (!priv.exists()) continue
                if (!move(priv, publicFile(context, k))) priv.delete()
            }
        }

        override fun gone(context: Context, keys: Set<String>) {
            for (k in keys) {
                publicFile(context, k).delete()
                privateFile(context, k)?.delete()
            }
        }

        private fun move(from: File, to: File): Boolean {
            to.parentFile?.mkdirs()
            if (to.exists()) to.delete()
            if (from.renameTo(to)) return true
            // Another file system (not expected inside the app's own storage): copy, then delete.
            return runCatching { from.copyTo(to, overwrite = true); from.delete(); true }.getOrDefault(false)
        }
    }
}
