package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import com.synonym.paykit.ListEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.UsdtPreference
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CreatePaymentRequestViewModelTest : BaseUnitTest() {
    companion object {
        private const val PAYER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val INVOICE = "lnbcrt1invoice"
    }

    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests> { on { changes } doReturn MutableSharedFlow() }
    private val lightningRepo = mock<LightningRepo> { on { canReceive() } doReturn true }
    private val walletRepo = mock<WalletRepo> { on { getOnchainAddress() } doReturn "" }
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn flowOf(SettingsData())
        on { isPaykitEnabled } doReturn flowOf(true)
    }
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }
    private val usdtPreferences = mock<UsdtPreferencesRepo> { on { enabled } doReturn flowOf(false) }

    private val activityRepo = mock<ActivityRepo>()

    private fun createSut() = CreatePaymentRequestViewModel(
        context = context,
        requests = requests,
        lightningRepo = lightningRepo,
        walletRepo = walletRepo,
        settingsStore = settingsStore,
        usdtPreferences = usdtPreferences,
        activityRepo = activityRepo,
        pubkyRepo = pubkyRepo,
    )

    @Test
    fun `a pubky ring identity is offered no request from its contacts`() = test {
        suspend fun canRequest(isRing: Boolean) = CreatePaymentRequestViewModel.canRequestFromContacts(
            arePaymentsAvailable = true,
            isUiEnabled = true,
            hasContacts = true,
            isRing = { isRing },
        )

        assertTrue(canRequest(isRing = false))
        assertFalse(canRequest(isRing = true))
    }

    @Test
    fun `send offers a fresh invoice for the amount on the spending rail`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "Dinner", createdAtMs = 0)
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any())).thenReturn(sent)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote(" Dinner ")
        sut.toggleRail(PaymentRequestRail.Savings)

        sut.send()
        advanceUntilIdle()

        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests).sendRequest(eq(PAYER), eq(25_000uL), eq("Dinner"), anyOrNull(), endpoints.capture())
        assertEquals(listOf(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)), endpoints.firstValue)
        verify(walletRepo, never()).newAddress()
        assertEquals(sent, sut.uiState.value.sent)
    }

    @Test
    fun `a note too long for the invoice description is kept for the payment that pays it`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any())).thenReturn(
            PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0),
        )
        // 220 three-byte characters: within the note's length, past the invoice description's 639 bytes.
        val note = "支".repeat(220)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote(note)
        sut.toggleRail(PaymentRequestRail.Savings)

        sut.send()
        advanceUntilIdle()

        verify(lightningRepo).createInvoice(anyOrNull(), eq(""), any(), any())
        verify(activityRepo).keepRequestNote(INVOICE, note)
    }

    @Test
    fun `a request being sent keeps the amount, note, expiry and rails it is sent with`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val sending = CompletableDeferred<PaykitSentRequest>()
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any())).doSuspendableAnswer { sending.await() }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote("Dinner")
        sut.toggleRail(PaymentRequestRail.Savings)
        sut.send()
        runCurrent()
        val before = sut.uiState.value

        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 1_000uL))
        sut.setNote("Lunch")
        sut.setExpiration(PaymentRequestExpiration.entries.first { it != before.expiration })
        sut.toggleRail(PaymentRequestRail.Spending)

        assertEquals(before, sut.uiState.value)
        sending.cancel()
    }

    @Test
    fun `a request started from contacts keeps nothing from an invoice edited before`() = test {
        val sut = createSut()
        sut.prefill(25_000uL, "Dinner")

        sut.startFromContacts()

        assertEquals(false, sut.uiState.value.hasPrefilledAmount)
        assertEquals(0uL, sut.uiState.value.amount.atomic)
        assertEquals("", sut.uiState.value.note)
    }

    @Test
    fun `an invoice's request keeps nothing from a request started before`() = test {
        val sut = createSut()
        sut.start(PAYER)
        sut.setExpiration(PaymentRequestExpiration.entries.last())

        sut.prefill(25_000uL, "Dinner")

        assertEquals(null, sut.uiState.value.payer)
        assertEquals(CreatePaymentRequestUiState().expiration, sut.uiState.value.expiration)
        assertEquals(25_000uL, sut.uiState.value.amount.atomic)
    }

    @Test
    fun `USDT requests follow the wallet's USDT state, as paying does`() = test {
        whenever(usdtPreferences.enabled).thenReturn(flowOf(true))

        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isUsdtEnabled)
    }

    @Test
    fun `a USDT request goes through the USDT host call`() = test {
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 0uL, note = "", createdAtMs = 0)
        whenever(requests.sendUsdtRequest(any(), any(), any(), anyOrNull())).thenReturn(sent)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USDT, 5_000_000uL))

        sut.send()
        advanceUntilIdle()

        verify(requests).sendUsdtRequest(eq(PAYER), eq(5_000_000uL), eq(""), anyOrNull())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a subscription is proposed once per sheet, in bitcoin, at the picked frequency`() = test {
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 1_000uL, note = "Gym", createdAtMs = 0)
        whenever(requests.sendSubscription(any(), any(), any(), any())).thenReturn(sent)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(usdtPreference = UsdtPreference.ENABLED)))
        val sut = createSut()
        sut.startSubscription()
        advanceUntilIdle()
        sut.start(PAYER)
        sut.setFrequency(SubscriptionFrequency.WEEKLY)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 1_000uL))
        sut.setNote("Gym")

        sut.startSubscription()
        sut.send()
        advanceUntilIdle()

        assertEquals(false, sut.uiState.value.isUsdtEnabled)
        verify(requests).sendSubscription(PAYER, 1_000uL, "Gym", SubscriptionFrequency.WEEKLY)
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        assertEquals(sent, sut.uiState.value.sent)
    }
}
