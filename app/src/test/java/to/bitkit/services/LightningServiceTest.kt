package to.bitkit.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.AddressInfo
import org.lightningdevkit.ldknode.AddressType
import org.lightningdevkit.ldknode.AnchorChannelsConfig
import org.lightningdevkit.ldknode.BalanceSource
import org.lightningdevkit.ldknode.BestBlock
import org.lightningdevkit.ldknode.Builder
import org.lightningdevkit.ldknode.Config
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.FeeRate
import org.lightningdevkit.ldknode.KeychainKind
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.LogRecord
import org.lightningdevkit.ldknode.Network
import org.lightningdevkit.ldknode.NetworkGraph
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.OnchainPayment
import org.lightningdevkit.ldknode.OnchainSendResult
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.lightningdevkit.ldknode.OnchainWalletAccountConfig
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PeerDetails
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.TransactionDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.newSingleThreadDispatcher
import to.bitkit.data.LdkSendOutlook
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountReconciliationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.env.Env
import to.bitkit.ext.createChannelDetails
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WalletScope
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.NodeStopWork
import to.bitkit.repositories.OnchainPreparedSender
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendAttemptStore
import to.bitkit.repositories.OnchainSendCoordinator
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainTransferContext
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PreparedOnchainSend
import to.bitkit.repositories.PreparedOnchainSendRefused
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import to.bitkit.utils.LoggerLdk
import to.bitkit.utils.ServiceError
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import com.synonym.bitkitcore.AddressType as BitkitAddressType
import org.lightningdevkit.ldknode.LogLevel as LdkLogLevel
import org.lightningdevkit.ldknode.PreparedOnchainSend as NativePreparedOnchainSend

private const val VERIFY_TIMEOUT_MS = 2_000L
private const val RELEASE_GATE_PROBE_MS = 200L
private const val STOP_BOUND_MS = 5_000L
private val SHORT_GATE_TIMEOUT = 200.milliseconds
private val detachingRecord = LogRecord(
    LdkLogLevel.ERROR,
    "Detaching background tasks after cancellation timed out.",
    "ldk_node::runtime",
    362u,
)

class LightningServiceTest : BaseUnitTest() {
    private val keychain = mock<Keychain>()
    private val vssStoreIdProvider = mock<VssStoreIdProvider>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val loggerLdk = mock<LoggerLdk>()
    private val node = mock<Node>()
    private val onchainPayment = mock<OnchainPayment>()
    private val sendFeeRate = mock<FeeRate>()
    private val watchOnlyAccountLifecycleCoordinator = WatchOnlyAccountLifecycleCoordinator()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var sut: LightningService
    private var isAppInBackground = false
    private var exitCount = 0
    private var stopWorkCancelCount = 0

    @Before
    fun setUp() {
        sut = createService()
    }

    @Test
    fun `the node and its VSS store id get the same secrets from one keychain read`() {
        val builder = mock<Builder>()
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("mnemonic", "other mnemonic")
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn("passphrase", "other passphrase")
        whenever(vssStoreIdProvider.getVssStoreId(0, "mnemonic", "passphrase")).thenReturn("store-id")

        val storeId = sut.applyWalletSecrets(builder, walletIndex = 0)

        assertEquals("store-id", storeId)
        verify(builder).setEntropyBip39Mnemonic("mnemonic", "passphrase")
        verify(keychain, times(1)).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        verify(keychain, times(1)).loadString(Keychain.Key.BIP39_PASSPHRASE.name)
    }

    @Test
    fun `the node build fails before deriving a store id when the mnemonic is missing`() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        assertFailsWith<ServiceError.MnemonicNotFound> { sut.applyWalletSecrets(mock(), walletIndex = 0) }

        verify(vssStoreIdProvider, never()).getVssStoreId(any(), any(), anyOrNull())
    }

    private fun createService(
        ldkDispatcher: CoroutineDispatcher = testDispatcher,
        ioDispatcher: CoroutineDispatcher = testDispatcher,
        isAppInBackground: () -> Boolean = { this.isAppInBackground },
    ): LightningService =
        LightningService(
            bgDispatcher = testDispatcher,
            ioDispatcher = ioDispatcher,
            keychain = keychain,
            vssStoreIdProvider = vssStoreIdProvider,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            loggerLdk = loggerLdk,
            watchOnlyAccountLifecycleCoordinator = watchOnlyAccountLifecycleCoordinator,
            ldkQueue = ldkDispatcher,
            onchainFeeRateFactory = { sendFeeRate },
            isAppInBackground = isAppInBackground,
            exitProcess = { exitCount++ },
            cancelNodeStopWork = { stopWorkCancelCount++ },
        ).also { it.node = node }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `queued address allocation rechecks recovery before native mutation`() = test {
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.newAddress()).thenReturn("bcrt1qnew")
        val queued = createService(StandardTestDispatcher(testScheduler))
        val result = async { runCatching { queued.newAddress() } }
        assertFalse(result.isCompleted)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        runCurrent()
        assertTrue(result.await().exceptionOrNull()?.cause is WalletBackupRestorePendingError)
        verify(onchainPayment, never()).newAddress()
    }

    @Test
    fun `prepared native broadcast rechecks recovery after caller suspension`() = test {
        val txid = "ab".repeat(32)
        val native = preparedNative(txid)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.prepareSendToAddress("address", 1_000uL, sendFeeRate, null)).thenReturn(native)
        whenever(native.broadcast()).thenReturn(OnchainSendResult.Accepted(txid))
        val prepared = sut.prepareOnchainSend("address", 1_000uL, 1uL)
        val result = runCatching {
            prepared.broadcast {
                whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
            }
        }
        assertTrue(result.exceptionOrNull() is PreparedOnchainSendRefused)
        verify(native, never()).broadcast()
    }

    @Test
    fun `restore refusal after durable dispatch marker releases only local unsubmitted send`() = test {
        for (marker in listOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE, Keychain.Key.USDT_PENDING_BACKUP_RESTORE)) {
            val fixture = preparedJournal()
            fixture.onSave = { saved ->
                if (saved.initialDispatchAttempted) whenever(keychain.exists(marker.name)).thenReturn(true)
            }
            assertFailsWith<OnchainSendNotDispatchedError> { fixture.broadcast() }
            verify(fixture.native, never()).broadcast()
            fixture.store.releaseBeforeDispatch(fixture.attempt.attemptId, 0)
            assertNull(fixture.store.current())
            whenever(keychain.exists(marker.name)).thenReturn(false)
            fixture.onSave = {}
            val next = preparedJournal(existing = fixture)
            assertEquals(OnchainSendOutcome.Accepted(next.prepared.receipt.txid), next.broadcast())
        }
    }

    @Test
    fun `unreadable recovery after dispatch marker refuses without uncertain send`() = test {
        val fixture = preparedJournal()
        fixture.onSave = { saved ->
            if (saved.initialDispatchAttempted) {
                whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
                    .thenThrow(IllegalStateException("unreadable"))
            }
        }
        assertFailsWith<OnchainSendNotDispatchedError> { fixture.broadcast() }
        verify(fixture.native, never()).broadcast()
        fixture.store.releaseBeforeDispatch(fixture.attempt.attemptId, 0)
        assertNull(fixture.store.current())
    }

    @Test
    fun `refused v0_1 Shop send releases its guard, as v0_2 keeps no v0_1 proof`() = test {
        val fixture = preparedJournal(shop = true)
        fixture.onSave = { saved ->
            if (saved.initialDispatchAttempted) {
                whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
            }
        }
        assertFailsWith<OnchainSendNotDispatchedError> { fixture.broadcast() }
        fixture.store.releaseBeforeDispatch(fixture.attempt.attemptId, 0)
        assertNull(fixture.store.current())
        verify(fixture.native, never()).broadcast()
    }

    @Test
    fun `failed refusal rollback keeps durable uncertain candidate`() = test {
        val fixture = preparedJournal()
        fixture.onSave = { saved ->
            if (saved.initialDispatchAttempted) {
                whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
            } else if (saved.candidateTxids.isEmpty()) {
                error("rollback unavailable")
            }
        }
        assertTrue(runSuspendCatching { fixture.broadcast() }.isFailure)
        val retained = requireNotNull(fixture.read())
        assertTrue(retained.initialDispatchAttempted)
        assertEquals(listOf(fixture.prepared.receipt.txid), retained.candidateTxids)
        assertEquals(retained, fixture.store.current())
        verify(fixture.native, never()).broadcast()
    }

    @Test
    fun `wallet or journal replacement during dispatch marker never releases another guard`() = test {
        for (replaceWallet in listOf(false, true)) {
            setWalletIndex(0)
            whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
            val fixture = preparedJournal()
            var replacement: OnchainSendAttempt? = null
            fixture.onSave = { saved ->
                if (saved.initialDispatchAttempted) {
                    if (replaceWallet) {
                        setWalletIndex(1)
                    } else {
                        replacement = saved.copy(attemptId = "another-attempt")
                        fixture.file.writeText(Json.encodeToString(replacement))
                        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
                    }
                }
            }
            assertTrue(runSuspendCatching { fixture.broadcast() }.isFailure)
            verify(fixture.native, never()).broadcast()
            val retained = requireNotNull(fixture.read())
            assertTrue(retained.initialDispatchAttempted)
            if (replaceWallet) {
                assertEquals(fixture.attempt.attemptId, retained.attemptId)
            } else {
                assertEquals(replacement, retained)
            }
        }
    }

    @Test
    fun `prior or imported candidate survives a locally refused native invocation`() = test {
        for (imported in listOf(false, true)) {
            whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
            val fixture = preparedJournal()
            val retained = requireNotNull(fixture.read()).copy(
                initialDispatchAttempted = !imported,
                restoredFromBackup = imported,
            )
            fixture.file.writeText(Json.encodeToString(retained))
            fixture.onSave = { saved ->
                if (saved.initialDispatchAttempted) {
                    whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
                }
            }
            assertTrue(runSuspendCatching { fixture.broadcast() }.isFailure)
            verify(fixture.native, never()).broadcast()
            assertEquals(retained.copy(initialDispatchAttempted = true), fixture.read())
            val reopened = OnchainSendAttemptStore(testDispatcher, keychain, sut, Clock.System)
            assertEquals(fixture.read(), reopened.current())
        }
    }

    @Test
    fun `positive journal winner is retained without invoking native broadcast`() = test {
        val fixture = preparedJournal()
        val outcome = OnchainSendOutcome.Accepted(fixture.prepared.receipt.txid)
        val winner = fixture.store.recordOutcome(fixture.attempt.attemptId, outcome, 0)
        assertEquals(outcome, fixture.broadcast())
        assertEquals(winner, fixture.read())
        verify(fixture.native, never()).broadcast()
    }

    @Test
    fun `native error or unknown outcome retains dispatched journal`() = test {
        for (throws in listOf(false, true)) {
            val fixture = preparedJournal()
            whenever(fixture.native.broadcast()).thenAnswer {
                if (throws) throw WalletBackupRestorePendingError()
                OnchainSendResult.Unknown(fixture.prepared.receipt.txid)
            }
            val result = runSuspendCatching { fixture.broadcast() }
            if (throws) {
                assertTrue(result.exceptionOrNull() is WalletBackupRestorePendingError)
            } else {
                assertEquals(OnchainSendOutcome.Unknown(fixture.prepared.receipt.txid), result.getOrThrow())
            }
            verify(fixture.native).broadcast()
            val retained = requireNotNull(fixture.read())
            assertTrue(retained.initialDispatchAttempted)
            assertEquals(listOf(fixture.prepared.receipt.txid), retained.candidateTxids)
            assertEquals(retained, fixture.store.current())
        }
    }

    private fun setWalletIndex(index: Int) {
        LightningService::class.java.getDeclaredField("currentWalletIndex").apply {
            isAccessible = true
            set(sut, index)
        }
    }

    private class PreparedJournal(
        val store: OnchainSendAttemptStore,
        val attempt: OnchainSendAttempt,
        val prepared: PreparedOnchainSend,
        val native: NativePreparedOnchainSend,
        val file: File,
    ) {
        var onSave: (OnchainSendAttempt) -> Unit = {}
        fun read(): OnchainSendAttempt? = file.readText().takeIf(String::isNotEmpty)?.let {
            Json.decodeFromString<OnchainSendAttempt>(it)
        }
        suspend fun broadcast() = store.broadcastPreparedCandidate(attempt.attemptId, 0, prepared.receipt.txid) {
            prepared.broadcast(it)
        }
    }

    private suspend fun preparedJournal(shop: Boolean = false, existing: PreparedJournal? = null): PreparedJournal {
        val file = existing?.file ?: tempFolder.newFile()
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var fixture: PreparedJournal? = null
        whenever(keychain.loadString(key, 0)).thenAnswer { file.readText().takeIf(String::isNotEmpty) }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer {
            val value = it.getArgument<String>(1)
            val saved = Json.decodeFromString<OnchainSendAttempt>(value)
            if (!saved.initialDispatchAttempted) fixture?.onSave?.invoke(saved)
            FileOutputStream(file).use { output ->
                output.write(value.toByteArray())
                output.fd.sync()
            }
            if (saved.initialDispatchAttempted) fixture?.onSave?.invoke(saved)
        }
        whenever(keychain.delete(key, 0)).doSuspendableAnswer { file.writeText("") }
        val store = existing?.store ?: OnchainSendAttemptStore(testDispatcher, keychain, sut, Clock.System)
        val attempt = store.admit(
            walletId = WalletScope.default,
            requestId = if (shop) PaykitPaymentRequestId("request", "payer") else null,
            orderId = null, address = "address", amountSats = 1_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
            beforeSendAttempt = {}, payerIdentity = if (shop) "payer" else null,
        )
        val txid = "ab".repeat(32)
        val native = preparedNative(txid)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.prepareSendToAddress("address", 1_000uL, sendFeeRate, null)).thenReturn(native)
        whenever(native.broadcast()).thenReturn(OnchainSendResult.Accepted(txid))
        val prepared = sut.prepareOnchainSend("address", 1_000uL, 1uL)
        store.retainPreparedReceipt(attempt.attemptId, 0, prepared.receipt, false)
        return PreparedJournal(store, attempt, prepared, native, file).also { fixture = it }
    }

    @Test
    fun `local transaction details cannot cross a wallet or node replacement`() = test {
        val txid = "ab".repeat(32)
        val details = TransactionDetails(5000L, emptyList(), emptyList())
        whenever(node.getTransactionDetails(txid)).thenReturn(details)
        assertNull(sut.getTransactionDetails(txid, 7))
        verify(node, never()).getTransactionDetails(txid)
        assertEquals(details, sut.getTransactionDetails(txid, 0))
        whenever(node.getTransactionDetails(txid)).thenAnswer {
            sut.node = mock()
            details
        }
        assertNull(sut.getTransactionDetails(txid, 0))
    }

    @Test
    fun `queued transaction lookup does not query a replaced node`() = test {
        val queued = LightningService(
            bgDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            keychain = keychain,
            vssStoreIdProvider = vssStoreIdProvider,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            loggerLdk = loggerLdk,
            watchOnlyAccountLifecycleCoordinator = watchOnlyAccountLifecycleCoordinator,
            ldkQueue = StandardTestDispatcher(testScheduler),
        )
        val txid = "ab".repeat(32)
        val replacement = mock<Node>()
        queued.node = node
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            queued.getTransactionDetails(txid, 0)
        }
        assertFalse(lookup.isCompleted)
        verify(node, never()).getTransactionDetails(txid)
        queued.node = replacement
        assertNull(lookup.await())
        verify(node, never()).getTransactionDetails(txid)
        verify(replacement, never()).getTransactionDetails(txid)
    }

    @Test
    fun `canReceive returns false when channel is ready but not usable`() {
        val readyButNotUsable = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = false,
        )
        whenever(node.listChannels()).thenReturn(listOf(readyButNotUsable))

        assertFalse(sut.canReceive())
    }

    @Test
    fun `address derivation forwards companion account and keychain without changing account zero`() = test {
        val onchain = mock<OnchainPayment>()
        whenever(node.onchainPayment()).thenReturn(onchain)
        val address = AddressInfo(201u, "derived-address", KeychainKind.INTERNAL)
        whenever(onchain.addressInfosForAccount(AddressType.NATIVE_SEGWIT, 5u, KeychainKind.INTERNAL, 200u, 200u))
            .thenReturn(listOf(address))
        whenever(onchain.addressInfosForAccount(AddressType.NATIVE_SEGWIT, 0u, KeychainKind.EXTERNAL, 0u, 200u))
            .thenReturn(listOf(address))

        val companion = sut.addressInfosForType(BitkitAddressType.P2WPKH, true, 200, 200, accountIndex = 5u)
        val primary = sut.addressInfosForType(BitkitAddressType.P2WPKH, false, 0, 200)

        assertEquals(listOf(AddressDerivationInfo("derived-address", 201)), companion)
        assertEquals(companion, primary)
        verify(onchain).addressInfosForAccount(AddressType.NATIVE_SEGWIT, 5u, KeychainKind.INTERNAL, 200u, 200u)
        verify(onchain).addressInfosForAccount(AddressType.NATIVE_SEGWIT, 0u, KeychainKind.EXTERNAL, 0u, 200u)
    }

    @Test
    fun `listOnchainWalletAccounts returns registered accounts from LDK`() = test {
        val accounts = listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 5u))
        whenever(node.listOnchainWalletAccounts()).thenReturn(accounts)

        assertEquals(accounts, sut.listOnchainWalletAccounts())
    }

    @Test
    fun `graph check passes without reading the graph when the node has no channel`() {
        whenever(node.listChannels()).thenReturn(emptyList())

        assertTrue(sut.aresRequiredPeersInNetworkGraph())

        verify(node, never()).networkGraph()
    }

    @Test
    fun `graph check fails on an empty graph with an RGS snapshot when the only channel is not usable`() {
        whenever(node.listChannels()).thenReturn(listOf(createChannelDetails().copy(isUsable = false)))
        stubEmptyGraphWithRgsSnapshot()

        assertFalse(sut.aresRequiredPeersInNetworkGraph())
    }

    @Test
    fun `graph check fails on an empty graph with an RGS snapshot when a channel is usable`() {
        whenever(node.listChannels()).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubEmptyGraphWithRgsSnapshot()

        assertFalse(sut.aresRequiredPeersInNetworkGraph())
    }

    @Test
    fun `what can still move the node's sends is known only once it synced since its start`() = test {
        var isRunning = false
        var syncedAt: ULong? = 5uL
        val status = mock<NodeStatus> {
            on { this.isRunning } doAnswer { isRunning }
            on { latestLightningWalletSyncTimestamp } doAnswer { syncedAt }
            on { currentBestBlock } doReturn BestBlock(blockHash = "block", height = 900_000u)
        }
        whenever(node.status()).thenReturn(status)
        whenever(node.listChannels()).thenReturn(emptyList())
        whenever(node.listBalances()).thenReturn(mock { on { lightningBalances } doReturn emptyList() })

        sut.start()
        assertNull(sut.sendOutlook(), "Not running")
        isRunning = true
        assertNull(sut.sendOutlook(), "Synced only before its start")
        syncedAt = 6uL
        assertEquals(LdkSendOutlook(900_000, emptySet(), hasUnnamed = false), sut.sendOutlook())
        isRunning = false
        assertNull(sut.sendOutlook(), "Stopped")
    }

    @Test
    fun `an HTLC that can still move a send is found in every kind of balance`() {
        fun onClose(channelId: String, roundedMsat: ULong) = LightningBalance.ClaimableOnChannelClose(
            channelId = channelId,
            counterpartyNodeId = "peer",
            amountSatoshis = 1_000uL,
            transactionFeeSatoshis = 0uL,
            outboundPaymentHtlcRoundedMsat = roundedMsat,
            outboundForwardedHtlcRoundedMsat = 0uL,
            inboundClaimingHtlcRoundedMsat = 0uL,
            inboundHtlcRoundedMsat = 0uL,
        )
        val named = listOf<LightningBalance>(
            mock<LightningBalance.ContentiousClaimable> {
                on { channelId } doReturn "open"
                on { paymentHash } doReturn "AA"
            },
            mock<LightningBalance.MaybeTimeoutClaimableHtlc> {
                on { channelId } doReturn "open"
                on { paymentHash } doReturn "bb"
            },
            mock<LightningBalance.MaybePreimageClaimableHtlc> {
                on { channelId } doReturn "open"
                on { paymentHash } doReturn "cc"
            },
        )
        fun outlook(balances: List<LightningBalance>) = sendOutlookOf(1u, balances, openChannelIds = setOf("open"))

        assertEquals(
            LdkSendOutlook(1, setOf("aa", "bb", "cc"), hasUnnamed = false),
            outlook(named + onClose("open", roundedMsat = 0uL)),
        )
        assertTrue(outlook(listOf(onClose("open", roundedMsat = 1uL))).hasUnnamed, "Too small for an output")
        assertTrue(outlook(listOf(onClose("closed", roundedMsat = 0uL))).hasUnnamed, "Its close isn't settled")
    }

    private fun stubEmptyGraphWithRgsSnapshot() {
        val graph = mock<NetworkGraph> { on { listNodes() } doReturn emptyList() }
        val status = mock<NodeStatus> { on { latestRgsSnapshotTimestamp } doReturn 1uL }
        whenever(node.networkGraph()).thenReturn(graph)
        whenever(node.status()).thenReturn(status)
    }

    @Test
    fun `legacy routing data marker is kept per wallet storage and removed by a wipe`() = test {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        sut.node = null
        assertFalse(sut.isLegacyRoutingDataCleared(0))

        sut.markLegacyRoutingDataCleared(0)
        sut.markLegacyRoutingDataCleared(0)

        assertTrue(sut.isLegacyRoutingDataCleared(0))
        assertFalse(sut.isLegacyRoutingDataCleared(1))
        assertTrue(File(Env.ldkStoragePath(0), "legacy_routing_data_cleared").isFile)

        sut.wipeStorage(0)

        assertFalse(sut.isLegacyRoutingDataCleared(0))
    }

    @Test
    fun `legacy routing data attempts are counted per wallet storage and reset by a wipe`() = test {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        sut.node = null

        assertEquals(1, sut.recordLegacyRoutingDataAttempt(0))
        assertEquals(2, sut.recordLegacyRoutingDataAttempt(0))
        assertEquals(1, sut.recordLegacyRoutingDataAttempt(1))
        assertEquals(3, sut.recordLegacyRoutingDataAttempt(0))

        sut.wipeStorage(0)

        assertEquals(1, sut.recordLegacyRoutingDataAttempt(0))
    }

    @Test
    fun `canReceive returns true when channel is usable`() {
        val usableChannel = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
        )
        whenever(node.listChannels()).thenReturn(listOf(usableChannel))

        assertTrue(sut.canReceive())
    }

    private fun preparedNative(txid: String) = mock<org.lightningdevkit.ldknode.PreparedOnchainSend>().also {
        whenever(it.txid()).thenReturn(txid)
        whenever(it.inputs()).thenReturn(listOf(org.lightningdevkit.ldknode.OutPoint("11".repeat(32), 0u)))
        whenever(it.recipientAmountSats()).thenReturn(1_000uL)
    }

    @Test
    fun `fixed preparation captures actual receipt without dispatch and caches broadcast`() = test {
        val txid = "ab".repeat(32)
        val native = preparedNative(txid)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.prepareSendToAddress("address", 1_000uL, sendFeeRate, null)).thenReturn(native)
        whenever(native.broadcast()).thenReturn(OnchainSendResult.Accepted(txid))

        val prepared = sut.prepareOnchainSend("address", 1_000uL, 1uL)
        assertEquals(txid, prepared.receipt.txid)
        assertEquals(1_000uL, prepared.receipt.amountSats)
        assertEquals(1, prepared.receipt.inputs.size)
        verify(native, never()).broadcast()
        repeat(2) { assertEquals(OnchainSendOutcome.Accepted(txid), prepared.broadcast()) }
        verify(native).broadcast()
        verify(onchainPayment, never()).sendToAddressWithBroadcastResult(any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `initial Max uses native automatic reserve semantics then captures actual amount`() = test {
        val txid = "ab".repeat(32)
        val native = preparedNative(txid)
        whenever(native.recipientAmountSats()).thenReturn(900uL)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.prepareSendAllToAddress("address", true, sendFeeRate)).thenReturn(native)
        whenever(native.broadcast()).thenReturn(OnchainSendResult.Unknown(txid))

        val prepared = sut.prepareOnchainSend("address", 1_000uL, 1uL, isMaxAmount = true)
        assertEquals(900uL, prepared.receipt.amountSats)
        verify(native, never()).broadcast()
        assertEquals(OnchainSendOutcome.Unknown(txid), prepared.broadcast())
        verify(onchainPayment).prepareSendAllToAddress("address", true, sendFeeRate)
        verify(onchainPayment, never()).sendAllToAddressWithBroadcastResult(any(), any(), anyOrNull())
    }

    @Test
    fun `initial fixed preset above 999 dispatches through durable receipt retention`() = test {
        initialPresetThroughRetention(isMax = false, isTransfer = false)
        initialPresetThroughRetention(isMax = false, isTransfer = false, feeRate = UInt.MAX_VALUE.toULong())
    }

    @Test
    fun `initial send-all preset above 999 dispatches through durable receipt retention`() = test {
        initialPresetThroughRetention(isMax = true, isTransfer = false)
    }

    @Test
    fun `initial Fast transfer preset above 999 dispatches through durable receipt retention`() = test {
        initialPresetThroughRetention(isMax = true, isTransfer = true)
    }

    private suspend fun initialPresetThroughRetention(isMax: Boolean, isTransfer: Boolean, feeRate: ULong = 1_000uL) {
        var saved: String? = null
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer { saved = it.getArgument(1) }
        val store = OnchainSendAttemptStore(testDispatcher, keychain, sut, kotlin.time.Clock.System)
        val txid = "ab".repeat(32)
        val native = preparedNative(txid)
        val amount = if (isMax) 900uL else 1_000uL
        whenever(native.recipientAmountSats()).thenReturn(amount)
        whenever(native.miningFeeSats()).thenReturn(50uL)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.prepareSendToAddress("address", 1_000uL, sendFeeRate, null)).thenReturn(native)
        whenever(onchainPayment.prepareSendAllToAddress("address", true, sendFeeRate)).thenReturn(native)
        whenever(native.broadcast()).thenAnswer {
            val retained = Json.decodeFromString<OnchainSendAttempt>(requireNotNull(saved))
            assertTrue(retained.initialDispatchAttempted)
            assertEquals(feeRate, retained.candidateFeeRates[txid])
            assertEquals(amount, retained.amountSats)
            OnchainSendResult.Accepted(txid)
        }
        val attempt = store.admit(
            walletId = WalletScope.default, requestId = null, orderId = if (isTransfer) "order-1" else null,
            address = "address", amountSats = 1_000uL, isMaxAmount = isMax, feeRateSatsPerVByte = feeRate,
            isTransfer = isTransfer, channelId = null, tags = listOf("original-tag"),
            transferContext = if (isTransfer) OnchainTransferContext(2_000uL, 2_000uL, 900uL, 900uL) else null,
            beforeSendAttempt = {},
        )
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt) = sut.prepareOnchainSend(
                attempt.address,
                attempt.amountSats,
                attempt.feeRateSatsPerVByte,
                isMaxAmount = attempt.isMaxAmount,
            )
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend = error("unused")
        }
        val coordinator = OnchainSendCoordinator(store, sender, testDispatcher)
        assertEquals(OnchainSendOutcome.Accepted(txid), coordinator.sendInitial(attempt).getOrThrow())
        verify(native).broadcast()
        val reopened = OnchainSendAttemptStore(testDispatcher, keychain, sut, kotlin.time.Clock.System)
        val recorded = requireNotNull(reopened.current())
        val wire = ActiveOnchainAttemptBackup.from(recorded, "regtest", "12".repeat(32))
        val restoredWire = Json.decodeFromString<ActiveOnchainAttemptBackup>(Json.encodeToString(wire))
        val restored = restoredWire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        assertEquals(feeRate, restored.feeRateSatsPerVByte)
        assertEquals(mapOf(txid to feeRate), restored.candidateFeeRates)
        assertEquals(recorded.originalInputs, restored.originalInputs)
        assertEquals(amount, restored.amountSats)
        assertEquals(recorded.transferContext, restored.transferContext)
    }

    @Test
    fun `onchain send refuses a different wallet before invoking native payment`() = test {
        assertFailsWith<ServiceError.NodeNotSetup> {
            sut.prepareOnchainSend("bcrt1qrecipient", 1_000uL, 1uL, walletIndex = 9)
        }
        verify(node, never()).onchainPayment()
    }

    @Test
    fun `generated node error stays direct across the service queue`() = test {
        assertFailsWith<NodeException.InvalidAddress> {
            sut.callOnchainSend { throw NodeException.InvalidAddress("invalid address") }
        }
    }

    @Test
    fun `start publishes the node's electrum only once the node runs`() = test {
        sut.chainElectrumUrl = "tcp://10.0.2.2:60001"
        doThrow(NodeException.PersistenceFailed("failed")).doNothing().whenever(node).start()

        assertFailsWith<AppError> { sut.start() }
        assertNull(Env.activeElectrumServerUrl.value)

        sut.start()
        assertEquals("tcp://10.0.2.2:60001", Env.activeElectrumServerUrl.value)

        sut.stop()
        assertNull(Env.activeElectrumServerUrl.value)
    }

    @Test
    fun `stop destroys the node handle and clears it`() = test {
        sut.stop()

        verify(node).stop()
        verify(node).destroy()
        assertNull(sut.node)
    }

    @Test
    fun `stop destroys the node handle when it is already not running`() = test {
        whenever(node.stop()).thenThrow(NodeException.NotRunning("not running"))

        sut.stop()

        verify(node).destroy()
        assertNull(sut.node)
    }

    // #1536: in the background, a node with detached work is not released, so its work cannot overlap a rebuilt node
    @Test
    fun `stop exits the process instead of releasing a node with detached work in background`() = test {
        isAppInBackground = true
        sut.runtimeMonitor.onLog(detachingRecord)

        sut.stop()

        verify(node).stop()
        verify(node, never()).destroy()
        assertEquals(1, exitCount)
        assertEquals(1, stopWorkCancelCount)
        assertNull(sut.node)
    }

    @Test
    fun `stop releases a node with detached work when the app returns before the exit`() = test {
        var backgroundChecks = 0
        sut = createService(isAppInBackground = { backgroundChecks++ == 0 })
        sut.runtimeMonitor.onLog(detachingRecord)

        sut.stop()

        verify(node).destroy()
        assertEquals(0, exitCount)
        assertEquals(2, backgroundChecks)
    }

    @Test
    fun `stop releases a node with detached work in foreground`() = test {
        sut.runtimeMonitor.onLog(detachingRecord)

        sut.stop()

        verify(node).destroy()
        assertEquals(0, exitCount)
    }

    @Test
    fun `stop releases a node without detached work in background`() = test {
        isAppInBackground = true

        sut.stop()

        verify(node).destroy()
        assertEquals(0, exitCount)
    }

    @Test
    fun `stop is a no-op when no node is set`() = test {
        sut.node = null

        sut.stop()

        verify(node, never()).destroy()
    }

    @Test
    fun `a wallet sync leaves the LDK queue free and a stop waits for it`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-sync-ldk")
        val io = newSingleThreadDispatcher("test-sync-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        whenever(node.syncWallets()).doAnswer {
            syncStarted.countDown()
            releaseSync.await()
        }
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        try {
            val sync = launch(Dispatchers.Default) { sut.sync() }
            assertTrue(syncStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            withTimeout(VERIFY_TIMEOUT_MS) { sut.listOnchainWalletAccounts() }

            val stop = launch(Dispatchers.Default) { sut.stop() }
            delay(RELEASE_GATE_PROBE_MS)
            verify(node, never()).stop()

            releaseSync.countDown()
            withTimeout(STOP_BOUND_MS) {
                sync.join()
                stop.join()
            }
            verify(node).stop()
        } finally {
            releaseSync.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `listing payments after a wallet sync waits for the sync in progress`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-list-ldk")
        // Two IO threads, so a listing that skipped the lock would not just queue behind the blocked sync's thread
        val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        whenever(node.syncWallets()).doAnswer {
            syncStarted.countDown()
            releaseSync.await()
        }
        whenever(node.listPayments()).thenReturn(emptyList())
        try {
            val sync = launch(Dispatchers.Default) { sut.sync() }
            assertTrue(syncStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            val listing = async(Dispatchers.Default) { sut.listPayments() }
            delay(RELEASE_GATE_PROBE_MS)
            verify(node, never()).listPayments()

            releaseSync.countDown()
            val payments = withTimeout(STOP_BOUND_MS) {
                sync.join()
                listing.await()
            }
            assertEquals(emptyList(), payments)
        } finally {
            releaseSync.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `a send that was paid is told while a wallet sync is in progress`() = runBlocking {
        val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val sut = createService(ioDispatcher = io)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        whenever(node.syncWallets()).doAnswer {
            syncStarted.countDown()
            releaseSync.await()
        }
        whenever(node.payment(PAID_HASH)).thenReturn(paidSend())
        try {
            val sync = launch(Dispatchers.Default) { sut.sync() }
            assertTrue(syncStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            assertEquals(paidSend(), withTimeoutOrNull(VERIFY_TIMEOUT_MS) { sut.paidSend(PAID_HASH) })

            releaseSync.countDown()
            withTimeout(STOP_BOUND_MS) { sync.join() }
        } finally {
            releaseSync.countDown()
            io.close()
        }
    }

    @Test
    fun `a stopped node is released only once the look-up of a payment has ended`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-look-up-ldk")
        // Two IO threads, so a release that skipped the look-up would not just queue behind its thread
        val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val lookUpStarted = CountDownLatch(1)
        val releaseLookUp = CountDownLatch(1)
        val paid = paidSend()
        whenever(node.payment(PAID_HASH)).doAnswer {
            lookUpStarted.countDown()
            releaseLookUp.await()
            paid
        }
        try {
            val lookUp = async(Dispatchers.Default) { sut.paidSend(PAID_HASH) }
            assertTrue(lookUpStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            withTimeout(STOP_BOUND_MS) { sut.stop() }
            assertTrue(sut.isNodeReleasePending)
            verify(node, never()).destroy()

            releaseLookUp.countDown()
            val payment = withTimeout(STOP_BOUND_MS) {
                sut.awaitNodeRelease()
                lookUp.await()
            }
            assertEquals(paid, payment)
            verify(node).destroy()
        } finally {
            releaseLookUp.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `a node being stopped is not asked for a payment`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-stopping-ldk")
        val io = newSingleThreadDispatcher("test-stopping-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val stopStarted = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        whenever(node.stop()).doAnswer {
            stopStarted.countDown()
            releaseStop.await()
        }
        whenever(node.payment(PAID_HASH)).thenReturn(paidSend())
        try {
            val stop = launch(Dispatchers.Default) { sut.stop() }
            assertTrue(stopStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            assertNull(withTimeout(VERIFY_TIMEOUT_MS) { sut.paidSend(PAID_HASH) })

            releaseStop.countDown()
            withTimeout(STOP_BOUND_MS) { stop.join() }
        } finally {
            releaseStop.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `the node's own send of the invoice is read however it stands`() = test {
        for (status in PaymentStatus.entries) {
            val payment = paidSend().copy(status = status)
            whenever(node.payment(PAID_HASH)).thenReturn(payment)
            assertEquals(payment, sut.sentPayment(PAID_HASH))

            whenever(node.payment(PAID_HASH)).thenReturn(payment.copy(direction = PaymentDirection.INBOUND))
            assertNull(sut.sentPayment(PAID_HASH), "$status")
        }
    }

    @Test
    fun `a failed send is told by when its record changed, and only a missing record counts as none`() = test {
        whenever(node.payment(PAID_HASH)).thenReturn(null)
        assertEquals(0L, sut.failedSendAt(PAID_HASH))

        for (status in PaymentStatus.entries) {
            whenever(node.payment(PAID_HASH)).thenReturn(paidSend().copy(status = status, latestUpdateTimestamp = 7uL))
            assertEquals(if (status == PaymentStatus.FAILED) 7L else null, sut.failedSendAt(PAID_HASH), "$status")
        }

        whenever(node.payment(PAID_HASH)).thenAnswer { error("unreadable") }
        assertNull(sut.failedSendAt(PAID_HASH))
    }

    @Test
    fun `only an invoice the node recorded as its own counts as one it refuses to pay`() = test {
        val received = paidSend().copy(direction = PaymentDirection.INBOUND, status = PaymentStatus.PENDING)
        val answers = listOf(received to true, paidSend() to false, null to false)
        for ((payment, isOwn) in answers) {
            whenever(node.payment(PAID_HASH)).thenReturn(payment)
            assertEquals(isOwn, sut.isOwnInvoice(PAID_HASH), "$payment")
        }

        whenever(node.payment(PAID_HASH)).thenAnswer { error("unreadable") }
        assertFalse(sut.isOwnInvoice(PAID_HASH))
    }

    @Test
    fun `only the node's own send of the invoice that went through counts as paid`() = test {
        val others = listOf(
            null,
            paidSend().copy(direction = PaymentDirection.INBOUND),
            paidSend().copy(status = PaymentStatus.PENDING),
            paidSend().copy(status = PaymentStatus.FAILED),
            paidSend(hash = "other"),
            paidSend().copy(kind = PaymentKind.Onchain(PAID_HASH, ConfirmationStatus.Unconfirmed)),
        )
        for (payment in others) {
            whenever(node.payment(PAID_HASH)).thenReturn(payment)
            assertNull(sut.paidSend(PAID_HASH), "$payment")
        }

        whenever(node.payment(PAID_HASH)).thenThrow(IllegalStateException("destroyed"))
        assertNull(sut.paidSend(PAID_HASH))
        sut.node = null
        assertNull(sut.paidSend(PAID_HASH))
    }

    @Test
    fun `an address balance lookup leaves the LDK queue free and a stop waits for it`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-balance-ldk")
        val io = newSingleThreadDispatcher("test-balance-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val lookupStarted = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        // The ULong return is a long on the JVM, which only an untyped stub can give.
        doAnswer {
            lookupStarted.countDown()
            releaseLookup.await()
            0L
        }.whenever(node).getAddressBalance(any())
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        try {
            val lookup = launch(Dispatchers.Default) { sut.getAddressBalance("bcrt1qaddress") }
            assertTrue(lookupStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            withTimeout(VERIFY_TIMEOUT_MS) { sut.listOnchainWalletAccounts() }

            val stop = launch(Dispatchers.Default) { sut.stop() }
            delay(RELEASE_GATE_PROBE_MS)
            verify(node, never()).stop()

            releaseLookup.countDown()
            withTimeout(STOP_BOUND_MS) {
                lookup.join()
                stop.join()
            }
            verify(node).stop()
        } finally {
            releaseLookup.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `address balance lookups run beside each other and a sync, and a stop waits for all of them`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-lookups-ldk")
        val io = Executors.newFixedThreadPool(3).asCoroutineDispatcher()
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val lookupsStarted = CountDownLatch(2)
        val releases = listOf("bcrt1qfirst", "bcrt1qsecond").associateWith { CountDownLatch(1) }
        // The ULong return is a long on the JVM, which only an untyped stub can give.
        doAnswer {
            lookupsStarted.countDown()
            releases.getValue(it.getArgument(0)).await()
            0L
        }.whenever(node).getAddressBalance(any())
        try {
            val lookups = releases.keys.map { launch(Dispatchers.Default) { sut.getAddressBalance(it) } }
            assertTrue(lookupsStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            withTimeout(VERIFY_TIMEOUT_MS) { sut.sync() }

            val stop = launch(Dispatchers.Default) { sut.stop() }
            withTimeout(STOP_BOUND_MS) { while (!sut.isStopping) delay(10) }
            releases.getValue("bcrt1qfirst").countDown()
            withTimeout(STOP_BOUND_MS) { lookups.first().join() }
            // One that begins now would keep the node from stopping even longer.
            val late = runSuspendCatching { sut.getAddressBalance("bcrt1qlate") }
            assertTrue(late.exceptionOrNull() is ServiceError.NodeNotSetup)
            delay(RELEASE_GATE_PROBE_MS)
            verify(node, never()).stop()

            releases.getValue("bcrt1qsecond").countDown()
            withTimeout(STOP_BOUND_MS) { (lookups + stop).joinAll() }
            verify(node).stop()
        } finally {
            releases.values.forEach { it.countDown() }
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `an address balance lookup asks the node for nothing when a stop begins right before it would`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-late-ldk")
        val io = newSingleThreadDispatcher("test-late-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val threadTaken = CountDownLatch(1)
        val releaseThread = CountDownLatch(1)
        try {
            val other = launch(io) {
                threadTaken.countDown()
                releaseThread.await()
            }
            assertTrue(threadTaken.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            // Runs until it waits for the thread its call needs.
            val lookup = async(Dispatchers.Unconfined) { runSuspendCatching { sut.getAddressBalance("bcrt1qaddress") } }

            val stop = launch(Dispatchers.Default) { sut.stop() }
            withTimeout(STOP_BOUND_MS) { while (!sut.isStopping) delay(10) }
            delay(RELEASE_GATE_PROBE_MS)
            verify(node, never()).stop()

            releaseThread.countDown()
            val result = withTimeout(STOP_BOUND_MS) {
                joinAll(other, stop)
                lookup.await()
            }
            assertTrue(result.exceptionOrNull() is ServiceError.NodeNotSetup)
            verify(node, never()).getAddressBalance(any())
            verify(node).stop()
        } finally {
            releaseThread.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `a sync still waiting when a stop begins skips the node`() = runBlocking {
        val ldk = newSingleThreadDispatcher("test-skip-ldk")
        val io = newSingleThreadDispatcher("test-skip-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        whenever(node.syncWallets()).doAnswer {
            syncStarted.countDown()
            releaseSync.await()
        }
        try {
            val sync = launch(Dispatchers.Default) { sut.sync() }
            assertTrue(syncStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            val waiting = async(Dispatchers.Default) { runSuspendCatching { sut.sync() } }
            delay(RELEASE_GATE_PROBE_MS)
            val stop = launch(Dispatchers.Default) { sut.stop() }
            withTimeout(STOP_BOUND_MS) { while (!sut.isStopping) delay(10) }

            releaseSync.countDown()
            val result = withTimeout(STOP_BOUND_MS) {
                sync.join()
                stop.join()
                waiting.await()
            }
            assertTrue(result.exceptionOrNull() is ServiceError.NodeNotSetup)
            verify(node).stop()
            verify(node).syncWallets()
        } finally {
            releaseSync.countDown()
            ldk.close()
            io.close()
        }
    }

    @Test
    fun `a CPFP boost goes to the node's own change address`() = test {
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.accelerateByCpfp(any(), anyOrNull(), anyOrNull())).thenReturn("child")

        assertEquals("child", sut.accelerateByCpfp("parentTxid", 5uL))

        // Without an address the node takes its next change address, which it gives to nobody.
        verify(onchainPayment).accelerateByCpfp(eq("parentTxid"), anyOrNull(), isNull())
        verify(onchainPayment, never()).newAddress()
    }

    @Test
    fun `a CPFP boost waits for the wallet sync in progress`() = runBlocking<Unit> {
        val ldk = newSingleThreadDispatcher("test-cpfp-ldk")
        val io = newSingleThreadDispatcher("test-cpfp-io")
        val sut = createService(ldkDispatcher = ldk, ioDispatcher = io)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        whenever(node.syncWallets()).doAnswer {
            syncStarted.countDown()
            releaseSync.await()
        }
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        try {
            val sync = launch(Dispatchers.Default) { sut.sync() }
            assertTrue(syncStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            val boostStarted = CountDownLatch(1)
            val boost = async(Dispatchers.Default) {
                boostStarted.countDown()
                runSuspendCatching { sut.accelerateByCpfp("parentTxid", 5uL) }
            }
            assertTrue(boostStarted.await(VERIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            delay(RELEASE_GATE_PROBE_MS)
            // The CPFP child is built from the wallet state, so it must not start before the sync ends
            verify(node, never()).onchainPayment()

            releaseSync.countDown()
            withTimeout(STOP_BOUND_MS) {
                sync.join()
                boost.await()
            }
            verify(node).onchainPayment()
        } finally {
            releaseSync.countDown()
            ldk.close()
            io.close()
        }
    }

    // Regression: a cancelled caller must not abandon teardown, leaving the rust node to the GC finalizer
    @Test
    fun `stop completes teardown when the caller is cancelled`() = test {
        val job = launch { sut.stop() }

        job.cancelAndJoin()

        verify(node).destroy()
        assertNull(sut.node)
    }

    // Regression: cancelling while the listener is still winding down must not skip native teardown
    @Test
    fun `stop completes teardown when cancelled during listener cleanup`() = test {
        val listenerEntered = CompletableDeferred<Unit>()
        val listenerCleanup = CompletableDeferred<Unit>()
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            listenerEntered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { listenerCleanup.await() }
            }
        }
        sut.startEventListener()
        listenerEntered.await()

        val stopJob = launch { sut.stop() }
        stopJob.cancel()
        listenerCleanup.complete(Unit)
        stopJob.join()
        testScheduler.advanceUntilIdle()

        verify(node).stop()
        verify(node).destroy()
        assertNull(sut.node)
    }

    // Regression: an external stop (not from inside a handler) must cancel AND join the listener, so
    // the loop has fully exited before teardown — the counterpart to the handler-triggered skip.
    @Test
    fun `external stop cancels and joins the running listener`() = test {
        val listening = CompletableDeferred<Unit>()
        val listenerExited = CompletableDeferred<Unit>()
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            listening.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                listenerExited.complete(Unit)
            }
        }
        sut.startEventListener()
        listening.await() // listener is parked inside nextEventAsync

        sut.stop()

        // stop() returned, so cancelAndJoin completed: the listener has exited, not been left running.
        assertTrue(listenerExited.isCompleted)
        verify(node).destroy()
    }

    // Regression: a stop requested from inside an event handler runs on the listener job, so joining
    // that job would deadlock; teardown must still complete
    @Test
    fun `stop from within an event handler completes teardown without deadlock`() = test {
        val event = Event.PaymentSuccessful(null, "hash", null, null)
        // Gate the first event so startEventListener returns and assigns listenerJob before the
        // handler runs; otherwise the eager test dispatcher would hide the self-join.
        val releaseEvent = CompletableDeferred<Event>()
        var delivered = false
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            // A second poll would be on the node destroy() already freed; the loop must exit instead.
            check(!delivered) { "polled the node after teardown freed it" }
            delivered = true
            releaseEvent.await()
        }
        // The handler stops the node from inside the listener job; the loop then exits on the flag.
        val handler: NodeEventHandler = { sut.stop() }

        sut.startEventListener(handler)
        releaseEvent.complete(event)
        testScheduler.advanceUntilIdle()

        // timeout() is kept as a guard: the LDK queue is injected here, so teardown completes on
        // virtual time, but the arguments cost nothing if a future path completes off it.
        // Without the self-join guard, stop() would deadlock and node.stop() would never run.
        verify(node, timeout(VERIFY_TIMEOUT_MS)).stop()
        verify(node, timeout(VERIFY_TIMEOUT_MS)).destroy()
        // The loop re-checks its guard after the handler returns instead of polling the freed node.
        verify(node, times(1)).nextEventAsync()
    }

    // Regression: startEventListener() also joins listenerJob, so a re-arm requested from inside a
    // handler (e.g. LightningRepo.start on an already-running node) would self-cancel the listener
    // it runs on — its CancellationException swallowed by runCatching — silently killing it. The
    // listener must survive the re-arm and keep delivering events.
    @Test
    fun `startEventListener from within a handler keeps the listener running`() = test {
        // Gate the first event so the outer startEventListener returns and assigns listenerJob before
        // the handler re-arms; otherwise the eager test dispatcher leaves listenerJob null and hides it.
        val firstEvent = CompletableDeferred<Event>()
        val secondEvent = CompletableDeferred<Event>()
        var polls = 0
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            if (++polls == 1) firstEvent.await() else secondEvent.await()
        }
        var handlerCalls = 0
        val handler: NodeEventHandler = {
            when (++handlerCalls) {
                1 -> sut.startEventListener { } // re-arm from inside the listener; must not kill it
                2 -> sut.stop() // reached only if the listener survived; also terminates the loop
            }
        }

        sut.startEventListener(handler)
        firstEvent.complete(Event.PaymentSuccessful(null, "h1", null, null))
        secondEvent.complete(Event.PaymentSuccessful(null, "h2", null, null))
        testScheduler.advanceUntilIdle()

        // Reached only if the second event was delivered, i.e. the re-arm did not kill the listener.
        verify(node, timeout(VERIFY_TIMEOUT_MS)).stop()
        verify(node, timeout(VERIFY_TIMEOUT_MS)).destroy()
    }

    // Regression: stop() nulls listenerJob while the old loop is still unwinding, so a racing start()
    // can install a new node and re-arm shouldListenForEvents before the old loop returns. The loop
    // must key on node identity and exit, not poll the node the previous teardown freed.
    @Test
    fun `listener stops polling the old node once a new node is swapped in`() = test {
        val newNode = mock<Node>()
        val releaseEvent = CompletableDeferred<Event>()
        var delivered = false
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            check(!delivered) { "polled the stale node after it was swapped out" }
            delivered = true
            releaseEvent.await()
        }
        // Simulate a concurrent start(): swap in a new node with the listener flag still on.
        val handler: NodeEventHandler = { sut.node = newNode }

        sut.startEventListener(handler)
        releaseEvent.complete(Event.PaymentSuccessful(null, "hash", null, null))
        testScheduler.advanceUntilIdle()

        verify(node, times(1)).nextEventAsync()
        verify(newNode, never()).nextEventAsync()
    }

    @Test
    fun `listener stops without delivering an event the node refuses to mark handled`() = test {
        val event = Event.PaymentSuccessful(null, "hash", null, null)
        whenever(node.nextEventAsync()).thenReturn(event)
        whenever(node.nextEvent()).thenReturn(event)
        whenever(node.eventHandled()).thenThrow(IllegalStateException("refused"))
        val status = mock<NodeStatus> { on { isRunning } doReturn false }
        whenever(node.status()).thenReturn(status)
        var delivered = 0

        sut.startEventListener { delivered++ }
        testScheduler.advanceUntilIdle()

        assertEquals(0, delivered)
        verify(node, times(1)).nextEventAsync()
    }

    @Test
    fun `listener delivers an event that left the queue although marking it handled failed`() = test {
        val event = Event.PaymentSuccessful(null, "hash", null, null)
        var polls = 0
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            if (polls++ == 0) event else awaitCancellation()
        }
        whenever(node.eventHandled()).thenThrow(IllegalStateException("persistence failed"))
        var delivered = 0

        sut.startEventListener { delivered++ }
        testScheduler.advanceUntilIdle()

        assertEquals(1, delivered)
        sut.stop()
    }

    @Test
    fun `listener keeps running when an equal event follows a failed write on a running node`() = test {
        val event = Event.PaymentSuccessful(null, "hash", null, null)
        var polls = 0
        whenever(node.nextEventAsync()).doSuspendableAnswer {
            if (polls++ == 0) event else awaitCancellation()
        }
        whenever(node.nextEvent()).thenReturn(event)
        whenever(node.eventHandled()).thenThrow(IllegalStateException("persistence failed"))
        val status = mock<NodeStatus> { on { isRunning } doReturn true }
        whenever(node.status()).thenReturn(status)
        var delivered = 0

        sut.startEventListener { delivered++ }
        testScheduler.advanceUntilIdle()

        assertEquals(1, delivered)
        assertEquals(2, polls)
        sut.stop()
    }

    @Test
    fun `a node counts as stopped only once a start was tried on it`() = test {
        val status = mock<NodeStatus> { on { isRunning } doReturn false }
        whenever(node.status()).thenReturn(status)
        val wasStoppedBeforeStart = sut.hasStoppedNode

        sut.start()

        assertEquals(false, wasStoppedBeforeStart)
        assertEquals(true, sut.hasStoppedNode)
    }

    @Test
    fun `a node the app is stopping does not count as stopped by itself`() = test {
        val status = mock<NodeStatus> { on { isRunning } doReturn false }
        whenever(node.status()).thenReturn(status)
        sut.start()
        var wasStoppedDuringStop: Boolean? = null
        whenever(node.stop()).thenAnswer { wasStoppedDuringStop = sut.hasStoppedNode }

        sut.stop()

        assertEquals(false, wasStoppedDuringStop)
    }

    private class GateFixture(
        scope: CoroutineScope,
        val gated: LightningService,
        val destroyGate: CountDownLatch,
        val destroyed: AtomicBoolean,
    ) : CoroutineScope by scope

    // Runs [block] against a LightningService on real dispatchers whose node.destroy() blocks on
    // destroyGate, so the release gate can be observed. Real dispatchers + a controllably delayed
    // destroy() are exactly the setup the gate needs to be tested independently of virtual time.
    private fun runGateTest(block: suspend GateFixture.() -> Unit) = runBlocking {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        val io = newSingleThreadDispatcher("test-gate-io")
        val bg = newSingleThreadDispatcher("test-gate-bg")
        val gated = LightningService(
            bg,
            io,
            keychain,
            vssStoreIdProvider,
            settingsStore,
            watchOnlyAccountStore,
            loggerLdk,
            watchOnlyAccountLifecycleCoordinator,
            mock<NodeStopWork>(),
        )
        gated.node = node
        val destroyGate = CountDownLatch(1)
        val destroyed = AtomicBoolean(false)
        whenever(node.destroy()).thenAnswer {
            destroyGate.await()
            destroyed.set(true)
        }
        try {
            GateFixture(this, gated, destroyGate, destroyed).block()
        } finally {
            destroyGate.countDown() // release any wedged destroy so the io thread can exit
            io.close()
            bg.close()
        }
    }

    // Regression: destructive storage work must wait for the previous node's release (free_node) so
    // native lifetimes never overlap. Also pins (d): stop() returns within its bound despite the wedge.
    @Test
    fun `resetNetworkGraph waits for the previous node release to finish`() = runGateTest {
        withTimeout(STOP_BOUND_MS) { gated.stop() } // stop returns within its bound though destroy() is wedged

        val resetDone = CompletableDeferred<Unit>()
        launch(Dispatchers.Default) {
            gated.resetNetworkGraph(walletIndex = 0)
            resetDone.complete(Unit)
        }

        delay(RELEASE_GATE_PROBE_MS)
        assertFalse(resetDone.isCompleted) // gate holds while the release is still draining
        assertFalse(destroyed.get())

        destroyGate.countDown()
        resetDone.await()
        assertTrue(destroyed.get()) // release finished before resetNetworkGraph proceeded
    }

    // Regression (b): wipeStorage deletes storage and must wait for the release just like the rebuild.
    @Test
    fun `wipeStorage waits for the previous node release to finish`() = runGateTest {
        withTimeout(STOP_BOUND_MS) { gated.stop() }

        val wipeDone = CompletableDeferred<Unit>()
        launch(Dispatchers.Default) {
            gated.wipeStorage(walletIndex = 0)
            wipeDone.complete(Unit)
        }

        delay(RELEASE_GATE_PROBE_MS)
        assertFalse(wipeDone.isCompleted)
        assertFalse(destroyed.get())

        destroyGate.countDown()
        wipeDone.await()
        assertTrue(destroyed.get())
    }

    // Regression (a): the rebuild path (setup) must wait for the release before building a new node.
    @Test
    fun `setup waits for the previous node release before rebuilding`() = runGateTest {
        withTimeout(STOP_BOUND_MS) { gated.stop() }

        val setupDone = CompletableDeferred<Result<Unit>>()
        launch(Dispatchers.Default) {
            setupDone.complete(runCatching { gated.setup(walletIndex = 0) })
        }

        delay(RELEASE_GATE_PROBE_MS)
        assertFalse(setupDone.isCompleted) // gate blocks the rebuild while the release drains

        destroyGate.countDown()
        setupDone.await() // proceeds once released (build then fails on the mocked deps, which is fine)
    }

    @Test
    fun `wipeStorage reports a refused local delete and succeeds after access is restored`() = runGateTest {
        gated.node = null
        val directory = File(Env.ldkStoragePath(0)).apply { mkdirs() }
        val sentinel = File(directory, "retained-node-state").apply { writeText("test-data") }
        assertTrue(directory.setWritable(false, false))
        try {
            assertFailsWith<AppError> { gated.wipeStorage(0) }
            assertTrue(sentinel.exists())
        } finally {
            assertTrue(directory.setWritable(true, true))
        }
        gated.wipeStorage(0)
        assertFalse(directory.exists())
    }

    // Regression (c): with no pending release the gate must add no latency.
    @Test
    fun `wipeStorage proceeds immediately when no release is pending`() = runGateTest {
        gated.node = null // no stop() has run, so releaseJob is null

        withTimeout(RELEASE_GATE_PROBE_MS) { gated.wipeStorage(walletIndex = 0) } // completes without waiting
    }

    // Regression: a stuck free_node must not block rebuilds forever; the gate throws once bounded out.
    @Test
    fun `awaitNodeRelease throws when the release never finishes`() = runGateTest {
        withTimeout(STOP_BOUND_MS) { gated.stop() } // release launched; destroy() stays wedged (never counted down)

        val error = runCatching { gated.awaitNodeRelease(timeout = SHORT_GATE_TIMEOUT) }.exceptionOrNull()

        assertTrue(error is ServiceError.NodeReleaseTimeout)
    }

    // Regression: a failing node stop must still release the handle instead of rethrowing and leaking it
    @Test
    fun `stop destroys the node handle when node stop throws`() = test {
        whenever(node.stop()).thenThrow(NodeException.ConnectionFailed("boom"))

        sut.stop()

        verify(node).destroy()
        assertNull(sut.node)
    }

    // Regression: destroying twice would surface later as IllegalStateException from callWithPointer
    @Test
    fun `consecutive stop calls destroy the handle only once`() = test {
        sut.stop()
        sut.stop()

        verify(node, times(1)).destroy()
    }

    @Test
    fun `account configs include enabled active and authorizing accounts for current wallet`() {
        val enabled = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        val disabled = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = false)
        val otherWallet = watchOnlyAccount(accountIndex = 3, walletIndex = 1, enabled = true)
        val pending = watchOnlyAccount(accountIndex = 4, walletIndex = 0, enabled = true)
            .copy(setupState = WatchOnlyAccountSetupState.PendingDelivery)
        val authorizing = watchOnlyAccount(accountIndex = 5, walletIndex = 0, enabled = true)
            .copy(setupState = WatchOnlyAccountSetupState.Authorizing)

        val configs = enabledOnchainWalletAccountConfigs(
            records = listOf(enabled, disabled, otherWallet, pending, authorizing),
            walletIndex = 0,
        )

        assertEquals(listOf(1u, 5u), configs.map { it.accountIndex })
        assertEquals(listOf(enabled.xpub, authorizing.xpub), configs.map { it.xpub })
    }

    @Test
    fun `node config trusts no peer for zero-conf or force-close broadcasts`() {
        val lspNodeIds = listOf("lspNodeId")
        val base = Config(
            storageDirPath = "",
            network = Network.REGTEST,
            listeningAddresses = null,
            announcementAddresses = null,
            nodeAlias = null,
            trustedPeers0conf = lspNodeIds,
            probingLiquidityLimitMultiplier = 3uL,
            anchorChannelsConfig = AnchorChannelsConfig(
                trustedPeersNoReserve = lspNodeIds,
                perChannelReserveSats = 25_000uL
            ),
            routeParameters = null,
            scoringFeeParams = null,
            scoringDecayParams = null,
            includeUntrustedPendingInSpendable = false,
            addressType = AddressType.NATIVE_SEGWIT,
            addressTypesToMonitor = emptyList(),
            onchainWalletAccounts = emptyList(),
        )

        val config = nodeConfig(base = base, storageDirPath = "ldk")

        assertTrue(config.trustedPeers0conf.isEmpty())
        assertEquals(emptyList(), config.anchorChannelsConfig?.trustedPeersNoReserve)
        assertEquals(1uL, config.anchorChannelsConfig?.perChannelReserveSats)
    }

    @Test
    fun `node config loads no paykit server account at build`() {
        val base = buildConfig(listOf(OnchainWalletAccountConfig(AddressType.NATIVE_SEGWIT, 1u, "xpub-1")))

        val config = nodeConfig(base = base, storageDirPath = "ldk")

        assertTrue(config.onchainWalletAccounts.isEmpty())
    }

    @Test
    fun `idle peers are stored peers with no channel and no claimable balance`() {
        val peers = listOf(
            peer("idle"),
            peer("withChannel"),
            peer("withClaim"),
            peer("notStored", isPersisted = false),
        )
        val channels = listOf(createChannelDetails().copy(counterpartyNodeId = "withChannel"))
        val claims = listOf(
            LightningBalance.ClaimableAwaitingConfirmations(
                channelId = "closed",
                counterpartyNodeId = "withClaim",
                amountSatoshis = 1_000uL,
                confirmationHeight = 100u,
                source = BalanceSource.HOLDER_FORCE_CLOSED,
            ),
        )

        val idle = idlePeerIds(peers, channels, claims, pendingSweeps = emptyList())

        assertEquals(listOf("idle"), idle)
    }

    @Test
    fun `no peer is idle while a closed channel awaits its sweep`() {
        val sweeps = listOf(PendingSweepBalance.PendingBroadcast(channelId = "closed", amountSatoshis = 1_000uL))

        val idle = idlePeerIds(listOf(peer("idle")), emptyList(), emptyList(), sweeps)

        assertTrue(idle.isEmpty())
    }

    private fun peer(nodeId: String, isPersisted: Boolean = true) =
        PeerDetails(nodeId = nodeId, address = "127.0.0.1:9735", isPersisted = isPersisted, isConnected = true)

    @Test
    fun `reconciliation pre-reveals index 999 for an already tracked authorizing account`() = test {
        val account = watchOnlyAccount(accountIndex = 5, walletIndex = 0, enabled = true)
            .copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        val onchainPayment = mock<OnchainPayment>()
        val status = mock<NodeStatus>()
        whenever(node.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 5u))
        )
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.status()).thenReturn(status)
        whenever(status.isRunning).thenReturn(true)

        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(listOf(account), emptyList()),
        )

        sut.reconcileWatchOnlyAccounts()

        verify(node, never()).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 5u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            5u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node).syncWallets()
    }

    @Test
    fun `only an enabled account of the current wallet queues the account worker`() = test {
        val otherWallet = watchOnlyAccount(accountIndex = 1, walletIndex = 1, enabled = true)
        val disabled = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = false)
        val enabled = watchOnlyAccount(accountIndex = 3, walletIndex = 0, enabled = true)
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(listOf(otherWallet, disabled), emptyList()),
            WatchOnlyAccountReconciliationState(listOf(otherWallet, disabled, enabled), emptyList()),
        )

        assertFalse(sut.hasTrackedWatchOnlyAccounts())
        assertTrue(sut.hasTrackedWatchOnlyAccounts())
    }

    @Test
    fun `the tracked account check waits for an approval holding the account lock`() = test {
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(emptyList(), emptyList()),
        )
        val release = CompletableDeferred<Unit>()
        val holder = launch { watchOnlyAccountLifecycleCoordinator.withLock { release.await() } }
        testScheduler.runCurrent()

        val check = async { sut.hasTrackedWatchOnlyAccounts() }
        testScheduler.runCurrent()
        assertFalse(check.isCompleted)

        release.complete(Unit)
        holder.join()
        assertFalse(check.await())
    }

    @Test
    fun `a pending removal alone queues the account worker`() = test {
        val removedAccount = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(
                accounts = emptyList(),
                accountsPendingRemoval = listOf(removedAccount),
            ),
        )

        assertTrue(sut.hasTrackedWatchOnlyAccounts())
    }

    @Test
    fun `restore reconciliation unloads replaced account and loads restored account`() = test {
        val replacedAccount = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        val restoredAccount = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = true)
        val trackedAccounts = mutableListOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u))
        val onchainPayment = mock<OnchainPayment>()
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(
                accounts = listOf(restoredAccount),
                accountsPendingRemoval = listOf(replacedAccount),
            ),
        )
        whenever(node.listOnchainWalletAccounts()).thenAnswer { trackedAccounts.toList() }
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        doAnswer {
            trackedAccounts.remove(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u))
            Unit
        }
            .whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        doAnswer { trackedAccounts += OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u) }
            .whenever(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u, restoredAccount.xpub)

        sut.reconcileWatchOnlyAccounts(syncAfterReconcile = false)

        assertEquals(listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u)), trackedAccounts)
        verify(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u, restoredAccount.xpub)
        verify(watchOnlyAccountStore).completeReconciliation(walletIndex = 0)
    }

    @Test
    fun `restore reconciliation completes removals once unloaded even when a load fails`() = test {
        val replacedAccount = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        val restoredAccount = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = true)
        val trackedAccounts = mutableListOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u))
        val onchainPayment = mock<OnchainPayment>()
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(
                accounts = listOf(restoredAccount),
                accountsPendingRemoval = listOf(replacedAccount),
            ),
        )
        whenever(node.listOnchainWalletAccounts()).thenAnswer { trackedAccounts.toList() }
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        doAnswer {
            trackedAccounts.remove(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u))
            Unit
        }
            .whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        doAnswer {
            error("add failed")
        }.whenever(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u, restoredAccount.xpub)

        assertTrue(runCatching { sut.reconcileWatchOnlyAccounts(syncAfterReconcile = false) }.isFailure)

        assertTrue(trackedAccounts.isEmpty())
        verify(watchOnlyAccountStore).completeReconciliation(walletIndex = 0)
    }

    @Test
    fun `release never adds an unconfirmed wallet coin`() = test {
        val original = releaseCoin("11", 1_200uL)
        val unconfirmed = releaseCoin("33", 90_000uL)
        // The original's coin alone cannot fund the release; any set with the extra coin can.
        stubRelease(
            coins = listOf(original, unconfirmed),
            confirmedTxids = emptySet(),
            funds = { utxos -> unconfirmed in utxos },
        )

        val prepared = runCatching { sut.prepareRelease(releaseAttempt(original), "bcrt1qrelease") }.getOrNull()

        val spent = prepared?.receipt?.inputs.orEmpty().map { it.txid }
        assertFalse(
            unconfirmed.outpoint.txid in spent,
            "Release spends an unconfirmed coin; nodes holding a candidate reject it (BIP125 rule 2)",
        )
    }

    @Test
    fun `release adds confirmed wallet coins largest first until they fund it`() = test {
        val original = releaseCoin("11", 1_200uL)
        val large = releaseCoin("22", 50_000uL)
        val medium = releaseCoin("33", 40_000uL)
        val dust = releaseCoin("44", 600uL)
        val coins = listOf(dust, original, medium, large)
        stubRelease(
            coins = coins,
            confirmedTxids = coins.map { it.outpoint.txid }.toSet(),
            funds = { utxos -> utxos.sumOf { it.valueSats } >= 80_000uL },
        )

        val prepared = sut.prepareRelease(releaseAttempt(original), "bcrt1qrelease")

        // The original's coin alone and with the largest coin both fall short; the next set pays without the dust.
        assertEquals(listOf(original, large, medium).map { it.outpoint.txid }, prepared.receipt.inputs.map { it.txid })
        assertEquals("bcrt1qrelease", prepared.receipt.address)
        assertTrue(requireNotNull(prepared.receipt.miningFeeSats) > RELEASE_CANDIDATE_FEE)
    }

    @Test
    fun `reconciliation loads the other accounts when the node rejects one`() = test {
        val rejected = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        val accepted = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = true)
        val onchainPayment = mock<OnchainPayment>()
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(listOf(rejected, accepted), emptyList()),
        )
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        doThrow(NodeException.InvalidSeedBytes("xpub mismatch"))
            .whenever(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, rejected.xpub)

        assertTrue(runCatching { sut.reconcileWatchOnlyAccounts(syncAfterReconcile = false) }.isFailure)

        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u, accepted.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            2u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
    }

    @Test
    fun `wallet sync leaves paykit server accounts to the worker`() = test {
        val account = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(listOf(account), emptyList()),
        )

        sut.sync()

        verify(node, never()).addOnchainWalletAccount(any(), any(), any())
        verify(node).syncWallets()
    }

    @Test
    fun `reconciliation skips an account whose tracking was turned off while others loaded`() = test {
        val first = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        val second = watchOnlyAccount(accountIndex = 2, walletIndex = 0, enabled = true)
        var accounts = listOf(first, second)
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenAnswer {
            WatchOnlyAccountReconciliationState(accounts, emptyList())
        }
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(mock<OnchainPayment>())
        doAnswer { accounts = listOf(first, second.copy(isTrackingEnabled = false)) }
            .whenever(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, first.xpub)

        sut.reconcileWatchOnlyAccounts(syncAfterReconcile = false)

        verify(node, never()).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 2u, second.xpub)
    }

    @Test
    fun `reconciliation skips a node that was released while it waited`() = test {
        val account = watchOnlyAccount(accountIndex = 1, walletIndex = 0, enabled = true)
        whenever(watchOnlyAccountStore.loadReconciliationState()).thenAnswer {
            sut.node = null
            WatchOnlyAccountReconciliationState(listOf(account), emptyList())
        }

        assertFalse(sut.reconcileWatchOnlyAccounts(syncAfterReconcile = false))

        verify(node, never()).listOnchainWalletAccounts()
        verify(node, never()).addOnchainWalletAccount(any(), any(), any())
    }

    private fun buildConfig(accounts: List<OnchainWalletAccountConfig>) = Config(
        storageDirPath = "",
        network = Network.REGTEST,
        listeningAddresses = null,
        announcementAddresses = null,
        nodeAlias = null,
        trustedPeers0conf = emptyList(),
        probingLiquidityLimitMultiplier = 1uL,
        anchorChannelsConfig = null,
        routeParameters = null,
        scoringFeeParams = null,
        scoringDecayParams = null,
        includeUntrustedPendingInSpendable = false,
        addressType = AddressType.NATIVE_SEGWIT,
        addressTypesToMonitor = emptyList(),
        onchainWalletAccounts = accounts,
    )

    private fun watchOnlyAccount(accountIndex: Int, walletIndex: Int, enabled: Boolean) = WatchOnlyAccountRecord(
        id = "account-$accountIndex",
        walletIndex = walletIndex,
        accountIndex = accountIndex,
        addressType = "nativeSegwit",
        xpub = "xpub-$accountIndex",
        requestFingerprint = "request-$accountIndex",
        createdAt = 1,
        name = "Account $accountIndex",
        isTrackingEnabled = enabled,
        setupState = WatchOnlyAccountSetupState.Active,
    )

    @Test
    fun `release falls back to every confirmed wallet coin`() = test {
        val original = releaseCoin("11", 1_200uL)
        val large = releaseCoin("22", 50_000uL)
        val small = releaseCoin("33", 5_000uL)
        val coins = listOf(original, small, large)
        stubRelease(
            coins = coins,
            confirmedTxids = coins.map { it.outpoint.txid }.toSet(),
            funds = { utxos -> utxos.size == coins.size },
        )

        val prepared = sut.prepareRelease(releaseAttempt(original), "bcrt1qrelease")

        assertEquals(listOf(original, large, small).map { it.outpoint.txid }, prepared.receipt.inputs.map { it.txid })
    }

    @Test
    fun `release drops what it prepared at a fee too low to replace the original`() = test {
        val original = releaseCoin("11", 50_000uL)
        val prepared = stubRelease(
            coins = listOf(original),
            confirmedTxids = setOf(original.outpoint.txid),
            miningFees = listOf(RELEASE_CANDIDATE_FEE, RELEASE_CANDIDATE_FEE + 1uL),
            funds = { true },
        )

        sut.prepareRelease(releaseAttempt(original), "bcrt1qrelease")

        assertEquals(2, prepared.size)
        verify(prepared.first()).destroy()
        verify(prepared.last(), never()).destroy()
    }

    private fun paidSend(hash: String = PAID_HASH) = PaymentDetails(
        id = PAID_HASH,
        kind = PaymentKind.Bolt11(hash = hash, preimage = "pre", secret = null, description = null, bolt11 = null),
        amountMsat = 1_000_000uL,
        feePaidMsat = 0uL,
        direction = PaymentDirection.OUTBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = 100uL,
    )

    private fun releaseCoin(byte: String, valueSats: ULong) = SpendableUtxo(OutPoint(byte.repeat(32), 0u), valueSats)

    /**
     * Prepares a release from the coins it is handed, failing like a short wallet unless [funds] says they pay.
     * Returns the ones it prepared so far, each at the next of the [miningFees].
     */
    private fun stubRelease(
        coins: List<SpendableUtxo>,
        confirmedTxids: Set<String>,
        miningFees: List<ULong> = listOf(RELEASE_CANDIDATE_FEE + 1_000uL),
        funds: (List<SpendableUtxo>) -> Boolean,
    ): List<NativePreparedOnchainSend> {
        val prepared = mutableListOf<NativePreparedOnchainSend>()
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(onchainPayment.listSpendableOutputs()).thenReturn(coins)
        whenever(node.listPayments()).thenReturn(
            coins.map { onchainPaymentDetails(it, confirmed = it.outpoint.txid in confirmedTxids) },
        )
        whenever(onchainPayment.prepareSendToAddress(any(), any(), any(), anyOrNull())).thenAnswer { call ->
            val utxos = call.getArgument<List<SpendableUtxo>?>(3).orEmpty()
            if (!funds(utxos)) throw ServiceError.NodeNotSetup()
            mock<NativePreparedOnchainSend>().also {
                whenever(it.txid()).thenReturn("66".repeat(32))
                whenever(it.inputs()).thenReturn(utxos.map { utxo -> utxo.outpoint })
                whenever(it.recipientAmountSats()).thenReturn(1_000uL)
                whenever(it.miningFeeSats()).thenReturn(miningFees.getOrElse(prepared.size) { miningFees.last() })
                prepared += it
            }
        }
        return prepared
    }

    private fun onchainPaymentDetails(coin: SpendableUtxo, confirmed: Boolean) = PaymentDetails(
        id = coin.outpoint.txid,
        kind = PaymentKind.Onchain(
            coin.outpoint.txid,
            if (confirmed) {
                ConfirmationStatus.Confirmed(blockHash = "00".repeat(32), height = 100u, timestamp = 100uL)
            } else {
                ConfirmationStatus.Unconfirmed
            },
        ),
        amountMsat = coin.valueSats * 1_000uL,
        feePaidMsat = 0uL,
        direction = PaymentDirection.INBOUND,
        status = if (confirmed) PaymentStatus.SUCCEEDED else PaymentStatus.PENDING,
        latestUpdateTimestamp = 100uL,
    )

    private fun releaseAttempt(original: SpendableUtxo) = OnchainSendAttempt(
        walletId = WalletScope.default,
        attemptId = "attempt",
        requestId = null,
        orderId = null,
        address = "bcrt1qpayee",
        amountSats = 600uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 10uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        txid = RELEASE_CANDIDATE,
        originalInputs = listOf(OnchainSendInput(original.outpoint.txid, original.outpoint.vout)),
        candidateTxids = listOf(RELEASE_CANDIDATE),
        candidateFeeRates = mapOf(RELEASE_CANDIDATE to 10uL),
        candidateMiningFees = mapOf(RELEASE_CANDIDATE to RELEASE_CANDIDATE_FEE),
    )

    private companion object {
        val RELEASE_CANDIDATE = "55".repeat(32)
        const val RELEASE_CANDIDATE_FEE = 1_410uL
        const val PAID_HASH = "hash"
    }
}
