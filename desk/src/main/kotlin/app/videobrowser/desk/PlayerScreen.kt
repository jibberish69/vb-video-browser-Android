package app.videobrowser.desk

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.clip.ClipPanel
import app.videobrowser.desk.clip.ClipSession
import app.videobrowser.desk.clip.Filmstrip
import app.videobrowser.desk.clip.KeysTable
import app.videobrowser.desk.clip.Marking
import app.videobrowser.desk.clip.clipKeys
import app.videobrowser.desk.screens.Jobs
import app.videobrowser.desk.screens.Save
import app.videobrowser.desk.screens.SaveVideoDialog
import androidx.compose.ui.focus.focusProperties
import app.videobrowser.player.data.Look
import app.videobrowser.player.util.Format

/* ---------- 📺 a player ---------- */

/** Draws [tile]'s pictures. */
@Composable
internal fun Picture(tile: VlcTile?, look: Look, modifier: Modifier = Modifier) {
    Box(modifier.background(Color.Black), Alignment.Center) {
        tile?.sink?.frame?.let { Image(it, null, Modifier.fillMaxSize().look(look), contentScale = ContentScale.Fit) }
    }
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

/** ▶ One of the phone's public videos, big. */
@Composable
internal fun PlayerScreen(app: DeskApp, v: DeskVideo, jobs: Jobs?, onBack: () -> Unit) =
    PlayerScreen(app, app.client, { app.links() }, v, emptyArray(), jobs, onBack = onBack)

/**
 * ▶ One video, big, with play/pause, a seek bar and sound, read through [upstream] (or [links]'
 * loopback link, see [Vlc.useLinks]); [options] go to libVLC with the media.
 *
 * The keyboard marks clips here as in a video editor (ROADMAP-5 §4, [KeyMap]), for the phone's
 * public videos and, while it's open, the private area's ([Marking.of]).
 */
@Composable
internal fun PlayerScreen(
    players: Players,
    upstream: LoopbackProxy.Upstream?,
    links: () -> LoopbackProxy?,
    v: DeskVideo,
    options: Array<String>,
    /** 🎬 Saves the selected clip as a video ([pc]: inside the private area open now); null: no button. */
    jobs: Jobs? = null,
    pc: () -> PrivateClient? = { null },
    onBack: () -> Unit,
) {
    val client = upstream
    Column(Modifier.fillMaxSize()) {
        val missing = Vlc.trouble()
        if (!Vlc.ready || missing != null || client == null) {
            Title(v, onBack)
            if (!Vlc.ready) Starting() else Message(missing ?: "Not connected to the phone.")
            return@Column
        }
        val tile = rememberTile(players, 1920, v.mid, keepFrames = true) ?: return@Column
        LaunchedEffect(tile) {
            val l = links()
            tile.player.submit { if (!tile.closed) tile.play(client, l, v.mid, v.ref.size, ":start-time=${Vlc.secs(v.pos)}", *options) }
        }
        val marking = remember(players, v.mid) { Marking.of(players) }
        val session = remember(tile) { ClipSession(v.mid, tile, v, { marking?.queue }) }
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
                if (now == null) onBack()
            }
            // B goes back to A while looping.
            LaunchedEffect(session) { snapshotFlow { tile.shownMs to tile.ended }.collect { session.tick() } }
        }
        val focus = remember { FocusRequester() }
        Column(Modifier.weight(1f).fillMaxWidth().clipKeys(session, tile, focus)) {
            Title(v, onBack)
            Box(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { runCatching { focus.requestFocus() } } }, Alignment.Center) {
                Picture(tile, v.look, Modifier.fillMaxSize())
                if (session.helpShown) KeysTable()
            }
            SeekRow(tile, session, v.ref.durationMs)
            if (tile.failed) Text("This video can't be played here.", Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
            if (marking != null) ClipPanel(session, strip, marking, tile, v.look, maxOf(tile.lengthMs, v.ref.durationMs))
            if (jobs != null) SaveClip(session, v, jobs, pc)
        }
    }
}

/** 🎬 Saves the selected clip as a video, here or on the phone. */
@Composable
private fun SaveClip(session: ClipSession, v: DeskVideo, jobs: Jobs, pc: () -> PrivateClient?) {
    var saving by remember(session) { mutableStateOf<Save?>(null) }
    // Never focused: the keyboard stays with the clips.
    session.selected?.let { c -> TextButton(onClick = { saving = Save.OfClip(v, c) }, Modifier.focusProperties { canFocus = false }) { Text("🎬 Save this clip as a video") } }
    saving?.let { s -> SaveVideoDialog(jobs, s, pc()) { saving = null } }
}

@Composable
private fun Title(v: DeskVideo, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("← Videos") }
        Text(v.ref.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Play or pause, the time of the frame on screen, the seek bar, and sound. */
@Composable
private fun SeekRow(tile: VlcTile, session: ClipSession, knownMs: Long) {
    var muted by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val length = tile.lengthMs.takeIf { it > 0 } ?: knownMs
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = session::playPause) { Text(if (tile.going) "⏸" else "▶") }
        Text(Format.hundredths(tile.shownMs), style = MaterialTheme.typography.bodySmall)
        Slider(
            value = dragging ?: if (length > 0) (tile.shownMs.toFloat() / length).coerceIn(0f, 1f) else 0f,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { tile.seek((it * length).toLong()) }; dragging = null },
            modifier = Modifier.weight(1f),
        )
        Text(Format.dur(length), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { muted = !muted; tile.mute(muted) }) { Text(if (muted) "🔇" else "🔊") }
    }
}

/** libVLC is still loading (the first moments after VB Desk opens). */
@Composable
internal fun Starting() = Message("Starting VLC…") { androidx.compose.material3.CircularProgressIndicator() }
