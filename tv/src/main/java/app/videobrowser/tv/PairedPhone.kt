package app.videobrowser.tv

import android.content.Context
import app.videobrowser.player.desk.DeskMath
import org.json.JSONObject
import java.io.File

/**
 * 📱 The phone this TV is paired with: its pinned fingerprint, its generic name (`VB-xxxx`) and
 * where it was last found. Kept in no-backup storage. This and the TV's key are all VB TV keeps.
 */
data class PairedPhone(val fp: String, val name: String, val host: String, val port: Int) {
    val fpBytes: ByteArray get() = DeskMath.unhex(fp) ?: ByteArray(0)

    companion object {
        private const val FILE = "phone.json"

        private fun file(context: Context) = File(context.noBackupFilesDir, FILE)

        fun load(context: Context): PairedPhone? = runCatching {
            val o = JSONObject(file(context).readText())
            PairedPhone(o.getString("fp"), o.optString("name"), o.getString("host"), o.optInt("port", DeskMath.PORT))
                .takeIf { it.fpBytes.size == 32 }
        }.getOrNull()

        fun save(context: Context, phone: PairedPhone) {
            val o = JSONObject().put("fp", phone.fp).put("name", phone.name).put("host", phone.host).put("port", phone.port)
            val f = file(context)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }

        fun forget(context: Context) { file(context).delete() }
    }
}
