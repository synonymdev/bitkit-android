package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import app.cash.turbine.test
import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.BalanceState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPaymentConfirmation
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestSheetViewModelTest : BaseUnitTest() {
    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests>()
    private val walletRepo = mock<WalletRepo> {
        on { balanceState } doReturn MutableStateFlow(BalanceState(maxSendLightningSats = 100_000uL))
        on { getOnchainAddress() } doReturn ""
    }
    private val lightningRepo = mock<LightningRepo>()
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) }
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }
    private val sparkRepo = mock<SparkRepo>()

    private val request = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { 1 }),
        payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        amount = Amount("btc", "0.00025"),
        note = "Dinner",
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )

    private fun createSut() = PaymentRequestSheetViewModel(
        context = context,
        requests = requests,
        walletRepo = walletRepo,
        lightningRepo = lightningRepo,
        settingsStore = settingsStore,
        usdtRail = mock<PaykitUsdtLiveRail>(),
        sparkRepo = sparkRepo,
        pubkyRepo = pubkyRepo,
    )

    private fun confirmation(): PaykitPaymentConfirmation {
        val refusal = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.Blocked>() }
        return checkNotNull(PaykitPaymentConfirmation.from(refusal))
    }

    @Test
    fun `pays from spending with a lightning plan for the request's sats`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        whenever(requests.pay(any(), any(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.effects.test {
            sut.pay()
            advanceUntilIdle()
            assertEquals(PaymentRequestSheetEffect.Close, awaitItem())
        }
        verify(requests).pay(
            request.id,
            PaykitPaymentPlan.spending(sats = 25_000uL, onchainFeeCapSats = null),
            emptyList(),
        )
    }

    @Test
    fun `spending carries the spark withdrawal fee quoted to the wallet's own address`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        whenever(walletRepo.getOnchainAddress()).thenReturn("bcrt1qown")
        whenever(sparkRepo.canSend(25_000uL)).thenReturn(true)
        whenever(sparkRepo.withdrawalFeeSats("bcrt1qown", 25_000uL)).thenReturn(Result.success(300uL))
        val sut = createSut()

        sut.load(request)
        advanceUntilIdle()

        assertEquals(300uL, sut.uiState.value.spendingOnchainFeeSats)
        assertEquals(
            PaykitPaymentPlan.spending(sats = 25_000uL, onchainFeeCapSats = 300uL),
            sut.uiState.value.plan,
        )
    }

    @Test
    fun `pays from savings with the default speed's fee rate`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(requests.pay(any(), any(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        sut.pay()
        advanceUntilIdle()

        verify(requests).pay(
            request.id,
            PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 25_000uL, satsPerVbyte = 7u),
            emptyList(),
        )
    }

    @Test
    fun `a confirmed refusal pays again with every refusal said yes to`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        val first = confirmation()
        val second = confirmation()
        whenever(requests.pay(any(), any(), any())).thenReturn(
            PaykitPayResult.NeedsConfirmation(first),
            PaykitPayResult.NeedsConfirmation(second),
            PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")),
        )
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        assertEquals(first, sut.uiState.value.confirmation)
        sut.confirmPay()
        advanceUntilIdle()
        assertEquals(second, sut.uiState.value.confirmation)
        sut.confirmPay()
        advanceUntilIdle()

        assertNull(sut.uiState.value.confirmation)
        val confirmed = argumentCaptor<List<PaymentRefusal>>()
        verify(requests, times(3)).pay(eq(request.id), any(), confirmed.capture())
        assertEquals(
            listOf(emptyList(), listOf(first.refusal), listOf(first.refusal, second.refusal)),
            confirmed.allValues,
        )
    }

    @Test
    fun `decline declines the request and closes the sheet`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.effects.test {
            sut.decline()
            advanceUntilIdle()
            assertEquals(PaymentRequestSheetEffect.Close, awaitItem())
        }
        verify(requests).decline(request.id)
    }

    @Test
    fun `a request larger than the spending balance defaults to savings`() {
        val option = PaymentRequestSheetViewModel.defaultOption(request, spendingSats = 1_000uL)

        assertEquals(PaymentRequestPayOption.SAVINGS, option)
    }
}
