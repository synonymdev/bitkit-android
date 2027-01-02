package to.bitkit.ui.screens.wallets.send

import android.content.Context
import app.cash.turbine.test
import com.synonym.bitkitcore.FeeRates
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.BalanceState
import to.bitkit.models.FeeRate
import to.bitkit.models.HwWallet
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransportType
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.HwInsufficientFundsError
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.KEY_DELETE
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.viewmodels.OnchainFeeUi
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SendFeeViewModelTest : BaseUnitTest() {
    private companion object {
        const val HARDWARE_WALLET_ID = "hardware"
    }

    private lateinit var sut: SendFeeViewModel
    private val lightningRepo: LightningRepo = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val walletRepo: WalletRepo = mock()
    private val hwWalletRepo: HwWalletRepo = mock()
    private val settingsStore: SettingsStore = mock()
    private val context: Context = mock()

    private val hwWallets = MutableStateFlow<ImmutableList<HwWallet>>(persistentListOf())
    private val balance = 100_000uL
    private val fee = 1_000uL
    private val uncheckedFast =
        mapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 400L, FeeRate.SLOW to 300L, FeeRate.CUSTOM to 0L)

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("text")

        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()) }
            .thenReturn(Result.success(fee))
        whenever { lightningRepo.determineUtxosToSpend(any(), any()) }.thenReturn(emptyList())

        whenever(walletRepo.balanceState)
            .thenReturn(MutableStateFlow(BalanceState(totalOnchainSats = balance)))

        whenever(hwWalletRepo.wallets).thenReturn(hwWallets)
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
            .thenReturn(Result.failure(AppError("unknown")))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .thenReturn(Result.failure(AppError("unknown")))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        sut = SendFeeViewModel(lightningRepo, currencyRepo, walletRepo, hwWalletRepo, settingsStore, context)
    }

    @Test
    fun `init should disable rates with fees exceeding max`() = test {
        val sendUiState = createSendUiState(
            amount = 80_000uL, // Max fee = min(50k, 20k) = 20k
            fees = mapOf(
                FeeRate.FAST to 25_000L,
                FeeRate.NORMAL to 15_000L,
                FeeRate.SLOW to 10_000L,
                FeeRate.CUSTOM to 0L
            )
        )

        sut.init(sendUiState)

        assertTrue(sut.uiState.value.disabledRates.contains(FeeRate.FAST))
        assertTrue(sut.uiState.value.disabledRates.size == 1)
    }

    @Test
    fun `init should not disable rates when all fees are affordable`() = test {
        val sendUiState = createSendUiState(
            amount = 10_000uL, // Max fee = min(50k, 90k) = 50k
            fees = mapOf(
                FeeRate.FAST to 40_000L,
                FeeRate.NORMAL to 30_000L,
                FeeRate.SLOW to 20_000L,
                FeeRate.CUSTOM to 0L
            )
        )

        sut.init(sendUiState)

        assertTrue(sut.uiState.value.disabledRates.isEmpty())
    }

    @Test
    fun `first key replaces the preset fee and later keys append`() = test {
        sut.init(createSendUiState())
        assertTrue(sut.uiState.value.isPresetSelected)

        sut.onKeyPress("2")
        assertEquals("2", sut.uiState.value.input)
        assertFalse(sut.uiState.value.isPresetSelected)

        sut.onKeyPress("5")
        assertEquals("25", sut.uiState.value.input)
    }

    @Test
    fun `delete clears the preset fee`() = test {
        sut.init(createSendUiState().copy(speed = TransactionSpeed.Custom(12u)))
        assertEquals("12", sut.uiState.value.input)

        sut.onKeyPress(KEY_DELETE)

        assertEquals("", sut.uiState.value.input)
        assertFalse(sut.uiState.value.isPresetSelected)
    }

    @Test
    fun `the fees are for what the address asks for and not for the invoice's amount`() = test {
        // Max fee = min(50k, 20k) = 20k, and with the invoice's amount it would be 50k
        val state = createSendUiState(amount = 10_000uL, fees = mapOf(FeeRate.FAST to 25_000L))
        sut.init(state.copy(payMethod = SendMethod.LIGHTNING, fixedOnchainAmount = 80_000uL))

        sut.onKeyPress("5")

        assertTrue(FeeRate.FAST in sut.uiState.value.disabledRates)
        verifyBlocking(lightningRepo, never()) { calculateTotalFee(eq(10_000uL), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `no rate can be picked when the balance is short of what the address asks for`() = test {
        val fees = mapOf(FeeRate.FAST to 4_000L, FeeRate.SLOW to 2_000L)

        sut.init(createSendUiState(amount = 10_000uL, fees = fees).copy(fixedOnchainAmount = 120_000uL))

        assertEquals(fees.keys, sut.uiState.value.disabledRates)
    }

    @Test
    fun `the balance of the hardware wallet that pays limits its fees`() = test {
        whenever(walletRepo.balanceState).thenReturn(MutableStateFlow(BalanceState(totalOnchainSats = 2_000uL)))
        val fees = mapOf(FeeRate.FAST to 500L, FeeRate.NORMAL to 250L, FeeRate.SLOW to 100L)

        // It can send 50,000 at the current speed
        stubHardwareWallet(balanceSats = 50_250uL)
        fun state(amount: ULong) = createSendUiState(amount = amount, fees = fees).let {
            it.copy(
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 50_000uL,
                onchainFeeUi = it.onchainFeeUi.copy(sats = 250L),
            )
        }

        sut.init(state(amount = 3_000uL))
        assertEquals(emptySet(), sut.uiState.value.disabledRates)

        sut.init(state(amount = 49_900uL))
        assertEquals(setOf(FeeRate.FAST), sut.uiState.value.disabledRates, "350 left")

        sut.init(state(amount = 50_000uL).copy(fixedOnchainAmount = 50_000uL))
        assertEquals(setOf(FeeRate.FAST), sut.uiState.value.disabledRates, "250 left")

        sut.init(state(amount = 50_000uL))
        assertEquals(emptySet(), sut.uiState.value.disabledRates, "All it can send, which follows the speed")
    }

    @Test
    fun `a hardware wallet's fees can be picked while the fee of the picked speed isn't known`() = test {
        val fees = mapOf(FeeRate.NORMAL to 250L, FeeRate.SLOW to 100L)
        // What it can send at the fast speed, whose estimate failed
        stubHardwareWallet(balanceSats = 50_000uL)
        for (sats in listOf(null, 0L)) {
            val state = createSendUiState(amount = 49_700uL, fees = fees).let {
                it.copy(
                    hardwareWalletId = HARDWARE_WALLET_ID,
                    hardwareAvailableSats = 49_500uL,
                    speed = TransactionSpeed.Fast,
                    onchainFeeUi = it.onchainFeeUi.copy(rate = FeeRate.FAST, sats = sats),
                )
            }

            sut.init(state)

            assertEquals(emptySet(), sut.uiState.value.disabledRates, "$sats")
        }
    }

    @Test
    fun `a hardware wallet's fees can be picked again after a speed that leaves it nothing to send`() = test {
        stubHardwareWallet(balanceSats = 10_000uL)
        val fees = mapOf(FeeRate.FAST to 12_000L, FeeRate.NORMAL to 1_500L, FeeRate.SLOW to 500L)
        for (sats in listOf(null, 0L, 12_000L)) {
            val state = createSendUiState(amount = 9_000uL, fees = fees).let {
                it.copy(
                    hardwareWalletId = HARDWARE_WALLET_ID,
                    hardwareAvailableSats = 0uL,
                    speed = TransactionSpeed.Fast,
                    onchainFeeUi = it.onchainFeeUi.copy(rate = FeeRate.FAST, sats = sats),
                )
            }

            sut.init(state)

            assertEquals(setOf(FeeRate.FAST, FeeRate.NORMAL), sut.uiState.value.disabledRates, "$sats")
        }
    }

    @Test
    fun `a hardware wallet's fees are limited by its balance and not by what sending all of it costs`() = test {
        stubHardwareWallet(balanceSats = 14_000uL)
        val fees = mapOf(FeeRate.FAST to 6_627L, FeeRate.NORMAL to 705L)
        val state = createSendUiState(amount = 2_500uL, fees = fees)

        // Sending everything costs 1,910, as it takes more coins
        sut.init(
            state.copy(
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 12_090uL,
                onchainFeeUi = state.onchainFeeUi.copy(sats = 705L),
            )
        )

        assertEquals(emptySet(), sut.uiState.value.disabledRates)
    }

    @Test
    fun `a custom rate for a hardware wallet goes by that wallet's own fee`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        // Savings would need many small coins, at 700 for each sat per byte
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()) }
            .doSuspendableAnswer { Result.success(700uL * it.getArgument<TransactionSpeed.Custom>(2).satsPerVByte) }
        stubHardwareWallet(balanceSats = 10_000uL)
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.doSuspendableAnswer {
            val fee = 141uL * it.getArgument<Long>(3).toULong()
            if (9_000uL + fee <= 10_000uL) Result.success(fee) else Result.failure(AppError("Insufficient funds"))
        }
        val hardware = createSendUiState(amount = 9_000uL)
            .copy(hardwareWalletId = HARDWARE_WALLET_ID, hardwareAvailableSats = 9_718uL)

        assertCustomRate(hardware, rate = "3", fee = "423", isAccepted = true)
        assertCustomRate(hardware, rate = "7", fee = "987", isAccepted = true)
        assertCustomRate(hardware, rate = "8", fee = "", isAccepted = false)
        // Another rate can take other coins, whose fee is not a multiple of the lowest rate's
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), eq(6uL)) }
            .thenReturn(Result.success(1_001uL))
        assertCustomRate(hardware, rate = "6", fee = "1001", isAccepted = false)
    }

    @Test
    fun `a custom rate for all a hardware wallet can send goes by the fee of sending all`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        stubHardwareWallet(balanceSats = 10_000uL)
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer { Result.success(10_000uL - 500uL * it.getArgument<Long>(2).toULong()) }
        val everything = createSendUiState(amount = 9_000uL)
            .copy(hardwareWalletId = HARDWARE_WALLET_ID, hardwareAvailableSats = 9_000uL)

        assertCustomRate(everything, rate = "9", fee = "4500", isAccepted = true)
        assertCustomRate(everything, rate = "11", fee = "5500", isAccepted = false)
        verifyBlocking(hwWalletRepo, never()) { estimateFundingMiningFee(any(), any(), any(), any()) }
    }

    @Test
    fun `a rate typed while the hardware wallet's fee is looked up isn't accepted for the one before`() = test {
        stubHardwareWallet(balanceSats = 10_000uL)
        val answer = CompletableDeferred<Unit>()
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.doSuspendableAnswer {
            answer.await()
            Result.success(423uL)
        }
        sut.init(createSendUiState(amount = 9_000uL).copy(hardwareWalletId = HARDWARE_WALLET_ID))
        sut.onKeyPress("3")

        sut.validateCustomFee()
        sut.onKeyPress("0")
        answer.complete(Unit)

        assertEquals("30", sut.uiState.value.input)
        assertNotEquals(true, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a rate typed after another one was accepted has to be checked itself`() = test {
        sut.init(createSendUiState(amount = 10_000uL))
        sut.onKeyPress("3")
        sut.validateCustomFee()
        assertEquals(true, sut.uiState.value.shouldContinue)

        sut.onKeyPress("0")

        assertEquals("30", sut.uiState.value.input)
        assertEquals(false, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a custom rate the hardware wallet's coins can't cover isn't accepted, unlike one whose fee isn't known`() =
        test {
            stubHardwareWallet(balanceSats = 11_500uL)
            val hardware = createSendUiState(amount = 10_000uL).copy(hardwareWalletId = HARDWARE_WALLET_ID)
            val errors = listOf(HwInsufficientFundsError("Insufficient funds") to false, AppError("offline") to true)
            for ((error, isAccepted) in errors) {
                // One coin pays the lowest rate. A higher one takes a second coin, whose own fee the balance lacks.
                whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
                    if (it.getArgument<Long>(3) == 1L) Result.success(120uL) else Result.failure(error)
                }
                sut.init(hardware)
                sut.onKeyPress("9")

                sut.validateCustomFee()

                assertEquals(isAccepted, sut.uiState.value.shouldContinue, "$error")
            }
        }

    @Test
    fun `a preset the hardware wallet's coins can't cover can't be picked, unlike one whose fee isn't known`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            val isFast = it.getArgument<Long>(3) == 10L
            Result.failure(if (isFast) HwInsufficientFundsError("Insufficient funds") else AppError("offline"))
        }
        val fees = mapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 0L, FeeRate.SLOW to 500L, FeeRate.CUSTOM to 0L)

        sut.init(createSendUiState(fees = fees).copy(hardwareWalletId = HARDWARE_WALLET_ID))

        assertEquals(setOf(FeeRate.FAST), sut.uiState.value.disabledRates)
    }

    @Test
    fun `a preset tapped while it is checked is picked after that, unless the coins can't cover it`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        val fees = mapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 400L, FeeRate.SLOW to 300L, FeeRate.CUSTOM to 0L)
        for ((result, isPicked) in listOf<Pair<Result<ULong>, Boolean>>(
            Result.failure<ULong>(HwInsufficientFundsError("Insufficient funds")) to false,
            Result.success(9_000uL) to false,
            Result.success(500uL) to true,
            Result.failure<ULong>(AppError("offline")) to true,
        )) {
            val answer = CompletableDeferred<Unit>()
            whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
                answer.await()
                result
            }
            sut.init(createSendUiState(fees = fees).copy(hardwareWalletId = HARDWARE_WALLET_ID))

            sut.onSelectRate(FeeRate.FAST)
            assertEquals(setOf(FeeRate.FAST), sut.uiState.value.checkingRates)
            assertNull(sut.uiState.value.pickedRate)
            answer.complete(Unit)

            assertEquals(FeeRate.FAST.takeIf { isPicked }, sut.uiState.value.pickedRate, "$result")
            assertEquals(!isPicked, FeeRate.FAST in sut.uiState.value.disabledRates, "$result")
        }
    }

    @Test
    fun `a fee that gets no answer stops no payment, without a message`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            awaitCancellation()
        }
        val fees = mapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 400L, FeeRate.SLOW to 300L, FeeRate.CUSTOM to 0L)
        sut.init(createSendUiState(fees = fees).copy(hardwareWalletId = HARDWARE_WALLET_ID))

        ToastEventBus.events.test {
            sut.onSelectRate(FeeRate.FAST)
            advanceTimeBy(10_001)
            assertEquals(FeeRate.FAST, sut.uiState.value.pickedRate)

            sut.validateCustomFee()
            assertTrue(sut.uiState.value.isCheckingCustom)
            advanceTimeBy(10_001)
            assertEquals(true, sut.uiState.value.shouldContinue)
            assertFalse(sut.uiState.value.isCheckingCustom)
            expectNoEvents()
        }
    }

    @Test
    fun `a fee check ends after ten seconds also while the queue's work goes on`() = test {
        stubHardwareWallet(balanceSats = 20_000uL)
        // As in a service queue, whose work has a job of its own and ends only by itself
        val queue = Job()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            withContext(queue) { awaitCancellation() }
        }
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).doSuspendableAnswer {
            withContext(queue) { awaitCancellation() }
        }
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            withContext(queue) { awaitCancellation() }
        }
        val savings = createSendUiState(fees = uncheckedFast)
        val hardware = savings.copy(hardwareWalletId = HARDWARE_WALLET_ID)
        val everything = hardware.copy(hardwareAvailableSats = hardware.amount)
        for (state in listOf(savings, hardware, everything)) {
            sut.init(state)
            sut.onKeyPress("9")

            sut.validateCustomFee()
            assertTrue(sut.uiState.value.isCheckingCustom)
            sut.onSelectRate(FeeRate.FAST)
            advanceTimeBy(10_001)

            assertFalse(sut.uiState.value.isCheckingCustom)
            assertEquals(true, sut.uiState.value.shouldContinue)
            assertEquals(FeeRate.FAST, sut.uiState.value.pickedRate)
        }
        queue.cancel()
    }

    @Test
    fun `a fee of savings that can't be calculated shows no amount and refuses no rate`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        // As the repo: a placeholder, unless the caller wants none
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            if (it.getArgument<Boolean>(5)) Result.success(1_000uL) else Result.failure(AppError("offline"))
        }

        // Max fee = min(50k, 10k) = 10k, which is 10 sats per byte by the placeholder
        assertCustomRate(createSendUiState(amount = 90_000uL), rate = "20", fee = "", isAccepted = true)
    }

    @Test
    fun `a custom rate of savings isn't accepted when the node can't cover the lowest rate`() = test {
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()))
            .thenReturn(Result.failure(LdkError(NodeException.InsufficientFunds("insufficient funds"))))
        sut.init(createSendUiState(amount = 90_000uL))
        sut.onKeyPress("9")

        sut.validateCustomFee()

        assertEquals(false, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a custom rate isn't accepted when its fee isn't known but the lowest rate can't be covered`() = test {
        stubHardwareWallet(balanceSats = 10_050uL)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            val isLowest = it.getArgument<Long>(3) == 1L
            Result.failure(if (isLowest) HwInsufficientFundsError("Insufficient funds") else AppError("offline"))
        }
        sut.init(createSendUiState(amount = 10_000uL).copy(hardwareWalletId = HARDWARE_WALLET_ID))
        sut.onKeyPress("9")

        sut.validateCustomFee()

        assertEquals(false, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a fee looked up for a higher amount before doesn't disable a rate the lower one can pay`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            if (it.getArgument<Long>(2) == 1_000L) return@doSuspendableAnswer Result.success(500uL)
            answer.await()
            Result.failure(HwInsufficientFundsError("Insufficient funds"))
        }
        val fees = mapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 400L, FeeRate.SLOW to 300L, FeeRate.CUSTOM to 0L)
        val higher = createSendUiState(amount = 11_000uL, fees = fees).copy(hardwareWalletId = HARDWARE_WALLET_ID)
        sut.init(higher)

        sut.init(higher.copy(amount = 1_000uL))
        answer.complete(Unit)

        assertEquals(emptySet(), sut.uiState.value.disabledRates)
    }

    @Test
    fun `a total fee looked up for the amount before doesn't replace the one for the amount now`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        stubHardwareWallet(balanceSats = 100_000uL)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            if (it.getArgument<Long>(2) == 1_000L) return@doSuspendableAnswer Result.success(500uL)
            answer.await()
            Result.success(900uL)
        }
        val before = createSendUiState(amount = 11_000uL)
            .copy(hardwareWalletId = HARDWARE_WALLET_ID, speed = TransactionSpeed.Custom(3u))
        sut.init(before)

        sut.init(before.copy(amount = 1_000uL))
        assertEquals("500", sut.uiState.value.totalFeeText)
        answer.complete(Unit)

        assertEquals("500", sut.uiState.value.totalFeeText)
    }

    @Test
    fun `a check left with back doesn't accept the rate once the list shows again`() = test {
        stubHardwareWallet(balanceSats = 10_000uL)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            answer.await()
            Result.success(423uL)
        }
        val state = createSendUiState(amount = 9_000uL)
            .copy(hardwareWalletId = HARDWARE_WALLET_ID, speed = TransactionSpeed.Custom(3u))
        sut.init(state)
        sut.validateCustomFee()

        sut.init(state)
        answer.complete(Unit)

        assertEquals("3", sut.uiState.value.input)
        assertNotEquals(true, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a preset the coins can't cover is refused without asking to lower a custom fee`() = test {
        whenever(context.getString(R.string.wallet__max_possible_fee_rate)).thenReturn("too high")
        whenever(context.getString(R.string.wallet__max_possible_fee_rate_msg)).thenReturn("lower the custom fee")
        stubHardwareWallet(balanceSats = 11_500uL)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            answer.await()
            Result.failure(HwInsufficientFundsError("Insufficient funds"))
        }
        sut.init(createSendUiState(fees = uncheckedFast).copy(hardwareWalletId = HARDWARE_WALLET_ID))

        ToastEventBus.events.test {
            sut.onSelectRate(FeeRate.FAST)
            answer.complete(Unit)

            val toast = awaitItem()
            assertEquals("too high", toast.title)
            assertNull(toast.description)
        }
    }

    @Test
    fun `a preset rate read late doesn't replace the rate entered and checked meanwhile`() = test {
        stubHardwareWallet(balanceSats = 100_000uL)
        val settings = MutableSharedFlow<SettingsData>()
        whenever(settingsStore.data).thenReturn(settings)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            answer.await()
            Result.success(423uL)
        }
        sut.init(createSendUiState().copy(hardwareWalletId = HARDWARE_WALLET_ID))
        sut.onKeyPress("9")
        sut.validateCustomFee()

        settings.emit(SettingsData())
        answer.complete(Unit)

        assertEquals("9", sut.uiState.value.input)
        assertEquals(TransactionSpeed.Custom(9u), sut.uiState.value.custom)
        assertEquals(true, sut.uiState.value.shouldContinue)
    }

    @Test
    fun `a check of the rate shown before doesn't accept the preset rate read late`() = test {
        stubHardwareWallet(balanceSats = 100_000uL)
        val state = createSendUiState().copy(hardwareWalletId = HARDWARE_WALLET_ID)
        sut.init(state.copy(speed = TransactionSpeed.Custom(9u)))
        val settings = MutableSharedFlow<SettingsData>()
        whenever(settingsStore.data).thenReturn(settings)
        val answer = CompletableDeferred<Unit>()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            answer.await()
            Result.success(423uL)
        }
        sut.init(state)
        sut.validateCustomFee()

        settings.emit(SettingsData())
        answer.complete(Unit)

        assertEquals("2", sut.uiState.value.input)
        assertNotEquals(true, sut.uiState.value.shouldContinue)
        assertFalse(sut.uiState.value.isCheckingCustom)
    }

    @Test
    fun `a tapped preset waits in the state until its check ends`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        for (result in listOf(
            Result.success(500uL),
            Result.failure<ULong>(HwInsufficientFundsError("Insufficient funds")),
        )) {
            val answer = CompletableDeferred<Unit>()
            whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
                answer.await()
                result
            }
            sut.init(createSendUiState(fees = uncheckedFast).copy(hardwareWalletId = HARDWARE_WALLET_ID))

            sut.onSelectRate(FeeRate.FAST)
            assertEquals(FeeRate.FAST, sut.uiState.value.waitingRate)
            answer.complete(Unit)

            assertNull(sut.uiState.value.waitingRate, "$result")
        }
    }

    @Test
    fun `a tapped preset stops waiting after ten seconds, even while the settings aren't read`() = test {
        stubHardwareWallet(balanceSats = 11_500uL)
        whenever(settingsStore.data).thenReturn(MutableSharedFlow())
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).doSuspendableAnswer {
            awaitCancellation()
        }
        sut.init(createSendUiState(fees = uncheckedFast).copy(hardwareWalletId = HARDWARE_WALLET_ID))

        sut.onSelectRate(FeeRate.FAST)
        assertEquals(FeeRate.FAST, sut.uiState.value.waitingRate)
        advanceTimeBy(10_001)

        assertNull(sut.uiState.value.waitingRate)
        assertEquals(FeeRate.FAST, sut.uiState.value.pickedRate)
    }

    @Test
    fun `a custom rate of savings goes by its own fee when no change is left`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        whenever(walletRepo.balanceState).thenReturn(MutableStateFlow(BalanceState(totalOnchainSats = 2_000uL)))
        // One coin of 2,000, whose change would be below the minimum from 6 sats per byte on
        var feeAt: (ULong) -> ULong = { if (it < 6uL) 141uL * it else 1_080uL }
        stubSavingsFee { feeAt(it) }
        val withChange = createSendUiState(amount = 920uL)
        assertCustomRate(withChange, rate = "5", fee = "705", isAccepted = true)
        assertCustomRate(withChange, rate = "6", fee = "1080", isAccepted = false)

        whenever(walletRepo.balanceState).thenReturn(MutableStateFlow(BalanceState(totalOnchainSats = 10_300uL)))
        feeAt = { 300uL }
        assertCustomRate(createSendUiState(amount = 10_000uL), rate = "2", fee = "300", isAccepted = true)
    }

    @Test
    fun `a custom rate of savings goes by the coins that pay at it`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        val small = SpendableUtxo(OutPoint("aa".repeat(32), 0u), 11_000uL)
        val large = SpendableUtxo(OutPoint("bb".repeat(32), 0u), 89_000uL)
        whenever(lightningRepo.determineUtxosToSpend(10_000uL, 9uL)).thenReturn(listOf(large))
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            if (it.getArgument<List<SpendableUtxo>>(3) == listOf(large)) {
                Result.success(1_269uL)
            } else {
                Result.failure(LdkError(NodeException.InsufficientFunds("insufficient funds")))
            }
        }
        val state = createSendUiState(amount = 10_000uL).copy(selectedUtxos = persistentListOf(small))

        assertCustomRate(state, rate = "9", fee = "1269", isAccepted = true)

        // Coins the user picked stay at any rate
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))
        assertCustomRate(state, rate = "9", fee = "", isAccepted = false)
    }

    @Test
    fun `the total of the rate or payment before doesn't show while the next one is looked up`() = test {
        whenever(context.getString(R.string.wallet__send_fee_total)).thenReturn("{feeSats}")
        val answers = mutableListOf<CompletableDeferred<ULong>>()
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            Result.success(CompletableDeferred<ULong>().also { answer -> answers += answer }.await())
        }
        val state = createSendUiState().copy(speed = TransactionSpeed.Custom(3u))
        sut.init(state)
        answers.last().complete(423uL)
        assertEquals("423", sut.uiState.value.totalFeeText)

        sut.onKeyPress("9")
        assertEquals("", sut.uiState.value.totalFeeText)
        answers.last().complete(1_269uL)
        assertEquals("1269", sut.uiState.value.totalFeeText)

        sut.init(state.copy(amount = 20_000uL))
        assertEquals("", sut.uiState.value.totalFeeText)
        answers.last().complete(500uL)
        assertEquals("500", sut.uiState.value.totalFeeText)
    }

    private fun stubSavingsFee(feeAt: (ULong) -> ULong) {
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()) }.doSuspendableAnswer {
            Result.success(feeAt(it.getArgument<TransactionSpeed.Custom>(2).satsPerVByte.toULong()))
        }
    }

    private fun assertCustomRate(state: SendUiState, rate: String, fee: String, isAccepted: Boolean) {
        sut.init(state)
        rate.forEach { sut.onKeyPress("$it") }
        assertEquals(fee, sut.uiState.value.totalFeeText, rate)
        sut.validateCustomFee()
        assertEquals(isAccepted, sut.uiState.value.shouldContinue, rate)
    }

    private fun stubHardwareWallet(balanceSats: ULong) {
        hwWallets.value = persistentListOf(
            HwWallet(
                id = HARDWARE_WALLET_ID,
                name = "Trezor",
                model = "Safe 7",
                transportType = TransportType.USB,
                isConnected = false,
                balanceSats = balanceSats,
                activities = persistentListOf(),
                fundingBalanceSats = balanceSats,
            )
        )
    }

    @Test
    fun `validateCustomFee should return false when exceeding max rate`() = test {
        stubSavingsFee { it * fee }
        sut.init(createSendUiState())
        sut.onKeyPress(KEY_DELETE)
        sut.onKeyPress("1")
        sut.onKeyPress("0")
        sut.onKeyPress("0")

        sut.validateCustomFee()

        assertFalse(sut.uiState.value.shouldContinue == true)
    }

    @Test
    fun `validateCustomFee should return false when fee is below minimum rate`() = test {
        sut.init(createSendUiState())
        sut.onKeyPress(KEY_DELETE)
        sut.onKeyPress("1")

        sut.validateCustomFee()

        assertFalse(sut.uiState.value.shouldContinue == true)
    }

    @Test
    fun `validateCustomFee should return true when fee calculation fails (999 fallback)`() = test {
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()))
            .thenReturn(Result.success(0uL))
        sut.init(createSendUiState())
        sut.onKeyPress(KEY_DELETE)
        sut.onKeyPress("9")
        sut.onKeyPress("9")
        sut.onKeyPress("9")

        sut.validateCustomFee()

        assertTrue(sut.uiState.value.shouldContinue == true)
    }

    private fun createSendUiState(
        amount: ULong = 10_000uL,
        address: String = "address",
        fees: Map<FeeRate, Long> = mapOf(
            FeeRate.FAST to 4_000L,
            FeeRate.NORMAL to 3_000L,
            FeeRate.SLOW to 2_000L,
            FeeRate.CUSTOM to 0L
        ),
    ) = SendUiState(
        amount = amount,
        selectedUtxos = persistentListOf(),
        address = address,
        speed = TransactionSpeed.Medium,
        feeRates = FeeRates(fast = 10u, mid = 5u, slow = 2u),
        onchainFeeUi = OnchainFeeUi(estimates = fees.toImmutableMap()),
    )
}
