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
import kotlin.random.Random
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
        val SEGWIT_FLOOR = SEGWIT.floorKey()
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
        sut = service()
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

    /** A service as the app has it after a restart: the same files, nothing in memory. */
    private fun service() = OnchainWalletService(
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

    /** A restart whose store has [revealed], or no store at all with null. */
    private suspend fun restart(revealed: Map<OnchainAccount, UInt>?) {
        val before = wallet
        hasStore = revealed != null
        givenWallet()
        if (revealed != null) {
            wallet.revealed += revealed
            wallet.asked = before.asked
        }
        sut = service()
        sut.open(0)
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

    private suspend fun record(): OnchainWalletFloors = checkNotNull(floorStore.load(0))

    private suspend fun assertSends() {
        val error = runCatching { sut.prepareSend("bcrt1q", 1_000uL, 2uL, null, 0, null) }.exceptionOrNull()
        assertFalse(error is OnchainWalletScanOwed)
        assertTrue(sut.facts().completeOnce)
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
            assertFalse(sut.facts().syncOwed)
            assertTrue(reservations.reconcileReservedIndexesWithLdk().isSuccess)
            assertEquals(8u, sut.newAddress().index)
        }

    @Test
    fun `the watched indexes are told once a sync and the scan asked for every address up to them`() = test {
        givenWallet()
        reserve(SEGWIT_KEY to 12)
        sut.open(0)
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())
        sut.sync()
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())
        sut.runOwedScan()
        assertEquals(mapOf(AddressType.P2WPKH to 12u), sut.watchedReceiveIndexes())

        // A floor that rose since is not covered by the last sync
        reserve(SEGWIT_KEY to 30)
        sut.applyReservations()
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())
        sut.sync()
        assertEquals(mapOf(AddressType.P2WPKH to 30u), sut.watchedReceiveIndexes())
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
        assertFalse(sut.facts().syncOwed)
        assertEquals(31u, floor())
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
    fun `reservations that come in during the scan leave it standing and owe one sync`() = test {
        givenWallet()
        val hold = Hold()
        wallet.scanHold = hold
        sut.open(0)
        sut.sync()
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        reserve(SEGWIT_KEY to 9)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertEquals(9u, floor())
        wallet.scanHold = null
        hold.release()
        assertTrue(scan.await())

        assertEquals(setOf(SEGWIT_FLOOR), record().scanned)
        assertEquals(setOf(SEGWIT_FLOOR), record().syncOwed)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertFalse(sut.runOwedScan())
        sut.sync()
        assertEquals(1, wallet.scans().size)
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
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
        assertEquals(0u, sut.newAddress(SEGWIT).index)
        sut.sync()
        assertEquals(5u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `a ledger that cannot be read holds back addresses and nothing else`() = test {
        givenWallet()
        ledger.value = PrivatePaykitReservationData(receiptSourceReadable = false)
        sut.open(0)
        syncAndScan()

        assertFalse(sut.facts().scanOwed)
        // Any type that is off may have a reserved address, so all of them are scanned
        assertEquals(setOf("legacy:0", "nestedSegwit:0", "nativeSegwit:0"), record().scanned)
        assertEquals(1, wallet.scans().size)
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

        sut.sync()
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(SEGWIT) }
        assertEquals(5u, sut.newAddress(TAPROOT).index)

        wallet.revealErrors.clear()
        sut.sync()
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
        assertEquals(setOf(TAPROOT.floorKey()), record().syncOwed)
        assertEquals(0u, sut.newAddress(SEGWIT).index)
        assertFailsWith<OnchainRevealLimitError> { sut.revealReceiveAddresses(SEGWIT, 100_001u) }
        assertEquals(setOf(TAPROOT.floorKey()), record().syncOwed)
    }

    @Test
    fun `a reveal to a reserved index that keeps failing costs one sync and holds back no send`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        wallet.revealErrors[SEGWIT] = IllegalStateException("disk full")
        reserve(SEGWIT_KEY to 9)

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertEquals(9u, floor())
        assertFalse(sut.facts().scanOwed)
        assertTrue(sut.facts().syncOwed)
        val record = record()
        repeat(3) { assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() } }
        // Such a sync did not ask for the addresses
        sut.sync()
        assertEquals(record, record())
        assertSends()

        wallet.revealErrors.clear()
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        sut.sync()
        assertEquals(1, wallet.scans().size)
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `each reservation from another phone costs one sync and never a scan`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        var ceiling = 0
        repeat(10) {
            ceiling += 5
            reserve(SEGWIT_KEY to ceiling)
            wallet.calls.clear()

            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
            assertFalse(sut.runOwedScan())
            assertSends()
            sut.sync()

            assertEquals(listOf("reveal nativeSegwit:0 to $ceiling", "sync"), wallet.calls)
            assertEquals(ceiling + 1, sut.newAddress().index.toInt())
        }
    }

    @Test
    fun `a sync that began before the reservation does not count for it`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        val hold = Hold()
        wallet.syncHold = hold
        val sync = async { sut.sync() }
        hold.reached.await()
        reserve(SEGWIT_KEY to 9)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        wallet.syncHold = null
        hold.release()
        sync.await()

        assertTrue(sut.facts().syncOwed)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        sut.sync()
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `a sync that fails leaves the next one owed and holds back no send`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        reserve(SEGWIT_KEY to 9)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        wallet.syncError = OnchainWalletException.Connection("refused")

        assertFailsWith<OnchainWalletException.Connection> { sut.sync() }

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertSends()
        wallet.syncError = null
        sut.sync()
        assertEquals(10u, sut.newAddress().index)
    }

    @Test
    fun `an app that dies before or after the reveal still owes the sync`() = test {
        listOf(false, true).forEach { isRevealed ->
            hasStore = false
            ledger.value = PrivatePaykitReservationData()
            givenWallet()
            sut = service()
            sut.open(0)
            syncAndScan()
            val hold = Hold()
            wallet.revealHold = hold
            reserve(SEGWIT_KEY to 9)
            val dead = sut
            assertFailsWith<OnchainWalletScanOwed> { dead.newAddress() }
            val sync = async { runSuspendCatching { dead.sync() } }
            hold.reached.await()

            restart(revealed = if (isRevealed) wallet.revealed.toMap() else emptyMap())

            assertEquals(setOf(SEGWIT_FLOOR), record().syncOwed)
            assertEquals(9u, wallet.revealed[SEGWIT])
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
            sut.sync()
            assertEquals(emptyList(), wallet.scans())
            assertEquals(10u, sut.newAddress().index)
            hold.release()
            sync.await()
            sut.wipe(0)
        }
    }

    @Test
    fun `a created wallet owes one sync for a reservation and never a scan`() = test {
        givenWallet()
        createdMark.write(0, MNEMONIC, null)
        sut.open(0)
        assertEquals(0u, sut.newAddress().index)
        reserve(SEGWIT_KEY to 6)

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertFalse(sut.runOwedScan())
        sut.sync()

        assertEquals(7u, sut.newAddress().index)
        assertEquals(emptyList(), wallet.scans())
    }

    @Test
    fun `a watch-only account that is revealed owes the scan again`() = test {
        val account = OnchainAccount(AddressType.P2WPKH, 1u)
        givenWallet()
        sut.open(0)
        sut.addAccount(account, "xpub-1")
        syncAndScan()

        sut.revealReceiveAddresses(account, 5u)

        assertEquals(emptySet(), record().syncOwed)
        assertTrue(record().isScanOwed(account))
        sut.sync()
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(account) }
        assertTrue(sut.runOwedScan())
        assertEquals(6u, sut.newAddress(account).index)
    }

    @Test
    fun `a reveal of a watch-only account that fails costs no scan`() = test {
        val account = OnchainAccount(AddressType.P2WPKH, 1u)
        givenWallet()
        sut.open(0)
        sut.addAccount(account, "xpub-1")
        syncAndScan()
        val before = record()
        wallet.revealErrors[account] = IllegalStateException("disk full")

        repeat(2) { assertFailsWith<IllegalStateException> { sut.revealReceiveAddresses(account, 5u) } }

        assertEquals(before, record())
        assertFalse(sut.facts().scanOwed)
        wallet.revealErrors.clear()
        sut.revealReceiveAddresses(account, 5u)
        assertTrue(record().isScanOwed(account))
    }

    @Test
    fun `a reveal of a watch-only account during the scan makes it owe another one`() = test {
        val account = OnchainAccount(AddressType.P2WPKH, 1u)
        givenWallet(OnchainAddressType.NATIVE_SEGWIT)
        sut.open(0)
        sut.addAccount(account, "xpub-1")
        syncAndScan()
        sut.addMonitoredAddressType(AddressType.P2TR)
        val hold = Hold()
        wallet.scanHold = hold
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        sut.revealReceiveAddresses(account, 5u)
        wallet.scanHold = null
        hold.release()
        scan.await()

        assertTrue(record().isScanOwed(account))
        assertFalse(record().isScanOwed(TAPROOT))
    }

    @Test
    fun `a reveal by the caller above the floor asks for the reserved indexes first`() = test {
        givenWallet()
        sut.open(0)
        syncAndScan()
        reserve(SEGWIT_KEY to 9)

        // Reserved by now, so it is taken as every index at or below the floor
        sut.revealReceiveAddresses(SEGWIT, 9u)
        assertEquals(9u, floor())
        assertEquals(9u, wallet.revealed[SEGWIT])
        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 10u) }
        sut.sync()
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
        assertFalse(sut.facts().syncOwed)
        assertEquals(emptyList(), wallet.reveals())
        assertTrue(runSuspendCatching { sut.revealReceiveAddresses(SEGWIT, reserved.index) }.isSuccess)
    }

    /**
     * No index at or below one that is known to be handed out elsewhere, no index twice while the store is kept, and
     * none between a raise and the end of a sync or scan that began when the raised addresses were revealed.
     */
    @Test
    fun `no address leaves between a raise and the sync that began after it`() = test {
        repeat(200) { number ->
            val random = Random(number)
            val steps = mutableListOf<Int>()
            var ceiling = -1
            var last = -1
            hasStore = false
            ledger.value = PrivatePaykitReservationData()
            givenWallet()
            sut = service()
            sut.open(0)
            fun raise() {
                ceiling = maxOf(ceiling, last) + 1 + random.nextInt(5)
                reserve(SEGWIT_KEY to ceiling)
            }

            // Something that comes in while a sync or a scan runs
            suspend fun during(hold: Hold, call: suspend () -> Unit) {
                val running = async { call() }
                testScheduler.runCurrent()
                if (hold.reached.isCompleted) {
                    raise()
                    if (random.nextBoolean()) runSuspendCatching { sut.newAddress() }.onSuccess { error("handed out") }
                }
                hold.release()
                running.await()
                wallet.syncHold = null
                wallet.scanHold = null
            }
            repeat(25) {
                val step = random.nextInt(11)
                steps += step
                val trace = "sequence $number: $steps"
                when (step) {
                    0, 1, 2 -> runSuspendCatching { sut.newAddress().index.toInt() }.onSuccess { index ->
                        assertTrue(index > ceiling, "$index is not above $ceiling, $trace")
                        assertTrue(index > last, "$index again, $trace")
                        val asked = wallet.asked[SEGWIT]?.toInt() ?: -1
                        assertTrue(asked >= ceiling, "asked up to $asked of $ceiling, $trace")
                        last = index
                    }

                    3 -> raise()
                    4 -> sut.sync()
                    5 -> syncAndScan()
                    6 -> during(Hold().also { wallet.syncHold = it }) { sut.sync() }
                    7 -> during(Hold().also { wallet.scanHold = it }) { sut.runOwedScan() }
                    8 -> {
                        wallet.syncError = OnchainWalletException.Timeout()
                        runSuspendCatching { sut.sync() }
                        wallet.syncError = null
                    }

                    9 -> {
                        val error = IllegalStateException("disk full")
                        if (wallet.revealErrors.remove(SEGWIT) == null) wallet.revealErrors[SEGWIT] = error
                    }

                    10 -> restart(wallet.revealed.toMap().takeIf { random.nextInt(3) > 0 })
                }
            }
            sut.wipe(0)
        }
    }
}
