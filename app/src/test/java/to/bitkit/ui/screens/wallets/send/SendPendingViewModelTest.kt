package to.bitkit.ui.screens.wallets.send

import androidx.lifecycle.ViewModelStore
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReadinessState
import to.bitkit.onchain.OnchainScanHold
import to.bitkit.onchain.OnchainScanRunning
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainUnavailableCause
import to.bitkit.onchain.OnchainWait
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.onchain.OnchainWalletScanOwed
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.refusalOnRetry
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.OnchainSendAbandonPendingError
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.viewmodels.SanityWarning
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SendPendingViewModelTest : BaseUnitTest() {

    private val pendingPaymentRepo = PendingPaymentRepo()
    private val activityRepo: ActivityRepo = mock()
    private val lightningRepo: LightningRepo = mock()
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo = mock()
    private val onchainReadiness = readyOnchainReadiness()
    private val scanHold = mock<AutoCloseable>()
    private val starter = mock<OnchainWalletStarter> { on { holdScan(any()) } doReturn scanHold }

    private val openPayments = MutableStateFlow<List<OnchainOpenPayment>>(emptyList())
    private val openPaymentsRepo = mock<OnchainOpenPaymentsRepo> { on { openPayments } doReturn openPayments }

    private val attemptUpdates = MutableStateFlow(0L)

    private val hash = "test_payment_hash"
    private val amount = 5000L

    private lateinit var sut: SendPendingViewModel

    @Before
    fun setUp() {
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }.thenReturn(
            Result.failure(Exception("not found"))
        )
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any(), any()) }
            .thenReturn(Result.failure(Exception("not found")))
        whenever(lightningRepo.onchainSendAttemptUpdates).thenReturn(attemptUpdates)
        whenever { openPaymentsRepo.refresh() }.thenReturn(false)
        whenever(lightningRepo.onchainSendWallet).thenReturn(FakeOnchainSendWallet())
        whenever { paykitPaymentProofRepo.isSparkExitFunding(any()) }.thenReturn(false)
        whenever { paykitPaymentProofRepo.isSpentWithoutPayment(any()) }.thenReturn(false)
        whenever { paykitPaymentProofRepo.isCancelWaiting(any(), any()) }.thenReturn(false)
        whenever { paykitPaymentProofRepo.canCancelWithRemainingCoins(any()) }.thenReturn(false)
        sut = createViewModel()
    }

    @Test
    fun `exact prepared fee and warnings precede original retry payment authentication`() = test {
        val receipt = OnchainPreparedReceipt(
            "ab".repeat(32),
            emptyList(),
            "original",
            1_000uL,
            feeRateSatsPerVByte = 10uL,
            miningFeeSats = 600uL
        )
        val authorization = async {
            sut.approveRecoveryFee(
                receipt,
                listOf(SanityWarning.FEE_OVER_HALF_VALUE, SanityWarning.FEE_OVER_10_USD),
                requiresPin = true,
                useBiometrics = true
            )
        }
        advanceUntilIdle()
        assertEquals(RecoveryApproval.Fee(receipt), sut.uiState.value.recoveryApproval)
        sut.answerRecoveryApproval(true)
        advanceUntilIdle()
        assertEquals(RecoveryApproval.Warning(SanityWarning.FEE_OVER_HALF_VALUE), sut.uiState.value.recoveryApproval)
        sut.answerRecoveryApproval(true)
        advanceUntilIdle()
        assertEquals(RecoveryApproval.Warning(SanityWarning.FEE_OVER_10_USD), sut.uiState.value.recoveryApproval)
        sut.answerRecoveryApproval(true)
        advanceUntilIdle()
        assertEquals(RecoveryApproval.Biometrics, sut.uiState.value.recoveryApproval)
        sut.useRecoveryPin()
        assertEquals(true, sut.openRecoveryPin())
        assertEquals(false, sut.openRecoveryPin(), "Returning from PIN must not navigate to PIN again")
        sut.answerRecoveryPin(true)
        advanceUntilIdle()
        authorization.await()
        assertNull(sut.uiState.value.recoveryApproval)
    }

    @Test
    fun `declined or cancelled recovery approval returns to idle pending`() = test {
        val receipt = OnchainPreparedReceipt(
            "ab".repeat(32),
            emptyList(),
            "original",
            1_000uL,
            feeRateSatsPerVByte = 10uL,
            miningFeeSats = 600uL
        )
        for (usePin in listOf(false, true)) {
            for (cancelCaller in listOf(false, true)) {
                val authorization = launch {
                    sut.approveRecoveryFee(receipt, emptyList(), requiresPin = true, useBiometrics = true)
                }
                runCurrent()
                assertEquals(RecoveryApproval.Fee(receipt), sut.uiState.value.recoveryApproval)
                if (usePin) {
                    sut.answerRecoveryApproval(true)
                    runCurrent()
                    sut.useRecoveryPin()
                    assertTrue(sut.openRecoveryPin())
                }
                if (cancelCaller) {
                    authorization.cancelAndJoin()
                } else {
                    if (usePin) sut.answerRecoveryPin(false) else sut.answerRecoveryApproval(false)
                    runCurrent()
                }
                assertTrue(authorization.isCancelled)
                assertNull(sut.uiState.value.recoveryApproval)
            }
        }
    }

    @Test
    fun `a declined recovery ends at any approval and at one it has yet to ask for`() = test {
        val original = pendingOriginal()
        val receipt = OnchainPreparedReceipt(
            requireNotNull(original.txid),
            emptyList(),
            original.address,
            original.amountSats,
            feeRateSatsPerVByte = 2uL,
            miningFeeSats = 600uL,
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        var sends = 0
        val warning = SanityWarning.FEE_OVER_10_USD
        val approvals = listOf(
            null,
            RecoveryApproval.Fee(receipt),
            RecoveryApproval.Warning(warning),
            RecoveryApproval.Biometrics,
        )

        for ((index, approval) in approvals.withIndex()) {
            val prepared = CompletableDeferred<Unit>()
            sut.retryOriginal(2uL) { _, _ ->
                prepared.await()
                sut.approveRecoveryFee(receipt, listOf(warning), requiresPin = true, useBiometrics = true)
                sends++
                Result.success(OnchainSendOutcome.Unknown(requireNotNull(original.txid)))
            }
            if (approval != null) prepared.complete(Unit)
            runCurrent()
            repeat(index - 1) {
                sut.answerRecoveryApproval(true)
                runCurrent()
            }
            assertEquals(approval, sut.uiState.value.recoveryApproval)

            sut.answerRecoveryPin(false)
            prepared.complete(Unit)
            runCurrent()

            assertNull(sut.uiState.value.recoveryApproval, "$approval")
            assertEquals(false, sut.uiState.value.isRecovering, "$approval")
        }
        assertEquals(0, sends)
    }

    @Test
    fun `declined recovery pin preserves the original and allows one authorized retry`() = test {
        val original = pendingOriginal()
        val receipt = OnchainPreparedReceipt(
            requireNotNull(original.txid),
            emptyList(),
            original.address,
            original.amountSats,
            feeRateSatsPerVByte = 2uL,
            miningFeeSats = 600uL,
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        var preparations = 0
        var sends = 0
        val retry: suspend (OnchainSendAttempt, ULong) -> Result<OnchainSendOutcome> = { attempt, _ ->
            assertEquals(original, attempt)
            preparations++
            sut.approveRecoveryFee(receipt, emptyList(), requiresPin = true, useBiometrics = true)
            sends++
            Result.success(OnchainSendOutcome.Unknown(requireNotNull(original.txid)))
        }

        for (approved in listOf(false, true)) {
            sut.retryOriginal(2uL, retry)
            sut.retryOriginal(2uL, retry)
            runCurrent()
            assertEquals(RecoveryApproval.Fee(receipt), sut.uiState.value.recoveryApproval)
            sut.answerRecoveryApproval(true)
            runCurrent()
            assertEquals(RecoveryApproval.Biometrics, sut.uiState.value.recoveryApproval)
            sut.useRecoveryPin()
            assertTrue(sut.openRecoveryPin())
            sut.answerRecoveryPin(approved)
            runCurrent()
            sut.answerRecoveryPin(true)
            runCurrent()

            assertNull(sut.uiState.value.recoveryApproval)
            assertEquals(false, sut.uiState.value.isRecovering)
            assertEquals(original, sut.uiState.value.recoveryAttempt)
            assertEquals(if (approved) original.txid else null, sut.uiState.value.currentTxid)
            assertNull(sut.uiState.value.recoveredTxid)
            assertEquals(if (approved) 1 else 0, sends)
        }
        assertEquals(2, preparations)
    }

    @Test
    fun `declined recovery pin preserves expired payment until a later authorized release`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        val receipt = OnchainPreparedReceipt(
            "cd".repeat(32),
            emptyList(),
            "release-address",
            original.amountSats,
            feeRateSatsPerVByte = 2uL,
            miningFeeSats = 600uL,
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        var preparations = 0
        var releases = 0
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .doSuspendableAnswer {
                assertEquals(original, it.getArgument<OnchainSendAttempt>(0))
                preparations++
                it.getArgument<suspend (OnchainPreparedReceipt) -> Unit>(2)(receipt)
                releases++
                Result.success(Unit)
            }
        sut.initOnchain(original.txid, amount)
        runCurrent()

        for (approved in listOf(false, true)) {
            sut.abandonExpired(requiresPin = true, useBiometrics = true)
            sut.abandonExpired(requiresPin = true, useBiometrics = true)
            runCurrent()
            assertEquals(RecoveryApproval.Release(receipt), sut.uiState.value.recoveryApproval)
            sut.answerRecoveryApproval(true)
            runCurrent()
            assertEquals(RecoveryApproval.Biometrics, sut.uiState.value.recoveryApproval)
            sut.useRecoveryPin()
            assertTrue(sut.openRecoveryPin())
            sut.answerRecoveryPin(approved)
            runCurrent()
            sut.answerRecoveryPin(true)
            runCurrent()

            assertNull(sut.uiState.value.recoveryApproval)
            assertEquals(false, sut.uiState.value.isAbandoning)
            assertEquals(approved, sut.uiState.value.abandoned)
            assertEquals(if (approved) null else original, sut.uiState.value.recoveryAttempt)
            assertEquals(if (approved) null else original, sut.uiState.value.abandonableAttempt)
            assertEquals(if (approved) 1 else 0, releases)
        }
        assertEquals(2, preparations)
    }

    @Test
    fun `pending original retry is explicit serialized and retains original amount`() = test {
        val txid = "ab".repeat(32)
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original", requestId = null,
            orderId = null, address = "original-address", amountSats = 1_000uL, isMaxAmount = true,
            feeRateSatsPerVByte = 2uL, isTransfer = false, channelId = null, tags = emptyList(),
            txid = txid, evidence = OnchainSendEvidence.Unknown,
            originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
            candidateTxids = listOf(txid),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(txid, 9_999L)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.recoveryAttempt)
        var sends = 0
        val release = CompletableDeferred<Unit>()
        val retry: suspend (OnchainSendAttempt, ULong) -> Result<OnchainSendOutcome> =
            { retained, fee ->
                sends++
                assertEquals(original, retained)
                assertEquals(3uL, fee)
                release.await()
                Result.success(OnchainSendOutcome.Unknown("cd".repeat(32)))
            }
        assertEquals(0, sends)
        sut.retryOriginal(ULong.MAX_VALUE, retry)
        advanceUntilIdle()
        assertEquals(0, sends)
        assertEquals(true, sut.uiState.value.invalidFeeRate)
        assertEquals(false, sut.uiState.value.isRecovering)
        sut.retryOriginal(3uL, retry)
        sut.retryOriginal(3uL, retry)
        advanceUntilIdle()
        assertEquals(1, sends)
        assertEquals(true, sut.uiState.value.isRecovering)
        release.complete(Unit)
        advanceUntilIdle()
        assertNull(sut.uiState.value.recoveredTxid)
        assertEquals("cd".repeat(32), sut.uiState.value.currentTxid)
        assertEquals(original.amountSats, sut.uiState.value.recoveryAttempt?.amountSats)
    }

    @Test
    fun `accepted retry waits for exact durable original completion`() = test {
        val original = pendingOriginal()
        val winner = "cd".repeat(32)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        val accepted = original.copy(
            txid = winner,
            candidateTxids = original.candidateTxids + winner,
            evidence = OnchainSendEvidence.Accepted,
            localFollowupComplete = false,
        )
        sut.retryOriginal(2uL) { _, _ ->
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(accepted)
            Result.success(OnchainSendOutcome.Accepted(winner))
        }
        advanceUntilIdle()
        assertNull(sut.uiState.value.recoveredTxid)
        assertEquals(winner, sut.uiState.value.currentTxid)
        assertEquals(original, sut.uiState.value.recoveryAttempt)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(accepted.copy(localFollowupComplete = true))
        attemptUpdates.value++
        advanceUntilIdle()
        assertEquals(winner, sut.uiState.value.recoveredTxid)
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `exact ordinary observed successor resolves only after original local completion`() = test {
        val original = pendingOriginal()
        val winner = "cd".repeat(32)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, 9_999L)
        advanceUntilIdle()
        val lateResult = CompletableDeferred<OnchainSendOutcome>()
        sut.retryOriginal(2uL) { _, _ -> Result.success(lateResult.await()) }
        advanceUntilIdle()
        val observed = original.copy(
            txid = winner,
            candidateTxids = original.candidateTxids + winner,
            evidence = OnchainSendEvidence.Observed,
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(observed)
        attemptUpdates.value++
        advanceUntilIdle()
        assertNull(sut.uiState.value.recoveredTxid)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(observed.copy(localFollowupComplete = true))
        attemptUpdates.value++
        advanceUntilIdle()
        assertEquals(winner, sut.uiState.value.recoveredTxid)
        assertEquals(1_000L, sut.uiState.value.amount)
        assertNull(sut.uiState.value.recoveryAttempt)
        lateResult.complete(OnchainSendOutcome.Unknown(original.txid!!))
        advanceUntilIdle()
        assertEquals(winner, sut.uiState.value.recoveredTxid)
        assertEquals(winner, sut.uiState.value.currentTxid)
        org.mockito.kotlin.verify(activityRepo, org.mockito.kotlin.never()).syncActivities()
    }

    @Test
    fun `pending screen cannot resolve a foreign operation or wallet after update`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        val positive = original.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true)
        listOf(
            positive.copy(attemptId = "another-operation"),
            positive.copy(walletId = "hardware"),
            positive.copy(walletIndex = 1),
            positive.copy(txid = "ef".repeat(32), candidateTxids = listOf("ef".repeat(32))),
            positive.copy(requestId = to.bitkit.repositories.PaykitPaymentRequestId("foreign", "payer", "/pub/paykit")),
        ).forEach { foreign ->
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(foreign)
            attemptUpdates.value++
            advanceUntilIdle()
            assertNull(sut.uiState.value.recoveredTxid)
            assertEquals(1_000L, sut.uiState.value.amount)
        }
    }

    @Test
    fun `ordinary queued activity and nonpositive outcomes never resolve pending`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        listOf(OnchainSendEvidence.Pending, OnchainSendEvidence.Rejected, OnchainSendEvidence.Unknown).forEach {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original.copy(evidence = it))
            attemptUpdates.value++
            advanceUntilIdle()
            assertNull(sut.uiState.value.recoveredTxid)
        }
    }

    @Test
    fun `transfer pending follows exact funded order only after durable completion`() = test {
        val original = pendingOriginal().copy(
            isTransfer = true,
            orderId = "original-order",
            transferContext = to.bitkit.repositories.OnchainTransferContext(1_200uL, 20_000uL, 1_000uL, 200uL),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        sut.retryOriginal(2uL) { _, _ -> Result.success(OnchainSendOutcome.Accepted(original.txid!!)) }
        advanceUntilIdle()
        assertNull(sut.uiState.value.recoveredTxid)
        assertNull(sut.uiState.value.recoveredTransfer)
        val winner = "cd".repeat(32)
        val observed = original.copy(
            txid = winner,
            candidateTxids = original.candidateTxids + winner,
            evidence = OnchainSendEvidence.Observed,
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(observed)
        attemptUpdates.value++
        advanceUntilIdle()
        assertNull(sut.uiState.value.recoveredTransfer)
        val complete = observed.copy(localFollowupComplete = true)
        listOf(
            complete.copy(orderId = "different-order"),
            complete.copy(transferContext = original.transferContext!!.copy(txTotalSats = 1_300uL)),
            complete.copy(attemptId = "different-attempt"),
            complete.copy(walletIndex = 1),
        ).forEach { unrelated ->
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(unrelated)
            attemptUpdates.value++
            advanceUntilIdle()
            assertNull(sut.uiState.value.recoveredTransfer)
        }
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(complete)
        attemptUpdates.value++
        advanceUntilIdle()
        assertEquals(winner, sut.uiState.value.currentTxid)
        assertEquals(complete, sut.uiState.value.recoveredTransfer)
        assertNull(sut.uiState.value.recoveredTxid)
        assertNull(sut.uiState.value.recoveryAttempt)
        org.mockito.kotlin.verify(activityRepo, org.mockito.kotlin.never()).syncActivities()
    }

    @Test
    fun `spark funding pending resolves once its accepted recovery completes`() = test {
        val original = pendingOriginal().copy(isTransfer = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        val winner = "cd".repeat(32)
        val complete = original.copy(
            txid = winner,
            candidateTxids = original.candidateTxids + winner,
            evidence = OnchainSendEvidence.Observed,
            localFollowupComplete = true,
        )

        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(complete)
        attemptUpdates.value++
        advanceUntilIdle()

        assertEquals(complete, sut.uiState.value.recoveredTransfer)
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `payment whose coins another transaction spent can be ended for every kind of send`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .thenReturn(Result.success(Unit))
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
        assertEquals(true, sut.uiState.value.isSpentElsewhere)
        assertFalse(sut.uiState.value.canRetry)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.abandoned)
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `the retry is back when the removal finds that the coins are not spent any more`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetry)

        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(original)).thenReturn(false)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .thenReturn(Result.failure(IllegalStateException("its request is open")))
        // Without a complete view the look tells nothing, so the offer stays
        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetry)
        assertEquals(original, sut.uiState.value.abandonableAttempt)
        assertEquals(AbandonError.MayStillConfirm, sut.uiState.value.abandonError)

        // The dialog opens while the look reads: what it asks stays until it is closed
        var isOpened = false
        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(original)).doSuspendableAnswer {
            if (!isOpened) sut.askCancel()
            isOpened = true
            false
        }
        syncEnds(atSecs = 1)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isAskingCancel)
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        sut.dismissCancel()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.canRetry)
        assertFalse(sut.uiState.value.isSpentElsewhere)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertEquals(AbandonError.MayStillConfirm, sut.uiState.value.abandonError)
    }

    @Test
    fun `a cancel with the coins that are left waits, and ends once the attempt is gone`() = test {
        val original = pendingOriginal()
        val waiting = original.copy(releaseTxid = "77".repeat(32), releaseWaitsForBlock = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any())).doSuspendableAnswer {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(waiting)
            Result.success(Unit)
        }
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
        assertTrue(sut.uiState.value.isCoinMissing)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        // Nothing says cancelled before the block, and nothing else can be sent for it
        assertTrue(sut.uiState.value.isCancelWaiting)
        assertFalse(sut.uiState.value.abandoned)
        assertFalse(sut.uiState.value.canRetry)
        assertNull(sut.uiState.value.abandonableAttempt)

        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(null)
        attemptUpdates.value++
        advanceUntilIdle()
        assertTrue(sut.uiState.value.abandoned)
        assertFalse(sut.uiState.value.isCancelLost)
    }

    private fun syncEnds(atSecs: Long) = onchainReadiness.update {
        it.copy(lastSyncAt = Instant.fromEpochSeconds(atSecs), isLastSyncFailed = false)
    }

    @Test
    fun `the cancel with the coins that are left follows the wallet while the screen is open`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertNull(sut.uiState.value.abandonableAttempt)

        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        syncEnds(1)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isCoinMissing)
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        // A sync that failed does not tell that the coin is back
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(false)
        onchainReadiness.update { it.copy(isLastSyncFailed = true) }
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isCoinMissing)

        syncEnds(2)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isCoinMissing)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertTrue(sut.uiState.value.canRetry)
    }

    @Test
    fun `coins that are held while the wallet is asked for a rate do not count as missing`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        val answer = CompletableDeferred<ULong?>()
        whenever(lightningRepo.namedRetryFeeRate(any(), any())).doSuspendableAnswer { answer.await() }
        sut.initOnchain(original.txid, amount)
        runCurrent()

        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        val rate = async { sut.findRetryFeeRate() }
        runCurrent()
        syncEnds(1)
        runCurrent()
        assertTrue(sut.uiState.value.isFindingRate)
        assertFalse(sut.uiState.value.isCoinMissing)

        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(false)
        answer.complete(null)
        rate.await()
        runCurrent()
        assertFalse(sut.uiState.value.isCoinMissing)
        assertNull(sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `an ended request keeps its own cancel when the missing coin is back`() = test {
        val original = offerCancel()
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        syncEnds(1)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isCoinMissing)

        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(false)
        syncEnds(2)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isCoinMissing)
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `a cancel that changed since the user agreed to it is asked again and sends nothing`() = test {
        val original = offerCancel()
        syncEnds(1)
        advanceUntilIdle()
        // The coin went missing with no event that tells it
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isAskingCancel)
        assertTrue(sut.uiState.value.isCoinMissing)
        assertFalse(sut.uiState.value.isAbandoning)
        verify(paykitPaymentProofRepo, never()).abandonUnbroadcastOnchainPayment(any(), any(), any())
    }

    @Test
    fun `the offer stays as it is while its dialog is open and is read again once it closes`() = test {
        val original = offerCancel()
        sut.askCancel()
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        syncEnds(1)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isAskingCancel)
        assertFalse(sut.uiState.value.isCoinMissing)
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        sut.dismissCancel()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isAskingCancel)
        assertTrue(sut.uiState.value.isCoinMissing)
    }

    @Test
    fun `a cancel that is gone when the user agrees tells so and sends nothing`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        syncEnds(1)
        advanceUntilIdle()
        sut.askCancel()
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(false)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isAskingCancel)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertEquals(AbandonError.MayStillConfirm, sut.uiState.value.abandonError)
        verify(paykitPaymentProofRepo, never()).abandonUnbroadcastOnchainPayment(any(), any(), any())
    }

    @Test
    fun `a payment that goes through while its cancel waits is told as not cancelled`() = test {
        val waiting = pendingOriginal().copy(releaseTxid = "77".repeat(32), releaseWaitsForBlock = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(waiting)
        whenever(paykitPaymentProofRepo.isCancelWaiting(eq(waiting), any())).thenReturn(true)
        sut.initOnchain(waiting.txid, amount)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isCancelWaiting)

        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            waiting.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true),
        )
        attemptUpdates.value++
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isCancelLost)
        assertFalse(sut.uiState.value.abandoned)
        assertEquals(waiting.txid, sut.uiState.value.recoveredTxid)
    }

    @Test
    fun `a payment whose cancel was refused or dropped is not told as not cancelled`() = test {
        val refused = pendingOriginal().copy(releaseTxid = "77".repeat(32), releaseWaitsForBlock = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(refused)
        sut.initOnchain(refused.txid, amount)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canRetry)

        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(
            refused.copy(evidence = OnchainSendEvidence.Accepted, localFollowupComplete = true),
        )
        attemptUpdates.value++
        advanceUntilIdle()
        assertEquals(refused.txid, sut.uiState.value.recoveredTxid)
        assertFalse(sut.uiState.value.isCancelLost)
    }

    @Test
    fun `nothing else is offered while the outcome of a cancel with the coins that are left is unknown`() = test {
        val original = pendingOriginal()
        val waiting = original.copy(releaseTxid = "77".repeat(32), releaseWaitsForBlock = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.canCancelWithRemainingCoins(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any())).doSuspendableAnswer {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(waiting)
            Result.failure(OnchainSendAbandonPendingError())
        }
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isCancelWaiting)
        assertFalse(sut.uiState.value.isAbandoning)
        assertFalse(sut.uiState.value.canRetry)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertNull(sut.uiState.value.abandonError)
    }

    @Test
    fun `a cancel that is in a block when the screen opens ends the payment without asking`() = test {
        val waiting = pendingOriginal().copy(releaseTxid = "77".repeat(32), releaseWaitsForBlock = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(waiting)
        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(waiting)).thenReturn(true)
        whenever(paykitPaymentProofRepo.endConfirmedCancel()).thenReturn(true)
        sut.initOnchain(waiting.txid, amount)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.abandoned)
        assertFalse(sut.uiState.value.isSpentElsewhere)
    }

    @Test
    fun `payment whose coins are not known to be spent offers no end`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.isSpentWithoutPayment(original)).thenReturn(false)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertNull(sut.uiState.value.abandonableAttempt)
        assertEquals(false, sut.uiState.value.isSpentElsewhere)
    }

    @Test
    fun `screen opens on what the wallet tells now`() = test {
        val original = pendingOriginal()
        val settled = original.copy(evidence = OnchainSendEvidence.Observed)
        whenever(lightningRepo.settleOnchainSend()).thenReturn(settled)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        verify(lightningRepo).settleOnchainSend()
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `expired Shop payment can be cancelled once the network never saw it`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .thenReturn(Result.failure(OnchainSendAbandonSyncError()), Result.success(Unit))
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(AbandonError.SyncUnavailable, sut.uiState.value.abandonError)
        assertEquals(false, sut.uiState.value.abandoned)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.abandoned)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    private suspend fun TestScope.offerCancel(): OnchainSendAttempt {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
        return original
    }

    @Test
    fun `a cancel during a scan is refused at once and the attempt stays`() = test {
        val original = offerCancel()

        onchainReadiness.update { it.copy(isScanRunning = true) }
        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        assertEquals(AbandonError.ScanRunning, sut.uiState.value.abandonError)

        onchainReadiness.update { it.copy(isScanRunning = true, phase = OnchainWalletPhase.CatchingUp) }
        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        assertEquals(AbandonError.CatchingUp, sut.uiState.value.abandonError)

        advanceUntilIdle()
        verify(paykitPaymentProofRepo, never()).abandonUnbroadcastOnchainPayment(any(), any(), any())
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `a scan that starts under the cancel is told apart from a failed sync`() = test {
        offerCancel()
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .thenReturn(Result.failure(OnchainScanRunning()), Result.failure(OnchainWalletScanOwed()))

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(AbandonError.ScanRunning, sut.uiState.value.abandonError)

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(AbandonError.CatchingUp, sut.uiState.value.abandonError)
    }

    @Test
    fun `a refused cancel and a refused retry are over when the scan ended`() = test {
        val original = offerCancel()
        listOf<(OnchainReadinessState) -> OnchainReadinessState>(
            { it.copy(isScanRunning = true) },
            { it.copy(phase = OnchainWalletPhase.CatchingUp) },
            { it.copy(phase = OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER)) },
        ).forEach { busy ->
            onchainReadiness.update(busy)
            sut.abandonExpired(requiresPin = false, useBiometrics = false)
            assertNotNull(sut.uiState.value.abandonError?.wait)
            // One that only changes what it waits for is not over
            onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
            advanceUntilIdle()
            assertNotNull(sut.uiState.value.abandonError)

            onchainReadiness.update { OnchainReadinessState() }
            advanceUntilIdle()
            assertNull(sut.uiState.value.abandonError)
        }

        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        sut.retryOriginal(2uL) { _, _ -> error("Nothing may be sent") }
        assertEquals(RetryRefusal(OnchainWait.CATCHING_UP), sut.uiState.value.retryRefusal)
        onchainReadiness.update { OnchainReadinessState() }
        advanceUntilIdle()
        assertNull(sut.uiState.value.retryRefusal)
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `coins that changed stay the answer to a retry after the scan, without the request to wait`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        onchainReadiness.update { it.copy(isScanRunning = true) }
        val coinsGone = OnchainSendNotDispatchedError(OnchainWalletException.UtxoNotSpendable())
        sut.retryOriginal(2uL) { _, _ -> Result.failure(coinsGone) }
        advanceUntilIdle()
        assertEquals(RetryRefusal(OnchainWait.SCANNING), sut.uiState.value.retryRefusal)

        onchainReadiness.update { it.copy(isScanRunning = false) }
        advanceUntilIdle()

        assertEquals(RetryRefusal(wait = null), sut.uiState.value.retryRefusal)
    }

    @Test
    fun `an offered cancel holds the scan back until the screen is left`() = test {
        val store = ViewModelStore().apply { put("pending", sut) }
        verify(starter, never()).holdScan(any())

        offerCancel()
        verify(starter).holdScan(OnchainScanHold.OFFERED_CANCEL)
        verify(scanHold, never()).close()

        store.clear()
        verify(scanHold).close()
    }

    @Test
    fun `a retry waits for savings that are syncing`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }

        var isSent = false
        sut.retryOriginal(2uL) { _, _ ->
            isSent = true
            error("Nothing may be sent")
        }
        advanceUntilIdle()

        assertFalse(isSent)
        assertEquals(RetryRefusal(OnchainWait.CATCHING_UP), sut.uiState.value.retryRefusal)
        assertEquals(original, sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `a retry whose coins are gone is a refusal of this try only`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        val coinsGone = OnchainSendNotDispatchedError(OnchainWalletException.UtxoNotSpendable())

        sut.retryOriginal(2uL) { _, _ -> Result.failure(coinsGone) }
        advanceUntilIdle()
        assertEquals(RetryRefusal(wait = null), sut.uiState.value.retryRefusal)

        onchainReadiness.update { it.copy(isScanRunning = true) }
        sut.retryOriginal(2uL) { _, _ -> Result.failure(coinsGone) }
        advanceUntilIdle()
        assertEquals(RetryRefusal(OnchainWait.SCANNING), sut.uiState.value.retryRefusal)

        // Another failure reads as before
        sut.retryOriginal(2uL) { _, _ -> Result.failure(IllegalStateException("no fee rate")) }
        advanceUntilIdle()
        assertNull(sut.uiState.value.retryRefusal)
        assertEquals("no fee rate", sut.uiState.value.recoveryError)
    }

    @Test
    fun `each refusal of a retry is told by its text, its rate and the payment it names`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        val earlier = mock<OnchainActivity> { on { id } doReturn "earlier" }
        whenever(activityRepo.getOnchainActivityByTxId(eq("tx"), any())).thenReturn(earlier)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        val errors = listOf(
            OnchainWalletException.ReplacementFeeTooLow(5_001uL),
            OnchainWalletException.FeeRateTooLow(6_001uL),
            OnchainWalletException.TooManyUnconfirmedAncestors(),
            OnchainWalletException.UneconomicalOutputs(),
            OnchainWalletException.TransactionMayFundChannel(),
        )
        for (error in errors) {
            sut.retryOriginal(2uL) { _, _ -> Result.failure(OnchainSendNotDispatchedError(error)) }
            advanceUntilIdle()
            val refusal = requireNotNull(OnchainError.of(error)?.refusalOnRetry())
            assertEquals(refusal, sut.uiState.value.coreRefusal)
            assertTrue(sut.uiState.value.canRetry)
        }
        assertEquals(25uL, sut.uiState.value.namedFeeRate)

        val blocking = listOf(
            OnchainWalletException.UnsettledBroadcastPaysAddress("tx"),
            OnchainWalletException.DroppedBroadcastPaysAddress("tx"),
            OnchainWalletException.ParentTransactionDropped("tx"),
        )
        for (error in blocking) {
            sut.initOnchain(original.txid, amount)
            advanceUntilIdle()
            sut.retryOriginal(2uL) { _, _ -> Result.failure(OnchainSendNotDispatchedError(error)) }
            advanceUntilIdle()
            assertEquals("tx", sut.uiState.value.coreRefusal?.earlierTxid)
            assertEquals("earlier", sut.uiState.value.refusingActivityId)
            // The same retry would fail again
            assertFalse(sut.uiState.value.canRetry)
        }
    }

    @Test
    fun `the list of open payments is read again before a refusal is kept`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        val refusing = OnchainOpenPayment("tx", listOf("tx"), OnchainOpenPayment.State.UNKNOWN)
        val error = OnchainSendNotDispatchedError(OnchainWalletException.UnsettledBroadcastPaysAddress("tx"))
        var refreshed = listOf(refusing)
        whenever(openPaymentsRepo.refresh()).doSuspendableAnswer {
            openPayments.value = refreshed
            true
        }
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        // The list did not have it yet
        sut.retryOriginal(2uL) { _, _ -> Result.failure(error) }
        advanceUntilIdle()
        assertEquals("tx", sut.uiState.value.coreRefusal?.earlierTxid)
        assertFalse(sut.uiState.value.canRetry)

        openPayments.value = emptyList()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canRetry)

        // It is not open any more: the user reads why, and can try again
        refreshed = emptyList()
        sut.retryOriginal(2uL) { _, _ -> Result.failure(error) }
        advanceUntilIdle()
        assertEquals("tx", sut.uiState.value.coreRefusal?.earlierTxid)
        assertTrue(sut.uiState.value.canRetry)
    }

    @Test
    fun `a retry another payment refused can be tried again once that one or the attempt changed`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        val refusing = OnchainOpenPayment("tx", listOf("tx"), OnchainOpenPayment.State.UNKNOWN)
        val changes = listOf(
            { openPayments.value = listOf(refusing.copy(state = OnchainOpenPayment.State.DROPPED)) },
            { openPayments.value = emptyList() },
            { attemptUpdates.value++ },
        )
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        for (change in changes) {
            openPayments.value = listOf(refusing)
            advanceUntilIdle()
            val error = OnchainSendNotDispatchedError(OnchainWalletException.UnsettledBroadcastPaysAddress("tx"))
            sut.retryOriginal(2uL) { _, _ -> Result.failure(error) }
            advanceUntilIdle()
            // Another payment says nothing about it
            openPayments.value = listOf(refusing, refusing.copy(txid = "other", txids = listOf("other")))
            advanceUntilIdle()
            assertFalse(sut.uiState.value.canRetry)

            change()
            advanceUntilIdle()
            assertTrue(sut.uiState.value.canRetry)
            assertNull(sut.uiState.value.coreRefusal)
            assertNull(sut.uiState.value.recoveryError)
        }
    }

    @Test
    fun `a retry starts above every transaction of the payment, and at the rate the wallet named`() = test {
        val original = pendingOriginal().copy(candidateFeeRates = mapOf("cd".repeat(32) to 4uL))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        assertNull(sut.uiState.value.retryFeeRate)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(5uL, sut.uiState.value.retryFeeRate)
        // The highest earlier rate, not the first one
        assertEquals(4uL, sut.uiState.value.raisedFeeRate)

        // 2,001 sat per 1,000 weight units is a little more than 8 sat/vB
        val tooLow = OnchainSendNotDispatchedError(OnchainWalletException.ReplacementFeeTooLow(2_001uL))
        sut.retryOriginal(5uL) { _, _ -> Result.failure(tooLow) }
        advanceUntilIdle()
        assertEquals(9uL, sut.uiState.value.retryFeeRate)

        // Another failure takes nothing back
        sut.retryOriginal(9uL) { _, _ -> Result.failure(IllegalStateException("offline")) }
        advanceUntilIdle()
        assertEquals(9uL, sut.uiState.value.retryFeeRate)

        sut.retryOriginal(20uL) { _, _ -> Result.success(OnchainSendOutcome.Unknown("ef".repeat(32))) }
        advanceUntilIdle()
        assertEquals(21uL, sut.uiState.value.retryFeeRate)
        assertEquals(20uL, sut.uiState.value.raisedFeeRate)
    }

    @Test
    fun `a retry of a dropped payment starts at the rate of its newest version`() = test {
        val txids = listOf("cd".repeat(32), "ef".repeat(32))
        val base = pendingOriginal()
            .copy(txid = txids[1], candidateTxids = txids, candidateFeeRates = mapOf(txids[1] to 6uL))
        for (original in listOf(base, base.copy(isMaxAmount = true))) {
            val dropped = OnchainOpenPayment(txids[1], txids, OnchainOpenPayment.State.DROPPED, original)
            openPayments.value = listOf(dropped)
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
            sut = createViewModel()
            sut.initOnchain(original.txid, amount)
            advanceUntilIdle()
            assertEquals(6uL, sut.uiState.value.retryFeeRate)
            // Sent again unchanged
            assertNull(sut.uiState.value.raisedFeeRate)

            // 2,001 sat per 1,000 weight units is a little more than 8 sat/vB
            val tooLow = OnchainSendNotDispatchedError(OnchainWalletException.ReplacementFeeTooLow(2_001uL))
            sut.retryOriginal(6uL) { _, _ -> Result.failure(tooLow) }
            advanceUntilIdle()
            assertEquals(9uL, sut.uiState.value.retryFeeRate)

            // Found again: as for any other payment
            sut = createViewModel()
            sut.initOnchain(original.txid, amount)
            openPayments.value = listOf(dropped.copy(state = OnchainOpenPayment.State.UNKNOWN))
            advanceUntilIdle()
            assertEquals(7uL, sut.uiState.value.retryFeeRate)

            // Another payment that was dropped says nothing about this one
            openPayments.value = listOf(dropped.copy(attempt = original.copy(attemptId = "another")))
            advanceUntilIdle()
            assertNull(sut.uiState.value.droppedFeeRate)
        }
    }

    @Test
    fun `a retry is offered at the rate the wallet takes, also when one more is too little`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        // 501 and 1,001 sat per 1,000 weight units are a little more than 2 and 4 sat/vB
        whenever(lightningRepo.namedRetryFeeRate(original, 2uL)).thenReturn(3uL)
        whenever(lightningRepo.namedRetryFeeRate(original, 4uL)).thenReturn(5uL)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        assertEquals(3uL, sut.findRetryFeeRate())
        assertFalse(sut.uiState.value.isFindingRate)
        assertNull(sut.uiState.value.recoveryError)

        sut.retryOriginal(3uL) { _, _ -> Result.success(OnchainSendOutcome.Unknown("ef".repeat(32))) }
        advanceUntilIdle()
        assertEquals(5uL, sut.findRetryFeeRate())
    }

    @Test
    fun `a second tap on retry asks nothing and offers nothing while the wallet is asked`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        val answer = CompletableDeferred<ULong?>()
        whenever(lightningRepo.namedRetryFeeRate(any(), any())).doSuspendableAnswer { answer.await() }
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        val first = async { sut.findRetryFeeRate() }
        runCurrent()
        assertNull(sut.findRetryFeeRate())
        assertTrue(sut.uiState.value.isFindingRate)

        answer.complete(3uL)
        assertEquals(3uL, first.await())
        assertFalse(sut.uiState.value.isFindingRate)
        verify(lightningRepo).namedRetryFeeRate(any(), any())
    }

    @Test
    fun `a retry starts from the known rate when the wallet takes it or does not answer in time`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.namedRetryFeeRate(any(), any())).thenReturn(null)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(2uL, sut.findRetryFeeRate())

        whenever(lightningRepo.namedRetryFeeRate(any(), any())).doSuspendableAnswer { awaitCancellation() }
        assertEquals(2uL, sut.findRetryFeeRate())
        assertFalse(sut.uiState.value.isFindingRate)
    }

    @Test
    fun `a retry of everything starts from its own rate, and none above the highest rate`() = test {
        val original = pendingOriginal()
        val state = SendPendingUiState(recoveryAttempt = original.copy(isMaxAmount = true))
        assertEquals(original.feeRateSatsPerVByte, state.retryFeeRate)
        assertNull(state.raisedFeeRate)
        assertEquals(7uL, state.copy(namedFeeRate = 7uL).retryFeeRate)
        assertEquals(original.feeRateSatsPerVByte, state.copy(namedFeeRate = 7uL).raisedFeeRate)
        // A later, smaller version went out at a higher rate
        val smaller = original.copy(isMaxAmount = true, candidateFeeRates = mapOf("ef".repeat(32) to 9uL))
        assertEquals(10uL, SendPendingUiState(recoveryAttempt = smaller).retryFeeRate)

        val highest = OnchainRecoveryFeeRate.maximum
        val atTheTop = SendPendingUiState(recoveryAttempt = original.copy(feeRateSatsPerVByte = highest))
        assertEquals(highest, atTheTop.retryFeeRate)
    }

    @Test
    fun `cancel appears once the request ends while Payment Pending stays open`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(false, true)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        assertNull(sut.uiState.value.abandonableAttempt)
        advanceTimeBy(31.seconds)
        runCurrent()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `refused Blocktank funding offers cancel after one check while transfers are unavailable`() = test {
        val original = pendingOriginal().copy(isTransfer = true, orderId = "order")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `retryable Blocktank funding is checked once and not polled`() = test {
        val original = pendingOriginal().copy(isTransfer = true, orderId = "order")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(false)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNull(sut.uiState.value.abandonableAttempt)
        org.mockito.kotlin.verify(paykitPaymentProofRepo, org.mockito.kotlin.times(1)).onchainRequestHasEnded(original)
    }

    @Test
    fun `a second cancel uses the attempt the first one saved`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        val saved = original.copy(releaseApproved = true, releaseTxid = "77".repeat(32))
        // Read once when the screen opens, once by the cancel poll, then by the cancel itself.
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original, original, saved)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(any(), any(), any()))
            .thenReturn(Result.success(Unit))
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        verify(paykitPaymentProofRepo).abandonUnbroadcastOnchainPayment(eq(saved), any(), any())
    }

    @Test
    fun `ordinary unknown payment offers no cancel`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertNull(sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `Spark exit funding offers no retry and its release once the exit no longer needs it`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.isSparkExitFunding(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.recoveryAttempt)
        assertFalse(sut.uiState.value.canRetry)
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `Spark exit funding the exit still asks for keeps its retry`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitPaymentProofRepo.isSparkExitFunding(original)).thenReturn(true)
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(false)
        sut.initOnchain(original.txid, amount)
        // The release check polls while the exit still needs the payment, so the clock is never idle.
        runCurrent()
        assertTrue(sut.uiState.value.canRetry, "An unresolved exit funding is never left without a way out")
        assertNull(sut.uiState.value.abandonableAttempt)
        // Once the exit no longer needs it, the release takes the retry's place.
        whenever(paykitPaymentProofRepo.onchainRequestHasEnded(original)).thenReturn(true)
        advanceTimeBy(31.seconds)
        runCurrent()
        assertFalse(sut.uiState.value.canRetry)
    }

    @Test
    fun `ordinary send keeps its retry and offers no release`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canRetry)
        assertNull(sut.uiState.value.abandonableAttempt)
    }

    private fun pendingOriginal() = OnchainSendAttempt(
        walletId = WalletScope.default, attemptId = "original", requestId = null,
        orderId = null, address = "original-address", amountSats = 1_000uL, isMaxAmount = false,
        feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
        txid = "ab".repeat(32), evidence = OnchainSendEvidence.Unknown,
        originalInputs = listOf(OnchainOutpoint("11".repeat(32), 0u)),
        candidateTxids = listOf("ab".repeat(32)),
    )

    @Test
    fun `onchain activity enables original wallet Details without resolving acceptance`() = test {
        val txid = "ab".repeat(32)
        val onchainActivity = mock<OnchainActivity> { on { id } doReturn "queued-local-activity" }
        val activity = mock<Activity.Onchain> { on { v1 } doReturn onchainActivity }
        whenever(
            activityRepo.findActivityByPaymentId(
                txid,
                ActivityFilter.ONCHAIN,
                PaymentType.SENT,
                true,
                "original-wallet"
            )
        )
            .thenReturn(Result.success(activity))
        pendingPaymentRepo.resolve(PendingPaymentResolution.Success(txid, amountWithFeeSats = 9_999L))

        sut.initOnchain(txid, amount, "original-wallet")
        advanceUntilIdle()

        assertEquals("queued-local-activity", sut.uiState.value.activityId)
        assertEquals(amount, sut.uiState.value.amount)
        assertNull(sut.uiState.value.resolution)
        assertEquals(false, pendingPaymentRepo.isActive(txid))
    }

    @Test
    fun `missing onchain txid never uses request identifier as Details or acceptance`() = test {
        sut.initOnchain("request-id", amount)
        advanceUntilIdle()
        assertNull(sut.uiState.value.activityId)
        assertNull(sut.uiState.value.resolution)
        org.mockito.kotlin.verifyNoInteractions(activityRepo)
    }

    @Test
    fun `init sets amount in uiState`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        assertEquals(amount, sut.uiState.value.amount)
    }

    @Test
    fun `init sets activeHash on repo`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        assertEquals(true, pendingPaymentRepo.isActive(hash))
    }

    @Test
    fun `init applies an already resolved hash`() = test {
        pendingPaymentRepo.track(hash)
        pendingPaymentRepo.resolve(PendingPaymentResolution.Success(hash, amountWithFeeSats = 510L))

        sut.init(hash, amount)
        advanceUntilIdle()

        val resolution = sut.uiState.value.resolution
        assertIs<PendingPaymentResolution.Success>(resolution)
        assertEquals(510L, resolution.amountWithFeeSats)
        assertNull(pendingPaymentRepo.consumeResolution(hash))
    }

    @Test
    fun `init is idempotent`() = test {
        sut.init(hash, amount)
        sut.init(hash, 9999L)
        advanceUntilIdle()

        assertEquals(amount, sut.uiState.value.amount)
    }

    @Test
    fun `findActivity sets activityId`() = test {
        val activityId = "activity_id_123"
        val activityV1 = mock<LightningActivity> { on { id } doReturn activityId }
        val activity = mock<Activity.Lightning> { on { v1 } doReturn activityV1 }
        whenever(activityRepo.findActivityByPaymentId(any(), any(), any(), any())).thenReturn(Result.success(activity))

        sut.init(hash, amount)
        advanceUntilIdle()

        assertEquals(activityId, sut.uiState.value.activityId)
    }

    @Test
    fun `findActivity failure leaves activityId null`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        assertNull(sut.uiState.value.activityId)
    }

    @Test
    fun `observeResolution Success updates uiState`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        pendingPaymentRepo.track(hash)
        pendingPaymentRepo.resolve(PendingPaymentResolution.Success(hash))
        advanceUntilIdle()

        val resolution = sut.uiState.value.resolution
        assertIs<PendingPaymentResolution.Success>(resolution)
        assertEquals(hash, resolution.paymentHash)
        assertNull(pendingPaymentRepo.consumeResolution(hash))
    }

    @Test
    fun `observeResolution Failure updates uiState`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        pendingPaymentRepo.track(hash)
        pendingPaymentRepo.resolve(PendingPaymentResolution.Failure(hash))
        advanceUntilIdle()

        val resolution = sut.uiState.value.resolution
        assertIs<PendingPaymentResolution.Failure>(resolution)
    }

    @Test
    fun `observeResolution ignores other hashes`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        pendingPaymentRepo.track("other_hash")
        pendingPaymentRepo.resolve(PendingPaymentResolution.Success("other_hash"))
        advanceUntilIdle()

        assertNull(sut.uiState.value.resolution)
    }

    @Test
    fun `onResolutionHandled clears resolution`() = test {
        sut.init(hash, amount)
        advanceUntilIdle()

        pendingPaymentRepo.track(hash)
        pendingPaymentRepo.resolve(PendingPaymentResolution.Success(hash))
        advanceUntilIdle()

        sut.onResolutionHandled()

        assertNull(sut.uiState.value.resolution)
    }

    private fun createViewModel() = SendPendingViewModel(
        pendingPaymentRepo = pendingPaymentRepo,
        activityRepo = activityRepo,
        lightningRepo = lightningRepo,
        paykitPaymentProofRepo = paykitPaymentProofRepo,
        onchainReadiness = onchainReadiness,
        onchainWalletStarter = { starter },
        openPayments = openPaymentsRepo,
    )
}
