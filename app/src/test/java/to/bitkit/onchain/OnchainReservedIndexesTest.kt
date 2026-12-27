package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAddressType
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** No address that is reserved for a contact leaves the wallet, whoever asks for one. */
@OptIn(ExperimentalTime::class)
class OnchainReservedIndexesTest : BaseUnitTest() {
    private companion object {
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val STORE_PATH = "/no_backup/onchain/regtest/wallet0"
        const val SEGWIT_KEY = "nativeSegwit"
        const val TAPROOT_KEY = "taproot"
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
        val PENDING_RESTORE = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
    }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val keychainKeys = mutableSetOf<String>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val lightningRepo = mock<LightningRepo>()
    private val reservationStore = mock<PrivatePaykitReservationStore>()
    private val ledger = MutableStateFlow(PrivatePaykitReservationData())
    private val floorStore = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData()))
    private val createdMark by lazy { createdMarkIn(tempFolder) }
    private var ldkIndex: UInt? = null
    private var hasStore = false
    private lateinit var wallet: FakeWallet
    private lateinit var sut: OnchainWalletService
    private lateinit var reservations: PrivatePaykitAddressReservationRepo

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(keychain.exists(any())).thenAnswer { it.getArgument<String>(0) in keychainKeys }
        whenever(settingsStore.data).thenReturn(
            MutableStateFlow(SettingsData(addressTypesToMonitor = listOf(SEGWIT_KEY, TAPROOT_KEY)))
        )
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever(core.storagePath(any())).thenReturn(STORE_PATH)
        whenever(core.storeExists(any())).thenAnswer { hasStore }
        whenever { core.open(any(), anyOrNull(), any(), any(), any()) }.thenAnswer {
            hasStore = true
            wallet.mock
        }
        whenever { reader.read(any(), any(), any(), anyOrNull()) }.thenAnswer {
            it.getArgument<List<String>>(1).map { suffix ->
                OnchainLdkRevealIndex(suffix, ldkIndex.takeIf { suffix == "native_segwit" })
            }
        }
        whenever(reservationStore.data).thenReturn(ledger)
        whenever { reservationStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            ledger.value = transform(ledger.value)
        }
        sut = OnchainWalletService(
            ioDispatcher = testDispatcher,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            floorStore = floorStore,
            createdMark = createdMark,
            core = core,
            ldkIndexReader = reader,
            reservedIndexes = LedgerOnchainReservedIndexes(reservationStore),
            pump = idleOnchainEventPump(),
            clock = Clock.System,
        )
        reservations = PrivatePaykitAddressReservationRepo(
            ioDispatcher = testDispatcher,
            reservationStore = reservationStore,
            settingsStore = settingsStore,
            coreService = mock(),
            lightningRepo = lightningRepo,
            cacheStore = mock(),
            keychain = keychain,
        )
    }

    private suspend fun givenWallet(vararg types: OnchainAddressType = arrayOf(OnchainAddressType.NATIVE_SEGWIT)) {
        wallet = FakeWallet.create(types.toList())
    }

    private fun reserve(vararg ceilings: Pair<String, Int>) {
        ledger.value = ledger.value.copy(restoredReservedReceiveIndexCeilingsByAddressType = ceilings.toMap())
    }

    private suspend fun syncAndScan() {
        sut.sync()
        sut.runOwedScan()
    }

    private suspend fun floor(account: OnchainAccount = SEGWIT) = floorStore.load(0)?.floorOf(account)

    @Test
    fun `a restore with reserved indexes while the wallet is closed opens, scans once and hands out none of them`() =
        test {
            givenWallet()
            // The repo reveals through this wallet, as it does once the core wallet is bound
            whenever { lightningRepo.revealReceiveAddresses(any(), any()) }.doSuspendableAnswer {
                runSuspendCatching {
                    sut.revealReceiveAddresses(OnchainAccount(it.getArgument(1)), it.getArgument<Int>(0).toUInt())
                }
            }
            keychainKeys += PENDING_RESTORE
            reservations.restoreBackup(mapOf(SEGWIT_KEY to 7)).getOrThrow()
            assertIs<OnchainWalletNotOpen>(reservations.reconcileReservedIndexesWithLdk().exceptionOrNull())
            assertFailsWith<WalletBackupRestorePendingError> { sut.open(0) }

            // The restore passes over the closed wallet, see BackupRepoTest, and takes its key away
            keychainKeys -= PENDING_RESTORE
            sut.open(0)
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
            syncAndScan()

            assertEquals(listOf("reveal nativeSegwit:0 to 7", "sync", "fullScan(1000)"), wallet.calls)
            assertFalse(sut.facts().scanOwed)
            assertTrue(reservations.reconcileReservedIndexesWithLdk().isSuccess)
            assertEquals(8u, sut.newAddress().index)
        }

    @Test
    fun `the import comes before or after the reserved indexes and one scan covers both`() = test {
        givenWallet()
        ldkIndex = 30u
        reserve(SEGWIT_KEY to 12)
        sut.open(0)
        assertEquals(12u, floor())
        syncAndScan()
        assertEquals(30u, floor())
        assertEquals(1, wallet.scans().size)
        assertEquals(31u, sut.newAddress().index)

        // Lower than what is there: nothing changes and nothing is owed
        sut.open(0)
        assertFalse(sut.facts().scanOwed)
        assertEquals(30u, floor())
    }

    @Test
    fun `a reservation above the imported index stays the floor`() = test {
        givenWallet()
        ldkIndex = 5u
        reserve(SEGWIT_KEY to 12)
        sut.open(0)

        syncAndScan()

        assertFalse(sut.facts().importOwed)
        assertEquals(1, wallet.scans().size)
        assertEquals(13u, sut.newAddress().index)
    }

    @Test
    fun `reservations that come in before the scan are covered by it`() = test {
        givenWallet()
        sut.open(0)
        sut.sync()
        reserve(SEGWIT_KEY to 9)

        assertTrue(sut.runOwedScan())

        assertEquals(listOf("sync", "reveal nativeSegwit:0 to 9", "fullScan(1000)"), wallet.calls)
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `reservations that come in during the scan hold back the next address and owe another scan`() = test {
        givenWallet()
        val hold = Hold()
        wallet.scanHold = hold
        sut.open(0)
        sut.sync()
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        reserve(SEGWIT_KEY to 9)
        wallet.scanHold = null
        hold.release()
        assertTrue(scan.await())

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertTrue(sut.runOwedScan())
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `an address type that is loaded later starts above its reserved indexes`() = test {
        givenWallet()
        createdMark.write(0, MNEMONIC, null)
        reserve(TAPROOT_KEY to 4)
        sut.open(0)
        assertEquals(null, floor(TAPROOT))

        sut.addMonitoredAddressType(AddressType.P2TR)

        assertEquals(4u, floor(TAPROOT))
        assertEquals(5u, sut.newAddress(TAPROOT).index)
        assertEquals(0u, sut.newAddress(SEGWIT).index)
    }

    @Test
    fun `a ledger that cannot be read holds back addresses and nothing else`() = test {
        givenWallet()
        ledger.value = PrivatePaykitReservationData(receiptSourceReadable = false)
        sut.open(0)
        syncAndScan()

        assertFalse(sut.facts().scanOwed)
        assertEquals(1000uL, sut.balance().totalSats)
        assertFailsWith<OnchainReservedIndexesUnreadable> { sut.newAddress() }

        ledger.value = PrivatePaykitReservationData()
        assertEquals(0u, sut.newAddress().index)
    }

    @Test
    fun `an account that cannot be brought past its reserved indexes holds back its own addresses only`() = test {
        givenWallet(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        createdMark.write(0, MNEMONIC, null)
        wallet.revealErrors[SEGWIT] = IllegalStateException("disk full")
        reserve(SEGWIT_KEY to 3, TAPROOT_KEY to 4)
        sut.open(0)
        assertEquals(3u, floor(SEGWIT))
        assertEquals(4u, floor(TAPROOT))

        assertFailsWith<IllegalStateException> { sut.newAddress(SEGWIT) }
        assertEquals(5u, sut.newAddress(TAPROOT).index)

        wallet.revealErrors.clear()
        assertEquals(4u, sut.newAddress(SEGWIT).index)
    }

    @Test
    fun `a reserved index no wallet reaches becomes no floor and holds back no address`() = test {
        givenWallet(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        createdMark.write(0, MNEMONIC, null)
        reserve(SEGWIT_KEY to 100_001, TAPROOT_KEY to 100_000)
        sut.open(0)

        assertEquals(null, floor(SEGWIT))
        assertEquals(100_000u, floor(TAPROOT))
        assertEquals(listOf("reveal taproot:0 to 100000"), wallet.reveals())
        assertEquals(0u, sut.newAddress(SEGWIT).index)
    }

    @Test
    fun `a reveal to a reserved index that keeps failing takes back the scan once`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        wallet.revealErrors[SEGWIT] = IllegalStateException("disk full")
        reserve(SEGWIT_KEY to 9)

        assertFailsWith<IllegalStateException> { sut.newAddress() }
        assertEquals(9u, floor())
        assertTrue(sut.facts().scanOwed)
        val record = floorStore.load(0)
        repeat(3) { assertFailsWith<IllegalStateException> { sut.newAddress() } }
        assertEquals(record, floorStore.load(0))

        wallet.revealErrors.clear()
        assertTrue(sut.runOwedScan())
        assertEquals(2, wallet.scans().size)
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `a reveal by the caller above the floor asks for the reserved indexes first`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        reserve(SEGWIT_KEY to 9)

        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 3u) }
        assertEquals(9u, floor())
        ledger.value = PrivatePaykitReservationData(receiptSourceReadable = false)
        assertFailsWith<OnchainReservedIndexesUnreadable> { sut.revealReceiveAddresses(SEGWIT, 12u) }
        sut.revealReceiveAddresses(SEGWIT, 9u)
    }

    @Test
    fun `reservations made here cost no scan and no reveal`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        val reserved = sut.newAddress()
        ledger.value = ledger.value.copy(
            reservedReceiveIndexesByAddressType = mapOf(SEGWIT_KEY to setOf(reserved.index.toInt()))
        )

        assertEquals(reserved.index + 1u, sut.newAddress().index)

        assertFalse(sut.facts().scanOwed)
        assertEquals(emptyList(), wallet.reveals())
        assertTrue(runSuspendCatching { sut.revealReceiveAddresses(SEGWIT, reserved.index) }.isSuccess)
    }
}
