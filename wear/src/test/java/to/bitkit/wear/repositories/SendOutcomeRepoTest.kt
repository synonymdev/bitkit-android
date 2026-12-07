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
import to.bitkit.wear.data.WatchedOutcome
import to.bitkit.wear.data.WatchedSend
import to.bitkit.wear.services.SparkFixtures.payment
import to.bitkit.wear.services.WatchSparkService
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        whenever { walletRepo.syncBalance() }.thenReturn(Result.success(Unit))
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
        assertEquals(WatchedOutcome(isSent = true, amountSats = 1_000uL), store.watchedSends[ID]?.outcome)
    }

    @Test
    fun `an outcome found while nobody looked is still told after the process ended, until it was shown`() = test {
        sut.watch(ID, reservation = null)
        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        // Android stopped the process before the wearer came back: the next run tells it, with no wallet needed.
        walletState.update { it.copy(status = WalletStatus.Idle) }
        val reopened = create()
        assertEquals(listOf(FAILED), reopened.outcomes.value)

        reopened.consume(ID)

        assertTrue(reopened.outcomes.value.isEmpty())
        assertTrue(store.watchedSends.isEmpty())
        assertTrue(create().outcomes.value.isEmpty())
    }

    @Test
    fun `outcomes an earlier run found are told the oldest first, and their counts are not taken out again`() = test {
        store.watchedSends["key-1"] = WatchedSend("key-1", outcome = WatchedOutcome(isSent = true, amountSats = 5uL))
        store.watchedSends[ID] =
            WatchedSend(ID, RESERVATION.dayKey, RESERVATION.cents, WatchedOutcome(isSent = false, amountSats = 1_000uL))
        whenever(sparkService.listPayments(anyOrNull()))
            .thenReturn(listOf(payment(ID, PaymentStatus.FAILED), payment("key-1", PaymentStatus.COMPLETED)))

        events.emit(SdkEvent.Synced)
        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(SendOutcome("key-1", 5uL, isSent = true), FAILED), sut.outcomes.value)
        verify(quickPayRepo, never()).release(any())
    }

    @Test
    fun `a removed wallet's outcomes from an earlier run are not told`() = test {
        store.watchedSends[ID] = WatchedSend(ID, outcome = WatchedOutcome(isSent = true, amountSats = 1_000uL))
        walletState.update { it.copy(status = WalletStatus.Missing) }

        assertTrue(sut.outcomes.value.isEmpty())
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
        assertEquals(WatchedOutcome(isSent = false, amountSats = 1_000uL), store.watchedSends[ID]?.outcome)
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
        assertEquals(listOf("key-1"), store.watchedSends.keys.toList())
    }

    @Test
    fun `a shown outcome that cannot be forgotten still leaves the queue`() = test {
        sut.watch(ID, reservation = null)
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))
        store.unwatchFailure = AppError("disk")

        sut.consume(ID)

        assertTrue(sut.outcomes.value.isEmpty())
    }

    @Test
    fun `an outcome found just before the screen waited for it is taken from the overlay's queue`() = test {
        sut.watch(ID, reservation = null)
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))
        assertEquals(listOf(SENT), sut.outcomes.value)

        assertEquals(SENT, sut.awaitLive(ID))

        assertTrue(sut.outcomes.value.isEmpty())
        // Remembered until the screen has shown it.
        assertEquals(listOf(ID), store.watchedSends.keys.toList())
    }

    @Test
    fun `a watched payment whose retry ended sent is kept until shown, once, and keeps its count`() = test {
        sut.watch(ID, RESERVATION)

        assertEquals(RESERVATION.dayKey, sut.settle(ID, WatchedOutcome(isSent = true, 1_000uL)))
        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        // Told by the overlay when the send screen did not show it; the event after it adds nothing.
        assertEquals(listOf(SENT), sut.outcomes.value)
        assertEquals(WatchedOutcome(isSent = true, 1_000uL), store.watchedSends[ID]?.outcome)
        verify(quickPayRepo, never()).release(any())

        sut.consume(ID)
        assertTrue(sut.outcomes.value.isEmpty())
        assertTrue(store.watchedSends.isEmpty())
    }

    @Test
    fun `a watched payment whose retry ended failed is kept until shown, and its count is taken out once`() = test {
        sut.watch(ID, RESERVATION)
        sut.holdConnection(ID)

        assertEquals(RESERVATION.dayKey, sut.settle(ID, WatchedOutcome(isSent = false, 1_000uL)))
        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
        assertFalse(sendMonitor.isSettling.value)
        verify(quickPayRepo, times(1)).release(RESERVATION)
    }

    @Test
    fun `a retry that ends after the event already resolved the payment leaves its outcome as it is`() = test {
        sut.watch(ID, RESERVATION)
        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))
        assertEquals(listOf(FAILED), sut.outcomes.value)

        assertEquals(RESERVATION.dayKey, sut.settle(ID, WatchedOutcome(isSent = false, 1_000uL)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
        verify(quickPayRepo, times(1)).release(RESERVATION)
    }

    @Test
    fun `a retry's outcome goes to the screen that waits for it`() = test {
        sut.watch(ID, reservation = null)
        val live = async { sut.awaitLive(ID) }
        testScheduler.runCurrent()

        sut.settle(ID, WatchedOutcome(isSent = true, 1_000uL))

        assertEquals(SENT, live.await())
        assertTrue(sut.outcomes.value.isEmpty())
    }

    @Test
    fun `settling a payment that is not watched, or was not counted, names no day`() = test {
        sut.watch(ID, reservation = null)

        assertNull(sut.settle("other", WatchedOutcome(isSent = true, 1_000uL)))
        assertNull(sut.settle(ID, WatchedOutcome(isSent = false, 1_000uL)))

        verify(quickPayRepo, never()).release(any())
    }

    @Test
    fun `nothing is remembered for a wallet that is being wiped or is gone`() = test {
        whenever(sparkService.isWiping).thenReturn(true)
        sut.watch(ID, RESERVATION)
        assertTrue(store.watchedSends.isEmpty())

        whenever(sparkService.isWiping).thenReturn(false)
        walletState.update { it.copy(status = WalletStatus.Missing) }
        sut.watch(ID, RESERVATION)

        assertTrue(store.watchedSends.isEmpty())
    }

    @Test
    fun `a send flow waits until every outcome was shown, also one the list holds from while the app was closed`() =
        test {
            store.watchedSends[ID] = WatchedSend(ID)
            walletState.update { it.copy(status = WalletStatus.Connecting) }
            whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.FAILED)))

            val told = async { sut.awaitTold() }

            assertEquals(listOf(FAILED), sut.outcomes.value)
            assertFalse(told.isCompleted)

            sut.consume(ID)

            assertTrue(told.isCompleted)
        }

    @Test
    fun `a send flow does not wait when nothing is left to tell`() = test {
        sut.awaitTold()

        verify(sparkService, never()).listPayments(anyOrNull())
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
    fun `a payment counted once keeps that count when it is watched again on the same day`() = test {
        val again = QuickPayReservation("2026-11-28", cents = 50)
        sut.watch(ID, RESERVATION)
        assertEquals(WatchedSend(ID, "2026-11-28", 50), store.watchedSends[ID])

        sut.watch(ID, reservation = null)
        sut.watch(ID, again)

        assertEquals(WatchedSend(ID, "2026-11-28", 50), store.watchedSends[ID])
        verify(quickPayRepo).release(again)
    }

    @Test
    fun `a payment watched again on a later day is counted on that day, which its outcome then follows`() = test {
        val nextDay = QuickPayReservation("2026-11-29", cents = 50)
        sut.watch(ID, RESERVATION)

        sut.watch(ID, nextDay)

        assertEquals(WatchedSend(ID, "2026-11-29", 50), store.watchedSends[ID])
        verify(quickPayRepo, never()).release(any())

        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))
        verify(quickPayRepo).release(nextDay)
    }

    @Test
    fun `a watched payment that fails syncs the balance, so what it gives back shows`() = test {
        sut.watch(ID, reservation = null)
        events.emit(SdkEvent.PaymentPending(payment(ID, PaymentStatus.PENDING)))
        verify(walletRepo, never()).syncBalance()

        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))
        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
        verify(walletRepo, times(1)).syncBalance()
    }

    @Test
    fun `a watched payment that is sent syncs the balance too`() = test {
        sut.watch(ID, reservation = null)

        events.emit(SdkEvent.PaymentSucceeded(payment(ID, PaymentStatus.COMPLETED)))

        verify(walletRepo, times(1)).syncBalance()
    }

    @Test
    fun `a watched payment that Spark's list shows failed syncs the balance, and one still pending does not`() = test {
        sut.watch(ID, reservation = null)
        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.PENDING)))
        events.emit(SdkEvent.Synced)
        verify(walletRepo, never()).syncBalance()

        whenever(sparkService.listPayments(anyOrNull())).thenReturn(listOf(payment(ID, PaymentStatus.FAILED)))
        events.emit(SdkEvent.Synced)

        verify(walletRepo, times(1)).syncBalance()
    }

    @Test
    fun `a balance that cannot be synced still tells the outcome`() = test {
        whenever(walletRepo.syncBalance()).thenReturn(Result.failure(AppError("no sync")))
        sut.watch(ID, reservation = null)

        events.emit(SdkEvent.PaymentFailed(payment(ID, PaymentStatus.FAILED)))

        assertEquals(listOf(FAILED), sut.outcomes.value)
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
