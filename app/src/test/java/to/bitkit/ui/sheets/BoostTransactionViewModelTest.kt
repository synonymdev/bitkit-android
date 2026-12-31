package to.bitkit.ui.sheets

import android.content.Context
import app.cash.turbine.test
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtInfoOnchain
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.ext.create
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.BlocktankState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainPaymentFollowers
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.RbfBoostRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.ui.screens.wallets.activity.shouldEnableBoostButton
import to.bitkit.ui.sheets.BoostTransactionViewModel.Companion.MAX_FEE_RATE
import to.bitkit.usecases.OnchainPaymentStateChanged
import to.bitkit.usecases.RaiseOnchainFeeUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.RbfReplacementNotListed
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class BoostTransactionViewModelTest : BaseUnitTest() {
    private val onchainStarter = idleOnchainStarter()
    private lateinit var sut: BoostTransactionViewModel
    private lateinit var rbfBoostRepo: RbfBoostRepo
    private val connectionRecovery = connectionRecoveryFixture(mock<SettingsStore>())

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val followers = mock<OnchainPaymentFollowers>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val raiseFee = mock<RaiseOnchainFeeUseCase>()
    private val settings = MutableStateFlow(SettingsData())
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }

    private val onchain = mock<IBtInfoOnchain>()
    private val mockBtInfo = mock<IBtInfo>()
    private val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
    private val blocktankState = MutableStateFlow(BlocktankState(info = mockBtInfo))

    // Test data
    private val mockTxId = "test_txid_123"
    private val newTxId = "new_txid_456"
    private val address = "bc1rt1test123"
    private val feeRate = 10UL
    private val totalFee = 1000UL
    private val testValue = 50000UL

    private val onchainActivity = OnchainActivity.create(
        walletId = "wallet0",
        id = "test_id",
        txType = PaymentType.SENT,
        txId = mockTxId,
        value = testValue,
        fee = 500UL,
        address = address,
        timestamp = 1234567890UL,
        feeRate = 10UL,
    )

    private val activitySent = Activity.Onchain(onchainActivity)

    private val time = TestTimeSource()
    private val made = mutableListOf<Made>()
    private var feeAt: (ULong) -> ULong? = { totalFee }
    private var amountAt: (ULong) -> ULong = { testValue }
    private var refusal: (ULong) -> Throwable? = { null }
    private var beforePrepared: suspend () -> Unit = {}
    private var whenFreed: suspend () -> Unit = {}

    private val fastFeeTime = "±10 minutes"
    private val normalFeeTime = "±20 minutes"
    private val slowFeeTime = "±1 hour"
    private val minFeeTime = "+2 hours"

    @Before
    fun setUp() = runBlocking {
        whenever(context.getString(R.string.fee__fast__duration)).thenReturn(fastFeeTime)
        whenever(context.getString(R.string.fee__normal__duration)).thenReturn(normalFeeTime)
        whenever(context.getString(R.string.fee__slow__duration)).thenReturn(slowFeeTime)
        whenever(context.getString(R.string.fee__minimum__duration)).thenReturn(minFeeTime)
        whenever(onchain.feeRates).thenReturn(feeRates)
        whenever(mockBtInfo.onchain).thenReturn(onchain)
        whenever(blocktankRepo.blocktankState).thenReturn(blocktankState)
        whenever(lightningRepo.prepareBoost(any(), any(), any())).doSuspendableAnswer {
            val rate = it.getArgument<Long>(1).toULong()
            beforePrepared()
            refusal(rate)?.let { error -> Result.failure(error) } ?: Result.success(Made(rate).send)
        }

        rbfBoostRepo = RbfBoostRepo(
            dispatcher = testDispatcher,
            lightningRepo = lightningRepo,
            activityRepo = activityRepo,
            connectionRecovery = connectionRecovery,
            timeSource = TimeSource.Monotonic,
            onchainStarter = onchainStarter,
            followers = followers,
            preActivityMetadataRepo = preActivityMetadataRepo,
        )
        sut = createViewModel()
    }

    /** A transaction the wallet prepared at [rate]. */
    private inner class Made(val rate: ULong) {
        var isReleased = false
        var broadcasts = 0
        val send = PreparedOnchainSend(
            OnchainPreparedReceipt(newTxId, emptyList(), "", amountSats = amountAt(rate), miningFeeSats = feeAt(rate)),
            discard = { isReleased = true },
            awaitFreed = { whenFreed() },
        ) { beforeDispatch ->
            beforeDispatch()
            broadcasts++
            OnchainSendOutcome.Accepted(newTxId)
        }

        init {
            made += this
        }
    }

    private fun createViewModel() = BoostTransactionViewModel(
        context = context,
        lightningRepo = lightningRepo,
        activityRepo = activityRepo,
        blocktankRepo = blocktankRepo,
        rbfBoostRepo = rbfBoostRepo,
        onchainStarter = onchainStarter,
        timeSource = time,
        raiseFee = raiseFee,
        settingsStore = settingsStore,
    )

    @Test
    fun `initial ui state should have default values`() = runTest {
        sut.uiState.test {
            val initialState = awaitItem()
            assertEquals(0UL, initialState.totalFeeSats)
            assertEquals(0UL, initialState.feeRate)
            assertTrue(initialState.isDefaultMode)
            assertTrue(initialState.decreaseEnabled)
            assertTrue(initialState.increaseEnabled)
            assertFalse(initialState.boosting)
            assertFalse(initialState.loading)
        }
    }

    @Test
    fun `setupActivity should set loading state initially`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(feeRate))

        sut.uiState.test {
            awaitItem() // initial state
            sut.setupActivity(activitySent)

            val loadingState = awaitItem()
            assertTrue(loadingState.loading)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `setupActivity should call correct repository methods for sent transaction`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(feeRate))

        sut.setupActivity(activitySent)

        verify(lightningRepo).getFeeRateForSpeed(eq(TransactionSpeed.Fast), anyOrNull())
        verify(lightningRepo).prepareBoost(mockTxId, 12uL, isChild = false)
    }

    @Test
    fun `setupActivity should call CPFP method for received transaction`() = runTest {
        val receivedActivity = Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED))

        whenever(lightningRepo.calculateCpfpFeeRate(eq(mockTxId)))
            .thenReturn(Result.success(feeRate))

        sut.setupActivity(receivedActivity)

        verify(lightningRepo).calculateCpfpFeeRate(eq(mockTxId))
        verify(lightningRepo).prepareBoost(mockTxId, feeRate, isChild = true)
        verify(lightningRepo, never()).getFeeRateForSpeed(any(), anyOrNull())
    }

    @Test
    fun `onClickEdit should switch to custom mode`() = runTest {
        sut.uiState.test {
            awaitItem() // initial state
            sut.onClickEdit()

            val updatedState = awaitItem()
            assertFalse(updatedState.isDefaultMode)
        }
    }

    @Test
    fun `onConfirmBoost should handle null activity gracefully`() = runTest {
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
    }

    @Test
    fun `onChangeAmount should emit OnMaxFee when at maximum rate`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(MAX_FEE_RATE))

        sut.setupActivity(activitySent)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onChangeAmount(increase = true)
            assertEquals(BoostTransactionEffects.OnMaxFee, awaitItem())
        }
    }

    @Test
    fun `onChangeAmount should emit OnMinFee when at minimum rate`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(1UL)) // MIN_FEE_RATE

        sut.setupActivity(activitySent)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onChangeAmount(increase = false)
            assertEquals(BoostTransactionEffects.OnMinFee, awaitItem())
        }
    }

    @Test
    fun `setupActivity failure should emit OnBoostFailed`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.failure(Exception("error")))

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.setupActivity(activitySent)
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
    }

    @Test
    fun `a boost whose fee estimate fails reports the failure and shows no fee`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(feeRate))
        refusal = { Exception("no estimate") }

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.setupActivity(activitySent)
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
        assertEquals(0uL, sut.uiState.value.totalFeeSats)
    }

    @Test
    fun `successful CPFP boost should call correct repository methods`() = runTest {
        val receivedActivity = Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED))

        whenever(lightningRepo.calculateCpfpFeeRate(any())).thenReturn(Result.success(feeRate))
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Accepted(newTxId)))

        val newActivity = onchainActivity.copy(txType = PaymentType.SENT, txId = newTxId, isBoosted = true)

        whenever(activityRepo.findActivityByPaymentId(any(), any(), any(), any()))
            .thenReturn(Result.success(Activity.Onchain(newActivity)))

        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.success(Unit))

        sut.setupActivity(receivedActivity)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }

        verify(lightningRepo).sendBoost(any(), any(), any())
        verify(onchainStarter).afterOwnTransaction()
        verify(activityRepo).updateActivity(any(), any(), any())
        verify(activityRepo, never()).deleteActivity(any(), any())
    }

    @Test
    fun `RBF success waits for publication and never overwrites the original fee`() = runTest {
        prepareRbf()
        val published = CompletableDeferred<Unit>()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).doSuspendableAnswer {
            published.await()
            Result.success(Unit)
        }
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            sut.onConfirmBoost()
            assertTrue(sut.uiState.value.boosting)
            expectNoEvents()
            advanceTimeBy(RbfBoostRepo.PENDING_FEEDBACK_DELAY.inWholeMilliseconds - 1)
            assertFalse(sut.uiState.value.publicationSlow)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(sut.uiState.value.publicationSlow)
            assertTrue(sut.uiState.value.boosting)
            expectNoEvents()
            published.complete(Unit)
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            assertFalse(sut.uiState.value.boosting)
        }
        verify(lightningRepo, times(1)).sendBoost(eq(mockTxId), eq(made.single().send), any())
        assertEquals(12uL, made.single().rate)
        verify(activityRepo, never()).updateActivity(any(), any(), any())
    }

    @Test
    fun `RBF publication failure does not report success or broadcast again`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId))
            .thenReturn(Result.failure(IllegalStateException("not published")))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            expectNoEvents()
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
        verify(onchainStarter).requestSync(OnchainSyncReason.SENT)
        assertFalse(sut.uiState.value.boosting)
    }

    @Test
    fun `an RBF whose events are late is looked for once more and then left pending`() = runTest {
        prepareRbf()
        val late = Result.failure<Unit>(RbfReplacementNotListed())
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(late, late, late, Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            verify(onchainStarter, times(2)).afterOwnTransaction()

            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
        verify(onchainStarter, times(4)).afterOwnTransaction()
    }

    @Test
    fun `RBF whose outcome is not known is pending and is not published as boosted`() = runTest {
        prepareRbf()
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Unknown(newTxId)))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            expectNoEvents()
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
        verify(activityRepo, never()).publishRbfBoost(any(), any())
        assertFalse(sut.uiState.value.boosting)
    }

    @Test
    fun `confirming an RBF with an unknown outcome again asks the wallet and publishes only an accepted one`() =
        runTest {
            prepareRbf()
            val wallet = FakeOnchainSendWallet()
            whenever(lightningRepo.onchainSendWallet).thenReturn(wallet)
            whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
            whenever(lightningRepo.sendBoost(any(), any(), any()))
                .thenReturn(Result.success(OnchainSendOutcome.Unknown(newTxId)))
            sut.boostTransactionEffect.map { it.effect }.test {
                sut.onConfirmBoost()
                assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())

                // The wallet knows no more: still pending, nothing published, nothing sent again.
                sut.onConfirmBoost()
                assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
                assertEquals(listOf(listOf(newTxId)), wallet.statusReads)
                verify(activityRepo, never()).publishRbfBoost(any(), any())

                wallet.status = { OnchainBroadcastStatus.Accepted(newTxId, null) }
                sut.onConfirmBoost()
                assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            }
            verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
            verify(activityRepo).publishRbfBoost(mockTxId, newTxId)
        }

    @Test
    fun `refused RBF fails and publishes nothing`() = runTest {
        prepareRbf()
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Rejected(newTxId, "refused")))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
        verify(activityRepo, never()).publishRbfBoost(any(), any())
    }

    @Test
    fun `an accepted CPFP stays a success when what follows it fails`() = runTest {
        val receivedActivity = Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED))
        whenever(lightningRepo.calculateCpfpFeeRate(any())).thenReturn(Result.success(feeRate))
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Accepted(newTxId)))
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.failure(Exception("busy")))
        sut.setupActivity(receivedActivity)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
    }

    @Test
    fun `CPFP whose outcome is not known marks the parent and is pending`() = runTest {
        val receivedActivity = Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED))
        whenever(lightningRepo.calculateCpfpFeeRate(any())).thenReturn(Result.success(feeRate))
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Unknown(newTxId)))
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.success(Unit))
        sut.setupActivity(receivedActivity)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
        }
        verify(activityRepo).updateActivity(any(), any(), any())
    }

    @Test
    fun `refused CPFP fails and marks nothing`() = runTest {
        val receivedActivity = Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED))
        whenever(lightningRepo.calculateCpfpFeeRate(any())).thenReturn(Result.success(feeRate))
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Rejected(newTxId, "refused")))
        sut.setupActivity(receivedActivity)

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
        verify(activityRepo, never()).updateActivity(any(), any(), any())
    }

    @Test
    fun `reopening the original while broadcast is pending shares the same broadcast`() = runTest {
        prepareRbf()
        val broadcast = CompletableDeferred<Unit>()
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            broadcast.await()
            Result.success(OnchainSendOutcome.Accepted(newTxId))
        }
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            sut.setupActivity(activitySent)
            sut.onConfirmBoost()
            broadcast.complete(Unit)
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            expectNoEvents()
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
    }

    @Test
    fun `cancelled broadcast can be explicitly retried after reopening`() = runTest {
        prepareRbf()
        var attempts = 0
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            if (attempts++ == 0) throw CancellationException("node stopped before broadcast")
            Result.success(OnchainSendOutcome.Accepted(newTxId))
        }
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            expectNoEvents()
            assertEquals(1, attempts)
            sut.setupActivity(activitySent)
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
        assertEquals(2, attempts)
    }

    @Test
    fun `retry after publication failure reuses the broadcast replacement`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId))
            .thenReturn(Result.failure(IllegalStateException("storage failed")), Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            expectNoEvents()
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
        verify(activityRepo, times(2)).publishRbfBoost(mockTxId, newTxId)
    }

    @Test
    fun `publication retry retains the quote across detail ViewModels and shares in flight work`() = runTest {
        prepareRbf()
        sut.onClickEdit()
        sut.onChangeAmount(increase = true)
        advanceTimeBy(500)
        assertFalse(sut.uiState.value.isDefaultMode)
        val approvedRate = sut.uiState.value.feeRate
        val approvedFee = sut.uiState.value.totalFeeSats
        val retryPublication = CompletableDeferred<Unit>()
        var publications = 0
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).doSuspendableAnswer {
            if (++publications == 1) {
                Result.failure(IllegalStateException("sync failed"))
            } else {
                retryPublication.await()
                Result.success(Unit)
            }
        }

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            sut.clearActivity()
            whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(25uL))
            val reopened = createViewModel()
            reopened.setupActivity(activitySent)
            reopened.onClickEdit()
            reopened.onChangeAmount(increase = true)
            reopened.onClickUseSuggestedFee()
            assertEquals(approvedRate, reopened.uiState.value.feeRate)
            assertEquals(approvedFee, reopened.uiState.value.totalFeeSats)
            assertEquals(normalFeeTime, reopened.uiState.value.estimateTime)
            assertFalse(reopened.uiState.value.isDefaultMode)
            assertTrue(reopened.uiState.value.feeLocked)
            reopened.onConfirmBoost()
            reopened.clearActivity()

            val reattached = createViewModel()
            reattached.boostTransactionEffect.map { it.effect }.test {
                reattached.setupActivity(activitySent)
                reattached.onConfirmBoost()
                assertTrue(reattached.uiState.value.boosting)
                assertEquals(2, publications)
                retryPublication.complete(Unit)
                assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            }
            expectNoEvents()
        }
        verify(lightningRepo, times(1)).sendBoost(eq(mockTxId), eq(made.last().send), any())
        assertEquals(approvedRate, made.last().rate)
        verify(activityRepo, times(2)).publishRbfBoost(mockTxId, newTxId)
    }

    @Test
    fun `wallet change drains suspended RBF and discards the old attempt`() = runTest {
        prepareRbf()
        val broadcast = CompletableDeferred<String>()
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            Result.success(OnchainSendOutcome.Accepted(broadcast.await()))
        }

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertTrue(sut.uiState.value.feeLocked)
            connectionRecovery.withIdentityChange {}
            broadcast.complete(newTxId)
            runCurrent()
            expectNoEvents()
            sut.onConfirmBoost()
            verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
            verify(activityRepo, never()).publishRbfBoost(any(), any())
        }
        val reopened = createViewModel()
        reopened.setupActivity(activitySent)
        assertFalse(reopened.uiState.value.feeLocked)
    }

    @Test
    fun `RBF success publishes the replacement and rewrites no activity`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
        verify(activityRepo).publishRbfBoost(mockTxId, newTxId)
        verify(activityRepo, never()).updateActivity(any(), any(), any())
    }

    @Test
    fun `failed publication leaves the exact replacement available from activity detail`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId))
            .thenReturn(Result.failure(AppError(message = "storage unavailable")), Result.success(Unit))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            sut.clearActivity()
            val original = Activity.Onchain(onchainActivity.copy(doesExist = false))
            val replacement = Activity.Onchain(
                onchainActivity.copy(
                    id = "replacement",
                    txId = newTxId,
                    isBoosted = true,
                    confirmed = true,
                    boostTxIds = listOf(mockTxId),
                )
            )
            val otherConflict = Activity.Onchain(replacement.v1.copy(txId = "different-replacement"))
            for (item in listOf(original, replacement)) {
                val pending = rbfBoostRepo.observePending(item.v1).first()
                assertTrue(shouldEnableBoostButton(item, false, false, persistentMapOf(), pending))
            }
            assertFalse(rbfBoostRepo.observePending(otherConflict.v1).first())
            assertFalse(shouldEnableBoostButton(otherConflict, false, false, persistentMapOf(), false))
            assertTrue(shouldEnableBoostButton(otherConflict, false, false, persistentMapOf(), false, true))
            assertFalse(shouldEnableBoostButton(otherConflict, false, true, persistentMapOf(), false, true))

            val reopened = createViewModel()
            reopened.boostTransactionEffect.map { it.effect }.test {
                reopened.setupActivity(replacement)
                assertTrue(reopened.uiState.value.feeLocked)
                reopened.onConfirmBoost()
                assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            }
            // A pending click can race with publication before the list renders the linked row.
            val staleRow = replacement.copy(v1 = replacement.v1.copy(confirmed = false, isBoosted = false))
            val staleDetail = createViewModel()
            staleDetail.boostTransactionEffect.map { it.effect }.test {
                staleDetail.setupActivity(staleRow)
                assertTrue(staleDetail.uiState.value.feeLocked)
                staleDetail.onConfirmBoost()
                assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
            }
        }
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
        verify(activityRepo, times(2)).publishRbfBoost(mockTxId, newTxId)
    }

    @Test
    fun `a queued boost effect cannot navigate a dismissed or rebound sheet`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        sut.boostTransactionEffect.test {
            sut.onConfirmBoost()
            val event = awaitItem()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, event.effect)
            assertTrue(sut.canDeliver(event, activitySent))
            sut.clearActivity()
            assertFalse(sut.canDeliver(event, activitySent))
            sut.setupActivity(activitySent)
            assertFalse(sut.canDeliver(event, activitySent))
            expectNoEvents()
        }
    }

    @Test
    fun `wallet change cancels a pending publication`() = runTest {
        prepareRbf()
        val publishing = CompletableDeferred<Result<Unit>>()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).doSuspendableAnswer { publishing.await() }
        sut.boostTransactionEffect.test {
            sut.onConfirmBoost()
            verify(activityRepo).publishRbfBoost(mockTxId, newTxId)
            connectionRecovery.withIdentityChange {}
            publishing.complete(Result.success(Unit))
            runCurrent()
            expectNoEvents()
        }
        verify(activityRepo, times(1)).publishRbfBoost(any(), any())
        val reopened = createViewModel()
        reopened.setupActivity(activitySent)
        assertFalse(reopened.uiState.value.feeLocked)
    }

    @Test
    fun `failed RBF broadcast publishes nothing`() = runTest {
        prepareRbf()
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.failure(AppError(message = "broadcast rejected")))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
        verify(activityRepo, never()).publishRbfBoost(any(), any())
    }

    @Test
    fun `stale activity cannot authorize a fresh boost after it confirms`() = runTest {
        prepareRbf()
        whenever(activityRepo.getOnchainActivityByTxId(mockTxId, onchainActivity.walletId))
            .thenReturn(onchainActivity.copy(confirmed = true))
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }
        verify(lightningRepo, never()).sendBoost(any(), any(), any())
    }

    @Test
    fun `a late preparation cannot change the quote of an existing broadcast`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId))
            .thenReturn(Result.failure(IllegalStateException("sync failed")))
        val late = CompletableDeferred<Unit>()
        beforePrepared = { late.await() }
        val other = createViewModel()
        other.setupActivity(activitySent)
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostPending, awaitItem())
            expectNoEvents()
        }
        feeAt = { 2_000uL }
        late.complete(Unit)

        assertEquals(12uL, other.uiState.value.feeRate)
        assertEquals(totalFee, other.uiState.value.totalFeeSats)
        assertTrue(other.uiState.value.feeLocked)
        assertTrue(made.last().isReleased)
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
    }

    @Test
    fun `definite broadcast failure unlocks fee changes for a new attempt`() = runTest {
        prepareRbf()
        whenever(lightningRepo.sendBoost(any(), any(), any())).thenReturn(
            Result.failure(IllegalStateException("broadcast rejected")),
            Result.success(OnchainSendOutcome.Accepted(newTxId)),
        )
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        val firstRate = sut.uiState.value.feeRate
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
            assertFalse(sut.uiState.value.feeLocked)
            sut.onClickEdit()
            sut.onChangeAmount(increase = true)
            assertEquals(firstRate + 1uL, sut.uiState.value.feeRate)
            advanceTimeBy(500)
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostSuccess, awaitItem())
        }
        verify(lightningRepo).sendBoost(eq(mockTxId), eq(made.first { it.rate == firstRate }.send), any())
        verify(lightningRepo).sendBoost(eq(mockTxId), eq(made.first { it.rate == firstRate + 1uL }.send), any())
    }

    @Test
    fun `reopening without confirming again unlocks when the shared broadcast fails or cancels`() = runTest {
        for (cancelled in listOf(false, true)) {
            prepareRbf()
            val broadcast = CompletableDeferred<Result<OnchainSendOutcome>>()
            whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer { broadcast.await() }
            sut.boostTransactionEffect.map { it.effect }.test {
                sut.onConfirmBoost()
                sut.setupActivity(activitySent)
                assertTrue(sut.uiState.value.feeLocked)
                if (cancelled) {
                    broadcast.cancel()
                } else {
                    broadcast.complete(Result.failure(IllegalStateException("broadcast rejected")))
                }
                assertFalse(sut.uiState.value.feeLocked)
                assertFalse(sut.uiState.value.boosting)
                val previousRate = sut.uiState.value.feeRate
                sut.onClickEdit()
                sut.onChangeAmount(increase = true)
                assertEquals(previousRate + 1uL, sut.uiState.value.feeRate)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `RBF publication cancellation is not converted into boost failure or success`() = runTest {
        prepareRbf()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).doSuspendableAnswer {
            throw CancellationException("dismissed")
        }
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            expectNoEvents()
        }
        sut.setupActivity(activitySent.copy(v1 = onchainActivity.copy(txId = "next")))
        assertFalse(sut.uiState.value.boosting)
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
    }

    @Test
    fun `pending RBF keeps original ownership when another activity opens`() = runTest {
        prepareRbf()
        val published = CompletableDeferred<Unit>()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).doSuspendableAnswer {
            published.await()
            Result.success(Unit)
        }
        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            sut.setupActivity(Activity.Onchain(onchainActivity.copy(id = "other", txId = "other-tx")))
            assertFalse(sut.uiState.value.boosting)
            published.complete(Unit)
            expectNoEvents()
        }
        verify(activityRepo).publishRbfBoost(mockTxId, newTxId)
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
    }

    private suspend fun prepareRbf() {
        stubRbf()
        sut.setupActivity(activitySent)
    }

    private suspend fun stubRbf() {
        whenever(activityRepo.getOnchainActivityByTxId(mockTxId, onchainActivity.walletId))
            .thenReturn(onchainActivity)
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(feeRate))
        whenever(lightningRepo.sendBoost(any(), any(), any()))
            .thenReturn(Result.success(OnchainSendOutcome.Accepted(newTxId)))
    }

    // region the transaction whose fee is shown

    private val sheet get() = sut.uiState.value

    /** A sheet whose swipe really sends what it is given. */
    private suspend fun openSheet(activity: Activity.Onchain = activitySent, rate: ULong = feeRate) {
        whenever(context.getString(R.string.wallet__boost_fee_changed)).thenReturn("changed")
        whenever(context.getString(R.string.wallet__send_fee_error_max)).thenReturn("half")
        whenever(context.getString(R.string.wallet__send_fee_minimum)).thenReturn("at least {rate}")
        whenever(context.getString(R.string.wallet__boost_error_fee_fixed)).thenReturn("fixed")
        stubRbf()
        made.clear()
        whenever(activityRepo.publishRbfBoost(mockTxId, newTxId)).thenReturn(Result.success(Unit))
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(rate))
        whenever(lightningRepo.calculateCpfpFeeRate(any())).thenReturn(Result.success(rate))
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            Result.success(it.getArgument<PreparedOnchainSend>(1).broadcast())
        }
        sut.setupActivity(activity)
    }

    @Test
    fun `the swipe sends the transaction whose fee is shown`() = runTest {
        feeAt = { it * 100uL }
        openSheet()

        assertTrue(sheet.isFeeReady)
        assertEquals(1_200uL, sheet.totalFeeSats)
        // The activity's fee, as the wallet does not tell it
        assertEquals(700uL, sheet.addedFeeSats)
        sut.onConfirmBoost()

        assertEquals(1, made.single().broadcasts)
        assertFalse(made.single().isReleased)
    }

    @Test
    fun `what is added counts from the fee the wallet knows, and is left out when nothing tells it`() = runTest {
        whenever(lightningRepo.onchainFeePaidBy(mockTxId)).thenReturn(900uL)
        openSheet()
        assertEquals(100uL, sheet.addedFeeSats)

        whenever(lightningRepo.onchainFeePaidBy(mockTxId)).thenReturn(null)
        openSheet(Activity.Onchain(onchainActivity.copy(fee = 0uL)))
        assertTrue(sheet.isFeeReady)
        assertNull(sheet.addedFeeSats)
    }

    @Test
    fun `the child of a received payment is prepared, shown with its own fee and sent`() = runTest {
        openSheet(Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED)))
        assertEquals(totalFee, sheet.totalFeeSats)
        assertNull(sheet.addedFeeSats)

        sut.onConfirmBoost()

        verify(lightningRepo, times(1)).prepareBoost(mockTxId, feeRate, isChild = true)
        assertEquals(1, made.single().broadcasts)
    }

    @Test
    fun `taps change the rate at once and the fee is asked for once after the last one`() = runTest {
        openSheet()
        feeAt = { 1_300uL }

        repeat(3) {
            sut.onChangeAmount(increase = true)
            advanceTimeBy(300)
        }
        assertEquals(15uL, sheet.feeRate)
        assertFalse(sheet.isFeeReady)
        assertEquals(0uL, sheet.totalFeeSats)
        assertTrue(made.single().isReleased)
        sut.onConfirmBoost()
        verify(lightningRepo, never()).sendBoost(any(), any(), any())

        advanceTimeBy(200)
        assertEquals(listOf(12uL, 15uL), made.map { it.rate })
        assertEquals(1_300uL, sheet.totalFeeSats)
        assertTrue(sheet.isFeeReady)
        assertFalse(made.last().isReleased)
    }

    @Test
    fun `a transaction that is ready after the next tap is released before the next is prepared`() = runTest {
        openSheet()
        val slow = CompletableDeferred<Unit>()
        beforePrepared = { slow.await() }
        sut.onChangeAmount(increase = true)
        advanceTimeBy(500)
        beforePrepared = { assertTrue(made.all { it.isReleased }) }
        // The first of these waits never gets to its own preparation
        sut.onChangeAmount(increase = true)
        advanceTimeBy(100)
        sut.onChangeAmount(increase = true)
        advanceTimeBy(500)
        assertEquals(listOf(12uL), made.map { it.rate })

        slow.complete(Unit)
        runCurrent()

        assertEquals(listOf(12uL, 13uL, 15uL), made.map { it.rate })
        assertEquals(listOf(true, true, false), made.map { it.isReleased })
        assertTrue(sheet.isFeeReady)
    }

    @Test
    fun `closing the sheet releases what is prepared, also what is ready only later`() = runTest {
        openSheet()
        sut.clearActivity()
        assertTrue(made.single().isReleased)

        val slow = CompletableDeferred<Unit>()
        beforePrepared = { slow.await() }
        sut.setupActivity(activitySent)
        sut.clearActivity()
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf(true, true), made.map { it.isReleased })
    }

    @Test
    fun `an old transaction is made again and goes out with the same swipe when it costs no more`() = runTest {
        openSheet()
        time += BoostTransactionViewModel.PREPARED_LIFETIME

        sut.onConfirmBoost()

        assertEquals(listOf(12uL, 12uL), made.map { it.rate })
        assertEquals(listOf(0, 1), made.map { it.broadcasts })
        assertTrue(made.first().isReleased)
    }

    @Test
    fun `one made again with a higher fee or another amount waits for a new swipe`() = runTest {
        for (isFee in listOf(true, false)) {
            feeAt = { totalFee }
            amountAt = { testValue }
            openSheet(Activity.Onchain(onchainActivity.copy(txType = PaymentType.RECEIVED)))
            time += 10.minutes
            if (isFee) feeAt = { totalFee + 1uL } else amountAt = { testValue - 1uL }

            sut.onConfirmBoost()
            assertEquals(2, made.size)
            assertEquals(0, made.sumOf { it.broadcasts })
            assertEquals("changed", sheet.note)
            assertFalse(sheet.boosting)
            assertTrue(sheet.isFeeReady)

            sut.onConfirmBoost()
            assertEquals(2, made.size)
            assertEquals(1, made.last().broadcasts)
        }
    }

    @Test
    fun `one that cannot be made again shows why and sends nothing`() = runTest {
        openSheet()
        time += 10.minutes
        refusal = { OnchainWalletException.TransactionNotReplaceable() }

        sut.onConfirmBoost()

        assertEquals("fixed", sheet.note)
        assertFalse(sheet.isFeeReady)
        assertFalse(sheet.boosting)
        verify(lightningRepo, never()).sendBoost(any(), any(), any())
    }

    @Test
    fun `a swipe after the wallet changed sends nothing and closes the sheet`() = runTest {
        for (isOld in listOf(false, true)) {
            openSheet()
            if (isOld) {
                time += 10.minutes
                beforePrepared = { connectionRecovery.withIdentityChange {} }
            } else {
                connectionRecovery.withIdentityChange {}
            }

            sut.onConfirmBoost()

            assertTrue(sheet.isObsolete)
            assertTrue(made.all { it.isReleased })
            assertEquals(0, made.sumOf { it.broadcasts })
            sut.clearActivity()
            assertFalse(sheet.isObsolete)
            beforePrepared = {}
        }
    }

    @Test
    fun `a rate the wallet names becomes the minimum and is prepared`() = runTest {
        refusal = { if (it < 20uL) OnchainWalletException.ReplacementFeeTooLow(5_000uL) else null }
        openSheet()
        assertEquals(20uL, sheet.feeRate)
        assertTrue(sheet.isFeeReady)
        assertFalse(sheet.decreaseEnabled)
        // It was not the person who asked for less
        assertNull(sheet.note)

        refusal = { if (it < 25uL) OnchainWalletException.ReplacementFeeTooLow(6_250uL) else null }
        sut.onChangeAmount(increase = true)
        advanceTimeBy(500)
        assertEquals(25uL, sheet.feeRate)
        assertEquals("at least 25", sheet.note)
        assertTrue(sheet.isFeeReady)
    }

    @Test
    fun `a named minimum above the limit is the only rate`() = runTest {
        refusal = { if (it < 120uL) OnchainWalletException.ReplacementFeeTooLow(30_000uL) else null }
        openSheet()

        assertEquals(120uL, sheet.feeRate)
        assertTrue(sheet.isFeeReady)
        assertFalse(sheet.increaseEnabled)
        assertFalse(sheet.decreaseEnabled)
    }

    @Test
    fun `a suggested rate stays within the limit`() = runTest {
        openSheet(rate = 150uL)
        assertEquals(MAX_FEE_RATE, sheet.feeRate)
        assertEquals(listOf(MAX_FEE_RATE), made.map { it.rate })
    }

    @Test
    fun `a fee above half of the amount is shown and cannot be swiped`() = runTest {
        feeAt = { testValue / 2uL + 1uL }
        openSheet()

        assertEquals(testValue / 2uL + 1uL, sheet.totalFeeSats)
        assertFalse(sheet.isFeeReady)
        assertEquals("half", sheet.note)
        sut.onConfirmBoost()
        verify(lightningRepo, never()).sendBoost(any(), any(), any())
    }

    @Test
    fun `a transaction that names no fee is released and cannot be swiped`() = runTest {
        for (fee in listOf(null, 0uL)) {
            feeAt = { fee }
            sut.boostTransactionEffect.test {
                openSheet()
                assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem().effect)
            }
            assertTrue(made.last().isReleased)
            assertFalse(sheet.isFeeReady)
            sut.onConfirmBoost()
        }
        verify(lightningRepo, never()).sendBoost(any(), any(), any())
    }

    @Test
    fun `a refusal is told in the sheet and does not close it`() = runTest {
        refusal = { OnchainWalletException.TransactionMayFundChannel() }
        sut.boostTransactionEffect.test {
            openSheet()
            expectNoEvents()
        }
        assertEquals("fixed", sheet.note)
        assertFalse(sheet.loading)
        assertFalse(sheet.isFeeReady)
    }

    @Test
    fun `a replacement that is stopped before its broadcast is released`() = runTest {
        openSheet()
        whenever(activityRepo.getOnchainActivityByTxId(mockTxId, onchainActivity.walletId))
            .thenReturn(onchainActivity.copy(confirmed = true))

        sut.onConfirmBoost()

        assertTrue(made.first().isReleased)
        assertEquals(0, made.sumOf { it.broadcasts })
    }

    // endregion

    // region raise the fee

    private val dropped = OnchainOpenPayment(
        txid = mockTxId,
        txids = listOf("older", mockTxId),
        state = OnchainOpenPayment.State.DROPPED,
    )

    /** The sheet of a payment no server is known to have. Its broadcast hands the transaction on first. */
    private suspend fun openRaise(
        activity: Activity.Onchain = activitySent,
        payment: OnchainOpenPayment? = dropped,
    ) {
        whenever(context.getString(R.string.wallet__raise_fee_refused)).thenReturn("refused")
        whenever(context.getString(R.string.wallet__raise_fee_all_sent)).thenReturn("all sent")
        whenever(context.getString(R.string.wallet__send_again_not_dropped)).thenReturn("status changed")
        whenever(context.getString(R.string.wallet__send_error_parent_dropped)).thenReturn("parent")
        whenever(raiseFee.find(any())).thenReturn(payment)
        whenever(followers.handOn(any())).thenReturn(OnchainHandedOn.Nothing)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.deletePreActivityMetadata(any())).thenReturn(Result.success(Unit))
        openSheet(activity)
        whenever(activityRepo.getOnchainActivityByTxId(mockTxId, onchainActivity.walletId)).thenReturn(activity.v1)
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            val handOn = it.getArgument<suspend (String) -> OnchainHandedOn>(2)
            runSuspendCatching {
                handOn(newTxId)
                it.getArgument<PreparedOnchainSend>(1).broadcast()
            }
        }
    }

    private fun askForPin() = settings.update { it.copy(isPinEnabled = true, isPinForPaymentsEnabled = true) }

    @Test
    fun `a dropped payment that a boost would refuse is raised and hands on all of its transactions`() = runTest {
        val gone = Activity.Onchain(onchainActivity.copy(doesExist = false, isBoosted = true))
        openRaise(gone, dropped.copy(isPaidOtherwise = true))
        assertTrue(sheet.isRaise)
        assertTrue(sheet.isPaidOtherwise)

        sut.onConfirmBoost()

        assertEquals(1, made.single().broadcasts)
        val handedOn = argumentCaptor<OnchainReplacement>().apply { verify(followers).handOn(capture()) }.firstValue
        assertEquals(newTxId, handedOn.txid)
        assertEquals(listOf("older", mockTxId), handedOn.earlierTxids)
        // Once when the sheet opens, once right before the broadcast
        verify(raiseFee, times(2)).authorize(any(), eq(true))
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any())
    }

    @Test
    fun `a raise asks for the pin, and a declined one sends and hands on nothing`() = runTest {
        askForPin()
        openRaise()

        sut.onConfirmBoost()
        assertTrue(sheet.isApprovalAsked)
        assertEquals(0, made.single().broadcasts)
        sut.onApproval(false)
        assertFalse(sheet.isApprovalAsked)
        assertFalse(sheet.boosting)
        verify(lightningRepo, never()).sendBoost(any(), any(), any())
        verify(followers, never()).handOn(any())

        sut.onConfirmBoost()
        assertTrue(sheet.isApprovalAsked)
        sut.onApproval(true)
        assertEquals(1, made.single().broadcasts)
        // A second answer has nothing to send
        sut.onApproval(true)
        verify(lightningRepo, times(1)).sendBoost(any(), any(), any())
    }

    @Test
    fun `a boost of an accepted payment asks for no pin`() = runTest {
        askForPin()
        openRaise(payment = null)
        assertFalse(sheet.isRaise)

        sut.onConfirmBoost()

        assertFalse(sheet.isApprovalAsked)
        assertEquals(1, made.single().broadcasts)
        verify(raiseFee, times(2)).authorize(any(), eq(false))
    }

    @Test
    fun `one that gets old while the pin is asked is made again once, and then waits for a new swipe`() = runTest {
        askForPin()
        openRaise()
        sut.onConfirmBoost()
        time += 10.minutes
        sut.onApproval(true)
        assertEquals(listOf(0, 1), made.map { it.broadcasts })

        sut.clearActivity()
        rbfBoostRepo.forgetEnded(onchainActivity, rbfBoostRepo.walletGeneration())
        openRaise()
        time += 10.minutes
        sut.onConfirmBoost()
        assertTrue(sheet.isApprovalAsked)
        time += 10.minutes
        sut.onApproval(true)
        assertEquals(3, made.size)
        assertEquals(0, made.sumOf { it.broadcasts })
        assertTrue(sheet.isFeeReady)
        assertFalse(sheet.boosting)
    }

    @Test
    fun `a check that fails right before the broadcast sends nothing and hands nothing on`() = runTest {
        openRaise()
        whenever(raiseFee.authorize(any(), any())).doSuspendableAnswer { throw AppError("ended") }

        sut.boostTransactionEffect.map { it.effect }.test {
            sut.onConfirmBoost()
            assertEquals(BoostTransactionEffects.OnBoostFailed, awaitItem())
        }

        assertEquals(0, made.sumOf { it.broadcasts })
        assertTrue(made.first().isReleased)
        verify(followers, never()).handOn(any())
    }

    @Test
    fun `a payment that was accepted at opening and is dropped now sends nothing and opens as a raise`() = runTest {
        openRaise(payment = null)
        whenever(raiseFee.find(any())).thenReturn(dropped)
        whenever(raiseFee.authorize(any(), eq(false))).doSuspendableAnswer { throw OnchainPaymentStateChanged() }

        sut.boostTransactionEffect.test {
            sut.onConfirmBoost()
            expectNoEvents()
        }

        assertTrue(sheet.isRaise)
        assertTrue(sheet.isFeeReady)
        assertFalse(sheet.boosting)
        assertEquals(0, made.sumOf { it.broadcasts })
        verify(followers, never()).handOn(any())
    }

    @Test
    fun `the sheet prepares again only once the coins of the stopped replacement are free`() = runTest {
        openRaise(payment = null)
        whenever(raiseFee.find(any())).thenReturn(dropped)
        whenever(raiseFee.authorize(any(), eq(false))).doSuspendableAnswer { throw OnchainPaymentStateChanged() }
        val freed = CompletableDeferred<Unit>()
        whenFreed = { freed.await() }

        sut.onConfirmBoost()
        runCurrent()
        assertTrue(made.single().isReleased)
        assertTrue(sheet.boosting)

        freed.complete(Unit)
        runCurrent()
        assertEquals(2, made.size)
        assertTrue(sheet.isRaise)
        assertTrue(sheet.isFeeReady)
    }

    @Test
    fun `the mark of a transfer stays when a server refused it, as another node can have it`() = runTest {
        openRaise(Activity.Onchain(onchainActivity.copy(isTransfer = true, doesExist = false)))
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend (String) -> OnchainHandedOn>(2)(newTxId).onRefused()
            Result.success(OnchainSendOutcome.Rejected(newTxId, "fee"))
        }

        sut.onConfirmBoost()

        verify(preActivityMetadataRepo).addPreActivityMetadata(any())
        verify(preActivityMetadataRepo, never()).deletePreActivityMetadata(any())
    }

    @Test
    fun `a payment that may not be sent again shows why, and no fee can be chosen`() = runTest {
        whenever(raiseFee.authorize(any(), any())).doSuspendableAnswer { throw AppError("ended") }
        openRaise()
        assertEquals("refused", sheet.note)
        assertTrue(made.isEmpty())
        sut.onChangeAmount(increase = true)
        sut.onClickUseSuggestedFee()
        sut.onConfirmBoost()
        advanceTimeBy(1_000)
        assertTrue(made.isEmpty())
        verify(lightningRepo, never()).sendBoost(any(), any(), any())

        whenever(raiseFee.authorize(any(), any())).doSuspendableAnswer { throw OnchainPaymentStateChanged() }
        openRaise(payment = null)
        assertEquals("status changed", sheet.note)
    }

    @Test
    fun `the replacement of a transfer is marked as one before it goes out`() = runTest {
        val transfer = Activity.Onchain(onchainActivity.copy(isTransfer = true, doesExist = false))
        openRaise(transfer)

        sut.onConfirmBoost()

        val mark = argumentCaptor<PreActivityMetadata>()
            .apply { verify(preActivityMetadataRepo).addPreActivityMetadata(capture()) }.firstValue
        assertEquals(newTxId, mark.paymentId)
        assertEquals(address, mark.address)
        assertTrue(mark.isTransfer)
        assertFalse(mark.isReceive)
        assertEquals(1, made.single().broadcasts)
        verify(preActivityMetadataRepo, never()).deletePreActivityMetadata(any())
    }

    @Test
    fun `the mark of a transfer goes when nothing was sent, and without the mark nothing is`() = runTest {
        val transfer = Activity.Onchain(onchainActivity.copy(isTransfer = true, doesExist = false))
        openRaise(transfer)
        whenever(followers.handOn(any())).doSuspendableAnswer { throw AppError("not saved") }
        sut.onConfirmBoost()
        verify(preActivityMetadataRepo).deletePreActivityMetadata(newTxId)

        openRaise(transfer)
        whenever(lightningRepo.sendBoost(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend (String) -> OnchainHandedOn>(2)(newTxId).onNotSent()
            Result.failure(AppError("not sent"))
        }
        sut.onConfirmBoost()
        verify(preActivityMetadataRepo, times(2)).deletePreActivityMetadata(newTxId)

        openRaise(transfer)
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.failure(AppError("full")))
        sut.onConfirmBoost()
        assertEquals(0, made.sumOf { it.broadcasts })
    }

    @Test
    fun `the replacement of a boost can be raised itself once the network lost it`() = runTest {
        openRaise()
        sut.onConfirmBoost()
        val replacement = Activity.Onchain(onchainActivity.copy(id = newTxId, txId = newTxId))

        whenever(raiseFee.find(any())).thenReturn(null)
        sut.setupActivity(replacement)
        assertTrue(sheet.feeLocked)

        whenever(raiseFee.find(any())).thenReturn(dropped.copy(txid = newTxId))
        sut.setupActivity(replacement)
        assertFalse(sheet.feeLocked)
        assertTrue(sheet.isRaise)
        assertTrue(sheet.isFeeReady)
        assertNull(rbfBoostRepo.find(replacement.v1, rbfBoostRepo.walletGeneration()))
    }

    @Test
    fun `a payment of everything waits for other coins, and a dropped parent can be opened`() = runTest {
        refusal = { OnchainWalletException.NoChangeOutput() }
        openRaise()
        assertEquals("all sent", sheet.note)
        assertNull(sheet.blockingActivityId)

        refusal = { OnchainWalletException.ParentTransactionDropped("parent") }
        whenever(activityRepo.getOnchainActivityByTxId(eq("parent"), any()))
            .thenReturn(onchainActivity.copy(id = "parent activity", txId = "parent"))
        openRaise()
        assertEquals("parent", sheet.note)
        assertEquals("parent activity", sheet.blockingActivityId)
    }

    // endregion

    // region estimateTime dynamic tier tests

    @Test
    fun `estimateTime shows fast description when fee rate at or above fast threshold`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(25UL))

        sut.uiState.test {
            awaitItem()
            sut.setupActivity(activitySent)
            awaitItem()
            val state = awaitItem()
            assertEquals(fastFeeTime, state.estimateTime)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `estimateTime shows normal description when fee rate between mid and fast`() = runTest {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(15UL))

        sut.uiState.test {
            awaitItem()
            sut.setupActivity(activitySent)
            awaitItem()
            val state = awaitItem()
            assertEquals(normalFeeTime, state.estimateTime)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `estimateTime shows slow description when fee rate between slow and mid`() = runTest {
        val lowFeeActivity = Activity.Onchain(onchainActivity.copy(feeRate = 1UL))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7UL))

        sut.uiState.test {
            awaitItem() // initial state
            sut.setupActivity(lowFeeActivity)
            awaitItem() // loading state
            val state = awaitItem()
            assertEquals(slowFeeTime, state.estimateTime)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `estimateTime shows minimum description when fee rate below slow threshold`() = runTest {
        val lowFeeActivity = Activity.Onchain(onchainActivity.copy(feeRate = 1UL))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(3UL))

        sut.uiState.test {
            awaitItem() // initial state
            sut.setupActivity(lowFeeActivity)
            awaitItem() // loading state
            val state = awaitItem()
            assertEquals(minFeeTime, state.estimateTime)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // endregion

    @Test
    fun `a transaction of the open send is not boosted from its activity`() = test {
        val first = "ab".repeat(32)
        val attempt = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "attempt",
            requestId = null,
            orderId = null,
            address = "bcrt1qpayee",
            amountSats = 600uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 3uL,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
            txid = first,
            candidateTxids = listOf(first),
        )
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt)
        assertTrue(rbfBoostRepo.isOpenSendCandidate(first.uppercase()))
        assertFalse(rbfBoostRepo.isOpenSendCandidate("cd".repeat(32)))

        // Once the send is accepted its transaction is boosted like any other.
        whenever(lightningRepo.currentOnchainSendAttempt())
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted))
        assertFalse(rbfBoostRepo.isOpenSendCandidate(first))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(null)
        assertFalse(rbfBoostRepo.isOpenSendCandidate(first))
    }
}
