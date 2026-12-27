package app.videobrowser.desk

import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.clip.ClipAction
import app.videobrowser.desk.clip.ClipPanel
import app.videobrowser.desk.clip.ClipSession
import app.videobrowser.desk.clip.Filmstrip
import app.videobrowser.desk.clip.KeysTable
import app.videobrowser.desk.clip.Marking
import app.videobrowser.desk.clip.clipKeys
import app.videobrowser.desk.screens.Save
import app.videobrowser.desk.screens.SaveVideoDialog
import app.videobrowser.player.data.Look
import app.videobrowser.player.player.LookMath
import app.videobrowser.player.util.Format
import kotlinx.coroutines.delay

/* ---------- 📺 a player ---------- */

/** Draws [tile]'s pictures. */
@Composable
internal fun Picture(tile: VlcTile?, look: Look, modifier: Modifier = Modifier) {
    // Read while drawing: a new frame draws again, and nothing else is worked out anew.
    Canvas(modifier.background(Color.Black).clipToBounds()) { tile?.sink?.let { s -> s.frame?.let { picture(it, s.aspect, look) } } }
}

/**
 * A libVLC player for as long as the screen shows it (a new one only when [key] changes), or null
 * (with [Vlc.MISSING] shown) when there's no libVLC. [keepFrames]: it can step back (the big player).
 */
@Composable
internal fun rememberTile(players: Players, maxW: Int, key: Any?, keepFrames: Boolean = false): VlcTile? {
    if (!Vlc.ready) return null
    val factory = Vlc.factory.getOrNull() ?: return null
    val tile = remember(key) { VlcTile(factory, maxW, keepFrames).also(players::register) }
    DisposableEffect(tile) { onDispose { players.unregister(tile) } }
    return tile
}

/** The speeds the menus offer. */
internal val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)

/** ⛶ Fills the screen, or leaves it. */
@Composable
internal fun FullButton() {
    val full = LocalFullScreen.current
    TextButton(onClick = { full.value = !full.value }, Modifier.focusProperties { canFocus = false }) { Text(if (full.value) "⛶ Leave full screen" else "⛶ Full screen") }
}

/** Leaves full screen when the screen that offered it closes. */
@Composable
internal fun LeaveFull() {
    val full = LocalFullScreen.current
    DisposableEffect(Unit) { onDispose { full.value = false } }
}

/**
 * ▶ One video, big, read through the area's upstream: play and pause, seek, sound and volume,
 * speed, the video before and after, what happens at its end, turning, tracks, full screen.
 *
 * The keyboard marks clips here as in a video editor (ROADMAP-5 §4, `KeyMap`), for the phone's
 * public videos and, while it's open, the private area's ([Marking.of]).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerScreen(a: Area, opened: DeskVideo) {
    val v = a.library.byMid[opened.mid] ?: opened
    val players = a.players
    val client = a.upstream
    val back = { a.open(null) }
    val full = LocalFullScreen.current
    LeaveFull()
    Column(Modifier.fillMaxSize()) {
        val missing = Vlc.trouble()
        if (!Vlc.ready || missing != null || client == null) {
            Row(Modifier.fillMaxWidth().padding(8.dp)) { TextButton(onClick = back) { Text("← Back") } }
            if (!Vlc.ready) Starting() else Message(missing ?: "Not connected to the phone.")
            return@Column
        }
        val tile = rememberTile(players, 1920, v.mid, keepFrames = true) ?: return@Column
        val marking = remember(players, v.mid) { Marking.of(players) }
        val session = remember(tile) { ClipSession(v.mid, tile, v, { marking?.queue }) }
        val sound = a.prefs.values
        LaunchedEffect(tile, sound.muted, sound.volume) { tile.sound(!sound.muted, sound.volume) }
        LaunchedEffect(tile) {
            val clip = a.stage.clip.takeIf { it.isNotEmpty() }?.let { id -> session.clips.firstOrNull { it.id == id } }
            a.stage.clip = ""
            val start = clip?.start ?: a.stage.startOf(v)
            val l = a.links()
            tile.player.submit { if (!tile.closed) tile.play(client, l, v.mid, v.ref.size, ":start-time=${Vlc.secs(start)}", *a.options) }
            // Opened from the ✂ Clips list: that clip, over and over.
            if (clip != null) { session.pick(clip); session.act(ClipAction.LOOP) }
        }
        KeepPlace(a, v.mid, tile)
        // The length the phone has; libVLC's own while it has none.
        val known = v.ref.durationMs.takeIf { it > 0 } ?: tile.lengthMs
        val strip = remember(tile, known) { if (marking != null && known > 0) Filmstrip(known, { at -> marking.thumb(v.mid, at) }) else null }
        LaunchedEffect(strip) { strip?.load() }
        DisposableEffect(session, strip) { marking?.showing(session, strip); onDispose { strip?.wipe() } }
        DisposableEffect(session) { onDispose { marking?.showing(null, null); session.wipe() } }
        LaunchedEffect(marking) { marking?.follow() }
        if (marking != null) {
            // The video as the phone has it now: a change made there shows here too. One that isn't in
            // this area any more (deleted, or made private) can't be read either: the player closes.
            val rev = marking.rev
            LaunchedEffect(session, rev) {
                if (rev.isEmpty()) return@LaunchedEffect
                val now = marking.video(v.mid)
                session.sync(now, rev)
                if (now == null) back()
            }
        }
        val step = { way: Int -> a.stage.beside(a.library, v.mid, way)?.let(a.open); Unit }
        val after = if (a.stage.inTurn) DeskPrefs.After.NEXT else sound.after
        // B goes back to A while looping; else the end of the video (or of a clip) does what was chosen.
        LaunchedEffect(session, after) {
            snapshotFlow { tile.shownMs to tile.ended }.collect { (at, ended) ->
                session.tick()
                if (session.looping || tile.failed) return@collect
                if (after == DeskPrefs.After.CLIPS && tile.going) LibraryView.toClip(session.clips, at)?.let(tile::seek)
                if (ended) when (after) {
                    DeskPrefs.After.REPEAT, DeskPrefs.After.CLIPS -> tile.resume()
                    DeskPrefs.After.NEXT -> if (a.stage.beside(a.library, v.mid, 1) != null) step(1)
                    DeskPrefs.After.STOP -> {}
                }
            }
        }
        val focus = remember { FocusRequester() }
        // Kept on the phone; one it can't keep lasts as long as this player.
        var mine by remember(v.mid) { mutableStateOf<Look?>(null) }
        val look = mine ?: v.look
        val turnTo = { l: Look -> mine = if (a.has(Ops.OPS2) && a.editor.look(v.mid, l)) null else l }
        val louder = { d: Int -> a.prefs.update { it.copy(muted = false, volume = (it.volume + d).coerceIn(0, 200)) } }
        val keys = { e: KeyEvent ->
            if (e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) false
            else playerKey(e)?.let { k ->
                if (e.type == KeyEventType.KeyDown) when (k) {
                    PlayerKey.PLAY -> session.playPause()
                    PlayerKey.NEXT -> step(1)
                    PlayerKey.BACK -> step(-1)
                    PlayerKey.FULL -> full.value = !full.value
                    PlayerKey.SOUND -> a.prefs.update { it.copy(muted = !it.muted) }
                    PlayerKey.LOUDER -> louder(5)
                    PlayerKey.QUIETER -> louder(-5)
                }
                true
            } ?: false
        }
        // The bars come back over the picture when the mouse moves, in full screen.
        var moved by remember { mutableStateOf(0) }
        var bars by remember { mutableStateOf(true) }
        LaunchedEffect(moved, full.value) { bars = true; delay(BARS_MS); bars = false }
        val screen: @Composable (Modifier) -> Unit = { m ->
            Box(
                m.onPointerEvent(PointerEventType.Move) { moved++ }
                    .onPointerEvent(PointerEventType.Scroll) { e -> louder(if ((e.changes.firstOrNull()?.scrollDelta?.y ?: 0f) < 0) 5 else -5) }
                    .pointerInput(session) { detectTapGestures(onDoubleTap = { full.value = !full.value }, onTap = { runCatching { focus.requestFocus() }; session.playPause() }) },
                Alignment.Center,
            ) {
                Picture(tile, look, Modifier.fillMaxSize())
                if (session.helpShown) KeysTable()
                if (tile.failed) Badge("This video can't be played here.")
            }
        }
        val controls: @Composable () -> Unit = {
            SeekRow(tile, session, v.ref.durationMs)
            Buttons(a, v, tile, session, look, turnTo, step)
        }
        Column(Modifier.weight(1f).fillMaxWidth().onPreviewKeyEvent(keys).clipKeys(session, tile, focus)) {
            if (full.value) Box(Modifier.fillMaxSize()) {
                screen(Modifier.fillMaxSize())
                if (bars || !tile.going) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0xB0000000))) { controls() }
            } else {
                Title(a, v, step, back)
                screen(Modifier.weight(1f).fillMaxWidth())
                controls()
                if (marking != null) ClipPanel(session, strip, marking, tile, look, maxOf(tile.lengthMs, v.ref.durationMs))
            }
        }
    }
}

internal enum class PlayerKey { PLAY, NEXT, BACK, FULL, SOUND, LOUDER, QUIETER }

/** What a key without Ctrl or Alt does in the player, besides marking (`KeyMap`); null: not one of these. */
internal fun playerKey(e: KeyEvent): PlayerKey? = when (e.key) {
    Key.Spacebar -> PlayerKey.PLAY
    Key.N -> PlayerKey.NEXT
    Key.P -> PlayerKey.BACK
    Key.F -> PlayerKey.FULL
    Key.U -> PlayerKey.SOUND
    Key.Plus, Key.NumPadAdd, Key.Equals -> PlayerKey.LOUDER
    Key.Minus, Key.NumPadSubtract -> PlayerKey.QUIETER
    else -> null
}

/** How long the bars stay over the picture in full screen after the mouse moved. */
private const val BARS_MS = 3_000L

@Composable
private fun Title(a: Area, v: DeskVideo, step: (Int) -> Unit, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val still = Modifier.focusProperties { canFocus = false }
        TextButton(onClick = onBack, still) { Text("← Back") }
        val q = a.stage.queue
        val at = q.indexOf(v.mid)
        if (q.size > 1 && at >= 0) {
            TextButton(onClick = { step(-1) }, still) { Text("⏮") }
            Text("${at + 1} of ${q.size}", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { step(1) }, still) { Text("⏭") }
        }
        Text(v.ref.name, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = { a.editor.favorite(listOf(v.mid), !v.fav) }, still) { Text(if (v.fav) "★" else "☆") }
        FullButton()
    }
}

/** Play or pause, the time of the frame on screen, the seek bar, and sound. */
@Composable
private fun SeekRow(tile: VlcTile, session: ClipSession, knownMs: Long) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val length = tile.lengthMs.takeIf { it > 0 } ?: knownMs
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Format.hundredths(tile.shownMs), style = MaterialTheme.typography.bodySmall, color = Color.White)
        Slider(
            value = dragging ?: if (length > 0) (tile.shownMs.toFloat() / length).coerceIn(0f, 1f) else 0f,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { tile.seek((it * length).toLong()) }; dragging = null },
            modifier = Modifier.weight(1f).focusProperties { canFocus = false },
        )
        Text(if (dragging != null) Format.dur((dragging!! * length).toLong()) else Format.dur(length), style = MaterialTheme.typography.bodySmall, color = Color.White)
    }
}

@Composable
private fun Buttons(a: Area, v: DeskVideo, tile: VlcTile, session: ClipSession, look: Look, onLook: (Look) -> Unit, step: (Int) -> Unit) {
    val still = Modifier.focusProperties { canFocus = false }
    val p = a.prefs.values
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { tile.seek((tile.shownMs - 10_000).coerceAtLeast(0)) }, still) { Text("−10 s") }
        Button(onClick = session::playPause, still) { Text(if (tile.going) "⏸" else "▶") }
        TextButton(onClick = { tile.seek(tile.shownMs + 10_000) }, still) { Text("+10 s") }
        if (LocalFullScreen.current.value && a.stage.queue.size > 1) {
            TextButton(onClick = { step(-1) }, still) { Text("⏮") }
            TextButton(onClick = { step(1) }, still) { Text("⏭") }
        }
        TextButton(onClick = { a.prefs.update { it.copy(muted = !it.muted) } }, still) { Text(if (p.muted) "🔇 Sound off" else "🔊 ${p.volume}%") }
        Slider(
            p.volume / 200f, { x -> a.prefs.update { it.copy(volume = (x * 200).toInt(), muted = false) } },
            Modifier.width(120.dp).focusProperties { canFocus = false },
        )
        PickMenu("⏩ ${Format.speed(session.usual)}", SPEEDS, session.usual, Format::speed, session::playAt)
        if (a.stage.inTurn) TextButton(onClick = { a.stage.inTurn = false }, still) { Text("⏭ One after another ✕") }
        else PickMenu(p.after.label, DeskPrefs.After.entries, p.after, { it.label }) { x -> a.prefs.update { it.copy(after = x) } }
        PictureMenu(tile, look, onLook)
        if (LocalFullScreen.current.value) FullButton()
        if (!a.secret) SaveFrame(tile, v, look, session)
        a.jobs?.let { jobs ->
            var saving by remember(session) { mutableStateOf<Save?>(null) }
            // Never focused: the keyboard stays with the clips.
            session.selected?.let { c -> TextButton(onClick = { saving = Save.OfClip(v, c) }, still) { Text("🎬 Save this clip as a video") } }
            saving?.let { s -> SaveVideoDialog(jobs, s, a.pc()) { saving = null } }
        }
    }
}

/** ⏯ Notes where [tile] is in the video [mid] when its screen closes, or just before the owner locks the area. */
@Composable
internal fun KeepPlace(a: Area, mid: String, tile: VlcTile) = DisposableEffect(tile) {
    val note = a.leaving(mid) { tile.shownMs }
    a.stage.leavers += note
    onDispose { a.stage.leavers -= note; note() }
}

/** ↻ Turning, mirroring and the picture's shape (kept on the phone), and the sound and subtitle tracks when there are several. */
@Composable
private fun PictureMenu(tile: VlcTile, look: Look, onLook: (Look) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, Modifier.focusProperties { canFocus = false }) { Text("🖼 Picture ▾") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            val close = { open = false }
            Item("↻ Turn right", close) { onLook(look.copy(turn = (look.turn + 90) % 360)) }
            Item("↺ Turn left", close) { onLook(look.copy(turn = (look.turn + 270) % 360)) }
            Item((if (look.mirror) "☑" else "☐") + " Mirror", close) { onLook(look.copy(mirror = !look.mirror)) }
            HorizontalDivider()
            for ((shape, name) in LookMath.shapes) Item((if (shape == look.shape) "● " else "") + name, close) { onLook(look.copy(shape = shape)) }
            val sounds = tile.soundTracks()
            if (sounds.size > 1) { HorizontalDivider(); for (t in sounds) Item((if (t.picked) "● " else "") + "🔊 ${t.name}", close) { tile.pickSound(t.id) } }
            val subs = tile.subtitles()
            if (subs.any { it.id != -1 }) { HorizontalDivider(); for (t in subs) Item((if (t.picked) "● " else "") + "💬 ${t.name}", close) { tile.pickSubtitles(t.id) } }
        }
    }
}

/** 📷 Keeps the picture on screen as a file in Pictures\VB Desk (public videos only: nothing private is ever written to this PC). */
@Composable
private fun SaveFrame(tile: VlcTile, v: DeskVideo, look: Look, session: ClipSession) = TextButton(
    onClick = {
        val at = tile.shownMs
        session.say(tile.sink.frame?.let { f -> runCatching { Snapshot.save(f, tile.sink.aspect, look, v.ref.name, at) }.fold({ "📷 Saved in ${it.parent}" }, { "This PC couldn't save the picture (${it::class.simpleName})" }) } ?: "No picture yet")
    },
    Modifier.focusProperties { canFocus = false },
) { Text("📷 Save this picture") }

/** libVLC is still loading (the first moments after VB Desk opens). */
@Composable
internal fun Starting() = Message("Starting VLC…") { CircularProgressIndicator() }
