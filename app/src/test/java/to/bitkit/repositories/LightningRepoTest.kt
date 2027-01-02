package to.bitkit.repositories

import androidx.datastore.core.DataStore
import app.cash.turbine.test
import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SparkHtlcDetails
import breez_sdk_spark.SparkHtlcStatus
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.BlocktankException
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtInfoOnchain
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlException
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import com.synonym.vssclient.VssItem
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.AddressTypeBalance
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BuildException
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PeerDetails
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.Mockito.after
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkSendAttempt
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WatchLinkData
import to.bitkit.data.WatchLinkStore
import to.bitkit.data.addLdkSendHash
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.di.RepoModule
import to.bitkit.env.Env
import to.bitkit.ext.createChannelDetails
import to.bitkit.ext.of
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.ElectrumServer
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.OpenChannelResult
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.QuickPayLedgerRecord
import to.bitkit.models.QuickPayRecordPhase
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.services.ActivityService
import to.bitkit.services.BlocktankService
import to.bitkit.services.CoreService
import to.bitkit.services.ElectrumProbeError
import to.bitkit.services.ElectrumProbeService
import to.bitkit.services.LightningService
import to.bitkit.services.LnurlService
import to.bitkit.services.NetworkGraphInfo
import to.bitkit.services.NodeEventHandler
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.SparkError
import to.bitkit.services.SparkEvent
import to.bitkit.services.SparkService
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitMethodJournal
import to.bitkit.services.paykit.PaykitPaymentPlanStage
import to.bitkit.services.paykit.PaykitRailNotSent
import to.bitkit.services.paykit.PaykitSavingsRetry
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.GivenAddressFixture
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleSparkRepo
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import to.bitkit.utils.UrlValidator
import to.bitkit.utils.asNodeException
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import breez_sdk_spark.PaymentDetails as SparkPaymentDetails
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus
import breez_sdk_spark.PaymentType as SparkPaymentType
import org.lightningdevkit.ldknode.AddressType as LdkAddressType
import org.lightningdevkit.ldknode.Network as LdkNetwork

@OptIn(kotlin.time.ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class LightningRepoTest : BaseUnitTest() {
    companion object {
        private const val NO_USABLE_CHANNELS_FEEDBACK_DELAY_MS = 2_500L

        /** Mirrors the interval at which `LightningRepo.waitForUsableChannels` re-reads the channels. */
        private val CHANNELS_USABLE_POLL_DELAY = 1.seconds

        /** Mirrors how long `LightningRepo.waitForUsableChannels` polls before giving up. */
        private val CHANNELS_USABLE_TIMEOUT = 15.seconds

        private const val BACKGROUND_STOP_DELAY_MS = 5_000L

        /** Mirrors the bounded start retry delay `LightningRepo.startNode` waits before its one retry. */
        private const val START_RETRY_DELAY_MS = 2_000L

        /** Mirrors the most `LightningRepo.startNode` waits for the one-time legacy routing data cleanup. */
        private const val LEGACY_ROUTING_DATA_CLEANUP_TIMEOUT_MS = 5_000L

        /** The most a test's blocked VSS call holds its thread when the test fails before releasing it. */
        private const val BLOCKED_VSS_CALL_MAX_WAIT_MS = 10_000L

        /** How long a released VSS call gets to return before its cancelled job is checked. */
        private const val LINGERING_VSS_JOB_SETTLE_MS = 300L

        private const val EXIT_FUNDING_ADDRESS = "bcrt1qexitfunding"
        private val RELEASE_TXID = "77".repeat(32)
        private const val SAVINGS_ADDRESS = "bcrt1qsavings"

        private val VSS_SCHEMA_V1 = VssItem(key = "vss_schema_version", value = byteArrayOf(1, 0), version = 1)
    }

    private lateinit var sut: LightningRepo

    private val lightningService = mock<LightningService>()
    private val sparkRepo = idleSparkRepo()
    private val settingsStore = mock<SettingsStore>()
    private val coreService = mock<CoreService>()
    private val keychain = mock<Keychain>()
    private val cacheStore = mock<CacheStore>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val onchainSendAttemptStore = mock<OnchainSendAttemptStore>()
    private val lnurlService = mock<LnurlService>()
    private val connectivityRepo = mock<ConnectivityRepo>()
    private val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
    private val vssBackupClientLdk = mock<VssBackupClientLdk>()
    private val vssClients = VssClientCoordinator()
    private val electrumProbeService = mock<ElectrumProbeService>()
    private val watchOnlyAccountsWork = mock<WatchOnlyAccountsWork>()
    private val nodeStopWork = mock<NodeStopWork>()
    private var addressReservationRepo = mock<PrivatePaykitAddressReservationRepo> {
        on { nextSavingsAddress() } doReturn Result.success(SAVINGS_ADDRESS)
    }
    private val urlValidator = UrlValidator { Result.success(Unit) }
    private val probePaymentA = "probe-payment-a"
    private val probePaymentB = "probe-payment-b"
    private val probeHashA = "probe-hash-a"
    private val probeHashB = "probe-hash-b"
    private val restoredAt = 1_800_000_000L
    private val probeNodeId = "02abcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdef12"

    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private var releasesPrepared = 0
    private var releasesBroadcast = 0
    private var releasesDropped = 0

    @get:Rule
    val exitStorage = TemporaryFolder()

    @Before
    fun setUp() = runBlocking {
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()))
            .thenReturn(Unit)
        whenever(lightningService.start(anyOrNull(), any())).thenReturn(Unit)
        whenever(lightningService.hasTrackedWatchOnlyAccounts()).thenReturn(false)
        whenever { electrumProbeService.probe(any(), any()) }.thenReturn(Result.success(Unit))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(connectivityRepo.isOnline).thenReturn(isOnline)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(true)
        whenever(lightningService.isLegacyRoutingDataCleared(any())).thenReturn(true)
        whenever(lightningService.isOwnInvoice(any())).thenReturn(false)
        sut = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = onchainSendAttemptStore,
            connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients,
            urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
    }

    @Test
    fun `hasAdditionalWallets counts wallets besides the primary and reports a failed read`() = test {
        val primary = OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 0u)
        val derived = OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 1u)

        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(listOf(primary))
        assertEquals(false, sut.hasAdditionalWallets().getOrNull())

        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(listOf(primary, derived))
        assertEquals(true, sut.hasAdditionalWallets().getOrNull())

        whenever(lightningService.listOnchainWalletAccounts()).thenAnswer { throw ServiceError.NodeNotSetup() }
        assertTrue(sut.hasAdditionalWallets().isFailure)
    }

    private suspend fun startNodeForTesting() {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.sync()).thenReturn(Unit)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        val result = sut.start()
        assertTrue(result.isSuccess)
        // Simulate successful sync to set isSyncHealthy = true
        sut.sync()
    }

    @Test
    fun `a fee that can't be priced falls back to a placeholder only when allowed`() = test {
        val rates = FeeRates(fast = 7u, mid = 4u, slow = 1u)
        whenever(lightningService.calculateTotalFee(any(), any(), any(), anyOrNull()))
            .doSuspendableAnswer { throw NodeException.InsufficientFunds("insufficient funds") }

        val placeholder = sut.calculateTotalFee(20_000uL, "bcrt1qfunding", TransactionSpeed.Fast, feeRates = rates)
        val strict = sut.calculateTotalFee(
            20_000uL,
            "bcrt1qfunding",
            TransactionSpeed.Fast,
            feeRates = rates,
            allowFallback = false,
        )

        assertEquals(1_000uL, placeholder.getOrThrow())
        assertTrue(strict.isFailure)
    }

    @Test
    fun `recovered spark funding hands only an accepted spark deposit to spark`() = test {
        val txid = "ab".repeat(32)
        val funding = pendingSendAttempt().copy(isTransfer = true, txid = txid)
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(emptyMap()))

        sut.followRecoveredSparkFunding(funding)
        sut.followRecoveredSparkFunding(funding.copy(evidence = OnchainSendEvidence.Observed, orderId = "order"))
        verify(sparkRepo, never()).onDepositBroadcast(any(), any(), anyOrNull())

        sut.followRecoveredSparkFunding(funding.copy(evidence = OnchainSendEvidence.Observed))

        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)
        verify(sparkRepo).waitForMatureClaim(txid)
    }

    @Test
    fun `an accepted retry lists a spark funding's deposit before it returns, and no other send's`() = test {
        val txid = "ab".repeat(32)
        val send = pendingSendAttempt().copy(txid = txid, evidence = OnchainSendEvidence.Accepted)
        whenever(coreService.activity).thenReturn(mock())
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        startNodeForTesting()
        // The send is read as it's retried, and again once it's accepted.
        suspend fun retry(attempt: OnchainSendAttempt, kept: OnchainSendAttempt = attempt): Boolean {
            whenever(onchainSendAttemptStore.current()).thenReturn(attempt, kept)
            whenever(onchainSendAttemptStore.currentDurable()).thenReturn(kept)
            return sut.retryOriginalOnchainSend(attempt.attemptId, attempt.walletId, 2uL) {}.isSuccess
        }

        assertTrue(retry(send))
        verify(sparkRepo, never()).onDepositBroadcast(any(), any(), anyOrNull())

        val funding = send.copy(isTransfer = true)
        val laterFunding = funding.copy(attemptId = "attempt-2", txid = "cd".repeat(32), amountSats = 2_000uL)
        assertFalse(retry(funding, kept = laterFunding))
        verify(sparkRepo).onDepositBroadcast(any(), any(), anyOrNull())
        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)

        clearInvocations(sparkRepo)
        assertTrue(retry(funding))
        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)

        clearInvocations(sparkRepo)
        whenever(onchainSendAttemptStore.current()).thenReturn(funding).thenThrow(IllegalStateException("closed"))
        assertTrue(sut.retryOriginalOnchainSend(funding.attemptId, funding.walletId, 2uL) {}.isSuccess)
        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)
    }

    @Test
    fun `an accepted spark funding's deposit is listed though its caller leaves, and no other send's`() = test {
        val txid = "ab".repeat(32)
        whenever(coreService.activity).thenReturn(mock())
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted(txid)))
        // Leaves while the accepted send is still being finished here.
        suspend fun sendAndLeave(attempt: OnchainSendAttempt) {
            val repo = prepareGuardedSend(attempt)
            whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
                .thenReturn(attempt.copy(txid = txid, evidence = OnchainSendEvidence.Accepted))
            clearInvocations(preActivityMetadataRepo)
            val send = launch { repo.sendOnChain(attempt.address, attempt.amountSats, isTransfer = attempt.isTransfer) }
            runCurrent()
            verify(preActivityMetadataRepo).addPreActivityMetadata(any())
            send.cancelAndJoin()
        }

        sendAndLeave(pendingSendAttempt())
        sendAndLeave(pendingSendAttempt().copy(isTransfer = true, orderId = "order"))
        verify(sparkRepo, never()).onDepositBroadcast(any(), any(), anyOrNull())

        sendAndLeave(pendingSendAttempt().copy(isTransfer = true))
        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)
    }

    @Test
    fun `a spark funding's deposit is listed though its caller leaves before its send is known as accepted`() = test {
        assertListsDepositAsCallerLeaves(isRetry = false)
    }

    @Test
    fun `a spark funding's deposit is listed though its caller leaves before its retry is known as accepted`() = test {
        assertListsDepositAsCallerLeaves(isRetry = true)
    }

    /** The caller leaves once as the broadcast is accepted, and once as soon as that was saved. */
    private suspend fun TestScope.assertListsDepositAsCallerLeaves(isRetry: Boolean) {
        val txid = "ab".repeat(32)
        val steps = mutableListOf<String>()
        whenever(sparkRepo.onDepositBroadcast(txid, 1_000uL)).thenAnswer { steps.add("listed") }
        for (leavesAtBroadcast in listOf(true, false)) {
            val isLeaving = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            suspend fun waitForLeaving() {
                isLeaving.complete(Unit)
                goOn.await()
            }
            var isAccepted = false
            val (repo, store) = feeReviewRepo(
                storeDispatcher = StandardTestDispatcher(testScheduler),
                afterSave = { if (isAccepted && !leavesAtBroadcast) waitForLeaving() },
            )
            suspend fun send() = repo.sendOnChain("address", 1_000uL, isTransfer = true)
            if (isRetry) {
                whenever(
                    lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
                ).thenReturn(preparedOutcome(OnchainSendOutcome.Unknown("cd".repeat(32))))
                assertIs<OnchainSendOutcome.Unknown>(send().getOrThrow())
            }
            val kept = store.current()
            val accepted = OnchainSendOutcome.Accepted(txid)
            whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
                .thenReturn(
                    PreparedOnchainSend(preparedOutcome(accepted).receipt) { beforeDispatch ->
                        beforeDispatch()
                        isAccepted = true
                        if (leavesAtBroadcast) waitForLeaving()
                        accepted
                    },
                )

            val caller = launch {
                try {
                    if (kept == null) send() else repo.retryOriginalOnchainSend(kept.attemptId, kept.walletId, 2uL) {}
                } finally {
                    steps += "ended"
                }
            }
            isLeaving.await()
            caller.cancel()
            goOn.complete(Unit)
            caller.join()
        }

        assertEquals(listOf("listed", "ended", "listed", "ended"), steps)
    }

    @Test
    fun `a recovered spark funding keeps the claim the funding screen chose`() = test {
        val txid = "ab".repeat(32)
        val funding = pendingSendAttempt().copy(isTransfer = true, txid = txid, evidence = OnchainSendEvidence.Observed)
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(mapOf(txid to SparkDepositClaim.Looking)))

        sut.followRecoveredSparkFunding(funding)

        verify(sparkRepo).onDepositBroadcast(txid, 1_000uL)
        verify(sparkRepo, never()).waitForMatureClaim(any())
    }

    @Test
    fun `a sub-sat withdrawal amount never gets a spark invoice for a different amount`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canReceive()).thenReturn(true)

        for (amountMsats in listOf(222_538uL, 999uL)) {
            assertIs<SubSatAmountUnsupportedError>(sut.createInvoiceMsats(amountMsats, "withdraw").exceptionOrNull())
        }

        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `a whole-sat withdrawal amount is received on spark at its exact amount`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(anyOrNull(), any(), any())).thenReturn(Result.success("spark-invoice"))

        assertEquals("spark-invoice", sut.createInvoiceMsats(222_000uL, "withdraw").getOrThrow())

        verify(sparkRepo).createInvoice(eq(222uL), eq("withdraw"), any())
    }

    @Test
    fun `a payment spark received reaches the node event stream`() = test {
        startNodeForTesting()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        val received = Event.PaymentReceived("hash", "hash", 1_000_000uL, emptyList())

        @Suppress("UNCHECKED_CAST")
        (sparkRepo.nodeEvents as MutableSharedFlow<Event>).emit(received)
        runCurrent()

        assertTrue(received in events)
    }

    @Test
    fun `node startup failures do not dispatch invoice payment`() = test {
        var dispatched = false
        val beforeSend: suspend () -> Boolean = {
            dispatched = true
            true
        }
        assertIs<NodeNotRunningError>(sut.payInvoice("invoice", null, onBeforeSend = beforeSend).exceptionOrNull())
        sut.setInitNodeLifecycleState()
        assertIs<NodeRunTimeoutError>(sut.payInvoice("invoice", null, onBeforeSend = beforeSend).exceptionOrNull())
        assertFalse(dispatched)
    }

    @Test
    fun `a refused start leaves the caller handler out of later events`() = test {
        val received = mutableListOf<Event>()
        val serviceHandler: NodeEventHandler = { received.add(it) }
        sut.setWiping(true)
        assertTrue(sut.start(eventHandler = serviceHandler).isFailure)
        sut.setWiping(false)

        val nodeListener = startNodeAndCaptureEvents()
        nodeListener(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL))

        assertTrue(received.isEmpty())
    }

    private suspend fun startNodeAndCaptureEvents(): NodeEventHandler {
        var capturedHandler: NodeEventHandler? = null
        whenever { lightningService.start(anyOrNull(), any()) }.thenAnswer {
            @Suppress("UNCHECKED_CAST")
            capturedHandler = it.arguments[1] as NodeEventHandler
            Unit
        }

        startNodeForTesting()
        return requireNotNull(capturedHandler)
    }

    private fun lnurlPayData() = LnurlPayData(
        uri = "lnurl1test",
        callback = "https://example.com/callback",
        minSendable = 1_000uL,
        maxSendable = 100_000uL,
        metadataStr = "[[\"text/plain\",\"test\"]]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    private fun lightningInvoice(bolt11: String) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = byteArrayOf(1, 2, 3),
        amountSatoshis = 42uL,
        timestampSeconds = 0uL,
        expirySeconds = 3_600uL,
        isExpired = false,
        description = "test",
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )

    @Test
    fun `pending wallet wipe rejects native startup`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        val attempt = java.util.UUID.randomUUID().toString()
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) {
            profileRemovalStore.begin(attempt)
        }
        val result = sut.start()
        testScheduler.runCurrent()
        assertIs<ProfileRemovalPending>(result.exceptionOrNull())
        verify(lightningService, never()).setup(any(), anyOrNull(), anyOrNull(), anyOrNull())
        verify(lightningService, never()).start(anyOrNull(), any())
        verify(sparkRepo, never()).start(any())
        assertEquals(attempt, profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `start should transition through correct states`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)

        sut.lightningState.map { it.nodeLifecycleState }.distinctUntilChanged().test {
            assertEquals(NodeLifecycleState.Initializing, awaitItem())

            sut.start()

            assertEquals(NodeLifecycleState.Starting, awaitItem())
            assertEquals(NodeLifecycleState.Running, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `PaymentReceived invalidates the cached invoice without decoding during event handling`() = test {
        val bolt11 = "lnbc1"
        val activityService = mock<ActivityService>()
        val processingStarted = CompletableDeferred<Unit>()
        val resumeProcessing = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        whenever(coreService.decode(bolt11)).thenThrow(IllegalStateException("decoder unavailable"))
        whenever(cacheStore.invalidateReceiveLightningInvoice(bolt11)).thenReturn(true)
        whenever(coreService.activity).thenReturn(activityService)
        whenever(activityService.handlePaymentEvent("payment-id")).doSuspendableAnswer {
            processingStarted.complete(Unit)
            resumeProcessing.await()
        }
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.PaymentReceived(
            paymentId = "payment-id",
            paymentHash = "010203",
            amountMsat = 1_000uL,
            customRecords = emptyList(),
        )
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        val handling = async { eventHandler(event) }
        processingStarted.await()

        verify(cacheStore).invalidateReceiveLightningInvoice(bolt11)
        verify(coreService, never()).decode(bolt11)
        assertFalse(publishedUpdate.isCompleted)

        resumeProcessing.complete(Unit)
        handling.await()
        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertEquals(
            SettledReceiveInvoice(bolt11 = bolt11),
            update.settledReceiveInvoice,
        )
    }

    @Test
    fun `receipt admission cancellation preserves the active listener event dispatch`() = test {
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(activityService.handlePaymentEvent("payment-id")).doSuspendableAnswer {
            throw CancellationException("Receipt admission refused")
        }
        val eventHandler = startNodeAndCaptureEvents()
        val publishedUpdate = async { sut.nodeEventUpdates.first() }
        val event = Event.PaymentReceived("payment-id", "010203", 1_000uL, emptyList())

        val outcome = runCatching { eventHandler(event) }

        try {
            assertTrue(outcome.isSuccess)
            assertEquals(event, publishedUpdate.await().event)
        } finally {
            publishedUpdate.cancel()
        }
    }

    @Test
    fun `cancelling the listener still propagates through received payment admission`() = test {
        val entered = CompletableDeferred<Unit>()
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(activityService.handlePaymentEvent("payment-id")).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        val eventHandler = startNodeAndCaptureEvents()
        var returned = false
        val handling = launch {
            eventHandler(Event.PaymentReceived("payment-id", "010203", 1_000uL, emptyList()))
            returned = true
        }
        entered.await()
        handling.cancelAndJoin()
        assertFalse(returned)
    }

    @Test
    fun `PaymentReceived preserves a cached invoice with a different payment hash`() = test {
        val bolt11 = "lnbc1"
        val activityService = mock<ActivityService>()
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        whenever(coreService.activity).thenReturn(activityService)
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.PaymentReceived(
            paymentId = "payment-id",
            paymentHash = "different-payment-hash",
            amountMsat = 1_000uL,
            customRecords = emptyList(),
        )

        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        eventHandler(event)

        verify(cacheStore, never()).invalidateReceiveLightningInvoice(any())
        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertNull(update.settledReceiveInvoice)
        verify(activityService).handlePaymentEvent("payment-id")
    }

    @Test
    fun `PaymentReceived does not publish settlement when cache invalidation fails`() = test {
        val bolt11 = "lnbc1"
        val activityService = mock<ActivityService>()
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        whenever(
            cacheStore.invalidateReceiveLightningInvoice(bolt11)
        ).thenThrow(
            IllegalStateException("disk unavailable")
        )
        whenever(coreService.activity).thenReturn(activityService)
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.PaymentReceived(
            paymentId = "payment-id",
            paymentHash = "010203",
            amountMsat = 1_000uL,
            customRecords = emptyList(),
        )
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        eventHandler(event)

        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertNull(update.settledReceiveInvoice)
        verify(activityService).handlePaymentEvent("payment-id")
    }

    @Test
    fun `OnchainTransactionReceived invalidates the matching cached receive address`() = test {
        val address = "bcrt1qsettled"
        val output = mock<TxOutput>()
        whenever(output.scriptpubkeyAddress).thenReturn(address)
        val details = mock<TransactionDetails>()
        whenever(details.outputs).thenReturn(listOf(output))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = address)))
        whenever(cacheStore.invalidateReceiveOnchainAddress(address)).thenReturn(true)
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.OnchainTransactionReceived(txid = "txid", details = details)
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        eventHandler(event)

        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertEquals(SettledReceiveAddress(address), update.settledReceiveAddress)
        verify(cacheStore).invalidateReceiveOnchainAddress(address)
    }

    @Test
    fun `OnchainTransactionReceived preserves an unrelated cached receive address`() = test {
        val cachedAddress = "bcrt1qcurrent"
        val output = mock<TxOutput>()
        whenever(output.scriptpubkeyAddress).thenReturn("bcrt1qold")
        val details = mock<TransactionDetails>()
        whenever(details.outputs).thenReturn(listOf(output))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = cachedAddress)))
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.OnchainTransactionReceived(txid = "txid", details = details)
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        eventHandler(event)

        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertNull(update.settledReceiveAddress)
        verify(cacheStore, never()).invalidateReceiveOnchainAddress(any())
    }

    @Test
    fun `start drops a node that stopped itself`() = test {
        startNodeForTesting()
        stubStoppedNode()

        sut.start(shouldRetry = false)

        verifyBlocking(lightningService) { stop() }
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `sync retry restarts a node that stopped itself`() = test {
        startNodeForTesting()
        stubStoppedNode()
        var isSyncFailing = true
        whenever(lightningService.sync()).doSuspendableAnswer { check(!isSyncFailing) { "node not running" } }

        sut.sync()
        isSyncFailing = false
        testScheduler.advanceTimeBy(16.seconds)
        testScheduler.runCurrent()

        verifyBlocking(lightningService) { stop() }
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `a returning network restarts a node that stopped itself`() = test {
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED
        stubStoppedNode()

        isOnline.value = ConnectivityState.CONNECTED
        testScheduler.runCurrent()

        verifyBlocking(lightningService) { stop() }
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `a second trigger does not restart a stopped node while a restart is in flight`() = test {
        startNodeForTesting()
        val startGate = CompletableDeferred<Unit>()
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer { startGate.await() }
        whenever(lightningService.hasStoppedNode).thenReturn(true)

        repeat(2) {
            isOnline.value = ConnectivityState.DISCONNECTED
            testScheduler.runCurrent()
            isOnline.value = ConnectivityState.CONNECTED
            testScheduler.runCurrent()
        }
        startGate.complete(Unit)
        testScheduler.runCurrent()

        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `a pending background stop wins over restarting a stopped node`() = test {
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED
        stubStoppedNode()

        sut.stopDebounced()
        isOnline.value = ConnectivityState.CONNECTED
        testScheduler.runCurrent()

        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        sut.cancelPendingStop()
    }

    @Test
    fun `restarting a stopped node retries while the store is busy`() = test {
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED
        var hasNode = true
        var hasStoppedNode = true
        whenever(lightningService.node).thenAnswer { if (hasNode) mock<Node>() else null }
        whenever(lightningService.hasStoppedNode).thenAnswer { hasStoppedNode }
        whenever(lightningService.stop()).doSuspendableAnswer {
            hasNode = false
            hasStoppedNode = false
        }
        var setups = 0
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            if (setups++ == 0) throw AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
            hasNode = true
        }

        isOnline.value = ConnectivityState.CONNECTED
        testScheduler.runCurrent()

        assertEquals(2, setups)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `a background stop ends the busy store retries of a stopped node restart`() = test {
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED
        var hasNode = true
        whenever(lightningService.node).thenAnswer { if (hasNode) mock<Node>() else null }
        whenever(lightningService.hasStoppedNode).thenAnswer { hasNode }
        whenever(lightningService.stop()).doSuspendableAnswer { hasNode = false }
        var setups = 0
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            setups++
            sut.stopDebounced()
            throw AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        }

        isOnline.value = ConnectivityState.CONNECTED
        testScheduler.runCurrent()

        assertEquals(1, setups)
        sut.cancelPendingStop()
    }

    private suspend fun stubStoppedNode() {
        var hasStoppedNode = true
        whenever(lightningService.hasStoppedNode).thenAnswer { hasStoppedNode }
        whenever(lightningService.stop()).doSuspendableAnswer { hasStoppedNode = false }
    }

    @Test
    fun `start queues the paykit server account load after starting the node`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.hasTrackedWatchOnlyAccounts()).thenReturn(true)
        whenever(lightningService.node).thenReturn(mock())
        whenever(coreService.blocktank).thenReturn(mock())

        val result = sut.start()

        assertTrue(result.isSuccess)
        verify(watchOnlyAccountsWork).schedule()
        verifyBlocking(lightningService, never()) { reconcileWatchOnlyAccounts(any()) }
    }

    @Test
    fun `start queues no paykit server account load when the wallet tracks none`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.hasTrackedWatchOnlyAccounts()).thenReturn(false)
        whenever(lightningService.node).thenReturn(mock())
        whenever(coreService.blocktank).thenReturn(mock())

        val result = sut.start()

        assertTrue(result.isSuccess)
        verify(watchOnlyAccountsWork, never()).schedule()
    }

    @Test
    fun `start queues the paykit server account load when the tracked read fails`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.hasTrackedWatchOnlyAccounts()).doSuspendableAnswer {
            throw IOException("datastore read failed")
        }
        whenever(lightningService.node).thenReturn(mock())
        whenever(coreService.blocktank).thenReturn(mock())

        val result = sut.start()

        assertTrue(result.isSuccess)
        verify(watchOnlyAccountsWork).schedule()
    }

    @Test
    fun `start queues the paykit server account load when the node is already running`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.hasTrackedWatchOnlyAccounts()).thenReturn(true)
        val node = mock<Node>()
        val status = mock<NodeStatus>()
        whenever(lightningService.node).thenReturn(node)
        whenever(lightningService.status).thenReturn(status)
        whenever(status.isRunning).thenReturn(true)
        whenever { lightningService.startEventListener(any()) }.thenReturn(Result.success(Unit))

        val result = sut.start(shouldRetry = false)

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verify(watchOnlyAccountsWork).schedule()
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    private suspend fun stubNodeStatus(isRunning: () -> Boolean) {
        sut.setInitNodeLifecycleState()
        val status = mock<NodeStatus>()
        whenever(status.isRunning).thenAnswer { isRunning() }
        whenever(lightningService.status).thenReturn(status)
        whenever(lightningService.startEventListener(any())).thenReturn(Result.success(Unit))
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
    }

    // Regression #845: a cancelled start must not strand lifecycle state at Starting or ErrorStarting
    @Test
    fun `start reconciles state to Running and rethrows when cancelled while the node starts`() = test {
        var nodeRunning = false
        stubNodeStatus { nodeRunning }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer {
            nodeRunning = true
            awaitCancellation()
        }
        var result: Result<Unit>? = null

        val job = launch { result = sut.start() }
        runCurrent()
        assertEquals(NodeLifecycleState.Starting, sut.lightningState.value.nodeLifecycleState)
        job.cancelAndJoin()

        assertNull(result)
        assertTrue(job.isCancelled)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService) { startEventListener(any()) }
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start restores the initial state and rethrows when cancelled before the node runs`() = test {
        stubNodeStatus { false }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer { awaitCancellation() }
        var result: Result<Unit>? = null

        val job = launch { result = sut.start(shouldRetry = false) }
        runCurrent()
        job.cancelAndJoin()
        testScheduler.advanceUntilIdle()

        assertNull(result)
        assertEquals(NodeLifecycleState.Initializing, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start keeps Running and rethrows when cancelled right after the node started`() = test {
        var nodeRunning = false
        stubNodeStatus { nodeRunning }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            nodeRunning = true
            Unit
        }
        whenever(lightningService.disconnectIdlePeers()).doSuspendableAnswer { awaitCancellation() }
        var result: Result<Unit>? = null

        val job = launch { result = sut.start() }
        runCurrent()
        job.cancelAndJoin()

        assertNull(result)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, never()) { startEventListener(any()) }
    }

    @Test
    fun `start restores the initial state when cancelled during node setup`() = test {
        stubNodeStatus { false }
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()))
            .doSuspendableAnswer { awaitCancellation() }
        var result: Result<Unit>? = null

        val job = launch { result = sut.start(shouldRetry = false) }
        runCurrent()
        job.cancelAndJoin()
        testScheduler.advanceUntilIdle()

        assertNull(result)
        assertEquals(NodeLifecycleState.Initializing, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start adopts the running node when start throws AlreadyRunning`() = test {
        var nodeRunning = false
        stubNodeStatus { nodeRunning }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            nodeRunning = true
            throw LdkError(NodeException.AlreadyRunning("already running"))
        }

        val result = sut.start(shouldRetry = false)

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        assertNotNull(sut.getStatus())
        verifyBlocking(lightningService) { startEventListener(any()) }
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start adopts the running node on AlreadyRunning without retrying`() = test {
        var nodeRunning = false
        stubNodeStatus { nodeRunning }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            nodeRunning = true
            throw LdkError(NodeException.AlreadyRunning("already running"))
        }

        val result = sut.start()
        testScheduler.advanceUntilIdle()

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `getStatus returns null while lifecycle state is not Running even if the node runs`() = test {
        stubNodeStatus { true }

        assertNull(sut.getStatus())
    }

    @Test
    fun `stop should transition to stopped state`() = test {
        startNodeForTesting()

        sut.lightningState.test {
            // Verify initial state is Running (from startNodeForTesting)
            assertEquals(NodeLifecycleState.Running, awaitItem().nodeLifecycleState)

            sut.stop()

            assertEquals(NodeLifecycleState.Stopping, awaitItem().nodeLifecycleState)
            assertEquals(NodeLifecycleState.Stopped, awaitItem().nodeLifecycleState)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `stop tears down a node object left alive by a failed start`() = test {
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.stop()).thenReturn(Unit)
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)

        val result = sut.stop()

        assertTrue(result.isSuccess)
        verify(lightningService).stop()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `stop does not touch the service when nothing is running`() = test {
        whenever(lightningService.node).thenReturn(null)

        val result = sut.stop()

        assertTrue(result.isSuccess)
        verify(lightningService, never()).stop()
    }

    @Test
    fun `stopDebounced does not stop the node before the delay elapses`() = test {
        startNodeForTesting()

        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS - 1)

        verify(lightningService, never()).stop()
    }

    @Test
    fun `stopDebounced stops the node after the delay elapses`() = test {
        startNodeForTesting()

        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS)
        testScheduler.advanceUntilIdle()

        verify(lightningService).stop()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `stopDebounced called twice only stops once`() = test {
        startNodeForTesting()

        sut.stopDebounced()
        sut.stopDebounced()
        testScheduler.advanceUntilIdle()

        verify(lightningService, times(1)).stop()
    }

    // Regression: a brief background and foreground cycle must not tear the node down and rebuild it
    @Test
    fun `a background and foreground cycle within the debounce window never stops the node`() = test {
        startNodeForTesting()

        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS - 1)
        sut.start()
        testScheduler.advanceUntilIdle()

        verify(lightningService, never()).stop()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `stopDebounced queues the work that keeps the network open for the stop`() = test {
        startNodeForTesting()

        sut.stopDebounced()

        verify(nodeStopWork).schedule()
    }

    @Test
    fun `a foreground that cancels the deferred stop cancels its work`() = test {
        startNodeForTesting()
        sut.stopDebounced()

        sut.cancelPendingStop()
        sut.cancelPendingStop()

        verify(nodeStopWork, times(1)).cancel()
    }

    @Test
    fun `the deferred stop cancels its work once it ran`() = test {
        startNodeForTesting()
        sut.stopDebounced()
        runCurrent()
        verify(nodeStopWork, never()).cancel()

        testScheduler.advanceUntilIdle()

        verify(lightningService).stop()
        verify(nodeStopWork).cancel()
    }

    @Test
    fun `the deferred stop comes once the payments just made are finished`() = test {
        startNodeForTesting()
        val finished = CompletableDeferred<Unit>()
        whenever(nodeStopWork.finishRecentPayments()).doSuspendableAnswer { finished.await() }

        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS * 2)
        verifyBlocking(nodeStopWork) { finishRecentPayments() }
        verify(lightningService, never()).stop()
        verify(nodeStopWork, never()).cancel()

        finished.complete(Unit)
        testScheduler.advanceUntilIdle()
        verify(lightningService).stop()
        verify(nodeStopWork).cancel()
    }

    @Test
    fun `a foreground ends the time for the payments just made and keeps the node running`() = test {
        startNodeForTesting()
        var hasEnded = false
        whenever(nodeStopWork.finishRecentPayments()).doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                hasEnded = true
            }
        }
        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS * 2)
        verifyBlocking(nodeStopWork) { finishRecentPayments() }

        sut.start()
        testScheduler.advanceUntilIdle()

        assertTrue(hasEnded)
        verify(lightningService, never()).stop()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `a stop that isn't deferred leaves payments just made no time`() = test {
        startNodeForTesting()

        sut.stop()

        verify(lightningService).stop()
        verifyBlocking(nodeStopWork, never()) { finishRecentPayments() }
    }

    @Test
    fun `a second deferred stop keeps the work it queued`() = test {
        startNodeForTesting()
        sut.stopDebounced()
        sut.stopDebounced()
        runCurrent()

        verify(nodeStopWork, times(2)).schedule()
        verify(nodeStopWork, never()).cancel()
    }

    @Test
    fun `a stop keeps whether the last start reached the chain source`() = test {
        startNodeForTesting()
        assertTrue(sut.lightningState.value.hasChainSourceConnected)

        sut.stop()

        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
        assertTrue(sut.lightningState.value.hasChainSourceConnected)
    }

    @Test
    fun `a failed start clears that the chain source was reached`() = test {
        startNodeForTesting()
        sut.stop()
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { throw AppError("Connection failed") }

        sut.start(shouldRetry = false)

        assertFalse(sut.lightningState.value.hasChainSourceConnected)
    }

    @Test
    fun `a start told to keep pending stops yields to a stop deferred before it`() = test {
        stubNodeForRestart()
        sut.stopDebounced()

        val result = sut.start(shouldCancelPendingStop = false)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        verify(nodeStopWork, never()).cancel()

        testScheduler.advanceUntilIdle()

        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())
    }

    @Test
    fun `a start that yields to a stop still connects Spark`() = test {
        stubNodeForRestart()
        sut.stopDebounced()

        assertIs<NodeStartYieldedToStopError>(sut.start(shouldCancelPendingStop = false).exceptionOrNull())
        testScheduler.advanceUntilIdle()

        verifyBlocking(sparkRepo) { start(0) }
    }

    @Test
    fun `a start that yields to a stop leaves Spark off while a reset is pending`() = test {
        stubNodeForRestart()
        val attempt = java.util.UUID.randomUUID().toString()
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) { profileRemovalStore.begin(attempt) }
        sut.stopDebounced()

        assertIs<NodeStartYieldedToStopError>(sut.start(shouldCancelPendingStop = false).exceptionOrNull())
        testScheduler.advanceUntilIdle()

        verify(sparkRepo, never()).start(any())
    }

    // The deferred stop found nothing to stop, so a start after it would leave the node running in the background
    @Test
    fun `a start told to keep pending stops yields to a deferred stop that already ran`() = test {
        stubNodeForRestart()
        sut.stopDebounced()
        testScheduler.advanceUntilIdle()

        val result = sut.start(shouldCancelPendingStop = false)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    @Test
    fun `a restart told to keep pending stops yields to a stop deferred during its own stop`() = test {
        stubNodeForRestart()
        var stops = 0
        whenever { lightningService.stop() }.thenAnswer {
            if (stops++ == 0) sut.stopDebounced()
            Unit
        }

        val result = sut.restartNode(shouldCancelPendingStop = false)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())

        testScheduler.advanceUntilIdle()

        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())
    }

    @Test
    fun `a start that keeps pending stops starts the node when none was requested`() = test {
        stubNodeForRestart()

        assertTrue(sut.start(shouldCancelPendingStop = false).isSuccess)
        assertTrue(sut.restartNode(shouldCancelPendingStop = false).isSuccess)

        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `a start told to keep pending stops does not start the node when a stop is deferred during its build`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            sut.stopDebounced()
            Unit
        }

        val result = sut.start(shouldCancelPendingStop = false)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())

        testScheduler.advanceUntilIdle()

        verifyBlocking(lightningService, times(1)) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())
    }

    // A stop that is not deferred, like the keep-alive service's, leaves no pending job to see
    @Test
    fun `a start told to keep pending stops yields to a direct stop requested while it waits for the lock`() = test {
        stubNodeForRestart()
        val stopEntered = CompletableDeferred<Unit>()
        val finishStop = CompletableDeferred<Unit>()
        var stops = 0
        whenever { lightningService.stop() }.doSuspendableAnswer {
            if (stops++ == 0) {
                stopEntered.complete(Unit)
                finishStop.await()
            }
        }

        val heldStop = async { sut.stop() }
        runCurrent()
        stopEntered.await()
        val start = async { sut.start(shouldCancelPendingStop = false) }
        runCurrent()
        val directStop = async { sut.stop() }
        runCurrent()
        finishStop.complete(Unit)

        assertIs<NodeStartYieldedToStopError>(start.await().exceptionOrNull())
        assertTrue(heldStop.await().isSuccess)
        assertTrue(directStop.await().isSuccess)
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    // Its own stop finds nothing to stop but still counts, and must not read as another stop
    @Test
    fun `a restart told to keep pending stops starts a node that was already stopped`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        sut.stop()

        val result = sut.restartNode(shouldCancelPendingStop = false)

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, never()) { stop() }
    }

    @Test
    fun `a start told to keep pending stops does not rebuild after a graph reset once a stop is deferred`() = test {
        stubNodeForRestart()
        whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
        whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenAnswer {
            sut.stopDebounced()
            false
        }

        val result = sut.start(shouldCancelPendingStop = false)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())

        testScheduler.advanceUntilIdle()

        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())
    }

    // A stop that is not deferred leaves no pending job, so the retry sees it by the count of stops
    @Test
    fun `start skips its retry when a direct stop ran during the wait before it`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { throw AppError("Connection failed") }

        val start = async { sut.start() }
        runCurrent()
        sut.stop()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertIs<NodeStartYieldedToStopError>(start.await().exceptionOrNull())
        verifyBlocking(lightningService, times(1)) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())
    }

    @Test
    fun `a node built after an adopted one keeps the chain source reached`() = test {
        stubNodeForRestart()
        val status = mock<NodeStatus>()
        var isAdopted = true
        whenever(status.isRunning).thenAnswer { isAdopted }
        whenever(lightningService.status).thenReturn(status)
        whenever(lightningService.node).thenAnswer { if (isAdopted) mock<Node>() else null }
        whenever { lightningService.startEventListener(any()) }.thenReturn(Result.success(Unit))
        whenever { lightningService.stop() }.thenAnswer { isAdopted = false }
        val duringSetup = mutableListOf<Boolean>()
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            duringSetup += sut.lightningState.value.hasChainSourceConnected
            Unit
        }

        sut.start()
        sut.stop()
        sut.start()

        assertEquals(listOf(true), duringSetup)
    }

    // The caller checked its own conditions after this reading, so a stop since then wins too
    @Test
    fun `a start told to keep pending stops yields to a stop since its caller's reading`() = test {
        stubNodeForRestart()
        val seen = sut.stopRequests()
        sut.stop()

        val result = sut.start(shouldCancelPendingStop = false, stopRequestsSeen = seen)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertTrue(sut.start(shouldCancelPendingStop = false, stopRequestsSeen = sut.stopRequests()).isSuccess)
    }

    @Test
    fun `a start retry yields to a stop since its caller's reading`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { throw AppError("Connection failed") }

        val start = async { sut.start(shouldCancelPendingStop = false, stopRequestsSeen = sut.stopRequests()) }
        runCurrent()
        sut.stop()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertIs<NodeStartYieldedToStopError>(start.await().exceptionOrNull())
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
    }

    // The node may be one a server change started since, which this restart must not stop
    @Test
    fun `a restart told to keep pending stops yields without stopping to a stop since its caller's reading`() = test {
        stubNodeForRestart()
        val seen = sut.stopRequests()
        sut.stop()
        clearInvocations(lightningService)

        val result = sut.restartNode(shouldCancelPendingStop = false, stopRequestsSeen = seen)

        assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        verifyBlocking(lightningService, never()) { stop() }
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertTrue(sut.restartNode(shouldCancelPendingStop = false, stopRequestsSeen = sut.stopRequests()).isSuccess)
    }

    @Test
    fun `a node built for the server the last start reached keeps the chain source reached`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        val duringSetup = mutableListOf<Boolean>()
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            duringSetup += sut.lightningState.value.hasChainSourceConnected
            Unit
        }

        sut.start()
        sut.stop()
        sut.start()
        sut.stop()
        sut.start(customRgsServerUrl = "https://rgs.example")
        sut.stop()
        sut.start(customServerUrl = "ssl://other.example:50002")

        assertEquals(listOf(false, true, true, false), duringSetup)
    }

    @Test
    fun `adopting a running node marks the chain source reached`() = test {
        stubNodeForRestart()
        val status = mock<NodeStatus>()
        whenever(status.isRunning).thenReturn(true)
        whenever(lightningService.status).thenReturn(status)
        whenever { lightningService.startEventListener(any()) }.thenReturn(Result.success(Unit))

        sut.start()

        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        assertTrue(sut.lightningState.value.hasChainSourceConnected)
    }

    @Test
    fun `awaitPendingStop returns once the deferred stop ran`() = test {
        startNodeForTesting()
        sut.stopDebounced()

        val waiting = async { sut.awaitPendingStop() }
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS - 1)
        runCurrent()
        assertFalse(waiting.isCompleted)

        testScheduler.advanceTimeBy(1)
        runCurrent()

        assertTrue(waiting.isCompleted)
        verify(lightningService).stop()
    }

    @Test
    fun `awaitPendingStop returns when a foreground cancels the deferred stop`() = test {
        startNodeForTesting()
        sut.stopDebounced()

        val waiting = async { sut.awaitPendingStop() }
        runCurrent()
        sut.cancelPendingStop()
        runCurrent()

        assertTrue(waiting.isCompleted)
        verify(lightningService, never()).stop()
    }

    @Test
    fun `awaitPendingStop returns at once when no stop is deferred`() = test {
        sut.awaitPendingStop()

        verify(lightningService, never()).stop()
    }

    // Regression #2220: a failed foreground start must not rebuild the node once the app is in the background
    @Test
    fun `start skips its retry when the app went to the background during the failed attempt`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        val error = AppError("Connection failed")
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                sut.stopDebounced()
                throw error
            }
            Unit
        }

        val result = sut.start()

        val yieldError = assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        assertEquals(error, yieldError.cause)

        testScheduler.advanceUntilIdle()

        verifyBlocking(lightningService, times(1)) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())

        val foregroundResult = sut.start()

        assertTrue(foregroundResult.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start retries once in the foreground`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("Connection failed")
            Unit
        }

        val start = async { sut.start() }
        runCurrent()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertTrue(start.await().isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start retries when a foreground cancels the stop requested during the failed attempt`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                sut.stopDebounced()
                throw AppError("Connection failed")
            }
            Unit
        }

        val start = async { sut.start() }
        runCurrent()
        sut.cancelPendingStop()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertTrue(start.await().isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)

        testScheduler.advanceUntilIdle()

        verify(lightningService, never()).stop()
    }

    @Test
    fun `a start retry does not start the node it built once the app went to the background`() = test {
        stubNodeForRestart()
        var builds = 0
        val builtNode = mock<Node>()
        whenever(lightningService.node).thenAnswer { builtNode.takeIf { builds == 2 } }
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { throw AppError("Connection failed") }
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            builds++
            if (builds == 2) sut.stopDebounced()
            Unit
        }

        val start = async { sut.start() }
        runCurrent()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertIs<NodeStartYieldedToStopError>(start.await().exceptionOrNull())
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunningOrStarting())

        testScheduler.advanceUntilIdle()

        verify(lightningService).stop()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `the chain source connects only while the built node starts`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        var duringSetup: Boolean? = null
        var duringStart: Boolean? = null
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            duringSetup = sut.lightningState.value.isConnectingChainSource
            Unit
        }
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            duringStart = sut.lightningState.value.isConnectingChainSource
            Unit
        }

        sut.start()

        assertEquals(false, duringSetup)
        assertEquals(true, duringStart)
        assertFalse(sut.lightningState.value.isConnectingChainSource)
    }

    private suspend fun stubNodeForRestart() {
        whenever(lightningService.node).thenReturn(mock())
        whenever { lightningService.sync() }.thenReturn(Unit)
        whenever { lightningService.stop() }.thenReturn(Unit)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever { blocktank.info(any()) }.thenReturn(null)
    }

    // Regression #1125: a transient start error must not leave a restart in ErrorStarting
    @Test
    fun `restartNode retries a transient start failure and ends Running`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("Feerate estimation update timeout")
            Unit
        }

        val restart = async { sut.restartNode() }
        runCurrent()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()
        val result = restart.await()

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `restartNode ends in ErrorStarting when every bounded start attempt fails`() = test {
        stubNodeForRestart()
        val error = AppError("Feerate estimation update timeout")
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { throw error }

        val result = sut.restartNode()
        testScheduler.advanceUntilIdle()

        assertEquals(error, result.exceptionOrNull())
        assertEquals(NodeLifecycleState.ErrorStarting(error), sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `restartNode skips the start retry when a stop is requested during the failed attempt`() = test {
        stubNodeForRestart()
        val error = AppError("Feerate estimation update timeout")
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                sut.stopDebounced()
                throw error
            }
            Unit
        }

        val result = sut.restartNode()

        val yieldError = assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        assertEquals(error, yieldError.cause)
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        verify(lightningService, times(1)).stop()

        testScheduler.advanceUntilIdle()

        verify(lightningService, times(2)).stop()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)

        val foregroundResult = sut.start()

        assertTrue(foregroundResult.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `channel migration restart skips the start retry when a stop is requested during the failed attempt`() = test {
        stubNodeForRestart()
        var node: Node? = mock()
        whenever(lightningService.node).thenAnswer { node }
        whenever(lightningService.stop()).doSuspendableAnswer { node = null }
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull())).doSuspendableAnswer {
            node = mock<Node>()
        }
        val error = AppError("Feerate estimation update timeout")
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                sut.stopDebounced()
                throw error
            }
            Unit
        }

        val result = sut.restartNode(ChannelDataMigration(listOf(1.toUByte()), listOf(listOf(2.toUByte()))))

        val yieldError = assertIs<NodeStartYieldedToStopError>(result.exceptionOrNull())
        assertEquals(error, yieldError.cause)
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        verify(lightningService, times(1)).stop()

        testScheduler.advanceUntilIdle()

        verify(lightningService, times(2)).stop()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)

        val foregroundResult = sut.start()

        assertTrue(foregroundResult.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `restartNode retries when a foreground cancels the stop requested during the failed attempt`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                sut.stopDebounced()
                throw AppError("Feerate estimation update timeout")
            }
            Unit
        }

        val restart = async { sut.restartNode() }
        runCurrent()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        sut.cancelPendingStop()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()
        val result = restart.await()

        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }

        testScheduler.advanceUntilIdle()

        verify(lightningService, times(1)).stop()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartNode retry does not cancel a stop requested during the retry`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("Feerate estimation update timeout")
            sut.stopDebounced()
            Unit
        }

        val result = sut.restartNode()

        assertTrue(result.isSuccess)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }

        testScheduler.advanceUntilIdle()

        verify(lightningService, times(2)).stop()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `channel migration restart keeps the backup across bounded start attempts`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        val migration = ChannelDataMigration(listOf(1.toUByte()), listOf(listOf(2.toUByte())))
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("transient start failure")
            Unit
        }

        val result = sut.restartNode(migration)

        assertTrue(result.isSuccess)
        verifyBlocking(lightningService, times(2)) {
            setup(any(), anyOrNull(), anyOrNull(), eq(migration))
        }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `channel migration restart retry does not cancel a stop requested during the retry`() = test {
        stubNodeForRestart()
        var node: Node? = mock()
        whenever(lightningService.node).thenAnswer { node }
        whenever(lightningService.stop()).doSuspendableAnswer { node = null }
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("Feerate estimation update timeout")
            sut.stopDebounced()
            Unit
        }

        val result = sut.restartNode(ChannelDataMigration(listOf(1.toUByte()), listOf(listOf(2.toUByte()))))

        assertTrue(result.isSuccess)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }

        testScheduler.advanceUntilIdle()

        verify(lightningService, times(2)).stop()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression #1125: a caller cancelled inside the retry delay must not drop the bounded retry
    @Test
    fun `restartNodeDetached completes the start retry after the caller is cancelled`() = test {
        stubNodeForRestart()
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError("Feerate estimation update timeout")
            Unit
        }

        val caller = CoroutineScope(testDispatcher)
        caller.launch { sut.restartNodeDetached() }
        runCurrent()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }

        // Back press inside the retry window clears the ViewModel and cancels its scope
        caller.cancel()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: node teardown must complete before the next start rebuilds, never overlap it
    @Test
    fun `stop tears down the node before a subsequent start rebuilds it`() = test {
        startNodeForTesting()
        whenever(lightningService.node).thenReturn(null)

        sut.stop()
        sut.start()

        val inOrder = inOrder(lightningService)
        inOrder.verify(lightningService).stop()
        inOrder.verify(lightningService).setup(any(), anyOrNull(), anyOrNull(), anyOrNull())
        inOrder.verify(lightningService).start(anyOrNull(), any())
    }

    // Regression: a cancelled caller must not strand lifecycle state at Stopping
    @Test
    fun `stop leaves lifecycle state Stopped when the caller is cancelled`() = test {
        startNodeForTesting()

        val job = launch { sut.stop() }
        job.cancelAndJoin()

        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    private suspend fun stubLegacyRoutingDataCleanup(schemaVersion: VssItem? = VSS_SCHEMA_V1) {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.isLegacyRoutingDataCleared(any())).thenReturn(false)
        whenever(vssBackupClientLdk.isAuthConfigured).thenReturn(true)
        whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.success(schemaVersion))
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
    }

    private fun verifyLegacyRoutingDataKept(isNoted: Boolean = false) {
        verifyBlocking(lightningService, never()) { resetNetworkGraph(any()) }
        verify(lightningService, if (isNoted) times(1) else never()).markLegacyRoutingDataCleared(any())
    }

    @Test
    fun `start clears the legacy routing data before the first build, VSS first, and notes it`() = test {
        stubLegacyRoutingDataCleanup()

        assertTrue(sut.start().isSuccess)

        val inOrder = inOrder(vssBackupClientLdk, lightningService)
        inOrder.verify(vssBackupClientLdk).setup(0)
        inOrder.verify(vssBackupClientLdk).getObject(eq("vss_schema_version"), any())
        inOrder.verify(vssBackupClientLdk).deleteObject(eq("network_graph"), any())
        inOrder.verify(vssBackupClientLdk).deleteObject(eq("scorer"), any())
        inOrder.verify(lightningService).resetNetworkGraph(0)
        inOrder.verify(lightningService).markLegacyRoutingDataCleared(0)
        inOrder.verify(lightningService).setup(any(), anyOrNull(), anyOrNull(), anyOrNull())
        verifyBlocking(vssBackupClientLdk, times(2)) { deleteObject(any(), any()) }
    }

    @Test
    fun `start skips the legacy routing data cleanup once it is noted as done`() = test {
        stubNodeForRestart()
        whenever(lightningService.node).thenReturn(null)

        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk, never()) { setup(any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start skips the legacy routing data cleanup without noting it while offline`() = test {
        stubLegacyRoutingDataCleanup()
        isOnline.value = ConnectivityState.DISCONNECTED

        sut.start()

        verifyBlocking(vssBackupClientLdk, never()) { setup(any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
        verify(lightningService, never()).recordLegacyRoutingDataAttempt(any())
        verifyBlocking(lightningService) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
    }

    @Test
    fun `start runs the legacy routing data cleanup once connectivity reports online shortly after`() = test {
        stubLegacyRoutingDataCleanup()
        isOnline.value = ConnectivityState.DISCONNECTED

        val start = async { sut.start() }
        runCurrent()
        isOnline.value = ConnectivityState.CONNECTED

        assertTrue(start.await().isSuccess)
        verifyBlocking(lightningService) { resetNetworkGraph(0) }
        verify(lightningService).markLegacyRoutingDataCleared(0)
    }

    @Test
    fun `start runs the legacy routing data cleanup while connectivity is still connecting`() = test {
        stubLegacyRoutingDataCleanup()
        isOnline.value = ConnectivityState.CONNECTING

        assertTrue(sut.start().isSuccess)

        verifyBlocking(lightningService) { resetNetworkGraph(0) }
        verify(lightningService).markLegacyRoutingDataCleared(0)
    }

    @Test
    fun `start skips the legacy routing data cleanup when no auth server is set`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(vssBackupClientLdk.isAuthConfigured).thenReturn(false)

        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk, never()) { setup(any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start skips the legacy routing data cleanup without waiting while a node release is pending`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.isNodeReleasePending).thenReturn(true)

        sut.start()

        assertEquals(0L, currentTime)
        verifyBlocking(vssBackupClientLdk, never()) { setup(any()) }
        verify(lightningService, never()).recordLegacyRoutingDataAttempt(any())
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start skips the graph check when it cleared the legacy routing data`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false)

        assertTrue(sut.start().isSuccess)

        verify(lightningService, never()).aresRequiredPeersInNetworkGraph()
        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        verifyBlocking(lightningService, times(1)) { resetNetworkGraph(0) }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start retry skips the graph check when the failed attempt cleared the legacy routing data`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.isLegacyRoutingDataCleared(any())).thenReturn(false, true)
        whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false)
        var attempts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            if (attempts++ == 0) throw AppError("Feerate estimation update timeout")
        }

        val start = async { sut.start() }
        runCurrent()
        testScheduler.advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertTrue(start.await().isSuccess)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
        verifyBlocking(lightningService, times(1)) { resetNetworkGraph(0) }
        verify(lightningService, never()).aresRequiredPeersInNetworkGraph()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start gives up the legacy routing data cleanup when the third counted attempt fails`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.recordLegacyRoutingDataAttempt(any())).thenReturn(3)
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.failure(AppError("VSS down")))

        assertTrue(sut.start().isSuccess)

        verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)
        verify(lightningService, times(1)).markLegacyRoutingDataCleared(0)
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyBlocking(lightningService, never()) { resetNetworkGraph(any()) }
    }

    @Test
    fun `start writes no marker when the second counted attempt fails`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.recordLegacyRoutingDataAttempt(any())).thenReturn(2)
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.failure(AppError("VSS down")))

        assertTrue(sut.start().isSuccess)

        verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start does not count a failed legacy routing data cleanup once a wipe was requested`() = test {
        stubLegacyRoutingDataCleanup()
        var wipe: Job? = null
        whenever { vssBackupClientLdk.getObject(any(), any()) }.doSuspendableAnswer {
            wipe = launch(start = CoroutineStart.UNDISPATCHED) { sut.wipeStorage(0) }
            Result.success(VSS_SCHEMA_V1)
        }

        sut.start()
        wipe?.join()

        verify(lightningService, never()).recordLegacyRoutingDataAttempt(any())
    }

    @Test
    fun `start leaves no marker when the local graph delete fails after the VSS deletes`() = test {
        stubLegacyRoutingDataCleanup()
        whenever { lightningService.resetNetworkGraph(any()) }.doSuspendableAnswer { throw AppError("delete failed") }

        assertTrue(sut.start().isSuccess)

        verify(lightningService, never()).markLegacyRoutingDataCleared(any())
        verify(lightningService).aresRequiredPeersInNetworkGraph()
    }

    @Test
    fun `start skips the legacy routing data cleanup for the rest of the process after a counted attempt`() = test {
        stubLegacyRoutingDataCleanup()
        whenever { vssBackupClientLdk.getObject(any(), any()) }.doSuspendableAnswer {
            delay(1.minutes)
            Result.success(VSS_SCHEMA_V1)
        }

        assertTrue(sut.start().isSuccess)
        runCurrent()
        assertTrue(sut.stop().isSuccess)
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.success(VSS_SCHEMA_V1))
        assertTrue(sut.start().isSuccess)

        verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)
        verifyBlocking(vssBackupClientLdk, times(1)) { setup(any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start runs the legacy routing data cleanup for a wallet restored after a counted attempt and a wipe`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.failure(AppError("VSS down")))
        assertTrue(sut.start().isSuccess)
        verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)

        sut.wipeStorage(0)
        whenever(vssBackupClientLdk.getObject(any(), any())).thenReturn(Result.success(VSS_SCHEMA_V1))
        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk, times(2)) { setup(any()) }
        verifyBlocking(lightningService) { resetNetworkGraph(0) }
        verify(lightningService).markLegacyRoutingDataCleared(0)
        verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)
    }

    @Test
    fun `start gives up the legacy routing data cleanup when the third counted attempt times out`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.recordLegacyRoutingDataAttempt(any())).thenReturn(3)
        whenever { vssBackupClientLdk.getObject(any(), any()) }.doSuspendableAnswer {
            delay(1.minutes)
            Result.success(VSS_SCHEMA_V1)
        }

        assertTrue(sut.start().isSuccess)
        runCurrent()

        verify(lightningService, times(1)).markLegacyRoutingDataCleared(0)
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyBlocking(lightningService, never()) { resetNetworkGraph(any()) }
    }

    @Test
    fun `start sends both VSS deletes of the cleanup before either returns`() = test {
        stubLegacyRoutingDataCleanup()
        val deletes = CompletableDeferred<Unit>()
        whenever { vssBackupClientLdk.deleteObject(any(), any()) }.doSuspendableAnswer {
            deletes.await()
            Result.success(true)
        }

        val start = async { sut.start() }
        runCurrent()

        verifyBlocking(vssBackupClientLdk) { deleteObject(eq("network_graph"), any()) }
        verifyBlocking(vssBackupClientLdk) { deleteObject(eq("scorer"), any()) }
        verifyBlocking(lightningService, never()) { resetNetworkGraph(any()) }
        deletes.complete(Unit)
        assertTrue(start.await().isSuccess)
        verifyBlocking(lightningService) { resetNetworkGraph(0) }
    }

    @Test
    fun `start cancelled while it waits for the cleanup stops the cleanup`() = test {
        stubLegacyRoutingDataCleanup()
        whenever { vssBackupClientLdk.getObject(any(), any()) }.doSuspendableAnswer {
            delay(1.seconds)
            Result.success(VSS_SCHEMA_V1)
        }

        val start = launch { sut.start() }
        runCurrent()
        start.cancelAndJoin()
        advanceTimeBy(1.minutes.inWholeMilliseconds)
        runCurrent()

        verifyBlocking(vssBackupClientLdk) { getObject(any(), any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start skips the legacy routing data cleanup when a node is already built`() = test {
        stubNodeForRestart()
        whenever(lightningService.isLegacyRoutingDataCleared(any())).thenReturn(false)

        assertTrue(sut.start().isSuccess)

        verify(lightningService, never()).isLegacyRoutingDataCleared(any())
        verifyBlocking(vssBackupClientLdk, never()) { setup(any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start keeps the local graph for the next launch when the VSS graph delete fails`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.failure(AppError("VSS down")))

        assertTrue(sut.start().isSuccess)

        verifyLegacyRoutingDataKept()
        verifyBlocking(lightningService) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start keeps the local graph when the VSS graph delete succeeds and the scorer delete fails`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(vssBackupClientLdk.deleteObject(eq("scorer"), any()))
            .thenReturn(Result.failure(AppError("VSS down")))

        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk) { deleteObject(eq("network_graph"), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `start keeps the local graph and notes the cleanup when the VSS store has no schema version`() = test {
        stubLegacyRoutingDataCleanup(schemaVersion = null)

        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept(isNoted = true)
    }

    @Test
    fun `start keeps the local graph and notes the cleanup when the VSS schema version is not 1`() = test {
        stubLegacyRoutingDataCleanup(VssItem(key = "vss_schema_version", value = byteArrayOf(0, 0), version = 1))

        assertTrue(sut.start().isSuccess)

        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept(isNoted = true)
    }

    @Test
    fun `start leaves the cleanup to the next launch when the VSS client is reset under it`() = test {
        stubLegacyRoutingDataCleanup()
        whenever { vssBackupClientLdk.deleteObject(any(), any()) }
            .doSuspendableAnswer { throw CancellationException("VSS LDK client reset") }

        assertTrue(sut.start().isSuccess)

        verifyLegacyRoutingDataKept()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start succeeds and writes no marker when noting the cleanup fails`() = test {
        stubLegacyRoutingDataCleanup()
        whenever(lightningService.markLegacyRoutingDataCleared(any())).thenThrow(IllegalStateException("disk full"))

        assertTrue(sut.start().isSuccess)

        verifyBlocking(lightningService) { resetNetworkGraph(0) }
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start builds the node when a VSS call of the cleanup blocks its thread past the bound`() = test {
        stubLegacyRoutingDataCleanup()
        val release = CountDownLatch(1)
        whenever { vssBackupClientLdk.deleteObject(any(), any()) }.doSuspendableAnswer {
            withContext(Dispatchers.IO) { release.await(BLOCKED_VSS_CALL_MAX_WAIT_MS, TimeUnit.MILLISECONDS) }
            Result.success(true)
        }

        try {
            assertTrue(sut.start().isSuccess)

            assertTrue(currentTime >= LEGACY_ROUTING_DATA_CLEANUP_TIMEOUT_MS)
            verifyLegacyRoutingDataKept()
            verify(lightningService).recordLegacyRoutingDataAttempt(0)
            assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)

            assertTrue(sut.stop().isSuccess)
            assertTrue(sut.start().isSuccess)

            verifyBlocking(vssBackupClientLdk, times(1)) { setup(any()) }
            verify(lightningService, times(1)).recordLegacyRoutingDataAttempt(0)
        } finally {
            release.countDown()
        }
        verify(lightningService, after(LINGERING_VSS_JOB_SETTLE_MS).never()).markLegacyRoutingDataCleared(any())
        verifyBlocking(lightningService, never()) { resetNetworkGraph(any()) }
    }

    @Test
    fun `start deletes nothing when a wipe began while the cleanup waited`() = test {
        stubLegacyRoutingDataCleanup()
        whenever { vssBackupClientLdk.setup(any()) }.doSuspendableAnswer {
            sut.setWiping(true)
            Result.success(Unit)
        }

        val result = sut.start()
        sut.setWiping(false)

        assertTrue(result.isSuccess)
        verifyBlocking(vssBackupClientLdk, never()) { getObject(any(), any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
        verify(lightningService, never()).recordLegacyRoutingDataAttempt(any())
    }

    @Test
    fun `start deletes nothing when a wipe was requested while the cleanup read the schema version`() = test {
        stubLegacyRoutingDataCleanup()
        var wipe: Job? = null
        whenever { vssBackupClientLdk.getObject(any(), any()) }.doSuspendableAnswer {
            wipe = launch(start = CoroutineStart.UNDISPATCHED) { sut.wipeStorage(0) }
            Result.success(VSS_SCHEMA_V1)
        }

        sut.start()
        wipe?.join()

        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
        verifyLegacyRoutingDataKept()
    }

    @Test
    fun `detached restart drains its old stop without starting replacement wallet`() = test {
        startNodeForTesting()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningService.stop()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
        }
        val restart = launch { sut.restartNodeDetached() }
        entered.await()
        var replaced = false
        val recovery = connectionRecoveryFixture(settingsStore, vssClients = vssClients)
        val transition = launch { recovery.withIdentityChange { replaced = true } }
        runCurrent()
        assertFalse(replaced)
        release.complete(Unit)
        transition.join()
        restart.join()
        assertTrue(replaced)
        assertTrue(restart.isCancelled)
        verify(lightningService, times(1)).start(anyOrNull(), any())
        verify(vssBackupClientLdk, never()).deleteObjects(any(), any())
    }

    @Test
    fun `manual graph reset cannot delete after wallet identity replacement`() = test {
        val entered = CompletableDeferred<Unit>()
        whenever(lightningService.resetNetworkGraph(any())).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        val reset = launch { sut.resetNetworkGraph() }
        entered.await()
        val recovery = connectionRecoveryFixture(settingsStore, vssClients = vssClients)
        recovery.withIdentityChange {}
        reset.join()
        assertTrue(reset.isCancelled)
        verify(vssBackupClientLdk, never()).deleteObjects(any(), any())
    }

    @Test
    fun `resetNetworkGraph clears local cache and VSS copy`() = test {
        whenever(vssBackupClientLdk.deleteObjects(any(), any())).thenReturn(Result.success(Unit))

        val result = sut.resetNetworkGraph()

        assertTrue(result.isSuccess)
        verify(lightningService).resetNetworkGraph(0)
        verify(vssBackupClientLdk).deleteObjects(listOf("network_graph"), 0)
    }

    @Test
    fun `resetNetworkGraph fails when VSS delete fails`() = test {
        whenever(vssBackupClientLdk.deleteObjects(any(), any()))
            .thenReturn(Result.failure(RuntimeException("vss unavailable")))

        val result = sut.resetNetworkGraph()

        assertTrue(result.isFailure)
        verify(lightningService).resetNetworkGraph(0)
    }

    @Test
    fun `pending wallet recovery blocks new receiving data while node remains available`() = test {
        startNodeForTesting()
        whenever(lightningService.newAddress()).thenReturn("address")
        for (marker in listOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE, Keychain.Key.USDT_PENDING_BACKUP_RESTORE)) {
            whenever(keychain.exists(marker.name)).thenReturn(true)
            assertIs<WalletBackupRestorePendingError>(sut.newAddress().exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.newAddressForType(AddressType.P2WPKH).exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.newAddressInfoForType(AddressType.P2WPKH).exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.createInvoice(description = "test").exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.createInvoiceMsats(1000uL, "test").exceptionOrNull())
            assertTrue(sut.revealReceiveAddresses(505, AddressType.P2WPKH).isSuccess)
            assertTrue(sut.sync().isSuccess)
            whenever(keychain.exists(marker.name)).thenReturn(false)
        }
        verify(lightningService, never()).newAddress()
        verify(lightningService, never()).newAddressForType(any())
        verify(lightningService, never()).newAddressInfoForType(any())
        verify(lightningService, never()).receive(anyOrNull(), any(), any())
        verify(lightningService, never()).receiveMsats(any(), any(), any())
        assertEquals("address", sut.newAddress().getOrThrow())
    }

    @Test
    fun `pending wallet recovery prevents ordinary payment admission`() = test {
        startNodeForTesting()
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        var beforeSend = false
        sut.payInvoice("invoice", null, onBeforeSend = {
            beforeSend = true
            true
        })
        assertFalse(beforeSend)
        assertIs<WalletBackupRestorePendingError>(sut.sendOnChain("address", 1000uL).exceptionOrNull())
        verify(onchainSendAttemptStore, never()).current()
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `pending wallet recovery prevents spark payment dispatch`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        var beforeSend = false

        val result = sut.payInvoice("invoice", 1_000uL, onBeforeSend = {
            beforeSend = true
            true
        })

        assertIs<WalletBackupRestorePendingError>(result.exceptionOrNull())
        assertFalse(beforeSend)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `spark payment keeps the deadline and the fee limit`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        val deadline = Instant.fromEpochSeconds(1_800_000_000)

        val result = sut.payInvoice("invoice", 1_000uL, deadline, maxTotalRoutingFeeMsat = 10_000uL) { true }

        assertEquals("hash", result.getOrThrow())
        verify(sparkRepo).payInvoice(eq("invoice"), eq(1_000uL), eq(deadline), eq(10_000uL), any())
    }

    @Test
    fun `a spark retry rechecks only the payment's authorization`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        val checks = mutableListOf<Boolean>()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            repeat(2) { checks += authorize() }
            Result.success("hash")
        }
        var submissionChecks = 0

        val result = sut.payInvoiceAuthorizedAtSubmission("invoice", 1_000uL, { ++submissionChecks > 0 }) { true }

        assertEquals("hash", result.getOrThrow())
        assertEquals(listOf(true, true), checks)
        assertEquals(1, submissionChecks)
    }

    /** Answers a node send as the node's queue does: its last check runs once the send's turn comes. */
    /** Answers a node send with [answer] once its checks at submission pass, as the node's queue runs them. */
    private suspend fun stubNodeSend(answer: suspend () -> PaymentId) {
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            if (!it.getArgument<suspend () -> Boolean>(4)()) throw AppError(ServiceError.PaymentStoppedAtSubmission())
            answer()
        }
    }

    private suspend fun stubQueuedNodeSend(whileQueued: () -> Unit = {}, onChecked: suspend (Boolean) -> Unit = {}) {
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            whileQueued()
            val isAuthorized = it.getArgument<suspend () -> Boolean>(4)()
            onChecked(isAuthorized)
            if (!isAuthorized) throw AppError(ServiceError.PaymentStoppedAtSubmission())
            "hash"
        }
    }

    @Test
    fun `a node send checks its authorization again where it is submitted`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        val checks = mutableListOf<Boolean>()
        stubQueuedNodeSend { checks += it }

        sut.payInvoiceAuthorizedAtSubmission("bolt11", 1_000uL, { false }) { true }

        assertEquals(listOf(false), checks)
    }

    @Test
    fun `a node send stopped at submission keeps an earlier send of the invoice`() = test {
        // An earlier node send of this invoice is pending or paid, so its hash is kept.
        val store = CacheStore(InMemoryDataStore(knownNode.copy(ldkSendHashes = listOf("bolt11"))))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenAnswer { throw AppError(ServiceError.PaymentStoppedAtSubmission()) }

        sut.payInvoiceAuthorizedAtSubmission("bolt11", 1_000uL, { false }) { true }

        assertEquals(listOf("bolt11"), store.data.first().ldkSendHashes, "The earlier send's hash must stay")
    }

    @Test
    fun `a payment request's spark send checks its authorization again right before sending`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        val checks = mutableListOf<Boolean>()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            repeat(2) { checks += authorize() }
            Result.failure(ServiceError.PaymentStoppedAtSubmission())
        }
        var isAllowed = true

        sut.payInvoiceRecheckedAtSubmission("invoice", 1_000uL, null) { isAllowed.also { isAllowed = false } }

        assertEquals(listOf(true, false), checks)
    }

    @Test
    fun `a payment request's checks are told the rail the send leaves on`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            repeat(2) { authorize() }
            Result.success("hash")
        }
        val rails = mutableListOf<LightningRail>()

        whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)
        sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { rails.add(it) }
        assertEquals(listOf(LightningRail.Ldk, LightningRail.Ldk), rails)

        rails.clear()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        sut.payInvoiceRecheckedAtSubmission("invoice", 1_000uL, null) { rails.add(it) }
        assertEquals(listOf(LightningRail.Spark, LightningRail.Spark), rails)
    }

    @Test
    fun `a payment request's node send stops at submission when its authorization lapses`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        var isAllowed = true
        // The authorization lapses while the send waits in the node's queue.
        stubQueuedNodeSend(whileQueued = { isAllowed = false })

        val result = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { isAllowed }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
    }

    @Test
    fun `a payment request's node send stopped at submission leaves no record of a send`() = test {
        val store = CacheStore(InMemoryDataStore(knownNode))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        var isAllowed = true

        sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { isAllowed.also { isAllowed = false } }

        // A retry on Spark while the node can't list its payments isn't refused as a possible node send.
        assertEquals(emptyList(), store.data.first().ldkSendHashes)
        assertEquals(completeAt, store.data.first().ldkSendHashesCompleteAt, "The node's other sends are still known")
    }

    @Test
    fun `an earlier send listed while a node send of its invoice is stopped still holds spark`() = test {
        stubQueuedNodeSend()
        stubSparkSend()
        // The node hasn't listed its sends yet, or did before another phone paid the invoice.
        for (known in listOf(AppCacheData(), knownNode)) {
            val store = CacheStore(InMemoryDataStore(known))
            sut = repoWith(store)
            whenever(lightningService.listPayments()).thenReturn(null)
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)
            startNodeForTesting()
            whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
            val submission = CompletableDeferred<Unit>()
            val refusal = CompletableDeferred<Unit>()
            var checks = 0
            val refused = async {
                sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) {
                    if (++checks == 2) {
                        submission.complete(Unit)
                        refusal.await()
                    }
                    checks < 2
                }
            }
            submission.await()
            // Another payment has the node list its sends while this one waits to be stopped.
            whenever(lightningService.listPayments())
                .thenReturn(listOf(nodeSend("bolt11", PaymentStatus.SUCCEEDED, updatedAt = completeAt)))
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            sut.payInvoice("other", 1_000uL)
            val listedAt = assertNotNull(store.data.first().ldkSendHashesCompleteAt)
            assertNotEquals(known.ldkSendHashesCompleteAt, listedAt)

            refusal.complete(Unit)

            assertIs<ServiceError.PaymentStoppedAtSubmission>(refused.await().exceptionOrNull())
            val left = store.data.first()
            assertEquals(listOf("bolt11"), left.ldkSendHashes, "The earlier send's hash went with the stopped one's")
            assertEquals(listedAt, left.ldkSendHashesCompleteAt)
            whenever(lightningService.listPayments()).thenReturn(null)
            assertIs<ServiceError.NodeNotStarted>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
        }
    }

    @Test
    fun `a node send stopped before the node listed its sends holds spark until a listing shows none`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        whenever(lightningService.listPayments()).thenReturn(null)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        var isAllowed = true

        sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { isAllowed.also { isAllowed = false } }

        assertEquals(listOf("bolt11"), store.data.first().ldkSendHashes, "An earlier send of it can be missing")
        assertNull(store.data.first().ldkSendHashesCompleteAt)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSend()
        assertIs<ServiceError.NodeNotStarted>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())

        whenever(lightningService.listPayments()).thenReturn(emptyList())
        assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
        assertEquals(emptyList(), store.data.first().ldkSendHashes)
    }

    @Test
    fun `a payment request's node send stopped at submission stays refused when dropping its record fails`() = test {
        val store = spy(CacheStore(InMemoryDataStore(knownNode)))
        doSuspendableAnswer { throw IOException("disk full") }.whenever(store).dropLdkUnsentSend(any(), any())
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        var isAllowed = true

        val result =
            sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { isAllowed.also { isAllowed = false } }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        verify(store).dropLdkUnsentSend(eq("bolt11"), any())
    }

    @Test
    fun `a payment request's node send stopped at submission keeps an earlier send's record`() = test {
        val store = CacheStore(InMemoryDataStore(knownNode.copy(ldkSendHashes = listOf("bolt11"))))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        var isAllowed = true

        sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { isAllowed.also { isAllowed = false } }

        assertEquals(listOf("bolt11"), store.data.first().ldkSendHashes, "The earlier send's hash must stay")
    }

    @Test
    fun `a repeat while a payment request's node send waits goes out once that one is stopped`() = test {
        val store = CacheStore(InMemoryDataStore(knownNode))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        val submitted = mutableListOf<Boolean>()
        stubQueuedNodeSend { submitted += it }
        val refusal = CompletableDeferred<Unit>()
        var checks = 0
        val refused = async {
            sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) {
                if (++checks == 2) refusal.await()
                checks < 2
            }
        }
        runCurrent()

        val repeat = async { sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null) { true } }
        runCurrent()
        assertEquals(emptyList(), submitted)
        assertFalse(repeat.isCompleted, "Nothing would end it if it was told as pending")

        refusal.complete(Unit)

        assertIs<ServiceError.PaymentStoppedAtSubmission>(refused.await().exceptionOrNull())
        assertEquals("hash", repeat.await().getOrThrow())
        assertEquals(listOf(false, true), submitted)
    }

    @Test
    fun `a send that ends while it waits for the node's queue leaves nothing held`() = test {
        val (store) = startWithKeptSends()
        val queue = CompletableDeferred<Unit>()
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            queue.await()
            it.getArgument<suspend () -> Boolean>(4)()
            "h"
        }
        val payment = launch { sut.payInvoice("h") }
        runCurrent()
        assertEquals(emptySet(), store.data.first().ldkUncertainSends, "The app can stop here")

        payment.cancelAndJoin()

        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
        assertFalse(sut.isNodeSendOpen("h"))
        queue.complete(Unit)
        assertEquals("h", sut.payInvoice("h").getOrThrow())
    }

    @Test
    fun `a send whose hold can't be saved never reaches the node`() = test {
        startWithKeptSends(CacheStore(FullDataStore(AppCacheData(ldkSendHashesSeeded = true))))
        var sends = 0
        stubNodeSend { "h".also { sends++ } }
        isStorageFull = true
        var checks = 0

        val result = sut.payInvoiceRecheckedAtSubmission("h", null, null) { true.also { checks++ } }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        assertEquals(1, checks, "Its caller notes a send as leaving at the last check")
        assertEquals(0, sends)
    }

    @Test
    fun `a send whose authorization lapses while its hold is saved never reaches the node`() = test {
        var isAllowed = true
        val kept =
            InMemoryDataStore(knownNode.copy(ldkSendHashes = listOf("h"), ldkFailedSends = setOf("h")))
        val (store) = startWithKeptSends(
            CacheStore(
                object : DataStore<AppCacheData> by kept {
                    override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData) =
                        kept.updateData(transform).also { if ("h" in it.ldkUncertainSends) isAllowed = false }
                },
            ),
        )
        var sends = 0
        stubNodeSend { "h".also { sends++ } }

        val result = sut.payInvoiceAuthorizedAtSubmission("h", null, { isAllowed }) { true }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        assertEquals(0, sends)
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
        assertFalse(sut.isNodeSendOpen("h"), "The one before it failed")
    }

    @Test
    fun `after a restart a spark failure never ends the node's retry that may be out`() = test {
        startWithKeptSends(
            CacheStore(InMemoryDataStore(knownNode.copy(ldkSendHashes = listOf("h"), ldkUncertainSends = setOf("h")))),
        )
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.settledSendEvent("h")).thenReturn(nodeFailure("h"))

        @Suppress("UNCHECKED_CAST")
        (sparkRepo.nodeEvents as MutableSharedFlow<Event>).emit(nodeFailure("h"))
        runCurrent()

        assertEquals(emptyList(), events.toList())
        assertTrue(sut.canStillPay("h", isOfSpark = true))
        assertNull(sut.settledSparkSendEvent("h"))
    }

    @Test
    fun `after a restart a spark failure is told only once the node's open send of the invoice failed`() = test {
        // The node listed the send, so it isn't uncertain any more.
        val (store) = startWithKeptSends(CacheStore(InMemoryDataStore(knownNode.copy(ldkSendHashes = listOf("h")))))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.settledSendEvent("h")).thenReturn(nodeFailure("h"))

        @Suppress("UNCHECKED_CAST")
        val sparkEvents = sparkRepo.nodeEvents as MutableSharedFlow<Event>
        sparkEvents.emit(nodeFailure("h"))
        runCurrent()

        assertEquals(emptyList(), events.toList())
        assertNull(sut.settledSparkSendEvent("h"))

        val paid = Event.PaymentSuccessful("h", "h", paymentPreimage = null, feePaidMsat = null)
        sparkEvents.emit(paid)
        runCurrent()
        assertEquals(listOf<Event>(paid), events.toList(), "Paid by Spark")

        store.addLdkFailedSend("h")
        sparkEvents.emit(nodeFailure("h"))
        runCurrent()
        assertEquals(listOf(paid, nodeFailure("h")), events.toList())
        assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h"))
    }

    @Test
    fun `an earlier spark failure never settles a retry that waits for the node or begins meanwhile`() = test {
        startWithKeptSends()
        whenever(sparkRepo.settledSendEvent("h")).thenReturn(nodeFailure("h"))
        assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h"))
        val queue = CompletableDeferred<Unit>()
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            queue.await()
            it.getArgument<suspend () -> Boolean>(4)()
            "h"
        }
        val payment = launch { sut.payInvoice("h") }
        runCurrent()

        assertNull(sut.settledSparkSendEvent("h"), "Nothing holds it yet")

        payment.cancelAndJoin()
        assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h"))
        stubNodeSend { "h" }
        whenever(sparkRepo.settledSendEvent("h")).doSuspendableAnswer {
            sut.payInvoice("h").getOrThrow()
            nodeFailure("h")
        }
        assertNull(sut.settledSparkSendEvent("h"), "Sent while Spark was asked")
    }

    @Test
    fun `an earlier spark failure never settles a retry the node is paying`() = test {
        startNodeForTesting()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("hash")))
        sut.payInvoice("bolt11", 1_000uL)
        assertTrue(sut.isSparkSend("hash"))

        whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "hash" }
        assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
        @Suppress("UNCHECKED_CAST")
        (sparkRepo.nodeEvents as MutableSharedFlow<Event>)
            .emit(Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR))
        runCurrent()

        assertTrue(events.none { it is Event.PaymentFailed })
        assertNull(sut.settledSparkSendEvent("hash"))
        verify(sparkRepo, never()).settledSendEvent(any())
        assertFalse(sut.isSparkSend("hash"))
    }

    @Test
    fun `a late spark failure is an earlier attempt's once spark has the retry as paid or holds it`() = test {
        startNodeForTesting()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        sut.payInvoice("bolt11", 1_000uL).getOrThrow()
        val failure = Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR)
        for ((isPaid, isHeld) in listOf(false to false, true to false, false to true)) {
            val isRetried = isPaid || isHeld
            val case = "Paid: $isPaid, held: $isHeld"
            events.clear()
            whenever(sparkRepo.isToldPaid("hash")).thenReturn(isPaid)
            whenever(sparkRepo.holdsSend("hash")).thenReturn(isHeld)

            @Suppress("UNCHECKED_CAST")
            (sparkRepo.nodeEvents as MutableSharedFlow<Event>).emit(failure)
            runCurrent()

            assertEquals(listOf<Event>(failure).filterNot { isRetried }, events, case)
            // Also for one told before, which Send reads only once its call returns.
            assertEquals(isRetried, sut.isOfEarlierAttempt(failure, isOfSpark = true), case)
            assertEquals(isRetried, sut.canStillPay("hash", isOfSpark = true), case)
        }
    }

    @Test
    fun `a late spark failure is an earlier attempt's when the retry ends as paid between both looks`() = test {
        // Spark notes a send as paid before its hold ends.
        var isPaid = false
        whenever(sparkRepo.isToldPaid("hash")).thenAnswer { isPaid }
        whenever(sparkRepo.holdsSend("hash")).thenAnswer { false.also { isPaid = true } }

        assertTrue(sut.canStillPay("hash", isOfSpark = true))
    }

    @Test
    fun `a spark retry of an invoice the node failed is the send that settles it`() = test {
        startNodeForTesting()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "hash" }
        sut.payInvoice("bolt11", 1_000uL).getOrThrow()
        assertFalse(sut.isSparkSend("hash"))

        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        sut.payInvoice("bolt11", 1_000uL).getOrThrow()
        val succeeded = Event.PaymentSuccessful("hash", "hash", "preimage", 0uL)
        @Suppress("UNCHECKED_CAST")
        (sparkRepo.nodeEvents as MutableSharedFlow<Event>).emit(succeeded)
        runCurrent()

        assertTrue(sut.isSparkSend("hash"))
        assertEquals(listOf<Event>(succeeded), events)
    }

    @Test
    fun `an invoice the node is still paying is not sent again through spark`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "hash" }
        sut.payInvoice("bolt11", 1_000uL).getOrThrow()
        val inFlight = PaymentDetails(
            id = "hash",
            kind = PaymentKind.Bolt11(
                hash = "hash",
                preimage = null,
                secret = null,
                description = null,
                bolt11 = "bolt11",
            ),
            amountMsat = 1_000_000uL,
            feePaidMsat = null,
            direction = PaymentDirection.OUTBOUND,
            status = PaymentStatus.PENDING,
            latestUpdateTimestamp = 0uL,
        )
        whenever(lightningService.listPayments()).thenReturn(listOf(inFlight))
        // The HTLC in flight leaves the channel too little outbound, so the retry falls to Spark.
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        val retry = sut.payInvoice("bolt11", 1_000uL)

        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        assertIs<PaymentPendingException>(retry.exceptionOrNull())
    }

    @Test
    fun `an invoice the node sent fails rather than pends through spark while the node can't list it`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        val retry = sut.payInvoice("bolt11", 1_000uL)

        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        // A Pending would wait on a node event that may never come, so it fails until the node can list again.
        assertIs<ServiceError.NodeNotStarted>(retry.exceptionOrNull())
    }

    @Test
    fun `a spark send held for the node's listing is retried once the starting node runs`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        var authorizations = 0

        val payment = async { sut.payInvoice("bolt11", 1_000uL, onBeforeSend = { authorizations++ == 0 }) }
        runCurrent()
        assertFalse(payment.isCompleted, "The send failed instead of waiting for the starting node")
        assertEquals(0, authorizations, "The send was authorized before the node listed its sends")
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        startNodeForTesting()

        assertEquals("hash", payment.await().getOrThrow())
        verify(sparkRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark send held for the node's listing fails with the hold once the node start times out`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var isAuthorizationAsked = false

        val payment = async {
            sut.payInvoice("bolt11", 1_000uL, onBeforeSend = {
                isAuthorizationAsked = true
                true
            })
        }
        advanceTimeBy(59.seconds)
        assertFalse(payment.isCompleted)
        advanceTimeBy(2.seconds)

        assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        assertFalse(isAuthorizationAsked)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark send held for the node's listing fails at once when the node cannot run`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()

        assertTrue(payment.isCompleted)
        assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    // Reachable only while a running node is being reset: the stale-graph restart and the recovery screen's reset.
    @Test
    fun `a held spark send fails with the hold after the bound when a running node never lists`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        advanceTimeBy(59.seconds)
        assertFalse(payment.isCompleted, "The send gave up while the node could still list its sends in time")
        advanceTimeBy(2.seconds)

        assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a listing that fails during the hold returns the hold's failure instead of throwing`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        var listings = 0
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            if (listings++ == 0) null else throw AppError("listing failed")
        }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        val payment = runCatching { sut.payInvoice("bolt11", 1_000uL) }

        assertTrue(payment.isSuccess, "The send threw instead of returning its failure")
        assertIs<ServiceError.NodeNotStarted>(payment.getOrThrow().exceptionOrNull())
        assertTrue(listings > 1)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a held spark send keeps waiting through a failed start when another start is queued`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.sync()).thenReturn(Unit)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        val failed = CompletableDeferred<Unit>()
        var starts = 0
        whenever { lightningService.start(anyOrNull(), any()) }.doSuspendableAnswer {
            if (starts++ == 0) {
                failed.await()
                throw AppError("start failed")
            }
        }

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        val failingStart = async { sut.start(shouldRetry = false) }
        runCurrent()
        val queuedStart = async { sut.start(shouldRetry = false) }
        runCurrent()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        failed.complete(Unit)

        assertTrue(failingStart.await().isFailure)
        assertTrue(queuedStart.await().isSuccess)
        assertEquals("hash", payment.await().getOrThrow())
    }

    @Test
    fun `a held spark send ends when a wipe begins, before any storage is wiped`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        sut.setWiping(true)
        assertTrue(sut.start().isFailure)
        runCurrent()

        assertTrue(payment.isCompleted, "The send kept waiting through a wipe")
        assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark send held while a restart stops the node is retried once the restart runs it`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        withHeldStop { stopped ->
            val restart = async { sut.restartNode() }
            runCurrent()
            whenever(lightningService.listPayments()).thenReturn(null)

            val payment = async { sut.payInvoice("bolt11", 1_000uL) }
            runCurrent()
            assertFalse(payment.isCompleted)
            whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            stopped.complete(Unit)

            assertTrue(restart.await().isSuccess)
            assertEquals("hash", payment.await().getOrThrow())
        }
    }

    @Test
    fun `a held spark send waits for the listing when the node runs before it can list`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        advanceTimeBy(5.seconds)
        assertFalse(payment.isCompleted, "The send used its retry before the node could list")
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())

        assertEquals("hash", payment.await().getOrThrow())
        verify(sparkRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a held spark send sends nothing when its caller is cancelled during the wait`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var isAuthorizationAsked = false

        val payment = async {
            sut.payInvoice("bolt11", 1_000uL, onBeforeSend = {
                isAuthorizationAsked = true
                true
            })
        }
        runCurrent()
        assertFalse(payment.isCompleted)
        payment.cancel()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        startNodeForTesting()
        advanceTimeBy(2.minutes)

        assertTrue(payment.isCancelled)
        assertFalse(isAuthorizationAsked)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a held spark send fails promptly when the node start fails`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(lightningService.node).thenReturn(mock())
        whenever { lightningService.start(anyOrNull(), any()) }.doSuspendableAnswer { throw AppError("start failed") }

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        assertFalse(payment.isCompleted)
        assertTrue(sut.start(shouldRetry = false).isFailure)
        runCurrent()

        assertTrue(payment.isCompleted, "The send kept waiting for a node whose start failed")
        assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a held spark send sends nothing when the wallet is wiped during the wait`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        whenever(sparkRepo.wipe(0)).thenReturn(Result.success(Unit))
        whenever(lightningService.node).thenReturn(mock())
        withHeldStop { stopped ->
            var isAuthorizationAsked = false

            val payment = async {
                sut.payInvoice("bolt11", 1_000uL, onBeforeSend = {
                    isAuthorizationAsked = true
                    true
                })
            }
            runCurrent()
            val wipe = launch { sut.wipeStorage(0) }
            runCurrent()
            // The next wallet's node starts behind the wipe, so the wait sees a start coming all along.
            whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            val start = launch { startNodeForTesting() }
            runCurrent()
            stopped.complete(Unit)
            wipe.join()
            start.join()

            assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
            assertFalse(isAuthorizationAsked)
            verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }
    }

    @Test
    fun `a spark send held while the node stops is retried once the queued start runs`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))
        withHeldStop { stopped ->
            val stop = launch { sut.stop() }
            runCurrent()
            assertEquals(NodeLifecycleState.Stopping, sut.lightningState.value.nodeLifecycleState)
            whenever(lightningService.listPayments()).thenReturn(null)

            val payment = async { sut.payInvoice("bolt11", 1_000uL) }
            runCurrent()
            assertFalse(payment.isCompleted, "The send failed while the node was stopping")
            val start = launch { sut.start() }
            runCurrent()
            whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            stopped.complete(Unit)
            stop.join()
            start.join()

            assertEquals("hash", payment.await().getOrThrow())
            verify(sparkRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }
    }

    @Test
    fun `a pending node start is awaited through a stop it queued behind`() = test {
        startNodeForTesting()
        withHeldStop { stopped ->
            val stop = launch { sut.stop() }
            runCurrent()
            val wait = async { sut.awaitPendingNodeStart() }
            val start = launch { sut.start() }
            runCurrent()
            assertFalse(wait.isCompleted, "The wait ended while the node was stopping")
            stopped.complete(Unit)
            stop.join()
            start.join()
            wait.await()

            assertTrue(sut.lightningState.value.nodeLifecycleState.isRunning())
        }
    }

    @Test
    fun `a pending node start is awaited while the node is still starting`() = test {
        val starting = CompletableDeferred<Unit>()
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer { starting.await() }
        val start = launch { sut.start() }
        runCurrent()
        assertTrue(sut.lightningState.value.nodeLifecycleState.isStarting())

        val wait = async { sut.awaitPendingNodeStart() }
        runCurrent()
        assertFalse(wait.isCompleted, "The wait ended while the node was starting")
        starting.complete(Unit)
        start.join()
        wait.await()

        assertTrue(sut.lightningState.value.nodeLifecycleState.isRunning())
    }

    @Test
    fun `a pending node start returns at once when the node is stopped with no start coming`() = test {
        startNodeForTesting()
        sut.stop()

        sut.awaitPendingNodeStart()

        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `a spark send held while the node stops fails once it is stopped with no start coming`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        withHeldStop { stopped ->
            val stop = launch { sut.stop() }
            runCurrent()
            whenever(lightningService.listPayments()).thenReturn(null)

            val payment = async { sut.payInvoice("bolt11", 1_000uL) }
            runCurrent()
            assertFalse(payment.isCompleted)
            stopped.complete(Unit)
            stop.join()
            runCurrent()

            assertTrue(payment.isCompleted, "The send kept waiting for a node nothing starts")
            assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
            verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }
    }

    @Test
    fun `the retry after the node starts returns the node's payment when it lists the invoice as paid`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var isAuthorizationAsked = false

        val payment = async {
            sut.payInvoice("bolt11", 1_000uL, onBeforeSend = {
                isAuthorizationAsked = true
                true
            })
        }
        runCurrent()
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("bolt11", PaymentStatus.SUCCEEDED)))
        startNodeForTesting()

        assertEquals("bolt11", payment.await().getOrThrow())
        assertFalse(isAuthorizationAsked)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `the retry after the node starts pays over the node when its channels cover the amount`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("spark-hash"))
        stubNodeSend { "node-hash" }

        val payment = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        assertFalse(payment.isCompleted)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashesSeeded = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(lightningService.channels).thenReturn(
            listOf(createChannelDetails().copy(isUsable = true, nextOutboundHtlcLimitMsat = 2_000_000uL)),
        )
        startNodeForTesting()

        assertEquals("node-hash", payment.await().getOrThrow())
        verify(lightningService, times(1)).send(eq("bolt11"), eq(1_000uL), anyOrNull(), anyOrNull(), any())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `the retry after the node starts sends nothing when the node lists its earlier send`() = test {
        sut.setInitNodeLifecycleState()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(ldkSendHashes = listOf("bolt11"))))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var isAuthorizationAsked = false

        val payment = async {
            sut.payInvoice("bolt11", 1_000uL, onBeforeSend = {
                isAuthorizationAsked = true
                true
            })
        }
        runCurrent()
        assertFalse(payment.isCompleted)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("bolt11", PaymentStatus.PENDING)))
        startNodeForTesting()

        assertIs<PaymentPendingException>(payment.await().exceptionOrNull())
        assertFalse(isAuthorizationAsked)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `spark still pays while the node can't list when the node never tried the invoice`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
    }

    @Test
    fun `spark refuses an invoice from before the restore while the node hasn't listed since it`() = test {
        startNodeForTesting()
        restoredCacheWithInvoiceAt(restoredAt - 60)
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        assertIs<ServiceError.NodeNotStarted>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
        whenever(coreService.decode("bolt11")).thenThrow(IllegalStateException("undecodable"))
        assertIs<ServiceError.NodeNotStarted>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `spark pays an invoice from after the restore while the node is down`() = test {
        startNodeForTesting()
        restoredCacheWithInvoiceAt(restoredAt + 60)
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
    }

    @Test
    fun `spark is never held on an install that was never restored`() = test {
        startNodeForTesting()
        whenever(coreService.decode("bolt11"))
            .thenReturn(Scanner.Lightning(lightningInvoice("bolt11").copy(timestampSeconds = 1uL)))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
    }

    @Test
    fun `the node's listing after a restore seeds its hashes and ends the hold`() = test {
        val cache = AppCacheData(ldkSendHashesSeeded = true, ldkHistoryUnseededSince = restoredAt)
        val store = CacheStore(InMemoryDataStore(cache))
        sut = repoWith(store)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("paid", PaymentStatus.SUCCEEDED)))

        startNodeForTesting()

        assertNull(store.data.first().ldkHistoryUnseededSince)
        assertEquals(listOf("paid"), store.data.first().ldkSendHashes)
    }

    @Test
    fun `the channels the node lists are counted, whatever their state`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()))
        sut = repoWith(store)
        val unusable = createChannelDetails().copy(isUsable = false, isChannelReady = false)
        whenever(lightningService.channels).thenReturn(listOf(unusable))

        startNodeForTesting()
        assertEquals(1, store.data.first().knownChannelCount)

        whenever(lightningService.channels).thenReturn(emptyList())
        sut.syncState()
        assertEquals(0, store.data.first().knownChannelCount)
    }

    @Test
    fun `a number of channels that couldn't be kept is kept with a later listing`() = test {
        val data = InMemoryDataStore(AppCacheData(knownChannelCount = 0))
        var isFull = true
        val store = CacheStore(
            object : DataStore<AppCacheData> by data {
                override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData) =
                    data.updateData { before ->
                        transform(before).also {
                            if (isFull && it.knownChannelCount != before.knownChannelCount) throw IOException("full")
                        }
                    }
            },
        )
        sut = repoWith(store)
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails()))
        startNodeForTesting()
        assertEquals(0, store.data.first().knownChannelCount)

        isFull = false
        sut.syncState()

        assertEquals(1, store.data.first().knownChannelCount)
    }

    @Test
    fun `a number of channels listed again while it fails to be kept is kept then`() = test {
        val data = InMemoryDataStore(AppCacheData(knownChannelCount = 0))
        val failure = CompletableDeferred<Unit>()
        var fails = true
        val store = CacheStore(
            object : DataStore<AppCacheData> by data {
                override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData): AppCacheData {
                    val before = data.data.first()
                    if (fails && transform(before).knownChannelCount != before.knownChannelCount) {
                        fails = false
                        failure.await()
                        throw IOException("full")
                    }
                    return data.updateData(transform)
                }
            },
        )
        sut = repoWith(store)
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails()))
        startNodeForTesting()
        sut.syncState()
        assertEquals(0, store.data.first().knownChannelCount)

        failure.complete(Unit)
        runCurrent()

        assertEquals(1, store.data.first().knownChannelCount)
    }

    @Test
    fun `what spark can pay follows its funds, alone and once the node runs`() = test {
        launchWhileNodeStarts()
        val spark = MutableStateFlow(SparkState())
        whenever(sparkRepo.state).thenReturn(spark)
        whenever(sparkRepo.canSend(1uL)).thenAnswer { spark.value.canSend(1uL) }
        val sats = mutableListOf<ULong>()
        fun isNodeRunning() = sut.lightningState.value.nodeLifecycleState.isRunning()
        val watching = launch { sut.sparkAloneChanges.map { sut.sparkPayableSats(isNodeRunning()) }.toList(sats) }
        runCurrent()

        for (balance in listOf(1_000uL, 5_000uL, 0uL, 2_000uL)) {
            spark.value = SparkState(isReady = true, balanceSats = balance)
            runCurrent()
        }
        startNodeForTesting()
        spark.value = SparkState(isReady = true, balanceSats = 5_000uL)
        runCurrent()
        spark.value = SparkState(isReady = false, balanceSats = 5_000uL)
        runCurrent()
        watching.cancel()

        assertEquals(listOf(0uL, 997uL, 4_987uL, 0uL, 1_995uL, 4_987uL, 0uL), sats.withoutRepeats())
    }

    @Test
    fun `a total that holds the fees is covered by a spark balance of exactly that much`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true, balanceSats = 1_010uL)))

        assertTrue(sut.isCoveredBySparkBalance(1_010uL))
        assertFalse(sut.isCoveredBySparkBalance(1_011uL))

        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true, isExiting = true)))
        assertFalse(sut.isCoveredBySparkBalance(0uL), "Exiting")
    }

    @Test
    fun `spark can pay nothing before the node runs while a channel is known`() = test {
        launchWhileNodeStarts(knownNode.copy(knownChannelCount = 1))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true, balanceSats = 1_000uL)))
        whenever(sparkRepo.canSend(1uL)).thenReturn(true)
        assertEquals(0uL, sut.sparkPayableSats(isNodeRunning = false))

        startNodeForTesting()

        assertEquals(997uL, sut.sparkPayableSats(isNodeRunning = true))
    }

    private fun List<ULong>.withoutRepeats() = filterIndexed { i, sats -> i == 0 || this[i - 1] != sats }

    @Test
    fun `a node that can't list its channels leaves their number as it was known`() = test {
        for (known in listOf(null, 2)) {
            val store = CacheStore(InMemoryDataStore(AppCacheData(knownChannelCount = known)))
            sut = repoWith(store)
            whenever(lightningService.channels).thenReturn(null)

            startNodeForTesting()

            assertEquals(known, store.data.first().knownChannelCount)
        }
    }

    @Test
    fun `a wipe leaves the number of channels unknown until the next wallet's node lists them`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()))
        sut = repoWith(store)
        whenever(lightningService.channels).thenReturn(emptyList())
        startNodeForTesting()
        assertEquals(0, store.data.first().knownChannelCount)
        whenever(lightningService.stop()).thenReturn(Unit)

        sut.setWiping(true)
        assertTrue(sut.wipeStorage(0).isSuccess)
        store.reset()
        sut.setWiping(false)
        runCurrent()
        assertNull(store.data.first().knownChannelCount)

        startNodeForTesting()
        assertEquals(0, store.data.first().knownChannelCount)
    }

    private val completeAt = 1_700_000_000L

    /** What an install knows whose node ran before and listed no channel and no send. */
    private val knownNode =
        AppCacheData(ldkSendHashesSeeded = true, ldkSendHashesCompleteAt = completeAt, knownChannelCount = 0)

    /** The app right after its launch: the node starts, and Spark is ready with 1,000 sats to send. */
    private suspend fun launchWhileNodeStarts(
        cache: AppCacheData = knownNode,
        data: DataStore<AppCacheData> = InMemoryDataStore(cache),
    ): CacheStore {
        val store = CacheStore(data)
        sut = repoWith(store)
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSend()
        return store
    }

    /** The node's list, which a starting node gives only once it runs. */
    private val nodeListing = CompletableDeferred<List<PaymentDetails>>()

    private suspend fun holdNodeListing() {
        whenever(lightningService.listPayments()).doSuspendableAnswer { nodeListing.await() }
    }

    /** The starting node comes up and lists a send of the invoice that this phone didn't know of. */
    private suspend fun listNodeSend(status: PaymentStatus) {
        nodeListing.complete(listOf(nodeSend("bolt11", status, updatedAt = completeAt + 1)))
        startNodeForTesting()
    }

    /**
     * Has Spark ask twice before it pays, as it does: when it prepared the payment, and right before it sends. With
     * [beforeRetry] that send fails for its leaves, so Spark asks once more before it tries again.
     */
    private suspend fun stubSparkSend(
        whilePreparing: suspend () -> Unit = {},
        betweenChecks: suspend () -> Unit = {},
        beforeRetry: (suspend () -> Unit)? = null,
        onSent: () -> Unit = {},
    ) {
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            whilePreparing()
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            runSuspendCatching {
                check(authorize())
                betweenChecks()
                check(authorize())
                beforeRetry?.let {
                    it()
                    check(authorize())
                }
            }.map {
                onSent()
                "hash"
            }
        }
    }

    @Test
    fun `spark alone pays while the starting node is known to have no channel`() = test {
        launchWhileNodeStarts()

        assertTrue(sut.canPayWithSparkAlone(1_000uL))
        assertTrue(sut.canPayWithSparkAlone(1_000uL, "bolt11"))
        assertFalse(sut.canPayWithSparkAlone(1_001uL, "bolt11"), "Spark doesn't cover it")
    }

    @Test
    fun `spending is short without the node only when spark alone decides and nothing on its way changes it`() = test {
        val settled = SparkState(isReady = true, isBalanceCurrent = true, balanceSats = 900uL)
        val spark = MutableStateFlow(settled)
        whenever(sparkRepo.state).thenReturn(spark)
        launchWhileNodeStarts()
        for (bolt11 in listOf("bolt11", null)) {
            assertTrue(sut.isShortWithSparkAlone(1_000uL, bolt11), "$bolt11")
            assertFalse(sut.isShortWithSparkAlone(1uL, bolt11), "Spark covers '$bolt11'")
        }

        val deposit = SparkDeposit(txid = "deposit", amountSats = 5_000uL, isClaimed = false)
        val unsettled = mapOf(
            "Spark isn't ready" to settled.copy(isReady = false),
            "its balance isn't current" to settled.copy(isBalanceCurrent = false),
            "it reads less than it holds" to settled.copy(keptBalanceSats = 5_000uL),
            "a deposit is on its way" to settled.copy(pendingDepositSats = 5_000uL),
            "a deposit isn't claimed" to settled.copy(deposits = persistentListOf(deposit)),
            "Spark is being left" to settled.copy(isExiting = true),
        )
        for ((name, state) in unsettled) {
            spark.value = state
            assertFalse(sut.isShortWithSparkAlone(1_000uL, "bolt11"), name)
        }

        spark.value = settled
        val unknown = mapOf(
            "it has a channel" to knownNode.copy(knownChannelCount = 1),
            "its channels aren't known" to knownNode.copy(knownChannelCount = null),
            "the node sent it" to knownNode.copy(ldkSendHashes = listOf("bolt11")),
        )
        for ((name, cache) in unknown) {
            launchWhileNodeStarts(cache)
            assertFalse(sut.isShortWithSparkAlone(1_000uL, "bolt11"), name)
        }
    }

    @Test
    fun `spending balance confirmed short requires live settled rails with no unusable channel or post-send read`() =
        test {
            val settled = SparkState(isSupported = true, isReady = true, isBalanceCurrent = true, balanceSats = 900uL)
            val spark = MutableStateFlow(settled)
            whenever(sparkRepo.state).thenReturn(spark)
            whenever(sparkRepo.isReadingBalanceAfterSend()).thenReturn(false)

            whenever(sparkRepo.hasOnlySettledSends()).thenReturn(true)
            whenever(lightningService.listPayments()).thenReturn(emptyList())

            // Running node with listed ready/usable channels short and Spark settled short confirms low funds.
            val shortChannel = createChannelDetails().copy(
                isChannelReady = true,
                isUsable = true,
                nextOutboundHtlcLimitMsat = 500_000uL,
            )
            whenever(lightningService.channels).thenReturn(listOf(shortChannel))
            startNodeForTesting()
            assertTrue(sut.isSpendingBalanceConfirmedShort(1_000uL))

            // A pending send can restore the missing balance. An unavailable listing proves nothing.
            val pending = nodeSend("pending", PaymentStatus.PENDING)
            whenever(lightningService.listPayments()).thenReturn(listOf(pending))
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Node send pending")
            whenever(lightningService.listPayments()).thenReturn(null)
            assertFalse(sut.areSpendingRailsSettled(), "Unknown node payments")
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            whenever(sparkRepo.hasOnlySettledSends()).thenReturn(false)
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Spark send pending")
            whenever(sparkRepo.hasOnlySettledSends()).thenReturn(true)

            // Either rail covering the amount must return false.
            spark.value = settled.copy(balanceSats = 10_000uL)
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Spark covers amount")
            spark.value = settled
            whenever(lightningService.channels).thenReturn(
                listOf(shortChannel.copy(nextOutboundHtlcLimitMsat = 1_000_000uL)),
            )
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Node already received funds")
            sut.syncState()
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "LDK channel covers amount")

            // Unready or disconnected/unusable channels must fail closed.
            whenever(lightningService.channels).thenReturn(listOf(shortChannel.copy(isUsable = false)))
            sut.syncState()
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Unusable channel")
            whenever(lightningService.channels).thenReturn(listOf(shortChannel.copy(isChannelReady = false)))
            sut.syncState()
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Unready channel")

            // Restore short usable channel and verify every unsettled Spark state fails closed.
            whenever(lightningService.channels).thenReturn(listOf(shortChannel))
            sut.syncState()
            assertTrue(sut.isSpendingBalanceConfirmedShort(1_000uL))

            val unsettled = mapOf(
                "Spark not ready" to settled.copy(isReady = false),
                "Spark balance not current" to settled.copy(isBalanceCurrent = false),
                "Spark keptBalanceSats present" to settled.copy(keptBalanceSats = 5_000uL),
                "Spark pending deposit" to settled.copy(pendingDepositSats = 5_000uL),
                "Spark exiting" to settled.copy(isExiting = true),
            )
            for ((name, state) in unsettled) {
                spark.value = state
                assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), name)
            }

            // Reading Spark balance right after a send fails closed.
            spark.value = settled
            whenever(sparkRepo.isReadingBalanceAfterSend()).thenReturn(true)
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Post-send read in flight")
            whenever(sparkRepo.isReadingBalanceAfterSend()).thenReturn(false)

            // Unsupported Spark still confirms short when running LDK channels are all ready, usable, and short.
            spark.value = SparkState(isSupported = false)
            assertTrue(sut.areSpendingRailsSettled())
            assertTrue(sut.isSpendingBalanceConfirmedShort(1_000uL))

            // Stopping clears per-run channel listing; unsupported Spark with non-running node fails closed.
            sut.stop().getOrThrow()
            assertFalse(sut.areSpendingRailsSettled(), "Stopped node without Spark")
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Stopped node without Spark")
            sut.setInitNodeLifecycleState()
            assertFalse(sut.areSpendingRailsSettled(), "Starting node without Spark")
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Starting node without Spark")

            // Null channel listing on a running node must fail closed instead of treating empty list as 0 channels.
            spark.value = settled
            whenever(lightningService.channels).thenReturn(listOf(shortChannel))
            startNodeForTesting()
            assertTrue(sut.isSpendingBalanceConfirmedShort(1_000uL))
            whenever(lightningService.channels).thenReturn(null)
            sut.syncState()
            assertFalse(sut.areSpendingRailsSettled(), "Null channel listing must fail closed")
            assertFalse(sut.isSpendingBalanceConfirmedShort(1_000uL), "Null channel listing must fail closed")
        }

    @Test
    fun `a node send that may be out leaves spending unsettled only until its invoice expired`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = false)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        val channel = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(channel))
        for ((expiresAt, isSettled) in listOf(Long.MAX_VALUE to false, 1L to true)) {
            val held = knownNode.copy(
                ldkSendHashes = listOf("h"),
                ldkSendExpiries = mapOf("h" to expiresAt),
                ldkUncertainSends = setOf("h"),
            )
            sut = repoWith(CacheStore(InMemoryDataStore(held)))
            startNodeForTesting()

            assertEquals(isSettled, sut.areSpendingRailsSettled(), "$expiresAt")
        }
    }

    @Test
    fun `spending isn't short without the node while the last listing has a channel the cache doesn't`() = test {
        val settled = SparkState(isReady = true, isBalanceCurrent = true, balanceSats = 900uL)
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(settled))
        for (channels in listOf(emptyList(), listOf(createChannelDetails()))) {
            val data = InMemoryDataStore(knownNode)
            val store = launchWhileNodeStarts(
                data = object : DataStore<AppCacheData> by data {
                    override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData) =
                        data.updateData { before ->
                            transform(before).also { if (it.knownChannelCount != 0) throw IOException("full") }
                        }
                },
            )
            whenever(lightningService.channels).thenReturn(channels)
            startNodeForTesting()
            sut.stop().getOrThrow()
            // Until it starts again, nothing asked Spark what it holds now.
            assertFalse(sut.isShortWithSparkAlone(1_000uL, "bolt11"))

            sut.setInitNodeLifecycleState()

            assertEquals(0, store.data.first().knownChannelCount)
            assertEquals(channels.isEmpty(), sut.isShortWithSparkAlone(1_000uL, "bolt11"))
        }
    }

    @Test
    fun `spark's balance stops being current before the node counts as starting`() = test {
        launchWhileNodeStarts()
        val states = mutableListOf<NodeLifecycleState>()
        doAnswer { states.add(sut.lightningState.value.nodeLifecycleState) }.whenever(sparkRepo).expectSync()
        startNodeForTesting()
        sut.stop().getOrThrow()

        startNodeForTesting()

        assertFalse(NodeLifecycleState.Starting in states)
        verify(sparkRepo, times(2)).expectSync()
    }

    @Test
    fun `spark alone pays nothing while the wallet has a channel or their number isn't known`() = test {
        for (count in listOf(null, 1, 2)) {
            launchWhileNodeStarts(knownNode.copy(knownChannelCount = count))

            assertFalse(sut.canPayWithSparkAlone(1_000uL, "bolt11"), "with $count channels")
        }
    }

    @Test
    fun `spark alone pays nothing the node may have sent before`() = test {
        launchWhileNodeStarts(knownNode.copy(ldkSendHashes = listOf("bolt11")))
        assertFalse(sut.canPayWithSparkAlone(1_000uL, "BOLT11"), "the node sent it")
        assertTrue(sut.canPayWithSparkAlone(1_000uL, "another"))

        launchWhileNodeStarts(knownNode.copy(ldkSendHashesCompleteAt = null))
        assertFalse(sut.canPayWithSparkAlone(1_000uL, "bolt11"), "a send of the node can be missing")

        launchWhileNodeStarts(knownNode.copy(ldkHistoryUnseededSince = restoredAt))
        assertFalse(sut.canPayWithSparkAlone(1_000uL, "bolt11"), "not listed since the restore")
    }

    @Test
    fun `spark alone pays after an update once the node listed all its sends, but none of those`() = test {
        for (count in listOf(2, 200)) {
            // An older version kept that the node listed its sends, not whether it dropped some of them since.
            val older = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true, knownChannelCount = 0)))
            sut = repoWith(older)
            sut.setInitNodeLifecycleState()
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            assertFalse(sut.canPayWithSparkAlone(1_000uL, "another"), "$count sends, not listed since")

            // None of the invoices tells when it expires, so all of them are kept.
            val sends = List(count) { nodeSend("paid$it", PaymentStatus.SUCCEEDED) }
            whenever(lightningService.listPayments()).thenReturn(sends)
            startNodeForTesting()
            sut = repoWith(older)
            sut.setInitNodeLifecycleState()

            assertFalse(sut.canPayWithSparkAlone(1_000uL, "paid0"), "the node paid it, of $count")
            assertTrue(sut.canPayWithSparkAlone(1_000uL, "another"), "$count sends")
        }
    }

    @Test
    fun `a listing keeps what another phone sent since the last one but reads no older invoice again`() = test {
        val store = CacheStore(InMemoryDataStore(knownNode))
        sut = repoWith(store)
        val oneDay = 24L * 60 * 60
        whenever(lightningService.listPayments()).thenReturn(
            listOf(
                nodeSend("later", PaymentStatus.SUCCEEDED, updatedAt = completeAt + 1),
                nodeSend("earlier", PaymentStatus.PENDING, updatedAt = completeAt - oneDay),
                nodeSend("older", PaymentStatus.SUCCEEDED, updatedAt = completeAt - oneDay - 1),
            )
        )
        val startedAt = System.currentTimeMillis() / 1_000

        startNodeForTesting()

        // A listing keeps every send whose invoice it reads, so the older one's wasn't.
        assertEquals(listOf("earlier", "later"), store.data.first().ldkSendHashes)
        val listedAt = assertNotNull(store.data.first().ldkSendHashesCompleteAt)
        assertTrue(listedAt >= startedAt, "The next listing would start from $listedAt")
        sut = repoWith(store)
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        assertFalse(sut.canPayWithSparkAlone(1_000uL, "later"), "another phone paid it")
        assertTrue(sut.canPayWithSparkAlone(1_000uL, "another"))
    }

    @Test
    fun `a listing that ends after a wipe keeps nothing for the next wallet`() = test {
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSend()
        for (beginsDuringWipe in listOf(false, true)) {
            val store = CacheStore(InMemoryDataStore(AppCacheData()))
            sut = repoWith(store)
            whenever(lightningService.listPayments()).thenReturn(null)
            startNodeForTesting()
            val listing = CompletableDeferred<List<PaymentDetails>>()
            whenever(lightningService.listPayments()).doSuspendableAnswer { listing.await() }

            // A payment has the node list its sends, right before the wipe or before its cache is cleared.
            var payment: Job? = null
            if (!beginsDuringWipe) payment = launch { sut.payInvoice("bolt11", 1_000uL) }
            sut.setWiping(true)
            assertTrue(sut.wipeStorage(0).isSuccess)
            if (beginsDuringWipe) payment = launch { sut.payInvoice("bolt11", 1_000uL) }
            runCurrent()
            store.reset()
            sut.setWiping(false)
            // The next wallet is a restored one, whose own node has yet to list its sends.
            store.update { it.copy(ldkHistoryUnseededSince = restoredAt) }
            listing.complete(listOf(nodeSend("paid", PaymentStatus.SUCCEEDED)))
            payment?.join()

            val data = store.data.first()
            val case = "begun during the wipe: $beginsDuringWipe"
            assertFalse(data.ldkSendHashesSeeded, case)
            assertEquals(restoredAt, data.ldkHistoryUnseededSince, case)
            assertEquals(emptyList(), data.ldkSendHashes, case)
            assertNull(data.ldkSendHashesCompleteAt, case)
        }
    }

    @Test
    fun `spark alone pays nothing during a wipe or once the node runs`() = test {
        launchWhileNodeStarts()
        sut.setWiping(true)
        assertFalse(sut.canPayWithSparkAlone(1_000uL, "bolt11"))
        sut.setWiping(false)

        startNodeForTesting()

        assertFalse(sut.canPayWithSparkAlone(1_000uL, "bolt11"))
    }

    @Test
    fun `a spark only send goes out while the node starts, without its list`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        var sends = 0
        stubSparkSend { sends++ }

        val payment = async { sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true } }
        runCurrent()
        val hasEnded = payment.isCompleted
        payment.cancel()

        assertTrue(hasEnded, "The send waited for the node")
        assertEquals("hash", payment.await().getOrThrow())
        assertEquals(1, sends)
        assertTrue(sut.isSparkSend("bolt11"))
    }

    @Test
    fun `a spark only send is refused once the node lists its invoice while spark prepares it`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        var sends = 0
        stubSparkSend(whilePreparing = { listNodeSend(PaymentStatus.PENDING) }, onSent = { sends++ })
        var checks = 0

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { ++checks > 0 }

        assertIs<PaymentPendingException>(payment.exceptionOrNull())
        assertEquals(0 to 0, checks to sends)
        assertFalse(sut.isSparkSend("bolt11"), "The node's send must stay the latest")
    }

    @Test
    fun `a spark only send is refused once the node lists its invoice while its caller is asked`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        var sends = 0
        stubSparkSend { sends++ }
        var checks = 0

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) {
            if (++checks == 1) listNodeSend(PaymentStatus.PENDING)
            true
        }

        assertIs<PaymentPendingException>(payment.exceptionOrNull())
        assertEquals(1 to 0, checks to sends)
        assertFalse(sut.isSparkSend("bolt11"), "The node's send must stay the latest")
    }

    @Test
    fun `a spark only send is refused once the node lists its invoice after it was admitted`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        var sends = 0
        stubSparkSend(betweenChecks = { listNodeSend(PaymentStatus.SUCCEEDED) }, onSent = { sends++ })

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertIs<PaymentPendingException>(payment.exceptionOrNull())
        assertEquals(0, sends)
        assertFalse(sut.isSparkSend("bolt11"), "The node's send must stay the latest")
    }

    @Test
    fun `an ordinary spark send isn't sent, or tried again, once the node listed one of its invoice`() = test {
        for (listedBefore in listOf(null, "send", "retry")) {
            val store = CacheStore(InMemoryDataStore(knownNode))
            sut = repoWith(store)
            startNodeForTesting()
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            var tries = 0
            var sends = 0
            stubSparkSend(
                betweenChecks = { if (listedBefore == "send") store.addLdkSendHash("bolt11") },
                beforeRetry = {
                    tries++
                    if (listedBefore == "retry") store.addLdkSendHash("bolt11")
                },
                onSent = { sends++ },
            )

            val payment = sut.payInvoice("bolt11", 1_000uL)

            assertEquals(if (listedBefore == "send") 0 else 1, tries, "Listed before the $listedBefore")
            assertEquals(if (listedBefore == null) 1 else 0, sends, "Listed before the $listedBefore")
            if (listedBefore == null) {
                payment.getOrThrow()
            } else {
                val error = assertIs<PaymentPendingException>(payment.exceptionOrNull())
                // The first try may be out by the retry.
                assertEquals(listedBefore == "send", error.isUnsent, "Listed before the $listedBefore")
            }
        }
    }

    @Test
    fun `a spark only send is refused once a send of the node can be missing, and goes out when none can`() = test {
        holdNodeListing()
        val store = launchWhileNodeStarts()
        var sends = 0
        stubSparkSend { sends++ }

        val refused = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) {
            store.update { it.copy(ldkSendHashesCompleteAt = null) }
            true
        }

        assertIs<ServiceError.NodeNotStarted>(refused.exceptionOrNull())
        assertEquals(0, sends)
        assertFalse(sut.isSparkSend("bolt11"))
        store.update { knownNode }

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertEquals("hash", payment.getOrThrow())
        assertEquals(1, sends)
    }

    @Test
    fun `a spark only send canceled while the node's sends are read again isn't sent`() = test {
        holdNodeListing()
        val stored = InMemoryDataStore(knownNode)
        var onRead: () -> Unit = {}
        launchWhileNodeStarts(
            data = object : DataStore<AppCacheData> by stored {
                override val data = stored.data.onStart { onRead() }
            },
        )
        var isCanceled = false
        var sends = 0
        stubSparkSend(betweenChecks = { onRead = { isCanceled = true } }, onSent = { sends++ })

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { !isCanceled }

        assertTrue(isCanceled, "The node's sends weren't read again")
        assertTrue(payment.isFailure)
        assertEquals(0, sends)
    }

    @Test
    fun `a spark only send isn't repeated once the node's list is incomplete, and its first try stays open`() = test {
        holdNodeListing()
        val store = launchWhileNodeStarts()
        var isRepeated = false
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            // Spark asks again before it repeats a try that may have gone out, and holds that one as pending.
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            check(authorize() && authorize())
            store.update { data -> data.copy(ldkSendHashesCompleteAt = null) }
            isRepeated = authorize()
            Result.failure(PaymentPendingException("bolt11"))
        }

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertFalse(isRepeated)
        assertIs<PaymentPendingException>(payment.exceptionOrNull(), "Spark's own answer must stay")
        assertTrue(sut.isSparkSend("bolt11"), "The first try may have gone out")
    }

    @Test
    fun `a spark only send whose first try was paid stays paid once its repeat is refused`() = test {
        holdNodeListing()
        val store = launchWhileNodeStarts()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            check(authorize())
            store.update { data -> data.copy(ldkSendHashesCompleteAt = null) }
            check(!authorize())
            Result.success("hash")
        }

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertEquals("hash", payment.getOrThrow())
        assertTrue(sut.isSparkSend("hash"), "Spark's send must stay the one that settles it")
    }

    @Test
    fun `a spark only retry that the node's send refuses last is paid once its earlier try was`() = test {
        holdNodeListing()
        Env.initAppStoragePath(exitStorage.root.absolutePath)
        val madeAt = Clock.System.now().epochSeconds
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "bolt11"
            on { timestamp } doReturn madeAt.toULong()
            on { expiry } doReturn 3_600uL
        }
        val prepared = PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 1uL),
            amount = BigInteger.valueOf(1_000),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_EXCLUDED,
        )
        val paid = Payment(
            id = "earlier",
            paymentType = SparkPaymentType.SEND,
            status = SparkPaymentStatus.COMPLETED,
            amount = BigInteger.valueOf(1_000),
            fees = BigInteger.ONE,
            timestamp = madeAt.toULong(),
            method = PaymentMethod.LIGHTNING,
            details = SparkPaymentDetails.Lightning(
                description = null,
                invoice = "bolt11",
                destinationPubkey = "pubkey",
                htlcDetails = SparkHtlcDetails("bolt11", "preimage", 1uL, SparkHtlcStatus.PREIMAGE_SHARED),
                lnurlPayInfo = null,
                lnurlWithdrawInfo = null,
                lnurlReceiveMetadata = null,
                conversionInfo = null,
            ),
            conversionDetails = null,
        )
        val info = GetInfoResponse("pubkey", 10_000uL, emptyMap(), 0uL, null, madeAt.toULong())
        val sparkEvents = MutableSharedFlow<SparkEvent>()
        val sparkService = mock<SparkService>()
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.events).thenReturn(sparkEvents)
        whenever(sparkService.sendKey(any(), any())).thenReturn("key")
        whenever(sparkService.connect(any(), any())).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info)
        whenever(sparkService.listUnclaimedDeposits()).thenReturn(emptyList())
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val activityRepo = mock<ActivityRepo>()
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.success(Unit))

        // Right before the retry goes out, its earlier try succeeds and the node comes to list a send of the invoice.
        val stored = InMemoryDataStore(
            knownNode.copy(
                sparkSendHashes = listOf("bolt11"),
                sparkSendExpiries = mapOf("bolt11" to madeAt + 3_600),
                sparkUncertainSends = mapOf("bolt11" to madeAt),
                sparkSendAttemptIds = mapOf("bolt11" to "key"),
                sparkSendAttempts = mapOf("bolt11" to SparkSendAttempt(0, madeAt + 3_600, 1_000uL)),
            )
        )
        var onWrite: (suspend () -> Unit)? = null
        val store = CacheStore(
            object : DataStore<AppCacheData> by stored {
                override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData) =
                    stored.updateData(transform).also {
                        val hook = onWrite
                        onWrite = null
                        hook?.invoke()
                    }
            }
        )
        val recovery = connectionRecoveryFixture(settingsStore)
        val spark = sparkRepoOn(sparkService, store, activityRepo, recovery)
        sut = repoWith(store, spark)
        sut.setInitNodeLifecycleState()
        spark.start(0).getOrThrow()
        runCurrent()

        val mark = sut.sparkSendMark()
        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) {
            onWrite = {
                sparkEvents.emit(SparkEvent(SdkEvent.PaymentSucceeded(paid), recovery.currentGeneration()))
                stored.updateData { it.copy(ldkSendHashes = listOf("bolt11")) }
            }
            true
        }
        runCurrent()

        assertTrue(spark.isToldPaid("bolt11"), "The earlier try wasn't paid before the last check")
        assertTrue(sut.isPaidByEarlierSparkSend("bolt11", mark))
        assertEquals("bolt11", payment.getOrNull())
        assertTrue(sut.isSparkSend("bolt11"), "Spark's send must stay the one that settles it")
        assertIs<Event.PaymentSuccessful>(sut.settledSparkSendEvent("bolt11"))
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a paykit payment spark alone makes is told as not sent once the node may have paid its invoice`() = test {
        holdNodeListing()
        val store = launchWhileNodeStarts()
        var learnt = knownNode
        var sends = 0
        stubSparkSend(betweenChecks = { store.update { learnt } }, onSent = { sends++ })
        val rails = paykitRails()
        val cases =
            listOf(knownNode.copy(ldkSendHashes = listOf("bolt11")), knownNode.copy(ldkSendHashesCompleteAt = null))

        for (case in cases) {
            learnt = case
            store.update { knownNode }
            var claims = 0

            val payment = runSuspendCatching {
                rails.submit("bolt11", "bolt11", 1_000uL, "refused", sparkOnly = true) { claims++ }
            }

            assertIs<PaykitRailNotSent>(payment.exceptionOrNull(), "$case")
            assertEquals(0 to 0, claims to sends, "$case")
        }
    }

    private fun paykitRails() = PaykitLivePaymentRails(
        lightningRepo = { sut },
        lightningService = { lightningService },
        sparkRepo = { sparkRepo },
        walletRepo = { mock() },
        coreService = { coreService },
        swaps = { mock() },
        trezorRepo = { mock() },
        currencyRepo = { mock() },
        chain = mock(),
        settingsStore = settingsStore,
        store = mock(),
        stage = PaykitPaymentPlanStage(),
        cacheStore = cacheStore,
        activityRepo = { mock() },
        preActivityMetadataRepo = { preActivityMetadataRepo },
        quickPayRepo = { mock() },
        bgDispatcher = testDispatcher,
    )

    @Test
    fun `a spark only send of an invoice the node may have sent is refused at once`() = test {
        holdNodeListing()
        val unclear =
            listOf(knownNode.copy(ldkSendHashes = listOf("bolt11")), knownNode.copy(ldkSendHashesCompleteAt = null))
        for (cache in unclear) {
            launchWhileNodeStarts(cache)

            val payment = async {
                sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }
            }
            runCurrent()
            val hasEnded = payment.isCompleted
            payment.cancel()

            assertTrue(hasEnded, "The send waited for the node")
            assertIs<ServiceError.NodeNotStarted>(payment.await().exceptionOrNull())
        }
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark only send never goes to the node`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubQueuedNodeSend()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertTrue(payment.isFailure)
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark only send is refused at submission once the node that came up took the invoice`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        var sparkSends = 0
        stubSparkSend(
            whilePreparing = {
                whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)
                nodeListing.complete(emptyList())
                whenever(lightningService.channels)
                    .thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
                stubNodeSend { "hash" }
                startNodeForTesting()
                assertEquals("hash", sut.payInvoice("bolt11", 1_000uL).getOrThrow())
            },
            onSent = { sparkSends++ },
        )

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertIs<PaymentPendingException>(payment.exceptionOrNull())
        assertEquals(0, sparkSends)
    }

    /** Holds the node's stop until [block] releases it or ends, as a stop left held would hang a failed test. */
    private suspend fun withHeldStop(block: suspend (CompletableDeferred<Unit>) -> Unit) {
        val stopped = CompletableDeferred<Unit>()
        whenever(lightningService.stop()).doSuspendableAnswer { stopped.await() }
        try {
            block(stopped)
        } finally {
            stopped.complete(Unit)
        }
    }

    private suspend fun restoredCacheWithInvoiceAt(createdAt: Long) {
        val cache = AppCacheData(ldkSendHashesSeeded = true, ldkHistoryUnseededSince = restoredAt)
        whenever(cacheStore.data).thenReturn(flowOf(cache))
        whenever(coreService.decode("bolt11"))
            .thenReturn(Scanner.Lightning(lightningInvoice("bolt11").copy(timestampSeconds = createdAt.toULong())))
    }

    @Test
    fun `spark waits for the node's first listing when its earlier sends were never kept`() = test {
        startNodeForTesting()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        val result = sut.payInvoice("bolt11", 1_000uL)

        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        assertTrue(result.isFailure, "Spark paid while the node's earlier sends were unknown")
    }

    @Test
    fun `the node's first listing keeps the sends it made before sends were kept`() = test {
        startNodeForTesting()
        val earlier = { status: PaymentStatus, hash: String ->
            PaymentDetails(
                id = hash,
                kind = PaymentKind.Bolt11(
                    hash = hash,
                    preimage = null,
                    secret = null,
                    description = null,
                    bolt11 = hash,
                ),
                amountMsat = 1_000_000uL,
                feePaidMsat = null,
                direction = PaymentDirection.OUTBOUND,
                status = status,
                latestUpdateTimestamp = 0uL,
            )
        }
        whenever(lightningService.listPayments()).thenReturn(
            listOf(
                earlier(PaymentStatus.PENDING, "PENDING"),
                earlier(PaymentStatus.SUCCEEDED, "paid"),
                earlier(PaymentStatus.FAILED, "failed"),
            )
        )
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        sut.payInvoice("bolt11", 1_000uL)

        verifyBlocking(cacheStore) { seedLdkSendHashes(eq(listOf("PENDING", "paid")), any()) }
    }

    @Test
    fun `a node send listed only as failed leaves the kept hashes`() = test {
        val cache = AppCacheData(ldkSendHashes = listOf("h"), ldkSendHashesSeeded = true)
        val store = CacheStore(InMemoryDataStore(cache))
        sut = repoWith(store)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))

        startNodeForTesting()

        assertEquals(emptyList(), store.data.first().ldkSendHashes)
    }

    @Test
    fun `a payment the node made after spark failed stays open in QuickPay past its invoice's expiry`() = test {
        val record = QuickPayLedgerRecord(
            id = "record",
            amountCents = 100,
            dayKey = "2027-01-01",
            invoicePaymentHash = "h",
            phase = QuickPayRecordPhase.SUBMITTED,
        )
        val cache = AppCacheData(
            ldkSendHashes = listOf("h"),
            ldkSendExpiries = mapOf("h" to 1L),
            ldkSendHashesSeeded = true,
            quickPayLedger = QuickPayLedger(version = 1, dayKey = "2027-01-01", spentCents = 100, listOf(record)),
        )
        val store = CacheStore(InMemoryDataStore(cache))
        sut = repoWith(store)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.SUCCEEDED)))
        startNodeForTesting()

        // Restarted, so that only what is kept tells of it while the node can't list its payments.
        whenever(lightningService.listPayments()).thenReturn(null)
        whenever(sparkRepo.lightningSendStatuses())
            .thenReturn(mapOf("h" to SparkSendStatus(SparkPaymentStatus.FAILED)))
        val listing = RepoModule.provideQuickPayPaymentLookup(repoWith(store), sparkRepo).listing(setOf("h"))

        assertEquals(QuickPayReconcileRow.Status.FAILED, listing.rows.single().status)
        assertEquals(setOf("h"), listing.unread)
    }

    @Test
    fun `a node retry in flight keeps its hash while an older listing shows it failed`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        val sent = CompletableDeferred<String>()
        stubNodeSend { sent.await() }
        val retry = async { sut.payInvoice("h") }
        runCurrent()
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("other"))

        sut.payInvoice("other", 1_000uL)

        assertEquals(listOf("h"), store.data.first().ldkSendHashes)
        sent.complete("h")
        retry.await()
    }

    @Test
    fun `a node retry that ends while an older listing is read keeps its hash`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "h" }
        var isRetried = false
        // The node retries the invoice, and its send returns, after this listing was read with the failed attempt.
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            val listed = listOf(nodeSend("h", PaymentStatus.FAILED))
            if (!isRetried) {
                isRetried = true
                sut.payInvoice("h")
            }
            listed
        }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("other"))

        sut.payInvoice("other", 1_000uL)

        assertEquals(listOf("h"), store.data.first().ldkSendHashes)
    }

    @Test
    fun `a node retry in flight when an older listing is read keeps its hash after it ends`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        val sent = CompletableDeferred<String>()
        stubNodeSend { sent.await() }
        val retry = async { sut.payInvoice("h") }
        runCurrent()
        var isEnded = false
        // The retry recorded before this listing ends while the listing, which still shows it failed, is read.
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            if (!isEnded) {
                isEnded = true
                sent.complete("h")
                retry.await()
            }
            listOf(nodeSend("h", PaymentStatus.FAILED))
        }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("other"))

        sut.payInvoice("other", 1_000uL)

        assertEquals(listOf("h"), store.data.first().ldkSendHashes, "an older listing dropped a retry that ended")
    }

    @Test
    fun `a node retry of the same invoice that ends while an older listing is read keeps its hold`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "h" }
        var isRetried = false
        // The node retries the invoice Spark is about to pay, and its send returns, while this listing is read.
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            val listed = listOf(nodeSend("h", PaymentStatus.FAILED))
            if (!isRetried) {
                isRetried = true
                sut.payInvoice("h")
            }
            listed
        }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("h"))

        val result = sut.payInvoice("h", 1_000uL)

        assertEquals(listOf("h"), store.data.first().ldkSendHashes, "an older listing released the node retry's hold")
        assertIs<PaymentPendingException>(result.exceptionOrNull(), "Spark paid an invoice the node is retrying")
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a node send under way keeps its hold while a repeat of it waits`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        // The first node send is with the node, unlisted; the second waits for how it ends.
        val queued = CompletableDeferred<String>()
        var sends = 0
        stubNodeSend {
            if (sends++ == 0) queued.await() else throw ServiceError.NodeNotStarted()
        }
        val first = launch { sut.payInvoice("h") }
        val repeat = launch { sut.payInvoice("h") }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        sut.payInvoice("h", 1_000uL)

        assertEquals(listOf("h"), store.data.first().ldkSendHashes)
        assertEquals(1, sends)
        queued.complete("h")
        joinAll(first, repeat)
    }

    @Test
    fun `the last send the node was given tells whether one is open, also after a restart`() = test {
        val sends = mapOf<String, suspend () -> Result<PaymentId>>(
            "Send" to { sut.payInvoice("h") },
            "QuickPay" to { sut.payInvoiceAuthorizedAtSubmission("h", null, { true }, { true }) },
            "Paykit" to { sut.payInvoiceRecheckedAtSubmission("h", null, null) { true } },
        )
        for ((name, send) in sends) {
            val (store, tell) = startWithKeptSends()
            whenever(lightningService.sentPayment("h")).thenReturn(null)
            stubNodeSend {
                whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
                "h"
            }
            send().getOrThrow()
            assertTrue(sut.isNodeSendOpen("H"), name)
            assertFalse(sut.isNodeSendOpen("other"), name)
            assertFalse(sut.mayHaveNodeSend("other"), name)

            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
            tell(nodeFailure("h"))
            assertFalse(sut.isNodeSendOpen("h"), "$name failed")
            assertFalse(repoWith(store).isNodeSendOpen("h"), "$name failed, restarted")

            send().getOrThrow()
            assertTrue(sut.isNodeSendOpen("h"), "$name again")
            tell(nodeFailure("h"))
            assertTrue(sut.isNodeSendOpen("h"), "$name again, the first failure told late")
            assertTrue(repoWith(store).isNodeSendOpen("h"), "$name again, restarted")
        }
        // Never listed, and restored: the kept sends can lack one then.
        val incomplete = listOf(AppCacheData(), AppCacheData(ldkSendHashesSeeded = true, ldkHistoryUnseededSince = 1L))
        for (cache in incomplete) {
            assertTrue(repoWith(CacheStore(InMemoryDataStore(cache))).mayHaveNodeSend("other"), "$cache")
        }
    }

    @Test
    fun `a kept node send counts also when the first read of the kept ones fails`() = test {
        val kept = InMemoryDataStore(AppCacheData(ldkSendHashes = listOf("h"), ldkSendHashesSeeded = true))
        var isFailing = false
        val store = object : DataStore<AppCacheData> by kept {
            override val data = flow {
                if (isFailing) {
                    isFailing = false
                    throw IOException("unreadable")
                }
                emitAll(kept.data)
            }
        }
        val sut = repoWith(CacheStore(store))

        isFailing = true
        assertTrue(sut.mayHaveNodeSend("H"))
        isFailing = true
        assertFalse(sut.mayHaveNodeSend("other"))
    }

    @Test
    fun `a failure told as the node is given another send leaves that one open until it fails itself`() = test {
        val (store, tell) = startWithKeptSends()
        sut.payInvoice("h").getOrThrow()
        var row = nodeSend("h", PaymentStatus.FAILED)
        stubNodeSend {
            row = nodeSend("h", PaymentStatus.PENDING)
            "h"
        }
        var looks = 0
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            // The retry goes out, and its call returns, before the first look at the failed one answers.
            if (looks++ == 0) row.also { sut.payInvoice("h").getOrThrow() } else row
        }
        tell(nodeFailure("h"))
        assertTrue(sut.isNodeSendOpen("h"), "Sent meanwhile")

        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        tell(nodeFailure("h"))
        assertFalse(sut.isNodeSendOpen("h"), "Failed itself")
        assertFalse(repoWith(store).isNodeSendOpen("h"), "Failed itself, restarted")
        assertEquals(emptySet(), sut.uncertainNodeSends())
    }

    @Test
    fun `a failure told while a send is under way counts only if that one failed`() = test {
        for ((status, isOpen) in mapOf(PaymentStatus.PENDING to true, PaymentStatus.FAILED to false)) {
            val (store, tell) = startWithKeptSends()
            val queued = CompletableDeferred<String>()
            stubNodeSend {
                queued.await()
            }
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
            // Begins here, as after the first case's wait a launched one would only begin once this test waits again.
            val send = launch(start = CoroutineStart.UNDISPATCHED) { sut.payInvoice("h") }
            runCurrent()
            tell(nodeFailure("h"))
            assertTrue(sut.isNodeSendOpen("h"), "$status, under way")

            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", status))
            queued.complete("h")
            send.join()

            assertEquals(isOpen, sut.isNodeSendOpen("h"), "$status")
            assertEquals(isOpen, repoWith(store).isNodeSendOpen("h"), "$status, restarted")
        }
    }

    @Test
    fun `a send the node refuses without a record of it isn't kept`() = test {
        val refusals = listOf(
            NodeException.NotRunning("stopped"),
            NodeException.InvalidInvoice("refused"),
            NodeException.InvalidAmount("refused"),
        )
        for (refusal in refusals) {
            val (store) = startWithKeptSends(CacheStore(InMemoryDataStore(knownNode)))
            stubNodeSend { throw LdkError(refusal) }

            assertTrue(sut.payInvoice("h").isFailure, "$refusal")

            assertEquals(emptyList(), store.data.first().ldkSendHashes, "$refusal")
            assertFalse(sut.isNodeSendOpen("h"), "$refusal")
        }
    }

    @Test
    fun `a send that ends in an error is closed only if the node refused it`() = test {
        val errors = mapOf(
            NodeException.PaymentSendingFailed("refused") to false,
            NodeException.PersistenceFailed("sent, not saved") to true,
            NodeException.DuplicatePayment("still under way") to true,
            NodeException.NotRunning("stopped") to true,
        )
        val (store, _) = startWithKeptSends()
        // The node can still have the failure of the one before
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        var thrown = errors.keys.first()
        stubNodeSend { throw LdkError(thrown) }
        for ((error, isOpen) in errors) {
            store.removeLdkSendHash("h")
            thrown = error

            assertTrue(sut.payInvoice("h").isFailure, "$error")

            assertEquals(isOpen, sut.isNodeSendOpen("h"), "$error")
            assertEquals(isOpen, repoWith(store).isNodeSendOpen("h"), "$error, restarted")
        }
    }

    @Test
    fun `a send the node may have made without a record of it stays open whatever is told of the one before`() = test {
        val (store, tell) = startWithKeptSends()
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        var thrown: Throwable? = null
        stubNodeSend { throw checkNotNull(thrown) }
        for (error in listOf(LdkError(NodeException.PersistenceFailed("sent, not saved")), AppError("unknown"))) {
            store.removeLdkSendHash("h")
            thrown = error
            assertTrue(sut.payInvoice("h").isFailure)

            tell(nodeFailure("h"))
            assertTrue(sut.isNodeSendOpen("h"), "Told late: $error")
            assertTrue(repoWith(store).isNodeSendOpen("h"), "Told late, restarted: $error")

            assertEquals(EarlierSend.Pending("h"), sut.earlierSend("h", "h").getOrThrow(), "Listed: $error")
            assertTrue(repoWith(store).isNodeSendOpen("h"), "Listed, restarted: $error")
            assertEquals(setOf("h"), repoWith(store).uncertainNodeSends(), "$error")
        }

        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a send whose caller is cancelled while the node has it stays open`() = test {
        val (store, tell) = startWithKeptSends()
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        stubNodeSend { awaitCancellation() }
        val payment = launch { sut.payInvoice("h") }
        advanceUntilIdle()

        payment.cancelAndJoin()
        tell(nodeFailure("h"))

        assertTrue(sut.isNodeSendOpen("h"), "Told late")
        assertEquals(EarlierSend.Pending("h"), sut.earlierSend("h", "h").getOrThrow(), "Listed")
        assertTrue(repoWith(store).isNodeSendOpen("h"), "Restarted")
    }

    @Test
    fun `a send that ended before the node sent it is closed by the failure the node lists`() = test {
        val (store) = startWithKeptSends()
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        var thrown: Throwable? = null
        stubNodeSend { throw checkNotNull(thrown) }
        val errors = listOf(
            LdkError(NodeException.NotRunning("stopped")),
            AppError(ServiceError.PaymentDeadlineExpired()),
            AppError(WalletBackupRestorePendingError()),
        )
        for (error in errors) {
            thrown = error
            assertTrue(sut.payInvoice("h").isFailure)
            assertTrue(sut.isNodeSendOpen("h"), "Not listed: ${error.cause ?: error}")

            assertNull(sut.earlierSend("h", "h").getOrThrow(), "Listed: ${error.cause ?: error}")
            assertFalse(repoWith(store).isNodeSendOpen("h"), "Listed, restarted: ${error.cause ?: error}")
        }
    }

    @Test
    fun `a send the node may have made is open until a listing tells of it`() = test {
        val (store, tell) = startWithKeptSends()
        val failed = nodeSend("h", PaymentStatus.FAILED)
        whenever(lightningService.sentPayment("h")).thenReturn(failed)
        stubNodeSend { throw LdkError(NodeException.PersistenceFailed("sent, not saved")) }
        sut.payInvoice("h")
        tell(nodeFailure("h"))
        assertTrue(sut.isNodeSendOpen("h"))

        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.PENDING)))
        assertEquals(EarlierSend.Pending("h"), sut.earlierSend("h", "h").getOrThrow())
        assertTrue(sut.isNodeSendOpen("h"), "Listed as pending")
        whenever(lightningService.listPayments()).thenReturn(listOf(failed))
        assertNull(sut.earlierSend("h", "h").getOrThrow())

        assertFalse(sut.isNodeSendOpen("h"))
        assertFalse(repoWith(store).isNodeSendOpen("h"), "Restarted")
    }

    @Test
    fun `a send the node may have made isn't given to it again, as a refusal says nothing of the first`() = test {
        val (store) = startWithKeptSends()
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        var sends = 0
        stubNodeSend {
            if (sends++ == 0) throw LdkError(NodeException.PersistenceFailed("sent, not saved"))
            throw LdkError(NodeException.PaymentSendingFailed("no route"))
        }
        assertTrue(sut.payInvoice("h").isFailure)

        assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull())

        assertEquals(1, sends)
        assertTrue(sut.isNodeSendOpen("h"))
        assertTrue(repoWith(store).isNodeSendOpen("h"), "Restarted")

        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.SUCCEEDED)))
        assertEquals("h", sut.payInvoice("h").getOrThrow(), "The first one went through")
        assertEquals(1, sends)
    }

    @Test
    fun `a send the app stops in is held by its own record of it, not by the failure before`() = test {
        // When the failed record the node has after the restart changed, over one from before the send at 5
        for ((failedAt, isHeld) in listOf(5L to true, 6L to false)) {
            val (store) = startWithKeptSends()
            whenever(lightningService.failedSendAt("h")).thenReturn(5L)
            stubNodeSend { awaitCancellation() }
            backgroundScope.launch { sut.payInvoice("h") }
            runCurrent()

            startWithKeptSends(store)
            whenever(lightningService.listPayments())
                .thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED, updatedAt = failedAt)))

            val earlier = sut.earlierSend("h", "h").getOrThrow()
            assertEquals(EarlierSend.Pending("h").takeIf { isHeld }, earlier, "Failed at $failedAt")
            assertEquals(isHeld, sut.isNodeSendOpen("h"), "Failed at $failedAt")
        }
    }

    @Test
    fun `a send that may be out stays held when nothing can be saved after it`() = test {
        val (store) = startWithKeptSends(CacheStore(FullDataStore(AppCacheData(ldkSendHashesSeeded = true))))
        stubNodeSend {
            isStorageFull = true
            throw LdkError(NodeException.PersistenceFailed("sent, not saved"))
        }
        assertTrue(sut.payInvoice("h").isFailure)

        isStorageFull = false
        startWithKeptSends(store)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))

        assertEquals(EarlierSend.Pending("h"), sut.earlierSend("h", "h").getOrThrow())
    }

    @Test
    fun `a send whose end couldn't be saved ends by its own failure`() = test {
        val (store, tell) = startWithKeptSends(CacheStore(FullDataStore(AppCacheData(ldkSendHashesSeeded = true))))
        whenever(lightningService.failedSendAt("h")).thenReturn(5L)
        stubNodeSend {
            isStorageFull = true
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
            "h"
        }
        sut.payInvoice("h").getOrThrow()
        isStorageFull = false
        assertEquals(setOf("h"), sut.uncertainNodeSends())

        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED, updatedAt = 6))
        tell(nodeFailure("h"))
        runCurrent()

        assertFalse(repoWith(store).isNodeSendOpen("h"))
    }

    @Test
    fun `a send whose caller is cancelled before the node gets it isn't held as uncertain`() = test {
        var payment: Job? = null
        val kept = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))
        val (store) = startWithKeptSends(
            CacheStore(
                object : DataStore<AppCacheData> by kept {
                    override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData) =
                        kept.updateData(transform).also { payment?.cancel() }
                },
            ),
        )
        var sends = 0
        stubNodeSend { "h".also { sends++ } }
        val send = launch(start = CoroutineStart.LAZY) { sut.payInvoice("h") }
        payment = send

        send.join()

        assertEquals(listOf("h"), store.data.first().ldkSendHashes)
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
        assertEquals(0, sends)
    }

    @Test
    fun `a send whose node stops while it is being held leaves nothing held`() = test {
        val (store) = startWithKeptSends(CacheStore(InMemoryDataStore(knownNode)))
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            assertTrue(it.getArgument<suspend () -> Boolean>(4)())
            throw AppError(ServiceError.NodeNotSetup())
        }

        assertIs<ServiceError.NodeNotSetup>(sut.payInvoice("h").exceptionOrNull())

        assertEquals(emptyList(), store.data.first().ldkSendHashes)
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
    }

    @Test
    fun `a node send stops when a wipe begins during its last check`() = test {
        whenever(sparkRepo.wipe(0)).thenReturn(Result.success(Unit))
        val wipes = mapOf<String, suspend () -> Unit>(
            "under way" to { sut.setWiping(true) },
            "requested" to { launch(start = CoroutineStart.UNDISPATCHED) { sut.wipeStorage(0) } },
        )
        for ((name, wipe) in wipes) {
            val (store) = startWithKeptSends()
            var sends = 0
            stubNodeSend { "h".also { sends++ } }
            var checks = 0

            val result = sut.payInvoiceRecheckedAtSubmission("h", null, null) {
                if (++checks == 2) wipe()
                true
            }

            assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull(), name)
            assertEquals(0, sends, name)
            assertEquals(emptySet(), store.data.first().ldkUncertainSends, name)
        }
    }

    @Test
    fun `this wallet's own invoice the node refuses ends as an error and leaves nothing held`() = test {
        val (store) = startWithKeptSends()
        whenever(lightningService.isOwnInvoice("h")).thenReturn(true)
        stubNodeSend { throw LdkError(NodeException.DuplicatePayment("its own")) }

        val error = sut.payInvoice("h").exceptionOrNull()

        assertIs<NodeException.DuplicatePayment>(error?.asNodeException())
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
        assertFalse(sut.isNodeSendOpen("h"))
    }

    @Test
    fun `a repeat the node refuses is uncertain unless the node has the first on record`() = test {
        val records = mapOf(null to true, PaymentStatus.FAILED to true, PaymentStatus.PENDING to false)
        for ((status, isUncertain) in records) {
            val (store) = startWithKeptSends()
            whenever(lightningService.sentPayment("h")).thenReturn(null)
            stubNodeSend {
                whenever(lightningService.sentPayment("h")).thenReturn(status?.let { nodeSend("h", it) })
                throw LdkError(NodeException.DuplicatePayment("still under way"))
            }

            assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull(), "$status")

            assertEquals(if (isUncertain) setOf("h") else emptySet(), store.data.first().ldkUncertainSends, "$status")
            assertTrue(sut.isNodeSendOpen("h"), "$status")
        }
    }

    @Test
    fun `a repeat the node refuses isn't held when the first one fails right after`() = test {
        val (store) = startWithKeptSends()
        whenever(lightningService.failedSendAt("h")).thenReturn(null)
        stubNodeSend {
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED, updatedAt = 6))
            throw LdkError(NodeException.DuplicatePayment("still under way"))
        }

        // The node gets the first one on record after the look for it.
        val error = sut.payInvoiceRecheckedAtSubmission("h", null, null) {
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
            true
        }.exceptionOrNull()
        runCurrent()

        assertIs<PaymentPendingException>(error)
        assertIs<NodeException.DuplicatePayment>(error.asNodeException())
        assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h"), "Its caller settles it")
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)
        assertFalse(sut.isNodeSendOpen("h"))
    }

    @Test
    fun `an invoice the node has on record is sent again only once it failed`() = test {
        startWithKeptSends()
        var sends = 0
        stubNodeSend { "h".also { sends++ } }

        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
        assertEquals(1_000uL, assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull()).sentSats)
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.SUCCEEDED))
        assertEquals("h", sut.payInvoice("h").getOrThrow())
        assertEquals(0, sends)

        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        assertEquals("h", sut.payInvoice("h").getOrThrow())
        assertEquals(1, sends)
    }

    @Test
    fun `the node tells the amount of its own send unless that one failed`() = test {
        assertNull(sut.nodeSentSats("h"))
        for (status in listOf(PaymentStatus.PENDING, PaymentStatus.SUCCEEDED)) {
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", status))
            assertEquals(1_000uL, sut.nodeSentSats("h"), "$status")
        }
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        assertNull(sut.nodeSentSats("h"))
    }

    @Test
    fun `a hold another phone's backup brings while a send waits for the node stops that send`() = test {
        val kept = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))
        val (store) = startWithKeptSends(CacheStore(kept))
        val merged = AppCacheData(
            ldkSendHashesSeeded = true,
            ldkSendHashes = listOf("h"),
            ldkUncertainSends = setOf("h"),
        )
        var sends = 0
        whenever(lightningService.send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            kept.updateData { merged }
            // The node's queue wraps what the check throws.
            runCatching { it.getArgument<suspend () -> Boolean>(4)() }.getOrElse { error -> throw AppError(error) }
            "h".also { sends++ }
        }

        assertTrue(assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull()).isUnsent)

        assertEquals(0, sends)
        assertEquals(merged, store.data.first())
    }

    @Test
    fun `a hold another phone's backup brings right before a send is queued stops that send as unsent`() = test {
        val kept = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))
        startWithKeptSends(CacheStore(kept))
        val merged = AppCacheData(
            ldkSendHashesSeeded = true,
            ldkSendHashes = listOf("h"),
            ldkUncertainSends = setOf("h"),
        )
        var sends = 0
        stubNodeSend { "h".also { sends++ } }

        val result = sut.payInvoice("h") {
            kept.updateData { merged }
            true
        }

        assertTrue(assertIs<PaymentPendingException>(result.exceptionOrNull()).isUnsent)
        assertEquals(0, sends)
    }

    @Test
    fun `a hold another phone's backup brings while the node decides outlives a send it never got`() = test {
        val theirs = AppCacheData(
            ldkSendHashes = listOf("h"),
            ldkSendExpiries = mapOf("h" to Long.MAX_VALUE),
            ldkUncertainSends = setOf("h"),
        )
        for (error in listOf(LdkError(NodeException.NotRunning("stopped")), AppError(ServiceError.NodeNotSetup()))) {
            val (store) = startWithKeptSends(CacheStore(InMemoryDataStore(knownNode)))
            whenever(lightningService.failedSendAt("h")).thenReturn(0L)
            stubNodeSend {
                store.holdUncertainSendsOf(theirs)
                throw error
            }

            assertTrue(sut.payInvoice("h").isFailure, "$error")

            val cache = store.data.first()
            assertEquals(theirs.ldkSendHashes, cache.ldkSendHashes, "$error")
            assertEquals(theirs.ldkSendExpiries, cache.ldkSendExpiries, "$error")
            assertTrue(cache.isLdkSendUncertain("h", Long.MAX_VALUE), "$error")
            assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull(), "$error")
        }
    }

    @Test
    fun `a failure told while the end of its send is saved is told once that is done`() = test {
        val isSaved = CompletableDeferred<Unit>()
        var isSent = false
        val kept = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))
        val slow = object : DataStore<AppCacheData> by kept {
            override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                if (isSent) isSaved.await()
                return kept.updateData(transform)
            }
        }
        val (_, tell) = startWithKeptSends(CacheStore(slow))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        whenever(lightningService.failedSendAt("h")).thenReturn(0L)
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED, updatedAt = 6))
        stubNodeSend { "h".also { isSent = true } }
        val send = launch { sut.payInvoice("h") }
        runCurrent()
        val told = launch { tell(nodeFailure("h")) }
        runCurrent()
        assertEquals(emptyList(), events.toList())

        isSaved.complete(Unit)
        joinAll(send, told)
        runCurrent()

        assertEquals(listOf<Event>(nodeFailure("h")), events.toList())
    }

    @Test
    fun `a send that may be out is pending, and only its own failure is told`() = test {
        val errors = listOf(NodeException.PersistenceFailed("sent, not saved"), NodeException.DuplicatePayment("sent"))
        for (error in errors) {
            val (_, tell) = startWithKeptSends()
            val events = mutableListOf<Event>()
            val told = sut
            backgroundScope.launch { told.nodeEvents.collect { events += it } }
            runCurrent()
            whenever(lightningService.failedSendAt("h")).thenReturn(5L)
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED, updatedAt = 5))
            stubNodeSend { throw LdkError(error) }

            assertIs<PaymentPendingException>(sut.payInvoice("h").exceptionOrNull(), "$error")

            tell(nodeFailure("h"))
            runCurrent()
            assertEquals(emptyList(), events.toList(), "$error, the one's before it")
            assertNull(sut.settledSparkSendEvent("h"), "$error, the one's before it")
            assertTrue(sut.canStillPay("h"), "$error, the one's before it")

            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED, updatedAt = 6))
            assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h"), "$error")
            tell(nodeFailure("h"))
            runCurrent()
            assertEquals(listOf<Event>(nodeFailure("h")), events.toList(), "$error")
            assertFalse(sut.canStillPay("h"), "$error")
        }
    }

    @Test
    fun `a failure looked up before a retry went to the node isn't told as the retry's`() = test {
        val (store, tell) = startWithKeptSends()
        val events = mutableListOf<Event>()
        val told = sut
        backgroundScope.launch { told.nodeEvents.collect { events += it } }
        runCurrent()
        val lookUp = CompletableDeferred<Unit>()
        var row = nodeSend("h", PaymentStatus.FAILED, updatedAt = 5)
        whenever(lightningService.failedSendAt("h")).thenReturn(5L)
        var looks = 0
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            row.also { if (looks++ == 0) lookUp.await() }
        }
        stubNodeSend {
            row = nodeSend("h", PaymentStatus.PENDING, updatedAt = 6)
            "h"
        }
        val failure = launch { tell(nodeFailure("h")) }
        runCurrent()

        assertEquals("h", sut.payInvoice("h").getOrThrow())
        lookUp.complete(Unit)
        failure.join()
        runCurrent()

        assertEquals(emptyList(), events.toList())
        assertEquals(emptySet(), store.data.first().ldkFailedSends)

        row = nodeSend("h", PaymentStatus.FAILED, updatedAt = 7)
        tell(nodeFailure("h"))
        runCurrent()
        assertEquals(listOf<Event>(nodeFailure("h")), events.toList())
    }

    private var isStorageFull = false

    /** Saves nothing while [isStorageFull]. */
    private inner class FullDataStore(
        initial: AppCacheData,
        private val inner: DataStore<AppCacheData> = InMemoryDataStore(initial),
    ) : DataStore<AppCacheData> by inner {
        override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
            if (isStorageFull) throw IOException("disk full")
            return inner.updateData(transform)
        }
    }

    @Test
    fun `a send isn't given to the node while it has another one of the invoice`() = test {
        val (store) = startWithKeptSends()
        whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
        val refuse = CompletableDeferred<Unit>()
        var sends = 0
        stubNodeSend {
            if (sends++ > 0) throw LdkError(NodeException.PersistenceFailed("sent, not saved"))
            refuse.await()
            throw LdkError(NodeException.PaymentSendingFailed("no route"))
        }
        val first = async { sut.payInvoice("h") }
        runCurrent()

        val second = async { sut.payInvoice("h") }
        runCurrent()
        assertEquals(1, sends, "The first one's refusal would end the second one's hold")

        refuse.complete(Unit)

        assertIs<NodeException.PaymentSendingFailed>(first.await().exceptionOrNull()?.asNodeException())
        assertIs<PaymentPendingException>(second.await().exceptionOrNull())
        assertEquals(2, sends)
        assertEquals(setOf("h"), store.data.first().ldkUncertainSends)
    }

    @Test
    fun `a listing opens a failed send again only if it began after the failure`() = test {
        val (store, tell) = startWithKeptSends()
        val failed = nodeSend("h", PaymentStatus.FAILED)
        val pending = nodeSend("h", PaymentStatus.PENDING)
        var listed = CompletableDeferred<List<PaymentDetails>>()
        whenever(lightningService.listPayments()).doSuspendableAnswer { listed.await() }
        val refuse = CompletableDeferred<Unit>()
        stubNodeSend {
            refuse.await()
            throw LdkError(NodeException.PaymentSendingFailed("refused"))
        }
        whenever(lightningService.sentPayment("h")).thenReturn(failed)
        val send = launch { sut.payInvoice("h") }
        runCurrent()
        val listing = launch { sut.earlierSend("other", "other") }
        runCurrent()
        refuse.complete(Unit)
        send.join()
        assertFalse(sut.isNodeSendOpen("h"), "Refused")
        listed.complete(listOf(failed))
        listing.join()
        assertFalse(repoWith(store).isNodeSendOpen("h"), "Under way as the listing began")

        store.addLdkSendHash("h")
        listed = CompletableDeferred()
        val laterListing = launch { sut.earlierSend("other", "other") }
        runCurrent()
        tell(nodeFailure("h"))
        listed.complete(listOf(pending))
        laterListing.join()
        assertFalse(repoWith(store).isNodeSendOpen("h"), "Failed while the listing was read")

        sut.earlierSend("other", "other")
        assertTrue(repoWith(store).isNodeSendOpen("h"), "Sent again on another phone")
    }

    @Test
    fun `an older list read as pending doesn't end that a newer send may be out`() = test {
        val kept = AppCacheData(
            ldkSendHashesSeeded = true,
            ldkSendHashes = listOf("h"),
            ldkFailedSends = setOf("h"),
        )
        val (store) = startWithKeptSends(CacheStore(InMemoryDataStore(kept)))
        val older = stubOlderListing(nodeSend("h", PaymentStatus.FAILED))
        val first = launch { sut.earlierSend("first", "first") }
        runCurrent()
        stubNodeSend { throw LdkError(NodeException.PersistenceFailed("sent, not saved")) }
        assertTrue(sut.payInvoice("h").isFailure)
        val second = launch { sut.earlierSend("second", "second") }
        runCurrent()

        older.complete(listOf(nodeSend("h", PaymentStatus.PENDING)))
        joinAll(first, second)

        assertEquals(EarlierSend.Pending("h"), sut.earlierSend("h", "h").getOrThrow())
        assertTrue(repoWith(store).isNodeSendOpen("h"), "Restarted")
    }

    @Test
    fun `an older list read as pending doesn't bring back a send a newer one showed as failed`() = test {
        val kept = AppCacheData(ldkSendHashesSeeded = true, ldkSendHashes = listOf("h"))
        val (store, tell) = startWithKeptSends(CacheStore(InMemoryDataStore(kept)))
        val failed = nodeSend("h", PaymentStatus.FAILED)
        val older = stubOlderListing(failed)
        val first = launch { sut.earlierSend("first", "first") }
        runCurrent()
        whenever(lightningService.sentPayment("h")).thenReturn(failed)
        tell(nodeFailure("h"))
        runCurrent()
        val second = launch { sut.earlierSend("second", "second") }
        runCurrent()

        older.complete(listOf(nodeSend("h", PaymentStatus.PENDING, updatedAt = Clock.System.now().epochSeconds)))
        joinAll(first, second)

        assertFalse(sut.isNodeSendOpen("h"))
        assertFalse(repoWith(store).isNodeSendOpen("h"), "Restarted")
    }

    /** Has the next list of the node's payments wait for the returned one, and those after it show [newer]. */
    private suspend fun stubOlderListing(newer: PaymentDetails): CompletableDeferred<List<PaymentDetails>> {
        val older = CompletableDeferred<List<PaymentDetails>>()
        var lists = 0
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            if (lists++ == 0) older.await() else listOf(newer)
        }
        return older
    }

    @Test
    fun `a node send that begins while spark is asked is open though neither rail told of one`() = test {
        startWithKeptSends()
        val answer = CompletableDeferred<EarlierSend?>()
        whenever(sparkRepo.earlierLightningSend("h", "h")).doSuspendableAnswer { answer.await() }
        val sent = CompletableDeferred<String>()
        stubNodeSend {
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
            sent.await()
        }
        val asked = async { sut.earlierSend("h", "h") }
        runCurrent()
        val send = launch { sut.payInvoice("h") }
        runCurrent()
        answer.complete(null)

        assertNull(asked.await().getOrThrow())
        assertTrue(sut.isNodeSendOpen("h"), "Under way")
        sent.complete("h")
        send.join()
        assertTrue(sut.isNodeSendOpen("h"), "Accepted")
    }

    @Test
    fun `a spark send that begins after its answer is told by the mark read before`() = test {
        stubSparkSendRecords()
        recordSparkSend()
        val mark = sut.sparkSendMark()
        assertFalse(sut.hasSparkSendSince(mark, "h"))
        whenever(sparkRepo.isSendInFlight("h")).thenReturn(true)
        assertTrue(sut.hasSparkSendSince(mark, "h"), "Under way")
        whenever(sparkRepo.isSendInFlight("h")).thenReturn(false)
        recordSparkSend()
        assertTrue(sut.hasSparkSendSince(mark, "h"), "Recorded")
    }

    @Test
    fun `a send that begins while the kept ones are read is open`() = test {
        for (returns in listOf(true, false)) {
            val kept = InMemoryDataStore(
                AppCacheData(ldkSendHashesSeeded = true, ldkSendHashes = listOf("h"), ldkFailedSends = setOf("h")),
            )
            var onRead: suspend () -> Unit = {}
            val slow = object : DataStore<AppCacheData> by kept {
                override val data = flow {
                    val read = kept.data.first()
                    onRead()
                    emit(read)
                }
            }
            startWithKeptSends(CacheStore(slow))
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.FAILED))
            assertFalse(sut.isNodeSendOpen("h"), "Returns: $returns, before")
            val sent = CompletableDeferred<String>()
            stubNodeSend {
                whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", PaymentStatus.PENDING))
                if (returns) "h" else sent.await()
            }
            onRead = {
                onRead = {}
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sut.payInvoice("h") }
            }

            assertTrue(sut.isNodeSendOpen("h"), "Returns: $returns")
            sent.complete("h")
        }
    }

    @Test
    fun `nothing waits for the look at a failed send, which marks nothing once the wallet was wiped`() = test {
        val (store, tell) = startWithKeptSends()
        val answer = CompletableDeferred<PaymentDetails>()
        // The first look is for an earlier send.
        var looks = -1
        whenever(lightningService.failedSendAt("h")).thenReturn(0L)
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            if (looks++ == 0) answer.await() else nodeSend("h", PaymentStatus.FAILED)
        }
        stubNodeSend { throw LdkError(NodeException.PaymentSendingFailed("refused")) }
        val refused = withTimeout(1.seconds) { sut.payInvoice("h") }
        assertIs<NodeException.PaymentSendingFailed>(refused.exceptionOrNull()?.asNodeException())
        assertTrue(sut.isNodeSendOpen("h"), "Not told yet")

        looks = 0
        whenever(lightningService.stop()).thenReturn(Unit)
        val told = async { sut.nodeEvents.first() }
        withTimeout(1.seconds) { tell(nodeFailure("h")) }
        assertEquals(nodeFailure("h"), told.await())

        sut.wipeStorage(0)
        store.addLdkSendHash("h")
        answer.complete(nodeSend("h", PaymentStatus.FAILED))
        runCurrent()
        assertTrue(sut.isNodeSendOpen("h"), "Another wallet's")
    }

    /** Starts the node with a cache of its own and returns that with what tells the app of the node's events. */
    private suspend fun startWithKeptSends(
        store: CacheStore = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))),
    ): Pair<CacheStore, NodeEventHandler> {
        sut = repoWith(store)
        val tell = startNodeAndCaptureEvents()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        return store to tell
    }

    private fun nodeFailure(hash: String) =
        Event.PaymentFailed(paymentId = hash, paymentHash = hash, reason = PaymentFailureReason.RETRIES_EXHAUSTED)

    @Test
    fun `a node send of an invoice spark admitted is refused at submission`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true)))
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var nodeResult: Result<PaymentId>? = null
        // The node starts the same invoice after Spark's checks passed, while Spark is sending it.
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            check(authorizeSend())
            nodeResult = sut.payInvoice("h")
            Result.success("h")
        }

        sut.payInvoice("h", 1_000uL)

        val refusal = nodeResult?.exceptionOrNull()
        assertIs<PaymentPendingException>(refusal, "the node paid an invoice Spark is sending")
        assertTrue(refusal.isUnsent)
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `of two overlapping spark sends of one invoice only one reaches spark`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var sends = 0
        var isOverlapped = false
        var overlapping: Result<PaymentId>? = null
        // A second send of the same invoice passes its checks while the first is being sent.
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            runSuspendCatching {
                check(authorizeSend())
                sends++
                if (!isOverlapped) {
                    isOverlapped = true
                    overlapping = sut.payInvoice("h", 1_000uL)
                }
                "h"
            }
        }

        sut.payInvoice("h", 1_000uL).getOrThrow()

        assertIs<PaymentPendingException>(overlapping?.exceptionOrNull(), "Spark sent an invoice it is sending")
        assertEquals(1, sends)
    }

    @Test
    fun `spark's record of a send counts what the activity list has as paid`() = test {
        val pending = SparkLightningSend.Found(SparkPaymentStatus.PENDING, null)
        whenever(sparkRepo.lightningSend("h", checksActivity = true)).thenReturn(pending)

        assertEquals(pending, sut.sparkLightningSend("h"))
    }

    @Test
    fun `a spark send of an invoice spark recorded since its checks is refused at submission`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        // An earlier Spark send of the invoice was recorded after this send's checks passed, and is still pending.
        whenever(sparkRepo.hasRecordedSendSince(any(), anyOrNull())).thenReturn(true)
        whenever(sparkRepo.lightningSend("h")).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.PENDING, null))
        var isSent = false
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            runSuspendCatching {
                isSent = authorizeSend()
                "h"
            }
        }

        val result = sut.payInvoice("h", 1_000uL)

        assertIs<PaymentPendingException>(result.exceptionOrNull(), "Spark sent an invoice it sent meanwhile")
        assertFalse(isSent)
    }

    private var sparkRecords = 0L
    private var sparkSendRecordedAt = 0L

    /** Spark's send records, where [recordSparkSend] records a send of the invoice after the marks read so far. */
    private fun stubSparkSendRecords() {
        whenever(sparkRepo.sendRecordMark()).thenAnswer { sparkRecords }
        whenever(sparkRepo.hasRecordedSendSince(any(), anyOrNull())).thenAnswer {
            sparkSendRecordedAt > it.getArgument<Long>(0)
        }
    }

    private fun recordSparkSend() {
        sparkSendRecordedAt = ++sparkRecords
    }

    /** Spark's send, refused at admission as an earlier Spark send of the invoice was recorded since its checks. */
    private suspend fun stubSparkSendRefusedForARecordedOne() {
        stubSparkSendRecords()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            recordSparkSend()
            runSuspendCatching {
                authorizeSend()
                "h"
            }
        }
    }

    @Test
    fun `a spark send refused for an earlier spark send that settled first returns its outcome`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        // The earlier Spark send of the invoice was recorded after this send's checks passed, and completed first.
        stubSparkSendRefusedForARecordedOne()
        whenever(sparkRepo.lightningSend("h")).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "p"))

        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow(), "a paid send left its caller pending")

        whenever(sparkRepo.lightningSend("h")).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))

        assertIs<SparkError.SendRefused>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
    }

    @Test
    fun `a spark send refused over a failed spark row stays pending while a spark retry is in flight`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSendRefusedForARecordedOne()
        // A retry recorded since the checks is still inside its send call, over an earlier attempt's failed row.
        whenever(sparkRepo.lightningSend("h")).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        whenever(sparkRepo.isSendInFlight("h")).thenReturn(true)

        assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
    }

    @Test
    fun `a spark send refused over a failed spark row stays pending when a send ends or starts during its read`() =
        test {
            startNodeForTesting()
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            stubSparkSendRefusedForARecordedOne()
            var isInFlight = true
            whenever(sparkRepo.isSendInFlight("h")).thenAnswer { isInFlight }
            // The competing retry completes and is released while the older attempt's failed row is read.
            whenever(sparkRepo.lightningSend("h")).doSuspendableAnswer {
                isInFlight = false
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull(), "a send that ended")

            // Another retry starts and ends while the row is read.
            whenever(sparkRepo.lightningSend("h")).doSuspendableAnswer {
                recordSparkSend()
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull(), "a send that started")
        }

    @Test
    fun `a spark send refused over a failed spark row stays pending when a send records as its mark is read`() =
        test {
            startNodeForTesting()
            whenever(lightningService.listPayments()).thenReturn(emptyList())
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            stubSparkSendRefusedForARecordedOne()
            var isInFlight = false
            whenever(sparkRepo.isSendInFlight("h")).thenAnswer { isInFlight }
            // The refused send's settling mark read is its second; a competing retry is admitted and records just then.
            var marks = 0
            whenever(sparkRepo.sendRecordMark()).thenAnswer {
                if (++marks == 2) {
                    isInFlight = true
                    recordSparkSend()
                }
                sparkRecords
            }
            // The competing retry completes and is released while the older attempt's failed row is read.
            whenever(sparkRepo.lightningSend("h")).doSuspendableAnswer {
                isInFlight = false
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
        }

    @Test
    fun `a spark send refused over a failed spark row stays pending once the node sent the invoice`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSendRecords()
        // Refused for a failed Spark send recorded since the checks, while the node's retry of the invoice is sent.
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            recordSparkSend()
            runSuspendCatching {
                authorizeSend()
                "h"
            }.also { sut.payInvoice("h").getOrThrow() }
        }
        whenever(sparkRepo.lightningSend("h")).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))

        assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
        verify(lightningService).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a failed node send with no attempt live settles as failed`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())

        // Its failure event was handled before the caller watched for it, so the caller reads the settled payment.
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))

        assertEquals("h", assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h")).paymentHash)
    }

    @Test
    fun `a node send settles by its own record without the list of all payments`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        // A wallet sync is under way.
        whenever(lightningService.listPayments()).doSuspendableAnswer { awaitCancellation() }
        val settled = PaymentStatus.entries.associateWith { status ->
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", status))
            withTimeout(1.seconds) { sut.settledSparkSendEvent("h") }
        }

        assertEquals("h", assertIs<Event.PaymentSuccessful>(settled[PaymentStatus.SUCCEEDED]).paymentHash)
        assertEquals("h", assertIs<Event.PaymentFailed>(settled[PaymentStatus.FAILED]).paymentHash)
        assertNull(settled[PaymentStatus.PENDING])
    }

    @Test
    fun `a failed node send settles nothing while a retry of it is sent`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        val proceed = CompletableDeferred<Unit>()
        stubNodeSend {
            proceed.await()
            "h"
        }
        val retry = backgroundScope.launch { sut.payInvoice("h", 1_000uL) }
        runCurrent()

        assertNull(sut.settledSparkSendEvent("h"))
        proceed.complete(Unit)
        retry.join()
    }

    @Test
    fun `a failed node send settles nothing when a retry of it ends while the payments are listed`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        val proceed = CompletableDeferred<Unit>()
        stubNodeSend {
            proceed.await()
            "h"
        }
        val retry = backgroundScope.launch { sut.payInvoice("h", 1_000uL) }
        runCurrent()
        // The listing reads the earlier attempt's failed row, and the retry is sent and released before it returns.
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            proceed.complete(Unit)
            retry.join()
            listOf(nodeSend("h", PaymentStatus.FAILED))
        }

        assertNull(sut.settledSparkSendEvent("h"))
    }

    @Test
    fun `a failed node send settles nothing when the node sends a retry of it while it is asked for alone`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        // The retry is out and its call has returned before the look-up of the earlier attempt answers.
        var looks = 0
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            if (looks++ == 0) assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
            nodeSend("h", PaymentStatus.FAILED)
        }

        assertNull(sut.settledSparkSendEvent("h"))
        verify(lightningService, times(2)).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a failed node send settles nothing when spark sends a retry of it while it is asked for alone`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSendRecords()
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            check(it.getArgument<suspend () -> Boolean>(4)())
            recordSparkSend()
            Result.failure(PaymentPendingException("h"))
        }
        // The retry is out and its call has returned before the look-up of the earlier attempt answers.
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())
            nodeSend("h", PaymentStatus.FAILED)
        }

        assertNull(sut.settledSparkSendEvent("h"))
        assertTrue(sut.isSparkSend("h"))
    }

    @Test
    fun `a failed node send is left to its event when the caller can still get it`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))

        assertNull(sut.settledSparkSendEvent("h", includeNodeFailure = false))
    }

    @Test
    fun `a spark send of an invoice the node already paid settles as paid`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.SUCCEEDED)))
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())

        // The node's own success event fired before this send, so its caller reads the settled payment instead.
        assertEquals("h", assertIs<Event.PaymentSuccessful>(sut.settledSparkSendEvent("h")).paymentHash)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an open node send that a spark send finds after a restart ends by the node's word`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.PENDING)))

        assertIs<PaymentPendingException>(sut.payInvoice("h", 1_000uL).exceptionOrNull())

        assertTrue(sut.canStillPay("h"))
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        assertEquals("h", assertIs<Event.PaymentFailed>(sut.settledSparkSendEvent("h")).paymentHash)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an open node send listed while spark prepares its invoice ends by the node's word`() = test {
        holdNodeListing()
        launchWhileNodeStarts()
        stubSparkSend(whilePreparing = { listNodeSend(PaymentStatus.PENDING) })

        val payment = sut.payInvoiceRecheckedAtSubmission("bolt11", 1_000uL, null, sparkOnly = true) { true }

        assertIs<PaymentPendingException>(payment.exceptionOrNull())
        assertTrue(sut.canStillPay("bolt11"))
    }

    @Test
    fun `a late channel failure never fails a spark retry of the invoice`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("hash")))
        sut.payInvoice("bolt11", 1_000uL)
        assertTrue(sut.isSparkSend("hash"))

        // The node's earlier attempt fails only after the retry went out on Spark.
        onEvent(Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR))
        runCurrent()

        assertTrue(events.none { it is Event.PaymentFailed })
    }

    @Test
    fun `a late channel failure never fails a retry that spark sends while the node is asked`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("hash")))
        whenever(lightningService.sentPayment("hash")).doSuspendableAnswer {
            sut.payInvoice("bolt11", 1_000uL)
            nodeSend("hash", PaymentStatus.FAILED)
        }

        onEvent(Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR))
        runCurrent()

        assertTrue(sut.isSparkSend("hash"))
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a failure read only once the other rail has the payment is an earlier attempt's`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val updates = mutableListOf<NodeEventUpdate>()
        backgroundScope.launch { sut.nodeEventUpdates.collect { updates += it } }
        runCurrent()
        val failure = Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR)
        onEvent(failure)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("hash")))
        sut.payInvoice("bolt11", 1_000uL)
        assertTrue(sut.isSparkSend("hash"))
        @Suppress("UNCHECKED_CAST")
        (sparkRepo.nodeEvents as MutableSharedFlow<Event>).emit(failure)
        runCurrent()

        val answers = updates.map { sut.isOfEarlierAttempt(failure, it.isOfSpark) }
        assertEquals(listOf(true, false), answers, "First the node's, then Spark's own")
    }

    @Test
    fun `a late channel failure never fails the node's own retry of the invoice`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        val failed = Event.PaymentFailed("hash", "hash", PaymentFailureReason.UNEXPECTED_ERROR)
        val payments = PaymentStatus.entries.map { nodeSend("hash", it) } + null
        for (payment in payments) {
            events.clear()
            whenever(lightningService.sentPayment("hash")).thenReturn(payment)

            onEvent(failed)
            runCurrent()

            // The node records the failure before it tells of it, so one it has as pending or paid is a retry.
            val isTold = payment == null || payment.status == PaymentStatus.FAILED
            assertEquals(listOf<Event>(failed).filter { isTold }, events, "${payment?.status}")
        }
    }

    @Test
    fun `a node send can still pay until the node has it as failed`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { "h" }
        assertEquals("h", sut.payInvoice("h", 1_000uL).getOrThrow())

        assertTrue(sut.canStillPay("h"), "The node can't say")
        for (status in PaymentStatus.entries) {
            whenever(lightningService.sentPayment("h")).thenReturn(nodeSend("h", status))
            assertEquals(status != PaymentStatus.FAILED, sut.canStillPay("h"), "$status")
        }
        assertFalse(sut.canStillPay("other"), "The node never sent it")

        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("h")))
        whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("h", PaymentStatus.FAILED)))
        whenever(lightningService.sentPayment("h")).doSuspendableAnswer {
            sut.payInvoice("h", 1_000uL)
            nodeSend("h", PaymentStatus.FAILED)
        }
        assertTrue(sut.canStillPay("h"), "Its retry goes out over Spark while the node is asked")
        assertTrue(sut.isSparkSend("h"))
        assertTrue(sut.canStillPay("h"), "The node's failure is read once Spark has the payment")
        assertFalse(sut.canStillPay("h", isOfSpark = true), "Spark tells how its own ends")
    }

    @Test
    fun `a node failure arriving while spark sends the retry never fails it`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        // The node's earlier attempt fails while Spark is sending the retry, before Spark returns.
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            check(it.getArgument<suspend () -> Boolean>(4)())
            onEvent(Event.PaymentFailed("h", "h", PaymentFailureReason.UNEXPECTED_ERROR))
            Result.success("h")
        }

        sut.payInvoice("h", 1_000uL)
        runCurrent()

        assertTrue(events.none { it is Event.PaymentFailed }, "an older node failure failed the Spark retry")
    }

    @Test
    fun `a node send whose hash write fails releases its in-flight count`() = test {
        sut = repoWith(CacheStore(failingOnceOnLdkHash("h")))
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())

        var sends = 0
        stubNodeSend { "h".also { sends++ } }

        // The write is the last step on the node's queue before the node gets the payment.
        assertIs<ServiceError.PaymentStoppedAtSubmission>(sut.payInvoice("h").exceptionOrNull())
        assertEquals(0, sends)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("h"))

        val result = sut.payInvoice("h", 1_000uL)

        assertFalse(result.exceptionOrNull() is PaymentPendingException, "a node send that never left held the invoice")
        verify(sparkRepo).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a failed hash write's in-flight count is released by the next node send of the invoice`() = test {
        sut = repoWith(CacheStore(failingOnceOnLdkHash("h")))
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        stubNodeSend { throw LdkError(NodeException.PaymentSendingFailed("Route not found")) }

        assertTrue(runCatching { sut.payInvoice("h").getOrThrow() }.isFailure)
        // The node retries and fails before anything leaves.
        assertTrue(sut.payInvoice("h").isFailure)
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("h"))

        val result = sut.payInvoice("h", 1_000uL)

        assertFalse(result.exceptionOrNull() is PaymentPendingException, "a node send that never left held the invoice")
        verify(sparkRepo).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a node send recorded while a spark check releases the invoice keeps its hash`() = test {
        assertNodeSendRecordedDuringReleaseKeepsHash(listed = emptyList())
    }

    @Test
    fun `a node send recorded while the listing trims its failed attempt keeps its hash`() = test {
        assertNodeSendRecordedDuringReleaseKeepsHash(listed = listOf(nodeSend("h", PaymentStatus.FAILED)))
    }

    /** The node sends the invoice again once a Spark send's check decided to release the node's [listed] attempt. */
    private suspend fun TestScope.assertNodeSendRecordedDuringReleaseKeepsHash(listed: List<PaymentDetails>) {
        val inner = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true, ldkSendHashes = listOf("h")))
        val entered = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<String>()
        var isArmed = true
        var node: Job? = null
        val store = CacheStore(
            object : DataStore<AppCacheData> by inner {
                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                    val current = inner.data.first()
                    if (isArmed && "h" in current.ldkSendHashes && "h" !in transform(current).ldkSendHashes) {
                        isArmed = false
                        node = launch { sut.payInvoice("h") }
                        entered.await()
                    }
                    return inner.updateData(transform)
                }
            }
        )
        sut = repoWith(store)
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(lightningService.listPayments()).thenReturn(listed)
        stubNodeSend {
            entered.complete(Unit)
            queued.await()
        }
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        val result = sut.payInvoice("h", 1_000uL)

        assertIs<PaymentPendingException>(result.exceptionOrNull())
        assertEquals(listOf("h"), store.data.first().ldkSendHashes, "a Spark check released a node send's hold")
        queued.complete("h")
        node?.join()
    }

    private fun failingOnceOnLdkHash(hash: String): DataStore<AppCacheData> = object : DataStore<AppCacheData> {
        private val inner = InMemoryDataStore(AppCacheData(ldkSendHashesSeeded = true))
        private var isArmed = true
        override val data: Flow<AppCacheData> = inner.data
        override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData) =
            inner.updateData { current ->
                transform(current).also {
                    if (isArmed && hash in it.ldkSendHashes && hash !in current.ldkSendHashes) {
                        isArmed = false
                        throw IOException("disk full")
                    }
                }
            }
    }

    private fun nodeSend(hash: String, status: PaymentStatus, updatedAt: Long = 0) = PaymentDetails(
        id = hash,
        kind = PaymentKind.Bolt11(hash = hash, preimage = null, secret = null, description = null, bolt11 = hash),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = status,
        latestUpdateTimestamp = updatedAt.toULong(),
    )

    private fun sparkRepoOn(
        sparkService: SparkService,
        store: CacheStore = cacheStore,
        activityRepo: ActivityRepo = mock(),
        connectionRecovery: WalletConnectionRecovery = connectionRecoveryFixture(settingsStore),
    ) = SparkRepo(
        bgDispatcher = testDispatcher,
        sparkService = sparkService,
        activityRepo = { activityRepo },
        cacheStore = store,
        pendingPaymentRepo = PendingPaymentRepo(),
        clock = Clock.System,
        coreService = { coreService },
        settingsStore = settingsStore,
        contactResolver = { mock() },
        payoutChain = mock(),
        watchGuards = WatchLinkStore(InMemoryDataStore(WatchLinkData())),
        nodeServiceFgState = NodeServiceFgState(),
        connectionRecovery = connectionRecovery,
    )

    private fun repoWith(store: CacheStore, spark: SparkRepo = sparkRepo) = LightningRepo(
        bgDispatcher = testDispatcher,
        lightningService = lightningService,
        settingsStore = settingsStore,
        coreService = coreService,
        keychain = keychain,
        lnurlService = lnurlService,
        cacheStore = store,
        preActivityMetadataRepo = preActivityMetadataRepo,
        onchainSendAttemptStore = onchainSendAttemptStore,
        connectivityRepo = connectivityRepo,
        vssBackupClientLdk = vssBackupClientLdk,
        vssClients = vssClients,
        urlValidator = urlValidator,
        electrumProbeService = electrumProbeService,
        sparkRepo = spark,
        profileRemovalStore = profileRemovalStore,
        watchOnlyAccountsWork = watchOnlyAccountsWork,
        nodeStopWork = nodeStopWork,
        addressReservationRepo = { addressReservationRepo },
    )

    @Test
    fun `a node listing trims its paid and failed sends but not its pending ones`() = test {
        startNodeForTesting()
        val earlier = { status: PaymentStatus, hash: String ->
            PaymentDetails(
                id = hash,
                kind = PaymentKind.Bolt11(
                    hash = hash,
                    preimage = null,
                    secret = null,
                    description = null,
                    bolt11 = hash,
                ),
                amountMsat = 1_000_000uL,
                feePaidMsat = null,
                direction = PaymentDirection.OUTBOUND,
                status = status,
                latestUpdateTimestamp = 0uL,
            )
        }
        whenever(lightningService.listPayments()).thenReturn(
            listOf(
                earlier(PaymentStatus.PENDING, "pending"),
                earlier(PaymentStatus.SUCCEEDED, "PAID"),
                earlier(PaymentStatus.FAILED, "failed"),
            )
        )
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        sut.payInvoice("bolt11", 1_000uL)

        verifyBlocking(cacheStore) {
            trimLdkSendHashes(
                paid = eq(setOf("paid")),
                failed = eq(setOf("failed")),
                listed = eq(setOf("pending", "paid", "failed")),
                live = eq(setOf("pending")),
                sends = argThat { isWhole && expiries == mapOf<String, Long?>("pending" to null, "paid" to null) },
                reopened = eq(emptySet()),
                isWalletCurrent = any(),
                isLive = any(),
            )
        }
    }

    @Test
    fun `a node send is recorded before it leaves`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        stubNodeSend { "hash" }

        sut.payInvoice("bolt11", 1_000uL).getOrThrow()

        verifyBlocking(cacheStore) { addLdkUncertainSend("bolt11", expiresAt = null, failedBefore = null) }
    }

    @Test
    fun `an earlier send of an invoice is told only when both rails can tell`() = test {
        suspend fun earlierSend() = sut.earlierSend("bolt11", "hash")
        val complete = AppCacheData(ldkSendHashesSeeded = true, ldkSendHashesCompleteAt = 1L)
        whenever(cacheStore.data).thenReturn(flowOf(complete.copy(ldkSendHashesCompleteAt = null)))
        assertTrue(earlierSend().isFailure, "The kept sends can lack one")
        whenever(cacheStore.data).thenReturn(flowOf(complete.copy(ldkSendHashes = listOf("hash"))))
        assertTrue(earlierSend().isFailure, "Only the node knows how the kept one ended")
        whenever(cacheStore.data).thenReturn(flowOf(complete))
        assertNull(earlierSend().getOrThrow())

        startNodeForTesting()
        for (status in PaymentStatus.entries) {
            whenever(lightningService.listPayments()).thenReturn(listOf(nodeSend("bolt11", status)))
            // Its hash is what the node lists
            val told = when (status) {
                PaymentStatus.PENDING -> EarlierSend.Pending("bolt11")
                PaymentStatus.SUCCEEDED -> EarlierSend.Paid("bolt11")
                PaymentStatus.FAILED -> null
            }
            assertEquals(told, earlierSend().getOrThrow(), "$status")
        }
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        assertNull(earlierSend().getOrThrow())
        for (send in listOf(EarlierSend.Pending("hash"), EarlierSend.Paid("hash"))) {
            whenever(sparkRepo.earlierLightningSend("bolt11", "hash")).thenReturn(send)
            assertEquals(send, earlierSend().getOrThrow())
        }
        whenever(sparkRepo.earlierLightningSend("bolt11", "hash"))
            .doSuspendableAnswer { throw SparkError.RestoredInvoiceUnverified() }
        assertTrue(earlierSend().isFailure, "Spark can't tell")
        whenever(sparkRepo.isToldPaid("hash")).thenReturn(true)
        assertEquals(EarlierSend.Paid("hash"), earlierSend().getOrThrow(), "Told as paid, not listed yet")
    }

    @Test
    fun `an earlier send that one rail knows of is told while the other can't tell or takes long`() = test {
        suspend fun earlierSend() = sut.earlierSend("bolt11", "hash")
        val incomplete = AppCacheData(ldkSendHashesSeeded = true)
        whenever(cacheStore.data).thenReturn(flowOf(incomplete))
        val sends = listOf(EarlierSend.Pending("hash"), EarlierSend.Paid("hash"))
        for (send in sends) {
            whenever(sparkRepo.earlierLightningSend("bolt11", "hash")).thenReturn(send)
            assertEquals(send, earlierSend().getOrThrow(), "The node isn't running and its kept sends can lack one")
        }

        startNodeForTesting()
        var isNodeSlow = true
        whenever(lightningService.listPayments()).doSuspendableAnswer {
            if (isNodeSlow) awaitCancellation()
            listOf(nodeSend("bolt11", PaymentStatus.SUCCEEDED))
        }
        for (send in sends) {
            whenever(sparkRepo.earlierLightningSend("bolt11", "hash")).thenReturn(send)
            assertEquals(send, withTimeout(1.seconds) { earlierSend() }.getOrThrow(), "The node takes long")
        }

        isNodeSlow = false
        whenever(sparkRepo.earlierLightningSend("bolt11", "hash")).doSuspendableAnswer { awaitCancellation() }
        val paid = withTimeout(1.seconds) { earlierSend() }.getOrThrow()
        assertEquals(EarlierSend.Paid("bolt11"), paid, "Spark takes long")
    }

    @Test
    fun `an invoice spark reports paid while the node is still asked counts as paid`() = test {
        val kept = mapOf(
            "none known" to AppCacheData(ldkSendHashesSeeded = true, ldkSendHashesCompleteAt = 1L),
            "can't tell" to AppCacheData(),
        )
        for ((name, cache) in kept) {
            var isToldPaid = false
            whenever(sparkRepo.isToldPaid("hash")).thenAnswer { isToldPaid }
            val history = flow {
                isToldPaid = true
                emit(cache)
            }
            whenever(cacheStore.data).thenReturn(history)

            assertEquals(EarlierSend.Paid("hash"), sut.earlierSend("bolt11", "hash").getOrThrow(), name)
        }
    }

    @Test
    fun `an earlier send of an invoice from before a restore can't be told by its expiry`() = test {
        startNodeForTesting()
        whenever(lightningService.listPayments()).thenReturn(emptyList())
        whenever(sparkRepo.holdsRestoredInvoices()).thenReturn(true)
        val invoice = lightningInvoice("bolt11").copy(timestampSeconds = 100uL, expirySeconds = 60uL)
        whenever(coreService.decode("bolt11")).thenReturn(Scanner.Lightning(invoice))
        var isShownUnsent = false
        // As Spark, which refuses one it can't show unsent, until an expiry that it is given.
        whenever(sparkRepo.earlierLightningSend("bolt11", "hash", 100L, null))
            .doSuspendableAnswer { if (isShownUnsent) null else throw SparkError.RestoredInvoiceUnverified() }
        whenever(sparkRepo.earlierLightningSend("bolt11", "hash", 100L, 160L)).thenReturn(null)

        assertIs<SparkError.RestoredInvoiceUnverified>(sut.earlierSend("bolt11", "hash").exceptionOrNull())

        isShownUnsent = true
        assertNull(sut.earlierSend("bolt11", "hash").getOrThrow())
    }

    @Test
    fun `an earlier send from before a restore that only spark's operators show is told`() = test {
        val sparkService = mock<SparkService>()
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val restored = AppCacheData(ldkSendHashesSeeded = true, ldkSendHashesCompleteAt = 1L, sparkRestoredAt = 200L)
        whenever(cacheStore.data).thenReturn(flowOf(restored))
        val invoice = lightningInvoice("bolt11").copy(timestampSeconds = 100uL, expirySeconds = 60uL)
        whenever(coreService.decode("bolt11")).thenReturn(Scanner.Lightning(invoice))
        sut = repoWith(cacheStore, sparkRepoOn(sparkService))
        suspend fun earlierSend() = sut.earlierSend("bolt11", "hash")

        whenever { sparkService.lightningSendStatus("bolt11") }.thenReturn(SparkPaymentStatus.PENDING)
        assertEquals(EarlierSend.Pending("hash"), earlierSend().getOrThrow())
        whenever { sparkService.lightningSendStatus("bolt11") }.thenReturn(SparkPaymentStatus.COMPLETED)
        assertEquals(EarlierSend.Paid("hash"), earlierSend().getOrThrow())

        whenever { sparkService.lightningSendStatus("bolt11") }.thenReturn(null)
        assertNull(earlierSend().getOrThrow())
        whenever { sparkService.lightningSendStatus("bolt11") }
            .doSuspendableAnswer { throw AppError("operators unreachable") }
        assertIs<SparkError.RestoredInvoiceUnverified>(earlierSend().exceptionOrNull())
    }

    @Test
    fun `an invoice spark is still paying is not sent again through the node`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.failure(PaymentPendingException("hash")))
        sut.payInvoice("bolt11", 1_000uL)
        // Channels come up, so the retry goes to the node while Spark still pays the first attempt.
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(false)
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))
        whenever(sparkRepo.earlierLightningSend("bolt11", null)).thenReturn(EarlierSend.Pending("hash"))

        val retry = sut.payInvoice("bolt11", 1_000uL)

        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        assertIs<PaymentPendingException>(retry.exceptionOrNull())
    }

    @Test
    fun `an invoice spark is still sending is not sent again through the node`() = test {
        val sparkService = mock<SparkService>()
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.sendKey(any(), any())).thenReturn("key")
        val details = mock<Bolt11InvoiceDetails> { on { paymentHash } doReturn "hash" }
        val prepared = PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 1uL),
            amount = BigInteger.valueOf(1_000),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_EXCLUDED,
        )
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sending = CompletableDeferred<Payment>()
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { sending.await() }
        val spark = sparkRepoOn(sparkService)
        sut = repoWith(cacheStore, spark)
        startNodeForTesting()
        val first = async { spark.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        verify(sparkService).send(eq(prepared), any())
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isUsable = true)))

        val retry = sut.payInvoice("bolt11", 1_000uL)

        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        assertIs<PaymentPendingException>(retry.exceptionOrNull())
        first.cancel()
    }

    @Test
    fun `spark payment without a fee limit keeps to the node's default one`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        sut.payInvoice("invoice", 1_000uL).getOrThrow()

        verify(sparkRepo).payInvoice(eq("invoice"), eq(1_000uL), isNull(), eq(60_000uL), any())
    }

    @Test
    fun `restore beginning during spark payment authorization prevents dispatch`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var dispatched = false
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorize = it.getArgument<suspend () -> Boolean>(4)
            runCatching { if (authorize()) dispatched = true }.map { "hash" }
        }

        val result = sut.payInvoice("invoice", 1_000uL, onBeforeSend = {
            whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
            true
        })

        assertIs<WalletBackupRestorePendingError>(result.exceptionOrNull())
        assertFalse(dispatched)
    }

    @Test
    fun `restore beginning during payment authorization prevents dispatch`() = test {
        startNodeForTesting()
        val result = sut.payInvoice("invoice", null, onBeforeSend = {
            whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
            true
        })
        assertIs<WalletBackupRestorePendingError>(result.exceptionOrNull())
        verify(lightningService, never()).send(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `unreadable restore admission fails closed`() = test {
        startNodeForTesting()
        val failure = IllegalStateException("Keychain unavailable")
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenThrow(failure)
        assertEquals(failure, sut.newAddress().exceptionOrNull())
        verify(lightningService, never()).newAddress()
    }

    @Test
    fun `recreated repository retains durable recovery admission`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        repeat(2) {
            setUp()
            startNodeForTesting()
            assertIs<WalletBackupRestorePendingError>(sut.newAddress().exceptionOrNull())
        }
        verify(lightningService, never()).newAddress()
    }

    @Test
    fun `pending restore blocks explicit recovery channel close and fee mutations`() = test {
        startNodeForTesting()
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        val results = listOf(
            sut.retryOriginalOnchainSend("attempt", "wallet", 1uL, authorizeOriginal = { error("Must not authorize") }),
            sut.closeChannel(createChannelDetails()),
            sut.openChannel(mock(), 1000uL),
            sut.bumpFeeByRbf("txid", 1uL),
            sut.accelerateByCpfp("txid", 1uL),
        )
        results.forEach { assertIs<WalletBackupRestorePendingError>(it.exceptionOrNull()) }
        assertFailsWith<WalletBackupRestorePendingError> { sut.prepareRelease(pendingSendAttempt()) }
        verify(lightningService, never()).prepareRelease(any(), any())
    }

    @Test
    fun `restore beginning after release preparation prevents broadcast`() = test {
        val attempt = pendingSendAttempt()
        var broadcasts = 0
        val native = PreparedOnchainSend(preparedOutcome(OnchainSendOutcome.Accepted("release")).receipt) {
            broadcasts++
            OnchainSendOutcome.Accepted("release")
        }
        whenever(lightningService.prepareRelease(attempt, SAVINGS_ADDRESS)).thenReturn(native)
        val prepared = sut.prepareRelease(attempt)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        repeat(2) {
            assertFailsWith<WalletBackupRestorePendingError> { prepared.broadcast() }
        }
        assertEquals(0, broadcasts)
    }

    @Test
    fun `newAddress should fail when node is not running`() = test {
        val result = sut.newAddress()
        assertTrue(result.isFailure)
    }

    @Test
    fun `newAddress should succeed when node is running`() = test {
        startNodeForTesting()
        val testAddress = "test_address"
        whenever(lightningService.newAddress()).thenReturn(testAddress)

        val result = sut.newAddress()
        assertTrue(result.isSuccess)
        assertEquals(testAddress, result.getOrNull())
    }

    @Test
    fun `createInvoice should fail when node is not running`() = test {
        val result = sut.createInvoice(description = "test")
        assertTrue(result.isFailure)
    }

    @Test
    fun `createInvoice should succeed when node is running`() = test {
        startNodeForTesting()
        val testInvoice = "testInvoice"
        whenever(
            lightningService.receive(
                sat = 100uL,
                description = "test",
                expirySecs = 86_400u,
            )
        ).thenReturn(testInvoice)

        val result = sut.createInvoice(
            amountSats = 100uL,
            description = "test",
        )
        assertTrue(result.isSuccess)
        assertEquals(testInvoice, result.getOrNull())
    }

    @Test
    fun `amountless contact endpoint goes to spark when the channel inbound is small`() = test {
        startNodeForTesting()
        readyChannelWithInbound(50_000uL)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(null, "test", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(description = "test", isContactEndpoint = true).getOrThrow())
        verify(lightningService, never()).receive(anyOrNull(), any(), any())
    }

    @Test
    fun `amountless contact endpoint stays on the node when the channel inbound is large`() = test {
        startNodeForTesting()
        readyChannelWithInbound(1_000_000uL)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(lightningService.receive(null, "test", 86_400u)).thenReturn("node")

        assertEquals("node", sut.createInvoice(description = "test", isContactEndpoint = true).getOrThrow())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `a contact endpoint goes by the inbound the channels have now, not at the last sync`() = test {
        startNodeForTesting()
        readyChannelWithInbound(999_999uL)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(lightningService.receive(null, "test", 86_400u)).thenReturn("node")
        assertEquals(true, sut.contactEndpointGoesToSpark())

        val channel = createChannelDetails().copy(isChannelReady = true, inboundCapacityMsat = 1_000_000_000uL)
        whenever(lightningService.channels).thenReturn(listOf(channel))

        assertEquals("node", sut.createInvoice(description = "test", isContactEndpoint = true).getOrThrow())
        assertEquals(false, sut.contactEndpointGoesToSpark())
    }

    @Test
    fun `where a contact endpoint goes can't be told before the node runs or spark is ready`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        assertNull(sut.contactEndpointGoesToSpark())

        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(emptyList())
        assertEquals(true, sut.contactEndpointGoesToSpark())

        whenever(sparkRepo.canReceive()).thenReturn(false)
        readyChannelWithInbound(50_000uL)
        assertNull(sut.contactEndpointGoesToSpark())

        readyChannelWithInbound(1_000_000uL)
        assertEquals(false, sut.contactEndpointGoesToSpark())
    }

    @Test
    fun `a node that stops while it is asked doesn't send a contact endpoint to spark`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        val channel = createChannelDetails().copy(isChannelReady = true, inboundCapacityMsat = 1_000_000_000uL)
        whenever(lightningService.channels).thenReturn(listOf(channel)).thenReturn(null)

        assertEquals(false, sut.contactEndpointGoesToSpark())
    }

    @Test
    fun `plain amountless invoice stays on the node when a channel has inbound`() = test {
        startNodeForTesting()
        readyChannelWithInbound(50_000uL)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(lightningService.receive(null, "test", 86_400u)).thenReturn("node")

        assertEquals("node", sut.createInvoice(description = "test").getOrThrow())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `amount invoice stays on the node when the channel inbound covers it`() = test {
        startNodeForTesting()
        readyChannelWithInbound(50_000uL)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(lightningService.receive(20_000uL, "test", 86_400u)).thenReturn("node")

        assertEquals("node", sut.createInvoice(20_000uL, "test").getOrThrow())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `an invoice right after a payment goes by the inbound the channels hold now`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        readyChannelWithInbound(0uL)
        // A payment brings inbound with no channel event, so nothing syncs the state.
        val paid = createChannelDetails().copy(isChannelReady = true, inboundCapacityMsat = 60_000_000uL)
        whenever(lightningService.channels).thenReturn(listOf(paid))
        whenever(lightningService.receive(20_000uL, "test", 86_400u)).thenReturn("node")
        whenever(lightningService.receiveMsats(1_000_000uL, "withdraw", 86_400u)).thenReturn("node")

        assertEquals("node", sut.createInvoiceMsats(1_000_000uL, "withdraw").getOrThrow())
        assertEquals("node", sut.createInvoice(20_000uL, "test").getOrThrow())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `an invoice asked of a stopping node goes to spark, not by the channels it had`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        readyChannelWithInbound(50_000uL)
        whenever(lightningService.channels).thenReturn(null)
        whenever(sparkRepo.createInvoice(anyOrNull(), any(), any())).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(20_000uL, "test").getOrThrow())
        assertEquals("spark", sut.createInvoiceMsats(1_000_000uL, "withdraw").getOrThrow())
    }

    @Test
    fun `spark invoice is made at once while the node starts`() = test {
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(1_000uL, "test", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(1_000uL, "test").getOrThrow())

        assertEquals(0L, currentTime)
        verify(lightningService, never()).receive(anyOrNull(), any(), any())
    }

    @Test
    fun `spark withdrawal invoice is made at once while the node starts`() = test {
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(222uL, "withdraw", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoiceMsats(222_000uL, "withdraw").getOrThrow())

        assertEquals(0L, currentTime)
        verify(lightningService, never()).receiveMsats(any(), any(), any())
    }

    @Test
    fun `spark takes the invoice while the node is down despite channels left in the state`() = test {
        startNodeForTesting()
        readyChannelWithInbound(1_000_000uL)
        sut.setInitNodeLifecycleState()
        assertTrue(sut.lightningState.value.channels.isNotEmpty())
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(1_000uL, "test", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(1_000uL, "test").getOrThrow())

        verify(lightningService, never()).receive(anyOrNull(), any(), any())
    }

    @Test
    fun `a node invoice needs replacing only while spark receives in the node's place`() = test {
        whenever(sparkRepo.madeInvoice("node", "hash")).thenReturn(false)
        whenever(sparkRepo.madeInvoice("spark", "hash")).thenReturn(true)
        whenever(sparkRepo.canReceive()).thenReturn(true)

        assertTrue(sut.needsSparkInvoice("node", "hash"))
        assertFalse(sut.needsSparkInvoice("spark", "hash"))

        startNodeForTesting()
        assertFalse(sut.needsSparkInvoice("node", "hash"))
    }

    @Test
    fun `a sub-sat withdrawal waits for the node while spark can receive`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)

        assertIs<NodeNotRunningError>(sut.createInvoiceMsats(222_500uL, "withdraw").exceptionOrNull())

        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `a withdrawal callback needs no node but still waits for the wallet restore`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        val result = sut.requestLnurlWithdraw("k1", "https://lnurl.test/withdraw", "lnbcrt1")

        assertIs<WalletBackupRestorePendingError>(result.exceptionOrNull())
        verify(lnurlService, never()).requestLnurlWithdraw(any())
    }

    @Test
    fun `spark invoice is made after a failed node start`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(null, "test", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(description = "test", isContactEndpoint = true).getOrThrow())
    }

    @Test
    fun `spark invoice before the node runs still needs the wallet restore complete`() = test {
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        assertIs<WalletBackupRestorePendingError>(sut.createInvoice(description = "test").exceptionOrNull())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    private fun readyChannelWithInbound(sats: ULong) {
        val channel = createChannelDetails().copy(isChannelReady = true, inboundCapacityMsat = sats * 1_000uL)
        whenever(lightningService.channels).thenReturn(listOf(channel))
        sut.syncState()
    }

    @Test
    fun `fetchLnurlInvoice delegates to core and decodes after success`() = test {
        val data = lnurlPayData()
        val invoice = lightningInvoice("lnbc1")
        whenever(coreService.getLnurlInvoiceForPayData(data, 42_000uL, "thanks")).thenReturn("lnbc1")
        whenever(coreService.decode("lnbc1")).thenReturn(Scanner.Lightning(invoice))

        val result = sut.fetchLnurlInvoice(data, 42_000uL, "thanks")

        assertTrue(result.isSuccess)
        assertEquals(invoice, result.getOrThrow())
        verify(coreService).getLnurlInvoiceForPayData(data, 42_000uL, "thanks")
        verify(coreService).decode("lnbc1")
    }

    @Test
    fun `fetchLnurlInvoice gives up on a silent service after 15 seconds and drops its late invoice`() = test {
        val data = lnurlPayData()
        val late = CompletableDeferred<String>()
        // As the real call, which goes on without its caller.
        whenever(coreService.getLnurlInvoiceForPayData(data, 42_000uL, null)).doSuspendableAnswer {
            withContext(NonCancellable) { late.await() }
        }

        val fetching = async { sut.fetchLnurlInvoice(data, 42_000uL) }
        advanceTimeBy(14.9.seconds)
        assertFalse(fetching.isCompleted)
        advanceTimeBy(0.2.seconds)
        val isOver = fetching.isCompleted
        late.complete("lnbc1")
        advanceUntilIdle()

        assertTrue(isOver)
        // Not a cancellation, which a caller would take for its own.
        assertIs<LnurlInvoiceTimeoutError>(fetching.await().exceptionOrNull())
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `fetchLnurlInvoice maps core validation error and skips decode`() = test {
        val data = lnurlPayData()
        whenever(coreService.getLnurlInvoiceForPayData(data, 42_000uL, null))
            .thenAnswer { throw LnurlException.AmountMismatch(42_000uL, 43_000uL) }

        val result = sut.fetchLnurlInvoice(data, 42_000uL)

        assertTrue(result.isFailure)
        assertIs<LnurlPayInvoiceMismatchError>(result.exceptionOrNull())
        verify(coreService).getLnurlInvoiceForPayData(data, 42_000uL, null)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `fetchLnurlInvoice maps wrapped core validation error and skips decode`() = test {
        val data = lnurlPayData()
        whenever(coreService.getLnurlInvoiceForPayData(data, 42_000uL, null))
            .thenAnswer { throw AppError(LnurlException.AmountMismatch(42_000uL, 43_000uL)) }

        val result = sut.fetchLnurlInvoice(data, 42_000uL)

        assertTrue(result.isFailure)
        assertIs<LnurlPayInvoiceMismatchError>(result.exceptionOrNull())
        verify(coreService).getLnurlInvoiceForPayData(data, 42_000uL, null)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `payInvoice should fail when node is not running`() = test {
        val result = sut.payInvoice("bolt11", 1000uL)
        assertTrue(result.isFailure)
    }

    @Test
    fun `payInvoice should succeed when node is running and channels are usable`() = test {
        startNodeForTesting()
        val usableChannel = createChannelDetails().copy(isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(usableChannel))
        val testPaymentId = "testPaymentId"
        stubNodeSend { testPaymentId }

        val result = sut.payInvoice("bolt11", 1000uL)
        assertTrue(result.isSuccess)
        assertEquals(testPaymentId, result.getOrNull())
    }

    @Test
    fun `a node send outside a restore hold leaves the invoice undecoded`() = test {
        startNodeForTesting()
        stubNodeSend { "payment-id" }

        assertEquals("payment-id", sut.payInvoice("bolt11", 1000uL).getOrThrow())
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `payInvoice forwards the payment deadline after final authorization`() = test {
        startNodeForTesting()
        val deadline = kotlin.time.Instant.parse("2026-10-06T12:00:00Z")
        stubNodeSend { "payment-id" }
        var authorized = false

        val result = sut.payInvoice("bolt11", 1000uL, deadline) {
            authorized = true
            true
        }

        assertTrue(authorized)
        assertEquals("payment-id", result.getOrThrow())
        verify(lightningService).send(eq("bolt11"), eq(1000uL), eq(deadline), anyOrNull(), any())
    }

    @Test
    fun `payInvoice should proceed after timeout when channels are not usable`() = test {
        startNodeForTesting()
        val testPaymentId = "testPaymentId"
        stubNodeSend { testPaymentId }

        // Channels are ready but not usable (peer disconnected)
        val readyButNotUsable = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(readyButNotUsable))

        // payInvoice should wait, timeout, then still attempt to send
        val result = sut.payInvoice("bolt11", 1000uL)
        assertTrue(result.isSuccess)
        assertEquals(testPaymentId, result.getOrNull())
    }

    @Test
    fun `lastOnchainSyncAt is when the node says it last synced`() = test {
        val status = mock<NodeStatus>()
        whenever(lightningService.status).thenReturn(null, status, status)
        whenever(status.latestOnchainWalletSyncTimestamp).thenReturn(null, 1_700_000_000uL)

        assertNull(sut.lastOnchainSyncAt)
        assertNull(sut.lastOnchainSyncAt)
        assertEquals(Instant.fromEpochSeconds(1_700_000_000), sut.lastOnchainSyncAt)
    }

    @Test
    fun `getPayments should fail when node is not running`() = test {
        val result = sut.getPayments()
        assertTrue(result.isFailure)
    }

    @Test
    fun `getPayments should succeed when node is running`() = test {
        startNodeForTesting()
        val testPayments = listOf(mock<PaymentDetails>())
        whenever(lightningService.listPayments()).thenReturn(testPayments)

        val result = sut.getPayments()
        assertTrue(result.isSuccess)
        assertEquals(testPayments, result.getOrNull())
    }

    @Test
    fun `spark's syncs are told from the first since it connected and each after it`() = test {
        val spark = MutableStateFlow(SparkState())
        val syncs = MutableStateFlow(4L)
        whenever(sparkRepo.state).thenReturn(spark)
        whenever(sparkRepo.syncs).thenReturn(syncs)

        sut.sparkSyncs.test {
            expectNoEvents()
            spark.value = SparkState(hasSynced = true)
            assertEquals(4L, awaitItem())
            syncs.value = 5L
            assertEquals(5L, awaitItem())
        }
    }

    @Test
    fun `a hint-less payee is routable through spark while the node starts`() = test {
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true)))

        assertTrue(sut.canRouteWithoutHints("payee"))

        assertEquals(0L, currentTime)
        verify(lightningService, never()).hasPublicChannels(any())
    }

    @Test
    fun `a hint-less payee is routable through Spark while the running node has no ready channel`() = test {
        startNodeForTesting()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true)))
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(false)

        assertTrue(sut.canRouteWithoutHints("payee"))

        verify(lightningService, never()).hasPublicChannels(any())
    }

    @Test
    fun `a hint-less payee is routable through Spark while the only channel is not ready`() = test {
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isChannelReady = false)))
        startNodeForTesting()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true)))
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(false)

        assertTrue(sut.canRouteWithoutHints("payee"))
    }

    @Test
    fun `a hint-less payee stays routable through Spark when Spark holds no balance`() = test {
        startNodeForTesting()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true, balanceSats = 0uL)))
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(false)

        assertTrue(sut.canRouteWithoutHints("payee"))

        verify(lightningService, never()).hasPublicChannels(any())
    }

    @Test
    fun `canSend is false when neither the channels nor Spark can send the amount`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(5_000uL)).thenReturn(false)

        assertFalse(sut.canSend(5_000uL))
    }

    @Test
    fun `canSend is true when Spark can send the amount`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(5_000uL)).thenReturn(true)

        assertTrue(sut.canSend(5_000uL))
    }

    @Test
    fun `canSend is true when a channel can send the amount`() = test {
        val channel = createChannelDetails().copy(isUsable = true, nextOutboundHtlcLimitMsat = 6_000_000uL)
        whenever(lightningService.channels).thenReturn(listOf(channel))
        startNodeForTesting()
        whenever(sparkRepo.canSend(any())).thenReturn(false)

        assertTrue(sut.canSend(5_000uL))
    }

    @Test
    fun `a hint-less payee needs a public channel once the running node has a ready channel`() = test {
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isChannelReady = true)))
        startNodeForTesting()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = true)))
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(false)

        assertFalse(sut.canRouteWithoutHints("payee"))

        verify(lightningService).hasPublicChannels("payee")
    }

    @Test
    fun `a hint-less payee needs a public channel while Spark is not usable`() = test {
        startNodeForTesting()
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = false)))
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(false)

        assertFalse(sut.canRouteWithoutHints("payee"))
    }

    @Test
    fun `a hint-less payee with a public channel is routable from the node`() = test {
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails().copy(isChannelReady = true)))
        startNodeForTesting()
        whenever(lightningService.hasPublicChannels("payee")).thenReturn(true)

        assertTrue(sut.canRouteWithoutHints("payee"))
    }

    @Test
    fun `a node that isn't running says nothing about a hint-less payee`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isReady = false)))

        assertTrue(sut.canRouteWithoutHints("payee"))

        verify(lightningService, never()).hasPublicChannels(any())
    }

    @Test
    fun `openChannel should fail when node is not running`() = test {
        val testPeer = PeerDetails.of("nodeId", "host", "9735")
        val result = sut.openChannel(testPeer, 100000uL)
        assertTrue(result.isFailure)
    }

    @Test
    fun `openChannel should succeed when node is running`() = test {
        startNodeForTesting()
        val peer = PeerDetails.of("nodeId", "host", "9735")
        val userChannelId = "testChannelId"
        val channelAmountSats = 100_000uL
        whenever(lightningService.openChannel(peer, channelAmountSats, null, null))
            .thenReturn(Result.success(OpenChannelResult(userChannelId, peer, channelAmountSats)))

        val result = sut.openChannel(peer, channelAmountSats, null)
        assertTrue(result.isSuccess)
        assertEquals(userChannelId, result.getOrNull()?.userChannelId)
    }

    @Test
    fun `closeChannel should fail when node is not running`() = test {
        val result = sut.closeChannel(createChannelDetails())
        assertTrue(result.isFailure)
    }

    @Test
    fun `closeChannel should succeed when node is running`() = test {
        startNodeForTesting()
        whenever(lightningService.closeChannel(any(), any(), anyOrNull())).thenReturn(Unit)

        val result = sut.closeChannel(createChannelDetails())
        assertTrue(result.isSuccess)
    }

    @Test
    fun `getNodeId should return null when node is not running`() = test {
        assertNull(sut.getNodeId())
    }

    @Test
    fun `getNodeId should return value when node is running`() = test {
        startNodeForTesting()
        val testNodeId = "test_node_id"
        whenever(lightningService.nodeId).thenReturn(testNodeId)

        assertEquals(testNodeId, sut.getNodeId())
    }

    @Test
    fun `awaitNodeId should return null without waiting when node cannot run`() = test {
        whenever(lightningService.nodeId).thenReturn("test_node_id")

        assertNull(sut.awaitNodeId())
    }

    @Test
    fun `awaitNodeId should wait for starting node to run`() = test {
        sut.setInitNodeLifecycleState()
        val testNodeId = "test_node_id"
        whenever(lightningService.nodeId).thenReturn(testNodeId)

        val nodeId = async { sut.awaitNodeId() }
        runCurrent()
        assertFalse(nodeId.isCompleted)

        startNodeForTesting()

        assertEquals(testNodeId, nodeId.await())
    }

    @Test
    fun `awaitNodeId should return null when node does not start in time`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.nodeId).thenReturn("test_node_id")

        assertNull(sut.awaitNodeId())
    }

    @Test
    fun `awaitNodeId should return last known id after node stops`() = test {
        val testNodeId = "test_node_id"
        whenever(lightningService.nodeId).thenReturn(testNodeId)
        startNodeForTesting()
        assertEquals(testNodeId, sut.awaitNodeId())

        whenever(lightningService.stop()).thenReturn(Unit)
        sut.stop()
        whenever(lightningService.nodeId).thenReturn(null)

        assertEquals(testNodeId, sut.awaitNodeId())
    }

    @Test
    fun `getLastKnownNodeId should return remembered id while node is not running`() = test {
        val testNodeId = "test_node_id"
        whenever(lightningService.nodeId).thenReturn(testNodeId)
        startNodeForTesting()
        assertEquals(testNodeId, sut.getNodeId())

        whenever(lightningService.stop()).thenReturn(Unit)
        sut.stop()

        assertNull(sut.getNodeId())
        assertEquals(testNodeId, sut.getLastKnownNodeId())
    }

    @Test
    fun `getLastKnownNodeId should return null after storage wipe`() = test {
        whenever(lightningService.nodeId).thenReturn("test_node_id")
        startNodeForTesting()
        assertEquals("test_node_id", sut.getNodeId())
        whenever(lightningService.stop()).thenReturn(Unit)

        assertTrue(sut.wipeStorage(0).isSuccess)
        whenever(lightningService.nodeId).thenReturn(null)

        assertNull(sut.getLastKnownNodeId())
    }

    @Test
    fun `the node id of an earlier launch is known before the node runs`() = test {
        val data = InMemoryDataStore(AppCacheData())
        launchWithNodeId("test_node_id", data)

        relaunch(data)

        assertEquals("test_node_id", sut.awaitNodeId())
        assertEquals("test_node_id", sut.getLastKnownNodeId())
        assertFalse(sut.lightningState.value.nodeLifecycleState.isRunning())
    }

    @Test
    fun `the first run of the node is awaited only on a launch after the one that saw its id`() = test {
        val data = InMemoryDataStore(AppCacheData())
        relaunch(data)
        assertFalse(sut.isBeforeFirstNodeRun())
        assertTrue(sut.isBeforeFirstNodeRun(hasAwaitedNodeId = false), "Nobody waited for the node yet")
        launchWithNodeId("test_node_id", data)
        relaunch(data)
        assertEquals("test_node_id", sut.awaitNodeId())
        assertTrue(sut.isBeforeFirstNodeRun())

        val firstRun = async { sut.awaitFirstNodeRun() }
        runCurrent()
        assertFalse(firstRun.isCompleted)
        startNodeForTesting()
        runCurrent()
        assertTrue(firstRun.isCompleted)
        assertFalse(sut.isBeforeFirstNodeRun())

        whenever(lightningService.stop()).thenReturn(Unit)
        sut.stop()
        assertFalse(sut.isBeforeFirstNodeRun())
        assertFalse(sut.isBeforeFirstNodeRun(hasAwaitedNodeId = false))
    }

    @Test
    fun `the first run of the node is still to come before the kept data is read`() = test {
        val isRead = CompletableDeferred<Unit>()
        val kept = InMemoryDataStore(knownNode)
        val data = object : DataStore<AppCacheData> by kept {
            override val data = flow {
                isRead.await()
                emitAll(kept.data)
            }
        }
        launchWhileNodeStarts(data = data)

        assertTrue(sut.isBeforeFirstNodeRun(hasAwaitedNodeId = false))
        assertFalse(sut.canPayWithSparkAlone(1_000uL), "That it has no channel isn't known yet")

        isRead.complete(Unit)
        runCurrent()
        assertTrue(sut.canPayWithSparkAlone(1_000uL))
    }

    @Test
    fun `the node's id and first run are awaited through the retry of a failed start`() = test {
        stubNodeForRestart()
        whenever(lightningService.nodeId).thenReturn("test_node_id")
        whenever(lightningService.node).thenReturn(null)
        var starts = 0
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer {
            if (++starts == 1) throw AppError("Connection failed")
            Unit
        }
        val start = async { sut.start() }
        runCurrent()
        assertFalse(sut.lightningState.value.nodeLifecycleState.canRun(), "The retry is still to come")

        val firstRun = async { sut.awaitFirstNodeRun() }
        val nodeId = async { sut.awaitNodeId() }
        runCurrent()
        assertFalse(firstRun.isCompleted, "The wait for the run ended before the retry")
        assertFalse(nodeId.isCompleted, "The wait for the id ended before the retry")
        advanceTimeBy(START_RETRY_DELAY_MS)
        runCurrent()

        assertTrue(firstRun.isCompleted)
        assertEquals("test_node_id", nodeId.await())
        assertTrue(sut.lightningState.value.nodeLifecycleState.isRunning())
        assertTrue(start.await().isSuccess)
    }

    @Test
    fun `the node's id and first run aren't awaited while the node stops with no start coming`() = test {
        startNodeForTesting()
        withHeldStop { stopped ->
            val stop = launch { sut.stop() }
            runCurrent()
            assertEquals(NodeLifecycleState.Stopping, sut.lightningState.value.nodeLifecycleState)

            val firstRun = async { sut.awaitFirstNodeRun() }
            val nodeId = async { sut.awaitNodeId() }
            runCurrent()

            assertTrue(firstRun.isCompleted)
            assertTrue(nodeId.isCompleted)
            stopped.complete(Unit)
            stop.join()
        }
    }

    @Test
    fun `a node that doesn't start in time ends the wait for its first run`() = test {
        sut.setInitNodeLifecycleState()

        val firstRun = async { sut.awaitFirstNodeRun() }
        advanceTimeBy(1.minutes)

        assertTrue(firstRun.isCompleted)
    }

    @Test
    fun `a wipe forgets the node id kept for later launches`() = test {
        val data = InMemoryDataStore(AppCacheData())
        launchWithNodeId("test_node_id", data)
        relaunch(data)
        assertEquals("test_node_id", sut.awaitNodeId())
        whenever(lightningService.stop()).thenReturn(Unit)

        assertTrue(sut.wipeStorage(0).isSuccess)

        assertNull(sut.getLastKnownNodeId())
        relaunch(data)
        assertNull(sut.awaitNodeId())
    }

    @Test
    fun `a wiped wallet's node id is gone before the wiped cache is read`() = test {
        val kept = InMemoryDataStore(AppCacheData())
        launchWithNodeId("test_node_id", kept)
        val isRead = CompletableDeferred<Unit>()
        relaunch(
            object : DataStore<AppCacheData> by kept {
                override val data = kept.data.onEach { if (it.nodeId == null) isRead.await() }
            }
        )
        assertEquals("test_node_id", sut.getLastKnownNodeId())
        whenever(lightningService.stop()).thenReturn(Unit)

        assertTrue(sut.wipeStorage(0).isSuccess)

        assertNull(sut.getLastKnownNodeId())
        assertFalse(sut.isBeforeFirstNodeRun())
    }

    @Test
    fun `a node id that is still being kept as the wallet is wiped isn't kept`() = test {
        val data = InMemoryDataStore(AppCacheData())
        val isKeeping = CompletableDeferred<Unit>()
        val isWiped = CompletableDeferred<Unit>()
        val slow = object : DataStore<AppCacheData> by data {
            override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData): AppCacheData {
                val before = data.data.first()
                if (transform(before).nodeId != before.nodeId) {
                    isKeeping.complete(Unit)
                    isWiped.await()
                }
                return data.updateData(transform)
            }
        }
        launchWithNodeId("test_node_id", slow)
        assertTrue(isKeeping.isCompleted)
        whenever(lightningService.stop()).thenReturn(Unit)

        assertTrue(sut.wipeStorage(0).isSuccess)
        isWiped.complete(Unit)
        runCurrent()

        assertNull(data.data.first().nodeId)
    }

    private suspend fun launchWithNodeId(nodeId: String, data: DataStore<AppCacheData>) {
        sut = repoWith(CacheStore(data))
        whenever(lightningService.nodeId).thenReturn(nodeId)
        startNodeForTesting()
    }

    /** The app launched again with the [data] it kept, while its node starts. */
    private fun relaunch(data: DataStore<AppCacheData>) {
        sut = repoWith(CacheStore(data))
        sut.setInitNodeLifecycleState()
    }

    @Test
    fun `lastKnownChannels should keep channels after stop`() = test {
        val channels = listOf(createChannelDetails().copy(channelId = "channel_1"))
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(channels)
        sut.syncState()
        whenever(lightningService.stop()).thenReturn(Unit)

        sut.stop()

        assertTrue(sut.lightningState.value.channels.isEmpty())
        assertEquals(channels, sut.lastKnownChannels.value)
    }

    @Test
    fun `lastKnownChannels should keep channels when synced while stopped`() = test {
        val channels = listOf(createChannelDetails().copy(channelId = "channel_1"))
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(channels)
        sut.syncState()
        whenever(lightningService.stop()).thenReturn(Unit)
        sut.stop()

        sut.syncState()

        assertEquals(channels, sut.lastKnownChannels.value)
    }

    @Test
    fun `lastKnownChannels should be empty after storage wipe`() = test {
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(listOf(createChannelDetails()))
        sut.syncState()
        assertEquals(1, sut.lastKnownChannels.value.size)
        whenever(lightningService.stop()).thenReturn(Unit)

        assertTrue(sut.wipeStorage(0).isSuccess)

        assertTrue(sut.lastKnownChannels.value.isEmpty())
    }

    @Test
    fun `awaitNodeId should return last known id when restart after stop fails`() = test {
        val testNodeId = "test_node_id"
        whenever(lightningService.nodeId).thenReturn(testNodeId)
        startNodeForTesting()
        assertEquals(testNodeId, sut.awaitNodeId())

        whenever(lightningService.stop()).thenReturn(Unit)
        sut.stop()
        whenever(lightningService.nodeId).thenReturn(null)
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()))
            .thenThrow(IllegalStateException("electrum server unreachable"))

        assertTrue(sut.start(shouldRetry = false).isFailure)
        assertIs<NodeLifecycleState.ErrorStarting>(sut.lightningState.value.nodeLifecycleState)

        assertEquals(testNodeId, sut.awaitNodeId())
        assertEquals(testNodeId, sut.getLastKnownNodeId())
    }

    @Test
    fun `getBalances should return null when node is not running`() = test {
        assertNull(sut.getBalances())
    }

    @Test
    fun `canReceive should return false when node is not running`() = test {
        assertFalse(sut.canReceive())
    }

    @Test
    fun `canReceive should return true through spark while the node starts`() = test {
        sut.setInitNodeLifecycleState()
        whenever(sparkRepo.canReceive()).thenReturn(true)

        assertTrue(sut.canReceive())
    }

    @Test
    fun `canReceive should return false when node is running but cannot receive`() = test {
        startNodeForTesting()
        whenever(lightningService.canReceive()).thenReturn(false)

        assertFalse(sut.canReceive())
    }

    @Test
    fun `canReceive should return true when node can receive`() = test {
        startNodeForTesting()
        whenever(lightningService.canReceive()).thenReturn(true)

        assertTrue(sut.canReceive())
    }

    @Test
    fun `syncState should update state with current values`() = test {
        startNodeForTesting()
        val testNodeId = "test_node_id"
        val testStatus = mock<NodeStatus>()
        val testPeers = listOf(mock<PeerDetails>())
        val testChannels = listOf(mock<ChannelDetails>())

        whenever(lightningService.nodeId).thenReturn(testNodeId)
        whenever(lightningService.status).thenReturn(testStatus)
        whenever(lightningService.peers).thenReturn(testPeers)
        whenever(lightningService.channels).thenReturn(testChannels)

        sut.syncState()

        assertEquals(testNodeId, sut.lightningState.value.nodeId)
        assertEquals(testStatus, sut.lightningState.value.nodeStatus)
        assertEquals(testPeers, sut.lightningState.value.peers)
        assertEquals(testChannels, sut.lightningState.value.channels)
    }

    @Test
    fun `canSend should return false when node is stopped`() = test {
        assertFalse(sut.canSend(1000uL))
    }

    @Test
    fun `canSend should return true when channels have sufficient capacity`() = test {
        startNodeForTesting()
        val channel = createChannelDetails().copy(
            isUsable = true,
            nextOutboundHtlcLimitMsat = 2_000_000u,
        )
        whenever(lightningService.channels).thenReturn(listOf(channel))
        sut.syncState()

        assertTrue(sut.canSend(1000uL))
    }

    @Test
    fun `canSend counts spark when no channel can pay`() = test {
        startNodeForTesting()
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)

        assertTrue(sut.canSend(1_000uL))
    }

    @Test
    fun `canSend should return false when channels have insufficient capacity`() = test {
        startNodeForTesting()
        val channel = createChannelDetails().copy(
            isUsable = true,
            nextOutboundHtlcLimitMsat = 500_000u,
        )
        whenever(lightningService.channels).thenReturn(listOf(channel))
        sut.syncState()

        assertFalse(sut.canSend(1000uL))
    }

    @Test
    fun `waitForUsableChannels refreshes received capacity on an already usable channel`() = test {
        val cached = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
            nextOutboundHtlcLimitMsat = 0u,
        )
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        val received = cached.copy(nextOutboundHtlcLimitMsat = 9_000_000u)
        whenever(lightningService.channels).thenReturn(listOf(received))
        clearInvocations(lightningService)

        sut.waitForUsableChannels()

        assertEquals(listOf(received), sut.lightningState.value.channels)
        assertTrue(sut.canSend(9_000uL))
        assertFalse(sut.canSend(9_001uL))
        verify(lightningService, never()).balances
    }

    @Test
    fun `waitForUsableChannels refreshes reduced capacity on an already usable channel`() = test {
        val cached = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
            nextOutboundHtlcLimitMsat = 9_000_000u,
        )
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        val reduced = cached.copy(nextOutboundHtlcLimitMsat = 1_000_000u)
        whenever(lightningService.channels).thenReturn(listOf(reduced))
        clearInvocations(lightningService)

        sut.waitForUsableChannels()

        assertEquals(listOf(reduced), sut.lightningState.value.channels)
        assertTrue(sut.canSend(1_000uL))
        assertFalse(sut.canSend(1_001uL))
        verify(lightningService, never()).balances
    }

    @Test
    fun `waitForUsableChannels without awaiting publishes unusable channels and returns`() = test {
        val cached = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        val unavailable = cached.copy(isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(unavailable))

        val wait = async { sut.waitForUsableChannels(awaitUsable = false) }
        runCurrent()

        assertTrue(wait.isCompleted)
        assertEquals(listOf(unavailable), sut.lightningState.value.channels)
    }

    @Test
    fun `waitForUsableChannels waits when a cached usable channel becomes unusable`() = test {
        val cached = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        val unavailable = cached.copy(isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(unavailable))
        clearInvocations(lightningService)

        val wait = async { sut.waitForUsableChannels() }
        runCurrent()

        assertFalse(wait.isCompleted)
        assertEquals(listOf(unavailable), sut.lightningState.value.channels)
        verify(lightningService, times(1)).channels
        verify(lightningService, times(1)).peers
        whenever(lightningService.channels).thenReturn(listOf(cached))
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY - 1.milliseconds)
        assertFalse(wait.isCompleted)
        verify(lightningService, times(1)).channels
        testScheduler.advanceTimeBy(1.milliseconds)
        runCurrent()
        assertTrue(wait.isCompleted)
        verify(lightningService, times(2)).channels
        verify(lightningService, never()).balances
    }

    @Test
    fun `waitForUsableChannels handles a removed channel without reading balances`() = test {
        val cached = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        whenever(lightningService.channels).thenReturn(emptyList())
        clearInvocations(lightningService)

        val wait = async { sut.waitForUsableChannels() }
        runCurrent()

        assertTrue(sut.lightningState.value.channels.isEmpty())
        assertFalse(wait.isCompleted)
        verify(lightningService, never()).balances
        testScheduler.advanceTimeBy(NO_USABLE_CHANNELS_FEEDBACK_DELAY_MS)
        runCurrent()
        assertTrue(wait.isCompleted)
        verify(lightningService, never()).balances
    }

    @Test
    fun `waitForUsableChannels rejects cached usable channels when a failed refresh races with stop`() = test {
        val cached = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        val finishStop = CompletableDeferred<Unit>()
        whenever(lightningService.stop()).doSuspendableAnswer { finishStop.await() }
        whenever(lightningService.channels).thenAnswer {
            launch(start = CoroutineStart.UNDISPATCHED) { sut.stop() }
            error("Channel read interrupted by node stop")
        }

        try {
            val wait = async { sut.waitForUsableChannels() }
            runCurrent()

            assertEquals(NodeLifecycleState.Stopping, sut.lightningState.value.nodeLifecycleState)
            assertEquals(listOf(cached), sut.lightningState.value.channels)
            assertFalse(wait.isCompleted)
            testScheduler.advanceTimeBy(NO_USABLE_CHANNELS_FEEDBACK_DELAY_MS - 1)
            assertFalse(wait.isCompleted)
            testScheduler.advanceTimeBy(1)
            runCurrent()
            assertTrue(wait.isCompleted)
        } finally {
            finishStop.complete(Unit)
        }
        runCurrent()
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `waitForUsableChannels keeps the last usable snapshot when refreshing fails`() = test {
        val cached = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
            nextOutboundHtlcLimitMsat = 9_000_000u,
        )
        whenever(lightningService.channels).thenReturn(listOf(cached))
        startNodeForTesting()
        whenever(lightningService.channels).thenThrow(IllegalStateException("read failed"))
        clearInvocations(lightningService)

        sut.waitForUsableChannels()

        assertEquals(listOf(cached), sut.lightningState.value.channels)
        assertTrue(sut.canSend(9_000uL))
        assertFalse(sut.canSend(9_001uL))
        verify(lightningService, never()).balances
    }

    @Test
    fun `each channel usable again after a start is known within a quarter of a second, without a sync`() = test {
        val reconnecting = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        val usable = reconnecting.copy(isUsable = true)
        // Still waits for its funding, which no look makes usable.
        val pending = createChannelDetails().copy(isChannelReady = false, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(reconnecting, reconnecting, pending))
        startNodeForTesting()
        runCurrent()
        clearInvocations(lightningService)

        for (channels in listOf(listOf(usable, reconnecting, pending), listOf(usable, usable, pending))) {
            val before = sut.lightningState.value.channels
            whenever(lightningService.channels).thenReturn(channels)
            testScheduler.advanceTimeBy(250.milliseconds)
            assertEquals(before, sut.lightningState.value.channels)
            runCurrent()
            assertEquals(channels, sut.lightningState.value.channels)
        }

        verify(lightningService, never()).sync()
        verify(lightningService, never()).balances
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT)
        verify(lightningService, times(2)).channels
    }

    @Test
    fun `the channels of a running node that is adopted are read, and looked at like those of a started one`() = test {
        val reconnecting = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        val usable = reconnecting.copy(isUsable = true)
        stubNodeStatus { true }
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.channels).thenReturn(listOf(reconnecting))

        sut.start()
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertEquals(listOf(reconnecting), sut.lightningState.value.channels)

        whenever(lightningService.channels).thenReturn(listOf(usable))
        testScheduler.advanceTimeBy(251.milliseconds)
        assertEquals(listOf(usable), sut.lightningState.value.channels)
    }

    @Test
    fun `the channels of a started node are looked at for fifteen seconds at most, and not once it stops`() = test {
        val reconnecting = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(reconnecting))
        startNodeForTesting()
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT)
        runCurrent()
        clearInvocations(lightningService)
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT)
        verify(lightningService, never()).channels

        sut.stop()
        startNodeForTesting()
        runCurrent()
        testScheduler.advanceTimeBy(251.milliseconds)
        clearInvocations(lightningService)
        testScheduler.advanceTimeBy(250.milliseconds)
        verify(lightningService, times(1)).channels
        sut.stop()
        clearInvocations(lightningService)
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT)
        verify(lightningService, never()).channels
    }

    @Test
    fun `a payment waiting for a channel goes on as soon as the look after the start finds it usable`() = test {
        val reconnecting = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(reconnecting))
        startNodeForTesting()
        val waiting = async { sut.waitForUsableChannels(awaitUsable = true) }
        runCurrent()
        whenever(lightningService.channels).thenReturn(listOf(reconnecting.copy(isUsable = true)))

        testScheduler.advanceTimeBy(251.milliseconds)

        assertTrue(waiting.isCompleted)
    }

    @Test
    fun `no look for usable channels goes on while a node is stopped for its graph`() = test {
        val reconnecting = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        var isStopping = false
        var reads = 0
        whenever(lightningService.channels).thenAnswer {
            if (isStopping) reads++
            listOf(reconnecting)
        }
        startNodeForTesting()
        runCurrent()
        whenever(lightningService.stop()).doSuspendableAnswer {
            isStopping = true
            delay(1.seconds)
            isStopping = false
        }

        sut.resetNetworkGraph()

        verify(lightningService).stop()
        assertEquals(0, reads)
    }

    @Test
    fun `waitForUsableChannels waits for running state before treating empty channels as absent`() = test {
        sut.setInitNodeLifecycleState()
        val channel = createChannelDetails().copy(
            isUsable = true,
            nextOutboundHtlcLimitMsat = 2_000_000u,
        )
        whenever(lightningService.channels).thenReturn(listOf(channel))

        val wait = async { sut.waitForUsableChannels() }

        assertFalse(wait.isCompleted)

        startNodeForTesting()

        assertTrue(wait.isCompleted)
        assertEquals(listOf(channel), sut.lightningState.value.channels)
    }

    @Test
    fun `waitForUsableChannels delays before returning when node cannot run`() = test {
        val wait = async { sut.waitForUsableChannels() }

        assertFalse(wait.isCompleted)

        testScheduler.advanceTimeBy(NO_USABLE_CHANNELS_FEEDBACK_DELAY_MS - 1)

        assertFalse(wait.isCompleted)

        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()

        assertTrue(wait.isCompleted)
    }

    @Test
    fun `waitForUsableChannels delays before returning when running node has no channels`() = test {
        whenever(lightningService.channels).thenReturn(emptyList())
        startNodeForTesting()

        val wait = async { sut.waitForUsableChannels() }

        assertFalse(wait.isCompleted)

        testScheduler.advanceTimeBy(NO_USABLE_CHANNELS_FEEDBACK_DELAY_MS - 1)

        assertFalse(wait.isCompleted)

        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()

        assertTrue(wait.isCompleted)
    }

    @Test
    fun `waitForUsableChannels re-reads a channel that becomes usable without a node event`() = test {
        val notUsable = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(notUsable))
        startNodeForTesting()
        assertFalse(sut.canSend(1000uL))
        val usable = notUsable.copy(isUsable = true, nextOutboundHtlcLimitMsat = 2_000_000u)
        whenever(lightningService.channels).thenReturn(listOf(usable))
        clearInvocations(lightningService)

        val wait = async { sut.waitForUsableChannels() }
        runCurrent()

        assertTrue(wait.isCompleted)
        assertTrue(sut.canSend(1000uL))
        verify(lightningService, never()).balances
    }

    @Test
    fun `waitForUsableChannels polls until a channel is usable and stops at the timeout otherwise`() = test {
        val notUsable = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(notUsable))
        startNodeForTesting()

        val wait = async { sut.waitForUsableChannels() }
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY * 3)
        assertFalse(wait.isCompleted)

        whenever(lightningService.channels).thenReturn(
            listOf(notUsable.copy(isUsable = true, nextOutboundHtlcLimitMsat = 2_000_000u)),
        )
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY)
        testScheduler.runCurrent()
        assertTrue(wait.isCompleted)

        whenever(lightningService.channels).thenReturn(listOf(notUsable))
        sut.syncState()
        val timedOut = async { sut.waitForUsableChannels() }
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT - 1.milliseconds)
        assertFalse(timedOut.isCompleted)
        testScheduler.advanceTimeBy(1.milliseconds)
        testScheduler.runCurrent()
        assertTrue(timedOut.isCompleted)
    }

    @Test
    fun `a payment the first usable channel can't make waits until the channels together can`() = test {
        publishChannels(channel(1_000u, isUsable = false), channel(5_000u, isUsable = false))
        startNodeForTesting()
        val wait = async { sut.waitForUsableChannels(amountSats = 5_500u) }
        runCurrent()

        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        testScheduler.advanceTimeBy(5.seconds)
        assertFalse(wait.isCompleted)
        assertFalse(sut.canSend(5_500u))

        publishChannels(channel(1_000u), channel(5_000u))
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY)
        runCurrent()
        assertTrue(wait.isCompleted)
        assertTrue(sut.canSend(5_500u))
    }

    @Test
    fun `the wait for the channels together doesn't begin anew with each of them`() = test {
        publishChannels(channel(1_000u, isUsable = false), channel(5_000u, isUsable = false))
        startNodeForTesting()
        val wait = async { sut.waitForUsableChannels(amountSats = 5_500u) }
        testScheduler.advanceTimeBy(10.seconds)

        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT - 10.seconds - 1.milliseconds)
        assertFalse(wait.isCompleted)
        testScheduler.advanceTimeBy(1.milliseconds)
        runCurrent()
        assertTrue(wait.isCompleted)
    }

    @Test
    fun `a payment one usable channel can make waits for no other`() = test {
        publishChannels(channel(5_000u), channel(5_000u, isUsable = false))
        startNodeForTesting()

        assertWaitsForNoChannel(amountSats = 5_000u)
    }

    @Test
    fun `a payment above all usable channels waits for none`() = test {
        publishChannels(channel(1_000u), channel(5_000u))
        startNodeForTesting()

        assertWaitsForNoChannel(amountSats = 6_001u)
    }

    @Test
    fun `a payment above all channels together doesn't wait for the ones that aren't usable`() = test {
        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        startNodeForTesting()

        assertWaitsForNoChannel(amountSats = 6_001u)
    }

    @Test
    fun `a payment Spark can make waits for no other channel`() = test {
        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        whenever(sparkRepo.canSend(5_500u)).thenReturn(true)
        startNodeForTesting()

        assertWaitsForNoChannel(amountSats = 5_500u)
    }

    @Test
    fun `a payment waits for no other channel while the phone is offline`() = test {
        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED

        assertWaitsForNoChannel(amountSats = 5_500u)
    }

    @Test
    fun `the wait for more channels ends once the phone goes offline, also with no usable channel left`() = test {
        assertEndsOnceNoChannelIsUsable { isOnline.value = ConnectivityState.DISCONNECTED }
    }

    @Test
    fun `the wait for more channels ends once Spark can pay, also with no usable channel left`() = test {
        assertEndsOnceNoChannelIsUsable { whenever(sparkRepo.canSend(5_500u)).thenReturn(true) }
    }

    @Test
    fun `the wait for a first usable channel goes on offline`() = test {
        publishChannels(channel(5_000u, isUsable = false))
        startNodeForTesting()
        isOnline.value = ConnectivityState.DISCONNECTED
        val wait = async { sut.waitForUsableChannels(amountSats = 5_000u) }

        testScheduler.advanceTimeBy(CHANNELS_USABLE_TIMEOUT - 1.milliseconds)
        assertFalse(wait.isCompleted)
        testScheduler.advanceTimeBy(1.milliseconds)
        runCurrent()
        assertTrue(wait.isCompleted)
    }

    private suspend fun TestScope.assertEndsOnceNoChannelIsUsable(change: () -> Unit) {
        publishChannels(channel(1_000u), channel(5_000u, isUsable = false))
        startNodeForTesting()
        val wait = async { sut.waitForUsableChannels(amountSats = 5_500u) }
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY)
        assertFalse(wait.isCompleted)

        publishChannels(channel(1_000u, isUsable = false), channel(5_000u, isUsable = false))
        change()
        testScheduler.advanceTimeBy(CHANNELS_USABLE_POLL_DELAY * 2)
        runCurrent()
        assertTrue(wait.isCompleted)
    }

    private fun channel(sats: ULong, isUsable: Boolean = true) = createChannelDetails().copy(
        channelId = "channel$sats",
        isChannelReady = true,
        isUsable = isUsable,
        nextOutboundHtlcLimitMsat = sats * 1_000u,
    )

    private fun publishChannels(vararg channels: ChannelDetails) {
        whenever(lightningService.channels).thenReturn(channels.toList())
    }

    private fun TestScope.assertWaitsForNoChannel(amountSats: ULong) {
        val wait = async { sut.waitForUsableChannels(amountSats = amountSats) }
        runCurrent()
        assertTrue(wait.isCompleted)
    }

    @Test
    fun `refreshChannelsAndPeers publishes the channels of a node whose start still lists its payments`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        whenever(coreService.blocktank).thenReturn(mock())
        val usable = createChannelDetails().copy(isUsable = true, nextOutboundHtlcLimitMsat = 2_000_000u)
        whenever(lightningService.channels).thenReturn(listOf(usable))
        val payments = CompletableDeferred<List<PaymentDetails>?>()
        whenever(lightningService.listPayments()).doSuspendableAnswer { payments.await() }
        val start = async { sut.start() }
        runCurrent()
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        assertFalse(sut.canSend(1_000u), "The start publishes them only after that")

        sut.refreshChannelsAndPeers()

        assertTrue(sut.canSend(1_000u))
        payments.complete(emptyList())
        assertTrue(start.await().isSuccess)
    }

    @Test
    fun `refreshChannelsAndPeers returns a failure and keeps the last channels when a read fails`() = test {
        val channel = createChannelDetails().copy(isChannelReady = true, isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(channel))
        startNodeForTesting()
        whenever(lightningService.channels).thenThrow(IllegalStateException("read failed"))

        val result = sut.refreshChannelsAndPeers()

        assertTrue(result.isFailure)
        assertEquals(listOf(channel), sut.lightningState.value.channels)
    }

    @Test
    fun `refreshChannelsAndPeers runs the callback right after publishing the channels and fails with it`() = test {
        val old = createChannelDetails().copy(isChannelReady = true, isUsable = false)
        whenever(lightningService.channels).thenReturn(listOf(old))
        startNodeForTesting()
        val recovered = old.copy(isUsable = true)
        whenever(lightningService.channels).thenReturn(listOf(recovered))
        var seen: List<ChannelDetails>? = null

        val result = sut.refreshChannelsAndPeers { seen = sut.lightningState.value.channels }

        assertTrue(result.isSuccess)
        assertEquals(listOf(recovered), seen)

        val failed = sut.refreshChannelsAndPeers { error("callback failed") }

        assertTrue(failed.isFailure)
        assertEquals(listOf(recovered), sut.lightningState.value.channels)
    }

    @Test
    fun `wipeStorage should stop node and call service wipe`() = test {
        startNodeForTesting()
        whenever(lightningService.stop()).thenReturn(Unit)

        val result = sut.wipeStorage(0)

        assertTrue(result.isSuccess)
        verify(lightningService).stop()
        verify(lightningService).wipeStorage(0)
    }

    @Test
    fun `wipeStorage holds the lifecycle lock so a start cannot rebuild the node mid-wipe`() = test {
        startNodeForTesting()
        whenever(lightningService.stop()).thenReturn(Unit)
        val release = CompletableDeferred<Unit>()
        whenever(lightningService.wipeStorage(0)).doSuspendableAnswer { release.await() }

        val wipe = launch { sut.wipeStorage(0) }
        runCurrent()
        whenever(lightningService.node).thenReturn(null)
        val start = launch { sut.start() }
        runCurrent()

        verifyBlocking(lightningService, times(1)) { start(anyOrNull(), any()) }
        release.complete(Unit)
        wipe.join()
        start.join()
        verify(lightningService).wipeStorage(0)
        verifyBlocking(lightningService, times(2)) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start is refused while a wipe is in progress`() = test {
        sut.setWiping(true)

        val result = sut.start()

        assertIs<WipeInProgressError>(result.exceptionOrNull())
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
        assertEquals(NodeLifecycleState.Stopped, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start refuses while the persisted wipe-pending flag is set`() = test {
        whenever(keychain.loadWipePending()).thenReturn("{}")

        val workerStart = sut.start(walletIndex = 0, timeout = 10.seconds, eventHandler = {})
        val serviceStart = sut.start(eventHandler = {})

        assertIs<WipeInProgressError>(workerStart.exceptionOrNull())
        assertIs<WipeInProgressError>(serviceStart.exceptionOrNull())
        verify(sparkRepo, never()).start(any())
        verifyBlocking(lightningService, never()) { setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    @Test
    fun `start refuses while the wipe-pending flag cannot be read`() = test {
        whenever(keychain.loadWipePending()).thenAnswer { throw KeychainError.FailedToLoad("WIPE_PENDING") }

        val result = sut.start(eventHandler = {})

        assertIs<WipeInProgressError>(result.exceptionOrNull())
        verifyBlocking(lightningService, never()) { start(anyOrNull(), any()) }
    }

    @Test
    fun `disconnectIdlePeers should fail when node is not running`() = test {
        val result = sut.disconnectIdlePeers()
        assertTrue(result.isFailure)
    }

    @Test
    fun `start disconnects idle peers instead of connecting to fixed peers`() = test {
        startNodeForTesting()

        verifyBlocking(lightningService) { disconnectIdlePeers() }
        verifyBlocking(lightningService, never()) { connectPeer(any()) }
    }

    @Test
    fun `disconnectPeer should fail when node is not running`() = test {
        val testPeer = PeerDetails.of("nodeId", "host", "9735")
        val result = sut.disconnectPeer(testPeer)
        assertTrue(result.isFailure)
    }

    @Test
    fun `disconnectPeer should succeed when node is running`() = test {
        startNodeForTesting()
        val testPeer = PeerDetails.of("nodeId", "host", "9735")
        whenever(lightningService.disconnectPeer(any())).thenReturn(Result.success(Unit))

        val result = sut.disconnectPeer(testPeer)
        assertTrue(result.isSuccess)
    }

    @Test
    fun `sync rethrows a cancellation without recording a sync error`() = test {
        // Offline keeps a retry loop from running, in case the cancellation is recorded as an error
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        startNodeForTesting()
        var holdSync = true
        var syncCalls = 0
        whenever(lightningService.sync()).doSuspendableAnswer {
            syncCalls++
            if (holdSync) awaitCancellation()
        }

        val job = launch { sut.sync() }
        runCurrent()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertNull(sut.lightningState.value.lastSyncError)
        assertTrue(sut.lightningState.value.isSyncHealthy)
        assertFalse(sut.lightningState.value.isSyncingWallet)

        holdSync = false
        assertEquals(Result.success(LightningRepo.SyncRun.Synced), sut.sync())
        assertEquals(2, syncCalls)
    }

    @Test
    fun `sync requested while a cancelled sync runs still runs`() = test {
        // Offline keeps the retry loop from running the requested sync instead
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        startNodeForTesting()
        var holdSync = true
        var syncCalls = 0
        whenever(lightningService.sync()).doSuspendableAnswer {
            syncCalls++
            if (holdSync) awaitCancellation()
        }
        val job = launch { sut.sync() }
        runCurrent()
        assertEquals(Result.success(LightningRepo.SyncRun.Deferred), sut.sync())

        holdSync = false
        job.cancelAndJoin()
        runCurrent()

        assertEquals(2, syncCalls)
        assertNull(sut.lightningState.value.lastSyncError)
    }

    @Test
    fun `each run of a sync counts as it begins, and as succeeded only when it did`() = test {
        // Offline keeps the retry loop from adding runs.
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        startNodeForTesting()
        val before = sut.syncRuns.value.began
        assertEquals(LightningRepo.SyncRuns(before, before), sut.syncRuns.value)
        val ends = List(2) { CompletableDeferred<Unit>() }
        var calls = 0
        whenever(lightningService.sync()).doSuspendableAnswer { ends[calls++].await() }

        val syncing = async { sut.sync() }
        runCurrent()
        assertEquals(LightningRepo.SyncRuns(before + 1, before), sut.syncRuns.value)
        // Left to the one in progress, which runs once more for it.
        sut.sync()
        assertEquals(LightningRepo.SyncRuns(before + 1, before), sut.syncRuns.value)
        ends[0].complete(Unit)
        advanceUntilIdle()
        assertEquals(LightningRepo.SyncRuns(before + 2, before + 1), sut.syncRuns.value)
        ends[1].completeExceptionally(RuntimeException("Sync failed"))
        advanceUntilIdle()

        assertTrue(syncing.await().isFailure)
        assertEquals(LightningRepo.SyncRuns(before + 2, before + 1), sut.syncRuns.value)
    }

    @Test
    fun `a sync requested as another one ends still runs`() = test {
        startNodeForTesting()
        val before = sut.syncRuns.value.began
        val end = CompletableDeferred<Unit>()
        whenever(lightningService.sync()).doSuspendableAnswer { end.await() }
        val syncing = async { sut.sync() }
        runCurrent()

        // Runs as the state says that the sync ended, which is before the next one can begin.
        var requested: LightningRepo.SyncRun? = null
        launch(Executor { it.run() }.asCoroutineDispatcher()) {
            sut.lightningState.first { !it.isSyncingWallet }
            thread { runBlocking { requested = sut.sync().getOrThrow() } }.join()
        }
        end.complete(Unit)
        syncing.await().getOrThrow()
        advanceUntilIdle()

        assertEquals(LightningRepo.SyncRun.Deferred, requested)
        assertEquals(LightningRepo.SyncRuns(before + 2, before + 2), sut.syncRuns.value)
    }

    @Test
    fun `sendOnChain should fail when node is not running`() = test {
        val result = sut.sendOnChain("address", 1000uL)
        assertTrue(result.isFailure)
    }

    @Test
    fun `sendOnChain should fail when sync is unhealthy`() = test {
        // Start node but make sync fail (isSyncHealthy = false)
        // Mock connectivity as disconnected to prevent retry loop from running indefinitely
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.sync()).thenThrow(RuntimeException("Sync failed"))
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        sut.start()

        // Sync failed during start(), so isSyncHealthy should be false

        val result = sut.sendOnChain("address", 1000uL)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SyncUnhealthyError)
    }

    @Test
    fun `sendOnChain should cache activity meta data`() = test {
        whenever(onchainSendAttemptStore.broadcastPreparedCandidate(any(), any(), any(), any()))
            .doSuspendableAnswer { (it.getArgument<suspend (suspend () -> Unit) -> OnchainSendOutcome>(3))({}) }
        val mockSettingsData = SettingsData(
            defaultTransactionSpeed = TransactionSpeed.Fast,
            coinSelectAuto = false // Disable auto coin selection to simplify the test
        )
        whenever(settingsStore.data).thenReturn(flowOf(mockSettingsData))

        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(coreService.activity).thenReturn(mock())

        whenever(
            lightningService.prepareOnchainSend(
                address = any(),
                sats = any(),
                satsPerVByte = any(),
                utxosToSpend = anyOrNull(),
                isMaxAmount = any(),
                walletIndex = any(),
                paymentDeadlineAt = anyOrNull(),
            )
        ).thenReturn(preparedOutcome(OnchainSendOutcome.Accepted("testPaymentId")))

        val attempt = OnchainSendAttempt(
            walletId = "test-wallet",
            attemptId = "attempt-1",
            requestId = null,
            orderId = null,
            address = "test_address",
            amountSats = 1000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 10uL,
            isTransfer = true,
            channelId = "test_channel_id",
            tags = emptyList(),
        )
        whenever {
            onchainSendAttemptStore.admit(
                any(), anyOrNull(), anyOrNull(), any(), any(), any(), any(), any(),
                anyOrNull(), any(), anyOrNull(), any(), anyOrNull(),
                contactPublicKey = anyOrNull(),
                paykitAttemptId = anyOrNull(),
            )
        }
            .thenReturn(attempt)
        whenever { onchainSendAttemptStore.recordOutcome(any(), any(), any()) }
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = "testPaymentId"))

        startNodeForTesting()

        // Create a spy to mock the getFeeRateForSpeed method
        val spySut = spy(sut)
        doReturn(Result.success(10uL)).whenever(spySut).getFeeRateForSpeed(any(), anyOrNull())

        val result = spySut.sendOnChain(
            address = "test_address",
            sats = 1000uL,
            speed = TransactionSpeed.Fast,
            utxosToSpend = null,
            feeRates = null,
            isTransfer = true,
            channelId = "test_channel_id"
        )

        // Verify the result is successful
        assertTrue(result.isSuccess)
        assertEquals(OnchainSendOutcome.Accepted("testPaymentId"), result.getOrNull())

        // Verify pre-activity metadata was saved
        verifyBlocking(preActivityMetadataRepo) {
            addPreActivityMetadata(any())
        }

        whenever { onchainSendAttemptStore.recordOutcome(any(), any(), any()) }
            .thenThrow(IllegalStateException("encrypted attempt write failed"))
        val acceptedDespiteStorageFailure = spySut.sendOnChain(
            address = "test_address",
            sats = 1000uL,
            speed = TransactionSpeed.Fast,
            isTransfer = true,
            channelId = "test_channel_id",
        )
        assertIs<OnchainSendPendingError>(acceptedDespiteStorageFailure.exceptionOrNull())
    }

    @Test
    fun `preparation errors release an admitted send without dispatch`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        var sendError: Throwable = NodeException.InvalidAddress("invalid address")
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .doSuspendableAnswer { throw sendError }
        assertTrue(repo.sendOnChain("address", 1_000uL).exceptionOrNull() is OnchainSendNotDispatchedError)
        verify(onchainSendAttemptStore).releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)

        sendError = LdkError(NodeException.PersistenceFailed("workflow storage failure"))
        assertTrue(repo.sendOnChain("address", 1_000uL).exceptionOrNull() is OnchainSendNotDispatchedError)
        verify(onchainSendAttemptStore, times(2)).releaseBeforeDispatch(any(), any())
    }

    @Test
    fun `preparation cancellation releases empty admitted guard without dispatch`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .thenThrow(CancellationException("screen closed"))
        assertFailsWith<CancellationException> { repo.sendOnChain("address", 1_000uL) }
        verify(onchainSendAttemptStore).releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
    }

    @Test
    fun `onPrepared gets the txid before broadcast, and its failure releases the send undispatched`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        val txid = "ab".repeat(32)
        val events = mutableListOf<String>()
        var releases = 0
        fun prepared() = PreparedOnchainSend(
            OnchainPreparedReceipt(txid, listOf(OnchainSendInput("11".repeat(32), 0u)), "address", 1_000uL),
            discard = { releases++ },
        ) {
            events += "broadcast"
            it()
            OnchainSendOutcome.Accepted(txid)
        }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared(), prepared())
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = txid))

        assertTrue(repo.sendOnChain("address", 1_000uL, onPrepared = { events += "prepared $it" }).isSuccess)
        assertEquals(listOf("prepared $txid", "broadcast"), events)

        val error = repo.sendOnChain("address", 1_000uL, onPrepared = { throw IllegalStateException("not saved") })
            .exceptionOrNull()

        assertIs<OnchainSendNotDispatchedError>(error)
        assertEquals(1, releases)
        assertEquals(1, events.count { it == "broadcast" })
        verify(onchainSendAttemptStore).releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `accepted callback workflow error cannot turn a paid send into retry`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        val txid = "ab".repeat(32)
        val accepted = OnchainSendOutcome.Accepted(txid)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        ).thenReturn(preparedOutcome(accepted))
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = txid))
        val result = repo.sendOnChain("address", 1_000uL, onBroadcast = {
            throw NodeException.PersistenceFailed("callback storage failure")
        })
        assertEquals(accepted, result.getOrThrow())
        verify(onchainSendAttemptStore, never()).releaseBeforeDispatch(any(), any())
    }

    @Test
    fun `direct send fallback cannot use a later attempt winner`() = test {
        assertDirectSendFallbackIdentity(pendingSendAttempt().copy(attemptId = "later-attempt"), false)
    }

    @Test
    fun `direct send fallback cannot use another wallet winner`() = test {
        assertDirectSendFallbackIdentity(pendingSendAttempt().copy(walletId = "another-wallet"), false)
    }

    @Test
    fun `direct send fallback retains its exact observed winner`() = test {
        assertDirectSendFallbackIdentity(pendingSendAttempt(), true)
    }

    private suspend fun assertDirectSendFallbackIdentity(winnerIdentity: OnchainSendAttempt, matches: Boolean) {
        val original = pendingSendAttempt()
        val repo = prepareGuardedSend(original)
        val originalTxid = "ab".repeat(32)
        val winnerTxid = "cd".repeat(32)
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(preparedOutcome(OnchainSendOutcome.Unknown(originalTxid)))
        whenever(onchainSendAttemptStore.current()).thenReturn(null).thenReturn(
            winnerIdentity.copy(evidence = OnchainSendEvidence.Observed, txid = winnerTxid),
        )
        whenever(onchainSendAttemptStore.currentDurable()).thenReturn(
            winnerIdentity.copy(evidence = OnchainSendEvidence.Observed, txid = winnerTxid),
        )
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenThrow(IllegalStateException("original outcome raced with durable observation"))
        val broadcasts = mutableListOf<String>()
        val result = repo.sendOnChain("address", 1_000uL, isTransfer = true, onBroadcast = { broadcasts += it })
        if (matches) {
            assertEquals(OnchainSendOutcome.Accepted(winnerTxid), result.getOrThrow())
            assertEquals(listOf(winnerTxid), broadcasts)
        } else {
            assertIs<OnchainSendPendingError>(result.exceptionOrNull())
            assertTrue(broadcasts.isEmpty())
        }
    }

    @Test
    fun `pre-marker failure is not dispatched after exact unsent guard cleanup`() = test {
        val txid = "ab".repeat(32)
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var saved: String? = null
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer { saved = it.getArgument(1) }
        whenever(keychain.delete(key, 0)).doSuspendableAnswer {
            saved = null
            Unit
        }
        val store = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, kotlin.time.Clock.System)
        sut = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients,
            urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        whenever(coreService.activity).thenReturn(mock())
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(txid, listOf(OnchainSendInput("11".repeat(32), 0u)), "address", 1_000uL),
        ) { throw to.bitkit.utils.ServiceError.NodeNotSetup() }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
        startNodeForTesting()
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }
        val error = repo.sendOnChain("address", 1_000uL).exceptionOrNull()
        assertNull(store.current())
        assertIs<OnchainSendNotDispatchedError>(error)
    }

    @Test
    fun `accepted Max result carries recorded prepared recipient amount`() = test {
        val original = pendingSendAttempt().copy(isMaxAmount = true)
        val repo = prepareGuardedSend(original)
        val txid = "ab".repeat(32)
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(txid, listOf(OnchainSendInput("11".repeat(32), 0u)), "address", 900uL),
        ) { beforeDispatch ->
            beforeDispatch()
            OnchainSendOutcome.Accepted(txid)
        }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(original.copy(amountSats = 900uL, evidence = OnchainSendEvidence.Accepted, txid = txid))
        val result = repo.sendOnChain("address", 1_000uL, isMaxAmount = true).getOrThrow()
        assertEquals(OnchainSendOutcome.Accepted(txid, 900uL), result)
    }

    @Test
    fun `a send that grew after approval is refused before broadcast`() = test {
        val txid = "ab".repeat(32)
        // The approved quote: 99_000 reaches the address for a 500 sat mining fee.
        val cases = listOf<Triple<ULong, ULong?, Boolean>>(
            Triple(99_000uL, 500uL, true),
            Triple(99_000uL, 400uL, true),
            Triple(99_500uL, 500uL, false),
            Triple(98_500uL, 500uL, false),
            Triple(99_000uL, 501uL, false),
            Triple(99_000uL, null, false),
        )
        for ((amount, fee, valid) in cases) {
            val original = pendingSendAttempt().copy(amountSats = 99_000uL, isMaxAmount = true, isTransfer = true)
            val repo = prepareGuardedSend(original)
            var broadcasts = 0
            val prepared = PreparedOnchainSend(
                OnchainPreparedReceipt(
                    txid = txid,
                    inputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
                    address = "address",
                    amountSats = amount,
                    miningFeeSats = fee,
                ),
            ) { beforeDispatch ->
                beforeDispatch()
                broadcasts++
                OnchainSendOutcome.Accepted(txid)
            }
            whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
                .thenReturn(prepared)
            whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
                .thenReturn(original.copy(amountSats = amount, evidence = OnchainSendEvidence.Accepted, txid = txid))

            val result = repo.sendOnChain(
                "address",
                99_000uL,
                isTransfer = true,
                isMaxAmount = true,
                approvedMiningFeeSats = 500uL,
            )

            if (valid) {
                assertTrue(result.isSuccess, "The approved send must still go out: $amount, $fee")
                assertEquals(1, broadcasts)
            } else {
                val error = assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull(), "Sent $amount for $fee")
                val changed = assertIs<OnchainSendChangedError>(error.cause)
                assertEquals(fee, changed.preparedFeeSats, "Sent $amount for $fee")
                assertEquals(0, broadcasts)
            }
        }
    }

    @Test
    fun `a prepared fee above the approved one is not broadcast before it is approved again`() = test {
        val txid = "ab".repeat(32)
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        stubFeeReviewPreparation(txid, feeSats = 212uL) { broadcasts++ }
        val approval = CompletableDeferred<Unit>()
        val reviewed = mutableListOf<OnchainPreparedReceipt>()

        val send = async {
            repo.sendOnChain(
                "address",
                1_000uL,
                approvedMiningFeeSats = 203uL,
                reviewHigherFee = {
                    reviewed += it
                    approval.await()
                },
            )
        }

        assertEquals(0, broadcasts)
        assertFalse(send.isCompleted)
        assertEquals(listOf<ULong?>(212uL), reviewed.map { it.miningFeeSats })
        assertEquals(1_000uL, reviewed.single().amountSats)
        // The attempt owner is held without a candidate, so no other send starts and nothing can be recovered.
        val held = assertNotNull(store.current())
        assertTrue(held.candidateTxids.isEmpty() && !held.initialDispatchAttempted)

        approval.complete(Unit)

        assertEquals(OnchainSendOutcome.Accepted(txid), send.await().getOrThrow())
        assertEquals(1, broadcasts)
        val sent = assertNotNull(store.current())
        assertEquals(listOf(txid), sent.candidateTxids)
        assertEquals(mapOf(txid to 212uL), sent.candidateMiningFees)
        assertEquals(OnchainSendEvidence.Accepted, sent.evidence)
        verify(lightningService, times(1))
            .prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
    }

    @Test
    fun `cancelling the review of a higher prepared fee sends nothing and releases the attempt`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        stubFeeReviewPreparation("ab".repeat(32), feeSats = 212uL) { broadcasts++ }
        val cancelled = AppError("cancelled")

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            approvedMiningFeeSats = 203uL,
            reviewHigherFee = { throw cancelled },
        )

        val error = assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(cancelled, error.cause)
        assertEquals(0, broadcasts)
        assertNull(store.current())

        // The released owner blocks no later send.
        stubFeeReviewPreparation("cd".repeat(32), feeSats = 203uL) { broadcasts++ }
        assertTrue(repo.sendOnChain("address", 1_000uL, approvedMiningFeeSats = 203uL).isSuccess)
        assertEquals(1, broadcasts)
    }

    @Test
    fun `a request's cancelled higher fee review leaves no guard, as v0_2 keeps no v0_1 proof`() = test {
        val (repo, store) = feeReviewRepo()
        val requestId = PaykitPaymentRequestId("request", "payer")
        var broadcasts = 0
        stubFeeReviewPreparation("ab".repeat(32), feeSats = 212uL) { broadcasts++ }
        val reviewed = mutableListOf<OnchainSendAttempt?>()

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            requestId = requestId,
            payerIdentity = "payer-identity",
            approvedMiningFeeSats = 203uL,
            reviewHigherFee = {
                reviewed += store.current()
                throw AppError("cancelled")
            },
        )

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(0, broadcasts)
        assertTrue(reviewed.single()?.preparationPending == true)
        // Never dispatched, and no v0.1 proof waits on it, so nothing blocks the next send.
        assertNull(store.current())
    }

    @Test
    fun `a request's higher prepared fee is sent once after renewed approval`() = test {
        val txid = "ab".repeat(32)
        val (repo, store) = feeReviewRepo()
        val requestId = PaykitPaymentRequestId("request", "payer")
        var broadcasts = 0
        stubFeeReviewPreparation(txid, feeSats = 212uL) { broadcasts++ }

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            requestId = requestId,
            payerIdentity = "payer-identity",
            approvedMiningFeeSats = 203uL,
            reviewHigherFee = { assertEquals(0, broadcasts) },
        )

        assertEquals(OnchainSendOutcome.Accepted(txid), result.getOrThrow())
        assertEquals(1, broadcasts)
        val sent = assertNotNull(store.current())
        assertEquals(requestId, sent.requestId)
        assertEquals(mapOf(txid to 212uL), sent.candidateMiningFees)
        assertFalse(sent.preparationPending)
    }

    @Test
    fun `a node stopping during the review of a higher prepared fee releases the send unsent`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var releases = 0
        var reviewEnded = false
        val prepared = feeReviewPrepared(discard = { releases++ }) { broadcasts++ }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)

        val send = async {
            repo.sendOnChain(
                "address",
                1_000uL,
                approvedMiningFeeSats = 203uL,
                reviewHigherFee = {
                    try {
                        awaitCancellation()
                    } finally {
                        reviewEnded = true
                    }
                },
            )
        }
        assertFalse(send.isCompleted)
        repo.stop()

        val error = assertIs<OnchainSendNotDispatchedError>(send.await().exceptionOrNull())
        assertIs<OnchainSendReviewInterruptedError>(error.cause)
        assertTrue(reviewEnded)
        assertEquals(1, releases)
        assertFalse(prepared.isUsable)
        assertEquals(0, broadcasts)
        assertNull(store.current())
        inOrder(lightningService) {
            verify(lightningService).prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
            verify(lightningService).stop()
        }
    }

    @Test
    fun `a review that ends without approval releases the prepared send at once`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var releases = 0
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(feeReviewPrepared(discard = { releases++ }) { broadcasts++ })

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            approvedMiningFeeSats = 203uL,
            reviewHigherFee = { throw AppError("cancelled") },
        )

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(1, releases)
        assertEquals(0, broadcasts)
        assertNull(store.current())
        // The node stopping later finds nothing left to release.
        repo.stop()
        assertEquals(1, releases)
    }

    @Test
    fun `a payment refused once its send is prepared is released unsent`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var rechecks = 0
        var releases = 0
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(feeReviewPrepared(discard = { releases++ }) { broadcasts++ })

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            recheckBeforeSubmission = {
                rechecks++
                throw AppError("blocked")
            },
        )

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(1, rechecks)
        assertEquals(0, broadcasts)
        assertEquals(1, releases)
        assertNull(store.current())
    }

    @Test
    fun `a payment refused while its broadcast is queued is released unsent`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var releases = 0
        var isPayable = true
        val prepared = feeReviewPrepared(discard = { releases++ }, whileQueued = { isPayable = false }) { broadcasts++ }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            recheckBeforeSubmission = { if (!isPayable) throw AppError("request ended") },
        )

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(0, broadcasts)
        assertEquals(1, releases)
        assertNull(store.current(), "It holds back no later payment")
    }

    @Test
    fun `a payment is asked for a last time right before its broadcast, once its receipt is kept`() = test {
        for (isKept in listOf(true, false)) {
            val (repo, _) = feeReviewRepo()
            val steps = mutableListOf<String>()
            whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
                .thenReturn(feeReviewPrepared { steps += "broadcast" })

            val result = repo.sendOnChain(
                "address",
                1_000uL,
                recheckBeforeSubmission = { steps += "recheck" },
                onPrepared = {
                    steps += "prepared"
                    if (!isKept) {
                        doSuspendableAnswer { throw AppError("disk") }
                            .whenever(keychain).upsertString(any(), any(), any())
                    }
                },
            )

            assertEquals(isKept, result.isSuccess)
            if (!isKept) assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
            val sent = listOf("recheck", "broadcast").takeIf { isKept }.orEmpty()
            assertEquals(listOf("recheck", "prepared") + sent, steps)
        }
    }

    @Test
    fun `an approved review keeps the prepared send for its broadcast`() = test {
        val (repo, _) = feeReviewRepo()
        var releases = 0
        var releasesAtBroadcast = -1
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(feeReviewPrepared(discard = { releases++ }) { releasesAtBroadcast = releases })

        val result = repo.sendOnChain("address", 1_000uL, approvedMiningFeeSats = 203uL, reviewHigherFee = {})

        assertTrue(result.isSuccess)
        assertEquals(0, releasesAtBroadcast)
        assertEquals(0, releases)
    }

    @Test
    fun `a request approved on a replaced node is refused before its candidate is saved`() = test {
        val (repo, store) = feeReviewRepo()
        val requestId = PaykitPaymentRequestId("request", "payer")
        var broadcasts = 0
        var isCurrent = true
        val prepared = feeReviewPrepared(isCurrent = { isCurrent }) { broadcasts++ }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)

        val result = repo.sendOnChain(
            "address",
            1_000uL,
            requestId = requestId,
            payerIdentity = "payer-identity",
            approvedMiningFeeSats = 203uL,
            reviewHigherFee = { isCurrent = false },
        )

        // Never dispatched and never saved, so it is not reported as a pending payment.
        val error = assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertIs<OnchainSendReviewInterruptedError>(error.cause)
        assertEquals(0, broadcasts)
        assertNull(store.current())
    }

    private fun feeReviewPrepared(
        isCurrent: () -> Boolean = { true },
        discard: () -> Unit = {},
        whileQueued: () -> Unit = {},
        onBroadcast: () -> Unit,
    ): PreparedOnchainSend {
        val txid = "ab".repeat(32)
        return PreparedOnchainSend(
            OnchainPreparedReceipt(
                txid = txid,
                inputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = 212uL,
            ),
            isCurrent = isCurrent,
            discard = discard,
        ) { beforeDispatch ->
            whileQueued()
            runSuspendCatching { beforeDispatch() }.getOrElse { throw PreparedOnchainSendRefused(it) }
            onBroadcast()
            OnchainSendOutcome.Accepted(txid)
        }
    }

    @Test
    fun `a review that outlives the payment deadline sends nothing and releases the attempt`() = test {
        val (repo, store) = feeReviewRepo()
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(
                txid = "ab".repeat(32),
                inputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = 212uL,
            ),
        ) { throw to.bitkit.utils.ServiceError.PaymentDeadlineExpired() }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)

        val result = repo.sendOnChain("address", 1_000uL, approvedMiningFeeSats = 203uL, reviewHigherFee = {})

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertNull(store.current())
    }

    @Test
    fun `an equal or lower prepared fee sends without another review`() = test {
        for (feeSats in listOf(203uL, 190uL)) {
            val txid = "ab".repeat(32)
            val (repo, _) = feeReviewRepo()
            var broadcasts = 0
            var reviews = 0
            stubFeeReviewPreparation(txid, feeSats) { broadcasts++ }

            val result = repo.sendOnChain(
                "address",
                1_000uL,
                approvedMiningFeeSats = 203uL,
                reviewHigherFee = { reviews++ },
            )

            assertEquals(OnchainSendOutcome.Accepted(txid), result.getOrThrow())
            assertEquals(1, broadcasts, "Fee $feeSats")
            assertEquals(0, reviews, "Fee $feeSats")
        }
    }

    private suspend fun stubFeeReviewPreparation(txid: String, feeSats: ULong, onBroadcast: () -> Unit) {
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(
                txid = txid,
                inputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = feeSats,
            ),
        ) { beforeDispatch ->
            beforeDispatch()
            onBroadcast()
            OnchainSendOutcome.Accepted(txid)
        }
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
    }

    @Test
    fun `payment that may still confirm keeps its guard`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend()
        saveSend(attempt)
        stubReleaseWallet(neverReached = false)

        val result = repo.releaseEndedOnchainSend(attempt, approveRelease = {})

        assertEquals(false, assertIs<OnchainSendAbandonRefusedError>(result.exceptionOrNull()).requestOpen)
        assertEquals(attempt, store.current())
        assertEquals(0, releasesPrepared)
        assertEquals(0, releasesBroadcast)
    }

    @Test
    fun `a cancel broken off at its fee leaves the payment as it was`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend()
        saveSend(attempt)
        stubReleaseWallet()

        assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = { error("declined") }).isFailure)

        assertEquals(attempt, store.current(), "It can still be sent again")
        assertEquals(1, releasesPrepared)
        assertEquals(1, releasesDropped)
        assertEquals(0, releasesBroadcast)
    }

    @Test
    fun `a node that stops while a cancel waits for its fee leaves the payment as it was`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend()
        saveSend(attempt)
        stubReleaseWallet()

        val asked = CompletableDeferred<Unit>()
        val release = async {
            repo.releaseEndedOnchainSend(
                attempt,
                approveRelease = {
                    asked.complete(Unit)
                    awaitCancellation()
                },
            )
        }
        asked.await()
        repo.stop()

        assertIs<OnchainSendReviewInterruptedError>(release.await().exceptionOrNull())
        assertEquals(attempt, store.current(), "Neither an approval nor a release is saved")
        assertEquals(1, releasesPrepared)
        assertEquals(1, releasesDropped)
        assertEquals(0, releasesBroadcast)
    }

    @Test
    fun `backing out of a cancel keeps the retry, and an approved one ends it also after a restart`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend()
            .copy(requestId = null, payerIdentity = null, address = "address", paykitAttemptId = "payment")
        val requests = undecidedPaykitPayment("payment")
        var retries = 0
        suspend fun sendAgain(from: LightningRepo, txid: String): Result<OnchainSendOutcome> {
            val refused = preparedOutcome(OnchainSendOutcome.Rejected(txid, "refused")).receipt
            whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
                .thenReturn(
                    PreparedOnchainSend(refused) { beforeDispatch ->
                        beforeDispatch()
                        retries++
                        OnchainSendOutcome.Rejected(txid, "refused")
                    },
                )
            val retry = PaykitSavingsRetry(requests, mock(), from, Clock.System)
            return from.retryOriginalOnchainSend(attempt.attemptId, attempt.walletId, 2uL) { retry.authorize(it) }
        }
        saveSend(attempt)
        stubReleaseWallet(outcome = { OnchainSendOutcome.Unknown(it) })

        val backedOut =
            repo.releaseEndedOnchainSend(attempt, approveRelease = { error("declined") }, notePaykitRelease = {})
        assertTrue(backedOut.isFailure)
        assertEquals(attempt, store.current())
        assertTrue(sendAgain(repo, "cd".repeat(32)).isSuccess)
        assertEquals(1, retries)

        val refused = assertNotNull(store.current())
        assertTrue(repo.releaseEndedOnchainSend(refused, approveRelease = {}, notePaykitRelease = {}).isFailure)
        val approved = assertNotNull(store.current())
        assertEquals(RELEASE_TXID, approved.releaseTxid)

        val (restarted, reopened) = feeReviewRepo()
        saveSend(approved)
        assertIs<OnchainSendBlockedError>(sendAgain(restarted, "de".repeat(32)).exceptionOrNull())
        assertEquals(1, retries)
        assertEquals(approved, reopened.current(), "The cancel can still be finished")
        assertEquals(1, releasesBroadcast)
    }

    private fun undecidedPaykitPayment(attemptId: String): PaykitWalletRequests {
        val file = File(exitStorage.root, "method-journal.json")
        val journal = PaykitMethodJournal(
            PaykitJsonFile(file, ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() },
        )
        journal.begin(
            PaykitMethodAttempt(
                attemptId = attemptId,
                endpoint = "endpoint",
                payload = "address",
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.ONCHAIN,
                createdAtMs = 0L,
            ),
        )
        return mock { on { this.journal } doReturn journal }
    }

    @Test
    fun `refused Blocktank funding is released`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend().copy(
            requestId = null,
            payerIdentity = null,
            isTransfer = true,
            orderId = "order-1",
        )
        saveSend(attempt)
        stubReleaseWallet()

        assertTrue(repo.onchainSendHasEnded(attempt))

        assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = {}).isSuccess)
        assertEquals(1, releasesBroadcast)
        assertNull(store.current())
    }

    @Test
    fun `savings send the Spark exit no longer needs is released`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = exitFundingSend()
        val cancelled = SparkExitEarlierAddress(
            EXIT_FUNDING_ADDRESS,
            "m/0",
            SparkExitEarlierAddress.Kind.CANCELLED_FUNDING,
            atMillis = 0L,
        )
        val exits = listOf(
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32)) to emptyList(),
            exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32)) to emptyList(),
            exitRecord(SparkExitRecord.Phase.Failed("cancelled")) to emptyList(),
            null to listOf(cancelled),
            // Funded by another wallet while this send's txid stayed behind as the exit's own payment.
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32))
                .copy(fundingPaymentTxid = requireNotNull(attempt.txid)) to emptyList(),
        )
        stubReleaseWallet()
        for ((record, earlier) in exits) {
            storeExit(record, earlier)
            saveSend(attempt)
            releasesBroadcast = 0

            assertTrue(repo.onchainSendHasEnded(attempt))
            assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
            assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = {}).isSuccess)
            assertEquals(1, releasesBroadcast)
            assertNull(store.current())
        }
    }

    @Test
    fun `savings send to an ended exit a new exit replaced is released`() = test {
        val (repo, _) = feeReviewRepo()
        val attempt = exitFundingSend()
        val ended = exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32))
        val at = 0L
        assertNull(SparkExitEarlierAddress.endedExit(ended, null, LdkNetwork.REGTEST, at))
        assertNull(SparkExitEarlierAddress.endedExit(ended, "bcrt1qordinary", LdkNetwork.REGTEST, at))
        assertNull(
            SparkExitEarlierAddress.endedExit(
                exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)),
                EXIT_FUNDING_ADDRESS,
                LdkNetwork.REGTEST,
                at,
            ),
        )
        val kept = assertNotNull(
            SparkExitEarlierAddress.endedExit(ended, EXIT_FUNDING_ADDRESS, LdkNetwork.REGTEST, at)
        )
        val next = exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(
            funding = listOf(SparkExitRecord.Funding(index = 1u, address = "bcrt1qnextexit", pubkey = "02")),
        )
        storeExit(next, listOf(kept))

        assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
        assertTrue(repo.onchainSendHasEnded(attempt), "Released, not retried to the old address")
    }

    @Test
    fun `savings send the Spark exit still needs or adopted is kept`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = exitFundingSend()
        val sent = requireNotNull(attempt.txid)
        val topUp = exitRecord(SparkExitRecord.Phase.NeedsFunding(9_000uL), fundingTxid = "f1".repeat(32))
        val exits = listOf(
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = sent),
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = sent),
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)),
            topUp,
            null,
        )
        stubReleaseWallet()
        saveSend(attempt)
        for (record in exits) {
            // The last case is an exit that cannot be read.
            if (record == null) storeUnreadableExit() else storeExit(record)

            assertFalse(repo.onchainSendHasEnded(attempt))
            assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
            val result = repo.releaseEndedOnchainSend(attempt, approveRelease = {})
            assertEquals(true, assertIs<OnchainSendAbandonRefusedError>(result.exceptionOrNull()).requestOpen)
            assertEquals(attempt, store.current())
        }
        storeExit(exitRecord(SparkExitRecord.Phase.Running, fundingTxid = sent))
        assertFalse(repo.onchainSendHasEnded(attempt.copy(releaseApproved = true)))
        storeExit(
            exitRecord(SparkExitRecord.Phase.Failed("cancelled")).copy(
                leftover = listOf(SparkExitRecord.Leftover(sent, 0u, 5_000uL)),
            ),
        )
        assertFalse(repo.onchainSendHasEnded(attempt.copy(releaseApproved = true)), "It landed as leftover")
        assertEquals(0, releasesPrepared)
    }

    @Test
    fun `approved release of a Spark exit funding stays owned after the exit is gone`() = test {
        val (repo, _) = feeReviewRepo()
        val attempt = exitFundingSend().copy(releaseApproved = true)
        storeExit(null)

        assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending must finish the release, never retry it")
        assertTrue(repo.onchainSendHasEnded(attempt))
        val gone = SparkExitFundingRelease.Exit(null, emptyList())
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, gone, emptyList()), "Never paid again")
    }

    @Test
    fun `ordinary savings send is never released without a Spark exit`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = exitFundingSend().copy(address = "bcrt1qordinary")
        saveSend(attempt)
        storeExit(exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32)))
        stubReleaseWallet()

        assertTrue(attempt.canBeAbandoned)
        assertFalse(repo.onchainSendHasEnded(attempt))
        assertFalse(repo.isSparkExitFunding(attempt))
        val result = repo.releaseEndedOnchainSend(attempt, approveRelease = {})
        assertEquals(true, assertIs<OnchainSendAbandonRefusedError>(result.exceptionOrNull()).requestOpen)
        assertEquals(attempt, store.current())
    }

    @Test
    fun `approved release of a request payment finishes`() = test {
        val (repo, store) = feeReviewRepo()
        val approved = unconfirmedSend().copy(releaseApproved = true)
        saveSend(approved)
        stubReleaseWallet()

        assertTrue(repo.onchainSendHasEnded(approved))
        assertTrue(repo.releaseEndedOnchainSend(approved, approveRelease = {}).isSuccess)
        assertNull(store.current())
    }

    @Test
    fun `a release never goes to an address a contact holds`() = test {
        assertEquals(GivenAddressFixture.PAST_GIVEN, releasedTo(saveError = null))
    }

    @Test
    fun `a release still goes out when the reservations can't be saved`() = test {
        val address = releasedTo(saveError = IOException("disk full"))

        // The node's next address after the one that was found but not reserved.
        assertEquals("bcrt1q7", address)
        assertEquals(1, releasesBroadcast)
    }

    // Releases a stuck send from a node whose next address a contact holds, and tells where its coins went.
    private suspend fun releasedTo(saveError: Throwable?): String {
        val (repo, store) = feeReviewRepo()
        val given = GivenAddressFixture(testDispatcher, repo, saveError)
        addressReservationRepo = given.reservations
        whenever(lightningService.newAddress()).doSuspendableAnswer { given.nextAddress().address }
        whenever(lightningService.newAddressInfoForType(any())).doSuspendableAnswer { given.nextAddress() }
        whenever(lightningService.revealReceiveAddresses(any(), any())).doSuspendableAnswer {
            given.revealTo(it.getArgument(0))
        }
        startNodeForTesting()
        val attempt = unconfirmedSend()
        saveSend(attempt)
        stubReleaseWallet()

        repo.releaseEndedOnchainSend(attempt, approveRelease = {}).getOrThrow()

        assertNull(store.current())
        val address = argumentCaptor<String>()
        verify(lightningService).prepareRelease(any(), address.capture())
        return address.firstValue
    }

    @Test
    fun `rejected or unknown release keeps the guard until the wallet sees it`() = test {
        val (repo, store) = feeReviewRepo()
        val outcomes = listOf<(String) -> OnchainSendOutcome>(
            { OnchainSendOutcome.Rejected(it, "conflict") },
            { OnchainSendOutcome.Unknown(it) },
        )
        for (outcome in outcomes) {
            val attempt = unconfirmedSend()
            saveSend(attempt)
            stubReleaseWallet(outcome = outcome)
            whenever(lightningService.walletKnowsTransaction(RELEASE_TXID)).thenReturn(false)
            releasesPrepared = 0

            assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = {}).isFailure)
            val pending = attempt.copy(releaseApproved = true, releaseTxid = RELEASE_TXID)
            assertEquals(pending, store.current())

            // Once a sync puts the release in the wallet, a later cancel finishes without another release.
            whenever(lightningService.walletKnowsTransaction(RELEASE_TXID)).thenReturn(true)
            assertTrue(repo.releaseEndedOnchainSend(pending, approveRelease = {}).isSuccess)
            assertEquals(1, releasesPrepared)
            assertNull(store.current())
        }
    }

    @Test
    fun `a coin already spent elsewhere finishes the cancel without another release`() = test {
        val (repo, store) = feeReviewRepo()
        val attempt = unconfirmedSend().copy(restoredFromBackup = true)
        saveSend(attempt)
        stubReleaseWallet(spentElsewhere = true)

        assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = {}).isSuccess)
        assertEquals(0, releasesPrepared)
        assertNull(store.current())
    }

    @Test
    fun `a cancel cut short on the spent-elsewhere path can still finish`() = test {
        var crash = true
        val (repo, store) = feeReviewRepo(
            beforeDelete = {
                if (crash) {
                    crash = false
                    error("Crashed before the attempt was deleted")
                }
            },
        )
        val attempt = unconfirmedSend()
        saveSend(attempt)
        stubReleaseWallet(spentElsewhere = true)
        assertTrue(repo.onchainSendHasEnded(attempt))

        assertTrue(repo.releaseEndedOnchainSend(attempt, approveRelease = {}).isFailure)
        val stored = assertNotNull(store.current())
        assertTrue(stored.releaseApproved)

        val retry = repo.releaseEndedOnchainSend(stored, approveRelease = {})
        assertTrue(retry.isSuccess, "The next cancel must finish, but failed with '${retry.exceptionOrNull()}'")
        assertNull(store.current())
    }

    private suspend fun saveSend(attempt: OnchainSendAttempt) {
        keychain.upsertString(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name, Json.encodeToString(attempt), 0)
    }

    /** A wallet that can release the saved send, counting the releases it prepares and broadcasts. */
    private suspend fun stubReleaseWallet(
        neverReached: Boolean = true,
        spentElsewhere: Boolean = false,
        outcome: (String) -> OnchainSendOutcome = { OnchainSendOutcome.Accepted(it) },
    ) {
        whenever(lightningService.walletKnowsNoCandidate(any())).thenReturn(neverReached)
        whenever(lightningService.originalCoinSpentElsewhere(any())).thenReturn(spentElsewhere)
        whenever(lightningService.prepareRelease(any(), any())).doSuspendableAnswer {
            val attempt = it.getArgument<OnchainSendAttempt>(0)
            releasesPrepared++
            PreparedOnchainSend(
                OnchainPreparedReceipt(
                    txid = RELEASE_TXID,
                    inputs = attempt.originalInputs.orEmpty(),
                    address = "bcrt1qrelease",
                    amountSats = 500uL,
                    miningFeeSats = attempt.highestCandidateFee + 1uL,
                ),
                discard = { releasesDropped++ },
            ) { beforeDispatch ->
                beforeDispatch()
                releasesBroadcast++
                outcome(RELEASE_TXID)
            }
        }
    }

    /** A savings send that was dispatched and never confirmed; it paid a request unless changed. */
    private fun unconfirmedSend(txid: String = "ab".repeat(32)) = OnchainSendAttempt(
        walletId = WalletScope.default,
        attemptId = "attempt-1",
        requestId = PaykitPaymentRequestId(
            paymentRequestId = "550e8400-e29b-41d4-a716-446655440000",
            counterparty = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        ),
        orderId = null,
        address = "bcrt1qpaymentproof",
        amountSats = 1_000uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 1uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = OnchainSendEvidence.Unknown,
        txid = txid,
        payerIdentity = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        originalInputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
        candidateTxids = listOf(txid),
    )

    private fun exitFundingSend() = unconfirmedSend()
        .copy(requestId = null, payerIdentity = null, address = EXIT_FUNDING_ADDRESS)

    private fun exitRecord(phase: SparkExitRecord.Phase, fundingTxid: String? = null) =
        SparkExitFixtures.record(phase).copy(
            funding = listOf(
                SparkExitRecord.Funding(
                    index = 0u,
                    address = EXIT_FUNDING_ADDRESS,
                    pubkey = "02",
                    txid = fundingTxid,
                    vout = fundingTxid?.let { 0u },
                    valueSats = fundingTxid?.let { 5_000uL },
                )
            ),
            expectedSats = 1_000uL,
        )

    /** Writes the wallet's exit files; a null [record] leaves none. */
    private fun storeExit(record: SparkExitRecord?, earlier: List<SparkExitEarlierAddress> = emptyList()) {
        Env.initAppStoragePath(exitStorage.root.absolutePath)
        val recordFile = File(Env.sparkExitRecordPath(0))
        val earlierFile = File(Env.sparkExitEarlierAddressesPath(0))
        recordFile.delete()
        earlierFile.delete()
        record?.let { SparkExitStore(recordFile).save(it) }
        earlier.forEach { SparkExitEarlierAddressStore(earlierFile).add(it) }
    }

    private fun storeUnreadableExit() {
        storeExit(null)
        File(Env.sparkExitRecordPath(0)).apply { parentFile?.mkdirs() }.writeText("{")
    }

    /** The repository over a real attempt store, so admission, retention, dispatch and release are the app's own. */
    private suspend fun feeReviewRepo(
        beforeDelete: () -> Unit = {},
        storeDispatcher: CoroutineDispatcher = testDispatcher,
        afterSave: suspend () -> Unit = {},
    ): Pair<LightningRepo, OnchainSendAttemptStore> {
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var saved: String? = null
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer {
            saved = it.getArgument(1)
            afterSave()
        }
        whenever(keychain.delete(key, 0)).doSuspendableAnswer {
            beforeDelete()
            saved = null
            Unit
        }
        val store = OnchainSendAttemptStore(storeDispatcher, keychain, lightningService, kotlin.time.Clock.System)
        sut = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk,
            vssClients = vssClients,
            urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            profileRemovalStore = profileRemovalStore,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(any(), any())).thenReturn(mock())
        startNodeForTesting()
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }
        return repo to store
    }

    private fun preparedOutcome(outcome: OnchainSendOutcome, amountSats: ULong = 1_000uL) = PreparedOnchainSend(
        OnchainPreparedReceipt(outcome.txid, listOf(OnchainSendInput("11".repeat(32), 0u)), "address", amountSats),
    ) {
        it()
        outcome
    }

    @Test
    fun `original retry delegates saved outpoints to native validation when fresh outputs are absent`() = test {
        startNodeForTesting()
        val originalInputs = listOf(OnchainSendInput("11".repeat(32), 0u), OnchainSendInput("22".repeat(32), 1u))
        val original = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Unknown,
            txid = "aa".repeat(32),
            originalInputs = originalInputs,
            candidateTxids = listOf("aa".repeat(32)),
        )
        whenever(onchainSendAttemptStore.current()).thenReturn(original)
        whenever(lightningService.listSpendableOutputs()).thenReturn(Result.success(emptyList()))
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenThrow(IllegalStateException("fixture stops after exact preparation request"))
        var authorizations = 0
        val result = sut.retryOriginalOnchainSend(original.attemptId, original.walletId, 4uL) {
            authorizations++
        }
        assertTrue(result.isFailure)
        assertEquals(0, authorizations)
        verify(lightningService).prepareOnchainSend(
            eq(original.address),
            eq(original.amountSats),
            eq(4uL),
            argThat { map { OnchainSendInput(it.outpoint.txid, it.outpoint.vout) } == originalInputs },
            eq(false),
            eq(original.walletIndex),
            isNull(),
        )
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
    }

    @Test
    fun `unresolved original opens recovery before an unhealthy sync blocks another send`() = test {
        startNodeForTesting()
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        whenever(lightningService.sync()).thenThrow(RuntimeException("exact original observation unavailable"))
        val original = pendingSendAttempt().copy(evidence = OnchainSendEvidence.Unknown)
        whenever(onchainSendAttemptStore.current()).thenReturn(original)

        val result = sut.sendOnChain("different-address", 2_000uL)

        val blocked = assertIs<OnchainSendBlockedError>(result.exceptionOrNull())
        assertEquals(original, blocked.attempt)
        verify(
            onchainSendAttemptStore,
            never()
        ).admit(
            any(), anyOrNull(), anyOrNull(), any(), any(), any(), any(), any(), anyOrNull(), any(), anyOrNull(), any(),
            anyOrNull(),
            contactPublicKey = anyOrNull(),
            paykitAttemptId = anyOrNull(),
        )
    }

    private fun pendingSendAttempt() = OnchainSendAttempt(
        walletId = "test-wallet", attemptId = "attempt-1", requestId = null, orderId = null,
        address = "address", amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 1uL,
        isTransfer = false, channelId = null, tags = emptyList(),
    )

    private suspend fun prepareGuardedSend(attempt: OnchainSendAttempt): LightningRepo {
        whenever(onchainSendAttemptStore.broadcastPreparedCandidate(any(), any(), any(), any()))
            .doSuspendableAnswer { (it.getArgument<suspend (suspend () -> Unit) -> OnchainSendOutcome>(3))({}) }
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        whenever(
            onchainSendAttemptStore.admit(
                any(), anyOrNull(), anyOrNull(), any(), any(), any(), any(), any(),
                anyOrNull(), any(), anyOrNull(), any(), anyOrNull(),
                contactPublicKey = anyOrNull(),
                paykitAttemptId = anyOrNull(),
            )
        ).thenReturn(attempt)
        startNodeForTesting()
        return spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }
    }

    @Test
    fun `restored accepted contact is applied before acknowledging and failures stay guarded`() = test {
        val txid = "ab".repeat(32)
        val contact = "pubky" + "y".repeat(52)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            restoredFromBackup = true,
            backupFollowup = to.bitkit.models.ActiveOnchainAttemptBackup.Followup(
                "143",
                emptyList(),
                kotlinx.serialization.json.JsonPrimitive(contact),
                "123",
            ),
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        whenever(activityService.restoreSentOnchainContact(txid, attempt.walletId, contact))
            .thenThrow(IllegalStateException("contact write failed"))
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        doReturn(Unit).whenever(activityService).restoreSentOnchainContact(txid, attempt.walletId, contact)
        org.mockito.Mockito.clearInvocations(activityService)
        sut.completeAcceptedOrdinaryFollowup(txid)
        inOrder(activityService, onchainSendAttemptStore) {
            verify(activityService).restoreSentOnchainContact(txid, attempt.walletId, contact)
            verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        }
    }

    @Test
    fun `observed original activity waits for its exact fee instead of displaying zero`() = test {
        val txid = "ab".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            candidateTxids = listOf(txid),
            candidateFeeRates = mapOf(txid to 1uL),
            backupFollowup = to.bitkit.models.ActiveOnchainAttemptBackup.Followup(
                "0",
                emptyList(),
                createdAtMillis = "123"
            ),
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(lightningService.observedOriginalSendFee(attempt)).thenReturn(null)
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(activityService, never()).createSentOnchainActivityFromSendResult(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
        )
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(lightningService.observedOriginalSendFee(attempt)).thenReturn(141uL)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(activityService).createSentOnchainActivityFromSendResult(
            txid,
            attempt.address,
            attempt.amountSats,
            141uL,
            1uL,
            false,
            null,
            attempt.walletId,
        )
        verify(activityService).repairVerifiedSentOnchainFee(txid, attempt.walletId, 141uL, 1uL)
        verify(onchainSendAttemptStore).retainWinningFee(attempt.attemptId, attempt.walletIndex, txid, 141uL)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `positive winner uses only its prepared fee while transaction history is unavailable`() = test {
        val first = "ab".repeat(32)
        val replacement = "cd".repeat(32)
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(lightningService.observedOriginalSendFee(any())).thenReturn(null)
        for ((txid, fee) in listOf(first to 0uL, replacement to 281uL)) {
            val attempt = pendingSendAttempt().copy(
                evidence = OnchainSendEvidence.Accepted,
                txid = txid,
                candidateTxids = listOf(first, replacement),
                candidateFeeRates = mapOf(first to 1uL, replacement to 3uL),
                candidateMiningFees = mapOf(first to 0uL, replacement to 281uL),
                backupFollowup = ActiveOnchainAttemptBackup.Followup(
                    "0",
                    emptyList(),
                    createdAtMillis = "123",
                ),
            )
            whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
            whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
            sut.completeAcceptedOrdinaryFollowup(txid.uppercase())
            inOrder(onchainSendAttemptStore, activityService) {
                verify(onchainSendAttemptStore).retainWinningFee(attempt.attemptId, attempt.walletIndex, txid, fee)
                verify(activityService).createSentOnchainActivityFromSendResult(
                    txid,
                    attempt.address,
                    attempt.amountSats,
                    fee,
                    attempt.winningFeeRateSatsPerVByte,
                    false,
                    null,
                    attempt.walletId,
                )
                verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
            }
            clearInvocations(onchainSendAttemptStore, activityService)
        }
        verify(lightningService, never()).observedOriginalSendFee(any())
    }

    @Test
    fun `prepared fee does not complete unknown or mismatched shop payments`() = test {
        val txid = "ab".repeat(32)
        val request = PaykitPaymentRequestId("request", "payer")
        val attempt = pendingSendAttempt().copy(
            requestId = request,
            evidence = OnchainSendEvidence.Unknown,
            txid = txid,
            candidateTxids = listOf(txid),
            candidateMiningFees = mapOf(txid to 141uL),
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        sut.completeAcceptedShopFollowup(request, txid)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted))
        sut.completeAcceptedShopFollowup(request.copy(paymentRequestId = "other"), txid)
        sut.completeAcceptedShopFollowup(request, "cd".repeat(32))
        verify(onchainSendAttemptStore, never()).retainWinningFee(any(), any(), any(), any())
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any())
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
    }

    @Test
    fun `successor activity fee never reuses original nonzero fee and missing exact fee stays guarded`() = test {
        val txid = "cd".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            candidateTxids = listOf("ab".repeat(32), txid),
            candidateFeeRates = mapOf("ab".repeat(32) to 1uL, txid to 3uL),
            backupFollowup = to.bitkit.models.ActiveOnchainAttemptBackup.Followup(
                "143",
                emptyList(),
                createdAtMillis = "123"
            ),
            candidateMiningFees = mapOf("ab".repeat(32) to 143uL),
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(lightningService.observedOriginalSendFee(attempt)).thenReturn(null)
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(activityService, never()).createSentOnchainActivityFromSendResult(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
        )
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(lightningService.observedOriginalSendFee(attempt)).thenReturn(281uL)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(activityService).createSentOnchainActivityFromSendResult(
            txid,
            attempt.address,
            attempt.amountSats,
            281uL,
            3uL,
            false,
            null,
            attempt.walletId,
        )
        verify(activityService).repairVerifiedSentOnchainFee(txid, attempt.walletId, 281uL, 3uL)
        verify(onchainSendAttemptStore).retainWinningFee(attempt.attemptId, attempt.walletIndex, txid, 281uL)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `successor followup reuses its retained exact fee when backend details disappear`() = test {
        val txid = "cd".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            candidateTxids = listOf("ab".repeat(32), txid),
            candidateFeeRates = mapOf("ab".repeat(32) to 1uL, txid to 3uL),
            backupFollowup = to.bitkit.models.ActiveOnchainAttemptBackup.Followup(
                "281",
                emptyList(),
                createdAtMillis = "123"
            ),
            verifiedWinningFeeSats = 281uL,
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(lightningService.observedOriginalSendFee(any())).thenReturn(null)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(lightningService, never()).observedOriginalSendFee(any())
        verify(activityService).createSentOnchainActivityFromSendResult(
            txid,
            attempt.address,
            attempt.amountSats,
            281uL,
            3uL,
            false,
            null,
            attempt.walletId,
        )
        verify(activityService).repairVerifiedSentOnchainFee(txid, attempt.walletId, 281uL, 3uL)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `accepted successor metadata uses the winning candidate authorized fee`() = test {
        val txid = "cd".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            candidateTxids = listOf("ab".repeat(32), txid),
            candidateFeeRates = mapOf("ab".repeat(32) to 1uL, txid to 3uL),
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(lightningService.observedOriginalSendFee(attempt)).thenReturn(281uL)
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        val metadata = argumentCaptor<com.synonym.bitkitcore.PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
        assertEquals(3uL, metadata.firstValue.feeRate)
    }

    @Test
    fun `accepted ordinary send stays guarded until its activity is durable`() = test {
        val txid = "ab".repeat(32)
        val attempt = OnchainSendAttempt(
            walletId = "test-wallet",
            attemptId = "attempt-1",
            requestId = null,
            orderId = null,
            address = "bcrt1qrecipient",
            amountSats = 1_000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)

        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)

        whenever { activityService.getOnchainActivityByTxId(txid, attempt.walletId) }.thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `transient accepted write failure repairs original guard without another native send`() = test {
        val txid = "ab".repeat(32)
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var saved: String? = null
        var writes = 0
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer {
            writes++
            if (writes == 4) error("transient accepted write failure")
            saved = it.getArgument(1)
        }
        val store = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, kotlin.time.Clock.System)
        sut = LightningRepo(
            bgDispatcher = testDispatcher, lightningService = lightningService, settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store, connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients, urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(lightningService.observedOriginalSendFee(any())).thenReturn(141uL)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted(txid)))
        startNodeForTesting()
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        assertEquals(OnchainSendOutcome.Accepted(txid), repo.sendOnChain("address", 1_000uL).getOrThrow())
        assertEquals(txid, repo.currentOnchainSendAttempt()?.txid)
        val blocked =
            assertIs<OnchainSendBlockedError>(repo.sendOnChain("different-address", 2_000uL).exceptionOrNull())
        assertEquals(txid, blocked.attempt?.txid)
        repo.completeAcceptedOrdinaryFollowup(txid)

        val reopened = OnchainSendAttemptStore(
            testDispatcher,
            keychain,
            lightningService,
            kotlin.time.Clock.System
        ).current()
        assertEquals(txid, reopened?.txid)
        assertEquals(OnchainSendEvidence.Accepted, reopened?.evidence)
        assertTrue(reopened?.localFollowupComplete == true)
        verify(lightningService, times(1)).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `accepted write and fee repair failure stay Pending after restart`() = test {
        val txid = "ab".repeat(32)
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var saved: String? = null
        var writes = 0
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer {
            writes++
            if (writes >= 4) error("transient accepted write failure")
            saved = it.getArgument(1)
        }
        val store = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, kotlin.time.Clock.System)
        sut = LightningRepo(
            bgDispatcher = testDispatcher, lightningService = lightningService, settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store, connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients, urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(lightningService.observedOriginalSendFee(any())).thenReturn(null)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted(txid)))
        startNodeForTesting()
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        assertIs<OnchainSendPendingError>(repo.sendOnChain("address", 1_000uL).exceptionOrNull())
        val retained = requireNotNull(store.current())
        assertIs<OnchainSendPendingError>(
            repo.retryOriginalOnchainSend(retained.attemptId, retained.walletId, 2uL) {
                error("A retained accepted result must not authorize another payment")
            }.exceptionOrNull()
        )
        val reopened = OnchainSendAttemptStore(
            testDispatcher,
            keychain,
            lightningService,
            kotlin.time.Clock.System
        ).current()
        assertEquals(txid, reopened?.txid)
        assertEquals(OnchainSendEvidence.Pending, reopened?.evidence)
        assertTrue(reopened?.localFollowupComplete == false)
        verify(lightningService, times(1)).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `retained accepted fallback cannot report success before durable repair`() = test {
        val txid = "ab".repeat(32)
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var saved: String? = null
        var writes = 0
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer {
            writes++
            if (writes >= 4) error("transient accepted write failure")
            saved = it.getArgument(1)
        }
        val durableStore = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, kotlin.time.Clock.System)
        val store = spy(durableStore)
        doSuspendableAnswer {
            durableStore.broadcastPreparedCandidate(
                it.getArgument(0),
                it.getArgument(1),
                it.getArgument(2),
                it.getArgument(3)
            )
            store.recordOutcome(it.getArgument(0), OnchainSendOutcome.Accepted(txid), it.getArgument(1))
            error("broadcast result unavailable")
        }.whenever(store).broadcastPreparedCandidate(any(), any(), any(), any())
        sut = LightningRepo(
            bgDispatcher = testDispatcher, lightningService = lightningService, settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store, connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients, urlValidator = urlValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(lightningService.observedOriginalSendFee(any())).thenReturn(null)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted(txid)))
        startNodeForTesting()
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        assertIs<OnchainSendPendingError>(repo.sendOnChain("address", 1_000uL).exceptionOrNull())
        val retained = requireNotNull(store.current())
        assertIs<OnchainSendPendingError>(
            repo.retryOriginalOnchainSend(retained.attemptId, retained.walletId, 2uL) {
                error("A retained accepted result must not authorize another payment")
            }.exceptionOrNull()
        )
        val reopened = OnchainSendAttemptStore(
            testDispatcher,
            keychain,
            lightningService,
            kotlin.time.Clock.System
        ).current()
        assertEquals(txid, reopened?.txid)
        assertEquals(OnchainSendEvidence.Pending, reopened?.evidence)
        assertTrue(reopened?.localFollowupComplete == false)
        verify(lightningService, times(1)).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `accepted Shop acknowledgement waits for original durable local activity`() = test {
        val txid = "ab".repeat(32)
        val requestId = PaykitPaymentRequestId("request-1", "counterparty", "receiver")
        val attempt = pendingSendAttempt().copy(
            requestId = requestId,
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)

        sut.completeAcceptedShopFollowup(requestId.copy(paymentRequestId = "other-request"), txid)
        sut.completeAcceptedShopFollowup(requestId, "cd".repeat(32))
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any())
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())

        assertTrue(runCatching { sut.completeAcceptedShopFollowup(requestId, txid) }.isFailure)
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedShopFollowup(requestId, txid)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        verify(lightningService, never()).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `accepted Blocktank funding finishes through the ordinary follow-up once its activity is durable`() = test {
        val txid = "ab".repeat(32)
        val attempt = pendingSendAttempt().copy(
            isTransfer = true,
            orderId = "order-1",
            evidence = OnchainSendEvidence.Accepted,
            txid = txid
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)

        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        verify(lightningService, never()).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `transfer send admits original balance context before native dispatch`() = test {
        val context = OnchainTransferContext(txTotalSats = 99_000uL, preTransferOnchainSats = 125_000uL)
        val attempt = pendingSendAttempt().copy(isTransfer = true, orderId = "order-1", transferContext = context)
        val repo = prepareGuardedSend(attempt)
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        )
            .doSuspendableAnswer {
                verify(onchainSendAttemptStore).admit(
                    any(), isNull(), eq("order-1"), any(), any(), any(), any(), eq(true), anyOrNull(), any(),
                    eq(context), any(), anyOrNull(),
                    contactPublicKey = anyOrNull(),
                    paykitAttemptId = anyOrNull(),
                )
                preparedOutcome(OnchainSendOutcome.Unknown("ab".repeat(32)))
            }
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Unknown, txid = "ab".repeat(32)))

        assertTrue(
            repo.sendOnChain(
                "address",
                98_000uL,
                isTransfer = true,
                orderId = "order-1",
                transferContext = context,
            ).getOrThrow() is OnchainSendOutcome.Unknown
        )
    }

    @Test
    fun `observed ordinary send completes guard only after durable local activity`() = test {
        val txid = "ab".repeat(32)
        val attempt = pendingSendAttempt().copy(evidence = OnchainSendEvidence.Observed, txid = txid)
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(
            onchainSendAttemptStore.observeExactTransaction(txid, isConfirmed = false)
        ).thenReturn(attempt).thenReturn(null)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        val eventHandler = startNodeAndCaptureEvents()
        val event = Event.OnchainTransactionReceived(txid = txid, details = mock())

        eventHandler(event)
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())

        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        eventHandler(event)
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `observed ordinary send retries transient followup without another node event`() = test {
        val txid = "ab".repeat(32)
        var attempt = pendingSendAttempt().copy(evidence = OnchainSendEvidence.Observed, txid = txid)
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.observeExactTransaction(txid, isConfirmed = false)).thenReturn(attempt)
        whenever(onchainSendAttemptStore.current()).doSuspendableAnswer { attempt }
        whenever(onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex))
            .doSuspendableAnswer { attempt = attempt.copy(localFollowupComplete = true) }
        val handler = startNodeAndCaptureEvents()
        handler(Event.OnchainTransactionReceived(txid = txid, details = mock()))
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        testScheduler.advanceTimeBy(1_001)
        runCurrent()
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        verify(lightningService, never()).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull()
        )
    }

    @Test
    fun `an accepted v0_1 request send from before the upgrade finishes on node start and stops blocking sends`() =
        test {
            val txid = "ab".repeat(32)
            var attempt = pendingSendAttempt().copy(
                requestId = PaykitPaymentRequestId("request", "payee"),
                payerIdentity = "payer",
                evidence = OnchainSendEvidence.Accepted,
                txid = txid,
            )
            val activityService = mock<ActivityService>()
            whenever(coreService.activity).thenReturn(activityService)
            whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
            whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
            whenever(onchainSendAttemptStore.current()).doSuspendableAnswer { attempt }
            whenever(onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex))
                .doSuspendableAnswer { attempt = attempt.copy(localFollowupComplete = true) }
            assertTrue(attempt.blocksNextSend)

            startNodeAndCaptureEvents()
            testScheduler.advanceTimeBy(1_001)
            runCurrent()

            verify(activityService).createSentOnchainActivityFromSendResult(
                eq(txid),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
            )
            assertFalse(attempt.blocksNextSend)
        }

    @Test
    fun `restartWithElectrumServer should setup with new server`() = test {
        startNodeForTesting()
        val customServerUrl = "ssl://test.example.com:50002"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)

        val result = sut.restartWithElectrumServer(customServerUrl)

        assertTrue(result.isSuccess)
        val inOrder = inOrder(lightningService)
        inOrder.verify(lightningService).stop()
        inOrder.verify(lightningService)
            .setup(any(), eq(customServerUrl), anyOrNull(), anyOrNull())
        inOrder.verify(lightningService).start(anyOrNull(), any())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: the settings write after a successful restart must surface as a failed Result.
    // Thrown out of the returned Result it escapes the caller's coroutine, which leaves the
    // Electrum config screen spinning with no toast.
    @Test
    fun `restartWithElectrumServer returns failure when persisting the server fails`() = test {
        startNodeForTesting()
        val customServerUrl = "ssl://test.example.com:50002"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(settingsStore.update(any())).thenThrow(RuntimeException("write failed"))

        val result = sut.restartWithElectrumServer(customServerUrl)

        assertTrue(result.isFailure)
    }

    @Test
    fun `restartWithElectrumServer should handle stop failure`() = test {
        startNodeForTesting()
        val customServerUrl = "ssl://test.example.com:50002"
        whenever(lightningService.stop()).thenThrow(RuntimeException("Stop failed"))

        val result = sut.restartWithElectrumServer(customServerUrl)

        assertTrue(result.isFailure)
    }

    // Regression: recovery must not block the caller. A wedged node's release can gate the rebuild
    // for tens of seconds; the failure has to surface immediately while recovery runs in background.
    @Test
    fun `restartWithElectrumServer surfaces failure before background recovery completes`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        // The switch to the new server fails.
        whenever(lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()))
            .thenThrow(RuntimeException("start failed"))
        // The background recovery (previous config) blocks until released.
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            }

        val result = sut.restartWithElectrumServer(badUrl)

        assertTrue(result.isFailure) // surfaced without awaiting recovery
        assertTrue(recoveryStarted.isCompleted) // recovery was launched in the background
        assertFalse(releaseRecovery.isCompleted) // ... and is still draining

        releaseRecovery.complete(Unit)
        testScheduler.advanceUntilIdle()
    }

    // Regression: a busy store has nothing to do with the requested server, so the change retries its own
    // start instead of rejecting the server and falling back to the previous config.
    @Test
    fun `restartWithElectrumServer retries its own start while the vss store is busy`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        var changeAttempts = 0
        whenever { lightningService.setup(any(), eq(newUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                changeAttempts++
                if (changeAttempts < 3) throw busy
            }

        assertTrue(sut.restartWithElectrumServer(newUrl).isSuccess)
        testScheduler.advanceUntilIdle()

        assertEquals(3, changeAttempts)
        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: a direct stop (e.g. from LightningNodeService) during the change's first build sets no
    // pending stop, so the change's own stop reading is what keeps the retry and the recovery from restarting.
    @Test
    fun `restartWithElectrumServer keeps a stop requested during its first build`() = test {
        startNodeForTesting()
        val testScope = this
        val newUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(newUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                testScope.launch { sut.stop() }
                delay(1)
                throw busy
            }

        assertTrue(sut.restartWithElectrumServer(newUrl).isFailure)
        testScheduler.advanceUntilIdle()

        verify(lightningService, times(1)).setup(any(), eq(newUrl), anyOrNull(), anyOrNull())
        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithElectrumServer keeps a stop requested during a build that succeeds`() = test {
        startNodeForTesting()
        val testScope = this
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var hasNode = false
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer { hasNode = false }
        clearInvocations(lightningService, settingsStore)
        whenever { lightningService.setup(any(), eq(newUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                testScope.launch { sut.stop() }
                delay(1)
                hasNode = true
            }

        assertTrue(sut.restartWithElectrumServer(newUrl).isFailure)
        testScheduler.advanceUntilIdle()

        verify(lightningService, times(1)).setup(any(), eq(newUrl), anyOrNull(), anyOrNull())
        verify(lightningService, never()).start(anyOrNull(), any())
        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        verify(settingsStore, never()).update(any())
        assertFalse(hasNode)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // A background stop that the user's return cancelled before it ran stopped nothing, so it must not
    // keep the node on the server the change rejected.
    @Test
    fun `restartWithElectrumServer leaves no node on the rejected server after a cancelled background stop`() =
        test {
            startNodeForTesting()
            val newUrl = "ssl://10.0.2.2:60001"
            val node = mock<Node>()
            var builtWith: String? = null
            var hasNode = false
            whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
            whenever(lightningService.stop()).thenAnswer { hasNode = false }
            whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    builtWith = it.getArgument(1)
                    hasNode = true
                }
            var newServerStarts = 0
            whenever { lightningService.start(anyOrNull(), any()) }
                .doSuspendableAnswer {
                    if (builtWith == newUrl && ++newServerStarts == 1) {
                        delay(10.seconds)
                        throw AppError("Feerate estimation update timeout")
                    }
                }

            val change = async { sut.restartWithElectrumServer(newUrl) }
            runCurrent()
            sut.stopDebounced()
            testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS + 1)
            runCurrent()
            sut.cancelPendingStop()
            val foreground = async { sut.start() }
            val changeResult = change.await()
            foreground.await()
            testScheduler.advanceUntilIdle()

            assertTrue(changeResult.isFailure)
            assertNull(builtWith, "Node left on '$builtWith', the server the change rejected and never persisted")
        }

    @Test
    fun `restartWithElectrumServer releases its node when a cancelled background stop arrived during setup`() =
        test {
            startNodeForTesting()
            val newUrl = "ssl://10.0.2.2:60001"
            val node = mock<Node>()
            var builtWith: String? = null
            var hasNode = false
            whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
            whenever(lightningService.stop()).thenAnswer { hasNode = false }
            whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    if (it.getArgument<String?>(1) == newUrl) delay(10.seconds)
                    builtWith = it.getArgument(1)
                    hasNode = true
                }

            val change = async { sut.restartWithElectrumServer(newUrl) }
            runCurrent()
            sut.stopDebounced()
            testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS + 1)
            runCurrent()
            sut.cancelPendingStop()
            val foreground = async { sut.start() }
            val changeResult = change.await()
            foreground.await()
            testScheduler.advanceUntilIdle()

            assertTrue(changeResult.isFailure)
            assertNull(builtWith, "Node left on '$builtWith', the server the change rejected and never persisted")
        }

    @Test
    fun `restartWithRgsServer leaves no node on the rejected server after a cancelled background stop`() = test {
        startNodeForTesting()
        val newRgsUrl = "https://rgs.example.com/snapshot"
        val node = mock<Node>()
        var builtWith: String? = null
        var hasNode = false
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer { hasNode = false }
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                builtWith = it.getArgument(2)
                hasNode = true
            }
        var newServerStarts = 0
        whenever { lightningService.start(anyOrNull(), any()) }
            .doSuspendableAnswer {
                if (builtWith == newRgsUrl && ++newServerStarts == 1) {
                    delay(10.seconds)
                    throw AppError("Feerate estimation update timeout")
                }
            }

        val change = async { sut.restartWithRgsServer(newRgsUrl) }
        runCurrent()
        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS + 1)
        runCurrent()
        sut.cancelPendingStop()
        val foreground = async { sut.start() }
        val changeResult = change.await()
        foreground.await()
        testScheduler.advanceUntilIdle()

        assertTrue(changeResult.isFailure)
        assertNull(builtWith, "Node left on '$builtWith', the RGS server the change rejected and never persisted")
    }

    @Test
    fun `restartWithElectrumServer cancelled after setup releases its node`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var builtWith: String? = null
        var hasNode = false
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer { hasNode = false }
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                builtWith = it.getArgument(1)
                hasNode = true
            }
        val startReached = CompletableDeferred<Unit>()
        whenever { lightningService.start(anyOrNull(), any()) }
            .doSuspendableAnswer {
                if (builtWith == newUrl) {
                    startReached.complete(Unit)
                    awaitCancellation()
                }
            }

        val change = launch { sut.restartWithElectrumServer(newUrl) }
        startReached.await()
        sut.stopDebounced()
        testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS + 1)
        runCurrent()
        sut.cancelPendingStop()
        change.cancelAndJoin()
        sut.start()
        testScheduler.advanceUntilIdle()

        assertNull(builtWith, "Node left on '$builtWith', the server of the cancelled change")
    }

    // The start would build from the saved server, and the change would then find a node it did not configure
    @Test
    fun `a start told to keep pending stops waits for a server change between its stop and start`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var hasNode = true
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        val stopEntered = CompletableDeferred<Unit>()
        val finishStop = CompletableDeferred<Unit>()
        whenever { lightningService.stop() }.doSuspendableAnswer {
            hasNode = false
            stopEntered.complete(Unit)
            finishStop.await()
        }
        val builtWith = mutableListOf<String?>()
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                builtWith += it.getArgument<String?>(1)
                hasNode = true
            }

        val change = async { sut.restartWithElectrumServer(newUrl) }
        runCurrent()
        stopEntered.await()
        val start = async { sut.start(shouldCancelPendingStop = false) }
        runCurrent()
        finishStop.complete(Unit)

        assertTrue(change.await().isSuccess)
        assertTrue(start.await().isSuccess)
        assertEquals(listOf<String?>(newUrl), builtWith)
    }

    // Its count of its own stop would otherwise read as another stop, or miss the change's
    @Test
    fun `a restart told to keep pending stops keeps a server change out until its own stop ran`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var hasNode = true
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        val stopEntered = CompletableDeferred<Unit>()
        val finishStop = CompletableDeferred<Unit>()
        var stops = 0
        whenever { lightningService.stop() }.doSuspendableAnswer {
            hasNode = false
            if (stops++ == 0) {
                stopEntered.complete(Unit)
                finishStop.await()
            }
        }
        val builtWith = mutableListOf<String?>()
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                builtWith += it.getArgument<String?>(1)
                hasNode = true
            }

        val restart = async { sut.restartNode(shouldCancelPendingStop = false) }
        runCurrent()
        stopEntered.await()
        val change = async { sut.restartWithElectrumServer(newUrl) }
        runCurrent()

        assertEquals(1, stops)
        assertTrue(builtWith.isEmpty())

        finishStop.complete(Unit)
        restart.await()

        assertTrue(change.await().isSuccess)
        assertEquals(newUrl, builtWith.last())
    }

    @Test
    fun `restartWithElectrumServer retry builds its own node over a handle another start left`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var builtWith: String? = null
        var hasNode = false
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer { hasNode = false }
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        var changeAttempts = 0
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                if (it.getArgument<String?>(1) == newUrl && ++changeAttempts == 1) {
                    // A foreground start built from the saved server and left its handle before the retry.
                    builtWith = null
                    hasNode = true
                    throw busy
                }
                builtWith = it.getArgument(1)
                hasNode = true
            }

        assertTrue(sut.restartWithElectrumServer(newUrl).isSuccess)

        assertEquals(2, changeAttempts)
        assertEquals(newUrl, builtWith)
    }

    @Test
    fun `restartWithElectrumServer cancelled while running publishes Stopping before releasing its node`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var hasNode = false
        val statesAtRelease = mutableListOf<NodeLifecycleState>()
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer {
            if (hasNode) statesAtRelease += sut.lightningState.value.nodeLifecycleState
            hasNode = false
        }
        whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { hasNode = true }
        val refreshReached = CompletableDeferred<Unit>()
        whenever(lightningService.disconnectIdlePeers()).doSuspendableAnswer {
            refreshReached.complete(Unit)
            awaitCancellation()
        }

        val change = launch { sut.restartWithElectrumServer(newUrl) }
        refreshReached.await()
        change.cancelAndJoin()

        assertEquals(NodeLifecycleState.Stopping, statesAtRelease.first())
    }

    @Test
    fun `restartWithElectrumServer recovery keeps a stop requested during its build`() = test {
        startNodeForTesting()
        val testScope = this
        val badUrl = "ssl://10.0.2.2:60001"
        val node = mock<Node>()
        var hasNode = false
        whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
        whenever(lightningService.stop()).thenAnswer { hasNode = false }
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw AppError("Electrum unreachable") }
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                testScope.launch { sut.stop() }
                delay(1)
                hasNode = true
            }
        clearInvocations(lightningService)

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        verify(lightningService).setup(any(), isNull(), isNull(), anyOrNull())
        verify(lightningService, never()).start(anyOrNull(), any())
        assertFalse(hasNode)
    }

    @Test
    fun `restartWithElectrumServer cancelled after a stop does not recover the previous config`() = test {
        startNodeForTesting()
        val newUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val buildStarted = CompletableDeferred<Unit>()
        whenever { lightningService.setup(any(), eq(newUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                buildStarted.complete(Unit)
                awaitCancellation()
            }

        val change = launch { sut.restartWithElectrumServer(newUrl) }
        buildStarted.await()
        val directStop = launch { sut.stop() }
        testScheduler.runCurrent()
        change.cancelAndJoin()
        directStop.join()
        testScheduler.advanceUntilIdle()

        assertTrue(change.isCancelled)
        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithRgsServer retries its own start while the vss store is busy`() = test {
        startNodeForTesting()
        val newRgsUrl = "https://rgs.example.com/snapshot"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        var changeAttempts = 0
        whenever { lightningService.setup(any(), isNull(), eq(newRgsUrl), anyOrNull()) }
            .doSuspendableAnswer {
                changeAttempts++
                if (changeAttempts < 3) throw busy
            }

        assertTrue(sut.restartWithRgsServer(newRgsUrl).isSuccess)
        testScheduler.advanceUntilIdle()

        assertEquals(3, changeAttempts)
        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: a stopped node's VSS writes can keep retrying past one build's wait for them, so the
    // recovery start retries while the build fails on the busy store instead of leaving the node offline.
    @Test
    fun `restartWithElectrumServer recovery retries while the vss store is busy`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                if (recoveryAttempts < 3) throw busy
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(3, recoveryAttempts)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: a stop requested while the app went to the background wins over the recovery retry,
    // which would otherwise cancel it and leave the node running with background payments off.
    @Test
    fun `restartWithElectrumServer recovery does not retry over a requested stop`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                sut.stopDebounced()
                throw busy
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(1, recoveryAttempts)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: a stop requested during the failed change's build is kept by recovery, whose first
    // start would otherwise cancel it before any retry could see it.
    @Test
    fun `restartWithElectrumServer recovery does not start over a stop requested before it`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                sut.stopDebounced()
                throw busy
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        verify(lightningService, never()).setup(any(), isNull(), isNull(), anyOrNull())
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithElectrumServer recovery does not retry over a direct stop`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        val testScope = this
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                if (recoveryAttempts == 1) {
                    testScope.launch { sut.stop() }
                    // Stands in for the build's wait on the stopped node's writes.
                    delay(60.seconds)
                    throw busy
                }
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(1, recoveryAttempts)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithElectrumServer recovery graph reset keeps a requested stop`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                if (recoveryAttempts == 1) {
                    whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false, true)
                    sut.stopDebounced()
                }
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(2, recoveryAttempts)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithElectrumServer recovery graph reset keeps a debounced stop that fires mid-build`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                if (recoveryAttempts == 1) {
                    whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false, true)
                    sut.stopDebounced()
                    delay(6.seconds)
                }
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(1, recoveryAttempts)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithElectrumServer recovery graph reset keeps a direct stop made mid-build`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
        whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
        val busy = AppError(LdkError(BuildException.KvStoreSetupFailed("in flight")))
        whenever { lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { throw busy }
        var recoveryAttempts = 0
        val testScope = this
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryAttempts++
                if (recoveryAttempts == 1) {
                    whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false, true)
                    testScope.launch { sut.stop() }
                    delay(1.seconds)
                }
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        testScheduler.advanceUntilIdle()

        assertEquals(1, recoveryAttempts)
        assertNotEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `start keeps the node running when a cancelled background stop arrived during the graph reset rebuild`() =
        test {
            sut.setInitNodeLifecycleState()
            whenever(lightningService.sync()).thenReturn(Unit)
            val blocktank = mock<BlocktankService>()
            whenever(coreService.blocktank).thenReturn(blocktank)
            whenever(blocktank.info(any())).thenReturn(null)
            whenever(vssBackupClientLdk.setup(any())).thenReturn(Result.success(Unit))
            whenever(vssBackupClientLdk.deleteObject(any(), any())).thenReturn(Result.success(true))
            whenever(lightningService.aresRequiredPeersInNetworkGraph()).thenReturn(false, true)
            val node = mock<Node>()
            var hasNode = false
            var builds = 0
            whenever(lightningService.node).thenAnswer { if (hasNode) node else null }
            whenever(lightningService.stop()).thenAnswer { hasNode = false }
            whenever { lightningService.setup(any(), anyOrNull(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    builds++
                    if (builds == 2) delay(10.seconds)
                    hasNode = true
                }

            val start = async { sut.start() }
            runCurrent()
            sut.stopDebounced()
            testScheduler.advanceTimeBy(BACKGROUND_STOP_DELAY_MS + 1)
            runCurrent()
            sut.cancelPendingStop()
            val result = start.await()
            testScheduler.advanceUntilIdle()

            assertEquals(2, builds)
            assertEquals(
                NodeLifecycleState.Running,
                sut.lightningState.value.nodeLifecycleState,
                "Foreground node left down after graph reset rebuild, start returned '$result'",
            )
        }

    // Regression: a server that cannot work is rejected by the probe before the node is touched.
    // Tearing the node down for one is what leaves its electrum tasks wedged, so that a later
    // free_node blocks for tens of seconds instead of milliseconds.
    @Test
    fun `restartWithElectrumServer rejects a bad server without stopping the node`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        val probeError = ElectrumProbeError.NotElectrum(ElectrumServer.parse(badUrl))
        whenever { electrumProbeService.probe(any(), any()) }.thenReturn(Result.failure(probeError))

        val result = sut.restartWithElectrumServer(badUrl)

        assertEquals(probeError, result.exceptionOrNull())
        verify(lightningService, never()).stop()
        verify(lightningService, never())
            .setup(any(), eq(badUrl), anyOrNull(), anyOrNull())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    // Regression: a start carrying an explicit config must never be satisfied by an already-running
    // node, which was not built with it. Returning success here let the caller persist a server that
    // never started, e.g. when a detached recovery restarted the previous config mid-change.
    @Test
    fun `start cannot acknowledge channel migration on an already running node`() = test {
        startNodeForTesting()
        val migration = ChannelDataMigration(listOf(1.toUByte()), listOf(listOf(2.toUByte())))

        val result = sut.start(channelMigration = migration)

        assertIs<ChannelMigrationNotAppliedError>(result.exceptionOrNull())
        verify(lightningService, never()).setup(any(), anyOrNull(), anyOrNull(), eq(migration))
    }

    @Test
    fun `start with a custom server url fails when the node is already running`() = test {
        startNodeForTesting()
        val newServerUrl = "ssl://next.example.com:50002"

        val result = sut.start(customServerUrl = newServerUrl)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is NodeConfigNotAppliedError)
        verify(lightningService, never())
            .setup(any(), eq(newServerUrl), anyOrNull(), anyOrNull())
    }

    // Two-request barrier: a change issued while the background recovery of a previous failed
    // change is in flight waits for it, then genuinely rebuilds with the requested server rather
    // than riding the node recovery just brought up. Pins the outcome, not the interleaving: under
    // a single-threaded test dispatcher recovery holds the lifecycle mutex for its whole rebuild,
    // so the window the transaction lock closes only opens on a truly concurrent dispatcher.
    @Test
    fun `restartWithElectrumServer serializes a second change behind an in-flight recovery`() = test {
        startNodeForTesting()
        val badUrl = "ssl://10.0.2.2:60001"
        val nextUrl = "ssl://next.example.com:50002"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(lightningService.setup(any(), eq(badUrl), anyOrNull(), anyOrNull()))
            .thenThrow(RuntimeException("start failed"))
        // Hold the background recovery mid-flight so the second change is issued while it runs.
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        whenever { lightningService.setup(any(), isNull(), isNull(), anyOrNull()) }
            .doSuspendableAnswer {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            }

        assertTrue(sut.restartWithElectrumServer(badUrl).isFailure)
        recoveryStarted.await()

        val secondChange = async { sut.restartWithElectrumServer(nextUrl) }
        testScheduler.advanceUntilIdle()
        assertFalse(secondChange.isCompleted) // serialized behind the in-flight recovery

        releaseRecovery.complete(Unit)
        val result = secondChange.await()

        // Success must mean the node was actually rebuilt with the requested server.
        assertTrue(result.isSuccess)
        verify(lightningService).setup(any(), eq(nextUrl), anyOrNull(), anyOrNull())
    }

    // Regression: the caller is a route-scoped ViewModel, so leaving the screen mid-change cancels
    // the rebuild. start() rethrows the cancellation, so onFailure never ran and nothing restarted
    // the node, leaving it down until the next ON_START.
    @Test
    fun `restartWithElectrumServer recovers the previous config when the caller is cancelled`() = test {
        startNodeForTesting()
        val newUrl = "ssl://next.example.com:50002"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        // Hold the rebuild open so the caller can be cancelled while it is in flight.
        val rebuildStarted = CompletableDeferred<Unit>()
        whenever { lightningService.setup(any(), eq(newUrl), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                rebuildStarted.complete(Unit)
                awaitCancellation()
            }

        var rethrown = false
        val change = launch {
            try {
                sut.restartWithElectrumServer(newUrl)
            } catch (e: CancellationException) {
                rethrown = true
                throw e
            }
        }
        rebuildStarted.await()
        change.cancelAndJoin()
        testScheduler.advanceUntilIdle()

        assertTrue(rethrown) // structured concurrency preserved
        // The detached recovery rebuilt with the previous config and the node is back up.
        verify(lightningService).setup(any(), isNull(), isNull(), anyOrNull())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        // A cancelled change must never persist the server it failed to apply.
        verifyBlocking(settingsStore, never()) { update(any()) }
    }

    @Test
    fun `restartWithRgsServer recovers the previous config when the caller is cancelled`() = test {
        startNodeForTesting()
        val newRgsUrl = "https://next.rgs.example.com/snapshot"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        val rebuildStarted = CompletableDeferred<Unit>()
        whenever { lightningService.setup(any(), anyOrNull(), eq(newRgsUrl), anyOrNull()) }
            .doSuspendableAnswer {
                rebuildStarted.complete(Unit)
                awaitCancellation()
            }

        var rethrown = false
        val change = launch {
            try {
                sut.restartWithRgsServer(newRgsUrl)
            } catch (e: CancellationException) {
                rethrown = true
                throw e
            }
        }
        rebuildStarted.await()
        change.cancelAndJoin()
        testScheduler.advanceUntilIdle()

        assertTrue(rethrown)
        verify(lightningService).setup(any(), isNull(), isNull(), anyOrNull())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        verifyBlocking(settingsStore, never()) { update(any()) }
    }

    @Test
    fun `restartWithRgsServer should setup with new rgs server`() = test {
        startNodeForTesting()
        val customRgsUrl = "https://rgs.example.com/snapshot"
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)

        val result = sut.restartWithRgsServer(customRgsUrl)

        assertTrue(result.isSuccess)
        val inOrder = inOrder(lightningService)
        inOrder.verify(lightningService).stop()
        inOrder.verify(lightningService).setup(any(), isNull(), eq(customRgsUrl), anyOrNull())
        inOrder.verify(lightningService).start(anyOrNull(), any())
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `restartWithRgsServer should handle stop failure`() = test {
        startNodeForTesting()
        whenever(lightningService.stop()).thenThrow(RuntimeException("Stop failed"))

        val result = sut.restartWithRgsServer("https://rgs.example.com/snapshot")

        assertTrue(result.isFailure)
    }

    @Test
    fun `restartWithRgsServer should handle start failure and recover`() = test {
        startNodeForTesting()
        whenever(lightningService.node).thenReturn(null)
        whenever(lightningService.stop()).thenReturn(Unit)
        whenever(
            lightningService.setup(any(), isNull(), eq("https://bad.rgs/snapshot"), anyOrNull()),
        ).thenThrow(RuntimeException("Failed to start node"))

        val result = sut.restartWithRgsServer("https://bad.rgs/snapshot")

        assertTrue(result.isFailure)
    }

    @Test
    fun `restartWithRgsServer should fail when url is unreachable`() = test {
        val failingValidator = UrlValidator { Result.failure(Exception("DNS resolution failed")) }
        val sutWithFailingValidator = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = onchainSendAttemptStore,
            connectivityRepo = connectivityRepo,
            vssBackupClientLdk = vssBackupClientLdk, vssClients = vssClients,
            urlValidator = failingValidator,
            electrumProbeService = electrumProbeService,
            profileRemovalStore = profileRemovalStore,
            sparkRepo = sparkRepo,
            watchOnlyAccountsWork = watchOnlyAccountsWork,
            nodeStopWork = nodeStopWork,
            addressReservationRepo = { addressReservationRepo },
        )
        sutWithFailingValidator.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.sync()).thenReturn(Unit)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        sutWithFailingValidator.start()

        val result = sutWithFailingValidator.restartWithRgsServer("https://rapidsync.lightningdevkit/snapshot")

        assertTrue(result.isFailure)
        assertEquals("DNS resolution failed", result.exceptionOrNull()?.message)
    }

    @Test
    fun `getFeeRateForSpeed should use provided feeRates`() = test {
        val mockFeeRates = mock<FeeRates>()
        whenever(mockFeeRates.mid).thenReturn(20u)

        val result = sut.getFeeRateForSpeed(TransactionSpeed.Medium, mockFeeRates)

        assertTrue(result.isSuccess)
        assertEquals(20uL, result.getOrNull())
    }

    @Test
    fun `getFeeRateForSpeed should fetch from blocktank when feeRates is null`() = test {
        val mockFeeRates = mock<FeeRates>()
        whenever(mockFeeRates.fast).thenReturn(30u)
        val blocktank = mock<BlocktankService>()
        whenever(blocktank.getFees()).thenReturn(Result.success(mockFeeRates))
        whenever(coreService.blocktank).thenReturn(blocktank)

        val result = sut.getFeeRateForSpeed(TransactionSpeed.Fast, null)

        assertTrue(result.isSuccess)
        assertEquals(30uL, result.getOrNull())
    }

    @Test
    fun `getFeeRateForSpeed should take a custom rate without asking for fee rates`() = test {
        val blocktank = mock<BlocktankService>()
        whenever(blocktank.getFees()).thenReturn(Result.failure(AppError("no fee service")))
        whenever(coreService.blocktank).thenReturn(blocktank)

        val result = sut.getFeeRateForSpeed(TransactionSpeed.Custom(3u))

        assertEquals(3uL, result.getOrNull())
        verify(blocktank, never()).getFees()
    }

    @Test
    fun `cached Blocktank rates preserve each selected speed after a gateway failure`() = test {
        useCachedFeesAfterGatewayFailure()

        assertEquals(37uL, sut.getFeeRateForSpeed(TransactionSpeed.Fast).getOrThrow())
        assertEquals(19uL, sut.getFeeRateForSpeed(TransactionSpeed.Medium).getOrThrow())
        assertEquals(7uL, sut.getFeeRateForSpeed(TransactionSpeed.Slow).getOrThrow())
    }

    @Test
    fun `ordinary send uses the selected cached fee without bypassing preparation`() = test {
        val attempt = pendingSendAttempt().copy(feeRateSatsPerVByte = 37uL)
        val repo = prepareGuardedSend(attempt)
        doCallRealMethod().whenever(repo).getFeeRateForSpeed(any(), anyOrNull())
        val blocktank = useCachedFeesAfterGatewayFailure()
        val accepted = OnchainSendOutcome.Accepted("ab".repeat(32))
        whenever(
            lightningService.prepareOnchainSend(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        ).thenReturn(preparedOutcome(accepted))
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = accepted.txid))

        assertEquals(accepted, repo.sendOnChain("address", 1_000uL, speed = TransactionSpeed.Fast).getOrThrow())

        verify(blocktank).info(true)
        verify(blocktank).info(false)
        verify(lightningService).prepareOnchainSend(
            "address",
            1_000uL,
            37uL,
            null,
            false,
            attempt.walletIndex,
            null,
        )
        verify(onchainSendAttemptStore).broadcastPreparedCandidate(any(), any(), any(), any())
    }

    @Test
    fun `either required restore marker blocks send before cached fee recovery`() = test {
        startNodeForTesting()
        val blocktank = useCachedFeesAfterGatewayFailure()
        for (marker in listOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE, Keychain.Key.USDT_PENDING_BACKUP_RESTORE)) {
            whenever(keychain.exists(marker.name)).thenReturn(true)
            assertIs<WalletBackupRestorePendingError>(sut.sendOnChain("address", 1_000uL).exceptionOrNull())
            whenever(keychain.exists(marker.name)).thenReturn(false)
        }
        verify(blocktank, never()).info(any())
        verify(onchainSendAttemptStore, never()).current()
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
        verify(lightningService, never()).prepareOnchainSend(
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    private suspend fun useCachedFeesAfterGatewayFailure(): BlocktankService {
        val blocktank = spy(BlocktankService(coreService))
        val onchain = mock<IBtInfoOnchain>()
        whenever(onchain.feeRates).thenReturn(FeeRates(fast = 37u, mid = 19u, slow = 7u))
        val info = mock<IBtInfo>()
        whenever(info.onchain).thenReturn(onchain)
        val error = AppError(
            BlocktankException.DataException(
                "Failed to fetch info from Blocktank: Request failed with status 502 Bad Gateway: gateway unavailable"
            )
        )
        doThrow(error).whenever(blocktank).info(true)
        doReturn(info).whenever(blocktank).info(false)
        whenever(coreService.blocktank).thenReturn(blocktank)
        return blocktank
    }

    @Test
    fun `determineUtxosToSpend should return null when coinSelectAuto is false`() = test {
        val mockSettingsData = SettingsData(coinSelectAuto = false)
        whenever(settingsStore.data).thenReturn(flowOf(mockSettingsData))

        val result = sut.determineUtxosToSpend(1000uL, 10u)

        assertNull(result)
    }

    @Test
    fun `determineUtxosToSpend should return all UTXOs when preference is Consolidate`() = test {
        val mockSettingsData = SettingsData(
            coinSelectAuto = true,
            coinSelectPreference = CoinSelectionPreference.Consolidate
        )
        whenever(settingsStore.data).thenReturn(flowOf(mockSettingsData))

        val mockUtxos = listOf(
            mock<SpendableUtxo>(),
            mock<SpendableUtxo>(),
            mock<SpendableUtxo>()
        )
        whenever(lightningService.listSpendableOutputs()).thenReturn(Result.success(mockUtxos))

        val result = sut.determineUtxosToSpend(1000uL, 10u)

        assertNotNull(result)
        assertEquals(3, result.size)
        assertEquals(mockUtxos, result)
    }

    @Test
    fun `estimateRoutingFees should fail when node is not running`() = test {
        val result = sut.estimateRoutingFees("lnbc1u1p0abcde")
        assertTrue(result.isFailure)
    }

    @Test
    fun `a fee estimate spark pays needs no running node`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.estimateFeeSats("bolt11", 1_000uL)).thenReturn(Result.success(3uL))

        assertEquals(3uL, sut.estimateRoutingFeesForAmount("bolt11", 1_000uL).getOrThrow())
        verify(lightningService, never()).estimateRoutingFeesForAmount(any(), any())
    }

    @Test
    fun `estimateRoutingFees should succeed when node is running`() = test {
        startNodeForTesting()
        val testBolt11 = "lnbc1u1p0abcde"
        val expectedFeesSats = 50uL

        whenever(lightningService.estimateRoutingFees(testBolt11))
            .thenReturn(Result.success(expectedFeesSats))

        val result = sut.estimateRoutingFees(testBolt11)

        assertTrue(result.isSuccess)
        assertEquals(expectedFeesSats, result.getOrNull())
        verify(lightningService).estimateRoutingFees(testBolt11)
    }

    @Test
    fun `estimateRoutingFees should handle service failure`() = test {
        startNodeForTesting()
        val testBolt11 = "lnbc1u1p0abcde"
        val serviceError = RuntimeException("Service error")

        whenever(lightningService.estimateRoutingFees(testBolt11))
            .thenReturn(Result.failure(serviceError))

        val result = sut.estimateRoutingFees(testBolt11)

        assertTrue(result.isFailure)
        assertEquals(serviceError, result.exceptionOrNull())
    }

    @Test
    fun `estimateRoutingFeesForAmount should fail when node is not running`() = test {
        val result = sut.estimateRoutingFeesForAmount("lnbc1u1p0abcde", 1000uL)
        assertTrue(result.isFailure)
    }

    @Test
    fun `estimateRoutingFeesForAmount should succeed when node is running`() = test {
        startNodeForTesting()
        val testBolt11 = "lnbc1u1p0abcde"
        val testAmount = 1000uL
        val expectedFeesSats = 25uL

        whenever(lightningService.estimateRoutingFeesForAmount(testBolt11, testAmount))
            .thenReturn(Result.success(expectedFeesSats))

        val result = sut.estimateRoutingFeesForAmount(testBolt11, testAmount)

        assertTrue(result.isSuccess)
        assertEquals(expectedFeesSats, result.getOrNull())
        verify(lightningService).estimateRoutingFeesForAmount(testBolt11, testAmount)
    }

    @Test
    fun `estimateRoutingFeesForAmount should handle service failure`() = test {
        startNodeForTesting()
        val testBolt11 = "lnbc1u1p0abcde"
        val testAmount = 1000uL
        val serviceError = RuntimeException("Service error")

        whenever(lightningService.estimateRoutingFeesForAmount(testBolt11, testAmount))
            .thenReturn(Result.failure(serviceError))

        val result = sut.estimateRoutingFeesForAmount(testBolt11, testAmount)

        assertTrue(result.isFailure)
        assertEquals(serviceError, result.exceptionOrNull())
    }

    @Test
    fun `getBalanceForAddressType should succeed when node is running`() = test {
        startNodeForTesting()
        whenever(lightningService.getBalanceForAddressType(AddressType.P2WPKH))
            .thenReturn(AddressTypeBalance(totalSats = 50_000uL, spendableSats = 50_000uL))

        val result = sut.getBalanceForAddressType(AddressType.P2WPKH)

        assertTrue(result.isSuccess)
        assertEquals(50_000uL, result.getOrNull())
    }

    @Test
    fun `getBalanceForAddressType should fail when node is not running`() = test {
        val result = sut.getBalanceForAddressType(AddressType.P2WPKH)

        assertTrue(result.isFailure)
    }

    @Test
    fun `getChannelFundableBalance should return aggregate spendable when per-type fails`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(SettingsData(selectedAddressType = "nativeSegwit", addressTypesToMonitor = listOf("nativeSegwit")))
        )
        whenever(lightningService.getBalanceForAddressType(any()))
            .thenThrow(UnsupportedOperationException("per-type not supported"))
        whenever(lightningService.balances).thenReturn(
            BalanceDetails(
                totalOnchainBalanceSats = 100_000uL,
                spendableOnchainBalanceSats = 80_000uL,
                totalAnchorChannelsReserveSats = 0uL,
                totalLightningBalanceSats = 0uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = emptyList(),
            ),
        )

        val result = sut.getChannelFundableBalance()

        assertEquals(80_000uL, result)
    }

    @Test
    fun `estimateMaxSendOnchain should subtract the send-all fee for the given speed`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(
            BalanceDetails(
                totalOnchainBalanceSats = 100_000uL,
                spendableOnchainBalanceSats = 80_000uL,
                totalAnchorChannelsReserveSats = 0uL,
                totalLightningBalanceSats = 0uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = emptyList(),
            ),
        )
        whenever { lightningService.estimateSendAllFee(any(), any()) }.thenReturn(2_000uL)

        val result = sut.estimateMaxSendOnchain(
            address = "bcrt1qtest",
            speed = TransactionSpeed.Fast,
            feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u),
        )

        assertEquals(78_000uL, result.getOrNull())
        verify(lightningService).estimateSendAllFee(address = "bcrt1qtest", satsPerVByte = 20uL)
    }

    @Test
    fun `estimateMaxSendOnchain should return zero when nothing is spendable`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(
            BalanceDetails(
                totalOnchainBalanceSats = 100_000uL,
                spendableOnchainBalanceSats = 0uL,
                totalAnchorChannelsReserveSats = 0uL,
                totalLightningBalanceSats = 0uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = emptyList(),
            ),
        )

        val result = sut.estimateMaxSendOnchain(
            address = "bcrt1qtest",
            speed = TransactionSpeed.Fast,
            feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u),
        )

        assertEquals(0uL, result.getOrNull())
        verify(lightningService, never()).estimateSendAllFee(any(), any())
    }

    @Test
    fun `estimateMaxSendOnchain should return zero when the send-all fee exceeds the spendable balance`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(
            BalanceDetails(
                totalOnchainBalanceSats = 1_000uL,
                spendableOnchainBalanceSats = 1_000uL,
                totalAnchorChannelsReserveSats = 0uL,
                totalLightningBalanceSats = 0uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = emptyList(),
            ),
        )
        whenever { lightningService.estimateSendAllFee(any(), any()) }.thenReturn(2_000uL)

        val result = sut.estimateMaxSendOnchain(
            address = "bcrt1qtest",
            speed = TransactionSpeed.Fast,
            feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u),
        )

        assertEquals(0uL, result.getOrNull())
    }

    @Test
    fun `sendOnChain should drain when the amount is the max after sync`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(spendableBalance(100_000uL))
        whenever(lightningService.estimateSendAllFee(any(), any())).thenReturn(1_000uL)

        val result = sendMaxOnChain(sats = 99_000uL)

        assertTrue(result.isSuccess)
        verifyPreparedSend(sats = 99_000uL, satsPerVByte = 20uL, isDrain = true)
    }

    @Test
    fun `sendOnChain should not drain funds found by its own sync`() = test {
        startNodeForTesting()
        var spendableSats = 100_000uL
        whenever(lightningService.balances).thenAnswer { spendableBalance(spendableSats) }
        whenever(lightningService.sync()).thenAnswer { spendableSats = 150_000uL }
        whenever(lightningService.estimateSendAllFee(any(), any())).thenReturn(1_000uL)

        val result = sendMaxOnChain(sats = 99_000uL)

        assertTrue(result.isSuccess)
        verifyPreparedSend(sats = 99_000uL, satsPerVByte = 20uL, isDrain = false)
    }

    @Test
    fun `sendOnChain started during a sync waits for it to end`() = test {
        startNodeForTesting()
        var spendableSats = 100_000uL
        val releaseSync = CompletableDeferred<Unit>()
        whenever(lightningService.balances).thenAnswer { spendableBalance(spendableSats) }
        whenever(lightningService.sync()).doSuspendableAnswer {
            releaseSync.await()
            spendableSats = 150_000uL
        }
        whenever(lightningService.estimateSendAllFee(any(), any())).thenReturn(1_000uL)
        val sync = launch { sut.sync() }
        runCurrent()

        val send = async { sendMaxOnChain(sats = 99_000uL) }
        runCurrent()
        assertFalse(send.isCompleted)
        releaseSync.complete(Unit)

        assertTrue(send.await().isSuccess)
        sync.join()
        // A send that read the wallet before the sync ended would drain the 100 000 sat it held then
        verifyPreparedSend(sats = 99_000uL, satsPerVByte = 20uL, isDrain = false)
    }

    @Test
    fun `sendOnChain picks coins again when the sync spent one it was reviewed with`() = test {
        startNodeForTesting()
        val spent = SpendableUtxo(OutPoint("a".repeat(64), 0u), 60_000uL)
        val kept = SpendableUtxo(OutPoint("b".repeat(64), 0u), 50_000uL)
        whenever(lightningService.balances).thenAnswer { spendableBalance(50_000uL) }
        whenever(lightningService.listSpendableOutputs()).thenReturn(Result.success(listOf(kept)))
        whenever(lightningService.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(listOf(kept)))

        sendMaxOnChain(sats = 40_000uL, utxosToSpend = listOf(spent), coinSelectAuto = true)

        verify(lightningService).prepareOnchainSend(
            address = eq("bcrt1qtest"),
            sats = eq(40_000uL),
            satsPerVByte = any(),
            utxosToSpend = eq(listOf(kept)),
            isMaxAmount = any(),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `sendOnChain keeps coins the user picked even when the sync spent one`() = test {
        startNodeForTesting()
        val spent = SpendableUtxo(OutPoint("a".repeat(64), 0u), 60_000uL)
        whenever(lightningService.balances).thenAnswer { spendableBalance(50_000uL) }
        whenever(lightningService.listSpendableOutputs()).thenReturn(Result.success(emptyList()))

        sendMaxOnChain(sats = 40_000uL, utxosToSpend = listOf(spent), coinSelectAuto = false)

        verify(lightningService).prepareOnchainSend(
            address = eq("bcrt1qtest"),
            sats = eq(40_000uL),
            satsPerVByte = any(),
            utxosToSpend = eq(listOf(spent)),
            isMaxAmount = any(),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `sendOnChain started during a sync that fails does not send`() = test {
        // Offline keeps the retry loop from running a sync of its own
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        startNodeForTesting()
        val releaseSync = CompletableDeferred<Unit>()
        whenever(lightningService.sync()).doSuspendableAnswer {
            releaseSync.await()
            error("Electrum unreachable")
        }
        val sync = launch { sut.sync() }
        runCurrent()

        val send = async { sendMaxOnChain(sats = 99_000uL) }
        runCurrent()
        releaseSync.complete(Unit)

        assertTrue(send.await().exceptionOrNull() is SyncUnhealthyError)
        sync.join()
        verify(onchainSendAttemptStore, never()).admit(
            walletId = any(),
            requestId = anyOrNull(),
            orderId = anyOrNull(),
            address = any(),
            amountSats = any(),
            isMaxAmount = any(),
            feeRateSatsPerVByte = any(),
            isTransfer = any(),
            channelId = anyOrNull(),
            tags = any(),
            transferContext = anyOrNull(),
            beforeSendAttempt = any(),
            payerIdentity = anyOrNull(),
            contactPublicKey = anyOrNull(),
            paykitAttemptId = anyOrNull(),
        )
    }

    @Test
    fun `sendOnChain started during a sync that is cancelled waits for a sync that completes`() = test {
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))
        startNodeForTesting()
        var spendableSats = 100_000uL
        var holdSync = true
        whenever(lightningService.balances).thenAnswer { spendableBalance(spendableSats) }
        whenever(lightningService.sync()).doSuspendableAnswer {
            if (holdSync) awaitCancellation()
            spendableSats = 150_000uL
        }
        whenever(lightningService.estimateSendAllFee(any(), any())).thenReturn(1_000uL)
        val sync = launch { sut.sync() }
        runCurrent()

        val send = async { sendMaxOnChain(sats = 99_000uL) }
        runCurrent()
        holdSync = false
        sync.cancelAndJoin()

        assertTrue(send.await().isSuccess)
        verifyPreparedSend(sats = 99_000uL, satsPerVByte = 20uL, isDrain = false)
    }

    @Test
    fun `sendOnChain should not drain when the max cannot be estimated`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(spendableBalance(100_000uL))
        whenever(lightningService.estimateSendAllFee(any(), any())).thenAnswer { throw AppError("no estimate") }

        val result = sendMaxOnChain(sats = 99_000uL)

        assertTrue(result.isSuccess)
        verifyPreparedSend(sats = 99_000uL, satsPerVByte = 20uL, isDrain = false)
    }

    @Test
    fun `sendOnChain should reuse the send rate when fee rates are missing`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(spendableBalance(100_000uL))
        val blocktank = coreService.blocktank
        whenever(blocktank.getFees()).thenReturn(
            Result.success(FeeRates(fast = 10u, mid = 5u, slow = 1u)),
            Result.success(FeeRates(fast = 20u, mid = 10u, slow = 5u)),
        )
        whenever(lightningService.estimateSendAllFee("bcrt1qtest", 10uL)).thenReturn(1_100uL)
        whenever(lightningService.estimateSendAllFee("bcrt1qtest", 20uL)).thenReturn(2_200uL)

        val result = sendMaxOnChain(sats = 97_800uL, feeRates = null)

        assertTrue(result.isSuccess)
        verifyPreparedSend(sats = 97_800uL, satsPerVByte = 10uL, isDrain = false)
        verify(blocktank, times(1)).getFees()
    }

    @Test
    fun `sendOnChain should not broadcast a drain that sweeps more than the confirmed amount`() = test {
        startNodeForTesting()
        whenever(lightningService.balances).thenReturn(spendableBalance(100_000uL))
        whenever(lightningService.estimateSendAllFee(any(), any())).thenReturn(1_000uL)

        val result = sendMaxOnChain(sats = 99_000uL, preparedSats = 149_000uL)

        assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        verify(onchainSendAttemptStore).releaseBeforeDispatch(any(), any())
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
    }

    private suspend fun sendMaxOnChain(
        sats: ULong,
        feeRates: FeeRates? = FeeRates(fast = 20u, mid = 10u, slow = 5u),
        preparedSats: ULong = sats,
        utxosToSpend: List<SpendableUtxo>? = null,
        coinSelectAuto: Boolean = false,
    ): Result<OnchainSendOutcome> {
        val attempt = pendingSendAttempt().copy(address = "bcrt1qtest", amountSats = sats)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = coinSelectAuto)))
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(coreService.activity).thenReturn(mock())
        whenever(onchainSendAttemptStore.broadcastPreparedCandidate(any(), any(), any(), any()))
            .doSuspendableAnswer { (it.getArgument<suspend (suspend () -> Unit) -> OnchainSendOutcome>(3))({}) }
        whenever(
            onchainSendAttemptStore.admit(
                any(), anyOrNull(), anyOrNull(), any(), any(), any(), any(), any(),
                anyOrNull(), any(), anyOrNull(), any(), anyOrNull(),
                contactPublicKey = anyOrNull(),
                paykitAttemptId = anyOrNull(),
            )
        ).thenReturn(attempt)
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = "txid"))
        whenever(lightningService.prepareOnchainSend(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted("txid"), preparedSats))
        return sut.sendOnChain(
            address = "bcrt1qtest",
            sats = sats,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            utxosToSpend = utxosToSpend,
            isMaxAmount = true,
            paykitAttemptId = "attempt",
        )
    }

    private suspend fun verifyPreparedSend(sats: ULong, satsPerVByte: ULong, isDrain: Boolean) {
        verify(onchainSendAttemptStore).admit(
            walletId = any(),
            requestId = anyOrNull(),
            orderId = anyOrNull(),
            address = eq("bcrt1qtest"),
            amountSats = eq(sats),
            isMaxAmount = eq(isDrain),
            feeRateSatsPerVByte = eq(satsPerVByte),
            isTransfer = any(),
            channelId = anyOrNull(),
            tags = any(),
            transferContext = anyOrNull(),
            beforeSendAttempt = any(),
            payerIdentity = anyOrNull(),
            contactPublicKey = anyOrNull(),
            paykitAttemptId = eq("attempt"),
        )
        verify(lightningService).prepareOnchainSend(
            address = eq("bcrt1qtest"),
            sats = eq(sats),
            satsPerVByte = eq(satsPerVByte),
            utxosToSpend = isNull(),
            isMaxAmount = eq(isDrain),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    private fun spendableBalance(sats: ULong) = BalanceDetails(
        totalOnchainBalanceSats = sats,
        spendableOnchainBalanceSats = sats,
        totalAnchorChannelsReserveSats = 0uL,
        totalLightningBalanceSats = 0uL,
        lightningBalances = emptyList(),
        pendingBalancesFromChannelClosures = emptyList(),
    )

    @Test
    fun `cancelling updateAddressType clears the change in progress`() = test {
        startNodeForTesting()
        stubSettings(SettingsData())
        val nodeAnswers = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer { nodeAnswers.await() }

        val job = CoroutineScope(testDispatcher).async { sut.updateAddressType("taproot", listOf("taproot")) }
        testScheduler.advanceUntilIdle()
        assertTrue(sut.isChangingAddressType())
        job.cancel()
        nodeAnswers.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `cancelling setMonitoring clears the change in progress`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(MutableSharedFlow(replay = 1))

        val job = CoroutineScope(testDispatcher).async { sut.setMonitoring(AddressType.P2TR, enabled = false) }
        testScheduler.advanceUntilIdle()
        assertTrue(sut.isChangingAddressType())
        job.cancel()
        testScheduler.advanceUntilIdle()

        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `updateAddressType should fail when already in progress`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        val nodeAnswers = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer { nodeAnswers.await() }

        val scope = CoroutineScope(testDispatcher)
        val job1 = scope.async {
            sut.updateAddressType("taproot", listOf("taproot", "nativeSegwit"))
        }
        testScheduler.advanceUntilIdle()
        val job2 = scope.async { sut.updateAddressType("legacy", listOf("legacy")) }
        val result2 = job2.await()
        nodeAnswers.complete(Unit)
        val result1 = job1.await()

        assertTrue(result2.isFailure)
        assertTrue(result2.exceptionOrNull()?.message?.contains("already in progress") == true)
        assertTrue(result1.isSuccess)
    }

    @Test
    fun `setMonitoring should fail when disabling currently selected type`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "taproot",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot")
                )
            )
        )

        val result = sut.setMonitoring(AddressType.P2TR, enabled = false)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("currently selected") == true)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `setMonitoring should fail when disabling native SegWit required for Blocktank refunds`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "taproot",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot"),
                )
            )
        )

        val result = sut.setMonitoring(AddressType.P2WPKH, enabled = false)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Blocktank refunds") == true)
        verify(lightningService, never()).removeAddressTypeFromMonitor(any())
        verify(lightningService, never()).getBalanceForAddressType(any())
    }

    @Test
    fun `setMonitoring should fail when disabling last required native witness`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "legacy",
                    addressTypesToMonitor = listOf("taproot")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))

        val result = sut.setMonitoring(AddressType.P2TR, enabled = false)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Native SegWit or Taproot") == true)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `setMonitoring should fail when balance verification fails`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenThrow(RuntimeException("balance check failed"))

        val result = sut.setMonitoring(AddressType.P2TR, enabled = false)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("verify") == true)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `setMonitoring should fail when disabling with balance greater than zero`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 1_000uL, spendableSats = 1_000uL))

        val result = sut.setMonitoring(AddressType.P2TR, enabled = false)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("has balance") == true)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `setMonitoring should succeed when enabling a type`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit")
                )
            )
        )
        whenever { settingsStore.update(any()) }.thenReturn(Unit)

        val result = sut.setMonitoring(AddressType.P2TR, enabled = true)

        assertTrue(result.isSuccess)
        verify(lightningService).addAddressTypeToMonitor(AddressType.P2TR)
    }

    @Test
    fun `watchMonitoredTypes adds only the types the settings gained since the node started`() = test {
        startNodeForTesting()
        val settings = SettingsData(
            selectedAddressType = "taproot",
            addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy"),
        )
        whenever(settingsStore.data).thenReturn(flowOf(settings))
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever { lightningService.listMonitoredAddressTypes() }.thenReturn(
            listOf(AddressType.P2WPKH),
            listOf(AddressType.P2WPKH, AddressType.P2PKH),
        )

        val version = sut.monitoredTypesVersion.value

        repeat(2) { sut.watchMonitoredTypes().getOrThrow() }

        verify(lightningService).addAddressTypeToMonitor(any())
        verify(lightningService).addAddressTypeToMonitor(AddressType.P2PKH)
        assertEquals(version + 1, sut.monitoredTypesVersion.value)
    }

    @Test
    fun `a type the node doesn't take now stops no other type and is tried again`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        val watched = mutableListOf(AddressType.P2WPKH)
        val asked = mutableListOf<AddressType>()
        whenever(lightningService.listMonitoredAddressTypes()).thenAnswer { watched.toList() }
        whenever(lightningService.addAddressTypeToMonitor(any())).thenAnswer {
            val type = it.getArgument<AddressType>(0)
            asked += type
            if (type == AddressType.P2TR && asked.count { a -> a == type } == 1) throw AppError("node busy")
            watched += type
            Unit
        }

        assertTrue(sut.watchMonitoredTypes().isSuccess)

        assertEquals(listOf(AddressType.P2TR, AddressType.P2PKH, AddressType.P2TR), asked)
    }

    @Test
    fun `a type the node never takes is told as a failure and stays in the settings for its next start`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot")))
        whenever(lightningService.listMonitoredAddressTypes()).thenReturn(listOf(AddressType.P2WPKH))
        whenever(lightningService.addAddressTypeToMonitor(any())).thenAnswer { throw AppError("node refused") }

        assertTrue(sut.watchMonitoredTypes().isFailure)

        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a wipe that begins between two types keeps the node from taking the next`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        whenever(lightningService.listMonitoredAddressTypes()).thenReturn(listOf(AddressType.P2WPKH))
        whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR)).thenAnswer { sut.setWiping(true) }

        assertTrue(sut.watchMonitoredTypes().isFailure)

        verifyBlocking(lightningService, never()) { addAddressTypeToMonitor(AddressType.P2PKH) }
    }

    @Test
    fun `a change of one watched type keeps those that came meanwhile, whether it succeeds or fails`() = test {
        startNodeForTesting()
        for (isFailing in listOf(false, true)) {
            val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
            // A merge or a restore adds its types while the node takes this one.
            whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR)).thenAnswer {
                settings.update {
                    it.copy(addressTypesToMonitor = it.addressTypesToMonitor + listOf("legacy", "nestedSegwit"))
                }
                if (isFailing) throw AppError("node refused")
            }

            assertEquals(isFailing, sut.setMonitoring(AddressType.P2TR, enabled = true).isFailure)

            val kept = settings.value.addressTypesToMonitor
            assertTrue(kept.containsAll(listOf("nativeSegwit", "legacy", "nestedSegwit")), "$isFailing: $kept")
        }
    }

    @Test
    fun `a cancelled change of a watched type ends as cancelled and writes nothing more`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        whenever(lightningService.addAddressTypeToMonitor(any()))
            .thenAnswer { throw CancellationException("cancelled") }

        assertFailsWith<CancellationException> { sut.setMonitoring(AddressType.P2TR, enabled = true) }

        verifyBlocking(settingsStore, never()) { update(any()) }
    }

    @Test
    fun `a type a merge asks for stays in the settings when the user's own change to it fails`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        whenever(lightningService.listMonitoredAddressTypes()).thenReturn(listOf(AddressType.P2WPKH))
        whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR)).thenAnswer {
            settings.update { it.copy(addressTypesToMonitor = (it.addressTypesToMonitor + "taproot").distinct()) }
            throw AppError("node refused")
        }

        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = true).isFailure)

        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a type the node keeps stays switched on, also when a merge brings another meanwhile`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot")))
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))
        whenever(lightningService.removeAddressTypeFromMonitor(AddressType.P2TR)).thenAnswer {
            settings.update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor + "legacy") }
            throw AppError("node refused")
        }

        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = false).isFailure)

        assertEquals(setOf("nativeSegwit", "taproot", "legacy"), settings.value.addressTypesToMonitor.toSet())
    }

    @Test
    fun `a type the node watches already can be switched on`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        whenever(lightningService.listMonitoredAddressTypes())
            .thenReturn(listOf(AddressType.P2WPKH, AddressType.P2TR))
        whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR))
            .thenAnswer { throw AppError("already monitored") }

        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = true).isSuccess)

        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a new selected type keeps the types a merge brings meanwhile, whether the change succeeds or fails`() = test {
        startNodeForTesting()
        for (isFailing in listOf(false, true)) {
            val settings = stubSettings(
                SettingsData(selectedAddressType = "legacy", addressTypesToMonitor = listOf("nativeSegwit")),
            )
            // The running node takes on a merged type only later.
            whenever(lightningService.listMonitoredAddressTypes())
                .thenReturn(listOf(AddressType.P2TR, AddressType.P2WPKH, AddressType.P2PKH))
            whenever(lightningService.setPrimaryAddressType(AddressType.P2TR)).thenAnswer {
                settings.update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor + "nestedSegwit") }
                if (isFailing) throw AppError("node refused")
            }

            assertEquals(isFailing, sut.updateAddressType("taproot", listOf("nativeSegwit", "taproot")).isFailure)

            val kept = settings.value
            assertEquals(if (isFailing) "legacy" else "taproot", kept.selectedAddressType)
            val added = if (isFailing) emptySet() else setOf("taproot", "legacy")
            val expected = setOf("nativeSegwit", "nestedSegwit") + added
            assertEquals(expected, kept.addressTypesToMonitor.toSet(), "failing: $isFailing")
        }
    }

    @Test
    fun `a change of the selected type is kept whole when its screen closes meanwhile`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        val nodeAnswers = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer { nodeAnswers.await() }

        val change = CoroutineScope(testDispatcher).async { sut.updateAddressType("taproot", listOf("taproot")) }
        testScheduler.advanceUntilIdle()
        change.cancel()
        nodeAnswers.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("taproot", settings.value.selectedAddressType)
        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `a change of the watched address types is announced also when its screen closes meanwhile`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit")))
        var nodeAnswers = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer { nodeAnswers.await() }
        whenever(lightningService.addAddressTypeToMonitor(any())).doSuspendableAnswer { nodeAnswers.await() }
        val changes = listOf<suspend () -> Any>(
            { sut.updateAddressType("taproot", listOf("taproot")) },
            { sut.setMonitoring(AddressType.P2PKH, enabled = true) },
        )
        for ((index, start) in changes.withIndex()) {
            nodeAnswers = CompletableDeferred()
            val change = CoroutineScope(testDispatcher).async { start() }
            testScheduler.advanceUntilIdle()
            change.cancel()
            nodeAnswers.complete(Unit)
            testScheduler.advanceUntilIdle()

            assertEquals(index + 1L, sut.monitoredTypesVersion.value)
        }
    }

    @Test
    fun `a type a merge brings back while the node lets go of it is watched again`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        val watched = mutableListOf(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2PKH)
        whenever(lightningService.getBalanceForAddressType(any()))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))
        whenever(lightningService.listMonitoredAddressTypes()).thenAnswer { watched.toList() }
        whenever(lightningService.addAddressTypeToMonitor(any())).thenAnswer {
            watched += it.getArgument<AddressType>(0)
            Unit
        }
        whenever(lightningService.removeAddressTypeFromMonitor(AddressType.P2TR)).doSuspendableAnswer {
            // The node waits for a sync, and still watches the type when the merge asks for it.
            settings.update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor + "taproot") }
            sut.watchMonitoredTypes().getOrThrow()
            watched -= AddressType.P2TR
        }
        whenever(lightningService.removeAddressTypeFromMonitor(AddressType.P2PKH)).thenAnswer {
            watched -= AddressType.P2PKH
        }

        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = false).isSuccess)
        assertTrue(sut.setMonitoring(AddressType.P2PKH, enabled = false).isSuccess)

        assertEquals(listOf(AddressType.P2WPKH, AddressType.P2TR), watched)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a type switched off between two tries is not switched on again`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot")))
        whenever(lightningService.listMonitoredAddressTypes()).thenReturn(listOf(AddressType.P2WPKH))
        whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR)).thenAnswer {
            settings.update { it.copy(addressTypesToMonitor = listOf("nativeSegwit")) }
            throw AppError("node busy")
        }

        assertTrue(sut.watchMonitoredTypes().isSuccess)

        verifyBlocking(lightningService, times(1)) { addAddressTypeToMonitor(AddressType.P2TR) }
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
    }

    private fun stubSettings(settings: SettingsData): MutableStateFlow<SettingsData> {
        val stored = MutableStateFlow(settings)
        whenever(settingsStore.data).thenReturn(stored)
        whenever { settingsStore.update(any()) }.thenAnswer {
            stored.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
        return stored
    }

    @Test
    fun `setMonitoring should succeed when disabling when allowed`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))
        whenever { settingsStore.update(any()) }.thenReturn(Unit)

        val result = sut.setMonitoring(AddressType.P2TR, enabled = false)

        assertTrue(result.isSuccess)
        verify(lightningService).removeAddressTypeFromMonitor(AddressType.P2TR)
    }

    @Test
    fun `updateAddressType should succeed`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(SettingsData(selectedAddressType = "nativeSegwit", addressTypesToMonitor = listOf("nativeSegwit")))
        )
        whenever { settingsStore.update(any()) }.thenReturn(Unit)

        val result = sut.updateAddressType("taproot", listOf("taproot", "nativeSegwit"))

        assertTrue(result.isSuccess)
        verify(lightningService).setPrimaryAddressType(AddressType.P2TR)
    }

    @Test
    fun `updateAddressType retains native SegWit monitoring`() = test {
        startNodeForTesting()
        val previous = SettingsData(
            selectedAddressType = "nativeSegwit",
            addressTypesToMonitor = listOf("nativeSegwit"),
        )
        whenever(settingsStore.data).thenReturn(flowOf(previous))
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        val transforms = argumentCaptor<(SettingsData) -> SettingsData>()

        val result = sut.updateAddressType("taproot", listOf("taproot"))

        assertTrue(result.isSuccess)
        verifyBlocking(settingsStore) { update(transforms.capture()) }
        assertEquals(
            setOf("taproot", "nativeSegwit"),
            transforms.firstValue(previous).addressTypesToMonitor.toSet(),
        )
    }

    @Test
    fun `updateAddressType should fail when setPrimaryAddressType fails`() = test {
        startNodeForTesting()
        whenever(
            settingsStore.data
        ).thenReturn(
            flowOf(SettingsData(selectedAddressType = "nativeSegwit", addressTypesToMonitor = listOf("nativeSegwit")))
        )
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever(lightningService.setPrimaryAddressType(any()))
            .thenThrow(RuntimeException("setPrimaryAddressType failed"))

        val result = sut.updateAddressType("taproot", listOf("taproot", "nativeSegwit"))

        assertTrue(result.isFailure)
        verifyBlocking(settingsStore, never()) { update(any()) }
    }

    @Test
    fun `getChannelFundableBalance should sum spendable across monitored types excluding legacy`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2WPKH))
            .thenReturn(AddressTypeBalance(totalSats = 50_000uL, spendableSats = 40_000uL))
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 30_000uL, spendableSats = 20_000uL))
        whenever(lightningService.getBalanceForAddressType(AddressType.P2PKH))
            .thenReturn(AddressTypeBalance(totalSats = 10_000uL, spendableSats = 10_000uL))

        val result = sut.getChannelFundableBalance()

        // 40_000 (P2WPKH) + 20_000 (P2TR) = 60_000; legacy 10_000 excluded
        assertEquals(60_000uL, result)
    }

    private fun MutableStateFlow<SettingsData>.stopWatching(types: Set<String>) =
        update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor - types) }

    /** The types the node watches, all of them empty, which follow what it is told. */
    private suspend fun stubEmptyNodeTypes(vararg types: AddressType): MutableSet<AddressType> {
        val watched = mutableSetOf(*types)
        whenever(lightningService.listMonitoredAddressTypes()).thenAnswer { watched.toList() }
        whenever(lightningService.addAddressTypeToMonitor(any())).thenAnswer {
            watched.add(it.getArgument(0))
            Unit
        }
        whenever(lightningService.removeAddressTypeFromMonitor(any())).thenAnswer {
            watched.remove(it.getArgument(0))
            Unit
        }
        whenever(lightningService.getBalanceForAddressType(any()))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))
        return watched
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore should remove empty non-selected types`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        val watched = stubEmptyNodeTypes(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2PKH)

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore { settings.stopWatching(it) }.isSuccess)

        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(setOf(AddressType.P2WPKH), watched)
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore keeps an empty type someone holds an address of`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        val watched = stubEmptyNodeTypes(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2PKH)

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore { settings.stopWatching(it - "taproot") }.isSuccess)

        assertEquals(setOf(AddressType.P2WPKH, AddressType.P2TR), watched)
        verify(lightningService, never()).removeAddressTypeFromMonitor(AddressType.P2TR)
    }

    @Test
    fun `a type a merge adds while the balances are checked after a restore stays on`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot")))
        val watched = stubEmptyNodeTypes(AddressType.P2WPKH, AddressType.P2TR)
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR)).thenAnswer {
            settings.update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor + "legacy") }
            AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL)
        }

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore { settings.stopWatching(it) }.isSuccess)

        assertEquals(listOf("nativeSegwit", "legacy"), settings.value.addressTypesToMonitor)
        assertEquals(setOf(AddressType.P2WPKH, AddressType.P2PKH), watched)
    }

    @Test
    fun `the node keeps or takes back a type a merge turns on again while empty ones are removed`() = test {
        startNodeForTesting()
        val settings = stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy")))
        val watched = stubEmptyNodeTypes(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2PKH)
        whenever(lightningService.removeAddressTypeFromMonitor(AddressType.P2TR)).thenAnswer {
            watched.remove(AddressType.P2TR)
            settings.update { it.copy(addressTypesToMonitor = it.addressTypesToMonitor + listOf("taproot", "legacy")) }
        }

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore { settings.stopWatching(it) }.isSuccess)

        assertEquals(setOf(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2PKH), watched)
        verify(lightningService, never()).removeAddressTypeFromMonitor(AddressType.P2PKH)
    }

    @Test
    fun `a change of the watched address types is announced once the node knows of it`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever(lightningService.addAddressTypeToMonitor(AddressType.P2TR))
            .thenThrow(RuntimeException("node refused")).thenReturn(Unit)

        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = true).isFailure)
        assertEquals(0, sut.monitoredTypesVersion.value)
        assertTrue(sut.setMonitoring(AddressType.P2TR, enabled = true).isSuccess)
        assertEquals(1, sut.monitoredTypesVersion.value)
        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isSuccess)
        assertEquals(2, sut.monitoredTypesVersion.value)
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore should keep types with balance`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 5_000uL, spendableSats = 5_000uL))

        val result = sut.pruneEmptyAddressTypesAfterRestore {}

        assertTrue(result.isSuccess)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore should not remove last native witness type`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "legacy",
                    addressTypesToMonitor = listOf("legacy", "nativeSegwit")
                )
            )
        )
        whenever(lightningService.getBalanceForAddressType(AddressType.P2WPKH))
            .thenReturn(AddressTypeBalance(totalSats = 0uL, spendableSats = 0uL))

        val result = sut.pruneEmptyAddressTypesAfterRestore {}

        assertTrue(result.isSuccess)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore keeps empty native SegWit when Taproot is selected`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "taproot",
                    addressTypesToMonitor = listOf("nativeSegwit", "taproot"),
                )
            )
        )

        val result = sut.pruneEmptyAddressTypesAfterRestore {}

        assertTrue(result.isSuccess)
        verify(lightningService, never()).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `pruneEmptyAddressTypesAfterRestore should skip when address type change in progress`() = test {
        startNodeForTesting()
        stubSettings(SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot")))
        // Start an address type change to set isChangingAddressType
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer { awaitCancellation() }
        val scope = CoroutineScope(testDispatcher)
        scope.async { sut.updateAddressType("taproot", listOf("taproot")) }
        testScheduler.advanceUntilIdle()

        val result = sut.pruneEmptyAddressTypesAfterRestore {}

        assertTrue(result.isSuccess)
        verify(lightningService, times(0)).removeAddressTypeFromMonitor(any())
    }

    @Test
    fun `setMonitoring changes no settings when the node refuses a type`() = test {
        startNodeForTesting()
        whenever(settingsStore.data).thenReturn(
            flowOf(
                SettingsData(
                    selectedAddressType = "nativeSegwit",
                    addressTypesToMonitor = listOf("nativeSegwit")
                )
            )
        )
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever(lightningService.addAddressTypeToMonitor(any()))
            .thenThrow(RuntimeException("service error"))

        val result = sut.setMonitoring(AddressType.P2TR, enabled = true)

        assertTrue(result.isFailure)
        verifyBlocking(settingsStore, never()) { update(any()) }
    }

    @Test
    fun `waitForProbeOutcome returns success when ProbeSuccessful arrives after subscription`() = test {
        val onEvent = startNodeAndCaptureEvents()

        val result = async { sut.waitForProbeOutcome(setOf(probePaymentA)) }
        onEvent(Event.ProbeSuccessful(paymentId = probePaymentA, paymentHash = probeHashA, routeFeeMsat = 123uL))

        val outcome = result.await().getOrThrow()
        assertIs<ProbeOutcome.Success>(outcome)
        assertEquals(probePaymentA, outcome.paymentId)
        assertEquals(probeHashA, outcome.paymentHash)
        assertEquals(123uL, outcome.routeFeeMsat)
    }

    @Test
    fun `waitForProbeOutcome returns cached success when event arrives before wait`() = test {
        val onEvent = startNodeAndCaptureEvents()
        onEvent(Event.ProbeSuccessful(paymentId = probePaymentA, paymentHash = probeHashA, routeFeeMsat = 123uL))

        val outcome = sut.waitForProbeOutcome(setOf(probePaymentA)).getOrThrow()

        assertIs<ProbeOutcome.Success>(outcome)
        assertEquals(probePaymentA, outcome.paymentId)
        assertEquals(probeHashA, outcome.paymentHash)
        assertEquals(123uL, outcome.routeFeeMsat)
    }

    @Test
    fun `waitForProbeOutcome returns last failure only after all tracked probes fail`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val result = async { sut.waitForProbeOutcome(setOf(probePaymentA, probePaymentB)) }

        onEvent(
            Event.ProbeFailed(
                paymentId = probePaymentA,
                paymentHash = probeHashA,
                shortChannelId = 1uL,
                routeFeeMsat = 123uL,
            )
        )
        onEvent(
            Event.ProbeFailed(
                paymentId = probePaymentB,
                paymentHash = probeHashB,
                shortChannelId = 990_718_250_873_192_449uL,
                routeFeeMsat = 456uL,
            )
        )

        val outcome = result.await().getOrThrow()
        assertIs<ProbeOutcome.Failure>(outcome)
        assertEquals(probePaymentB, outcome.paymentId)
        assertEquals(probeHashB, outcome.paymentHash)
        assertEquals("990718250873192449", outcome.shortChannelId)
        assertEquals(456uL, outcome.routeFeeMsat)
    }

    @Test
    fun `waitForProbeOutcome returns first success even when another path already failed`() = test {
        val onEvent = startNodeAndCaptureEvents()
        val result = async { sut.waitForProbeOutcome(setOf(probePaymentA, probePaymentB)) }

        onEvent(
            Event.ProbeFailed(
                paymentId = probePaymentA,
                paymentHash = probeHashA,
                shortChannelId = 1uL,
                routeFeeMsat = 123uL,
            )
        )
        onEvent(
            Event.ProbeSuccessful(
                paymentId = probePaymentB,
                paymentHash = probeHashB,
                routeFeeMsat = 456uL,
            )
        )

        val outcome = result.await().getOrThrow()
        assertIs<ProbeOutcome.Success>(outcome)
        assertEquals(probePaymentB, outcome.paymentId)
        assertEquals(probeHashB, outcome.paymentHash)
        assertEquals(456uL, outcome.routeFeeMsat)
    }

    @Test
    fun `waitForProbeOutcome does not hang on partial cached failures`() = test {
        val onEvent = startNodeAndCaptureEvents()
        onEvent(
            Event.ProbeFailed(
                paymentId = probePaymentA,
                paymentHash = probeHashA,
                shortChannelId = 1uL,
                routeFeeMsat = 123uL,
            )
        )

        val result = async { sut.waitForProbeOutcome(setOf(probePaymentA, probePaymentB)) }
        onEvent(
            Event.ProbeFailed(
                paymentId = probePaymentB,
                paymentHash = probeHashB,
                shortChannelId = 2uL,
                routeFeeMsat = 456uL,
            )
        )

        val outcome = result.await().getOrThrow()
        assertIs<ProbeOutcome.Failure>(outcome)
        assertEquals(probePaymentB, outcome.paymentId)
        assertEquals("2", outcome.shortChannelId)
        assertEquals(456uL, outcome.routeFeeMsat)
    }

    @Test
    fun `waitForProbeOutcome returns timeout error when no matching event arrives`() = test {
        startNodeAndCaptureEvents()

        val result = sut.waitForProbeOutcome(setOf(probePaymentA), timeout = 1.seconds)

        assertTrue(result.isFailure)
        assertIs<ProbeError.TimedOut>(result.exceptionOrNull())
    }

    @Test
    fun `stop clears probe cache`() = test {
        val onEvent = startNodeAndCaptureEvents()
        whenever(lightningService.stop()).thenReturn(Unit)
        onEvent(Event.ProbeSuccessful(paymentId = probePaymentA, paymentHash = probeHashA, routeFeeMsat = null))

        sut.stop()
        val result = sut.waitForProbeOutcome(setOf(probePaymentA), timeout = 1.seconds)

        assertTrue(result.isFailure)
        assertIs<ProbeError.TimedOut>(result.exceptionOrNull())
    }

    @Test
    fun `sendProbeForInvoice returns ProbeDispatch with payment IDs`() = test {
        startNodeForTesting()
        whenever(lightningService.sendProbes("lnbc1")).thenReturn(Result.success(setOf(probePaymentA, probePaymentB)))

        val result = sut.sendProbeForInvoice("lnbc1")

        assertTrue(result.isSuccess)
        assertEquals(setOf(probePaymentA, probePaymentB), result.getOrThrow().paymentIds)
    }

    @Test
    fun `sendProbeForInvoice delegates amount probes when sats are provided`() = test {
        startNodeForTesting()
        whenever(lightningService.sendProbesUsingAmount("lnbc1", 42_000uL))
            .thenReturn(Result.success(setOf(probePaymentA)))

        val result = sut.sendProbeForInvoice("lnbc1", amountSats = 42uL)

        assertTrue(result.isSuccess)
        assertEquals(setOf(probePaymentA), result.getOrThrow().paymentIds)
        verify(lightningService).sendProbesUsingAmount("lnbc1", 42_000uL)
    }

    @Test
    fun `sendProbeForNode delegates to keysend probe and returns payment IDs`() = test {
        startNodeForTesting()
        whenever(lightningService.sendKeysendProbe(probeNodeId, 42_000uL))
            .thenReturn(Result.success(setOf(probePaymentA)))

        val result = sut.sendProbeForNode(probeNodeId, amountSats = 42uL)

        assertTrue(result.isSuccess)
        assertEquals(setOf(probePaymentA), result.getOrThrow().paymentIds)
        verifyBlocking(lightningService) { sendKeysendProbe(probeNodeId, 42_000uL) }
    }

    @Test
    fun `probeReadiness reports ready with connected peer, usable channel and network graph`() = test {
        startNodeForTesting()
        val peer = PeerDetails(
            nodeId = probeNodeId,
            address = "1.2.3.4:9735",
            isConnected = true,
            isPersisted = true,
        )
        val channel = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
            nextOutboundHtlcLimitMsat = 2_000_000u,
        )
        whenever(lightningService.nodeId).thenReturn("node-1")
        whenever(lightningService.peers).thenReturn(listOf(peer))
        whenever(lightningService.channels).thenReturn(listOf(channel))
        whenever(lightningService.getNetworkGraphInfo())
            .thenReturn(NetworkGraphInfo(nodeCount = 1500, channelCount = 4200, latestRgsSyncTimestamp = 123u))
        sut.syncState()

        val readiness = sut.probeReadiness()

        assertTrue(readiness.ready)
        assertTrue(readiness.nodeRunning)
        assertTrue(readiness.syncHealthy)
        assertEquals("node-1", readiness.nodeId)
        assertEquals(1, readiness.connectedPeers)
        assertEquals(1, readiness.readyChannels)
        assertEquals(1, readiness.usableChannels)
        assertEquals(2_000uL, readiness.outboundCapacitySats)
        assertEquals(1500, readiness.graphNodeCount)
        assertEquals(4200, readiness.graphChannelCount)
        assertEquals(123u, readiness.latestRgsSyncTimestamp)
    }

    @Test
    fun `probeReadiness reports not ready when usable channel has no outbound capacity`() = test {
        startNodeForTesting()
        val peer = PeerDetails(
            nodeId = probeNodeId,
            address = "1.2.3.4:9735",
            isConnected = true,
            isPersisted = true,
        )
        val channel = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = true,
            nextOutboundHtlcLimitMsat = 0u,
        )
        whenever(lightningService.peers).thenReturn(listOf(peer))
        whenever(lightningService.channels).thenReturn(listOf(channel))
        whenever(lightningService.getNetworkGraphInfo())
            .thenReturn(NetworkGraphInfo(nodeCount = 1500, channelCount = 4200, latestRgsSyncTimestamp = 123u))
        sut.syncState()

        val readiness = sut.probeReadiness()

        assertFalse(readiness.ready)
        assertEquals(1, readiness.usableChannels)
        assertEquals(0uL, readiness.outboundCapacitySats)
    }

    @Test
    fun `probeReadiness reports not ready when channels are not usable`() = test {
        startNodeForTesting()
        val peer = PeerDetails(
            nodeId = probeNodeId,
            address = "1.2.3.4:9735",
            isConnected = true,
            isPersisted = true,
        )
        val channel = createChannelDetails().copy(
            isChannelReady = true,
            isUsable = false,
            nextOutboundHtlcLimitMsat = 0u,
        )
        whenever(lightningService.peers).thenReturn(listOf(peer))
        whenever(lightningService.channels).thenReturn(listOf(channel))
        whenever(lightningService.getNetworkGraphInfo())
            .thenReturn(NetworkGraphInfo(nodeCount = 1500, channelCount = 4200, latestRgsSyncTimestamp = 123u))
        sut.syncState()

        val readiness = sut.probeReadiness()

        assertFalse(readiness.ready)
        assertEquals(0, readiness.usableChannels)
        assertEquals(0uL, readiness.outboundCapacitySats)
    }

    @Test
    fun `start should not retry when node lifecycle state is Running`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(null)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)

        // lightningService.start() succeeds (state becomes Running at line 241)
        // lightningService.nodeId throws during syncState() (called at line 244, AFTER state = Running)
        whenever(lightningService.nodeId).thenThrow(RuntimeException("error during syncState"))

        val result = sut.start()

        // Defensive check: state is Running, so don't retry, return success
        assertTrue(result.isSuccess)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
        // Verify start was only called once (no retry)
        verify(lightningService, times(1)).start(anyOrNull(), any())
    }

    @Test
    fun `only a sync finished after the request counts as fresh`() {
        assertFalse(isOnchainSyncAfter(null, 0uL))
        assertFalse(isOnchainSyncAfter(1_800_000_000uL, 1_800_000_000uL))
        assertTrue(isOnchainSyncAfter(1_800_000_001uL, 1_800_000_000uL))
        // The requested sync's own success counts even when it finished in the same second.
        assertTrue(isOnchainSyncAfter(1_800_000_000uL, 1_800_000_000uL, requestedSyncSucceeded = true))
    }

    private suspend fun receiveWalletForSettlementTest(): WalletRepo {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever { cacheStore.update(any()) }.thenReturn(Unit)
        val hardware = mock<HwWalletRepo>()
        whenever(hardware.wallets).thenReturn(MutableStateFlow(persistentListOf()))
        val reservations = mock<PrivatePaykitAddressReservationRepo>()
        whenever { reservations.nextReusableReceiveAddress() }.thenReturn(Result.success("new-address"))
        whenever { reservations.isUnavailableForReusableReceive(any()) }.thenReturn(false)
        return WalletRepo(
            bgDispatcher = testDispatcher,
            keychain = keychain,
            coreService = coreService,
            settingsStore = settingsStore,
            lightningRepo = sut,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            deriveBalanceStateUseCase = mock(),
            wipeWalletUseCase = mock(),
            privatePaykitAddressReservationRepo = reservations,
            transferRepo = mock(),
            activityRepo = mock(),
            hwWalletRepo = hardware,
            connectionRecovery = connectionRecoveryFixture(settingsStore, vssClients = vssClients),
            wipeCoordinator = { mock() },
            profileRemovalStore = to.bitkit.data.ProfileRemovalStore.inMemoryForTesting(),
            sparkRepo = sparkRepo,
            sparkExitRepo = mock { on { state } doReturn MutableStateFlow(SparkExitState()) },
            backupRepo = mock { on { restoreInProgress } doReturn MutableStateFlow(false) },
            vssClients = vssClients,
            invoiceParser = { null },
        )
    }

    @Test
    fun `caller handler receives events emitted while another start holds the lifecycle lock`() = test {
        sut.setInitNodeLifecycleState()
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.sync()).thenReturn(Unit)
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        var nodeListener: NodeEventHandler? = null
        val startGate = CompletableDeferred<Unit>()
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer {
            @Suppress("UNCHECKED_CAST")
            nodeListener = it.arguments[1] as NodeEventHandler
            startGate.await()
        }
        val received = mutableListOf<Event>()
        val serviceHandler: NodeEventHandler = { received.add(it) }

        val foregroundStart = async { sut.start() }
        testScheduler.runCurrent()
        val serviceStart = async { sut.start(eventHandler = serviceHandler) }
        testScheduler.runCurrent()
        val event = Event.PaymentSuccessful("payment", "hash", "preimage", 10uL)
        requireNotNull(nodeListener).invoke(event)
        startGate.complete(Unit)
        assertTrue(foregroundStart.await().isSuccess)
        assertTrue(serviceStart.await().isSuccess)

        assertEquals(listOf<Event>(event), received)
    }

    @Test
    fun `produced lightning settlement survives a captured unpublished receive cache snapshot`() = test {
        val eventHandler = startNodeAndCaptureEvents()
        var cached = AppCacheData(
            onchainAddress = "cached-address",
            bolt11 = "cached-invoice",
            bolt11PaymentHash = "010203",
            bip21 = "bitcoin:cached-address?lightning=cached-invoice",
        )
        val snapshotCaptured = CompletableDeferred<Unit>()
        val releaseSnapshot = CompletableDeferred<Unit>()
        var cacheReads = 0
        whenever(cacheStore.data).thenReturn(
            flow {
                val snapshot = cached
                if (cacheReads++ == 0) {
                    snapshotCaptured.complete(Unit)
                    releaseSnapshot.await()
                }
                emit(snapshot)
            }
        )
        whenever(cacheStore.invalidateReceiveLightningInvoice("cached-invoice")).doSuspendableAnswer {
            cached = cached.invalidateReceiveLightningInvoice()
            true
        }
        whenever(coreService.activity).thenReturn(mock())
        val wallet = receiveWalletForSettlementTest()
        val actionablePaidUris = mutableListOf<String>()
        wallet.walletState.onEach {
            if (!it.isReceiveInvoiceUpdating && it.bip21.contains("cached-invoice")) {
                actionablePaidUris.add(it.bip21)
            }
        }.launchIn(backgroundScope)
        testScheduler.runCurrent()
        wallet.loadFromCache()
        snapshotCaptured.await()

        eventHandler(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL))
        eventHandler(Event.PaymentReceived("received", "010203", 1000uL, emptyList()))
        assertEquals("", cached.bolt11)
        releaseSnapshot.complete(Unit)
        testScheduler.runCurrent()

        assertEquals("", wallet.walletState.value.bolt11)
        assertFalse(wallet.walletState.value.bip21.contains("cached-invoice"))
        assertFalse(wallet.walletState.value.isReceiveInvoiceUpdating)
        assertTrue(actionablePaidUris.isEmpty())
        verify(cacheStore).invalidateReceiveLightningInvoice("cached-invoice")
    }

    @Test
    fun `produced address settlement survives a captured unpublished receive cache snapshot`() = test {
        val eventHandler = startNodeAndCaptureEvents()
        var cached = AppCacheData(onchainAddress = "cached-address", bip21 = "bitcoin:cached-address")
        val snapshotCaptured = CompletableDeferred<Unit>()
        val releaseSnapshot = CompletableDeferred<Unit>()
        var cacheReads = 0
        whenever(cacheStore.data).thenReturn(
            flow {
                val snapshot = cached
                if (cacheReads++ == 0) {
                    snapshotCaptured.complete(Unit)
                    releaseSnapshot.await()
                }
                emit(snapshot)
            }
        )
        whenever(cacheStore.invalidateReceiveOnchainAddress("cached-address")).doSuspendableAnswer {
            cached = cached.invalidateReceiveOnchainAddress()
            true
        }
        val details = mock<TransactionDetails>()
        val output = mock<TxOutput>()
        whenever(output.scriptpubkeyAddress).thenReturn("cached-address")
        whenever(details.outputs).thenReturn(listOf(output))
        val wallet = receiveWalletForSettlementTest()
        val actionablePaidUris = mutableListOf<String>()
        wallet.walletState.onEach {
            if (!it.isReceiveInvoiceUpdating && it.bip21.contains("cached-address")) {
                actionablePaidUris.add(it.bip21)
            }
        }.launchIn(backgroundScope)
        testScheduler.runCurrent()
        wallet.loadFromCache()
        snapshotCaptured.await()

        eventHandler(Event.OnchainTransactionReceived("txid", details))
        assertEquals("", cached.onchainAddress)
        releaseSnapshot.complete(Unit)
        testScheduler.runCurrent()

        assertEquals("new-address", wallet.walletState.value.onchainAddress)
        assertFalse(wallet.walletState.value.bip21.contains("cached-address"))
        assertFalse(wallet.walletState.value.isReceiveInvoiceUpdating)
        assertTrue(actionablePaidUris.isEmpty())
        verify(cacheStore).invalidateReceiveOnchainAddress("cached-address")
    }
}
