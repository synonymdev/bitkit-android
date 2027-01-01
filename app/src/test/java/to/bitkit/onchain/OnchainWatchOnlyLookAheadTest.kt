package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The addresses of a watch-only account stay revealed far ahead of its payments, and what the starter asks for. */
@OptIn(ExperimentalTime::class)
class OnchainWatchOnlyLookAheadTest : BaseUnitTest() {
    private companion object {
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val WATCHED = OnchainAccount(AddressType.P2WPKH, 1u)
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
    }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val pump = idleOnchainEventPump()
    private val floorStore = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData()))
    private var reserved = emptyMap<AddressType, UInt>()
    private var hasStore = false
    private var syncsAsked = 0
    private lateinit var wallet: FakeWallet
    private lateinit var sut: OnchainWalletService

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(settingsStore.data).thenReturn(MutableStateFlow(SettingsData()))
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever(core.storagePath(any())).thenReturn("/no_backup/onchain/regtest/wallet0")
        whenever(core.storeExists(any())).thenAnswer { hasStore }
        whenever { core.open(any(), anyOrNull(), any(), any(), any()) }.thenAnswer {
            hasStore = true
            wallet.mock
        }
        whenever { reader.read(any(), any(), any(), anyOrNull()) }.thenAnswer {
            it.getArgument<List<String>>(1).map { suffix -> OnchainLdkRevealIndex(suffix, null) }
        }
        whenever { pump.storedTransaction(any()) }.thenAnswer {
            wallet.payments[it.getArgument(0)]?.let { index ->
                val output = OnchainSpender.Output(FakeWallet.watchedAddress(index, 1u), 1_000uL)
                OnchainStoredTransaction(emptyList(), listOf(output))
            }
        }
        sut = OnchainWalletService(
            ioDispatcher = testDispatcher,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            floorStore = floorStore,
            createdMark = createdMarkIn(tempFolder),
            core = core,
            ldkIndexReader = reader,
            reservedIndexes = { reserved },
            pump = pump,
            clock = Clock.System,
        )
        sut.setSyncOwedHandler { syncsAsked++ }
    }

    private suspend fun record() = checkNotNull(floorStore.load(0))

    private suspend fun floor() = record().floorOf(WATCHED)

    /** An open wallet with a scanned watch-only account that is revealed up to [floor]. */
    private suspend fun givenAccount(floor: UInt?) {
        wallet = FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT))
        sut.open(0)
        sut.addAccount(WATCHED, "xpub-1", revealToIndex = floor)
        sut.sync()
        assertTrue(sut.runOwedScan())
        assertFalse(record().isScanOwed(WATCHED))
        syncsAsked = 0
    }

    private fun derivations() = mockingDetails(wallet.mock).invocations
        .count { it.method.name.startsWith("addressInfosForAccount") && it.arguments[1].toString() == "1" }

    private suspend fun pay(index: UInt) {
        wallet.payments["tx$index"] = index
        sut.sync()
        sut.extendWatchOnlyLookAhead()
        sut.recordPaidIndexes()
    }

    @Test
    fun `a payment that leaves fewer than 500 addresses ahead reveals 999 past it for one sync and no scan`() = test {
        givenAccount(floor = 999u)
        val scans = wallet.scans().size

        pay(499u)
        assertEquals(999u, floor())
        assertEquals(0, syncsAsked)
        // The backup names paid addresses of the main accounts alone
        assertEquals(emptyMap(), record().paidReceiveIndexes())

        pay(500u)
        assertEquals(1499u, floor())
        assertEquals(1, syncsAsked)
        assertTrue(record().isSyncOwed(WATCHED))
        assertFalse(record().isScanOwed(WATCHED))

        sut.sync()
        assertFalse(record().isSyncOwed(WATCHED))
        assertEquals(1499u, wallet.asked[WATCHED])
        assertEquals(scans, wallet.scans().size)

        // Not again at each payment
        (501u..510u).forEach { pay(it) }
        assertEquals(1499u, floor())
        assertEquals(1, syncsAsked)
    }

    @Test
    fun `addresses are derived again only when a payment moved the look ahead`() = test {
        givenAccount(floor = 999u)
        pay(400u)
        val derived = derivations()

        pay(401u)
        repeat(3) { sut.extendWatchOnlyLookAhead() }
        assertEquals(derived, derivations())

        pay(600u)
        assertEquals(1599u, floor())
        pay(601u)
        val afterMove = derivations()
        assertEquals(derived + 1, afterMove)

        // A payment seen in the kept addresses still moves it
        pay(1_200u)
        assertEquals(2199u, floor())
    }

    @Test
    fun `501 unpaid addresses above 999 are asked for before the next payment comes`() = test {
        givenAccount(floor = 999u)

        // The last one that was handed out in advance, then 501 that nobody pays
        pay(999u)
        sut.sync()

        assertTrue(checkNotNull(wallet.asked[WATCHED]) >= 999u + 501u + 1u)
    }

    @Test
    fun `an account with too few addresses and no payment is revealed to 999`() = test {
        givenAccount(floor = null)
        assertNull(floor())

        sut.extendWatchOnlyLookAhead()

        assertEquals(999u, floor())
        assertEquals(999u, wallet.revealed[WATCHED])
    }

    @Test
    fun `the look ahead ends at the highest index a wallet reveals`() = test {
        givenAccount(floor = 99_900u)

        pay(99_890u)
        assertEquals(100_000u, floor())
        assertEquals(1, syncsAsked)

        pay(99_999u)
        assertEquals(100_000u, floor())
        assertEquals(1, syncsAsked)
    }

    @Test
    fun `an account that was not scanned is left to its scan`() = test {
        wallet = FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT))
        sut.open(0)
        sut.addAccount(WATCHED, "xpub-1", revealToIndex = 10u)

        pay(9u)

        assertEquals(10u, floor())
        assertTrue(record().isScanOwed(WATCHED))
    }

    @Test
    fun `an app that dies before the reveal still owes the sync and reveals first`() = test {
        givenAccount(floor = 999u)
        wallet.revealErrors[WATCHED] = OnchainWalletException.Persistence("disk full")
        wallet.payments["tx900"] = 900u

        assertFailsWith<OnchainWalletException.Persistence> { sut.extendWatchOnlyLookAhead() }
        assertEquals(1899u, floor())
        sut.sync()
        assertTrue(record().isSyncOwed(WATCHED))

        wallet.revealErrors.clear()
        sut.sync()
        assertFalse(record().isSyncOwed(WATCHED))
        assertEquals(1899u, wallet.asked[WATCHED])
    }

    @Test
    fun `reservations that a backup brought are floors at once and ask for a sync`() = test {
        givenAccount(floor = 999u)
        reserved = mapOf(AddressType.P2WPKH to 7u)

        sut.applyReservations()

        assertEquals(7u, record().floorOf(SEGWIT))
        assertEquals(7u, wallet.revealed[SEGWIT])
        assertEquals(1, syncsAsked)
        sut.applyReservations()
        assertEquals(1, syncsAsked)
    }

    @Test
    fun `a wait for the import ends with it and tells whether one ran`() = test {
        givenAccount(floor = 999u)
        assertFalse(sut.waitForRunningImport())
        val hold = Hold()
        wallet.revealHold = hold
        val reveal = async { sut.revealReceiveAddresses(WATCHED, 1_200u) }
        hold.reached.await()
        // The import waits for its turn in the store
        floorStore.update(0) { it!!.copy(importOwed = true, imported = emptySet()) }
        val import = async { runCatching { sut.importLdkIndexes() } }
        testScheduler.runCurrent()
        val waiting = async { sut.waitForRunningImport() }
        testScheduler.runCurrent()
        assertFalse(waiting.isCompleted)

        wallet.revealHold = null
        hold.release()
        reveal.await()
        import.await()
        assertTrue(waiting.await())
    }
}
