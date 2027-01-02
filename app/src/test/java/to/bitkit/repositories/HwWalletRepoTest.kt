package to.bitkit.repositories

import com.synonym.bitkitcore.AccountAddresses
import com.synonym.bitkitcore.AccountInfoResult
import com.synonym.bitkitcore.AccountType
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.AddressInfo
import com.synonym.bitkitcore.CompletedTransaction
import com.synonym.bitkitcore.ComposeAccount
import com.synonym.bitkitcore.ComposeOutput
import com.synonym.bitkitcore.ComposeResult
import com.synonym.bitkitcore.EventListener
import com.synonym.bitkitcore.JadeTransportKind
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.TransactionDetail
import com.synonym.bitkitcore.TransactionDetails
import com.synonym.bitkitcore.TrezorAddressResponse
import com.synonym.bitkitcore.TrezorException
import com.synonym.bitkitcore.TrezorFeatures
import com.synonym.bitkitcore.TrezorSignedTx
import com.synonym.bitkitcore.WalletBalance
import com.synonym.bitkitcore.WatcherEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.HwWalletData
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PendingNameUpdate
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.KeychainError
import to.bitkit.env.Env
import to.bitkit.ext.contact
import to.bitkit.ext.create
import to.bitkit.ext.rawId
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.HwFundingAddressType
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwFundingTransaction
import to.bitkit.models.HwReceiveAddress
import to.bitkit.models.HwWalletReceivedTx
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.TransportType
import to.bitkit.models.WalletScope
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toTrezorCoinType
import to.bitkit.services.TrezorWalletMode
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class HwWalletRepoTest : BaseUnitTest() {

    private companion object {
        const val HARDWARE_WALLET_ID = "hardware-wallet"
        const val HIDDEN_WALLET_ID = "hidden-wallet"
        const val JADE_WALLET_ID = "jade-wallet"
        val WATCHER_RECEIVE_ADDRESS = AddressInfo(
            address = "bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8",
            path = "m/84'/1'/0'/0/0",
            transfers = 0u,
        )
    }

    private val trezorRepo = mock<TrezorRepo>()
    private val jadeRepo = mock<JadeRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val activityTagsChanged = MutableStateFlow(0L)
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val hwWalletStore = mock<HwWalletStore>()
    private val settingsStore = mock<SettingsStore>()
    private val hwRetainedSendRepo = mock<HwRetainedSendRepo>()

    private lateinit var storeData: MutableStateFlow<HwWalletData>
    private lateinit var settingsData: MutableStateFlow<SettingsData>
    private lateinit var trezorState: MutableStateFlow<TrezorState>
    private lateinit var jadeState: MutableStateFlow<JadeRepoState>
    private lateinit var watcherEvents: MutableSharedFlow<Pair<String, WatcherEvent>>

    private val device = KnownDevice(
        id = "dev1",
        name = null,
        path = "ble:AA:BB",
        transportType = TransportType.BLUETOOTH,
        label = "Trezor",
        model = "Safe 5",
        lastConnectedAt = 0L,
        xpubs = mapOf("nativeSegwit" to "zpubNS"),
        walletId = HARDWARE_WALLET_ID,
    )

    private val jadeDevice = device.copy(
        id = "jade1",
        path = "ble:jade1",
        label = "Jade",
        model = "Jade",
        xpubs = mapOf("nativeSegwit" to "zpubJade"),
        walletId = JADE_WALLET_ID,
        vendor = HwWalletVendor.BLOCKSTREAM,
    )

    /** A passphrase wallet of the same physical device: same transport id, own keys and identity. */
    private val hiddenWallet = device.copy(
        xpubs = mapOf("nativeSegwit" to "zpubHidden"),
        walletId = HIDDEN_WALLET_ID,
        passphraseProtected = true,
    )

    @Before
    fun setUp() {
        storeData = MutableStateFlow(HwWalletData(knownDevices = listOf(device)))
        settingsData = MutableStateFlow(SettingsData())
        trezorState = MutableStateFlow(TrezorState())
        jadeState = MutableStateFlow(JadeRepoState())
        watcherEvents = MutableSharedFlow(extraBufferCapacity = 8)
        whenever(jadeRepo.state).thenReturn(jadeState)
        whenever { jadeRepo.scan(any()) }.thenReturn(Result.success(emptyList()))
        whenever(hwWalletStore.data).thenReturn(storeData)
        whenever { hwWalletStore.loadKnownDevices() }.thenAnswer { storeData.value.knownDevices }
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever(trezorRepo.state).thenReturn(trezorState)
        val eventSource = mock<EventListener>()
        whenever(trezorRepo.sourcedWatcherEvents).thenReturn(
            watcherEvents.map { (watcherId, event) -> SourcedWatcherEvent(watcherId, event, eventSource) }
        )
        whenever(trezorRepo.isCurrent(any())).thenReturn(true)
        whenever(trezorRepo.deriveWalletId(any())).thenAnswer { invocation ->
            val xpubs = invocation.getArgument<Map<String, String>>(0)
            "derived-${xpubs.values.sorted().joinToString()}"
        }
        whenever {
            activityRepo.persistHwSnapshot(
                any<String>(),
                any<List<Activity>>(),
                any<List<TransactionDetails>>(),
            )
        }.thenAnswer {
            it.getArgument<List<Activity>>(1)
        }
        whenever { activityRepo.getWalletIds() }.thenReturn(Result.success(emptySet()))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        whenever { activityRepo.getTagMetadataForWallet(any()) }.thenReturn(Result.success(emptyList()))
        whenever { activityRepo.getHardwareContacts() }.thenReturn(Result.success(emptyMap()))
        whenever(activityRepo.activityTagsChanged).thenReturn(activityTagsChanged)
        whenever { activityRepo.replaceHardwareContacts(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { preActivityMetadataRepo.upsertPreActivityMetadata(any()) }.thenReturn(Result.success(Unit))
        whenever { hwWalletStore.setPendingName(any(), anyOrNull()) }.thenReturn(Unit)
        whenever { hwRetainedSendRepo.abandon(any()) }.thenReturn(Result.success(Unit))
        whenever { hwRetainedSendRepo.markObserved(any(), any()) }.thenReturn(Result.success(Unit))
    }

    @Test
    fun `fresh exact hardware observation keeps original account across wallet changes`() = test {
        val txid = "ab".repeat(32)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        whenever(hwWalletStore.loadKnownDevices()).thenAnswer { storeData.value.knownDevices }
        whenever(
            trezorRepo.getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        )
            .doSuspendableAnswer {
                started.complete(Unit)
                finish.await()
                Result.success(
                    mock<TransactionDetail> {
                        on { this.txid }.thenReturn(txid)
                        on { sent }.thenReturn(1uL)
                    }
                )
            }
        val sut = createRepo()
        val result = async { sut.observeExactTransaction(HARDWARE_WALLET_ID, txid) }
        started.await()
        storeData.value = HwWalletData(knownDevices = listOf(hiddenWallet))
        finish.complete(Unit)
        assertTrue(result.await().getOrThrow())
        verify(trezorRepo).getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        verify(trezorRepo, never()).broadcastRawTx(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `hardware observation refuses outgoing transactions with other recipient terms`() = test {
        val txid = "ab".repeat(32)
        val address = "original-shop-address"
        val amount = 25000uL
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val detail = mock<TransactionDetail> {
            on { this.txid }.thenReturn(txid)
            on { sent }.thenReturn(26000uL)
            on { fee }.thenReturn(1000uL)
            on { feeRate }.thenReturn(2.0)
        }
        whenever(
            trezorRepo.getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        )
            .thenReturn(Result.success(detail))
        val sut = createRepo()
        listOf(
            emptyList(),
            listOf(com.synonym.bitkitcore.TxDetailOutput(amount, "script", "different-recipient", false)),
            listOf(com.synonym.bitkitcore.TxDetailOutput(amount - 1uL, "script", address, false)),
        ).forEach { outputs ->
            whenever(detail.outputs).thenReturn(outputs)
            assertFalse(sut.observeExactTransaction(HARDWARE_WALLET_ID, txid, address, amount).getOrThrow())
        }
        verify(activityRepo, never()).completeObservedHardwarePayment(any(), any(), any(), any(), any(), any())
        verify(trezorRepo, never()).broadcastRawTx(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `observed hardware Shop activity failure retries original transaction without broadcast`() = test {
        val txid = "ab".repeat(32)
        val address = "bcrt1-original-shop-address"
        val amount = 25000uL
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val detail = mock<TransactionDetail> {
            on { this.txid }.thenReturn(txid)
            on { sent }.thenReturn(26000uL)
            on { fee }.thenReturn(1000uL)
            on { feeRate }.thenReturn(2.0)
            on { outputs }.thenReturn(listOf(com.synonym.bitkitcore.TxDetailOutput(amount, "script", address, false)))
        }
        whenever(
            trezorRepo.getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        )
            .thenReturn(Result.success(detail))
        whenever(activityRepo.completeObservedHardwarePayment(HARDWARE_WALLET_ID, txid, address, amount, 1000uL, 2uL))
            .thenReturn(Result.failure(AppError("local write failed")))
            .thenReturn(Result.success(Unit))

        val sut = createRepo()
        assertTrue(sut.observeExactTransaction(HARDWARE_WALLET_ID, txid, address, amount).isFailure)
        assertTrue(sut.observeExactTransaction(HARDWARE_WALLET_ID, txid, address, amount).getOrThrow())
        verify(activityRepo, times(2))
            .completeObservedHardwarePayment(HARDWARE_WALLET_ID, txid, address, amount, 1000uL, 2uL)
        verify(trezorRepo, times(2))
            .getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        verify(trezorRepo, never()).broadcastRawTx(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `fresh hardware observation rejects missing wallet mismatched txid and lookup errors`() = test {
        val txid = "ab".repeat(32)
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val mismatchedDetail = mock<TransactionDetail> { on { this.txid }.thenReturn("cd".repeat(32)) }
        whenever(
            trezorRepo.getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        )
            .thenReturn(Result.success(mismatchedDetail))
            .thenReturn(Result.failure(AppError("transaction not found")))
        val sut = createRepo()
        assertFalse(sut.observeExactTransaction(HARDWARE_WALLET_ID, txid).getOrThrow())
        assertTrue(sut.observeExactTransaction(HARDWARE_WALLET_ID, txid).isFailure)
        assertTrue(sut.observeExactTransaction(HIDDEN_WALLET_ID, txid).isFailure)
        verify(
            trezorRepo,
            times(2)
        ).getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        verify(trezorRepo, never()).broadcastRawTx(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `fresh hardware observation rejects exact inbound transaction`() = test {
        val txid = "ab".repeat(32)
        val incoming = mock<TransactionDetail> {
            on { this.txid }.thenReturn(txid)
            on { sent }.thenReturn(0uL)
        }
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.getTransactionDetail("zpubNS", txid, Env.network.toCoreNetwork(), AccountType.NATIVE_SEGWIT)
        )
            .thenReturn(Result.success(incoming))
        assertFalse(createRepo().observeExactTransaction(HARDWARE_WALLET_ID, txid).getOrThrow())
        verify(trezorRepo, never()).broadcastRawTx(any(), org.mockito.kotlin.anyOrNull())
    }

    private fun passphraseCapableFeatures(): TrezorFeatures =
        mock { on { passphraseProtection }.thenReturn(true) }

    private fun connectedJade(id: String = "jade1", walletId: String?) = ConnectedJadeDevice(
        id = id,
        path = "ble:$id",
        transport = JadeTransportKind.BLUETOOTH,
        versionInfo = mock(),
        walletId = walletId,
    )

    private fun createRepo(hwQrSigner: HwQrSigner = HwQrSigner()) = HwWalletRepo(
        trezorRepo = trezorRepo,
        jadeRepo = jadeRepo,
        activityRepo = activityRepo,
        preActivityMetadataRepo = preActivityMetadataRepo,
        hwWalletStore = hwWalletStore,
        settingsStore = settingsStore,
        hwRetainedSendRepo = hwRetainedSendRepo,
        hwQrSigner = hwQrSigner,
        ioDispatcher = testDispatcher,
    )

    @Test
    fun `lists a known device with zero balance before any watcher event`() = test {
        val sut = createRepo()

        val wallet = sut.wallets.value.single()
        assertEquals(HARDWARE_WALLET_ID, wallet.id)
        assertEquals(setOf("dev1"), wallet.deviceIds)
        assertEquals("Trezor", wallet.name)
        assertEquals(0uL, wallet.balanceSats)
        assertEquals(true, sut.walletsLoaded.value)
        assertEquals(0uL, sut.totalSats.value)
    }

    @Test
    fun `a jade added by qr code and over bluetooth lists as one wallet`() = test {
        val bluetooth = jadeDevice.copy(xpubs = mapOf("nativeSegwit" to "zpubJade", "taproot" to "xpubJadeTr"))
        val qr = jadeDevice.copy(
            id = "jade:qr:e3ebcc79",
            path = "jade:qr:e3ebcc79",
            transportType = TransportType.QR,
            label = null,
            model = null,
            lastConnectedAt = 1L,
            masterFingerprint = "e3ebcc79",
        )
        storeData.value = HwWalletData(knownDevices = listOf(bluetooth, qr))

        val sut = createRepo()

        val wallet = sut.wallets.value.single()
        assertEquals(JADE_WALLET_ID, wallet.id)
        assertEquals(setOf("jade1", "jade:qr:e3ebcc79"), wallet.deviceIds)
        assertEquals(TransportType.BLUETOOTH, wallet.transportType)
        assertEquals(false, sut.isQrWallet(JADE_WALLET_ID))
    }

    @Test
    fun `an empty balance counts as loaded only once its watcher reports`() = test {
        val sut = createRepo()
        assertEquals(false, sut.wallets.value.single().isBalanceLoaded)

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 0uL),
                activities = emptyList(),
                transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 850_000u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val wallet = sut.wallets.value.single()
        assertEquals(true, wallet.isBalanceLoaded)
        assertEquals(0uL, wallet.balanceSats)
    }

    @Test
    fun `does not expose known devices before xpubs are captured`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(xpubs = emptyMap())))

        val sut = createRepo()

        assertEquals(emptyList(), sut.wallets.value)
    }

    @Test
    fun `uses vendor-prefixed model as name when device label is missing`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(label = null, model = "Safe 7")))

        val sut = createRepo()

        assertEquals("Trezor Safe 7", sut.wallets.value.single().name)
    }

    @Test
    fun `uses vendor-prefixed model as name when device label is the factory default`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(label = "Safe 7", model = "Safe 7")))

        val sut = createRepo()

        assertEquals("Trezor Safe 7", sut.wallets.value.single().name)
    }

    @Test
    fun `transactions changed event sets device balance and maps activity`() = test {
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 10_562_411uL),
                activities = listOf(watcherActivity(amount = 10_562_411uL)),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 850_000u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val wallet = sut.wallets.value.single()
        assertEquals(10_562_411uL, wallet.balanceSats)
        assertEquals(10_562_411uL, sut.totalSats.value)
        assertEquals(1, wallet.activities.size)
        assertEquals(1, sut.activities.value.size)
        assertEquals(Activity.Onchain::class, wallet.activities.single()::class)
        verify(activityRepo).persistHwSnapshot(
            walletId = HARDWARE_WALLET_ID,
            activities = wallet.activities,
            transactionDetails = emptyList(),
        )
    }

    @Test
    fun `unchanged watcher snapshot reuses the persisted activity`() = test {
        val sourceActivity = watcherActivity(amount = 100uL)
        val persistedActivity = Activity.Onchain(
            sourceActivity.v1.copy(isTransfer = true),
        )
        val event = transactionsChanged(
            total = 100uL,
            activities = listOf(sourceActivity),
        )
        whenever {
            activityRepo.persistHwSnapshot(
                HARDWARE_WALLET_ID,
                event.activities,
                event.transactionDetails,
            )
        }.thenReturn(Result.success(listOf(persistedActivity)))
        val sut = createRepo()

        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)
        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)

        assertTrue((sut.activities.value.single() as Activity.Onchain).v1.isTransfer)
        verify(activityRepo).persistHwSnapshot(
            walletId = HARDWARE_WALLET_ID,
            activities = event.activities,
            transactionDetails = event.transactionDetails,
        )
    }

    @Test
    fun `a contact set or removed on a payment shows in the wallet's list at once`() = test {
        val event = transactionsChanged(
            total = 100uL,
            activities = listOf(watcherActivity(amount = 60uL), watcherActivity(amount = 40uL, txid = "t2")),
        )
        val sut = createRepo()
        fun contacts() = sut.wallets.value.single().activities.associate { it.rawId() to it.contact() }
        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)
        assertEquals(mapOf("t1" to null, "t2" to null), contacts())

        whenever(activityRepo.getHardwareContacts())
            .thenReturn(Result.success(mapOf(scopedActivityId(HARDWARE_WALLET_ID, "t1") to "alice")))
        activityTagsChanged.update { it + 1 }
        assertEquals(mapOf("t1" to "alice", "t2" to null), contacts())

        // The same snapshot again shows what was kept of it.
        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)
        assertEquals(mapOf("t1" to "alice", "t2" to null), contacts())

        whenever(activityRepo.getHardwareContacts()).thenReturn(Result.failure(AppError("Core is busy")))
        activityTagsChanged.update { it + 1 }
        assertEquals(mapOf("t1" to "alice", "t2" to null), contacts())

        whenever(activityRepo.getHardwareContacts()).thenReturn(Result.success(emptyMap()))
        activityTagsChanged.update { it + 1 }
        assertEquals(mapOf("t1" to null, "t2" to null), contacts())
    }

    @Test
    fun `a watcher event from a replaced watcher is dropped under the watcher lock`() = test {
        val event = transactionsChanged(total = 0uL)
        whenever(trezorRepo.isCurrent(any())).thenReturn(false)
        val sut = createRepo()

        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)

        verify(activityRepo, never()).persistHwSnapshot(any(), any(), any())
        assertTrue(sut.activities.value.isEmpty())
    }

    @Test
    fun `unchanged watcher snapshot reevaluates a retained pending send`() = test {
        val retainedPendingSend = watcherActivity(
            amount = 100uL,
            txType = PaymentType.SENT,
            blockHeight = null,
            confirmations = 0u,
        )
        val event = transactionsChanged(total = 0uL)
        whenever {
            activityRepo.persistHwSnapshot(
                HARDWARE_WALLET_ID,
                event.activities,
                event.transactionDetails,
            )
        }.thenReturn(
            Result.success(listOf(retainedPendingSend)),
            Result.success(emptyList()),
        )
        val sut = createRepo()

        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)
        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)

        assertTrue(sut.activities.value.isEmpty())
        verify(activityRepo, times(2)).persistHwSnapshot(
            walletId = HARDWARE_WALLET_ID,
            activities = event.activities,
            transactionDetails = event.transactionDetails,
        )
    }

    @Test
    fun `pending timestamp changes reuse snapshot until confirmation`() = test {
        val pendingActivity = watcherActivity(
            amount = 100uL,
            blockHeight = null,
            timestamp = 1_700_000_000uL,
            confirmations = 0u,
        )
        val pending = transactionsChanged(
            total = 100uL,
            activities = listOf(pendingActivity),
        )
        val refreshedPending = pending.copy(
            activities = listOf(
                Activity.Onchain(pendingActivity.v1.copy(timestamp = 1_700_000_001uL))
            ),
        )
        val confirmed = refreshedPending.copy(
            activities = listOf(
                Activity.Onchain(pendingActivity.v1.copy(timestamp = 1_700_000_001uL, confirmed = true))
            ),
        )
        val sut = createRepo()

        watcherEvents.emit("hardware-wallet|nativeSegwit" to pending)
        watcherEvents.emit("hardware-wallet|nativeSegwit" to refreshedPending)
        watcherEvents.emit("hardware-wallet|nativeSegwit" to confirmed)

        assertTrue((sut.activities.value.single() as Activity.Onchain).v1.confirmed)
        verify(activityRepo, times(2)).persistHwSnapshot(
            eq(HARDWARE_WALLET_ID),
            any<List<Activity>>(),
            any<List<TransactionDetails>>(),
        )
    }

    @Test
    fun `events from inactive address-type watchers are ignored`() = test {
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        watcherEvents.emit(
            "hardware-wallet|taproot" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 50uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.TAPROOT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val wallet = sut.wallets.value.single()
        assertEquals(100uL, wallet.balanceSats)
        assertEquals(100uL, wallet.fundingBalanceSats)
        assertEquals(100uL, sut.totalSats.value)
    }

    @Test
    fun `merges activities in descending timestamp order`() = test {
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 200uL),
                activities = listOf(
                    watcherActivity(amount = 100uL, txid = "older", timestamp = 1_600_000_000uL),
                    watcherActivity(amount = 100uL, txid = "newer", timestamp = 1_800_000_000uL),
                ),
                transactionDetails = emptyList(),
                txCount = 2u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val activities = sut.wallets.value.single().activities
        assertEquals(2, activities.size)
        assertEquals("newer", (activities[0] as Activity.Onchain).v1.txId)
        assertEquals("older", (activities[1] as Activity.Onchain).v1.txId)
    }

    @Test
    fun `inactive address-type activity does not replace active watcher activity`() = test {
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = listOf(watcherActivity(amount = 100uL, txid = "shared")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        watcherEvents.emit(
            "hardware-wallet|taproot" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 50uL),
                activities = listOf(watcherActivity(amount = 50uL, txid = "shared")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.TAPROOT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val activity = sut.wallets.value.single().activities.single() as Activity.Onchain
        assertEquals(PaymentType.RECEIVED, activity.v1.txType)
        assertEquals(100uL, activity.v1.value)
        assertEquals(100uL, sut.wallets.value.single().balanceSats)
    }

    @Test
    fun `same tx id remains scoped across hardware wallets`() = test {
        val secondWalletId = "hardware-wallet-2"
        val secondDevice = device.copy(
            id = "dev2",
            path = "ble:CC:DD",
            lastConnectedAt = 1L,
            xpubs = mapOf("nativeSegwit" to "zpubNS2"),
            walletId = secondWalletId,
        )
        storeData.value = HwWalletData(knownDevices = listOf(device, secondDevice))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = listOf(watcherActivity(amount = 100uL, txid = "shared")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        watcherEvents.emit(
            "hardware-wallet-2|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 50uL),
                activities = listOf(
                    watcherActivity(amount = 50uL, txid = "shared", walletId = secondWalletId)
                ),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val activities = sut.activities.value.filterIsInstance<Activity.Onchain>()
        assertEquals(2, sut.wallets.value.size)
        assertEquals(2, activities.size)
        assertEquals(setOf(HARDWARE_WALLET_ID, secondWalletId), activities.map { it.v1.walletId }.toSet())
        assertEquals(setOf(100uL, 50uL), activities.map { it.v1.value }.toSet())
    }

    @Test
    fun `inactive sent activity does not change active watcher value or fee`() = test {
        val sut = createRepo()
        val fee = 1_000uL

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 0uL),
                activities = listOf(
                    watcherActivity(amount = 40_000uL, txid = "sent-shared", txType = PaymentType.SENT, fee = fee),
                ),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        watcherEvents.emit(
            "hardware-wallet|taproot" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 0uL),
                activities = listOf(
                    watcherActivity(amount = 20_000uL, txid = "sent-shared", txType = PaymentType.SENT, fee = fee),
                ),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.TAPROOT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val activity = sut.wallets.value.single().activities.single() as Activity.Onchain
        assertEquals(PaymentType.SENT, activity.v1.txType)
        assertEquals(40_000uL, activity.v1.value)
        assertEquals(fee, activity.v1.fee)
    }

    @Test
    fun `preserves activity timestamp across watcher refreshes`() = test {
        val sut = createRepo()
        val pendingActivity = watcherActivity(
            amount = 100uL,
            txid = "pending",
            blockHeight = null,
            timestamp = 1_800_000_000uL,
            confirmations = 0u,
        )

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = listOf(pendingActivity),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        val firstTimestamp = (sut.wallets.value.single().activities.single() as Activity.Onchain).v1.timestamp

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = listOf(pendingActivity),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 2u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        val refreshedTimestamp = (sut.wallets.value.single().activities.single() as Activity.Onchain).v1.timestamp

        assertEquals(1_800_000_000uL, firstTimestamp)
        assertEquals(firstTimestamp, refreshedTimestamp)
    }

    @Test
    fun `starts native segwit watcher regardless of monitored address types`() = test {
        storeData.value = HwWalletData(
            knownDevices = listOf(
                device.copy(
                    xpubs = mapOf(
                        "nativeSegwit" to "zpubNS",
                        "taproot" to "zpubTR",
                        "legacy" to "xpubLG",
                    )
                )
            )
        )
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot"))
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        createRepo()

        verifyStartWatcher("hardware-wallet|nativeSegwit")
        verifyNoStartWatcher("hardware-wallet|taproot")
        verifyNoStartWatcher("hardware-wallet|legacy")
    }

    @Test
    fun `starts watchers on configured electrum server`() = test {
        val electrumServer = "ssl://custom.example:50002"
        settingsData.value = SettingsData(electrumServer = electrumServer)
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        createRepo()

        verify(trezorRepo).startWatcher(
            watcherId = eq("hardware-wallet|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = eq(electrumServer),
            walletId = any(),
        )
    }

    @Test
    fun `restarts active watchers when electrum server changes`() = test {
        val firstServer = "ssl://first.example:50002"
        val secondServer = "ssl://second.example:50002"
        settingsData.value = SettingsData(electrumServer = firstServer)
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever(trezorRepo.stopWatcher(any())).thenReturn(Result.success(Unit))

        createRepo()
        runCurrent()

        settingsData.value = settingsData.value.copy(electrumServer = secondServer)
        runCurrent()

        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(trezorRepo).startWatcher(
            watcherId = eq("hardware-wallet|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = eq(secondServer),
            walletId = any(),
        )
    }

    @Test
    fun `a wallet's watcher restarts on the key its device reported over a key read from a qr code`() = test {
        val scanned = device.copy(
            id = "qr",
            transportType = TransportType.QR,
            xpubs = mapOf("nativeSegwit" to "zpubScanned")
        )
        storeData.value = HwWalletData(knownDevices = listOf(scanned))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever(trezorRepo.stopWatcher(any())).thenReturn(Result.success(Unit))

        createRepo()
        runCurrent()
        storeData.value = HwWalletData(knownDevices = listOf(scanned, device))
        runCurrent()

        val order = inOrder(trezorRepo)
        order.verify(trezorRepo).startWatcher(
            watcherId = eq("hardware-wallet|nativeSegwit"),
            extendedKey = eq("zpubScanned"),
            network = any(),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = any(),
        )
        order.verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        order.verify(trezorRepo).startWatcher(
            watcherId = eq("hardware-wallet|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = any(),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = any(),
        )
    }

    @Test
    fun `moves the watcher to the new id when the wallet id changes`() = test {
        val derivedWalletId = "derived-zpubNS"
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(walletId = "legacy-wallet-id")))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever(trezorRepo.stopWatcher(any())).thenReturn(Result.success(Unit))

        createRepo()
        runCurrent()

        val order = inOrder(trezorRepo)
        order.verify(trezorRepo).startWatcher(
            watcherId = eq("legacy-wallet-id|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = eq("legacy-wallet-id"),
        )

        storeData.value = HwWalletData(knownDevices = listOf(device.copy(walletId = derivedWalletId)))
        runCurrent()

        // The watcher is keyed by wallet, so a new identity starts its own watcher and the
        // watcher of the id that no longer exists is stopped afterwards.
        order.verify(trezorRepo).startWatcher(
            watcherId = eq("$derivedWalletId|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = eq(derivedWalletId),
        )
        order.verify(trezorRepo).stopWatcher("legacy-wallet-id|nativeSegwit")
    }

    @Test
    fun `starts watchers with derived wallet id when store value is blank`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(walletId = "")))
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        createRepo()
        runCurrent()

        verify(trezorRepo).startWatcher(
            watcherId = eq("derived-zpubNS|nativeSegwit"),
            extendedKey = eq("zpubNS"),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = eq("derived-zpubNS"),
        )
    }

    @Test
    fun `retries watcher start after failure`() = test {
        wheneverStartWatcher().thenReturn(Result.failure(AppError("start failed")), Result.success(Unit))

        createRepo()

        verifyStartWatcher("hardware-wallet|nativeSegwit")

        advanceTimeBy(30.seconds)
        runCurrent()

        verify(trezorRepo, times(2)).startWatcher(
            eq("hardware-wallet|nativeSegwit"),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
        )
    }

    @Test
    fun `emits received tx only for new inbound transactions after the baseline sync`() = test {
        val sut = createRepo()
        val received = mutableListOf<HwWalletReceivedTx>()
        val job = launch { sut.receivedTxs.collect { received += it } }
        runCurrent()

        // Baseline: full history delivered on watcher start must not emit.
        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(
                total = 100uL,
                activities = listOf(watcherActivity(amount = 100uL)),
            ),
        )
        runCurrent()
        assertEquals(0, received.size)

        // New inbound tx after the baseline emits once.
        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(
                total = 150uL,
                activities = listOf(
                    watcherActivity(amount = 100uL),
                    watcherActivity(amount = 50uL, txid = "t2"),
                ),
            ),
        )
        runCurrent()
        assertEquals(listOf("t1", "t2"), sut.activities.value.map { (it as Activity.Onchain).v1.txId })
        verify(activityRepo, times(2)).persistHwSnapshot(
            walletId = eq(HARDWARE_WALLET_ID),
            activities = any(),
            transactionDetails = any(),
        )
        assertEquals(
            listOf(HwWalletReceivedTx(txid = "t2", sats = 50uL, walletId = HARDWARE_WALLET_ID)),
            received,
        )

        // Re-delivering the same set (e.g. confirmation update) must not emit again.
        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(
                total = 150uL,
                activities = listOf(
                    watcherActivity(amount = 100uL),
                    watcherActivity(amount = 50uL, txid = "t2"),
                ),
            ),
        )
        runCurrent()
        assertEquals(1, received.size)

        job.cancel()
    }

    @Test
    fun `persistence failure keeps activity live and retries the received event`() = test {
        val baseline = listOf(watcherActivity(amount = 100uL))
        val updated = baseline + watcherActivity(amount = 50uL, txid = "retry-receive")
        whenever {
            activityRepo.persistHwSnapshot(HARDWARE_WALLET_ID, baseline, emptyList())
        }.thenReturn(Result.success(baseline))
        whenever {
            activityRepo.persistHwSnapshot(HARDWARE_WALLET_ID, updated, emptyList())
        }.thenReturn(
            Result.failure(AppError("persist failed")),
            Result.success(updated),
        )
        val sut = createRepo()
        val received = mutableListOf<HwWalletReceivedTx>()
        val job = launch { sut.receivedTxs.collect { received += it } }
        runCurrent()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(100uL, baseline)
        )
        runCurrent()
        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(150uL, updated)
        )
        runCurrent()

        assertEquals(
            listOf("t1", "retry-receive"),
            sut.activities.value.filterIsInstance<Activity.Onchain>().map { it.v1.txId },
        )
        assertTrue(received.isEmpty())

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to transactionsChanged(150uL, updated)
        )
        runCurrent()

        assertEquals(
            listOf(
                HwWalletReceivedTx(
                    txid = "retry-receive",
                    sats = 50uL,
                    walletId = HARDWARE_WALLET_ID,
                )
            ),
            received,
        )
        job.cancel()
    }

    @Test
    fun `emits received tx once when multiple watchers report the same new tx`() = test {
        val sut = createRepo()
        val received = mutableListOf<HwWalletReceivedTx>()
        val job = launch { sut.receivedTxs.collect { received += it } }
        runCurrent()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 0uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        runCurrent()
        watcherEvents.emit(
            "hardware-wallet|taproot" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 0uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.TAPROOT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        runCurrent()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = listOf(watcherActivity(amount = 100uL, txid = "shared")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 2u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        runCurrent()
        watcherEvents.emit(
            "hardware-wallet|taproot" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 50uL),
                activities = listOf(watcherActivity(amount = 50uL, txid = "shared")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 2u,
                accountType = AccountType.TAPROOT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        runCurrent()

        assertEquals(
            listOf(HwWalletReceivedTx(txid = "shared", sats = 100uL, walletId = HARDWARE_WALLET_ID)),
            received,
        )
        job.cancel()
    }

    @Test
    fun `does not emit received tx for new outbound transactions`() = test {
        val sut = createRepo()
        val received = mutableListOf<HwWalletReceivedTx>()
        val job = launch { sut.receivedTxs.collect { received += it } }

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 40uL),
                activities = listOf(
                    watcherActivity(amount = 60uL, txid = "t3", txType = PaymentType.SENT),
                ),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 2u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        assertEquals(0, received.size)
        job.cancel()
    }

    @Test
    fun `shows one wallet without double counting when paired over bluetooth and usb`() = test {
        val bleEntry = device.copy(id = "ble1", lastConnectedAt = 1L, xpubs = mapOf("nativeSegwit" to "zpubNS"))
        val usbEntry = bleEntry.copy(id = "usb1", transportType = TransportType.USB, lastConnectedAt = 2L)
        storeData.value = HwWalletData(knownDevices = listOf(bleEntry, usbEntry))
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        val sut = createRepo()

        // Both transport entries share one identity, so they resolve to a single wallet watcher.
        verify(trezorRepo).startWatcher(
            eq("hardware-wallet|nativeSegwit"),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
        )
        verify(trezorRepo, times(1)).startWatcher(any(), any(), any(), any(), anyOrNull(), any(), any())

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 421_900uL),
                activities = listOf(watcherActivity(amount = 421_900uL)),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        val wallet = sut.wallets.value.single()
        assertEquals(421_900uL, wallet.balanceSats)
        assertEquals(421_900uL, wallet.fundingBalanceSats)
        assertEquals(421_900uL, sut.totalSats.value)
        assertEquals(1, wallet.activities.size)
        assertEquals(setOf("ble1", "usb1"), wallet.deviceIds)
        assertEquals(TransportType.USB, wallet.transportType)
    }

    @Test
    fun `same seed on trezor and jade remains two vendor wallets`() = test {
        val jade = device.copy(
            id = "jade1",
            path = "ble:jade1",
            model = "Jade",
            walletId = "jade-wallet",
            vendor = HwWalletVendor.BLOCKSTREAM,
        )
        storeData.value = HwWalletData(knownDevices = listOf(device, jade))
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        val sut = createRepo()

        assertEquals(setOf(HARDWARE_WALLET_ID, "jade-wallet"), sut.wallets.value.map { it.id }.toSet())
        assertEquals(
            setOf(HwWalletVendor.TREZOR, HwWalletVendor.BLOCKSTREAM),
            sut.wallets.value.map { it.vendor }.toSet()
        )
    }

    @Test
    fun `connected entry wins identity for a wallet paired over both transports`() = test {
        val bleEntry = device.copy(id = "ble1", lastConnectedAt = 2L, xpubs = mapOf("nativeSegwit" to "zpubNS"))
        val usbEntry = bleEntry.copy(id = "usb1", transportType = TransportType.USB, lastConnectedAt = 1L)
        storeData.value = HwWalletData(knownDevices = listOf(bleEntry, usbEntry))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "usb1", features = mock()),
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        val sut = createRepo()

        val wallet = sut.wallets.value.single()
        assertEquals(HARDWARE_WALLET_ID, wallet.id)
        assertEquals(setOf("ble1", "usb1"), wallet.deviceIds)
        assertEquals(TransportType.USB, wallet.transportType)
        assertEquals(true, wallet.isConnected)
    }

    @Test
    fun `lists a passphrase wallet as its own tile on the same device`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device, hiddenWallet))
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        val sut = createRepo()

        val wallets = sut.wallets.value
        assertEquals(listOf(HARDWARE_WALLET_ID, HIDDEN_WALLET_ID), wallets.map { it.id })
        assertEquals(listOf(false, true), wallets.map { it.passphraseProtected })
        assertEquals(listOf(setOf("dev1"), setOf("dev1")), wallets.map { it.deviceIds })
        verifyStartWatcher("$HARDWARE_WALLET_ID|nativeSegwit")
        verifyStartWatcher("$HIDDEN_WALLET_ID|nativeSegwit")
    }

    @Test
    fun `counts the balance of each identity on the device separately`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device, hiddenWallet))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        val sut = createRepo()

        watcherEvents.emit(
            "$HARDWARE_WALLET_ID|nativeSegwit" to transactionsChanged(total = 100uL),
        )
        watcherEvents.emit(
            "$HIDDEN_WALLET_ID|nativeSegwit" to transactionsChanged(total = 40uL),
        )

        assertEquals(listOf(100uL, 40uL), sut.wallets.value.map { it.balanceSats })
        assertEquals(140uL, sut.totalSats.value)
    }

    @Test
    fun `marks only the identity holding the session as connected`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        val sut = createRepo()

        assertEquals(listOf(false, true), sut.wallets.value.map { it.isConnected })
    }

    @Test
    fun `removeDevice reports failure when no entry tracks the wallet`() = test {
        // Nothing to forget must not read as a successful removal: the post-condition below holds
        // trivially on an empty set, so the caller would show the wallet as gone while it stays.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.removeDevice("unknown-wallet")

        assertTrue(result.isFailure)
        verify(trezorRepo, never()).forgetDevice(any(), anyOrNull(), anyOrNull())
        verify(activityRepo, never()).deleteForWallet("unknown-wallet")
    }

    @Test
    fun `removeDevice forgets only the requested identity of the device`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device, hiddenWallet))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet), listOf(device))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        val result = sut.removeDevice(HIDDEN_WALLET_ID)

        assertTrue(result.isSuccess)
        verify(trezorRepo).forgetDevice(eq("dev1"), eq("zpubHidden"), anyOrNull())
        verify(trezorRepo).stopWatcher("$HIDDEN_WALLET_ID|nativeSegwit")
        verify(trezorRepo, never()).stopWatcher("$HARDWARE_WALLET_ID|nativeSegwit")
        verify(activityRepo).deleteForWallet(HIDDEN_WALLET_ID)
        verify(activityRepo, never()).deleteForWallet(HARDWARE_WALLET_ID)
    }

    @Test
    fun `connectWithPassphrase opens the hidden wallet and returns its identity`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val features = passphraseCapableFeatures()
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "secret") }
            .thenReturn(Result.success(mock()))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = features, walletId = HIDDEN_WALLET_ID),
        )
        val sut = createRepo()

        val result = sut.connectWithPassphrase(deviceId = "dev1", passphrase = "secret")

        assertEquals(HIDDEN_WALLET_ID, result.getOrThrow())
        verify(trezorRepo).setWalletMode(TrezorWalletMode.PASSPHRASE_HOST, "secret")
    }

    @Test
    fun `connectWithPassphrase reports a device that cannot open hidden wallets`() = test {
        // With passphrase protection off the device ignores the passphrase and reopens the standard
        // wallet, so the user would be told they already watch it instead of what is actually wrong.
        val features = mock<TrezorFeatures> { on { passphraseProtection }.thenReturn(false) }
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = features, walletId = HARDWARE_WALLET_ID),
        )
        val sut = createRepo()

        val result = sut.connectWithPassphrase(deviceId = "dev1", passphrase = "secret")

        assertTrue(result.exceptionOrNull() is HwPassphraseDisabledError)
        verify(trezorRepo, never()).setWalletMode(any(), any())
    }

    @Test
    fun `reconnectWithPassphrase reports an unreadable reopen instead of a wrong passphrase`() = test {
        // The session opened but its accounts could not be read, so nothing says the passphrase was
        // wrong; telling the user it opens a different wallet sends them to re-enter a right one.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "secret") }
            .thenAnswer {
                trezorState.value = TrezorState(
                    connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = null),
                )
                mock<TrezorFeatures>()
            }
        val sut = createRepo()

        val result = sut.reconnectWithPassphrase(HIDDEN_WALLET_ID, "secret")

        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull() is HwPassphraseMismatchError)
        verify(trezorRepo).disconnectStaleSession("dev1")
    }

    @Test
    fun `connectWithPassphrase reports a dropped session instead of disabled protection`() = test {
        // With no session there is nothing to ask about passphrase protection, and sending the user
        // to Trezor Suite to enable a setting they already have on helps nobody.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        trezorState.value = TrezorState(connected = null)
        val sut = createRepo()

        val result = sut.connectWithPassphrase(deviceId = "dev1", passphrase = "secret")

        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull() is HwPassphraseDisabledError)
        verify(trezorRepo, never()).setWalletMode(any(), any())
    }

    @Test
    fun `ensureConnected reports a reconnect failure when the standard wallet cannot be reopened`() = test {
        // Passphrase wallets return earlier, so this wallet has none to ask for; prompting leads to
        // a dead end where every entry is rejected as a mismatch.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        whenever { trezorRepo.setWalletMode(TrezorWalletMode.STANDARD, "") }.thenReturn(Result.success(mock()))
        val sut = createRepo()

        val result = sut.ensureConnected(HARDWARE_WALLET_ID)

        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull() is HwPassphraseRequiredError)
    }

    @Test
    fun `connectWithPassphrase reports a passphrase wallet that is already watched`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        val features = passphraseCapableFeatures()
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "secret") }
            .thenReturn(Result.success(mock()))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = features, walletId = HIDDEN_WALLET_ID),
        )
        val sut = createRepo()

        val result = sut.connectWithPassphrase(deviceId = "dev1", passphrase = "secret")

        assertTrue(result.exceptionOrNull() is HwPassphraseAlreadyAddedError)
    }

    @Test
    fun `ensureConnected reopens the standard wallet when a hidden identity holds the session`() = test {
        // A session on the same transport is not the same wallet: signing the standard wallet's
        // inputs on a hidden-seed session would derive the wrong keys.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        val reopenedFeatures = mock<TrezorFeatures>()
        val reopened = ConnectedTrezorDevice(id = "dev1", features = reopenedFeatures, walletId = HARDWARE_WALLET_ID)
        whenever { trezorRepo.setWalletMode(TrezorWalletMode.STANDARD, "") }.thenAnswer {
            trezorState.value = TrezorState(connected = reopened)
            reopenedFeatures
        }
        val sut = createRepo()

        val result = sut.ensureConnected(HARDWARE_WALLET_ID)

        assertTrue(result.isSuccess)
        verify(trezorRepo).setWalletMode(TrezorWalletMode.STANDARD, "")
    }

    @Test
    fun `ensureConnected demands the passphrase when the session resolves to no identity`() = test {
        // A session whose accounts could not be read reports no identity, and a hidden wallet is
        // only ever opened by proving one, so accepting it would sign on an unknown wallet.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = null),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        val sut = createRepo()

        val result = sut.ensureConnected(HIDDEN_WALLET_ID)

        assertTrue(result.exceptionOrNull() is HwPassphraseRequiredError)
    }

    @Test
    fun `ensureConnected accepts an unresolved session for the standard wallet`() = test {
        // Reopening the standard wallet proves nothing either, so demanding a passphrase here would
        // ask for one that does not exist.
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = null),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        val sut = createRepo()

        val result = sut.ensureConnected(HARDWARE_WALLET_ID)

        assertTrue(result.isSuccess, "err=${result.exceptionOrNull()}")
        verify(trezorRepo, never()).setWalletMode(any(), any())
    }

    @Test
    fun `signFunding refuses an unresolved session for a hidden wallet`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = null),
        )
        val sut = createRepo()

        val result = sut.signFunding(HIDDEN_WALLET_ID, funding)

        assertTrue(result.exceptionOrNull() is HwPassphraseRequiredError)
        verify(trezorRepo, never()).signTxFromPsbt(any(), anyOrNull())
    }

    @Test
    fun `ensureConnected demands the passphrase when another identity holds the session`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HARDWARE_WALLET_ID),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        val sut = createRepo()

        val result = sut.ensureConnected(HIDDEN_WALLET_ID)

        assertTrue(result.exceptionOrNull() is HwPassphraseRequiredError)
        verify(trezorRepo, never()).setWalletMode(any(), any())
    }

    @Test
    fun `ensureConnected reports a mismatch when the jade opened another paired wallet`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice))
        whenever(jadeRepo.ensureConnected("jade1", JADE_WALLET_ID))
            .thenReturn(Result.success(connectedJade(walletId = "other-jade-wallet")))
        val sut = createRepo()

        val result = sut.ensureConnected(JADE_WALLET_ID)

        assertTrue(result.exceptionOrNull() is HwWalletMismatchError)
    }

    @Test
    fun `signFunding refuses a session that belongs to another identity`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
        )
        val sut = createRepo()

        val result = sut.signFunding(HARDWARE_WALLET_ID, funding)

        assertTrue(result.exceptionOrNull() is HwPassphraseRequiredError)
        verify(trezorRepo, never()).signTxFromPsbt(any(), anyOrNull())
    }

    @Test
    fun `signFunding refuses a jade session that belongs to another wallet`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice))
        jadeState.value = JadeRepoState(connected = connectedJade(walletId = "other-jade-wallet"))
        val sut = createRepo()

        val result = sut.signFunding(JADE_WALLET_ID, funding)

        assertTrue(result.exceptionOrNull() is HwWalletMismatchError)
        verify(jadeRepo, never()).signPsbt(any())
    }

    @Test
    fun `signFunding refuses an unresolved jade session of another device`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice))
        jadeState.value = JadeRepoState(connected = connectedJade(id = "jade2", walletId = null))
        val sut = createRepo()

        val result = sut.signFunding(JADE_WALLET_ID, funding)

        assertTrue(result.exceptionOrNull() is HwWalletMismatchError)
        verify(jadeRepo, never()).signPsbt(any())
    }

    @Test
    fun `signFunding signs on the jade holding the requested wallet`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice))
        jadeState.value = JadeRepoState(connected = connectedJade(walletId = JADE_WALLET_ID))
        whenever { jadeRepo.signPsbt("psbt") }
            .thenReturn(Result.success(CompletedTransaction(serializedTx = "rawtx", txid = "txid")))
        val sut = createRepo()

        val result = sut.signFunding(JADE_WALLET_ID, funding)

        assertEquals("rawtx", result.getOrThrow().serializedTx)
        verify(jadeRepo).signPsbt("psbt")
    }

    @Test
    fun `signFunding checks a qr jade's scanned psbt against the composed one`() = test {
        val qrSigner = mock<HwQrSigner>()
        whenever { qrSigner.signPsbt("psbt") }.thenReturn("signedPsbt")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(qrJadeDevice))
        whenever { jadeRepo.finalizePsbt(originalPsbt = "psbt", signedPsbt = "signedPsbt") }
            .thenReturn(Result.success(CompletedTransaction(serializedTx = "rawtx", txid = "txid")))
        val sut = createRepo(hwQrSigner = qrSigner)

        val result = sut.signFunding(JADE_WALLET_ID, qrFunding)

        assertEquals("rawtx", result.getOrThrow().serializedTx)
        verify(jadeRepo, never()).signPsbt(any())
    }

    @Test
    fun `signFunding returns nothing to broadcast when a qr jade's scan is for another transaction`() = test {
        val qrSigner = mock<HwQrSigner>()
        whenever { qrSigner.signPsbt("psbt") }.thenReturn("otherSignedPsbt")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(qrJadeDevice))
        whenever { jadeRepo.finalizePsbt(originalPsbt = "psbt", signedPsbt = "otherSignedPsbt") }
            .thenReturn(Result.failure(IllegalArgumentException("different transaction")))
        val sut = createRepo(hwQrSigner = qrSigner)

        val result = sut.signFunding(JADE_WALLET_ID, qrFunding)

        assertTrue(result.exceptionOrNull() is HwQrSignError)
    }

    private val qrJadeDevice = jadeDevice.copy(
        id = "jade:qr:deadbeef",
        path = "jade:qr:deadbeef",
        transportType = TransportType.QR,
        masterFingerprint = "deadbeef",
    )

    private val qrFunding = HwFundingTransaction(
        psbt = "psbt",
        miningFeeSats = 1_250uL,
        feeRate = 2.0f,
        totalSpent = 26_250uL,
        satsPerVByte = 2uL,
    )

    @Test
    fun `activity finishing releases the jade connections`() = test {
        val sut = createRepo()

        sut.onActivityFinishing()

        verify(jadeRepo).releaseAllConnections()
    }

    @Test
    fun `needsPassphrase only while the hidden wallet is not the live session`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        val sut = createRepo()

        assertTrue(sut.needsPassphrase(HIDDEN_WALLET_ID))
        assertFalse(sut.needsPassphrase(HARDWARE_WALLET_ID))

        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
        )

        assertFalse(sut.needsPassphrase(HIDDEN_WALLET_ID))
    }

    @Test
    fun `reconnectWithPassphrase opens the wallet without a live session`() = test {
        // No session is live here, which is the normal state when the prompt appears: going
        // through the switch helper instead would fail with "No connected Trezor".
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "secret") }
            .thenAnswer {
                trezorState.value = TrezorState(
                    connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HIDDEN_WALLET_ID),
                )
                Result.success(mock<TrezorFeatures>())
            }
        val sut = createRepo()

        val result = sut.reconnectWithPassphrase(HIDDEN_WALLET_ID, "secret")

        assertTrue(result.isSuccess)
        verify(trezorRepo, never()).setWalletMode(any(), any())
        verify(trezorRepo, never()).disconnectStaleSession(any())
    }

    @Test
    fun `reconnectWithPassphrase drops the wallet a wrong passphrase opened and refuses to sign`() = test {
        val strayWallet = device.copy(
            xpubs = mapOf("nativeSegwit" to "zpubStray"),
            walletId = "stray-wallet",
            passphraseProtected = true,
        )
        var stored = listOf(device, hiddenWallet)
        whenever { hwWalletStore.loadKnownDevices() }.thenAnswer { stored }
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            stored = stored.filterNot { it.walletId == "stray-wallet" }
            Result.success(Unit)
        }
        // A wrong passphrase derives another wallet, which reading its accounts already stored.
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "wrong") }
            .thenAnswer {
                stored = stored + strayWallet
                trezorState.value = TrezorState(
                    connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = "stray-wallet"),
                )
                Result.success(mock<TrezorFeatures>())
            }
        val sut = createRepo()

        val result = sut.reconnectWithPassphrase(HIDDEN_WALLET_ID, "wrong")

        assertTrue(result.exceptionOrNull() is HwPassphraseMismatchError)
        verify(trezorRepo).forgetDevice(eq("dev1"), eq("zpubStray"), anyOrNull())
        verify(trezorRepo).disconnectStaleSession("dev1")
    }

    @Test
    fun `reconnectWithPassphrase keeps the backup data of the wallet a wrong passphrase opened`() = test {
        // The wallet is a real one the user owns, and storing it consumed the name restored for it,
        // so dropping it here would erase a backed up name a typo was never meant to touch.
        val strayWallet = device.copy(
            xpubs = mapOf("nativeSegwit" to "zpubStray"),
            walletId = "stray-wallet",
            customLabel = "Hidden Stash",
            passphraseProtected = true,
        )
        val strayTagMetadata = listOf(preActivityMetadata().copy(walletId = "stray-wallet"))
        var stored = listOf(device, hiddenWallet)
        whenever { hwWalletStore.loadKnownDevices() }.thenAnswer { stored }
        whenever { activityRepo.getTagMetadataForWallet("stray-wallet") }
            .thenReturn(Result.success(strayTagMetadata))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            stored = stored.filterNot { it.walletId == "stray-wallet" }
            Result.success(Unit)
        }
        whenever { trezorRepo.connectWithWalletMode("dev1", TrezorWalletMode.PASSPHRASE_HOST, "wrong") }
            .thenAnswer {
                stored = stored + strayWallet
                trezorState.value = TrezorState(
                    connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = "stray-wallet"),
                )
                Result.success(mock<TrezorFeatures>())
            }
        val sut = createRepo()

        val result = sut.reconnectWithPassphrase(HIDDEN_WALLET_ID, "wrong")

        assertTrue(result.exceptionOrNull() is HwPassphraseMismatchError)
        verify(trezorRepo).forgetDevice(any(), anyOrNull(), eq(PendingNameUpdate("stray-wallet", "Hidden Stash")))
        verify(preActivityMetadataRepo).upsertPreActivityMetadata(strayTagMetadata)
    }

    @Test
    fun `funding account resolves the requested identity on a shared device`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device, hiddenWallet))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, hiddenWallet))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        watcherEvents.emit(
            "$HIDDEN_WALLET_ID|nativeSegwit" to transactionsChanged(total = 40uL),
        )

        val account = sut.getFundingAccount(HIDDEN_WALLET_ID).getOrThrow()
        assertEquals("zpubHidden", account.xpub)
        assertEquals(40uL, account.balanceSats)
    }

    @Test
    fun `funding account takes the key the device reported over a key read from a qr code`() = test {
        val scanned = device.copy(
            id = "qr",
            transportType = TransportType.QR,
            xpubs = mapOf("nativeSegwit" to "zpubScanned"),
        )
        storeData.value = HwWalletData(knownDevices = listOf(scanned, device))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(scanned, device))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        val account = sut.getFundingAccount(HARDWARE_WALLET_ID).getOrThrow()

        assertEquals("zpubNS", account.xpub)
    }

    @Test
    fun `receive address uses synchronized watcher state without account scan`() = test {
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        watcherEvents.emit(
            "$HARDWARE_WALLET_ID|nativeSegwit" to transactionsChanged(total = 0uL),
        )
        runCurrent()

        val address = sut.getReceiveAddress(HARDWARE_WALLET_ID).getOrThrow()

        assertEquals(WATCHER_RECEIVE_ADDRESS.address, address.address)
        assertEquals(WATCHER_RECEIVE_ADDRESS.path, address.path)
        assertEquals(HwFundingAddressType.NATIVE_SEGWIT, address.addressType)
        verify(trezorRepo, never()).getAccountInfo(any(), any(), anyOrNull())
    }

    @Test
    fun `receive address falls back to the stored account xpub`() = test {
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever { trezorRepo.getAccountInfo(eq("zpubNS"), any(), eq(AccountType.NATIVE_SEGWIT)) }
            .thenReturn(
                Result.success(
                    AccountInfoResult(
                        account = ComposeAccount(
                            path = "m/84'/1'/0'",
                            addresses = AccountAddresses(
                                used = emptyList(),
                                unused = listOf(WATCHER_RECEIVE_ADDRESS),
                                change = emptyList(),
                            ),
                            utxo = emptyList(),
                        ),
                        balance = 0uL,
                        utxoCount = 0u,
                        accountType = AccountType.NATIVE_SEGWIT,
                        blockHeight = 1u,
                    )
                )
            )
        val sut = createRepo()
        runCurrent()

        val address = sut.getReceiveAddress(HARDWARE_WALLET_ID).getOrThrow()

        assertEquals(WATCHER_RECEIVE_ADDRESS.address, address.address)
        assertEquals(WATCHER_RECEIVE_ADDRESS.path, address.path)
        assertEquals(HwFundingAddressType.NATIVE_SEGWIT, address.addressType)
    }

    @Test
    fun `receive address verification rejects a device mismatch`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HARDWARE_WALLET_ID),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        whenever { trezorRepo.getAddress(any(), any(), any(), any()) }.thenReturn(
            Result.success(
                TrezorAddressResponse(
                    address = "bcrt1qdifferent",
                    path = WATCHER_RECEIVE_ADDRESS.path,
                )
            )
        )
        val sut = createRepo()

        val result = sut.verifyReceiveAddress(
            HARDWARE_WALLET_ID,
            HwReceiveAddress(
                address = WATCHER_RECEIVE_ADDRESS.address,
                path = WATCHER_RECEIVE_ADDRESS.path,
                addressType = HwFundingAddressType.NATIVE_SEGWIT,
            ),
        )

        assertTrue(result.exceptionOrNull() is HwReceiveAddressMismatchError)
    }

    @Test
    fun `receive address verification reconnects after a session failure`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HARDWARE_WALLET_ID),
        )
        whenever { trezorRepo.ensureConnected("dev1") }.thenReturn(Result.success(mock()))
        whenever { trezorRepo.getAddress(any(), any(), any(), any()) }.thenReturn(
            Result.failure(TrezorException.ProtocolException("THP decryption error: aead::Error")),
            Result.success(
                TrezorAddressResponse(
                    address = WATCHER_RECEIVE_ADDRESS.address,
                    path = WATCHER_RECEIVE_ADDRESS.path,
                )
            ),
        )
        whenever { trezorRepo.disconnectStaleSession("dev1") }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.verifyReceiveAddress(
            HARDWARE_WALLET_ID,
            HwReceiveAddress(
                address = WATCHER_RECEIVE_ADDRESS.address,
                path = WATCHER_RECEIVE_ADDRESS.path,
                addressType = HwFundingAddressType.NATIVE_SEGWIT,
            ),
        )

        assertTrue(result.isSuccess)
        inOrder(trezorRepo) {
            verify(trezorRepo).ensureConnected("dev1")
            verify(trezorRepo).getAddress(any(), any(), any(), any())
            verify(trezorRepo).disconnectStaleSession("dev1")
            verify(trezorRepo).ensureConnected("dev1")
            verify(trezorRepo).getAddress(any(), any(), any(), any())
        }
    }

    @Test
    fun `keeps a stale watcher until stopping it succeeds`() = test {
        storeData.value = HwWalletData(
            knownDevices = listOf(
                device.copy(xpubs = mapOf("nativeSegwit" to "zpubNS", "taproot" to "zpubTR")),
            )
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.failure(AppError("stop failed")))
        val sut = createRepo()
        runCurrent()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )
        runCurrent()

        // Dropping the native-segwit xpub stops the watcher; a failed stop keeps ghost balance visible.
        storeData.value = HwWalletData(
            knownDevices = listOf(device.copy(xpubs = mapOf("taproot" to "zpubTR"))),
        )
        runCurrent()
        assertEquals(100uL, sut.totalSats.value)

        // Stop succeeds on a later sync: the watcher data is finally dropped.
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        storeData.value = HwWalletData(
            knownDevices = listOf(
                device.copy(xpubs = mapOf("taproot" to "zpubTR"), lastConnectedAt = 2L),
            ),
        )
        runCurrent()
        assertEquals(0uL, sut.totalSats.value)
    }

    @Test
    fun `store removal deletes the hardware wallet activity scope`() = test {
        // Only a wallet with activities left behind is cleaned up, so it must have some to clean.
        whenever { activityRepo.getWalletIds() }.thenReturn(Result.success(setOf(HARDWARE_WALLET_ID)))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        createRepo()
        runCurrent()

        storeData.value = HwWalletData(knownDevices = emptyList())
        runCurrent()

        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(activityRepo).deleteForWallet(HARDWARE_WALLET_ID)
    }

    @Test
    fun `startup deletes persisted activity scopes without a known device`() = test {
        whenever { activityRepo.getWalletIds() }.thenReturn(
            Result.success(setOf(WalletScope.default, HARDWARE_WALLET_ID, "orphan-wallet"))
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        createRepo()
        runCurrent()

        verify(activityRepo).deleteForWallet("orphan-wallet")
        // The contacts a removal kept stay for when the wallet is added again.
        verify(activityRepo, never()).replaceHardwareContacts(any(), any())
        verify(activityRepo, never()).deleteForWallet(WalletScope.default)
        verify(activityRepo, never()).deleteForWallet(HARDWARE_WALLET_ID)
    }

    @Test
    fun `removing a wallet deletes its activities exactly once`() = test {
        // A second delete would run Core's cascade again and take the tag metadata the removal
        // deliberately kept. The interleaving that caused this in the field — the cleanup deciding from
        // a scope set read before it takes the lock — needs real concurrency and is covered by manual
        // QA; this pins the simpler invariant that the cleanup adds no delete of its own.
        var persisted = setOf(HARDWARE_WALLET_ID)
        whenever { activityRepo.getWalletIds() }.thenAnswer { Result.success(persisted) }
        whenever { activityRepo.deleteForWallet(any()) }.thenAnswer {
            persisted = emptySet()
            Result.success(Unit)
        }
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)
        storeData.value = HwWalletData(knownDevices = emptyList())
        runCurrent()

        assertTrue(result.isSuccess)
        verify(activityRepo, times(1)).deleteForWallet(HARDWARE_WALLET_ID)
    }

    @Test
    fun `setWiping passes the wipe to the Trezor prompts`() = test {
        val sut = createRepo()

        sut.setWiping(true)

        verify(trezorRepo).setWiping(true)
    }

    @Test
    fun `resetState fails when the Trezor reset keeps a credential, after resetting Jade`() = test {
        whenever(trezorRepo.resetState()).thenReturn(Result.failure(IllegalStateException("credential file kept")))
        val sut = createRepo()

        val result = sut.resetState()

        assertTrue(result.isFailure)
        verify(jadeRepo).resetState()
    }

    @Test
    fun `resetState clears store and stops active watchers`() = test {
        storeData.value = HwWalletData(
            knownDevices = listOf(device.copy(xpubs = mapOf("nativeSegwit" to "zpubNS")))
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 100uL),
                activities = emptyList(), transactionDetails = emptyList(),
                txCount = 0u,
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        sut.resetState()

        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(trezorRepo).resetState()
        assertEquals(0uL, sut.totalSats.value)
    }

    @Test
    fun `removeDevice stops the device watchers and forgets it`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertEquals(true, result.isSuccess)
        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(activityRepo).deleteForWallet(HARDWARE_WALLET_ID)
        verify(trezorRepo).forgetDevice(eq("dev1"), eq("zpubNS"), anyOrNull())
    }

    @Test
    fun `removeDevice releases the retained send after removal succeeds`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertTrue(result.isSuccess)
        verify(hwRetainedSendRepo).abandon(HARDWARE_WALLET_ID)
    }

    @Test
    fun `removeDevice succeeds when releasing the retained send fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever(hwRetainedSendRepo.abandon(HARDWARE_WALLET_ID))
            .thenReturn(Result.failure(KeychainError.FailedToLoad("retained")))
        val sut = createRepo()

        assertTrue(sut.removeDevice(HARDWARE_WALLET_ID).isSuccess)
    }

    @Test
    fun `a failed removeDevice keeps the retained send`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        assertTrue(sut.removeDevice("unknown-wallet").isFailure)

        verify(hwRetainedSendRepo, never()).abandon(any())
    }

    @Test
    fun `watcher event marks the retained send with the wallet's existing transactions only`() = test {
        val sut = createRepo()
        val removed = watcherActivity(amount = 1uL, txid = "removed").let {
            it.copy(v1 = it.v1.copy(doesExist = false))
        }
        val otherWallet = watcherActivity(amount = 1uL, txid = "other-wallet", walletId = HIDDEN_WALLET_ID)

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 1uL),
                activities = listOf(watcherActivity(amount = 1uL, txid = "seen"), removed, otherWallet),
                transactionDetails = emptyList(),
                txCount = 3u,
                blockHeight = 850_000u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        verify(hwRetainedSendRepo).markObserved(HARDWARE_WALLET_ID, listOf("seen"))
        verify(hwRetainedSendRepo, never()).release(any())
    }

    @Test
    fun `watcher event still persists when marking the retained send fails`() = test {
        whenever(hwRetainedSendRepo.markObserved(any(), any()))
            .thenReturn(Result.failure(KeychainError.FailedToLoad("retained")))
        val sut = createRepo()

        watcherEvents.emit(
            "hardware-wallet|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 1uL),
                activities = listOf(watcherActivity(amount = 1uL, txid = "seen")),
                transactionDetails = emptyList(),
                txCount = 1u,
                blockHeight = 850_000u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        assertEquals(1, sut.wallets.value.single().activities.size)
        verify(activityRepo).persistHwSnapshot(any<String>(), any<List<Activity>>(), any<List<TransactionDetails>>())
    }

    @Test
    fun `a failed retained send mark retries on the next unchanged watcher event`() = test {
        whenever(hwRetainedSendRepo.markObserved(any(), any())).thenReturn(
            Result.failure(KeychainError.FailedToLoad("retained")),
            Result.success(Unit),
        )
        createRepo()
        val event = WatcherEvent.TransactionsChanged(
            balance = walletBalance(total = 1uL),
            activities = listOf(watcherActivity(amount = 1uL, txid = "seen")),
            transactionDetails = emptyList(),
            txCount = 1u,
            blockHeight = 850_000u,
            accountType = AccountType.NATIVE_SEGWIT,
            nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
        )

        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)
        watcherEvents.emit("hardware-wallet|nativeSegwit" to event)

        verify(hwRetainedSendRepo, times(2)).markObserved(HARDWARE_WALLET_ID, listOf("seen"))
        verify(activityRepo).persistHwSnapshot(any<String>(), any<List<Activity>>(), any<List<TransactionDetails>>())
    }

    @Test
    fun `removeDevice keeping backup data rewrites the tag metadata after deleting the activities`() = test {
        val named = device.copy(customLabel = "Cold Storage")
        val tagMetadata = listOf(preActivityMetadata())
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(named), emptyList())
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.success(tagMetadata))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        // Core drops the wallet's tag metadata with its activities, so the rewrite must follow the delete.
        inOrder(activityRepo, preActivityMetadataRepo) {
            verify(activityRepo).deleteForWallet(HARDWARE_WALLET_ID)
            verify(preActivityMetadataRepo).upsertPreActivityMetadata(tagMetadata)
        }
    }

    @Test
    fun `removeDevice keeping backup data keeps the contacts of the wallet's payments before it deletes them`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        val kept = mapOf("$HARDWARE_WALLET_ID:row" to "pubkyalice")
        whenever { activityRepo.getHardwareContacts() }
            .thenReturn(Result.success(kept + ("trezor:other:row" to "pubkybob")))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        assertTrue(sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true).isSuccess)

        inOrder(activityRepo) {
            verify(activityRepo).replaceHardwareContacts(HARDWARE_WALLET_ID, kept)
            verify(activityRepo).deleteForWallet(HARDWARE_WALLET_ID)
        }
    }

    /**
     * A wired Jade connect queues the move of tags kept under the wallet's older id. A removal confirmed before
     * that move runs must still keep the moved tags, rather than read its rows first and have the delete wipe
     * the moved copy.
     */
    @Test
    fun `removeDevice keeping backup data keeps the tags a queued tag move brings`() = test {
        val kept = preActivityMetadata()
        val moved = preActivityMetadata().copy(paymentId = "legacy-txid", txId = "legacy-txid")
        var moveDone = false
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { jadeRepo.awaitTagMoves(HARDWARE_WALLET_ID) }.doSuspendableAnswer { moveDone = true }
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .doSuspendableAnswer { Result.success(if (moveDone) listOf(kept, moved) else listOf(kept)) }
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        verify(preActivityMetadataRepo).upsertPreActivityMetadata(listOf(kept, moved))
    }

    @Test
    fun `removeDevice keeping backup data reads again after a tag move queued during the read`() = test {
        val kept = preActivityMetadata()
        val moved = preActivityMetadata().copy(paymentId = "legacy-txid", txId = "legacy-txid")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever(jadeRepo.queuedTagMoves(HARDWARE_WALLET_ID)).thenReturn(0, 1, 1, 1)
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.success(listOf(kept)), Result.success(listOf(kept, moved)))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        verify(preActivityMetadataRepo).upsertPreActivityMetadata(listOf(kept, moved))
    }

    /** Without keeping data, a queued move lands before the delete, so its tags go with the wallet. */
    @Test
    fun `removeDevice without keeping data deletes after a queued tag move`() = test {
        val order = mutableListOf<String>()
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { jadeRepo.awaitTagMoves(HARDWARE_WALLET_ID) }.doSuspendableAnswer { order += "move" }
        whenever { activityRepo.deleteForWallet(HARDWARE_WALLET_ID) }.doSuspendableAnswer {
            order += "delete"
            Result.success(Unit)
        }
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isSuccess)
        assertEquals(listOf("move", "delete"), order)
    }

    @Test
    fun `removeDevice fails and keeps the jade paired when the older data cannot be deleted`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice))
        whenever(jadeRepo.olderWalletIds(jadeDevice.xpubs, JADE_WALLET_ID)).thenReturn(listOf("jade:all"))
        whenever { activityRepo.deleteForWallet(JADE_WALLET_ID) }.thenReturn(Result.success(Unit))
        whenever { activityRepo.deleteForWallet("jade:all") }.thenReturn(Result.failure(AppError("core unavailable")))
        val sut = createRepo()

        val result = sut.removeDevice(JADE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isFailure)
        verify(activityRepo, never()).deleteForWallet(JADE_WALLET_ID)
        verify(jadeRepo, never()).forgetDevice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `removeDevice succeeds when another write already removed a jade paired over both transports`() = test {
        val bleEntry = jadeDevice.copy(id = "ble1", transportType = TransportType.BLUETOOTH)
        val usbEntry = jadeDevice.copy(id = "usb1", transportType = TransportType.USB)
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(bleEntry, usbEntry), emptyList())
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        whenever { jadeRepo.forgetDevice(eq("ble1"), anyOrNull(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.failure(AppError("write failed")))
        whenever { jadeRepo.forgetDevice(eq("usb1"), anyOrNull(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(JADE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isSuccess, "err=${result.exceptionOrNull()}")
        verify(hwRetainedSendRepo).abandon(JADE_WALLET_ID)
    }

    @Test
    fun `removeDevice without keeping data drops what an older version kept under the jade's other ids`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice), emptyList())
        whenever(
            jadeRepo.olderWalletIds(jadeDevice.xpubs, JADE_WALLET_ID)
        ).thenReturn(listOf("jade:all", "jade:no-taproot"))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        whenever {
            jadeRepo.forgetDevice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(JADE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isSuccess)
        listOf("jade:all", "jade:no-taproot", JADE_WALLET_ID).forEach {
            verify(activityRepo).replaceHardwareContacts(it, emptyMap())
            verify(activityRepo).deleteForWallet(it)
        }
        verify(jadeRepo).forgetDevice(
            any(),
            walletKey = anyOrNull(),
            pendingName = anyOrNull(),
            droppedJadeWalletId = eq(JADE_WALLET_ID),
            droppedNameIds = eq(setOf("jade:all", "jade:no-taproot")),
        )
    }

    @Test
    fun `removeDevice keeping backup data leaves the jade's other ids alone`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice), emptyList())
        whenever(jadeRepo.olderWalletIds(jadeDevice.xpubs, JADE_WALLET_ID)).thenReturn(listOf("jade:all"))
        whenever { activityRepo.getTagMetadataForWallet(JADE_WALLET_ID) }.thenReturn(Result.success(emptyList()))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        whenever {
            jadeRepo.forgetDevice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(JADE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        verify(activityRepo, never()).deleteForWallet("jade:all")
        verify(jadeRepo).forgetDevice(
            any(),
            walletKey = anyOrNull(),
            pendingName = anyOrNull(),
            droppedJadeWalletId = isNull(),
            droppedNameIds = eq(emptySet()),
        )
    }

    @Test
    fun `removeDevice leaves an older id that a paired wallet holds`() = test {
        val other = jadeDevice.copy(id = "jade2", xpubs = mapOf("nativeSegwit" to "zpubOther"), walletId = "jade:all")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(jadeDevice, other), listOf(other))
        whenever(jadeRepo.olderWalletIds(jadeDevice.xpubs, JADE_WALLET_ID)).thenReturn(listOf("jade:all"))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        whenever {
            jadeRepo.forgetDevice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(JADE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isSuccess)
        verify(activityRepo, never()).deleteForWallet("jade:all")
        verify(jadeRepo).forgetDevice(
            any(),
            walletKey = anyOrNull(),
            pendingName = anyOrNull(),
            droppedJadeWalletId = anyOrNull(),
            droppedNameIds = eq(emptySet()),
        )
    }

    @Test
    fun `removeDevice keeping backup data reports unreadable data without touching the wallet`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.failure(AppError("core unavailable")))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        // Raised before anything is deleted, so the wallet survives and the user keeps the choice.
        assertTrue(result.exceptionOrNull() is HwBackupDataUnreadableError)
        verify(activityRepo, never()).deleteForWallet(any())
        verify(trezorRepo, never()).forgetDevice(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `removeDevice keeping backup data stores the wallet name before forgetting the device`() = test {
        val named = device.copy(customLabel = "Cold Storage")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(named), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        // Carried by the write that forgets the entry, so the store never publishes a device list
        // still holding this wallet, which would restart the watcher of the wallet being removed.
        verify(trezorRepo).forgetDevice(
            eq("dev1"),
            eq("zpubNS"),
            eq(PendingNameUpdate(HARDWARE_WALLET_ID, "Cold Storage")),
        )
    }

    @Test
    fun `removeDevice keeping backup data stores no name for a wallet that was never renamed`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        verify(trezorRepo).forgetDevice(any(), anyOrNull(), eq(PendingNameUpdate(HARDWARE_WALLET_ID, null)))
    }

    @Test
    fun `removeDevice keeping backup data keeps the tags of a wallet that was never renamed`() = test {
        // The name and the tags are kept independently: a wallet is far more likely to carry tags than
        // a name the user bothered to set, and having no name must not cost it its tags.
        val tagMetadata = listOf(preActivityMetadata())
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.success(tagMetadata))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        assertTrue(result.isSuccess)
        assertNull(device.customLabel)
        verify(preActivityMetadataRepo).upsertPreActivityMetadata(tagMetadata)
        verify(trezorRepo).forgetDevice(any(), anyOrNull(), eq(PendingNameUpdate(HARDWARE_WALLET_ID, null)))
    }

    @Test
    fun `removeDevice without keeping backup data drops the name and the tag metadata`() = test {
        val named = device.copy(customLabel = "Cold Storage")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(named), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = false)

        assertTrue(result.isSuccess)
        verify(trezorRepo).forgetDevice(any(), anyOrNull(), eq(PendingNameUpdate(HARDWARE_WALLET_ID, null)))
        verify(activityRepo, never()).getTagMetadataForWallet(any())
        verify(preActivityMetadataRepo, never()).upsertPreActivityMetadata(any())
    }

    @Test
    fun `removeDevice keeps nothing by default`() = test {
        val named = device.copy(customLabel = "Cold Storage")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(named), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertTrue(result.isSuccess)
        verify(trezorRepo).forgetDevice(any(), anyOrNull(), eq(PendingNameUpdate(HARDWARE_WALLET_ID, null)))
        verify(preActivityMetadataRepo, never()).upsertPreActivityMetadata(any())
    }

    @Test
    fun `removeDevice still removes the wallet when the tag metadata cannot be rewritten`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { activityRepo.getTagMetadataForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.success(listOf(preActivityMetadata())))
        whenever { preActivityMetadataRepo.upsertPreActivityMetadata(any()) }
            .thenReturn(Result.failure(AppError("core unavailable")))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID, keepBackupData = true)

        // The activities are already gone and the watchers stopped, so there is nothing to roll back to:
        // the tags are lost rather than the removal reported as failed.
        assertTrue(result.isSuccess)
        verify(trezorRepo).forgetDevice(eq("dev1"), eq("zpubNS"), anyOrNull())
    }

    @Test
    fun `removeDevice fails when forget reports credential cleanup failure despite the device being gone`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), emptyList())
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(Result.failure(AppError("clear failed")))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertEquals(true, result.isFailure)
        verify(trezorRepo).forgetDevice(eq("dev1"), eq("zpubNS"), anyOrNull())
    }

    @Test
    fun `removeDevice fails when one trezor entry's credential cleanup fails though another succeeds`() = test {
        val bleEntry = device.copy(id = "ble1")
        val usbEntry = device.copy(id = "usb1", transportType = TransportType.USB)
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(bleEntry, usbEntry), emptyList())
        whenever { trezorRepo.forgetDevice(eq("ble1"), anyOrNull(), anyOrNull()) }
            .thenReturn(Result.failure(AppError("clear failed")))
        whenever { trezorRepo.forgetDevice(eq("usb1"), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertTrue(result.isFailure)
    }

    @Test
    fun `removeDevice fails before forgetting when watcher stop fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.failure(AppError("stop failed")))
        val sut = createRepo()
        runCurrent()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertEquals(true, result.isFailure)
        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(trezorRepo, never()).forgetDevice(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `removeDevice keeps the device when scoped activity cleanup fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever { activityRepo.deleteForWallet(HARDWARE_WALLET_ID) }
            .thenReturn(Result.failure(AppError("delete failed")))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertTrue(result.isFailure)
        verify(activityRepo).deleteForWallet(HARDWARE_WALLET_ID)
        verify(trezorRepo, never()).forgetDevice(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `removeDevice forgets every entry of a device paired over both transports`() = test {
        val bleEntry = device.copy(id = "ble1", lastConnectedAt = 1L, xpubs = mapOf("nativeSegwit" to "zpubNS"))
        val usbEntry = bleEntry.copy(id = "usb1", transportType = TransportType.USB, lastConnectedAt = 2L)
        storeData.value = HwWalletData(knownDevices = listOf(bleEntry, usbEntry))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(bleEntry, usbEntry), emptyList())
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        sut.removeDevice(HARDWARE_WALLET_ID)

        verify(trezorRepo).stopWatcher("hardware-wallet|nativeSegwit")
        verify(trezorRepo).forgetDevice(eq("ble1"), eq("zpubNS"), anyOrNull())
        verify(trezorRepo).forgetDevice(eq("usb1"), eq("zpubNS"), anyOrNull())
    }

    @Test
    fun `removeDevice fails when the device is still present afterwards`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), listOf(device))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)

        assertEquals(true, result.isFailure)
    }

    @Test
    fun `removeDevice restarts watchers when removal verification fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device), listOf(device))
        wheneverStartWatcher().thenReturn(Result.success(Unit))
        whenever { trezorRepo.stopWatcher(any()) }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.forgetDevice(any(), anyOrNull(), anyOrNull()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        runCurrent()

        val result = sut.removeDevice(HARDWARE_WALLET_ID)
        runCurrent()

        assertEquals(true, result.isFailure)
        verify(trezorRepo, times(2)).startWatcher(
            watcherId = eq("hardware-wallet|nativeSegwit"),
            extendedKey = any(),
            network = any(),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = any(),
        )
    }

    @Test
    fun `forwards transport restored to the trezor repo`() = test {
        val sut = createRepo()

        sut.onTransportRestored(TransportType.USB)
        runCurrent()

        verify(trezorRepo).onTransportRestored(TransportType.USB)
    }

    @Test
    fun `usb attach for a vendor with nothing paired keeps the other vendor session`() = test {
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HARDWARE_WALLET_ID),
        )
        val sut = createRepo()

        sut.onTransportRestored(TransportType.USB, HwWalletVendor.BLOCKSTREAM)
        runCurrent()

        verify(trezorRepo, never()).disconnect()
        verify(trezorRepo, never()).cancelPairingCode()
        verify(jadeRepo, never()).onTransportRestored(any())
    }

    @Test
    fun `usb attach for a paired jade disconnects the trezor before reconnecting`() = test {
        val jade = device.copy(id = "jade1", vendor = HwWalletVendor.BLOCKSTREAM, transportType = TransportType.USB)
        storeData.value = HwWalletData(knownDevices = listOf(device, jade))
        trezorState.value = TrezorState(
            connected = ConnectedTrezorDevice(id = "dev1", features = mock(), walletId = HARDWARE_WALLET_ID),
        )
        whenever { trezorRepo.disconnect() }.thenReturn(Result.success(Unit))
        val sut = createRepo()

        sut.onTransportRestored(TransportType.USB, HwWalletVendor.BLOCKSTREAM)
        runCurrent()

        inOrder(trezorRepo, jadeRepo) {
            verify(trezorRepo).disconnect()
            verify(jadeRepo).onTransportRestored(TransportType.USB)
        }
    }

    @Test
    fun `forwards app foregrounded to the trezor repo`() = test {
        val sut = createRepo()

        sut.onAppForegrounded()
        runCurrent()

        verify(trezorRepo).onAppForegrounded()
    }

    @Test
    fun `foreground reconnect loads a saved jade before repository initialization`() = test {
        val jade = device.copy(vendor = HwWalletVendor.BLOCKSTREAM, label = "Jade")
        storeData.value = HwWalletData(knownDevices = listOf(jade))
        val sut = createRepo()

        sut.onAppForegrounded()
        runCurrent()

        verify(jadeRepo).onAppForegrounded()
        verify(trezorRepo, never()).onAppForegrounded()
    }

    @Test
    fun `foreground reconnect picks the most recently used saved bluetooth vendor`() = test {
        val jade = device.copy(vendor = HwWalletVendor.BLOCKSTREAM, lastConnectedAt = 20L)
        val newerUsb = device.copy(transportType = TransportType.USB, lastConnectedAt = 30L)
        storeData.value = HwWalletData(knownDevices = listOf(device, jade, newerUsb))
        val sut = createRepo()

        sut.onAppForegrounded()
        runCurrent()

        verify(jadeRepo).onAppForegrounded()
        verify(trezorRepo, never()).onAppForegrounded()
    }

    @Test
    fun `transport restore loads a saved jade before repository initialization`() = test {
        val jade = device.copy(vendor = HwWalletVendor.BLOCKSTREAM, transportType = TransportType.USB)
        storeData.value = HwWalletData(knownDevices = listOf(jade))
        val sut = createRepo()

        sut.onTransportRestored(TransportType.USB)
        runCurrent()

        verify(jadeRepo).onTransportRestored(TransportType.USB)
        verify(trezorRepo, never()).onTransportRestored(TransportType.USB)
    }

    @Test
    fun `foreground reconnect targets the currently connected jade`() = test {
        jadeState.value = JadeRepoState(
            connected = ConnectedJadeDevice(
                id = "jade1",
                path = "ble:jade1",
                transport = JadeTransportKind.BLUETOOTH,
                versionInfo = mock(),
            )
        )
        val sut = createRepo()

        sut.onAppForegrounded()
        runCurrent()

        verify(jadeRepo).onAppForegrounded()
        verify(trezorRepo, never()).onAppForegrounded()
    }

    @Test
    fun `warms up the transport entry of the requested wallet`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        sut.warmUpKnownDevice(HARDWARE_WALLET_ID)
        runCurrent()

        verify(trezorRepo).warmUpKnownDevice("dev1")
    }

    @Test
    fun `composeFundingTransaction returns composed fee data`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val composeResult = ComposeResult.Success(
            psbt = "psbt",
            fee = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
        )
        whenever(
            trezorRepo.composeTransaction(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
            )
        ).thenReturn(Result.success(listOf(composeResult)))
        val sut = createRepo()

        val result = sut.composeFundingTransaction(
            walletId = HARDWARE_WALLET_ID,
            address = "bc1qtest",
            sats = 25_000uL,
            satsPerVByte = 2uL,
        )

        assertEquals(true, result.isSuccess)
        assertEquals("psbt", result.getOrThrow().psbt)
        assertEquals(1_250uL, result.getOrThrow().miningFeeSats)
        assertEquals(26_250uL, result.getOrThrow().totalSpent)
        assertEquals(2uL, result.getOrThrow().satsPerVByte)
    }

    @Test
    fun `maxSpendableFunding subtracts the fee from a send-max compose`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.composeTransactionOffline(
                extendedKey = any(),
                outputs = eq(listOf(ComposeOutput.SendMax(address = "bc1qtest"))),
                feeRates = eq(listOf(2.0f)),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
                fingerprint = anyOrNull(),
            )
        ).thenReturn(
            Result.success(
                listOf(
                    ComposeResult.Success(
                        psbt = "psbt",
                        fee = 1_250uL,
                        feeRate = 2.0f,
                        totalSpent = 26_250uL,
                    )
                )
            )
        )
        val sut = createRepo()

        val result = sut.maxSpendableFunding(
            walletId = HARDWARE_WALLET_ID,
            address = "bc1qtest",
            satsPerVByte = 2uL,
        )

        assertEquals(25_000uL, result.getOrThrow())
    }

    @Test
    fun `only a payment the coins don't cover fails as one without the funds`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val errors = mapOf(
            "Insufficient funds: 11500 sat available of 11620 sat needed" to true,
            "Failed to sync wallet" to false,
        )
        for ((error, isInsufficient) in errors) {
            whenever(
                trezorRepo.composeTransactionOffline(
                    extendedKey = any(),
                    outputs = any(),
                    feeRates = any(),
                    network = any(),
                    accountType = anyOrNull(),
                    coinSelection = any(),
                    fingerprint = anyOrNull(),
                )
            ).thenReturn(Result.success(listOf(ComposeResult.Error(error))))
            val sut = createRepo()

            val failures = listOf(
                sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", sats = 10_000uL, satsPerVByte = 9uL),
                sut.maxSpendableFunding(HARDWARE_WALLET_ID, "bc1qtest", satsPerVByte = 9uL),
            ).map { it.exceptionOrNull() }

            assertEquals(List(2) { error }, failures.map { it?.message })
            assertEquals(List(2) { isInsufficient }, failures.map { it is HwInsufficientFundsError }, error)
        }
    }

    @Test
    fun `estimateFundingMiningFee composes the same payment once`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.composeTransactionOffline(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
                fingerprint = anyOrNull(),
            )
        ).thenReturn(
            Result.success(
                listOf(ComposeResult.Success(psbt = "psbt", fee = 1_250uL, feeRate = 2.0f, totalSpent = 26_250uL))
            )
        )
        val sut = createRepo()

        val first = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)
        val second = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)
        val otherRate = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 5uL)

        assertEquals(1_250uL, first.getOrThrow())
        assertEquals(1_250uL, second.getOrThrow())
        assertEquals(true, otherRate.isSuccess)
        verify(trezorRepo, times(2)).composeTransactionOffline(
            extendedKey = any(),
            outputs = any(),
            feeRates = any(),
            network = any(),
            accountType = anyOrNull(),
            coinSelection = any(),
            fingerprint = anyOrNull(),
        )
    }

    @Test
    fun `estimateFundingMiningFee composes again when coins change at the same balance`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.composeTransactionOffline(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
                fingerprint = anyOrNull(),
            )
        ).thenReturn(
            Result.success(
                listOf(ComposeResult.Success(psbt = "psbt", fee = 1_250uL, feeRate = 2.0f, totalSpent = 26_250uL))
            )
        )
        val sut = createRepo()
        suspend fun emitFunding(vararg txIds: String) = watcherEvents.emit(
            "$HARDWARE_WALLET_ID|nativeSegwit" to WatcherEvent.TransactionsChanged(
                balance = walletBalance(total = 50_000uL),
                activities = txIds.map { watcherActivity(amount = 1uL, txid = it) },
                transactionDetails = emptyList(),
                txCount = txIds.size.toUInt(),
                blockHeight = 1u,
                accountType = AccountType.NATIVE_SEGWIT,
                nextUnusedExternalAddress = WATCHER_RECEIVE_ADDRESS,
            )
        )

        emitFunding("a")
        runCurrent()
        sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)
        emitFunding("a")
        runCurrent()
        sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)
        emitFunding("a", "b", "c")
        runCurrent()
        sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)

        verify(trezorRepo, times(2)).composeTransactionOffline(
            extendedKey = any(),
            outputs = any(),
            feeRates = any(),
            network = any(),
            accountType = anyOrNull(),
            coinSelection = any(),
            fingerprint = anyOrNull(),
        )
    }

    @Test
    fun `estimateFundingMiningFee composes again after a failure`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.composeTransactionOffline(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
                fingerprint = anyOrNull(),
            )
        ).thenReturn(Result.failure(Exception("electrum unavailable")))
        val sut = createRepo()

        val first = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)
        val second = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)

        assertEquals(true, first.isFailure)
        assertEquals(true, second.isFailure)
        verify(trezorRepo, times(2)).composeTransactionOffline(
            extendedKey = any(),
            outputs = any(),
            feeRates = any(),
            network = any(),
            accountType = anyOrNull(),
            coinSelection = any(),
            fingerprint = anyOrNull(),
        )
    }

    @Test
    fun `estimateFundingMiningFee composes again when a cancelled caller's compose fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val finishFirst = CompletableDeferred<Unit>()
        var calls = 0
        whenever {
            trezorRepo.composeTransactionOffline(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
                fingerprint = anyOrNull(),
            )
        }.doSuspendableAnswer {
            calls++
            if (calls == 1) {
                finishFirst.await()
                Result.failure(Exception("electrum unavailable"))
            } else {
                Result.success(
                    listOf(ComposeResult.Success(psbt = "psbt", fee = 1_250uL, feeRate = 2.0f, totalSpent = 26_250uL))
                )
            }
        }
        val sut = createRepo()

        val first = launch { sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL) }
        runCurrent()
        first.cancel()
        finishFirst.complete(Unit)
        runCurrent()
        val second = sut.estimateFundingMiningFee(HARDWARE_WALLET_ID, "bc1qtest", 25_000uL, 2uL)

        assertEquals(1_250uL, second.getOrThrow())
        assertEquals(2, calls)
    }

    @Test
    fun `composeFundingTransaction does not sign when compose fails`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        whenever(
            trezorRepo.composeTransaction(
                extendedKey = any(),
                outputs = any(),
                feeRates = any(),
                network = any(),
                accountType = anyOrNull(),
                coinSelection = any(),
            )
        ).thenReturn(Result.failure(AppError("compose failed")))
        val sut = createRepo()

        val result = sut.composeFundingTransaction(
            walletId = HARDWARE_WALLET_ID,
            address = "bc1qtest",
            sats = 25_000uL,
            satsPerVByte = 2uL,
        )

        assertEquals(true, result.isFailure)
        verify(trezorRepo, never()).signTxFromPsbt(any(), anyOrNull())
        verify(trezorRepo, never()).broadcastRawTx(any(), anyOrNull())
        verify(trezorRepo, never()).disconnectStaleSession(any())
    }

    @Test
    fun `signFunding returns signed transaction and composed fee data`() = test {
        val signedTx = TrezorSignedTx(
            signatures = emptyList(),
            serializedTx = "rawtx",
            txid = null,
        )
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 3.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(trezorRepo.signTxFromPsbt("psbt", Env.network.toTrezorCoinType()))
            .thenReturn(Result.success(signedTx))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.signFunding(HARDWARE_WALLET_ID, funding)

        assertEquals(true, result.isSuccess)
        assertEquals("rawtx", result.getOrThrow().serializedTx)
        assertEquals(1_250uL, result.getOrThrow().miningFeeSats)
        assertEquals(3uL, result.getOrThrow().feeRate)
        assertEquals(26_250uL, result.getOrThrow().totalSpent)
        verify(trezorRepo, never()).broadcastRawTx(any(), anyOrNull())
    }

    @Test
    fun `broadcastFunding returns txid and signed fee data`() = test {
        val signedTx = HwFundingSignedTx(
            serializedTx = "rawtx",
            miningFeeSats = 1_250uL,
            feeRate = 3uL,
            totalSpent = 26_250uL,
        )
        whenever(trezorRepo.broadcastRawTx("rawtx")).thenReturn(Result.success("broadcast-txid"))
        val sut = createRepo()

        val result = sut.broadcastFunding(signedTx)

        assertEquals(true, result.isSuccess)
        assertEquals("broadcast-txid", result.getOrThrow().txId)
        assertEquals(1_250uL, result.getOrThrow().miningFeeSats)
        assertEquals(3uL, result.getOrThrow().feeRate)
        assertEquals(26_250uL, result.getOrThrow().totalSpent)
        verify(trezorRepo, never()).signTxFromPsbt(any(), anyOrNull())
    }

    @Test
    fun `broadcastFunding returns core-derived txid when transaction is already known`() = test {
        val signedTx = HwFundingSignedTx(
            serializedTx = "rawtx",
            miningFeeSats = 1_250uL,
            feeRate = 3uL,
            totalSpent = 26_250uL,
        )
        whenever(trezorRepo.broadcastRawTx("rawtx"))
            .thenReturn(Result.success("core-derived-txid"))
        val sut = createRepo()

        val result = sut.broadcastFunding(signedTx)

        assertEquals("core-derived-txid", result.getOrThrow().txId)
    }

    @Test
    fun `signFunding disconnects stale session when THP channel fails`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(trezorRepo.signTxFromPsbt("psbt", Env.network.toTrezorCoinType()))
            .thenReturn(Result.failure(TrezorException.ProtocolException("THP decryption error: aead::Error")))
        whenever(trezorRepo.disconnectStaleSession("dev1")).thenReturn(Result.success(Unit))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.signFunding(HARDWARE_WALLET_ID, funding)

        assertEquals(true, result.isFailure)
        verify(trezorRepo).disconnectStaleSession("dev1")
        verify(trezorRepo, never()).broadcastRawTx(any(), anyOrNull())
    }

    @Test
    fun `signFunding keeps session for non-session signing error`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(trezorRepo.signTxFromPsbt("psbt", Env.network.toTrezorCoinType()))
            .thenReturn(Result.failure(AppError("invalid PSBT")))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.signFunding(HARDWARE_WALLET_ID, funding)

        assertEquals(true, result.isFailure)
        verify(trezorRepo, never()).disconnectStaleSession(any())
    }

    @Test
    fun `signFunding keeps session when user cancels on device`() = test {
        val funding = HwFundingTransaction(
            psbt = "psbt",
            miningFeeSats = 1_250uL,
            feeRate = 2.0f,
            totalSpent = 26_250uL,
            satsPerVByte = 2uL,
        )
        whenever(trezorRepo.signTxFromPsbt("psbt", Env.network.toTrezorCoinType()))
            .thenReturn(Result.failure(TrezorException.UserCancelled()))
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.signFunding(HARDWARE_WALLET_ID, funding)

        assertEquals(true, result.isFailure)
        verify(trezorRepo, never()).disconnectStaleSession(any())
        verify(trezorRepo, never()).broadcastRawTx(any(), anyOrNull())
    }

    @Test
    fun `forwards pairing code calls to the trezor repo`() = test {
        val sut = createRepo()

        sut.submitPairingCode("123456")
        sut.cancelPairingCode()

        verify(trezorRepo).submitPairingCode("123456")
        verify(trezorRepo).cancelPairingCode()
    }

    @Test
    fun `starts watchers on the network configured in Env`() = test {
        storeData.value = HwWalletData(
            knownDevices = listOf(device.copy(xpubs = mapOf("nativeSegwit" to "zpubNS")))
        )
        wheneverStartWatcher().thenReturn(Result.success(Unit))

        createRepo()

        verify(trezorRepo).startWatcher(
            watcherId = any(),
            extendedKey = any(),
            network = eq(Env.network.toCoreNetwork()),
            gapLimit = any(),
            accountType = anyOrNull(),
            electrumUrl = any(),
            walletId = any(),
        )
    }

    private fun walletBalance(total: ULong) = WalletBalance(
        confirmed = total,
        immature = 0uL,
        trustedPending = 0uL,
        untrustedPending = 0uL,
        spendable = total,
        total = total,
    )

    private fun transactionsChanged(
        total: ULong,
        activities: List<Activity> = emptyList(),
        receiveAddress: AddressInfo = WATCHER_RECEIVE_ADDRESS,
    ) = WatcherEvent.TransactionsChanged(
        balance = walletBalance(total),
        activities = activities,
        transactionDetails = emptyList(),
        txCount = activities.size.toUInt(),
        blockHeight = 1u,
        accountType = AccountType.NATIVE_SEGWIT,
        nextUnusedExternalAddress = receiveAddress,
    )

    private fun watcherActivity(
        amount: ULong,
        txid: String = "t1",
        txType: PaymentType = PaymentType.RECEIVED,
        blockHeight: UInt? = 850_000u,
        timestamp: ULong? = 1_700_000_000uL,
        confirmations: UInt = 3u,
        fee: ULong = 0uL,
        walletId: String = HARDWARE_WALLET_ID,
    ) = Activity.Onchain(
        OnchainActivity.create(
            walletId = walletId,
            id = txid,
            txType = txType,
            txId = txid,
            value = amount,
            fee = fee,
            address = "",
            timestamp = timestamp ?: 0uL,
            confirmed = blockHeight != null && confirmations > 0u,
        )
    )

    @Test
    fun `scan delegates to trezorRepo`() = test {
        whenever(trezorRepo.scan(includeBluetooth = false)).thenReturn(Result.success(emptyList()))
        val sut = createRepo()

        sut.scan(includeBluetooth = false)

        verify(trezorRepo).scan(includeBluetooth = false)
    }

    @Test
    fun `scan suppresses bluetooth while a jade session is open`() = test {
        jadeState.value = JadeRepoState(
            connected = ConnectedJadeDevice(
                id = "jade1",
                path = "ble:jade1",
                transport = JadeTransportKind.BLUETOOTH,
                versionInfo = mock(),
            )
        )
        whenever(trezorRepo.scan(includeBluetooth = false)).thenReturn(Result.success(emptyList()))
        whenever { jadeRepo.scan(includeBluetooth = false) }.thenReturn(Result.success(emptyList()))
        val sut = createRepo()

        sut.scan(includeBluetooth = true)

        verify(trezorRepo).scan(includeBluetooth = false)
        verify(jadeRepo).scan(includeBluetooth = false)
    }

    @Test
    fun `connect delegates to trezorRepo`() = test {
        val features = mock<TrezorFeatures>()
        whenever(trezorRepo.connect("dev1")).thenReturn(Result.success(features))
        val sut = createRepo()

        sut.connect("dev1")

        verify(trezorRepo).resetWalletSelection()
        verify(trezorRepo).connect("dev1")
    }

    @Test
    fun `connecting a trezor disconnects an active jade first`() = test {
        jadeState.value = JadeRepoState(
            connected = ConnectedJadeDevice(
                id = "jade1",
                path = "ble:jade1",
                transport = JadeTransportKind.BLUETOOTH,
                versionInfo = mock(),
            )
        )
        whenever { jadeRepo.disconnect() }.thenReturn(Result.success(Unit))
        whenever { trezorRepo.connect("dev1") }.thenReturn(Result.success(mock()))
        val sut = createRepo()

        sut.connect("dev1", HwWalletVendor.TREZOR).getOrThrow()

        inOrder(jadeRepo, trezorRepo) {
            verify(jadeRepo).disconnect()
            verify(trezorRepo).connect("dev1")
        }
    }

    @Test
    fun `setDeviceLabel persists the trimmed custom label on the matching device`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.setDeviceLabel(HARDWARE_WALLET_ID, "  My Cold Wallet  ")

        assertTrue(result.isSuccess)
        verifyRenamed(
            given = listOf(device),
            name = "My Cold Wallet",
            expected = listOf(device.copy(customLabel = "My Cold Wallet")),
        )
    }

    @Test
    fun `setDeviceLabel caps the persisted custom label`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device))
        val sut = createRepo()

        val result = sut.setDeviceLabel(HARDWARE_WALLET_ID, "a".repeat(51))

        assertTrue(result.isSuccess)
        verifyRenamed(
            given = listOf(device),
            name = "a".repeat(50),
            expected = listOf(device.copy(customLabel = "a".repeat(50))),
        )
    }

    @Test
    fun `setDeviceLabel clears the custom label when blank`() = test {
        val labelled = device.copy(customLabel = "Old")
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(labelled))
        val sut = createRepo()

        sut.setDeviceLabel(HARDWARE_WALLET_ID, "   ")

        verifyRenamed(
            given = listOf(labelled),
            name = null,
            expected = listOf(labelled.copy(customLabel = null)),
        )
    }

    @Test
    fun `setDeviceLabel applies to every entry sharing the wallet identity`() = test {
        val sharedXpubs = mapOf("nativeSegwit" to "zpubShared")
        val ble = device.copy(id = "ble1", xpubs = sharedXpubs)
        val usb = device.copy(id = "usb1", transportType = TransportType.USB, xpubs = sharedXpubs)
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(ble, usb))
        val sut = createRepo()

        sut.setDeviceLabel(HARDWARE_WALLET_ID, "Shared")

        verifyRenamed(
            given = listOf(ble, usb),
            name = "Shared",
            expected = listOf(ble.copy(customLabel = "Shared"), usb.copy(customLabel = "Shared")),
        )
    }

    @Test
    fun `setDeviceLabel does not rename another vendor with the same seed`() = test {
        val jade = device.copy(
            id = "jade1",
            path = "ble:jade1",
            model = "Jade",
            walletId = "jade-wallet",
            vendor = HwWalletVendor.BLOCKSTREAM,
        )
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(device, jade))
        val sut = createRepo()

        sut.setDeviceLabel(HARDWARE_WALLET_ID, "Trezor only")

        verifyRenamed(
            given = listOf(device, jade),
            name = "Trezor only",
            expected = listOf(device.copy(customLabel = "Trezor only"), jade),
        )
    }

    @Test
    fun `wallet name prefers the custom label over the device label`() = test {
        storeData.value = HwWalletData(knownDevices = listOf(device.copy(customLabel = "My Cold Wallet")))
        val sut = createRepo()

        assertEquals("My Cold Wallet", sut.wallets.value.single().name)
    }

    private fun preActivityMetadata() = PreActivityMetadata(
        walletId = HARDWARE_WALLET_ID,
        paymentId = "hw-txid",
        tags = listOf("cold"),
        paymentHash = null,
        txId = "hw-txid",
        address = null,
        isReceive = false,
        feeRate = 0uL,
        isTransfer = false,
        channelId = null,
        createdAt = 1uL,
    )

    private suspend fun wheneverStartWatcher() = whenever(
        trezorRepo.startWatcher(
            any(),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
        )
    )

    private suspend fun verifyStartWatcher(watcherId: String) {
        verify(trezorRepo).startWatcher(eq(watcherId), any(), any(), any(), anyOrNull(), any(), any())
    }

    private suspend fun verifyNoStartWatcher(watcherId: String) {
        verify(trezorRepo, never()).startWatcher(eq(watcherId), any(), any(), any(), anyOrNull(), any(), any())
    }

    private suspend fun verifyRenamed(given: List<KnownDevice>, name: String?, expected: List<KnownDevice>) {
        val relabel = argumentCaptor<(List<KnownDevice>) -> List<KnownDevice>>()
        verify(hwWalletStore).saveRename(eq(HARDWARE_WALLET_ID), eq(name), relabel.capture())
        assertEquals(expected, relabel.firstValue(given))
    }
}
