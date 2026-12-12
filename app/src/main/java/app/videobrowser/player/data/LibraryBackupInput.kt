package app.videobrowser.player.data

import android.util.JsonReader
import android.util.JsonToken
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer

/** Only a library JSON belongs here. Never pass raw document contents or provider paths to a dialog. */
internal object LibraryBackupInput {
    class Problem(val hint: String) : Exception(hint)

    private const val EMPTY = "This file is empty. It contains no clips or timelines. Keep the original player installed and make a new backup there."
    private const val WRONG = "Choose the library JSON made with Save a backup in VB Player settings."
    private const val BROKEN = "The JSON is damaged or incomplete. Try another copy or export it again in the original player."
    private const val ARCHIVE = "This is an encrypted video (.vbv). Open it in PC vault with the matching key."
    private const val KEY = "This is a vault key (.vbkey). Use Restore from a backup file or Check a saved backup file in PC vault."
    private const val LARGE = "This file exceeds the 32 MiB library backup limit. Check that you selected the JSON file."

    fun read(input: InputStream, limit: Int = BackupWriter.LIMIT, measured: (Int) -> Unit = {}): String {
        // Keep one capped buffer, even for the largest allowed backup.
        val out = object : ByteArrayOutputStream(32 * 1024) {
            fun header() = String(buf, 0, minOf(12, count), Charsets.ISO_8859_1)
            fun decode() = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buf, 0, count)).toString()
        }
        val chunk = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(chunk, 0, minOf(chunk.size, limit - out.size() + 1))
            if (n == -1) break
            if (n == 0) throw Problem("Reading stopped. Download a local copy, then choose it again.")
            if (out.size() + n > limit) throw Problem(LARGE)
            out.write(chunk, 0, n)
            if (out.size() >= 12 && out.size() - n < 12) {
                val first = out.header()
                if (first.startsWith("VBV1")) throw Problem(ARCHIVE)
                if (first.startsWith("PK\u0003\u0004")) throw Problem("This is a ZIP or APK. Choose the backup JSON itself.")
                if (first.startsWith("ftyp", 4)) throw Problem("This looks like a video. $WRONG")
            }
        }
        measured(out.size())
        if (out.header().startsWith("VBV1")) throw Problem(ARCHIVE)
        val text = try {
            out.decode().removePrefix("\uFEFF")
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw Problem("This file is not UTF-8 text. $WRONG")
        }
        return validateText(text)
    }

    fun validateText(text: String): String {
        if (text.isBlank()) throw Problem(EMPTY)
        if (text.firstOrNull { !it.isWhitespace() } != '{') throw Problem(WRONG)
        // JSONObject on Android accepts truncated or concatenated inputs in some cases.
        // Enforce a single document and unique names before the library codec sees it.
        try {
            JsonReader(StringReader(text)).use { reader ->
                val keys = HashSet<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (!keys.add(key)) throw Problem(BROKEN)
                    when (key) {
                        "format" -> if (reader.nextString() == "vbkey1") throw Problem(KEY)
                        "version" -> if (reader.peek() != JsonToken.NUMBER || reader.nextString() != "1") throw Problem("This library uses a different backup version. Open it in a compatible player.")
                        else -> checkValue(reader, 1)
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) throw Problem(BROKEN)
                if (keys.none { it == "videos" || it == "edits" || it == "playlists" }) throw Problem(WRONG)
            }
        } catch (e: Problem) {
            throw e
        } catch (_: Exception) {
            throw Problem(BROKEN)
        }
        return text
    }

    private fun checkValue(reader: JsonReader, depth: Int) {
        if (depth > 48) throw Problem(BROKEN)
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val names = HashSet<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    if (!names.add(reader.nextName())) throw Problem(BROKEN)
                    checkValue(reader, depth + 1)
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) checkValue(reader, depth + 1)
                reader.endArray()
            }
            else -> reader.skipValue()
        }
    }
}
