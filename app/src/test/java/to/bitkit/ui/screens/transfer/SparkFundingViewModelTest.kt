package to.bitkit.ui.screens.transfer

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.synonym.bitkitcore.FeeRates
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.BalanceState
import to.bitkit.models.ConvertedAmount
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.models.formatToModernDisplay
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.SparkClaimChoice
import to.bitkit.repositories.SparkClaimSpeed
import to.bitkit.repositories.SparkDeposit
import to.bitkit.repositories.SparkDepositClaim
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.ui.screens.transfer.SparkFundingContract.SideEffect
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.EarlierPaymentUseCase
import to.bitkit.usecases.EarlierTransfer
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SparkFundingViewModelTest : BaseUnitTest() {
    private val context = mock<Context>()
    private val walletRepo = mock<WalletRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val sparkRepo = mock<SparkRepo>()
    private val currencyRepo = mock<CurrencyRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val hwRetainedSendRepo = mock<HwRetainedSendRepo>()
    private val onchainReadiness = readyOnchainReadiness()
    private val earlierPayment = mock<EarlierPaymentUseCase>()
    private val feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u)
    private val attemptUpdates = MutableStateFlow(0L)
    private val sparkState = MutableStateFlow(SparkState())
    private val claimChoices = MutableStateFlow<Map<String, SparkClaimChoice>>(emptyMap())

    private fun createSut() =
        SparkFundingViewModel(
            context,
            walletRepo,
            lightningRepo,
            sparkRepo,
            currencyRepo,
            hwWalletRepo,
            hwRetainedSendRepo,
            onchainReadiness,
            earlierPayment,
        )

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("text {amount}")
        whenever(context.getString(R.string.lightning__spending_amount__error_min__title)).thenReturn("Too small")
        whenever(context.getString(R.string.lightning__spending_confirm__fees_changed_title)).thenReturn("Changed")
        whenever(context.getString(R.string.lightning__spending_amount__error_balance__title)).thenReturn("Short")
        whenever(walletRepo.balanceState).thenReturn(MutableStateFlow(BalanceState(maxSendOnchainSats = 100_000u)))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(lightningRepo.onchainSendAttemptUpdates).thenReturn(attemptUpdates)
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(CurrencyState()))
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(emptyMap()))
        whenever(sparkRepo.claimChoices).thenReturn(claimChoices)
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever { sparkRepo.depositAddress() }.thenReturn(Result.success("bcrt1qspark"))
        whenever { sparkRepo.estimateDepositClaimFeeSats(any()) }.thenReturn(Result.success(1_350uL))
        whenever { sparkRepo.estimateMatureClaimFeeSats() }.thenReturn(Result.success(198uL))
        whenever { lightningRepo.getFeeRates() }.thenReturn(Result.success(feeRates))
        whenever { lightningRepo.getOnchainBalance() }.thenReturn(Result.success(balances(100_000uL)))
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }.doSuspendableAnswer {
            // Like the repo: nothing while savings cannot send
            val savings = lightningRepo.getOnchainBalance().getOrThrow().spendableSats
                .takeIf { onchainReadiness.state.value.canSend && it > 0uL }
            Result.success(savings?.let { sendAll(it, feeSats = 500uL) } ?: OnchainSendAllQuote(0uL, 0uL, 0u, 0uL))
        }
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), any()) }
            .thenReturn(Result.success(500uL))
        whenever { hwRetainedSendRepo.record(any()) }.thenReturn(Result.success(null))
    }

    private fun sendAll(savingsSats: ULong, feeSats: ULong) =
        OnchainSendAllQuote(feeSats, savingsSats - feeSats, leftOutInputs = 0u, leftOutSats = 0uL)

    @Test
    fun `max is the savings balance less the network fee and 25 percent is a quarter of it`() = test {
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(99_500L, sut.uiState.value.maxSats)
        assertEquals(24_875L, sut.quarterSats())
    }

    @Test
    fun `a maximum that has no quote is off, and an entered amount still goes on to confirm`() = test {
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.failure(IllegalStateException("too many unconfirmed ancestors")))
        val sut = createSut()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isMaxKnown)
        assertTrue(sut.uiState.value.acceptsAmount(100_000))
        assertFalse(sut.uiState.value.acceptsAmount(100_001))
        // All that is spendable is an entered amount, never a send of everything
        sut.onAmountChange(100_000)
        assertFalse(sut.uiState.value.isMax)

        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()

        assertEquals(50_500L, requireNotNull(sut.uiState.value.quote).totalSats)
    }

    @Test
    fun `a fee that is not known refuses no amount, and the prepared one is approved by a new swipe`() = test {
        // Without the parameter the repo answers with a guess of 1,000, which these savings do not cover
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), eq(false)) }
            .thenReturn(Result.failure(IllegalStateException("too many unconfirmed ancestors")))
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), eq(true)) }
            .thenReturn(Result.success(1_000uL))
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = eq(0uL),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.failure(OnchainSendNotDispatchedError(OnchainSendChangedError(preparedFeeSats = 700uL))))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(99_300)
        sut.onAmountContinue()
        advanceUntilIdle()
        // It is shown as not known, never as 0
        assertNull(requireNotNull(sut.uiState.value.quote).networkFeeSats)
        assertNull(sut.uiState.value.quote?.totalSats)

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Changed", toasts.single().title)
        assertEquals(700L, sut.uiState.value.quote?.networkFeeSats)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a maximum without a quote is asked for again until it has one, while the amount screen shows`() = test {
        var hasQuote = false
        var quotes = 0
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }.doSuspendableAnswer {
            quotes++
            if (hasQuote) Result.success(sendAll(100_000uL, 500uL)) else Result.failure(IllegalStateException("none"))
        }
        val sut = createSut()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isMaxKnown)

        // Nothing asks while the screen is away
        val before = quotes
        advanceTimeBy(1.minutes)
        assertEquals(before, quotes)

        val screen = launch { sut.retryUnknownMax() }
        advanceTimeBy(16.seconds)
        assertEquals(before + 1, quotes)
        hasQuote = true
        advanceTimeBy(16.seconds)
        assertTrue(sut.uiState.value.isMaxKnown)
        assertEquals(99_500L, sut.uiState.value.maxSats)
        advanceTimeBy(1.minutes)
        assertEquals(before + 2, quotes)
        screen.cancel()
    }

    @Test
    fun `a maximum that lost its quote before continue is paid as the entered amount`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(sut.uiState.value.maxSats)
        assertTrue(sut.uiState.value.isMax)
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.failure(IllegalStateException("too many unconfirmed ancestors")))
        sut.refreshMax()
        advanceUntilIdle()

        sut.onAmountContinue()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isMax)
        assertEquals(99_500L, requireNotNull(sut.uiState.value.quote).amountSats)
    }

    @Test
    fun `max is zero without savings`() = test {
        whenever { lightningRepo.getOnchainBalance() }.thenReturn(Result.success(balances(0uL)))
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(0L, sut.uiState.value.maxSats)
    }

    @Test
    fun `continue refuses an amount that does not cover the instant fee`() = test {
        whenever(context.getString(R.string.lightning__spending_amount__error_min__description))
            .thenReturn("Minimum {amount}")
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(1_000)

        val toasts = collectToasts { sut.onAmountContinue() }

        assertEquals("Too small", toasts.single().title)
        // An amount equal to the 1,350 sat claim fee is refused, so the smallest that passes is one more.
        assertEquals("Minimum ${1_351L.formatToModernDisplay()}", toasts.single().description)
        assertEquals(null, sut.uiState.value.quote)
    }

    @Test
    fun `continue prices the transfer and opens confirm`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        sut.onAmountContinue()
        advanceUntilIdle()
        job.cancel()

        assertEquals(listOf<SideEffect>(SideEffect.AmountReady), effects)
        val quote = requireNotNull(sut.uiState.value.quote)
        assertEquals(50_500L, quote.totalSats)
        assertEquals(48_650L, quote.toSpendingSats(SparkClaimSpeed.Instant))
        assertEquals(49_802L, quote.toSpendingSats(SparkClaimSpeed.Later))
    }

    @Test
    fun `leaving the amount screen while pricing never opens confirm`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        val gate = CompletableDeferred<Unit>()
        whenever(lightningRepo.getFeeRates()).doSuspendableAnswer {
            gate.await()
            Result.success(feeRates)
        }
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onAmountLeave()
        gate.complete(Unit)
        advanceUntilIdle()
        job.cancel()

        assertEquals(emptyList(), effects)
        assertEquals(false, sut.uiState.value.isLoading)
        assertEquals(null, sut.uiState.value.quote)
    }

    @Test
    fun `a transfer waits for the answer about an earlier one, and asks once`() = test {
        val earlier = EarlierTransfer("aa", 1_000uL, "id", attempt = null)
        whenever(earlierPayment.earlierTransfer(isFromSavings = true)).thenReturn(earlier)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        // A swipe that gets past the question asks for another one, as the fee rose
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), any()) }
            .thenReturn(Result.success(800uL))

        assertTrue(collectToasts { sut.onConfirm() }.isEmpty())
        assertEquals(earlier, sut.uiState.value.earlierTransfer)
        assertFalse(sut.uiState.value.isSending)

        sut.onDismissEarlierTransfer()
        assertTrue(collectToasts { sut.onConfirm() }.isEmpty())
        assertEquals(earlier, sut.uiState.value.earlierTransfer)

        assertEquals("Changed", collectToasts { sut.onTransferAnyway() }.single().title)
        assertNull(sut.uiState.value.earlierTransfer)
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), any()) }
            .thenReturn(Result.success(900uL))
        assertEquals("Changed", collectToasts { sut.onConfirm() }.single().title)
    }

    @Test
    fun `swipe asks again when the network fee rose since shown`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), any()) }
            .thenReturn(Result.success(800uL))

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Changed", toasts.single().title)
        assertEquals(50_800L, sut.uiState.value.quote?.totalSats)
        assertEquals(false, sut.uiState.value.isSending)
        verify(lightningRepo, never()).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
    }

    @Test
    fun `a fee rise reads in bitcoin while fiat has no usable rate`() = test {
        whenever(context.getString(R.string.lightning__spending_confirm__fees_changed_network))
            .thenReturn("rose {amount}")
        whenever(
            currencyRepo.currencyState
        ).thenReturn(MutableStateFlow(CurrencyState(primaryDisplay = PrimaryDisplay.FIAT)))
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.success(ConvertedAmount(BigDecimal.ZERO, "0.00", "$", "USD", "", 200L)))
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.failure(OnchainSendNotDispatchedError(OnchainSendChangedError(preparedFeeSats = 700uL))))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("rose $BITCOIN_SYMBOL 200", toasts.single().description)
    }

    @Test
    fun `a fixed amount whose prepared fee rose is refused and priced again at that fee`() = test {
        whenever(context.getString(R.string.lightning__spending_confirm__fees_changed_network))
            .thenReturn("rose {amount}")
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.failure(OnchainSendNotDispatchedError(OnchainSendChangedError(preparedFeeSats = 700uL))))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()

        val toasts = collectToasts { sut.onConfirm() }

        verify(lightningRepo).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = eq(500uL),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
        assertEquals("Changed", toasts.single().title)
        assertTrue(toasts.single().description.orEmpty().startsWith("rose "), "${toasts.single().description}")
        assertEquals(50_700L, sut.uiState.value.quote?.totalSats, "the new quote shows the fee that was refused")
        assertEquals(false, sut.uiState.value.isSending)

        sut.onConfirm()
        advanceUntilIdle()

        verify(lightningRepo).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = eq(700uL),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
    }

    @Test
    fun `swipe on a max transfer whose amount fell names the new amount instead of a fee rise`() = test {
        whenever(context.getString(R.string.lightning__spending_confirm__max_changed_title))
            .thenReturn("Amount changed")
        whenever(context.getString(R.string.lightning__spending_confirm__max_changed)).thenReturn("Max {amount}")
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(sut.uiState.value.maxSats)
        sut.onAmountContinue()
        advanceUntilIdle()
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.success(sendAll(100_000uL, feeSats = 800uL)))

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Amount changed", toasts.single().title)
        // 100,000 savings less the 800 sat network fee and the 1,350 sat claim fee.
        assertEquals("Max ₿ ${97_850L.formatToModernDisplay()}", toasts.single().description)
        assertEquals(false, sut.uiState.value.isSending)
    }

    @Test
    fun `swipe on a max transfer whose claim fee alone rose still names the fee rise`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(sut.uiState.value.maxSats)
        sut.onAmountContinue()
        advanceUntilIdle()
        whenever { sparkRepo.estimateDepositClaimFeeSats(any()) }.thenReturn(Result.success(1_500uL))

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Changed", toasts.single().title)
    }

    @Test
    fun `swipe on a max transfer approves no higher instant claim fee than the one shown`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Accepted("txid", 99_700uL)))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(sut.uiState.value.maxSats)
        sut.onAmountContinue()
        advanceUntilIdle()
        // The network fee fell more than the claim fee rose, so more reaches spending and the swipe sends.
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.success(sendAll(100_000uL, feeSats = 300uL)))
        whenever { sparkRepo.estimateDepositClaimFeeSats(any()) }.thenReturn(Result.success(1_400uL))

        sut.onConfirm()
        advanceUntilIdle()

        verify(sparkRepo).followDepositClaim("txid", SparkClaimSpeed.Instant, 1_350uL)
    }

    @Test
    fun `a transfer from savings that are syncing says that the bitcoin is safe`() = test {
        whenever(context.getString(R.string.wallet__error_sending_title)).thenReturn("Error Sending")
        whenever(context.getString(R.string.wallet__onchain_catching_up)).thenReturn("Safe.")
        whenever(context.getString(R.string.wallet__onchain_keep_open)).thenReturn("Keep open.")
        whenever { lightningRepo.getOnchainBalance() }.thenReturn(Result.success(balances(0uL)))
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        val sut = createSut()
        advanceUntilIdle()
        assertEquals(0L, sut.uiState.value.maxSats)
        sut.onAmountChange(50_000)

        val toasts = collectToasts { sut.onAmountContinue() }

        assertEquals("Error Sending" to "Safe.\nKeep open.", toasts.single().let { it.title to it.description })
    }

    @Test
    fun `the amount screen tells what savings wait for, and has their maximum once they are ready`() = test {
        whenever(context.getString(R.string.wallet__onchain_catching_up)).thenReturn("Safe.")
        whenever(context.getString(R.string.wallet__onchain_keep_open)).thenReturn("Keep open.")
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        val sut = createSut()
        advanceUntilIdle()
        assertEquals(0L, sut.uiState.value.maxSats)

        val toasts = collectToasts {
            sut.onAmountAppear()
            sut.onMaxExceeded()
        }
        assertEquals(List(2) { "Safe.\nKeep open." }, toasts.map { it.description })

        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.Ready) }
        advanceUntilIdle()
        assertEquals(99_500L, sut.uiState.value.maxSats)
        assertEquals(emptyList(), collectToasts { sut.onAmountAppear() })

        // A hardware wallet does not wait for savings
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        sut.useHardwareWallet("hw")
        assertEquals(emptyList(), collectToasts { sut.onAmountAppear() })
    }

    @Test
    fun `a swipe while savings are syncing sends nothing and says that the bitcoin is safe`() = test {
        whenever(context.getString(R.string.wallet__onchain_catching_up)).thenReturn("Safe.")
        whenever(context.getString(R.string.wallet__onchain_keep_open)).thenReturn("Keep open.")
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        whenever { lightningRepo.getOnchainBalance() }.thenReturn(Result.success(balances(0uL)))

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Safe.\nKeep open.", toasts.single().description)
        verify(lightningRepo, never()).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
    }

    @Test
    fun `continue refuses an amount that lacks only its fee`() = test {
        // Its quote is not known, so the spendable balance decides
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.failure(IllegalStateException("too many unconfirmed ancestors")))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(99_501)

        val toasts = collectToasts { sut.onAmountContinue() }

        assertEquals("Short", toasts.single().title)
        assertNull(sut.uiState.value.quote)
    }

    @Test
    fun `continue refuses an amount above a maximum that fell since it was entered`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(90_000)
        // Coins that cost more than they hold still count in the balance of 100,000
        whenever { lightningRepo.quoteMaxSend(any(), any(), any(), anyOrNull(), eq(true)) }
            .thenReturn(Result.success(sendAll(90_499uL, feeSats = 500uL)))
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), anyOrNull(), any(), any()) }
            .thenReturn(Result.success(400uL))

        val toasts = collectToasts { sut.onAmountContinue() }

        assertEquals("Short", toasts.single().title)
        assertNull(sut.uiState.value.quote)
    }

    @Test
    fun `swipe refuses with real copy when savings no longer cover the transfer`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        whenever { lightningRepo.getOnchainBalance() }.thenReturn(Result.success(balances(40_000uL)))

        val toasts = collectToasts { sut.onConfirm() }

        assertEquals("Short", toasts.single().title)
        assertEquals(false, sut.uiState.value.isSending)
    }

    @Test
    fun `swipe sends at the quoted fee rates and follows the claim at the chosen speed`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Accepted("txid", 50_000uL)))
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(mapOf("txid" to SparkDepositClaim.Later)))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onSpeedChange(SparkClaimSpeed.Later)
        advanceUntilIdle()

        sut.onConfirm()
        advanceUntilIdle()

        verify(lightningRepo).sendOnChain(
            eq("bcrt1qspark"), eq(50_000uL), eq(TransactionSpeed.Fast), anyOrNull(), eq(feeRates), eq(true),
            anyOrNull(), eq(false), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
        verify(sparkRepo).onDepositBroadcast("txid", 50_000uL)
        verify(sparkRepo).followDepositClaim("txid", SparkClaimSpeed.Later, 1_350uL)
        assertEquals("txid", sut.uiState.value.txid)
        assertTrue(sut.uiState.value.claim == SparkDepositClaim.Later)
    }

    @Test
    fun `the transfer banner opens the followed deposit at its claim step`() = test {
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(mapOf("txid" to SparkDepositClaim.Adding)))
        val sut = createSut()
        advanceUntilIdle()

        sut.showDeposit("txid")

        assertEquals("txid", sut.uiState.value.txid)
        assertEquals(SparkDepositClaim.Adding, sut.uiState.value.claim)
    }

    @Test
    fun `the transfer banner opens a deposit no claim follows, as after a relaunch, as added at maturity`() = test {
        val sut = createSut()
        advanceUntilIdle()

        sut.showDeposit("txid")

        verify(sparkRepo).followShownDeposit("txid")
        assertEquals("txid", sut.uiState.value.txid)
        assertEquals(SparkDepositClaim.Later, sut.uiState.value.claim)
    }

    @Test
    fun `the transfer banner reopens a deposit with the choice made over its changed fee`() = test {
        whenever(sparkRepo.depositClaims).thenReturn(MutableStateFlow(mapOf("txid" to SparkDepositClaim.Later)))
        claimChoices.value = mapOf("txid" to SparkClaimChoice.Waited)
        val sut = createSut()
        advanceUntilIdle()

        sut.showDeposit("txid")

        assertTrue(sut.uiState.value.hasWaited)
        assertFalse(sut.uiState.value.isFeeApproved)
    }

    @Test
    fun `the deposit stays seen once spark lists it and the choice on a changed fee is kept`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Accepted("TXID", 50_000uL)))
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()

        sparkState.value = SparkState(
            deposits = persistentListOf(SparkDeposit("TXID", 50_000uL, isClaimed = false, isListed = false)),
        )
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isDepositSeen)

        sparkState.value = SparkState(deposits = persistentListOf(SparkDeposit("txid", 50_000uL, isClaimed = false)))
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isDepositSeen)

        sparkState.value = SparkState(
            deposits = persistentListOf(SparkDeposit("TXID", 50_000uL, isClaimed = false, isListed = false)),
        )
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isDepositSeen)

        claimChoices.value = mapOf("TXID" to SparkClaimChoice.Approved)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isFeeApproved)
        claimChoices.value = mapOf("TXID" to SparkClaimChoice.Waited)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasWaited)
        assertFalse(sut.uiState.value.isFeeApproved)
    }

    @Test
    fun `a funding that was signed but not accepted opens its recovery instead of an error`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Unknown("txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        backgroundScope.launch { sut.effects.collect { effects += it } }

        val toasts = collectToasts { sut.onConfirm() }

        assertTrue(toasts.isEmpty())
        assertEquals(SideEffect.FundingPending(retained), effects.last())
        verify(sparkRepo, never()).onDepositBroadcast(any(), any(), anyOrNull())
    }

    @Test
    fun `a retained funding that completes later leaves the confirm screen for setting up`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Unknown("txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        backgroundScope.launch { sut.effects.collect { effects += it } }
        sut.onConfirm()
        advanceUntilIdle()

        val confirmed = retained.copy(
            evidence = OnchainSendEvidence.Observed,
            localFollowupComplete = true,
            paidAmountSats = 49_000uL,
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(confirmed)
        attemptUpdates.value++
        advanceUntilIdle()

        assertEquals(SideEffect.Sent, effects.last())
        assertEquals("txid", sut.uiState.value.txid)
        verify(sparkRepo).onDepositBroadcast("txid", 49_000uL)
        verify(sparkRepo).followDepositClaim("txid", SparkClaimSpeed.Instant, 1_350uL)
        verify(lightningRepo).followFundingOnScreen("attempt", true)
        verify(lightningRepo, never()).followFundingOnScreen("attempt", false)
    }

    @Test
    fun `a swipe refused for an older funding after a relaunch leaves that funding's early claim asking`() = test {
        val older = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "older", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.failure(OnchainSendBlockedError(older)))
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(older)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()

        val confirmed = older.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true)
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(confirmed)
        attemptUpdates.value++
        advanceUntilIdle()

        verify(sparkRepo).followDepositClaim("txid", SparkClaimSpeed.Instant, 0uL)
    }

    @Test
    fun `the funding screen owns a kept funding until it closes`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Unknown("txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val store = ViewModelStore()
        val sut = ViewModelProvider.create(
            store,
            viewModelFactory { initializer { createSut() } },
        )[SparkFundingViewModel::class]
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()
        whenever { lightningRepo.currentOnchainSendAttempt() }
            .thenReturn(retained.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true))
        attemptUpdates.value++
        advanceUntilIdle()
        verify(lightningRepo, never()).followFundingOnScreen("attempt", false)

        store.clear()

        verify(lightningRepo).followFundingOnScreen("attempt", false)
    }

    @Test
    fun `a funding whose outcome is unknown opens its recovery instead of an error`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.failure(OnchainSendPendingError(IllegalStateException("timeout"), "txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        backgroundScope.launch { sut.effects.collect { effects += it } }

        val toasts = collectToasts { sut.onConfirm() }

        assertTrue(toasts.isEmpty())
        assertEquals(SideEffect.FundingPending(retained), effects.last())
    }

    @Test
    fun `a new amount after a kept funding completed off the confirm screen is funded`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Unknown("txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()
        // Its Sent effect lands while the Amount screen, which ignores it, is showing.
        val confirmed = retained.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true)
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(confirmed)
        attemptUpdates.value++
        advanceUntilIdle()
        // A new transfer of another amount starts on the Amount screen that showed.
        sut.onAmountChange(40_000)
        sut.onAmountContinue()
        advanceUntilIdle()

        sut.onConfirm()
        advanceUntilIdle()

        verify(lightningRepo, times(2)).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
    }

    @Test
    fun `a kept funding that completed off the confirm screen is not sent again`() = test {
        whenever {
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
            )
        }.thenReturn(Result.success(OnchainSendOutcome.Unknown("txid")))
        val retained = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "attempt", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 50_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 2uL, isTransfer = true, channelId = null, tags = emptyList(),
            txid = "txid", evidence = OnchainSendEvidence.Unknown, candidateTxids = listOf("txid"),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(retained)
        val sut = createSut()
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()
        // Its Sent effect lands while the Amount screen, which ignores it, is showing.
        val confirmed = retained.copy(evidence = OnchainSendEvidence.Observed, localFollowupComplete = true)
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(confirmed)
        attemptUpdates.value++
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        backgroundScope.launch { sut.effects.collect { effects += it } }

        sut.onConfirm()
        advanceUntilIdle()

        verify(lightningRepo, times(1)).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
            any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
        )
        assertEquals(SideEffect.Sent, effects.lastOrNull())
    }

    @Test
    fun `a hardware wallet funding is kept with its wallet so a fee bump replacing it is seen`() = test {
        whenever { hwWalletRepo.maxSpendableFunding("trezor", "bcrt1qspark", 5uL) }.thenReturn(Result.success(80_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee("trezor", "bcrt1qspark", 50_000uL, 5uL) }
            .thenReturn(Result.success(700uL))
        val sut = createSut()
        sut.useHardwareWallet("trezor")
        advanceUntilIdle()
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()

        sut.onHwBroadcast("txid", 50_000uL)
        advanceUntilIdle()

        verify(sparkRepo).onDepositBroadcast("txid", 50_000uL, walletId = "trezor")
    }

    @Test
    fun `hardware transfer prices from the device and hands signing a transfer request`() = test {
        whenever { hwWalletRepo.maxSpendableFunding("trezor", "bcrt1qspark", 5uL) }.thenReturn(Result.success(80_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee("trezor", "bcrt1qspark", 50_000uL, 5uL) }
            .thenReturn(Result.success(700uL))
        val sut = createSut()
        sut.useHardwareWallet("trezor")
        advanceUntilIdle()
        assertEquals(80_000L, sut.uiState.value.maxSats)
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        sut.onConfirm()
        advanceUntilIdle()
        job.cancel()

        val request = (effects.single() as SideEffect.SignHw).request
        assertEquals("trezor", request.walletId)
        assertEquals("bcrt1qspark", request.address)
        assertEquals(50_000uL, request.amountSats)
        assertEquals(5uL, request.satsPerVByte)
        assertTrue(request.isTransfer)
        assertEquals(700L, sut.uiState.value.quote?.networkFeeSats)
    }

    @Test
    fun `a retained hardware transfer above today's maximum stays accepted`() = test {
        val sut = hardwareTransferWithRetained(retained())

        val state = sut.uiState.value
        assertEquals(80_000L, state.maxSats)
        assertEquals(95_000L, state.retainedRetrySats)
        assertEquals(95_000L, state.inputCapSats)
        assertTrue(state.acceptsAmount(95_000))
        // Only the retained amount is exempt: another amount above today's maximum is refused.
        assertFalse(state.acceptsAmount(90_000))
        assertTrue(state.acceptsAmount(80_000))
    }

    @Test
    fun `a refused retry or an observed transfer keeps today's maximum`() = test {
        for (record in listOf(retained(retryWasRefused = true), retained(observed = true))) {
            val sut = hardwareTransferWithRetained(record)

            val state = sut.uiState.value
            assertNull(state.retainedRetrySats)
            assertEquals(80_000L, state.inputCapSats)
            assertFalse(state.acceptsAmount(95_000))
        }
    }

    @Test
    fun `a retained hardware transfer to another address keeps today's maximum`() = test {
        val sut = hardwareTransferWithRetained(retained(address = "bcrt1qother"))

        assertNull(sut.uiState.value.retainedRetrySats)
        assertEquals(80_000L, sut.uiState.value.inputCapSats)
    }

    @Test
    fun `a retained retry is priced at its original fee and asks the device to send it again`() = test {
        // Today's fee can no longer fund the amount, so pricing it anew fails.
        whenever { hwWalletRepo.estimateFundingMiningFee("trezor", "bcrt1qspark", 95_000uL, 5uL) }
            .thenReturn(Result.failure(IllegalStateException("insufficient funds")))
        val sut = hardwareTransferWithRetained(retained())
        sut.onAmountChange(95_000)
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        sut.onAmountContinue()
        advanceUntilIdle()
        sut.onConfirm()
        advanceUntilIdle()
        job.cancel()

        assertEquals(SideEffect.AmountReady, effects.first())
        val quote = requireNotNull(sut.uiState.value.quote)
        assertTrue(quote.isRetainedRetry)
        assertEquals(141L, quote.networkFeeSats)
        assertEquals(1_350L, quote.instantFeeSats)
        assertTrue(quote.isCovered)
        val request = (effects.last() as SideEffect.SignHw).request
        assertEquals(95_000uL, request.amountSats)
        assertEquals(2uL, request.satsPerVByte)
        assertTrue(request.isTransfer)
        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), eq(95_000uL), any())
    }

    @Test
    fun `a retained retry below today's claim fee is not held up by it`() = test {
        val sut = hardwareTransferWithRetained(retained(amountSats = 1_000uL))
        sut.onAmountChange(1_000)
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        val toasts = collectToasts { sut.onAmountContinue() }
        sut.onConfirm()
        advanceUntilIdle()
        job.cancel()

        assertTrue(toasts.isEmpty())
        assertEquals(SideEffect.AmountReady, effects.first())
        assertEquals(1_000uL, (effects.last() as SideEffect.SignHw).request.amountSats)
    }

    @Test
    fun `a fresh transfer stays below the claim fee while only a retry is exempt`() {
        val fresh = SparkFundingContract.Quote(
            address = "bcrt1qspark",
            amountSats = 1_000,
            networkFeeSats = 141,
            instantFeeSats = 1_350,
            laterFeeSats = 198,
            spendableSats = 80_000,
        )

        assertTrue(fresh.isBelowClaimFee)
        assertFalse(fresh.isRetainedRetry)
        assertFalse(fresh.copy(amountSats = 2_000).isBelowClaimFee)
        assertFalse(fresh.copy(retainedFeeRate = 2uL).isBelowClaimFee)
    }

    @Test
    fun `a hardware transfer of another amount than the retained one is priced anew at today's fee`() = test {
        whenever { hwWalletRepo.estimateFundingMiningFee("trezor", "bcrt1qspark", 50_000uL, 5uL) }
            .thenReturn(Result.success(700uL))
        val sut = hardwareTransferWithRetained(retained())
        sut.onAmountChange(50_000)
        sut.onAmountContinue()
        advanceUntilIdle()
        val effects = mutableListOf<SideEffect>()
        val job = launch { sut.effects.collect { effects.add(it) } }

        sut.onConfirm()
        advanceUntilIdle()
        job.cancel()

        val quote = requireNotNull(sut.uiState.value.quote)
        assertFalse(quote.isRetainedRetry)
        assertEquals(700L, quote.networkFeeSats)
        assertEquals(5uL, (effects.single() as SideEffect.SignHw).request.satsPerVByte)
    }

    @Test
    fun `an observed transfer of the same amount is priced anew and keeps today's claim fee gate`() = test {
        whenever { hwWalletRepo.estimateFundingMiningFee("trezor", "bcrt1qspark", 1_000uL, 5uL) }
            .thenReturn(Result.success(700uL))
        val sut = hardwareTransferWithRetained(retained(amountSats = 1_000uL, observed = true))
        sut.onAmountChange(1_000)

        val toasts = collectToasts { sut.onAmountContinue() }

        assertEquals("Too small", toasts.single().title)
        assertNull(sut.uiState.value.quote)
    }

    private suspend fun TestScope.hardwareTransferWithRetained(record: HwRetainedSend): SparkFundingViewModel {
        whenever { hwWalletRepo.maxSpendableFunding("trezor", "bcrt1qspark", 5uL) }.thenReturn(Result.success(80_000uL))
        whenever { hwRetainedSendRepo.record("trezor") }.thenReturn(Result.success(record))
        val sut = createSut()
        sut.useHardwareWallet("trezor")
        advanceUntilIdle()
        return sut
    }

    private fun retained(
        amountSats: ULong = 95_000uL,
        address: String = "bcrt1qspark",
        retryWasRefused: Boolean = false,
        observed: Boolean = false,
    ) = HwRetainedSend(
        walletId = "trezor",
        address = address,
        amountSats = amountSats,
        serializedTx = "aabb",
        miningFeeSats = 141uL,
        feeRate = 2uL,
        totalSpent = amountSats + 141uL,
        retryWasRefused = retryWasRefused,
        observed = observed,
    )

    private suspend fun TestScope.collectToasts(action: () -> Unit): List<Toast> {
        val toasts = mutableListOf<Toast>()
        val job = launch { ToastEventBus.events.collect { toasts.add(it) } }
        advanceUntilIdle()
        action()
        advanceUntilIdle()
        job.cancel()
        return toasts
    }

    private fun balances(spendable: ULong) = OnchainBalance(totalSats = spendable, spendableSats = spendable)
}
