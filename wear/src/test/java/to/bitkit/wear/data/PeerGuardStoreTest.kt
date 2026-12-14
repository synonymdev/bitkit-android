package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import to.bitkit.wear.link.WatchLinkStore
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.InvoicesDoc
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A [PeerGuardStore] in memory. [failure] makes every read and write fail, as an unreadable file does. */
class FakePeerGuardStore : PeerGuardStore {
    var invoices = emptyList<PeerInvoice>()
    var quickPay: QuickPayDoc? = null
    var sends = emptyList<OpenSend>()
    var isPaired = false
    var failure: Throwable? = null

    override suspend fun setInvoices(invoices: List<PeerInvoice>) = run { this.invoices = invoices }

    override suspend fun containsInvoice(paymentHash: String): Boolean {
        failure?.let { throw it }
        return invoices.any { it.paymentHash.equals(paymentHash, ignoreCase = true) }
    }

    override suspend fun setQuickPay(quickPay: QuickPayDoc) = run { this.quickPay = quickPay }

    override suspend fun quickPay(): QuickPayDoc? {
        failure?.let { throw it }
        return quickPay
    }

    override suspend fun setSends(sends: List<OpenSend>) = run { this.sends = sends }

    override suspend fun sends(): List<OpenSend> {
        failure?.let { throw it }
        return sends
    }

    override suspend fun isPaired(): Boolean {
        failure?.let { throw it }
        return isPaired
    }

    override suspend fun clear() {
        invoices = emptyList()
        quickPay = null
        sends = emptyList()
    }
}

/** The store against the real settings file, in a temporary directory. Each [open] is a new process. */
class PeerGuardStoreTest : BaseUnitTest() {
    private companion object {
        val HASH = "ab".repeat(32)
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val settingsFile by lazy { File(folder.root, "datastore/settings.preferences_pb") }
    private var scope: CoroutineScope? = null
    private var link: WatchLinkStore? = null
    private var dataStore: DataStore<Preferences>? = null
    private var now = 1_000L

    @Test
    fun `the phone's unexpired invoices are known in either case, also after a restart`() = test {
        open().first.setInvoices(listOf(PeerInvoice(HASH, 2_000), PeerInvoice("cd".repeat(32), 500)))
        close()
        val sut = open().first

        assertTrue(sut.containsInvoice(HASH.uppercase()))
        assertFalse(sut.containsInvoice("cd".repeat(32)))
        now = 2_000
        assertFalse(sut.containsInvoice(HASH))
        close()
    }

    @Test
    fun `each set of invoices replaces the last, and at most a thousand are kept`() = test {
        val sut = open().first
        sut.setInvoices(listOf(PeerInvoice(HASH, 2_000)))
        val many = List(InvoicesDoc.MAX_INVOICES + 1) { PeerInvoice("%064x".format(it), 5_000L + it) }

        sut.setInvoices(many)

        assertFalse(sut.containsInvoice(HASH))
        assertFalse(sut.containsInvoice(many.first().paymentHash))
        assertTrue(sut.containsInvoice(many.last().paymentHash))
        close()
    }

    @Test
    fun `the phone's invoices, count and sends are kept, and cleared with the pairing`() = test {
        val sut = open().first
        val send = OpenSend("key-0", paymentHash = HASH, expiresAtSecs = 2_000, startedAtSecs = 900)
        sut.setInvoices(listOf(PeerInvoice(HASH, 2_000)))
        sut.setQuickPay(QuickPayDoc("2026-11-28", 300))
        sut.setSends(listOf(send))
        close()
        val next = open().first
        assertEquals(QuickPayDoc("2026-11-28", 300), next.quickPay())
        assertEquals(listOf(send), next.sends())

        next.clear()

        assertNull(next.quickPay())
        assertTrue(next.sends().isEmpty())
        assertFalse(next.containsInvoice(HASH))
        close()
    }

    @Test
    fun `nothing the phone said is read without a pairing`() = test {
        val sut = open().first
        sut.setInvoices(listOf(PeerInvoice(HASH, 2_000)))
        sut.setQuickPay(QuickPayDoc("2026-11-28", 300))
        sut.setSends(listOf(OpenSend("key-0", paymentHash = HASH, startedAtSecs = 900)))

        link?.update { null }

        assertFalse(sut.containsInvoice(HASH))
        assertNull(sut.quickPay())
        assertTrue(sut.sends().isEmpty())
        close()
    }

    @Test
    fun `a send the phone lists again keeps its earlier start, and a new one takes its own`() = test {
        val sut = open().first
        sut.setSends(listOf(OpenSend("key-0", paymentHash = HASH, startedAtSecs = 900)))

        sut.setSends(
            listOf(
                OpenSend("key-0", paymentHash = HASH, startedAtSecs = 1_200),
                OpenSend("key-1", paymentHash = HASH, startedAtSecs = 1_200),
            ),
        )

        assertEquals(listOf(900L, 1_200L), sut.sends().map { it.startedAtSecs })
        close()
    }

    @Test
    fun `a stored sends list that cannot be decoded is replaced by the next one`() = test {
        val sut = open().first
        dataStore?.edit { it[stringPreferencesKey("peer_sends")] = "not json" }
        val send = OpenSend("key-0", paymentHash = HASH, startedAtSecs = 900)

        sut.setSends(listOf(send))

        assertEquals(listOf(send), sut.sends())
        close()
    }

    @Test
    fun `the wallet's wipe clears everything the phone said`() = test {
        val (sut, settings) = open()
        sut.setInvoices(listOf(PeerInvoice(HASH, 2_000)))
        sut.setQuickPay(QuickPayDoc("2026-11-28", 300))

        settings.finishWipe()

        assertFalse(sut.containsInvoice(HASH))
        assertNull(sut.quickPay())
        close()
    }

    private suspend fun open(): Pair<SettingsPeerGuardStore, SettingsStore> {
        val opened = CoroutineScope(testDispatcher + Job()).also { scope = it }
        val dataStore = settingsDataStore(opened) { settingsFile }.also { this.dataStore = it }
        val settings = SettingsStore(dataStore, WipeMarker(lazy { File(folder.root, "seed") }))
        val records = WatchLinkStore(dataStore).also { link = it }
        if (records.load() == null) records.update { LinkRecord("0102030405060708", "aa", "node", "Pixel 9", 1) }
        return SettingsPeerGuardStore(dataStore) { now } to settings
    }

    private suspend fun close() {
        scope?.coroutineContext?.job?.cancelAndJoin()
        scope = null
    }
}
