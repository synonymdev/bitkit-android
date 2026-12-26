package to.bitkit.viewmodels

import android.content.Context
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.ext.createChannelDetails
import to.bitkit.models.SavingsProgressState
import to.bitkit.models.Toast
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class TransferViewModelTest : BaseUnitTest() {
    private lateinit var sut: TransferViewModel

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private val transferRepo = mock<TransferRepo>()
    private val clock = mock<Clock>()
    private val sparkState = MutableStateFlow(SparkState())
    private val sparkRepo = mock<SparkRepo>()

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("")
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(SPARK_FEE))
        whenever { lightningRepo.newAddress() }.thenReturn(Result.success(CLAIM_ADDRESS))
        whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }.thenReturn(Result.success(Unit))

        sut = TransferViewModel(
            context = context,
            lightningRepo = lightningRepo,
            transferRepo = transferRepo,
            clock = clock,
            sparkRepo = sparkRepo,
        )
        sut.sharesNodeChain = { true }
    }

    @Test
    fun `transfer to savings with only spark withdraws spark and closes no channel`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)

        finishTransfer()
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
        verify(lightningRepo, never()).awaitPeerConnected(any())
        verify(lightningRepo, never()).closeChannel(any(), any(), anyOrNull())
    }

    @Test
    fun `spark is not withdrawn to a savings address on another chain`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        // A regtest Savings wallet reads its own chain unless the node is pointed at Spark's.
        sut.sharesNodeChain = { false }
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)

        finishTransfer()

        verify(sparkRepo, never()).withdrawAll(any(), any())
        assertTrue(sut.isSparkWithdrawFailed.value, "the withdrawal was skipped without telling the user")
    }

    @Test
    fun `the swipe resets when spark's balance is priced again before it commits`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        // A receive lands between the swipe and its commit, so the confirm screen prices the new balance.
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(NEW_SPARK_FEE))
        sparkState.value = SparkState(balanceSats = NEW_SPARK_SATS)
        sut.loadSparkWithdrawFee(NEW_SPARK_SATS)

        val committed = sut.confirmSavingsSwipe(
            channels = emptyList(),
            withdrawSpark = true,
            shownSparkSats = SPARK_SATS,
            shownFeeSats = SPARK_FEE,
        )

        assertFalse(committed)
        finishTransfer()
        verify(sparkRepo, never()).withdrawAll(any(), any())
    }

    @Test
    fun `the swipe resets when spark's balance changes before the screen prices it again`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(NEW_SPARK_FEE))
        sparkState.value = SparkState(balanceSats = NEW_SPARK_SATS)

        val committed = sut.confirmSavingsSwipe(
            channels = emptyList(),
            withdrawSpark = true,
            shownSparkSats = SPARK_SATS,
            shownFeeSats = SPARK_FEE,
        )

        assertFalse(committed)
        finishTransfer()
        verify(sparkRepo, never()).withdrawAll(any(), any())
    }

    @Test
    fun `the swipe commits spark's withdrawal at the fee shown`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)

        val committed = sut.confirmSavingsSwipe(
            channels = emptyList(),
            withdrawSpark = true,
            shownSparkSats = SPARK_SATS,
            shownFeeSats = SPARK_FEE,
        )

        assertTrue(committed)
        finishTransfer()
        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
    }

    @Test
    fun `a failed quote lets the channels move alone and leaves spark untouched`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.failure(Exception("offline")))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertTrue(sut.isSparkFeeFailed.value)

        val committed = sut.confirmSavingsSwipe(
            channels = listOf(CHANNEL_A),
            withdrawSpark = false,
            shownSparkSats = 0uL,
            shownFeeSats = null,
        )

        assertTrue(committed)
        finishTransfer()
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
        verify(sparkRepo, never()).withdrawAll(any(), any())
    }

    @Test
    fun `a quote that fails after a refused swipe also drops the transfer to the channels`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        // Spark's balance changed while the user swiped, and pricing it again fails.
        sparkState.value = SparkState(balanceSats = NEW_SPARK_SATS)
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.failure(Exception("offline")))
        assertFalse(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        sut.loadSparkWithdrawFee(NEW_SPARK_SATS)
        advanceUntilIdle()

        assertTrue(sut.isSparkFeeFailed.value)
        assertNull(sut.sparkWithdrawFeeSats.value)
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), false, 0uL, null))
        finishTransfer()
        verify(sparkRepo, never()).withdrawAll(any(), any())
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
    }

    @Test
    fun `a retried quote clears the failure`() = test {
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS))
            .thenReturn(Result.failure(Exception("offline")), Result.success(SPARK_FEE))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertTrue(sut.isSparkFeeFailed.value)

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertFalse(sut.isSparkFeeFailed.value)
        assertEquals(SPARK_FEE, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a too small spark balance is not a failed quote`() = test {
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS))
            .thenReturn(Result.failure(SparkError.WithdrawalTooSmall()))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertTrue(sut.isSparkWithdrawTooSmall.value)
        assertFalse(sut.isSparkFeeFailed.value)
    }

    @Test
    fun `the swipe resets when nothing is left to move`() = test {
        val committed = sut.confirmSavingsSwipe(
            channels = emptyList(),
            withdrawSpark = false,
            shownSparkSats = 0uL,
            shownFeeSats = null,
        )

        assertFalse(committed)
    }

    @Test
    fun `the swipe withdraws spark at the fee it confirmed when spark is priced again before the withdrawal`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(
            sut.confirmSavingsSwipe(
                channels = emptyList(),
                withdrawSpark = true,
                shownSparkSats = SPARK_SATS,
                shownFeeSats = SPARK_FEE,
            )
        )
        repriceSpark()

        finishTransfer()

        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
    }

    /** A receive lands during the transition, so the confirm screen prices Spark's new balance. */
    private suspend fun repriceSpark() {
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(NEW_SPARK_FEE))
        sparkState.value = SparkState(balanceSats = NEW_SPARK_SATS)
        sut.loadSparkWithdrawFee(NEW_SPARK_SATS)
    }

    @Test
    fun `transfer to savings with only channels leaves spark untouched`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_B), withdrawSpark = false)

        finishTransfer()
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        verify(sparkRepo, never()).withdrawAll(any(), any())
        verify(lightningRepo).closeChannel(CHANNEL_B, false, null)
        verify(lightningRepo, never()).closeChannel(CHANNEL_A, false, null)
    }

    @Test
    fun `a failed spark withdrawal is reported while the selected channels still close`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A), withdrawSpark = true)

        finishTransfer()
        assertEquals(SavingsProgressState.SPARK_FAILED_PARTIAL, sut.savingsProgress.value)

        assertTrue(sut.isSparkWithdrawFailed.value)
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)

        sut.onSavingsResultShown()
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.success(Unit))
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        assertFalse(sut.isSparkWithdrawFailed.value)
    }

    @Test
    fun `transfer to savings with channels and spark moves both`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A, CHANNEL_B), withdrawSpark = true)

        finishTransfer()
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
        verify(lightningRepo).closeChannel(CHANNEL_B, false, null)
    }

    @Test
    fun `spark is not withdrawn at a fee the user was never shown`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }
            .thenReturn(Result.failure(SparkError.WithdrawalTooSmall()))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertTrue(sut.isSparkWithdrawTooSmall.value)
        assertFalse(sut.isSparkFeePricing.value)

        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        finishTransfer()

        assertTrue(sut.isSparkWithdrawFailed.value)
        verify(sparkRepo, never()).withdrawAll(any(), any())
    }

    @Test
    fun `loadSparkWithdrawFee prices spark's withdrawal once per balance`() = test {
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.success(SPARK_FEE))

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE, sut.sparkWithdrawFeeSats.value)
        verify(sparkRepo, times(1)).estimateWithdrawAllFeeSats(CLAIM_ADDRESS)
    }

    @Test
    fun `loadSparkWithdrawFee gives up on an estimate that never returns`() = test {
        var calls = 0
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).doSuspendableAnswer {
            if (calls++ == 0) awaitCancellation()
            Result.success(SPARK_FEE)
        }

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceTimeBy(16.seconds)
        runCurrent()

        assertNull(sut.sparkWithdrawFeeSats.value)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertEquals(SPARK_FEE, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a new transfer to savings withdraws spark to a fresh address`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        // The wallet is wiped and another restored in the same process, so the first address is no longer its own.
        whenever { lightningRepo.newAddress() }.thenReturn(Result.success("bcrt1qrestored"))

        sut.beginSavingsTransfer()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        finishTransfer()

        verify(sparkRepo).withdrawAll(eq("bcrt1qrestored"), any())
        verify(sparkRepo, never()).withdrawAll(eq(CLAIM_ADDRESS), any())
    }

    @Test
    fun `a new transfer to savings prices spark's withdrawal again`() = test {
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.success(SPARK_FEE + 200uL))

        sut.beginSavingsTransfer()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE + 200uL, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a spark withdrawal refused for its fee is priced again`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(SparkError.WithdrawalFeeChanged()))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        finishTransfer()
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.success(SPARK_FEE + 200uL))

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE + 200uL, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a savings transfer runs and ends without its progress screen`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)

        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        assertEquals(SavingsProgressState.PROGRESS, sut.savingsProgress.value)
        finishTransfer()

        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        assertFalse(sut.confirmSavingsSwipe(listOf(CHANNEL_B), false, 0uL, null), "the result was not shown yet")
        sut.onSavingsResultShown()
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_B), false, 0uL, null))
    }

    @Test
    fun `no savings transfer is committed while one runs`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        val withdrawn = CompletableDeferred<Result<Unit>>()
        whenever { sparkRepo.withdrawAll(any(), any()) }.doSuspendableAnswer { withdrawn.await() }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        // The withdrawal doesn't return, however long it takes.
        advanceTimeBy(1.hours)

        assertFalse(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        assertFalse(sut.confirmSavingsSwipe(listOf(CHANNEL_B), false, 0uL, null))
        sut.onSavingsResultShown()
        assertEquals(SavingsProgressState.PROGRESS, sut.savingsProgress.value)
        withdrawn.complete(Result.success(Unit))
        finishTransfer()

        verify(sparkRepo, times(1)).withdrawAll(any(), any())
        verify(lightningRepo, times(1)).closeChannel(CHANNEL_A, false, null)
        verify(lightningRepo, never()).closeChannel(CHANNEL_B, false, null)
    }

    @Test
    fun `an ended savings transfer keeps its result until it was shown`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        sut.loadSparkWithdrawFee(SPARK_SATS)

        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true, confirmedSparkFeeSats = SPARK_FEE)
        finishTransfer()
        assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value)
        sut.onSavingsResultShown()
        assertNull(sut.savingsProgress.value)

        sut.onTransferToSavingsConfirm(listOf(CHANNEL_A), withdrawSpark = true, confirmedSparkFeeSats = SPARK_FEE)
        finishTransfer()
        assertEquals(SavingsProgressState.SPARK_FAILED_PARTIAL, sut.savingsProgress.value)
    }

    @Test
    fun `channels that fail to close interrupt the savings transfer and are retried`() = test {
        whenever(clock.now()).thenReturn(Clock.System.now())
        whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }
            .thenReturn(Result.failure(AppError(PAY_ERROR)), Result.success(Unit))

        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), false, 0uL, null))
        finishTransfer()

        assertEquals(SavingsProgressState.INTERRUPTED, sut.savingsProgress.value)
        verify(lightningRepo, times(2)).closeChannel(CHANNEL_A, false, null)
        sut.onSavingsResultShown()
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_B), false, 0uL, null))
    }

    @Test
    fun `a refused savings swipe starts no transfer`() = test {
        assertFalse(sut.confirmSavingsSwipe(emptyList(), true, SPARK_SATS, SPARK_FEE))

        assertNull(sut.savingsProgress.value)
    }

    @Test
    fun `an exception ends the savings transfer with a failure`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever(clock.now()).thenReturn(Clock.System.now())
        whenever { sparkRepo.withdrawAll(any(), any()) }.doSuspendableAnswer { throw AppError(PAY_ERROR) }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        finishTransfer()
        assertEquals(SavingsProgressState.SPARK_FAILED_PARTIAL, sut.savingsProgress.value)
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
        sut.onSavingsResultShown()

        var closes = 0
        whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            if (closes++ == 0) throw AppError(PAY_ERROR)
            Result.success(Unit)
        }
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_B), false, 0uL, null))
        finishTransfer()
        assertEquals(SavingsProgressState.INTERRUPTED, sut.savingsProgress.value)
        assertEquals(2, closes, "the close was not retried")
    }

    @Test
    fun `a close that could not be recorded still counts as closed`() = test {
        whenever {
            transferRepo.createTransfer(
                type = any(),
                amountSats = any(),
                channelId = anyOrNull(),
                fundingTxId = anyOrNull(),
                lspOrderId = anyOrNull(),
                claimableAtHeight = anyOrNull(),
                txTotalSats = anyOrNull(),
                preTransferOnchainSats = anyOrNull(),
            )
        }.doSuspendableAnswer { throw AppError(PAY_ERROR) }

        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), false, 0uL, null))
        finishTransfer()

        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        verify(lightningRepo, times(1)).closeChannel(CHANNEL_A, false, null)
    }

    @Test
    fun `a failed savings transfer says so in a toast only while its progress is closed`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts.add(it) } }

        listOf(true, false).forEach { isOpen ->
            sut.loadSparkWithdrawFee(SPARK_SATS)
            assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
            sut.onSavingsProgressOpen(isOpen)
            finishTransfer()
            assertEquals(if (isOpen) 0 else 1, toasts.size)
            assertEquals(SavingsProgressState.SPARK_FAILED_PARTIAL, sut.savingsProgress.value)
            sut.onSavingsResultShown()
        }

        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        collecting.cancel()
    }

    @Test
    fun `interrupted closes and spark's failure are told in one toast`() = test {
        whenever(clock.now()).thenReturn(Clock.System.now())
        whenever(context.getString(R.string.lightning__savings_interrupted__text))
            .thenReturn("<accent>retried</accent>")
        whenever(context.getString(R.string.lightning__savings_spark_failed)).thenReturn("spark stays")
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts.add(it) } }

        listOf(true, false).forEach { isOpen ->
            whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }
                .thenReturn(Result.failure(AppError(PAY_ERROR)), Result.success(Unit))
            sut.loadSparkWithdrawFee(SPARK_SATS)
            assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
            sut.onSavingsProgressOpen(isOpen)
            finishTransfer()
            assertEquals(SavingsProgressState.INTERRUPTED, sut.savingsProgress.value)
            sut.onSavingsResultShown()
        }

        assertEquals(listOf<String?>("spark stays", "retried spark stays"), toasts.map { it.description })
        collecting.cancel()
    }

    @Test
    fun `a failure whose progress was left before showing it is told once in a toast`() = test {
        whenever(clock.now()).thenReturn(Clock.System.now())
        whenever(context.getString(R.string.lightning__savings_interrupted__text)).thenReturn("retried")
        whenever(context.getString(R.string.lightning__savings_spark_failed)).thenReturn("spark stays")
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }
            .thenReturn(Result.failure(AppError(PAY_ERROR)), Result.success(Unit))
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(listOf(CHANNEL_A), true, SPARK_SATS, SPARK_FEE))
        sut.onSavingsProgressOpen(true)
        finishTransfer()

        // The screen is left in the frame the transfer ended, so it didn't take the result.
        sut.onSavingsProgressOpen(false)
        sut.onSavingsProgressOpen(false)
        runCurrent()

        assertEquals(listOf<String?>("spark stays", "retried"), toasts.map { it.description })
        assertEquals(SavingsProgressState.INTERRUPTED, sut.savingsProgress.value)
        sut.onSavingsProgressOpen(true)
        sut.onSavingsResultShown()
        sut.onSavingsProgressOpen(false)
        runCurrent()
        assertEquals(2, toasts.size, "a shown result was told again")
        collecting.cancel()
    }

    /** Past the time progress still shows after the closes. */
    private fun TestScope.finishTransfer() {
        advanceTimeBy(6.seconds)
        runCurrent()
    }

    private companion object {
        val CHANNEL_A = createChannelDetails().copy(channelId = "channel_a")
        val CHANNEL_B = createChannelDetails().copy(channelId = "channel_b")
        const val SPARK_SATS = 40_000uL
        const val NEW_SPARK_SATS = 52_000uL
        const val SPARK_FEE = 1_470uL
        const val NEW_SPARK_FEE = 1_620uL
        const val CLAIM_ADDRESS = "bcrt1qclaim"
        const val PAY_ERROR = "no route found"
    }
}
