package app.videobrowser.desk

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.pointerInput
import app.videobrowser.desk.secure.FindKeys
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Look
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.util.Format

/* ---------- 🎞 Videos ---------- */

/** The phone's public videos as a grid of pictures (fetched as they come into view, kept in memory only). */
@Composable
internal fun VideosScreen(app: DeskApp) {
    val thumbs = app.thumbs
    val picture: (suspend (String) -> androidx.compose.ui.graphics.ImageBitmap?)? = if (thumbs == null) null else ({ mid: String -> thumbs.get(mid) })
    VideosGrid(
        app.library, app.loading, thumbs, picture,
        empty = if (app.loading) "Loading the phone's videos…" else "No videos from the phone yet.",
    ) { app.playing = it }
}

/**
 * A library as a grid: a find box, the playlists (and the private area's folders) as chips, and
 * the videos. Pictures come from [picture] (keyed on [pictures], so a new source fetches again).
 *
 * With [secureFind] (the private grid) the find box is [KeyFind], never a text field: what's
 * typed there (part of a private name, usually) must not reach an IME, text suggestions or the
 * clipboard.
 */
@Composable
internal fun VideosGrid(
    lib: DeskLibrary,
    loading: Boolean,
    pictures: Any?,
    picture: (suspend (String) -> androidx.compose.ui.graphics.ImageBitmap?)?,
    empty: String,
    secureFind: Boolean = false,
    onPlay: (DeskVideo) -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    val keys = remember { FindKeys() }
    val filter = if (secureFind) keys.text else typed
    // "p<id>" for a playlist, "f<name>" for a folder, null for every video.
    var list by remember(lib.playlists, lib.folders) { mutableStateOf<String?>(null) }
    val shown = remember(lib, filter, list) {
        val f = filter.trim().lowercase()
        val base = when {
            list?.startsWith("p") == true -> lib.playlists.firstOrNull { it.id == list!!.drop(1) }?.mids.orEmpty().mapNotNull { lib.byMid[it] }
            list?.startsWith("f") == true -> lib.videos.filter { it.vaultFolder == list!!.drop(1) }.sortedByDescending { it.ref.modified }
            else -> lib.videos.sortedByDescending { it.ref.modified }
        }
        base.filter { f.isEmpty() || it.ref.name.lowercase().contains(f) || it.tags.any { t -> t.contains(f) } }.distinctBy { it.mid }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (secureFind) KeyFind(keys)
            else OutlinedTextField(typed, { typed = it }, label = { Text("🔎 Find") }, singleLine = true, modifier = Modifier.width(320.dp))
            Spacer(Modifier.weight(1f))
            Text("${shown.size} videos", style = MaterialTheme.typography.bodySmall)
        }
        if (lib.playlists.isNotEmpty() || lib.folders.isNotEmpty()) Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(list == null, onClick = { list = null }, label = { Text("All") })
            for (fo in lib.folders.take(20)) FilterChip(list == "f$fo", onClick = { list = "f$fo" }, label = { Text("📁 $fo", maxLines = 1) })
            for (pl in lib.playlists.take(20)) FilterChip(list == "p${pl.id}", onClick = { list = "p${pl.id}" }, label = { Text("📃 ${pl.name}", maxLines = 1) })
        }
        if (lib.videos.isEmpty()) {
            Message(empty)
            return@Column
        }
        LazyVerticalGrid(GridCells.Adaptive(220.dp), Modifier.fillMaxSize().padding(8.dp)) {
            items(shown, key = { it.mid }) { v -> VideoCard(v, pictures, picture, onPlay) }
        }
    }
}

/**
 * 🔎 The private grid's find box: a focusable box that reads key events into [keys] and draws
 * them as plain text. Not a text field, so no text input session starts (Compose turns the
 * window's input methods off then), and nothing can be pasted, copied or undone.
 */
@Composable
private fun KeyFind(keys: FindKeys) {
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val line = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Box(
        Modifier.width(320.dp).height(56.dp).padding(top = 6.dp)
            .border(1.dp, line, RoundedCornerShape(4.dp))
            .pointerInput(Unit) { detectTapGestures { runCatching { focus.requestFocus() } } }
            .focusRequester(focus).onFocusChanged { focused = it.isFocused }.focusable()
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when {
                    e.key == Key.Backspace -> { keys.back(); true }
                    e.key == Key.Escape -> { keys.clear(); true }
                    e.isCtrlPressed || e.isAltPressed || e.isMetaPressed -> false
                    else -> e.utf16CodePoint.takeIf { it in 1..0xFFFF }?.let { keys.type(it.toChar()) } ?: false
                }
            }
            .padding(horizontal = 12.dp),
        Alignment.CenterStart,
    ) {
        val t = keys.text
        Text(
            when {
                t.isEmpty() && !focused -> "🔎 Find (click, then type)"
                else -> "🔎 $t" + if (focused) "▏" else ""
            },
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (t.isEmpty() && !focused) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun VideoCard(
    v: DeskVideo,
    pictures: Any?,
    picture: (suspend (String) -> androidx.compose.ui.graphics.ImageBitmap?)?,
    onPlay: (DeskVideo) -> Unit,
) {
    val pic by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, v.mid, pictures) { value = picture?.invoke(v.mid) }
    Column(Modifier.padding(6.dp).clickable { onPlay(v) }) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), Alignment.Center) {
            pic?.let { Image(it, null, Modifier.fillMaxSize().look(v.look), contentScale = ContentScale.Fit) }
            Text(
                Format.dur(v.ref.durationMs), Modifier.align(Alignment.BottomEnd).background(Color(0xAA000000)).padding(4.dp, 1.dp),
                color = Color.White, style = MaterialTheme.typography.labelSmall,
            )
            if (v.clips.isNotEmpty()) Text(
                "✂ ${v.clips.size}", Modifier.align(Alignment.TopStart).background(Color(0xAA000000)).padding(4.dp, 1.dp),
                color = Color.White, style = MaterialTheme.typography.labelSmall,
            )
        }
        Text((if (v.fav) "★ " else "") + v.ref.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A video's own turn and mirror, as on the phone. */
private fun Modifier.look(l: Look): Modifier =
    if (l.isPlain) this else graphicsLayer { rotationZ = l.turn.toFloat(); scaleX = if (l.mirror) -1f else 1f }

/* ---------- 📺 a player ---------- */

/** Draws [tile]'s pictures. */
@Composable
private fun Picture(tile: VlcTile?, look: Look, modifier: Modifier = Modifier) {
    Box(modifier.background(Color.Black), Alignment.Center) {
        tile?.sink?.frame?.let { Image(it, null, Modifier.fillMaxSize().look(look), contentScale = ContentScale.Fit) }
    }
}

/**
 * A libVLC player for as long as the screen shows it (a new one only when [key] changes), or null
 * (with [Vlc.MISSING] shown) when there's no libVLC.
 */
@Composable
private fun rememberTile(players: Players, maxW: Int, key: Any?): VlcTile? {
    if (!Vlc.ready) return null
    val factory = Vlc.factory.getOrNull() ?: return null
    val tile = remember(key) { VlcTile(factory, maxW).also(players::register) }
    DisposableEffect(tile) { onDispose { players.unregister(tile) } }
    return tile
}

/** ▶ One of the phone's public videos, big. */
@Composable
internal fun PlayerScreen(app: DeskApp, v: DeskVideo, onBack: () -> Unit) =
    PlayerScreen(app, app.client, { app.links() }, v, emptyArray(), onBack)

/**
 * ▶ One video, big, with play/pause, a seek bar and sound, read through [upstream] (or [links]'
 * loopback link, see [Vlc.useLinks]); [options] go to libVLC with the media.
 */
@Composable
internal fun PlayerScreen(
    players: Players,
    upstream: LoopbackProxy.Upstream?,
    links: () -> LoopbackProxy?,
    v: DeskVideo,
    options: Array<String>,
    onBack: () -> Unit,
) {
    val client = upstream
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Videos") }
            Text(v.ref.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val missing = Vlc.trouble()
        if (!Vlc.ready) { Starting(); return@Column }
        if (missing != null || client == null) { Message(missing ?: "Not connected to the phone."); return@Column }
        val tile = rememberTile(players, 1920, v.mid) ?: return@Column
        LaunchedEffect(tile) {
            val l = links()
            tile.player.submit { if (!tile.closed) tile.play(client, l, v.mid, v.ref.size, ":start-time=${Vlc.secs(v.pos)}", *options) }
        }
        Picture(tile, v.look, Modifier.weight(1f).fillMaxWidth())
        var muted by remember { mutableStateOf(false) }
        var dragging by remember { mutableStateOf<Float?>(null) }
        val length = tile.lengthMs.takeIf { it > 0 } ?: v.ref.durationMs
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = tile::togglePause) { Text(if (tile.isPlaying) "⏸" else "▶") }
            Text(Format.dur(tile.timeMs), style = MaterialTheme.typography.bodySmall)
            Slider(
                value = dragging ?: if (length > 0) (tile.timeMs.toFloat() / length).coerceIn(0f, 1f) else 0f,
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { tile.seek((it * length).toLong()) }; dragging = null },
                modifier = Modifier.weight(1f),
            )
            Text(Format.dur(length), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { muted = !muted; tile.mute(muted) }) { Text(if (muted) "🔇" else "🔊") }
        }
        if (tile.failed) Text("This video can't be played here.", Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
        if (v.clips.isNotEmpty()) Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (c in v.clips.take(12)) TextButton(onClick = { tile.seek(c.start) }) { Text("✂ " + Format.clipTitle(c)) }
        }
    }
}

/** libVLC is still loading (the first moments after VB Desk opens). */
@Composable
private fun Starting() = Message("Starting VLC…") { androidx.compose.material3.CircularProgressIndicator() }

/* ---------- ▦ Wall ---------- */

/** ▦ 1 to 12 tiles looping the phone's public clips, shuffled or in order. */
@Composable
internal fun WallScreen(app: DeskApp) = WallScreen(app, app.library, app.client, { app.links() }, emptyArray())

/** ▦ 1 to 12 tiles looping [library]'s clips, read through [client]. */
@Composable
internal fun WallScreen(players: Players, library: DeskLibrary, client: LoopbackProxy.Upstream?, links: () -> LoopbackProxy?, options: Array<String>) {
    var asked by remember { mutableStateOf(DeskWall.USUAL) }
    var shuffle by remember { mutableStateOf(true) }
    var round by remember { mutableStateOf(0) }
    // Built again only when the clips change (not for every rev: positions and views change it too).
    val clips = remember(library) { DeskWall.key(library) }
    val wall = remember(clips, shuffle, round) { DeskWall(library, shuffle) }
    val n = wall.tiles(asked)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Tiles", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { asked = (asked - 1).coerceAtLeast(1) }, enabled = asked > 1) { Text("−") }
            Text("$n")
            TextButton(onClick = { asked = (asked + 1).coerceAtMost(TileMath.MAX_TILES) }, enabled = asked < TileMath.MAX_TILES && n < wall.clips.size) { Text("+") }
            FilterChip(shuffle, onClick = { shuffle = !shuffle }, label = { Text("🔀 Shuffle") })
            TextButton(onClick = { round++ }) { Text("⟳ Start again") }
            Spacer(Modifier.weight(1f))
            Text("${wall.clips.size} clips", style = MaterialTheme.typography.bodySmall)
        }
        val missing = Vlc.trouble()
        when {
            !Vlc.ready -> Starting()
            missing != null -> Message(missing)
            client == null -> Message("Not connected to the phone.")
            wall.isEmpty -> Message("No clips yet. Make clips on the phone (✂ in the player), and they show up here.")
            else -> WallGrid(players, library, client, links, options, wall, n)
        }
    }
}

@Composable
private fun WallGrid(
    players: Players, library: DeskLibrary, client: LoopbackProxy.Upstream, links: () -> LoopbackProxy?, options: Array<String>,
    wall: DeskWall, n: Int,
) {
    // What each tile shows, so a tile's next clip avoids videos already up.
    val slots = remember(wall, n) { WallSlots(wall, n) }
    BoxWithConstraints(Modifier.fillMaxSize().padding(4.dp)) {
        val density = LocalDensity.current
        val w = with(density) { maxWidth.roundToPx() }
        val h = with(density) { maxHeight.roundToPx() }
        val boxes = TileMath.layout(n, w, h, 0.5f, with(density) { 4.dp.roundToPx() }, true)
        val tileW = (if (n <= 1) 1280 else if (n <= 4) 800 else 480)
        boxes.forEachIndexed { i, b ->
            val first = slots[i] ?: return@forEachIndexed
            // One player per slot: a slot's next clip plays on the same player.
            key(wall, n, i) {
                WallTile(
                    players, library, client, links, options, first, tileW,
                    next = { slots.next(i) },
                    modifier = Modifier.offset { androidx.compose.ui.unit.IntOffset(b.left, b.top) }
                        .size(with(density) { b.width.toDp() }, with(density) { b.height.toDp() }),
                )
            }
        }
    }
}

@Composable
private fun WallTile(
    players: Players, library: DeskLibrary, client: LoopbackProxy.Upstream, links: () -> LoopbackProxy?, options: Array<String>,
    first: ClipRef, maxW: Int, next: () -> ClipRef?, modifier: Modifier,
) {
    // Keyed on the slot (the caller's key), never on the clip: one libVLC player for the slot.
    val tile = rememberTile(players, maxW, Unit) ?: return
    val lib by rememberUpdatedState(library)
    val nextClip by rememberUpdatedState(next)
    var now by remember { mutableStateOf(first) }
    DisposableEffect(tile) {
        fun play(c: ClipRef) {
            val mid = lib.midOf(c.video) ?: return
            tile.play(client, links(), mid, c.video.size, *Vlc.clipOptions(c.clip.start, c.clip.end, DeskWall.plays(c)), *options)
        }
        tile.onFinished = {
            // On libVLC's thread: the queue is read on the window's thread, then the clip starts.
            javax.swing.SwingUtilities.invokeLater {
                if (!tile.closed) nextClip()?.let { c -> now = c; tile.player.submit { if (!tile.closed) play(c) } }
            }
        }
        val start = now
        tile.player.submit { if (!tile.closed) play(start) }
        onDispose { tile.onFinished = null }
    }
    val look = library.byMid[library.midOf(now.video)]?.look ?: Look()
    Box(modifier.clickable { tile.onFinished?.invoke() }) {
        Picture(tile, look, Modifier.fillMaxSize())
        if (tile.failed) Text(
            "⚠ Can't play this clip. Trying the next one…", Modifier.align(Alignment.Center).background(Color(0xAA000000)).padding(6.dp, 2.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall,
        )
        Text(
            now.video.name, Modifier.align(Alignment.BottomStart).background(Color(0x88000000)).padding(4.dp, 1.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
