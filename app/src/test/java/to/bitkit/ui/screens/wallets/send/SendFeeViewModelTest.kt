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
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.BalanceState
import to.bitkit.models.FeeRate
import to.bitkit.models.TransactionSpeed
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.KEY_DELETE
import to.bitkit.viewmodels.OnchainFeeUi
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
    fun `coins the user picked limit the fee to what they leave`() = test {
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(coinSelectAuto = false)))

        // The coins leave 3,000 sats, the balance 90,000
        sut.init(createSendUiState().copy(selectedUtxos = persistentListOf(coin(13_000uL))))

        assertEquals(setOf(FeeRate.FAST), sut.uiState.value.disabledRates)
        sut.onKeyPress("4")
        sut.validateCustomFee()
        assertFalse(sut.uiState.value.shouldContinue == true, "4 sat/vB cost 4,000")
    }

    @Test
    fun `coins picked automatically limit no fee`() = test {
        sut.init(createSendUiState().copy(selectedUtxos = persistentListOf(coin(13_000uL))))

        assertEquals(emptySet(), sut.uiState.value.disabledRates)
        sut.onKeyPress("4")
        sut.validateCustomFee()
        assertTrue(sut.uiState.value.shouldContinue == true)
    }

    private fun coin(sats: ULong) = OnchainUtxo(OnchainOutpoint(txid = "coin", vout = 0u), valueSats = sats)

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
    fun `a rate the wallet asked for can be chosen above the limit, and none above that rate`() = test {
        // The balance leaves 20,000 sats, which is 20 sat/vB
        sut.init(createSendUiState(amount = 80_000uL).copy(minFeeRate = 45uL))
        assertEquals("45", sut.uiState.value.input)
        sut.validateCustomFee()
        assertTrue(sut.uiState.value.shouldContinue == true)

        sut.onKeyPress("4")
        sut.onKeyPress("6")
        sut.validateCustomFee()
        assertTrue(sut.uiState.value.shouldContinue == false)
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

    @Test
    fun `a fee that is not known refuses no custom rate and is not shown`() = test {
        whenever { lightningRepo.calculateTotalFee(any(), any(), any(), any(), any(), eq(false)) }
            .thenReturn(Result.failure(IllegalStateException("too many unconfirmed ancestors")))
        // The balance leaves 500 sats, less than the 1,000 a guess would ask for
        sut.init(createSendUiState(amount = 99_500uL))
        sut.onKeyPress("9")

        sut.validateCustomFee()

        assertEquals("", sut.uiState.value.totalFeeText)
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
