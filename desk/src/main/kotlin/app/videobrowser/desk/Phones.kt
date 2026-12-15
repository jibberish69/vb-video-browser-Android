package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.str
import app.videobrowser.player.desk.DeskMath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path

/** 📱 A phone this PC has paired with: its pinned fingerprint ([fp], hex), name and last address. */
data class PairedPhone(val fp: String, val name: String, val host: String, val port: Int = DeskMath.PORT, val deviceId: String = "") {
    val fpBytes: ByteArray get() = DeskMath.unhex(fp) ?: ByteArray(0)
}

/**
 * 📒 The paired phones, in `phones.json` (sealed by DPAPI on Windows: `phones.json.dpapi`; see
 * [Sealer]). Only fingerprints, names and addresses: nothing about any video.
 */
class PhoneBook(private val dir: Path, private val sealer: Sealer = Sealer.forThisPc) {
    private val file: Path get() = dir.resolve(FILE + sealer.suffix)

    fun all(): List<PairedPhone> = runCatching {
        if (!Files.exists(file)) return emptyList()
        val o = J.parse(String(sealer.open(Files.readAllBytes(file)), Charsets.UTF_8)) ?: return emptyList()
        o.arr("phones").mapNotNull { e ->
            (e as? JsonObject)?.let { p ->
                PairedPhone(p.str("fp"), p.str("name"), p.str("host"), p.int("port", DeskMath.PORT), p.str("deviceId"))
                    .takeIf { DeskMath.unhex(it.fp)?.size == 32 }
            }
        }
    }.getOrDefault(emptyList())

    /** Adds [phone], replacing one with the same fingerprint. */
    fun save(phone: PairedPhone) = write(all().filter { it.fp != phone.fp } + phone)

    /** 🗑 Forgets the phone with fingerprint [fp]. */
    fun forget(fp: String) = write(all().filter { it.fp != fp })

    private fun write(list: List<PairedPhone>) {
        val json = J.obj("v" to 1, "phones" to JsonArray(list.map {
            J.obj("fp" to it.fp, "name" to it.name, "host" to it.host, "port" to it.port, "deviceId" to it.deviceId)
        }))
        DeskFiles.writePrivate(file, sealer.seal(json.toString().toByteArray(Charsets.UTF_8)))
    }

    companion object { const val FILE = "phones.json" }
}
