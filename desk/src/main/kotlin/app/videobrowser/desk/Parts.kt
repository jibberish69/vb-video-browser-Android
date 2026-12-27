package app.videobrowser.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.clip.Marking
import app.videobrowser.desk.secure.FindKeys
import app.videobrowser.player.data.Look
import app.videobrowser.player.player.LookMath
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 🖼 [img] as big as fits, in its own shape [aspect] (width over height; 0: the image's), then as
 * [look] has it on the phone too: its shape forced, turned, and mirrored left to right.
 */
internal fun DrawScope.picture(img: ImageBitmap, aspect: Float, look: Look) {
    val (w, h) = shownSize(img, aspect, look, size.width, size.height)
    val dst = if (look.sideways) IntSize(h, w) else IntSize(w, h)
    withTransform({
        translate(size.width / 2, size.height / 2)
        if (look.mirror) scale(-1f, 1f, Offset.Zero)
        rotate(look.turn.toFloat(), Offset.Zero)
    }) { drawImage(img, dstOffset = IntOffset(-dst.width / 2, -dst.height / 2), dstSize = dst) }
}

/** How big [img] is shown in [maxW]×[maxH], turned as [look] says. */
internal fun shownSize(img: ImageBitmap, aspect: Float, look: Look, maxW: Float, maxH: Float): Pair<Int, Int> {
    val r = LookMath.aspect(if (aspect > 0) aspect else img.width.toFloat() / img.height, look) ?: (maxW / maxH)
    val w = minOf(maxW, maxH * r)
    return w.roundToInt().coerceAtLeast(1) to (w / r).roundToInt().coerceAtLeast(1)
}

/**
 * ⌨ A line read from raw key events into [keys], drawn as plain text. Not a text field, so no text
 * input session starts (Compose turns the window's input methods off then), and nothing can be
 * pasted, copied or undone: what's typed about private videos never reaches an IME, text
 * suggestions or the clipboard. [grab]: takes the keyboard at once.
 */
@Composable
internal fun KeyField(keys: FindKeys, icon: String, hint: String, modifier: Modifier = Modifier, grab: Boolean = false, onEnter: () -> Unit = {}) {
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    if (grab) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val line = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Box(
        modifier.height(56.dp).padding(top = 6.dp)
            .border(1.dp, line, RoundedCornerShape(4.dp))
            .pointerInput(Unit) { detectTapGestures { runCatching { focus.requestFocus() } } }
            .focusRequester(focus).onFocusChanged { focused = it.isFocused }.focusable()
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when {
                    e.key == Key.Backspace -> { keys.back(); true }
                    e.key == Key.Escape && keys.text.isNotEmpty() -> { keys.clear(); true }
                    e.key == Key.Enter || e.key == Key.NumPadEnter -> { onEnter(); true }
                    e.isCtrlPressed || e.isAltPressed || e.isMetaPressed -> false
                    else -> e.utf16CodePoint.takeIf { it in 1..0xFFFF }?.let { keys.type(it.toChar()) } ?: false
                }
            }
            .padding(horizontal = 12.dp),
        Alignment.CenterStart,
    ) {
        val t = keys.text
        Text(
            if (t.isEmpty() && !focused) "$icon $hint (click, then type)" else "$icon $t" + if (focused) "▏" else "",
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (t.isEmpty() && !focused) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** 🔎 The find box of a list; [secret]: key by key ([KeyField]). Gives what's typed. */
@Composable
internal fun findBox(secret: Boolean, place: ListPlace): String {
    if (secret) KeyField(place.keys, "🔎", "Find", Modifier.width(280.dp))
    else OutlinedTextField(place.typed, { place.typed = it }, label = { Text("🔎 Find") }, singleLine = true, modifier = Modifier.width(280.dp))
    return if (secret) place.keys.text else place.typed
}

/** ✎ Asks for a line of text ([secret]: key by key, never through a text field). */
@Composable
internal fun AskText(title: String, secret: Boolean, start: String = "", ok: String = "Save", blankToo: Boolean = false, max: Int = Ops.MAX_NAME, note: String = "", close: () -> Unit, done: (String) -> Unit) {
    var typed by remember { mutableStateOf(start) }
    val keys = remember { FindKeys(max).apply { set(start) } }
    val text = if (secret) keys.text else typed
    val focus = remember { FocusRequester() }
    fun save() { if (blankToo || text.isNotBlank()) { close(); done(text.trim()) } }
    AlertDialog(
        onDismissRequest = close, title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (secret) KeyField(keys, "✎", "Type here", Modifier.fillMaxWidth(), grab = true, onEnter = ::save)
                else OutlinedTextField(
                    typed, { typed = it.take(max) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) { save(); true } else false
                    },
                )
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall)
            }
            if (!secret) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        },
        confirmButton = { TextButton(onClick = ::save, enabled = blankToo || text.isNotBlank()) { Text(ok) } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** 🏷 Tags to tick, and a line for new ones. [common] is ticked at first; [done] gets what is ticked at the end. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TagsDialog(title: String, secret: Boolean, known: List<String>, common: Set<String>, close: () -> Unit, done: (Set<String>) -> Unit) {
    var all by remember { mutableStateOf((common.sorted() + known).distinct()) }
    var on by remember { mutableStateOf(common) }
    var typed by remember { mutableStateOf("") }
    val keys = remember { FindKeys(Ops.MAX_NAME) }
    fun take(): Set<String> {
        val new = LibraryView.tags(if (secret) keys.text else typed)
        all = (all + new).distinct()
        on = on + new
        typed = ""
        keys.clear()
        return on
    }
    AlertDialog(
        onDismissRequest = close, title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (secret) KeyField(keys, "🏷", "New tags, with commas", Modifier.fillMaxWidth(), onEnter = { take() })
                else OutlinedTextField(
                    typed, { typed = it }, label = { Text("New tags, with commas") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { e -> if (e.type == KeyEventType.KeyDown && e.key == Key.Enter) { take(); true } else false },
                )
                FlowRow(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (t in all.take(200)) FilterChip(t in on, onClick = { on = if (t in on) on - t else on + t }, label = { Text("#$t", maxLines = 1) })
                }
            }
        },
        confirmButton = { TextButton(onClick = { val chosen = take(); close(); done(chosen) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** Asks before something is deleted. */
@Composable
internal fun Sure(title: String, text: String, ok: String, close: () -> Unit, done: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton(onClick = { close(); done() }) { Text(ok) } },
    dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
)

/** ▾ A button that opens a menu of [all] to pick one from. */
@Composable
internal fun <T> PickMenu(label: String, all: List<T>, picked: T?, name: (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, Modifier.focusProperties { canFocus = false }) { Text("$label ▾", maxLines = 1) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for (x in all) DropdownMenuItem(text = { Text((if (x == picked) "● " else "") + name(x), maxLines = 1) }, onClick = { open = false; onPick(x) })
        }
    }
}

/** A row of a menu that closes it. */
@Composable
internal fun Item(text: String, close: () -> Unit, onClick: () -> Unit) = DropdownMenuItem(text = { Text(text, maxLines = 1) }, onClick = { close(); onClick() })

/** A small button on a picture. */
@Composable
internal fun Small(text: String, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) = Text(
    text,
    Modifier.clickable(enabled = enabled, onClick = onClick)
        .background(if (on) MaterialTheme.colorScheme.primaryContainer else Color(0xAA000000), RoundedCornerShape(4.dp)).padding(6.dp, 3.dp),
    color = if (!enabled) Color.Gray else if (on) MaterialTheme.colorScheme.onPrimaryContainer else Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 1,
)

/** A word or two on a dark patch, over a picture. */
@Composable
internal fun Badge(text: String, modifier: Modifier = Modifier) = if (text.isBlank()) Unit else Text(
    text, modifier.background(Color(0xAA000000)).padding(4.dp, 1.dp), color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
)

/** 🙋 What the phone is asked to do to the files, and how that went. */
@Composable
private fun AskBar(asks: PhoneAsk) {
    val now = asks.now
    val said = asks.said
    if (now != null) AskRow {
        Text(now.text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onPrimaryContainer)
        if (now.waiting) TextButton(onClick = { asks.cancel() }) { Text("✕ Take it back") }
    }
    if (said != null) AskRow {
        Text(said, Modifier.weight(1f), color = MaterialTheme.colorScheme.onPrimaryContainer)
        TextButton(onClick = { asks.said = null }) { Text("OK") }
    }
}

@Composable
private fun AskRow(content: @Composable RowScope.() -> Unit) = Row(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer).padding(horizontal = 12.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, content = content,
)

/**
 * Keeps [a]'s changes and the phone's library together while the window shows, and says what
 * couldn't be done, or how much still waits for the phone.
 */
@Composable
internal fun EditorWatch(a: Area) {
    val reading by rememberUpdatedState(a.loading)
    val busy = a.editor.busy
    LaunchedEffect(a.editor, busy) { while (a.editor.busy) { delay(500); a.editor.settle(reading) } }
    a.asks?.let { AskBar(it) }
    val marking = Marking.of(a.players)
    val text = a.editor.notice ?: marking?.queueNotice
    if (text != null) Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSecondaryContainer)
        TextButton(onClick = { a.editor.notice = null; marking?.heard() }) { Text("OK") }
    } else if (marking != null && marking.waiting > 0) Text(
        app.videobrowser.desk.clip.ClipSession.waitingText(marking.waiting), Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall,
    )
}
