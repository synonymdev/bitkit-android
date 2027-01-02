package to.bitkit.ui.screens.wallets.send

import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainPreparedReceipt
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.services.paykit.PaykitSavingsRetry
import to.bitkit.test.BaseUnitTest
import to.bitkit.viewmodels.SanityWarning
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SendPendingViewModelTest : BaseUnitTest() {

    private val pendingPaymentRepo = PendingPaymentRepo()
    private val activityRepo: ActivityRepo = mock()
    private val lightningRepo: LightningRepo = mock()
    private val attemptUpdates = MutableStateFlow(0L)

    private val hash = "test_payment_hash"
    private val amount = 5000L

    private lateinit var sut: SendPendingViewModel

    private val paykitRetry: PaykitSavingsRetry = mock()

    @Before
    fun setUp() {
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }.thenReturn(
            Result.failure(Exception("not found"))
        )
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any(), any()) }
            .thenReturn(Result.failure(Exception("not found")))
        whenever(lightningRepo.onchainSendAttemptUpdates).thenReturn(attemptUpdates)
        whenever { lightningRepo.isSparkExitFunding(any()) }.thenReturn(false)
        whenever { paykitRetry.isOffered(any()) }.thenReturn(false)
        whenever { lightningRepo.onchainSendHasEnded(any()) }.thenReturn(false)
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
    fun `an approval that was given stands when the recovery is declined after it`() = test {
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
        val sending = CompletableDeferred<Unit>()
        sut.retryOriginal(2uL) { _, _ ->
            sut.approveRecoveryFee(receipt, emptyList(), requiresPin = false, useBiometrics = false)
            sending.await()
            Result.success(OnchainSendOutcome.Unknown(requireNotNull(original.txid)))
        }
        runCurrent()
        assertEquals(RecoveryApproval.Fee(receipt), sut.uiState.value.recoveryApproval)

        sut.answerRecoveryApproval(true)
        sut.answerRecoveryPin(false)
        runCurrent()
        assertTrue(sut.uiState.value.isRecovering)
        sending.complete(Unit)
        runCurrent()

        assertEquals(false, sut.uiState.value.isRecovering)
        assertEquals(original.txid, sut.uiState.value.currentTxid)
    }

    @Test
    fun `a release declined at any approval gives up nothing`() = test {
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
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        var releases = 0
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull())).doSuspendableAnswer {
            it.getArgument<suspend (OnchainPreparedReceipt) -> Unit>(1)(receipt)
            releases++
            Result.success(Unit)
        }
        sut.initOnchain(original.txid, amount)
        runCurrent()

        for (approval in listOf(RecoveryApproval.Release(receipt), RecoveryApproval.Biometrics)) {
            sut.abandonExpired(requiresPin = true, useBiometrics = true)
            runCurrent()
            if (approval == RecoveryApproval.Biometrics) sut.answerRecoveryApproval(true)
            runCurrent()
            assertEquals(approval, sut.uiState.value.recoveryApproval)

            sut.answerRecoveryPin(false)
            runCurrent()

            assertEquals(false, sut.uiState.value.isAbandoning, "$approval")
            assertEquals(false, sut.uiState.value.abandoned, "$approval")
            assertEquals(original, sut.uiState.value.abandonableAttempt, "$approval")
        }
        assertEquals(0, releases)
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
    fun `pending original retry is explicit serialized and retains original amount`() = test {
        val txid = "ab".repeat(32)
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original", requestId = null,
            orderId = null, address = "original-address", amountSats = 1_000uL, isMaxAmount = true,
            feeRateSatsPerVByte = 2uL, isTransfer = false, channelId = null, tags = emptyList(),
            txid = txid, evidence = OnchainSendEvidence.Unknown,
            originalInputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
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
    fun `an accepted request send resolves once its local followup completes`() = test {
        val original = pendingOriginal().copy(requestId = PaykitPaymentRequestId("request", "payee"))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        // A request send can be abandoned, so its end is polled until it resolves: run only what is due.
        sut.initOnchain(original.txid, amount)
        runCurrent()
        val completed = original.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true)

        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(completed)
        attemptUpdates.value++
        runCurrent()

        assertEquals(original.txid, sut.uiState.value.recoveredTxid)
    }

    @Test
    fun `an unresolved v0_1 request send offers no retry`() = test {
        val original = pendingOriginal().copy(requestId = PaykitPaymentRequestId("request", "payee"))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        // Its request has ended, so the release is offered and its end is no longer polled.
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        runCurrent()

        assertEquals(original, sut.uiState.value.recoveryAttempt)
        assertFalse(sut.uiState.value.canRetry)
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
    fun `ordinary unknown payment offers no cancel`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertNull(sut.uiState.value.abandonableAttempt)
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
        originalInputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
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
    fun `init applies a resolution that arrives while it runs`() = test {
        pendingPaymentRepo.track(hash)
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }.doSuspendableAnswer {
            pendingPaymentRepo.resolve(PendingPaymentResolution.Success(hash))
            Result.failure(Exception("not found"))
        }

        sut.init(hash, amount)
        advanceUntilIdle()

        assertIs<PendingPaymentResolution.Success>(sut.uiState.value.resolution)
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
        paykitRetry = paykitRetry,
    )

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
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        var preparations = 0
        var releases = 0
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull()))
            .doSuspendableAnswer {
                assertEquals(original, it.getArgument<OnchainSendAttempt>(0))
                preparations++
                it.getArgument<suspend (OnchainPreparedReceipt) -> Unit>(1)(receipt)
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
    fun `expired Shop payment can be cancelled once the network never saw it`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull()))
            .thenReturn(
                Result.failure(OnchainSendAbandonSyncError()),
                // The node stopped at the fee question, so nothing went out.
                Result.failure(OnchainSendReviewInterruptedError()),
                Result.success(Unit),
            )
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        repeat(2) {
            sut.abandonExpired(requiresPin = false, useBiometrics = false)
            advanceUntilIdle()
            assertEquals(AbandonError.SyncUnavailable, sut.uiState.value.abandonError)
            assertEquals(false, sut.uiState.value.abandoned)
        }

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.abandoned)
        assertNull(sut.uiState.value.abandonableAttempt)
        assertNull(sut.uiState.value.recoveryAttempt)
    }

    @Test
    fun `cancel appears once the request ends while Payment Pending stays open`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(false, true)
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
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        assertEquals(original, sut.uiState.value.abandonableAttempt)
    }

    @Test
    fun `retryable Blocktank funding is checked once and not polled`() = test {
        val original = pendingOriginal().copy(isTransfer = true, orderId = "order")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(false)
        sut.initOnchain(original.txid, amount)
        runCurrent()
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNull(sut.uiState.value.abandonableAttempt)
        verify(lightningRepo, times(1)).onchainSendHasEnded(original)
    }

    @Test
    fun `a second cancel uses the attempt the first one saved`() = test {
        val original = pendingOriginal().copy(
            requestId = PaykitPaymentRequestId("request", "payee"),
            orderId = "order",
            payerIdentity = "payer",
        )
        val saved = original.copy(releaseApproved = true, releaseTxid = "77".repeat(32))
        // Read when the screen opens, by the completion observer, by the cancel poll, then by the cancel itself.
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original, original, original, saved)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull()))
            .thenReturn(Result.success(Unit))
        sut.initOnchain(original.txid, amount)
        advanceUntilIdle()

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        verify(lightningRepo).releaseEndedOnchainSend(eq(saved), any(), anyOrNull())
    }

    @Test
    fun `a Paykit payment offers its retry once it may go out again, and can be canceled at any time`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)
        var isOffered = false
        whenever { paykitRetry.isOffered(original) }.thenAnswer { isOffered }

        sut.initOnchain(original.txid, amount)
        runCurrent()
        assertFalse(sut.uiState.value.canRetry)
        assertEquals(original, sut.uiState.value.abandonableAttempt)

        isOffered = true
        advanceTimeBy(31.seconds)
        runCurrent()
        assertTrue(sut.uiState.value.canRetry)

        // Its transaction may be out after a retry, so the next one waits for a new check.
        isOffered = false
        sut.retryOriginal(3uL) { attempt, _ ->
            Result.success(OnchainSendOutcome.Unknown(requireNotNull(attempt.txid)))
        }
        runCurrent()
        assertFalse(sut.uiState.value.canRetry)
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a cancel that fails ends a Paykit payment's retry at once if it was approved`() = test {
        val original = pendingOriginal()
        var stored = original
        var saves: () -> Unit = {}
        whenever(lightningRepo.currentOnchainSendAttempt()).thenAnswer { stored }
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)
        whenever { paykitRetry.isOffered(any()) }.thenReturn(true)
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull())).doSuspendableAnswer {
            saves()
            Result.failure(OnchainSendAbandonSyncError())
        }
        sut.initOnchain(original.txid, amount)
        runCurrent()

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        runCurrent()
        val afterFailedSync = sut.uiState.value
        saves = { stored = original.copy(releaseApproved = true) }
        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        runCurrent()
        val afterApproval = sut.uiState.value
        // Canceled before the asserts, as the screen's checks would keep a failed test from ending.
        sut.viewModelScope.cancel()

        assertTrue(afterFailedSync.canRetry)
        assertFalse(afterApproval.canRetry)
        assertEquals(stored, afterApproval.abandonableAttempt)
    }

    @Test
    fun `a Paykit payment stays pending and says why the network refused it, until another answer comes`() = test {
        val refused = pendingOriginal().copy(
            evidence = OnchainSendEvidence.Rejected,
            refusalReason = "min relay fee not met",
        )
        var stored = refused
        whenever(lightningRepo.currentOnchainSendAttempt()).thenAnswer { stored }
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)

        sut.initOnchain(refused.txid, amount)
        runCurrent()
        val afterRefusal = sut.uiState.value
        stored = refused.copy(evidence = OnchainSendEvidence.Unknown, refusalReason = null)
        attemptUpdates.value++
        runCurrent()
        val afterNextAnswer = sut.uiState.value
        // Seen on the network, which leaves the stored reason in place.
        stored = refused.copy(evidence = OnchainSendEvidence.Observed)
        attemptUpdates.value++
        runCurrent()
        val afterSighting = sut.uiState.value
        // Canceled before the asserts, as the screen's checks would keep a failed test from ending.
        sut.viewModelScope.cancel()

        assertEquals("min relay fee not met", afterRefusal.refusalReason)
        assertEquals(refused, afterRefusal.recoveryAttempt)
        assertFalse(afterRefusal.canRetry)
        assertNull(afterNextAnswer.refusalReason)
        assertEquals(refused, afterNextAnswer.recoveryAttempt)
        assertNull(afterNextAnswer.recoveredTxid)
        assertNull(afterSighting.refusalReason)
    }

    @Test
    fun `a Paykit payment doesn't show why the network refused another one`() = test {
        val refused = pendingOriginal().copy(
            evidence = OnchainSendEvidence.Rejected,
            refusalReason = "min relay fee not met",
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(refused)
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)

        sut.initOnchain("cd".repeat(32), amount)
        runCurrent()

        assertNull(sut.uiState.value.refusalReason)
    }

    @Test
    fun `canceling a Paykit payment keeps its release for Paykit`() = test {
        val original = pendingOriginal()
        val released = original.copy(releaseTxid = "ef".repeat(32))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull())).doSuspendableAnswer {
            it.getArgument<(OnchainSendAttempt) -> Unit>(2)(released)
            Result.success(Unit)
        }
        sut.initOnchain(original.txid, amount)
        runCurrent()

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        verify(paykitRetry).noteReleased(released)
        assertTrue(sut.uiState.value.abandoned)
    }

    @Test
    fun `a Paykit payment isn't told again once this screen showed how it ended`() = test {
        val original = pendingOriginal().copy(paykitAttemptId = "attempt")
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(paykitRetry.isPaykitSend(any())).thenReturn(true)
        whenever(lightningRepo.releaseEndedOnchainSend(any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        sut.initOnchain(original.txid, amount)
        runCurrent()
        assertFalse(pendingPaymentRepo.tellsEnd("attempt", isPaid = false))

        sut.abandonExpired(requiresPin = false, useBiometrics = false)
        advanceUntilIdle()

        assertTrue(pendingPaymentRepo.tellsEnd("attempt", isPaid = false))
        // What went out before the cancel can still confirm, which this screen never said.
        assertFalse(pendingPaymentRepo.tellsEnd("attempt", isPaid = true))

        val paid = original.copy(evidence = OnchainSendEvidence.Accepted, localFollowupComplete = true)
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(paid)
        attemptUpdates.value++
        advanceUntilIdle()

        assertEquals(paid.txid, sut.uiState.value.recoveredTxid)
        assertTrue(pendingPaymentRepo.tellsEnd("attempt", isPaid = true))
    }

    @Test
    fun `Spark exit funding offers no retry and its release once the exit no longer needs it`() = test {
        val original = pendingOriginal()
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.isSparkExitFunding(original)).thenReturn(true)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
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
        whenever(lightningRepo.isSparkExitFunding(original)).thenReturn(true)
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(false)
        sut.initOnchain(original.txid, amount)
        // The release check polls while the exit still needs the payment, so the clock is never idle.
        runCurrent()
        assertTrue(sut.uiState.value.canRetry, "An unresolved exit funding is never left without a way out")
        assertNull(sut.uiState.value.abandonableAttempt)
        // Once the exit no longer needs it, the release takes the retry's place.
        whenever(lightningRepo.onchainSendHasEnded(original)).thenReturn(true)
        advanceTimeBy(31.seconds)
        runCurrent()
        assertFalse(sut.uiState.value.canRetry)
    }
}
