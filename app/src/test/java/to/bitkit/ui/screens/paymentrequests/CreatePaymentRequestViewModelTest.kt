package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.cash.turbine.test
import breez_sdk_spark.SdkException
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.FxRate
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.NodeRunTimeoutError
import to.bitkit.repositories.PaykitReceivingMethodsRepo
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitRequestSender
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSendWatch
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.PaykitPaymentOption
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class CreatePaymentRequestViewModelTest : BaseUnitTest() {
    companion object {
        private const val PAYER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val INVOICE = "lnbcrt1invoice"
        private const val TRY_AGAIN = "Please try again."
        private const val CHECK_CONNECTION = "Check your connection and try again."
        private val LIGHTNING = MethodId.Bolt11.rawValue
        private val ONCHAIN = MethodId.P2wpkh.rawValue
        private val USDT = MethodId.UsdtArbitrum.rawValue
        private val NOW = Instant.fromEpochSeconds(1_800_000_000)
    }

    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val changes = MutableSharedFlow<Unit>()
    private val requests = mock<PaykitWalletRequests> { on { changes } doReturn changes }
    private val lightningRepo = mock<LightningRepo>()
    private val walletRepo = mock<WalletRepo> {
        on { getOnchainAddress() } doReturn ""
        onBlocking { prepareRequestAddress(any()) } doSuspendableAnswer { Result.success("bcrt1qfirst") }
    }
    private val currencyState = MutableStateFlow(CurrencyState())
    private val currencyRepo = mock<CurrencyRepo> { on { currencyState } doReturn currencyState }
    private val signIn = MutableStateFlow<PubkySignIn?>(PubkySignIn("alice", generation = 1L))
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { signIn } doReturn signIn
    }
    private val targetsRepo = mock<PaykitRequestTargetsRepo> { on { targets } doReturn emptyFlow() }
    private val receivingMethods = MutableStateFlow(listOf(LIGHTNING, ONCHAIN))
    private val lightningInboundSats = MutableStateFlow<ULong?>(null)
    private val receivingMethodsRepo = mock<PaykitReceivingMethodsRepo> {
        on { paykitReceivingMethods } doReturn receivingMethods
        on { lightningInboundSats } doReturn lightningInboundSats
    }
    private val clock = mock<Clock> { on { now() } doReturn NOW }

    private val activityRepo = mock<ActivityRepo>()
    private val online = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }

    private fun createSut() = CreatePaymentRequestViewModel(
        context = context,
        requests = requests,
        sender = PaykitRequestSender(connectivityRepo, testDispatcher),
        lightningRepo = lightningRepo,
        walletRepo = walletRepo,
        currencyRepo = currencyRepo,
        activityRepo = activityRepo,
        targetsRepo = targetsRepo,
        clock = clock,
        pubkyRepo = pubkyRepo,
        receivingMethods = receivingMethodsRepo,
    )

    private fun usdRate(price: String) =
        FxRate("BTCUSD", price, "BTC", "Bitcoin", "USD", "US Dollar", "$", "", NOW.toEpochMilliseconds())

    private fun bitcoin(sats: ULong) = PaykitRequestPrice(PaykitAmount(PaykitAsset.BTC, sats))

    private val kept = PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0)

    /** The model of a sheet, gone once the sheet's store is cleared, with a request ready to be sent. */
    private fun ViewModelStore.filledIn(): CreatePaymentRequestViewModel {
        val sut = ViewModelProvider.create(
            this,
            viewModelFactory { initializer { createSut() } },
        )[CreatePaymentRequestViewModel::class]
        return sut.also { it.fillIn() }
    }

    private fun CreatePaymentRequestViewModel.fillIn() {
        start(PAYER)
        setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        toggleMethod(PaykitPaymentOption.Savings)
    }

    /** The wallet keeps each order, as it still may, and then waits for Paykit's answer, one of [paykit] each. */
    private suspend fun keepsThenAwaits(vararg paykit: CompletableDeferred<PaykitSentRequest>) {
        val answers = ArrayDeque(paykit.toList())
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            val watch = it.getArgument<PaykitSendWatch>(5)
            assertTrue(watch.mayKeep())
            watch.onKept(kept)
            answers.removeFirst().await()
        }
    }

    @Test
    fun `send offers a fresh invoice for the amount on the spending rail`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "Dinner", createdAtMs = 0)
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(sent)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote(" Dinner ")
        sut.toggleMethod(PaykitPaymentOption.Savings)

        sut.tapSend()
        advanceUntilIdle()

        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests).sendRequest(
            eq(PAYER),
            eq(bitcoin(25_000uL)),
            eq("Dinner"),
            eq((NOW + 7.days).toEpochMilliseconds()),
            endpoints.capture(),
            any(),
            any(),
        )
        assertEquals(listOf(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)), endpoints.firstValue)
        verify(walletRepo, never()).newRequestAddress(any())
        assertEquals(sent, sut.uiState.value.sent)
    }

    @Test
    fun `each request asks for savings at an address of its own, never the one Receive shows`() = test {
        whenever(walletRepo.getOnchainAddress()).thenReturn("bcrt1qreceive")
        whenever(walletRepo.newRequestAddress(PAYER))
            .thenReturn(Result.success("bcrt1qfirst"), Result.success("bcrt1qsecond"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(
            PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0),
        )

        repeat(2) {
            val sut = createSut()
            sut.start(PAYER)
            sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
            sut.toggleMethod(PaykitPaymentOption.Spending)
            sut.tapSend()
            advanceUntilIdle()
        }

        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests, times(2)).sendRequest(any(), any(), any(), anyOrNull(), endpoints.capture(), any(), any())
        assertEquals(listOf("bcrt1qfirst", "bcrt1qsecond"), endpoints.allValues.map { it.single().payload })
    }

    @Test
    fun `the address is prepared once the contact is known, before there is an amount`() = test {
        val sut = createSut()
        verify(walletRepo, never()).prepareRequestAddress(any())

        sut.start(PAYER)
        verify(walletRepo).prepareRequestAddress(PAYER)

        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote("Dinner")
        verify(walletRepo, times(1)).prepareRequestAddress(any())

        sut.selectRecipient("pubkyother")
        verify(walletRepo).prepareRequestAddress("pubkyother")
    }

    @Test
    fun `an address is prepared only for a request that takes one`() = test {
        receivingMethods.value = listOf(LIGHTNING, USDT)
        val sut = createSut()
        sut.prefill(100uL, "Dinner")
        sut.selectRecipient(PAYER)
        // Below the dust limit there is no on-chain way to pay.
        receivingMethods.value = listOf(LIGHTNING, ONCHAIN, USDT)
        sut.toggleMethod(PaykitPaymentOption.Savings)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        verify(walletRepo, never()).prepareRequestAddress(any())

        sut.toggleMethod(PaykitPaymentOption.Savings)

        verify(walletRepo).prepareRequestAddress(PAYER)
    }

    @Test
    fun `two quick taps on Send take one address and send one request`() = test {
        val address = CompletableDeferred<Result<String>>()
        whenever(walletRepo.newRequestAddress(PAYER)).doSuspendableAnswer { address.await() }
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(
            PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0),
        )
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Spending)

        repeat(2) { sut.tapSend() }
        address.complete(Result.success("bcrt1qfirst"))
        advanceUntilIdle()

        verify(walletRepo, times(1)).newRequestAddress(any())
        verify(requests, times(1)).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a note too long for the invoice description is kept for the payment that pays it`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(
            PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0),
        )
        // 220 three-byte characters: within the note's length, past the invoice description's 639 bytes.
        val note = "支".repeat(220)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote(note)
        sut.toggleMethod(PaykitPaymentOption.Savings)

        sut.tapSend()
        advanceUntilIdle()

        verify(lightningRepo).createInvoice(anyOrNull(), eq(""), any(), any())
        verify(activityRepo).keepRequestNote(INVOICE, note)
    }

    @Test
    fun `line breaks and other control characters in a note become spaces`() = test {
        val sut = createSut()

        sut.setNote("Dinner\r\nfor\ntwo\tat\u2028eight\u0007!")

        assertEquals("Dinner for two at eight !", sut.uiState.value.note)
    }

    @Test
    fun `a note cut at its longest length never splits an emoji`() = test {
        val sut = createSut()
        val max = PaymentRequestEndpoints.MAX_NOTE_LENGTH
        // A single character pair, a skin tone, a joined family, a flag and a keycap.
        val emojis = listOf("💜", "👍🏽", "👨‍👩‍👧", "🇨🇭", "1️⃣")

        for (emoji in emojis) {
            val start = "a".repeat(max - emoji.length)
            sut.setNote(start + emoji + "tail")
            assertEquals(start + emoji, sut.uiState.value.note, emoji)

            for (cut in 1 until emoji.length) {
                val text = "a".repeat(max - cut)
                sut.setNote(text + emoji)
                assertEquals(text, sut.uiState.value.note, "$emoji cut after $cut")
            }
        }
    }

    @Test
    fun `a request whose invoice can't be made shows a retry hint, and is sent as it is by the next tap`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.failure(SdkException.SparkException("transport error")), Result.success(INVOICE))
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "Dinner", createdAtMs = 0)
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(sent)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote("Dinner")
        sut.toggleMethod(PaykitPaymentOption.Savings)
        val filledIn = sut.uiState.value

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("Please try again.", awaitItem().description)
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        assertEquals(filledIn, sut.uiState.value)

        sut.tapSend()
        advanceUntilIdle()

        assertEquals(sent, sut.uiState.value.sent)
    }

    @Test
    fun `a request whose address can't be made shows a retry hint`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.failure(NodeRunTimeoutError("newAddress")))
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Spending)

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("Please try again.", awaitItem().description)
        }
    }

    // As without a network: the node waits for its remote store then, whether or not anybody still wants its answer.
    @Test
    fun `a request gives up a way to be paid that isn't made in time, and uses nothing that comes late`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        currencyState.update { it.copy(rates = persistentListOf(usdRate("100000"))) }
        val network = CompletableDeferred<Unit>()
        suspend fun <T> late(made: T): T = withContext(NonCancellable) { made.also { network.await() } }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { late(Result.success(INVOICE)) }
        whenever(walletRepo.newRequestAddress(PAYER)).doSuspendableAnswer { late(Result.success("bcrt1qfirst")) }
        whenever(requests.usdtEndpoint()).doSuspendableAnswer { late(ListEndpoint(USDT, "0xabc")) }

        ToastEventBus.events.test {
            for (method in listOf(LIGHTNING, ONCHAIN, USDT)) {
                receivingMethods.update { listOf(method) }
                val sut = createSut()
                sut.start(PAYER)
                sut.setAmount(PaykitAmount(PaykitAsset.USD, 2_500uL))
                // Too long for an invoice, so it would be kept for the payment of one.
                sut.setNote("支".repeat(220))
                sut.tapSend()
                runCurrent()
                assertTrue(sut.uiState.value.isSending, method)

                advanceTimeBy(11.seconds)

                assertEquals("Please try again.", awaitItem().description, method)
                assertFalse(sut.uiState.value.isSending, method)
            }
            network.complete(Unit)
            advanceUntilIdle()
        }
        // One that still reaches the wallet may not keep its order there, so it isn't sent.
        val watches = argumentCaptor<PaykitSendWatch>()
        verify(requests, atLeast(0)).sendRequest(any(), any(), any(), anyOrNull(), any(), watches.capture(), any())
        assertTrue(watches.allValues.none { it.mayKeep() })
        verify(activityRepo, never()).keepRequestNote(any(), any())
    }

    @Test
    fun `the ways to be paid share one limit when each of them is slow`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn(TRY_AGAIN)
        currencyState.update { it.copy(rates = persistentListOf(usdRate("100000"))) }
        receivingMethods.update { listOf(LIGHTNING, ONCHAIN, USDT) }
        suspend fun <T> slow(made: T): T = made.also { delay(4.seconds) }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { slow(Result.success(INVOICE)) }
        whenever(walletRepo.newRequestAddress(PAYER)).doSuspendableAnswer { slow(Result.success("bcrt1qfirst")) }
        whenever(requests.usdtEndpoint()).doSuspendableAnswer { slow(ListEndpoint(USDT, "0xabc")) }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 2_500uL))

        ToastEventBus.events.test {
            sut.tapSend()
            advanceTimeBy(9.seconds)
            runCurrent()
            assertTrue(sut.uiState.value.isSending)
            advanceTimeBy(2.seconds)

            assertEquals(TRY_AGAIN, awaitItem().description)
            assertFalse(sut.uiState.value.isSending)
            advanceUntilIdle()
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a request isn't begun without a network, and says so at once`() = test {
        whenever(context.getString(R.string.hardware__send_broadcast_failed_text)).thenReturn(CHECK_CONNECTION)
        online.value = ConnectivityState.DISCONNECTED
        val sut = ViewModelStore().filledIn()

        ToastEventBus.events.test {
            sut.tapSend()

            assertFalse(sut.uiState.value.isSending)
            assertEquals(CHECK_CONNECTION, awaitItem().description)
        }
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a connection lost during the invoice ends the request at once, and a retry makes an invoice of its own`() =
        test {
            whenever(context.getString(R.string.hardware__send_broadcast_failed_text)).thenReturn(CHECK_CONNECTION)
            val late = CompletableDeferred<Result<String>>()
            val invoices = ArrayDeque(listOf(late, CompletableDeferred(Result.success("lnbcrt1second"))))
            whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
                val invoice = invoices.removeFirst()
                withContext(NonCancellable) { invoice.await() }
            }
            whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
            val sut = ViewModelStore().filledIn()

            ToastEventBus.events.test {
                sut.tapSend()
                online.value = ConnectivityState.CONNECTING
                runCurrent()
                assertTrue(sut.uiState.value.isSending)
                online.value = ConnectivityState.DISCONNECTED
                runCurrent()

                assertEquals(CHECK_CONNECTION, awaitItem().description)
                assertFalse(sut.uiState.value.isSending)
            }
            online.value = ConnectivityState.CONNECTED
            sut.tapSend()
            late.complete(Result.success(INVOICE))
            advanceUntilIdle()

            val endpoints = argumentCaptor<List<ListEndpoint>>()
            verify(requests, times(1))
                .sendRequest(any(), any(), any(), anyOrNull(), endpoints.capture(), any(), any())
            assertEquals("lnbcrt1second", endpoints.firstValue.single().payload)
            assertEquals(kept, sut.uiState.value.sent)
        }

    @Test
    fun `a request left before its order is kept is never sent, and nothing is said`() = test {
        val leaving = mapOf<String, (CreatePaymentRequestViewModel, ViewModelStore) -> Unit>(
            "back" to { sut, _ -> sut.leaveSend() },
            "sheet closed" to { _, store -> store.clear() },
        )
        for ((name, leave) in leaving) {
            val invoice = CompletableDeferred<Result<String>>()
            whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
                .doSuspendableAnswer { withContext(NonCancellable) { invoice.await() } }
            val store = ViewModelStore()
            val sut = store.filledIn()

            ToastEventBus.events.test {
                sut.tapSend()
                assertTrue(sut.uiState.value.isSending, name)
                leave(sut, store)
                if (name == "back") assertFalse(sut.uiState.value.isSending)
                invoice.complete(Result.success(INVOICE))
                advanceUntilIdle()

                expectNoEvents()
            }
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a request left once its order is kept goes on, and can't be sent twice`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val paykit = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(paykit)
        val sut = ViewModelStore().filledIn()
        sut.tapSend()

        sut.leaveSend()
        sut.startFromContacts()
        sut.tapSend()
        assertTrue(sut.uiState.value.isSending)
        val sent = kept.copy(status = PaykitSentRequest.Status.REQUESTED)
        paykit.complete(sent)
        advanceUntilIdle()

        verify(requests, times(1)).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        assertEquals(sent, sut.uiState.value.sent)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a request Paykit doesn't answer shows as queued after five seconds, and as failed once it is refused`() =
        test {
            whenever(context.getString(R.string.other__try_again)).thenReturn(TRY_AGAIN)
            whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
            val failed = kept.copy(status = PaykitSentRequest.Status.FAILED)
            whenever(requests.sentRequests()).thenReturn(listOf(failed))
            val paykit = CompletableDeferred<PaykitSentRequest>()
            keepsThenAwaits(paykit)
            val sut = ViewModelStore().filledIn()

            ToastEventBus.events.test {
                sut.tapSend()
                advanceTimeBy(4.seconds)
                runCurrent()
                assertTrue(sut.uiState.value.isSending)
                assertNull(sut.uiState.value.sent)
                advanceTimeBy(2.seconds)
                assertFalse(sut.uiState.value.isSending)
                assertEquals(kept, sut.uiState.value.sent)
                expectNoEvents()

                // The wallet told of the refused order before the screen had one to look for.
                paykit.completeExceptionally(WalletException.NotJoined())
                advanceUntilIdle()

                assertEquals(TRY_AGAIN, awaitItem().description)
            }
            assertEquals(failed, sut.uiState.value.sent)
            verify(requests, times(1)).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        }

    @Test
    fun `an earlier request that ends late changes nothing of the next one, also while that is sent`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val delivered = kept.copy(status = PaykitSentRequest.Status.REQUESTED)
        val ends = listOf<(CompletableDeferred<PaykitSentRequest>) -> Unit>(
            { it.complete(delivered) },
            { it.completeExceptionally(WalletException.NotJoined()) },
        )
        for (end in ends) {
            for (isNextSent in listOf(false, true)) {
                clearInvocations(requests)
                val first = CompletableDeferred<PaykitSentRequest>()
                val second = CompletableDeferred<PaykitSentRequest>()
                val sut = ViewModelStore().filledIn()
                keepsThenAwaits(first, second)
                sut.tapSend()
                advanceTimeBy(6.seconds)
                assertEquals(kept, sut.uiState.value.sent)
                sut.startFromContacts()
                sut.fillIn()
                if (isNextSent) sut.tapSend()

                end(first)
                runCurrent()

                assertNull(sut.uiState.value.sent)
                assertEquals(isNextSent, sut.uiState.value.isSending)
                sut.tapSend()
                verify(requests, times(2)).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
                val next = kept.copy(id = "next")
                second.complete(next)
                advanceUntilIdle()
                assertEquals(next, sut.uiState.value.sent)
                assertFalse(sut.uiState.value.isSending)
            }
        }
    }

    @Test
    fun `a request whose sheet closed once its order was kept says only that it was refused or failed`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn(TRY_AGAIN)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(context.getString(R.string.settings__support__title_unsuccess)).thenReturn("Failed to send")
        val sent = CompletableDeferred<PaykitSentRequest>()
        val refused = CompletableDeferred<PaykitSentRequest>()
        val undelivered = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(sent, refused, undelivered)

        ToastEventBus.events.test {
            repeat(3) {
                val store = ViewModelStore()
                store.filledIn().tapSend()
                store.clear()
            }
            sent.complete(kept)
            advanceUntilIdle()
            expectNoEvents()
            refused.completeExceptionally(WalletException.NotJoined())
            advanceUntilIdle()

            assertEquals(TRY_AGAIN, awaitItem().description)
            undelivered.complete(kept.copy(status = PaykitSentRequest.Status.FAILED))
            advanceUntilIdle()

            assertEquals("Failed to send", awaitItem().description)
            expectNoEvents()
        }
    }

    @Test
    fun `a sign-out or another sign-in is told nothing of a request sent before it`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val ends = listOf<(CompletableDeferred<PaykitSentRequest>) -> Unit>(
            { it.complete(kept.copy(status = PaykitSentRequest.Status.FAILED)) },
            { it.completeExceptionally(WalletException.NotJoined()) },
        )
        for (next in listOf(null, PubkySignIn("bob", generation = 2L))) {
            for (end in ends) {
                signIn.value = PubkySignIn("alice", generation = 1L)
                val paykit = CompletableDeferred<PaykitSentRequest>()
                keepsThenAwaits(paykit)
                val store = ViewModelStore()

                ToastEventBus.events.test {
                    store.filledIn().tapSend()
                    store.clear()
                    signIn.value = next
                    end(paykit)
                    advanceUntilIdle()

                    expectNoEvents()
                }
            }
        }
    }

    @Test
    fun `another sign-in is never shown a request sent before it, whether it is queued or sent by then`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        for (isQueuedFirst in listOf(false, true)) {
            for (next in listOf(null, PubkySignIn("bob", generation = 2L))) {
                signIn.value = PubkySignIn("alice", generation = 1L)
                val paykit = CompletableDeferred<PaykitSentRequest>()
                keepsThenAwaits(paykit)
                val sut = ViewModelStore().filledIn()
                sut.tapSend()
                advanceTimeBy(1.seconds)

                signIn.value = next
                if (isQueuedFirst) advanceTimeBy(6.seconds)
                assertNull(sut.uiState.value.sent)
                paykit.complete(kept)
                advanceUntilIdle()

                assertNull(sut.uiState.value.sent)
                assertFalse(sut.uiState.value.isSending)
            }
        }
    }

    @Test
    fun `a request goes out only in the sign-in it was begun in, and ends quietly after it`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val answers = mutableListOf<Boolean>()
        whenever(
            requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()),
        ).doSuspendableAnswer {
            val isCurrent = it.getArgument<() -> Boolean>(6)
            answers += isCurrent()
            signIn.value = PubkySignIn("bob", generation = 2L)
            answers += isCurrent()
            throw PubkyContactError.SignInChanged
        }
        val sut = ViewModelStore().filledIn()

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            expectNoEvents()
        }
        assertEquals(listOf(true, false), answers)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a request that may have gone out is shown as it is kept, without a retry hint`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val kept = PaykitSentRequest(
            id = "kept",
            payer = PAYER,
            sats = 25_000uL,
            note = "",
            createdAtMs = 0,
            status = PaykitSentRequest.Status.SENDING,
        )
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Savings)

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            expectNoEvents()
        }
        assertEquals(kept, sut.uiState.value.sent)
    }

    @Test
    fun `a request whose wallet closed during the send shows as queued, so it isn't sent twice`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val paykit = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(paykit)
        val sut = ViewModelStore().filledIn()

        ToastEventBus.events.test {
            sut.tapSend()
            advanceTimeBy(1.seconds)
            paykit.completeExceptionally(WalletException.Closed())
            runCurrent()

            expectNoEvents()
        }
        assertEquals(kept, sut.uiState.value.sent)
        assertFalse(sut.uiState.value.isSending)

        val found = kept.copy(status = PaykitSentRequest.Status.REQUESTED)
        whenever(requests.sentRequests()).thenReturn(listOf(found))
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(found, sut.uiState.value.sent)
    }

    @Test
    fun `a request whose wallet closed before its order was kept can be sent again`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn(TRY_AGAIN)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { throw PaykitWalletClosedError() }
        val sut = ViewModelStore().filledIn()

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals(TRY_AGAIN, awaitItem().description)
        }
        assertNull(sut.uiState.value.sent)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a contact that can't receive requests is named as the reason, and the request can be sent again`() = test {
        whenever(context.getString(R.string.wallet__payment_request_recipient_unavailable)).thenReturn("saved contact")
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { throw PaykitRequestsError.RecipientUnavailable() }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Savings)

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("saved contact", awaitItem().description)
        }
        assertNull(sut.uiState.value.sent)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a request being sent keeps the amount, note, expiry and rails it is sent with`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val sending = CompletableDeferred<PaykitSentRequest>()
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { sending.await() }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.setNote("Dinner")
        sut.toggleMethod(PaykitPaymentOption.Savings)
        sut.tapSend()
        runCurrent()
        val before = sut.uiState.value

        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 1_000uL))
        sut.setNote("Lunch")
        sut.setExpiration(PaymentRequestExpiration.entries.first { it != before.expiration })
        sut.toggleMethod(PaykitPaymentOption.Spending)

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
    fun `a dollar request offers every way it can be paid at one agreed rate each`() = test {
        val sent = PaykitSentRequest(id = "sent", payer = PAYER, sats = 25_000uL, note = "", createdAtMs = 0)
        val usdt = ListEndpoint(USDT, "0xabc")
        receivingMethods.update { listOf(USDT, LIGHTNING, ONCHAIN) }
        currencyState.update { it.copy(rates = persistentListOf(usdRate("100000"))) }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.usdtEndpoint()).thenReturn(usdt)
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(sent)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 2_500uL))
        advanceUntilIdle()

        sut.tapSend()
        advanceUntilIdle()

        val price = argumentCaptor<PaykitRequestPrice>()
        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests).sendRequest(eq(PAYER), price.capture(), eq(""), anyOrNull(), endpoints.capture(), any(), any())
        assertEquals(PaykitAmount(PaykitAsset.USD, 2_500uL), price.firstValue.amount)
        assertEquals(
            listOf(ConversionRate("btc", "0.00001"), ConversionRate("usdt", "1")),
            price.firstValue.rates,
        )
        assertEquals(setOf(INVOICE, "bcrt1qfirst", "0xabc"), endpoints.firstValue.map { it.payload }.toSet())
        verify(lightningRepo).createInvoice(eq(25_000uL), eq(""), any(), any())
    }

    @Test
    fun `a request paykit fails to send shows a retry hint`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Savings)

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("Please try again.", awaitItem().description)
        }
    }

    @Test
    fun `a request refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val paused = pausedWalletError()
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { throw paused }
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Savings)

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("Paused" to "Another phone", awaitItem().let { it.title to it.description })
        }
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a dollar request without a usable rate says so and sends nothing`() = test {
        whenever(context.getString(R.string.wallet__payment_request_rate_unavailable)).thenReturn("no rate")
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 2_500uL))
        advanceUntilIdle()

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("no rate", awaitItem().description)
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a dollar request too small for savings offers spending only, and can't be sent without it`() = test {
        currencyState.update { it.copy(rates = persistentListOf(usdRate("100000"))) }
        val sut = createSut()
        sut.startFromContacts()

        // A cent is 10 sats.
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 1uL))

        assertEquals(listOf(LIGHTNING), sut.uiState.value.availableMethods)
        assertTrue(sut.uiState.value.canSend)
        sut.toggleMethod(PaykitPaymentOption.Spending)
        assertFalse(sut.uiState.value.canSend)
    }

    @Test
    fun `a dollar request is held to the dust limit again as it is built`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(
            PaykitSentRequest(id = "sent", payer = PAYER, sats = 10uL, note = "", createdAtMs = 0),
        )
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 1uL))
        // The rate comes only after the screen was last drawn.
        val rated = CurrencyState(rates = persistentListOf(usdRate("100000")))
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(rated))

        sut.tapSend()
        advanceUntilIdle()

        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests).sendRequest(any(), any(), any(), anyOrNull(), endpoints.capture(), any(), any())
        assertEquals(listOf(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)), endpoints.firstValue)
        verify(walletRepo, never()).newRequestAddress(any())
    }

    @Test
    fun `a dollar request left without a way to be paid as it is built is not sent`() = test {
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.USD, 1uL))
        sut.toggleMethod(PaykitPaymentOption.Spending)
        val rated = CurrencyState(rates = persistentListOf(usdRate("100000")))
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(rated))

        whenever(context.getString(R.string.common__error)).thenReturn("Error")

        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("Error", awaitItem().title)
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        assertFalse(sut.uiState.value.isSending)
        assertFalse(sut.uiState.value.canSend)
    }

    @Test
    fun `a way that took the place of the one shown is not sent, and the user is told`() = test {
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        // Everything it would take to send the ways the state holds now.
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
        val sut = createSut()
        sut.start(PAYER)
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))

        ToastEventBus.events.test {
            sut.send(persistentListOf(USDT))
            advanceUntilIdle()

            assertEquals("Error", awaitItem().title)
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a fresh rate offers a bitcoin request every way`() = test {
        val sut = createRatedSut()

        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))

        assertEquals(listOf(LIGHTNING, ONCHAIN, USDT), sut.uiState.value.selectedMethods)
    }

    @Test
    fun `an old rate leaves USDT out of a bitcoin request that has another way`() = test {
        whenever(clock.now()).thenReturn(NOW + 11.minutes)
        val sut = createRatedSut()

        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))

        assertEquals(listOf(LIGHTNING, ONCHAIN), sut.uiState.value.selectedMethods)
    }

    @Test
    fun `an old rate leaves bitcoin out of a dollar request that has USDT`() = test {
        whenever(clock.now()).thenReturn(NOW + 11.minutes)
        val sut = createRatedSut()

        sut.setAmount(PaykitAmount(PaykitAsset.USD, 2_500uL))
        assertEquals(listOf(USDT), sut.uiState.value.selectedMethods)
        val usdt = ListEndpoint(USDT, "0xabc")
        whenever(requests.usdtEndpoint()).thenReturn(usdt)
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)

        sut.tapSend()
        advanceUntilIdle()

        val price = argumentCaptor<PaykitRequestPrice>()
        val endpoints = argumentCaptor<List<ListEndpoint>>()
        verify(requests)
            .sendRequest(any(), price.capture(), any(), anyOrNull(), endpoints.capture(), any(), any())
        assertNull(price.firstValue.sats)
        assertEquals(25_000_000uL, price.firstValue.usdtUnits)
        assertEquals(listOf(usdt), endpoints.firstValue)
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a request for USDT alone keeps it at an old rate and says that the rate is missing`() = test {
        whenever(context.getString(R.string.wallet__payment_request_rate_unavailable)).thenReturn("no rate")
        whenever(clock.now()).thenReturn(NOW + 11.minutes)
        val sut = createRatedSut()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        sut.toggleMethod(PaykitPaymentOption.Spending)
        sut.toggleMethod(PaykitPaymentOption.Savings)

        assertEquals(listOf(USDT), sut.uiState.value.selectedMethods)
        ToastEventBus.events.test {
            sut.tapSend()
            advanceUntilIdle()

            assertEquals("no rate", awaitItem().description)
        }
        verify(requests, never()).sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a rate that has aged by the time of sending leaves USDT out of the request and its price`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
        val sut = createRatedSut()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        advanceUntilIdle()
        whenever(clock.now()).thenReturn(NOW + 11.minutes)

        sut.tapSend()
        advanceUntilIdle()

        val price = argumentCaptor<PaykitRequestPrice>()
        verify(requests).sendRequest(any(), price.capture(), any(), anyOrNull(), any(), any(), any())
        assertEquals(bitcoin(25_000uL), price.firstValue)
        verify(requests, never()).usdtEndpoint()
    }

    @Test
    fun `a rate that turns fresh as Send is tapped adds no way the screen didn't show`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.usdtEndpoint()).thenReturn(ListEndpoint(USDT, "0xabc"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
        val later = NOW + 11.minutes
        whenever(clock.now()).thenReturn(later)
        val sut = createRatedSut()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        advanceUntilIdle()
        assertEquals(listOf(LIGHTNING, ONCHAIN), sut.uiState.value.selectedMethods)
        // The fresh rate comes only after the screen was last drawn.
        val rate = usdRate("100000").copy(lastUpdatedAt = later.toEpochMilliseconds())
        whenever(currencyRepo.currencyState)
            .thenReturn(MutableStateFlow(CurrencyState(rates = persistentListOf(rate))))

        sut.tapSend()
        advanceUntilIdle()

        val price = argumentCaptor<PaykitRequestPrice>()
        verify(requests).sendRequest(any(), price.capture(), any(), anyOrNull(), any(), any(), any())
        assertEquals(bitcoin(25_000uL), price.firstValue)
        verify(requests, never()).usdtEndpoint()
    }

    @Test
    fun `a way the state gains after the screen showed the others is not sent`() = test {
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        whenever(walletRepo.newRequestAddress(PAYER)).thenReturn(Result.success("bcrt1qfirst"))
        whenever(requests.usdtEndpoint()).thenReturn(ListEndpoint(USDT, "0xabc"))
        whenever(requests.sendRequest(any(), any(), any(), anyOrNull(), any(), any(), any())).thenReturn(kept)
        val later = NOW + 11.minutes
        whenever(clock.now()).thenReturn(later)
        val sut = createRatedSut()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        val shown = sut.uiState.value.selectedMethods
        assertEquals(listOf(LIGHTNING, ONCHAIN), shown)
        val rate = usdRate("100000").copy(lastUpdatedAt = later.toEpochMilliseconds())
        currencyState.update { it.copy(rates = persistentListOf(rate)) }
        advanceUntilIdle()
        assertEquals(listOf(LIGHTNING, ONCHAIN, USDT), sut.uiState.value.selectedMethods)

        sut.send(shown)
        advanceUntilIdle()

        val price = argumentCaptor<PaykitRequestPrice>()
        verify(requests).sendRequest(any(), price.capture(), any(), anyOrNull(), any(), any(), any())
        assertEquals(bitcoin(25_000uL), price.firstValue)
        verify(requests, never()).usdtEndpoint()
    }

    /** Send as tapped on a screen that shows the state as it stands. */
    private fun CreatePaymentRequestViewModel.tapSend() = send(uiState.value.selectedMethods)

    private fun createRatedSut(): CreatePaymentRequestViewModel {
        receivingMethods.value = listOf(LIGHTNING, ONCHAIN, USDT)
        currencyState.update { it.copy(rates = persistentListOf(usdRate("100000"))) }
        return createSut().also { it.start(PAYER) }
    }

    @Test
    fun `a request offers spending only while the channels can take its amount in`() = test {
        val sut = createSut()
        lightningInboundSats.value = 10_000uL
        sut.startFromContacts()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        assertEquals(listOf(ONCHAIN), sut.uiState.value.selectedMethods)

        sut.prefill(25_000uL, "")
        assertEquals(listOf(ONCHAIN), sut.uiState.value.selectedMethods)

        // Spark connected, which takes any amount.
        lightningInboundSats.value = null
        assertEquals(listOf(LIGHTNING, ONCHAIN), sut.uiState.value.selectedMethods)
    }

    @Test
    fun `a request needs at least one way to be paid`() = test {
        val sut = createSut()
        sut.setAmount(PaykitAmount(PaykitAsset.BTC, 25_000uL))
        advanceUntilIdle()
        assertEquals(listOf(LIGHTNING, ONCHAIN), sut.uiState.value.selectedMethods)

        sut.toggleMethod(PaykitPaymentOption.Savings)
        assertTrue(sut.uiState.value.canSend)
        sut.toggleMethod(PaykitPaymentOption.Spending)

        assertFalse(sut.uiState.value.canSend)
    }
}
