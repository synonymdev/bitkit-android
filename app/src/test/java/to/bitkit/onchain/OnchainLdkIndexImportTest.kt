package to.bitkit.onchain

import androidx.datastore.core.DataStore
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAccountSyncResult
import com.synonym.bitkitcore.OnchainAddressInfo
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainSyncKind
import com.synonym.bitkitcore.OnchainSyncResult
import com.synonym.bitkitcore.OnchainWalletAccount
import com.synonym.bitkitcore.OnchainWalletAccountConfig
import com.synonym.bitkitcore.OnchainWalletBalance
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletStatus
import com.synonym.bitkitcore.OnchainWalletTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.services.AppForeground
import to.bitkit.services.NodeServiceFgState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import to.bitkit.utils.ServiceError
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The import of the address indexes ldk-node revealed, on stand-ins for bitkit-core's wallet and for the VSS read:
 * which wallets owe it, what is asked for, what each answer does to the floors, and that what the wallet
 * may do before it and before its scan, whatever interrupts them.
 *
 * Time is the test scheduler's: a wait that never ends fails the test at its timeout.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
@Suppress("LargeClass")
class OnchainLdkIndexImportTest : BaseUnitTest() {
    private companion object {
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val ELECTRUM_URL = "ssl://electrum.example:50002"
        const val XPUB = "tpubD6NzVbkrYhZ4XgiXtGrdW5XDAPFCL9h7we1vwNCpn8tGbBcgfVYjXyhWo4E1xkh56hjod1RhGjxbaTLV3X4Fy"
        val SEED_TAG = MessageDigest.getInstance("SHA-256").digest(FakeWallet.SEED_XPUB.encodeToByteArray())
            .take(16)
            .joinToString("") { "%02x".format(it) }
        const val WIDEST_STOP_GAP = 1_000u
        const val MAX_REVEAL_INDEX = 100_000u
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
        val NESTED = OnchainAccount(AddressType.P2SH)
        val LEGACY = OnchainAccount(AddressType.P2PKH)
        val MAIN_SUFFIXES = listOf("native_segwit", "taproot", "nested_segwit", "legacy")
        val MAIN_KEYS = keys(SEGWIT, TAPROOT, NESTED, LEGACY)
        val TEST_TIMEOUT = 20.seconds

        fun keys(vararg accounts: OnchainAccount): Set<String> = accounts.map { it.floorKey() }.toSet()

        fun index(suffix: String, receive: UInt?, unidentified: UInt? = null) =
            OnchainLdkRevealIndex(suffix, receive, unidentified)
    }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val floorData = InMemoryDataStore(OnchainRevealFloorData())
    private val floorWrites = FailingWrites(floorData)
    private val floorStore = OnchainRevealFloorStore(floorWrites)
    private val createdMark by lazy { createdMarkIn(tempFolder) }
    private val clock = MutableClock(Instant.fromEpochSeconds(1_800_000_000))
    private val stores = mutableSetOf<String>()
    private val opens = ArrayDeque<Any>()
    private val watchOnly = mutableListOf<WatchOnlyAccountRecord>()
    private var watchOnlyLoadFails = false

    // What the reader answers: an entry for each account it is asked for, [ldkIndexes] for the ones named there and
    // [ldkOtherAccounts] for the rest. Without [ldkIndexes] the store holds nothing of ldk-node.
    private var ldkIndexes: List<OnchainLdkRevealIndex> = emptyList()
    private var ldkOtherAccounts: (String) -> OnchainLdkRevealIndex = OnchainLdkRevealIndex::absent

    // An answer as it is, whatever was asked for
    private var ldkRawAnswer: List<OnchainLdkRevealIndex>? = null
    private var ldkReadError: Throwable? = null
    private var ldkReadHold: Hold? = null
    private var ldkNodeRan = false
    private val ldkReads = mutableListOf<LdkRead>()
    private var reserved = emptyMap<AddressType, UInt>()

    private lateinit var sut: OnchainWalletService

    @Before
    fun setUp() = runBlocking {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(electrumServer = ELECTRUM_URL)))
        whenever(watchOnlyAccountStore.load()).thenAnswer {
            if (watchOnlyLoadFails) throw IOException("disk")
            watchOnly.toList()
        }
        whenever(core.storagePath(any())).thenAnswer { "/no_backup/onchain/regtest/wallet${it.arguments[0]}" }
        whenever(core.storeExists(any())).thenAnswer { it.getArgument<String>(0) in stores }
        whenever(core.deleteStore(any())).thenAnswer { stores -= it.getArgument<String>(0) }
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            when (val outcome = opens.removeFirst()) {
                is Throwable -> throw outcome
                is HeldOpen -> {
                    outcome.hold.pass()
                    outcome.wallet.mock
                }

                else -> (outcome as FakeWallet).also { wallet ->
                    wallet.load(it.getArgument<OnchainWalletConfig>(2).onchainWalletAccounts)
                    stores += it.getArgument<String>(4)
                }.mock
            }
        }
        whenever(reader.ldkNodeRan(any())).thenAnswer { ldkNodeRan }
        whenever(reader.read(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            ldkReads += LdkRead(it.getArgument(0), it.getArgument(1), it.getArgument(2), it.getArgument(3))
            // What the read returns is decided when it is sent, as on a server
            val error = ldkReadError
            val stored = ldkIndexes.associateBy { index -> index.storageSuffix }
            val answer = ldkRawAnswer
                ?: it.getArgument<List<String>>(1).map { suffix -> stored[suffix] ?: ldkOtherAccounts(suffix) }
            ldkReadHold?.pass()
            error?.let { failure -> throw failure }
            answer
        }
        sut = service()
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
        reservedIndexes = { reserved },
        pump = idleOnchainEventPump(),
        clock = clock,
    )

    private fun importTest(block: suspend TestScope.() -> Unit) =
        runTest(testDispatcher, timeout = TEST_TIMEOUT) { block() }

    private suspend fun willOpen(
        vararg types: OnchainAddressType = arrayOf(OnchainAddressType.NATIVE_SEGWIT),
    ): FakeWallet = FakeWallet.create(types.toList()).also { opens += it }

    /** The record without the mark of the look for unlisted activities, which has tests of its own. */
    private suspend fun record(walletIndex: Int = 0): OnchainWalletFloors =
        floorStore.load(walletIndex)!!.copy(unlistedHidden = false)

    /** A record as an open of the test wallet left it, with that wallet's tag. */
    private suspend fun givenRecord(floors: OnchainWalletFloors) {
        floorStore.update(0) { floors.copy(walletTag = SEED_TAG) }
        stores += core.storagePath(0)
    }

    private fun addAccount(accountIndex: Int, addressType: String = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE) {
        watchOnly += WatchOnlyAccountRecord(
            id = "account-$accountIndex",
            walletIndex = 0,
            accountIndex = accountIndex,
            addressType = addressType,
            xpub = "$XPUB$accountIndex",
            requestFingerprint = "fingerprint-$accountIndex",
            createdAt = 0,
            name = "Server",
            isTrackingEnabled = true,
            setupState = WatchOnlyAccountSetupState.Active,
        )
    }

    /** Opens a wallet that was created here: no address of its seed was handed out. */
    private suspend fun openNew(): OnchainWalletOpenResult {
        createdMark.write(0, MNEMONIC, null)
        return sut.open(0)
    }

    /** Opens a seed that was not created here, so it was used before. */
    private suspend fun openUsedSeed(
        vararg types: OnchainAddressType = arrayOf(OnchainAddressType.NATIVE_SEGWIT),
    ): FakeWallet {
        val wallet = willOpen(*types)
        val result = sut.open(0)
        assertTrue(result.importPending)
        return wallet
    }

    /** What the app does for a wallet that owes a scan: a sync, then the scan. */
    private suspend fun syncAndScan() {
        sut.sync()
        sut.runOwedScan()
    }

    /** What the service says of a wallet that owes no sync for a raised floor. */
    private fun facts(syncedOnce: Boolean, completeOnce: Boolean, scanOwed: Boolean, importOwed: Boolean) =
        OnchainWalletFacts(syncedOnce, completeOnce, scanOwed, importOwed, syncOwed = false)

    private suspend fun assertScanOwed(account: OnchainAccount? = null) {
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(account) }
    }

    // region which wallets owe it

    @Test
    fun `a new wallet owes no import and reads nothing`() = importTest {
        val wallet = willOpen()

        val result = openNew()

        assertFalse(result.importPending)
        assertFalse(sut.facts().importOwed)
        // No sync, no scan and no network before the first address
        assertEquals(0u, sut.newAddress().index)
        syncAndScan()
        sut.importLdkIndexes()
        assertTrue(ldkReads.isEmpty())
        assertFalse(record().importOwed)
        assertEquals(1, wallet.calls.count { it == "sync" })
        // The mark says it: the device is not asked
        verify(reader, never()).ldkNodeRan(any())
        assertFalse(record().nodeIndexCurrent)
    }

    @Test
    fun `a reread also reads for a wallet that owes no import`() = importTest {
        // A wallet created while ldk-node is still in the app: the node reveals addresses of its own
        val wallet = willOpen()
        openNew()
        assertEquals(0u, sut.newAddress().index)
        ldkIndexes = listOf(index("native_segwit", 3u))

        sut.importLdkIndexes(reread = true)

        assertEquals(1, ldkReads.size)
        assertEquals(3u, wallet.revealed[SEGWIT])
        assertFalse(record().importOwed)
        // It owes no scan: it has no gap to cover, and its syncs watch every revealed address. One of them comes first.
        assertScanOwed()
        assertFalse(sut.runOwedScan())
        sut.sync()
        assertEquals(4u, sut.newAddress().index)
        assertEquals(emptyList(), wallet.scans())

        // A failed reread holds nothing back
        ldkReadError = IOException("timed out")
        assertFailsWith<IOException> { sut.importLdkIndexes(reread = true) }
        sut.newAddress()
    }

    @Test
    fun `a reread that finds an empty store changes nothing for a wallet that owes no import`() = importTest {
        val wallet = willOpen()
        openNew()
        assertEquals(0u, sut.newAddress().index)
        val before = record()
        ldkIndexes = emptyList()

        sut.importLdkIndexes(reread = true)

        assertEquals(1, ldkReads.size)
        assertEquals(before, record())
        assertNull(record().requiredGap)
        assertFalse(sut.facts().importOwed)
        assertEquals(1u, sut.newAddress().index)
        syncAndScan()
        assertTrue(wallet.scans().isEmpty())
    }

    @Test
    fun `a reread that finds an unreadable account changes nothing for a wallet that owes no import`() = importTest {
        val wallet = willOpen()
        openNew()
        assertEquals(0u, sut.newAddress().index)
        val before = record()
        ldkIndexes = listOf(OnchainLdkRevealIndex.unreadable("native_segwit"), index("taproot", 2u))

        sut.importLdkIndexes(reread = true)

        assertEquals(1, ldkReads.size)
        // The account that was read gets its floor; the one that could not be read keeps what it had
        assertEquals(before.raise(TAPROOT, 2u).floors, record().floors)
        assertEquals(before.scanned, record().scanned)
        assertFalse(record().importOwed)
        assertNull(record().requiredGap)
        assertFalse(sut.facts().importOwed)
        assertEquals(1u, sut.newAddress().index)
        syncAndScan()
        assertTrue(wallet.scans().isEmpty())
    }

    @Test
    fun `an update from a version with ldk-node imports before its scan`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed()
        assertScanOwed()
        assertTrue(sut.facts().importOwed)

        syncAndScan()

        assertEquals(listOf(LdkRead(0, MAIN_SUFFIXES, MNEMONIC, null)), ldkReads)
        // The import, then the sync and the scan that cover what it revealed
        assertEquals(
            listOf("reveal nativeSegwit:0 to 30", "sync", "fullScan(1000)"),
            wallet.calls.filter { it == "sync" || it.startsWith("reveal") || it.startsWith("fullScan") },
        )
        assertEquals(mapOf(SEGWIT.floorKey() to 30u), record().floors)
        assertEquals(MAIN_KEYS, record().imported)
        assertFalse(sut.facts().importOwed)
        // ldk-node's last index was 30, so 30 is taken and the next one is 31
        assertEquals(31u, sut.newAddress().index)
    }

    @Test
    fun `the index is the last revealed one and not the next one`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 0u))
        val wallet = openUsedSeed()

        syncAndScan()

        assertEquals(0u, wallet.revealed[SEGWIT])
        assertEquals(1u, sut.newAddress().index, "index 0 was handed out by ldk-node")
    }

    @Test
    fun `an account without an index handed out nothing`() = importTest {
        ldkIndexes = listOf(index("taproot", 4u), index("native_segwit", null))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)

        syncAndScan()

        assertEquals(listOf("reveal taproot:0 to 4"), wallet.reveals())
        assertEquals(mapOf(TAPROOT.floorKey() to 4u), record().floors)
        assertEquals(0u, sut.newAddress(SEGWIT).index)
        assertEquals(5u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `a restored seed with an empty store owes the recovery scan`() = importTest {
        // No wallet data of ldk-node in VSS: a seed only the React Native app used, or a store that was lost
        ldkIndexes = emptyList()
        val wallet = openUsedSeed()

        syncAndScan()

        assertEquals(1, ldkReads.size)
        assertTrue(wallet.reveals().isEmpty())
        assertEquals(MAIN_KEYS, record().imported)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(0u, sut.newAddress().index)
        syncAndScan()
        assertEquals(1, ldkReads.size, "nothing is read once it is done")
    }

    @Test
    fun `an empty answer after the recovery scan owes no second one`() = importTest {
        ldkReadError = IOException("timed out")
        val wallet = openUsedSeed()
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertTrue(sut.facts().importOwed)

        ldkReadError = null
        ldkIndexes = emptyList()
        sut.importLdkIndexes()

        // Without an answer each type that is off may have been used, so the scan covered them too
        assertEquals(MAIN_KEYS, record().scanned)
        sut.newAddress()
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
    }

    @Test
    fun `a wallet ldk-node ran owes the import and is an update in place`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = willOpen()

        val result = sut.open(0)

        assertTrue(result.importPending)
        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertScanOwed()
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(31u, sut.newAddress().index)

        // Only the first open asks the device: the record knows from then on
        sut.stop()
        ldkNodeRan = false
        willOpen()
        val reopened = sut.open(0)
        assertFalse(reopened.importPending)
        assertNull(reopened.owedScanStopGap)
        assertTrue(record().nodeIndexCurrent)
        verify(reader).ldkNodeRan(0)
    }

    @Test
    fun `an open that died keeps what the device said about ldk-node`() = importTest {
        ldkNodeRan = true
        opens += OnchainWalletException.Internal("disk")
        assertFailsWith<OnchainWalletException.Internal> { sut.open(0) }
        // ldk-node's files are gone by the next try, as after a removal of the node
        ldkNodeRan = false
        willOpen()

        val result = sut.open(0)

        assertTrue(result.importPending)
        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertTrue(record().nodeIndexCurrent)
    }

    @Test
    fun `a store that exists is not asked whether ldk-node ran`() = importTest {
        // A store without a record lost its record, and that already owes the import
        stores += core.storagePath(0)
        ldkNodeRan = true
        willOpen()

        val result = sut.open(0)

        assertTrue(result.importPending)
        verify(reader, never()).ldkNodeRan(any())
    }

    @Test
    fun `the read is for the wallet index that is open`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 5u))
        willOpen()
        sut.open(1)

        syncAndScan()

        assertEquals(listOf(1), ldkReads.map { it.walletIndex })
        assertEquals(mapOf(SEGWIT.floorKey() to 5u), record(1).floors)
        assertNull(floorStore.load(0))
    }

    @Test
    fun `a wallet index the reader does not serve is left to the recovery scan`() = importTest {
        // What the app's reader answers for a wallet index other than 0
        ldkReadError = OnchainLdkImportError.UnsupportedWallet()
        val wallet = willOpen()
        sut.open(1)

        syncAndScan()

        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(0u, sut.newAddress().index)
    }

    @Test
    fun `a watch-only account gets its floor when the store of the watch-only accounts fails to load`() = importTest {
        ldkNodeRan = true
        addAccount(1)
        ldkIndexes = emptyList()
        val wallet = openUsedSeed()
        val account1 = OnchainAccount(AddressType.P2WPKH, 1u)
        assertTrue(account1 in sut.accounts())
        watchOnlyLoadFails = true

        syncAndScan()

        assertTrue(account1.floorKey() in record().imported)
        assertEquals(999u, record().floorOf(account1))
        assertEquals(999u, wallet.revealed[account1])
        assertEquals(1000u, sut.newAddress(account1).index)
    }

    @Test
    fun `an empty store of a wallet that ldk-node ran is left to the recovery scan`() = importTest {
        ldkNodeRan = true
        addAccount(1)
        ldkIndexes = emptyList()
        val wallet = openUsedSeed()

        // What ldk-node handed out is not known and never will be: the wallet does not wait for ever
        syncAndScan()

        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        val account1 = OnchainAccount(AddressType.P2WPKH, 1u)
        assertEquals(MAIN_KEYS + keys(account1), record().imported)
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
        // Released versions revealed a watch-only account to 999 in advance
        assertEquals(mapOf(account1.floorKey() to 999u), record().floors)
        assertEquals(999u, wallet.revealed[account1])
        assertEquals(0u, sut.newAddress().index)
        assertEquals(1000u, sut.newAddress(account1).index)
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
    }

    @Test
    fun `the passphrase goes to the read`() = importTest {
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("TREZOR")
        openUsedSeed()

        syncAndScan()

        assertEquals(listOf(LdkRead(0, MAIN_SUFFIXES, MNEMONIC, "TREZOR")), ldkReads)
    }

    @Test
    fun `an empty passphrase is no passphrase for the read`() = importTest {
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("")
        openUsedSeed()

        syncAndScan()

        assertEquals(1, ldkReads.size)
        assertNull(ldkReads.single().passphrase)
    }

    @Test
    fun `a missing mnemonic keeps the import pending`() = importTest {
        openUsedSeed()
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        assertFailsWith<ServiceError.MnemonicNotFound> { sut.importLdkIndexes() }

        assertTrue(ldkReads.isEmpty())
        assertScanOwed()
    }

    // endregion

    // region accounts

    @Test
    fun `an address type that is not loaded gets its floor`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 3u), index("taproot", 12u), index("legacy", 7u))
        val wallet = openUsedSeed()
        // The scan would load the types that are off as well
        sut.sync()

        // Only the loaded type is revealed in the wallet; the others have their floor for when they load
        assertEquals(listOf("reveal nativeSegwit:0 to 3"), wallet.reveals())
        assertEquals(
            mapOf(SEGWIT.floorKey() to 3u, TAPROOT.floorKey() to 12u, LEGACY.floorKey() to 7u),
            record().floors,
        )
        assertEquals(MAIN_KEYS, record().imported)

        sut.addMonitoredAddressType(AddressType.P2TR)
        assertTrue("reveal taproot:0 to 12" in wallet.reveals())
        // It was never scanned, so it owes the scan and not the import
        assertScanOwed(TAPROOT)
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertEquals(13u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `a type that was scanned and unloaded owes a sync for what the import adds`() = importTest {
        // An earlier session scanned taproot and turned it off; then the record of the import was lost
        givenRecord(
            OnchainWalletFloors(
                isStoreCreated = true,
                requiredGap = 20u,
                scanned = keys(SEGWIT, TAPROOT),
                importOwed = true,
            )
        )
        ldkIndexes = listOf(index("taproot", 12u))
        willOpen()
        sut.open(0)

        sut.importLdkIndexes()

        assertEquals(keys(SEGWIT, TAPROOT), record().scanned)
        assertEquals(keys(TAPROOT), record().syncOwed)
        // A sync without the type says nothing about it
        sut.sync()
        assertEquals(keys(TAPROOT), record().syncOwed)
        sut.addMonitoredAddressType(AddressType.P2TR)
        assertScanOwed(TAPROOT)
        assertFalse(sut.runOwedScan())
        sut.sync()
        assertEquals(13u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `watch-only accounts are asked for by the names of ldk-node`() = importTest {
        addAccount(1)
        // ldk-node loaded native segwit accounts only, so no other type is asked for
        addAccount(7, addressType = "taproot")
        ldkIndexes = listOf(index("native_segwit", 2u), index("native_segwit_1", 999u))
        val wallet = openUsedSeed()

        syncAndScan()

        assertEquals(MAIN_SUFFIXES + "native_segwit_1", ldkReads.single().suffixes)
        val account1 = OnchainAccount(AddressType.P2WPKH, 1u)
        assertEquals(mapOf(SEGWIT.floorKey() to 2u, account1.floorKey() to 999u), record().floors)
        assertEquals(999u, wallet.revealed[account1])
        assertEquals(1000u, sut.newAddress(account1).index)
    }

    @Test
    fun `a watch-only account of another wallet index is not asked for`() = importTest {
        addAccount(1)
        watchOnly[0] = watchOnly[0].copy(walletIndex = 1)
        openUsedSeed()

        syncAndScan()

        assertEquals(MAIN_SUFFIXES, ldkReads.single().suffixes)
    }

    @Test
    fun `a watch-only account that did not load still gets its floor`() = importTest {
        addAccount(1)
        addAccount(2)
        ldkIndexes =
            listOf(index("native_segwit", 2u), index("native_segwit_1", 10u), index("native_segwit_2", 20u))
        // The open with the accounts fails, and account 2 fails again on its own
        opens += OnchainWalletException.AccountXpubMismatch()
        val wallet = willOpen()
        wallet.addAccountErrors[2u] = OnchainWalletException.AccountXpubMismatch()
        val result = sut.open(0)
        assertEquals(1, result.failedAccounts.size)

        syncAndScan()

        val account2 = OnchainAccount(AddressType.P2WPKH, 2u)
        assertEquals(20u, record().floorOf(account2))
        assertFalse(wallet.reveals().any { it.startsWith("reveal nativeSegwit:2") })
        assertTrue(account2.floorKey() in record().imported)
    }

    @Test
    fun `an account added after the import is imported on its own`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 2u))
        val wallet = openUsedSeed()
        syncAndScan()
        sut.newAddress()

        val account = OnchainAccount(AddressType.P2WPKH, 3u)
        sut.addAccount(account, "xpub-3")
        assertScanOwed(account)
        // The accounts that were imported are not held back with it
        sut.newAddress()

        // ldk-node has nothing for the new account. The answer is not empty, because account 0 is always asked for.
        syncAndScan()
        assertEquals(2, ldkReads.size)
        assertEquals(MAIN_SUFFIXES + "native_segwit_3", ldkReads.last().suffixes)
        assertTrue(account.floorKey() in record().imported)
        assertTrue(wallet.reveals().none { "nativeSegwit:3" in it })
        assertEquals(0u, sut.newAddress(account).index)
    }

    @Test
    fun `an account added with its addresses revealed in advance owes one scan`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 2u))
        val wallet = openUsedSeed()
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())

        // While the new account owes the import and a scan, which a reveal by the caller would be refused for
        val account = OnchainAccount(AddressType.P2WPKH, 3u)
        sut.addAccount(account, "xpub-3", revealToIndex = 999u)

        assertEquals(999u, wallet.revealed[account])
        assertEquals(999u, record().floorOf(account))
        assertScanOwed(account)
        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(account, 1_000u) }
        syncAndScan()
        assertEquals(listOf("fullScan(1000)", "fullScan(1000)"), wallet.scans())
        assertEquals(1000u, sut.newAddress(account).index)
        syncAndScan()
        assertEquals(2, wallet.scans().size)

        // An index at or below the floor reveals nothing and owes nothing, and one out of range is refused
        sut.addAccount(account, "xpub-3", revealToIndex = 500u)
        assertEquals(1001u, sut.newAddress(account).index)
        assertFailsWith<OnchainRevealLimitError> {
            sut.addAccount(OnchainAccount(AddressType.P2WPKH, 4u), "xpub-4", revealToIndex = MAX_REVEAL_INDEX + 1u)
        }
        assertFalse(wallet.calls.any { "nativeSegwit:4" in it })
    }

    @Test
    fun `ldk-node's index above the advance reveal of an added account becomes its floor`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 2u), index("native_segwit_3", 1_200u))
        val wallet = openUsedSeed()
        syncAndScan()

        val account = OnchainAccount(AddressType.P2WPKH, 3u)
        sut.addAccount(account, "xpub-3", revealToIndex = 999u)
        syncAndScan()

        assertEquals(1_200u, record().floorOf(account))
        assertEquals(2, wallet.scans().size)
        assertEquals(1_201u, sut.newAddress(account).index)
    }

    @Test
    fun `an entry of neither keychain counts as a receive index`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 5u, unidentified = 9u), index("taproot", null, unidentified = 4u))
        openUsedSeed()

        syncAndScan()

        assertEquals(mapOf(SEGWIT.floorKey() to 9u, TAPROOT.floorKey() to 4u), record().floors)
        assertEquals(9u, index("legacy", 9u, unidentified = 5u).revealIndex)
        assertNull(index("legacy", null).revealIndex)
    }

    @Test
    fun `storage suffixes are the ones ldk-node writes`() {
        assertEquals("legacy", LEGACY.ldkStorageSuffix)
        assertEquals("nested_segwit", NESTED.ldkStorageSuffix)
        assertEquals("native_segwit", SEGWIT.ldkStorageSuffix)
        assertEquals("taproot", TAPROOT.ldkStorageSuffix)
        assertEquals("native_segwit_1", OnchainAccount(AddressType.P2WPKH, 1u).ldkStorageSuffix)
        assertEquals("nested_segwit_7", OnchainAccount(AddressType.P2SH, 7u).ldkStorageSuffix)
        // Native segwit is asked for whatever is pending, and no suffix twice
        val taproot2 = OnchainAccount(AddressType.P2TR, 2u)
        assertEquals(
            MAIN_SUFFIXES + "taproot_2",
            OnchainLdkIndexImport.storageSuffixes(listOf(taproot2, TAPROOT, taproot2)),
        )
        assertEquals(MAIN_SUFFIXES, OnchainLdkIndexImport.storageSuffixes(emptyList()))
    }

    // endregion

    // region while it is pending

    @Test
    fun `a vss server that cannot be reached holds back nothing once the scan ran`() = importTest {
        ldkReadError = IOException("not connected")
        val wallet = openUsedSeed()
        assertScanOwed()
        assertEquals(facts(false, false, scanOwed = true, importOwed = true), sut.facts())

        // The sync does not fail for it, and its scan runs
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(1000uL, sut.balance().totalSats)
        sut.spendableOutputs()
        sut.addressAt(SEGWIT, OnchainKeychain.RECEIVE, 5u)

        // The scan covered the account, so the address after the last paid one is handed out
        // Without an answer each type that is off may have been used, so the scan covered them too
        assertEquals(MAIN_KEYS, record().scanned)
        assertEquals(facts(true, true, scanOwed = false, importOwed = true), sut.facts())
        assertEquals(0u, sut.newAddress().index)
        sut.revealReceiveAddresses(SEGWIT, 5u)
        assertScanOwed()
        syncAndScan()
        assertEquals(mapOf(SEGWIT.floorKey() to 5u), record().floors)

        // Once the server answers, the next try imports, and what it raises owes a sync. Sends stay allowed.
        ldkReadError = null
        ldkIndexes = listOf(index("native_segwit", 8u))
        sut.importLdkIndexes()
        assertScanOwed()
        assertTrue(sut.facts().completeOnce)
        // The same holds for a reveal while the sync is owed
        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 9u) }
        sut.revealReceiveAddresses(SEGWIT, 8u)
        assertEquals(8u, wallet.revealed[SEGWIT])
        syncAndScan()
        sut.revealReceiveAddresses(SEGWIT, 9u)
        // What a reveal adds may have been paid, so it owes a sync again
        assertScanOwed()
        syncAndScan()
        assertEquals(10u, sut.newAddress().index)
        assertEquals(1, wallet.scans().size)
    }

    @Test
    fun `a failed import is not tried again by every sync`() = importTest {
        ldkReadError = IOException("timed out")
        openUsedSeed()

        syncAndScan()
        syncAndScan()
        assertEquals(1, ldkReads.size)

        clock.instant += OnchainWalletService.IMPORT_RETRY_INTERVAL - 1.seconds
        syncAndScan()
        assertEquals(1, ldkReads.size)

        clock.instant += 1.seconds
        syncAndScan()
        assertEquals(2, ldkReads.size)

        // A clock that was set back does not put the import off for longer than the pause
        clock.instant -= 1.days
        syncAndScan()
        assertEquals(3, ldkReads.size)
        clock.instant += 1.days + OnchainWalletService.IMPORT_RETRY_INTERVAL

        // A caller that asks is not put off
        assertFailsWith<IOException> { sut.importLdkIndexes() }
        assertEquals(4, ldkReads.size)

        // And a new open tries at its first sync
        sut.stop()
        willOpen()
        sut.open(0)
        syncAndScan()
        assertEquals(5, ldkReads.size)
    }

    @Test
    fun `the import is tried when the electrum server is down`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        wallet.syncError = OnchainWalletException.Connection("refused")

        assertFailsWith<OnchainWalletException.Connection> { syncAndScan() }

        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
        assertTrue(wallet.scans().isEmpty())
        assertScanOwed()
    }

    @Test
    fun `a slow vss server holds no sync, and the scan until the read is given up`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        val start = currentTime

        // The sync ends while the read is still waiting, and what the read brings would cost a second scan
        syncAndScan()

        assertEquals(OnchainWalletService.LDK_IMPORT_GRACE.inWholeMilliseconds, currentTime - start)
        assertEquals(1, ldkReads.size)
        assertEquals(emptyList(), wallet.scans())
        assertEquals(emptySet(), record().imported)
        assertTrue(sut.facts().importOwed)

        // The read is given up at its deadline; the next one answers 4
        ldkReadHold = null
        ldkIndexes = listOf(index("native_segwit", 4u))
        sut.importLdkIndexes()
        assertEquals(OnchainWalletService.LDK_IMPORT_TIMEOUT.inWholeMilliseconds, currentTime - start)
        assertEquals(2, ldkReads.size)
        assertEquals(mapOf(SEGWIT.floorKey() to 4u), record().floors)
        assertTrue(sut.runOwedScan())
        assertEquals(listOf("fullScan(1000)"), wallet.scans())

        // The answer that comes after the wait was given up changes nothing
        val before = record()
        hold.release()
        runCurrent()
        assertEquals(before, record())
    }

    @Test
    fun `a sync after the import scans once although an account stays uncovered`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        // bitkit-core returns the account as synced only, at every scan
        wallet.scanKind = OnchainSyncKind.INCREMENTAL
        syncAndScan()
        assertEquals(1, wallet.scans().size)
        assertEquals(MAIN_KEYS, record().imported)
        assertScanOwed()
        val reads = ldkReads.size

        syncAndScan()
        assertEquals(2, wallet.scans().size)
        syncAndScan()
        assertEquals(3, wallet.scans().size)

        // Nothing is left to import, so no read was started either
        assertEquals(reads, ldkReads.size)
        assertScanOwed()
    }

    @Test
    fun `an import that ends within the wait of the sync gives one scan`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        wallet.scanKind = OnchainSyncKind.INCREMENTAL
        val start = currentTime

        syncAndScan()

        assertEquals(0L, currentTime - start)
        assertEquals(1, ldkReads.size)
        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
        // The scan began after the import, so it is the one that counts, also when it covers nothing
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
    }

    @Test
    fun `an import that ends during the scan leaves its account owing one sync`() = importTest {
        val scanHold = Hold()
        ldkReadError = IOException("offline")
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        wallet.scanHold = scanHold

        val sync = async { syncAndScan() }
        scanHold.reached.await()
        // The scan began after an import that failed; now the caller tries it again
        ldkReadError = null
        sut.importLdkIndexes()
        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
        wallet.scanHold = null
        scanHold.release()
        sync.await()

        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        // Without an answer each type that is off may have been used, so the scan covered them too
        assertEquals(MAIN_KEYS, record().scanned)
        assertScanOwed()
        assertFalse(sut.runOwedScan())
        sut.sync()
        assertEquals(7u, sut.newAddress().index)
    }

    @Test
    fun `no scan starts while an import runs that outlived its sync`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        sut.sync()

        assertFalse(sut.runOwedScan())
        assertEquals(emptyList(), wallet.scans())

        hold.release()
        sut.importLdkIndexes()
        assertTrue(sut.runOwedScan())
        assertEquals(1, ldkReads.size)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(7u, sut.newAddress().index)
    }

    @Test
    fun `a cancelled sync does not wait for the server`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        openUsedSeed()
        val start = currentTime
        val sync = launch { syncAndScan() }
        hold.reached.await()

        sync.cancel()
        sync.join()

        assertEquals(start, currentTime, "the sync waited")
        hold.release()
    }

    @Test
    fun `the sync of a new wallet does not wait behind the read of the wallet before it`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        openUsedSeed()
        val first = launch { runCatching { syncAndScan() } }
        hold.reached.await()

        sut.wipe(0)
        willOpen()
        val result = openNew()
        assertFalse(result.importPending)
        val start = currentTime
        syncAndScan()
        sut.importLdkIndexes()
        assertEquals(start, currentTime, "the new wallet waited")

        hold.release()
        first.join()
    }

    @Test
    fun `the deadline returns the answer or gives up`() = importTest {
        assertEquals(7, OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) { 7 })
        assertFailsWith<IOException> {
            OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) { throw IOException("bad response") }
        }
        val hold = Hold()
        val start = currentTime
        assertFailsWith<OnchainLdkImportError.TimedOut> {
            OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) {
                hold.pass()
                1
            }
        }
        assertEquals(5_000L, currentTime - start)
        hold.release()
    }

    @Test
    fun `the deadline holds for a call that does not end when it is cancelled`() = importTest {
        val hold = Hold()
        var ended = false
        val start = currentTime

        assertFailsWith<OnchainLdkImportError.TimedOut> {
            OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) {
                // As a blocking call into the client: it goes on whatever is cancelled around it
                withContext(NonCancellable) {
                    hold.pass()
                    ended = true
                }
            }
        }

        assertEquals(5_000L, currentTime - start)
        assertFalse(ended, "the deadline waited for the call")
        hold.release()
        // Lets the call run on: it was resumed from this coroutine, which has not suspended since
        yield()
        runCurrent()
        assertTrue(ended)
    }

    @Test
    fun `a cancelled caller stops waiting at the deadline's wait at once`() = importTest {
        val hold = Hold()
        val start = currentTime
        val caller = launch {
            OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) {
                withContext(NonCancellable) { hold.pass() }
            }
        }
        hold.reached.await()

        caller.cancel()
        caller.join()

        assertEquals(start, currentTime)
        hold.release()
    }

    @Test
    fun `a cancellation inside the read is a failure of the read and not of the caller`() = importTest {
        assertFailsWith<OnchainLdkReadInterrupted> {
            OnchainLdkIndexImport.withDeadline(5.seconds, backgroundScope) { throw CancellationException("retired") }
        }
    }

    @Test
    fun `a failure that can pass keeps the import pending`() = importTest {
        val wallet = openUsedSeed()
        val errors = listOf(
            IllegalStateException("server error"),
            IOException("login rejected"),
            CancellationException("clients shut down"),
            OnchainLdkImportError.TimedOut(),
        )
        errors.forEach {
            ldkReadError = it
            assertTrue(runCatching { sut.importLdkIndexes() }.isFailure)
            assertScanOwed()
        }
        assertEquals(errors.size, ldkReads.size)
        assertTrue(wallet.reveals().isEmpty())
        assertEquals(emptyMap(), record().floors)
        assertEquals(emptySet(), record().imported)
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
    }

    @Test
    fun `a store that cannot be read is left to the recovery scan`() = importTest {
        addAccount(2)
        ldkOtherAccounts = OnchainLdkRevealIndex::unreadable
        // What the wallet handed out itself stays its floor
        givenRecord(OnchainWalletFloors(isStoreCreated = true, importOwed = true).raise(TAPROOT, 7u))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)

        syncAndScan()

        val account2 = OnchainAccount(AddressType.P2WPKH, 2u)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(mapOf(TAPROOT.floorKey() to 7u, account2.floorKey() to 999u), record().floors)
        assertEquals(MAIN_KEYS + keys(account2), record().imported)
        assertEquals(0u, sut.newAddress().index)
        assertEquals(8u, sut.newAddress(TAPROOT).index)
        assertEquals(1, ldkReads.size)
    }

    @Test
    fun `an answer that is not about each account that was asked for is not used`() = importTest {
        val main = MAIN_SUFFIXES.map { index(it, 3u) }
        assertEquals(MAIN_SUFFIXES.toSet(), OnchainLdkIndexImport.bySuffix(main, MAIN_SUFFIXES).keys)
        listOf(
            // An extra account, a missing one, one twice, and one under another name
            main + index("taproot_9", 4u),
            main.drop(1),
            main.drop(1) + main.last(),
            main.drop(1) + index("nativeSegwit", 3u),
            emptyList(),
        ).forEach {
            assertFailsWith<OnchainLdkImportError.UnexpectedAnswer> {
                OnchainLdkIndexImport.bySuffix(it, MAIN_SUFFIXES)
            }
        }
        // It is the same at every try, so the recovery scan stands in
        ldkRawAnswer = main + index("taproot_9", 4u)
        val wallet = openUsedSeed()

        syncAndScan()

        assertTrue(wallet.reveals().isEmpty())
        assertEquals(emptyMap(), record().floors)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        sut.newAddress()
    }

    @Test
    fun `an answer that leaves an account out is not used`() = importTest {
        ldkRawAnswer = MAIN_SUFFIXES.drop(1).map { index(it, 3u) }
        val wallet = openUsedSeed()

        syncAndScan()

        assertTrue(wallet.reveals().isEmpty())
        assertEquals(emptyMap(), record().floors)
        assertEquals(MAIN_KEYS, record().imported)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
    }

    @Test
    fun `an account that cannot be read is left to the recovery scan and the others keep their floors`() =
        importTest {
            addAccount(1)
            addAccount(2)
            ldkIndexes = listOf(
                index("native_segwit", 30u),
                OnchainLdkRevealIndex.unreadable("taproot"),
                index("legacy", 7u),
                OnchainLdkRevealIndex.unreadable("native_segwit_1"),
                index("native_segwit_2", 500u),
            )
            val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)

            syncAndScan()

            val account1 = OnchainAccount(AddressType.P2WPKH, 1u)
            val account2 = OnchainAccount(AddressType.P2WPKH, 2u)
            assertEquals(
                mapOf(
                    SEGWIT.floorKey() to 30u,
                    LEGACY.floorKey() to 7u,
                    // Released versions revealed a watch-only account to 999 in advance
                    account1.floorKey() to 999u,
                    account2.floorKey() to 500u,
                ),
                record().floors,
            )
            assertFalse(wallet.reveals().any { it.startsWith("reveal taproot") })
            // Nothing stays pending: the widest scan stands in for the account that cannot be read
            assertEquals(MAIN_KEYS + keys(account1, account2), record().imported)
            assertEquals(WIDEST_STOP_GAP, record().requiredGap)
            assertEquals(listOf("fullScan(1000)"), wallet.scans())
            assertEquals(31u, sut.newAddress().index)
            assertEquals(0u, sut.newAddress(TAPROOT).index)
            assertEquals(1000u, sut.newAddress(account1).index)
            assertEquals(501u, sut.newAddress(account2).index)
            assertEquals(1, ldkReads.size)
        }

    @Test
    fun `an account without wallet data beside accounts that have some revealed nothing`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)

        syncAndScan()

        // The store is ldk-node's, so an account that is absent from it was never loaded: no wider scan is owed
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
        assertEquals(MAIN_KEYS, record().imported)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(0u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `a reread that finds an account unreadable keeps what was imported for it`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        syncAndScan()
        val before = record()

        ldkIndexes = listOf(OnchainLdkRevealIndex.unreadable("native_segwit"), index("taproot", 2u))
        sut.importLdkIndexes(reread = true)

        assertEquals(before.requiredGap, record().requiredGap)
        assertEquals(before.scanned, record().scanned)
        assertEquals(mapOf(SEGWIT.floorKey() to 30u, TAPROOT.floorKey() to 2u), record().floors)
        sut.newAddress()
    }

    // endregion

    // region an index no wallet reaches

    @Test
    fun `an index out of range becomes no floor and owes the widest scan`() = importTest {
        ldkIndexes = listOf(index("native_segwit", MAX_REVEAL_INDEX + 1u), index("taproot", 8u))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)

        sut.importLdkIndexes()

        assertEquals(mapOf(TAPROOT.floorKey() to 8u), record().floors, "the index is not a floor")
        assertFalse(wallet.reveals().any { it.startsWith("reveal nativeSegwit") })
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
        assertEquals(MAIN_KEYS, record().imported)
        // The scan stands in for the import
        assertScanOwed()
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(0u, sut.newAddress().index)
        assertEquals(1, ldkReads.size)
    }

    @Test
    fun `an index out of range after the recovery scan owes it once more and not after each read`() = importTest {
        givenRecord(
            OnchainWalletFloors(
                isStoreCreated = true,
                requiredGap = WIDEST_STOP_GAP,
                scanned = keys(SEGWIT),
                importOwed = true,
            )
        )
        addAccount(1)
        ldkIndexes = listOf(index("native_segwit", Int.MAX_VALUE.toUInt()), index("native_segwit_1", UInt.MAX_VALUE))
        willOpen()
        sut.open(0)

        sut.importLdkIndexes()

        val account1 = OnchainAccount(AddressType.P2WPKH, 1u)
        assertEquals(mapOf(account1.floorKey() to 999u), record().floors)
        assertScanOwed()
        assertScanOwed(account1)
        syncAndScan()
        sut.newAddress()

        // ldk-node's store still says so at the next start
        sut.importLdkIndexes(reread = true)
        assertEquals(keys(SEGWIT, account1), record().scanned)
        sut.newAddress()

        // Beside an index in range that is new it is news
        ldkIndexes = listOf(index("native_segwit", 30u, unidentified = UInt.MAX_VALUE))
        sut.importLdkIndexes(reread = true)
        assertEquals(keys(account1), record().scanned)
        assertEquals(30u, record().floorOf(SEGWIT))

        // A good answer ends it, so the next bad one is news again
        ldkIndexes = listOf(index("native_segwit", 30u))
        sut.importLdkIndexes(reread = true)
        assertEquals(keys(account1), record().refusedIndex)
        syncAndScan()
        ldkIndexes = listOf(index("native_segwit", UInt.MAX_VALUE))
        sut.importLdkIndexes(reread = true)
        assertScanOwed()
    }

    @Test
    fun `an index out of range that is read during the scan makes it count for nothing`() = importTest {
        val wallet = openUsedSeed()
        val hold = Hold()
        wallet.scanHold = hold
        sut.sync()
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        ldkIndexes = listOf(index("native_segwit", UInt.MAX_VALUE))
        sut.importLdkIndexes(reread = true)
        wallet.scanHold = null
        hold.release()
        scan.await()

        assertScanOwed()
        assertTrue(sut.runOwedScan())
        sut.newAddress()
    }

    @Test
    fun `an index that turns out of range on a wallet updated in place holds back the next address`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 6u))
        openUsedSeed()
        sut.importLdkIndexes()
        sut.sync()
        assertEquals(7u, sut.newAddress().index)

        ldkIndexes = listOf(index("native_segwit", MAX_REVEAL_INDEX + 1u))
        sut.importLdkIndexes(reread = true)

        assertEquals(mapOf(SEGWIT.floorKey() to 7u), record().floors)
        assertScanOwed()
        syncAndScan()
        assertEquals(8u, sut.newAddress().index)
    }

    @Test
    fun `an index in range beside one out of range still becomes the floor`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u, unidentified = 150_000u))
        val wallet = openUsedSeed()

        sut.importLdkIndexes()

        assertEquals(mapOf(SEGWIT.floorKey() to 30u), record().floors)
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
        assertScanOwed()
        syncAndScan()
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(31u, sut.newAddress().index)
    }

    @Test
    fun `the highest index that is taken is revealed in steps`() = importTest {
        ldkIndexes = listOf(index("native_segwit", MAX_REVEAL_INDEX))
        val wallet = openUsedSeed()
        wallet.revealStep = 9_999u

        sut.importLdkIndexes()

        assertEquals(MAX_REVEAL_INDEX, wallet.revealed[SEGWIT])
        assertTrue(wallet.reveals().size > 10)
        assertEquals(mapOf(SEGWIT.floorKey() to MAX_REVEAL_INDEX), record().floors)
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
    }

    // endregion

    // region repeats

    @Test
    fun `a repeated import reads and changes nothing`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed()
        syncAndScan()
        val before = record()
        val reveals = wallet.reveals()

        sut.importLdkIndexes()
        syncAndScan()

        assertEquals(1, ldkReads.size)
        assertEquals(before, record())
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(reveals, wallet.reveals())
    }

    @Test
    fun `an index at or below the floor owes no scan`() = importTest {
        // The wallet handed out up to 40 itself and was scanned; then the record of the import was lost
        givenRecord(
            OnchainWalletFloors(
                floors = mapOf(SEGWIT.floorKey() to 40u),
                isStoreCreated = true,
                requiredGap = 20u,
                scanned = keys(SEGWIT),
                importOwed = true,
            )
        )
        ldkIndexes = listOf(index("native_segwit", 40u))
        val wallet = willOpen()
        sut.open(0)
        val reveals = wallet.reveals()

        sut.importLdkIndexes()

        assertEquals(reveals, wallet.reveals())
        assertEquals(keys(SEGWIT), record().scanned)
        assertEquals(41u, sut.newAddress().index)
    }

    @Test
    fun `two syncs at once read once`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 3u))
        openUsedSeed()

        val first = async { syncAndScan() }
        hold.reached.await()
        val second = async { syncAndScan() }
        runCurrent()
        hold.release()
        first.await()
        second.await()

        assertEquals(1, ldkReads.size)
        sut.newAddress()
    }

    // endregion

    // region ldk-node still running

    @Test
    fun `a reread picks up what ldk-node revealed since`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed()
        syncAndScan()
        assertEquals(31u, sut.newAddress().index)

        // The node, still running beside the wallet, went on to 35
        ldkIndexes = listOf(index("native_segwit", 35u), index("taproot", 2u))
        sut.importLdkIndexes()
        assertEquals(1, ldkReads.size, "not without being asked to read again")

        sut.importLdkIndexes(reread = true)

        assertEquals(2, ldkReads.size)
        assertEquals(mapOf(SEGWIT.floorKey() to 35u, TAPROOT.floorKey() to 2u), record().floors)
        assertEquals(35u, wallet.revealed[SEGWIT])
        assertScanOwed()
        syncAndScan()
        assertEquals(36u, sut.newAddress().index)
        assertEquals(1, wallet.scans().size, "what the node revealed costs a sync and no scan")

        // Nothing new: nothing changes and no scan is owed
        val before = record()
        sut.importLdkIndexes(reread = true)
        assertEquals(before, record())
        sut.newAddress()

        // A store that answers nothing at a reread says nothing new about accounts that were imported
        ldkIndexes = emptyList()
        sut.importLdkIndexes(reread = true)
        assertEquals(WIDEST_STOP_GAP, record().requiredGap)
        assertEquals(before.scanned, record().scanned)
        sut.newAddress()
    }

    @Test
    fun `no scan starts while a sync waits for the import`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 12u))
        val wallet = openUsedSeed()
        val sync = async { sut.sync() }
        hold.reached.await()

        assertFalse(sut.runOwedScan())

        hold.release()
        sync.await()
        assertTrue(sut.runOwedScan())
        assertEquals(listOf("reveal nativeSegwit:0 to 12", "sync", "fullScan(1000)"), wallet.calls)
        assertEquals(13u, sut.newAddress().index)
    }

    // endregion

    // region what the wallet may do before its scan

    private suspend fun assertSends(expected: Boolean, message: String? = null) {
        val error = runCatching { sut.prepareSend("bcrt1q", 1_000uL, 2uL, null, 0, null) }.exceptionOrNull()
        assertEquals(expected, error !is OnchainWalletScanOwed, message)
        assertEquals(expected, sut.facts().completeOnce, message)
    }

    /** bitkit-core returns every account as synced only, so that no scan counts. */
    private fun FakeWallet.scansCountNothing() {
        scanKind = OnchainSyncKind.INCREMENTAL
    }

    @Test
    fun `a wallet created here is complete before its first sync`() = importTest {
        val wallet = willOpen()
        openNew()

        assertEquals(facts(true, true, scanOwed = false, importOwed = false), sut.facts())
        assertSends(true)
        assertTrue(wallet.calls.isEmpty())
    }

    @Test
    fun `a wallet sends after the import and one sync that began with every index revealed`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        openUsedSeed().scansCountNothing()
        assertSends(false)
        assertFalse(sut.facts().syncedOnce)
        sut.importLdkIndexes()
        assertSends(false, "no sync looked at the imported addresses")

        sut.sync()

        assertEquals(facts(true, true, scanOwed = true, importOwed = false), sut.facts())
        assertSends(true)
        // Kept across a restart
        sut = service()
        willOpen()
        sut.open(0)
        assertSends(true)
    }

    @Test
    fun `a sync that failed says nothing`() = importTest {
        val wallet = openUsedSeed()
        sut.importLdkIndexes()
        wallet.syncError = OnchainWalletException.Connection("refused")

        assertFailsWith<OnchainWalletException.Connection> { sut.sync() }

        assertEquals(facts(false, false, scanOwed = true, importOwed = false), sut.facts())
    }

    @Test
    fun `syncs without the import never make the wallet complete, and its scan does`() = importTest {
        ldkReadError = IOException("not connected")
        val wallet = openUsedSeed()
        wallet.scansCountNothing()
        repeat(3) { sut.sync() }
        assertEquals(facts(true, false, scanOwed = true, importOwed = true), sut.facts())
        assertSends(false)

        wallet.scanKind = OnchainSyncKind.FULL_SCAN
        sut.runOwedScan()

        assertEquals(facts(true, true, scanOwed = false, importOwed = true), sut.facts())
        assertSends(true)
        assertEquals(0u, sut.newAddress().index)
    }

    @Test
    fun `an import that comes after the scan raises the next address and never lowers it`() = importTest {
        for ((ldkIndex, next) in listOf(1u to 3u, 40u to 41u)) {
            ldkReadError = IOException("not connected")
            openUsedSeed()
            sut.sync()
            sut.runOwedScan()
            assertEquals(listOf(0u, 1u, 2u), List(3) { sut.newAddress().index })
            assertTrue(sut.facts().importOwed)

            ldkReadError = null
            ldkIndexes = listOf(index("native_segwit", ldkIndex))
            clock.instant += OnchainWalletService.IMPORT_RETRY_INTERVAL
            sut.sync()

            assertFalse(sut.facts().importOwed)
            assertEquals(next, sut.newAddress().index, "ldk-node stored '$ldkIndex'")
            sut.stop()
            stores.clear()
            floorStore.update(0) { null }
            sut = service()
        }
    }

    @Test
    fun `a sync of an account below its floor does not make the wallet complete`() = importTest {
        givenRecord(OnchainWalletFloors(isStoreCreated = true, requiredGap = WIDEST_STOP_GAP).raise(SEGWIT, 5u))
        val wallet = willOpen()
        wallet.scansCountNothing()
        wallet.revealErrors[SEGWIT] = OnchainWalletException.Persistence("disk full")
        sut.open(0)
        sut.sync()
        assertEquals(facts(true, false, scanOwed = true, importOwed = false), sut.facts())

        // The next sync reveals first
        wallet.revealErrors.clear()
        sut.sync()

        assertEquals(5u, wallet.revealed[SEGWIT])
        assertSends(true)
    }

    @Test
    fun `an import that raises a floor during the sync keeps that sync from making the wallet complete`() = importTest {
        givenRecord(OnchainWalletFloors(isStoreCreated = true, requiredGap = WIDEST_STOP_GAP))
        val wallet = willOpen()
        wallet.scansCountNothing()
        sut.open(0)
        val hold = Hold()
        wallet.syncHold = hold
        val sync = async { sut.sync() }
        hold.reached.await()
        ldkIndexes = listOf(index("native_segwit", 6u))
        sut.importLdkIndexes(reread = true)
        wallet.syncHold = null
        hold.release()
        sync.await()
        assertEquals(true, sut.facts().syncedOnce)
        assertSends(false)

        sut.sync()

        assertSends(true)
    }

    @Test
    fun `an account added later holds back no send, and hands out nothing before its own scan`() = importTest {
        openUsedSeed()
        syncAndScan()
        val account = OnchainAccount(AddressType.P2WPKH, 3u)

        sut.addAccount(account, "xpub-3")

        assertSends(true)
        assertEquals(true, sut.facts().scanOwed)
        assertScanOwed(account)
        sut.newAddress()
    }

    @Test
    fun `a wallet that is updated in place hands out the address after ldk-node's before its scan`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        wallet.scansCountNothing()
        assertScanOwed()

        sut.importLdkIndexes()

        assertEquals(keys(SEGWIT), record().indexed)
        assertScanOwed(SEGWIT)
        sut.sync()
        assertEquals(31u, sut.newAddress(SEGWIT).index)
        sut.revealReceiveAddresses(SEGWIT, 33u)
        sut.sync()
        assertEquals(34u, sut.newAddress(SEGWIT).index)
        // The other phone reserved up to 40 for contacts
        reserved = mapOf(AddressType.P2WPKH to 40u)
        assertScanOwed(SEGWIT)
        sut.sync()
        assertEquals(41u, sut.newAddress(SEGWIT).index)
        assertEquals(emptyList(), wallet.scans())
        // ldk-node never ran this type, or its index was lost
        assertScanOwed(TAPROOT)
        assertTrue(sut.facts().scanOwed)
        sut.stop()
        willOpen()
        sut.open(0)
        assertEquals(42u, sut.newAddress(SEGWIT).index)
    }

    @Test
    fun `a type ldk-node ran that is switched on later hands out its next address after one sync`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 3u), index("taproot", 5u))
        openUsedSeed()
        sut.sync()

        sut.addMonitoredAddressType(AddressType.P2TR)
        sut.addMonitoredAddressType(AddressType.P2SH)

        assertScanOwed(TAPROOT)
        sut.sync()
        assertEquals(6u, sut.newAddress(TAPROOT).index)
        assertScanOwed(NESTED)
    }

    @Test
    fun `an index ldk-node stored on another installation lets no address out before the scan`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()

        sut.importLdkIndexes()

        assertEquals(emptySet(), record().indexed)
        // The sync the raised floor owes is not enough here
        sut.sync()
        assertEquals(emptySet(), record().syncOwed)
        assertScanOwed()
    }

    @Test
    fun `an index that is confirmed counts, and one with a part that cannot be true does not`() = importTest {
        ldkNodeRan = true
        givenRecord(
            OnchainWalletFloors(
                isStoreCreated = true,
                requiredGap = WIDEST_STOP_GAP,
                importOwed = true,
                nodeIndexCurrent = true,
            ).raise(SEGWIT, 6u).raise(TAPROOT, 6u)
        )
        ldkIndexes = listOf(index("native_segwit", 6u), index("taproot", 6u, unidentified = MAX_REVEAL_INDEX + 1u))
        willOpen(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        sut.open(0)

        sut.importLdkIndexes()

        assertEquals(keys(SEGWIT), record().indexed)
        assertEquals(7u, sut.newAddress(SEGWIT).index)
        assertScanOwed(TAPROOT)
    }

    @Test
    fun `every loss takes back what the wallet knew`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        sut.sync()
        sut.newAddress()
        assertSends(true)

        stores.clear()
        sut = service()
        willOpen()
        sut.open(0)

        assertEquals(facts(false, false, scanOwed = true, importOwed = false), sut.facts())
        assertEquals(emptySet(), record().indexed)
        assertScanOwed()
        assertSends(false)

        sut.sync()
        assertSends(true)
        floorData.updateData { OnchainRevealFloorData() }
        assertEquals(facts(false, false, scanOwed = true, importOwed = true), sut.facts())
        assertSends(false)
    }

    @Test
    fun `an app that died after the scan was recorded is complete`() = importTest {
        ldkReadError = IOException("not connected")
        openUsedSeed()
        syncAndScan()
        val written = record()

        // Without an answer each type that is off may have been used, so the scan covered them too
        assertEquals(MAIN_KEYS, written.scanned)
        assertTrue(written.completeOnce)
        sut = service()
        willOpen()
        sut.open(0)
        assertSends(true)
    }

    /**
     * While the record is kept no index is handed out twice once the import is in, and after everything was lost none
     * at or below the last one that was paid or imported.
     */
    @Test
    fun `no address is handed out twice, whatever comes in between`() = importTest {
        repeat(200) { number ->
            val random = Random(number)
            val steps = mutableListOf<Int>()
            val stored = random.nextInt(40).toUInt()
            // Every second wallet was restored here, and may hand out addresses before its scan
            val isRestored = number % 2 == 1
            // Before the import nothing but ldk-node handed out addresses
            var handedOut = (0u..stored).toSet()
            var paid: UInt? = null
            // The last payment a full scan could see: without the import only such a scan tells of ldk-node's addresses
            var seen: UInt? = null
            ldkNodeRan = random.nextBoolean()
            ldkReadError = null
            ldkIndexes = listOf(index("native_segwit", stored))
            sut = service()
            if (isRestored) sut.wipeForSeed(0, isRestored = true)
            var wallet = openUsedSeed()
            wallet.syncGap = 25u.takeIf { isRestored }
            suspend fun restart(revealed: Map<OnchainAccount, UInt>) {
                sut = service()
                wallet = willOpen()
                wallet.revealed.putAll(revealed)
                wallet.paid = paid
                wallet.syncGap = 25u.takeIf { isRestored }
                sut.open(0)
            }
            repeat(20) {
                val step = random.nextInt(if (isRestored) 10 else 9)
                steps += step
                val trace = "sequence $number: $steps"
                when (step) {
                    0, 1 -> {
                        val floors = record()
                        val index = runCatching { sut.newAddress().index }
                            .onFailure { assertIs<OnchainWalletScanOwed>(it, trace) }
                            .getOrNull() ?: return@repeat
                        val isImported = SEGWIT.floorKey() in floors.imported
                        assertTrue(isImported || !floors.isScanOwed(SEGWIT), trace)
                        assertTrue(seen.let { it == null || index > it }, "$index at or below the paid one, $trace")
                        if (isImported) assertFalse(index in handedOut, "$index again, $trace")
                        handedOut = handedOut + index
                    }

                    2 -> {
                        paid = maxOf(paid ?: 0u, handedOut.random(random))
                        wallet.paid = paid
                    }

                    3 -> runCatching { sut.importLdkIndexes() }
                    4 -> {
                        ldkReadError = IOException("down").takeIf { random.nextBoolean() }
                        clock.instant += OnchainWalletService.IMPORT_RETRY_INTERVAL
                    }

                    5 -> {
                        val scans = wallet.scans().size
                        syncAndScan()
                        if (wallet.scans().size > scans) seen = paid
                    }

                    6 -> restart(wallet.revealed.toMap())
                    7 -> {
                        stores.clear()
                        restart(emptyMap())
                    }

                    // With files of ldk-node still there this would look like an update in place
                    8 -> if (!ldkNodeRan) {
                        stores.clear()
                        floorData.updateData { OnchainRevealFloorData() }
                        handedOut = (0u..maxOf(stored, paid ?: 0u)).toSet()
                        restart(emptyMap())
                    }

                    9 -> sut.nodeStarts(0)
                }
            }
            sut.wipe(0)
        }
    }

    // endregion

    // region a restored wallet, before its scan

    /** Opens a wallet the user restored here from its words. */
    private suspend fun openRestored(
        vararg types: OnchainAddressType = arrayOf(OnchainAddressType.NATIVE_SEGWIT),
    ): FakeWallet {
        sut.wipeForSeed(0, isRestored = true)
        return openUsedSeed(*types).also { it.syncGap = 20u }
    }

    private suspend fun assertHandsOut(index: UInt, account: OnchainAccount? = null) {
        assertEquals(index, sut.newAddress(account).index)
    }

    @Test
    fun `a restored wallet hands out the address after ldk-node's once a sync ran, and still scans`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        assertScanOwed()
        assertFalse(sut.facts().handsOutBeforeScan)

        sut.sync()

        assertEquals(30u, wallet.asked[SEGWIT])
        assertTrue(sut.facts().run { handsOutBeforeScan && scanOwed && completeOnce })
        assertHandsOut(31u)
        assertEquals(emptyList(), wallet.scans())
        // Also while the scan runs
        val hold = Hold().also { wallet.scanHold = it }
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        assertHandsOut(32u)
        hold.release()
        assertTrue(scan.await())
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(facts(true, true, scanOwed = false, importOwed = false).copy(isRestored = true), sut.facts())
        assertHandsOut(33u)
    }

    @Test
    fun `an old index passes over the paid addresses the first sync finds`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openRestored().paid = 35u

        sut.sync()

        assertHandsOut(36u)
    }

    @Test
    fun `a payment past the reach of the first sync is found by the scan, and the next address is behind it`() =
        importTest {
            listOf(60u, 330u).forEach { paid ->
                ldkIndexes = listOf(index("native_segwit", 30u), index("taproot", 4u))
                val wallet = openRestored(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
                wallet.paid = paid
                wallet.paidTaproot = paid

                sut.sync()
                assertHandsOut(31u)
                assertHandsOut(5u, TAPROOT)
                sut.runOwedScan()

                assertHandsOut(paid + 1u)
                assertHandsOut(paid + 1u, TAPROOT)
            }
        }

    @Test
    fun `an index that comes during the first sync or after it lets an address out after the next sync`() = importTest {
        listOf(false, true).forEach { isAfterSync ->
            ldkIndexes = listOf(index("native_segwit", 30u))
            val read = Hold().also { ldkReadHold = it }
            val wallet = openRestored()
            val hold = Hold().also { wallet.syncHold = it }
            val sync = async { sut.sync() }
            hold.reached.await()
            if (!isAfterSync) {
                read.release()
                sut.waitForRunningImport()
            }
            wallet.syncHold = null
            hold.release()
            sync.await()
            if (isAfterSync) {
                read.release()
                sut.waitForRunningImport()
            }
            assertFalse(sut.facts().importOwed)
            assertScanOwed()

            sut.sync()

            assertHandsOut(31u)
            ldkReadHold = null
        }
    }

    @Test
    fun `a restored wallet keeps the tip of its first sync as the end of its history`() = importTest {
        ldkReadError = IOException("down")
        var wallet = openRestored()
        assertEquals(UInt.MAX_VALUE, record().historyUpTo())
        wallet.syncError = IOException("half way")
        assertFailsWith<IOException> { sut.sync() }
        assertEquals(UInt.MAX_VALUE, record().historyUpTo())

        wallet.syncError = null
        wallet.tip = 100u
        sut.sync()
        assertEquals(100u, record().historyUpTo())

        // Neither a restart, nor a late import, nor the scan moves it
        sut = service()
        wallet = willOpen()
        wallet.tip = 105u
        sut.open(0)
        ldkReadError = null
        ldkIndexes = listOf(index("native_segwit", 30u))
        sut.importLdkIndexes()
        sut.sync()
        assertTrue(sut.runOwedScan())
        assertEquals(100u, record().historyUpTo())
    }

    @Test
    fun `payments from before the import of the old app are history, as those of a restore`() = importTest {
        sut.wipeForSeed(0, isRestored = false)
        val wallet = openUsedSeed()
        wallet.tip = 100u
        assertEquals(OnchainRestoreFacts(historyUpTo = UInt.MAX_VALUE, isScanOwed = true), restoreFacts())

        sut.sync()
        assertEquals(OnchainRestoreFacts(historyUpTo = 100u, isScanOwed = true), restoreFacts())

        assertTrue(sut.runOwedScan())
        assertEquals(OnchainRestoreFacts(historyUpTo = 100u, isScanOwed = false), restoreFacts())
    }

    private suspend fun restoreFacts() = record().restoreFacts(listOf(SEGWIT))

    @Test
    fun `the scan of a restore stays owed through syncs, a failed scan and a restart, and ends with the scan`() =
        importTest {
            var wallet = openRestored()
            sut.sync()
            assertTrue(record().isRestoreScanOwed(listOf(SEGWIT)))

            wallet.scanError = IOException("half way")
            assertFailsWith<IOException> { sut.runOwedScan() }
            assertTrue(record().isRestoreScanOwed(listOf(SEGWIT)))

            sut = service()
            wallet = willOpen()
            sut.open(0)
            sut.sync()
            assertTrue(record().isRestoreScanOwed(listOf(SEGWIT)))

            assertTrue(sut.runOwedScan())
            assertFalse(record().isRestoreScanOwed(listOf(SEGWIT)))
        }

    @Test
    fun `the scan of a restore stays owed while one of two accounts could not be revealed for it`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 4u), index("taproot", 9u))
        val wallet = openRestored(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        val loaded = listOf(SEGWIT, TAPROOT)
        wallet.revealErrors[TAPROOT] = OnchainWalletException.Persistence("disk full")
        sut.sync()
        assertTrue(sut.runOwedScan())
        assertFalse(record().isScanOwed(SEGWIT))
        assertTrue(record().isRestoreScanOwed(loaded))

        wallet.revealErrors.clear()
        assertTrue(sut.runOwedScan())
        assertFalse(record().isRestoreScanOwed(loaded))
    }

    @Test
    fun `a record of a restored wallet without the tip gets it at the next sync`() = importTest {
        val wallet = openRestored()
        sut.sync()
        sut.runOwedScan()
        floorStore.update(0) { it?.copy(restoredTip = null) }

        wallet.tip = 100u
        sut.sync()

        assertEquals(100u, record().historyUpTo())
    }

    @Test
    fun `a wallet that was not restored has no history by height`() = importTest {
        listOf(false, true).forEach { isInPlace ->
            ldkNodeRan = isInPlace
            openUsedSeed()
            sut.sync()
            sut.runOwedScan()
            assertNull(record().historyUpTo(), "in place: $isInPlace")
            sut.wipe(0)
        }
    }

    @Test
    fun `a restored wallet without a good index waits for its scan`() = importTest {
        val answers = mapOf<String, () -> Unit>(
            "empty" to { ldkIndexes = emptyList() },
            "not reached" to { ldkReadError = IOException("not connected") },
            "out of range" to { ldkIndexes = listOf(index("native_segwit", MAX_REVEAL_INDEX + 1u)) },
            "a part out of range" to { ldkIndexes = listOf(index("native_segwit", 3u, MAX_REVEAL_INDEX + 1u)) },
            "unreadable" to { ldkIndexes = listOf(OnchainLdkRevealIndex.unreadable("native_segwit")) },
        )
        answers.forEach { (name, given) ->
            ldkIndexes = emptyList()
            ldkReadError = null
            given()
            openRestored()

            repeat(2) { sut.sync() }

            assertEquals(emptySet(), record().indexed, name)
            assertFalse(sut.facts().handsOutBeforeScan, name)
            assertScanOwed()
            sut.runOwedScan()
            sut.newAddress()
        }
    }

    @Test
    fun `an index read once the node started here is not trusted, and one read before it stays`() = importTest {
        ldkReadError = IOException("not connected")
        openRestored()
        sut.sync()
        sut.nodeStarts(0)
        ldkReadError = null
        // The node wrote it over an empty store
        ldkIndexes = listOf(index("native_segwit", 0u))
        sut.importLdkIndexes()
        sut.sync()
        assertScanOwed()

        ldkIndexes = listOf(index("native_segwit", 30u))
        openRestored()
        sut.sync()
        sut.nodeStarts(0)
        sut.importLdkIndexes(reread = true)
        assertHandsOut(31u)
    }

    @Test
    fun `an index that raises no floor lets no address out before a sync either`() = importTest {
        reserved = mapOf(AddressType.P2WPKH to 30u)
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        wallet.syncError = OnchainWalletException.Connection("refused")
        assertFailsWith<OnchainWalletException.Connection> { sut.sync() }
        assertEquals(keys(SEGWIT), record().indexed)
        assertScanOwed()
        // Also where nothing says that the floor owes a sync
        floorStore.update(0) { it!!.copy(syncOwed = emptySet()) }
        assertScanOwed()

        wallet.syncError = null
        sut.sync()

        assertHandsOut(31u)
    }

    @Test
    fun `a lost store or record of a restored wallet waits for the scan`() = importTest {
        listOf(false, true).forEach { isRecordLost ->
            ldkIndexes = listOf(index("native_segwit", 30u))
            openRestored()
            sut.sync()
            assertHandsOut(31u)
            sut.stop()
            if (isRecordLost) floorStore.update(0) { null } else stores.clear()
            sut = service()
            willOpen()
            sut.open(0)
            assertScanOwed()

            sut.importLdkIndexes(reread = true)
            sut.sync()

            assertScanOwed()
            sut.runOwedScan()
            // The record held the address that was shown, and VSS does not
            assertHandsOut(if (isRecordLost) 31u else 32u)
        }
    }

    @Test
    fun `an index reserved for a contact during the scan holds an address back until a sync`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        sut.sync()
        assertHandsOut(31u)
        val hold = Hold().also { wallet.scanHold = it }
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        reserved = mapOf(AddressType.P2WPKH to 40u)

        assertScanOwed()

        assertFalse(sut.facts().handsOutBeforeScan)
        hold.release()
        scan.await()
        assertScanOwed()
        sut.sync()
        assertHandsOut(41u)
    }

    @Test
    fun `a restored wallet hands out 20 addresses before its scan, also across a restart`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u), index("taproot", 2u))
        openRestored(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        var told = 0
        sut.setFactsHandler { told++ }
        sut.sync()
        repeat(10) { sut.newAddress() }
        // A reveal counts each address, and one that asks for too many reveals none
        sut.revealReceiveAddresses(SEGWIT, 45u)
        sut.sync()
        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 51u) }
        // Nothing new at or below the floor
        sut.revealReceiveAddresses(SEGWIT, 45u)
        repeat(4) { sut.newAddress() }
        assertEquals(0, told)
        assertHandsOut(50u)
        assertEquals(1, told)
        assertFalse(sut.facts().handsOutBeforeScan)
        assertScanOwed()
        assertHandsOut(3u, TAPROOT)

        sut.stop()
        sut = service()
        val types = arrayOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        willOpen(*types)
        sut.open(0)
        sut.sync()
        assertScanOwed()
        assertHandsOut(4u, TAPROOT)

        sut.runOwedScan()
        repeat(25) { sut.newAddress() }
        assertEquals(20u, record().earlyAddresses[SEGWIT.floorKey()])
    }

    @Test
    fun `a restored wallet that died during its scan goes on behind the last address and still owes the scan`() =
        importTest {
            ldkIndexes = listOf(index("native_segwit", 30u))
            val wallet = openRestored()
            sut.sync()
            assertHandsOut(31u)
            val hold = Hold().also { wallet.scanHold = it }
            val scan = async { runCatching { sut.runOwedScan() } }
            hold.reached.await()
            sut.stop()
            hold.release()
            scan.await()

            sut = service()
            willOpen()
            sut.open(0)

            assertTrue(sut.facts().run { scanOwed && handsOutBeforeScan })
            assertHandsOut(32u)
            assertTrue(sut.runOwedScan())
        }

    @Test
    fun `an address waits until the syncs find nothing new behind the last known one`() = importTest {
        // The first sync looked behind index 0 only, and the index came after it
        ldkReadError = IOException("not connected")
        val wallet = openRestored()
        wallet.syncGap = 25u
        wallet.syncKind = OnchainSyncKind.FULL_SCAN
        sut.sync()
        assertEquals(1, wallet.syncs())
        ldkReadError = null
        ldkIndexes = listOf(index("native_segwit", 30u))
        sut.importLdkIndexes()
        wallet.syncKind = OnchainSyncKind.INCREMENTAL
        // 5 to 30 were never paid
        wallet.paidRun = 31u..70u
        val owed = mutableListOf<Int>()
        sut.setFactsHandler { owed += wallet.syncs() }

        sut.sync()

        assertEquals(4, wallet.syncs())
        // The screens hear of it before the first repeat. The account owes a sync until the last one ended
        assertEquals(listOf(2), owed)
        assertHandsOut(71u)
        sut.sync()
        assertEquals(5, wallet.syncs())

        // The same behind an index that was reserved for a contact
        reserved = mapOf(AddressType.P2WPKH to 90u)
        wallet.paidRun = 91u..130u
        assertScanOwed()
        sut.sync()
        assertHandsOut(131u)
    }

    @Test
    fun `a full scan of the first sync needs no second one`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        wallet.syncKind = OnchainSyncKind.FULL_SCAN
        wallet.paid = 35u

        sut.sync()

        assertEquals(1, wallet.syncs())
        assertHandsOut(36u)
    }

    @Test
    fun `an address waits for the scan when the syncs find more each time`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        wallet.syncGap = 25u
        wallet.paidRun = 31u..1_000u

        sut.sync()

        assertEquals(11, wallet.syncs())
        assertScanOwed()
        wallet.paidRun = null
        repeat(2) { sut.sync() }
        assertScanOwed()
        assertFalse(sut.facts().handsOutBeforeScan)
        wallet.paidRun = 31u..1_000u
        sut.runOwedScan()
        assertHandsOut(1_001u)
    }

    @Test
    fun `an address waits when the sync behind what was found fails, until the next one`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        wallet.syncGap = 25u
        wallet.paidRun = 31u..70u
        wallet.onSynced = { wallet.syncError = OnchainWalletException.Connection("refused") }

        sut.sync()

        assertEquals(2, wallet.syncs())
        assertScanOwed()
        wallet.onSynced = {}
        wallet.syncError = null
        sut.sync()
        assertHandsOut(71u)
    }

    @Test
    fun `no address comes out between what a sync found and the sync behind it`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openRestored()
        wallet.syncGap = 25u
        sut.sync()
        wallet.onSynced = { assertHandsOut(31u) }
        sut.sync()

        var owed = 0
        sut.setSyncOwedHandler { owed++ }
        wallet.paidRun = 32u..80u
        wallet.onSynced = {
            assertScanOwed()
            assertEquals(1, owed)
            wallet.onSynced = {}
        }
        sut.sync()

        assertHandsOut(81u)
    }

    @Test
    fun `the start of the node waits 3 seconds for the import of a restored wallet`() = importTest {
        listOf(true, false).forEach { isInTime ->
            ldkIndexes = listOf(index("native_segwit", 30u))
            val read = Hold().also { ldkReadHold = it }
            openRestored()
            val before = currentTime
            val start = async { sut.nodeStarts(0) }
            read.reached.await()
            runCurrent()
            assertFalse(start.isCompleted)
            if (isInTime) read.release()
            start.await()
            assertEquals(if (isInTime) 0L else 3_000L, currentTime - before)
            read.release()
            sut.waitForRunningImport()
            sut.sync()

            if (isInTime) assertHandsOut(31u) else assertScanOwed()
            ldkReadHold = null
        }
    }

    @Test
    fun `an index is not trusted either when the start of the node could not be written`() = importTest {
        ldkReadError = IOException("not connected")
        openRestored()
        sut.sync()
        floorWrites.error = IOException("disk full")
        assertFailsWith<IOException> { sut.nodeStarts(0) }
        floorWrites.error = null
        assertFalse(record().nodeStarted)
        ldkReadError = null
        ldkIndexes = listOf(index("native_segwit", 0u))

        sut.importLdkIndexes()
        sut.sync()

        assertScanOwed()
        assertTrue(record().nodeStarted)

        // The next wallet that is restored here starts anew
        ldkIndexes = listOf(index("native_segwit", 30u))
        openRestored()
        sut.sync()
        assertHandsOut(31u)
    }

    @Test
    fun `contacts leave the last address before the scan to the receive screen`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openRestored()
        sut.sync()
        repeat(19) { sut.newAddress(isForContact = true) }

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(isForContact = true) }

        assertTrue(sut.facts().handsOutBeforeScan)
        assertHandsOut(50u)
        assertScanOwed()
        sut.runOwedScan()
        assertEquals(51u, sut.newAddress(isForContact = true).index)
    }

    @Test
    fun `a wallet updated in place shows an address before and during its scan`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        val wallet = openUsedSeed()
        val readiness = OnchainReadiness()
        suspend fun wait(isScanRunning: Boolean = false): OnchainAddressWait {
            readiness.set(sut.facts())
            return readiness.state.value.copy(isScanRunning = isScanRunning).addressWait()
        }
        assertEquals(OnchainAddressWait.LOADING, wait())

        sut.sync()

        assertTrue(sut.facts().run { scanOwed && !isRestored })
        assertEquals(OnchainAddressWait.NONE, wait())
        val hold = Hold().also { wallet.scanHold = it }
        val scan = async { sut.runOwedScan() }
        hold.reached.await()
        assertEquals(OnchainAddressWait.NONE, wait(isScanRunning = true))
        // More than a restored wallet has before its scan
        repeat(25) { assertHandsOut(31u + it.toUInt()) }
        hold.release()
        assertTrue(scan.await())
    }

    @Test
    fun `an import that ends after the start of the node lets no address out, and the scan is paid`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        val read = Hold().also { ldkReadHold = it }
        sut.wipeForSeed(0, isRestored = true)
        val wallet = willOpen()
        val scan = Hold().also { wallet.scanHold = it }
        val walletState = MutableStateFlow(WalletState(walletExists = true))
        val readiness = OnchainReadiness()
        // The starter limits its dispatcher to one task at a time, which an unconfined one does not allow
        val starter = starter(StandardTestDispatcher(testScheduler), readiness, walletState)
        try {
            starter.start(mock())
            // Not advanceTimeBy: what an unconfined caller resumes runs only once the caller is suspended
            delay(1.seconds)
            starter.beforeNodeStarts(0)
            read.release()
            delay(3.minutes)

            assertTrue(scan.reached.isCompleted)
            assertFalse(readiness.state.value.importOwed)
            assertScanOwed()
            assertEquals(OnchainAddressWait.LOADING, readiness.state.value.addressWait())
            scan.release()
            delay(3.minutes)

            assertFalse(readiness.state.value.scanOwed)
            assertEquals(OnchainAddressWait.NONE, readiness.state.value.addressWait())
            assertHandsOut(31u)
        } finally {
            walletState.update { it.copy(walletExists = false) }
            sut.stop()
            runCurrent()
        }
    }

    private fun starter(
        dispatcher: CoroutineDispatcher,
        readiness: OnchainReadiness,
        walletState: MutableStateFlow<WalletState>,
    ): OnchainWalletStarter {
        val walletRepo = mock<WalletRepo> { on { this.walletState } doReturn walletState }
        val lightningRepo = mock<LightningRepo> { on { isRecoveryMode } doReturn MutableStateFlow(false) }
        val backupRepo = mock<BackupRepo> { on { restoreInProgress } doReturn MutableStateFlow(false) }
        val network = mock<ConnectivityRepo> { on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED) }
        val spark = mock<SparkRepo> { on { state } doReturn MutableStateFlow(SparkState()) }
        return OnchainWalletStarter(
            bgDispatcher = dispatcher,
            wallet = sut,
            readiness = readiness,
            walletRepo = { walletRepo },
            lightningRepo = { lightningRepo },
            backupRepo = { backupRepo },
            connectivityRepo = network,
            appForeground = AppForeground().also { it.set(true) },
            nodeServiceFgState = NodeServiceFgState(),
            keychain = keychain,
            profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            watchOnlyAccountRepo = { mock() },
            watchOnlyAccountsWork = mock(),
            sparkRepo = { spark },
            clock = clock,
        ).also { it.timeSource = testDispatcher.scheduler.timeSource }
    }

    @Test
    fun `a watch-only account of a restored wallet waits for its scan`() = importTest {
        addAccount(1)
        ldkOtherAccounts = { index(it, 30u) }
        openRestored()

        repeat(2) { sut.sync() }

        assertEquals(MAIN_KEYS, record().indexed)
        assertScanOwed(OnchainAccount(AddressType.P2WPKH, 1u))
        assertHandsOut(31u)
    }

    // endregion

    // region interruptions

    @Test
    fun `an import that fails half way goes on from there`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 4u), index("taproot", 9u))
        val wallet = openUsedSeed(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        wallet.revealErrors[TAPROOT] = OnchainWalletException.Persistence("disk full")

        assertFailsWith<OnchainWalletException.Persistence> { sut.importLdkIndexes() }

        // The floor is written before the wallet has the addresses, so nothing is left to import
        assertEquals(mapOf(SEGWIT.floorKey() to 4u, TAPROOT.floorKey() to 9u), record().floors)
        assertEquals(MAIN_KEYS, record().imported)
        assertEquals(keys(SEGWIT, TAPROOT), record().syncOwed)
        assertScanOwed(SEGWIT)
        assertScanOwed(TAPROOT)

        // A sync that began without the addresses does not count for them
        sut.sync()
        assertEquals(keys(TAPROOT), record().syncOwed)

        wallet.revealErrors.clear()
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertEquals(10u, sut.newAddress(TAPROOT).index)
    }

    @Test
    fun `an app that died before the answer still owes the import`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        openUsedSeed()
        val dead = sut
        val read = launch { runCatching { dead.importLdkIndexes() } }
        hold.reached.await()

        // The next start, with no request from the caller
        ldkReadHold = null
        ldkIndexes = listOf(index("native_segwit", 6u))
        sut = service()
        willOpen()
        val result = sut.open(0)

        assertTrue(result.importPending)
        assertScanOwed()
        syncAndScan()
        assertEquals(7u, sut.newAddress().index)
        hold.release()
        read.join()
    }

    @Test
    fun `an app that died while the wallet revealed what a reread brought still owes the sync`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val first = openUsedSeed()
        syncAndScan()
        // A scan covered the account before the import got its answer
        ldkIndexes = listOf(index("native_segwit", 9u))
        val hold = Hold()
        first.revealHold = hold
        val dead = sut
        val read = launch { runCatching { dead.importLdkIndexes(reread = true) } }
        hold.reached.await()

        // Died in the reveal: the floor is written with the sync it owes, and the scan before it still counts
        assertEquals(keys(SEGWIT), record().scanned)
        assertEquals(keys(SEGWIT), record().syncOwed)
        assertEquals(mapOf(SEGWIT.floorKey() to 9u), record().floors)

        sut = service()
        val wallet = willOpen()
        sut.open(0)
        assertEquals(9u, wallet.revealed[SEGWIT])
        assertScanOwed()
        syncAndScan()
        assertEquals(10u, sut.newAddress().index)
        assertEquals(emptyList(), wallet.scans())
        read.cancel()
        hold.release()
        read.join()
    }

    @Test
    fun `an app that died in the reveal of the first import still owes the scan and the sync`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val first = openUsedSeed()
        val hold = Hold()
        first.revealHold = hold
        val dead = sut
        val read = launch { runCatching { dead.importLdkIndexes() } }
        hold.reached.await()

        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
        assertEquals(keys(SEGWIT), record().syncOwed)

        sut = service()
        val wallet = willOpen()
        sut.open(0)
        assertEquals(6u, wallet.revealed[SEGWIT])
        assertScanOwed()
        syncAndScan()
        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
        assertEquals(7u, sut.newAddress().index)
        read.cancel()
        hold.release()
        read.join()
    }

    @Test
    fun `a wipe during the read leaves no record and a new wallet owes nothing`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 6u))
        openUsedSeed()
        val read = async { runCatching { sut.importLdkIndexes() } }
        hold.reached.await()

        sut.wipe(0)
        hold.release()
        assertIs<OnchainWalletNotOpen>(read.await().exceptionOrNull())

        assertNull(floorStore.load(0), "the import did not bring the record back")

        // A wallet created after the wipe
        ldkReadHold = null
        willOpen()
        val result = openNew()
        assertFalse(result.importPending)
        assertEquals(0u, sut.newAddress().index)
    }

    @Test
    fun `an answer for a wallet that was replaced is not applied`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        ldkIndexes = listOf(index("native_segwit", 6u))
        openUsedSeed()
        val read = async { runCatching { sut.importLdkIndexes() } }
        hold.reached.await()

        // The wallet is stopped and opened again while the read is on the network
        ldkReadHold = null
        val second = willOpen()
        sut.open(0)
        hold.release()
        assertIs<OnchainWalletNotOpen>(read.await().exceptionOrNull())

        assertTrue(second.reveals().isEmpty())
        assertEquals(emptyMap(), record().floors)
        assertScanOwed()
        // Its own first sync is not put off by the failure of the other one
        syncAndScan()
        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
    }

    @Test
    fun `a wallet that owes the import does not wait for the read of the wallet before it`() = importTest {
        val hold = Hold()
        ldkReadHold = hold
        openUsedSeed()
        val first = launch { runCatching { syncAndScan() } }
        hold.reached.await()

        // The same seed is opened again while the read of the first open has no answer
        ldkReadHold = null
        ldkIndexes = listOf(index("native_segwit", 6u))
        willOpen()
        assertTrue(sut.open(0).importPending)
        val start = currentTime
        sut.importLdkIndexes()
        syncAndScan()

        assertEquals(start, currentTime, "the wallet waited for another wallet's read")
        assertEquals(2, ldkReads.size)
        assertEquals(7u, sut.newAddress().index)
        hold.release()
        first.join()
    }

    @Test
    fun `a seed that changed in the keychain is not read for the open wallet`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 6u))
        val wallet = openUsedSeed()
        val before = record()

        // Another wallet was restored into the keychain while this one is open
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("zoo ".repeat(11) + "wrong")
        assertFailsWith<OnchainLdkImportError.SeedChanged> { sut.importLdkIndexes() }
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("other")
        assertFailsWith<OnchainLdkImportError.SeedChanged> { sut.importLdkIndexes() }

        assertTrue(ldkReads.isEmpty(), "the store of the other seed was read")
        assertEquals(before, record())
        assertTrue(wallet.reveals().isEmpty())
        assertScanOwed()
        assertFalse(OnchainLdkImportError.SeedChanged().isFinal)

        // With the seed of the wallet again, an empty passphrase being none, the import goes on
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("")
        sut.importLdkIndexes()
        assertEquals(mapOf(SEGWIT.floorKey() to 6u), record().floors)
    }

    @Test
    fun `a wallet with a passphrase is read with it and with no other`() = importTest {
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("TREZOR")
        openUsedSeed()

        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(null)
        assertFailsWith<OnchainLdkImportError.SeedChanged> { sut.importLdkIndexes() }

        assertTrue(ldkReads.isEmpty())
        assertScanOwed()
    }

    @Test
    fun `a wiped wallet that is created again owes nothing`() = importTest {
        ldkNodeRan = true
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        syncAndScan()
        assertEquals(31u, sut.newAddress().index)

        // On Android the app writes marker files of its own into ldk-node's directory. They say nothing about a wallet
        // that was created here.
        sut.wipe(0)
        val wallet = willOpen()
        val result = openNew()

        assertEquals(OnchainWalletOpenResult(), result)
        assertFalse(record().importOwed)
        assertNull(record().requiredGap)
        assertEquals(0u, sut.newAddress().index)
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertTrue(wallet.scans().isEmpty())
        assertFalse(record().nodeIndexCurrent)
    }

    @Test
    fun `a lost store keeps what was imported`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u), index("taproot", 4u))
        openUsedSeed()
        syncAndScan()
        sut.stop()

        // The store is gone, the record is not
        stores.clear()
        val wallet = willOpen()
        val result = sut.open(0)

        assertFalse(result.importPending)
        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertEquals(listOf("reveal nativeSegwit:0 to 30"), wallet.reveals())
        assertScanOwed()
        syncAndScan()
        assertEquals(1, ldkReads.size)
        assertEquals(31u, sut.newAddress().index)
    }

    @Test
    fun `a lost record owes the import again`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        syncAndScan()
        sut.stop()

        // The floors file could not be read and started again
        floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) }
        val wallet = willOpen()
        val result = sut.open(0)

        assertTrue(result.importPending)
        assertScanOwed()
        syncAndScan()
        assertEquals(2, ldkReads.size)
        assertEquals(listOf("fullScan(1000)"), wallet.scans())
        assertEquals(31u, sut.newAddress().index)
    }

    @Test
    fun `a record deleted while the wallet is open owes the import again`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        syncAndScan()
        sut.newAddress()

        floorData.updateData { OnchainRevealFloorData() }

        assertScanOwed()
        syncAndScan()
        assertEquals(mapOf(SEGWIT.floorKey() to 31u), record().floors, "the floors of the session are kept")
        assertEquals(32u, sut.newAddress().index)
    }

    @Test
    fun `the record of another seed gives its import to no one`() = importTest {
        // A wipe removed the store of an imported wallet and died before it removed the record
        floorStore.update(0) {
            OnchainWalletFloors(
                floors = mapOf(SEGWIT.floorKey() to 300u),
                isStoreCreated = true,
                requiredGap = 20u,
                walletTag = "the wallet that was wiped",
                importOwed = true,
                imported = MAIN_KEYS,
            )
        }

        // A restored seed at that index owes its own import
        openUsedSeed()

        assertEquals(emptySet(), record().imported)
        assertEquals(emptyMap(), record().floors)
        assertScanOwed()
    }

    @Test
    fun `floors in a record without a tag are dropped with what was imported, and the import is owed`() = importTest {
        floorStore.update(0) {
            OnchainWalletFloors(
                floors = mapOf(SEGWIT.floorKey() to 300u),
                isStoreCreated = true,
                requiredGap = 20u,
                importOwed = true,
                imported = MAIN_KEYS,
            )
        }
        stores += core.storagePath(0)
        willOpen()

        val result = sut.open(0)

        assertTrue(result.importPending)
        assertEquals(emptySet(), record().imported)
        assertEquals(emptyMap(), record().floors)
        assertEquals(SEED_TAG, record().walletTag)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `a new seed after a wipe that died halfway owes no import`() = importTest {
        floorStore.update(0) {
            OnchainWalletFloors(requiredGap = 20u, walletTag = "the wallet that was wiped", importOwed = true)
        }
        willOpen()

        val result = openNew()

        assertFalse(result.importPending)
        assertFalse(record().importOwed)
        assertEquals(0u, sut.newAddress().index)
        assertTrue(ldkReads.isEmpty())
    }

    @Test
    fun `a request of an open that died owes the import too`() = importTest {
        val hold = Hold()
        opens += HeldOpen(FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT)), hold)
        val dead = service()
        val open = launch { runCatching { dead.open(0) } }
        hold.reached.await()

        willOpen()
        val result = sut.open(0)

        assertTrue(result.importPending)
        assertTrue(record().importOwed)
        open.cancel()
        hold.release()
        open.join()
    }

    @Test
    fun `the import and the scan stay done when the wallet is opened again`() = importTest {
        ldkIndexes = listOf(index("native_segwit", 30u))
        openUsedSeed()
        syncAndScan()
        sut.stop()

        willOpen()
        val result = sut.open(0)

        assertFalse(result.importPending)
        assertNull(result.owedScanStopGap)
        assertEquals(31u, sut.newAddress().index)
        assertEquals(1, ldkReads.size)
    }

    // endregion
}

@OptIn(ExperimentalTime::class)
private class MutableClock(var instant: Instant) : Clock {
    override fun now(): Instant = instant
}

/** A store whose writes can fail. */
private class FailingWrites<T>(private val store: DataStore<T>) : DataStore<T> by store {
    var error: Throwable? = null

    override suspend fun updateData(transform: suspend (t: T) -> T): T {
        error?.let { throw it }
        return store.updateData(transform)
    }
}

private data class LdkRead(
    val walletIndex: Int,
    val suffixes: List<String>,
    val mnemonic: String,
    val passphrase: String?,
)

/** A point a stand-in waits at until the test lets it go on. */
internal class Hold {
    val reached = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    suspend fun pass() {
        reached.complete(Unit)
        released.await()
    }

    fun release() {
        released.complete(Unit)
    }
}

private class HeldOpen(val wallet: FakeWallet, val hold: Hold)

/** bitkit-core's wallet as far as the import uses it: what is loaded, what is revealed, and the calls in order. */
internal class FakeWallet private constructor(private val types: MutableList<OnchainAddressType>) {
    companion object {
        const val SEED_XPUB = "tpub-seed"

        fun watchedAddress(index: UInt, account: UInt = 0u) = "watched-$account-$index"

        suspend fun create(types: List<OnchainAddressType>): FakeWallet = FakeWallet(types.toMutableList()).also {
            it.stub()
        }

        private fun account(type: Any?, accountIndex: Any?) =
            OnchainAccount((type as OnchainAddressType).toAddressType(), accountIndex.toString().toUInt())

        private fun OnchainAddressType.toAddressType() = when (this) {
            OnchainAddressType.LEGACY -> AddressType.P2PKH
            OnchainAddressType.NESTED_SEGWIT -> AddressType.P2SH
            OnchainAddressType.NATIVE_SEGWIT -> AddressType.P2WPKH
            OnchainAddressType.TAPROOT -> AddressType.P2TR
        }
    }

    val mock = mock<OnchainWalletInterface>()
    val calls = mutableListOf<String>()
    val revealed = mutableMapOf<OnchainAccount, UInt>()
    val revealErrors = mutableMapOf<OnchainAccount, Throwable>()
    val addAccountErrors = mutableMapOf<UInt, Throwable>()

    /** What was revealed when the last sync or scan that succeeded began: the server was asked for all of it. */
    var asked = mapOf<OnchainAccount, UInt>()
    var syncError: Throwable? = null
    var scanError: Throwable? = null
    var syncHold: Hold? = null
    var tip = 1u

    /** The highest index of account 0 that was paid. A full scan reveals up to it. */
    var paid: UInt? = null

    /** The same for taproot. */
    var paidTaproot: UInt? = null

    /** Receive indexes of account 0 that were all paid, one after the other. */
    var paidRun: UIntRange? = null

    /** How far past the last revealed address a sync finds what was paid. Null for a sync that finds nothing. */
    var syncGap: UInt? = null
    var syncKind = OnchainSyncKind.INCREMENTAL

    /** Runs when a sync has moved the wallet and did not return yet. */
    var onSynced: suspend () -> Unit = {}
    private val found = mutableSetOf<String>()
    var scanHold: Hold? = null

    /** The transactions the wallet lists, each paying one receive address of account 1. */
    val payments = mutableMapOf<String, UInt>()

    /** What a full scan returns for each account. Anything but a full scan leaves the account owing one. */
    var scanKind = OnchainSyncKind.FULL_SCAN
    var revealHold: Hold? = null

    /** How far one reveal goes ahead of what is revealed, as bitkit-core limits it. Null for no limit. */
    var revealStep: UInt? = null
    private val accounts = mutableListOf<OnchainWalletAccount>()

    fun load(configs: List<OnchainWalletAccountConfig>) {
        configs.forEach {
            addAccountErrors[it.accountIndex]?.let { error -> throw error }
            accounts += OnchainWalletAccount(it.addressType, it.accountIndex)
        }
    }

    fun reveals(): List<String> = calls.filter { it.startsWith("reveal") }

    fun scans(): List<String> = calls.filter { it.startsWith("fullScan") }

    fun syncs(): Int = calls.count { it == "sync" }

    private fun find(index: UInt) {
        val segwit = OnchainAccount(AddressType.P2WPKH)
        found += "paid-$index"
        revealed[segwit] = maxOf(revealed[segwit] ?: 0u, index)
    }

    private fun loaded() = types.map { OnchainWalletAccount(it, 0u) } + accounts

    private fun result(kind: OnchainSyncKind) =
        OnchainSyncResult(loaded().map { OnchainAccountSyncResult(it, kind) }, tipHeight = tip, joined = false)

    @Suppress("LongMethod")
    private suspend fun stub() {
        whenever(mock.listMonitoredAddressTypes()).thenAnswer { types.toList() }
        whenever(mock.listOnchainWalletAccounts()).thenAnswer { accounts.toList() }
        whenever(mock.status()).thenReturn(OnchainWalletStatus(1u, "hash", null, "ssl://electrum.example:50002"))
        whenever(mock.exportOnchainWalletAccountXpub(OnchainAddressType.NATIVE_SEGWIT, 0u)).thenReturn(SEED_XPUB)
        whenever(mock.balance()).thenReturn(OnchainWalletBalance(1000uL, 900uL, 0uL, 0uL, 0uL, 0uL))
        whenever(mock.listSpendableOutputs()).thenReturn(emptyList())
        whenever(mock.addressInfoForAccountAtIndex(any(), any(), any(), any())).thenAnswer {
            val index = it.getArgument<Any>(3).toString().toUInt()
            OnchainAddressInfo(index, "bcrt1q$index", OnchainKeychainKind.EXTERNAL)
        }
        whenever(mock.listTransactions()).thenAnswer {
            (payments.keys + found).map { OnchainWalletTransaction(it, 1L, null, false, null, null, null, null, null) }
        }
        whenever(mock.addressInfosForAccount(any(), any(), any(), any(), any())).thenAnswer {
            val account = it.getArgument<Any>(1).toString().toUInt()
            val start = it.getArgument<Any>(3).toString().toUInt()
            val count = it.getArgument<Any>(4).toString().toUInt()
            (start until start + count).map { index ->
                OnchainAddressInfo(index, watchedAddress(index, account), OnchainKeychainKind.EXTERNAL)
            }
        }
        whenever(mock.sync()).doSuspendableAnswer {
            calls += "sync"
            val planned = revealed.toMap()
            syncHold?.pass()
            syncError?.let { error -> throw error }
            asked = planned
            syncGap?.let { gap ->
                val reach = (planned[OnchainAccount(AddressType.P2WPKH)] ?: 0u) + gap
                val run = paidRun?.takeIf { run -> run.first <= reach }?.let { run -> minOf(run.last, reach) }
                listOfNotNull(paid?.takeIf { index -> index <= reach }, run).forEach(::find)
            }
            onSynced()
            result(syncKind)
        }
        whenever(mock.fullScan(anyOrNull())).doSuspendableAnswer {
            calls += "fullScan(${it.getArgument<Any>(0)})"
            scanError?.let { error -> throw error }
            // What the scan covers is planned when it starts
            val result = result(scanKind)
            val planned = revealed.toMap()
            scanHold?.pass()
            asked = planned
            listOfNotNull(paid, paidRun?.last).forEach(::find)
            val taproot = OnchainAccount(AddressType.P2TR)
            paidTaproot?.let { index -> revealed[taproot] = maxOf(revealed[taproot] ?: 0u, index) }
            result
        }
        whenever(mock.addAddressTypeToMonitor(any())).thenAnswer {
            types += it.getArgument<OnchainAddressType>(0)
            Unit
        }
        whenever(mock.addOnchainWalletAccount(any(), any(), any())).thenAnswer {
            val accountIndex = it.getArgument<Any>(1).toString().toUInt()
            addAccountErrors[accountIndex]?.let { error -> throw error }
            accounts += OnchainWalletAccount(it.getArgument(0), accountIndex)
            Unit
        }
        whenever(mock.revealReceiveAddressesToAccount(any(), any(), any())).doSuspendableAnswer {
            val account = account(it.getArgument(0), it.getArgument<Any>(1))
            val index = it.getArgument<Any>(2).toString().toUInt()
            val current = revealed[account]
            val limit = revealStep?.let { step -> (current ?: 0u) + step }
            if (limit != null && index > limit) throw OnchainWalletException.RevealLimitExceeded(limit)
            calls += "reveal ${account.floorKey()} to $index"
            revealErrors[account]?.let { error -> throw error }
            // The store takes the addresses, and the caller may die before it hears of it
            if (current == null || current < index) revealed[account] = index
            revealHold?.pass()
        }
        whenever(mock.newAddressInfoForAccount(any(), any())).thenAnswer {
            val account = account(it.getArgument(0), it.getArgument<Any>(1))
            val next = revealed[account]?.let { index -> index + 1u } ?: 0u
            revealed[account] = next
            OnchainAddressInfo(next, "bcrt1q$next", OnchainKeychainKind.EXTERNAL)
        }
    }
}
