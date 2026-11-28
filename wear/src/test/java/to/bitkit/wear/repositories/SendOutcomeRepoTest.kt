package to.bitkit.wear.repositories

import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SdkException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.FakeUncertainSendStore
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.WatchedSend
import to.bitkit.wear.services.SparkFixtures.payment
import to.bitkit.wear.services.WatchSparkService
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SendOutcomeRepoTest : BaseUnitTest() {
    private companion object {
        const val ID = "key-0"
        val RESERVATION = QuickPayReservation("2026-11-28", cents = 50)
        val SENT = SendOutcome(ID, 1_000uL, isSent = true)
        val FAILED = SendOutcome(ID, 1_000uL, isSent = false)
    }

    private val sparkService = mock<WatchSparkService>()
    private val walletRepo = mock<WalletRepo>()
    private val events = MutableSharedFlow<SdkEvent>()
    private val walletState = MutableStateFlow(WalletState(WalletStatus.Ready, 10_000uL, hasSynced = true))
    private val store = FakeUncertainSendStore()
    private val quickPayRepo = mock<QuickPayRepo>()
    private val sendMonitor = SendMonitor()

    /** Made when a test first uses it, so a test can set up what an earlier run of the app left behind. */
    private val sut by lazy { create() }

    @Before
    fun setUp() {
        whenever(sparkService.events).thenReturn(events)
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever { sparkService.listPayments(anyOrNull()) }.thenReturn(emptyList())
    }

    /** A new repository over the same store, as after the app was closed and opened again. */
    private fun create() = SendOutcomeRepo(testDispatcher, sparkService, walletRepo, store, quickPayRepo, sendMonitor)

    @Test
    fun `a watched payment that completes while the app is open is told as sent, once`() = test {
        sut.watch(ID, reservation = null)

        events.emit(SdkEvent.PaymentPending(payment(ID, PaymentStatus.PENDING)))
        assertTrue(sut.outcomes.value.isEmpty())
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        assertEquals(listOf(SENT), sut.outcomes.value)
        assertTrue(store.watchedSends.isEmpty())
    }

    @Test
    fun `a watched payment that fails while the app is open is told as failed`() = test {
        sut.watch(ID, reservation = null)

        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
    }

    @Test
    fun `a payment the watch did not report is never told`() = test {
        events.emit(SdkEvent.PaymentSucceeded(payment("phone", PaymentStatus.COMPLETED)))
        events.emit(SdkEvent.PaymentFailed(payment("other", PaymentStatus.FAILED)))

        assertTrue(sut.outcomes.value.isEmpty())
    }

    @Test
    fun `an outcome that arrived before the payment was watched is found in the list at once`() = test {
        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.COMPLETED)))

        sut.watch(ID, reservation = null)

        assertEquals(listOf(SENT), sut.outcomes.value)
    }

    @Test
    fun `a payment resolved while the app was closed is told at the next open, when the wallet is ready`() = test {
        // What an earlier run of the app left: a payment it reported as pending, which failed while it was closed.
        store.watchedSends[ID] = WatchedSend(ID)
        walletState.update { it.copy(status = WalletStatus.Connecting) }
        // The first sync after a reconnect updates the list and emits no event.
        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.FAILED)))
        assertTrue(sut.outcomes.value.isEmpty())

        walletState.update { it.copy(status = WalletStatus.Ready) }

        assertEquals(listOf(FAILED), sut.outcomes.value)
        assertTrue(store.watchedSends.isEmpty())
    }

    @Test
    fun `a payment still pending at the next open stays watched, and a later sync tells it`() = test {
        sut.watch(ID, reservation = null)
        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.PENDING)))
        walletState.update { it.copy(status = WalletStatus.Paused) }
        walletState.update { it.copy(status = WalletStatus.Ready) }
        assertTrue(sut.outcomes.value.isEmpty())
        assertEquals(listOf(ID), store.watchedSends.keys.toList())

        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.COMPLETED)))
        events.emit(SdkEvent.Synced)

        assertEquals(listOf(SENT), sut.outcomes.value)
    }

    @Test
    fun `a list that cannot be read tells nothing and keeps the payment watched`() = test {
        sut.watch(ID, reservation = null)
        whenever(sparkService.listPayments(anyOrNull()))
            .doSuspendableAnswer { throw SdkException.StorageException("locked") }

        events.emit(SdkEvent.Synced)

        assertTrue(sut.outcomes.value.isEmpty())
        assertEquals(listOf(ID), store.watchedSends.keys.toList())
    }

    @Test
    fun `a payment that cannot be remembered is not announced, and watching it does not fail`() = test {
        store.watchFailure = AppError("disk")

        sut.watch(ID, reservation = null)
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        assertTrue(sut.outcomes.value.isEmpty())
    }

    @Test
    fun `a shown outcome is taken out, and the next one stays`() = test {
        sut.watch(ID, reservation = null)
        sut.watch("key-1", reservation = null)
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))
        events.emit(SdkEvent.PaymentFailed(payment("key-1", PaymentStatus.FAILED)))

        sut.consume(ID)

        assertEquals(listOf(SendOutcome("key-1", 1_000uL, isSent = false)), sut.outcomes.value)
    }

    @Test
    fun `a screen that waits for the outcome gets it in place of the overlay`() = test {
        sut.watch(ID, reservation = null)
        val live = async { sut.awaitLive(ID) }

        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        assertEquals(SENT, live.await())
        assertTrue(sut.outcomes.value.isEmpty())
    }

    @Test
    fun `an outcome that arrives after the screen stopped waiting goes to the overlay`() = test {
        sut.watch(ID, reservation = null)
        val live = async { sut.awaitLive(ID) }
        live.cancel()

        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
    }

    @Test
    fun `an outcome a screen could not show is left to the overlay, once`() = test {
        sut.enqueue(SENT)
        sut.enqueue(SENT)

        assertEquals(listOf(SENT), sut.outcomes.value)
    }

    @Test
    fun `the connection is held until the payment's outcome, or for the hold's length at most`() = test {
        sut.holdConnection(ID)
        sut.holdConnection(ID)
        sut.holdConnection("key-1")
        assertTrue(sendMonitor.isSettling.value)

        sut.releaseConnection(ID)
        assertTrue(sendMonitor.isSettling.value)

        testScheduler.advanceTimeBy(SendOutcomeRepo.SETTLE_HOLD - 1.seconds)
        assertTrue(sendMonitor.isSettling.value)
        testScheduler.advanceTimeBy(2.seconds)

        assertFalse(sendMonitor.isSettling.value)
    }

    @Test
    fun `a watched payment's outcome releases the connection`() = test {
        sut.holdConnection(ID)
        sut.watch(ID, reservation = null)

        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        assertFalse(sendMonitor.isSettling.value)
    }

    @Test
    fun `a quickpay payment that failed after all is taken out of its day's count, also at the next open`() = test {
        store.watchedSends[ID] = WatchedSend(ID, RESERVATION.dayKey, RESERVATION.cents)
        walletState.update { it.copy(status = WalletStatus.Paused) }
        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.FAILED)))
        assertTrue(sut.outcomes.value.isEmpty())

        walletState.update { it.copy(status = WalletStatus.Ready) }
        events.emit(SdkEvent.Synced)

        verify(quickPayRepo, times(1)).release(RESERVATION)
        assertEquals(listOf(FAILED), sut.outcomes.value)
    }

    @Test
    fun `a quickpay payment that was paid after all stays counted`() = test {
        sut.watch(ID, RESERVATION)

        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        verify(quickPayRepo, never()).release(any())
    }

    @Test
    fun `a payment counted once keeps that count when it is watched again`() = test {
        val second = QuickPayReservation("2026-11-29", cents = 50)
        sut.watch(ID, RESERVATION)
        assertEquals(WatchedSend(ID, "2026-11-28", 50), store.watchedSends[ID])

        sut.watch(ID, reservation = null)
        sut.watch(ID, second)

        assertEquals(WatchedSend(ID, "2026-11-28", 50), store.watchedSends[ID])
        verify(quickPayRepo).release(second)
        verify(quickPayRepo, never()).release(RESERVATION)
    }

    @Test
    fun `nothing is told during a wipe, and a removed wallet's outcomes and holds are dropped`() = test {
        sut.watch(ID, reservation = null)
        sut.holdConnection("key-1")
        sut.enqueue(SendOutcome("key-2", 5uL, isSent = true))
        whenever(sparkService.isWiping).thenReturn(true)
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))
        assertEquals(1, sut.outcomes.value.size)

        walletState.update { it.copy(status = WalletStatus.Missing) }

        assertTrue(sut.outcomes.value.isEmpty())
        assertFalse(sendMonitor.isSettling.value)
    }
}
