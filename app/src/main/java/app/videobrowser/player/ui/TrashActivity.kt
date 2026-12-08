package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/**
 * 🗑 Recently deleted (Android 11+): the videos deleted from the library in the last 30 days, with
 * Restore (their clips, marks and history come back) and Delete for good. Private videos are
 * never sent here, and never shown here.
 */
class TrashActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private var items: List<Trash.Item> = emptyList()
    /** What Android is being asked about: restoring (true) or deleting for good, and which videos. */
    private var asking: Pair<Boolean, List<VideoRef>>? = null

    private val askSystem = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val (restore, refs) = asking ?: return@registerForActivityResult
        asking = null
        if (result.resultCode == RESULT_OK) done(restore, refs) else Toast.makeText(this, "Nothing changed", Toast.LENGTH_SHORT).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Android may recreate the screen while its question is up: what it was about is kept.
        asking?.let { (restore, refs) ->
            outState.putBoolean(ASK_RESTORE, restore)
            outState.putParcelableArrayList(ASK_VIDEOS, ArrayList(refs))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        savedInstanceState?.let { state ->
            val refs = BundleCompat.getParcelableArrayList(state, ASK_VIDEOS, VideoRef::class.java)
                ?: state.getString(LEGACY_ASK_REFS)?.let { text ->
                    runCatching { Store.Codec.decodeLegacyStateParts(text, "asking").map { it.video } }.getOrNull()
                }
            if (!refs.isNullOrEmpty()) asking = state.getBoolean(ASK_RESTORE) to refs
        }
        Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🗑 Recently deleted", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@TrashActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        Secure.apply(this)
        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun load() {
        if (!Trash.supported()) { paint(); return }
        io.execute {
            val since = System.currentTimeMillis()
            val read = if (Build.VERSION.SDK_INT >= 30) Trash.listOrNull(this) else emptyList()
            // Restored meanwhile from the phone's own gallery (not here): back in the library, so
            // what was set aside for them comes back too, rather than being dropped below. Both reads
            // must have worked: a library that failed to load would look like those videos were gone.
            val library = if (read != null) runCatching { app.videobrowser.player.data.MediaRepo.loadOrNull(this) }.getOrNull() else null
            val complete = read != null && library != null && Trash.fullAccess(this)
            val found = read ?: emptyList()
            val returned = if (complete) library!!.filter { Store.inBin(it.key) } else emptyList()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                // Never a private video here, whoever sent it.
                items = found.filter { !Store.isPrivate(it.ref.key) }
                // What was set aside for videos no longer here (deleted for good, or their 30 days up)
                // goes: only when Android answered and VB Player sees every video, so none is missing by mistake.
                if (returned.isNotEmpty()) Store.fromBin(returned)
                if (complete) Store.keepInBinOnly(found.mapTo(HashSet()) { it.ref.key }, binnedBefore = since)
                paint()
            }
        }
    }

    private fun paint() {
        // Hidden since the list was read: never shown here.
        items = items.filter { !Store.isPrivate(it.ref.key) }
        list.removeAllViews()
        if (!Trash.supported()) {
            list.addView(text("Android 10 and older have no Recently deleted: videos deleted there go at once.", 14f, R.color.muted).named("trash:none"))
            return
        }
        list.addView(text("Deleted videos wait here 30 days, then Android deletes them for good. Restore brings one back to the library with its clips, marks and history.", 13f, R.color.muted),
            lp(MATCH, WRAP).apply { bottomMargin = dp(10) })
        if (items.isEmpty()) {
            list.addView(text("Nothing here.", 15f, R.color.text).named("trash:empty"))
            return
        }
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pill("↩ Restore all") { ask(true, items.map { it.ref }) }.named("trash:restoreAll"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill("🗑 Empty") { ask(false, items.map { it.ref }) }.named("trash:empty"))
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        items.forEachIndexed { i, item ->
            val days = Trash.daysLeft(item.expiresAt)
            val saved = if (Store.inBin(item.ref.key)) " · clips and history kept" else ""
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundColor(color(R.color.surface))
                addView(text(item.ref.name, 15f, R.color.text, bold = true).named("trash:name$i"))
                addView(text("${Format.size(item.ref.size)} · ${Format.dur(item.ref.durationMs)} · ${if (days == 1) "1 day" else "$days days"} left$saved", 13f, R.color.muted))
                addView(LinearLayout(this@TrashActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(pill("↩ Restore", primary = true) { ask(true, listOf(item.ref)) }.named("trash:restore$i"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                    addView(pill("Delete for good") { ask(false, listOf(item.ref)) }.named("trash:delete$i"))
                }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
    }

    /** Restores ([restore]) or deletes for good: at once where VB Player may, otherwise Android asks. */
    private fun ask(restore: Boolean, refs: List<VideoRef>) {
        if (Build.VERSION.SDK_INT < 30 || refs.isEmpty()) return
        if (restore) {
            val direct = refs.filter { runCatching { Trash.setDirect(this, Uri.parse(it.uri), false) }.getOrDefault(false) }
            if (direct.isNotEmpty()) done(true, direct)
            val rest = refs - direct.toSet()
            if (rest.isEmpty()) return
            launch(true, rest) { Trash.request(this, rest.map { Uri.parse(it.uri) }, false) }
        } else {
            launch(false, refs) { Trash.deleteRequest(this, refs.map { Uri.parse(it.uri) }) }
        }
    }

    private fun launch(restore: Boolean, refs: List<VideoRef>, sender: () -> android.content.IntentSender) {
        val s = runCatching(sender).getOrNull() ?: run { Toast.makeText(this, "Android didn't allow it", Toast.LENGTH_SHORT).show(); return }
        asking = restore to refs
        askSystem.launch(IntentSenderRequest.Builder(s).build())
    }

    private fun done(restore: Boolean, refs: List<VideoRef>) {
        if (restore) {
            Store.fromBin(refs)
            Toast.makeText(this, "↩ ${if (refs.size == 1) "Back" else "${refs.size} back"} in the library", Toast.LENGTH_SHORT).show()
        } else {
            Store.dropFromBin(refs.map { it.key })
            Toast.makeText(this, "Deleted for good", Toast.LENGTH_SHORT).show()
        }
        load()
    }

    companion object {
        fun intent(context: Context) = Intent(context, TrashActivity::class.java)
        private const val ASK_RESTORE = "trash:askRestore"
        private const val ASK_VIDEOS = "trash:askVideos"
        private const val LEGACY_ASK_REFS = "trash:askRefs"
    }
}
