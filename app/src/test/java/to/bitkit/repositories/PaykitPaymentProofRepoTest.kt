package to.bitkit.repositories

import android.content.Context
import breez_sdk_spark.SdkException
import com.synonym.bitkitcore.BroadcastException
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.OutboundPrivateSendReport
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaymentConversion
import com.synonym.paykit.PaymentConversionQuoteRecord
import com.synonym.paykit.PaymentDeadline
import com.synonym.paykit.PaymentProofRecord
import com.synonym.paykit.PaymentReference
import com.synonym.paykit.PaymentRequestAmount
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PaymentRequestLocalRole
import com.synonym.paykit.PaymentRequestRead
import com.synonym.paykit.PaymentRequestRecord
import com.synonym.paykit.PaymentRequestRecurrence
import com.synonym.paykit.PaymentRequestTerms
import com.synonym.paykit.PrivateJsonObject
import com.synonym.paykit.PubkyIdentityCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.HwConnectedDevice
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwFundingTransaction
import to.bitkit.models.Network
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitRequestPricing
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.PreparedOnchainSendRefused
import to.bitkit.services.CoreService
import to.bitkit.services.PaykitSdkOperationLock
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.screens.wallets.send.HwSendRequest
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.usecases.OnchainSendAgain
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import to.bitkit.utils.SignedTransactionId
import java.io.FileOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

private val lenientJson = Json { ignoreUnknownKeys = true }

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPaymentProofRepoTest : BaseUnitTest(StandardTestDispatcher()) {
    companion object {
        private const val LOCAL_IDENTITY = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val COUNTERPARTY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val PAYMENT_REQUEST_ID = "550e8400-e29b-41d4-a716-446655440000"
        private const val PAYMENT_HASH = "66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925"
        private const val ONCHAIN_ADDRESS = "bcrt1qpaymentproof"
        private const val EXIT_FUNDING_ADDRESS = "bcrt1qexitfunding"
        private const val ALLOWANCE_ID = "4f1c2d3e-5a6b-4c7d-8e9f-0a1b2c3d4e5f"
        private val PREIMAGE = "00".repeat(32)
        private val WINNER = "ab".repeat(32)
        private val FIRST_TXID = "cd".repeat(32)
        private val CLOSED_PAYMENT = OnchainSendAgain(
            address = ONCHAIN_ADDRESS,
            amountSats = 1_000uL,
            txids = listOf(FIRST_TXID, WINNER),
            requestId = PaykitPaymentRequestId(PAYMENT_REQUEST_ID, COUNTERPARTY),
            payerIdentity = LOCAL_IDENTITY,
        )
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val paykitSdkService = mock<PaykitSdkService>()
    private val lightningRepo = mock<LightningRepo>()
    private val store = mock<PaykitPaymentProofStore>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val privatePaykitRepo = mock<PrivatePaykitRepo>()
    private val allowanceExecutor = mock<PaykitAllowanceExecutor>()
    private var storedProofs = emptyList<PendingPaykitPaymentProof>()
    private var shouldFailNextLoad = false
    private var shouldFailNextSave = false
    private var shouldFailProofRemoval = false
    private val keychain = mock<Keychain>()
    private val projectionStore = PaykitPaymentProofStore(keychain)
    private val projectionIdentity = MutableStateFlow<String?>(LOCAL_IDENTITY)
    private var storedProjectionJson: String? = null
    private var unreadableProjectionState = false
    private var requestStateChanges = 0

    @Before
    fun setUp() = test {
        storedProofs = emptyList()
        shouldFailNextLoad = false
        shouldFailNextSave = false
        shouldFailProofRemoval = false
        whenever(lightningRepo.isOnchainCoinGone(any())).thenReturn(false)
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), any())).thenReturn(false)
        whenever(privatePaykitRepo.consumePrivatePaymentList(any(), any())).thenReturn(Result.success(Unit))
        whenever(store.hasPendingProofs()).thenReturn(true)
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(LOCAL_IDENTITY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        whenever(paykitSdkService.processPendingPrivateMessages()).thenReturn(emptyList())
        whenever(paykitSdkService.paymentRequests()).thenReturn(emptyList())
        doSuspendableAnswer { invocation ->
            val counterparty = invocation.getArgument<String>(0)
            val expectedIdentity = invocation.getArgument<String?>(1)
            val status = paykitSdkService.identityStatus()
            val records = if (
                status?.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE &&
                (expectedIdentity == null || PubkyPublicKeyFormat.matches(status.publicKey, expectedIdentity))
            ) {
                paykitSdkService.paymentRequests().filter {
                    PubkyPublicKeyFormat.matches(it.counterparty, counterparty)
                }
            } else {
                emptyList()
            }
            PaymentRequestRead(status, records)
        }.whenever(paykitSdkService).readPaymentRequests(any(), anyOrNull())
        whenever(store.load()).thenAnswer {
            if (shouldFailNextLoad) {
                shouldFailNextLoad = false
                error("temporary load failure")
            }
            storedProofs
        }
        whenever(store.save(any())).doSuspendableAnswer {
            val proofs = it.getArgument<List<PendingPaykitPaymentProof>>(0)
            if (shouldFailNextSave) {
                shouldFailNextSave = false
                error("transient save failure")
            }
            if (shouldFailProofRemoval && proofs.isEmpty()) {
                shouldFailProofRemoval = false
                error("temporary proof removal failure")
            }
            storedProofs = proofs
        }
        whenever(keychain.loadString(any())).thenAnswer {
            if (unreadableProjectionState) "not-json" else storedProjectionJson
        }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            storedProjectionJson = it.getArgument(1)
        }
        whenever(keychain.delete(any())).doSuspendableAnswer { storedProjectionJson = null }
    }

    @Test
    fun `durable proof completion returns before delayed submission`() = test {
        val file = temporaryFolder.root.resolve("proofs.json")
        val diskKeychain = mock<Keychain>()
        whenever(diskKeychain.loadString(any())).thenAnswer { file.takeIf { it.exists() }?.readText() }
        whenever(diskKeychain.exists(any())).thenAnswer { file.exists() }
        whenever(diskKeychain.upsertString(any(), any())).doSuspendableAnswer {
            FileOutputStream(file).use { output ->
                output.write(it.getArgument<String>(1).toByteArray())
                output.fd.sync()
            }
        }
        whenever(diskKeychain.delete(any())).doSuspendableAnswer { check(file.delete()) }
        val diskStore = PaykitPaymentProofStore(diskKeychain)
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .doSuspendableAnswer {
                assertEquals(txid, PaykitPaymentProofStore(diskKeychain).load().single().proofData)
                delay(5.seconds)
                record
            }
        val repo = paymentProofRepo(diskStore)
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val started = testScheduler.currentTime
        assertTrue(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid),
            )
        )

        assertEquals(0L, testScheduler.currentTime - started)
        verify(lightningRepo).completeAcceptedShopFollowup(request.id, txid)
        runCurrent()
        verify(
            paykitSdkService
        ).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            eq(PaykitSdkOperationLock.Priority.Interactive),
        )
        assertTrue(file.exists())
        advanceUntilIdle()
        assertEquals(5.seconds.inWholeMilliseconds, testScheduler.currentTime - started)
        assertFalse(file.exists())
        verify(paykitSdkService).processOutboundPrivateMessages(
            COUNTERPARTY,
            PaykitSdkOperationLock.Priority.Background,
            LOCAL_IDENTITY,
        )
        verify(paykitSdkService, never()).processPendingPrivateMessages()
    }

    @Test
    fun `lightning proof that fits one message is measured with its largest preimage before payment`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(
            paykitSdkService.paymentProofEventLength(any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())
        ).thenReturn(PaykitSdkService.MAX_MESSAGE_BYTES.toUInt())

        paymentProofRepo()
            .prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning, allowanceId = "a")
            .getOrThrow()

        verify(paykitSdkService).paymentProofEventLength(
            paymentReference = request.paymentReference,
            paymentAppId = "bitkit",
            paymentEndpointIdentifier = MethodId.Bolt11.rawValue,
            proofJson = """{"data":"${"0".repeat(64)}","type":"bitcoin-bolt11-preimage"}""",
            billingPeriod = request.billingPeriod,
            conversionQuoteId = null,
            allowanceId = "a",
        )
        assertEquals(request.id, storedProofs.single().requestId)
    }

    @Test
    fun `onchain proof too large for one message fails before payment`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(
            paykitSdkService.paymentProofEventLength(any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())
        ).thenReturn(PaykitSdkService.MAX_MESSAGE_BYTES.toUInt() + 1u)

        val result = paymentProofRepo()
            .prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain)

        assertEquals(PaykitPaymentRequestError.RequestUnavailable, result.exceptionOrNull())
        assertTrue(storedProofs.isEmpty())
        verify(paykitSdkService, never()).readPaymentRequests(any(), anyOrNull())
    }

    @Test
    fun `proof the sdk cannot measure fails before payment as unavailable`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(
            paykitSdkService.paymentProofEventLength(any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())
        ).thenAnswer { throw PaykitException.Protocol("protocol_error", "Payment Proof cannot be measured") }

        val result = paymentProofRepo()
            .prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning)

        assertEquals(PaykitPaymentRequestError.RequestUnavailable, result.exceptionOrNull())
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `proof snapshot waits for local persistence to finish`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        whenever(store.save(any())).doSuspendableAnswer {
            val proofs = it.getArgument<List<PendingPaykitPaymentProof>>(0)
            saveStarted.complete(Unit)
            releaseSave.await()
            storedProofs = proofs
        }
        val preparation = async {
            repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        }
        saveStarted.await()
        val snapshot = async { repo.backupSnapshot() }
        runCurrent()
        assertFalse(snapshot.isCompleted)
        releaseSave.complete(Unit)
        preparation.await()
        assertEquals(request.id, snapshot.await().single().restored().requestId)
    }

    @Test
    fun `proof snapshots do not wait for remote enqueue or delivery`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val submissionStarted = CompletableDeferred<Unit>()
        val releaseSubmission = CompletableDeferred<Unit>()
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .doSuspendableAnswer {
                submissionStarted.complete(Unit)
                releaseSubmission.await()
                record
            }
        val deliveryStarted = CompletableDeferred<Unit>()
        val releaseDelivery = CompletableDeferred<Unit>()
        whenever(
            paykitSdkService.processOutboundPrivateMessages(
                COUNTERPARTY,
                PaykitSdkOperationLock.Priority.Background,
                LOCAL_IDENTITY,
            )
        ).doSuspendableAnswer {
            deliveryStarted.complete(Unit)
            releaseDelivery.await()
            OutboundPrivateSendReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)
        submissionStarted.await()
        val reconciliation = launch { repo.reconcile() }
        runCurrent()
        assertFalse(reconciliation.isCompleted)
        try {
            val snapshot = withTimeout(1_000) { repo.backupSnapshot() }
            assertEquals(PREIMAGE, snapshot.single().restored().proofData)
        } finally {
            releaseSubmission.complete(Unit)
        }
        deliveryStarted.await()
        try {
            withTimeout(1_000) { repo.backupSnapshot() }
        } finally {
            releaseDelivery.complete(Unit)
        }
        reconciliation.join()
        advanceUntilIdle()
        verify(
            paykitSdkService,
            times(1)
        ).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            eq(PaykitSdkOperationLock.Priority.Interactive),
        )
    }

    @Test
    fun `failed persistence and delivery retain the unfinished payment guard`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(store.save(any())).doSuspendableAnswer { throw AppError("disk unavailable") }
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .doSuspendableAnswer {
                delay(5.seconds)
                throw AppError("delivery unavailable")
            }
        val started = testScheduler.currentTime

        assertFalse(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid),
            )
        )

        assertEquals(5.seconds.inWholeMilliseconds, testScheduler.currentTime - started)
        assertNull(storedProofs.single().proofData)
        assertTrue(storedProofs.single().paymentStarted)
        assertTrue(repo.onchainPaymentResolutions.value.isEmpty())
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        assertEquals(
            PaykitPaymentRequestError.OperationInProgress,
            repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).exceptionOrNull(),
        )
    }

    @Test
    fun `durable handoff does not deliver under another identity or after reset`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        assertTrue(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid),
            )
        )

        listOf(null, IdentityStatus(COUNTERPARTY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)).forEach { status ->
            whenever(paykitSdkService.identityStatus()).thenReturn(status)
            paymentProofRepo().reconcile()
            assertEquals(txid, storedProofs.single().proofData)
            verify(
                paykitSdkService,
                never()
            ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        }
        storedProofs = emptyList()
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(LOCAL_IDENTITY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        repo.reconcile()
        assertTrue(storedProofs.isEmpty())
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `proof without original app provenance stays retained and is not submitted`() = test {
        storedProofs = listOf(readyLightningProof(PAYMENT_REQUEST_ID).copy(paymentAppId = ""))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        paymentProofRepo().reconcile()
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        assertEquals("", storedProofs.single().paymentAppId)
        assertTrue(storedProofs.single().paymentStarted)
    }

    @Test
    fun `unstarted proof preparation notifies backup without refreshing requests`() = test {
        observeRequestStateChanges()
        val repo = paymentProofRepo(projectionStore)
        val request = paymentRequest(MethodId.Bolt11.rawValue)

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        runCurrent()
        assertEquals(0, requestStateChanges)
        assertEquals(1L, projectionStore.backupStateVersion.value)

        repo.cancelPreparation(request)
        runCurrent()
        assertEquals(0, requestStateChanges)
        assertEquals(2L, projectionStore.backupStateVersion.value)
    }

    @Test
    fun `request refresh follows completed and in flight proof projections`() = test {
        observeRequestStateChanges()
        val started = readyLightningProof(PAYMENT_REQUEST_ID).copy(proofData = null)
        val changes = listOf(
            listOf(started) to 1,
            listOf(started.copy(paymentIdentifier = "different-payment")) to 1,
            listOf(started.copy(proofData = PREIMAGE)) to 2,
            listOf(started.copy(proofData = PREIMAGE, kind = PaykitPaymentProofKind.Onchain)) to 3,
            emptyList<PendingPaykitPaymentProof>() to 4,
        )

        changes.forEach { (proofs, expectedChanges) ->
            projectionStore.save(proofs)
            runCurrent()
            assertEquals(expectedChanges, requestStateChanges)
        }
        assertEquals(changes.size.toLong(), projectionStore.backupStateVersion.value)
    }

    @Test
    fun `request proof projection is scoped to identity and resets after sign out`() = test {
        observeRequestStateChanges()
        projectionStore.save(listOf(readyLightningProof(PAYMENT_REQUEST_ID).copy(identity = COUNTERPARTY)))
        runCurrent()
        assertEquals(0, requestStateChanges)

        projectionIdentity.update { COUNTERPARTY }
        runCurrent()
        assertEquals(1, requestStateChanges)
        projectionIdentity.update { null }
        runCurrent()
        assertEquals(2, requestStateChanges)
        projectionStore.save(emptyList())
        runCurrent()
        assertEquals(2, requestStateChanges)
        projectionIdentity.update { LOCAL_IDENTITY }
        runCurrent()
        assertEquals(3, requestStateChanges)
    }

    @Test
    fun `unreadable proof changes keep requesting refresh and recover after repair`() = test {
        observeRequestStateChanges()
        unreadableProjectionState = true
        repeat(2) { index ->
            projectionStore.save(emptyList())
            runCurrent()
            assertEquals(index + 1, requestStateChanges)
        }

        unreadableProjectionState = false
        projectionStore.save(emptyList())
        runCurrent()
        assertEquals(3, requestStateChanges)
        projectionStore.save(emptyList())
        runCurrent()
        assertEquals(3, requestStateChanges)
    }

    @Test
    fun `restart clears only the original proof from interrupted predispatch admission`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        var saved: String? = null
        val keychain = mock<to.bitkit.data.keychain.Keychain>()
        val key = to.bitkit.data.keychain.Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(key), any(), eq(0))).doSuspendableAnswer { saved = it.getArgument(1) }
        whenever(keychain.delete(key, 0)).doSuspendableAnswer { saved = null }
        val attempts = OnchainSendAttemptStore(testDispatcher, keychain, mock(), kotlin.time.Clock.System)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        var admitted = attempts.admit(
            walletId = WalletScope.default, requestId = request.id, orderId = null,
            address = ONCHAIN_ADDRESS, amountSats = request.amount.atomic, isMaxAmount = false,
            feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
            payerIdentity = LOCAL_IDENTITY,
            beforeSendAttempt = {
                repo.markOnchainPaymentStarted(
                    request,
                    ONCHAIN_ADDRESS,
                    request.amount.atomic,
                    privatePaymentListVersion = 7uL,
                    previousPrivatePaymentListVersion = 6uL,
                ).getOrThrow()
            },
        )
        assertTrue(admitted.preparationPending)
        assertTrue(storedProofs.single().paymentStarted)
        assertFalse(attempts.releaseInterruptedShopPreparation { error("live preparation must not be cleared") })
        admitted = attempts.retainPreparedReceipt(
            admitted.attemptId, 0,
            OnchainPreparedReceipt(
                "ab".repeat(32), listOf(OnchainOutpoint("11".repeat(32), 0u)),
                ONCHAIN_ADDRESS, request.amount.atomic
            ),
            false
        )
        assertFalse(attempts.releaseInterruptedShopPreparation { error("live prepared receipt must not be cleared") })
        val reopened = OnchainSendAttemptStore(testDispatcher, keychain, mock(), kotlin.time.Clock.System)
        whenever(lightningRepo.currentOnchainSendAttempt()).doSuspendableAnswer { reopened.current() }
        whenever(lightningRepo.releaseInterruptedShopPreparation(any())).doSuspendableAnswer {
            reopened.releaseInterruptedShopPreparation(it.getArgument(0))
        }
        val startedProof = storedProofs.single()
        storedProofs = listOf(startedProof.copy(paymentIdentifier = "ab".repeat(32)))
        repo.reconcile()
        assertEquals(admitted, reopened.current())
        assertEquals("ab".repeat(32), storedProofs.single().paymentIdentifier)
        storedProofs = listOf(startedProof)
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(Result.failure(IllegalStateException("private boundary storage failed")), Result.success(Unit))
        repo.reconcile()
        assertEquals(admitted, reopened.current())
        assertEquals(listOf(startedProof), storedProofs)
        shouldFailProofRemoval = true
        repo.reconcile()
        assertEquals(admitted, reopened.current())
        assertTrue(storedProofs.single().paymentStarted)
        repo.reconcile()
        assertNull(reopened.current())
        assertTrue(storedProofs.isEmpty())
        verify(privatePaykitRepo, times(3)).releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL)
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        assertFalse(storedProofs.single().paymentStarted)
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `lightning association cannot bypass a started onchain request`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue).copy(
            acceptedPaymentEndpointIdentifiers = listOf(MethodId.P2wpkh.rawValue, MethodId.Bolt11.rawValue),
        )
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()

        val result = repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit")

        assertTrue(result.isFailure)
        assertEquals(PaykitPaymentRequestError.OperationInProgress, result.exceptionOrNull())
        assertEquals(1, storedProofs.size)
        assertEquals(PaykitPaymentProofKind.Onchain, storedProofs.single().kind)
    }

    @Test
    fun `onchain callback cannot bypass a started lightning request`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue).copy(
            acceptedPaymentEndpointIdentifiers = listOf(MethodId.P2wpkh.rawValue, MethodId.Bolt11.rawValue),
        )
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

        val result = repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic)

        assertEquals(PaykitPaymentRequestError.OperationInProgress, result.exceptionOrNull())
        assertEquals(1, storedProofs.count { it.paymentStarted })
        assertEquals(PaykitPaymentProofKind.Lightning, storedProofs.single { it.paymentStarted }.kind)
    }

    @Test
    fun `reconcile avoids Paykit and proof loading without persisted proofs`() = test {
        whenever(store.hasPendingProofs()).thenReturn(false)

        paymentProofRepo().reconcile()

        verify(store, never()).load()
        verify(paykitSdkService, never()).identityStatus()
        verify(lightningRepo, never()).getPayments()
    }

    @Test
    fun `reconcile removes persisted empty proof state without using Paykit`() = test {
        paymentProofRepo().reconcile()

        verify(store).load()
        verify(store).save(emptyList())
        verify(paykitSdkService, never()).identityStatus()
    }

    @Test
    fun `completed lightning proof retains the payment app when retrying after repository restart`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("temporary failure"))
            .thenReturn(record)
        val firstRepo = paymentProofRepo()

        firstRepo.prepare(request, MethodId.Bolt11.rawValue, "merchant", PaykitPaymentProofKind.Lightning).getOrThrow()
        firstRepo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "merchant").getOrThrow()
        firstRepo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)
        firstRepo.reconcile()

        assertEquals(PREIMAGE, storedProofs.single().proofData)

        paymentProofRepo().reconcile()

        val endpointCaptor = argumentCaptor<String>()
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService, times(2)).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = any(),
            paymentAppId = eq("merchant"),
            paymentEndpointIdentifier = endpointCaptor.capture(),
            proofJson = proofCaptor.capture(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertEquals(MethodId.Bolt11.rawValue, endpointCaptor.lastValue)
        assertEquals(
            """{"data":"$PREIMAGE","type":"${PaykitPaymentProofKind.Lightning.type}"}""",
            proofCaptor.lastValue,
        )
        assertTrue(storedProofs.isEmpty())
        runCurrent()
        verify(paykitSdkService).processOutboundPrivateMessages(
            COUNTERPARTY,
            PaykitSdkOperationLock.Priority.Background,
            LOCAL_IDENTITY,
        )
    }

    @Test
    fun `completed payments remain reconcilable after their payment deadline`() = test {
        val deadline = PaymentDeadline.At("2000-01-01T00:00:00Z")
        val record = paymentRequestRecord().let {
            it.copy(
                state = PaymentRequestLifecycleState.ACCEPTED,
                terms = requireNotNull(it.terms).copy(paymentDeadline = deadline),
            )
        }
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenReturn(record)
        val lightning = readyLightningProof(PAYMENT_REQUEST_ID)
        val onchain = lightning.copy(
            kind = PaykitPaymentProofKind.Onchain,
            paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
            paymentIdentifier = "ab".repeat(32),
            proofData = "ab".repeat(32),
            onchainAddress = ONCHAIN_ADDRESS,
            onchainAmountSats = paymentRequest(MethodId.P2wpkh.rawValue).amount.atomic,
        )

        listOf(lightning, onchain).forEach { proof ->
            if (proof.kind == PaykitPaymentProofKind.Onchain) {
                whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
                    acceptedAttempt(paymentRequest(MethodId.P2wpkh.rawValue), requireNotNull(proof.paymentIdentifier)),
                )
            }
            storedProofs = listOf(proof)

            paymentProofRepo().reconcile()

            assertTrue(storedProofs.isEmpty())
            verify(paykitSdkService).submitPaymentProof(
                counterparty = eq(COUNTERPARTY),
                paymentRequestId = eq(PAYMENT_REQUEST_ID),
                paymentAppId = eq("bitkit"),
                paymentEndpointIdentifier = eq(proof.paymentEndpointIdentifier),
                proofJson = any(),
                billingPeriod = isNull(),
                conversionQuoteId = isNull(),
                allowanceId = isNull(),
                priority = any(),
            )
        }
    }

    @Test
    fun `failed proof reconciliation does not stop later proofs`() = test {
        val secondPaymentRequestId = "550e8400-e29b-41d4-a716-446655440001"
        storedProofs = listOf(
            readyLightningProof(PAYMENT_REQUEST_ID),
            readyLightningProof(secondPaymentRequestId),
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(
            listOf(
                paymentRequestRecord(paymentRequestId = PAYMENT_REQUEST_ID),
                paymentRequestRecord(paymentRequestId = secondPaymentRequestId),
            ),
        )
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("temporary failure"))
            .thenReturn(paymentRequestRecord(paymentRequestId = secondPaymentRequestId))

        paymentProofRepo().reconcile()

        val paymentRequestIdCaptor = argumentCaptor<String>()
        verify(paykitSdkService, times(2)).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = paymentRequestIdCaptor.capture(),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = any(),
            proofJson = any(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertEquals(listOf(PAYMENT_REQUEST_ID, secondPaymentRequestId), paymentRequestIdCaptor.allValues)
        assertEquals(listOf(PAYMENT_REQUEST_ID), storedProofs.map { it.requestId.paymentRequestId })
    }

    @Test
    fun `associated lightning proof completes after repository restart`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val paymentKind = mock<PaymentKind.Bolt11> {
            on { preimage } doReturn PREIMAGE
        }
        val payment = mock<PaymentDetails> {
            on { id } doReturn PAYMENT_HASH
            on { kind } doReturn paymentKind
            on { direction } doReturn PaymentDirection.OUTBOUND
            on { status } doReturn PaymentStatus.SUCCEEDED
        }
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(payment)))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val firstRepo = paymentProofRepo()

        firstRepo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        firstRepo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        assertNull(storedProofs.single().proofData)

        paymentProofRepo().reconcile()

        verify(lightningRepo).getPayments()
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = any(),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = any(),
            proofJson = proofCaptor.capture(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = eq(PaykitSdkOperationLock.Priority.Ordered),
        )
        assertEquals(
            """{"data":"$PREIMAGE","type":"${PaykitPaymentProofKind.Lightning.type}"}""",
            proofCaptor.firstValue,
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `lightning proof settles from spark when its event was missed`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

        for (pending in listOf(SparkLightningSend.Unavailable, SparkLightningSend.NotFound)) {
            whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH)).thenReturn(pending)
            paymentProofRepo().reconcile()
            assertEquals(PAYMENT_HASH, storedProofs.single().paymentIdentifier)
        }
        whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, PREIMAGE))
        paymentProofRepo().reconcile()

        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            any(), any(), any(), any(), proofCaptor.capture(), isNull(), isNull(), isNull(), any(),
        )
        assertEquals(
            """{"data":"$PREIMAGE","type":"${PaykitPaymentProofKind.Lightning.type}"}""",
            proofCaptor.firstValue,
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `onchain proof of a spark withdrawal completes with its txid`() = test {
        val txid = "cd".repeat(32)
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()

        assertTrue(repo.completeSparkOnchainPayment(request, txid))

        runCurrent()
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            any(), any(), any(), any(), proofCaptor.capture(), isNull(), isNull(), isNull(), any(),
        )
        assertEquals(
            """{"data":"$txid","type":"${PaykitPaymentProofKind.Onchain.type}"}""",
            proofCaptor.firstValue,
        )
    }

    @Test
    fun `onchain proof of a spark withdrawal settles from spark after a restart`() = test {
        val txid = "cd".repeat(32)
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            earlierWithdrawalTxids = setOf("ef".repeat(32)),
        ).getOrThrow()

        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, setOf("ef".repeat(32))))
            .thenReturn(SparkWithdrawalOutcome.Unknown)
        paymentProofRepo().reconcile()
        assertTrue(storedProofs.single().paymentStarted)
        assertEquals(null, storedProofs.single().proofData)

        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, setOf("ef".repeat(32))))
            .thenReturn(SparkWithdrawalOutcome.Sent(txid))
        paymentProofRepo().reconcile()
        runCurrent()

        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            any(), any(), any(), any(), proofCaptor.capture(), isNull(), isNull(), isNull(), any(),
        )
        assertEquals(
            """{"data":"$txid","type":"${PaykitPaymentProofKind.Onchain.type}"}""",
            proofCaptor.firstValue,
        )
    }

    @Test
    fun `a spark withdrawal proof that never sent is released so the request can be paid again`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)

        assertTrue(repo.releaseUnsentSparkOnchainProof(request))

        assertTrue(storedProofs.isEmpty())
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
    }

    @Test
    fun `a spark withdrawal refused before its journal releases its proof without reading spark`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val identity = storedProofs.single().identity

        assertTrue(repo.releaseRefusedSparkOnchainProof(request))

        assertTrue(storedProofs.isEmpty())
        verify(lightningRepo, never()).sparkWithdrawalOutcome(any(), any(), any())
        verify(allowanceExecutor).onchainSendReleased(identity, request.id)
    }

    @Test
    fun `a spark withdrawal that never sent fails its allowance attempt on reconcile`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val identity = storedProofs.single().identity
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)
        whenever(allowanceExecutor.onchainSendReleased(any(), any())).thenThrow(RuntimeException("ledger"))

        paymentProofRepo().reconcile()
        assertTrue(storedProofs.single().paymentStarted, "A ledger write that fails keeps the proof for the next pass")

        reset(allowanceExecutor)
        paymentProofRepo().reconcile()

        verify(allowanceExecutor).onchainSendReleased(identity, request.id)
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `a spark withdrawal found sent settles its allowance attempt with the txid on reconcile`() = test {
        val txid = "cd".repeat(32)
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val identity = storedProofs.single().identity
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Sent(txid))

        paymentProofRepo().reconcile()

        verify(allowanceExecutor).onchainSendSettled(identity, request.id, txid)
    }

    @Test
    fun `a spark withdrawal found sent on reconcile resolves the pending payment`() = test {
        val txid = "cd".repeat(32)
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Sent(txid))

        repo.reconcile()

        val resolution = repo.onchainPaymentResolutions.value.single()
        assertEquals(request.id, resolution.requestId)
        assertEquals(txid, resolution.transactionId)
    }

    @Test
    fun `a spark withdrawal found unsent on reconcile fails the pending payment`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val identity = storedProofs.single().identity
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)

        repo.reconcile()

        assertEquals(listOf(PaykitSparkWithdrawalRelease(identity, request.id)), repo.sparkWithdrawalReleases.value)
    }

    @Test
    fun `a spark withdrawal proof that never sent gives back its private list on reconcile`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(Result.success(Unit))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            privatePaymentListVersion = 7uL,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)

        paymentProofRepo().reconcile()

        assertTrue(storedProofs.isEmpty())
        verify(privatePaykitRepo).releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL)
    }

    @Test
    fun `a spark withdrawal released on reconcile lets the request pay from the private list again`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(Result.success(Unit))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            privatePaymentListVersion = 7uL,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)
        val relaunched = paymentProofRepo()
        relaunched.reconcile()

        relaunched.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        relaunched.markSparkOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            privatePaymentListVersion = 7uL,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()

        assertEquals(7uL, storedProofs.single().privatePaymentListVersion)
        verify(privatePaykitRepo, times(1)).releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL)
    }

    @Test
    fun `a spark withdrawal proof keeps its private list when the release fails on reconcile`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(Result.failure(AppError("homeserver unavailable")))
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markSparkOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            privatePaymentListVersion = 7uL,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()
        whenever(lightningRepo.sparkWithdrawalOutcome(ONCHAIN_ADDRESS, request.amount.atomic, emptySet()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)

        paymentProofRepo().reconcile()

        assertEquals(7uL, storedProofs.single().privatePaymentListVersion)
    }

    @Test
    fun `a spark retry decides a lightning proof the node failed`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val failed = mock<PaymentDetails> {
            on { id } doReturn PAYMENT_HASH
            on { direction } doReturn PaymentDirection.OUTBOUND
            on { status } doReturn PaymentStatus.FAILED
        }
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(failed)))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

        val sparkPending = SparkLightningSend.Found(SparkPaymentStatus.PENDING, null)
        for (pending in listOf(SparkLightningSend.Unavailable, sparkPending)) {
            whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH)).thenReturn(pending)
            paymentProofRepo().reconcile()
            assertEquals(PAYMENT_HASH, storedProofs.single().paymentIdentifier)
        }
        whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, PREIMAGE))
        paymentProofRepo().reconcile()

        verify(paykitSdkService).submitPaymentProof(
            any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any(),
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `a lightning proof the node failed is kept while spark reads its retry pending`() = test {
        val failed = mock<PaymentDetails> {
            on { id } doReturn PAYMENT_HASH
            on { direction } doReturn PaymentDirection.OUTBOUND
            on { status } doReturn PaymentStatus.FAILED
        }
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(failed)))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        // Spark reads the retry pending, then, once its success event ended the hold, only the earlier failure.
        whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH)).thenReturn(
            SparkLightningSend.Found(SparkPaymentStatus.PENDING, null),
            SparkLightningSend.Found(SparkPaymentStatus.FAILED, null),
        )

        paymentProofRepo().reconcile()

        assertEquals(PAYMENT_HASH, storedProofs.single().paymentIdentifier)
    }

    @Test
    fun `lightning proof is removed when spark failed the send`() = test {
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(lightningRepo.sparkLightningSend(PAYMENT_HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

        paymentProofRepo().reconcile()

        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `allowance proof is submitted with its allowance id`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), any(), any())
        )
            .thenReturn(record)
        val sut = paymentProofRepo()

        sut.prepare(
            request,
            MethodId.Bolt11.rawValue,
            "bitkit",
            PaykitPaymentProofKind.Lightning,
            allowanceId = ALLOWANCE_ID,
        ).getOrThrow()
        sut.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        assertEquals(ALLOWANCE_ID, storedProofs.single().allowanceId)
        sut.completeLightningPayment(PAYMENT_HASH, PREIMAGE)
        sut.reconcile()

        verify(paykitSdkService).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = any(),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = eq(MethodId.Bolt11.rawValue),
            proofJson = any(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = eq(ALLOWANCE_ID),
            priority = eq(PaykitSdkOperationLock.Priority.Ordered),
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `lightning proof completes without prepared proof`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)

        repo.reconcile()
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `mismatched lightning preimage is not submitted`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.completeLightningPayment(PAYMENT_HASH, "01".repeat(32))

        assertNull(storedProofs.single().proofData)
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `already queued proof retries only its recipient after delivery failure`() = test {
        val existingProofJson = mock<PrivateJsonObject> {
            on { exportText() } doReturn """{"type":"${PaykitPaymentProofKind.Lightning.type}","data":"$PREIMAGE"}"""
        }
        val existingProof = mock<PaymentProofRecord> {
            on { paymentEndpointIdentifier } doReturn MethodId.Bolt11.rawValue
            on { paymentAppId } doReturn "bitkit"
            on { proof } doReturn existingProofJson
        }
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord(listOf(existingProof))))
        var deliveryAttempts = 0
        whenever(
            paykitSdkService.processOutboundPrivateMessages(
                COUNTERPARTY,
                PaykitSdkOperationLock.Priority.Background,
                LOCAL_IDENTITY,
            )
        )
            .doSuspendableAnswer {
                if (++deliveryAttempts == 1) throw AppError("delivery unavailable")
                OutboundPrivateSendReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
            }
        val proof = PendingPaykitPaymentProof(
            identity = LOCAL_IDENTITY,
            requestId = paymentRequest(MethodId.Bolt11.rawValue).id,
            paymentEndpointIdentifier = MethodId.Bolt11.rawValue,
            paymentAppId = "bitkit",
            kind = PaykitPaymentProofKind.Lightning,
            paymentStarted = true,
            paymentIdentifier = PAYMENT_HASH,
            proofData = PREIMAGE,
        )
        storedProofs = listOf(proof)
        val repo = paymentProofRepo()

        assertTrue(repo.submit(proof).getOrThrow())
        runCurrent()
        assertTrue(repo.submit(proof).getOrThrow())
        runCurrent()

        verify(paykitSdkService, times(2)).processOutboundPrivateMessages(
            COUNTERPARTY,
            PaykitSdkOperationLock.Priority.Background,
            LOCAL_IDENTITY,
        )
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `queued onchain proof blocks same Shop request switched to Lightning`() = test {
        val existingProofJson = mock<PrivateJsonObject> {
            on { exportText() } doReturn
                """{"type":"${PaykitPaymentProofKind.Onchain.type}","data":"${"ab".repeat(32)}"}"""
        }
        val existingProof = mock<PaymentProofRecord> {
            on { billingPeriod } doReturn null
            on { paymentEndpointIdentifier } doReturn MethodId.P2wpkh.rawValue
            on { paymentAppId } doReturn "bitkit"
            on { proof } doReturn existingProofJson
        }
        val record = paymentRequestRecord(listOf(existingProof))
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()

        val result = repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning)

        assertEquals(PaykitPaymentRequestError.OperationInProgress, result.exceptionOrNull())
        assertTrue(storedProofs.isEmpty())
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `accepted onchain attempt blocks Lightning before its proof is queued`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        whenever(lightningRepo.currentOnchainSendAttempt())
            .thenReturn(acceptedAttempt(request, "ab".repeat(32)))

        val result = paymentProofRepo().prepare(
            request,
            MethodId.Bolt11.rawValue,
            "bitkit",
            PaykitPaymentProofKind.Lightning
        )

        assertEquals(PaykitPaymentRequestError.OperationInProgress, result.exceptionOrNull())
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `failed lightning payment clears persisted correlation`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.failLightningPayment(PAYMENT_HASH)

        assertTrue(storedProofs.isEmpty())
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `uncertain lightning submission preserves proof until settlement`() = test {
        val errors = listOf(
            NodeException.PersistenceFailed("io"),
            LdkError(NodeException.PersistenceFailed("io")),
            NodeException.DuplicatePayment("pending"),
            AppError("payment outcome unknown"),
            SdkException.Generic("spark send timed out"),
        )
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        for (error in errors) {
            val request = paymentRequest(MethodId.Bolt11.rawValue)
            val repo = paymentProofRepo()
            repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
            repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

            val failed = repo.failLightningPayment(PAYMENT_HASH, error)
            repo.cancelPreparation(request)
            val restartedRepo = paymentProofRepo()
            restartedRepo.reconcile()

            assertFalse(failed)
            assertTrue(storedProofs.single().paymentStarted)
            assertEquals(PAYMENT_HASH, storedProofs.single().paymentIdentifier)
            val retry = restartedRepo.prepare(
                request,
                MethodId.Bolt11.rawValue,
                "bitkit",
                PaykitPaymentProofKind.Lightning
            )
            assertTrue(retry.exceptionOrNull() is PaykitPaymentRequestError.OperationInProgress)

            restartedRepo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)
            restartedRepo.reconcile()
            assertTrue(storedProofs.isEmpty())
        }
        verify(
            paykitSdkService,
            times(errors.size)
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `definite lightning submission failure clears proof`() = test {
        val errors = listOf(
            ServiceError.NodeNotSetup(),
            ServiceError.NodeNotStarted(),
            to.bitkit.utils.AppError(ServiceError.PaymentDeadlineExpired()),
            NodeNotRunningError("payInvoice", NodeLifecycleState.Stopped),
            NodeRunTimeoutError("payInvoice"),
            NodeException.NotRunning("stopped"),
            NodeException.InvalidInvoice("invalid"),
            NodeException.InvalidAmount("invalid"),
            LdkError(NodeException.PaymentSendingFailed("no route")),
            SparkError.SendRefused("Spark fee over the limit"),
            to.bitkit.utils.AppError(SparkError.SendRefused("Spark could not prepare the payment")),
            ServiceError.PaymentStoppedAtSubmission(),
            AppError(ServiceError.PaymentStoppedAtSubmission()),
            PaymentAbortedBeforeSend(),
        )
        for (error in errors) {
            val request = paymentRequest(MethodId.Bolt11.rawValue)
            val repo = paymentProofRepo()
            repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
            repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

            assertTrue(repo.failLightningPayment(PAYMENT_HASH, error))
            assertTrue(storedProofs.isEmpty())
        }
    }

    @Test
    fun `refused submission for one request keeps another request's proof of the same invoice`() = test {
        val first = paymentRequest(MethodId.Bolt11.rawValue)
        val second = paymentRequest(MethodId.Bolt11.rawValue, paymentRequestId = "second-request")
        val repo = paymentProofRepo()
        for (request in listOf(first, second)) {
            repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
            repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        }

        assertTrue(repo.failLightningPayment(PAYMENT_HASH, SparkError.SendRefused("refused"), second.id))
        assertEquals(listOf(first.id), storedProofs.map { it.requestId })
    }

    @Test
    fun `onchain proof uses selected endpoint and transaction id`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        assertTrue(storedProofs.single().paymentStarted)
        repo.completeOnchainPayment(
            request,
            txid,
            MethodId.P2wpkh.rawValue,
            "bitkit",
            OnchainSendOutcome.Accepted(txid)
        )
        repo.reconcile()

        val endpointCaptor = argumentCaptor<String>()
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            endpointCaptor.capture(),
            proofCaptor.capture(),
            isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertEquals(MethodId.P2wpkh.rawValue, endpointCaptor.firstValue)
        assertEquals(
            """{"data":"$txid","type":"${PaykitPaymentProofKind.Onchain.type}"}""",
            proofCaptor.firstValue,
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `started onchain payment survives preparation cancellation`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        repo.cancelPreparation(request)

        assertTrue(storedProofs.single().paymentStarted)
    }

    @Test
    fun `definite onchain failure clears started proof`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        repo.failOnchainPayment(request)

        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `definite software failure retains proof until private boundary release succeeds`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            privatePaymentListVersion = 7uL,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()
        val original = storedProofs.single()
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(Result.failure(IllegalStateException("storage")), Result.success(Unit))
        repo.failOnchainPayment(request)
        assertEquals(listOf(original), storedProofs)
        repo.failOnchainPayment(request)
        assertTrue(storedProofs.isEmpty())
        verify(privatePaykitRepo, times(2)).releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL)
    }

    @Test
    fun `onchain failure clears started proof without a live identity`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(paykitSdkService.identityStatus()).thenReturn(null)

        repo.failOnchainPayment(request)

        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `cancel preparation clears proof without a live identity`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        whenever(paykitSdkService.identityStatus()).thenReturn(null)

        repo.cancelPreparation(request)

        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `cancel preparation retains proofs when identity lookup fails`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        val preparedProofs = storedProofs
        doSuspendableAnswer {
            throw PaykitException.ConcurrentUpdate("concurrent_update", "Identity read locked")
        }.whenever(paykitSdkService).identityStatus()

        repo.cancelPreparation(request)

        assertEquals(preparedProofs, storedProofs)
        doSuspendableAnswer { throw CancellationException("Cancelled") }.whenever(paykitSdkService).identityStatus()
        assertFailsWith<CancellationException> { repo.cancelPreparation(request) }
        assertEquals(preparedProofs, storedProofs)
    }

    @Test
    fun `accepted callback without live payer identity keeps proof pending`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        val txid = "ab".repeat(32)
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(paykitSdkService.identityStatus()).thenReturn(null)

        assertFalse(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid)
            )
        )

        assertNull(storedProofs.single().paymentIdentifier)
        assertNull(storedProofs.single().proofData)
        assertTrue(storedProofs.single().paymentStarted)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `onchain proof submits without prepared proof`() = test {
        val txid = "ab".repeat(32)
        val endpoint = MethodId.P2wpkh.rawValue
        val request = paymentRequest(endpoint)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.completeOnchainPayment(request, txid, endpoint, "bitkit", OnchainSendOutcome.Accepted(txid))

        repo.reconcile()
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            eq(endpoint),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `recurring proof includes the exact billing period`() = test {
        val period = PaykitBillingPeriod(
            startsAt = Instant.parse("2027-01-01T08:00:00Z"),
            endsAt = Instant.parse("2027-02-01T08:00:00Z"),
        )
        val request = paymentRequest(MethodId.Bolt11.rawValue, billingPeriod = period)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), any(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)

        repo.reconcile()
        val periodCaptor = argumentCaptor<PaykitBillingPeriod>()
        verify(paykitSdkService).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = any(),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = any(),
            proofJson = any(),
            billingPeriod = periodCaptor.capture(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertEquals(period, periodCaptor.firstValue)
    }

    @Test
    fun `proof from earlier billing period does not suppress recurring payment`() = test {
        val currentPeriod = PaykitBillingPeriod(
            startsAt = Instant.parse("2027-02-01T08:00:00Z"),
            endsAt = Instant.parse("2027-03-01T08:00:00Z"),
        )
        val existingProofJson = mock<PrivateJsonObject> {
            on { exportText() } doReturn """{"type":"${PaykitPaymentProofKind.Lightning.type}","data":"$PREIMAGE"}"""
        }
        val existingProof = mock<PaymentProofRecord> {
            on { billingPeriod } doReturn BillingPeriod(
                startsAt = "2027-01-01T08:00:00.000Z",
                endsAt = "2027-02-01T08:00:00.000Z",
            )
            on { paymentEndpointIdentifier } doReturn MethodId.Bolt11.rawValue
            on { paymentAppId } doReturn "bitkit"
            on { proof } doReturn existingProofJson
        }
        val record = paymentRequestRecord(listOf(existingProof))
        val request = paymentRequest(MethodId.Bolt11.rawValue, billingPeriod = currentPeriod)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), any(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        repo.completeLightningPayment(PAYMENT_HASH, PREIMAGE)

        repo.reconcile()
        verify(paykitSdkService).submitPaymentProof(any(), any(), any(), any(), any(), any(), isNull(), isNull(), any())
    }

    @Test
    fun `lightning retry is rejected while earlier payment is unresolved`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()
        val retry = repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning)

        assertTrue(retry.exceptionOrNull() is PaykitPaymentRequestError.OperationInProgress)
        assertEquals(PAYMENT_HASH, storedProofs.single().paymentIdentifier)

        repo.failLightningPayment(PAYMENT_HASH)
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        assertEquals(1, storedProofs.size)
    }

    @Test
    fun `cleared store does not restore cached proofs`() = test {
        val firstRequest = paymentRequest(MethodId.Bolt11.rawValue)
        val secondRequestId = "550e8400-e29b-41d4-a716-446655440001"
        val secondRequest = paymentRequest(MethodId.Bolt11.rawValue, secondRequestId)
        val repo = paymentProofRepo()

        repo.prepare(firstRequest, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        storedProofs = emptyList()
        repo.prepare(secondRequest, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()

        assertEquals(1, storedProofs.size)
        assertEquals(secondRequestId, storedProofs.single().requestId.paymentRequestId)
    }

    @Test
    fun `onchain proof submits when completed proof cannot be persisted`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        shouldFailNextSave = true
        repo.completeOnchainPayment(
            request,
            txid,
            MethodId.P2wpkh.rawValue,
            "bitkit",
            OnchainSendOutcome.Accepted(txid)
        )

        verify(
            paykitSdkService
        ).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            eq(PaykitSdkOperationLock.Priority.Ordered)
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `completed onchain proof remains durable when persistence and submission initially fail`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("transient submission failure"))
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        shouldFailNextSave = true
        repo.completeOnchainPayment(
            request,
            txid,
            MethodId.P2wpkh.rawValue,
            "bitkit",
            OnchainSendOutcome.Accepted(txid)
        )

        assertEquals(txid, storedProofs.single().proofData)
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `onchain proof cleanup failure does not retry delivery`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        shouldFailProofRemoval = true
        repo.completeOnchainPayment(
            request,
            txid,
            MethodId.P2wpkh.rawValue,
            "bitkit",
            OnchainSendOutcome.Accepted(txid)
        )
        repo.reconcile()

        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
        assertEquals(txid, storedProofs.single().proofData)
    }

    @Test
    fun `onchain proof submits when prepared proof cannot be loaded`() = test {
        val txid = "ab".repeat(32)
        val endpoint = MethodId.P2wpkh.rawValue
        val request = paymentRequest(endpoint)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, endpoint, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        shouldFailNextLoad = true
        repo.completeOnchainPayment(request, txid, endpoint, "bitkit", OnchainSendOutcome.Accepted(txid))
        repo.reconcile()

        val endpointCaptor = argumentCaptor<String>()
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            counterparty = any(),
            paymentRequestId = any(),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = endpointCaptor.capture(),
            proofJson = proofCaptor.capture(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertEquals(endpoint, endpointCaptor.firstValue)
        assertEquals(
            """{"data":"$txid","type":"${PaykitPaymentProofKind.Onchain.type}"}""",
            proofCaptor.firstValue,
        )
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `accepted onchain payment is reconciled from its exact recorded transaction`() = test {
        val txid = "ab".repeat(32)
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(record)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, txid))
        repo.reconcile()

        assertTrue(storedProofs.isEmpty())
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService).submitPaymentProof(
            counterparty = eq(request.counterparty),
            paymentRequestId = eq(request.paymentRequestId),
            paymentAppId = eq("bitkit"),
            paymentEndpointIdentifier = eq(MethodId.P2wpkh.rawValue),
            proofJson = proofCaptor.capture(),
            billingPeriod = isNull(),
            conversionQuoteId = isNull(),
            allowanceId = isNull(),
            priority = any(),
        )
        assertTrue(proofCaptor.firstValue.contains(txid))
    }

    @Test
    fun `typed accepted callback cannot invent proof when original guard cannot be read`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        val original = storedProofs.single()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenThrow(IllegalStateException("guard unavailable"))
        assertFalse(
            repo.completeOnchainPayment(
                request,
                "ab".repeat(32),
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted("ab".repeat(32)),
            )
        )
        assertEquals(listOf(original), storedProofs)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `shared golden restored software proof authorizes and completes exact observed successor`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val backup = lenientJson
            .decodeFromString<to.bitkit.models.WalletBackupV1>(bytes.decodeToString())
        val state = requireNotNull(backup.paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        wire.validateProofs(state.pendingProofs, WalletScope.default)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 2)
        val repo = paymentProofRepo()
        repo.restoreBackup(state.pendingProofs)
        assertEquals(WalletScope.default, storedProofs.single().onchainWalletId)
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(requireNotNull(wire.payerIdentity), PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt)
        val requestId = requireNotNull(wire.requestId)
        val request = paymentRequest(state.pendingProofs.single().paymentEndpointIdentifier).copy(
            paymentRequestId = requestId.paymentRequestId,
            counterparty = requestId.counterparty,
            amount = PaykitAmount(PaykitAsset.BTC, attempt.amountSats),
        )
        repo.authorizeOnchainRecovery(request, attempt).getOrThrow()
        assertEquals(state.pendingProofs.single().paymentIdentifier, storedProofs.single().paymentIdentifier)
        val winner = attempt.copy(evidence = OnchainSendEvidence.Observed)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(winner)
        assertTrue(repo.completeRecoveredOnchainPayment(request, winner))
        val completed = storedProofs.single()
        assertTrue(completed.onchainAcceptanceVerified)
        assertEquals(winner.txid, completed.paymentIdentifier)
        assertEquals(winner.txid, completed.proofData)
        storedProofs = listOf(completed.copy(onchainWalletId = "hardware-wallet", proofData = null))
        assertFalse(repo.completeRecoveredOnchainPayment(request, winner))
        storedProofs = listOf(completed.copy(identity = COUNTERPARTY, proofData = null))
        assertFalse(repo.completeRecoveredOnchainPayment(request, winner))
    }

    @Test
    fun `successor winner updates the original payer proof without creating another proof`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val original = "cd".repeat(32)
        val winner = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        storedProofs = storedProofs.map { it.copy(paymentIdentifier = original) }
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            acceptedAttempt(request, winner).copy(
                payerIdentity = LOCAL_IDENTITY,
                originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                candidateTxids = listOf(original, winner),
            ),
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("delivery temporarily unavailable"))

        assertTrue(
            repo.completeOnchainPayment(
                request,
                winner,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(winner),
            )
        )

        val proof = storedProofs.single()
        assertEquals(LOCAL_IDENTITY, proof.identity)
        assertEquals(request.id, proof.requestId)
        assertEquals(winner, proof.paymentIdentifier)
        assertEquals(winner, proof.proofData)
        assertTrue(proof.onchainAcceptanceVerified)
        assertFalse(repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).isSuccess)
    }

    @Test
    fun `a payment the chain shows below the asked amount sends no proof and leaves its request unpaid`() = test {
        val (request, repo) = requestPaidByForeignWinner(paidSats = 999uL)
        val started = storedProofs.single()

        assertFalse(
            repo.completeOnchainPayment(
                request,
                WINNER,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(WINNER),
            )
        )
        repo.reconcile()

        assertEquals(listOf(started), storedProofs)
        assertNull(started.proofData)
        verify(lightningRepo, never()).finishAcceptedShopActivity(any(), any())
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        verify(paykitSdkService, never()).submitPaymentProof(
            any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(),
        )
    }

    @Test
    fun `a payment the chain shows with exactly the asked amount sends its proof`() = test {
        val (request, repo) = requestPaidByForeignWinner(paidSats = 1_000uL)

        repo.reconcile()

        assertTrue(storedProofs.isEmpty())
        verify(lightningRepo).completeAcceptedShopFollowup(request.id, WINNER)
        verify(paykitSdkService).submitPaymentProof(
            eq(request.counterparty), eq(request.paymentRequestId), eq("bitkit"), eq(MethodId.P2wpkh.rawValue),
            any(), isNull(), isNull(), isNull(), any(),
        )
    }

    /** A request of 1,000 sats whose started payment was found as a transaction the journal did not build. */
    private suspend fun requestPaidByForeignWinner(
        paidSats: ULong,
    ): Pair<PaykitPaymentRequest, PaykitPaymentProofRepo> {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val original = "cd".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        storedProofs = storedProofs.map { it.copy(paymentIdentifier = original) }
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            acceptedAttempt(request, WINNER).copy(
                payerIdentity = LOCAL_IDENTITY,
                originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                candidateTxids = listOf(original, WINNER),
                paidAmountSats = paidSats.takeIf { it != request.amount.atomic },
            ),
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        return request to repo
    }

    @Test
    fun `original retry authorization retains payer proof and rejects identity switch`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val original = "cd".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        storedProofs = storedProofs.map { it.copy(paymentIdentifier = original) }
        val proof = storedProofs.single()
        val attempt = acceptedAttempt(request, original).copy(
            evidence = OnchainSendEvidence.Unknown,
            payerIdentity = LOCAL_IDENTITY,
            originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
            candidateTxids = listOf(original),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt)

        repo.authorizeOnchainRecovery(request, attempt).getOrThrow()
        assertEquals(listOf(proof), storedProofs)
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(COUNTERPARTY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        storedProofs = listOf(proof, proof.copy(identity = COUNTERPARTY))
        assertTrue(repo.authorizeOnchainRecovery(request, attempt).isFailure)
        assertEquals(listOf(proof, proof.copy(identity = COUNTERPARTY)), storedProofs)
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(LOCAL_IDENTITY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt.copy(payerIdentity = null))
        assertTrue(repo.authorizeOnchainRecovery(request, attempt.copy(payerIdentity = null)).isFailure)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `original retry uses the retained conversion quote and rejects expired or changed terms`() = test {
        val now = Clock.System.now()
        val period = PaykitBillingPeriod(now - 60.seconds, now + 3_600.seconds)
        val quote = PaymentConversionQuoteRecord(
            eventId = "650e8400-e29b-41d4-a716-446655440000",
            billingPeriod = period.sdkValue,
            rates = listOf(ConversionRate("btc", "0.00002")),
            validFrom = (now - 60.seconds).toString(),
            expiresAt = (now + 60.seconds).toString(),
            outboundStatus = null,
        )
        val request = paymentRequest(MethodId.P2wpkh.rawValue, billingPeriod = period).copy(
            amount = PaykitAmount(PaykitAsset.USD, 5_000_000uL),
            pricing = PaykitRequestPricing(PaymentConversion.PerPeriod, quotes = listOf(quote)),
        )
        val payment = request.payment(MethodId.P2wpkh, now, quoteId = quote.eventId)
        val original = "cd".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(
            request,
            MethodId.P2wpkh.rawValue,
            "bitkit",
            PaykitPaymentProofKind.Onchain,
            paymentTerms = payment,
        ).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, payment.amount.atomic).getOrThrow()
        storedProofs = storedProofs.map { it.copy(paymentIdentifier = original) }
        val proof = storedProofs.single()
        val attempt = acceptedAttempt(request, original).copy(
            amountSats = payment.amount.atomic,
            evidence = OnchainSendEvidence.Unknown,
            payerIdentity = LOCAL_IDENTITY,
            originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
            candidateTxids = listOf(original),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt)
        assertEquals(payment.expiresAt, repo.authorizeOnchainRecovery(request, attempt).getOrThrow())

        val expired = quote.copy(expiresAt = (now - 1.seconds).toString())
        val replacement = quote.copy(eventId = "750e8400-e29b-41d4-a716-446655440000")
        assertTrue(
            repo.authorizeOnchainRecovery(
                request.copy(pricing = request.pricing.copy(quotes = listOf(expired, replacement))),
                attempt,
            ).isFailure
        )
        val repriced = quote.copy(rates = listOf(ConversionRate("btc", "0.00003")))
        assertTrue(
            repo.authorizeOnchainRecovery(
                request.copy(pricing = request.pricing.copy(quotes = listOf(repriced))),
                attempt,
            ).isFailure
        )
        assertEquals(listOf(proof), storedProofs)
    }

    @Test
    fun `a closed payment is authorized by its stored or its delivered proof`() = test {
        val stored = closedProof(FIRST_TXID)
        val cases = mapOf(
            "stored" to (listOf(stored) to emptyList()),
            "stored on an older version" to (listOf(stored.copy(proofData = null)) to emptyList()),
            "delivered" to (emptyList<PendingPaykitPaymentProof>() to listOf(deliveredProof(WINNER))),
            "on its way" to (listOf(stored) to listOf(deliveredProof(FIRST_TXID))),
        )
        for ((name, proofs) in cases) {
            storedProofs = proofs.first
            whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord(proofs.second)))

            assertTrue(authorizeClosed().isSuccess, name)
        }
    }

    @Test
    fun `a closed payment is refused without a proof, or when a proof names another payment`() = test {
        val other = "ef".repeat(32)
        val stored = closedProof(FIRST_TXID)
        val none = emptyList<PendingPaykitPaymentProof>()
        val cases = mapOf(
            "no proof" to (none to emptyList()),
            "stored for another" to (listOf(closedProof(other)) to emptyList()),
            "delivered for another" to (none to listOf(deliveredProof(other))),
            "the places differ" to (listOf(stored) to listOf(deliveredProof(other))),
            "two delivered" to (none to listOf(deliveredProof(FIRST_TXID), deliveredProof(other))),
            "started without a transaction" to
                (listOf(stored, stored.copy(paymentIdentifier = null, proofData = null)) to emptyList()),
            "another payer" to (listOf(stored.copy(identity = COUNTERPARTY)) to emptyList()),
            "another address" to (listOf(stored.copy(onchainAddress = "bcrt1qother")) to emptyList()),
        )
        for ((name, proofs) in cases) {
            storedProofs = proofs.first
            whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord(proofs.second)))

            assertTrue(authorizeClosed().isFailure, name)
        }
    }

    @Test
    fun `a closed payment is refused for another payer or amount, and when the record cannot be read`() = test {
        storedProofs = listOf(closedProof(FIRST_TXID))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        assertTrue(authorizeClosed(CLOSED_PAYMENT.copy(payerIdentity = COUNTERPARTY)).isFailure)
        assertTrue(authorizeClosed(CLOSED_PAYMENT.copy(payerIdentity = null)).isFailure)
        assertTrue(authorizeClosed(CLOSED_PAYMENT.copy(amountSats = 999uL)).isFailure)

        whenever(paykitSdkService.paymentRequests()).thenReturn(emptyList())
        assertTrue(authorizeClosed().isFailure)
        whenever(paykitSdkService.paymentRequests()).thenThrow(IllegalStateException("closed"))
        assertTrue(authorizeClosed().isFailure)
    }

    @Test
    fun `a closed payment is refused while an open one of its request is not one of its versions`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        storedProofs = listOf(closedProof(FIRST_TXID))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val another = acceptedAttempt(request, "ef".repeat(32)).copy(evidence = OnchainSendEvidence.Pending)

        // Saved, and its proof not started yet: neither the proofs nor the record tell of it
        for (open in listOf(another, another.copy(txid = null))) {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(open)
            assertEquals(PaykitPaymentRequestError.OperationInProgress, authorizeClosed().exceptionOrNull())
        }
        whenever(lightningRepo.currentOnchainSendAttempt()).thenThrow(IllegalStateException("unreadable"))
        assertTrue(authorizeClosed().isFailure)
    }

    @Test
    fun `an open payment that is a version of the closed one, or of another request, does not refuse it`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        storedProofs = listOf(closedProof(FIRST_TXID))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val version = acceptedAttempt(request, FIRST_TXID.uppercase())

        for (open in listOf(version, version.copy(requestId = null, txid = "ef".repeat(32)))) {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(open)
            assertTrue(authorizeClosed().isSuccess)
        }
    }

    @Test
    fun `the request of a payment is found in the stored and in the delivered proofs, by any version`() = test {
        val id = paymentRequest(MethodId.P2wpkh.rawValue).id
        whenever(paykitSdkService.paymentRequests()).thenReturn(emptyList())
        assertNull(paymentProofRepo().requestOfOnchainPayment(listOf(FIRST_TXID)).getOrThrow())

        storedProofs = listOf(closedProof(FIRST_TXID))
        val found = paymentProofRepo().requestOfOnchainPayment(listOf("other", FIRST_TXID)).getOrThrow()
        assertEquals(id to LOCAL_IDENTITY, found)

        storedProofs = emptyList()
        whenever(paykitSdkService.paymentRequests()).thenThrow(IllegalStateException("closed"))
        assertTrue(paymentProofRepo().requestOfOnchainPayment(listOf(FIRST_TXID)).isFailure)
    }

    private suspend fun authorizeClosed(payment: OnchainSendAgain = CLOSED_PAYMENT) =
        paymentProofRepo().authorizeClosedOnchainPayment(paymentRequest(MethodId.P2wpkh.rawValue), payment)

    private fun closedProof(txid: String) = PendingPaykitPaymentProof(
        identity = LOCAL_IDENTITY,
        requestId = paymentRequest(MethodId.P2wpkh.rawValue).id,
        paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
        paymentAppId = "bitkit",
        kind = PaykitPaymentProofKind.Onchain,
        paymentStarted = true,
        paymentIdentifier = txid,
        proofData = txid,
        onchainAddress = ONCHAIN_ADDRESS,
        onchainAmountSats = 1_000uL,
        onchainWalletId = WalletScope.default,
        onchainAcceptanceVerified = true,
    )

    private fun deliveredProof(txid: String): PaymentProofRecord {
        val exported = mock<PrivateJsonObject> {
            on { exportText() }.thenReturn("""{"type":"bitcoin-onchain-txid","data":"$txid"}""")
        }
        return mock {
            on { proof }.thenReturn(exported)
            on { paymentEndpointIdentifier }.thenReturn(MethodId.P2wpkh.rawValue)
        }
    }

    @Test
    fun `candidate winner cannot replace a proof bound outside its original family`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val winner = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        storedProofs = storedProofs.map { it.copy(paymentIdentifier = "ef".repeat(32)) }
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            acceptedAttempt(request, winner).copy(
                payerIdentity = LOCAL_IDENTITY,
                originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
                candidateTxids = listOf("cd".repeat(32), winner),
            ),
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))

        repo.reconcile()

        assertNull(storedProofs.single().proofData)
        assertEquals("ef".repeat(32), storedProofs.single().paymentIdentifier)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
        verify(lightningRepo, never()).finishAcceptedShopActivity(any(), any())
    }

    @Test
    fun `reconcile only resolves the request tied to exact transaction evidence`() = test {
        val secondPaymentRequestId = "550e8400-e29b-41d4-a716-446655440001"
        val firstRequest = paymentRequest(MethodId.P2wpkh.rawValue)
        val secondRequest = paymentRequest(MethodId.P2wpkh.rawValue, secondPaymentRequestId)
        whenever(paykitSdkService.paymentRequests()).thenReturn(
            listOf(
                paymentRequestRecord(paymentRequestId = PAYMENT_REQUEST_ID),
                paymentRequestRecord(paymentRequestId = secondPaymentRequestId),
            ),
        )
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenReturn(paymentRequestRecord())
        val repo = paymentProofRepo()
        repo.prepare(firstRequest, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(firstRequest, ONCHAIN_ADDRESS, firstRequest.amount.atomic).getOrThrow()
        repo.prepare(secondRequest, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(secondRequest, ONCHAIN_ADDRESS, secondRequest.amount.atomic).getOrThrow()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(firstRequest, "ab".repeat(32)))

        repo.reconcile()

        assertEquals(
            listOf(PAYMENT_REQUEST_ID),
            repo.onchainPaymentResolutions.value.map { it.requestId.paymentRequestId },
        )
        assertNull(storedProofs.single { it.requestId == secondRequest.id }.proofData)
    }

    @Test
    fun `uncertain onchain payment does not infer broadcast from destination or amount`() = test {
        val record = paymentRequestRecord()
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        repo.reconcile()

        assertTrue(storedProofs.single().onchainMatchingTransactionIdsBeforeAttempt.isEmpty())
        assertNull(storedProofs.single().proofData)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `Shop reconciliation never holds proof mutex while finishing attempt activity`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, txid))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val finishing = CompletableDeferred<Unit>()
        val proofLockReleased = CompletableDeferred<Unit>()
        whenever(lightningRepo.finishAcceptedShopActivity(request.id, txid)).doSuspendableAnswer {
            finishing.complete(Unit)
            proofLockReleased.await()
        }
        val reconciliation = launch { repo.reconcile() }
        finishing.await()
        withTimeout(1_000) {
            repo.backupSnapshot()
            proofLockReleased.complete(Unit)
            reconciliation.join()
        }
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `accepted onchain payment survives identity contention and reconciles once after restart`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, txid))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        val originalProof = storedProofs.single()
        whenever(paykitSdkService.identityStatus()).doSuspendableAnswer {
            throw PaykitException.SharedStateBusy("shared_state_busy", "Locked")
        }

        assertFailsWith<PaykitException.SharedStateBusy> {
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid),
            )
        }
        assertEquals(originalProof, storedProofs.single())
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )

        doReturn(IdentityStatus(LOCAL_IDENTITY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
            .whenever(paykitSdkService).identityStatus()
        val restored = paymentProofRepo()
        restored.reconcile()
        restored.reconcile()

        assertTrue(storedProofs.isEmpty())
        verify(lightningRepo).completeAcceptedShopFollowup(request.id, txid)
        verify(paykitSdkService).submitPaymentProof(
            eq(request.counterparty),
            eq(request.paymentRequestId),
            eq("bitkit"),
            eq(MethodId.P2wpkh.rawValue),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `accepted Shop activity failure retains original proof for reconciliation before delivery`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, txid))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(lightningRepo.finishAcceptedShopActivity(request.id, txid))
            .thenThrow(IllegalStateException("local activity unavailable"))

        assertFalse(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid),
            ),
        )
        assertTrue(storedProofs.single().paymentStarted)
        assertNull(storedProofs.single().proofData)
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )

        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(COUNTERPARTY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        repo.reconcile()
        assertTrue(storedProofs.single().paymentStarted)
        assertNull(storedProofs.single().proofData)
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(LOCAL_IDENTITY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))

        doReturn(Unit).whenever(lightningRepo).finishAcceptedShopActivity(request.id, txid)
        repo.reconcile()

        assertTrue(storedProofs.isEmpty())
        verify(lightningRepo).completeAcceptedShopFollowup(request.id, txid)
        verify(paykitSdkService).submitPaymentProof(
            eq(request.counterparty),
            eq(request.paymentRequestId),
            eq("bitkit"),
            eq(MethodId.P2wpkh.rawValue),
            any(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `completed onchain proof retries after a newer send replaces the bounded guard`() = test {
        val txid = "ab".repeat(32)
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val record = paymentRequestRecord()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("delivery unavailable"))
            .thenReturn(record)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        assertTrue(
            repo.completeOnchainPayment(
                request,
                txid,
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted(txid)
            )
        )
        repo.reconcile()
        assertEquals(txid, storedProofs.single().proofData)
        assertTrue(storedProofs.single().onchainAcceptanceVerified)

        val newerRequest = paymentRequest(MethodId.P2wpkh.rawValue, "550e8400-e29b-41d4-a716-446655440001")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(newerRequest, "cd".repeat(32)))
        paymentProofRepo().reconcile()

        assertTrue(storedProofs.isEmpty())
        val proofCaptor = argumentCaptor<String>()
        verify(paykitSdkService, times(2)).submitPaymentProof(
            eq(request.counterparty),
            eq(request.paymentRequestId),
            eq("bitkit"),
            eq(MethodId.P2wpkh.rawValue),
            proofCaptor.capture(),
            isNull(),
            isNull(),
            isNull(),
            any(),
        )
        assertTrue(proofCaptor.allValues.all { it.contains(txid) })
        verify(lightningRepo, never()).completeAcceptedShopFollowup(newerRequest.id, "cd".repeat(32))
    }

    @Test
    fun `a hardware proof moves to its wallet's new id and leaves others alone`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        fun proof(walletId: String) = PendingPaykitPaymentProof(
            identity = LOCAL_IDENTITY,
            requestId = request.id,
            paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
            paymentAppId = "bitkit",
            kind = PaykitPaymentProofKind.Onchain,
            paymentStarted = true,
            paymentIdentifier = "ab".repeat(32),
            onchainWalletId = walletId,
        )
        storedProofs = listOf(proof("jade:older"), proof("trezor:other"), proof(WalletScope.default))
        val repo = paymentProofRepo()

        val before = repo.hardwareWalletIds()
        repo.moveHardwareProofs(fromWalletId = "jade:older", toWalletId = "jade:current")
        repo.moveHardwareProofs(fromWalletId = WalletScope.default, toWalletId = "jade:current")

        assertEquals(setOf("jade:older", "trezor:other"), before)
        assertEquals(
            listOf("jade:current", "trezor:other", WalletScope.default),
            storedProofs.map { it.onchainWalletId }
        )
    }

    @Test
    fun `legacy completed onchain proof without acknowledgement stays blocked after guard replacement`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        storedProofs = listOf(
            PendingPaykitPaymentProof(
                identity = LOCAL_IDENTITY, requestId = request.id, paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
                paymentAppId = "bitkit", kind = PaykitPaymentProofKind.Onchain, paymentStarted = true,
                paymentIdentifier = txid, proofData = txid,
            )
        )
        val newerRequest = paymentRequest(MethodId.P2wpkh.rawValue, "550e8400-e29b-41d4-a716-446655440001")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(newerRequest, "cd".repeat(32)))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))

        paymentProofRepo().reconcile()

        assertEquals(1, storedProofs.size)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
    }

    @Test
    fun `txid-only onchain completion cannot mint acknowledged evidence`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))

        assertFalse(repo.completeOnchainPayment(request, "ab".repeat(32), MethodId.P2wpkh.rawValue, "bitkit"))
        assertNull(storedProofs.single().proofData)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `exact positive guard upgrades an unmarked completed proof durably`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        storedProofs = listOf(
            PendingPaykitPaymentProof(
                identity = LOCAL_IDENTITY,
                requestId = request.id,
                paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
                paymentAppId = "bitkit",
                kind = PaykitPaymentProofKind.Onchain,
                paymentStarted = true,
                paymentIdentifier = txid,
                proofData = txid,
            ),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            acceptedAttempt(request, txid).copy(evidence = OnchainSendEvidence.Observed),
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenThrow(IllegalStateException("delivery unavailable"))
        paymentProofRepo().reconcile()

        assertTrue(storedProofs.single().onchainAcceptanceVerified)
        verify(lightningRepo).completeAcceptedShopFollowup(request.id, txid)
    }

    @Test
    fun `mismatched accepted outcome cannot verify a different proof txid`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic).getOrThrow()

        assertFalse(
            repo.completeOnchainPayment(
                request,
                "ab".repeat(32),
                MethodId.P2wpkh.rawValue,
                "bitkit",
                OnchainSendOutcome.Accepted("cd".repeat(32)),
            )
        )
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
        assertNull(storedProofs.single().proofData)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
    }

    @Test
    fun `malformed completed onchain proof is neither delivered nor used to complete the guard`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        storedProofs = listOf(
            PendingPaykitPaymentProof(
                identity = LOCAL_IDENTITY, requestId = request.id, paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
                paymentAppId = "bitkit",
                kind = PaykitPaymentProofKind.Onchain, paymentStarted = true, paymentIdentifier = txid,
                proofData = "cd".repeat(32),
            )
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, txid))

        paymentProofRepo().reconcile()

        assertEquals(1, storedProofs.size)
        verify(paykitSdkService, never()).submitPaymentProof(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            isNull(),
            isNull(),
            any(),
        )
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
    }

    @Test
    fun `cancel preparation does not remove another identity proof`() = test {
        val request = paymentRequest(MethodId.Bolt11.rawValue)
        val otherIdentityProof = PendingPaykitPaymentProof(
            identity = "pubky${"a".repeat(52)}",
            requestId = request.id,
            paymentEndpointIdentifier = MethodId.Bolt11.rawValue,
            kind = PaykitPaymentProofKind.Lightning,
            paymentAppId = "bitkit",
        )
        storedProofs = listOf(otherIdentityProof)
        val repo = paymentProofRepo()

        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.cancelPreparation(request)

        assertEquals(listOf(otherIdentityProof), storedProofs)
    }

    @Test
    fun `subscription cancellation discards only unstarted preparation`() = test {
        val period = PaykitBillingPeriod(
            startsAt = Instant.parse("2027-01-01T08:00:00Z"),
            endsAt = Instant.parse("2027-02-01T08:00:00Z"),
        )
        val request = paymentRequest(MethodId.Bolt11.rawValue, billingPeriod = period)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()

        val protectedRequestIds = repo.protectedRequestIdsForSubscriptionCancellation(
            LOCAL_IDENTITY,
            PaykitSubscriptionId(PAYMENT_REQUEST_ID, COUNTERPARTY),
        ).getOrThrow()

        assertTrue(protectedRequestIds.isEmpty())
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `subscription cancellation preserves a started payment`() = test {
        val period = PaykitBillingPeriod(
            startsAt = Instant.parse("2027-01-01T08:00:00Z"),
            endsAt = Instant.parse("2027-02-01T08:00:00Z"),
        )
        val request = paymentRequest(MethodId.Bolt11.rawValue, billingPeriod = period)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.Bolt11.rawValue, "bitkit", PaykitPaymentProofKind.Lightning).getOrThrow()
        repo.associateLightningPayment(request, PAYMENT_HASH, MethodId.Bolt11.rawValue, "bitkit").getOrThrow()

        val protectedRequestIds = repo.protectedRequestIdsForSubscriptionCancellation(
            LOCAL_IDENTITY,
            PaykitSubscriptionId(PAYMENT_REQUEST_ID, COUNTERPARTY),
        ).getOrThrow()

        assertEquals(setOf(request.id), protectedRequestIds)
        assertEquals(listOf(request.id), storedProofs.map { it.requestId })
    }

    @Test
    fun `definite hardware prebroadcast denial releases only the exact original proof`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        val original = storedProofs.single()
        storedProofs = storedProofs + original.copy(onchainWalletId = "foreign-wallet")
        assertTrue(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertEquals(listOf(original.copy(onchainWalletId = "foreign-wallet")), storedProofs)
    }

    @Test
    fun `hardware cleanup cannot release attempted candidate foreign context or failed durable removal`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        val original = storedProofs.single()
        assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, true))
        assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, "foreign-wallet", LOCAL_IDENTITY, false))
        assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, WalletScope.default, LOCAL_IDENTITY, false))
        assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, COUNTERPARTY, false))
        assertFalse(
            repo.failHardwareOnchainPaymentBeforeDispatch(
                request.copy(paymentRequestId = "different-request"),
                walletId,
                LOCAL_IDENTITY,
                false,
            )
        )
        assertEquals(listOf(original), storedProofs)
        shouldFailNextSave = true
        assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertEquals(listOf(original), storedProofs)
        assertEquals(
            PaykitPaymentRequestError.OperationInProgress,
            repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).exceptionOrNull()
        )
        for (retained in listOf(
            original.copy(paymentIdentifier = "ab".repeat(32)),
            original.copy(onchainAcceptanceVerified = true),
        )) {
            storedProofs = listOf(retained)
            assertFalse(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
            assertEquals(listOf(retained), storedProofs)
        }
    }

    @Test
    fun `denied hardware cleanup retries original private version before removing proof`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId, 7uL).getOrThrow()
        assertTrue(
            repo.retainHardwareOnchainCandidate(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        assertTrue(
            repo.clearHardwareOnchainCandidateBeforeDispatch(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
                false
            )
        )
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL))
            .thenReturn(Result.failure(IllegalStateException("storage")), Result.success(Unit))
        assertTrue(runCatching { repo.backupSnapshot() }.isFailure)
        paymentProofRepo().reconcile()
        assertTrue(storedProofs.single().hardwareDispatchDenied)
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        paymentProofRepo().reconcile()
        assertTrue(storedProofs.isEmpty())
        verify(privatePaykitRepo, times(2)).releasePrivatePaymentListVersion(request.id.counterparty, 7uL)
    }

    @Test
    fun `queued hardware denial survives reopen and finishes cleanup before another preparation`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        assertTrue(
            repo.retainHardwareOnchainCandidate(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        assertTrue(
            repo.clearHardwareOnchainCandidateBeforeDispatch(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
                false
            )
        )
        // Kill after the durable denial, before the sheet's cleanup callback.
        val reopened = paymentProofRepo()
        reopened.reconcile()
        assertTrue(storedProofs.isEmpty())
        assertTrue(
            reopened.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).isSuccess
        )
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `first queued expiry clears only the exact unsubmitted hardware candidate`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        assertTrue(
            repo.retainHardwareOnchainCandidate(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        val retained = storedProofs.single()
        suspend fun clear(prior: Boolean = false, candidate: String = txid, address: String = ONCHAIN_ADDRESS) =
            repo.clearHardwareOnchainCandidateBeforeDispatch(
                request.id,
                walletId,
                candidate,
                LOCAL_IDENTITY,
                address,
                request.amount.atomic,
                prior
            )
        assertFalse(clear(prior = true))
        assertFalse(clear(candidate = "cd".repeat(32)))
        assertFalse(clear(address = "other-address"))
        for (accepted in listOf(retained.copy(onchainAcceptanceVerified = true), retained.copy(proofData = txid))) {
            storedProofs = listOf(accepted)
            assertFalse(clear())
            assertEquals(listOf(accepted), storedProofs)
        }
        storedProofs = listOf(retained)
        assertTrue(clear())
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        assertTrue(storedProofs.single().hardwareDispatchDenied)
        assertTrue(repo.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `signed hardware Shop receipt restores exact bytes before explicit retry`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val signed =
            HwFundingSignedTx(
                "02000000000101f7c5a048189164c6b05b07516b5dbb9c826c601d12dc4ed97f0069618b8b7c1601" +
                    "00000000fdffffff024179010000000000160014f066a63663b0d464b31a7a88619beae011c3fb7b" +
                    "e80300000000000016001483ea855bb508cb08ed9e8cf9152d8927871c19aa02473044022052c5a1" +
                    "5ade616af16f314bcc2ae15bf4ef4996e0f2315794e647ba6c955745b602200f3095f4a7deb39a94" +
                    "716c0fd2001a2fbff1861a8ff0c2015739a40a62891c22012102cb13c86b55418d0e3bccf2911539" +
                    "4e1fb6a9f209d3f59dc9bbb0805b253464cb724c0300",
                141uL,
                2uL,
                request.amount.atomic + 141uL
            )
        val txid = SignedTransactionId.fromHex(signed.serializedTx)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        // Snapshot at the authorization boundary, before any broadcast callback can save a receipt.
        repo.markOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            walletId,
            7uL,
            signedTx = signed,
            previousPrivatePaymentListVersion = 6uL,
        ).getOrThrow()
        assertEquals(false, storedProofs.single().hardwareDispatchAttempted)
        val encoded = Json.encodeToString(repo.backupSnapshot())
        storedProofs = emptyList()
        val reopened = paymentProofRepo()
        reopened.restoreBackup(Json.decodeFromString<List<PaykitPaymentStateBackup.Proof>>(encoded))
        whenever(
            privatePaykitRepo.consumePrivatePaymentList(eq(request.counterparty), any())
        ).thenReturn(Result.success(Unit))
        assertEquals(
            RetainedHardwareOnchainPayment(signed, false),
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        verify(
            privatePaykitRepo
        ).consumePrivatePaymentList(eq(request.counterparty), argThat { paymentListVersion == 7uL })
        val otherRequest = paymentRequest(MethodId.P2wpkh.rawValue, paymentRequestId = "another-order")
        assertTrue(
            reopened.prepare(otherRequest, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).isFailure
        )
        whenever(privatePaykitRepo.consumePrivatePaymentList(eq(request.counterparty), any()))
            .thenReturn(Result.failure(IllegalStateException("private state unavailable")))
        var blockedByStorage = false
        try {
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        } catch (_: IllegalStateException) {
            blockedByStorage = true
        }
        assertTrue(blockedByStorage)
        whenever(privatePaykitRepo.consumePrivatePaymentList(eq(request.counterparty), any()))
            .thenReturn(Result.failure(PrivatePaykitError.PaymentListAlreadyConsumed))
        assertEquals(
            signed,
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )?.signedTx
        )
        whenever(
            privatePaykitRepo.consumePrivatePaymentList(eq(request.counterparty), any())
        ).thenReturn(Result.success(Unit))
        assertNull(
            reopened.retainedHardwareOnchainPayment(
                request.id,
                "other-wallet",
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        assertNull(
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                COUNTERPARTY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        assertNull(
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                "other-address",
                request.amount.atomic
            )
        )
        assertNull(
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic + 1uL
            )
        )
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
        assertEquals(7uL, storedProofs.single().privatePaymentListVersion)
        assertEquals(6uL, storedProofs.single().previousPrivatePaymentListVersion)
        whenever(privatePaykitRepo.releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL))
            .thenReturn(
                Result.failure(IllegalStateException("private state storage")),
                Result.success(Unit),
                Result.success(Unit)
            )
        val original = storedProofs.single()
        assertFalse(reopened.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertEquals(listOf(original), storedProofs)
        // A restart must retain the original version while cleanup is unfinished.
        val retryCleanup = paymentProofRepo()
        shouldFailProofRemoval = true
        assertFalse(retryCleanup.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertEquals(listOf(original), storedProofs)
        assertTrue(
            paymentProofRepo().failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false)
        )
        assertTrue(storedProofs.isEmpty())
        verify(privatePaykitRepo, times(3)).releasePrivatePaymentListVersion(request.id.counterparty, 7uL, 6uL)
        reopened.restoreBackup(Json.decodeFromString<List<PaykitPaymentStateBackup.Proof>>(encoded))
        assertTrue(
            reopened.retainHardwareOnchainCandidate(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
                signed
            )
        )
        assertEquals(
            false,
            storedProofs.single().hardwareDispatchAttempted,
            "Retaining the signed candidate is not native dispatch"
        )
        assertFalse(
            reopened.markHardwareOnchainDispatch(
                request.id,
                walletId,
                txid,
                COUNTERPARTY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        assertEquals(false, storedProofs.single().hardwareDispatchAttempted)
        assertTrue(
            reopened.markHardwareOnchainDispatch(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )
        )
        val dispatched = Json.encodeToString(reopened.backupSnapshot())
        storedProofs = emptyList()
        reopened.restoreBackup(Json.decodeFromString<List<PaykitPaymentStateBackup.Proof>>(dispatched))
        assertEquals(
            true,
            reopened.retainedHardwareOnchainPayment(
                request.id,
                walletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic
            )?.hasAttemptedBroadcast
        )
        assertFalse(reopened.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, false))
        assertEquals(1, storedProofs.size)
    }

    @Test
    fun `hardware refusal navigation hint survives reopen and clears on dispatch`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val raw = requireNotNull(javaClass.getResourceAsStream("/hardware-signed-transaction.hex"))
            .bufferedReader().readText().trim()
        val signed = HwFundingSignedTx(raw, 141uL, 2uL, request.amount.atomic + 141uL)
        val txid = SignedTransactionId.fromHex(raw)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(
            request,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
            walletId,
            signedTx = signed
        ).getOrThrow()
        assertTrue(
            repo.markHardwareOnchainDispatch(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
            )
        )
        assertFalse(
            repo.markHardwareRefusedForNavigation(
                request.id,
                walletId,
                txid,
                COUNTERPARTY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
            )
        )
        assertTrue(
            repo.markHardwareRefusedForNavigation(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
            )
        )
        val reopened = paymentProofRepo()
        val restored = reopened.retainedHardwareOnchainPayment(
            request.id,
            walletId,
            LOCAL_IDENTITY,
            ONCHAIN_ADDRESS,
            request.amount.atomic,
        )
        assertEquals(RetainedHardwareOnchainPayment(signed, true, true), restored)
        assertFalse(reopened.failHardwareOnchainPaymentBeforeDispatch(request, walletId, LOCAL_IDENTITY, true))
        assertTrue(
            reopened.markHardwareOnchainDispatch(
                request.id,
                walletId,
                txid,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
            )
        )
        assertFalse(storedProofs.single().hardwareRefusedForNavigation)
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
    }

    @Test
    fun `prebroadcast hardware candidate survives repository reopen without claiming acceptance`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        suspend fun retainCandidate(
            address: String = ONCHAIN_ADDRESS,
            amount: ULong = request.amount.atomic,
            candidateTxid: String = txid,
        ) = repo.retainHardwareOnchainCandidate(request.id, walletId, candidateTxid, LOCAL_IDENTITY, address, amount)
        assertFalse(retainCandidate(address = "other-address"))
        assertFalse(retainCandidate(amount = request.amount.atomic + 1uL))
        assertTrue(retainCandidate())
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        assertNull(storedProofs.single().proofData)
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
        assertFalse(retainCandidate(candidateTxid = "cd".repeat(32)))
        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.success(true))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        ).thenReturn(paymentRequestRecord())
        paymentProofRepo().reconcile()
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            eq(MethodId.P2wpkh.rawValue),
            eq("""{"data":"$txid","type":"bitcoin-onchain-txid"}"""),
            isNull(),
            isNull(),
            isNull(),
            any()
        )
        assertTrue(storedProofs.isEmpty())
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `hardware core txid remains pending until fresh exact observation then resumes original proof`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.success(false))

        assertFalse(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        assertNull(storedProofs.single().proofData)
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
        assertEquals(
            PaykitPaymentRequestError.OperationInProgress,
            repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).exceptionOrNull()
        )
        repo.failOnchainPayment(request)
        assertEquals(1, storedProofs.size)
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())

        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.success(true))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenReturn(paymentRequestRecord())
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(acceptedAttempt(request, "cd".repeat(32)))
        paymentProofRepo().reconcile()
        verify(lightningRepo, never()).completeAcceptedShopFollowup(any(), any())
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            eq(MethodId.P2wpkh.rawValue),
            eq("""{"data":"$txid","type":"bitcoin-onchain-txid"}"""),
            isNull(),
            isNull(),
            isNull(),
            any()
        )
        assertTrue(storedProofs.isEmpty())
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `restored verified hardware proof waits for original activity reconstruction`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        storedProofs = listOf(
            storedProofs.single().copy(
                paymentIdentifier = txid, proofData = txid, onchainAcceptanceVerified = true,
            )
        )
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic))
            .thenReturn(Result.success(false))
        paymentProofRepo().reconcile()
        assertEquals(txid, storedProofs.single().proofData)
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        whenever(hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic))
            .thenReturn(Result.success(true))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenReturn(paymentRequestRecord())
        paymentProofRepo().reconcile()
        assertTrue(storedProofs.isEmpty())
        verify(hwWalletRepo, times(2)).observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `hardware fresh observation submits completed durable proof with original wallet`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "cd".repeat(32)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.success(true))
        // No delivery session: preserve the verified proof durably for later delivery.
        assertTrue(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertEquals(txid, storedProofs.single().proofData)
        assertTrue(storedProofs.single().onchainAcceptanceVerified)
        assertEquals(walletId, storedProofs.single().onchainWalletId)
        assertEquals(request.id, repo.onchainPaymentResolutions.value.single().requestId)
        whenever(hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic))
            .thenReturn(Result.success(false))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))
        whenever(
            paykitSdkService.submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        )
            .thenReturn(paymentRequestRecord())
        repo.reconcile()
        assertTrue(storedProofs.isEmpty())
        verify(hwWalletRepo).observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        verify(paykitSdkService).submitPaymentProof(
            any(),
            any(),
            any(),
            eq(MethodId.P2wpkh.rawValue),
            eq("""{"data":"$txid","type":"bitcoin-onchain-txid"}"""),
            isNull(),
            isNull(),
            isNull(),
            eq(PaykitSdkOperationLock.Priority.Ordered),
        )
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `restoring an observed hardware proof requires activity reconstruction again`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "cd".repeat(32)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        whenever(hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic))
            .thenReturn(Result.success(true))
        assertTrue(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        val completed = storedProofs.single()
        repo.restoreBackup(repo.backupSnapshot())
        assertEquals(completed, storedProofs.single())
        whenever(hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic))
            .thenReturn(Result.success(false))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord()))

        repo.reconcile()

        assertEquals(completed, storedProofs.single())
        verify(hwWalletRepo, times(2)).observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `hardware observation errors and changed transaction id retain only the original pending lookup`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val txid = "ab".repeat(32)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.failure(AppError("lookup failed")))
        assertFalse(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertFalse(repo.completeHardwareOnchainPayment(request.id, "different-wallet", txid, LOCAL_IDENTITY))
        assertFalse(repo.completeHardwareOnchainPayment(request.id, walletId, "cd".repeat(32), LOCAL_IDENTITY))
        repo.reconcile()
        assertEquals(txid, storedProofs.single().paymentIdentifier)
        assertNull(storedProofs.single().proofData)
        assertFalse(storedProofs.single().onchainAcceptanceVerified)
        verify(hwWalletRepo, times(2)).observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `hardware callback cannot verify another identity with the same request and wallet`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        val original = storedProofs.single()
        val other = original.copy(identity = COUNTERPARTY)
        storedProofs = listOf(other)
        whenever(
            paykitSdkService.identityStatus()
        ).thenReturn(IdentityStatus(COUNTERPARTY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        whenever(
            hwWalletRepo.observeExactTransaction(walletId, txid, ONCHAIN_ADDRESS, request.amount.atomic)
        ).thenReturn(Result.success(true))

        assertFalse(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertEquals(listOf(other), storedProofs)
        verify(hwWalletRepo, never()).observeExactTransaction(any(), any(), any(), any())

        storedProofs = listOf(original, other)
        assertTrue(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertTrue(storedProofs.first { it.identity == LOCAL_IDENTITY }.onchainAcceptanceVerified)
        assertEquals(other, storedProofs.first { it.identity == COUNTERPARTY })
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `Core exception after hardware Shop start survives dismissal and reopen without a new payment`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "original-hardware-wallet"
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.cancelPreparation(request)
        assertTrue(storedProofs.isEmpty())
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        val context = mock<Context>()
        whenever(context.getString(any())).thenReturn("message")
        val connected = mock<HwConnectedDevice>()
        val funding = HwFundingTransaction("psbt", 1000uL, 2.0f, 2000uL, 2uL)
        val signed =
            HwFundingSignedTx(
                requireNotNull(
                    javaClass.getResourceAsStream("/hardware-signed-transaction.hex")
                ).bufferedReader().readText().trim(),
                1000uL,
                2uL,
                2000uL
            )
        whenever(hwWalletRepo.needsPassphrase(walletId)).thenReturn(false)
        whenever(hwWalletRepo.isQrWallet(walletId)).thenReturn(false)
        whenever(hwWalletRepo.reconnectTimeout(walletId)).thenReturn(30.seconds)
        whenever(hwWalletRepo.ensureConnected(walletId)).thenReturn(Result.success(connected))
        whenever(hwWalletRepo.composeFundingTransaction(walletId, ONCHAIN_ADDRESS, request.amount.atomic, 2uL))
            .thenReturn(Result.success(funding))
        whenever(hwWalletRepo.signFunding(walletId, funding)).thenReturn(Result.success(signed))
        whenever(hwWalletRepo.broadcastFunding(signed))
            .thenReturn(Result.failure(BroadcastException.ElectrumException("response lost after dispatch")))
        whenever(hwWalletRepo.broadcastFundingAtBoundary(any(), org.mockito.kotlin.anyOrNull(), any()))
            .doSuspendableAnswer {
                it.getArgument<suspend () -> Unit>(2)()
                hwWalletRepo.broadcastFunding(it.getArgument(0), it.getArgument(1))
            }
        val send = HwSendViewModel(context, hwWalletRepo, mock(), mock<CoreService>(), mock(), repo, mock())
        send.signAndBroadcast(
            HwSendRequest(
                walletId,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
                2uL,
                emptyList(),
                request.id,
                LOCAL_IDENTITY,
            ),
            prepareContactPayment = { receipt ->
                assertEquals(signed, receipt)
                repo.markOnchainPaymentStarted(
                    request,
                    ONCHAIN_ADDRESS,
                    request.amount.atomic,
                    walletId,
                    signedTx = receipt
                ).getOrThrow()
                true
            },
            authorizeContactPayment = {
                verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
                val backup = Json.encodeToString(repo.backupSnapshot())
                storedProofs = emptyList()
                val reopened = paymentProofRepo()
                reopened.restoreBackup(Json.decodeFromString<List<PaykitPaymentStateBackup.Proof>>(backup))
                assertEquals(
                    RetainedHardwareOnchainPayment(signed, false),
                    reopened.retainedHardwareOnchainPayment(
                        request.id,
                        walletId,
                        LOCAL_IDENTITY,
                        ONCHAIN_ADDRESS,
                        request.amount.atomic,
                    ),
                )
                true
            },
        )
        advanceUntilIdle()
        assertFalse(send.uiState.value.isSigning)
        assertTrue(send.uiState.value.isBroadcastUnresolved)
        assertTrue(storedProofs.single().paymentStarted)
        assertEquals(
            "605fe246a6d51450ecff51ac3d0415f8824964e06a60ed6e186fa163cf1e9d4e",
            storedProofs.single().paymentIdentifier
        )
        assertEquals(true, storedProofs.single().hardwareDispatchAttempted)

        // Both generic failure and preparation cancellation must preserve an already dispatched Shop payment.
        repo.failOnchainPayment(request)
        repo.cancelPreparation(request)
        send.cancel()
        assertTrue(send.uiState.value.hasPendingBroadcast)
        assertTrue(storedProofs.single().paymentStarted)
        assertNull(storedProofs.single().proofData)
        assertEquals(
            PaykitPaymentRequestError.OperationInProgress,
            paymentProofRepo().prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain)
                .exceptionOrNull()
        )
        verify(hwWalletRepo, times(1)).broadcastFunding(signed)
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    @Test
    fun `hardware candidate save failure leaves started proof blocking a fresh payment`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val walletId = "hardware-wallet"
        val txid = "ab".repeat(32)
        val repo = paymentProofRepo()
        repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain).getOrThrow()
        repo.markOnchainPaymentStarted(request, ONCHAIN_ADDRESS, request.amount.atomic, walletId).getOrThrow()
        val original = storedProofs.single()
        shouldFailNextSave = true

        assertFalse(repo.completeHardwareOnchainPayment(request.id, walletId, txid, LOCAL_IDENTITY))
        assertEquals(listOf(original), storedProofs)
        assertTrue(original.paymentStarted)
        assertNull(original.paymentIdentifier)
        assertNull(original.proofData)
        assertTrue(
            repo.prepare(request, MethodId.P2wpkh.rawValue, "bitkit", PaykitPaymentProofKind.Onchain)
                .exceptionOrNull() is PaykitPaymentRequestError.OperationInProgress
        )
        verify(hwWalletRepo, never()).observeExactTransaction(any(), any(), any(), any())
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
    }

    @Test
    fun `ended Shop request releases a payment that never reached the network`() = test {
        for (state in listOf(
            PaymentRequestLifecycleState.CANCELED,
            PaymentRequestLifecycleState.REJECTED,
            PaymentRequestLifecycleState.PROPOSAL_EXPIRED,
        )) {
            val attempt = unknownShopAttempt("ab".repeat(32))
            storedProofs = listOf(startedOnchainProof(attempt))
            whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(paymentRequestRecord(state = state)))
            stubAbandon(attempt)
            val wallet = FakeReleaseWallet()

            val result = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}

            assertTrue(result.isSuccess)
            assertEquals(attempt, wallet.checked)
            assertEquals(1, wallet.broadcasts)
            assertTrue(storedProofs.isEmpty())
        }
        val requestId = requireNotNull(unknownShopAttempt("ab".repeat(32)).requestId)
        verify(allowanceExecutor, times(3)).onchainSendReleased(LOCAL_IDENTITY, requestId)
    }

    @Test
    fun `release stays unfinished while its allowance outcome cannot be recorded`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        val proof = startedOnchainProof(attempt)
        storedProofs = listOf(proof)
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
        stubAbandon(attempt)
        whenever(allowanceExecutor.onchainSendReleased(any(), any())).thenThrow(RuntimeException("ledger"))

        val result = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, FakeReleaseWallet()) {}

        assertTrue(result.isFailure)
        assertEquals(listOf(proof), storedProofs)
        verify(lightningRepo, never()).abandonUnbroadcastOnchainSend(any(), any())
    }

    @Test
    fun `payment that may still confirm or whose request is open keeps its proof`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        val proof = startedOnchainProof(attempt)
        stubAbandon(attempt)
        val cases = listOf(
            Triple(paymentRequestRecord(state = PaymentRequestLifecycleState.ACCEPTED), true, true),
            Triple(paymentRequestRecord(state = PaymentRequestLifecycleState.PROOF_SUBMITTED), true, true),
            Triple(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED), false, false),
        )
        for ((record, neverReached, requestOpen) in cases) {
            storedProofs = listOf(proof)
            whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))

            val error = paymentProofRepo()
                .abandonUnbroadcastOnchainPayment(attempt, FakeReleaseWallet(neverReached = neverReached)) {}
                .exceptionOrNull()

            assertEquals(requestOpen, (error as OnchainSendAbandonRefusedError).requestOpen)
            assertEquals(listOf(proof), storedProofs)
        }
        // A request whose record is gone can no longer be paid: its payment can be cancelled.
        whenever(paykitSdkService.paymentRequests()).thenReturn(emptyList())
        assertTrue(paymentProofRepo().onchainRequestHasEnded(attempt))
        storedProofs = listOf(proof)
        val wallet = FakeReleaseWallet()
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)
        assertEquals(1, wallet.broadcasts)
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `cancel that cannot outbid every candidate sends nothing and frees its coins`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32)).copy(candidateMiningFees = mapOf("ab".repeat(32) to 300uL))
        val proof = startedOnchainProof(attempt)
        storedProofs = listOf(proof)
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
        stubAbandon(attempt)
        val wallet = FakeReleaseWallet(feeAbove = 0)

        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isFailure)

        assertEquals(0, wallet.broadcasts)
        assertEquals(1, wallet.released)
        assertEquals(listOf(proof), storedProofs)
        verify(lightningRepo, never()).recordOnchainRelease(any(), any(), any())
        assertFalse(OnchainSendWork.isRunning)
    }

    @Test
    fun `declined cancel sends nothing and frees its coins`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        storedProofs = listOf(startedOnchainProof(attempt))
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
        stubAbandon(attempt)
        val wallet = FakeReleaseWallet()

        val result = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) { error("declined") }

        assertTrue(result.isFailure)
        assertEquals(0, wallet.broadcasts)
        assertEquals(1, wallet.released)
        assertEquals(1, storedProofs.size)
        verify(lightningRepo, never()).tellWalletOfCancel()
    }

    @Test
    fun `confirmed spender that pays the address is the payment and is never cancelled`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        val proof = startedOnchainProof(attempt)
        storedProofs = listOf(proof)
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
        stubAbandon(attempt)
        stubClose(attempt)
        whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(spender(attempt, paysSats = 1uL))
        val wallet = FakeReleaseWallet()

        val error = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.exceptionOrNull()

        assertEquals(false, (error as OnchainSendAbandonRefusedError).requestOpen)
        verify(lightningRepo).settleOnchainSend()
        verify(lightningRepo, never()).closeOnchainSendSpentElsewhere(any(), any())
        assertEquals(0, wallet.prepared)
        assertEquals(listOf(proof), storedProofs)
        assertFalse(paymentProofRepo().isSpentWithoutPayment(attempt))
    }

    @Test
    fun `confirmed spender that does not pay ends every kind of send without a transaction`() = test {
        val shop = unknownShopAttempt("ab".repeat(32))
        val ordinary = shop.copy(requestId = null, payerIdentity = null)
        val transfer = ordinary.copy(isTransfer = true, orderId = "order-1")
        for (attempt in listOf(shop, ordinary, transfer)) {
            reset(lightningRepo, allowanceExecutor)
            val proof = startedOnchainProof(shop)
            storedProofs = listOf(proof)
            // The request is still open: a payment that can never confirm ends all the same.
            whenever(paykitSdkService.paymentRequests())
                .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.ACCEPTED)))
            stubClose(attempt)
            whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(spender(attempt, paysSats = null))
            val wallet = FakeReleaseWallet()

            assertTrue(paymentProofRepo().isSpentWithoutPayment(attempt))
            assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)

            assertEquals(0, wallet.prepared)
            verify(lightningRepo).closeOnchainSendSpentElsewhere(eq(attempt), any())
            verify(lightningRepo, never()).abandonUnbroadcastOnchainSend(any(), any())
            // Only the request's own attempt has a started proof to remove.
            assertEquals(if (attempt === shop) emptyList() else listOf(proof), storedProofs)
        }
    }

    @Test
    fun `coin that is only missing proves nothing`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(null)
        assertFalse(paymentProofRepo().isSpentWithoutPayment(attempt))
        assertFalse(paymentProofRepo().isSpentWithoutPayment(attempt.copy(evidence = OnchainSendEvidence.Accepted)))
    }

    @Test
    fun `refused Blocktank funding is released and keeps Shop proofs`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
            .copy(requestId = null, payerIdentity = null, isTransfer = true, orderId = "order-1")
        val shopProof = startedOnchainProof(unknownShopAttempt("cd".repeat(32)))
        storedProofs = listOf(shopProof)
        stubAbandon(attempt)

        assertTrue(paymentProofRepo().onchainRequestHasEnded(attempt))

        val wallet = FakeReleaseWallet()
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)
        assertEquals(1, wallet.broadcasts)
        assertEquals(listOf(shopProof), storedProofs)
    }

    @Test
    fun `savings send the Spark exit no longer needs is released`() = test {
        val attempt = exitFundingAttempt()
        val cancelled = SparkExitEarlierAddress(
            EXIT_FUNDING_ADDRESS,
            "m/0",
            SparkExitEarlierAddress.Kind.CANCELLED_FUNDING,
            atMillis = 0L,
        )
        val exits = listOf(
            SparkExitFundingRelease.Exit(
                exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32)),
                emptyList()
            ),
            SparkExitFundingRelease.Exit(
                exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32)),
                emptyList()
            ),
            SparkExitFundingRelease.Exit(exitRecord(SparkExitRecord.Phase.Failed("cancelled")), emptyList()),
            SparkExitFundingRelease.Exit(null, listOf(cancelled)),
            // Funded by another wallet while this send's txid stayed behind as the exit's own payment.
            SparkExitFundingRelease.Exit(
                exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32))
                    .copy(fundingPaymentTxid = requireNotNull(attempt.txid)),
                emptyList(),
            ),
        )
        stubAbandon(attempt)
        for (exit in exits) {
            val repo = paymentProofRepo().apply { sparkExit = { exit } }
            assertTrue(repo.onchainRequestHasEnded(attempt))
            assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
            val wallet = FakeReleaseWallet()
            assertTrue(repo.abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)
            assertEquals(1, wallet.broadcasts)
        }
    }

    @Test
    fun `savings send to an ended exit a new exit replaced is released`() = test {
        val attempt = exitFundingAttempt()
        val ended = exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32))
        val at = 0L
        // Listed while its address is still read for a late payment, whoever sent one
        assertNotNull(SparkExitEarlierAddress.endedExit(ended, null, Network.REGTEST, at))
        val unread = ended.copy(isAddressWatchOver = true)
        assertNull(SparkExitEarlierAddress.endedExit(unread, null, Network.REGTEST, at))
        assertNull(SparkExitEarlierAddress.endedExit(unread, "bcrt1qordinary", Network.REGTEST, at))
        assertNull(
            SparkExitEarlierAddress.endedExit(
                exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)),
                EXIT_FUNDING_ADDRESS,
                Network.REGTEST,
                at,
            ),
        )
        val kept = assertNotNull(SparkExitEarlierAddress.endedExit(unread, EXIT_FUNDING_ADDRESS, Network.REGTEST, at))
        val next = exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(
            funding = listOf(SparkExitRecord.Funding(index = 1u, address = "bcrt1qnextexit", pubkey = "02")),
        )
        val repo = paymentProofRepo().apply { sparkExit = { SparkExitFundingRelease.Exit(next, listOf(kept)) } }
        assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
        assertTrue(repo.onchainRequestHasEnded(attempt), "Released, not retried to the old address")
    }

    @Test
    fun `savings send the Spark exit still needs or adopted is kept`() = test {
        val attempt = exitFundingAttempt()
        val sent = requireNotNull(attempt.txid)
        val topUp = exitRecord(SparkExitRecord.Phase.NeedsFunding(9_000uL), fundingTxid = "f1".repeat(32))
        val exits = listOf(
            SparkExitFundingRelease.Exit(exitRecord(SparkExitRecord.Phase.Running, fundingTxid = sent), emptyList()),
            SparkExitFundingRelease.Exit(
                exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = sent),
                emptyList(),
            ),
            SparkExitFundingRelease.Exit(exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)), emptyList()),
            SparkExitFundingRelease.Exit(topUp, emptyList()),
            null,
        )
        for (exit in exits) {
            val repo = paymentProofRepo().apply { sparkExit = { exit } }
            assertFalse(repo.onchainRequestHasEnded(attempt))
            assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending treats it as the exit's funding")
            val result = repo.abandonUnbroadcastOnchainPayment(attempt, FakeReleaseWallet()) {}
            assertEquals(true, (result.exceptionOrNull() as? OnchainSendAbandonRefusedError)?.requestOpen)
        }
        val adopted = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = sent),
            emptyList()
        )
        val repo = paymentProofRepo().apply { sparkExit = { adopted } }
        assertFalse(repo.onchainRequestHasEnded(attempt.copy(releaseApproved = true)))
        val sweptBack = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.Failed("cancelled")).copy(
                leftover = listOf(SparkExitRecord.Leftover(sent, 0u, 5_000uL)),
            ),
            emptyList(),
        )
        val leftoverRepo = paymentProofRepo().apply { sparkExit = { sweptBack } }
        assertFalse(leftoverRepo.onchainRequestHasEnded(attempt.copy(releaseApproved = true)), "It landed as leftover")
    }

    @Test
    fun `approved release of a Spark exit funding stays owned after the exit is gone`() = test {
        val attempt = exitFundingAttempt().copy(releaseApproved = true)
        val repo = paymentProofRepo().apply { sparkExit = { SparkExitFundingRelease.Exit(null, emptyList()) } }
        assertTrue(repo.isSparkExitFunding(attempt), "Payment Pending must finish the release, never retry it")
        assertTrue(repo.onchainRequestHasEnded(attempt))
        val gone = SparkExitFundingRelease.Exit(null, emptyList())
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, gone, emptyList()), "Never paid again")
    }

    @Test
    fun `ordinary savings send is never released without a Spark exit`() = test {
        val attempt = exitFundingAttempt().copy(address = "bcrt1qordinary")
        val exit = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.Done, fundingTxid = "f1".repeat(32)),
            emptyList()
        )
        val repo = paymentProofRepo().apply { sparkExit = { exit } }
        assertTrue(attempt.canBeAbandoned)
        assertFalse(repo.onchainRequestHasEnded(attempt))
        assertFalse(repo.isSparkExitFunding(attempt))
        val result = repo.abandonUnbroadcastOnchainPayment(attempt, FakeReleaseWallet()) {}
        assertEquals(true, (result.exceptionOrNull() as? OnchainSendAbandonRefusedError)?.requestOpen)
    }

    @Test
    fun `Spark exit funding is paid again only while the exit asks or waits for this payment`() {
        val attempt = exitFundingAttempt()
        val asking = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)),
            emptyList()
        )
        val arrived = EsploraUtxo("f1".repeat(32), 0u, 6_000uL, EsploraTxStatus(confirmed = false))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, emptyList()))
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(arrived)), "Another wallet covered it")
        val partial = arrived.copy(value = 1_000uL)
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(partial)), "It still asks for the rest")
        val own = arrived.copy(txid = assertNotNull(attempt.txid))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(own)), "Its own coin covers it: a bump")
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(own, arrived)), "Others alone cover it")
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, null))
        val funded = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32)),
            emptyList(),
        )
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, funded, emptyList()))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt.copy(address = "bcrt1qordinary"), funded, null))
        val awaiting = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = attempt.txid),
            emptyList(),
        )
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, awaiting, emptyList()))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, awaiting, listOf(partial)), "It waits for this payment")
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, awaiting, listOf(arrived)),
            "Another wallet covered it",
        )
        val otherPayment = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = "f2".repeat(32)),
            emptyList(),
        )
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, otherPayment, emptyList()),
            "It waits for another payment",
        )
        val dust = own.copy(value = 100uL)
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(dust, arrived)),
            "Others alone cover it",
        )
        val confirmed = own.copy(status = EsploraTxStatus(confirmed = true))
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(confirmed)), "Its own coin confirmed")
    }

    private fun exitFundingAttempt() = unknownShopAttempt("ab".repeat(32))
        .copy(requestId = null, payerIdentity = null, address = EXIT_FUNDING_ADDRESS)

    private fun exitRecord(phase: SparkExitRecord.Phase, fundingTxid: String? = null) = SparkExitRecord(
        network = "regtest",
        createdAt = 0L,
        phase = phase,
        feeRateSatPerVbyte = 2uL,
        destination = "bcrt1qdestination",
        leafIds = listOf("leaf-1"),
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

    @Test
    fun `recurring period counts as ended only without its own proof`() = test {
        val periodStart = "2027-01-01T00:00:00Z"
        val base = unknownShopAttempt("ab".repeat(32))
        val attempt = base.copy(requestId = requireNotNull(base.requestId).copy(billingPeriodStartsAt = periodStart))
        storedProofs = listOf(startedOnchainProof(attempt))
        val periodProof = mock<PaymentProofRecord> {
            on { billingPeriod } doReturn BillingPeriod(periodStart, "2027-02-01T00:00:00Z")
        }
        val olderProof = mock<PaymentProofRecord> {
            on { billingPeriod } doReturn BillingPeriod("2026-12-01T00:00:00Z", periodStart)
        }
        val repo = paymentProofRepo()

        whenever(paykitSdkService.paymentRequests()).thenReturn(
            listOf(paymentRequestRecord(listOf(olderProof), state = PaymentRequestLifecycleState.CANCELED))
        )
        assertTrue(repo.onchainRequestHasEnded(attempt))

        whenever(paykitSdkService.paymentRequests()).thenReturn(
            listOf(paymentRequestRecord(listOf(periodProof), state = PaymentRequestLifecycleState.CANCELED))
        )
        assertFalse(repo.onchainRequestHasEnded(attempt))
    }

    private fun recurringShopRecord(quoteExpiresAt: Instant): Pair<PaymentRequestRecord, PaykitBillingPeriod> {
        val start = Instant.fromEpochSeconds((Clock.System.now() - 10.days).epochSeconds)
        val end = java.time.Instant.ofEpochSecond(start.epochSeconds).atZone(java.time.ZoneOffset.UTC).plusMonths(1)
            .toEpochSecond().let(Instant::fromEpochSeconds)
        val period = PaykitBillingPeriod(start, end)
        val sdkPeriod = BillingPeriod(period.startsAt.toString(), period.endsAt.toString())
        val base = paymentRequestRecord(state = PaymentRequestLifecycleState.ACTIVE_RECURRING)
        val onchain = MethodId.entries.first { it.isOnchain }.rawValue
        return base.copy(
            terms = requireNotNull(base.terms).copy(
                paymentReference = mock<PaymentReference> { on { exportText() }.thenReturn("payment-reference") },
                recurrence = PaymentRequestRecurrence(1u, "month", sdkPeriod.startsAt, sdkPeriod.startsAt, null),
                conversion = PaymentConversion.PerPeriod,
                acceptedPaymentEndpointIdentifiers = listOf(onchain),
            ),
            conversionQuotes = listOf(
                PaymentConversionQuoteRecord(
                    "quote-1", sdkPeriod, listOf(ConversionRate("btc", "1")), sdkPeriod.startsAt,
                    quoteExpiresAt.toString(), null,
                )
            ),
        ) to period
    }

    private fun recurringAttempt(period: PaykitBillingPeriod) = unknownShopAttempt("ab".repeat(32)).let {
        it.copy(requestId = requireNotNull(it.requestId).copy(billingPeriodStartsAt = period.startsAt.toString()))
    }

    @Test
    fun `expired quote ends an active subscription period`() = test {
        val cases = listOf(
            Clock.System.now() + 1.days to false,
            Clock.System.now() - 1.minutes to true,
        )
        for ((expiresAt, ended) in cases) {
            val (record, period) = recurringShopRecord(expiresAt)
            val attempt = recurringAttempt(period)
            storedProofs = listOf(
                startedOnchainProof(attempt).copy(billingPeriod = period, conversionQuoteId = "quote-1"),
            )
            whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))

            assertEquals(ended, paymentProofRepo().onchainRequestHasEnded(attempt))
        }
    }

    @Test
    fun `approved release finishes after its proof was removed`() = test {
        val (record, period) = recurringShopRecord(Clock.System.now() + 1.days)
        val approved = recurringAttempt(period).copy(releaseApproved = true)
        storedProofs = emptyList()
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        stubAbandon(approved)

        assertTrue(paymentProofRepo().onchainRequestHasEnded(approved))
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(approved, FakeReleaseWallet()) {}.isSuccess)
    }

    @Test
    fun `rejected or unknown release keeps the guard and proof until the wallet sees it`() = test {
        val outcomes = listOf<(String) -> OnchainSendOutcome>(
            { OnchainSendOutcome.Rejected(it, "conflict") },
            { OnchainSendOutcome.Unknown(it) },
        )
        for (outcome in outcomes) {
            reset(lightningRepo, allowanceExecutor)
            val attempt = unknownShopAttempt("ab".repeat(32))
            val proof = startedOnchainProof(attempt)
            storedProofs = listOf(proof)
            whenever(paykitSdkService.paymentRequests())
                .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
            stubAbandon(attempt)
            val wallet = FakeReleaseWallet(outcome = outcome)

            assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isFailure)
            assertEquals(listOf(proof), storedProofs)
            val isUnknown = outcome("") is OnchainSendOutcome.Unknown
            verify(lightningRepo, times(if (isUnknown) 1 else 0)).tellWalletOfCancel()
            verify(lightningRepo, never()).abandonUnbroadcastOnchainSend(any(), any())
            verify(allowanceExecutor, never()).onchainSendReleased(any(), any())

            // Once a sync puts the release in the wallet, a later cancel finishes without another release.
            val pending = attempt.copy(releaseApproved = true, releaseTxid = wallet.releaseTxid)
            wallet.known = setOf(wallet.releaseTxid)
            assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(pending, wallet) {}.isSuccess)
            assertEquals(1, wallet.prepared)
            assertTrue(storedProofs.isEmpty())
        }
    }

    @Test
    fun `a coin already spent elsewhere finishes the cancel without another release`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32)).copy(restoredFromBackup = true)
        storedProofs = listOf(startedOnchainProof(attempt))
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.CANCELED)))
        stubAbandon(attempt)
        stubClose(attempt)
        whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(spender(attempt, paysSats = null))
        val wallet = FakeReleaseWallet()

        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)
        assertEquals(0, wallet.prepared)
        assertTrue(storedProofs.isEmpty())
        verify(allowanceExecutor).onchainSendReleased(LOCAL_IDENTITY, requireNotNull(attempt.requestId))
        verify(lightningRepo).tellWalletOfCancel()
    }

    @Test
    fun `a coin that is gone for good ends an open request's attempt without a transaction`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        storedProofs = listOf(startedOnchainProof(attempt))
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.ACCEPTED)))
        stubAbandon(attempt)
        stubClose(attempt)
        val wallet = FakeReleaseWallet()
        assertFalse(paymentProofRepo().isSpentWithoutPayment(attempt))
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isFailure)
        assertEquals(1, storedProofs.size)

        whenever(lightningRepo.isOnchainCoinGone(attempt)).thenReturn(true)
        assertTrue(paymentProofRepo().isSpentWithoutPayment(attempt))
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)

        assertEquals(0, wallet.prepared)
        assertTrue(storedProofs.isEmpty())
    }

    @Test
    fun `a cancel with the coins that are left keeps the attempt and its proof until a block`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        val proof = startedOnchainProof(attempt)
        storedProofs = listOf(proof)
        // The request is open: without the proof it could be paid a second time
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.ACCEPTED)))
        stubAbandon(attempt)
        stubClose(attempt)
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), any())).thenReturn(true)
        val wallet = FakeReleaseWallet()

        assertTrue(paymentProofRepo().canCancelWithRemainingCoins(attempt))
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isSuccess)

        assertEquals(1, wallet.broadcasts)
        verify(lightningRepo).canCancelWithRemainingCoins(attempt, syncsFirst = true)
        verify(lightningRepo).recordOnchainRelease(attempt, wallet.releaseTxid, waitsForBlock = true)
        verify(lightningRepo, never()).abandonUnbroadcastOnchainSend(any(), any())
        verify(lightningRepo, never()).closeOnchainSendSpentElsewhere(any(), any())
        verify(allowanceExecutor, never()).onchainSendReleased(any(), any())
        assertEquals(listOf(proof), storedProofs)

        // It waits, and a second cancel sends nothing
        val waiting = attempt.copy(releaseTxid = wallet.releaseTxid, releaseWaitsForBlock = true)
        wallet.known = setOf(wallet.releaseTxid)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(waiting)
        assertTrue(paymentProofRepo().isCancelWaiting(waiting, wallet))
        val again = paymentProofRepo().abandonUnbroadcastOnchainPayment(waiting, wallet) {}
        assertTrue(again.exceptionOrNull() is OnchainSendAbandonPendingError)
        assertEquals(1, wallet.broadcasts)
        assertFalse(paymentProofRepo().endConfirmedCancel())
        assertEquals(listOf(proof), storedProofs)

        // The block ends it
        whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(spender(waiting, paysSats = null))
        assertTrue(paymentProofRepo().endConfirmedCancel())
        assertTrue(storedProofs.isEmpty())
        verify(allowanceExecutor).onchainSendReleased(LOCAL_IDENTITY, requireNotNull(attempt.requestId))
    }

    @Test
    fun `a cancel with the coins that are left sends nothing once the payment is found by its sync`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        storedProofs = listOf(startedOnchainProof(attempt))
        whenever(paykitSdkService.paymentRequests())
            .thenReturn(listOf(paymentRequestRecord(state = PaymentRequestLifecycleState.ACCEPTED)))
        stubAbandon(attempt)
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), eq(false))).thenReturn(true)
        val wallet = FakeReleaseWallet()

        val error = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.exceptionOrNull()

        assertEquals(false, (error as OnchainSendAbandonRefusedError).requestOpen)
        assertEquals(0, wallet.prepared)
        assertEquals(1, storedProofs.size)
    }

    @Test
    fun `a cancel with the coins that are left that a server refuses leaves the attempt open`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        storedProofs = listOf(startedOnchainProof(attempt))
        stubAbandon(attempt)
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), any())).thenReturn(true)
        val wallet = FakeReleaseWallet(outcome = { OnchainSendOutcome.Rejected(it, "conflict") })

        val error = paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.exceptionOrNull()

        assertEquals(false, (error as OnchainSendAbandonRefusedError).requestOpen)
        assertEquals(1, storedProofs.size)
        // The wallet holds no such cancel, so nothing says that one was sent
        val refused = attempt.copy(releaseTxid = wallet.releaseTxid, releaseWaitsForBlock = true)
        verify(lightningRepo).forgetOnchainRelease(refused)
        assertFalse(paymentProofRepo().isCancelWaiting(refused, wallet))
    }

    @Test
    fun `the record of a cancel with the coins that are left goes only when it was not sent`() = test {
        val attempt = unknownShopAttempt("ab".repeat(32))
        storedProofs = listOf(startedOnchainProof(attempt))
        stubAbandon(attempt)
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), any())).thenReturn(true)
        val unsure = listOf<(String) -> OnchainSendOutcome>(
            { OnchainSendOutcome.Unknown(it) },
            { error("The answer was lost") },
        )
        for (outcome in unsure) {
            val wallet = FakeReleaseWallet(outcome = outcome)
            assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isFailure)
        }
        verify(lightningRepo, never()).forgetOnchainRelease(any())

        val wallet = FakeReleaseWallet(outcome = { throw PreparedOnchainSendRefused(IllegalStateException("closed")) })
        assertTrue(paymentProofRepo().abandonUnbroadcastOnchainPayment(attempt, wallet) {}.isFailure)
        verify(lightningRepo).forgetOnchainRelease(
            attempt.copy(releaseTxid = wallet.releaseTxid, releaseWaitsForBlock = true),
        )
    }

    @Test
    fun `release after a restore must still pay more than the candidate it replaces`() {
        val txid = "ab".repeat(32)
        // Candidate: one P2WPKH input, a P2TR recipient and P2WPKH change, ~153 vB at 30 sat/vB = 4,590 sats.
        val beforeWipe = unknownShopAttempt(txid).copy(
            attemptId = "0b8c6d1e-2f3a-4b5c-8d9e-0f1a2b3c4d5e",
            feeRateSatsPerVByte = 30uL,
            candidateFeeRates = mapOf(txid to 30uL),
            candidateMiningFees = mapOf(txid to 4_590uL),
            backupFollowup = ActiveOnchainAttemptBackup.Followup(
                feeSats = "0",
                tags = emptyList(),
                createdAtMillis = "0",
            ),
        )
        val backup = ActiveOnchainAttemptBackup.from(beforeWipe, "regtest", "11".repeat(32))
        val restored = backup.restored("regtest", backup.wallet.binding, WalletScope.default, 0)
        // Release: the same input, two P2WPKH outputs, ~141 vB at prepareRelease's first rate (30 + 2) = 4,512 sats.
        val release = OnchainPreparedReceipt(
            txid = "77".repeat(32),
            inputs = requireNotNull(restored.originalInputs),
            address = "bcrt1qrelease",
            amountSats = 1_000uL,
            miningFeeSats = 4_512uL,
        )
        assertFalse(releaseOutbids(release, beforeWipe), "Before the wipe a 4,512-sat release is refused")
        assertFalse(
            releaseOutbids(release, restored),
            "After a restore a 4,512-sat release must still not outbid the 4,590-sat candidate",
        )
    }

    @Test
    fun `a cancel cut short on the spent-elsewhere path can still finish`() = test {
        val (record, period) = recurringShopRecord(Clock.System.now() - 1.minutes)
        var stored = recurringAttempt(period)
        storedProofs = listOf(startedOnchainProof(stored).copy(billingPeriod = period, conversionQuoteId = "quote-1"))
        whenever(paykitSdkService.paymentRequests()).thenReturn(listOf(record))
        whenever(lightningRepo.approveOnchainRelease(any())).doSuspendableAnswer {
            it.getArgument<OnchainSendAttempt>(0).copy(releaseApproved = true).also { approved -> stored = approved }
        }
        var crash = true
        whenever(lightningRepo.closeOnchainSendSpentElsewhere(any(), any())).doSuspendableAnswer {
            val removed = it.getArgument<suspend (OnchainSendAttempt) -> Boolean>(1).invoke(it.getArgument(0))
            if (crash) {
                crash = false
                error("Crashed after the proof was removed, before the attempt was deleted")
            }
            removed
        }
        whenever(lightningRepo.confirmedOnchainSpender(any())).thenReturn(spender(stored, paysSats = null))
        val wallet = FakeReleaseWallet()
        val repo = paymentProofRepo()

        assertTrue(repo.abandonUnbroadcastOnchainPayment(stored, wallet) {}.isFailure)
        assertTrue(storedProofs.isEmpty())

        val retry = repo.abandonUnbroadcastOnchainPayment(stored, wallet) {}
        assertTrue(retry.isSuccess, "The next cancel must finish, but failed with '${retry.exceptionOrNull()}'")
    }

    @Test
    fun `release must spend an original coin and outbid every candidate`() {
        val attempt = unknownShopAttempt("ab".repeat(32)).copy(candidateMiningFees = mapOf("ab".repeat(32) to 300uL))
        val inputs = requireNotNull(attempt.originalInputs)
        fun receipt(spent: List<OnchainOutpoint>, fee: ULong) =
            OnchainPreparedReceipt("77".repeat(32), spent, "bcrt1qrelease", 500uL, miningFeeSats = fee)
        assertTrue(releaseOutbids(receipt(inputs, 301uL), attempt))
        assertFalse(releaseOutbids(receipt(inputs, 300uL), attempt))
        assertFalse(releaseOutbids(receipt(listOf(OnchainOutpoint("99".repeat(32), 7u)), 301uL), attempt))

        val other = OnchainOutpoint("99".repeat(32), 7u)
        val smaller = attempt.copy(
            originalInputs = inputs + other,
            candidateTxids = attempt.candidateTxids + "cd".repeat(32),
            isAmountFixed = false,
            candidateInputs = mapOf("ab".repeat(32) to inputs + other, "cd".repeat(32) to inputs),
        )
        assertTrue(releaseOutbids(receipt(inputs, 301uL), smaller))
        assertFalse(releaseOutbids(receipt(listOf(other), 301uL), smaller), "the smaller version could still confirm")
        assertFalse(releaseOutbids(receipt(inputs, 301uL), smaller.copy(restoredFromBackup = true)))
    }

    private class FakeReleaseWallet(
        var neverReached: Boolean = true,
        var known: Set<String> = emptySet(),
        val outcome: (String) -> OnchainSendOutcome = { OnchainSendOutcome.Accepted(it) },
        val feeAbove: Long = 1,
    ) : FakeOnchainSendWallet() {
        val releaseTxid = "77".repeat(32)
        var prepared = 0
        var broadcasts = 0
        var released = 0
        var checked: OnchainSendAttempt? = null

        init {
            neverReachedNetwork = {
                checked = it
                neverReached
            }
            status = { txids ->
                txids.firstOrNull { it in known }?.let { OnchainBroadcastStatus.Accepted(it, null) }
                    ?: OnchainBroadcastStatus.Unlisted
            }
            cancelRemaining = { cancel(it) }
            cancel = { attempt ->
                prepared++
                val receipt = OnchainPreparedReceipt(
                    txid = releaseTxid,
                    inputs = attempt.originalInputs.orEmpty(),
                    address = "bcrt1qrelease",
                    amountSats = 500uL,
                    miningFeeSats = (attempt.highestCandidateFee.toLong() + feeAbove).toULong(),
                )
                PreparedOnchainSend(receipt, discard = { released++ }) { beforeDispatch ->
                    beforeDispatch()
                    broadcasts++
                    outcome(releaseTxid)
                }
            }
        }
    }

    private fun spender(attempt: OnchainSendAttempt, paysSats: ULong?) = OnchainSpender(
        txid = "99".repeat(32),
        feeSats = 200uL,
        outputs = listOfNotNull(
            OnchainSpender.Output("bcrt1qelsewhere", 700uL),
            paysSats?.let { OnchainSpender.Output(attempt.address, it) },
        ),
    )

    private suspend fun stubClose(attempt: OnchainSendAttempt) {
        whenever(lightningRepo.closeOnchainSendSpentElsewhere(any(), any())).doSuspendableAnswer {
            it.getArgument<suspend (OnchainSendAttempt) -> Boolean>(1).invoke(attempt)
        }
    }

    private fun TestScope.observeRequestStateChanges() {
        paymentProofRepo(projectionStore).paymentRequestStateChanges(projectionIdentity)
            .onEach { requestStateChanges++ }
            .launchIn(backgroundScope)
        runCurrent()
    }

    @Test
    fun `hardware retry lookup skips identity when no signed receipt belongs to the request`() = test {
        val request = paymentRequest(MethodId.P2wpkh.rawValue)
        val softwareProof = PendingPaykitPaymentProof(
            identity = LOCAL_IDENTITY,
            requestId = request.id,
            paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
            paymentAppId = "bitkit",
            kind = PaykitPaymentProofKind.Onchain,
            paymentStarted = true,
            onchainWalletId = WalletScope.default,
        )
        val unrelated = softwareProof.copy(
            requestId = request.id.copy(paymentRequestId = "other-request"),
            hardwareSignedTransaction = "retained",
        )
        val otherPeriod = unrelated.copy(
            requestId = request.id.copy(billingPeriodStartsAt = "2030-01-01T00:00:00Z"),
        )
        whenever(paykitSdkService.identityStatus())
            .doSuspendableAnswer { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        val repo = paymentProofRepo()

        for (proofs in listOf(emptyList(), listOf(softwareProof), listOf(unrelated, otherPeriod, softwareProof))) {
            storedProofs = proofs
            assertNull(repo.retainedHardwareOnchainRequest(request))
            assertEquals(proofs, storedProofs)
        }
        shouldFailNextLoad = true
        assertFailsWith<IllegalStateException> { repo.retainedHardwareOnchainRequest(request) }
        verify(paykitSdkService, never()).identityStatus()
        verify(store, never()).save(any())
    }

    @Test
    fun `retained refused hardware reopen preserves exact receipt and blocks new preparation`() = test {
        val method = MethodId.P2wpkh.rawValue
        val request = paymentRequest(method)
        val raw = requireNotNull(javaClass.getResourceAsStream("/hardware-signed-transaction.hex"))
            .bufferedReader().use { it.readText().trim() }
        val proof = PendingPaykitPaymentProof(
            identity = LOCAL_IDENTITY,
            requestId = request.id,
            paymentEndpointIdentifier = MethodId.P2wpkh.rawValue,
            paymentAppId = "bitkit",
            kind = PaykitPaymentProofKind.Onchain,
            paymentStarted = true,
            paymentIdentifier = SignedTransactionId.fromHex(raw),
            onchainAddress = ONCHAIN_ADDRESS,
            onchainAmountSats = request.amount.atomic,
            onchainWalletId = "trezor:original",
            hardwareDispatchAttempted = true,
            hardwareRefusedForNavigation = true,
            hardwareSignedTransaction = raw,
            hardwareMiningFeeSats = 1_000uL,
            hardwareFeeRate = 2uL,
            hardwareTotalSpent = 2_000uL,
        )
        storedProofs = listOf(proof)
        val reopened = paymentProofRepo()
        assertEquals(proof, reopened.retainedHardwareOnchainRequest(request))
        assertEquals(
            raw,
            reopened.retainedHardwareOnchainPayment(
                request.id,
                proof.onchainWalletId,
                LOCAL_IDENTITY,
                ONCHAIN_ADDRESS,
                request.amount.atomic,
            )?.signedTx?.serializedTx,
        )
        assertNull(
            reopened.retainedHardwareOnchainRequest(
                request.copy(amount = PaykitAmount(PaykitAsset.BTC, request.amount.atomic + 1uL))
            )
        )
        assertNull(reopened.retainedHardwareOnchainRequest(request.copy(paymentRequestId = "foreign-request")))
        assertTrue(reopened.hasRetainedHardwareOnchainPayment(proof.onchainWalletId))
        assertEquals(
            PaykitPaymentRequestError.OperationInProgress,
            reopened.prepare(request, method, "bitkit", PaykitPaymentProofKind.Onchain).exceptionOrNull(),
        )
        storedProofs = listOf(proof.copy(hardwareRefusedForNavigation = false))
        assertNull(reopened.retainedHardwareOnchainRequest(request))
        assertTrue(reopened.hasRetainedHardwareOnchainPayment(proof.onchainWalletId))
        storedProofs = listOf(proof)
        for (removeReceipt in listOf(false, true)) {
            val identityRead = CompletableDeferred<IdentityStatus>()
            whenever(paykitSdkService.identityStatus()).doSuspendableAnswer { identityRead.await() }
            val lookup = async { reopened.retainedHardwareOnchainRequest(request) }
            runCurrent()
            assertFalse(lookup.isCompleted)
            if (removeReceipt) storedProofs = emptyList()
            identityRead.complete(
                IdentityStatus(
                    if (removeReceipt) LOCAL_IDENTITY else COUNTERPARTY,
                    PubkyIdentityCapability.PRIVATE_LINK_CAPABLE,
                ),
            )
            assertNull(lookup.await())
            assertEquals(if (removeReceipt) emptyList() else listOf(proof), storedProofs)
            storedProofs = listOf(proof)
        }
        verify(hwWalletRepo, never()).broadcastFunding(any(), org.mockito.kotlin.anyOrNull())
        verify(
            paykitSdkService,
            never()
        ).submitPaymentProof(any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), any())
    }

    private fun paymentProofRepo(store: PaykitPaymentProofStore = this.store) = PaykitPaymentProofRepo(
        ioDispatcher = testDispatcher,
        paykitSdkService = paykitSdkService,
        lightningRepo = lightningRepo,
        store = store,
        hwWalletRepo = hwWalletRepo,
        privatePaykitRepo = dagger.Lazy { privatePaykitRepo },
        allowanceExecutor = dagger.Lazy { allowanceExecutor },
    )

    private fun unknownShopAttempt(txid: String) = acceptedAttempt(
        request = paymentRequest(MethodId.entries.first { it.isOnchain }.rawValue),
        txid = txid,
    ).copy(
        evidence = OnchainSendEvidence.Unknown,
        payerIdentity = LOCAL_IDENTITY,
        originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
        candidateTxids = listOf(txid),
    )

    private fun startedOnchainProof(attempt: OnchainSendAttempt) = PendingPaykitPaymentProof(
        identity = LOCAL_IDENTITY,
        requestId = requireNotNull(attempt.requestId),
        paymentEndpointIdentifier = MethodId.entries.first { it.isOnchain }.rawValue,
        kind = PaykitPaymentProofKind.Onchain,
        paymentStarted = true,
        paymentIdentifier = attempt.txid,
        onchainAddress = attempt.address,
        onchainAmountSats = attempt.amountSats,
        paymentAppId = "bitkit",
    )

    private suspend fun stubAbandon(attempt: OnchainSendAttempt) {
        whenever(lightningRepo.isOnchainCoinGone(any())).thenReturn(false)
        whenever(lightningRepo.approveOnchainRelease(any())).doSuspendableAnswer {
            it.getArgument<OnchainSendAttempt>(0).copy(releaseApproved = true)
        }
        whenever(lightningRepo.canCancelWithRemainingCoins(any(), any())).thenReturn(false)
        whenever(lightningRepo.recordOnchainRelease(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<OnchainSendAttempt>(0)
                .copy(releaseTxid = it.getArgument<String>(1), releaseWaitsForBlock = it.getArgument<Boolean>(2))
        }
        whenever(lightningRepo.abandonUnbroadcastOnchainSend(any(), any())).doSuspendableAnswer {
            it.getArgument<suspend (OnchainSendAttempt) -> Boolean>(1).invoke(attempt)
        }
    }

    private fun acceptedAttempt(request: PaykitPaymentRequest, txid: String) = OnchainSendAttempt(
        walletId = WalletScope.default,
        attemptId = "attempt-1",
        requestId = request.id,
        orderId = null,
        address = ONCHAIN_ADDRESS,
        amountSats = request.amount.atomic,
        isMaxAmount = false,
        feeRateSatsPerVByte = 1uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = OnchainSendEvidence.Accepted,
        txid = txid,
    )

    private fun paymentRequest(
        endpoint: String,
        paymentRequestId: String = PAYMENT_REQUEST_ID,
        billingPeriod: PaykitBillingPeriod? = null,
    ) = PaykitPaymentRequest(
        paymentRequestId = paymentRequestId,
        counterparty = COUNTERPARTY,
        paymentReference = "test-reference",
        amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
        expiresAt = null,
        acceptedPaymentEndpointIdentifiers = listOf(endpoint),
        billingPeriod = billingPeriod,
    )

    private fun readyLightningProof(paymentRequestId: String) = PendingPaykitPaymentProof(
        identity = LOCAL_IDENTITY,
        requestId = PaykitPaymentRequestId(
            counterparty = COUNTERPARTY,
            paymentRequestId = paymentRequestId,
        ),
        paymentEndpointIdentifier = MethodId.Bolt11.rawValue,
        kind = PaykitPaymentProofKind.Lightning,
        paymentStarted = true,
        paymentIdentifier = PAYMENT_HASH,
        proofData = PREIMAGE,
        paymentAppId = "bitkit",
    )

    private fun paymentRequestRecord(
        paymentProofs: List<PaymentProofRecord> = emptyList(),
        paymentRequestId: String = PAYMENT_REQUEST_ID,
        state: PaymentRequestLifecycleState = PaymentRequestLifecycleState.PROPOSED,
    ) = PaymentRequestRecord(
        counterparty = COUNTERPARTY,
        paymentRequestId = paymentRequestId,
        localRole = PaymentRequestLocalRole.PAYER,
        state = state,
        proposalStreamItemId = 1uL,
        proposalOutboundMessageId = null,
        proposalOutboundStatus = null,
        proposalEventId = "proposal-event",
        terms = PaymentRequestTerms(
            amount = PaymentRequestAmount(value = "0.00001", asset = "btc"),
            paymentReference = mock<PaymentReference>(),
            proposalExpiresAt = null,
            recurrence = null,
            acceptedPaymentEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
            conversion = null,
            paymentDeadline = null,
            metadata = mock<PrivateJsonObject>(),
            paymentEndpoints = null,
            requiredAppId = "bitkit",
        ),
        acceptedEventId = null,
        acceptedOutboundStatus = null,
        acceptanceRecordedAt = null,
        rejectedEventId = null,
        rejectedOutboundStatus = null,
        canceledEventId = null,
        canceledOutboundStatus = null,
        conversionQuotes = emptyList(),
        paymentProofs = paymentProofs,
        lastStreamItemId = 1uL,
        lastOutboundMessageId = null,
        lastOutboundStatus = null,
        lastEventAt = "2027-01-15T08:00:00Z",
        invalidReason = null,
        proposalAppId = "bitkit",
        proposalRecordedAt = null,
        payerAppId = null,
        executionClaimAppId = null,
    )
}
