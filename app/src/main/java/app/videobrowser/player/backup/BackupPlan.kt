package app.videobrowser.player.backup

import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject

/**
 * 💾 One backup plan (docs/ROADMAP-5.md §3.3), as `GET /v1/backup/plan` gives it to the store PC:
 * a set's **public part** (the newest public records and the sealed records file) and, when the
 * private area is included, the **chain** of segments its videos are in. The two are committed
 * apart. It names no video: ids are random, and the only sizes are the public records' and a
 * size bucket.
 *
 * A plan for the chain alone ([public] null, the public part isn't due) names the last committed
 * set again ([last]): the PC has it, so it goes straight to the chain and keeps no extra set.
 */
class BackupPlan(
    val deviceId: String,
    val setId: String,
    val created: Long,
    val keep: Int,
    val public: Public?,
    val last: BackupIndex.LastSet?,
    val chain: Chain?,
) {
    init { require(public != null || (chain != null && last != null && last.setId == setId)) { "a public part, or a chain for the last set" } }

    /** The public part: the newest public records as they are, and the sealed records file ([sealedSize] is a bucket). */
    class Public(val records: ByteArray, val recordsId: String, val sealedId: String, val sealedSize: Long) {
        /** The whole-file hash every stored file is compared by (§1.5). */
        val sha: String = TransferMath.listHashHex((0 until TransferMath.slices(records.size.toLong())).map { i ->
            val r = TransferMath.slice(i, records.size.toLong())
            TransferMath.sliceHash(records, r.first.toInt(), (r.last - r.first + 1).toInt())
        })
    }

    /** The chain: every segment of it, and which of them the PC proved to hold already. */
    class Chain(val chainId: String, val segments: List<Segment>)
    /** [masked]: nothing in it shows without the vault key; false for those 4.22.0 sent. */
    class Segment(val segId: String, val reuse: Boolean, val masked: Boolean = true)

    @Volatile var publicDone = false
    @Volatile var chainDone = chain == null
    /** When the PC last did something with it (a clock that never jumps). */
    @Volatile var touched = 0L

    /** Every part is committed. */
    val over: Boolean get() = (public == null || publicDone) && chainDone

    /** What the set is remembered as once committed. */
    fun lastSet(): BackupIndex.LastSet = public?.let {
        BackupIndex.LastSet(setId, created, it.recordsId, it.records.size.toLong(), it.sha, it.sealedId, it.sealedSize)
    } ?: last!!

    fun json(): JSONObject {
        val s = lastSet()
        return JSONObject().put("setId", setId).put("created", created).put("keep", keep)
            // This phone masks what it sends (4.22.0 didn't, and says nothing): the PC's filler goes by it (§3.5).
            .put("masks", true)
            .put("records", JSONObject().put("fileId", s.recordsId).put("size", s.recordsSize).put("sha256", s.recordsSha))
            .put("sealedRecords", JSONObject().put("fileId", s.sealedId).put("size", s.sealedSize))
            .apply {
                chain?.let { c ->
                    put("chain", JSONObject().put("chainId", c.chainId).put("segments", JSONArray().apply {
                        c.segments.forEach { put(JSONObject().put("segId", it.segId).put("reuse", it.reuse).put("masked", it.masked)) }
                    }))
                }
            }
    }

    companion object {
        /** The most the public records may be, as everywhere backups are read. */
        const val MAX_RECORDS = 32L shl 20
        /** The most a sealed records file may be. */
        const val MAX_SEALED = 256L shl 20

        fun newSetId(): String = DeskMath.b64u(VaultCrypto.randomBytes(12))
        fun newId(): String = VaultCrypto.hex(VaultCrypto.randomBytes(16))
    }
}

/**
 * 📜 The sealed records file of a set (docs/ROADMAP-5.md §3.2): this set's public records, so an
 * older version can be put back, and, with the private area included, its records and where each
 * private video's sealed copy lies. One `.vbv` whose size is always a bucket (4 MiB × 2ⁿ),
 * padded with spaces, so its size says next to nothing, and which is there in every set.
 */
object SealedRecords {
    /** Its meta, always the same. */
    val META: ByteArray = """{"name":"records","kind":"vb-records","v":1}""".toByteArray(Charsets.UTF_8)

    /** A private video and where its copy on the PC is. */
    class Video(val key: String, val sent: BackupIndex.Sent)

    /** What a sealed records file holds; [private] and [videos] only with the private area in it. */
    class Contents(val created: Long, val public: String, val private: String?, val generation: String?, val videos: List<Video>)

    /** [c] as the plain bytes to seal: exactly as many as make the sealed file a bucket. */
    fun plain(c: Contents): ByteArray {
        val o = JSONObject().put("v", 1).put("created", c.created).put("public", c.public)
        if (c.private != null) {
            o.put("private", c.private).put("generation", c.generation)
            o.put("videos", JSONArray().apply {
                c.videos.forEach { v ->
                    put(JSONObject().put("key", v.key).put("id", v.sent.id).put("size", v.sent.size).put("sealed", v.sent.sealed)
                        .put("sha", v.sent.sha).put("p", BackupIndex.pieces(v.sent.pieces)))
                }
            })
        }
        val b = o.toString().toByteArray(Charsets.UTF_8)
        val n = plainFor(b.size.toLong())
        return b.copyOf(n).also { it.fill(' '.code.toByte(), b.size, n) }
    }

    /** How many plain bytes, at least [size], make the smallest sealed file that is exactly a bucket. */
    fun plainFor(size: Long): Int {
        val over = VaultCrypto.HEADER_BYTES + META.size + VaultCrypto.TAG_BYTES
        var bucket = PackMath.bucket(VaultCrypto.sealedSize(size, META.size))
        while (true) {
            // Under 1 MiB one chunk; above, the bucket is a whole number of MiB and has that many chunks.
            val chunks = maxOf(1L, bucket / VaultCrypto.CHUNK)
            val n = bucket - over - chunks * VaultCrypto.TAG_BYTES
            if (n >= size && VaultCrypto.sealedSize(n, META.size) == bucket) return Math.toIntExact(n)
            bucket *= 2
        }
    }

    /** What the opened file [plain] with [meta] holds. Throws when it isn't one. */
    fun parse(meta: ByteArray, plain: ByteArray): Contents {
        val m = JSONObject(String(meta, Charsets.UTF_8))
        require(m.optString("kind") == "vb-records" && m.optInt("v") == 1) { "not a records file" }
        val o = JSONObject(String(plain, Charsets.UTF_8))
        require(o.getInt("v") == 1)
        val vs = o.optJSONArray("videos")
        return Contents(
            o.getLong("created"), o.getString("public"), o.optString("private").takeIf { o.has("private") }, o.optString("generation").ifEmpty { null },
            if (vs == null) emptyList() else List(vs.length()) { i ->
                vs.getJSONObject(i).let { v ->
                    val ps = BackupIndex.pieces(v.getJSONArray("p"))
                    require(TransferMath.validId(v.getString("id")) && v.getLong("size") >= 0 && ps.all { TransferMath.validId(it.segId) && it.offset >= 0 && it.length > 0 })
                    Video(v.getString("key"), BackupIndex.Sent(v.getString("id"), v.getLong("size"), v.getLong("sealed"), v.getString("sha"), ps))
                }
            },
        )
    }
}
