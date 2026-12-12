package app.videobrowser.player.pcvault

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class VaultArchiveRecordTest {
    private val key = VaultCrypto.newKey()
    private val media = ByteArray(VaultCrypto.CHUNK + 13) { it.toByte() }
    private val details = """
        {"name":"Summer.mp4","size":${media.size},"durationMs":5000,"width":1920,"height":1080,
        "uri":"content://other/document","path":"../../unsafe","fav":true,"tags":["trip"],"marks":[123],
        "clips":[{"id":"abc","start":10,"end":4000,"tags":["summer"],"rating":5,"name":"Water",
        "zoom":{"s":1.5,"x":0.25,"y":0.75},"created":1324,"repeat":3,"on":false}]}
    """.trimIndent()

    private fun archive(bytes: ByteArray = media): ByteArray = ByteArrayOutputStream().use {
        VaultCrypto.seal(key, details.toByteArray(), bytes.inputStream(), it)
        it.toByteArray()
    }

    private fun verify(bytes: ByteArray) = VaultArchiveCheck.verify(key, bytes.inputStream(), { false }) {}

    @Test fun twoPassRecoveryPreservesAuthoredDetailsButNoForeignAddresses() {
        val encrypted = archive()
        val checked = verify(encrypted)
        val parsed = VaultArchiveRecord.parse(checked)
        val output = ByteArrayOutputStream()
        VaultArchiveCheck.copyVerified(key, encrypted.inputStream(), output, checked, { false }) {}
        assertArrayEquals(media, output.toByteArray())
        assertEquals("", parsed.video.uri)
        val record = parsed.at(parsed.video.copy(uri = "file:///trusted/private"))
        assertEquals("file:///trusted/private", record.ref.uri)
        assertTrue(record.fav)
        assertEquals(listOf("trip"), record.tags)
        assertEquals(listOf(123L), record.marks)
        val clip = record.clips.single()
        assertEquals("Water", clip.name)
        assertEquals(listOf("summer"), clip.tags)
        assertFalse(clip.on)
        assertEquals(3, clip.repeat)
        assertEquals(5, clip.rating)
        assertEquals(0.25f, clip.zoom!!.x, 0f)
        assertEquals(1324L, clip.created)
    }

    @Test fun substitutionEvenWithSameKeySizeAndDescriptionFailsTheSecondCheck() {
        val original = archive()
        val expected = verify(original)
        val other = archive(media.copyOf().apply { this[0] = 57 })
        for (bad in listOf(other, original.copyOf(original.size - 1), original.copyOf().apply { this[lastIndex]++ })) {
            assertThrows(VaultCrypto.Damaged::class.java) {
                VaultArchiveCheck.copyVerified(key, bad.inputStream(), ByteArrayOutputStream(), expected, { false }) {}
            }
        }
    }

    @Test fun refusingUnsafeOrMalformedMetadataDoesNotDropIndividualClips() {
        val original = verify(archive())
        val invalid = listOf(
            details.replace("Summer.mp4", "../Summer.mp4"), details.replace("Summer.mp4", "bad.apk"),
            details.replace("Summer.mp4", "a\u202e.mp4"), details.replace("Summer.mp4", "content://host/video.mp4"),
            details.replace(media.size.toString(), "500"), details.replace("4000", "1"),
            details.replace("4000", "4000.5"), details.replace("0.75", "-1.2"),
            details.replace("\"id\":\"abc\"", "\"id\":\"\""),
        )
        for (text in invalid) {
            assertThrows(Exception::class.java) {
                VaultArchiveRecord.parse(VaultArchiveCheck.Result(text.toByteArray(), original.mediaBytes, original.archiveDigest))
            }
        }
    }

    @Test fun cancelDuringRecheckAndStalledReadsAreRejected() {
        val archive = archive()
        val expected = verify(archive)
        var stop = false
        assertThrows(VaultCrypto.Cancelled::class.java) {
            VaultArchiveCheck.copyVerified(key, archive.inputStream(), ByteArrayOutputStream(), expected, { stop }) { stop = true }
        }
        val stalled = object : InputStream() {
            override fun read() = -1
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertThrows(IOException::class.java) { VaultArchiveCheck.verify(key, stalled, { false }) {} }
    }
}
