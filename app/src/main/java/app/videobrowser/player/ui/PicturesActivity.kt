package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivatePictures
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.io.File
import java.util.concurrent.Executors

/**
 * 📷 Private pictures: frames saved from private videos, kept in VB Player's own storage (never
 * the gallery). Tap one to see it full size; swipe for the next. 🗑 deletes it; ⬇ copies it to
 * the phone's gallery, only when asked.
 */
class PicturesActivity : VBActivity() {
    private val guard = Privacy.Guard(this)
    private var files: List<File> = emptyList()
    private lateinit var grid: RecyclerView
    private lateinit var empty: View
    private lateinit var viewer: FrameLayout
    private lateinit var big: ImageView
    private lateinit var caption: android.widget.TextView
    private var showing = -1
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val thumbs = object : android.util.LruCache<String, Bitmap>(8 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Turned while Android asked for the storage permission: the picture to copy once it answers.
        savedInstanceState?.getString(STATE_COPY)?.let { p -> copyWaiting = File(p).takeIf { it.isFile } }
        Prefs.init(this)
        guard.create()
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { onBackPressedDispatcher.onBackPressed() })
            addView(text("📷 Private pictures", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        empty = text(
            "No private pictures yet.\n\nWhile a private video plays: ⋯ → 📷 Save this frame. The picture stays here, in VB Player, never in the gallery.",
            15f, R.color.muted,
        ).apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(40), dp(24), dp(24)); visibility = View.GONE }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PicturesActivity, 3)
            adapter = Adapter()
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(24))
            named("pictures:grid")
        }
        big = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; named("pictures:big") }
        caption = text("", 13f, R.color.muted)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(0xCC000000.toInt())
            addView(caption, lp(0, WRAP, 1f))
            addView(pill("⬇ To the gallery") { toGallery() }.named("pictures:gallery"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(pill("🗑 Delete") { deleteShowing() }.named("pictures:delete"))
        }
        val swipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (kotlin.math.abs(vx) < kotlin.math.abs(vy)) return false
                show(showing + if (vx < 0) 1 else -1)
                return true
            }
        })
        viewer = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(big, flp(MATCH, MATCH))
            addView(bar, flp(MATCH, WRAP, Gravity.BOTTOM))
            visibility = View.GONE
            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { _, e -> swipe.onTouchEvent(e) }
        }
        val body = FrameLayout(this).apply {
            addView(grid, flp(MATCH, MATCH))
            addView(empty, flp(MATCH, WRAP))
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(this@PicturesActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(top, lp(MATCH, WRAP))
                addView(body, lp(MATCH, 0, 1f))
            }, flp(MATCH, MATCH))
            addView(viewer, flp(MATCH, MATCH))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (showing >= 0) close() else finish() }
        })
    }

    override fun onStart() {
        super.onStart()
        if (!guard.start()) return
        reload()
    }

    override fun onStop() {
        super.onStop()
        guard.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
        thumbs.evictAll()
    }

    private fun reload() {
        // The picture on show stays the one 🗑 and ⬇ act on: one saved meanwhile (a GIF made while
        // away) comes first in the list and moves it along; one gone closes it.
        val was = files.getOrNull(showing)
        files = app.videobrowser.player.data.Privacy.shown(PrivatePictures.list(this))
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        grid.adapter?.notifyDataSetChanged()
        if (showing < 0) return
        val at = was?.let { files.indexOf(it) } ?: -1
        if (at < 0) close() else { showing = at; caption.text = captionFor(at) }
    }

    private fun captionFor(i: Int) = "${i + 1} of ${files.size} · ${files[i].name}"

    private fun show(i: Int) {
        if (i !in files.indices) return
        showing = i
        viewer.visibility = View.VISIBLE
        caption.text = captionFor(i)
        big.setImageBitmap(null)
        val f = files[i]
        io.execute {
            // 🖼 A GIF moves (Android 9 and newer); a picture is read at the screen's size.
            val moving = if (PrivatePictures.isGif(f) && Build.VERSION.SDK_INT >= 28) runCatching {
                android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(f))
            }.getOrNull() else null
            val b = if (moving == null) runCatching { decode(f, resources.displayMetrics.widthPixels) }.getOrNull() else null
            main.post {
                if (files.getOrNull(showing) != f) return@post
                if (moving != null) {
                    big.setImageDrawable(moving)
                    if (Build.VERSION.SDK_INT >= 28) (moving as? android.graphics.drawable.AnimatedImageDrawable)?.start()
                } else big.setImageBitmap(b)
            }
        }
    }

    private fun close() {
        showing = -1
        viewer.visibility = View.GONE
        big.setImageBitmap(null)
    }

    private fun deleteShowing() {
        val f = files.getOrNull(showing) ?: return
        AlertDialog.Builder(this)
            .setMessage("Delete this picture? It can't be undone.")
            .setPositiveButton("Delete") { _, _ ->
                PrivatePictures.delete(this, f)
                thumbs.remove(f.path)
                val at = showing
                reload()
                if (files.isEmpty()) close() else show(at.coerceAtMost(files.size - 1))
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** ⬇ A copy in the phone's gallery (Pictures/VB Player), where other apps can see it: asked first. */
    private fun toGallery() {
        val f = files.getOrNull(showing) ?: return
        AlertDialog.Builder(this)
            .setTitle("Put a copy in the gallery?")
            .setMessage("The copy goes in Pictures/VB Player, where WhatsApp, Photos and other apps can see it. This one stays here too.")
            .setPositiveButton("Copy it") { _, _ ->
                // Android 8 and 9: the gallery's folders need the storage permission first.
                if (Build.VERSION.SDK_INT <= 28 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    copyWaiting = f
                    guard.expectReturn()
                    askWrite.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                } else copyToGallery(f)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The picture to copy once Android answers the storage permission prompt (kept if the screen is made again meanwhile). */
    private var copyWaiting: File? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        copyWaiting?.let { outState.putString(STATE_COPY, it.path) }
    }

    private val askWrite = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        val f = copyWaiting ?: return@registerForActivityResult
        copyWaiting = null
        if (ok) copyToGallery(f)
        else Toast.makeText(this, "VB Player needs the storage permission to put a copy in Pictures", Toast.LENGTH_LONG).show()
    }

    private fun copyToGallery(f: File) {
        val app = applicationContext
        io.execute {
            val ok = runCatching { PrivatePictures.copyToGallery(app, f) }.isSuccess
            main.post { Toast.makeText(this, if (ok) "📷 Copied to Pictures/VB Player" else "Couldn't copy it", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun decode(f: File, want: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (o.outWidth / (s * 2) >= want) s *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
    }

    private inner class Holder(val image: ImageView) : RecyclerView.ViewHolder(image)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = files.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val size = parent.width / 3
            return Holder(ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = ViewGroup.MarginLayoutParams(MATCH, if (size > 0) size * 9 / 16 else dp(80)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
                setBackgroundColor(context.color(R.color.surface2))
            })
        }
        override fun onBindViewHolder(h: Holder, position: Int) {
            val f = files[position]
            h.image.tag = f.path
            h.image.setOnClickListener { show(position) }
            h.image.contentDescription = (if (PrivatePictures.isGif(f)) "GIF " else "Picture ") + (position + 1)
            val cached = thumbs.get(f.path)
            h.image.setImageBitmap(cached)
            if (cached == null) io.execute {
                val b = runCatching { decode(f, 360) }.getOrNull() ?: return@execute
                thumbs.put(f.path, b)
                main.post { if (h.image.tag == f.path) h.image.setImageBitmap(b) }
            }
        }
    }

    companion object {
        private const val STATE_COPY = "vbplayer.pictures.copyWaiting"

        fun intent(context: Context) = Intent(context, PicturesActivity::class.java)
    }
}
