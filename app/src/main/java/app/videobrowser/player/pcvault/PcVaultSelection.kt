package app.videobrowser.player.pcvault

import android.content.Context
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Keeps large, ordered selections outside the activity intent and Android's saved-state transaction. */
internal object PcVaultSelection {
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private val idPattern = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

    private fun directory(context: Context) = File(context.noBackupFilesDir, "pc-vault-selections")

    fun write(context: Context, refs: List<VideoRef>): String {
        val dir = directory(context)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot save selection")
        val oldest = System.currentTimeMillis() - MAX_AGE_MS
        dir.listFiles()?.filter { it.lastModified() < oldest }?.forEach { it.delete() }
        val id = UUID.randomUUID().toString()
        val file = File(dir, id)
        try {
            file.outputStream().use { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                writer.appendLine(refs.size.toString())
                refs.forEach { ref -> writer.appendLine(Store.Codec.putRef(JSONObject(), ref).toString()) }
                writer.flush()
                output.fd.sync()
            }
            // The id first becomes reachable by an Activity after the entire file is durable.
            return id
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun read(context: Context, id: String): List<VideoRef> {
        require(idPattern.matches(id)) { "Invalid selection id" }
        val file = File(directory(context), id)
        val refs = file.bufferedReader(Charsets.UTF_8).use { reader ->
            val expected = reader.readLine()?.toIntOrNull() ?: throw IOException("Missing selection count")
            val found = mutableListOf<VideoRef>()
            reader.forEachLine { line -> found.add(Store.Codec.refOf(JSONObject(line))) }
            if (expected != found.size) throw IOException("Incomplete selection")
            found
        }
        file.setLastModified(System.currentTimeMillis())
        return refs
    }

    fun discard(context: Context, id: String?) {
        if (id != null && idPattern.matches(id)) File(directory(context), id).delete()
    }
}
