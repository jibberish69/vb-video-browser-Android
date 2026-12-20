package app.videobrowser.desk

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
 * (with [Vlc.MISSING] shown) when there's no libVLC.
 */
@Composable
internal fun rememberTile(players: Players, maxW: Int, key: Any?): VlcTile? {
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
internal fun Starting() = Message("Starting VLC…") { androidx.compose.material3.CircularProgressIndicator() }
