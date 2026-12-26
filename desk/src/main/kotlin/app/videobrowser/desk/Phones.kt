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
class PhoneBook(private val dir: Path, private val sealer: Sealer = Sealer.forThisPc()) {
    private val file: Path get() = dir.resolve(FILE + sealer.suffix)

    /**
     * The phones kept here. A sealer that doesn't work now throws [Sealer.Broken] (the file is
     * left as it is); a file that can't be made sense of counts as no phones.
     */
    fun all(): List<PairedPhone> {
        if (sealer is Sealer.Unavailable) throw Sealer.Broken(sealer.reason)
        DesktopIdentity.adoptPlain(dir.resolve(FILE), file, sealer)
        if (!Files.exists(file)) return emptyList()
        val bytes = sealer.open(Files.readAllBytes(file))
        return runCatching { parse(String(bytes, Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    private fun parse(text: String): List<PairedPhone> {
        val o = J.parse(text) ?: return emptyList()
        return o.arr("phones").mapNotNull { e ->
            (e as? JsonObject)?.let { p ->
                PairedPhone(p.str("fp"), p.str("name"), p.str("host"), p.int("port", DeskMath.PORT), p.str("deviceId"))
                    .takeIf { DeskMath.unhex(it.fp)?.size == 32 }
            }
        }
    }

    /** Adds [phone], replacing one with the same fingerprint. */
    fun save(phone: PairedPhone) = write(all().filter { it.fp != phone.fp } + phone)

    /** 🗑 Forgets the phone with fingerprint [fp]. */
    fun forget(fp: String) = write(all().filter { it.fp != fp })

    /** 🗑 Forgets every phone, under every name the list may have been kept. */
    fun forgetAll() {
        for (n in setOf(FILE, FILE + Sealer.Dpapi.suffix, FILE + sealer.suffix)) Files.deleteIfExists(dir.resolve(n))
    }

    private fun write(list: List<PairedPhone>) {
        val json = J.obj("v" to 1, "phones" to JsonArray(list.map {
            J.obj("fp" to it.fp, "name" to it.name, "host" to it.host, "port" to it.port, "deviceId" to it.deviceId)
        }))
        DeskFiles.writePrivate(file, sealer.seal(json.toString().toByteArray(Charsets.UTF_8)))
    }

    companion object { const val FILE = "phones.json" }
}
