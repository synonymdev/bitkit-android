package to.bitkit.wear.ui.screens.receive

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.ReceiveError
import to.bitkit.wear.models.ReceiveInvoice
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.repositories.PaymentsRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.repositories.WalletState
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.security.FakeNfcMonitor
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ReceiveViewModelTest : BaseUnitTest() {
    private val paymentsRepo = mock<PaymentsRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(WatchSettings()) }
    private val walletState = MutableStateFlow(WalletState(WalletStatus.Ready, 0uL, hasSynced = true))

    /** The watch's wall clock, which the tests move apart from the scheduler's time, as a sleeping watch does. */
    private var now = NOW
    private var revocations = 0

    @Before
    fun setUp() {
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever { paymentsRepo.findPaid(any()) }.thenReturn(Result.success(null))
    }

    private val created = mutableListOf<ReceiveViewModel>()

    private val nfcMonitor = FakeNfcMonitor()
    private val sendMonitor = SendMonitor()

    private fun createSut() =
        ReceiveViewModel(paymentsRepo, walletRepo, settingsStore, nfcMonitor, sendMonitor, { now }, { revocations++ })
            .also { created += it }

    /** An unpaid invoice is replaced forever, so the view models stop before the test drains its scheduler. */
    override fun onTestEnd() = created.forEach { it.viewModelScope.cancel() }

    @Test
    fun `shows the uppercased invoice once the wallet is ready`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }

        val sut = createSut()

        assertTrue(sut.uiState.value.isLoading)
        verify(paymentsRepo, never()).createInvoice()

        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a paid invoice turns into the check with its amount`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).thenReturn(payment(21_000uL))

        val sut = createSut()

        assertNull(sut.uiState.value.qrContent)
        assertEquals(DisplayAmount("₿", "21 000"), sut.uiState.value.paidAmount)
    }

    @Test
    fun `a new invoice replaces the paid one on refresh`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).thenReturn(payment(21_000uL))
        val sut = createSut()
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }

        sut.onRefreshClick()

        assertNull(sut.uiState.value.paidAmount)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        verify(paymentsRepo, times(2)).createInvoice()
    }

    @Test
    fun `an invoice is replaced shortly before it expires`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        createSut()
        verify(paymentsRepo, times(1)).createInvoice()

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN - 1.seconds)
        verify(paymentsRepo, times(1)).createInvoice()

        testScheduler.advanceTimeBy(2.seconds)
        verify(paymentsRepo, times(2)).createInvoice()
    }

    @Test
    fun `the invoice stays on screen until its replacement exists`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        walletState.update { it.copy(status = WalletStatus.Offline) }
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice("lnbcrt1next")))

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN + 1.seconds)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)

        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertEquals("LNBCRT1NEXT", sut.uiState.value.qrContent)
    }

    @Test
    fun `a payment of the replaced invoice still shows the check, until that invoice expires`() = test {
        val paid = CompletableDeferred<WatchPayment>()
        val first = invoice()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(first))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer {
            if (it.arguments[0] == first) paid.await() else awaitCancellation()
        }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice("lnbcrt1next", hash = "cd34")))

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN + 30.seconds)
        assertEquals("LNBCRT1NEXT", sut.uiState.value.qrContent)

        paid.complete(payment(21_000uL))

        assertEquals(DisplayAmount("₿", "21 000"), sut.uiState.value.paidAmount)
        assertNull(sut.uiState.value.qrContent)
    }

    @Test
    fun `a payment that arrives while the replacement is being made shows the check`() = test {
        val paid = CompletableDeferred<WatchPayment>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { paid.await() }
        val sut = createSut()
        walletState.update { it.copy(status = WalletStatus.Offline) }

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN + 10.seconds)
        paid.complete(payment(21_000uL))

        assertEquals(DisplayAmount("₿", "21 000"), sut.uiState.value.paidAmount)
    }

    @Test
    fun `a replaced invoice is no longer watched once it expired`() = test {
        var watched = 0
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer {
            watched++
            try {
                awaitCancellation()
            } finally {
                watched--
            }
        }
        createSut()
        whenever(paymentsRepo.createInvoice())
            .thenReturn(Result.success(invoice("lnbcrt1next", lifetime = 2 * LIFETIME)))

        testScheduler.advanceTimeBy(LIFETIME.seconds - 1.seconds)
        assertEquals(2, watched)

        testScheduler.advanceTimeBy(2.seconds)
        assertEquals(1, watched)
    }

    @Test
    fun `a replacement that fails is tried again while the invoice on screen is valid`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.failure(ReceiveError.NotReady()))

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN + 1.seconds)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertFalse(sut.uiState.value.isError)

        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice("lnbcrt1next")))
        testScheduler.advanceTimeBy(ReceiveViewModel.RETRY_DELAY)

        assertEquals("LNBCRT1NEXT", sut.uiState.value.qrContent)
    }

    @Test
    fun `a replacement that keeps failing shows the error only once the invoice is about to expire`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.failure(ReceiveError.NotReady()))

        testScheduler.advanceTimeBy(LIFETIME.seconds - 1.seconds)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)

        testScheduler.advanceTimeBy(2.seconds)
        assertTrue(sut.uiState.value.isError)
        assertNull(sut.uiState.value.qrContent)
    }

    @Test
    fun `an invoice that expires before the wallet is ready again leaves the screen`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        walletState.update { it.copy(status = WalletStatus.Offline) }

        testScheduler.advanceTimeBy(LIFETIME.seconds + 1.seconds)

        assertNull(sut.uiState.value.qrContent)
        assertTrue(sut.uiState.value.isLoading)
    }

    @Test
    fun `an invoice the watch's clock takes for expired still shows for a moment`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice(lifetime = 0)))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        createSut()

        testScheduler.advanceTimeBy(ReceiveViewModel.MIN_LIFETIME - 1.seconds)
        verify(paymentsRepo, times(1)).createInvoice()

        testScheduler.advanceTimeBy(2.seconds)
        verify(paymentsRepo, times(2)).createInvoice()
    }

    @Test
    fun `a failed invoice shows the error until retried`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.failure(ReceiveError.NotReady()))
        val sut = createSut()

        assertTrue(sut.uiState.value.isError)
        assertNull(sut.uiState.value.qrContent)

        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        sut.onRefreshClick()

        assertFalse(sut.uiState.value.isError)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
    }

    @Test
    fun `a wallet that fails to start shows the error, and the retry starts it again`() = test {
        walletState.update { WalletState(WalletStatus.Connecting) }
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        walletState.update { it.copy(status = WalletStatus.Error) }

        assertTrue(sut.uiState.value.isError)
        verify(paymentsRepo, never()).createInvoice()

        whenever(walletRepo.start()).doSuspendableAnswer {
            walletState.update { it.copy(status = WalletStatus.Ready) }
            Result.success(Unit)
        }
        sut.onRefreshClick()

        verify(walletRepo).start()
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
    }

    // region nfc tag

    @Test
    fun `the invoice on screen is the tag's request, as a lowercase lightning uri`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }

        val sut = createSut()

        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)
    }

    @Test
    fun `no tag request exists while the invoice is made or failed`() = test {
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.failure(ReceiveError.NotReady()))
        val sut = createSut()
        assertNull(sut.uiState.value.nfcUri)

        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertTrue(sut.uiState.value.isError)
        assertNull(sut.uiState.value.nfcUri)
    }

    @Test
    fun `the tag request is taken away whenever the wallet stops being ready, and comes back with it`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        for (status in WalletStatus.entries - WalletStatus.Ready) {
            walletState.update { it.copy(status = status) }
            assertNull(sut.uiState.value.nfcUri, "$status")
            assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent, "$status")

            walletState.update { it.copy(status = WalletStatus.Ready) }
            assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri, "$status")
        }
    }

    @Test
    fun `a paid invoice is no longer the tag's request`() = test {
        val paid = CompletableDeferred<WatchPayment>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { paid.await() }
        val sut = createSut()
        val states = mutableListOf<ReceiveUiState>()
        val collector = backgroundScope.launch { sut.uiState.collect { states += it } }
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        paid.complete(payment(21_000uL))

        assertNull(sut.uiState.value.nfcUri)
        assertEquals(DisplayAmount("₿", "21 000"), sut.uiState.value.paidAmount)
        // Nor in any state between the payment and the check.
        val afterPaid = states.dropWhile { it.nfcUri == null }.dropWhile { it.nfcUri != null }
        assertTrue(afterPaid.isNotEmpty())
        assertTrue(afterPaid.all { it.nfcUri == null })
        collector.cancel()

        // The wallet's status moving afterwards brings nothing back.
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertNull(sut.uiState.value.nfcUri)
    }

    @Test
    fun `the replacement becomes the tag's request, and the replaced invoice never returns`() = test {
        whenever(paymentsRepo.createInvoice())
            .thenReturn(Result.success(invoice()))
            .thenReturn(Result.success(invoice("lnbcrt1next", hash = "cd34")))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        testScheduler.advanceTimeBy(LIFETIME.seconds - ReceiveViewModel.EXPIRY_MARGIN - 1.seconds)
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        testScheduler.advanceTimeBy(2.seconds)
        assertEquals("LNBCRT1NEXT", sut.uiState.value.qrContent)
        assertEquals("lightning:lnbcrt1next", sut.uiState.value.nfcUri)

        // Past the first invoice's expiry, and across a wallet that reconnects, the tag stays on the new invoice.
        testScheduler.advanceTimeBy(EXPIRY_MARGIN_AND_MORE)
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        assertNull(sut.uiState.value.nfcUri)
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertEquals("lightning:lnbcrt1next", sut.uiState.value.nfcUri)
    }

    @Test
    fun `an invoice still on screen at its expiry is no longer the tag's request`() = test {
        whenever(paymentsRepo.createInvoice())
            .thenReturn(Result.success(invoice()))
            .thenReturn(Result.failure(ReceiveError.NotReady()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        testScheduler.advanceTimeBy(LIFETIME.seconds - 1.seconds)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        testScheduler.advanceTimeBy(2.seconds)
        assertNull(sut.uiState.value.nfcUri)
    }

    @Test
    fun `an invoice the watch's clock takes for expired shows as a qr but is never the tag's request`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice(lifetime = 0)))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }

        val sut = createSut()

        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertNull(sut.uiState.value.nfcUri)
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertNull(sut.uiState.value.nfcUri)
    }

    @Test
    fun `asking for a new invoice drops the old tag request before the new invoice exists`() = test {
        val next = CompletableDeferred<Result<ReceiveInvoice>>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).doSuspendableAnswer { next.await() }

        sut.onRefreshClick()

        assertNull(sut.uiState.value.nfcUri)
        next.complete(Result.success(invoice("lnbcrt1next", hash = "cd34")))
        assertEquals("lightning:lnbcrt1next", sut.uiState.value.nfcUri)
    }

    @Test
    fun `a paid invoice's request is taken from the nfc service at once`() = test {
        val paid = CompletableDeferred<WatchPayment>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { paid.await() }
        createSut()
        assertEquals(0, revocations)

        paid.complete(payment(21_000uL))

        assertEquals(1, revocations)
    }

    @Test
    fun `a payment takes whatever the nfc service holds, also when the invoice on screen has no tag request`() = test {
        val paid = CompletableDeferred<WatchPayment>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { paid.await() }
        val sut = createSut()
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        assertNull(sut.uiState.value.nfcUri)

        paid.complete(payment(21_000uL))

        assertEquals(1, revocations)
    }

    @Test
    fun `an invoice without a tag request is not current for the tag, though it has not expired`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        assertTrue(sut.isTagCurrent())

        walletState.update { it.copy(status = WalletStatus.Connecting) }

        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertFalse(sut.isTagCurrent())
    }

    @Test
    fun `an invoice the watch slept past is not the tag's request when the wallet is ready again`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        assertTrue(sut.isTagCurrent())

        // The wall clock passes the expiry while the timers stand still, as in deep sleep.
        walletState.update { it.copy(status = WalletStatus.Paused) }
        now += LIFETIME
        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertNull(sut.uiState.value.nfcUri)
        assertFalse(sut.isTagCurrent())
    }

    @Test
    fun `an invoice the watch slept past loses its tag request and is replaced when the screen shows again`() = test {
        whenever(paymentsRepo.createInvoice())
            .thenReturn(Result.success(invoice()))
            .thenReturn(Result.success(invoice("lnbcrt1next", lifetime = 3 * LIFETIME, hash = "cd34")))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        now += LIFETIME + 1
        // Still offered by the timers alone, which did not move; the screen asks before it starts the tag.
        assertFalse(sut.isTagCurrent())
        sut.onShow()

        assertEquals("LNBCRT1NEXT", sut.uiState.value.qrContent)
        assertEquals("lightning:lnbcrt1next", sut.uiState.value.nfcUri)
        assertTrue(sut.isTagCurrent())
        verify(paymentsRepo, times(2)).createInvoice()
    }

    @Test
    fun `an expired invoice is not shown while its replacement is made`() = test {
        val next = CompletableDeferred<Result<ReceiveInvoice>>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).doSuspendableAnswer { next.await() }

        now += LIFETIME + 1
        sut.onShow()

        assertNull(sut.uiState.value.qrContent)
        assertNull(sut.uiState.value.nfcUri)
        assertTrue(sut.uiState.value.isLoading)
    }

    @Test
    fun `a screen that shows again before the invoice is due changes nothing`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        now += LIFETIME - ReceiveViewModel.EXPIRY_MARGIN.inWholeSeconds - 1
        sut.onShow()

        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)
        verify(paymentsRepo, times(1)).createInvoice()
    }

    @Test
    fun `a screen that shows again after a sleep has the invoice replaced on time by the wall clock`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()

        // Half the invoice's life passes in sleep, where the timers stand still, and the watch stays awake after.
        now += LIFETIME / 2
        sut.onShow()
        verify(paymentsRepo, times(1)).createInvoice()

        val left = LIFETIME / 2 - ReceiveViewModel.EXPIRY_MARGIN.inWholeSeconds
        now += left - 1
        testScheduler.advanceTimeBy((left - 1).seconds)
        verify(paymentsRepo, times(1)).createInvoice()

        now += 2
        testScheduler.advanceTimeBy(2.seconds)
        verify(paymentsRepo, times(2)).createInvoice()
    }

    @Test
    fun `a screen that shows again after a sleep ends the tag request at the wall clock's expiry`() = test {
        whenever(paymentsRepo.createInvoice())
            .thenReturn(Result.success(invoice()))
            .thenReturn(Result.failure(ReceiveError.NotReady()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        // The replacement is under way, and fails for as long as it is tried.
        val awake = LIFETIME - ReceiveViewModel.EXPIRY_MARGIN.inWholeSeconds + 1
        now += awake
        testScheduler.advanceTimeBy(awake.seconds)

        // Half a minute of sleep, then awake again with less than that left on the invoice.
        now += 30
        sut.onShow()
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        now += 28
        testScheduler.advanceTimeBy(28.seconds)
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)

        // The replacement's own timer runs half a minute late, so the QR is still there; the tag is not.
        now += 2
        testScheduler.advanceTimeBy(2.seconds)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertNull(sut.uiState.value.nfcUri)
    }

    @Test
    fun `an invoice near its expiry stays on screen while the screen that shows again has it replaced`() = test {
        val next = CompletableDeferred<Result<ReceiveInvoice>>()
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever(paymentsRepo.createInvoice()).doSuspendableAnswer { next.await() }

        now += LIFETIME - ReceiveViewModel.EXPIRY_MARGIN.inWholeSeconds + 1
        sut.onShow()

        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)
        assertTrue(sut.uiState.value.isLoading)
    }

    @Test
    fun `an invoice paid while the wallet was away never returns as the tag's request`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        val states = mutableListOf<ReceiveUiState>()
        walletState.update { it.copy(status = WalletStatus.Paused) }
        val collector = backgroundScope.launch { sut.uiState.collect { states += it } }
        whenever { paymentsRepo.findPaid(any()) }.thenReturn(Result.success(payment(21_000uL)))

        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertTrue(states.all { it.nfcUri == null })
        assertEquals(DisplayAmount("₿", "21 000"), sut.uiState.value.paidAmount)
        collector.cancel()
    }

    @Test
    fun `the tag request stays away while spark's list cannot be read after the wallet was away`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        whenever(paymentsRepo.awaitPaid(any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        whenever { paymentsRepo.findPaid(any()) }.thenReturn(Result.failure(IllegalStateException("offline")))

        walletState.update { it.copy(status = WalletStatus.Connecting) }
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertNull(sut.uiState.value.nfcUri)
        assertEquals(BOLT11.uppercase(), sut.uiState.value.qrContent)

        whenever { paymentsRepo.findPaid(any()) }.thenReturn(Result.success(null))
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertEquals("lightning:$BOLT11", sut.uiState.value.nfcUri)
    }

    @Test
    fun `an earlier payment's outcome waits while the receive screen shows`() = test {
        whenever(paymentsRepo.createInvoice()).thenReturn(Result.success(invoice()))
        val sut = createSut()
        assertFalse(sendMonitor.isOutcomeHeld.value)

        sut.onShownChange(true)
        sut.onShownChange(true)
        assertTrue(sendMonitor.isOutcomeHeld.value)

        sut.onShownChange(false)

        assertFalse(sendMonitor.isOutcomeHeld.value)
    }

    // endregion

    private fun invoice(bolt11: String = BOLT11, lifetime: Long = LIFETIME, hash: String = PAYMENT_HASH) =
        ReceiveInvoice(bolt11, hash, (NOW + lifetime).toULong())

    private fun payment(amountSats: ULong) = WatchPayment(
        id = "receipt",
        isSent = false,
        amountSats = amountSats,
        feeSats = 0uL,
        timestampSecs = NOW.toULong(),
        state = PaymentState.Completed,
    )

    private companion object {
        const val BOLT11 = "lnbcrt1invoice"
        const val PAYMENT_HASH = "ab12"
        const val NOW = 1_800_000_000L
        const val LIFETIME = 3_600L
        val EXPIRY_MARGIN_AND_MORE = ReceiveViewModel.EXPIRY_MARGIN + 10.seconds
    }
}
