package to.bitkit.viewmodels

import android.content.Context
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.SavingsProgressState
import to.bitkit.models.Toast
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TransferViewModelTest : BaseUnitTest() {
    private lateinit var sut: TransferViewModel

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private val sparkState = MutableStateFlow(SparkState())
    private val sparkRepo = mock<SparkRepo>()

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("")
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(SPARK_FEE))
        whenever { lightningRepo.newAddress() }.thenReturn(Result.success(CLAIM_ADDRESS))

        sut = TransferViewModel(
            context = context,
            lightningRepo = lightningRepo,
            sparkRepo = sparkRepo,
        )
        sut.sharesNodeChain = { true }
    }

    @Test
    fun `transfer to savings withdraws spark`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm()

        finishTransfer()
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
    }

    @Test
    fun `spark is not withdrawn to a savings address on another chain`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        // A regtest Savings wallet reads its own chain unless the node is pointed at Spark's.
        sut.sharesNodeChain = { false }
        sut.onTransferToSavingsConfirm()

        finishTransfer()

        verify(sparkRepo, never()).withdrawAll(any(), any())
        val message = "the withdrawal was skipped without telling the user"
        assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value, message)
    }

    @Test
    fun `the swipe resets when spark's balance is priced again before it commits`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        // A receive lands between the swipe and its commit, so the confirm screen prices the new balance.
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(NEW_SPARK_FEE))
        sparkState.value = SparkState(balanceSats = NEW_SPARK_SATS)
        sut.loadSparkWithdrawFee(NEW_SPARK_SATS)

        val committed = sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE)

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

        val committed = sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE)

        assertFalse(committed)
        finishTransfer()
        verify(sparkRepo, never()).withdrawAll(any(), any())
    }

    @Test
    fun `the swipe commits spark's withdrawal at the fee shown`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)

        val committed = sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE)

        assertTrue(committed)
        finishTransfer()
        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
    }

    @Test
    fun `the swipe resets when nothing is left to move`() = test {
        val committed = sut.confirmSavingsSwipe(0uL, null)

        assertFalse(committed)
    }

    @Test
    fun `the swipe withdraws spark at the fee it confirmed when spark is priced again before the withdrawal`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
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
    fun `spark is not withdrawn at a fee the user was never shown`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }
            .thenReturn(Result.failure(SparkError.WithdrawalTooSmall()))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertTrue(sut.isSparkWithdrawTooSmall.value)
        assertFalse(sut.isSparkFeePricing.value)

        sut.onTransferToSavingsConfirm()
        finishTransfer()

        assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value)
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
        sut.onTransferToSavingsConfirm()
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
        sut.onTransferToSavingsConfirm()
        finishTransfer()
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.success(SPARK_FEE + 200uL))

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE + 200uL, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a savings transfer runs and ends without its progress screen`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        stubSlowWithdrawal(Result.success(Unit))
        sut.loadSparkWithdrawFee(SPARK_SATS)

        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
        assertEquals(SavingsProgressState.PROGRESS, sut.savingsProgress.value)
        finishTransfer()

        verify(sparkRepo).withdrawAll(CLAIM_ADDRESS, SPARK_FEE)
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
        assertFalse(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE), "the result was not shown yet")
        sut.onSavingsResultShown()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
    }

    @Test
    fun `no savings transfer is committed while one runs`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        val withdrawn = CompletableDeferred<Result<Unit>>()
        whenever { sparkRepo.withdrawAll(any(), any()) }.doSuspendableAnswer { withdrawn.await() }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
        // The withdrawal doesn't return, however long it takes.
        advanceTimeBy(1.hours)

        assertFalse(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
        sut.onSavingsResultShown()
        assertEquals(SavingsProgressState.PROGRESS, sut.savingsProgress.value)
        withdrawn.complete(Result.success(Unit))
        finishTransfer()

        verify(sparkRepo, times(1)).withdrawAll(any(), any())
    }

    @Test
    fun `a failed withdrawal keeps its result until it was shown, and can be repeated`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.onTransferToSavingsConfirm())
        finishTransfer()
        assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value)
        sut.onSavingsResultShown()
        assertNull(sut.savingsProgress.value)

        whenever { sparkRepo.withdrawAll(any(), any()) }.thenReturn(Result.success(Unit))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
        finishTransfer()
        assertEquals(SavingsProgressState.SUCCESS, sut.savingsProgress.value)
    }

    @Test
    fun `an exception ends the savings transfer with a failure`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any()) }.doSuspendableAnswer { throw AppError(PAY_ERROR) }
        sut.loadSparkWithdrawFee(SPARK_SATS)

        assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
        finishTransfer()

        assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value)
    }

    @Test
    fun `a quote that failed can be asked again`() = test {
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS))
            .thenReturn(Result.failure(Exception("offline")), Result.success(SPARK_FEE))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        assertNull(sut.sparkWithdrawFeeSats.value)
        assertFalse(sut.isSparkWithdrawTooSmall.value)

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `a refused savings swipe starts no transfer`() = test {
        assertFalse(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))

        assertNull(sut.savingsProgress.value)
    }

    @Test
    fun `a failed savings transfer says so in a toast only while its progress is closed`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        stubSlowWithdrawal(Result.failure(AppError(PAY_ERROR)))
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts.add(it) } }

        listOf(true, false).forEach { isOpen ->
            sut.loadSparkWithdrawFee(SPARK_SATS)
            assertTrue(sut.confirmSavingsSwipe(SPARK_SATS, SPARK_FEE))
            sut.onSavingsProgressOpen(isOpen)
            finishTransfer()
            assertEquals(if (isOpen) 0 else 1, toasts.size)
            assertEquals(SavingsProgressState.SPARK_FAILED, sut.savingsProgress.value)
            sut.onSavingsResultShown()
        }

        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        collecting.cancel()
    }

    /** Spark takes a second, so the test can look at a transfer that runs. */
    private fun stubSlowWithdrawal(result: Result<Unit>) {
        whenever { sparkRepo.withdrawAll(any(), any()) }.doSuspendableAnswer {
            delay(1.seconds)
            result
        }
    }

    private fun TestScope.finishTransfer() {
        advanceTimeBy(6.seconds)
        runCurrent()
    }

    private companion object {
        const val SPARK_SATS = 40_000uL
        const val NEW_SPARK_SATS = 52_000uL
        const val SPARK_FEE = 1_470uL
        const val NEW_SPARK_FEE = 1_620uL
        const val CLAIM_ADDRESS = "bcrt1qclaim"
        const val PAY_ERROR = "no route found"
    }
}
