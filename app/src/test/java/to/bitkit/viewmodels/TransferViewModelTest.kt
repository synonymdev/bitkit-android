package to.bitkit.viewmodels

import android.content.Context
import app.cash.turbine.test
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.createChannelDetails
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.GivenAddressFixture
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class TransferViewModelTest : BaseUnitTest() {
    private lateinit var sut: TransferViewModel

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private var isSameWallet = true
    private val transferRepo = mock<TransferRepo>()
    private val clock = mock<Clock>()
    private val sparkState = MutableStateFlow(SparkState())
    private val sparkRepo = mock<SparkRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("")
        doReturn({ isSameWallet }).whenever(lightningRepo).walletCheck()
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.thenReturn(Result.success(Unit))
        whenever { sparkRepo.estimateWithdrawAllFeeSats(any()) }.thenReturn(Result.success(SPARK_FEE))
        whenever { addressReservationRepo.nextSavingsAddress() }.thenReturn(Result.success(CLAIM_ADDRESS))
        whenever { lightningRepo.closeChannel(any(), any(), anyOrNull()) }.thenReturn(Result.success(Unit))

        sut = createSut()
    }

    private fun createSut(
        reservations: PrivatePaykitAddressReservationRepo = addressReservationRepo,
    ) = TransferViewModel(
        context = context,
        lightningRepo = lightningRepo,
        transferRepo = transferRepo,
        clock = clock,
        sparkRepo = sparkRepo,
        walletRepo = walletRepo,
        addressReservationRepo = reservations,
    ).apply { sharesNodeChain = { true } }

    @Test
    fun `savings selection moves everything by default`() {
        val selection = SavingsSelection()

        assertTrue(selection.isAll)
        assertEquals(listOf(CHANNEL_A, CHANNEL_B), selection.channels(listOf(CHANNEL_A, CHANNEL_B)))
        assertTrue(selection.withdrawsSpark(SPARK_SATS))
        assertFalse(selection.withdrawsSpark(0uL))
    }

    @Test
    fun `savings selection leaves a spark balance too small to move, so the channels still move`() {
        val selection = SavingsSelection()

        assertFalse(selection.withdrawsSpark(SPARK_SATS, isSparkTooSmall = true))
        assertEquals(listOf(CHANNEL_A), selection.channels(listOf(CHANNEL_A)))
    }

    @Test
    fun `savings selection moves only the picked channels and spark`() {
        val channelsOnly = SavingsSelection(channelIds = persistentSetOf(CHANNEL_B.channelId), includesSpark = false)
        val sparkOnly = SavingsSelection(channelIds = persistentSetOf(), includesSpark = true)

        assertFalse(channelsOnly.isAll)
        assertEquals(listOf(CHANNEL_B), channelsOnly.channels(listOf(CHANNEL_A, CHANNEL_B)))
        assertFalse(channelsOnly.withdrawsSpark(SPARK_SATS))
        assertFalse(sparkOnly.isAll)
        assertTrue(sparkOnly.channels(listOf(CHANNEL_A, CHANNEL_B)).isEmpty())
        assertTrue(sparkOnly.withdrawsSpark(SPARK_SATS))
    }

    @Test
    fun `entering transfer to savings drops a pick left from an abandoned visit`() {
        sut.setSavingsSelection(SavingsSelection(channelIds = persistentSetOf("closed-since"), includesSpark = false))

        sut.beginSavingsTransfer()

        assertEquals(SavingsSelection(), sut.savingsSelection.value)
    }

    @Test
    fun `transfer to savings with only spark withdraws spark and closes no channel`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)

        assertFalse(sut.hasChannelsToClose())
        assertTrue(sut.closeSelectedChannels().isEmpty())
        verify(sparkRepo).withdrawAll(eq(CLAIM_ADDRESS), eq(SPARK_FEE), any())
        verify(lightningRepo, never()).awaitPeerConnected(any())
        verify(lightningRepo, never()).closeChannel(any(), any(), anyOrNull())
    }

    @Test
    fun `spark is not withdrawn to a savings address on another chain`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        // A regtest Savings wallet reads its own chain unless the node is pointed at Spark's.
        sut.sharesNodeChain = { false }

        sut.closeSelectedChannels()

        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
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
        sut.closeSelectedChannels()
        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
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
        sut.closeSelectedChannels()
        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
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
        sut.closeSelectedChannels()
        verify(sparkRepo).withdrawAll(eq(CLAIM_ADDRESS), eq(SPARK_FEE), any())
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

        sut.closeSelectedChannels()

        verify(sparkRepo).withdrawAll(eq(CLAIM_ADDRESS), eq(SPARK_FEE), any())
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

        assertTrue(sut.closeSelectedChannels().isEmpty())
        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
        verify(lightningRepo).closeChannel(CHANNEL_B, false, null)
        verify(lightningRepo, never()).closeChannel(CHANNEL_A, false, null)
    }

    @Test
    fun `a failed spark withdrawal is reported while the selected channels still close`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.thenReturn(Result.failure(AppError(PAY_ERROR)))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A), withdrawSpark = true)

        assertTrue(sut.closeSelectedChannels().isEmpty())

        assertTrue(sut.isSparkWithdrawFailed.value)
        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)

        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        assertFalse(sut.isSparkWithdrawFailed.value)
    }

    @Test
    fun `a transfer confirmed before a wipe moves nothing of the next wallet's spark balance`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)

        isSameWallet = false
        sut.closeSelectedChannels()

        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
    }

    @Test
    fun `a transfer confirmed after a wipe withdraws for itself, however the wiped wallet's ends`() = test {
        for (ended in listOf(Result.success(Unit), Result.failure(AppError(PAY_ERROR)))) {
            var isWiped = false
            doReturn({ !isWiped }, { true }).whenever(lightningRepo).walletCheck()
            clearInvocations(sparkRepo, walletRepo)
            val withdrawals = List(2) { CompletableDeferred<Result<Unit>>() }
            val calls = ArrayDeque(withdrawals)
            doSuspendableAnswer {
                it.getArgument<suspend () -> Unit>(2)()
                calls.removeFirst().await()
            }.whenever(sparkRepo).withdrawAll(any(), any(), any())
            sparkState.value = SparkState(balanceSats = SPARK_SATS)
            sut = createSut()
            sut.loadSparkWithdrawFee(SPARK_SATS)
            advanceUntilIdle()
            sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
            val left = launch { sut.closeSelectedChannels() }
            runCurrent()
            left.cancel()

            isWiped = true
            sut.beginSavingsTransfer()
            sut.loadSparkWithdrawFee(SPARK_SATS)
            advanceUntilIdle()
            sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
            val next = launch { sut.closeSelectedChannels() }
            runCurrent()
            verify(sparkRepo, times(2)).withdrawAll(any(), any(), any())
            withdrawals.first().complete(ended)
            runCurrent()

            verify(walletRepo, never()).endSparkMove()
            assertFalse(next.isCompleted, "Ended: $ended")
            assertFalse(sut.isSparkWithdrawFailed.value, "Ended: $ended")
            withdrawals.last().complete(Result.failure(AppError(PAY_ERROR)))
            next.join()
            verify(walletRepo).endSparkMove()
            assertTrue(sut.isSparkWithdrawFailed.value, "Ended: $ended")
        }
    }

    @Test
    fun `the balance forgets spark's part as a withdrawal is sent and once it ended, however it ended`() = test {
        var result = Result.success(Unit)
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.doSuspendableAnswer {
            // Its quote can stay unanswered, and until then no money moves.
            verify(walletRepo, never()).beginSparkMove()
            it.getArgument<suspend () -> Unit>(2)()
            verify(walletRepo).beginSparkMove()
            verify(walletRepo, never()).endSparkMove()
            result
        }
        for (ended in listOf(Result.success(Unit), Result.failure(AppError(PAY_ERROR)))) {
            clearInvocations(walletRepo)
            result = ended
            sparkState.value = SparkState(balanceSats = SPARK_SATS)
            sut.beginSavingsTransfer()
            sut.loadSparkWithdrawFee(SPARK_SATS)
            advanceUntilIdle()
            sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
            sut.closeSelectedChannels()

            verify(walletRepo).endSparkMove()
            assertEquals(ended.isFailure, sut.isSparkWithdrawFailed.value)
        }
    }

    @Test
    fun `transfer to savings with channels and spark moves both`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A, CHANNEL_B), withdrawSpark = true)

        assertTrue(sut.closeSelectedChannels().isEmpty())
        verify(sparkRepo).withdrawAll(eq(CLAIM_ADDRESS), eq(SPARK_FEE), any())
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
        sut.closeSelectedChannels()

        assertTrue(sut.isSparkWithdrawFailed.value)
        verify(sparkRepo, never()).withdrawAll(any(), any(), any())
    }

    @Test
    fun `spark is withdrawn once per confirmed transfer`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        sut.loadSparkWithdrawFee(SPARK_SATS)
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)

        sut.closeSelectedChannels()
        sut.closeSelectedChannels()

        verify(sparkRepo, times(1)).withdrawAll(eq(CLAIM_ADDRESS), eq(SPARK_FEE), any())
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
        whenever { addressReservationRepo.nextSavingsAddress() }.thenReturn(Result.success("bcrt1qrestored"))

        sut.beginSavingsTransfer()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        sut.closeSelectedChannels()

        verify(sparkRepo).withdrawAll(eq("bcrt1qrestored"), any(), any())
        verify(sparkRepo, never()).withdrawAll(eq(CLAIM_ADDRESS), any(), any())
    }

    @Test
    fun `spark's withdrawal never goes to an address a contact holds`() = test {
        val given = GivenAddressFixture(testDispatcher, lightningRepo).apply { stubLightningRepo() }
        val sut = createSut(given.reservations)
        whenever(sparkRepo.estimateWithdrawAllFeeSats(any())).thenReturn(Result.success(SPARK_FEE))
        sparkState.value = SparkState(balanceSats = SPARK_SATS)

        sut.beginSavingsTransfer()
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        sut.closeSelectedChannels()

        verify(sparkRepo).withdrawAll(eq(GivenAddressFixture.PAST_GIVEN), any(), any())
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
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }
            .thenReturn(Result.failure(SparkError.WithdrawalFeeChanged()))
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = emptyList(), withdrawSpark = true)
        sut.closeSelectedChannels()
        // Nothing was sent.
        verify(walletRepo, never()).beginSparkMove()
        verify(walletRepo, never()).endSparkMove()
        whenever(sparkRepo.estimateWithdrawAllFeeSats(CLAIM_ADDRESS)).thenReturn(Result.success(SPARK_FEE + 200uL))

        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()

        assertEquals(SPARK_FEE + 200uL, sut.sparkWithdrawFeeSats.value)
    }

    @Test
    fun `leaving progress during spark's withdrawal still closes the selected channels`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        val withdrawn = CompletableDeferred<Result<Unit>>()
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.doSuspendableAnswer { withdrawn.await() }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A), withdrawSpark = true)
        val progress = launch { sut.closeSelectedChannels() }
        runCurrent()

        progress.cancel()
        withdrawn.complete(Result.success(Unit))
        advanceUntilIdle()

        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
    }

    @Test
    fun `a new savings transfer leaves an earlier one's channels to close`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        val withdrawn = CompletableDeferred<Result<Unit>>()
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.doSuspendableAnswer { withdrawn.await() }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A), withdrawSpark = true)
        val first = launch { sut.closeSelectedChannels() }
        runCurrent()
        first.cancel()

        // A second transfer is confirmed while the first still waits on Spark's withdrawal.
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_B), withdrawSpark = false)
        sut.closeSelectedChannels()
        withdrawn.complete(Result.success(Unit))
        advanceUntilIdle()

        verify(lightningRepo).closeChannel(CHANNEL_A, false, null)
        verify(lightningRepo, times(1)).closeChannel(CHANNEL_B, false, null)
    }

    @Test
    fun `a second savings confirm never sends spark's withdrawal again`() = test {
        sparkState.value = SparkState(balanceSats = SPARK_SATS)
        val withdrawn = CompletableDeferred<Result<Unit>>()
        whenever { sparkRepo.withdrawAll(any(), any(), any()) }.doSuspendableAnswer { withdrawn.await() }
        sut.loadSparkWithdrawFee(SPARK_SATS)
        advanceUntilIdle()
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_A), withdrawSpark = true)
        val first = launch { sut.closeSelectedChannels() }
        runCurrent()
        first.cancel()

        // The transfer is confirmed again while its withdrawal is still going out.
        sut.onTransferToSavingsConfirm(channels = listOf(CHANNEL_B), withdrawSpark = true)
        val second = launch { sut.closeSelectedChannels() }
        runCurrent()
        withdrawn.complete(Result.success(Unit))
        advanceUntilIdle()
        second.join()

        verify(sparkRepo, times(1)).withdrawAll(any(), any(), any())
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
