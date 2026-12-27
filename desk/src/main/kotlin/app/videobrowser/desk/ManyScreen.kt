package app.videobrowser.desk

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Look
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.util.Format

/** The players of a screen with several, and which one has sound: one at a time, or none. */
internal class Board {
    /** By slot (the wall) or video (side by side). */
    val tiles: SnapshotStateMap<Any, VlcTile> = mutableStateMapOf()
    var loud by mutableStateOf<Any?>(null)
    val going: Boolean get() = tiles.values.any { it.going }
    fun playPause() { val go = !going; for (t in tiles.values) if (go) t.resume() else t.hold() }
    fun each(f: (VlcTile) -> Unit) { for (t in tiles.values) f(t) }
}

/** What all the players of a screen do at once. */
@Composable
private fun AllButtons(b: Board) {
    TextButton(onClick = b::playPause) { Text(if (b.going) "⏸ All" else "▶ All") }
    TextButton(onClick = { b.loud = null }, enabled = b.loud != null) { Text(if (b.loud != null) "🔇 Sound off" else "🔇 No sound") }
}

/** Puts [n] tiles where the phone's own layout puts them. */
@Composable
private fun Tiles(n: Int, keyOf: (Int) -> Any = { it }, tile: @Composable (Int, Modifier) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize().padding(4.dp)) {
    val density = LocalDensity.current
    val boxes = with(density) { TileMath.layout(n, maxWidth.roundToPx(), maxHeight.roundToPx(), 0.5f, 4.dp.roundToPx(), true) }
    boxes.forEachIndexed { i, b ->
        key(keyOf(i)) { tile(i, Modifier.offset { IntOffset(b.left, b.top) }.size(with(density) { b.width.toDp() }, with(density) { b.height.toDp() })) }
    }
}

private fun tileWidth(n: Int) = if (n <= 1) 1280 else if (n <= 4) 800 else 480

/** A tile's bar: over the picture while the mouse is on it. */
@Composable
private fun BoxScope.Bar(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x88000000)).horizontalScroll(rememberScrollState()).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically, content = content)

/* ---------- ⊞ side by side ---------- */

/** ⊞ Up to 12 videos at once, each with its own buttons, all looping. */
@Composable
internal fun SideScreen(a: Area) {
    val full = LocalFullScreen.current
    LeaveFull()
    val board = remember { Board() }
    val videos = a.stage.side.mapNotNull { a.library.byMid[it] }
    val client = a.upstream
    val missing = Vlc.trouble()
    var speed by remember { mutableStateOf(1f) }
    Column(Modifier.fillMaxSize()) {
        if (!full.value) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { a.stage.side.clear() }) { Text("← Back") }
            Text("⊞ ${videos.size} videos")
            AllButtons(board)
            TextButton(onClick = { board.each { it.seek(0) } }) { Text("⇤ All from the start") }
            TextButton(onClick = { board.each { it.seek(it.shownMs - 10_000) } }) { Text("−10 s") }
            TextButton(onClick = { board.each { it.seek(it.shownMs + 10_000) } }) { Text("+10 s") }
            PickMenu("⏩ ${Format.speed(speed)}", SPEEDS, speed, Format::speed) { speed = it }
            FullButton()
        }
        when {
            !Vlc.ready -> Starting()
            missing != null -> Message(missing)
            client == null -> Message("Not connected to the phone.")
            videos.isEmpty() -> LaunchedEffect(Unit) { a.stage.side.clear() }
            else -> Tiles(videos.size, { videos[it].mid }) { i, m -> SideTile(a, client, board, videos[i], tileWidth(videos.size), speed, m) }
        }
    }
}

@Composable
private fun SideTile(a: Area, client: LoopbackProxy.Upstream, board: Board, v: DeskVideo, maxW: Int, speed: Float, modifier: Modifier) {
    val i = v.mid
    val tile = rememberTile(a.players, maxW, Unit) ?: return
    val hover = remember { MutableInteractionSource() }
    val over by hover.collectIsHoveredAsState()
    DisposableEffect(tile) { board.tiles[i] = tile; onDispose { board.tiles.remove(i); if (board.loud == i) board.loud = null } }
    LaunchedEffect(tile, board.loud == i, a.prefs.values.volume) { tile.sound(board.loud == i, a.prefs.values.volume) }
    LaunchedEffect(tile, speed) { tile.rate(speed) }
    DisposableEffect(tile) {
        // Over and over (libVLC's thread: the player's state is the window's).
        tile.onFinished = { javax.swing.SwingUtilities.invokeLater { if (tile.ended) tile.resume() } }
        val l = a.links()
        val at = a.stage.startOf(v)
        tile.player.submit { if (!tile.closed) tile.play(client, l, v.mid, v.ref.size, ":start-time=${Vlc.secs(at)}", *a.options) }
        onDispose { tile.onFinished = null }
    }
    KeepPlace(a, v.mid, tile)
    Box(modifier.hoverable(hover).clickable { tile.togglePause() }) {
        Picture(tile, v.look, Modifier.fillMaxSize())
        if (tile.failed) Badge("⚠ This video can't be played here.", Modifier.align(Alignment.Center))
        Badge((if (board.loud == i) "🔊 " else "") + v.ref.name, Modifier.align(Alignment.TopStart))
        if (over) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            val length = tile.lengthMs.takeIf { it > 0 } ?: v.ref.durationMs
            var dragging by remember { mutableStateOf<Float?>(null) }
            Slider(
                dragging ?: if (length > 0) (tile.shownMs.toFloat() / length).coerceIn(0f, 1f) else 0f, { dragging = it }, Modifier.height(24.dp).padding(horizontal = 6.dp),
                onValueChangeFinished = { dragging?.let { tile.seek((it * length).toLong()) }; dragging = null },
            )
            Box(Modifier.fillMaxWidth()) {
                Bar {
                    Small("−10") { tile.seek(tile.shownMs - 10_000) }
                    Small(if (tile.going) "⏸" else "▶") { tile.togglePause() }
                    Small("+10") { tile.seek(tile.shownMs + 10_000) }
                    Small(if (board.loud == i) "🔊" else "🔇", on = board.loud == i) { board.loud = if (board.loud == i) null else i }
                    Small("⤢ Big") { a.leaving(v.mid) { tile.shownMs }(); a.play(v, a.stage.side.mapNotNull { a.library.byMid[it] }) }
                    Small("✕") { a.stage.side.remove(v.mid) }
                    Text(Format.dur(tile.shownMs) + " / " + Format.dur(length), color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }
    }
}

/* ---------- ▦ the wall ---------- */

/** ▦ 1 to 12 tiles looping an area's clips: which ones, in what order, and each tile's own buttons. */
@Composable
internal fun WallScreen(a: Area) {
    val full = LocalFullScreen.current
    LeaveFull()
    val lib = a.library
    val p = a.prefs.values
    val pick = a.stage.wall
    var round by remember { mutableStateOf(0) }
    val board = remember { Board() }
    // Built again only when the clips change (not for every rev: positions and views change it too),
    // and not when one is taken off it: the other tiles play on.
    val gone = a.stage.offWall.keys.toSet()
    val clips = remember(lib, pick, gone) { LibraryView.wall(lib, pick, gone) }
    // 🎬 An edit: its parts in order, on one tile.
    val edit = lib.edits.firstOrNull { it.id == pick.edit }
    val wall = remember(clips, p.wallShuffle, round) { DeskWall(lib, p.wallShuffle && edit == null, asGiven = edit != null, from = clips.filter { clipId(lib, it) !in a.stage.offWall }) }
    val n = wall.tiles(if (edit != null) 1 else p.wallTiles)
    Column(Modifier.fillMaxSize()) {
        if (!full.value) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (edit != null) {
                Text("🎬 ${edit.name.ifBlank { "Edit" }}")
                AllButtons(board)
                TextButton(onClick = { round++ }) { Text("⟳ Start again") }
                TextButton(onClick = { a.stage.wall = WallPick() }) { Text("✕ Back to the wall") }
                FullButton()
                return@Row
            }
            Text("Tiles", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { a.prefs.update { it.copy(wallTiles = (n - 1).coerceAtLeast(1)) } }, enabled = n > 1) { Text("−") }
            Text("$n")
            TextButton(onClick = { a.prefs.update { it.copy(wallTiles = (n + 1).coerceAtMost(TileMath.MAX_TILES)) } }, enabled = n < TileMath.MAX_TILES && n < wall.clips.size) { Text("+") }
            FilterChip(p.wallShuffle, onClick = { a.prefs.update { it.copy(wallShuffle = !it.wallShuffle) } }, label = { Text("🔀 Shuffle") })
            AllButtons(board)
            TextButton(onClick = { round++ }) { Text("⟳ Start again") }
            StarsMenu(pick.stars) { a.stage.wall = pick.copy(stars = it, clips = emptySet()) }
            val tags = remember(lib) { LibraryView.clipTags(lib) }
            if (tags.isNotEmpty()) PickMenu(if (pick.tag.isEmpty()) "🏷 Any tag" else "#${pick.tag}", listOf("") + tags, pick.tag, { if (it.isEmpty()) "Any tag" else "#$it" }) { a.stage.wall = pick.copy(tag = it, clips = emptySet()) }
            if (lib.playlists.isNotEmpty()) PickMenu(
                "📃 " + (lib.playlistById[pick.playlist]?.name ?: "Any playlist"), listOf("") + lib.playlists.map { it.id }, pick.playlist, { lib.playlistById[it]?.name ?: "Any playlist" },
            ) { a.stage.wall = pick.copy(playlist = it, clips = emptySet()) }
            FilterChip(pick.fav, onClick = { a.stage.wall = pick.copy(fav = !pick.fav, clips = emptySet()) }, label = { Text("★ Favorites") })
            if (!pick.isAll) TextButton(onClick = { a.stage.wall = WallPick() }) { Text(if (pick.clips.isEmpty()) "✕ All clips" else "✕ Only the picked clips") }
            if (a.stage.offWall.isNotEmpty()) TextButton(onClick = { bringBack(a); round++ }) { Text("↩ Bring back ${a.stage.offWall.size}") }
            FullButton()
            Text("${wall.clips.size} clips", style = MaterialTheme.typography.bodySmall)
        }
        val missing = Vlc.trouble()
        val client = a.upstream
        when {
            !Vlc.ready -> Starting()
            missing != null -> Message(missing)
            client == null -> Message("Not connected to the phone.")
            wall.isEmpty && !pick.isAll -> Message("No clips match.") { Button(onClick = { a.stage.wall = WallPick() }) { Text("Show all clips") } }
            wall.isEmpty -> Message("No clips yet. Mark clips in a video, here or on the phone, and they show up here.")
            else -> {
                // What each tile shows, so a tile's next clip avoids videos already up.
                val slots = remember(wall, n) { WallSlots(wall, n) }
                Tiles(n) { i, m ->
                    // One player per slot: a slot's next clip plays on the same player.
                    val first = slots[i]
                    if (first != null) key(wall, n) { WallTile(a, client, board, wall, slots, i, first, tileWidth(n), m) }
                }
            }
        }
    }
}

/** ↩ Every clip taken off this wall is on it again, those taken off for good too. */
private fun bringBack(a: Area) {
    val good = a.stage.offWall.filterValues { it }.keys
    if (good.isNotEmpty()) offWall(a, a.library.videos.flatMap { v -> v.clips.map { ClipRow(v, it) } }.filter { it.id in good && it.clip.offWall }, off = false)
    a.stage.offWall.clear()
}

private fun clipId(lib: DeskLibrary, c: ClipRef) = ClipRow.id(lib.midOf(c.video).orEmpty(), c.clip.id)

@Composable
private fun WallTile(a: Area, client: LoopbackProxy.Upstream, board: Board, wall: DeskWall, slots: WallSlots, i: Int, first: ClipRef, maxW: Int, modifier: Modifier) {
    // Keyed on the slot (the caller's key), never on the clip: one libVLC player for the slot.
    val tile = rememberTile(a.players, maxW, Unit) ?: return
    val lib by rememberUpdatedState(a.library)
    var now by remember { mutableStateOf(first) }
    var held by remember { mutableStateOf(false) }
    var list by remember { mutableStateOf(false) }
    var off by remember { mutableStateOf(false) }
    fun start(c: ClipRef) {
        now = c
        val mid = lib.midOf(c.video) ?: return
        val l = a.links()
        tile.player.submit { if (!tile.closed) tile.play(client, l, mid, c.video.size, *Vlc.clipOptions(c.clip.start, c.clip.end, DeskWall.plays(c)), *a.options) }
    }
    fun next() { slots.next(i)?.let(::start) }
    fun takeOff(good: Boolean) {
        val c = now
        val id = clipId(lib, c)
        // Left out here first: the wall then isn't built again when the phone's library says so too.
        a.stage.offWall[id] = good
        val gone = { x: ClipRef -> clipId(lib, x) == id }
        if (good) {
            val row = lib.midOf(c.video)?.let { lib.byMid[it] }?.let { v -> v.clip(c.clip.id)?.let { ClipRow(v, it) } }
            if (row == null || !offWall(a, listOf(row), off = true)) a.stage.offWall[id] = false
        }
        wall.drop(gone)
        slots.forget(gone)
        held = false
        next()
    }
    DisposableEffect(tile) {
        board.tiles[i] = tile
        // On libVLC's thread: the queue is read on the window's thread, then the clip starts.
        tile.onFinished = { javax.swing.SwingUtilities.invokeLater { if (!tile.closed) { if (held) start(now) else next() } } }
        start(now)
        onDispose { tile.onFinished = null; if (board.tiles[i] === tile) board.tiles.remove(i); if (board.loud == i) board.loud = null }
    }
    LaunchedEffect(tile, board.loud == i, a.prefs.values.volume) { tile.sound(board.loud == i, a.prefs.values.volume) }
    val hover = remember { MutableInteractionSource() }
    val over by hover.collectIsHoveredAsState()
    val v = lib.midOf(now.video)?.let { lib.byMid[it] }
    Box(modifier.hoverable(hover).clickable { next() }) {
        Picture(tile, v?.look ?: Look(), Modifier.fillMaxSize())
        if (tile.failed) Badge("⚠ Can't play this clip. Trying the next one…", Modifier.align(Alignment.Center))
        Badge((if (board.loud == i) "🔊 " else "") + (if (held) "📌 " else "") + (now.clip.name.ifBlank { now.video.name }), Modifier.align(Alignment.TopStart))
        if (over || list || off) Bar {
            Small("⏮", enabled = slots.canGoBack(i)) { slots.back(i)?.let(::start) }
            Small(if (tile.going) "⏸" else "▶") { tile.togglePause() }
            Small("⏭") { next() }
            Small("📌", on = held) { held = !held }
            Small(if (board.loud == i) "🔊" else "🔇", on = board.loud == i) { board.loud = if (board.loud == i) null else i }
            Box {
                Small("▤") { list = true }
                DropdownMenu(list, onDismissRequest = { list = false }) {
                    val all = remember(wall) { wall.clips.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start })) }
                    for (c in all.take(MAX_LIST)) Item("${c.video.name}  ·  ${Format.clipTitle(c.clip)}", { list = false }) { slots.put(i, c); start(c) }
                    if (all.size > MAX_LIST) Text("And ${all.size - MAX_LIST} more: use the ✂ Clips tab to pick from all.", Modifier.padding(12.dp))
                }
            }
            if (v != null && a.stage.wall.edit.isEmpty()) Small("⤢ Big") { a.play(v, clip = now.clip.id) }
            if (a.stage.wall.edit.isEmpty()) Box {
                Small("✕ Off the wall") { off = true }
                DropdownMenu(off, onDismissRequest = { off = false }) {
                    Item("✕ For now", { off = false }) { takeOff(false) }
                    Item("✕ For good, on the phone too", { off = false }) { takeOff(true) }
                }
            }
        }
    }
}

/** How many clips a tile's list shows. */
private const val MAX_LIST = 200
