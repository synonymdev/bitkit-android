package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import app.cash.turbine.test
import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.models.BalanceState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitSavingsFee
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.PaykitUsdtQuote
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestSheetViewModelTest : BaseUnitTest() {
    companion object {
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
    private val usdtRail = mock<PaykitUsdtLiveRail>()
    private val usdtEnabled = MutableStateFlow(true)
    private val usdtPreferences = mock<UsdtPreferencesRepo> { on { enabled } doReturn usdtEnabled }
    private val usdtRepo = mock<UsdtRepo>()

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
        usdtRail = usdtRail,
        rails = rails,
        usdtPreferences = usdtPreferences,
        usdtRepo = usdtRepo,
        pubkyRepo = pubkyRepo,
    )

    private suspend fun stubSavingsFee(feeSats: ULong) {
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(null)
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(feeSats))
    }

    @Test
    fun `pays from spending with a lightning plan for the request's sats`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isFinished)
        verify(requests).pay(
            request.id,
            PaykitPaymentPlan.spending(sats = 25_000uL, onchainFeeCapSats = null),
            null,
        )
    }

    @Test
    fun `a usdt request quotes its fee to the stand-in address and caps the plan by it`() = test {
        whenever(usdtRail.quote(any(), any())).thenReturn(
            PaykitUsdtQuote(
                id = "quote",
                units = 5_000_000uL,
                maximumFee = 40_000uL,
                recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
                isArbitrum = true,
                expiresAtSeconds = 0,
            )
        )
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()

        verify(usdtRail).quote(PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS, 5_000_000uL)
        verify(usdtRail, never()).ownAddress()
        assertEquals(40_000uL, sut.uiState.value.usdtFeeCap)
        assertEquals(40_000uL, sut.uiState.value.plan?.usdtFeeCap)
    }

    @Test
    fun `a usdt fee unquoted when the sheet opened is quoted on pay and shown before anything is paid`() = test {
        val quote = PaykitUsdtQuote(
            id = "quote",
            units = 5_000_000uL,
            maximumFee = 40_000uL,
            recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
            isArbitrum = true,
            expiresAtSeconds = 0,
        )
        var isQuotable = false
        whenever(usdtRail.quote(any(), any())).doSuspendableAnswer {
            if (isQuotable) quote else error("down")
        }
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()
        assertNull(sut.uiState.value.usdtFeeCap)
        assertTrue(sut.uiState.value.canPay)

        sut.pay()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isPaying)
        assertNull(sut.uiState.value.usdtFeeCap)

        isQuotable = true
        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(40_000uL, sut.uiState.value.usdtFeeCap)

        sut.pay()
        advanceUntilIdle()
        verify(requests).pay(eq(request.id), any(), anyOrNull())
    }

    @Test
    fun `a usdt fee still quoting from the open stops when pay quotes it, so only pay's quote lands`() = test {
        val quote = PaykitUsdtQuote(
            id = "quote",
            units = 5_000_000uL,
            maximumFee = 40_000uL,
            recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
            isArbitrum = true,
            expiresAtSeconds = 0,
        )
        var quoteCalls = 0
        var isOpenQuoteEnded = false
        whenever(usdtRail.quote(any(), any())).doSuspendableAnswer {
            if (quoteCalls++ > 0) return@doSuspendableAnswer quote
            try {
                awaitCancellation()
            } finally {
                isOpenQuoteEnded = true
            }
        }
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()
        assertFalse(isOpenQuoteEnded)

        sut.pay()
        advanceUntilIdle()

        assertTrue(isOpenQuoteEnded)
        assertFalse(sut.uiState.value.isPaying)
        assertEquals(40_000uL, sut.uiState.value.usdtFeeCap)
        verify(requests, never()).pay(any(), any(), anyOrNull())
    }

    @Test
    fun `a usdt fee quote pay started stops when another request loads`() = test {
        var quoteCalls = 0
        var isPayQuoteEnded = false
        whenever(usdtRail.quote(any(), any())).doSuspendableAnswer {
            if (quoteCalls++ == 0) error("down")
            try {
                awaitCancellation()
            } finally {
                isPayQuoteEnded = true
            }
        }
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isPaying)
        sut.load(request.copy(id = RequestId(ByteArray(32), ByteArray(32) { 2 })))
        advanceUntilIdle()

        assertTrue(isPayQuoteEnded)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `a usdt request with USDT off offers to turn it on, and reviews only after a USDT refresh completes`() = test {
        usdtEnabled.value = false
        whenever(usdtRail.quote(any(), any())).thenReturn(
            PaykitUsdtQuote(
                id = "quote",
                units = 5_000_000uL,
                maximumFee = 40_000uL,
                recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
                isArbitrum = true,
                expiresAtSeconds = 0,
            ),
        )
        whenever(usdtPreferences.setEnabled(true)).thenReturn(Result.success(Unit))
        val refresh = CompletableDeferred<Result<Unit>>()
        whenever(usdtRepo.refresh(history = false, force = true)).doSuspendableAnswer { refresh.await() }
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()
        assertEquals(false, sut.uiState.value.isUsdtEnabled)
        verify(usdtRail, never()).quote(any(), any())

        sut.enableUsdt()
        advanceUntilIdle()
        verify(usdtPreferences).setEnabled(true)
        assertEquals(false, sut.uiState.value.isUsdtEnabled)
        assertNull(sut.uiState.value.plan)

        refresh.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.isUsdtEnabled)
        assertEquals(40_000uL, sut.uiState.value.plan?.usdtFeeCap)
    }

    @Test
    fun `a usdt request offers pay only once the USDT setting is read as on`() = test {
        val setting = CompletableDeferred<Boolean>()
        whenever(usdtPreferences.enabled).thenReturn(flow { emit(setting.await()) })
        whenever(usdtRail.quote(any(), any())).thenReturn(
            PaykitUsdtQuote(
                id = "quote",
                units = 5_000_000uL,
                maximumFee = 40_000uL,
                recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
                isArbitrum = true,
                expiresAtSeconds = 0,
            ),
        )
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isUsdtEnabled)
        verify(usdtRail, never()).quote(any(), any())

        setting.complete(true)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isUsdtEnabled)
        assertEquals(40_000uL, sut.uiState.value.usdtFeeCap)
    }

    @Test
    fun `a usdt refresh that fails after turning USDT on leaves the request unreviewed`() = test {
        usdtEnabled.value = false
        whenever(usdtPreferences.setEnabled(true)).thenReturn(Result.success(Unit))
        whenever(usdtRepo.refresh(history = false, force = true)).thenReturn(Result.failure(Exception("down")))
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()

        sut.enableUsdt()
        advanceUntilIdle()

        assertEquals(false, sut.uiState.value.isUsdtEnabled)
        assertEquals(false, sut.uiState.value.isEnablingUsdt)
        verify(usdtRail, never()).quote(any(), any())
    }

    @Test
    fun `a USDT setting read landing after USDT is turned on waits for the refresh before the review`() = test {
        val setting = CompletableDeferred<Boolean>()
        whenever(usdtPreferences.enabled).thenReturn(flow { emit(setting.await()) })
        whenever(usdtPreferences.setEnabled(true)).thenReturn(Result.success(Unit))
        val refresh = CompletableDeferred<Result<Unit>>()
        whenever(usdtRepo.refresh(history = false, force = true)).doSuspendableAnswer { refresh.await() }
        whenever(usdtRail.quote(any(), any())).thenReturn(
            PaykitUsdtQuote(
                id = "quote",
                units = 5_000_000uL,
                maximumFee = 40_000uL,
                recipient = PaymentRequestSheetViewModel.USDT_FEE_QUOTE_ADDRESS,
                isArbitrum = true,
                expiresAtSeconds = 0,
            ),
        )
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()

        sut.enableUsdt()
        setting.complete(true)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isUsdtEnabled)
        verify(usdtRail, never()).quote(any(), any())

        refresh.complete(Result.success(Unit))
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isUsdtEnabled)
        assertEquals(40_000uL, sut.uiState.value.usdtFeeCap)
    }

    @Test
    fun `a usdt fee quote pay started that a later quote stops still frees pay`() = test {
        usdtEnabled.value = false
        whenever(usdtPreferences.setEnabled(true)).thenReturn(Result.success(Unit))
        whenever(usdtRepo.refresh(history = false, force = true)).thenReturn(Result.success(Unit))
        var quoteCalls = 0
        var isPayQuoteEnded = false
        whenever(usdtRail.quote(any(), any())).doSuspendableAnswer {
            if (quoteCalls++ > 0) error("down")
            try {
                awaitCancellation()
            } finally {
                isPayQuoteEnded = true
            }
        }
        val sut = createSut()
        sut.load(request.copy(amount = PaykitUsdtProfile.amount(5_000_000uL)))
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isPaying)
        sut.enableUsdt()
        advanceUntilIdle()

        assertTrue(isPayQuoteEnded)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `with the PIN on for payments it pays only once the check passes`() = test {
        whenever(settingsStore.data)
            .thenReturn(flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()
        assertEquals(false, sut.uiState.value.authorization)
        sut.onAuthorizationCancelled()
        advanceUntilIdle()
        verify(requests, never()).pay(any(), any(), anyOrNull())

        sut.pay()
        advanceUntilIdle()
        sut.onAuthorized()
        advanceUntilIdle()
        assertNull(sut.uiState.value.authorization)
        verify(requests).pay(any(), any(), anyOrNull())
    }

    @Test
    fun `a fee quote or balance tap while the PIN is open pays the reviewed plan, and Decline waits`() = test {
        whenever(settingsStore.data)
            .thenReturn(flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        val fee = CompletableDeferred<PaykitSpendingQuote>()
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL)).doSuspendableAnswer { fee.await() }
        val paid = CompletableDeferred<PaykitPayResult>()
        whenever(requests.pay(any(), any(), anyOrNull())).doSuspendableAnswer { paid.await() }
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.pay()
        sut.decline()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        advanceUntilIdle()
        fee.complete(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
        advanceUntilIdle()
        sut.onAuthorized()
        advanceUntilIdle()
        // A cancel the closing check sends late leaves the payment busy.
        sut.onAuthorizationCancelled()
        assertTrue(sut.uiState.value.isPaying)
        paid.complete(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        advanceUntilIdle()

        assertEquals(300uL, sut.uiState.value.spendingOnchainFeeSats)
        assertEquals(PaymentRequestPayOption.SPENDING, sut.uiState.value.option)
        verify(requests, never()).decline(any())
        verify(requests).pay(
            request.id,
            PaykitPaymentPlan.spending(sats = 25_000uL, onchainFeeCapSats = null),
            null,
        )
    }

    @Test
    fun `a fee quoted for an earlier request never lands on the next one`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        val fee = CompletableDeferred<PaykitSpendingQuote>()
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL)).doSuspendableAnswer { fee.await() }
        val next = request.copy(id = RequestId(ByteArray(32), ByteArray(32) { 2 }), amount = Amount("btc", "0.0005"))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.load(next)
        fee.complete(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
        advanceUntilIdle()

        assertEquals(next, sut.uiState.value.request)
        assertNull(sut.uiState.value.spendingOnchainFeeSats)
    }

    @Test
    fun `spending carries the spark withdrawal fee quoted to the wallet's own address`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        whenever(rails.spendingOnchainQuote(OUTPUT, 25_000uL))
            .thenReturn(PaykitSpendingQuote.Fee(300uL, swapProvider = null))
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
    fun `pays from savings held to the fee of the inputs coin selection picks, plus a payee output's room`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_484uL)
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        assertEquals(1_484uL, sut.uiState.value.estimatedFeeSats)
        sut.pay()
        advanceUntilIdle()

        verify(requests).pay(
            request.id,
            PaykitPaymentPlan(
                PaykitMethodAttempt.Rail.ONCHAIN,
                amountSats = 25_000uL,
                satsPerVbyte = 7u,
                savingsFeeCapSats = 1_484uL,
            ),
            null,
        )
    }

    @Test
    fun `the coins whose fee was shown pay at the first tap, whatever a new selection would pick`() = test {
        val (shown, _) = stubCoins()
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        assertEquals(153uL, sut.uiState.value.estimatedFeeSats)

        sut.pay()
        advanceUntilIdle()

        verify(requests).pay(
            request.id,
            PaykitPaymentPlan(
                PaykitMethodAttempt.Rail.ONCHAIN,
                amountSats = 25_000uL,
                satsPerVbyte = 1u,
                savingsFeeCapSats = 153uL,
                coins = listOf(shown.outpoint),
            ),
            null,
        )
    }

    @Test
    fun `a coin spent since the review shows the new fee, and the next tap pays it from the new coins`() = test {
        val (spent, left) = stubCoins()
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        val received = SpendableUtxo(OutPoint("cc".repeat(32), 0u), 20_000uL)
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(left, received)))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(left, received))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 25_000uL, 1uL, listOf(left, received)))
            .thenReturn(Result.success(221uL))
        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(221uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)

        sut.pay()
        advanceUntilIdle()
        verify(requests).pay(
            eq(request.id),
            argThat {
                savingsFeeCapSats == 221uL && coins == listOf(left.outpoint, received.outpoint) &&
                    spent.outpoint !in coins.orEmpty()
            },
            anyOrNull(),
        )
    }

    @Test
    fun `a coin spent since the review is replaced without a question while the fee is no higher`() = test {
        val (_, left) = stubCoins()
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(left)))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(left))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 25_000uL, 1uL, listOf(left)))
            .thenReturn(Result.success(153uL))
        sut.pay()
        advanceUntilIdle()

        verify(requests).pay(
            eq(request.id),
            argThat { savingsFeeCapSats == 153uL && coins == listOf(left.outpoint) },
            anyOrNull(),
        )
    }

    // Two coins of which coin selection takes one at the review and both the next time, as it may for one amount.
    private suspend fun stubCoins(): Pair<SpendableUtxo, SpendableUtxo> {
        val first = SpendableUtxo(OutPoint("aa".repeat(32), 0u), 30_000uL)
        val second = SpendableUtxo(OutPoint("bb".repeat(32), 1u), 30_000uL)
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(1uL))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(first), listOf(first, second))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 25_000uL, 1uL, listOf(first)))
            .thenReturn(Result.success(153uL))
        whenever(lightningRepo.calculateTotalFeeAtRate(OUTPUT, 25_000uL, 1uL, listOf(first, second)))
            .thenReturn(Result.success(221uL))
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(first, second)))
        return first to second
    }

    @Test
    fun `a savings fee that rose since the review pays nothing and shows the new fee`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_484uL)
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        stubSavingsFee(2_884uL)
        sut.pay()
        advanceUntilIdle()

        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(2_884uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `with the PIN on, a savings fee that rose is shown before the PIN opens`() = test {
        whenever(settingsStore.data)
            .thenReturn(flowOf(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)))
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_484uL)
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        stubSavingsFee(2_884uL)
        sut.pay()
        advanceUntilIdle()

        assertNull(sut.uiState.value.authorization)
        assertFalse(sut.uiState.value.isPaying)
        assertEquals(2_884uL, sut.uiState.value.estimatedFeeSats)
        verify(requests, never()).pay(any(), any(), anyOrNull())
    }

    @Test
    fun `a savings fee that can't be quoted now pays nothing and keeps the reviewed fee for a retry`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_484uL)
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node restarting")))
        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(1_484uL, sut.uiState.value.estimatedFeeSats)
        assertFalse(sut.uiState.value.isPaying)

        stubSavingsFee(1_484uL)
        sut.pay()
        advanceUntilIdle()
        verify(requests).pay(eq(request.id), any(), anyOrNull())
    }

    @Test
    fun `a savings fee unquoted when the sheet opened is quoted on pay and shown before anything is paid`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(null)
        whenever(lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node starting")))
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        sut.pay()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isPaying)
        assertNull(sut.uiState.value.savingsFeeSats)

        stubSavingsFee(1_484uL)
        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(1_484uL, sut.uiState.value.estimatedFeeSats)

        sut.pay()
        advanceUntilIdle()
        verify(requests).pay(eq(request.id), any(), anyOrNull())
    }

    @Test
    fun `a fee quote pay started stops when another request loads`() = test {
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
        val next = request.copy(id = RequestId(ByteArray(32), ByteArray(32) { 2 }))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        isHanging = true
        sut.pay()
        advanceUntilIdle()
        isHanging = false
        sut.load(next)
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
        stubSavingsFee(1_484uL)
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)

        sut.pay()
        advanceUntilIdle()
        stubSavingsFee(2_884uL)
        openRate.complete(Result.success(5uL))
        advanceUntilIdle()

        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(7u, sut.uiState.value.satsPerVbyte)
        assertEquals(1_484uL, sut.uiState.value.savingsFeeSats)
    }

    @Test
    fun `a fee rate that failed when the sheet opened is fetched on pay and the fee shown before paying`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("node starting")))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()
        sut.selectOption(PaymentRequestPayOption.SAVINGS)
        assertTrue(sut.uiState.value.canPay)

        sut.pay()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isPaying)
        assertNull(sut.uiState.value.satsPerVbyte)

        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(7uL))
        stubSavingsFee(1_484uL)
        sut.pay()
        advanceUntilIdle()
        verify(requests, never()).pay(any(), any(), anyOrNull())
        assertEquals(7u, sut.uiState.value.satsPerVbyte)
        assertEquals(1_484uL, sut.uiState.value.estimatedFeeSats)
    }

    @Test
    fun `a request a restore held is paid with that refusal and no question`() = test {
        val held = mock<PaymentRefusal>()
        whenever(requests.pay(any(), any(), anyOrNull()))
            .thenReturn(PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message")))
        val sut = createSut()
        sut.load(request.copy(status = PaykitIncomingRequest.Status.HELD, held = held))
        advanceUntilIdle()

        sut.pay()
        advanceUntilIdle()

        verify(requests).pay(eq(request.id), any(), eq(held))
        assertTrue(sut.uiState.value.isFinished)
    }

    @Test
    fun `a request that may already be paid is not paid again and closes with a word about it`() = test {
        whenever(context.getString(R.string.wallet__payment_request_needs_check)).thenReturn("may be paid")
        whenever(requests.pay(any(), any(), anyOrNull())).thenReturn(PaykitPayResult.MayBePaid)
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        ToastEventBus.events.test {
            sut.pay()
            advanceUntilIdle()
            assertEquals("may be paid", awaitItem().description)
        }

        assertTrue(sut.uiState.value.isFinished)
        sut.pay()
        advanceUntilIdle()
        verify(requests).pay(any(), any(), anyOrNull())
    }

    @Test
    fun `a payee whose details can't be checked now is said so and the request stays open`() = test {
        whenever(context.getString(R.string.wallet__payment_request_identity_unconfirmed)).thenReturn("try later")
        whenever(requests.pay(any(), any(), anyOrNull())).thenReturn(PaykitPayResult.Refused("identity_unconfirmed"))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        ToastEventBus.events.test {
            sut.pay()
            advanceUntilIdle()
            assertEquals("try later", awaitItem().description)
        }

        assertFalse(sut.uiState.value.isFinished)
        assertFalse(sut.uiState.value.isPaying)
    }

    @Test
    fun `decline declines the request and closes the sheet`() = test {
        whenever(lightningRepo.getFeeRateForSpeed(any(), anyOrNull())).thenReturn(Result.success(5uL))
        val sut = createSut()
        sut.load(request)
        advanceUntilIdle()

        sut.decline()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isFinished)
        verify(requests).decline(request.id)
    }

    @Test
    fun `a request for a fraction of a sat gets no savings plan`() {
        val state = PaymentRequestSheetUiState(
            request = request.copy(amount = Amount("btc", "0.000250001")),
            option = PaymentRequestPayOption.SAVINGS,
            satsPerVbyte = 5u,
            savingsFeeSats = 700uL,
        )

        assertNull(state.plan)
        assertNotNull(state.copy(request = request).plan)
    }

    @Test
    fun `pay stays tappable from savings while the fee is unquoted, and not for a fraction of a sat`() {
        val state = PaymentRequestSheetUiState(request = request, option = PaymentRequestPayOption.SAVINGS)

        assertNull(state.plan)
        assertTrue(state.canPay)
        assertFalse(state.copy(request = request.copy(amount = Amount("btc", "0.000250001"))).canPay)
        assertFalse(state.copy(option = null).canPay)
    }

    @Test
    fun `a request larger than the spending balance defaults to savings`() {
        val option = PaymentRequestSheetViewModel.defaultOption(request, spendingSats = 1_000uL)

        assertEquals(PaymentRequestPayOption.SAVINGS, option)
    }
}
