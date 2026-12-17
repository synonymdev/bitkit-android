package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.PhoneSettings
import to.bitkit.wear.models.PrimaryDisplay
import to.bitkit.wear.models.QuickPayLimits
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which of the phone's settings holds on the watch when a backup import and a live push disagree. */
class SettingsPhoneStateSinkTest : BaseUnitTest() {
    private companion object {
        val ON = PhoneSettings(PrimaryDisplay.FIAT, BitcoinDisplayUnit.CLASSIC, "EUR", QuickPayLimits(true, 10, 3))
        val OFF = ON.copy(quickPay = QuickPayLimits(false, 10, 3))
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val store by lazy {
        val dataStore = settingsDataStore(CoroutineScope(Job())) { File(folder.root, "settings.preferences_pb") }
        SettingsStore(dataStore, WipeMarker(lazy { File(folder.root, "seed") }))
    }
    private val sut by lazy { SettingsPhoneStateSink(store, peer) }
    private val peer = FakePeerGuardStore()

    private suspend fun quickPay() = store.data.first().quickPay

    @Test
    fun `a watch that was never pushed anything imports the backup, whatever its age`() = test {
        assertTrue(sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = null), syncedAtMs = 1))

        assertEquals(ON.quickPay, quickPay())
        assertEquals(1, store.data.first().phoneSyncedAtMs)
    }

    @Test
    fun `a backup older than the last push does not undo it`() = test {
        sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        val isApplied = sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = 1_000), syncedAtMs = 20)

        assertFalse(isApplied)
        assertEquals(OFF.quickPay, quickPay())
        assertEquals(10, store.data.first().phoneSyncedAtMs)
    }

    @Test
    fun `a backup that does not say when it was written does not undo a push`() = test {
        sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        assertFalse(sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = null), syncedAtMs = 20))
        assertEquals(OFF.quickPay, quickPay())
    }

    @Test
    fun `a push from a phone whose clock runs ahead is adopted, and does not shadow the backups after it`() = test {
        val watchNow = 1_000_000L
        val ahead = watchNow + 86_400_000L
        sut.applySettings(ON, PhoneStateSource.Push(changedAtMs = ahead), syncedAtMs = watchNow)
        assertEquals(ON.quickPay, quickPay())
        assertEquals(watchNow + SettingsPhoneStateSink.MAX_PUSH_AHEAD.inWholeMilliseconds, store.pushedSettingsAtMs())

        // The phone lost the pairing; its backup, written an hour later by its real clock, turns QuickPay off.
        val isApplied = sut.applySettings(OFF, PhoneStateSource.Backup(watchNow + 3_600_000L), watchNow + 3_600_000L)

        assertTrue(isApplied)
        assertEquals(OFF.quickPay, quickPay())
    }

    @Test
    fun `a push time within the allowed skew is kept as the phone gave it`() = test {
        sut.applySettings(ON, PhoneStateSource.Push(changedAtMs = 1_060_000), syncedAtMs = 1_000_000)

        assertEquals(1_060_000, store.pushedSettingsAtMs())
    }

    @Test
    fun `a push that lands while a backup import writes is not undone by it`() = test {
        val racing = storeWithPushBeforeNextEdit(OFF, changedAtMs = 2_000)

        val isApplied = SettingsPhoneStateSink(racing, peer)
            .applySettings(ON, PhoneStateSource.Backup(createdAtMs = 1_000), syncedAtMs = 20)

        assertFalse(isApplied)
        assertEquals(OFF.quickPay, racing.data.first().quickPay)
    }

    @Test
    fun `a push that lands while a missing backup is noted keeps its quickpay`() = test {
        val racing = storeWithPushBeforeNextEdit(ON, changedAtMs = 2_000)

        SettingsPhoneStateSink(racing, peer).onSettingsMissing(PhoneStateSource.Backup(createdAtMs = null))

        assertEquals(ON.quickPay, racing.data.first().quickPay)
    }

    /** A store over the same file whose next edit finds a push from the phone already written, as when one lands. */
    private fun storeWithPushBeforeNextEdit(pushed: PhoneSettings, changedAtMs: Long): SettingsStore {
        val dataStore = settingsDataStore(CoroutineScope(Job())) { File(folder.root, "racing.preferences_pb") }
        var isPushPending = true
        val racing = object : DataStore<Preferences> by dataStore {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (isPushPending) {
                    isPushPending = false
                    SettingsStore(dataStore, WipeMarker(lazy { File(folder.root, "seed") }))
                        .applyPushedSettings(pushed, syncedAtMs = 10, changedAtMs = changedAtMs)
                }
                return dataStore.updateData(transform)
            }
        }
        return SettingsStore(racing, WipeMarker(lazy { File(folder.root, "seed") }))
    }

    @Test
    fun `a backup written after the last push holds`() = test {
        sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        assertTrue(sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = 3_000), syncedAtMs = 20))
        assertEquals(ON.quickPay, quickPay())
    }

    @Test
    fun `a push holds over any backup, also one with a later time`() = test {
        sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = 9_000), syncedAtMs = 10)

        assertTrue(sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 20))
        assertEquals(OFF.quickPay, quickPay())
        assertEquals(2_000, store.pushedSettingsAtMs())
    }

    @Test
    fun `a missing backup turns QuickPay off only while no push holds`() = test {
        sut.applySettings(ON, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        sut.onSettingsMissing(PhoneStateSource.Backup(createdAtMs = null))
        assertEquals(ON.quickPay, quickPay())

        sut.onPushSourceGone()
        sut.onSettingsMissing(PhoneStateSource.Backup(createdAtMs = null))
        assertNull(quickPay())
    }

    @Test
    fun `once the pairing ends an older backup holds again and the pushed settings stay until then`() = test {
        sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        sut.onPushSourceGone()

        assertEquals(OFF.quickPay, quickPay())
        assertTrue(sut.applySettings(ON, PhoneStateSource.Backup(createdAtMs = 1_000), syncedAtMs = 20))
        assertEquals(ON.quickPay, quickPay())
    }

    @Test
    fun `a wipe that takes the imported settings takes the push's time with them`() = test {
        sut.applySettings(OFF, PhoneStateSource.Push(changedAtMs = 2_000), syncedAtMs = 10)

        store.clearPhoneSettings()

        assertNull(store.pushedSettingsAtMs())
    }

    @Test
    fun `the phone's guard documents land in the peer store, and the pairing's end clears them`() =
        test {
            val send = OpenSend("key-0", paymentHash = "ab".repeat(32))
            sut.applyPeerInvoices(listOf(PeerInvoice("ab".repeat(32), 2_000)))
            sut.applyPeerQuickPay(QuickPayDoc("2026-11-28", 300))
            sut.applyPeerSends(listOf(send))

            assertEquals(listOf(PeerInvoice("ab".repeat(32), 2_000)), peer.invoices)
            assertEquals(QuickPayDoc("2026-11-28", 300), peer.quickPay)
            assertEquals(listOf(send), peer.sends)

            sut.clearPeerState()

            assertTrue(peer.invoices.isEmpty())
            assertNull(peer.quickPay)
            assertTrue(peer.sends.isEmpty())
        }
}
