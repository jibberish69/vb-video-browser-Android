package app.videobrowser.player

import app.videobrowser.player.update.ApkCheck
import app.videobrowser.player.update.ApkCheck.Reason
import app.videobrowser.player.update.ApkCheck.Verdict
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** ⬆ What counts as an update of VB Player, and the copy that's checked. */
class UpdateApkCheckTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pkg = "app.videobrowser.player"
    private val here = ApkCheck.Identity(pkg, setOf("aa"), 83, "4.21.1")
    private val next = ApkCheck.Identity(pkg, setOf("aa"), 84, "4.22.0")

    private fun refusal(apk: ApkCheck.Identity?, installed: ApkCheck.Identity = here): Verdict.Refused = ApkCheck.decide(apk, installed) as Verdict.Refused

    @Test fun aNewerOneFromTheSameSignerIsAnUpdate() {
        assertEquals(Verdict.Update(next), ApkCheck.decide(next, here))
        // longVersionCode: past what an int holds.
        val far = next.copy(versionCode = (1L shl 32) + 1)
        assertEquals(Verdict.Update(far), ApkCheck.decide(far, here))
        // Several signers, the same ones.
        assertEquals(Verdict.Update(next.copy(certs = setOf("bb", "aa"))), ApkCheck.decide(next.copy(certs = setOf("bb", "aa")), here.copy(certs = setOf("aa", "bb"))))
    }

    @Test fun aFileAndroidCantReadIsRefused() {
        assertEquals(Reason.UNREADABLE, refusal(null).reason)
        assertEquals(Reason.UNREADABLE, refusal(next.copy(packageName = "")).reason)
    }

    @Test fun anotherAppIsRefusedAndNamed() {
        for (p in listOf("app.videobrowser.tv", "$pkg.captionpreview412", "App.videobrowser.player")) {
            val r = refusal(next.copy(packageName = p))
            assertEquals(Reason.WRONG_APP, r.reason)
            assertTrue(r.text.contains(p))
        }
    }

    @Test fun anySetOfSignersButTheVerySameIsRefused() {
        assertEquals(Reason.DIFFERENT_SIGNER, refusal(next.copy(certs = setOf("bb"))).reason)
        assertEquals("one signer more", Reason.DIFFERENT_SIGNER, refusal(next.copy(certs = setOf("aa", "bb"))).reason)
        assertEquals("one signer fewer", Reason.DIFFERENT_SIGNER, refusal(next, here.copy(certs = setOf("aa", "bb"))).reason)
        assertEquals("not signed", Reason.DIFFERENT_SIGNER, refusal(next.copy(certs = emptySet())).reason)
        assertEquals("no certificates on either side", Reason.DIFFERENT_SIGNER, refusal(next.copy(certs = emptySet()), here.copy(certs = emptySet())).reason)
    }

    @Test fun theSameAndAnOlderVersionAreRefused() {
        val same = refusal(next.copy(versionCode = 83, versionName = "4.21.1"))
        assertEquals(Reason.SAME_VERSION, same.reason)
        assertTrue(same.text, same.text.contains("4.21.1, build 83"))
        val old = refusal(next.copy(versionCode = 82, versionName = "9.0"))
        assertEquals("the code decides, not the name", Reason.OLDER_VERSION, old.reason)
        assertTrue(old.text, old.text.contains("9.0, build 82") && old.text.contains("4.21.1, build 83"))
    }

    // ---- The copy

    private val apk = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(300_001) { it.toByte() }

    @Test fun theCopyIsTheFileByteForByteAlsoFromASlowStream() {
        assertArrayEquals(apk, ApkCheck.copy(ByteArrayInputStream(apk), tmp.root).readBytes())
        val slow = object : InputStream() {
            var at = 0
            override fun read(): Int = if (at < apk.size) apk[at++].toInt() and 255 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int { val v = read(); if (v < 0) return -1; b[off] = v.toByte(); return 1 }
        }
        assertArrayEquals(apk, ApkCheck.copy(slow, tmp.root).readBytes())
    }

    @Test fun whatIsNotAnApkTooBigOrCutOffLeavesNothingBehind() {
        fun fails(kind: Class<out Throwable>, input: InputStream, max: Long = ApkCheck.MAX_BYTES) {
            val e = runCatching { ApkCheck.copy(input, tmp.root, max) }.exceptionOrNull()
            assertTrue("$e", kind.isInstance(e))
            assertEquals(0, tmp.root.listFiles()!!.size)
        }
        fails(ApkCheck.NotAnApk::class.java, ByteArrayInputStream("not an apk".toByteArray()))
        fails(ApkCheck.NotAnApk::class.java, ByteArrayInputStream(ByteArray(0)))
        fails(ApkCheck.NotAnApk::class.java, ByteArrayInputStream(apk), max = 200_000)
        fails(IOException::class.java, object : InputStream() {
            var given = false
            override fun read(): Int = throw IOException("gone")
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (given) throw IOException("gone"); given = true; apk.copyInto(b, off, 0, 1000); return 1000 }
        })
        assertFalse(tmp.root.listFiles()!!.any())
    }

    @Test fun android9IsAskedForTheOlderSignaturesToo() {
        val signing = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        @Suppress("DEPRECATION") val old = android.content.pm.PackageManager.GET_SIGNATURES
        assertEquals(old, ApkCheck.flags(27))
        assertEquals(old or signing, ApkCheck.flags(28))
        assertEquals(old or signing, ApkCheck.flags(35))
    }
}
