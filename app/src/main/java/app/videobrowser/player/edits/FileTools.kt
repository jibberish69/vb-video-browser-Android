package app.videobrowser.player.edits

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.util.Format

/**
 * 🔄 ✂ New files of one video, copied as it is (quick, nothing lost): turned for good, or trimmed
 * to a clip. The original stays until ↩ Replace the original in ⬇ Jobs (it then goes to 🗑
 * Recently deleted); its clips, marks and history go with the new file.
 */
object FileTools {
    /** Quarter turns clockwise, with their names. */
    val turns = listOf(90 to "↻ A quarter turn to the right", 180 to "Upside down (half a turn)", 270 to "↺ A quarter turn to the left")

    /** 🔄 Asks which way, then makes the turned copy. The video's own picture turn in VB Player is offered first. */
    fun askTurn(activity: Activity, starter: ExportStarter, ref: VideoRef): AlertDialog {
        val shown = Store.look(ref.key).turn
        val order = turns.sortedByDescending { it.first == shown }
        return AlertDialog.Builder(activity)
            .setTitle("🔄 Turn “${Rename.baseName(ref.name)}” for good")
            .setItems(order.map { (deg, label) -> if (deg == shown) "$label (as VB Player shows it now)" else label }.toTypedArray()) { _, i ->
                turn(starter, ref, order[i].first)
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { app.videobrowser.player.ui.PrivacyDialogs.protect(it, activity) }
            .also { it.show() }
    }

    /** 🔄 A copy of [ref] turned [degrees] clockwise (made in seconds: only the file's turn setting changes). */
    fun turn(starter: ExportStarter, ref: VideoRef, degrees: Int) =
        starter.saveFile(Exports.Made.TURN, "${Rename.baseName(ref.name)} (turned)", ref, EditPart(ref, 0, ref.durationMs.coerceAtLeast(1)), turn = degrees)

    /** ✂ Asks, then makes a copy of just [start]..[end] of [ref]: copied as it is, starting exactly there. */
    fun askTrim(activity: Activity, starter: ExportStarter, ref: VideoRef, start: Long, end: Long): AlertDialog =
        AlertDialog.Builder(activity)
            .setTitle("✂ Keep only ${Format.dur(start)}–${Format.dur(end)} of the file?")
            .setMessage("Makes a new file of just that part, copied as it is: quick, exact, and exactly as good as the video. " +
                "Clips and marks inside it go with it. The full video stays until you ↩ Replace the original in ⬇ Jobs (it then waits in 🗑 Recently deleted).")
            .setPositiveButton("✂ Make it") { _, _ -> trim(starter, ref, start, end) }
            .setNegativeButton("Cancel", null)
            .create()
            .let { app.videobrowser.player.ui.PrivacyDialogs.protect(it, activity) }
            .also { it.show() }

    fun trim(starter: ExportStarter, ref: VideoRef, start: Long, end: Long) =
        starter.saveFile(Exports.Made.TRIM, "${Rename.baseName(ref.name)} (trimmed)", ref, EditPart(ref, start, end))
}
