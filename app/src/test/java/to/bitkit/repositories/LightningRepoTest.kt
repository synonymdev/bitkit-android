package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.BlocktankException
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtInfoOnchain
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlException
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.Scanner
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentId
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletGate
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.ElectrumServer
import to.bitkit.models.PaymentEvent
import to.bitkit.models.PaymentFailureReason
import to.bitkit.models.TransactionSpeed
import to.bitkit.onchain.FakeCoreWallet
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainCoreSend
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainOpenWallet
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReader
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainToldReceipt
import to.bitkit.onchain.OnchainUnavailableCause
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.corePrepared
import to.bitkit.services.ActivityService
import to.bitkit.services.BlocktankService
import to.bitkit.services.CoreService
import to.bitkit.services.ElectrumProbeError
import to.bitkit.services.ElectrumProbeService
import to.bitkit.services.LightningService
import to.bitkit.services.LnurlService
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.test.idleSparkRepo
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

@OptIn(kotlin.time.ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class LightningRepoTest : BaseUnitTest() {
    private val onchainStarter = idleOnchainStarter()

    private lateinit var sut: LightningRepo

    private val lightningService = mock<LightningService>()
    private val sendPreparer = mock<SendPreparer>()
    private val onchainBackend = mock<OnchainBackend>()
    private val onchainReader = mock<OnchainReader>()
    private val sparkRepo = idleSparkRepo()
    private val settingsStore = mock<SettingsStore>()
    private val coreService = mock<CoreService>()
    private val keychain = mock<Keychain>()
    private val cacheStore = mock<CacheStore>()
    private val storedPayments = mock<StoredLightningPayments>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val onchainSendAttemptStore = mock<OnchainSendAttemptStore>()
    private val lnurlService = mock<LnurlService>()
    private val onchainReadiness = readyOnchainReadiness()
    private val vssClients = VssClientCoordinator()
    private val electrumProbeService = mock<ElectrumProbeService>()
    private val invoiceHash = "010203"

    private val walletGate = WalletGate(keychain, ProfileRemovalStore.inMemoryForTesting())

    @Before
    fun setUp() = runBlocking {
        whenever { electrumProbeService.probe(any(), any()) }.thenReturn(Result.success(Unit))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(coreService.decode(any())).thenReturn(Scanner.Lightning(lightningInvoice("bolt11")))
        whenever(storedPayments.refusal(any(), anyOrNull(), any())).thenReturn(null)
        whenever(storedPayments.status(any())).thenReturn(StoredLightningPayment.NotKnown)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        whenever(blocktank.info(any())).thenReturn(null)
        sut = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = onchainReadiness,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = onchainSendAttemptStore,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
    }

    @Test
    fun `savings can spend nothing until they are complete`() = test {
        whenever(onchainBackend.balance()).thenReturn(OnchainBalance(totalSats = 5_000uL, spendableSats = 4_000uL))
        whenever(onchainBackend.pendingBroadcasts()).thenReturn(emptyList())
        assertEquals(4_000uL, sut.getOnchainBalance().getOrThrow().spendableSats)

        listOf(
            OnchainWalletPhase.CatchingUp,
            OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER),
        ).forEach { phase ->
            onchainReadiness.update { it.copy(phase = phase) }

            val expected = OnchainBalance(totalSats = 5_000uL, spendableSats = 0uL)
            assertEquals(expected, sut.getOnchainBalance().getOrThrow())
            assertEquals(expected, sut.getSavingsReading())
        }
    }

    @Test
    fun `a fee that can't be priced falls back to a placeholder only when allowed`() = test {
        val rates = FeeRates(fast = 7u, mid = 4u, slow = 1u)
        whenever(onchainBackend.totalFee(any(), any(), any(), anyOrNull()))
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

        sut.followRecoveredSparkFunding(funding)
        sut.followRecoveredSparkFunding(funding.copy(evidence = OnchainSendEvidence.Observed, orderId = "order"))
        verify(sparkRepo, never()).handOverDeposit(any(), any(), any())

        // Another transaction than the ones built here can have paid less
        sut.followRecoveredSparkFunding(funding.copy(evidence = OnchainSendEvidence.Observed, paidAmountSats = 900uL))

        verify(sparkRepo).handOverDeposit(txid, 900uL)
    }

    @Test
    fun `an accepted spark funding is handed to spark before every path that finishes it, also beside its screen`() =
        test {
            val txid = "ab".repeat(32)
            val funding = pendingSendAttempt()
                .copy(isTransfer = true, txid = txid, evidence = OnchainSendEvidence.Accepted)
            val activityService = mock<ActivityService>()
            whenever(coreService.activity).thenReturn(activityService)
            whenever(activityService.getOnchainActivityByTxId(any(), any())).thenReturn(mock())
            whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
            whenever(onchainSendAttemptStore.current()).thenReturn(funding)
            whenever(onchainBackend.broadcastStatus(any())).thenReturn(walletFee(141uL))
            val steps = mutableListOf<String>()
            whenever(sparkRepo.handOverDeposit(any(), any(), any())).doSuspendableAnswer {
                delay(1.seconds)
                steps += "saved ${it.arguments[1]}"
                Unit
            }
            whenever(onchainSendAttemptStore.markLocalFollowupComplete(any(), any())).doSuspendableAnswer {
                steps += "marked"
                Unit
            }

            sut.completeAcceptedOrdinaryFollowup(txid)
            assertEquals(listOf("saved 1000", "marked"), steps)

            sut.completeAcceptedTransferFollowup(orderId = null, txid = txid)
            assertEquals(4, steps.size)

            steps.clear()
            sut.followFundingOnScreen(funding.attemptId, isFollowed = true)
            sut.completeAcceptedOrdinaryFollowup(txid)
            assertEquals(listOf("saved 1000", "marked"), steps)

            steps.clear()
            whenever(sparkRepo.handOverDeposit(any(), any(), any())).doSuspendableAnswer { error("no spark") }
            sut.completeAcceptedOrdinaryFollowup(txid)
            assertEquals(listOf("marked"), steps)
        }

    @Test
    fun `a sub-sat withdrawal amount never gets a spark invoice for a different amount`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)

        for (amountMsats in listOf(222_538uL, 999uL)) {
            assertIs<SubSatAmountUnsupportedError>(sut.createInvoiceMsats(amountMsats, "withdraw").exceptionOrNull())
        }

        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
    }

    @Test
    fun `a whole-sat withdrawal amount is received on spark at its exact amount`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(anyOrNull(), any(), any())).thenReturn(Result.success("spark-invoice"))

        assertEquals("spark-invoice", sut.createInvoiceMsats(222_000uL, "withdraw").getOrThrow())

        verify(sparkRepo).createInvoice(eq(222uL), eq("withdraw"), any())
    }

    private suspend fun sparkEvent(event: PaymentEvent) {
        @Suppress("UNCHECKED_CAST")
        (sparkRepo.paymentEvents as MutableSharedFlow<PaymentEvent>).emit(event)
    }

    @Test
    fun `a payment spark received reaches the payment events`() = test {
        val events = mutableListOf<PaymentEvent>()
        backgroundScope.launch { sut.paymentEvents.collect { events += it } }
        runCurrent()
        val received = PaymentEvent.Received("hash", "hash", 1_000_000uL)

        sparkEvent(received)
        runCurrent()

        assertTrue(received in events)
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
            saveWalletSeed = mock(),
            onchainReadiness = onchainReadiness,
            onchainStarter = { idleOnchainStarter() },
            clock = Clock.System,
        )
    }

    @Test
    fun `produced lightning settlement survives a captured unpublished receive cache snapshot`() = test {
        runCurrent()
        var cached = AppCacheData(
            onchainAddress = "cached-address",
            bolt11 = "cached-invoice",
            bolt11PaymentHash = "010203",
            bip21 = "bitcoin:cached-address?lightning=cached-invoice",
        )
        val snapshotCaptured = CompletableDeferred<Unit>()
        val releaseSnapshot = CompletableDeferred<Unit>()
        // While loading, the balance is read first and the receive request second
        var readsUntilCaptured = 0
        whenever(cacheStore.data).thenReturn(
            flow {
                val snapshot = cached
                if (readsUntilCaptured > 0 && --readsUntilCaptured == 0) {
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
        readsUntilCaptured = 2
        wallet.loadFromCache()
        snapshotCaptured.await()

        sparkEvent(PaymentEvent.Received("received", "010203", 1000uL))
        runCurrent()
        assertEquals("", cached.bolt11)
        releaseSnapshot.complete(Unit)
        testScheduler.runCurrent()

        assertEquals("", wallet.walletState.value.bolt11)
        assertFalse(wallet.walletState.value.bip21.contains("cached-invoice"))
        assertFalse(wallet.walletState.value.isReceiveInvoiceUpdating)
        assertTrue(actionablePaidUris.isEmpty())
        verify(cacheStore).invalidateReceiveLightningInvoice("cached-invoice")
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
    fun `PaymentReceived invalidates the cached invoice without decoding during event handling`() = test {
        val bolt11 = "lnbc1"
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        whenever(coreService.decode(bolt11)).thenThrow(IllegalStateException("decoder unavailable"))
        whenever(cacheStore.invalidateReceiveLightningInvoice(bolt11)).thenReturn(true)
        runCurrent()
        val event = PaymentEvent.Received("payment-id", "010203", 1_000uL)
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        sparkEvent(event)

        verify(cacheStore).invalidateReceiveLightningInvoice(bolt11)
        verify(coreService, never()).decode(bolt11)
        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertEquals(
            SettledReceiveInvoice(bolt11 = bolt11),
            update.settledReceiveInvoice,
        )
    }

    @Test
    fun `PaymentReceived preserves a cached invoice with a different payment hash`() = test {
        val bolt11 = "lnbc1"
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        runCurrent()
        val event = PaymentEvent.Received("payment-id", "different-payment-hash", 1_000uL)

        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        sparkEvent(event)

        verify(cacheStore, never()).invalidateReceiveLightningInvoice(any())
        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertNull(update.settledReceiveInvoice)
    }

    @Test
    fun `a paid receive address is forgotten, and one the user was told about stays saved`() = test {
        whenever { cacheStore.invalidateReceiveOnchainAddress(any()) }.thenReturn(true)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = "shown")))
        assertNull(sut.invalidatePaidReceiveAddress(listOf("other")))
        assertEquals("shown", sut.invalidatePaidReceiveAddress(listOf("other", "shown")))
        verify(cacheStore).invalidateReceiveOnchainAddress("shown")

        val told = AppCacheData(onchainAddress = "told", toldOnchainReceipts = listOf(OnchainToldReceipt("told", 7uL)))
        whenever(cacheStore.data).thenReturn(flowOf(told))
        assertEquals("told", sut.invalidatePaidReceiveAddress(listOf("told")))
        verify(cacheStore, never()).invalidateReceiveOnchainAddress("told")
    }

    @Test
    fun `PaymentReceived does not publish settlement when cache invalidation fails`() = test {
        val bolt11 = "lnbc1"
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = bolt11, bolt11PaymentHash = "010203"))
        )
        whenever(
            cacheStore.invalidateReceiveLightningInvoice(bolt11)
        ).thenThrow(
            IllegalStateException("disk unavailable")
        )
        runCurrent()
        val event = PaymentEvent.Received("payment-id", "010203", 1_000uL)
        val publishedUpdate = async { sut.nodeEventUpdates.first() }

        sparkEvent(event)

        val update = publishedUpdate.await()
        assertEquals(event, update.event)
        assertNull(update.settledReceiveInvoice)
    }

    @Test
    fun `pending wallet recovery blocks new receiving data`() = test {
        whenever(onchainBackend.newAddress(anyOrNull(), any()))
            .thenReturn(OnchainAddress("address", 0u, OnchainKeychain.RECEIVE))
        for (marker in listOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE, Keychain.Key.USDT_PENDING_BACKUP_RESTORE)) {
            whenever(keychain.exists(marker.name)).thenReturn(true)
            assertIs<WalletBackupRestorePendingError>(sut.newAddress().exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.newAddressInfoForType(AddressType.P2WPKH).exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.createInvoice(description = "test").exceptionOrNull())
            assertIs<WalletBackupRestorePendingError>(sut.createInvoiceMsats(1000uL, "test").exceptionOrNull())
            assertTrue(sut.revealReceiveAddresses(505, AddressType.P2WPKH).isSuccess)
            whenever(keychain.exists(marker.name)).thenReturn(false)
        }
        verify(onchainBackend, never()).newAddress(anyOrNull(), any())
        assertEquals("address", sut.newAddress().getOrThrow())
    }

    @Test
    fun `closing an attempt whose coins went elsewhere drops what was staged for its transactions`() = test {
        val first = "ab".repeat(32)
        val second = "cd".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Unknown,
            txid = second,
            candidateTxids = listOf(first, second),
        )
        whenever(onchainSendAttemptStore.closeSpentElsewhere(eq(attempt), any())).thenReturn(false, true)
        whenever(preActivityMetadataRepo.deletePreActivityMetadata(any())).thenReturn(Result.success(Unit))

        assertFalse(sut.closeOnchainSendSpentElsewhere(attempt) { true })
        verify(preActivityMetadataRepo, never()).deletePreActivityMetadata(any())

        assertTrue(sut.closeOnchainSendSpentElsewhere(attempt) { true })
        verify(preActivityMetadataRepo).deletePreActivityMetadata(first)
        verify(preActivityMetadataRepo).deletePreActivityMetadata(second)
    }

    @Test
    fun `pending wallet recovery prevents spark payment dispatch`() = test {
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

    @Test
    fun `a payment request's spark send checks its authorization again right before sending`() = test {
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
    fun `of two overlapping spark sends of one invoice only one reaches spark`() = test {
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
                    overlapping = sut.payInvoice("bolt11", 1_000uL)
                }
                invoiceHash
            }
        }

        sut.payInvoice("bolt11", 1_000uL).getOrThrow()

        assertIs<PaymentPendingException>(overlapping?.exceptionOrNull(), "Spark sent an invoice it is sending")
        assertEquals(1, sends)
    }

    @Test
    fun `of two sends of an invoice the one that starts while the first reads it goes out alone`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        var recorded = 0L
        whenever(sparkRepo.sendRecordMark()).thenAnswer { recorded }
        whenever(sparkRepo.hasRecordedSendSince(any(), anyOrNull())).thenAnswer { recorded > it.getArgument<Long>(0) }
        val isRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(coreService.decode(any())).doSuspendableAnswer {
            if (reads++ == 0) isRead.await()
            Scanner.Lightning(lightningInvoice("bolt11"))
        }
        var sends = 0
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            runSuspendCatching {
                check(authorizeSend())
                sends++
                recorded++
                invoiceHash
            }
        }

        val first = async { sut.payInvoice("bolt11", 1_000uL) }
        runCurrent()
        assertEquals(invoiceHash, sut.payInvoice("bolt11", 1_000uL).getOrThrow())
        isRead.complete(Unit)

        assertIs<PaymentPendingException>(first.await().exceptionOrNull())
        assertEquals(1, sends)
    }

    @Test
    fun `a spark send of an invoice spark recorded since its checks is refused at submission`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        // An earlier Spark send of the invoice was recorded after this send's checks passed, and is still pending.
        whenever(sparkRepo.hasRecordedSendSince(any(), anyOrNull())).thenReturn(true)
        whenever(sparkRepo.lightningSend(invoiceHash))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.PENDING, null))
        var isSent = false
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            val authorizeSend = it.getArgument<suspend () -> Boolean>(4)
            runSuspendCatching {
                isSent = authorizeSend()
                invoiceHash
            }
        }

        val result = sut.payInvoice("bolt11", 1_000uL)

        assertIs<PaymentPendingException>(result.exceptionOrNull(), "Spark sent an invoice it sent meanwhile")
        assertFalse(isSent)
    }

    @Test
    fun `an earlier send refuses a new one before anything reaches spark`() = test {
        var isAsked = false
        whenever(storedPayments.refusal(eq(invoiceHash), anyOrNull(), any()))
            .thenReturn(EarlierSend.Pending(invoiceHash), EarlierSend.Paid(invoiceHash))

        val pending = sut.payInvoice("bolt11", 1_000uL) { true.also { isAsked = true } }
        val paid = sut.payInvoice("bolt11", 1_000uL) { true.also { isAsked = true } }

        assertEquals(invoiceHash, assertIs<PaymentPendingException>(pending.exceptionOrNull()).paymentHash)
        assertEquals(invoiceHash, paid.getOrThrow())
        assertFalse(isAsked)
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an earlier send is checked with the invoice's own expiry and what spark holds of it`() = test {
        whenever(coreService.decode(any()))
            .thenReturn(Scanner.Lightning(lightningInvoice("bolt11").copy(timestampSeconds = 1_000uL)))
        whenever(sparkRepo.lightningSend(invoiceHash)).thenReturn(SparkLightningSend.NotFound)
        var spark: SparkLightningSend? = null
        whenever(storedPayments.refusal(any(), anyOrNull(), any())).doSuspendableAnswer {
            spark = it.getArgument<suspend () -> SparkLightningSend>(2)()
            EarlierSend.Pending(invoiceHash)
        }

        sut.payInvoice("bolt11", 1_000uL)

        verify(storedPayments).refusal(eq(invoiceHash), eq(4_600L), any())
        assertEquals(SparkLightningSend.NotFound, spark)
    }

    @Test
    fun `an invoice that cannot be read is held as pending`() = test {
        whenever(coreService.decode(any())).thenThrow(IllegalStateException("undecodable"))

        val pending = assertIs<PaymentPendingException>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())

        assertNull(pending.paymentHash, "the invoice is not passed on as a hash")
        verify(sparkRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a spark payment waits for nothing`() = test {
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success(invoiceHash))

        assertEquals(invoiceHash, sut.payInvoice("bolt11", 1_000uL).getOrThrow())

        assertEquals(0L, currentTime)
    }

    @Test
    fun `a stored paid payment settles a send that spark lists as failed or not at all`() = test {
        val failed = PaymentEvent.Failed(invoiceHash, invoiceHash, PaymentFailureReason.UNEXPECTED_ERROR)
        whenever(storedPayments.status(invoiceHash)).thenReturn(StoredLightningPayment.Paid(1_000uL, 2uL, null))

        for (event in listOf(null, failed)) {
            whenever(sparkRepo.settledSendEvent(invoiceHash)).thenReturn(event)
            val settled = assertIs<PaymentEvent.Successful>(sut.settledSparkSendEvent(invoiceHash))
            assertEquals(2_000uL, settled.feePaidMsat)
        }

        whenever(storedPayments.status(invoiceHash)).thenReturn(StoredLightningPayment.Pending)
        assertEquals(failed, sut.settledSparkSendEvent(invoiceHash))
    }

    @Test
    fun `the wait for spark ends when it runs, has nothing to wait for, or after its limit`() = test {
        val state = MutableStateFlow(SparkState(isSupported = true))
        whenever(sparkRepo.state).thenReturn(state)
        assertTrue(sut.isSparkNotReady())

        val wait = async { sut.awaitSparkReady() }
        runCurrent()
        assertFalse(wait.isCompleted)
        state.value = SparkState(isSupported = true, isReady = true)
        runCurrent()
        assertTrue(wait.isCompleted)
        assertFalse(sut.isSparkNotReady())

        val ended = listOf(
            SparkState(isSupported = false),
            SparkState(isSupported = true, isExiting = true),
            SparkState(isSupported = true, hasStartFailed = true),
        )
        for (end in ended) {
            state.value = end
            sut.awaitSparkReady()
        }
        assertEquals(0L, currentTime)

        state.value = SparkState(isSupported = true)
        sut.awaitSparkReady()
        assertEquals(15.seconds.inWholeMilliseconds, currentTime)
    }

    @Test
    fun `an invoice spark did not make needs replacing once spark receives`() = test {
        whenever(sparkRepo.madeInvoice("other", "hash")).thenReturn(false)
        whenever(sparkRepo.madeInvoice("spark", "hash")).thenReturn(true)
        assertFalse(sut.needsSparkInvoice("other", "hash"))
        whenever(sparkRepo.canReceive()).thenReturn(true)

        assertTrue(sut.needsSparkInvoice("other", "hash"))
        assertFalse(sut.needsSparkInvoice("spark", "hash"))
    }

    @Test
    fun `an invoice spark cannot make fails at once`() = test {
        whenever(sparkRepo.createInvoice(anyOrNull(), any(), any()))
            .thenReturn(Result.failure(SparkError.SendRefused("no spark")))

        assertIs<SparkError.SendRefused>(sut.createInvoice(1_000uL, "test").exceptionOrNull())
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a routing fee is the one spark asks`() = test {
        whenever(sparkRepo.estimateFeeSats("bolt11", null)).thenReturn(Result.success(2uL))
        whenever(sparkRepo.estimateFeeSats("bolt11", 1_000uL)).thenReturn(Result.success(3uL))

        assertEquals(2uL, sut.estimateRoutingFees("bolt11").getOrThrow())
        assertEquals(3uL, sut.estimateRoutingFeesForAmount("bolt11", 1_000uL).getOrThrow())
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
                invoiceHash
            }
        }
    }

    @Test
    fun `a spark send refused for an earlier spark send that settled first returns its outcome`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        // The earlier Spark send of the invoice was recorded after this send's checks passed, and completed first.
        stubSparkSendRefusedForARecordedOne()
        whenever(sparkRepo.lightningSend(invoiceHash))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "p"))

        assertEquals(invoiceHash, sut.payInvoice("bolt11", 1_000uL).getOrThrow(), "a paid send left its caller pending")

        whenever(sparkRepo.lightningSend(invoiceHash))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))

        assertIs<SparkError.SendRefused>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
    }

    @Test
    fun `a spark send refused over a failed spark row stays pending while a spark retry is in flight`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        stubSparkSendRefusedForARecordedOne()
        // A retry recorded since the checks is still inside its send call, over an earlier attempt's failed row.
        whenever(sparkRepo.lightningSend(invoiceHash))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        whenever(sparkRepo.isSendInFlight(invoiceHash)).thenReturn(true)

        assertIs<PaymentPendingException>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
    }

    @Test
    fun `a spark send refused over a failed spark row stays pending when a send ends or starts during its read`() =
        test {
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            stubSparkSendRefusedForARecordedOne()
            var isInFlight = true
            whenever(sparkRepo.isSendInFlight(invoiceHash)).thenAnswer { isInFlight }
            // The competing retry completes and is released while the older attempt's failed row is read.
            whenever(sparkRepo.lightningSend(invoiceHash)).doSuspendableAnswer {
                isInFlight = false
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            assertIs<PaymentPendingException>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull(), "a send that ended")

            // Another retry starts and ends while the row is read.
            whenever(sparkRepo.lightningSend(invoiceHash)).doSuspendableAnswer {
                recordSparkSend()
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            val retried = sut.payInvoice("bolt11", 1_000uL)
            assertIs<PaymentPendingException>(retried.exceptionOrNull(), "a send that started")
        }

    @Test
    fun `a spark send refused over a failed spark row stays pending when a send records as its mark is read`() =
        test {
            whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
            stubSparkSendRefusedForARecordedOne()
            var isInFlight = false
            whenever(sparkRepo.isSendInFlight(invoiceHash)).thenAnswer { isInFlight }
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
            whenever(sparkRepo.lightningSend(invoiceHash)).doSuspendableAnswer {
                isInFlight = false
                SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
            }

            assertIs<PaymentPendingException>(sut.payInvoice("bolt11", 1_000uL).exceptionOrNull())
        }

    @Test
    fun `spark payment without a fee limit keeps to the default one`() = test {
        whenever(sparkRepo.canSend(1_000uL)).thenReturn(true)
        whenever(sparkRepo.payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success("hash"))

        sut.payInvoice("invoice", 1_000uL).getOrThrow()

        verify(sparkRepo).payInvoice(eq("invoice"), eq(1_000uL), isNull(), eq(60_000uL), any())
    }

    @Test
    fun `restore beginning during spark payment authorization prevents dispatch`() = test {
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
    fun `unreadable restore admission fails closed`() = test {
        val failure = IllegalStateException("Keychain unavailable")
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenThrow(failure)
        assertEquals(failure, sut.newAddress().exceptionOrNull())
        verify(onchainBackend, never()).newAddress(anyOrNull(), any())
    }

    @Test
    fun `recreated repository retains durable recovery admission`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        repeat(2) {
            setUp()
            assertIs<WalletBackupRestorePendingError>(sut.newAddress().exceptionOrNull())
        }
        verify(onchainBackend, never()).newAddress(anyOrNull(), any())
    }

    @Test
    fun `pending restore blocks explicit recovery and fee mutations`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        val results = listOf(
            sut.retryOriginalOnchainSend("attempt", "wallet", 1uL, mock()) { error("Must not authorize") },
            sut.prepareBoost("txid", 1uL, isChild = false),
            sut.prepareBoost("txid", 1uL, isChild = true),
            sut.sendBoost("txid", preparedOutcome(OnchainSendOutcome.Accepted("replacement"))),
        )
        results.forEach { assertIs<WalletBackupRestorePendingError>(it.exceptionOrNull()) }
        assertFailsWith<WalletBackupRestorePendingError> {
            sut.onchainSendWallet.prepareCancel(pendingSendAttempt())
        }
        verify(onchainBackend, never()).prepareCancel(any())
    }

    @Test
    fun `a transaction of the open send is boosted by neither call, and any other is`() = test {
        val open = "ab".repeat(32)
        val attempt = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Unknown,
            txid = open,
            candidateTxids = listOf(open),
        )
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        val replacement = preparedOutcome(OnchainSendOutcome.Accepted("replacement"))
        val child = preparedOutcome(OnchainSendOutcome.Accepted("child"))
        whenever(onchainBackend.prepareBumpFeeByRbf(any(), any())).thenReturn(replacement)
        whenever(onchainBackend.prepareAccelerateByCpfp(any(), any())).thenReturn(child)
        whenever(onchainBackend.sendBoost(any(), any())).doSuspendableAnswer {
            it.getArgument<PreparedOnchainSend>(0).broadcast()
        }

        for (isChild in listOf(false, true)) {
            val refused = sut.prepareBoost(open.uppercase(), 5uL, isChild).exceptionOrNull()
            assertIs<OnchainSendBlockedError>(refused)
        }
        // A send can become the open one between the fee shown and the swipe
        assertIs<OnchainSendBlockedError>(sut.sendBoost(open, replacement).exceptionOrNull())
        verify(onchainBackend, never()).prepareBumpFeeByRbf(any(), any())
        verify(onchainBackend, never()).prepareAccelerateByCpfp(any(), any())
        verify(onchainBackend, never()).sendBoost(any(), any())

        val bump = sut.prepareBoost("other", 5uL, isChild = false).getOrThrow()
        assertEquals(OnchainSendOutcome.Accepted("replacement"), sut.sendBoost("other", bump).getOrThrow())
        // Once the send is accepted its transaction is boosted like any other.
        whenever(onchainSendAttemptStore.current())
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted))
        val accepted = sut.prepareBoost(open, 5uL, isChild = true).getOrThrow()
        assertEquals(OnchainSendOutcome.Accepted("child"), sut.sendBoost(open, accepted).getOrThrow())
        verify(onchainBackend).prepareAccelerateByCpfp(open, 5uL)
    }

    @Test
    fun `a fee that the wallet cannot tell is no error`() = test {
        whenever(onchainBackend.feePaidBy("known")).thenReturn(210uL)
        whenever(onchainBackend.feePaidBy("lost")).doSuspendableAnswer { error("wallet closed") }

        assertEquals(210uL, sut.onchainFeePaidBy("known"))
        assertNull(sut.onchainFeePaidBy("lost"))
    }

    @Test
    fun `a request's payment found paid short is finished as an ordinary send with the paid amount`() = test {
        val winner = "99".repeat(32)
        val first = "ab".repeat(32)
        val attempt = pendingSendAttempt().copy(
            requestId = PaykitPaymentRequestId("request", "payer", "receiver"),
            payerIdentity = "payer",
            evidence = OnchainSendEvidence.Observed,
            txid = winner,
            originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
            candidateTxids = listOf(first, winner),
            candidateMiningFees = mapOf(first to 141uL, winner to 300uL),
            paidAmountSats = 400uL,
        )
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(winner, attempt.walletId)).thenReturn(mock())

        assertEquals(attempt, sut.settleOnchainSend())

        // The amount that was really paid, the fee the wallet told, and no rate.
        verify(activityService).createSentOnchainActivityFromSendResult(
            winner,
            attempt.address,
            400uL,
            300uL,
            0uL,
            false,
            null,
            attempt.walletId,
        )
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)

        // Paid in full, the request waits for its proof and is not finished here.
        clearInvocations(onchainSendAttemptStore)
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt.copy(paidAmountSats = null))
        sut.settleOnchainSend()
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
    }

    @Test
    fun `restore beginning after release preparation prevents broadcast`() = test {
        val attempt = pendingSendAttempt()
        var broadcasts = 0
        val native = PreparedOnchainSend(preparedOutcome(OnchainSendOutcome.Accepted("release")).receipt) {
            broadcasts++
            OnchainSendOutcome.Accepted("release")
        }
        whenever(onchainBackend.prepareCancel(attempt)).thenReturn(native)
        val prepared = sut.onchainSendWallet.prepareCancel(attempt)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        repeat(2) {
            assertFailsWith<WalletBackupRestorePendingError> { prepared.broadcast() }
        }
        assertEquals(0, broadcasts)
    }

    @Test
    fun `newAddress opens the wallet`() = test {
        val testAddress = "test_address"
        whenever(onchainBackend.newAddress(anyOrNull(), any()))
            .thenReturn(OnchainAddress(testAddress, 0u, OnchainKeychain.RECEIVE))

        val result = sut.newAddress()
        assertEquals(testAddress, result.getOrNull())
        assertEquals(testAddress, result.getOrNull())
    }

    @Test
    fun `an address for a contact is asked for as one`() = test {
        val account = OnchainAccount(AddressType.P2WPKH)
        whenever(onchainBackend.newAddress(account, isForContact = true))
            .thenReturn(OnchainAddress("contact", 1u, OnchainKeychain.RECEIVE))
        whenever(onchainBackend.newAddress(account, isForContact = false))
            .thenReturn(OnchainAddress("receive", 2u, OnchainKeychain.RECEIVE))

        assertEquals("contact", sut.newAddressInfoForType(AddressType.P2WPKH, isForContact = true).getOrThrow().address)
        assertEquals("receive", sut.newAddressInfoForType(AddressType.P2WPKH).getOrThrow().address)
    }

    @Test
    fun `spark invoice is made at once`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(1_000uL, "test", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoice(1_000uL, "test").getOrThrow())

        assertEquals(0L, currentTime)
    }

    @Test
    fun `spark withdrawal invoice is made at once`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.createInvoice(222uL, "withdraw", 86_400u)).thenReturn(Result.success("spark"))

        assertEquals("spark", sut.createInvoiceMsats(222_000uL, "withdraw").getOrThrow())

        assertEquals(0L, currentTime)
    }

    @Test
    fun `a withdrawal callback waits for the wallet restore`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        val result = sut.requestLnurlWithdraw("k1", "https://lnurl.test/withdraw", "lnbcrt1")

        assertIs<WalletBackupRestorePendingError>(result.exceptionOrNull())
        verify(lnurlService, never()).requestLnurlWithdraw(any())
    }

    @Test
    fun `spark invoice needs the wallet restore complete`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        assertIs<WalletBackupRestorePendingError>(sut.createInvoice(description = "test").exceptionOrNull())
        verify(sparkRepo, never()).createInvoice(anyOrNull(), any(), any())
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
    fun `canSend is what spark can do`() = test {
        whenever(sparkRepo.canSend(5_000uL)).thenReturn(true)

        assertTrue(sut.canSend(5_000uL))
        assertFalse(sut.canSend(5_001uL))
        assertFalse(sut.canReceive())
    }

    @Test
    fun `the support log gets the balance`() = test {
        val savings = OnchainBalance(80_000uL, 80_000uL)
        whenever(onchainReader.balance()).thenReturn(savings)
        assertEquals(savings, sut.getSupportBalance())

        whenever(onchainReader.balance()).thenReturn(null)
        assertNull(sut.getSupportBalance())
    }

    @Test
    fun `the confirmations of a transaction count from its block`() = test {
        val heights = mapOf("aa" to 0u, "bb" to 100u, "cc" to 105u)
        whenever(onchainReader.confirmationHeights(any())).thenAnswer {
            it.getArgument<Collection<String>>(0).mapNotNull { txid ->
                heights[txid.lowercase()]?.let { height -> txid to height }
            }.toMap()
        }
        val confirmedTxid = "BB"

        assertNull(sut.onchainConfirmations(confirmedTxid), "no block is known yet")
        assertEquals(0u, sut.onchainConfirmations("aa"), "needs no block")

        whenever(onchainReader.tipHeight()).thenReturn(103u)
        assertEquals(4u, sut.onchainConfirmations(confirmedTxid))
        assertEquals(0u, sut.onchainConfirmations("cc"), "a block above the tip")
        assertNull(sut.onchainConfirmations("dd"), "not listed")

        whenever(onchainReader.confirmationHeights(any())).thenReturn(null)
        assertNull(sut.onchainConfirmations("aa"), "the wallet is closed")
    }

    @Test
    fun `what the wallet lists is unknown until it synced once`() = test {
        whenever(onchainReader.confirmationHeights(any())).thenReturn(mapOf("aa" to 0u))
        onchainReadiness.update { it.copy(syncedOnce = false) }
        assertNull(sut.onchainConfirmations("aa"))

        onchainReadiness.update { it.copy(syncedOnce = true) }
        assertEquals(0u, sut.onchainConfirmations("aa"))
    }

    @Test
    fun `canReceive is what spark can do`() = test {
        whenever(sparkRepo.canReceive()).thenReturn(true)

        assertTrue(sut.canReceive())
    }

    @Test
    fun `wipeStorage deletes spark's data and ends the recovery mode only then`() = test {
        sut.setRecoveryMode(true)
        whenever(sparkRepo.wipe(0)).thenReturn(Result.failure(AppError("disk")))
        assertTrue(sut.wipeStorage(0).isFailure)
        assertTrue(sut.isInRecoveryMode)

        whenever(sparkRepo.wipe(0)).thenReturn(Result.success(Unit))
        assertTrue(sut.wipeStorage(0).isSuccess)
        assertFalse(sut.isInRecoveryMode)
    }

    @Test
    fun `a wipe that began or ran since ends what works for the wallet of before`() = test {
        val isSameWallet = sut.notWipedSinceNow()
        assertTrue(isSameWallet())

        sut.setWiping(true)
        verify(sparkRepo).setWiping(true)
        assertFalse(isSameWallet())
        assertFalse(sut.notWipedSinceNow()())

        sut.wipeStorage(0)
        sut.setWiping(false)
        assertFalse(isSameWallet())
        assertTrue(sut.notWipedSinceNow()())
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
            sendPreparer.prepare(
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
            )
        }
            .thenReturn(attempt)
        whenever { onchainSendAttemptStore.recordOutcome(any(), any(), any()) }
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = "testPaymentId"))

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
            sendPreparer.prepare(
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
    fun `a kept transaction whose broadcast is never entered frees its coins`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        var discards = 0
        var isRefused = false
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt("ab".repeat(32), listOf(OnchainOutpoint("11".repeat(32), 0u)), "address", 1_000uL),
            discard = { discards++ },
        ) { error("Must not broadcast") }
        whenever(
            sendPreparer.prepare(
                any(),
                any(),
                any(),
                anyOrNull(),
                any(),
                any(),
                paymentDeadlineAt = anyOrNull(),
            )
        ).thenReturn(prepared)
        whenever(onchainSendAttemptStore.broadcastPreparedCandidate(any(), any(), any(), any()))
            .doSuspendableAnswer {
                isRefused = true
                throw OnchainSendBlockedError(attempt)
            }
        // No attempt is open before the send. After the refusal it is still there, so this is not the exit that
        // released it without a dispatch.
        whenever(onchainSendAttemptStore.current()).thenAnswer { attempt.takeIf { isRefused } }

        assertTrue(repo.sendOnChain("address", 1_000uL).isFailure)

        assertEquals(1, discards)
    }

    @Test
    fun `preparation cancellation releases empty admitted guard without dispatch`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        whenever(
            sendPreparer.prepare(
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
    fun `accepted callback workflow error cannot turn a paid send into retry`() = test {
        val attempt = pendingSendAttempt()
        val repo = prepareGuardedSend(attempt)
        val txid = "ab".repeat(32)
        val accepted = OnchainSendOutcome.Accepted(txid)
        whenever(
            sendPreparer.prepare(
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
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = readyOnchainReadiness(),
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        whenever(coreService.activity).thenReturn(mock())
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(txid, listOf(OnchainOutpoint("11".repeat(32), 0u)), "address", 1_000uL),
        ) { throw to.bitkit.utils.ServiceError.NodeNotSetup() }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }
        val error = repo.sendOnChain("address", 1_000uL).exceptionOrNull()
        assertNull(store.current())
        assertIs<OnchainSendNotDispatchedError>(error)
    }

    /** The moment of a send at which recovery mode closes the wallet, and what bitkit-core answers to its broadcast. */
    private enum class CloseAt(val isSent: Boolean) {
        PREPARED(false), JOURNALLED(false), ASKED_UNKNOWN(true), ASKED_FAILED(true), ACCEPTED(true)
    }

    @Test
    fun `a wallet that closes during a send never leads to a second payment or a wrong failure`() = test {
        for (moment in CloseAt.entries) checkCloseDuringSend(moment)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun TestScope.checkCloseDuringSend(moment: CloseAt) {
        val txid = "ab".repeat(32)
        val coin = OnchainOutpoint("11".repeat(32), 0u)
        val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        var session = 0
        var isClosed = false
        var hasClosed = false
        fun closeAt(at: CloseAt) {
            if (at != moment || hasClosed) return
            hasClosed = true
            isClosed = true
            session++
        }

        var saved: String? = null
        doAnswer { saved }.whenever(keychain).loadString(key, 0)
        doSuspendableAnswer {
            saved = it.getArgument<String>(1)
            // The mark that the broadcast begins is the first save with a transaction and without this
            val isMarked = saved.orEmpty().let { json -> txid in json && "\"initialDispatchAttempted\":false" !in json }
            if (isMarked) closeAt(CloseAt.JOURNALLED)
        }.whenever(keychain).upsertString(eq(key), any(), eq(0))
        doSuspendableAnswer {
            saved = null
            Unit
        }.whenever(keychain).delete(key, 0)

        var broadcasts = 0
        val core = FakeCoreWallet().apply {
            send = { amount, _, _ ->
                corePrepared(txid, listOf(coin), amount, 141uL) {
                    broadcasts++
                    closeAt(CloseAt.ASKED_UNKNOWN)
                    closeAt(CloseAt.ASKED_FAILED)
                    closeAt(CloseAt.ACCEPTED)
                    when {
                        !isClosed || moment == CloseAt.ACCEPTED -> OnchainSendResult.Accepted(txid, 141uL)
                        moment == CloseAt.ASKED_FAILED -> throw OnchainWalletException.WalletStopped()
                        else -> OnchainSendResult.Unknown(txid, 141uL)
                    }
                }
            }
        }
        val coreSend = OnchainCoreSend(backgroundScope, Clock.System) { null }
        doSuspendableAnswer {
            val opened = session
            coreSend.prepareSend(
                open = OnchainOpenWallet(core) { session == opened },
                address = "address",
                amountSats = 1_000uL,
                satsPerVByte = 1uL,
                utxos = null,
                deadline = null,
            )
        }.whenever(sendPreparer).prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
        doSuspendableAnswer {
            if (isClosed) throw OnchainWalletNotOpen()
            OnchainBroadcastStatus.Accepted(txid, 141uL)
        }.whenever(onchainBackend).broadcastStatus(any())
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val store = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, Clock.System)
        val repo = spy(repoWithJournal(store))
            .also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        val result = repo.sendOnChain("address", 1_000uL, recheckBeforeSubmission = { closeAt(CloseAt.PREPARED) })
        runCurrent()
        assertTrue(hasClosed, "$moment")

        if (!moment.isSent) {
            assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull(), "$moment")
            assertEquals(0, broadcasts, "$moment")
            assertNull(store.current(), "$moment")
            isClosed = false
            assertIs<OnchainSendOutcome.Accepted>(repo.sendOnChain("address", 1_000uL).getOrThrow(), "$moment")
            assertEquals(1, broadcasts, "$moment")
            return
        }

        when (moment) {
            CloseAt.ACCEPTED -> assertIs<OnchainSendOutcome.Accepted>(result.getOrThrow())
            CloseAt.ASKED_FAILED -> assertIs<OnchainSendPendingError>(result.exceptionOrNull())
            else -> assertIs<OnchainSendOutcome.Unknown>(result.getOrThrow())
        }
        val open = assertNotNull(store.current(), "$moment")
        assertTrue(open.blocksNextSend, "$moment")
        assertIs<OnchainSendBlockedError>(repo.sendOnChain("address", 1_000uL).exceptionOrNull(), "$moment")

        // The app was killed meanwhile: only the journal is left
        val restarted = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, Clock.System)
        val restartedRepo = repoWithJournal(restarted)
        assertTrue(assertNotNull(restarted.current(), "$moment").blocksNextSend, "$moment")
        isClosed = false
        whenever(activityService.getOnchainActivityByTxId(any(), any())).thenReturn(mock())
        restartedRepo.settleAfterWalletChange()

        val settled = assertNotNull(restarted.current(), "$moment")
        assertTrue(settled.hasPositiveEvidence && settled.localFollowupComplete, "$moment")
        assertEquals(txid, settled.txid, "$moment")
        assertEquals(1, broadcasts, "$moment")
    }

    private fun repoWithJournal(store: OnchainSendAttemptStore) = LightningRepo(
        bgDispatcher = testDispatcher,
        lightningService = lightningService,
        onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
        onchainReader = onchainReader,
        onchainReadiness = readyOnchainReadiness(),
        settingsStore = settingsStore,
        coreService = coreService,
        keychain = keychain,
        lnurlService = lnurlService,
        cacheStore = cacheStore,
        preActivityMetadataRepo = preActivityMetadataRepo,
        onchainSendAttemptStore = store,
        electrumProbeService = electrumProbeService,
        sparkRepo = sparkRepo,
        storedPayments = storedPayments,
        onchainStarter = { onchainStarter },
        walletGate = walletGate,
    )

    @Test
    fun `accepted Max result carries recorded prepared recipient amount`() = test {
        val original = pendingSendAttempt().copy(isMaxAmount = true)
        val repo = prepareGuardedSend(original)
        whenever(onchainBackend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(1_000uL))
        val txid = "ab".repeat(32)
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt(txid, listOf(OnchainOutpoint("11".repeat(32), 0u)), "address", 1_000uL),
        ) { beforeDispatch ->
            beforeDispatch()
            OnchainSendOutcome.Accepted(txid)
        }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(original.copy(amountSats = 1_000uL, evidence = OnchainSendEvidence.Accepted, txid = txid))
        val result = repo.sendOnChain("address", 1_000uL, isMaxAmount = true).getOrThrow()
        assertEquals(OnchainSendOutcome.Accepted(txid, 1_000uL), result)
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
            whenever(onchainBackend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(99_000uL))
            var broadcasts = 0
            val prepared = PreparedOnchainSend(
                OnchainPreparedReceipt(
                    txid = txid,
                    inputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                    address = "address",
                    amountSats = amount,
                    miningFeeSats = fee,
                ),
            ) { beforeDispatch ->
                beforeDispatch()
                broadcasts++
                OnchainSendOutcome.Accepted(txid)
            }
            whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
        verify(sendPreparer, times(1))
            .prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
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
    fun `a request's higher prepared fee keeps its guard until the cancelled review's proof is removed`() = test {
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
        // The request's guard outlives the cancelled review, so the same request is not admitted twice.
        val guard = assertNotNull(store.current())
        assertEquals(requestId, guard.requestId)
        assertTrue(guard.preparationPending && guard.candidateTxids.isEmpty() && !guard.initialDispatchAttempted)
        assertIs<OnchainSendBlockedError>(
            repo.sendOnChain("address", 1_000uL, requestId = requestId, payerIdentity = "payer-identity")
                .exceptionOrNull(),
        )

        // Removing its started proof, as the payment's failure cleanup does, releases the guard.
        assertTrue(repo.releaseInterruptedShopPreparation { it.attemptId == guard.attemptId })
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
    fun `a wallet closing during the review of a higher prepared fee releases the send unsent`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var releases = 0
        var reviewEnded = false
        var isOpen = true
        val prepared = feeReviewPrepared(isCurrent = { isOpen }, discard = { releases++ }) { broadcasts++ }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
        isOpen = false
        testScheduler.advanceTimeBy(501)
        runCurrent()

        val error = assertIs<OnchainSendNotDispatchedError>(send.await().exceptionOrNull())
        assertIs<OnchainSendReviewInterruptedError>(error.cause)
        assertTrue(reviewEnded)
        assertEquals(1, releases)
        assertFalse(prepared.isUsable)
        assertEquals(0, broadcasts)
        assertNull(store.current())
    }

    @Test
    fun `a review that ends without approval releases the prepared send at once`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var releases = 0
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
    }

    @Test
    fun `a payment refused once its send is prepared is released unsent`() = test {
        val (repo, store) = feeReviewRepo()
        var broadcasts = 0
        var rechecks = 0
        var releases = 0
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
    fun `an approved review keeps the prepared send for its broadcast`() = test {
        val (repo, _) = feeReviewRepo()
        var releases = 0
        var releasesAtBroadcast = -1
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(feeReviewPrepared(discard = { releases++ }) { releasesAtBroadcast = releases })

        val result = repo.sendOnChain("address", 1_000uL, approvedMiningFeeSats = 203uL, reviewHigherFee = {})

        assertTrue(result.isSuccess)
        assertEquals(0, releasesAtBroadcast)
        assertEquals(0, releases)
    }

    @Test
    fun `a request approved on a replaced wallet is refused before its candidate is saved`() = test {
        val (repo, store) = feeReviewRepo()
        val requestId = PaykitPaymentRequestId("request", "payer")
        var broadcasts = 0
        var isCurrent = true
        val prepared = feeReviewPrepared(isCurrent = { isCurrent }) { broadcasts++ }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
        val guard = assertNotNull(store.current())
        assertTrue(guard.preparationPending && guard.candidateTxids.isEmpty() && guard.txid == null)
        assertTrue(repo.releaseInterruptedShopPreparation { it.attemptId == guard.attemptId })
        assertNull(store.current())
    }

    private fun feeReviewPrepared(
        isCurrent: () -> Boolean = { true },
        discard: () -> Unit = {},
        onBroadcast: () -> Unit,
    ): PreparedOnchainSend {
        val txid = "ab".repeat(32)
        return PreparedOnchainSend(
            OnchainPreparedReceipt(
                txid = txid,
                inputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = 212uL,
            ),
            isCurrent = isCurrent,
            discard = discard,
        ) { beforeDispatch ->
            beforeDispatch()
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
                inputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = 212uL,
            ),
        ) { throw to.bitkit.utils.ServiceError.PaymentDeadlineExpired() }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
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
                inputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                address = "address",
                amountSats = 1_000uL,
                miningFeeSats = feeSats,
            ),
        ) { beforeDispatch ->
            beforeDispatch()
            onBroadcast()
            OnchainSendOutcome.Accepted(txid)
        }
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(prepared)
    }

    /** The repository over a real attempt store, so admission, retention, dispatch and release are the app's own. */
    private suspend fun feeReviewRepo(): Pair<LightningRepo, OnchainSendAttemptStore> {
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
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = readyOnchainReadiness(),
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = keychain,
            lnurlService = lnurlService,
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(any(), any())).thenReturn(mock())
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }
        return repo to store
    }

    private fun preparedOutcome(outcome: OnchainSendOutcome, amountSats: ULong = 1_000uL) = PreparedOnchainSend(
        OnchainPreparedReceipt(outcome.txid, listOf(OnchainOutpoint("11".repeat(32), 0u)), "address", amountSats),
    ) {
        it()
        outcome
    }

    @Test
    fun `original retry delegates saved outpoints to native validation when fresh outputs are absent`() = test {
        val originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u), OnchainOutpoint("22".repeat(32), 1u))
        val original = pendingSendAttempt().copy(
            evidence = OnchainSendEvidence.Unknown,
            txid = "aa".repeat(32),
            originalInputs = originalInputs,
            candidateTxids = listOf("aa".repeat(32)),
        )
        whenever(onchainSendAttemptStore.current()).thenReturn(original)
        whenever(onchainBackend.spendableOutputs()).thenReturn(emptyList())
        whenever(sendPreparer.prepareRetry(any(), any(), anyOrNull()))
            .thenThrow(IllegalStateException("fixture stops after exact preparation request"))
        var authorizations = 0
        val result = sut.retryOriginalOnchainSend(original.attemptId, original.walletId, 4uL, mock()) {
            authorizations++
        }
        assertTrue(result.isFailure)
        assertEquals(0, authorizations)
        verify(sendPreparer).prepareRetry(eq(original), eq(4uL), isNull())
        verify(sendPreparer, never()).prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull())
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
    }

    @Test
    fun `an unresolved original blocks another send`() = test {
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
        )
    }

    private fun walletFee(feeSats: ULong) = OnchainBroadcastStatus.Accepted("ab".repeat(32), feeSats)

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
            )
        ).thenReturn(attempt)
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(walletFee(141uL))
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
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
                    requireNotNull(attempt.knownWinningFeeRate),
                    false,
                    null,
                    attempt.walletId,
                )
                verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
            }
            clearInvocations(onchainSendAttemptStore, activityService)
        }
        verify(onchainBackend, never()).broadcastStatus(any())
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(walletFee(281uL))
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.completeAcceptedOrdinaryFollowup(txid)
        verify(onchainBackend, never()).broadcastStatus(any())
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
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(walletFee(281uL))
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
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = readyOnchainReadiness(),
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(walletFee(141uL))
        whenever(
            sendPreparer.prepare(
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
        verify(sendPreparer, times(1)).prepare(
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
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = readyOnchainReadiness(),
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
        whenever(
            sendPreparer.prepare(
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
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        assertIs<OnchainSendPendingError>(repo.sendOnChain("address", 1_000uL).exceptionOrNull())
        val retained = requireNotNull(store.current())
        assertIs<OnchainSendPendingError>(
            repo.retryOriginalOnchainSend(retained.attemptId, retained.walletId, 2uL, mock()) {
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
        verify(sendPreparer, times(1)).prepare(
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
            onchainBackend = PreparingBackend(onchainBackend, sendPreparer),
            onchainReader = onchainReader,
            onchainReadiness = readyOnchainReadiness(),
            coreService = coreService,
            keychain = keychain, lnurlService = lnurlService,
            cacheStore = cacheStore, preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = store,
            electrumProbeService = electrumProbeService,
            sparkRepo = sparkRepo,
            storedPayments = storedPayments,
            onchainStarter = { onchainStarter },
            walletGate = walletGate,
        )
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(activityService.getOnchainActivityByTxId(eq(txid), any())).thenReturn(mock())
        whenever(onchainBackend.broadcastStatus(any())).thenReturn(OnchainBroadcastStatus.Unlisted)
        whenever(
            sendPreparer.prepare(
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
        val repo = spy(sut).also { doReturn(Result.success(1uL)).whenever(it).getFeeRateForSpeed(any(), anyOrNull()) }

        assertIs<OnchainSendPendingError>(repo.sendOnChain("address", 1_000uL).exceptionOrNull())
        val retained = requireNotNull(store.current())
        assertIs<OnchainSendPendingError>(
            repo.retryOriginalOnchainSend(retained.attemptId, retained.walletId, 2uL, mock()) {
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
        verify(sendPreparer, times(1)).prepare(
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
        verify(sendPreparer, never()).prepare(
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
        verify(sendPreparer, never()).prepare(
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
            sendPreparer.prepare(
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
        whenever(onchainSendAttemptStore.current()).thenReturn(attempt)

        sut.settleAfterWalletChange()
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())

        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        sut.settleAfterWalletChange()
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    @Test
    fun `observed ordinary send retries transient followup without another call`() = test {
        val txid = "ab".repeat(32)
        var attempt = pendingSendAttempt().copy(evidence = OnchainSendEvidence.Observed, txid = txid)
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(onchainSendAttemptStore.current()).doSuspendableAnswer { attempt }
        whenever(onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex))
            .doSuspendableAnswer { attempt = attempt.copy(localFollowupComplete = true) }
        // The tries that belong to the start of the node are over: the one that counts comes from the call
        testScheduler.advanceTimeBy(4_001)
        runCurrent()
        sut.settleAfterWalletChange()
        verify(onchainSendAttemptStore, never()).markLocalFollowupComplete(any(), any())
        whenever(activityService.getOnchainActivityByTxId(txid, attempt.walletId)).thenReturn(mock())
        testScheduler.advanceTimeBy(1_001)
        runCurrent()
        verify(onchainSendAttemptStore).markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        verify(sendPreparer, never()).prepare(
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
    fun `changeElectrumServer moves the wallet and writes the setting last`() = test {
        val url = "ssl://test.example.com:50002"
        val steps = mutableListOf<String>()
        whenever(onchainStarter.changeServer(any(), any())).doSuspendableAnswer {
            steps += "wallet ${it.getArgument<String>(0)}"
            it.getArgument<suspend () -> Result<Unit>>(1)()
        }
        whenever(settingsStore.update(any())).doSuspendableAnswer {
            steps += it.getArgument<(SettingsData) -> SettingsData>(0)(SettingsData()).electrumServer
            Unit
        }

        assertTrue(sut.changeElectrumServer(url).isSuccess)

        assertEquals(listOf("wallet $url", url), steps)
    }

    // A settings write that fails must come back as a failed Result: thrown, it leaves the screen spinning
    @Test
    fun `changeElectrumServer fails when the setting cannot be written`() = test {
        whenever(onchainStarter.changeServer(any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Result<Unit>>(1)()
        }
        whenever(settingsStore.update(any())).doSuspendableAnswer { error("write failed") }

        assertTrue(sut.changeElectrumServer("ssl://test.example.com:50002").isFailure)
    }

    @Test
    fun `changeElectrumServer leaves the wallet where it is for a server that does not answer`() = test {
        val badUrl = "ssl://10.0.2.2:60001"
        val probeError = ElectrumProbeError.NotElectrum(ElectrumServer.parse(badUrl))
        whenever { electrumProbeService.probe(any(), any()) }.thenReturn(Result.failure(probeError))

        assertEquals(probeError, sut.changeElectrumServer(badUrl).exceptionOrNull())

        verify(onchainStarter, never()).changeServer(any(), any())
        verify(settingsStore, never()).update(any())
    }

    @Test
    fun `changeElectrumServer asks the server before it saves it while savings are closed`() = test {
        val url = "ssl://test.example.com:50002"
        // What the starter does with a closed wallet: nothing to move, so it goes on to the setting
        whenever(onchainStarter.changeServer(any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Result<Unit>>(1)()
        }

        assertTrue(sut.changeElectrumServer(url).isSuccess)

        inOrder(electrumProbeService, settingsStore) {
            verify(electrumProbeService).probe(any(), any())
            verify(settingsStore).update(any())
        }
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
            sendPreparer.prepare(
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
        verify(sendPreparer).prepare(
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
        val blocktank = useCachedFeesAfterGatewayFailure()
        for (marker in listOf(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE, Keychain.Key.USDT_PENDING_BACKUP_RESTORE)) {
            whenever(keychain.exists(marker.name)).thenReturn(true)
            assertIs<WalletBackupRestorePendingError>(sut.sendOnChain("address", 1_000uL).exceptionOrNull())
            whenever(keychain.exists(marker.name)).thenReturn(false)
        }
        verify(blocktank, never()).info(any())
        verify(onchainSendAttemptStore, never()).current()
        verify(onchainSendAttemptStore, never()).broadcastPreparedCandidate(any(), any(), any(), any())
        verify(sendPreparer, never()).prepare(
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

        val mockUtxos = List(3) { OnchainUtxo(OnchainOutpoint("a".repeat(64), it.toUInt()), 1_000uL) }
        whenever(onchainBackend.spendableOutputs()).thenReturn(mockUtxos)

        val result = sut.determineUtxosToSpend(1000uL, 10u)

        assertNotNull(result)
        assertEquals(3, result.size)
        assertEquals(mockUtxos, result)
    }

    @Test
    fun `getBalanceForAddressType is the balance of the type`() = test {
        whenever(onchainBackend.balance(OnchainAccount(AddressType.P2WPKH)))
            .thenReturn(OnchainBalance(50_000uL, 50_000uL))

        val result = sut.getBalanceForAddressType(AddressType.P2WPKH)

        assertTrue(result.isSuccess)
        assertEquals(50_000uL, result.getOrNull())
    }

    @Test
    fun `sendOnChain picks coins again when one it was reviewed with is spent`() = test {
        val spent = OnchainUtxo(OnchainOutpoint("a".repeat(64), 0u), 60_000uL)
        val kept = OnchainUtxo(OnchainOutpoint("b".repeat(64), 0u), 50_000uL)
        whenever(onchainBackend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(50_000uL))
        whenever(onchainBackend.spendableOutputs()).thenReturn(listOf(kept))
        whenever(onchainBackend.selectUtxos(any(), any(), any(), anyOrNull())).thenReturn(listOf(kept))

        sendMaxOnChain(sats = 40_000uL, utxosToSpend = listOf(spent), coinSelectAuto = true)

        verify(sendPreparer).prepare(
            address = eq("bcrt1qtest"),
            sats = eq(40_000uL),
            satsPerVByte = any(),
            utxosToSpend = eq(listOf(OnchainOutpoint("b".repeat(64), 0u))),
            isMaxAmount = any(),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `sendOnChain keeps coins the user picked even when one is spent`() = test {
        val spent = OnchainUtxo(OnchainOutpoint("a".repeat(64), 0u), 60_000uL)
        whenever(onchainBackend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(50_000uL))
        whenever(onchainBackend.spendableOutputs()).thenReturn(emptyList())

        sendMaxOnChain(sats = 40_000uL, utxosToSpend = listOf(spent), coinSelectAuto = false)

        verify(sendPreparer).prepare(
            address = eq("bcrt1qtest"),
            sats = eq(40_000uL),
            satsPerVByte = any(),
            utxosToSpend = eq(listOf(OnchainOutpoint("a".repeat(64), 0u))),
            isMaxAmount = any(),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    @Test
    fun `sendOnChain should reuse the send rate when fee rates are missing`() = test {
        val blocktank = coreService.blocktank
        whenever(blocktank.getFees()).thenReturn(
            Result.success(FeeRates(fast = 10u, mid = 5u, slow = 1u)),
            Result.success(FeeRates(fast = 20u, mid = 10u, slow = 5u)),
        )
        whenever(onchainBackend.quoteSendAll(eq("bcrt1qtest"), eq(10uL), anyOrNull())).thenReturn(quote(98_900uL))
        whenever(onchainBackend.quoteSendAll(eq("bcrt1qtest"), eq(20uL), anyOrNull())).thenReturn(quote(97_800uL))

        val result = sendMaxOnChain(sats = 97_800uL, feeRates = null)

        assertTrue(result.isSuccess)
        verifyPreparedSend(sats = 97_800uL, satsPerVByte = 10uL, isDrain = false)
        verify(blocktank, times(1)).getFees()
    }

    private suspend fun sendMaxOnChain(
        sats: ULong,
        feeRates: FeeRates? = FeeRates(fast = 20u, mid = 10u, slow = 5u),
        preparedSats: ULong = sats,
        utxosToSpend: List<OnchainUtxo>? = null,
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
            )
        ).thenReturn(attempt)
        whenever(onchainSendAttemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = "txid"))
        whenever(sendPreparer.prepare(any(), any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn(preparedOutcome(OnchainSendOutcome.Accepted("txid"), preparedSats))
        return sut.sendOnChain(
            address = "bcrt1qtest",
            sats = sats,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            utxosToSpend = utxosToSpend,
            isMaxAmount = true,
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
        )
        // A send of everything names no amount: the wallet decides it.
        verify(sendPreparer).prepare(
            address = eq("bcrt1qtest"),
            sats = eq(if (isDrain) 0uL else sats),
            satsPerVByte = eq(satsPerVByte),
            utxosToSpend = isNull(),
            isMaxAmount = eq(isDrain),
            walletIndex = any(),
            paymentDeadlineAt = anyOrNull(),
        )
    }

    private fun quote(recipientSats: ULong) =
        OnchainSendAllQuote(feeSats = 200uL, recipientAmountSats = recipientSats, leftOutInputs = 0u, leftOutSats = 0uL)
}

/** The three ways the journal prepares a payment, as one call to stub and to verify. */
private interface SendPreparer {
    suspend fun prepare(
        address: String,
        sats: ULong,
        satsPerVByte: ULong,
        utxosToSpend: List<OnchainOutpoint>?,
        isMaxAmount: Boolean,
        walletIndex: Int,
        paymentDeadlineAt: Instant?,
    ): PreparedOnchainSend

    /** A retry has its own name, so that one prepared as a new send is seen. */
    suspend fun prepareRetry(
        attempt: OnchainSendAttempt,
        satsPerVByte: ULong,
        paymentDeadlineAt: Instant?,
    ): PreparedOnchainSend
}

private class PreparingBackend(
    backend: OnchainBackend,
    private val preparer: SendPreparer,
) : OnchainBackend by backend {
    override suspend fun prepareSend(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ) = preparer.prepare(address, amountSats, satsPerVByte, utxos, false, walletIndex, deadline)

    override suspend fun prepareSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ) = preparer.prepare(address, 0uL, satsPerVByte, utxos, true, walletIndex, deadline)

    override suspend fun prepareRetry(attempt: OnchainSendAttempt, satsPerVByte: ULong, deadline: Instant?) =
        preparer.prepareRetry(attempt, satsPerVByte, deadline)
}
