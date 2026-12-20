package app.videobrowser.player.pcvault

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecentPcUploadsTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences("pcvault", Context.MODE_PRIVATE)
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val fingerprint = VaultCrypto.fingerprint(key)
    private val first = VideoRef("content://private/123", "First example.mp4", 101L, durationMs = 8000, modified = 5L)
    private val second = VideoRef("content://private/456", "Second example.mp4", 202L, durationMs = 9000, modified = 6L)
    private val server = "http://pc:8788"
    private val other = "http://pc:8789"
    private fun id(n: Int) = n.toString(16).padStart(32, '0')
    private fun rows(address: String = server, vaultKey: ByteArray = key) = PcVaultExport.recentSources(app, vaultKey, address)
    private fun confirm(n: Int, ref: VideoRef, address: String = server) =
        PcVaultExport.rememberConfirmed(app, key, address, id(n), ref)

    @Before fun prepare() {
        prefs.edit().clear().commit()
        Prefs.init(app)
        Store.resetForTest()
        Store.init(app)
        Privacy.resetForTest()
        Privacy.unlock()
        Store.setPrivate(listOf(first, second), true)
    }

    @After fun reset() {
        prefs.edit().clear().commit()
        Store.resetForTest()
        Privacy.resetForTest()
    }

    @Test fun selectionsAreNewestFirstScopedAndNeverPersistPrivateNames() {
        confirm(1, first)
        confirm(2, second)
        confirm(3, first)
        confirm(4, second, other)
        assertEquals(listOf(id(3), id(2)), rows("pc").map { it.id })
        assertEquals(listOf(id(4)), rows(other).map { it.id })
        assertTrue(rows("http://elsewhere:8788").isEmpty())
        assertTrue(rows(vaultKey = ByteArray(32)).isEmpty())
        assertEquals(first, PcVaultExport.lastSource(app, key, server, id(1)))
        assertEquals(second, PcVaultExport.lastSource(app, key, server, id(2)))
        for (saved in prefs.all.values) {
            assertFalse(saved.toString().contains(first.uri))
            assertFalse(saved.toString().contains(first.name))
            assertFalse(saved.toString().contains(second.name))
        }
        // A new upload's ID cannot be substituted for an older receipt.
        val historyKey = "recentSources_$fingerprint"
        val altered = JSONArray(prefs.getString(historyKey, null)!!)
        altered.getJSONArray(1).put(0, id(88))
        prefs.edit().putString(historyKey, altered.toString()).commit()
        assertNull(PcVaultExport.lastSource(app, key, server, id(88)))
    }

    @Test fun olderReceiptSurvivesUpgradeAndLaterUploadWithoutBeingOfferedAtAnotherPc() {
        confirm(1, first)
        prefs.edit().remove("recentSources_$fingerprint").commit()
        assertEquals(first, rows().single().ref)
        assertTrue(rows(other).isEmpty())
        confirm(2, second, other)
        assertEquals(first, rows().single().ref)
        assertEquals(second, rows(other).single().ref)
        assertEquals(id(2), prefs.getString("lastSent_$fingerprint", null))
        assertNotNull(prefs.getString("lastSource_$fingerprint", null))
    }

    @Test fun changedOrPublicSourcesAndLockedOrDecoySessionsAreExcluded() {
        confirm(1, first)
        confirm(2, second)
        Store.setPrivate(listOf(first), false)
        assertEquals(listOf(second), rows().map { it.ref })
        Store.setPrivate(listOf(second.copy(modified = second.modified + 1)), true)
        assertTrue(rows().isEmpty())
        confirm(3, second.copy(modified = second.modified + 1))
        assertEquals(id(3), rows().single().id)
        Privacy.unlock(decoy = true)
        assertTrue(rows().isEmpty())
        Privacy.lock()
        assertTrue(rows().isEmpty())
    }

    @Test fun retainsOnlyTheLatestTwentyFourReceipts() {
        for (n in 1..26) confirm(n, first)
        assertNull(PcVaultExport.lastSource(app, key, server, id(2)))
        assertEquals(first, PcVaultExport.lastSource(app, key, server, id(3)))
        assertEquals(id(26), rows().single().id)
    }
}
