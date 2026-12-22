package app.videobrowser.desk.clip

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Look
import app.videobrowser.player.util.Format
import kotlinx.coroutines.delay

/** A key event on the player: into [keys], and what it means to [session]. True when it's used up. */
internal fun clipKey(e: KeyEvent, keys: KeyMap, session: ClipSession, player: Transport): Boolean = when (e.type) {
    KeyEventType.KeyDown -> {
        val c = e.utf16CodePoint.takeIf { it in 0x20..0xFFFE }?.toChar()
        val hit = keys.down(e.key, c, e.isShiftPressed, e.isCtrlPressed, e.isAltPressed || e.isMetaPressed, paused = !player.going)
        hit?.action?.let(session::act)
        hit != null
    }
    KeyEventType.KeyUp -> keys.up(e.key)
    else -> false
}

/**
 * The player's keys on this box, before its buttons see them (Enter and Tab are the player's here).
 * The keyboard stays with it: whatever inside had the focus and went, it comes back to the box.
 */
@Composable
internal fun Modifier.clipKeys(session: ClipSession, player: Transport, focus: FocusRequester): Modifier {
    val keys = remember(session) { KeyMap() }
    var held by remember { mutableStateOf(false) }
    val here = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(session, here, held) { if (!here) keys.clear() else if (!held) runCatching { focus.requestFocus() } }
    return onPreviewKeyEvent { clipKey(it, keys, session, player) }
        .onFocusChanged { held = it.hasFocus }.focusRequester(focus).focusable()
}

/** ✂ Under the video: the filmstrip, A and B, the clips, and whether the phone has everything. */
@Composable
internal fun ClipPanel(session: ClipSession, strip: Filmstrip?, marking: Marking, player: Transport, look: Look, lengthMs: Long) {
    LaunchedEffect(session) { while (true) { delay(500); session.settle(marking.reading) } }
    LaunchedEffect(marking.queueNotice) { marking.queueNotice?.let { session.say(it); marking.heard() } }
    LaunchedEffect(session.noticeNo) { if (session.notice != null) { delay(NOTICE_MS); session.notice = null } }
    // Long enough for everything on it, whatever length the phone has for the video (4.21.1).
    val span = maxOf(lengthMs, session.clips.maxOfOrNull { it.end } ?: 0, session.marks.lastOrNull() ?: 0, maxOf(session.a ?: 0, session.b ?: 0))
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        if (span > 0) Strip(session, strip, player, look, span)
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val small = MaterialTheme.typography.bodySmall
            Text("A " + (session.a?.let(Format::hundredths) ?: "–") + "   B " + (session.b?.let(Format::hundredths) ?: "–"), style = small)
            if (session.looping) Text("🔁 A–B", style = small)
            if (session.speed > 1) Text("${session.speed}×", style = small)
            session.selected?.let { Text("✂ ${Format.clipTitle(it)} " + "★".repeat(it.rating), style = small, maxLines = 1) }
            session.notice?.let { Text(it, style = small, color = MaterialTheme.colorScheme.primary, maxLines = 1) }
            Spacer(Modifier.weight(1f))
            Text(marking.refused ?: ClipSession.waitingText(marking.waiting), style = small, maxLines = 1)
            TextButton(onClick = { session.act(ClipAction.HELP) }) { Text("⌨ Keys (?)") }
        }
        if (session.clips.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // Never focused: a deleted clip's button would take the keyboard with it.
            for (c in session.clips.take(100)) TextButton(onClick = { session.pick(c) }, Modifier.focusProperties { canFocus = false }) {
                Text("✂ " + Format.clipTitle(c), color = if (session.isSelected(c)) SELECTED else MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** The pictures, with the clips along the bottom, the marks, A to B, and where the player is. A click or drag goes there. */
@Composable
private fun Strip(session: ClipSession, strip: Filmstrip?, player: Transport, look: Look, span: Long) {
    val spanNow by rememberUpdatedState(span)
    Canvas(
        Modifier.fillMaxWidth().height(64.dp).background(Color.Black).pointerInput(session) {
            awaitEachGesture {
                fun go(x: Float) = player.seek((x / size.width * spanNow).toLong().coerceIn(0, spanNow))
                val d = awaitFirstDown()
                go(d.position.x)
                var to: Float? = null
                while (true) {
                    val e = awaitPointerEvent()
                    val p = e.changes.firstOrNull { it.id == d.id } ?: break
                    // Dragging only goes there at the end: each seek reads the video from the phone again.
                    if (p.position != p.previousPosition) to = p.position.x
                    if (!p.pressed) break
                }
                to?.let(::go)
            }
        },
    ) {
        fun x(ms: Long) = ms.toFloat() / span * size.width
        if (strip != null && strip.durationMs > 0) {
            val w = x(strip.durationMs) / Filmstrip.COUNT
            for (i in 0 until Filmstrip.COUNT) strip[i]?.let { cover(it, look, Offset(i * w, 0f), Size(w, size.height)) }
        }
        val a = session.a
        val b = session.b
        if (a != null && b != null) drawRect(AB.copy(alpha = 0.3f), Offset(x(a), 0f), Size(x(b) - x(a), size.height))
        val bar = 8.dp.toPx()
        for (c in session.clips) drawClip(c, session.isSelected(c), x(c.start), x(c.end), bar)
        for (m in session.marks) drawRect(MARK, Offset(x(m) - 1, 0f), Size(2.dp.toPx(), size.height * 0.4f))
        for (e in listOfNotNull(a, b)) drawRect(AB, Offset(x(e) - 1, 0f), Size(2.dp.toPx(), size.height))
        drawRect(Color.White, Offset(x(player.shownMs.coerceAtMost(span)) - 1, 0f), Size(2.dp.toPx(), size.height))
    }
}

private fun DrawScope.drawClip(c: Clip, selected: Boolean, from: Float, to: Float, bar: Float) =
    drawRect((if (selected) SELECTED else CLIP).copy(alpha = if (c.on) 0.9f else 0.4f), Offset(from, size.height - bar), Size((to - from).coerceAtLeast(2f), bar))

/** [img] filling the box at [at], turned and mirrored as the video is. */
private fun DrawScope.cover(img: ImageBitmap, look: Look, at: Offset, box: Size) {
    val w = if (look.sideways) img.height else img.width
    val h = if (look.sideways) img.width else img.height
    if (w <= 0 || h <= 0) return
    val s = maxOf(box.width / w, box.height / h)
    val mid = Offset(at.x + box.width / 2, at.y + box.height / 2)
    val iw = (img.width * s).toInt() + 1
    val ih = (img.height * s).toInt() + 1
    clipRect(at.x, at.y, at.x + box.width, at.y + box.height) {
        withTransform({ scale(if (look.mirror) -1f else 1f, 1f, mid); rotate(look.turn.toFloat(), mid) }) {
            drawImage(img, dstOffset = IntOffset((mid.x - iw / 2f).toInt(), (mid.y - ih / 2f).toInt()), dstSize = IntSize(iw, ih))
        }
    }
}

/** ⌨ The table of keys (**?**). */
@Composable
internal fun KeysTable(modifier: Modifier = Modifier) {
    Column(modifier.background(Color(0xEE101418), RoundedCornerShape(12.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for ((k, what) in KeyMap.TABLE) Row {
            Text(k, Modifier.width(200.dp), color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Text(what, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private const val NOTICE_MS = 4_000L
private val AB = Color(0xFF4FC3F7)
private val CLIP = Color(0xFF81C784)
private val SELECTED = Color(0xFFFFB74D)
private val MARK = Color(0xFFFFEB3B)
