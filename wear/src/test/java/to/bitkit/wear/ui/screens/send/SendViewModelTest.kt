package to.bitkit.wear.ui.screens.send

import android.nfc.NfcAdapter
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import breez_sdk_spark.PrepareSendPaymentResponse
import com.synonym.bitkitcore.LnurlPayData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.FxRate
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.PreparedSend
import to.bitkit.wear.models.SendError
import to.bitkit.wear.models.SendRequest
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.nfc.NdefCodec
import to.bitkit.wear.nfc.nfcPaymentUri
import to.bitkit.wear.repositories.CurrencyRepo
import to.bitkit.wear.repositories.PaymentsRepo
import to.bitkit.wear.repositories.SendOutcome
import to.bitkit.wear.repositories.SendOutcomeRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.repositories.WalletState
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.security.FakeDeviceLock
import to.bitkit.wear.security.FakeForegroundMonitor
import to.bitkit.wear.security.FakeScreenMonitor
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.ui.LaunchRequest
import to.bitkit.wear.ui.Routes
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SendViewModelTest : BaseUnitTest() {
    private val paymentsRepo = mock<PaymentsRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val currencyRepo = mock<CurrencyRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val walletState = MutableStateFlow(WalletState(WalletStatus.Ready, 100_000uL, hasSynced = true))
    private val foregroundMonitor = FakeForegroundMonitor()
    private val screenMonitor = FakeScreenMonitor()
    private val ambientMonitor = AmbientMonitor()
    private val sendMonitor = SendMonitor()
    private val sendOutcomeRepo = mock<SendOutcomeRepo>()
    private val deviceLock = FakeDeviceLock()

    /** What the pending result's wait for its payment's outcome ends with, once completed. */
    private val outcome = CompletableDeferred<SendOutcome>()

    /** The outcomes of earlier payments the wearer was not shown yet. */
    private val outcomes = MutableStateFlow<List<SendOutcome>>(emptyList())
    private var isAwaitingOutcome = false
    private var elapsedMs = 1_000_000L

    @Before
    fun setUp() {
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever(currencyRepo.rates).thenReturn(MutableStateFlow(emptyList<FxRate>()))
        whenever(settingsStore.data).thenReturn(flowOf(WatchSettings()))
        whenever { paymentsRepo.skipConfirmation(any(), any()) }.thenReturn(false)
        whenever { walletRepo.start() }.thenReturn(Result.success(Unit))
        whenever(sendOutcomeRepo.outcomes).thenReturn(outcomes)
        whenever { sendOutcomeRepo.awaitTold() }.doSuspendableAnswer {
            outcomes.first { it.isEmpty() }
            Unit
        }
        whenever { sendOutcomeRepo.awaitLive(any()) }.doSuspendableAnswer {
            isAwaitingOutcome = true
            try {
                outcome.await()
            } finally {
                isAwaitingOutcome = false
            }
        }
    }

    private fun createSut(
        savedState: SavedStateHandle = SavedStateHandle(mapOf(Routes.SEND_INPUT to INPUT)),
    ) = SendViewModel(
        savedState,
        paymentsRepo,
        walletRepo,
        currencyRepo,
        settingsStore,
        foregroundMonitor,
        screenMonitor,
        ambientMonitor,
        sendMonitor,
        sendOutcomeRepo,
        deviceLock,
    ) { elapsedMs }

    @Test
    fun `the input is read only once the wallet is ready`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        stubInvoice(prepared())

        val sut = createSut()

        assertEquals(SendStep.Loading, sut.uiState.value.step)
        verify(paymentsRepo, never()).parse(any())

        walletState.update { it.copy(status = WalletStatus.Ready) }

        verify(paymentsRepo).parse(INPUT)
        assertIs<SendStep.Review>(sut.uiState.value.step)
    }

    @Test
    fun `an invoice with an amount goes straight to review without a small fee`() = test {
        stubInvoice(prepared(amountSats = 21_000uL, feeSats = 3uL))

        val sut = createSut()

        val step = assertIs<SendStep.Review>(sut.uiState.value.step)
        assertEquals(DisplayAmount("₿", "21 000"), step.amount)
        assertNull(step.fee)
        assertEquals("Coffee", step.payee)
        assertTrue(sut.uiState.value.isHoldEnabled)
    }

    @Test
    fun `a fee of at least one percent shows on review`() = test {
        stubInvoice(prepared(amountSats = 1_000uL, feeSats = 10uL))

        val sut = createSut()

        val step = assertIs<SendStep.Review>(sut.uiState.value.step)
        assertEquals(DisplayAmount("₿", "10"), step.fee)
    }

    @Test
    fun `nothing is sent before the hold completes`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))

        val sut = createSut()
        verify(paymentsRepo, never()).send(any())

        sut.onHoldComplete()

        verify(paymentsRepo).send(prepared)
    }

    @Test
    fun `quickpay sends without the review or the hold and ends on the same result`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        val sent = CompletableDeferred<Result<WatchPayment>>()
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { sent.await() }

        val sut = createSut()

        assertIs<SendStep.Sending>(sut.uiState.value.step)
        assertFalse(sut.uiState.value.isHoldEnabled)
        verify(paymentsRepo, times(1)).skipConfirmation(eq(prepared), any())

        sent.complete(Result.success(payment(PaymentState.Completed)))

        val done = assertIs<SendStep.Done>(sut.uiState.value.step)
        assertEquals(SendResult.Sent, done.result)
        verify(paymentsRepo, times(1)).send(prepared)
    }

    @Test
    fun `a request the phone handed over is reviewed and held, never paid under quickpay`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))

        val sut = createSut(SavedStateHandle(mapOf(Routes.SEND_INPUT to INPUT, Routes.SEND_HANDOFF to true)))

        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertTrue(sut.uiState.value.isHoldEnabled)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())

        sut.onHoldComplete()

        verify(paymentsRepo, times(1)).send(prepared)
    }

    @Test
    fun `quickpay still applies to a link that opened the app and waited a moment for the wallet`() = test {
        for (status in listOf(WalletStatus.Idle, WalletStatus.Paused, WalletStatus.Connecting)) {
            walletState.update { it.copy(status = status) }
            val prepared = prepared()
            stubInvoice(prepared)
            whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
            whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }

            val sut = createSut()
            walletState.update { it.copy(status = WalletStatus.Connecting) }
            elapsedMs += SendViewModel.QUICKPAY_WINDOW.inWholeMilliseconds
            walletState.update { it.copy(status = WalletStatus.Ready) }

            assertIs<SendStep.Sending>(sut.uiState.value.step, "$status")
        }
    }

    @Test
    fun `a link that waited long for the wallet is reviewed and held, never paid under quickpay`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

        val sut = createSut()
        elapsedMs += SendViewModel.QUICKPAY_WINDOW.inWholeMilliseconds + 1
        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertTrue(sut.uiState.value.isHoldEnabled)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a wallet that turns offline while the link waits for it ends on the offline error, without quickpay`() =
        test {
            for (status in listOf(WalletStatus.Idle, WalletStatus.Paused, WalletStatus.Connecting)) {
                walletState.update { it.copy(status = status) }
                stubInvoice(prepared())
                whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

                val sut = createSut()
                assertEquals(SendStep.Loading, sut.uiState.value.step, "$status")
                walletState.update { it.copy(status = WalletStatus.Connecting) }
                walletState.update { it.copy(status = WalletStatus.Offline) }
                // The network returns well within the QuickPay window: the dropped request stays dropped.
                walletState.update { it.copy(status = WalletStatus.Connecting) }
                walletState.update { it.copy(status = WalletStatus.Ready) }

                assertEquals(SendStep.Offline, sut.uiState.value.step, "$status")
                assertFalse(sut.uiState.value.isHoldEnabled)
                sut.onHoldComplete()
            }
            verify(paymentsRepo, never()).parse(any())
            verify(paymentsRepo, never()).skipConfirmation(any(), any())
            verify(paymentsRepo, never()).send(any())
        }

    @Test
    fun `a wallet that turns offline while quickpay is decided ends on the offline error and sends nothing`() =
        test {
            val prepared = prepared()
            stubInvoice(prepared)
            whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).doSuspendableAnswer {
                walletState.update { state -> state.copy(status = WalletStatus.Offline) }
                it.getArgument<() -> Boolean>(1)()
            }

            val sut = createSut()

            assertEquals(SendStep.Offline, sut.uiState.value.step)
            walletState.update { it.copy(status = WalletStatus.Ready) }
            assertEquals(SendStep.Offline, sut.uiState.value.step)
            verify(paymentsRepo, never()).send(any())
        }

    @Test
    fun `a flow rebuilt for a link that already had one is reviewed and held, never paid under quickpay`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }
        // The first flow ends on the review, as when the watch dimmed, and the wearer leaves without paying.
        ambientMonitor.set(true)
        val savedState = SavedStateHandle(mapOf(Routes.SEND_INPUT to INPUT))
        assertIs<SendStep.Review>(createSut(savedState).uiState.value.step)
        ambientMonitor.set(false)

        // The process is killed and the back stack restored: a new flow on what the first one saved.
        val restored = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) })
        val sut = createSut(restored)

        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertTrue(sut.uiState.value.isHoldEnabled)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())

        sut.onHoldComplete()

        verify(paymentsRepo).send(prepared)
    }

    @Test
    fun `a link whose wait crossed a lock, a pause or ambient mode is reviewed and held`() = test {
        val interruptions = listOf<Pair<String, () -> Unit>>(
            "lock" to {
                walletState.update { it.copy(status = WalletStatus.Locked) }
                walletState.update { it.copy(status = WalletStatus.Connecting) }
            },
            "pause" to {
                foregroundMonitor.isForeground.update { false }
                foregroundMonitor.isForeground.update { true }
            },
            "wallet pause" to {
                walletState.update { it.copy(status = WalletStatus.Paused) }
                walletState.update { it.copy(status = WalletStatus.Connecting) }
            },
            "ambient" to {
                ambientMonitor.set(true)
                ambientMonitor.set(false)
            },
        )
        for ((name, interrupt) in interruptions) {
            walletState.update { it.copy(status = WalletStatus.Connecting) }
            stubInvoice(prepared())
            whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

            val sut = createSut()
            interrupt()
            walletState.update { it.copy(status = WalletStatus.Ready) }

            assertIs<SendStep.Review>(sut.uiState.value.step, name)
        }
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a link that arrives on a locked watch is reviewed and held`() = test {
        walletState.update { it.copy(status = WalletStatus.Locked) }
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

        val sut = createSut()
        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
    }

    @Test
    fun `a wearer who looked away while quickpay was decided is asked to hold`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).doSuspendableAnswer {
            ambientMonitor.set(true)
            it.getArgument<() -> Boolean>(1)()
        }

        val sut = createSut()

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a flow whose screen left while quickpay was decided sends nothing`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        val decision = CompletableDeferred<Unit>()
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).doSuspendableAnswer {
            decision.await()
            it.getArgument<() -> Boolean>(1)()
        }
        val sut = createSut()

        // Another request took this flow off the back stack: its entry stops before its view model is cleared.
        sut.onShownChange(false)
        decision.complete(Unit)

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a flow whose screen is not shown asks no quickpay`() = test {
        val parsed = CompletableDeferred<Unit>()
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.prepare(any(), anyOrNull())).doSuspendableAnswer {
            parsed.await()
            Result.success(prepared)
        }
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)
        val sut = createSut()

        sut.onShownChange(false)
        parsed.complete(Unit)

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a screen paused while quickpay was decided is asked to hold, before the app reports the background`() =
        test {
            walletState.update { it.copy(status = WalletStatus.Connecting) }
            val prepared = prepared()
            stubInvoice(prepared)
            whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).doSuspendableAnswer {
                // The activity paused; the process still reads as foreground, as it does for about 700 ms.
                screenMonitor.pause(isBack = false)
                it.getArgument<() -> Boolean>(1)()
            }

            val sut = createSut()
            walletState.update { it.copy(status = WalletStatus.Ready) }

            assertIs<SendStep.Review>(sut.uiState.value.step)
            verify(paymentsRepo, never()).send(any())
        }

    @Test
    fun `a screen that paused and came back before pricing is reviewed and held`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

        val sut = createSut()
        screenMonitor.pause()
        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a pause between the link and the send screen is counted from the link`() = test {
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)
        // The link arrived at 3 pauses; the wearer left and came back while the app was still starting.
        screenMonitor.pauses.value = 4

        val sut = createSut(sendState(pausesAtArrival = 3))

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a screen not resumed when quickpay is decided is asked to hold`() = test {
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)
        screenMonitor.isResumed.value = false

        val sut = createSut()

        assertIs<SendStep.Review>(sut.uiState.value.step)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a link delivered to the open app pays under quickpay, the pause that delivered it counted`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).doSuspendableAnswer {
            it.getArgument<() -> Boolean>(1)()
        }
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))
        // Android pauses the activity to hand it a new intent; the link is stamped after that pause.
        screenMonitor.pauses.value = 5

        createSut(sendState(pausesAtArrival = 5))

        verify(paymentsRepo).send(prepared)
    }

    private fun sendState(pausesAtArrival: Long) =
        SavedStateHandle(mapOf(Routes.SEND_INPUT to INPUT, Routes.SEND_PAUSES to pausesAtArrival))

    @Test
    fun `a quickpay send that fails shows the failure like any other`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.Failed()))

        val sut = createSut()

        assertEquals(SendStep.Failed(SendFailure.Failed), sut.uiState.value.step)
    }

    @Test
    fun `without quickpay the send waits on review, written in the phone's unit`() = test {
        whenever(settingsStore.data)
            .thenReturn(flowOf(WatchSettings(displayUnit = BitcoinDisplayUnit.CLASSIC)))
        val prepared = prepared(amountSats = 21_000uL)
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(false)

        val sut = createSut()

        val step = assertIs<SendStep.Review>(sut.uiState.value.step)
        assertEquals("0.00021000", step.amount.text)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a flow restored after the process ended starts the wallet it waits for`() = test {
        walletState.update { WalletState() }
        whenever(walletRepo.start()).doSuspendableAnswer {
            walletState.update { it.copy(status = WalletStatus.Ready) }
            Result.success(Unit)
        }
        stubInvoice(prepared())

        val sut = createSut()

        verify(walletRepo).start()
        assertIs<SendStep.Review>(sut.uiState.value.step)
    }

    @Test
    fun `a flow that finds the wallet already starting does not start it again`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        stubInvoice(prepared())

        createSut()

        verify(walletRepo, never()).start()
    }

    @Test
    fun `a wallet that fails to start ends the flow instead of loading forever`() = test {
        walletState.update { WalletState(WalletStatus.Connecting) }
        stubInvoice(prepared())
        val sut = createSut()
        assertEquals(SendStep.Loading, sut.uiState.value.step)

        walletState.update { it.copy(status = WalletStatus.Error) }

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        verify(paymentsRepo, never()).parse(any())
    }

    @Test
    fun `a request that arrives offline ends on the offline error without being read`() = test {
        walletState.update { it.copy(status = WalletStatus.Offline) }
        stubInvoice(prepared())

        val sut = createSut()

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        assertFalse(sut.uiState.value.isHoldEnabled)
        verify(paymentsRepo, never()).parse(any())
    }

    @Test
    fun `going offline on review ends on the offline error and a completed hold sends nothing`() = test {
        stubInvoice(prepared())
        val sut = createSut()
        assertIs<SendStep.Review>(sut.uiState.value.step)

        walletState.update { it.copy(status = WalletStatus.Offline) }

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        assertFalse(sut.uiState.value.isHoldEnabled)
        sut.onHoldComplete()
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `going offline while pricing drops the request`() = test {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(INVOICE))
        whenever(paymentsRepo.prepare(INVOICE, null)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        assertEquals(SendStep.Loading, sut.uiState.value.step)

        walletState.update { it.copy(status = WalletStatus.Offline) }

        assertEquals(SendStep.Offline, sut.uiState.value.step)
    }

    @Test
    fun `the network coming back does not bring an offline request back`() = test {
        walletState.update { it.copy(status = WalletStatus.Offline) }
        stubInvoice(prepared())
        val sut = createSut()

        sut.effects.test {
            walletState.update { it.copy(status = WalletStatus.Ready) }

            assertEquals(SendStep.Offline, sut.uiState.value.step)
            verify(paymentsRepo, never()).parse(any())
            verify(paymentsRepo, never()).send(any())
            sut.onHoldComplete()
            sut.onCloseClick()
            assertEquals(SendEffect.Close, awaitItem())
        }
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `going offline once the send started keeps its outcome`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        sut.onHoldComplete()

        walletState.update { it.copy(status = WalletStatus.Offline) }

        assertIs<SendStep.Sending>(sut.uiState.value.step)
    }

    @Test
    fun `a sent payment shows the check and then closes the flow`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            assertEquals(SendStep.Done(SendResult.Sent, DisplayAmount("₿", "21 000")), sut.uiState.value.step)
            expectNoEvents()

            testScheduler.advanceTimeBy(SendViewModel.SENT_CLOSE_DELAY + 1.seconds)
            assertEquals(SendEffect.Close, awaitItem())
        }
    }

    @Test
    fun `a payment that did not settle shows as pending`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            assertEquals(SendStep.Done(SendResult.Pending, DisplayAmount("₿", "21 000")), sut.uiState.value.step)
            assertFalse(sut.uiState.value.isBusy)

            testScheduler.advanceTimeBy(SendViewModel.PENDING_CLOSE_DELAY - 1.seconds)
            expectNoEvents()
            testScheduler.advanceTimeBy(2.seconds)
            assertEquals(SendEffect.Close, awaitItem())
        }
        assertEquals(5.seconds, SendViewModel.PENDING_CLOSE_DELAY)
    }

    @Test
    fun `a pending payment that settles while it shows switches to sent, with the amount paid`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            assertEquals(SendResult.Pending, assertIs<SendStep.Done>(sut.uiState.value.step).result)

            outcome.complete(SendOutcome("send", 20_000uL, isSent = true))

            assertEquals(SendStep.Done(SendResult.Sent, DisplayAmount("₿", "20 000")), sut.uiState.value.step)
            expectNoEvents()
            testScheduler.advanceTimeBy(SendViewModel.SENT_CLOSE_DELAY + 1.seconds)
            assertEquals(SendEffect.Close, awaitItem())
        }
        verify(sendOutcomeRepo, never()).enqueue(any())
        verify(sendOutcomeRepo).consume("send")
    }

    @Test
    fun `a pending payment that fails while it shows switches to the failure and stays`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()

            outcome.complete(SendOutcome("send", 21_000uL, isSent = false))

            assertEquals(SendStep.Failed(SendFailure.Failed), sut.uiState.value.step)
            testScheduler.advanceTimeBy(SendViewModel.PENDING_CLOSE_DELAY + 1.seconds)
            expectNoEvents()
        }
        verify(sendOutcomeRepo).consume("send")
    }

    @Test
    fun `an outcome that arrives after the activity paused is left to the overlay, before the app reports it`() =
        test {
            val prepared = prepared()
            stubInvoice(prepared)
            whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
            val sut = createSut()

            sut.effects.test {
                sut.onHoldComplete()
                // The process still reads as foreground, as it does for about 700 ms after the activity stops.
                screenMonitor.pause(isBack = false)

                outcome.complete(SendOutcome("send", 21_000uL, isSent = true))

                assertEquals(SendEffect.Close, awaitItem())
            }
            verify(sendOutcomeRepo).enqueue(SendOutcome("send", 21_000uL, isSent = true))
            verify(sendOutcomeRepo, never()).consume(any())
        }

    @Test
    fun `an outcome that arrives in ambient mode is left to the overlay and the flow closes`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            ambientMonitor.set(true)

            outcome.complete(SendOutcome("send", 21_000uL, isSent = true))

            assertEquals(SendEffect.Close, awaitItem())
        }
        verify(sendOutcomeRepo).enqueue(SendOutcome("send", 21_000uL, isSent = true))
        verify(sendOutcomeRepo, never()).consume(any())
    }

    @Test
    fun `an outcome that arrives with the app off screen is left to the overlay, never shown unseen`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()
        sut.onHoldComplete()
        // The wearer pressed the crown on "Pending": the view model lives on behind the watch face.
        foregroundMonitor.isForeground.update { false }

        outcome.complete(SendOutcome("send", 21_000uL, isSent = false))

        verify(sendOutcomeRepo).enqueue(SendOutcome("send", 21_000uL, isSent = false))
        verify(sendOutcomeRepo, never()).consume(any())
        assertEquals(SendResult.Pending, assertIs<SendStep.Done>(sut.uiState.value.step).result)
    }

    @Test
    fun `an outcome that arrives under the lock screen is left to the overlay and the flow closes`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            // The keyguard came up over "Pending", with the display awake and the app still in front.
            deviceLock.isLocked.update { true }

            outcome.complete(SendOutcome("send", 21_000uL, isSent = true))

            assertEquals(SendEffect.Close, awaitItem())
        }
        verify(sendOutcomeRepo).enqueue(SendOutcome("send", 21_000uL, isSent = true))
        verify(sendOutcomeRepo, never()).consume(any())
        assertEquals(SendResult.Pending, assertIs<SendStep.Done>(sut.uiState.value.step).result)
    }

    @Test
    fun `an outcome that arrives after the flow's screen left is left to the overlay`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()
        sut.onHoldComplete()
        sut.onShownChange(false)

        outcome.complete(SendOutcome("send", 21_000uL, isSent = true))

        verify(sendOutcomeRepo).enqueue(SendOutcome("send", 21_000uL, isSent = true))
        verify(sendOutcomeRepo, never()).consume(any())
    }

    @Test
    fun `a flow waits at its start until earlier outcomes were shown, and no outcome covers it from then on`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        outcomes.update { listOf(SendOutcome("earlier", 1_000uL, isSent = false)) }

        val sut = createSut()

        assertEquals(SendStep.Loading, sut.uiState.value.step)
        assertFalse(sendMonitor.isOutcomeHeld.value)
        verify(paymentsRepo, never()).parse(any())

        outcomes.update { emptyList() }

        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertTrue(sendMonitor.isOutcomeHeld.value)

        // A flow whose screen left, as for the app in the background, holds nothing back; back on screen it does.
        sut.onShownChange(false)
        assertFalse(sendMonitor.isOutcomeHeld.value)
        sut.onShownChange(true)
        assertTrue(sendMonitor.isOutcomeHeld.value)
    }

    @Test
    fun `a flow whose wallet left while it waited for an outcome waits for the wallet again`() = test {
        stubInvoice(prepared())
        outcomes.update { listOf(SendOutcome("earlier", 1_000uL, isSent = false)) }
        val sut = createSut()

        walletState.update { it.copy(status = WalletStatus.Connecting) }
        outcomes.update { emptyList() }

        assertEquals(SendStep.Loading, sut.uiState.value.step)
        verify(paymentsRepo, never()).parse(any())
        // Still at its start, so an outcome that arrives now is shown before the flow goes on.
        assertFalse(sendMonitor.isOutcomeHeld.value)
        outcomes.update { listOf(SendOutcome("later", 500uL, isSent = true)) }

        walletState.update { it.copy(status = WalletStatus.Ready) }

        verify(paymentsRepo, never()).parse(any())

        outcomes.update { emptyList() }

        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertTrue(sendMonitor.isOutcomeHeld.value)
    }

    @Test
    fun `quickpay pays only after an earlier payment's outcome was shown`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))
        outcomes.update { listOf(SendOutcome("earlier", 21_000uL, isSent = false)) }

        val sut = createSut()
        testScheduler.advanceTimeBy(2.seconds)

        verify(paymentsRepo, never()).send(any())

        outcomes.update { emptyList() }

        verify(paymentsRepo).send(prepared)
        assertEquals(SendResult.Sent, assertIs<SendStep.Done>(sut.uiState.value.step).result)
    }

    @Test
    fun `a flow that ended offline while it waited at its start is not covered either`() = test {
        outcomes.update { listOf(SendOutcome("earlier", 1_000uL, isSent = false)) }
        val sut = createSut()

        walletState.update { it.copy(status = WalletStatus.Offline) }

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        assertTrue(sendMonitor.isOutcomeHeld.value)
    }

    @Test
    fun `an outcome after the pending result closed is not waited for`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Pending)))
        val sut = createSut()

        sut.onHoldComplete()
        assertTrue(isAwaitingOutcome)
        verify(sendOutcomeRepo).awaitLive("send")
        testScheduler.advanceTimeBy(SendViewModel.PENDING_CLOSE_DELAY + 1.seconds)

        assertFalse(isAwaitingOutcome)
    }

    @Test
    fun `an unknown outcome never shows as a failure`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.Unknown(paymentId = "key-0")))
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendResult.Unknown, assertIs<SendStep.Done>(sut.uiState.value.step).result)
        verify(sendOutcomeRepo).awaitLive("key-0")
    }

    @Test
    fun `a sent result the wearer read is not told again, one shown to nobody is left to the overlay`() = test {
        for (isLeft in listOf(true, false)) {
            screenMonitor.isResumed.value = true
            val prepared = prepared()
            stubInvoice(prepared)
            whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))
            val sut = createSut()

            sut.onHoldComplete()
            if (isLeft) screenMonitor.pause(isBack = false)
            testScheduler.advanceTimeBy(SendViewModel.SENT_CLOSE_DELAY + 1.seconds)

            if (isLeft) verify(sendOutcomeRepo, never()).consume(any()) else verify(sendOutcomeRepo).consume("send")
        }
    }

    @Test
    fun `a failure the wearer reads is not told again`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.Failed(paymentId = "key-0")))
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendStep.Failed(SendFailure.Failed), sut.uiState.value.step)
        verify(sendOutcomeRepo).consume("key-0")
    }

    @Test
    fun `a sent payment shows the amount spark paid`() = test {
        val prepared = prepared(amountSats = 5_000uL)
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendStep.Done(SendResult.Sent, DisplayAmount("₿", "21 000")), sut.uiState.value.step)
    }

    @Test
    fun `a payment already under way shows as pending, never as a failure`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.InFlight()))
        val sut = createSut()

        sut.effects.test {
            sut.onHoldComplete()
            assertEquals(SendResult.Pending, assertIs<SendStep.Done>(sut.uiState.value.step).result)

            testScheduler.advanceTimeBy(SendViewModel.PENDING_CLOSE_DELAY + 1.seconds)
            assertEquals(SendEffect.Close, awaitItem())
        }
    }

    @Test
    fun `a wallet busy with another send is a failure, never pending`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.Busy()))
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendStep.Failed(SendFailure.Busy), sut.uiState.value.step)
    }

    @Test
    fun `a request found under way before the review shows as pending and closes`() = test {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(INVOICE))
        whenever(paymentsRepo.prepare(INVOICE, null))
            .thenReturn(Result.failure(SendError.InFlight("key-0", amountSats = 20_000uL)))

        val sut = createSut()

        sut.effects.test {
            assertEquals(SendStep.Done(SendResult.Pending, DisplayAmount("₿", "20 000")), sut.uiState.value.step)
            // Watched before the wait, so its outcome is found even when nothing noted the payment yet.
            inOrder(sendOutcomeRepo) {
                verify(sendOutcomeRepo).watch("key-0", reservation = null)
                verify(sendOutcomeRepo).awaitLive("key-0")
            }
            verify(paymentsRepo, never()).skipConfirmation(any(), any())
            verify(paymentsRepo, never()).send(any())
            testScheduler.advanceTimeBy(SendViewModel.PENDING_CLOSE_DELAY + 1.seconds)
            assertEquals(SendEffect.Close, awaitItem())
        }
    }

    @Test
    fun `a hold that finds the wallet not ready returns to the review, with the hold off until it is ready`() =
        test {
            val prepared = prepared()
            stubInvoice(prepared)
            val started = CompletableDeferred<Result<Unit>>()
            whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.NotReady()))
            whenever(walletRepo.start()).doSuspendableAnswer {
                walletState.update { it.copy(status = WalletStatus.Connecting) }
                started.await()
            }
            val sut = createSut()

            sut.onHoldComplete()

            assertIs<SendStep.Review>(sut.uiState.value.step)
            assertFalse(sut.uiState.value.isHoldEnabled)
            assertFalse(sut.uiState.value.isBusy)
            sut.onHoldComplete()
            verify(paymentsRepo, times(1)).send(prepared)

            walletState.update { it.copy(status = WalletStatus.Ready) }
            started.complete(Result.success(Unit))
            whenever(paymentsRepo.send(prepared)).thenReturn(Result.success(payment(PaymentState.Completed)))

            assertTrue(sut.uiState.value.isHoldEnabled)
            sut.onHoldComplete()
            assertEquals(SendResult.Sent, assertIs<SendStep.Done>(sut.uiState.value.step).result)
        }

    @Test
    fun `a hold that finds the wallet not ready keeps the hold off when the wallet's status never changed`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        val started = CompletableDeferred<Result<Unit>>()
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.NotReady()))
        whenever(walletRepo.start()).doSuspendableAnswer { started.await() }
        val sut = createSut()

        sut.onHoldComplete()
        assertIs<SendStep.Review>(sut.uiState.value.step)
        assertFalse(sut.uiState.value.isHoldEnabled)

        started.complete(Result.success(Unit))

        assertTrue(sut.uiState.value.isHoldEnabled)
    }

    @Test
    fun `a hold that finds the wallet not ready ends on the offline error when the wallet is offline`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.NotReady()))
        whenever(walletRepo.start()).doSuspendableAnswer {
            walletState.update { it.copy(status = WalletStatus.Offline) }
            Result.failure(SendError.NotReady())
        }
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        assertFalse(sut.uiState.value.isHoldEnabled)
    }

    @Test
    fun `a hold that finds the wallet not ready ends on the offline error when it went offline during the send`() =
        test {
            for (status in listOf(WalletStatus.Offline, WalletStatus.Error)) {
                walletState.update { it.copy(status = WalletStatus.Ready) }
                val prepared = prepared()
                stubInvoice(prepared)
                // Offline while Sending, which the flow ignores then; the start leaves it as it was, emitting nothing.
                whenever(paymentsRepo.send(prepared)).doSuspendableAnswer {
                    walletState.update { it.copy(status = status) }
                    // The flow sees the status while it still shows Sending, and ignores it there.
                    yield()
                    Result.failure(SendError.NotReady())
                }
                whenever(walletRepo.start()).thenReturn(Result.failure(SendError.NotReady()))
                val sut = createSut()

                sut.onHoldComplete()

                assertEquals(SendStep.Offline, sut.uiState.value.step, "$status")
                assertFalse(sut.uiState.value.isHoldEnabled, "$status")
            }
        }

    @Test
    fun `a failed send shows its reason`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).thenReturn(Result.failure(SendError.Failed()))
        val sut = createSut()

        sut.onHoldComplete()

        assertEquals(SendStep.Failed(SendFailure.Failed), sut.uiState.value.step)
    }

    @Test
    fun `a slow send says it is waiting for the network`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        sut.onHoldComplete()
        assertEquals(SendStep.Sending(isWaiting = false), sut.uiState.value.step)
        assertTrue(sut.uiState.value.isBusy)

        sendMonitor.setSyncing(true)
        testScheduler.advanceTimeBy(SendViewModel.WAITING_HINT_DELAY + 1.seconds)
        assertEquals(SendStep.Sending(isWaiting = true), sut.uiState.value.step)
    }

    @Test
    fun `a send whose wallet went offline says it is waiting for the network, until it is back`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        sut.onHoldComplete()

        walletState.update { it.copy(status = WalletStatus.Offline) }
        testScheduler.advanceTimeBy(SendViewModel.WAITING_HINT_DELAY + 1.seconds)
        assertEquals(SendStep.Sending(isWaiting = true), sut.uiState.value.step)

        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertEquals(SendStep.Sending(isWaiting = false), sut.uiState.value.step)
    }

    @Test
    fun `a send stops blaming the network once spark has it, and never does while it settles`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        sut.onHoldComplete()
        sendMonitor.setSyncing(true)
        testScheduler.advanceTimeBy(SendViewModel.WAITING_HINT_DELAY + 1.seconds)

        sendMonitor.setSyncing(false)

        assertEquals(SendStep.Sending(isWaiting = false), sut.uiState.value.step)
        testScheduler.advanceTimeBy(PaymentsRepo.SETTLE_TIMEOUT)
        assertEquals(SendStep.Sending(isWaiting = false), sut.uiState.value.step)
    }

    @Test
    fun `an own invoice is refused before the hold`() = test {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.failure(SendError.OwnInvoice()))

        val sut = createSut()

        assertEquals(SendStep.Failed(SendFailure.OwnInvoice), sut.uiState.value.step)
        verify(paymentsRepo, never()).prepare(any(), anyOrNull())
    }

    @Test
    fun `a short balance is refused before the hold`() = test {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(INVOICE))
        whenever(paymentsRepo.prepare(INVOICE, null))
            .thenReturn(Result.failure(SendError.InsufficientBalance(shortfallSats = 500uL)))

        val sut = createSut()

        assertEquals(SendStep.Failed(SendFailure.Insufficient), sut.uiState.value.step)
    }

    @Test
    fun `an amountless invoice asks for the amount and prices the typed one`() = test {
        val request = SendRequest.Invoice(BOLT11, amountSats = null, description = null)
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(request))
        whenever(paymentsRepo.prepare(request, 2_100uL)).thenReturn(Result.success(prepared(amountSats = 2_100uL)))
        val sut = createSut()

        assertEquals(SendStep.Amount(), sut.uiState.value.step)
        verify(paymentsRepo, never()).prepare(any(), anyOrNull())

        sut.onAmountChange("2a1 00")
        assertEquals("2100", sut.uiState.value.amountText)
        sut.onAmountConfirm()

        verify(paymentsRepo).prepare(request, 2_100uL)
        assertIs<SendStep.Review>(sut.uiState.value.step)
    }

    @Test
    fun `an amount outside the lnurl range is refused without pricing`() = test {
        val request = SendRequest.Lnurl(lnurl(), minSats = 10uL, maxSats = 1_000uL, payee = "satoshi@pay.example")
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(request))
        val sut = createSut()
        assertEquals(SendStep.Amount(minSats = 10uL, maxSats = 1_000uL), sut.uiState.value.step)

        sut.onAmountChange("5000")
        sut.onAmountConfirm()

        assertEquals(SendStep.Amount(minSats = 10uL, maxSats = 1_000uL, isOutOfRange = true), sut.uiState.value.step)
        verify(paymentsRepo, never()).prepare(any(), anyOrNull())

        sut.onAmountChange("500")
        assertFalse(assertIs<SendStep.Amount>(sut.uiState.value.step).isOutOfRange)
    }

    // region nfc tap

    @Test
    fun `a tapped tag opens the review of its request, and nothing is sent before the hold`() = test {
        stubInvoice(prepared(amountSats = 21_000uL))

        val sut = createSut(tapped())

        val step = assertIs<SendStep.Review>(sut.uiState.value.step)
        assertEquals(DisplayAmount("₿", "21 000"), step.amount)
        verify(paymentsRepo).parse(INPUT)
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a tap counts as attended, so quickpay pays it without the hold`() = test {
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }

        val sut = createSut(tapped())

        assertIs<SendStep.Sending>(sut.uiState.value.step)
        verify(paymentsRepo, times(1)).send(prepared)
    }

    @Test
    fun `a tap that brought the app back from the background is attended once the wallet runs again`() = test {
        walletState.update { it.copy(status = WalletStatus.Paused) }
        val prepared = prepared()
        stubInvoice(prepared)
        whenever(paymentsRepo.skipConfirmation(eq(prepared), any())).thenReturn(true)
        whenever(paymentsRepo.send(prepared)).doSuspendableAnswer { awaitCancellation() }

        val sut = createSut(tapped())
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        elapsedMs += 5_000
        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertIs<SendStep.Sending>(sut.uiState.value.step)
    }

    @Test
    fun `a tap on a locked watch, or one the wearer left, is reviewed and held`() = test {
        stubInvoice(prepared())
        whenever(paymentsRepo.skipConfirmation(any(), any())).thenReturn(true)

        walletState.update { it.copy(status = WalletStatus.Locked) }
        val locked = createSut(tapped())
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertIs<SendStep.Review>(locked.uiState.value.step)

        walletState.update { it.copy(status = WalletStatus.Connecting) }
        val left = createSut(tapped())
        foregroundMonitor.isForeground.value = false
        foregroundMonitor.isForeground.value = true
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertIs<SendStep.Review>(left.uiState.value.step)

        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    @Test
    fun `a tap while offline ends on the offline error`() = test {
        walletState.update { it.copy(status = WalletStatus.Offline) }

        val sut = createSut(tapped())

        assertEquals(SendStep.Offline, sut.uiState.value.step)
        verify(paymentsRepo, never()).parse(any())
    }

    @Test
    fun `a tap on a tag with the watch's own invoice ends on the own invoice error`() = test {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.failure(SendError.OwnInvoice()))

        val sut = createSut(tapped())

        assertEquals(SendStep.Failed(SendFailure.OwnInvoice), sut.uiState.value.step)
        verify(paymentsRepo, never()).skipConfirmation(any(), any())
        verify(paymentsRepo, never()).send(any())
    }

    /**
     * The saved state of the send flow a tapped tag opens: the tag another Bitkit offers for [BOLT11], read from its
     * record, taken as a launch request and passed on as the route's input, as `WearNavHost` does.
     */
    private fun tapped(): SavedStateHandle {
        val uri = nfcPaymentUri(BOLT11)!!
        val request = LaunchRequest.from(
            NfcAdapter.ACTION_NDEF_DISCOVERED,
            data = uri,
            open = null,
            tagTexts = NdefCodec.decodeTexts(NdefCodec.encodeUriMessage(uri)),
        )
        return SavedStateHandle(mapOf(Routes.SEND_INPUT to assertIs<LaunchRequest.Send>(request).input))
    }

    // endregion

    private suspend fun stubInvoice(prepared: PreparedSend) {
        whenever(paymentsRepo.parse(INPUT)).thenReturn(Result.success(INVOICE))
        whenever(paymentsRepo.prepare(INVOICE, null)).thenReturn(Result.success(prepared))
    }

    private fun prepared(amountSats: ULong = 21_000uL, feeSats: ULong = 0uL) = PreparedSend(
        amountSats = amountSats,
        feeSats = feeSats,
        payee = null,
        response = mock<PrepareSendPaymentResponse>(),
        paymentHash = "ab12",
        expiresAtSecs = 1_800_003_600uL,
        sparkPayee = null,
        transferKey = "transfer",
    )

    private fun payment(state: PaymentState) = WatchPayment(
        id = "send",
        isSent = true,
        amountSats = 21_000uL,
        feeSats = 0uL,
        timestampSecs = 1_800_000_000uL,
        state = state,
    )

    private fun lnurl() = LnurlPayData(
        uri = "lnurl1abc",
        callback = "https://pay.example/lnurlp/satoshi/callback",
        minSendable = 10_000uL,
        maxSendable = 1_000_000uL,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    private companion object {
        const val BOLT11 = "lnbcrt1invoice"
        const val INPUT = "lightning:$BOLT11"
        val INVOICE = SendRequest.Invoice(BOLT11, amountSats = 21_000uL, description = "Coffee")
    }
}
