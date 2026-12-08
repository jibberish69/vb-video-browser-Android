package app.videobrowser.player.edits

import android.content.Context
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.LookMath
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.util.*

/** The overview names the two time domains and makes conversion a deliberate, undoable action. */
internal object CaptionOverview {
    fun summary(edit: Edit): String {
        val counts = CaptionEditorActions.counts(edit)
        val plan = EditRenderPlan.compile(edit)
        val schedule = CaptionResolver.compile(plan)
        val fixedVisible = schedule.cues.count { it.kind == ResolvedCaption.Kind.FIXED }
        val first = edit.parts.firstOrNull()?.video
        val knownSize = first != null && first.width > 0 && first.height > 0
        val size = if (knownSize) LookMath.shownSize(first!!.width, first.height, Store.look(first.key)) else 1280 to 720
        val w = size.first.coerceAtLeast(1)
        val h = size.second.coerceAtLeast(1)
        return buildString {
            append("Fixed on timeline: ${counts.fixed} authored; $fixedVisible visible.\n")
            append("Follow clip: ${counts.authoredFollow} distinct authored; ${counts.visibleFollow} visible occurrences; ${counts.dormantFollow} dormant.\n")
            append("Repeats and split children can share one authored caption. Dormant captions remain stored.\n")
            append("Layout check at $w × $h")
            append(if (knownSize) " using saved source framing.\n" else " because source size is unavailable; check the actual output preview.\n")
            append(CaptionLayout.diagnostic(plan, schedule, w, h) ?: "Captions fit the renderer's four-line layout at this size.")
        }
    }

    fun show(
        c: Context,
        edit: Edit,
        isCurrent: () -> Boolean,
        editFixed: () -> Unit,
        editClip: (Int) -> Unit,
        accept: (Edit, String) -> String?,
    ) {
        val form = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(20), c.dp(10), c.dp(20), c.dp(10))
            addView(c.text(summary(edit), 14f, R.color.text).named("caption-overview:summary"))
        }
        val dialog = AlertDialog.Builder(c).setTitle("Caption overview")
            .setView(ScrollView(c).apply { addView(form) }).setNegativeButton("Close", null).create()
        fun action(label: String, tag: String, enabled: Boolean = true, run: () -> Unit) {
            form.addView(c.pill(label) { if (isCurrent()) { dialog.dismiss(); run() } else dialog.dismiss() }
                .apply { isEnabled = enabled }.named(tag))
        }
        action("Edit title and Fixed on timeline", "caption-overview:fixed", run = editFixed)
        val blocks = TimelineMath.blocks(edit.parts)
        blocks.forEachIndexed { index, block ->
            action("Follow clip · ${index + 1}. ${block.part.video.name} (${block.part.clipCaptions.size} captions)", "caption-overview:clip$index") { editClip(index) }
        }
        action("Convert Fixed on timeline to Follow clip", "caption-overview:to-follow", edit.layers.captions.isNotEmpty()) {
            chooseFixed(c, edit, isCurrent, accept)
        }
        action("Convert Follow clip to Fixed on timeline", "caption-overview:to-fixed", edit.hasClipCaptions) {
            chooseFollow(c, edit, isCurrent, accept)
        }
        PrivacyDialogs.protect(dialog, c)
        dialog.show()
    }

    private fun chooseFixed(c: Context, edit: Edit, isCurrent: () -> Boolean, accept: (Edit, String) -> String?) {
        val labels = edit.layers.captions.mapIndexed { index, cue ->
            "${index + 1}. ${TimelineCaptionEditor.time(cue.startMs)} to ${TimelineCaptionEditor.time(cue.endMs)} · ${cue.text}"
        }
        choose(c, "Choose a fixed caption", labels, isCurrent) { fixedIndex ->
            val plan = EditRenderPlan.compile(edit)
            // Every containing occurrence remains a distinct choice, including both sides of a blend.
            val fixed = edit.layers.captions[fixedIndex]
            val startUs = CaptionClock.msToUs(fixed.startMs, "caption start")
            val endUs = CaptionClock.msToUs(fixed.endMs, "caption end")
            val choices = plan.spans.filter { startUs >= it.startUs && endUs <= it.endUs }
                .mapNotNull { span -> runCatching { CaptionEditorActions.fixedToFollowPreview(edit, fixedIndex, span.index) }.getOrNull() }
            if (choices.isEmpty()) {
                message(c, "No complete attachment", "This caption is not wholly inside one visible clip occurrence. Keep it fixed, or explicitly split its time range into separate captions first. No part of it has been removed.")
                return@choose
            }
            choose(c, "Choose the clip occurrence", choices.map { choice ->
                val span = plan.spans[choice.partIndex]
                "Play ${choice.partIndex + 1} · ${span.part.video.name}\nOutput ${timeUs(span.startUs)} to ${timeUs(span.endUs)} · ${Format.speed(span.part.speed)}"
            }, isCurrent) { choiceIndex ->
                val choice = choices[choiceIndex]
                val description = "Follow clip source interval: ${TimelineCaptionEditor.time(choice.sourceStartMs)} to ${TimelineCaptionEditor.time(choice.sourceEndMs)}.\n" +
                    "Output for the selected play after millisecond quantization: ${timeUs(choice.outputStartUs)} to ${timeUs(choice.outputEndUs)}.\n" +
                    "Applies to all ${choice.repeats} ${if (choice.repeats == 1) "play" else "plays"} of this block. The original fixed caption is removed. Undo restores it."
                confirm(c, "Convert to Follow clip?", description, isCurrent) {
                    accept(CaptionEditorActions.fixedToFollow(edit, choice), "Convert fixed caption to Follow clip")
                }
            }
        }
    }

    private fun chooseFollow(c: Context, edit: Edit, isCurrent: () -> Boolean, accept: (Edit, String) -> String?) {
        val authored = edit.parts.flatMap { it.clipCaptions }.distinctBy { it.id }
        choose(c, "Choose a Follow clip caption", authored.map { it.text }, isCurrent) { cueIndex ->
            val cue = authored[cueIndex]
            val occurrences = CaptionEditorActions.occurrences(edit, cue.id)
            if (occurrences.isEmpty()) {
                message(c, "Caption is dormant", "It has no visible occurrence inside the current trims. Extend its clip before converting it. Its source interval is retained.")
                return@choose
            }
            val choices = listOf("All ${occurrences.size} visible occurrences") + occurrences.mapIndexed { index, occurrence ->
                "Occurrence ${index + 1} · ${timeUs(occurrence.startUs)} to ${timeUs(occurrence.endUs)} · plays ${occurrence.sourcePartIndices.joinToString { (it + 1).toString() }}"
            }
            choose(c, "Which occurrences become fixed?", choices, isCurrent) { selection ->
                val index = (selection - 1).takeIf { selection != 0 }
                val candidate = runCatching { CaptionEditorActions.followToFixed(edit, cue.id, index) }
                candidate.onFailure { message(c, "Conversion needs attention", it.message ?: "The caption could not be converted.") }
                candidate.onSuccess { converted ->
                    val added = converted.layers.captions.drop(edit.layers.captions.size)
                    val description = buildString {
                        append("${added.size} fixed ${if (added.size == 1) "caption" else "captions"}, rounded to the nearest output millisecond:\n")
                        added.take(20).forEach { append("${TimelineCaptionEditor.time(it.startMs)} to ${TimelineCaptionEditor.time(it.endMs)}\n") }
                        if (added.size > 20) append("${added.size - 20} further occurrences are included.\n")
                        append("The original Follow clip definition is removed from all its repeats and split children. ")
                        if (index != null && occurrences.size > 1) append("The other ${occurrences.size - 1} visible occurrences are removed, as selected. ")
                        append("These captions will stay at these output times. Undo restores the Follow clip definition.")
                    }
                    confirm(c, "Convert to Fixed on timeline?", description, isCurrent) { accept(converted, "Convert Follow clip caption to fixed") }
                }
            }
        }
    }

    private fun choose(c: Context, title: String, labels: List<String>, isCurrent: () -> Boolean, selected: (Int) -> Unit) {
        val d = AlertDialog.Builder(c).setTitle(title).setItems(labels.toTypedArray()) { _, index -> if (isCurrent()) selected(index) }
            .setNegativeButton("Cancel", null).create()
        PrivacyDialogs.protect(d, c); d.show()
    }

    private fun confirm(c: Context, title: String, description: String, isCurrent: () -> Boolean, apply: () -> String?) {
        val error = c.text("", 13f, R.color.accent).named("caption-conversion:error")
        val form = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(c.dp(20), c.dp(8), c.dp(20), c.dp(8))
            addView(c.text(description, 14f, R.color.text)); addView(error)
        }
        val d = AlertDialog.Builder(c).setTitle(title).setView(ScrollView(c).apply { addView(form) })
            .setPositiveButton("Convert", null).setNegativeButton("Cancel", null).create()
        PrivacyDialogs.protect(d, c)
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!isCurrent()) { d.dismiss(); return@setOnClickListener }
            val problem = try { apply() } catch (ex: IllegalArgumentException) { ex.message ?: "The conversion is invalid." }
            if (problem == null) d.dismiss() else error.text = problem
        }
    }

    private fun message(c: Context, title: String, message: String) {
        val d = AlertDialog.Builder(c).setTitle(title).setMessage(message).setPositiveButton("Close", null).create()
        PrivacyDialogs.protect(d, c); d.show()
    }

    private fun timeUs(us: Long) = String.format(java.util.Locale.ROOT, "%d:%02d.%06d", us / 60_000_000, us / 1_000_000 % 60, us % 1_000_000)
}
