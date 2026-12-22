package to.bitkit.ui.screens.wallets.send

import android.content.Context
import app.cash.turbine.test
import com.synonym.paykit.PaymentOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.models.BalanceState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitPublicEndpoint
import to.bitkit.services.paykit.PaykitSavingsFee
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPayOption
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactPaymentViewModelTest : BaseUnitTest() {
    companion object {
        private const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private val LIGHTNING = PaykitPublicEndpoint(ByteArray(4) { 1 }, PaykitBitcoin.LIGHTNING_BOLT11, "lnbc1")
        private val ONCHAIN = PaykitPublicEndpoint(
            ByteArray(4) { 1 },
            PaykitBitcoin.onchainIdentifiers().first(),
            "bcrt1q",
        )
        private val USDT = PaykitPublicEndpoint(ByteArray(4) { 1 }, "usdt-arbitrum-address", "0xabc")

        // What the fee is quoted to, as the payee's address isn't known yet.
        private val OUTPUT = PaykitSavingsFee.placeholderAddress(Env.network)
    }

    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests>()
    private val walletRepo = mock<WalletRepo> {
        on { balanceState } doReturn MutableStateFlow(BalanceState(maxSendLightningSats = 100_000uL))
        on { getOnchainAddress() } doReturn ""
    }
    private val lightningRepo = mock<LightningRepo>()
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) }
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }
    private val rails = mock<PaykitLivePaymentRails>()

    private fun createSut() = ContactPaymentViewModel(
        context = context,
        requests = requests,
        walletRepo = walletRepo,
        lightningRepo = lightningRepo,
        settingsStore = settingsStore,
        rails = rails,
        pubkyRepo = pubkyRepo,
    )

    private suspend fun reviewing(sats: ULong = 25_000uL): ContactPaymentViewModel {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_071uL)
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(sats)
        return sut
    }

    @Test
    fun `the same public endpoint from two of the payee's apps has two keys`() {
        val other = PaykitPublicEndpoint(ByteArray(4) { 2 }, LIGHTNING.identifier, LIGHTNING.payload)

        assertNotEquals(LIGHTNING.key, other.key)
    }

    @Test
    fun `pays the contact's private list from spending and closes`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = reviewing()
        advanceUntilIdle()
        assertEquals(ContactPaymentStep.REVIEW, sut.uiState.value.step)
        assertEquals(PaymentRequestPayOption.SPENDING, sut.uiState.value.option)

        sut.effects.test {
            sut.pay()
            advanceUntilIdle()
            assertEquals(ContactPaymentEffect.Close, awaitItem())
        }
        verify(requests).payContact(
            PUBLIC_KEY,
            PaykitPaymentPlan.spending(25_000uL, onchainFeeCapSats = null),
            null,
            emptyList(),
        )
    }

    @Test
    fun `with the PIN on for payments the contact is paid only once the check passes`() = test {
        whenever(settingsStore.data).thenReturn(
            flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true))
        )
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = reviewing()
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.authorization)
        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())

        sut.onAuthorized()
        advanceUntilIdle()
        assertNull(sut.uiState.value.authorization)
        verify(requests).payContact(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a fee quote or balance tap while the PIN is open pays the reviewed plan and Back stays on review`() = test {
        whenever(settingsStore.data)
            .thenReturn(flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)))
        val fee = CompletableDeferred<PaykitSpendingQuote>()
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL)).doSuspendableAnswer { fee.await() }
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = reviewing()
        advanceUntilIdle()

        sut.pay()
        assertTrue(sut.back())
        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        advanceUntilIdle()
        fee.complete(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
        advanceUntilIdle()
        sut.onAuthorized()
        advanceUntilIdle()

        assertEquals(300uL, sut.uiState.value.spendingOnchainFeeSats)
        assertEquals(ContactPaymentStep.REVIEW, sut.uiState.value.step)
        assertEquals(PaymentRequestPayOption.SPENDING, sut.uiState.value.option)
        verify(requests).payContact(
            PUBLIC_KEY,
            PaykitPaymentPlan.spending(25_000uL, onchainFeeCapSats = null),
            null,
            emptyList(),
        )
    }

    @Test
    fun `a public Lightning endpoint shows no on-chain fee, even from a quote that lands after it`() = test {
        val fee = CompletableDeferred<PaykitSpendingQuote>()
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL)).doSuspendableAnswer { fee.await() }
        val sut = reviewing()
        advanceUntilIdle()

        sut.selectPublicEndpoint(LIGHTNING)
        fee.complete(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
        advanceUntilIdle()

        assertEquals(PaymentRequestPayOption.SPENDING, sut.uiState.value.option)
        assertNull(sut.uiState.value.spendingOnchainFeeSats)
    }

    @Test
    fun `spending carries the quoted withdrawal fee so an on-chain endpoint is paid within it`() = test {
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL))
            .thenReturn(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
        val sut = reviewing()
        advanceUntilIdle()

        assertEquals(300uL, sut.uiState.value.spendingOnchainFeeSats)
        assertEquals(PaykitPaymentPlan.spending(25_000uL, onchainFeeCapSats = 300uL), sut.uiState.value.plan)
    }

    @Test
    fun `an amount above the spending balance pays from savings at the default speed's rate`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        verify(requests).payContact(
            PUBLIC_KEY,
            PaykitPaymentPlan(
                PaykitMethodAttempt.Rail.ONCHAIN,
                amountSats = 200_000uL,
                satsPerVbyte = 7u,
                savingsFeeCapSats = 1_071uL,
            ),
            null,
            emptyList(),
        )
    }

    @Test
    fun `the coins whose fee was shown pay the contact, whatever a new selection would pick`() = test {
        val first = SpendableUtxo(OutPoint("aa".repeat(32), 0u), 300_000uL)
        val second = SpendableUtxo(OutPoint("bb".repeat(32), 1u), 300_000uL)
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(first), listOf(first, second))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 200_000uL, 7uL, listOf(first)))
            .thenReturn(Result.success(1_071uL))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 200_000uL, 7uL, listOf(first, second)))
            .thenReturn(Result.success(1_547uL))
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(first, second)))
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        verify(requests).payContact(
            eq(PUBLIC_KEY),
            argThat { savingsFeeCapSats == 1_071uL && coins == listOf(first.outpoint) },
            anyOrNull(),
            any(),
        )
    }

    @Test
    fun `a savings fee above the one shown pays nothing and shows the new fee`() = test {
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()
        // Shown once the amount is confirmed: the quote from the inputs coin selection picks.
        assertEquals(1_071uL, sut.uiState.value.estimatedFeeSats)

        stubSavingsFee(1_271uL)
        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertEquals(1_271uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `after a higher savings fee is shown a second pay is sent held to it`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()
        stubSavingsFee(1_271uL)
        sut.pay()
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        verify(requests).payContact(
            eq(PUBLIC_KEY),
            argThat { savingsFeeCapSats == 1_271uL },
            anyOrNull(),
            any(),
        )
    }

    @Test
    fun `a savings fee that can't be quoted now pays nothing and keeps the shown fee for a retry`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node restarting")))

        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertEquals(1_071uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)

        stubSavingsFee(1_071uL)
        sut.pay()
        advanceUntilIdle()
        verify(requests).payContact(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a savings fee unquoted when the review opened leaves pay on and quoting failing again pays nothing`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node starting")))
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()
        assertNull(sut.uiState.value.savingsFeeSats)
        // With the rate known but no quote, no fee is shown and no plan is staged until Pay quotes one.
        assertNull(sut.uiState.value.estimatedFeeSats)
        assertNull(sut.uiState.value.plan)
        assertTrue(sut.uiState.value.canPay)

        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertNull(sut.uiState.value.savingsFeeSats)
        assertFalse(sut.uiState.value.isPaying)
        assertTrue(sut.uiState.value.canPay)
    }

    @Test
    fun `a fee quote pay started stops when another contact loads`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(null)
        var isHanging = false
        var isQuoteEnded = false
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            if (!isHanging) return@doSuspendableAnswer Result.failure(IllegalStateException("node starting"))
            try {
                awaitCancellation()
            } finally {
                isQuoteEnded = true
            }
        }
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()

        isHanging = true
        sut.pay()
        advanceUntilIdle()
        isHanging = false
        sut.load(PUBLIC_KEY.replaceFirst('3', '4'))
        advanceUntilIdle()

        assertTrue(isQuoteEnded)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `a fee rate still loading when pay quotes the fee never lands over what pay quoted`() = test {
        val openRate = CompletableDeferred<Result<ULong>>()
        var rateCalls = 0
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).doSuspendableAnswer {
            if (rateCalls++ == 0) openRate.await() else Result.success(7uL)
        }
        stubSavingsFee(1_071uL)
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        stubSavingsFee(1_271uL)
        openRate.complete(Result.success(5uL))
        advanceUntilIdle()

        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertEquals(7u, sut.uiState.value.satsPerVbyte)
        assertEquals(1_071uL, sut.uiState.value.savingsFeeSats)
    }

    @Test
    fun `pay after a failed fee rate and quote fetches the rate and shows the fee without paying`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("offline")), Result.success(7uL))
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()
        assertNull(sut.uiState.value.plan)
        assertTrue(sut.uiState.value.canPay)

        stubSavingsFee(1_071uL)
        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertEquals(7u, sut.uiState.value.satsPerVbyte)
        assertEquals(1_071uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `a second pay after the fee was quoted on pay is sent held to it`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node starting")))
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(PUBLIC_KEY)
        sut.setAmount(200_000uL)
        advanceUntilIdle()
        stubSavingsFee(1_071uL)
        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())

        sut.pay()
        advanceUntilIdle()

        verify(requests).payContact(
            eq(PUBLIC_KEY),
            argThat { savingsFeeCapSats == 1_071uL },
            anyOrNull(),
            any(),
        )
    }

    @Test
    fun `a savings fee that rose before pay shows the new fee instead of asking for the PIN`() = test {
        whenever(settingsStore.data).thenReturn(
            flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true))
        )
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()

        stubSavingsFee(1_271uL)
        sut.pay()
        advanceUntilIdle()

        assertNull(sut.uiState.value.authorization)
        assertEquals(1_271uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)
        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a savings fee that rose while the PIN was open pays nothing and shows the new fee`() = test {
        whenever(settingsStore.data).thenReturn(
            flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true))
        )
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()
        sut.pay()
        advanceUntilIdle()

        stubSavingsFee(1_271uL)
        sut.onAuthorized()
        advanceUntilIdle()

        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        assertEquals(1_271uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `a lower fee quoted before the PIN still pays a fee up to the one shown after it`() = test {
        whenever(settingsStore.data).thenReturn(
            flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true))
        )
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = reviewing(sats = 200_000uL)
        advanceUntilIdle()
        stubSavingsFee(900uL)
        sut.pay()
        advanceUntilIdle()

        stubSavingsFee(1_000uL)
        sut.onAuthorized()
        advanceUntilIdle()

        verify(requests).payContact(
            eq(PUBLIC_KEY),
            argThat { savingsFeeCapSats == 1_071uL },
            anyOrNull(),
            any(),
        )
    }

    @Test
    fun `a contact waiting for its list offers its payable public endpoints, lightning first`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Refused("waiting_for_list"))
        whenever(requests.publicEndpoints(PUBLIC_KEY)).thenReturn(listOf(USDT, ONCHAIN, LIGHTNING))
        val sut = reviewing()
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(ContactPaymentStep.PUBLIC_ENDPOINTS, state.step)
        assertEquals(listOf(LIGHTNING, ONCHAIN), state.publicEndpoints)
        assertFalse(state.isClockBehind)
    }

    @Test
    fun `a picked public endpoint sets its rail and is paid only after review`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = reviewing()
        advanceUntilIdle()

        sut.selectPublicEndpoint(ONCHAIN)
        assertEquals(ContactPaymentStep.REVIEW, sut.uiState.value.step)
        assertEquals(PaymentRequestPayOption.SAVINGS, sut.uiState.value.option)
        verify(requests, never()).payContact(any(), any(), anyOrNull(), any())
        sut.pay()
        advanceUntilIdle()

        verify(requests).payContact(
            PUBLIC_KEY,
            PaykitPaymentPlan(
                PaykitMethodAttempt.Rail.ONCHAIN,
                amountSats = 25_000uL,
                satsPerVbyte = 7u,
                savingsFeeCapSats = 1_071uL,
            ),
            ONCHAIN,
            emptyList(),
        )
    }

    @Test
    fun `no payable public endpoint keeps the review and reads no more`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Refused("no_destination"))
        whenever(requests.publicEndpoints(PUBLIC_KEY)).thenReturn(listOf(USDT))
        val sut = reviewing()
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        assertEquals(ContactPaymentStep.REVIEW, sut.uiState.value.step)
        assertTrue(sut.uiState.value.publicEndpoints.isEmpty())
    }

    @Test
    fun `a refused public endpoint payment offers no other endpoints`() = test {
        whenever(requests.payContact(any(), any(), anyOrNull(), any()))
            .thenReturn(PaykitPayResult.Refused("waiting_for_list"))
        val sut = reviewing()
        advanceUntilIdle()
        sut.selectPublicEndpoint(LIGHTNING)

        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).publicEndpoints(any())
        assertEquals(ContactPaymentStep.REVIEW, sut.uiState.value.step)
    }

    @Test
    fun `back steps from public endpoints to review to amount, then leaves`() = test {
        val sut = reviewing()
        advanceUntilIdle()
        sut.selectPublicEndpoint(LIGHTNING)

        assertTrue(sut.back())
        assertEquals(ContactPaymentStep.AMOUNT, sut.uiState.value.step)
        assertFalse(sut.back())
        sut.setAmount(1_000uL)
        assertNull(sut.uiState.value.publicEndpoint)
    }

    @Test
    fun `only the refusals that leave public endpoints offer them`() {
        assertTrue(ContactPaymentRefusal.offersPublicEndpoints("waiting_for_list"))
        assertTrue(ContactPaymentRefusal.offersPublicEndpoints(ContactPaymentRefusal.CLOCK_BEHIND))
        assertTrue(ContactPaymentRefusal.offersPublicEndpoints("no_destination"))
        assertFalse(ContactPaymentRefusal.offersPublicEndpoints("cancelled"))
    }

    private suspend fun stubSavingsFee(feeSats: ULong) {
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(null)
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(feeSats))
    }
}
