package to.bitkit.onchain

import androidx.datastore.core.DataStore
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAccountSyncResult
import com.synonym.bitkitcore.OnchainAddressInfo
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainAddressTypeBalance
import com.synonym.bitkitcore.OnchainBroadcastKind
import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainCoinSelectionAlgorithm
import com.synonym.bitkitcore.OnchainFeeRate
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainOutPoint
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainSyncKind
import com.synonym.bitkitcore.OnchainSyncResult
import com.synonym.bitkitcore.OnchainWalletAccount
import com.synonym.bitkitcore.OnchainWalletBalance
import com.synonym.bitkitcore.OnchainWalletConfig
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletStatus
import com.synonym.bitkitcore.OnchainWalletUtxo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import to.bitkit.utils.ServiceError
import java.io.IOException
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import com.synonym.bitkitcore.OnchainSendAllQuote as CoreSendAllQuote
import com.synonym.bitkitcore.PreparedOnchainSend as CorePrepared

@OptIn(ExperimentalTime::class)
@Suppress("LargeClass")
class OnchainWalletServiceTest : BaseUnitTest() {
    private companion object {
        val LOOK_TIMEOUT = 20.seconds
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val ELECTRUM_URL = "ssl://electrum.example:50002"
        const val OTHER_URL = "tcp://other:50001"
        const val STORE_PATH = "/no_backup/onchain/regtest/wallet0"
        const val XPUB_A = "tpub-a"
        const val XPUB_B = "tpub-b"
        const val SEED_XPUB = "tpub-seed"
        val SEED_TAG = MessageDigest.getInstance("SHA-256").digest(SEED_XPUB.encodeToByteArray())
            .take(16)
            .joinToString("") { "%02x".format(it) }
        const val WIDEST_STOP_GAP = 1_000u
        const val MAX_REVEAL_INDEX = 100_000u
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
    }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val floorData = InMemoryDataStore(OnchainRevealFloorData())
    private val createdMark by lazy { createdMarkIn(tempFolder) }
    private val floorStore = spy(OnchainRevealFloorStore(floorData))
    private val pump = idleOnchainEventPump()

    /** The store files on disk: a store is there after an open that succeeded and gone after a delete. */
    private val stores = mutableSetOf<String>()

    private lateinit var sut: OnchainWalletService

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(electrumServer = ELECTRUM_URL)))
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever(core.storagePath(any())).thenAnswer { "/no_backup/onchain/regtest/wallet${it.arguments[0]}" }
        whenever(core.storeExists(any())).thenAnswer { it.getArgument<String>(0) in stores }
        whenever { core.deleteStore(any()) }.thenAnswer { stores -= it.getArgument<String>(0) }
        // ldk-node revealed nothing of any account that is asked for
        whenever { reader.read(any(), any(), any(), anyOrNull()) }.thenAnswer {
            it.getArgument<List<String>>(1).map { suffix -> OnchainLdkRevealIndex(suffix, null) }
        }
        // The wallet of these tests was created here, unless a test says otherwise
        createdMark.write(0, MNEMONIC, null)
        sut = service()
    }

    /** A service as the app has it after a restart: the same files, nothing in memory. */
    private fun service(floors: OnchainRevealFloorStore = floorStore) = OnchainWalletService(
        ioDispatcher = testDispatcher,
        keychain = keychain,
        settingsStore = settingsStore,
        watchOnlyAccountStore = watchOnlyAccountStore,
        floorStore = floors,
        createdMark = createdMark,
        core = core,
        ldkIndexReader = reader,
        reservedIndexes = { reserved },
        pump = pump,
        clock = Clock.System,
    )

    /**
     * Opens a seed that was not created here and imports at once, from a store in which ldk-node revealed
     * nothing, so that what the wallet owes afterwards is its scan. The import has tests of its own.
     */
    private suspend fun openImported(): OnchainWalletOpenResult {
        createdMark.delete(0)
        val result = sut.open(0)
        sut.importLdkIndexes()
        return result.copy(importPending = false)
    }

    /** What the app does for a wallet that owes a scan: a sync, then the scan. */
    private suspend fun syncAndScan() {
        sut.sync()
        sut.runOwedScan()
    }

    private suspend fun wallet(
        types: List<OnchainAddressType> = listOf(OnchainAddressType.NATIVE_SEGWIT),
        accounts: List<OnchainWalletAccount> = emptyList(),
    ): OnchainWalletInterface = mock<OnchainWalletInterface>().also {
        whenever(it.listMonitoredAddressTypes()).thenReturn(types)
        whenever(it.listOnchainWalletAccounts()).thenReturn(accounts)
        whenever(it.newAddressInfoForAccount(any(), any()))
            .thenReturn(OnchainAddressInfo(0u, "bcrt1q0", OnchainKeychainKind.EXTERNAL))
        whenever(it.status()).thenReturn(OnchainWalletStatus(1u, "hash", null, ELECTRUM_URL))
        whenever(it.exportOnchainWalletAccountXpub(OnchainAddressType.NATIVE_SEGWIT, 0u)).thenReturn(SEED_XPUB)
        whenever(it.fullScan(anyOrNull()))
            .thenReturn(fullScanResult(types.map { type -> OnchainWalletAccount(type, 0u) } + accounts))
        whenever(it.sync()).thenReturn(fullScanResult(kind = OnchainSyncKind.INCREMENTAL))
    }

    /** What bitkit-core returns for a full scan that covered [accounts]. */
    private fun fullScanResult(
        accounts: List<OnchainWalletAccount> = listOf(OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 0u)),
        kind: OnchainSyncKind = OnchainSyncKind.FULL_SCAN,
    ) = OnchainSyncResult(accounts.map { OnchainAccountSyncResult(it, kind) }, tipHeight = 1u, joined = false)

    /** Each open takes the next outcome: a wallet to return, which creates the store, or an error to throw. */
    private suspend fun stubOpen(vararg outcomes: Any) {
        val queue = ArrayDeque(outcomes.toList())
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).thenAnswer {
            when (val outcome = queue.removeFirst()) {
                is Throwable -> throw outcome
                else -> outcome.also { _ -> stores += it.getArgument<String>(4) }
            }
        }
    }

    private suspend fun verifyOpens(count: Int) {
        verify(core, times(count)).open(any(), anyOrNull(), any(), any(), any())
    }

    private suspend fun openedConfigs(count: Int): List<OnchainWalletConfig> {
        val configs = argumentCaptor<OnchainWalletConfig>()
        verify(core, times(count)).open(any(), anyOrNull(), configs.capture(), any(), any())
        return configs.allValues
    }

    /**
     * The record without its wallet tag, without what was imported, without the mark of the look for unlisted
     * activities and without the facts about its syncs, which have tests of their own.
     */
    private var eventReads = 0
    private var reserved = emptyMap<AddressType, UInt>()

    /**
     * A drain that makes [count] reads of events as the pump does, each in the turn the service gives it. [inRead]
     * runs inside that turn and [afterRead] outside, with the number of the read. [eventReads] counts the reads made.
     */
    private suspend fun stubReads(
        count: Int,
        inRead: suspend (Int) -> Unit = {},
        afterRead: suspend (Int) -> Unit = {},
    ) {
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer { call ->
            val inTurn = call.getArgument<OnchainEventTurn>(2)
            repeat(count) { read ->
                inTurn.take {
                    eventReads++
                    inRead(read)
                    true
                }
                afterRead(read)
            }
            OnchainEventDrainResult(applied = count)
        }
    }

    private suspend fun floors(walletIndex: Int = 0): OnchainWalletFloors? =
        floorStore.load(walletIndex)
            ?.copy(walletTag = null, importOwed = false, imported = emptySet(), unlistedHidden = false)
            ?.copy(syncedOnce = false, completeOnce = false)

    /** The stop gap the segwit account still owes a scan with. */
    private suspend fun owedGap(account: OnchainAccount = SEGWIT): UInt? =
        floors()?.let { floors -> floors.requiredGap?.takeIf { floors.isScanOwed(account) } }

    /** A record as an open of the test wallet left it, with that wallet's tag unless [floors] has one. */
    private suspend fun givenFloors(walletIndex: Int = 0, floors: OnchainWalletFloors) {
        val tagged = floors.copy(walletTag = floors.walletTag ?: SEED_TAG)
        floorData.updateData { it.copy(wallets = it.wallets + (walletIndex.toString() to tagged)) }
    }

    /** A record as an open that did not get to adopt it left it. */
    private suspend fun givenUntaggedRecord(floors: OnchainWalletFloors) {
        floorData.updateData { it.copy(wallets = it.wallets + ("0" to floors)) }
    }

    /** A wallet that was opened before and handed out addresses up to index 7. */
    private suspend fun givenUsedWallet() {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 7u))
    }

    private fun account(id: String, accountIndex: Int, xpub: String, addressType: String) = WatchOnlyAccountRecord(
        id = id,
        walletIndex = 0,
        accountIndex = accountIndex,
        addressType = addressType,
        xpub = xpub,
        requestFingerprint = "fingerprint-$id",
        createdAt = 0,
        name = "Server",
        isTrackingEnabled = true,
        setupState = WatchOnlyAccountSetupState.Active,
    )

    private suspend fun twoWatchOnlyAccounts() {
        whenever(watchOnlyAccountStore.load()).thenReturn(
            listOf(
                account("a", 1, XPUB_A, WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE),
                account("b", 2, XPUB_B, WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE),
            )
        )
    }

    // region open

    @Test
    fun `open builds the config from settings and opens the store of the wallet`() = test {
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    electrumServer = ELECTRUM_URL,
                    selectedAddressType = "taproot",
                    addressTypesToMonitor = listOf("taproot", "legacy"),
                )
            )
        )
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("passphrase")
        createdMark.write(0, MNEMONIC, "passphrase")
        twoWatchOnlyAccounts()
        stubOpen(wallet())

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        val config = argumentCaptor<OnchainWalletConfig>()
        verify(core).open(eq(MNEMONIC), eq("passphrase"), config.capture(), eq(ELECTRUM_URL), eq(STORE_PATH))
        assertEquals(OnchainAddressType.TAPROOT, config.firstValue.addressType)
        assertEquals(
            listOf(OnchainAddressType.LEGACY, OnchainAddressType.NATIVE_SEGWIT),
            config.firstValue.addressTypesToMonitor,
        )
        assertEquals(listOf(XPUB_A, XPUB_B), config.firstValue.onchainWalletAccounts.map { it.xpub })
        assertEquals(listOf(1u, 2u), config.firstValue.onchainWalletAccounts.map { it.accountIndex })
        assertTrue(config.firstValue.includeUntrustedPendingInSpendable)
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
    }

    @Test
    fun `open leaves out watch-only accounts that are not tracked or belong to another wallet`() = test {
        val tracked = account("a", 1, XPUB_A, WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE)
        whenever(watchOnlyAccountStore.load()).thenReturn(
            listOf(
                tracked,
                tracked.copy(id = "off", accountIndex = 2, isTrackingEnabled = false),
                tracked.copy(id = "pending", accountIndex = 3, setupState = WatchOnlyAccountSetupState.PendingDelivery),
                tracked.copy(id = "other", accountIndex = 4, walletIndex = 1),
            )
        )
        stubOpen(wallet())

        val result = sut.open(0)

        assertEquals(listOf(1u), openedConfigs(1).single().onchainWalletAccounts.map { it.accountIndex })
        assertEquals(emptyList(), result.failedAccounts)
    }

    @Test
    fun `open stops the open wallet before it opens again`() = test {
        val first = wallet()
        val second = wallet()
        stubOpen(first, second)

        sut.open(0)
        sut.open(0)

        inOrder(core, first) {
            verify(core).open(any(), anyOrNull(), any(), any(), any())
            verify(first).stop()
            verify(core).open(any(), anyOrNull(), any(), any(), any())
        }
        verify(second, never()).stop()
    }

    @Test
    fun `two opens at once take turns and leave one wallet open`() = test {
        val first = wallet()
        val second = wallet()
        val firstOpening = CompletableDeferred<Unit>()
        var opens = 0
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            opens++
            if (opens == 1) first.also { firstOpening.await() } else second
        }

        val one = async { sut.open(0) }
        val two = async { sut.open(0) }

        assertEquals(1, opens)
        verify(first, never()).stop()

        firstOpening.complete(Unit)
        one.await()
        two.await()

        assertEquals(2, opens)
        verify(first).stop()
        verify(second, never()).stop()
    }

    @Test
    fun `open fails without a mnemonic and opens nothing`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        assertFailsWith<ServiceError.MnemonicNotFound> { sut.open(0) }

        verifyOpens(0)
    }

    @Test
    fun `open fails while a backup restore is incomplete and opens nothing`() = test {
        whenever(keychain.exists(any())).thenReturn(true)

        assertFailsWith<WalletBackupRestorePendingError> { sut.open(0) }

        verifyOpens(0)
    }

    @Test
    fun `open fails and touches no store when the floors cannot be read or written`() = test {
        val unreadable = object : DataStore<OnchainRevealFloorData> {
            override val data: Flow<OnchainRevealFloorData> = flow { throw IOException("disk") }
            override suspend fun updateData(
                transform: suspend (t: OnchainRevealFloorData) -> OnchainRevealFloorData,
            ): OnchainRevealFloorData = throw IOException("disk")
        }
        stores += STORE_PATH
        sut = service(OnchainRevealFloorStore(unreadable))

        assertFailsWith<IOException> { sut.open(0) }

        verifyOpens(0)
        verify(core, never()).deleteStore(any())
    }

    @Test
    fun `a store of another seed is kept and reported`() = test {
        stubOpen(OnchainWalletException.SeedMismatch())

        assertFailsWith<OnchainWalletOpenError.StoreOfAnotherWallet> { sut.open(0) }

        verify(core, never()).deleteStore(any())
        verifyOpens(1)
    }

    @Test
    fun `a store of another network is kept and reported`() = test {
        stubOpen(OnchainWalletException.NetworkMismatch())

        assertFailsWith<OnchainWalletOpenError.StoreOfAnotherWallet> { sut.open(0) }

        verify(core, never()).deleteStore(any())
        verifyOpens(1)
    }

    @Test
    fun `a store of a newer version is kept and asks for an update`() = test {
        val error = OnchainWalletException.StoreUnsupportedVersion(5u)
        stubOpen(error)

        val thrown = assertFailsWith<OnchainWalletOpenError.AppUpdateRequired> { sut.open(0) }

        assertSame(error, thrown.cause)
        verify(core, never()).deleteStore(any())
        verifyOpens(1)
    }

    @Test
    fun `a store in use is opened once more after stopping the wallet whose stop had failed`() = test {
        val stuck = wallet()
        val next = wallet()
        whenever(stuck.stop()).thenAnswer { throw OnchainWalletException.Internal("panic") }.thenReturn(Unit)
        stubOpen(stuck, OnchainWalletException.StoreInUse(), next)
        sut.open(0)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        verify(stuck, times(2)).stop()
        verifyOpens(3)
        verify(core, never()).deleteStore(any())
    }

    @Test
    fun `a store that stays in use is kept and reported`() = test {
        stubOpen(OnchainWalletException.StoreInUse(), OnchainWalletException.StoreInUse())

        assertFailsWith<OnchainWalletOpenError.StoreInUse> { sut.open(0) }

        verifyOpens(2)
        verify(core, never()).deleteStore(any())
    }

    @Test
    fun `any other open failure reaches the caller and deletes nothing`() = test {
        val errors = listOf(
            OnchainWalletException.Persistence("disk full"),
            OnchainWalletException.InvalidMnemonic(),
            OnchainWalletException.InvalidServerUrl(),
            OnchainWalletException.Internal("panic"),
            IllegalStateException("library"),
        )

        errors.forEach { error ->
            stubOpen(error)
            val thrown = runCatching { sut.open(0) }.exceptionOrNull()
            assertSame(error, thrown)
        }

        verifyOpens(errors.size)
        verify(core, never()).deleteStore(any())
        assertNull(owedGap())
    }

    @Test
    fun `an account that does not load is left out and named while the others load`() = test {
        twoWatchOnlyAccounts()
        val mismatch = OnchainWalletException.AccountXpubMismatch()
        val wallet = wallet(accounts = listOf(OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 1u)))
        whenever(wallet.addOnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 2u, XPUB_B))
            .thenAnswer { throw mismatch }
        stubOpen(mismatch, wallet)

        val result = sut.open(0)

        assertEquals(listOf(OnchainAccountLoadFailure("b", mismatch)), result.failedAccounts)
        assertFalse(result.replacedCorruptStore)
        val configs = openedConfigs(2)
        assertEquals(2, configs[0].onchainWalletAccounts.size)
        assertEquals(emptyList(), configs[1].onchainWalletAccounts)
        verify(wallet).addOnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 1u, XPUB_A)
        verify(core, never()).deleteStore(any())
        verify(wallet, never()).stop()
    }

    @Test
    fun `an open that fails without the accounts too reaches the caller`() = test {
        twoWatchOnlyAccounts()
        val error = OnchainWalletException.Persistence("disk full")
        stubOpen(OnchainWalletException.Persistence("disk full"), error)

        assertSame(error, assertFailsWith<OnchainWalletException.Persistence> { sut.open(0) })

        verifyOpens(2)
        verify(core, never()).deleteStore(any())
    }

    @Test
    fun `a watch-only account of an unsupported type is named and not passed on`() = test {
        whenever(watchOnlyAccountStore.load()).thenReturn(
            listOf(
                account("a", 1, XPUB_A, WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE),
                account("t", 2, XPUB_B, "taproot"),
            )
        )
        stubOpen(wallet())

        val result = sut.open(0)

        assertEquals(listOf("t"), result.failedAccounts.map { it.recordId })
        assertEquals(listOf(XPUB_A), openedConfigs(1).single().onchainWalletAccounts.map { it.xpub })
    }

    @Test
    fun `watch-only accounts that cannot be read are reported and the wallet opens without them`() = test {
        val error = IOException("disk")
        whenever(watchOnlyAccountStore.load()).thenAnswer { throw error }
        val wallet = wallet()
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(accountStoreError = error), result)
        assertEquals(emptyList(), openedConfigs(1).single().onchainWalletAccounts)
        verify(wallet, never()).stop()
    }

    @Test
    fun `a wallet whose opener is cancelled is stopped and not handed over`() = test {
        val wallet = wallet()
        val opening = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            opening.complete(Unit)
            release.await()
            wallet
        }

        val opener = launch { sut.open(0) }
        opening.await()
        opener.cancel()
        release.complete(Unit)
        opener.join()

        assertTrue(opener.isCancelled)
        verify(wallet).stop()
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
    }

    @Test
    fun `a cancel during the stop inside open lets the stop finish and opens nothing`() = test {
        val first = wallet()
        stubOpen(first, wallet())
        sut.open(0)
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var stopped = false
        whenever(first.stop()).doSuspendableAnswer {
            stopping.complete(Unit)
            release.await()
            stopped = true
        }

        val reopen = launch { sut.open(0) }
        stopping.await()
        reopen.cancel()
        release.complete(Unit)
        reopen.join()

        assertTrue(reopen.isCancelled)
        assertTrue(stopped)
        verify(first, times(1)).stop()
        verifyOpens(1)
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
    }

    @Test
    fun `a wallet that fails after its store opened is stopped and reveals again at the next open`() = test {
        givenUsedWallet()
        val failing = wallet()
        val error = OnchainWalletException.Persistence("disk full")
        whenever(failing.listMonitoredAddressTypes()).thenAnswer { throw error }
        val next = wallet()
        stubOpen(failing, next)

        assertSame(error, assertFailsWith<OnchainWalletException.Persistence> { sut.open(0) })

        verify(failing).stop()
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }

        sut.open(0)

        verify(next).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 7u)
        verify(core, never()).deleteStore(any())
    }

    // endregion

    // region lost stores

    @Test
    fun `a moved journal that cannot be deleted keeps no wallet closed`() = test {
        givenUsedWallet()
        doAnswer { throw IOException("busy") }.whenever(core).deleteStrayMovedJournal(any())
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet())

        assertTrue(sut.open(0).replacedCorruptStore)

        verify(core, times(1)).deleteStrayMovedJournal(STORE_PATH)
    }

    @Test
    fun `an open without a store deletes a moved journal that was left, and one with a store does not`() = test {
        stubOpen(wallet(), wallet())
        sut.open(0)
        sut.open(0)

        verify(core, times(1)).deleteStrayMovedJournal(STORE_PATH)
    }

    @Test
    fun `a corrupt store is replaced and hands out no address until a full scan succeeds`() = test {
        givenUsedWallet()
        val wallet = wallet()
        whenever(wallet.balance()).thenReturn(OnchainWalletBalance(5uL, 4uL, 4uL, 0uL, 1uL, 0uL))
        whenever(
            wallet.addressInfoForAccountAtIndex(
                addressType = OnchainAddressType.NATIVE_SEGWIT,
                accountIndex = 0u,
                keychain = OnchainKeychainKind.EXTERNAL,
                index = 3u,
            )
        ).thenReturn(OnchainAddressInfo(3u, "bcrt1q3", OnchainKeychainKind.EXTERNAL))
        var floorsAtDelete: OnchainWalletFloors? = null
        whenever(core.deleteStore(STORE_PATH)).doSuspendableAnswer {
            floorsAtDelete = floors()
            stores -= STORE_PATH
        }
        // Stubbing ran the delete of the setup
        stores += STORE_PATH
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(replacedCorruptStore = true, owedScanStopGap = WIDEST_STOP_GAP), result)
        assertEquals(WIDEST_STOP_GAP, floorsAtDelete?.requiredGap)
        inOrder(core, wallet) {
            verify(core).open(any(), anyOrNull(), any(), any(), any())
            verify(core).deleteStrayMovedJournal(STORE_PATH)
            verify(core).deleteStore(STORE_PATH)
            verify(core).open(any(), anyOrNull(), any(), any(), any())
            verify(wallet).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 7u)
        }

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(SEGWIT) }
        verify(wallet, never()).newAddressInfoForAccount(any(), any())
        assertEquals(OnchainBalance(totalSats = 5uL, spendableSats = 4uL), sut.balance())
        assertEquals("bcrt1q3", sut.addressAt(SEGWIT, OnchainKeychain.RECEIVE, 3u).address)

        syncAndScan()

        inOrder(wallet) {
            verify(wallet).sync()
            verify(wallet).fullScan(WIDEST_STOP_GAP)
        }
        assertNull(owedGap())
        assertEquals("bcrt1q0", sut.newAddress().address)

        syncAndScan()

        verify(wallet, times(2)).sync()
        verify(wallet, times(1)).fullScan(anyOrNull())
    }

    @Test
    fun `a failed scan leaves the scan owed and the wallet open`() = test {
        givenUsedWallet()
        val wallet = wallet()
        val error = OnchainWalletException.Timeout()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenAnswer { throw error }.thenReturn(fullScanResult())
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        sut.open(0)

        assertSame(error, assertFailsWith<OnchainWalletException.Timeout> { syncAndScan() })

        assertEquals(WIDEST_STOP_GAP, owedGap())
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        verify(wallet, never()).stop()

        syncAndScan()

        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a server change with its sync does not pay an owed scan`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        sut.open(0)

        sut.setElectrumServer(OTHER_URL)

        verify(wallet).sync()
        assertEquals(WIDEST_STOP_GAP, owedGap())
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `an owed scan runs with the gap the record requires, once`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true, requiredGap = 50u))
        sut.open(0)

        assertTrue(sut.runOwedScan())

        verify(wallet).fullScan(50u)
        assertNull(owedGap())
        assertFalse(sut.runOwedScan())
        verify(wallet, times(1)).fullScan(anyOrNull())
    }

    @Test
    fun `a scan that runs when its store is replaced again is ended and pays nothing`() = test {
        givenUsedWallet()
        val first = wallet()
        val second = wallet()
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(first.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            fullScanResult()
        }
        stubOpen(
            OnchainWalletException.StoreCorrupt("unreadable"),
            first,
            OnchainWalletException.StoreCorrupt("again"),
            second,
        )
        sut.open(0)

        val scan = async { runCatching { syncAndScan() } }
        scanning.await()
        sut.open(0)
        release.complete(Unit)

        assertTrue(scan.await().exceptionOrNull() is OnchainWalletNotOpen)
        assertEquals(WIDEST_STOP_GAP, owedGap())
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    // A reopen does not end this scan, so its result arrives for a wallet that is no longer the open one
    @Test(timeout = 30_000)
    fun `a full scan that ends after its store was replaced again pays nothing`() = test {
        givenUsedWallet()
        val first = wallet()
        val second = wallet()
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(first.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            fullScanResult()
        }
        stubOpen(
            OnchainWalletException.StoreCorrupt("unreadable"),
            first,
            OnchainWalletException.StoreCorrupt("again"),
            second,
        )
        sut.open(0)

        val scan = async { runCatching { sut.runOwedScan() } }
        scanning.await()
        sut.open(0)
        release.complete(Unit)
        assertIs<OnchainWalletNotOpen>(scan.await().exceptionOrNull())

        assertEquals(WIDEST_STOP_GAP, owedGap())
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `a new address asked for during a recovery waits for it and is refused`() = test {
        givenUsedWallet()
        val old = wallet()
        val replacement = wallet()
        val reopening = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var opens = 0
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            when (++opens) {
                1 -> old
                2 -> throw OnchainWalletException.StoreCorrupt("unreadable")
                else -> {
                    reopening.complete(Unit)
                    release.await()
                    replacement
                }
            }
        }
        sut.open(0)

        val recovery = async { sut.open(0) }
        reopening.await()
        val address = async { runCatching { sut.newAddress() } }
        release.complete(Unit)
        recovery.await()

        assertTrue(address.await().exceptionOrNull() is OnchainWalletScanOwed)
        verify(old, never()).newAddressInfoForAccount(any(), any())
        verify(replacement, never()).newAddressInfoForAccount(any(), any())
    }

    @Test
    fun `a corrupt store stays when the owed scan cannot be written`() = test {
        givenUsedWallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"))
        var updates = 0
        doAnswer {
            // The first write is the check for a lost store, the second one is the owed scan
            if (++updates == 2) throw IOException("disk") else it.callRealMethod()
        }.whenever(floorStore).update(eq(0), any())

        assertFailsWith<IOException> { sut.open(0) }

        verify(core, never()).deleteStore(any())
        verifyOpens(1)
        assertTrue(STORE_PATH in stores)
    }

    @Test
    fun `a store that is corrupt again after its replacement is not deleted twice`() = test {
        givenUsedWallet()
        val error = OnchainWalletException.StoreCorrupt("again")
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), error)

        assertSame(error, assertFailsWith<OnchainWalletException.StoreCorrupt> { sut.open(0) })

        verify(core, times(1)).deleteStore(STORE_PATH)
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
        assertEquals(WIDEST_STOP_GAP, owedGap())
    }

    @Test
    fun `a store replaced with floors that were lost before owes the widest scan`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)

        val result = sut.open(0)
        syncAndScan()

        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap())
        assertEquals(WIDEST_STOP_GAP, floors()?.requiredGap)
    }

    @Test
    fun `a recovery that dies before the delete is taken up at the next start`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"))
        doAnswer { throw OnchainWalletException.Persistence("died") }.whenever(core).deleteStore(STORE_PATH)
        assertFailsWith<OnchainWalletException.Persistence> { sut.open(0) }
        doAnswer { stores -= STORE_PATH }.whenever(core).deleteStore(STORE_PATH)

        sut = service()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(replacedCorruptStore = true, owedScanStopGap = WIDEST_STOP_GAP), result)
        assertOwedScanIsPaidBySync(wallet)
    }

    @Test
    fun `a recovery that dies after the delete is taken up at the next start`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), IllegalStateException("died"))
        assertFailsWith<IllegalStateException> { sut.open(0) }
        assertFalse(STORE_PATH in stores)

        sut = service()
        stubOpen(wallet)
        val result = sut.open(0)

        // The store is missing at this start, which owes the widest scan
        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertOwedScanIsPaidBySync(wallet, WIDEST_STOP_GAP)
    }

    @Test
    fun `a recovery that dies before the new store is revealed is taken up at the next start`() = test {
        givenUsedWallet()
        val dying = wallet()
        whenever(dying.listMonitoredAddressTypes()).thenAnswer { throw IllegalStateException("died") }
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), dying)
        assertFailsWith<IllegalStateException> { sut.open(0) }

        sut = service()
        stubOpen(wallet)
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertOwedScanIsPaidBySync(wallet)
    }

    @Test
    fun `a recovery that dies before or during the scan is taken up at the next start`() = test {
        givenUsedWallet()
        val dying = wallet()
        whenever(dying.fullScan(anyOrNull())).thenAnswer { throw IllegalStateException("died") }
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), dying)
        sut.open(0)
        assertFailsWith<IllegalStateException> { syncAndScan() }

        sut = service()
        stubOpen(wallet)
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertOwedScanIsPaidBySync(wallet)
    }

    @Test
    fun `a scan whose result cannot be written stays owed`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        sut.open(0)
        doAnswer { throw IOException("disk") }.whenever(floorStore).update(eq(0), any())

        assertFailsWith<IOException> { syncAndScan() }

        assertEquals(WIDEST_STOP_GAP, owedGap())
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    private suspend fun assertOwedScanIsPaidBySync(wallet: OnchainWalletInterface, stopGap: UInt = WIDEST_STOP_GAP) {
        verify(wallet).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 7u)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()
        verify(wallet).fullScan(stopGap)
        verify(wallet).sync()
        assertEquals(7u, floors()?.floorOf(SEGWIT))
        assertEquals(stopGap, floors()?.requiredGap)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a store that is missing or empty although one was created owes a scan`() = test {
        givenUsedWallet()
        stores -= STORE_PATH
        val wallet = wallet()
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        verify(core, never()).deleteStore(any())
        assertOwedScanIsPaidBySync(wallet, WIDEST_STOP_GAP)
    }

    @Test
    fun `a store that is lost before any address was handed out owes a scan too`() = test {
        stubOpen(wallet(), wallet())
        sut.open(0)
        assertNull(floors()?.floorOf(SEGWIT))
        stores -= STORE_PATH

        sut = service()
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `a seed that was not created here owes a scan from the first open and across restarts`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)

        val result = openImported()
        sut = service()
        val reopened = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertEquals(result, reopened)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()
        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a reveal above the floor is refused while a scan is owed, as a new address is`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()

        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 30u) }

        verify(wallet, never()).revealReceiveAddressesToAccount(any(), any(), any())
        assertNull(floors()?.floorOf(SEGWIT))
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }

        syncAndScan()
        sut.revealReceiveAddresses(SEGWIT, 30u)

        verify(wallet).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 30u)
        assertEquals(30u, floors()?.floorOf(SEGWIT))
    }

    @Test(timeout = 30_000)
    fun `while a scan runs a sync is refused at once and no second scan starts`() = test {
        val wallet = wallet()
        val scanning = Hold()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.pass()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()
        clearInvocations(wallet)

        val scan = async { sut.runOwedScan() }
        scanning.reached.await()

        assertFailsWith<OnchainScanRunning> { sut.sync() }
        assertFalse(sut.runOwedScan())
        verify(wallet, never()).sync()
        scanning.release()
        assertTrue(scan.await())

        verify(wallet, times(1)).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap())
        sut.sync()
        verify(wallet).sync()
    }

    @Test(timeout = 30_000)
    fun `no scan starts while a sync or a server change is on the network`() = test {
        val wallet = wallet()
        val syncing = Hold()
        var isHeld = true
        whenever(wallet.sync()).doSuspendableAnswer {
            if (isHeld) syncing.pass()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()

        val syncs = List(2) { async { sut.sync() } }
        syncing.reached.await()
        assertFalse(sut.runOwedScan())
        // Its caller is gone and bitkit-core's call is not
        syncs[0].cancelAndJoin()
        syncs[1].cancelAndJoin()
        assertFalse(sut.runOwedScan())
        isHeld = false
        syncing.release()

        val changing = Hold()
        whenever(wallet.setElectrumServer(OTHER_URL)).doSuspendableAnswer { changing.pass() }
        val change = async { sut.setElectrumServer(OTHER_URL) }
        changing.reached.await()
        assertFalse(sut.runOwedScan())
        verify(wallet, never()).fullScan(anyOrNull())
        changing.release()
        change.await()

        assertTrue(sut.runOwedScan())
    }

    @Test(timeout = 30_000)
    fun `a sync during the drain of a scan is not refused`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        val draining = Hold()
        var drains = 0
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer {
            if (++drains == 1) draining.pass()
            OnchainEventDrainResult()
        }
        val scan = async { sut.runOwedScan() }
        draining.reached.await()

        sut.sync()

        draining.release()
        assertTrue(scan.await())
    }

    @Test(timeout = 30_000)
    fun `the flag of a scan does not hold back the wallet that is opened after a stop`() = test {
        val first = wallet()
        val second = wallet()
        val scanning = Hold()
        whenever(first.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            // bitkit-core ends a scan at its next request, whatever its caller does
            withContext(NonCancellable) { scanning.pass() }
            fullScanResult()
        }
        stubOpen(first, second)
        openImported()
        val scan = async { runCatching { sut.runOwedScan() } }
        scanning.reached.await()

        sut.stop()
        sut.open(0)
        sut.sync()

        verify(second).sync()
        assertTrue(sut.runOwedScan())
        scanning.release()
        assertTrue(scan.await().exceptionOrNull() is OnchainWalletNotOpen)
    }

    @Test(timeout = 30_000)
    fun `a server change during a scan ends it and syncs itself, and the same server changes nothing`() = test {
        val wallet = wallet()
        val scanning = Hold()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.pass()
            throw OnchainWalletException.SyncSuperseded()
        }
        whenever(wallet.setElectrumServer(OTHER_URL)).doSuspendableAnswer { scanning.release() }
        stubOpen(wallet)
        openImported()
        val scan = async { runCatching { sut.runOwedScan() } }
        scanning.reached.await()
        clearInvocations(wallet)

        sut.setElectrumServer(ELECTRUM_URL)
        verify(wallet, never()).setElectrumServer(any())
        verify(wallet, never()).sync()

        sut.setElectrumServer(OTHER_URL)

        verify(wallet).sync()
        assertTrue(scan.await().exceptionOrNull() is OnchainWalletException.SyncSuperseded)
        assertEquals(WIDEST_STOP_GAP, owedGap())
    }

    @Test
    fun `a store without its floors owes the widest scan and its floors count as incomplete`() = test {
        stores += STORE_PATH
        val wallet = wallet()
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP, importPending = true), result)
        assertEquals(
            OnchainWalletFloors(isStoreCreated = true, requiredGap = WIDEST_STOP_GAP),
            floors(),
        )
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }

        syncAndScan()

        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a new wallet owes nothing, also when its first open failed before the store existed`() = test {
        val wallet = wallet()
        stubOpen(OnchainWalletException.Persistence("disk full"), wallet)

        assertFailsWith<OnchainWalletException.Persistence> { sut.open(0) }
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a wallet created here owes a scan when the app died between the mark and the record`() = test {
        val dying = wallet()
        whenever(dying.exportOnchainWalletAccountXpub(any(), any())).thenAnswer { throw IllegalStateException("died") }
        stubOpen(dying, wallet())
        assertFailsWith<IllegalStateException> { sut.open(0) }
        assertTrue(STORE_PATH in stores)
        assertFalse(createdMark.matches(0, MNEMONIC, null))

        sut = service()
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP, importPending = true), result)
    }

    @Test
    fun `a failed scan keeps the widest stop gap owed`() = test {
        givenUsedWallet()
        val wallet = wallet()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenAnswer { throw OnchainWalletException.Timeout() }
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet, wallet)
        sut.open(0)

        assertFailsWith<OnchainWalletException.Timeout> { syncAndScan() }
        assertFailsWith<OnchainWalletException.Timeout> { sut.runOwedScan() }
        sut = service()

        assertEquals(WIDEST_STOP_GAP, sut.open(0).owedScanStopGap)
        verify(wallet, times(2)).fullScan(WIDEST_STOP_GAP)
        verify(wallet, never()).fullScan(20u)
    }

    @Test
    fun `a record lost while the wallet is open is written again with the tag of the wallet`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        sut.revealReceiveAddresses(SEGWIT, 5u)
        floorData.updateData { OnchainRevealFloorData() }

        syncAndScan()

        assertEquals(SEED_TAG, floorStore.load(0)?.walletTag)
        assertEquals(5u, floors()?.floorOf(SEGWIT))
    }

    @Test
    fun `floors in a record without a tag are not taken over, and the widest scan is owed`() = test {
        stores += STORE_PATH
        floorData.updateData {
            OnchainRevealFloorData(mapOf("0" to OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 7u)))
        }
        val wallet = wallet()
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertNull(floors()?.floorOf(SEGWIT))
        verify(wallet, never()).revealReceiveAddressesToAccount(any(), any(), any())
        assertEquals(SEED_TAG, floorStore.load(0)?.walletTag)
    }

    @Test
    fun `the record is tagged with the wallet it belongs to and not with its key`() = test {
        stubOpen(wallet())

        sut.open(0)

        val tag = floorStore.load(0)?.walletTag.orEmpty()
        assertTrue(Regex("[0-9a-f]{32}").matches(tag))
        assertFalse(SEED_XPUB in floorData.data.first().toString())
    }

    @Test
    fun `floors a wipe left behind are not applied to the wallet of another seed`() = test {
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true, walletTag = "another-wallet")
                .raise(SEGWIT, 7u)
                .requireGap(WIDEST_STOP_GAP),
        )
        val wallet = wallet()
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
        verify(wallet, never()).revealReceiveAddressesToAccount(any(), any(), any())
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `floors of the same wallet are kept across opens`() = test {
        stubOpen(wallet(), wallet())
        sut.open(0)
        sut.revealReceiveAddresses(SEGWIT, 7u)

        sut = service()
        sut.open(0)

        assertEquals(7u, floors()?.floorOf(SEGWIT))
    }

    // endregion

    // region scanned accounts

    @Test
    fun `a used seed owes the widest scan although a wipe left the record of another wallet`() = test {
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true, walletTag = "another-wallet").raise(SEGWIT, 7u),
        )
        val wallet = wallet()
        stubOpen(wallet)

        val result = openImported()

        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertEquals(WIDEST_STOP_GAP, floors()?.requiredGap)
        assertNull(floors()?.floorOf(SEGWIT))
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `the request of an open that failed does not reach a wallet that is created after it`() = test {
        val failing = wallet()
        whenever(failing.exportOnchainWalletAccountXpub(any(), any())).thenAnswer { throw IllegalStateException("no") }
        stubOpen(failing, wallet())
        assertFailsWith<IllegalStateException> { openImported() }
        assertEquals(WIDEST_STOP_GAP, floors()?.requestedGap)

        createdMark.write(0, MNEMONIC, null)
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertNull(floors()?.requestedGap)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `an error goes to the log without text shaped like an extended key`() {
        val key = "A".repeat(40)

        assertEquals("bad <key> and <key>", redacted("bad tpub$key and xprv$key"))
        assertEquals("java.lang.IllegalStateException: <key>", redacted(IllegalStateException("zpub$key")))
        assertEquals("public key of the hub", redacted("public key of the hub"))
    }

    @Test
    fun `an open of a used seed sets its request again and applies it to a record without a tag`() = test {
        createdMark.delete(0)
        givenUntaggedRecord(OnchainWalletFloors(requestedGap = 200u))
        stubOpen(wallet())

        val result = sut.open(0)

        // Not created here, so used before, and that owes the import too
        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP, importPending = true), result)
        assertNull(floors()?.requestedGap)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `an address type made primary during the scan is not handed out unscanned`() = test {
        val wallet = wallet()
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()

        val sync = async { syncAndScan() }
        scanning.await()
        sut.setPrimaryAddressType(AddressType.P2TR)
        whenever(wallet.listMonitoredAddressTypes())
            .thenReturn(listOf(OnchainAddressType.TAPROOT, OnchainAddressType.NATIVE_SEGWIT))
        release.complete(Unit)
        sync.await()

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertEquals("bcrt1q0", sut.newAddress(SEGWIT).address)
        assertEquals(WIDEST_STOP_GAP, owedGap(TAPROOT))
    }

    @Test
    fun `an address type added after the scan owes one, and the next scan covers it`() = test {
        val wallet = wallet()
        whenever(wallet.newAddressInfoForAccount(OnchainAddressType.TAPROOT, 0u))
            .thenReturn(OnchainAddressInfo(0u, "bcrt1p0", OnchainKeychainKind.EXTERNAL))
        stubOpen(wallet)
        openImported()
        syncAndScan()
        assertNull(owedGap())

        sut.addMonitoredAddressType(AddressType.P2TR)
        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        whenever(wallet.listMonitoredAddressTypes()).thenReturn(both)
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenReturn(fullScanResult(both.map { OnchainWalletAccount(it, 0u) }))

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
        assertEquals("bcrt1q0", sut.newAddress(SEGWIT).address)
        syncAndScan()
        verify(wallet, times(2)).fullScan(WIDEST_STOP_GAP)
        assertEquals("bcrt1p0", sut.newAddress(TAPROOT).address)
        syncAndScan()
        verify(wallet, times(3)).sync()
        verify(wallet, times(2)).fullScan(anyOrNull())
    }

    @Test
    fun `an address type that is loaded already keeps its scan when it is made primary`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()

        sut.setPrimaryAddressType(AddressType.P2WPKH)

        assertNull(owedGap())
    }

    @Test
    fun `an address type added to a wallet that requires no gap is not blocked`() = test {
        val wallet = wallet()
        whenever(wallet.newAddressInfoForAccount(OnchainAddressType.TAPROOT, 0u))
            .thenReturn(OnchainAddressInfo(0u, "bcrt1p0", OnchainKeychainKind.EXTERNAL))
        stubOpen(wallet)
        sut.open(0)

        sut.addMonitoredAddressType(AddressType.P2TR)
        sut.revealReceiveAddresses(SEGWIT, 3u)

        assertEquals("bcrt1p0", sut.newAddress(TAPROOT).address)
        syncAndScan()
        assertEquals("bcrt1q0", sut.newAddress(SEGWIT).address)
        verify(wallet).sync()
        verify(wallet, never()).fullScan(anyOrNull())
    }

    @Test
    fun `a reveal by the caller during the owed scan is refused and the scan counts`() = test {
        val wallet = wallet()
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()

        val sync = async { syncAndScan() }
        scanning.await()
        assertFailsWith<OnchainWalletScanOwed> { sut.revealReceiveAddresses(SEGWIT, 30u) }
        release.complete(Unit)
        sync.await()

        assertNull(owedGap())
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a reveal by the caller during the scan of another account owes one sync and no scan`() = test {
        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        sut.addMonitoredAddressType(AddressType.P2TR)
        whenever(wallet.listMonitoredAddressTypes()).thenReturn(both)
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            fullScanResult(both.map { OnchainWalletAccount(it, 0u) })
        }

        val scan = async { sut.runOwedScan() }
        scanning.await()
        sut.revealReceiveAddresses(SEGWIT, 30u)
        release.complete(Unit)
        scan.await()

        assertNull(owedGap(TAPROOT))
        assertNull(owedGap())
        assertEquals(setOf(SEGWIT.floorKey()), floors()?.syncOwed)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()
        verify(wallet, times(2)).fullScan(WIDEST_STOP_GAP)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a reveal by the caller after the scan owes one sync and no scan`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()

        sut.revealReceiveAddresses(SEGWIT, 30u)

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()
        verify(wallet, times(1)).fullScan(WIDEST_STOP_GAP)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a reveal by the caller that dies before the wallet has the addresses costs a sync`() = test {
        val wallet = wallet()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 30u))
            .thenAnswer { throw IllegalStateException("died") }
        stubOpen(wallet, wallet)
        openImported()
        syncAndScan()

        assertFailsWith<IllegalStateException> { sut.revealReceiveAddresses(SEGWIT, 30u) }
        sut = service()

        assertNull(sut.open(0).owedScanStopGap)
        assertEquals(30u, floors()?.floorOf(SEGWIT))
        assertEquals(setOf(SEGWIT.floorKey()), floors()?.syncOwed)
    }

    /** A wallet whose reveals go at most 9,999 ahead, as bitkit-core's do, and whose next address follows them. */
    private suspend fun steppingWallet(types: List<OnchainAddressType>): Pair<OnchainWalletInterface, () -> UInt> {
        val wallet = wallet(types)
        var revealed = 0u
        whenever(wallet.revealReceiveAddressesToAccount(any(), any(), any())).thenAnswer {
            val index = it.getArgument<Any>(2).toString().toUInt()
            val limit = revealed + 9_999u
            if (index > limit) throw OnchainWalletException.RevealLimitExceeded(limit)
            revealed = maxOf(revealed, index)
            Unit
        }
        whenever(wallet.newAddressInfoForAccount(any(), any())).thenAnswer {
            revealed += 1u
            OnchainAddressInfo(revealed, "bcrt1q$revealed", OnchainKeychainKind.EXTERNAL)
        }
        return wallet to { revealed }
    }

    @Test
    fun `a lost store with a floor above one reveal step hands out no index at or below the floor`() = test {
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 12_000u))
        val (wallet, revealed) = steppingWallet(listOf(OnchainAddressType.NATIVE_SEGWIT))
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertEquals(12_000u, revealed())
        syncAndScan()
        assertEquals(12_001u, sut.newAddress().index)
    }

    @Test
    fun `an address type with a high floor added to a healthy store requires no gap`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(TAPROOT, 20_000u))
        val (wallet, revealed) = steppingWallet(listOf(OnchainAddressType.NATIVE_SEGWIT))
        stubOpen(wallet)
        sut.open(0)

        sut.addMonitoredAddressType(AddressType.P2TR)

        assertEquals(20_000u, revealed())
        assertNull(floors()?.requiredGap)
        assertEquals(20_001u, sut.newAddress(SEGWIT).index)
    }

    @Test
    fun `a scan that ran while an account was below its floor does not count for it`() = test {
        givenUsedWallet()
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 7u).raise(TAPROOT, 200u))
        val wallet = wallet()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 200u))
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
            // The sync, the look at the types that are off and the scan try again before they start, and fail too
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
            .thenReturn(Unit)
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        sut.open(0)
        assertFailsWith<OnchainWalletException.Persistence> { sut.addMonitoredAddressType(AddressType.P2TR) }
        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        whenever(wallet.listMonitoredAddressTypes()).thenReturn(both)
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenReturn(fullScanResult(both.map { OnchainWalletAccount(it, 0u) }))

        syncAndScan()

        assertNull(owedGap(SEGWIT))
        assertEquals(WIDEST_STOP_GAP, owedGap(TAPROOT))
        verify(wallet, times(4)).revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 200u)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
        verify(wallet, never()).newAddressInfoForAccount(OnchainAddressType.TAPROOT, 0u)
        syncAndScan()
        assertNull(owedGap(TAPROOT))
    }

    @Test
    fun `a record that is gone while the wallet is open releases no account and is written back owing a scan`() =
        test {
            val wallet = wallet()
            stubOpen(wallet, wallet)
            openImported()
            floorData.updateData { OnchainRevealFloorData() }

            // What was imported went with the record, so the import comes before the scan again
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
            verify(wallet, never()).newAddressInfoForAccount(any(), any())

            syncAndScan()
            verify(wallet).fullScan(WIDEST_STOP_GAP)
            assertEquals("bcrt1q0", sut.newAddress().address)
            assertEquals(WIDEST_STOP_GAP, floors()?.requiredGap)
        }

    @Test
    fun `a record that is gone on a wallet that owed nothing blocks its accounts until the widest scan`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        sut.revealReceiveAddresses(SEGWIT, 5u)
        floorData.updateData { OnchainRevealFloorData() }

        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()

        verify(wallet).fullScan(WIDEST_STOP_GAP)
        // The floors this session knew are back in the record
        assertEquals(5u, floors()?.floorOf(SEGWIT))
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a scan that failed does not keep the next sync from running`() = test {
        val wallet = wallet()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenAnswer { throw OnchainWalletException.Timeout() }
        stubOpen(wallet)
        openImported()

        assertFailsWith<OnchainWalletException.Timeout> { syncAndScan() }
        assertFailsWith<OnchainWalletException.Timeout> { syncAndScan() }

        verify(wallet, times(2)).sync()
        assertEquals(WIDEST_STOP_GAP, owedGap())
    }

    @Test
    fun `a store that turns corrupt after a narrower scan owes the widest scan`() = test {
        val wallet = wallet()
        stubOpen(wallet, OnchainWalletException.StoreCorrupt("bad"), wallet)
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true, requiredGap = 20u))
        sut.open(0)
        sut.runOwedScan()
        assertNull(owedGap())

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(replacedCorruptStore = true, owedScanStopGap = WIDEST_STOP_GAP), result)
    }

    @Test
    fun `an account the wallet's scan did not store stays owed`() = test {
        val wallet = wallet(listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT))
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenReturn(fullScanResult())
        stubOpen(wallet)
        openImported()

        syncAndScan()

        assertNull(owedGap(SEGWIT))
        assertEquals(WIDEST_STOP_GAP, owedGap(TAPROOT))
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
    }

    @Test
    fun `an account the wallet only synced stays owed`() = test {
        val wallet = wallet()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).thenReturn(fullScanResult(kind = OnchainSyncKind.INCREMENTAL))
        stubOpen(wallet)
        openImported()

        syncAndScan()

        assertEquals(WIDEST_STOP_GAP, owedGap())
    }

    @Test
    fun `a watch-only account added during the scan is not handed out unscanned`() = test {
        val account = OnchainAccount(AddressType.P2WPKH, 1u)
        val coreAccount = OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 1u)
        val wallet = wallet()
        val scanning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            release.await()
            // bitkit-core planned its accounts before the account was added and returns the ones it planned
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()

        val sync = async { syncAndScan() }
        scanning.await()
        sut.addAccount(account, XPUB_A)
        whenever(wallet.listOnchainWalletAccounts()).thenReturn(listOf(coreAccount))
        release.complete(Unit)
        sync.await()

        assertNull(owedGap(SEGWIT))
        // The account came after the import: it owes its own, and the scan
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(account) }
        sut.importLdkIndexes()
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(account) }
    }

    @Test
    fun `an account whose reveal to its floor fails at open hands out nothing until the reveal works`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 8u))
        val wallet = wallet()
        val error = OnchainWalletException.Persistence("disk")
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 8u))
            .thenAnswer { throw error }
            .thenAnswer { throw error }
            .thenReturn(Unit)
        stubOpen(wallet)

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        verify(wallet, never()).stop()
        assertSame(error, assertFailsWith<OnchainWalletException.Persistence> { sut.newAddress() })
        verify(wallet, never()).newAddressInfoForAccount(any(), any())
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `an address type whose reveal to its floor fails at load hands out nothing`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(TAPROOT, 8u))
        val wallet = wallet()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 8u))
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
        stubOpen(wallet)
        sut.open(0)

        assertFailsWith<OnchainWalletException.Persistence> { sut.addMonitoredAddressType(AddressType.P2TR) }

        assertFailsWith<OnchainWalletException.Persistence> { sut.newAddress(TAPROOT) }
        verify(wallet, never()).newAddressInfoForAccount(OnchainAddressType.TAPROOT, 0u)
        assertEquals("bcrt1q0", sut.newAddress(SEGWIT).address)
    }

    @Test
    fun `a really new wallet owes nothing although a wipe left the record of another wallet`() = test {
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true, walletTag = "another-wallet")
                .raise(SEGWIT, 7u)
                .requireGap(WIDEST_STOP_GAP)
                .scanned(WIDEST_STOP_GAP, listOf(SEGWIT)),
        )
        stubOpen(wallet())

        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a wide scan that was run is not forgotten when the store turns corrupt`() = test {
        val wallet = wallet()
        stubOpen(wallet, OnchainWalletException.StoreCorrupt("bad"), wallet)
        openImported()
        syncAndScan()
        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap())

        val result = sut.open(0)

        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `a store that goes missing after its scan owes the scan again`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)
        openImported()
        syncAndScan()
        stores -= STORE_PATH

        sut = service()
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP), result)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
    }

    @Test
    fun `a floors file that was unreadable owes the widest scan also without a store, for every wallet`() = test {
        createdMark.delete(0)
        floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) }
        stubOpen(wallet(), wallet())

        val lost = OnchainWalletOpenResult(owedScanStopGap = WIDEST_STOP_GAP, importPending = true)
        assertEquals(lost, sut.open(0))
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        sut.importLdkIndexes()
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        assertEquals(lost, sut.open(1))
    }

    @Test
    fun `a wallet created here is new although the floors file was unreadable`() = test {
        floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) }
        stubOpen(wallet())

        assertEquals(OnchainWalletOpenResult(), sut.open(0))
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
    }

    @Test
    fun `a wallet wiped in a floors file that was unreadable is a new wallet afterwards`() = test {
        floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) }
        stubOpen(wallet())

        sut.wipe(0)
        createdMark.write(0, MNEMONIC, null)

        assertEquals(OnchainWalletOpenResult(), sut.open(0))
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a reveal by the caller at or below the floor changes nothing and owes nothing`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        sut.revealReceiveAddresses(SEGWIT, 30u)
        syncAndScan()
        assertNull(owedGap())

        sut.revealReceiveAddresses(SEGWIT, 30u)
        sut.revealReceiveAddresses(SEGWIT, 4u)

        assertNull(owedGap())
        assertEquals(30u, floors()?.floorOf(SEGWIT))
        verify(wallet, times(1)).revealReceiveAddressesToAccount(any(), any(), any())
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test(timeout = 30_000)
    fun `an owed scan goes on when its caller gives up`() = test {
        val wallet = wallet()
        val scanning = Hold()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.pass()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()

        val scan = async { sut.runOwedScan() }
        scanning.reached.await()
        scan.cancelAndJoin()
        assertFailsWith<OnchainScanRunning> { sut.sync() }
        scanning.release()

        assertNull(owedGap())
        sut.sync()
        verify(wallet, times(1)).fullScan(anyOrNull())
    }

    @Test(timeout = 30_000)
    fun `a stop ends the owed scan and the caller that waits for it`() = test {
        val wallet = wallet()
        val scanning = CompletableDeferred<Unit>()
        var isScanEnded = false
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                isScanEnded = true
            }
        }
        stubOpen(wallet)
        openImported()
        val sync = async { runCatching { syncAndScan() } }
        scanning.await()

        sut.stop()

        assertTrue(sync.await().exceptionOrNull() is OnchainWalletNotOpen)
        assertTrue(isScanEnded)
    }

    @Test
    fun `a type loaded while the scan waits for its turn is not credited with that scan`() =
        test {
            givenUsedWallet()
            givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 7u).raise(TAPROOT, 200u))
            val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
            val wallet = wallet()
            var taprootRevealed = false
            var revealedWhenPlanned: Boolean? = null
            val scanning = CompletableDeferred<Unit>()
            val loaded = CompletableDeferred<Unit>()
            val planned = CompletableDeferred<Unit>()
            whenever(wallet.listMonitoredAddressTypes()).thenAnswer {
                if (loaded.isCompleted) both else listOf(OnchainAddressType.NATIVE_SEGWIT)
            }
            whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 200u)).thenAnswer {
                taprootRevealed = true
                Unit
            }
            whenever(wallet.addAddressTypeToMonitor(OnchainAddressType.TAPROOT)).doSuspendableAnswer {
                loaded.complete(Unit)
                planned.await()
            }
            whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
                scanning.complete(Unit)
                // The sync gate of bitkit-core, held by another sync until the type is loaded
                loaded.await()
                // bitkit-core takes its plan here
                revealedWhenPlanned = taprootRevealed
                planned.complete(Unit)
                fullScanResult(both.map { OnchainWalletAccount(it, 0u) })
            }
            stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
            sut.open(0)
            // The types that are off were looked at, so the scan does not load Taproot itself
            floorStore.update(0) { it?.copy(offTypesLooked = true) }

            val sync = async { syncAndScan() }
            scanning.await()
            sut.addMonitoredAddressType(AddressType.P2TR)
            sync.await()

            assertEquals(false, revealedWhenPlanned)
            assertTrue(taprootRevealed)
            assertEquals(WIDEST_STOP_GAP, owedGap(TAPROOT))
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress(TAPROOT) }
        }

    @Test
    fun `a sync and a scan reveal an account to its floor again so that one scan pays for it`() = test {
        givenUsedWallet()
        val wallet = wallet()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 7u))
            .thenAnswer { throw OnchainWalletException.Persistence("disk") }
            .thenReturn(Unit)
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)
        sut.open(0)

        syncAndScan()
        syncAndScan()

        verify(wallet, times(1)).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap(SEGWIT))
    }

    @Test
    fun `a reveal by a caller that gave up stops between two steps`() = test {
        val wallet = wallet()
        var revealed = 0u
        val stepping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.revealReceiveAddressesToAccount(any(), any(), any())).doSuspendableAnswer {
            val index = it.getArgument<Any>(2).toString().toUInt()
            val limit = revealed + 9_999u
            if (index > limit) throw OnchainWalletException.RevealLimitExceeded(limit)
            if (!stepping.isCompleted) {
                stepping.complete(Unit)
                release.await()
            }
            revealed = maxOf(revealed, index)
        }
        stubOpen(wallet)
        sut.open(0)

        val reveal = launch { sut.revealReceiveAddresses(SEGWIT, 50_000u) }
        stepping.await()
        reveal.cancel()
        release.complete(Unit)
        reveal.join()

        assertTrue(revealed < 50_000u, "revealed up to '$revealed' for a caller that was cancelled at the first step")
        // The rest is revealed before the next sync or address
        assertEquals(50_000u, floors()?.floorOf(SEGWIT))
        assertEquals(setOf(SEGWIT.floorKey()), floors()?.syncOwed)
        sut.sync()
        assertEquals(50_000u, revealed)
        assertEquals(emptySet(), floors()?.syncOwed)
    }

    @Test
    fun `a scan that was run is kept across restarts`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)
        openImported()
        syncAndScan()

        sut = service()
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals(WIDEST_STOP_GAP, floors()?.requiredGap)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    // endregion

    // region floors

    @Test
    fun `a store is revealed to the floors of its loaded accounts at every open`() = test {
        stores += STORE_PATH
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true)
                .raise(SEGWIT, 4u)
                .raise(TAPROOT, 9u)
                .raise(OnchainAccount(AddressType.P2WPKH, 1u), 2u)
                .raise(OnchainAccount(AddressType.P2PKH), 30u),
        )
        givenFloors(walletIndex = 1, floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 50u))
        val types = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        val accounts = listOf(OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 1u))
        val first = wallet(types, accounts)
        val second = wallet(types, accounts)
        stubOpen(first, second)

        sut.open(0)
        sut.open(0)

        listOf(first, second).forEach {
            verify(it).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 4u)
            verify(it).revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 9u)
            verify(it).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 1u, 2u)
            verify(it, times(3)).revealReceiveAddressesToAccount(any(), any(), any())
            verify(it, never()).fullScan(anyOrNull())
        }
    }

    @Test
    fun `a reveal past the limit of one call goes on from the index the wallet names`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 9_000u))
        val wallet = wallet()
        var revealed = 0u
        whenever(wallet.revealReceiveAddressesToAccount(any(), any(), any())).thenAnswer {
            val index = it.getArgument<Any>(2).toString().toUInt()
            val limit = revealed + 3_999u
            if (index > limit) throw OnchainWalletException.RevealLimitExceeded(limit)
            revealed = index
            Unit
        }
        stubOpen(wallet)

        sut.open(0)

        assertEquals(9_000u, revealed)
    }

    @Test
    fun `a reveal that gets no further ends with the wallet's error and leaves the account blocked`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 9_000u))
        val wallet = wallet()
        val error = OnchainWalletException.RevealLimitExceeded(3_999u)
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 9_000u))
            .thenAnswer { throw error }
        stubOpen(wallet)

        sut.open(0)

        verify(wallet, times(2)).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 9_000u)
        assertSame(error, assertFailsWith<OnchainWalletException.RevealLimitExceeded> { sut.newAddress() })
    }

    @Test
    fun `a new address raises the floor of its account before it is returned`() = test {
        val wallet = wallet(listOf(OnchainAddressType.TAPROOT, OnchainAddressType.NATIVE_SEGWIT))
        whenever(wallet.newAddressInfoForAccount(OnchainAddressType.TAPROOT, 0u))
            .thenReturn(OnchainAddressInfo(5u, "bcrt1p5", OnchainKeychainKind.EXTERNAL))
        whenever(wallet.newAddressInfoForAccount(OnchainAddressType.NATIVE_SEGWIT, 0u))
            .thenReturn(OnchainAddressInfo(2u, "bcrt1q2", OnchainKeychainKind.EXTERNAL))
        stubOpen(wallet)
        sut.open(0)

        val primary = sut.newAddress()
        val monitored = sut.newAddress(SEGWIT)

        assertEquals(OnchainAddress("bcrt1p5", 5u, OnchainKeychain.RECEIVE), primary)
        assertEquals(OnchainAddress("bcrt1q2", 2u, OnchainKeychain.RECEIVE), monitored)
        assertEquals(OnchainWalletFloors(isStoreCreated = true).raise(TAPROOT, 5u).raise(SEGWIT, 2u), floors())
    }

    @Test
    fun `an address whose floor cannot be written is not handed out`() = test {
        stubOpen(wallet())
        sut.open(0)
        doAnswer { throw IOException("disk") }.whenever(floorStore).update(eq(0), any())

        assertFailsWith<IOException> { sut.newAddress() }
    }

    @Test
    fun `an address type that is added or made primary is revealed to its floor`() = test {
        stores += STORE_PATH
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true)
                .raise(TAPROOT, 6u)
                .raise(OnchainAccount(AddressType.P2PKH), 1u),
        )
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        sut.addMonitoredAddressType(AddressType.P2TR)
        sut.setPrimaryAddressType(AddressType.P2PKH)

        inOrder(wallet) {
            verify(wallet).addAddressTypeToMonitor(OnchainAddressType.TAPROOT)
            verify(wallet).revealReceiveAddressesToAccount(OnchainAddressType.TAPROOT, 0u, 6u)
            verify(wallet).setPrimaryAddressType(OnchainAddressType.LEGACY)
            verify(wallet).revealReceiveAddressesToAccount(OnchainAddressType.LEGACY, 0u, 1u)
        }
    }

    @Test
    fun `a watch-only account is revealed to its floor every time it is added`() = test {
        val account = OnchainAccount(AddressType.P2WPKH, 3u)
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true).raise(account, 8u))
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        sut.addAccount(account, XPUB_A)
        sut.removeAccount(account)
        sut.addAccount(account, XPUB_A)

        verify(wallet, times(2)).addOnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 3u, XPUB_A)
        verify(wallet, times(2)).revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 3u, 8u)
        verify(wallet).removeOnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 3u)
    }

    @Test
    fun `revealing receive addresses writes the floor and the owed sync before the wallet reveals`() = test {
        val wallet = wallet()
        val atReveals = mutableListOf<OnchainWalletFloors?>()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 12u))
            .doSuspendableAnswer {
                atReveals += floors()
                Unit
            }
        stubOpen(wallet)
        sut.open(0)

        sut.revealReceiveAddresses(SEGWIT, 12u)

        val atReveal = atReveals.single()
        assertEquals(12u, atReveal?.floorOf(SEGWIT))
        assertEquals(setOf(SEGWIT.floorKey()), atReveal?.syncOwed)
        assertEquals(atReveal, floors())
    }

    @Test
    fun `an index the wallet refuses blocks no later open, and one out of range becomes no floor`() = test {
        val wallet = wallet()
        val next = wallet()
        whenever(wallet.revealReceiveAddressesToAccount(OnchainAddressType.NATIVE_SEGWIT, 0u, 12u))
            .thenAnswer { throw OnchainWalletException.InvalidIndex() }
        stubOpen(wallet, next)
        sut.open(0)

        assertFailsWith<OnchainWalletException.InvalidIndex> { sut.revealReceiveAddresses(SEGWIT, 12u) }
        assertFailsWith<OnchainRevealLimitError> { sut.revealReceiveAddresses(SEGWIT, MAX_REVEAL_INDEX + 1u) }

        assertEquals(12u, floors()?.floorOf(SEGWIT))
        verify(wallet, times(1)).revealReceiveAddressesToAccount(any(), any(), any())
        assertEquals(OnchainWalletOpenResult(), sut.open(0))
    }

    // endregion

    // region stop and wipe

    @Test
    fun `after a stop every call fails until the wallet is opened again`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        sut.stop()
        sut.stop()

        verify(wallet, times(1)).stop()
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
        assertFailsWith<OnchainWalletNotOpen> { sut.newAddress() }
        assertFailsWith<OnchainWalletNotOpen> { syncAndScan() }
    }

    @Test
    fun `a stop that fails reaches the caller`() = test {
        val wallet = wallet()
        val error = OnchainWalletException.Internal("panic")
        whenever(wallet.stop()).thenAnswer { throw error }
        stubOpen(wallet)
        sut.open(0)

        assertSame(error, assertFailsWith<OnchainWalletException.Internal> { sut.stop() })
    }

    @Test
    fun `a wipe stops the wallet, then deletes its store, then its floors`() = test {
        givenFloors(walletIndex = 1, floors = OnchainWalletFloors(isStoreCreated = true).raise(SEGWIT, 9u))
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        sut.newAddress()

        sut.wipe(0)

        inOrder(wallet, core) {
            verify(wallet).stop()
            verify(core).deleteStore(STORE_PATH)
            verify(core).deleteMovedStore(STORE_PATH)
        }
        assertNull(floors())
        assertFalse(STORE_PATH in stores)
        assertEquals(9u, floors(1)?.floorOf(SEGWIT))
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
    }

    @Test
    fun `a wallet wiped after its floors were lost starts again owing nothing`() = test {
        stores += STORE_PATH
        stubOpen(wallet(), wallet())
        sut.open(0)
        assertEquals(WIDEST_STOP_GAP, floors()?.requiredGap)

        sut.wipe(0)
        createdMark.write(0, MNEMONIC, null)
        val result = sut.open(0)

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
    }

    @Test
    fun `a wipe keeps the floors when the store cannot be deleted`() = test {
        givenUsedWallet()
        whenever { core.deleteStore(STORE_PATH) }.thenAnswer { throw OnchainWalletException.StoreInUse() }

        assertFailsWith<OnchainWalletException.StoreInUse> { sut.wipe(0) }

        assertEquals(7u, floors()?.floorOf(SEGWIT))
    }

    @Test
    fun `a wipe that cannot delete the store that was moved aside keeps the floors and can run again`() = test {
        givenUsedWallet()
        doAnswer { throw IOException("EIO") }.doNothing().whenever(core).deleteMovedStore(STORE_PATH)

        assertFailsWith<IOException> { sut.wipe(0) }
        assertEquals(7u, floors()?.floorOf(SEGWIT))

        sut.wipe(0)
        assertNull(floors())
    }

    @Test
    fun `a store of another wallet is moved aside and the next open owes the widest scan`() = test {
        stores += STORE_PATH
        val stuck = wallet()
        whenever(stuck.stop()).thenAnswer { throw OnchainWalletException.Internal("panic") }.thenReturn(Unit)
        whenever(core.moveStoreAside(STORE_PATH)).thenAnswer { stores -= STORE_PATH }
        stubOpen(stuck, OnchainWalletException.SeedMismatch(), wallet())
        sut.open(0)
        assertFailsWith<OnchainWalletOpenError.StoreOfAnotherWallet> { sut.open(0) }

        sut.moveStoreAside(0)
        val result = sut.open(0)

        inOrder(stuck, core, pump) {
            verify(stuck, times(2)).stop()
            verify(core).moveStoreAside(STORE_PATH)
            verify(pump).forgetFailures(0)
        }
        assertEquals(WIDEST_STOP_GAP, result.owedScanStopGap)
        verify(core, never()).deleteStore(any())
    }

    @Test
    fun `a wallet created here owes nothing after another wallet's store was moved aside`() = test {
        stores += STORE_PATH
        createdMark.write(0, MNEMONIC, null)
        whenever(core.moveStoreAside(STORE_PATH)).thenAnswer { stores -= STORE_PATH }
        stubOpen(OnchainWalletException.NetworkMismatch(), wallet())
        assertFailsWith<OnchainWalletOpenError.StoreOfAnotherWallet> { sut.open(0) }

        sut.moveStoreAside(0)

        assertEquals(OnchainWalletOpenResult(), sut.open(0))
    }

    @Test
    fun `an open wallet is stopped before its store is moved, and one that does not stop keeps it`() = test {
        val wallet = wallet()
        whenever(wallet.stop()).thenAnswer { throw OnchainWalletException.Internal("panic") }.thenReturn(Unit)
        stubOpen(wallet, wallet())
        sut.open(0)

        assertFailsWith<OnchainWalletException.Internal> { sut.moveStoreAside(0) }
        verify(core, never()).moveStoreAside(any())

        sut.moveStoreAside(0)
        verify(core).moveStoreAside(STORE_PATH)
        assertFailsWith<OnchainWalletNotOpen> { sut.balance() }
    }

    @Test
    fun `a wipe deletes nothing while the floors cannot be read, and finishes when they can`() = test {
        givenUsedWallet()
        givenFloors(walletIndex = 1, floors = OnchainWalletFloors().raise(SEGWIT, 9u))
        doAnswer { throw IOException("EIO") }.doCallRealMethod().whenever(floorStore).load(0)

        assertFailsWith<IOException> { sut.wipe(0) }

        assertTrue(STORE_PATH in stores)
        assertEquals(7u, floors()?.floorOf(SEGWIT))

        sut.wipe(0)

        assertFalse(STORE_PATH in stores)
        assertNull(floors())
        assertEquals(9u, floors(1)?.floorOf(SEGWIT))
    }

    @Test(timeout = 30_000)
    fun `a wallet that was stopped starts no owed scan`() = test {
        val wallet = wallet()
        val exporting = Hold()
        stubOpen(wallet)
        openImported()
        // The wallet stops after the scan was found owed
        whenever(wallet.listMonitoredAddressTypes()).doSuspendableAnswer {
            exporting.pass()
            listOf(OnchainAddressType.NATIVE_SEGWIT)
        }
        val scan = async { runCatching { sut.runOwedScan() } }
        exporting.reached.await()

        sut.stop()
        exporting.release()

        assertEquals(false, scan.await().getOrNull())
        verify(wallet, never()).fullScan(any())
    }

    @Test
    fun `a wipe first stops again a wallet whose stop had failed`() = test {
        val stuck = wallet()
        whenever(stuck.stop()).thenAnswer { throw OnchainWalletException.Internal("panic") }.thenReturn(Unit)
        stubOpen(stuck)
        sut.open(0)
        assertFailsWith<OnchainWalletException.Internal> { sut.stop() }

        sut.wipe(0)

        inOrder(stuck, core) {
            verify(stuck, times(2)).stop()
            verify(core).deleteStore(STORE_PATH)
        }
        assertNull(floors())
    }

    @Test
    fun `a wipe of another wallet leaves the open one running`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        sut.wipe(1)

        verify(wallet, never()).stop()
        verify(core).deleteStore("/no_backup/onchain/regtest/wallet1")
        assertEquals(OnchainWalletFloors(isStoreCreated = true), floors())
    }

    // endregion

    // region server and calls

    @Test
    fun `a server change sets the server and syncs with it`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        sut.setElectrumServer(OTHER_URL)

        inOrder(wallet) {
            verify(wallet).setElectrumServer(OTHER_URL)
            verify(wallet).sync()
        }
        verify(wallet, never()).setElectrumServer(ELECTRUM_URL)
    }

    @Test
    fun `the sync of a server change tells what the wallet knows, and one that fails does not`() = test {
        val wallet = wallet()
        whenever(wallet.sync()).thenAnswer { throw OnchainWalletException.Connection("refused") }
            .thenReturn(fullScanResult())
        stubOpen(wallet)
        openImported()

        assertFailsWith<OnchainWalletException.Connection> { sut.setElectrumServer(OTHER_URL) }
        assertFalse(sut.facts().syncedOnce)
        assertFalse(sut.facts().completeOnce)

        sut.setElectrumServer(OTHER_URL)

        assertTrue(sut.facts().syncedOnce)
        assertTrue(sut.facts().completeOnce)
    }

    @Test
    fun `a server change whose sync fails goes back to the server before it`() = test {
        val wallet = wallet()
        val error = OnchainWalletException.Connection("refused")
        whenever(wallet.sync()).thenAnswer { throw error }
        stubOpen(wallet)
        sut.open(0)

        val thrown = assertFailsWith<OnchainWalletException.Connection> { sut.setElectrumServer(OTHER_URL) }

        assertSame(error, thrown)
        inOrder(wallet) {
            verify(wallet).setElectrumServer(OTHER_URL)
            verify(wallet).sync()
            verify(wallet).setElectrumServer(ELECTRUM_URL)
        }
    }

    @Test
    fun `a server change repeats a sync that something else ended, once`() = test {
        val wallet = wallet()
        whenever(wallet.sync()).thenAnswer { throw OnchainWalletException.SyncSuperseded() }
            .thenReturn(fullScanResult())
        stubOpen(wallet)
        sut.open(0)

        sut.setElectrumServer(OTHER_URL)

        verify(wallet, times(2)).sync()
        verify(wallet, never()).setElectrumServer(ELECTRUM_URL)

        clearInvocations(wallet)
        whenever(wallet.sync()).thenAnswer { throw OnchainWalletException.SyncSuperseded() }
        assertFailsWith<OnchainWalletException.SyncSuperseded> { sut.setElectrumServer(OTHER_URL) }
        verify(wallet, times(2)).sync()
        verify(wallet).setElectrumServer(ELECTRUM_URL)
    }

    @Test
    fun `a server change cancelled while the wallet takes the new server goes back`() = test {
        val wallet = wallet()
        val setting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.setElectrumServer(OTHER_URL)).doSuspendableAnswer {
            setting.complete(Unit)
            release.await()
        }
        stubOpen(wallet)
        sut.open(0)

        val change = launch { sut.setElectrumServer(OTHER_URL) }
        setting.await()
        change.cancel()
        release.complete(Unit)
        change.join()

        inOrder(wallet) {
            verify(wallet).setElectrumServer(OTHER_URL)
            verify(wallet).setElectrumServer(ELECTRUM_URL)
        }
        verify(wallet, never()).sync()
    }

    @Test
    fun `fee rates cross to the wallet in sat per kwu and come back rounded up`() = test {
        val wallet = wallet()
        whenever(wallet.calculateTotalFee("addr", 1_000uL, OnchainFeeRate(750uL), null)).thenReturn(423uL)
        whenever(wallet.calculateCpfpFeeRate("txid", true, null)).thenReturn(OnchainFeeRate(751uL))
        whenever(wallet.calculateCpfpFeeRateForTarget("txid", OnchainFeeRate(5_000uL), null))
            .thenReturn(OnchainFeeRate(9_001uL))
        stubOpen(wallet)
        sut.open(0)

        assertEquals(423uL, sut.totalFee("addr", 1_000uL, 3uL, null))
        assertEquals(4uL, sut.cpfpFeeRate("txid"))
        assertEquals(37uL, sut.cpfpFeeRateForTarget("txid", 20uL))
        assertEquals(OnchainFeeRate(ULong.MAX_VALUE), ULong.MAX_VALUE.toFeeRate())
        assertEquals(3uL, OnchainFeeRate(750uL).toSatsPerVByteCeil())
    }

    @Test
    fun `balances and address types are read from the wallet`() = test {
        val wallet = wallet(listOf(OnchainAddressType.TAPROOT, OnchainAddressType.NESTED_SEGWIT))
        whenever(wallet.getBalanceForOnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 2u))
            .thenReturn(OnchainAddressTypeBalance(totalSats = 9uL, spendableSats = 8uL))
        whenever(core.addressBalanceSats("addr", ELECTRUM_URL)).thenReturn(77uL)
        stubOpen(wallet)
        sut.open(0)

        assertEquals(OnchainBalance(9uL, 8uL), sut.balance(OnchainAccount(AddressType.P2WPKH, 2u)))
        assertEquals(listOf(AddressType.P2TR, AddressType.P2SH), sut.monitoredAddressTypes())
        assertEquals(77uL, sut.addressBalanceSats("addr"))
    }

    private fun utxo(byte: String, vout: UInt, sats: ULong) = OnchainWalletUtxo(
        txid = byte.repeat(32),
        vout = vout,
        valueSats = sats,
        address = "addr",
        account = OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 0u),
        keychain = OnchainKeychainKind.EXTERNAL,
        derivationIndex = 0u,
        isConfirmed = true,
        confirmationHeight = 1u,
    )

    @Test
    fun `coin selection hands over the coins and every algorithm, and no list for the whole wallet`() = test {
        val wallet = wallet()
        val coin = OnchainOutpoint("11".repeat(32), 3u)
        val coreCoin = OnchainOutPoint(coin.txid, coin.vout)
        whenever(wallet.listSpendableOutputs()).thenReturn(listOf(utxo("11", 3u, 60_000uL), utxo("22", 0u, 1uL)))
        whenever(wallet.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
            .thenReturn(listOf(utxo("11", 3u, 60_000uL)))
        stubOpen(wallet)
        sut.open(0)
        val algorithms = mapOf(
            OnchainCoinSelection.BRANCH_AND_BOUND to OnchainCoinSelectionAlgorithm.BRANCH_AND_BOUND,
            OnchainCoinSelection.LARGEST_FIRST to OnchainCoinSelectionAlgorithm.LARGEST_FIRST,
            OnchainCoinSelection.OLDEST_FIRST to OnchainCoinSelectionAlgorithm.OLDEST_FIRST,
            OnchainCoinSelection.SINGLE_RANDOM_DRAW to OnchainCoinSelectionAlgorithm.SINGLE_RANDOM_DRAW,
        )
        assertEquals(OnchainCoinSelection.entries.toSet(), algorithms.keys)

        assertEquals(
            listOf(
                OnchainUtxo(coin, 60_000uL, isConfirmed = true),
                OnchainUtxo(OnchainOutpoint("22".repeat(32), 0u), 1uL, isConfirmed = true),
            ),
            sut.spendableOutputs(),
        )
        for ((algorithm, coreAlgorithm) in algorithms) {
            val selected = sut.selectUtxos(40_000uL, 12uL, algorithm, listOf(coin))
            assertEquals(listOf(OnchainUtxo(coin, 60_000uL, isConfirmed = true)), selected)
            verify(wallet)
                .selectUtxosWithAlgorithm(40_000uL, OnchainFeeRate(3_000uL), coreAlgorithm, listOf(coreCoin))
        }
        sut.selectUtxos(1uL, 1uL, OnchainCoinSelection.LARGEST_FIRST, null)
        verify(wallet)
            .selectUtxosWithAlgorithm(1uL, OnchainFeeRate(250uL), OnchainCoinSelectionAlgorithm.LARGEST_FIRST, null)
    }

    @Test
    fun `fee quotes hand over the picked coins and keep every number apart`() = test {
        val wallet = wallet()
        val coin = OnchainOutpoint("22".repeat(32), 1u)
        val coins = listOf(OnchainOutPoint(coin.txid, coin.vout))
        whenever(wallet.calculateTotalFee("addr", 50_000uL, OnchainFeeRate(750uL), coins)).thenReturn(610uL)
        whenever(wallet.quoteSendAll("addr", OnchainFeeRate(750uL), coins)).thenReturn(
            CoreSendAllQuote(feeSats = 330uL, recipientAmountSats = 9_000uL, leftOutInputs = 2u, leftOutSats = 400uL),
        )
        stubOpen(wallet)
        sut.open(0)

        assertEquals(610uL, sut.totalFee("addr", 50_000uL, 3uL, listOf(coin)))
        assertEquals(
            OnchainSendAllQuote(330uL, 9_000uL, leftOutInputs = 2u, leftOutSats = 400uL),
            sut.quoteSendAll("addr", 3uL, listOf(coin)),
        )
    }

    @Test
    fun `address lookups keep the index and the keychain, and every address type has its own account`() = test {
        val types = mapOf(
            AddressType.P2PKH to OnchainAddressType.LEGACY,
            AddressType.P2SH to OnchainAddressType.NESTED_SEGWIT,
            AddressType.P2WPKH to OnchainAddressType.NATIVE_SEGWIT,
            AddressType.P2TR to OnchainAddressType.TAPROOT,
        )
        val wallet = wallet(types.values.toList(), types.values.map { OnchainWalletAccount(it, 0u) })
        val segwit = OnchainAddressType.NATIVE_SEGWIT
        val external = OnchainKeychainKind.EXTERNAL
        val internal = OnchainKeychainKind.INTERNAL
        whenever(wallet.addressInfoForAccountAtIndex(segwit, 5u, external, 505u))
            .thenReturn(OnchainAddressInfo(505u, "at", external))
        whenever(wallet.addressInfosForAccount(segwit, 5u, internal, 200u, 2u)).thenReturn(
            listOf(OnchainAddressInfo(200u, "change200", internal), OnchainAddressInfo(201u, "change201", internal)),
        )
        stubOpen(wallet)
        sut.open(0)
        val account = OnchainAccount(AddressType.P2WPKH, 5u)

        assertEquals(
            OnchainAddress("at", 505u, OnchainKeychain.RECEIVE),
            sut.addressAt(account, OnchainKeychain.RECEIVE, 505u),
        )
        assertEquals(
            listOf(
                OnchainAddress("change200", 200u, OnchainKeychain.CHANGE),
                OnchainAddress("change201", 201u, OnchainKeychain.CHANGE),
            ),
            sut.addresses(account, OnchainKeychain.CHANGE, 200u, 2u),
        )
        assertEquals(types.keys.map { OnchainAccount(it) }, sut.accounts())
        assertEquals(types.keys.toList(), sut.monitoredAddressTypes())
    }

    private fun sendAttempt() = OnchainSendAttempt(
        walletId = "wallet0", attemptId = "attempt-1", requestId = null, orderId = null, address = "addr",
        amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 2uL, isTransfer = false, channelId = null,
        tags = emptyList(), evidence = OnchainSendEvidence.Unknown, txid = "ab".repeat(32),
        originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)), candidateTxids = listOf("ab".repeat(32)),
    )

    @Test
    fun `nothing is built or sent before the wallet's coins were complete once`() = test {
        givenUsedWallet()
        stores -= STORE_PATH
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        val attempt = sendAttempt()
        val calls = listOf<suspend () -> Any>(
            { sut.prepareSend("addr", 1_000uL, 2uL, null, 0, null) },
            { sut.prepareSendAll("addr", 2uL, null, 0, null) },
            { sut.prepareRetry(attempt, 2uL, null) },
            { sut.prepareCancel(attempt) },
            { sut.prepareBumpFeeByRbf("txid", 2uL) },
            { sut.prepareAccelerateByCpfp("txid", 2uL) },
            { sut.candidatesNeverReachedNetwork(attempt) },
        )

        for (call in calls) assertFailsWith<OnchainWalletScanOwed> { call() }

        assertTrue(mockingDetails(wallet).invocations.none { it.method.name.startsWith("prepare") })
        assertEquals(OnchainError.NotReady, OnchainError.of(OnchainWalletScanOwed()))
    }

    @Test
    fun `a wallet that owes nothing sends on the wallet the journal names only`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        val txid = "cd".repeat(32)
        val bump = mock<CorePrepared>().also {
            whenever(it.txid()).thenReturn(txid)
            whenever(it.miningFeeSats()).thenReturn(300uL)
            whenever { it.broadcast() }.thenReturn(OnchainSendResult.Unknown(txid, 300uL))
        }
        whenever(wallet.prepareBumpFeeByRbf("txid", OnchainFeeRate(500uL))).thenReturn(bump)

        assertFailsWith<OnchainWalletNotOpen> { sut.prepareSend("addr", 1_000uL, 2uL, null, 1, null) }
        assertFailsWith<OnchainWalletNotOpen> { sut.prepareRetry(sendAttempt().copy(walletIndex = 1), 2uL, null) }
        val prepared = sut.prepareBumpFeeByRbf("txid", 2uL)
        assertEquals(300uL, prepared.receipt.miningFeeSats)
        assertEquals(OnchainSendOutcome.Unknown(txid, 300uL), sut.sendBoost(prepared) { OnchainHandedOn.Nothing })
    }

    @Test
    fun `a raised fee is handed on before its broadcast, and sends nothing when that fails`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        val txid = "cd".repeat(32)
        var broadcasts = 0
        val bump = mock<CorePrepared>().also {
            whenever(it.txid()).thenReturn(txid)
            whenever { it.broadcast() }.thenAnswer {
                broadcasts++
                OnchainSendResult.Unknown(txid, 300uL)
            }
        }
        whenever(wallet.prepareBumpFeeByRbf("txid", OnchainFeeRate(500uL))).thenReturn(bump)

        val unsaved = sut.prepareBumpFeeByRbf("txid", 2uL)
        assertFailsWith<IllegalStateException> { sut.sendBoost(unsaved) { error("not saved") } }
        assertEquals(0, broadcasts)

        val handedOn = mutableListOf<String>()
        sut.sendBoost(sut.prepareBumpFeeByRbf("txid", 2uL)) {
            assertEquals(0, broadcasts)
            handedOn += it
            OnchainHandedOn.Nothing
        }
        assertEquals(listOf(txid), handedOn)
        assertEquals(1, broadcasts)
    }

    @Test
    fun `a cancel is checked on a fresh view, and a failed sync is no answer`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        clearInvocations(wallet)
        whenever(wallet.listPendingBroadcasts()).thenReturn(emptyList())
        whenever(wallet.listTransactions()).thenReturn(emptyList())

        // Nothing is listed, the coins' own transactions neither: the view cannot tell.
        assertFalse(sut.candidatesNeverReachedNetwork(sendAttempt()))
        verify(wallet).sync()

        whenever(wallet.sync()).thenAnswer { throw OnchainWalletException.Connection("refused") }
        assertFailsWith<OnchainSendAbandonSyncError> { sut.candidatesNeverReachedNetwork(sendAttempt()) }
    }

    @Test
    fun `the sync before a cancel is the one of the app once it has one`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        clearInvocations(wallet)
        whenever(wallet.listPendingBroadcasts()).thenReturn(emptyList())
        whenever(wallet.listTransactions()).thenReturn(emptyList())
        var syncs = 0
        var error: Throwable? = null
        sut.setSyncHandler {
            syncs++
            error?.let { throw it }
        }

        sut.candidatesNeverReachedNetwork(sendAttempt())
        error = OnchainScanRunning()
        assertFailsWith<OnchainScanRunning> { sut.candidatesNeverReachedNetwork(sendAttempt()) }
        error = OnchainWalletException.Connection("refused")
        assertFailsWith<OnchainSendAbandonSyncError> { sut.candidatesNeverReachedNetwork(sendAttempt()) }

        assertEquals(3, syncs)
        verify(wallet, never()).sync()
    }

    @Test
    fun `a cancel is not checked by a wallet that was stopped while it was read`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        val parent = coreTx("11".repeat(32), height = 1u)
        whenever(wallet.listPendingBroadcasts()).thenReturn(emptyList())
        whenever(wallet.listTransactions()).thenReturn(listOf(parent))
        assertTrue(sut.candidatesNeverReachedNetwork(sendAttempt()))

        whenever(wallet.listTransactions()).doSuspendableAnswer {
            sut.stop()
            listOf(parent)
        }
        assertFailsWith<OnchainWalletNotOpen> { sut.candidatesNeverReachedNetwork(sendAttempt()) }
    }

    @Test(timeout = 30_000)
    fun `during a scan a cancel is refused as such, and sends, boosts and retries sync nothing`() = test {
        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        syncAndScan()
        sut.addMonitoredAddressType(AddressType.P2TR)
        whenever(wallet.listMonitoredAddressTypes()).thenReturn(both)
        val scanning = Hold()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.pass()
            fullScanResult()
        }
        val scan = async { sut.runOwedScan() }
        scanning.reached.await()
        clearInvocations(wallet)
        val prepared = corePrepared("cd".repeat(32), listOf(OnchainOutpoint("11".repeat(32), 0u)))
        whenever(wallet.prepareSendToAddress(any(), any(), any(), anyOrNull())).thenReturn(prepared)
        whenever(wallet.prepareBumpFeeByRbf(any(), any())).thenReturn(prepared)
        whenever(wallet.prepareAccelerateByCpfp("parent", OnchainFeeRate(500uL), null)).thenReturn(prepared)
        whenever(wallet.listPendingBroadcasts()).thenReturn(emptyList())
        whenever(wallet.listTransactions()).thenReturn(emptyList())

        assertFailsWith<OnchainScanRunning> { sut.candidatesNeverReachedNetwork(sendAttempt()) }
        sut.prepareSend("addr", 1_000uL, 2uL, null, 0, null)
        sut.prepareRetry(sendAttempt(), 2uL, null)
        sut.prepareBumpFeeByRbf("txid", 2uL)
        // Without a destination bitkit-core pays the child to a change address
        sut.prepareAccelerateByCpfp("parent", 2uL)

        verify(wallet).prepareAccelerateByCpfp("parent", OnchainFeeRate(500uL), null)
        verify(wallet, never()).sync()
        scanning.release()
        scan.await()
    }

    @Test
    fun `an open result never prints the mnemonic or an xpub`() = test {
        twoWatchOnlyAccounts()
        val mismatch = OnchainWalletException.AccountXpubMismatch()
        val wallet = wallet()
        whenever(wallet.addOnchainWalletAccount(any(), any(), any())).thenAnswer { throw mismatch }
        stubOpen(mismatch, wallet)

        val printed = sut.open(0).toString()

        assertFalse(MNEMONIC in printed)
        assertFalse(XPUB_A in printed)
        assertFalse(XPUB_B in printed)
    }

    // endregion

    // region events

    @Test
    fun `an open applies the events its store holds and does not fail with them`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)

        sut.open(0)

        verify(pump).drain(eq(wallet), eq(0), any())

        whenever { pump.drain(any(), any(), any()) }.thenAnswer { throw IOException("database") }
        sut = service()

        assertEquals(OnchainWalletOpenResult(), sut.open(0))
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a sync and a scan each apply their events`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        clearInvocations(pump)

        syncAndScan()

        inOrder(wallet, pump) {
            verify(wallet).sync()
            verify(pump).drain(eq(wallet), eq(0), any())
            verify(wallet).fullScan(WIDEST_STOP_GAP)
            verify(pump).drain(eq(wallet), eq(0), any())
        }
    }

    @Test
    fun `a sync that failed applies the events it stored`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        clearInvocations(pump)
        whenever(wallet.sync()).thenAnswer { throw OnchainWalletException.Timeout() }

        assertFailsWith<OnchainWalletException.Timeout> { syncAndScan() }

        verify(pump).drain(eq(wallet), eq(0), any())
    }

    @Test
    fun `a full scan that failed applies the events it stored`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        clearInvocations(pump)
        whenever(wallet.fullScan(anyOrNull())).thenAnswer { throw OnchainWalletException.Timeout() }

        assertFailsWith<OnchainWalletException.Timeout> { sut.runOwedScan() }

        verify(pump).drain(eq(wallet), eq(0), any())
        verify(pump, never()).hideUnlisted(any())
        assertEquals(WIDEST_STOP_GAP, owedGap())
    }

    @Test
    fun `a server change applies the events of its sync`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        clearInvocations(pump)

        sut.setElectrumServer(OTHER_URL)

        inOrder(wallet, pump) {
            verify(wallet).sync()
            verify(pump).drain(eq(wallet), eq(0), any())
        }
    }

    @Test
    fun `events that cannot be applied fail no sync and no scan, and the caller that asks is told`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        val error = IllegalStateException("event")
        whenever { pump.drain(any(), any(), any()) }.thenAnswer { throw error }

        syncAndScan()
        sut.runOwedScan()
        sut.setElectrumServer(OTHER_URL)

        assertNull(owedGap())
        assertEquals("bcrt1q0", sut.newAddress().address)
        assertSame(error, assertFailsWith<IllegalStateException> { sut.drainEvents() })
    }

    @Test
    fun `a child marks its parent until a drain finds that it was dropped, and again once it is back`() = test {
        val parent = "11".repeat(32)
        val child = "c1".repeat(32)
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        val details = OnchainStoredTransaction(listOf(OnchainOutpoint(parent, 0u)), emptyList())
        whenever { pump.storedTransaction(child) }.thenReturn(details)
        val link = listOf(parent to child)

        suspend fun drainWith(state: OnchainBroadcastState) {
            clearInvocations(pump)
            whenever(wallet.listPendingBroadcasts())
                .thenReturn(listOf(coreRow(child, state, kind = OnchainBroadcastKind.CPFP)))
            sut.drainEvents()
        }

        drainWith(OnchainBroadcastState.UNKNOWN)
        verify(pump).markBoostedBy(link)
        verify(pump, never()).unmarkBoostedBy(any())

        drainWith(OnchainBroadcastState.DROPPED)
        verify(pump).unmarkBoostedBy(link)
        verify(pump, never()).markBoostedBy(any())

        drainWith(OnchainBroadcastState.ACCEPTED)
        verify(pump).markBoostedBy(link)
        verify(pump, never()).unmarkBoostedBy(any())
    }

    @Test
    fun `a caller that asks for the events gets what was applied, from an open wallet only`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        val applied = OnchainEventDrainResult(applied = 2, skippedTxids = listOf("skipped"))
        whenever { pump.drain(any(), any(), any()) }.thenReturn(applied)

        assertEquals(applied, sut.drainEvents())

        sut.stop()
        clearInvocations(pump)

        assertFailsWith<OnchainWalletNotOpen> { sut.drainEvents() }
        assertFailsWith<OnchainWalletNotOpen> { syncAndScan() }
        verify(pump, never()).drain(any(), any(), any())
    }

    @Test
    fun `an open that is cancelled while it applies events returns its open wallet`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        val hold = Hold()
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer {
            hold.pass()
            OnchainEventDrainResult()
        }
        var result: OnchainWalletOpenResult? = null
        val opening = launch { result = sut.open(0) }
        hold.reached.await()

        opening.cancelAndJoin()

        assertEquals(OnchainWalletOpenResult(), result)
        assertEquals("bcrt1q0", sut.newAddress().address)
    }

    @Test
    fun `a scan is on record while its events are still applied`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        val hold = Hold()
        var drains = 0
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer {
            // The first is the one of the sync before the scan
            if (++drains == 2) hold.pass()
            OnchainEventDrainResult()
        }
        val syncing = async { syncAndScan() }
        hold.reached.await()

        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap())
        assertEquals("bcrt1q0", sut.newAddress().address)
        verify(pump, never()).hideUnlisted(any())

        hold.release()
        syncing.await()

        verify(pump).hideUnlisted(wallet)
    }

    @Test
    fun `a new address and a stop wait for one read of a drain and not for the drain`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        val inRead = Hold()
        val afterRead = Hold()
        stubReads(count = 5, inRead = { if (it == 0) inRead.pass() }, afterRead = { if (it == 0) afterRead.pass() })
        val draining = async { runCatching { sut.drainEvents() } }
        inRead.reached.await()

        val address = async { sut.newAddress() }
        assertFalse(address.isCompleted)
        inRead.release()

        assertEquals("bcrt1q0", address.await().address)

        afterRead.reached.await()
        sut.stop()
        afterRead.release()

        assertTrue(draining.await().exceptionOrNull() is OnchainWalletNotOpen)
        assertEquals(1, eventReads)
    }

    @Test
    fun `a wipe waits for one read of a drain, and the drain ends there`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        openImported()
        val inRead = Hold()
        stubReads(count = 5, inRead = { if (it == 0) inRead.pass() })
        val draining = async { runCatching { sut.drainEvents() } }
        inRead.reached.await()

        val wiping = async { sut.wipe(0) }
        assertFalse(wiping.isCompleted)
        inRead.release()
        wiping.await()

        assertTrue(draining.await().exceptionOrNull() is OnchainWalletNotOpen)
        assertEquals(1, eventReads)
        assertNull(floors())
        verify(pump).forgetFailures(0, OnchainWalletService.TURN_LIMIT)
    }

    // A create, a restore and a wipe, while a drain keeps the store turn
    private val seedSteps =
        listOf<suspend () -> Unit>({ sut.stopForSeed() }, { sut.wipeForSeed(0, isRestored = true) }, { sut.wipe(0) })

    private suspend fun TestScope.holdStoreTurn(): Pair<Hold, Deferred<Any>> {
        stubOpen(wallet())
        openImported()
        val inRead = Hold()
        stubReads(count = 1, inRead = { inRead.pass() })
        val draining = async { runCatching { sut.drainEvents() } }
        inRead.reached.await()
        return inRead to draining
    }

    @Test
    fun `a create, a restore and a wipe give up a turn that never comes, and do not run later`() = test {
        val (hold, draining) = holdStoreTurn()
        val floorsBefore = floors()

        seedSteps.forEach { step ->
            val trying = async { runCatching { step() } }
            delay(OnchainWalletService.TURN_LIMIT - 1.milliseconds)
            assertFalse(trying.isCompleted)
            assertIs<WalletChangeStillRunning>(trying.await().exceptionOrNull())
        }
        hold.release()
        draining.await()

        // The wallet is still open, so neither ran behind its error
        sut.facts()
        assertTrue(STORE_PATH in stores)
        assertEquals(floorsBefore, floors())
        verify(pump, never()).forgetFailures(any(), anyOrNull())

        // The second try has the turn
        sut.wipeForSeed(0, isRestored = true)
        assertFalse(STORE_PATH in stores)
        assertEquals(OnchainWalletFloors(restored = true), floors())
    }

    @Test
    fun `a restore whose turn comes just before the limit runs once`() = test {
        val (hold, draining) = holdStoreTurn()
        val restoring = async { sut.wipeForSeed(0, isRestored = true) }
        delay(OnchainWalletService.TURN_LIMIT - 1.milliseconds)
        hold.release()
        restoring.await()
        draining.await()

        verify(core, times(1)).deleteStore(STORE_PATH)
        assertEquals(OnchainWalletFloors(restored = true), floors())
    }

    @Test
    fun `a restore that has its turn runs to its end however long it takes`() = test {
        stubOpen(wallet())
        openImported()
        whenever(core.deleteStore(STORE_PATH)).doSuspendableAnswer {
            delay(OnchainWalletService.TURN_LIMIT * 3)
            stores -= STORE_PATH
        }

        sut.wipeForSeed(0, isRestored = true)

        assertEquals(OnchainWalletFloors(restored = true), floors())
    }

    @Test
    fun `a restore deletes nothing when the turn of the events does not come`() = test {
        stubOpen(wallet())
        openImported()
        whenever(pump.forgetFailures(0, OnchainWalletService.TURN_LIMIT))
            .doSuspendableAnswer { throw WalletChangeStillRunning() }

        assertFailsWith<WalletChangeStillRunning> { sut.wipeForSeed(0, isRestored = true) }

        sut.facts()
        assertTrue(STORE_PATH in stores)
    }

    @Test
    fun `the import of the old app waits for its turn without a limit`() = test {
        val (hold, draining) = holdStoreTurn()
        val importing = async { sut.wipeForSeed(0, isRestored = false) }
        delay(OnchainWalletService.TURN_LIMIT * 3)
        assertFalse(importing.isCompleted)
        hold.release()
        importing.await()
        draining.await()

        assertFalse(STORE_PATH in stores)
        assertEquals(OnchainWalletFloors(restored = true), floors())
    }

    @Test
    fun `a full scan of a restored wallet keeps the height it reached when no sync did`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        whenever(wallet.fullScan(anyOrNull())).thenReturn(fullScanResult().copy(tipHeight = 100u))
        sut.wipeForSeed(0, isRestored = true)
        sut.open(0)

        assertTrue(sut.runOwedScan())

        assertEquals(100u, floors()?.restoredTip)
    }

    @Test
    fun `the events of the first sync of a restored wallet are read with what the record says of the restore`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        whenever(wallet.sync()).thenReturn(fullScanResult().copy(tipHeight = 100u))
        val facts = mutableListOf<OnchainRestoreFacts>()
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer { call ->
            call.getArgument<OnchainEventTurn>(2).take { facts.add(it) }
            OnchainEventDrainResult()
        }
        sut.wipeForSeed(0, isRestored = true)

        sut.open(0)
        sut.sync()

        assertEquals(
            listOf(OnchainRestoreFacts(UInt.MAX_VALUE, true), OnchainRestoreFacts(100u, true)),
            facts,
        )
        facts.clear()

        assertTrue(sut.runOwedScan())

        // Also the drain after the scan: an earlier one may have left events
        assertEquals(listOf(OnchainRestoreFacts(100u, true)), facts)
        facts.clear()

        sut.sync()

        assertEquals(listOf(OnchainRestoreFacts(100u, false)), facts)
    }

    @Test
    fun `events a failed drain of a restored wallet left are read after the scan as from before it`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        val pending = mutableListOf<String>()
        val applied = mutableMapOf<String, Boolean>()
        var isFailing = true
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer { call ->
            call.getArgument<OnchainEventTurn>(2).take { restore ->
                if (isFailing) throw IOException("database")
                pending.forEach { applied[it] = restore.isScanOwed }
                pending.clear()
                false
            }
            OnchainEventDrainResult()
        }
        sut.wipeForSeed(0, isRestored = true)
        sut.open(0)
        pending += "old"
        sut.sync()
        assertEquals(emptyMap(), applied)

        isFailing = false
        assertTrue(sut.runOwedScan())
        pending += "new"
        sut.sync()

        assertEquals(mapOf("old" to true, "new" to false), applied)
    }

    @Test(timeout = 30_000)
    fun `events of the scan of a restored wallet are from before it, whichever drain reads them`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        val facts = mutableListOf<OnchainRestoreFacts>()
        val scanDrain = Hold()
        var isHeld = false
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer { call ->
            if (isHeld) {
                isHeld = false
                scanDrain.pass()
            }
            call.getArgument<OnchainEventTurn>(2).take { facts.add(it) }
            OnchainEventDrainResult()
        }
        sut.wipeForSeed(0, isRestored = true)
        sut.open(0)
        isHeld = true
        facts.clear()
        val scan = async { sut.runOwedScan() }
        scanDrain.reached.await()
        assertFalse(sut.facts().scanOwed)

        sut.drainEvents()
        assertEquals(listOf(true), facts.map { it.isScanOwed })

        scanDrain.release()
        assertTrue(scan.await())
        facts.clear()
        sut.drainEvents()
        assertEquals(listOf(false), facts.map { it.isScanOwed })
    }

    @Test
    fun `events of a restore scan are from before it after a death or a failed drain, until one read them`() = test {
        val first = wallet()
        val second = wallet()
        stubOpen(first, second)
        val facts = mutableListOf<OnchainRestoreFacts>()
        var isFailing = false
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer { call ->
            call.getArgument<OnchainEventTurn>(2).take { facts.add(it) }
            if (isFailing) throw IOException("database")
            OnchainEventDrainResult()
        }
        sut.wipeForSeed(0, isRestored = true)
        sut.open(0)
        assertEquals(false, floors()?.scanEventsUnread)
        isFailing = true
        assertTrue(sut.runOwedScan())
        assertFalse(sut.facts().scanOwed)
        assertEquals(true, floors()?.scanEventsUnread)

        // The app died: the same files, nothing in memory
        sut = service()
        sut.open(0)
        facts.clear()
        assertFailsWith<IOException> { sut.drainEvents() }
        assertEquals(listOf(true), facts.map { it.isScanOwed })
        assertEquals(true, floors()?.scanEventsUnread)

        isFailing = false
        sut.drainEvents()
        assertEquals(false, floors()?.scanEventsUnread)
        facts.clear()
        sut.drainEvents()
        assertEquals(listOf(false), facts.map { it.isScanOwed })
    }

    @Test
    fun `a drain that began before a restore scan was recorded does not end the mark of the scan`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        val early = Hold()
        var isHeld = false
        var isFailing = false
        whenever(pump.drain(any(), any(), any())).doSuspendableAnswer {
            if (isHeld) {
                isHeld = false
                early.pass()
            } else if (isFailing) {
                throw IOException("database")
            }
            OnchainEventDrainResult()
        }
        sut.wipeForSeed(0, isRestored = true)
        sut.open(0)
        isHeld = true
        isFailing = true
        val draining = async { sut.drainEvents() }
        early.reached.await()
        assertTrue(sut.runOwedScan())

        early.release()
        draining.await()

        assertEquals(true, floors()?.scanEventsUnread)
    }

    @Test
    fun `a drain of a wallet that was opened again goes on with no other wallet`() = test {
        val first = wallet()
        val second = wallet()
        stubOpen(first, second)
        sut.open(0)
        val afterRead = Hold()
        var isReopened = false
        stubReads(count = 5, afterRead = { if (it == 0 && !isReopened) afterRead.pass() })
        val draining = async { runCatching { sut.drainEvents() } }
        afterRead.reached.await()

        isReopened = true
        sut.stop()
        sut.open(0)
        afterRead.release()

        assertTrue(draining.await().exceptionOrNull() is OnchainWalletNotOpen)
        // One of the first wallet, and the five of the second one's open
        assertEquals(6, eventReads)
        verify(pump, times(1)).drain(eq(second), eq(0), any())
    }

    @Test
    fun `a wipe forgets the event failures before it deletes anything`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)
        openImported()
        var isStoreThere: Boolean? = null
        var floorsAtForget: OnchainWalletFloors? = null
        whenever(pump.forgetFailures(0, OnchainWalletService.TURN_LIMIT)).doSuspendableAnswer {
            isStoreThere = STORE_PATH in stores
            floorsAtForget = floors()
        }

        sut.wipe(0)

        assertEquals(true, isStoreThere)
        assertEquals(WIDEST_STOP_GAP, floorsAtForget?.requiredGap)
        assertFalse(STORE_PATH in stores)
        assertNull(floors())

        // The wallet that is made after the wipe starts with its own events
        clearInvocations(pump)
        sut.open(0)

        verify(pump).drain(eq(wallet), eq(0), any())
    }

    @Test
    fun `a corrupt store that is replaced forgets the event failures of the old one`() = test {
        givenUsedWallet()
        val wallet = wallet()
        stubOpen(OnchainWalletException.StoreCorrupt("unreadable"), wallet)

        sut.open(0)

        inOrder(core, pump) {
            verify(core).deleteStore(STORE_PATH)
            verify(pump).forgetFailures(0)
            verify(pump).drain(eq(wallet), eq(0), any())
        }
    }

    @Test
    fun `the first scan of a seed used before is followed by one look for unlisted activities`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)
        openImported()
        verify(pump, never()).hideUnlisted(any())

        syncAndScan()

        inOrder(wallet, pump) {
            verify(wallet).fullScan(WIDEST_STOP_GAP)
            verify(pump).hideUnlisted(wallet)
        }
        assertEquals(true, floorStore.load(0)?.unlistedHidden)

        syncAndScan()
        sut.runOwedScan()
        sut = service()
        sut.open(0)
        syncAndScan()

        verify(pump, times(1)).hideUnlisted(any())
    }

    @Test
    fun `a wallet that is really new takes no look for unlisted activities`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        syncAndScan()
        sut.runOwedScan()

        verify(pump, never()).hideUnlisted(any())
        assertEquals(false, floorStore.load(0)?.unlistedHidden)
    }

    @Test
    fun `a look that always fails holds back no scan and no address and causes no other scan`() = test {
        val wallet = wallet()
        stubOpen(wallet)
        var isFailing = true
        whenever { pump.hideUnlisted(any()) }.thenAnswer {
            if (isFailing) throw IOException("database")
            emptyList<String>()
        }
        openImported()

        syncAndScan()

        assertNull(owedGap())
        assertEquals("bcrt1q0", sut.newAddress().address)
        assertEquals(false, floorStore.load(0)?.unlistedHidden)

        syncAndScan()
        syncAndScan()

        assertEquals("bcrt1q0", sut.newAddress().address)
        verify(wallet, times(1)).fullScan(anyOrNull())
        // At the end of each sync and of the scan. The first sync ended before anything was scanned.
        verify(pump, times(3)).hideUnlisted(wallet)

        isFailing = false
        syncAndScan()

        assertEquals(true, floorStore.load(0)?.unlistedHidden)
        verify(wallet, times(1)).fullScan(anyOrNull())
    }

    @Test
    fun `a sync beside the look for unlisted activities ends with it and takes no second one`() = test {
        val wallet = wallet()
        val looking = Hold()
        whenever(pump.hideUnlisted(any())).doSuspendableAnswer {
            looking.pass()
            emptyList()
        }
        stubOpen(wallet)
        openImported()
        val scan = async { sut.runOwedScan() }
        looking.reached.await()
        val sync = async { sut.sync() }

        looking.release()
        scan.await()
        sync.await()
        syncAndScan()
        verify(pump, times(1)).hideUnlisted(any())
    }

    @Test
    fun `the look waits while an account owes a scan`() = test {
        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        val wallet = wallet(both)
        whenever(wallet.fullScan(WIDEST_STOP_GAP))
            .thenReturn(fullScanResult())
            .thenReturn(fullScanResult(both.map { OnchainWalletAccount(it, 0u) }))
        stubOpen(wallet)
        openImported()

        syncAndScan()

        // The account the scan left out waits for the next one
        verify(wallet, times(1)).fullScan(WIDEST_STOP_GAP)
        assertEquals(WIDEST_STOP_GAP, owedGap(TAPROOT))
        verify(pump, never()).hideUnlisted(any())

        syncAndScan()

        verify(wallet, times(2)).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap(TAPROOT))
        verify(pump).hideUnlisted(wallet)
    }

    @Test
    fun `the look waits while an account owes a sync`() = test {
        val wallet = wallet()
        val scanning = Hold()
        whenever(wallet.fullScan(WIDEST_STOP_GAP)).doSuspendableAnswer {
            scanning.pass()
            fullScanResult()
        }
        stubOpen(wallet)
        openImported()
        val scan = async { sut.runOwedScan() }
        scanning.reached.await()
        // Another phone's reservation comes in while the scan runs
        reserved = mapOf(AddressType.P2WPKH to 9u)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        scanning.release()
        scan.await()
        assertNull(owedGap())
        verify(pump, never()).hideUnlisted(any())

        sut.sync()

        verify(pump).hideUnlisted(wallet)
    }

    @Test
    fun `the look waits for the scan and not for an import whose server never answers`() = test {
        val wallet = changingWallet()
        stubOpen(wallet)
        whenever { reader.read(any(), any(), any(), anyOrNull()) }.thenAnswer { throw IOException("server") }
        createdMark.delete(0)
        sut.open(0)

        sut.sync()
        verify(pump, never()).hideUnlisted(any())

        sut.runOwedScan()

        verify(wallet).fullScan(WIDEST_STOP_GAP)
        // Without an answer each type that is off may have been used, and a payment of one is not listed before
        verify(pump, never()).hideUnlisted(any())
        assertTrue(sut.endTypeLook(assertNotNull(sut.typeLook()).types))
        verify(pump).hideUnlisted(wallet)
        // It is tried again all the same
        assertTrue(sut.facts().importOwed)
        assertTrue(sut.facts().completeOnce)
    }

    @Test
    fun `the look waits while a watch-only account on record is not loaded`() = test {
        stores += STORE_PATH
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true, requiredGap = 200u, scanned = setOf(SEGWIT.floorKey())),
        )
        whenever(watchOnlyAccountStore.load())
            .thenReturn(listOf(account("a", 1, XPUB_A, WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE)))
        // The wallet lists no account 1: it did not load
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)

        syncAndScan()

        assertNull(owedGap())
        verify(pump, never()).hideUnlisted(any())

        whenever(watchOnlyAccountStore.load()).thenReturn(emptyList())
        syncAndScan()

        verify(pump).hideUnlisted(wallet)
    }

    /** A wallet whose loaded types change with the calls, and whose scans cover them. */
    private suspend fun changingWallet(): OnchainWalletInterface = wallet().also { wallet ->
        val types = mutableListOf(OnchainAddressType.NATIVE_SEGWIT)
        whenever(wallet.listMonitoredAddressTypes()).thenAnswer { types.toList() }
        whenever(wallet.addAddressTypeToMonitor(any())).thenAnswer { types += it.getArgument<OnchainAddressType>(0) }
        whenever(wallet.removeAddressTypeFromMonitor(any())).thenAnswer {
            types -= it.getArgument<OnchainAddressType>(0)
        }
        whenever(wallet.fullScan(anyOrNull())).thenAnswer {
            fullScanResult(types.map { type -> OnchainWalletAccount(type, 0u) })
        }
        whenever(wallet.listTransactions()).thenReturn(emptyList())
        whenever(wallet.getBalanceForOnchainWalletAccount(any(), any())).thenReturn(OnchainAddressTypeBalance(0u, 0u))
    }

    /** An updated wallet: ldk-node handed out the first address of Taproot, which is off now. */
    private suspend fun openWithUsedTaproot() {
        openImported()
        floorStore.update(0) { it?.raise(TAPROOT, 0u) }
    }

    @Test
    fun `the first scan covers a used type that is off, and the type goes after the look`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openWithUsedTaproot()
        sut.sync()
        verify(wallet, never()).addAddressTypeToMonitor(any())
        assertTrue(sut.facts().scanOwed)
        assertNull(sut.typeLook())

        assertTrue(sut.runOwedScan())

        inOrder(wallet) {
            verify(wallet).addAddressTypeToMonitor(OnchainAddressType.TAPROOT)
            verify(wallet).fullScan(WIDEST_STOP_GAP)
        }
        verify(wallet, never()).addAddressTypeToMonitor(OnchainAddressType.LEGACY)
        assertEquals(setOf(AddressType.P2TR), sut.typeLook()?.types)
        // For everybody else the type is still off
        assertEquals(listOf(AddressType.P2WPKH), sut.monitoredAddressTypes())
        assertFalse(sut.facts().scanOwed)
        verify(pump, never()).hideUnlisted(any())

        assertTrue(sut.endTypeLook(setOf(AddressType.P2TR)))

        inOrder(pump, wallet) {
            verify(pump).hideUnlisted(wallet)
            verify(wallet).removeAddressTypeFromMonitor(OnchainAddressType.TAPROOT)
        }
        assertEquals(true, floorStore.load(0)?.offTypesLooked)
        assertNull(sut.typeLook())
        syncAndScan()
        verify(wallet, times(1)).fullScan(anyOrNull())
    }

    @Test
    fun `a type the look keeps stays loaded and is told after a restart too`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet, changingWallet())
        openWithUsedTaproot()
        syncAndScan()

        sut.addTypesToTell(setOf(AddressType.P2TR))
        assertEquals(emptySet(), sut.typesToTell())
        sut.addMonitoredAddressType(AddressType.P2TR)
        verify(wallet, times(1)).addAddressTypeToMonitor(any())
        assertTrue(sut.endTypeLook(emptySet()))

        verify(wallet, never()).removeAddressTypeFromMonitor(any())
        assertEquals(listOf(AddressType.P2WPKH, AddressType.P2TR), sut.monitoredAddressTypes())
        assertEquals(setOf(AddressType.P2TR), sut.typesToTell())

        sut = service()
        sut.open(0)
        assertEquals(setOf(AddressType.P2TR), sut.typesToTell())
        sut.toldTypes(setOf(AddressType.P2TR))
        assertEquals(emptySet(), sut.typesToTell())
    }

    @Test
    fun `a type the user turns on during the look is not taken away by it`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openWithUsedTaproot()
        syncAndScan()

        sut.addMonitoredAddressType(AddressType.P2TR)
        sut.removeMonitoredAddressType(AddressType.P2TR)
        assertEquals(listOf(AddressType.P2WPKH), sut.monitoredAddressTypes())
        sut.addMonitoredAddressType(AddressType.P2TR)
        assertTrue(sut.endTypeLook(setOf(AddressType.P2TR)))

        verify(wallet, never()).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `a look does not end while a type it would take away has coins`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openWithUsedTaproot()
        syncAndScan()
        whenever(wallet.getBalanceForOnchainWalletAccount(OnchainAddressType.TAPROOT, 0u))
            .thenReturn(OnchainAddressTypeBalance(5_000u, 5_000u))

        assertFalse(sut.endTypeLook(setOf(AddressType.P2TR)))

        verify(wallet, never()).removeAddressTypeFromMonitor(any())
        assertEquals(false, floorStore.load(0)?.offTypesLooked)
        assertNotNull(sut.typeLook())
    }

    @Test
    fun `no type is looked at that ldk-node never handed out an address of`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openImported()

        syncAndScan()

        verify(wallet, never()).addAddressTypeToMonitor(any())
        assertEquals(true, floorStore.load(0)?.offTypesLooked)
        verify(pump).hideUnlisted(wallet)
    }

    @Test
    fun `a type with an address reserved for a contact is looked at`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openImported()
        reserved = mapOf(AddressType.P2TR to 3u)

        syncAndScan()

        assertEquals(setOf(AddressType.P2TR), sut.typeLook()?.types)
    }

    @Test
    fun `every type that is off is looked at when the import has no answer`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        whenever(reader.read(any(), any(), any(), anyOrNull())).thenThrow(IllegalStateException("no server"))
        createdMark.delete(0)
        sut.open(0)

        syncAndScan()

        val all = setOf(AddressType.P2TR, AddressType.P2SH, AddressType.P2PKH)
        assertEquals(all, sut.typeLook()?.types)
    }

    @Test
    fun `a look the app died in is taken again with a sync and no second scan`() = test(LOOK_TIMEOUT) {
        val next = changingWallet()
        stubOpen(changingWallet(), next)
        openWithUsedTaproot()
        syncAndScan()
        assertNotNull(sut.typeLook())

        sut = service()
        sut.open(0)
        assertTrue(sut.facts().scanOwed)
        assertNull(sut.typeLook())
        syncAndScan()
        // Loaded, and a sync has to ask for what came since the scan
        assertFalse(sut.facts().scanOwed)
        assertTrue(sut.facts().syncOwed)
        assertNull(sut.typeLook())

        sut.sync()

        inOrder(next) {
            verify(next).addAddressTypeToMonitor(OnchainAddressType.TAPROOT)
            verify(next).sync()
        }
        verify(next, never()).fullScan(anyOrNull())
        assertEquals(setOf(AddressType.P2TR), sut.typeLook()?.types)
    }

    @Test
    fun `a type that fails at every start costs no scan of the others again`() = test(LOOK_TIMEOUT) {
        val wallets = List(2) { changingWallet() }
        stubOpen(wallets[0], wallets[1])
        openWithUsedTaproot()
        floorStore.update(0) { it?.raise(OnchainAccount(AddressType.P2PKH), 0u) }
        for (wallet in wallets) {
            doSuspendableAnswer { throw IOException("store") }.whenever(wallet)
                .addAddressTypeToMonitor(OnchainAddressType.TAPROOT)
        }
        sut.sync()
        repeat(3) { runCatching { sut.runOwedScan() } }
        assertTrue(sut.endTypeLook(setOf(AddressType.P2PKH)))
        verify(wallets[0], times(1)).fullScan(anyOrNull())

        sut = service()
        sut.open(0)
        sut.sync()
        repeat(3) { runCatching { sut.runOwedScan() } }
        sut.sync()

        verify(wallets[1], never()).fullScan(anyOrNull())
        assertEquals(setOf(AddressType.P2PKH), sut.typeLook()?.types)
        assertTrue(sut.endTypeLook(setOf(AddressType.P2PKH)))
        assertEquals(listOf(AddressType.P2WPKH), sut.monitoredAddressTypes())
        assertTrue(sut.isTypeLookOwed())
        verify(pump, never()).hideUnlisted(any())
    }

    @Test
    fun `the look waits for a scan that ends well and for its events`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openWithUsedTaproot()
        sut.sync()
        doSuspendableAnswer { throw IOException("server") }.whenever(wallet).fullScan(anyOrNull())
        assertFailsWith<IOException> { sut.runOwedScan() }
        assertNull(sut.typeLook())
        assertTrue(sut.facts().scanOwed)

        val both = listOf(OnchainAddressType.NATIVE_SEGWIT, OnchainAddressType.TAPROOT)
        doSuspendableAnswer { fullScanResult(both.map { OnchainWalletAccount(it, 0u) }) }
            .whenever(wallet).fullScan(anyOrNull())
        doSuspendableAnswer { throw IOException("database") }.whenever(pump).drain(any(), any(), any())
        assertTrue(sut.runOwedScan())
        assertNull(sut.typeLook())
        assertNull(sut.listedTransactions())

        doSuspendableAnswer { OnchainEventDrainResult() }.whenever(pump).drain(any(), any(), any())
        sut.sync()
        assertNotNull(sut.typeLook())
        assertEquals(emptyMap(), sut.listedTransactions())
    }

    @Test
    fun `a type that never loads leaves the look and the hiding to the next start`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        val next = changingWallet()
        stubOpen(wallet, next)
        openWithUsedTaproot()
        doSuspendableAnswer { throw IOException("store") }.whenever(wallet)
            .addAddressTypeToMonitor(OnchainAddressType.TAPROOT)

        sut.sync()
        // The types that are on get their scan all the same
        assertTrue(sut.runOwedScan())
        assertTrue(sut.facts().scanOwed)
        repeat(2) { assertFailsWith<IOException> { sut.runOwedScan() } }

        assertFalse(sut.facts().scanOwed)
        assertFalse(sut.runOwedScan())
        sut.sync()
        assertNull(sut.typeLook())
        assertTrue(sut.isTypeLookOwed())
        verify(wallet, times(1)).fullScan(anyOrNull())
        verify(wallet, times(3)).addAddressTypeToMonitor(any())
        verify(pump, never()).hideUnlisted(any())

        sut = service()
        sut.open(0)
        syncAndScan()
        assertEquals(setOf(AddressType.P2TR), sut.typeLook()?.types)
        verify(pump, never()).hideUnlisted(any())
        assertTrue(sut.endTypeLook(setOf(AddressType.P2TR)))
        verify(pump).hideUnlisted(next)
        assertFalse(sut.isTypeLookOwed())
    }

    @Test
    fun `the types that loaded are decided when another one never loads, and told once`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        val next = changingWallet()
        stubOpen(wallet, next)
        openWithUsedTaproot()
        floorStore.update(0) {
            it?.raise(OnchainAccount(AddressType.P2SH), 0u)?.raise(OnchainAccount(AddressType.P2PKH), 0u)
        }
        doSuspendableAnswer { throw IOException("store") }.whenever(wallet)
            .addAddressTypeToMonitor(OnchainAddressType.TAPROOT)
        whenever(wallet.getBalanceForOnchainWalletAccount(OnchainAddressType.NESTED_SEGWIT, 0u))
            .thenReturn(OnchainAddressTypeBalance(5_000u, 5_000u))
        sut.sync()
        repeat(3) { runCatching { sut.runOwedScan() } }

        assertEquals(setOf(AddressType.P2SH, AddressType.P2PKH), sut.typeLook()?.types)
        verify(wallet, times(1)).addAddressTypeToMonitor(OnchainAddressType.NESTED_SEGWIT)
        sut.addTypesToTell(setOf(AddressType.P2SH))
        assertEquals(emptySet(), sut.typesToTell())
        sut.addMonitoredAddressType(AddressType.P2SH)
        assertTrue(sut.endTypeLook(setOf(AddressType.P2PKH)))

        // The one with a coin is on and the empty one is off again, while the look at Taproot stays owed
        assertNull(sut.typeLook())
        assertTrue(sut.isTypeLookOwed())
        assertFalse(sut.facts().scanOwed)
        assertEquals(listOf(AddressType.P2WPKH, AddressType.P2SH), sut.monitoredAddressTypes())
        verify(wallet).removeAddressTypeFromMonitor(OnchainAddressType.LEGACY)
        verify(pump, never()).hideUnlisted(any())
        assertEquals(setOf(AddressType.P2SH), sut.typesToTell())
        sut.toldTypes(setOf(AddressType.P2SH))

        // The setting has Nested SegWit now. The empty one is loaded again, as only a loaded type is in the wallet's
        // list, and its payments must not be hidden as unlisted.
        val typesOn = listOf("nativeSegwit", "nestedSegwit")
        whenever(settingsStore.data)
            .thenReturn(flowOf(SettingsData(electrumServer = ELECTRUM_URL, addressTypesToMonitor = typesOn)))
        next.addAddressTypeToMonitor(OnchainAddressType.NESTED_SEGWIT)
        sut = service()
        sut.open(0)
        syncAndScan()
        assertEquals(setOf(AddressType.P2TR, AddressType.P2PKH), sut.typeLook()?.types)
        assertTrue(sut.endTypeLook(setOf(AddressType.P2TR, AddressType.P2PKH)))
        assertEquals(emptySet(), sut.typesToTell())
        assertFalse(sut.isTypeLookOwed())
        verify(pump).hideUnlisted(next)
    }

    @Test
    fun `a type that loads and cannot be revealed is unloaded when the look is given up`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openWithUsedTaproot()
        doSuspendableAnswer { throw IOException("store") }.whenever(wallet)
            .revealReceiveAddressesToAccount(eq(OnchainAddressType.TAPROOT), any(), any())

        sut.sync()
        repeat(3) { runCatching { sut.runOwedScan() } }

        verify(wallet).removeAddressTypeFromMonitor(OnchainAddressType.TAPROOT)
        assertFalse(sut.facts().scanOwed)
    }

    @Test
    fun `the wallet's list is not told while a sync runs`() = test(LOOK_TIMEOUT) {
        val wallet = changingWallet()
        stubOpen(wallet)
        openImported()
        sut.sync()
        assertNotNull(sut.listedTransactions())

        val syncing = Hold()
        doSuspendableAnswer {
            syncing.pass()
            fullScanResult(kind = OnchainSyncKind.INCREMENTAL)
        }.whenever(wallet).sync()
        val sync = async { sut.sync() }
        syncing.reached.await()
        assertNull(sut.listedTransactions())
        syncing.release()
        sync.await()
        assertNotNull(sut.listedTransactions())
    }

    @Test
    fun `a lost store owes the look at the types again`() {
        val looked = OnchainWalletFloors(requiredGap = 1_000u, offTypesLooked = true)
        assertFalse(looked.isTypeLookOwed())
        assertTrue(looked.withLostStore().isTypeLookOwed())
        assertFalse(OnchainWalletFloors().isTypeLookOwed())
    }

    @Test
    fun `the look waits while the watch-only accounts cannot be read`() = test {
        stores += STORE_PATH
        givenFloors(
            floors = OnchainWalletFloors(isStoreCreated = true, requiredGap = 200u, scanned = setOf(SEGWIT.floorKey())),
        )
        val wallet = wallet()
        stubOpen(wallet)
        sut.open(0)
        var isUnreadable = true
        whenever(watchOnlyAccountStore.load()).thenAnswer {
            if (isUnreadable) throw IOException("disk")
            emptyList<WatchOnlyAccountRecord>()
        }

        syncAndScan()

        verify(pump, never()).hideUnlisted(any())
        assertEquals("bcrt1q0", sut.newAddress().address)

        isUnreadable = false
        syncAndScan()

        verify(pump).hideUnlisted(wallet)
    }

    @Test
    fun `a store that is lost owes the look again after its scan`() = test {
        val wallet = wallet()
        stubOpen(wallet, wallet)
        openImported()
        syncAndScan()
        stores -= STORE_PATH
        sut = service()
        sut.open(0)

        assertEquals(false, floorStore.load(0)?.unlistedHidden)
        verify(pump, times(1)).hideUnlisted(any())

        syncAndScan()

        verify(pump, times(2)).hideUnlisted(wallet)
        assertEquals(true, floorStore.load(0)?.unlistedHidden)
    }

    // endregion

    // A required gap that bitkit-core refuses (it takes 1 to 1000) could never be paid: every sync would fail after its
    // ordinary part and no account would hand out an address
    @Test
    fun `a required gap in the record above what the wallet takes is scanned with the widest gap`() = test {
        stores += STORE_PATH
        givenFloors(floors = OnchainWalletFloors(isStoreCreated = true, requiredGap = 5_000u))
        val wallet = wallet()
        whenever(wallet.fullScan(5_000u)).thenAnswer { throw OnchainWalletException.InvalidInput("stop gap") }
        stubOpen(wallet)
        sut.open(0)

        syncAndScan()

        verify(wallet).fullScan(WIDEST_STOP_GAP)
        assertNull(owedGap())
    }
}
