package to.bitkit.ui.screens.wallets.send

import android.content.Context
import com.synonym.bitkitcore.FeeRates
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.BalanceState
import to.bitkit.models.FeeRate
import to.bitkit.models.TransactionSpeed
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.KEY_DELETE
import to.bitkit.viewmodels.OnchainFeeUi
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendFeeViewModelTest : BaseUnitTest() {

    private lateinit var sut: SendFeeViewModel
    private val lightningRepo: LightningRepo = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val walletRepo: WalletRepo = mock()
    private val settingsStore: SettingsStore = mock()
    private val context: Context = mock()

    private val balance = 100_000uL
    private val fee = 1_000uL

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("text")

        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), any()) }
            .thenReturn(Result.success(fee))

        whenever(walletRepo.balanceState)
            .thenReturn(MutableStateFlow(BalanceState(totalOnchainSats = balance)))

        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        sut = SendFeeViewModel(lightningRepo, currencyRepo, walletRepo, settingsStore, context)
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
        fun state(amount: ULong) = createSendUiState(amount = amount, fees = fees).let {
            it.copy(
                hardwareWalletId = "hardware",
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
        // Of 50,000, what it can send at the fast speed, whose estimate failed
        for (sats in listOf(null, 0L)) {
            val state = createSendUiState(amount = 49_700uL, fees = fees).let {
                it.copy(
                    hardwareWalletId = "hardware",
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
    fun `validateCustomFee should return false when exceeding max rate`() = test {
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
