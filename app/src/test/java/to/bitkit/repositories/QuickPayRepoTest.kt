package to.bitkit.repositories

import android.app.Application
import androidx.datastore.core.DataStore
import app.cash.turbine.TurbineTestContext
import app.cash.turbine.test
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.di.RepoModule
import to.bitkit.di.json
import to.bitkit.models.ConvertedAmount
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.QuickPayLedgerRecord
import to.bitkit.models.QuickPayRecordPhase
import to.bitkit.models.USD
import to.bitkit.services.SparkError
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.FakeWatchGuardState
import to.bitkit.test.InMemoryDataStore
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.QuickPayDoc
import java.io.IOException
import java.math.BigDecimal
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

@OptIn(ExperimentalCoroutinesApi::class)
@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class QuickPayRepoTest : BaseUnitTest() {
    companion object {
        private const val TEST_BOLT11 = "lnbcrt1quickpay"
        private const val TEST_HASH = "quickpay-invoice-hash"
        private const val NEXT_BOLT11 = "lnbcrt1quickpaynext"
        private const val NEXT_HASH = "quickpay-next-invoice-hash"
        private val IOS_LEDGER_JSON = """
            {
              "version": 1,
              "dayKey": "2026-08-15",
              "spentCents": 250,
              "records": [
                {
                  "id": "rec-ios",
                  "amountCents": 250,
                  "dayKey": "2026-08-15",
                  "invoicePaymentHash": "inv-ios",
                  "phase": "submitting"
                }
              ]
            }
        """.trimIndent()
        private val ANDROID_LEDGER_JSON = """
            {
              "version": 1,
              "dayKey": "2026-08-15",
              "spentCents": 500,
              "records": [
                {
                  "id": "rec-android",
                  "amountCents": 250,
                  "dayKey": "2026-08-15",
                  "invoicePaymentHash": "inv-android",
                  "paymentId": "pid-android",
                  "phase": "submitted"
                },
                {
                  "id": "rec-android-2",
                  "amountCents": 250,
                  "dayKey": "2026-08-15",
                  "invoicePaymentHash": "inv-android-2",
                  "paymentId": null,
                  "phase": "submitting"
                }
              ]
            }
        """.trimIndent()
    }
    private val dataStore = RefundFailingDataStore(InMemoryDataStore(AppCacheData()))
    private val cacheStore = CacheStore(dataStore)
    private val watchGuards = FakeWatchGuardState()
    private val settingsStore: SettingsStore = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val lightningRepo: LightningRepo = mock()
    private val pendingPaymentRepo: PendingPaymentRepo = mock()
    private val clock = MutableClock(Instant.parse("2026-08-15T12:00:00Z"))
    private val settingsData = MutableStateFlow(
        SettingsData(isQuickPayEnabled = true, quickPayAmount = 5, quickPayDailyLimitMultiplier = 5),
    )
    private val lightningState = MutableStateFlow(LightningState())
    private val sparkSyncs = MutableSharedFlow<Long>()
    private var paymentRows: List<QuickPayReconcileRow>? = null

    /** Whether a rail that can't list its payments keeps a send of every invoice. */
    private var isSendKept = false

    private lateinit var sut: QuickPayRepo

    @Before
    fun setUp() {
        paymentRows = null
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(lightningRepo.sparkSyncs).thenReturn(sparkSyncs)
        whenever { lightningRepo.listPaymentsOrNull() }.thenReturn(null)
        whenever(currencyRepo.convertFiatToSats(5.0, USD)).thenAnswer { 1000uL }
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer { invocation ->
            val sats = invocation.getArgument<Long>(0)
            val usd = 5.0 * sats.toDouble() / 1000.0
            ConvertedAmount(
                value = BigDecimal.valueOf(usd),
                formatted = usd.toString(),
                symbol = "$",
                currency = "USD",
                flag = "",
                sats = sats,
                locale = Locale.US,
            )
        }
        sut = repo()
    }

    @Test
    fun `requestSettingsChange opens a check for an enable or raise and saves nothing`() = test {
        stubSettingsUpdate()
        val gated = pinSettings(isBiometricEnabled = true, isQuickPayEnabled = false)
        settingsData.value = gated

        listOf(
            QuickPayChange.Enabled(true),
            QuickPayChange.Amount(20),
            QuickPayChange.DailyLimitMultiplier(10),
        ).forEach {
            sut.requestSettingsChange(it).await().getOrThrow()
            val check = assertNotNull(sut.pendingSettingsChange.value)
            assertEquals(it, check.change)
            assertTrue(check.useBiometrics)
            sut.cancelSettingsChange()
        }

        assertEquals(gated, settingsData.value)
    }

    @Test
    fun `requestSettingsChange decides against the settings current at write time`() = test {
        stubSettingsUpdate()
        val current = pinSettings(quickPayAmount = 1)
        settingsData.value = current
        whenever(settingsStore.data).thenReturn(MutableStateFlow(current.copy(quickPayAmount = 20)))

        sut.requestSettingsChange(QuickPayChange.Amount(20)).await().getOrThrow()

        assertEquals(QuickPayChange.Amount(20), sut.pendingSettingsChange.value?.change)
        assertEquals(current, settingsData.value)
    }

    @Test
    fun `requestSettingsChange saves disabling and lowering at once`() = test {
        stubSettingsUpdate()
        val gated = pinSettings(quickPayAmount = 20)
        settingsData.value = gated

        sut.requestSettingsChange(QuickPayChange.Enabled(false)).await().getOrThrow()
        sut.requestSettingsChange(QuickPayChange.Amount(10)).await().getOrThrow()
        sut.requestSettingsChange(QuickPayChange.DailyLimitMultiplier(3)).await().getOrThrow()

        assertNull(sut.pendingSettingsChange.value)
        assertEquals(
            gated.copy(isQuickPayEnabled = false, quickPayAmount = 10, quickPayDailyLimitMultiplier = 3),
            settingsData.value,
        )
    }

    @Test
    fun `requestSettingsChange saves raises at once when payments need no pin`() = test {
        stubSettingsUpdate()
        listOf(
            SettingsData(isPinEnabled = false, isPinForPaymentsEnabled = true),
            SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = false),
        ).forEach { start ->
            settingsData.value = start

            sut.requestSettingsChange(QuickPayChange.Enabled(true)).await().getOrThrow()
            sut.requestSettingsChange(QuickPayChange.Amount(50)).await().getOrThrow()
            sut.requestSettingsChange(QuickPayChange.DailyLimitMultiplier(10)).await().getOrThrow()

            assertNull(sut.pendingSettingsChange.value)
            assertTrue(settingsData.value.isQuickPayEnabled)
            assertEquals(50, settingsData.value.quickPayAmount)
            assertEquals(10, settingsData.value.quickPayDailyLimitMultiplier)
        }
    }

    @Test
    fun `requestSettingsChange ignores a further raise while a check is open`() = test {
        val release = holdSettingsUpdates()
        settingsData.value = pinSettings(isQuickPayEnabled = false, quickPayAmount = 5)

        sut.requestSettingsChange(QuickPayChange.Enabled(true))
        sut.requestSettingsChange(QuickPayChange.Amount(20))
        release.complete(Unit)
        runCurrent()

        val check = assertNotNull(sut.pendingSettingsChange.value)
        assertEquals(QuickPayChange.Enabled(true), check.change)
        sut.requestSettingsChange(QuickPayChange.Enabled(true)).await().getOrThrow()
        assertSame(check, sut.pendingSettingsChange.value)

        sut.applyAuthorizedSettingsChange(check).getOrThrow()
        assertTrue(settingsData.value.isQuickPayEnabled)
        assertEquals(5, settingsData.value.quickPayAmount)
    }

    @Test
    fun `requestSettingsChange saves a free change at once and closes the open check`() = test {
        stubSettingsUpdate()
        settingsData.value = pinSettings(quickPayAmount = 5)
        sut.requestSettingsChange(QuickPayChange.Amount(50)).await().getOrThrow()
        val raise = assertNotNull(sut.pendingSettingsChange.value)

        sut.requestSettingsChange(QuickPayChange.Amount(1)).await().getOrThrow()

        assertNull(sut.pendingSettingsChange.value)
        assertIs<QuickPayChangeNotPendingError>(sut.applyAuthorizedSettingsChange(raise).exceptionOrNull())
        assertEquals(1, settingsData.value.quickPayAmount)
    }

    @Test
    fun `applyAuthorizedSettingsChange saves only the open check, once`() = test {
        stubSettingsUpdate()
        val gated = pinSettings(quickPayAmount = 1)
        settingsData.value = gated
        sut.requestSettingsChange(QuickPayChange.Amount(50)).await().getOrThrow()
        val check = assertNotNull(sut.pendingSettingsChange.value)
        val forged = QuickPayAuthorization(check.change, check.useBiometrics)

        assertIs<QuickPayChangeNotPendingError>(sut.applyAuthorizedSettingsChange(forged).exceptionOrNull())
        assertEquals(gated, settingsData.value)

        sut.applyAuthorizedSettingsChange(check).getOrThrow()
        assertEquals(50, settingsData.value.quickPayAmount)
        assertNull(sut.pendingSettingsChange.value)
        assertIs<QuickPayChangeNotPendingError>(sut.applyAuthorizedSettingsChange(check).exceptionOrNull())
    }

    @Test
    fun `cancelSettingsChange closes the open check and saves nothing`() = test {
        stubSettingsUpdate()
        val gated = pinSettings(quickPayAmount = 1)
        settingsData.value = gated
        sut.requestSettingsChange(QuickPayChange.Amount(50)).await().getOrThrow()
        val check = assertNotNull(sut.pendingSettingsChange.value)

        sut.cancelSettingsChange()

        assertNull(sut.pendingSettingsChange.value)
        assertIs<QuickPayChangeNotPendingError>(sut.applyAuthorizedSettingsChange(check).exceptionOrNull())
        assertEquals(gated, settingsData.value)
    }

    @Test
    fun `cancelSettingsChange leaves no check from a change requested before it`() = test {
        val release = holdSettingsUpdates()
        val gated = pinSettings(isQuickPayEnabled = false)
        settingsData.value = gated

        val request = sut.requestSettingsChange(QuickPayChange.Enabled(true))
        sut.cancelSettingsChange()
        release.complete(Unit)
        runCurrent()

        request.await().getOrThrow()
        assertNull(sut.pendingSettingsChange.value)
        assertEquals(gated, settingsData.value)
    }

    @Test
    fun `requestSettingsChange decides quick changes in call order`() = test {
        val release = holdSettingsUpdates()
        settingsData.value = pinSettings(quickPayAmount = 5)

        sut.requestSettingsChange(QuickPayChange.Amount(20))
        sut.requestSettingsChange(QuickPayChange.Amount(1))
        release.complete(Unit)
        runCurrent()

        assertEquals(1, settingsData.value.quickPayAmount)
        assertNull(sut.pendingSettingsChange.value)
    }

    @Test
    fun `settings changes return a failed write instead of throwing`() = test {
        stubSettingsUpdate()
        settingsData.value = pinSettings(quickPayAmount = 1)
        sut.requestSettingsChange(QuickPayChange.Amount(50)).await().getOrThrow()
        val check = assertNotNull(sut.pendingSettingsChange.value)
        whenever(settingsStore.update(any())).thenAnswer { throw AppError("write failed") }

        assertTrue(sut.requestSettingsChange(QuickPayChange.Amount(1)).await().isFailure)
        assertSame(check, sut.pendingSettingsChange.value)
        assertTrue(sut.applyAuthorizedSettingsChange(check).isFailure)
        assertNull(sut.pendingSettingsChange.value)
    }

    @Test
    fun `reserveBound on clock rollback keeps existing spend`() = test {
        assertNotNull(sut.reserveBound("a", 500u).getOrThrow())
        clock.instant = Instant.parse("2026-08-14T12:00:00Z")

        assertNotNull(sut.reserveBound("b", 200u).getOrThrow())
        assertEquals(350L, spentCents())
        clock.instant = Instant.parse("2026-08-15T12:00:00Z")
        assertEquals(350L, spentCents())
    }

    @Test
    fun `reserveBound accumulates on the same day and resets on a new day`() = test {
        assertNotNull(sut.reserveBound("a", 400u).getOrThrow())
        assertNotNull(sut.reserveBound("b", 300u).getOrThrow())
        assertEquals(350L, spentCents())

        clock.instant = Instant.parse("2026-08-16T12:00:00Z")
        assertNotNull(sut.reserveBound("c", 800u).getOrThrow())
        assertEquals(400L, spentCents())
    }

    @Test
    fun `reserveBound reserves under the cap and rejects over it`() = test {
        settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 2)
        assertNotNull(sut.reserveBound("a", 1000u).getOrThrow())
        assertNotNull(sut.reserveBound("b", 1000u).getOrThrow())
        assertNull(sut.reserveBound("c", 1000u).getOrThrow())
        assertEquals(1000L, spentCents())
    }

    @Test
    fun `reserveBound rejects a duplicate invoice hash`() = test {
        assertNotNull(sut.reserveBound("abc", 1000u).getOrThrow())
        assertNull(sut.reserveBound("abc", 1000u).getOrThrow())
    }

    @Test
    fun `signalCompletion failure rolls back a reservation`() = test {
        assertNotNull(sut.reserveBound("abc", 1000u).getOrThrow())
        markSubmitted("abc", "pid")

        val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = "abc", success = false)

        assertEquals(QuickPayCompletionKind.SETTLED_FAILURE, outcome.kind)
        assertFalse(outcome.sessionNotified)
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `signalCompletion notifies an attached session`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            started.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            started.await()

            val outcome = sut.signalCompletion(paymentId = null, paymentHash = hash, success = false)

            assertTrue(outcome.sessionNotified)
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }
        hold.complete(Result.success("pid"))
    }

    @Test
    fun `unacked session failure flushes to unhandled on detach`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            started.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()

        sut.unhandledFailures.test {
            sut.attach(session).test {
                backgroundScope.launch {
                    sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                }
                started.await()
                // completion is delivered to the live session BEFORE detach, but never acknowledged
                val outcome = sut.signalCompletion(paymentId = null, paymentHash = hash, success = false)
                assertTrue(outcome.sessionNotified)
                assertIs<QuickPaySessionEvent.Error>(awaitItem())
            }
            sut.detach(session)
            advanceUntilIdle()

            assertIs<QuickPayPaymentFailedError>(awaitItem())
        }
        hold.complete(Result.success("pid"))
    }

    @Test
    fun `acknowledged failure does not flush on detach`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            started.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()

        sut.unhandledFailures.test {
            sut.attach(session).test {
                backgroundScope.launch {
                    sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                }
                started.await()
                sut.signalCompletion(paymentId = null, paymentHash = hash, success = false)
                assertIs<QuickPaySessionEvent.Error>(awaitItem())
            }
            sut.acknowledge(session)
            sut.detach(session)
            advanceUntilIdle()

            expectNoEvents()
        }
        hold.complete(Result.success("pid"))
    }

    @Test
    fun `acknowledge during delivery clears the unacked failure`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.InvalidInvoice("bad"))
        val session = QuickPaySession()
        val flushed = mutableListOf<Throwable>()
        val flushJob = launch { sut.unhandledFailures.collect { flushed += it } }
        runCurrent()

        val events = sut.attach(session)
        // an unconfined collector resumed on a real dispatcher acknowledges synchronously
        // inside tryEmit, before the emitter's post-delivery code has run
        val collectJob = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            events.collect {
                if (it is QuickPaySessionEvent.Error) sut.acknowledge(session)
            }
        }
        withContext(Dispatchers.Default) {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
        }
        collectJob.cancel()
        sut.detach(session)
        // suspend so the unconfined event loop runs the async detach and any flush delivery
        repeat(3) { yield() }

        assertTrue(flushed.isEmpty())
        flushJob.cancel()
    }

    @Test
    fun `failure racing a detached session does not claim delivery`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            started.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            started.await()
            // async op cleanup is deliberately not advanced: the completion races the detach
            sut.detach(session)

            val outcome = sut.signalCompletion(paymentId = null, paymentHash = hash, success = false)

            assertFalse(outcome.sessionNotified)
            expectNoEvents()
        }
        hold.complete(Result.success("pid"))
    }

    @Test
    fun `signalCompletion failure on a prior day does not decrement the new day`() = test {
        assertNotNull(sut.reserveBound("old", 1000u).getOrThrow())
        markSubmitted("old", "old-pid")
        clock.instant = Instant.parse("2026-08-16T12:00:00Z")
        assertNotNull(sut.reserveBound("new", 800u).getOrThrow())

        sut.signalCompletion(paymentId = "old-pid", paymentHash = "old", success = false)

        assertEquals(400L, spentCents())
    }

    @Test
    fun `signalCompletion success keeps spend`() = test {
        assertNotNull(sut.reserveBound("abc", 1000u).getOrThrow())

        val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = "abc", success = true)

        assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, outcome.kind)
        assertEquals(500L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `signalCompletion is idempotent`() = test {
        assertNotNull(sut.reserveBound("abc", 1000u).getOrThrow())
        sut.signalCompletion(paymentId = null, paymentHash = "abc", success = true)

        val second = sut.signalCompletion(paymentId = null, paymentHash = "abc", success = true)

        assertEquals(QuickPayCompletionOutcome.None, second)
        assertEquals(500L, spentCents())
    }

    @Test
    fun `dual aliases settle one record`() = test {
        assertNotNull(sut.reserveBound("inv", 1000u).getOrThrow())
        sut.signalCompletion(paymentId = "pid", paymentHash = "other", success = true)
        // paymentId was not stored yet; settle by invoice hash then alias
        val first = sut.signalCompletion(paymentId = "pid", paymentHash = "inv", success = true)
        val second = sut.signalCompletion(paymentId = "pid", paymentHash = "inv", success = false)

        assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, first.kind)
        assertEquals(QuickPayCompletionOutcome.None, second)
    }

    @Test
    fun `unattributable failed event against submitting retains`() = test {
        assertNotNull(sut.reserveBound("inv", 1000u).getOrThrow())

        val outcome = sut.signalCompletion(paymentId = "stale-pid", paymentHash = "other", success = false)

        assertEquals(QuickPayCompletionOutcome.None, outcome)
        assertEquals(500L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `what the paired watch spent today counts against the daily limit, and only the phone's is counted`() =
        test {
            watchGuards.quickPay = QuickPayDoc("2026-08-15", 2_000)

            assertNotNull(sut.reserveBound("a", 1000u).getOrThrow())
            assertNull(sut.reserveBound("b", 1u).getOrThrow())
            assertFalse(sut.canApply(1u).getOrThrow())
            assertEquals(500L, spentCents())
        }

    @Test
    fun `what the paired watch spent on another day counts for nothing`() = test {
        watchGuards.quickPay = QuickPayDoc("2026-08-14", 2_500)

        assertTrue(sut.canApply(1000u).getOrThrow())
        assertNotNull(sut.reserveBound("a", 1000u).getOrThrow())
    }

    @Test
    fun `a day that turns between reading the watch's count and counting counts nothing`() = test {
        val store = QuickPaySpendStore(cacheStore, clock) {
            clock.instant = Instant.parse("2026-08-16T12:00:00Z")
            0
        }

        assertNull(store.reserve("a", amountCents = 100, capCents = 1_000))
        assertNull(cacheStore.data.first().quickPayLedger?.records?.singleOrNull())

        assertNotNull(store.reserve("a", amountCents = 100, capCents = 1_000))
    }

    @Test
    fun `a watch count that cannot be read lets nothing skip the swipe`() = test {
        watchGuards.failure = IllegalStateException("disk")

        assertFalse(sut.canApply(1u).getOrThrow())
        assertNull(sut.reserveBound("a", 1u).getOrThrow())
    }

    @Test
    fun `a paired watch whose count has not arrived lets nothing skip the swipe, until its first count does`() =
        test {
            watchGuards.isPaired = true

            assertFalse(sut.canApply(1u).getOrThrow())
            assertNull(sut.reserveBound("a", 1u).getOrThrow())

            watchGuards.quickPay = QuickPayDoc(LinkGuards.NO_DAY, 0)
            assertTrue(sut.canApply(1u).getOrThrow())
        }

    @Test
    fun `canApply is true under threshold and cap`() = test {
        assertTrue(sut.canApply(500u).getOrThrow())
    }

    @Test
    fun `canApply is false when daily cap would be exceeded`() = test {
        settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 1)
        assertNotNull(sut.reserveBound("a", 1000u).getOrThrow())

        assertFalse(sut.canApply(1000u).getOrThrow())
    }

    @Test
    fun `canApply is false when disabled`() = test {
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)

        assertFalse(sut.canApply(500u).getOrThrow())
    }

    @Test
    fun `canApply is false when rates are unavailable`() = test {
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(QuickPayConversionError()))

        assertFalse(sut.canApply(500u).getOrThrow())
    }

    @Test
    fun `canApply fails when settings cannot be read`() = test {
        whenever(settingsStore.data).thenReturn(flow { throw AppError("settings unavailable") })

        assertTrue(sut.canApply(500u).isFailure)
    }

    @Test
    fun `zero cent conversion at a full cap is rejected`() = test {
        stubZeroCentConversion(7L)
        repeat(5) { assertNotNull(sut.reserveBound("h$it", 1000u).getOrThrow()) }

        assertFalse(sut.canApply(7u).getOrThrow())
        assertNull(sut.reserveBound("dust", 7u).getOrThrow())
    }

    @Test
    fun `zero cent conversion on a fresh day reserves one cent`() = test {
        stubZeroCentConversion(7L)

        val reserved = requireNotNull(sut.reserveBound("dust", 7u).getOrThrow())

        assertEquals(1L, reserved.amountCents)
        assertEquals(1L, spentCents())
        assertTrue(sut.canApply(7u).getOrThrow())
    }

    @Test
    fun `reserveBound fails with conversion error when rates are unavailable`() = test {
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer {
            throw QuickPayConversionError()
        }

        val result = sut.reserveBound("abc", 500u)

        assertTrue(result.exceptionOrNull() is QuickPayConversionError)
    }

    @Test
    fun `fresh repo does not reserve the same recovered hash`() = test {
        assertNotNull(sut.reserveBound("inv", 1000u).getOrThrow())
        val reloaded = repo()

        assertNull(reloaded.reserveBound("inv", 1000u).getOrThrow())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `ios ledger fixture decodes`() {
        val ledger = json.decodeFromString<QuickPayLedger>(IOS_LEDGER_JSON)
        assertEquals(1, ledger.version)
        assertEquals("inv-ios", ledger.records.single().invoicePaymentHash)
        assertEquals(QuickPayRecordPhase.SUBMITTING, ledger.records.single().phase)
        assertNull(ledger.records.single().paymentId)
    }

    @Test
    fun `android ledger fixture decodes`() {
        val ledger = json.decodeFromString<QuickPayLedger>(ANDROID_LEDGER_JSON)
        assertEquals("pid-android", ledger.records.first().paymentId)
        assertEquals(QuickPayRecordPhase.SUBMITTED, ledger.records.first().phase)
        assertEquals(QuickPayRecordPhase.SUBMITTING, ledger.records.last().phase)
    }

    @Test
    fun `a payment the node failed is released once spark syncs after the node`() = test {
        cacheStore.update {
            it.copy(
                quickPayLedger = QuickPayLedger(
                    version = 1,
                    dayKey = "2026-08-15",
                    spentCents = 250L,
                    records = listOf(
                        QuickPayLedgerRecord(
                            id = "rec",
                            amountCents = 250L,
                            dayKey = "2026-08-15",
                            invoicePaymentHash = "inv",
                            paymentId = "pid",
                            phase = QuickPayRecordPhase.SUBMITTED,
                        ),
                    ),
                ),
            )
        }
        sut = repo()
        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        runCurrent()
        lightningState.value = lightningState.value.copy(lastSuccessfulSyncAt = 1L)
        runCurrent()
        assertEquals(250L, spentCents())

        paymentRows = listOf(failedRow("inv"))
        isSendKept = true
        sparkSyncs.emit(1L)
        runCurrent()
        // Nothing here tells how one from before the start ended, so its failure isn't held for that.
        assertEquals(QuickPayCompletionOutcome.None, sut.signalCompletion("pid", "inv", success = false))
        assertEquals(250L, spentCents(), "Spark can still have paid it")

        isSendKept = false
        sparkSyncs.emit(2L)
        runCurrent()

        assertEquals(0L, spentCents())
    }

    @Test
    fun `unsupported ledger version does not wipe unrelated cache`() = test {
        cacheStore.update {
            AppCacheData(
                onchainAddress = "keep-me",
                quickPayLedger = QuickPayLedger(
                    version = 99,
                    dayKey = "2026-08-15",
                    spentCents = 999L,
                    records = emptyList(),
                ),
            )
        }

        assertNull(sut.reserveBound("x", 1000u).getOrThrow())
        assertFalse(sut.canApply(500u).getOrThrow())
        val data = cacheStore.data.first()
        assertEquals("keep-me", data.onchainAddress)
        assertEquals(99, data.quickPayLedger?.version)
        assertEquals(999L, data.quickPayLedger?.spentCents)
    }

    @Test
    fun `lookup throw on duplicate still emits pending`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        whenever { lightningRepo.listPaymentsOrNull() }.thenAnswer { error("uniffi") }
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `live record survives day prune then settles`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = CompletableDeferred<Unit>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            Result.success("pid")
        }
        val session = QuickPaySession()
        sut.attach(session)
        backgroundScope.launch {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
        }
        dispatched.await()
        clock.instant = Instant.parse("2026-08-16T12:00:00Z")
        paymentRows = listOf(succeededRow(hash))
        sut.reconcileAgainstLdk()
        assertNotNull(sut.reserveBound("other", 200u).getOrThrow())
        val hashes = cacheStore.data.first().quickPayLedger!!.records.map { it.invoicePaymentHash }
        assertTrue(hash in hashes)
        val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
        assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, outcome.kind)
        assertTrue(outcome.wasQuickPay)
        assertFalse(hash in cacheStore.data.first().quickPayLedger!!.records.map { it.invoicePaymentHash })
    }

    @Test
    fun `day-old unresolved records prune on a later reserve`() = test {
        assertNotNull(sut.reserveBound("old", 1000u).getOrThrow())
        clock.instant = Instant.parse("2026-08-16T12:00:00Z")
        assertNotNull(sut.reserveBound("new", 200u).getOrThrow())

        val hashes = cacheStore.data.first().quickPayLedger!!.records.map { it.invoicePaymentHash }
        assertFalse("old" in hashes)
        assertTrue("new" in hashes)
    }

    @Test
    fun `a spark refusal is a rejection before dispatch`() {
        assertEquals(
            QuickPayDispatchClass.PRE_DISPATCH_REJECTION,
            classifyDispatchError(SparkError.SendRefused("Spark balance can't cover the payment")),
        )
        assertEquals(QuickPayDispatchClass.PRE_DISPATCH_REJECTION, classifyDispatchError(SparkError.InvoiceExpired()))
    }

    @Test
    fun `classifies wrapped and unwrapped ldk errors`() {
        assertEquals(
            QuickPayDispatchClass.PRE_DISPATCH_REJECTION,
            classifyDispatchError(NodeException.InvalidInvoice("bad")),
        )
        assertEquals(
            QuickPayDispatchClass.PRE_DISPATCH_REJECTION,
            classifyDispatchError(LdkError(NodeException.InvalidInvoice("bad"))),
        )
        assertEquals(
            QuickPayDispatchClass.DUPLICATE_PAYMENT,
            classifyDispatchError(NodeException.DuplicatePayment("dup")),
        )
        assertEquals(
            QuickPayDispatchClass.DUPLICATE_PAYMENT,
            classifyDispatchError(LdkError(NodeException.DuplicatePayment("dup"))),
        )
        assertEquals(
            QuickPayDispatchClass.AMBIGUOUS,
            classifyDispatchError(NodeException.PersistenceFailed("io")),
        )
        assertEquals(
            QuickPayDispatchClass.AMBIGUOUS,
            classifyDispatchError(LdkError(NodeException.PaymentSendingFailed("send"))),
        )
    }

    @Test
    fun `invalid invoice pay does not dispatch`() = test {
        val session = QuickPaySession()
        sut.attach(session)
        sut.pay(session, QuickPayPayRequest.Bolt11(bolt11 = "lnbcrt1test", amountSats = 500u))

        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `duplicate payment with pending ldk does not refund`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
        }
        assertEquals(250L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `a success of a payment the node refused as a repeat isn't counted`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        val outcome = sut.signalCompletion(paymentId = hash, paymentHash = hash, success = true)

        assertFalse(outcome.wasQuickPay)
        assertTrue(outcome.isShownByQuickPay)
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `a success counts only if spark was given quickpay's send`() = test {
        val (bolt11, hash) = testInvoice()
        whenever(lightningRepo.sparkSendMark()).thenReturn(7L)
        for (isEarlier in listOf(true, false)) {
            whenever(lightningRepo.isPaidByEarlierSparkSend(hash, 7L)).thenReturn(isEarlier)
            val outcomes = mutableListOf<QuickPayCompletionOutcome>()
            whenever {
                lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
            }.doSuspendableAnswer { invocation ->
                assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
                outcomes += sut.signalCompletion(paymentId = hash, paymentHash = hash, success = true)
                Result.success(hash)
            }
            val session = QuickPaySession()

            sut.attach(session).test {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                assertIs<QuickPaySessionEvent.Success>(awaitItem(), "Paid by an earlier send: $isEarlier")
            }
            val outcome = outcomes.single()
            assertEquals(!isEarlier, outcome.wasQuickPay)
            assertTrue(outcome.isShownByQuickPay)
            assertEquals(if (isEarlier) 0L else 250L, spentCents())
            assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        }
    }

    @Test
    fun `an earlier payment found after quickpay's send failed before spark was given it isn't counted`() = test {
        val (bolt11, _) = testInvoice()

        for (error in listOf(PaymentPendingException(TEST_HASH), IOException("unsaved hold"))) {
            stubPaidAfterFailedSend(error, isEarlier = true)
            val session = QuickPaySession()

            sut.attach(session).test {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                assertIs<QuickPaySessionEvent.Success>(awaitItem(), "$error")
            }
            assertEquals(0L, spentCents(), "$error")
            assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty(), "$error")
        }
    }

    @Test
    fun `quickpay's own payment found after its send failed is counted`() = test {
        val (bolt11, _) = testInvoice()
        stubPaidAfterFailedSend(PaymentPendingException(TEST_HASH), isEarlier = false)
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `a repeat the node refused of a send that has its payment id stays counted`() = test {
        val (bolt11, hash) = testInvoice()
        stubPaidAfterFailedSend(LdkError(NodeException.DuplicatePayment("dup")), isEarlier = true) {
            markSubmitted(hash, "pid")
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `quickpay's own send opened again after a restart is counted once`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        // Spark was given it before the restart, which it no longer tells.
        whenever(lightningRepo.isPaidByEarlierSparkSend(any(), any())).thenReturn(true)
        val reloaded = repo()
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        reloaded.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)

        assertEquals(250L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `duplicate payment with succeeded ldk refunds a fresh reserve and emits already paid`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(succeededRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<QuickPayAlreadyPaidError>(error.error)
            assertEquals(bolt11, error.paymentRequest)
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `already paid return without a dispatch refunds a fresh reserve and emits already paid`() = test {
        val (bolt11, hash) = testInvoice()
        // An earlier send of the invoice paid it: success without authorizing, dispatching or a new payment event.
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.success(hash) }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<QuickPayAlreadyPaidError>(error.error)
            assertEquals(bolt11, error.paymentRequest)
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `pending return without a dispatch refunds a fresh reserve and emits pending`() = test {
        val (bolt11, hash) = testInvoice()
        // An earlier send of the invoice is still in flight: refused without authorizing or dispatching.
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
            assertEquals(bolt11, pending.paymentRequest)
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(pendingPaymentRepo).track(hash)
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `a send another phone's hold stops after its dispatch mark is refunded and tracked as pending`() = test {
        val (bolt11, hash) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            Result.failure(PaymentPendingException(hash, isUnsent = true))
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(hash, assertIs<QuickPaySessionEvent.Pending>(awaitItem()).paymentHash)
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(pendingPaymentRepo).track(hash)
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `a stopped send whose refund can't be saved shows as pending and is refunded later`() = test {
        val (bolt11, hash) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            Result.failure(PaymentPendingException(hash, isUnsent = true))
        }
        dataStore.refundFailuresRemaining = 2
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(hash, assertIs<QuickPaySessionEvent.Pending>(awaitItem()).paymentHash)
        }
        verify(pendingPaymentRepo).track(hash)
        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(250L, spentCents())

        assertFalse(sut.hasOpen(hash))
        assertEquals(0L, spentCents())
    }

    @Test
    fun `pending return with a failed row and a live retry tracks pending`() = test {
        val (bolt11, hash) = testInvoice()
        // Refused for a retry of the invoice in flight, whose earlier attempt is listed failed.
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }
        whenever { lightningRepo.settledSparkSendEvent(hash) }.thenReturn(null)
        paymentRows = listOf(failedRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(pendingPaymentRepo).track(hash)
        verify(pendingPaymentRepo, never()).resolve(any())
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `pending return for an earlier send resolved before it was tracked resolves it again`() = test {
        val (bolt11, hash) = testInvoice()
        val pendingPayments = PendingPaymentRepo()
        // The earlier send's screen tracked it, and its success resolved it before QuickPay tracked it.
        pendingPayments.track(hash)
        pendingPayments.resolve(PendingPaymentResolution.Success(hash))
        // Read at the refusal, before the row showed the success.
        sut = repo(pendingPaymentRepo = pendingPayments, paymentLookup = { listOf(pendingRow(hash)) })
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }
        whenever { lightningRepo.settledSparkSendEvent(hash) }
            .thenReturn(Event.PaymentSuccessful("pid", hash, null, null))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        assertFalse(pendingPayments.isPending(hash))
        assertIs<PendingPaymentResolution.Success>(pendingPayments.consumeResolution(hash))
        assertEquals(0L, spentCents())
    }

    @Test
    fun `earlier send success during the lookup refunds an undispatched reserve`() = test {
        val (bolt11, hash) = testInvoice()
        var isDelivered = false
        sut = repo(
            paymentLookup = {
                // The earlier manual send's success arrives while the refusal's rows are read.
                if (!isDelivered) {
                    isDelivered = true
                    sut.signalCompletion(paymentId = hash, paymentHash = hash, success = true)
                }
                listOf(succeededRow(hash))
            },
        )
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<QuickPayAlreadyPaidError>(error.error)
            expectNoEvents()
        }
        assertTrue(isDelivered)
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `success event before dispatch refunds the reserve and stops the send`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var isAuthorized: Boolean? = null
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            started.complete(Unit)
            proceed.await()
            isAuthorized = onBeforeSend()
            if (isAuthorized == true) Result.success("pid") else Result.failure(PaymentAbortedBeforeSend())
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            val pay = backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            started.await()
            assertEquals(250L, spentCents())

            val outcome = sut.signalCompletion(paymentId = hash, paymentHash = hash, success = true)

            assertEquals(QuickPayCompletionKind.NONE, outcome.kind)
            assertIs<QuickPayAlreadyPaidError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
            proceed.complete(Unit)
            pay.join()
            expectNoEvents()
        }
        assertEquals(false, isAuthorized)
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `stale dispatch after an early success leaves a later pay of the invoice alone`() = test {
        val (bolt11, hash) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var calls = 0
        var isStaleAuthorized: Boolean? = null
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            if (++calls > 1) awaitCancellation()
            // The first send is still waiting before dispatch, for example on the node, when the invoice is paid.
            started.complete(Unit)
            proceed.await()
            isStaleAuthorized = invocation.getArgument<suspend () -> Boolean>(3)()
            Result.failure(PaymentAbortedBeforeSend())
        }
        val first = QuickPaySession()
        val second = QuickPaySession()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u)

        sut.attach(first).test {
            val stale = backgroundScope.launch { sut.payNow(first, request) }
            started.await()
            sut.signalCompletion(paymentId = hash, paymentHash = hash, success = true)
            assertIs<QuickPayAlreadyPaidError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)

            sut.attach(second).test {
                val later = backgroundScope.launch { sut.payNow(second, request) }
                runCurrent()
                assertEquals(2, calls)
                assertEquals(250L, spentCents())

                proceed.complete(Unit)
                stale.join()

                assertEquals(false, isStaleAuthorized)
                assertTrue(sut.hasOpen(hash))
                assertEquals(250L, spentCents())
                expectNoEvents()
                later.cancel()
            }
        }
    }

    @Test
    fun `re-pay of a settled hash does not double-count`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        sut.signalCompletion(paymentId = null, paymentHash = hash, success = true)
        assertEquals(250L, spentCents())
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(succeededRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<QuickPayAlreadyPaidError>(error.error)
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `ambiguous pending emits pending and keeps spend`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.PaymentSendingFailed("send"))
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
        }
        assertEquals(250L, spentCents())
        verify(pendingPaymentRepo).track(hash)
    }

    @Test
    fun `sync dispatch failure with failed ldk row refunds immediately`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.PaymentSendingFailed("send"))
        paymentRows = listOf(failedRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())

        // ldk-node never enqueues an event for this row; a late duplicate signal must be a no-op
        val late = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = false)
        assertEquals(QuickPayCompletionKind.NONE, late.kind)
        assertEquals(0L, spentCents())
    }

    @Test
    fun `stale failure event does not settle a dispatch the ldk row shows pending`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            hold.await()
        }
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            dispatched.await()

            // a replayed failure event for an older same-hash attempt lands mid-dispatch
            val stale = sut.signalCompletion(paymentId = hash, paymentHash = hash, success = false)
            assertEquals(QuickPayCompletionOutcome(requestId = session.requestId, isHeld = true), stale)
            assertEquals(250L, spentCents())
            expectNoEvents()

            hold.complete(Result.success("pid"))
            val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
            assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, outcome.kind)
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `a failure leaves the payment pending until it can be told, and then gives its amount back`() = test {
        val (bolt11, hash) = testInvoice()
        for (isListed in listOf(true, false)) {
            val name = "Listed: $isListed"
            val pending = PendingPaymentRepo()
            val sut = repo(pendingPaymentRepo = pending)
            val told = mutableListOf<Throwable>()
            val collected = launch { sut.unhandledFailures.collect { told += it } }
            val dispatched = stubAcceptedSend()
            isSendKept = true
            paymentRows = null
            val session = QuickPaySession()

            sut.attach(session).test {
                backgroundScope.launch {
                    sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                }
                dispatched.await()
                val reason = PaymentFailureReason.RETRIES_EXHAUSTED
                val held = sut.signalCompletion("pid", hash, success = false, failureReason = reason)
                assertEquals(QuickPayCompletionOutcome(requestId = session.requestId, isHeld = true), held, name)
                expectNoEvents()
                advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
                runCurrent()
                assertIs<QuickPaySessionEvent.Pending>(awaitItem(), name)
                // Its own screen tells the end while it is open.
                pending.setActiveHash(hash.takeIf { isListed })

                sut.reconcileAgainstLdk()
                assertTrue(pending.isPending(hash), name)
                assertEquals(250L, spentCents(), name)

                isSendKept = false
                paymentRows = if (isListed) listOf(failedRow(hash)) else emptyList()
                sut.reconcileAgainstLdk()
                runCurrent()
                assertEquals(PendingPaymentResolution.Failure(hash, reason), pending.consumeResolution(hash), name)
            }
            assertFalse(pending.isPending(hash), name)
            assertFalse(sut.hasOpen(hash), name)
            assertEquals(0L, spentCents(), name)
            assertEquals(if (isListed) 0 else 1, told.size, name)
            collected.cancel()
        }
    }

    @Test
    fun `a failure told while the payment is waited for is shown after the wait if it can be told by then`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = stubAcceptedSend()
        isSendKept = true
        val session = QuickPaySession()
        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            dispatched.await()
            val reason = PaymentFailureReason.RETRIES_EXHAUSTED
            assertTrue(sut.signalCompletion("pid", hash, success = false, failureReason = reason).isHeld)
            isSendKept = false
            paymentRows = listOf(failedRow(hash))
            sparkSyncs.emit(1L)
            runCurrent()
            expectNoEvents()

            advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
            runCurrent()

            val shown = assertIs<QuickPaySessionEvent.Error>(expectMostRecentItem())
            assertEquals(reason, assertIs<QuickPayPaymentFailedError>(shown.error).reason)
        }
        verify(pendingPaymentRepo, never()).track(hash)
        assertEquals(0L, spentCents())
    }

    @Test
    fun `a payment whose end can't be saved stays pending while the others end`() = test {
        val pending = PendingPaymentRepo()
        val sut = repo(pendingPaymentRepo = pending)
        leavePending(sut, NEXT_BOLT11)
        leavePending(sut, TEST_BOLT11)
        paymentRows = listOf(failedRow(NEXT_HASH), failedRow(TEST_HASH))

        dataStore.refundFailuresRemaining = 1
        sut.reconcileAgainstLdk()
        assertEquals(PendingPaymentResolution.Failure(NEXT_HASH), pending.consumeResolution(NEXT_HASH))
        assertTrue(pending.isPending(TEST_HASH))
        assertEquals(250L, spentCents())

        sut.reconcileAgainstLdk()
        assertEquals(PendingPaymentResolution.Failure(TEST_HASH), pending.consumeResolution(TEST_HASH))
        assertEquals(0L, spentCents())
    }

    @Test
    fun `a payment from before whose end can't be saved stays open while the others end`() = test {
        val (_, saved) = testInvoice()
        val unread = "unread-hash"
        val pending = PendingPaymentRepo()
        for (hash in listOf(saved, unread)) {
            assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
            markSubmitted(hash, paymentId = hash)
        }
        val sut = repo(
            pendingPaymentRepo = pending,
            paymentLookup = object : QuickPayPaymentLookup {
                override suspend fun rows() = paymentRows

                override suspend fun listing(paymentHashes: Set<String>) =
                    QuickPayListing(rows().orEmpty(), unread = setOf(unread))
            },
        )
        val told = mutableListOf<Throwable>()
        backgroundScope.launch { sut.unhandledFailures.collect { told += it } }
        leavePending(sut, NEXT_BOLT11)
        paymentRows = listOf(saved, NEXT_HASH, unread).map { failedRow(it).copy(paymentId = it) }

        dataStore.refundFailuresRemaining = 1
        sut.reconcileAgainstLdk()
        runCurrent()
        assertEquals(PendingPaymentResolution.Failure(NEXT_HASH), pending.consumeResolution(NEXT_HASH))
        assertEquals(listOf(true, false, true), listOf(saved, NEXT_HASH, unread).map { sut.hasOpen(it) })
        assertEquals(500L, spentCents())

        sut.reconcileAgainstLdk()
        runCurrent()
        assertEquals(listOf(false, false, true), listOf(saved, NEXT_HASH, unread).map { sut.hasOpen(it) })
        assertEquals(250L, spentCents())
        assertEquals(1, told.size)
    }

    @Test
    fun `a failure a sync told before its event isn't told again, and the invoice's next payment tells its own`() =
        test {
            val (bolt11, hash) = testInvoice()
            val told = mutableListOf<Throwable>()
            backgroundScope.launch { sut.unhandledFailures.collect { told += it } }
            val leaveEndedBySync = suspend {
                leavePending(sut, bolt11)
                paymentRows = listOf(failedRow(hash))
                sut.reconcileAgainstLdk()
                runCurrent()
            }
            val tellFailed = suspend { sut.signalCompletion("pid", hash, success = false) }

            leaveEndedBySync()
            assertEquals(1, told.size)
            assertEquals(QuickPayCompletionOutcome(sessionNotified = true), tellFailed())
            assertEquals(QuickPayCompletionOutcome.None, tellFailed(), "Another failure of the invoice")

            leaveEndedBySync()
            leavePending(sut, bolt11)
            paymentRows = listOf(failedRow(hash))
            val next = tellFailed()
            assertEquals(QuickPayCompletionKind.SETTLED_FAILURE, next.kind)
            assertFalse(next.sessionNotified)
            assertEquals(QuickPayCompletionOutcome.None, tellFailed(), "Told of the payment before")
            assertEquals(0L, spentCents())
        }

    @Test
    fun `a failure a sync tells while its event looks at the payments isn't told again`() = test {
        val (bolt11, hash) = testInvoice()
        var eventRead: CompletableDeferred<Unit>? = null
        val sut = repo(
            paymentLookup = object : QuickPayPaymentLookup {
                override suspend fun rows(): List<QuickPayReconcileRow>? {
                    eventRead?.also { eventRead = null }?.await()
                    return paymentRows
                }

                override suspend fun listing(paymentHashes: Set<String>) =
                    QuickPayListing(rows().orEmpty(), unread = emptySet())
            },
        )
        val told = mutableListOf<Throwable>()
        backgroundScope.launch { sut.unhandledFailures.collect { told += it } }
        leavePending(sut, bolt11)
        paymentRows = listOf(failedRow(hash))

        val read = CompletableDeferred<Unit>()
        eventRead = read
        val outcome = async { sut.signalCompletion("pid", hash, success = false) }
        runCurrent()
        sut.reconcileAgainstLdk()
        runCurrent()
        assertEquals(1, told.size)
        read.complete(Unit)

        assertEquals(QuickPayCompletionOutcome(sessionNotified = true), outcome.await())
        assertEquals(1, told.size)
        assertEquals(0L, spentCents())
    }

    @Test
    fun `the end of a payment leaves the next one of its invoice pending`() = test {
        val pending = PendingPaymentRepo()
        val sut = repo(pendingPaymentRepo = pending)
        leavePending(sut, NEXT_BOLT11)
        leavePending(sut, TEST_BOLT11)
        // A screen that is slow to take the first end, so the second one is told later.
        val isTaken = CompletableDeferred<Unit>()
        backgroundScope.launch { pending.resolution.collect { isTaken.await() } }
        runCurrent()
        pending.resolve(PendingPaymentResolution.Failure("other"))
        paymentRows = listOf(failedRow(NEXT_HASH), failedRow(TEST_HASH))
        val look = backgroundScope.launch { sut.reconcileAgainstLdk() }
        runCurrent()
        assertEquals(0L, spentCents())

        leavePending(sut, TEST_BOLT11)
        isTaken.complete(Unit)
        runCurrent()

        assertTrue(look.isCompleted)
        assertTrue(pending.isPending(TEST_HASH))
        assertEquals(250L, spentCents())
    }

    /** What is listed can be an earlier payment's of the invoice. */
    @Test
    fun `payments read while one is still sent don't end it, and those read after it do`() = test {
        val (bolt11, hash) = testInvoice()
        val read = CompletableDeferred<Unit>()
        val sut = repo(
            paymentLookup = QuickPayPaymentLookup {
                read.await()
                listOf(failedRow(hash))
            },
        )
        val dispatched = stubAcceptedSend()
        val session = QuickPaySession()
        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            dispatched.await()
            backgroundScope.launch { sut.reconcileAgainstLdk() }
            advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
            runCurrent()
            assertIs<QuickPaySessionEvent.Pending>(expectMostRecentItem())

            read.complete(Unit)
            runCurrent()
            expectNoEvents()
            assertEquals(250L, spentCents())

            sut.reconcileAgainstLdk()
            assertEquals(0L, spentCents())
        }
    }

    @Test
    fun `a payment opened again before it can be told how it ended ends once it shows as failed`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        isSendKept = true
        paymentRows = listOf(failedRow(hash))
        val pending = PendingPaymentRepo()
        val reloaded = repo(pendingPaymentRepo = pending)
        val session = QuickPaySession()
        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }

        // No failure was told, so one that isn't listed can still go through.
        isSendKept = false
        paymentRows = emptyList()
        reloaded.reconcileAgainstLdk()
        assertTrue(pending.isPending(hash))
        assertEquals(250L, spentCents())

        paymentRows = listOf(failedRow(hash))
        reloaded.reconcileAgainstLdk()
        assertEquals(PendingPaymentResolution.Failure(hash), pending.consumeResolution(hash))
        assertFalse(pending.isPending(hash))
        assertEquals(0L, spentCents())
    }

    @Test
    fun `rescan of a pending hash replays pending to a new session`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(pendingRow(hash))
        val first = QuickPaySession()
        val second = QuickPaySession()

        sut.attach(first).test {
            sut.payNow(first, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        sut.attach(second).test {
            sut.payNow(second, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        assertEquals(250L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `rescan pending then success settles once`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.PersistenceFailed("io"))
        paymentRows = listOf(pendingRow(hash))
        val first = QuickPaySession()
        val second = QuickPaySession()

        sut.attach(first).test {
            sut.payNow(first, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            sut.attach(second).test {
                sut.payNow(second, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                assertIs<QuickPaySessionEvent.Pending>(awaitItem())
                val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
                assertTrue(outcome.wasQuickPay)
                expectNoEvents()
            }
            expectNoEvents()
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `zombie rescan replays pending after detach timeout`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = CompletableDeferred<Unit>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            Result.success("pid")
        }
        val first = QuickPaySession()
        sut.attach(first)
        backgroundScope.launch {
            sut.payNow(first, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
        }
        dispatched.await()
        sut.detach(first)
        advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
        advanceUntilIdle()
        val second = QuickPaySession()
        sut.attach(second).test {
            sut.payNow(second, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo).track(hash)
        assertEquals(250L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `a payment that takes long is shown as sent once spark told it as paid, and its event settles it`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = stubAcceptedSend()
        val session = QuickPaySession()

        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            dispatched.await()
            stubToldPaid(hash)
            advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
            assertEquals(QuickPaySessionEvent.Success(hash, amountWithFee = 503L), awaitItem())
            assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)

            assertTrue(sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true).wasQuickPay)
            expectNoEvents()
        }
        verify(pendingPaymentRepo, never()).track(any())
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `a payment opened again is shown as sent once spark told it as paid`() = test {
        val (bolt11, hash) = testInvoice()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u)

        // Its first screen showed it as pending, or closed before that.
        val shown = listOf(false, true).map { isClosedEarly ->
            whenever(lightningRepo.toldSparkSuccess(hash)).thenReturn(null)
            val dispatched = stubAcceptedSend()
            val first = QuickPaySession()
            sut.attach(first).test {
                backgroundScope.launch { sut.payNow(first, request) }
                dispatched.await()
                if (isClosedEarly) sut.detach(first)
                advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
                runCurrent()
                if (!isClosedEarly) assertIs<QuickPaySessionEvent.Pending>(awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
            stubToldPaid(hash)
            val again = CompletableDeferred<QuickPaySessionEvent>()
            val second = QuickPaySession()
            sut.attach(second).test {
                sut.payNow(second, request)
                again.complete(awaitItem())
            }
            assertTrue(sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true).wasQuickPay)
            again.await()
        }

        assertEquals(List(2) { QuickPaySessionEvent.Success(hash, amountWithFee = 503L) }, shown)
        assertEquals(500L, spentCents(), "Each was sent once")
        verify(lightningRepo, times(2)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `two screens of a request share one invoice and one payment`() = test {
        stubLnurlSends()
        val answer = holdLnurlInvoices()
        val sessions = List(2) { QuickPaySession(requestId = "request") }
        val events = sessions.map { sut.attach(it) }
        sessions.forEach { backgroundScope.launch { sut.payNow(it, testLnurlRequest()) } }
        advanceTimeBy(1)

        events[1].test {
            answer.complete(Unit)
            advanceTimeBy(1)
            assertEquals(TEST_HASH, cacheStore.data.first().quickPayLedger!!.records.single().invoicePaymentHash)
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        verifyLnurlPayment(invoices = 1)
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a screen that opens again pays the invoice that its request got meanwhile`() = test {
        stubLnurlSends()
        val answer = holdLnurlInvoices()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, testLnurlRequest()) }
        sut.detach(first)
        answer.complete(Unit)
        advanceTimeBy(1)
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())

        payOnNewScreen()
        assertTrue(sut.hasOpen(TEST_HASH))
        verifyLnurlPayment(invoices = 1)
    }

    @Test
    fun `a screen gets the invoice of its request also when the one that asked for it is cancelled`() = test {
        stubLnurlSends()
        val answer = holdLnurlInvoices()
        val sessions = List(2) { QuickPaySession(requestId = "request") }
        sessions.forEach { sut.attach(it) }
        val payments = sessions.map { backgroundScope.launch { sut.payNow(it, testLnurlRequest()) } }
        advanceTimeBy(1)
        payments.first().cancel()
        answer.complete(Unit)
        advanceTimeBy(1)

        assertTrue(sut.hasOpen(TEST_HASH))
        verifyLnurlPayment(invoices = 1)
    }

    @Test
    fun `an invoice that fails is told on each screen of its request, which asks again when it opens again`() = test {
        stubLnurlSends()
        val answer = CompletableDeferred<Unit>()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            if (answer.isCompleted) return@doSuspendableAnswer testLnurlInvoices().first()
            answer.await()
            Result.failure(AppError("No invoice"))
        }
        val sessions = List(2) { QuickPaySession(requestId = "request") }
        val shown = mutableListOf<QuickPaySessionEvent>()
        for (session in sessions) {
            val events = sut.attach(session)
            backgroundScope.launch { events.collect { shown += it } }
            backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        }
        advanceTimeBy(1)
        answer.complete(Unit)
        advanceTimeBy(1)
        assertEquals(listOf("No invoice", "No invoice"), shown.map { (it as QuickPaySessionEvent.Error).error.message })

        payOnNewScreen()
        assertTrue(sut.hasOpen(TEST_HASH))
        verifyLnurlPayment(invoices = 2)
    }

    @Test
    fun `an invoice asked for before a wipe is not paid after it`() = test {
        stubLnurlSends()
        val answer = holdLnurlInvoices()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, testLnurlRequest()) }
        advanceTimeBy(1)

        sut.resetForWipe()
        answer.complete(Unit)
        advanceTimeBy(1)
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())

        payOnNewScreen()
        verifyLnurlPayment(invoices = 2)
    }

    @Test
    fun `a request paid while another of its screens still prepares shows its success there`() = test {
        payBesideHeldScreen { held ->
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            held.complete(Unit)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a request that fails while another of its screens still prepares shows its failure there`() = test {
        payBesideHeldScreen { held ->
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = false)
            held.complete(Unit)
            assertIs<QuickPayPaymentFailedError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
        }
        assertEquals(0L, spentCents())
    }

    @Test
    fun `a payment that takes long is shown as pending on the open screen of its request`() = test {
        payBesideHeldScreen(isHeldClosed = true) { held ->
            held.complete(Unit)
            advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
            val pending = QuickPaySessionEvent.Pending(TEST_HASH, amount = 500L, paymentRequest = TEST_BOLT11)
            assertEquals(pending, awaitItem())
        }
    }

    @Test
    fun `a payment that succeeds is shown on the open screen of its request`() = test {
        payBesideHeldScreen(isHeldClosed = true) { held ->
            held.complete(Unit)
            advanceTimeBy(1)
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
    }

    @Test
    fun `a payment that fails is shown on the open screen of its request`() = test {
        payBesideHeldScreen(isHeldClosed = true) { held ->
            held.complete(Unit)
            advanceTimeBy(1)
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = false)
            assertIs<QuickPayPaymentFailedError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
        }
    }

    @Test
    fun `a payment of an invoice given out twice is shown on the open screen of its request`() = test {
        payBesideHeldScreen(isHeldClosed = true, heldRequestId = "other", isHeldAtInvoice = true) { held ->
            held.complete(Unit)
            advanceTimeBy(1)
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        verifyLnurlPayment(invoices = 2)
    }

    @Test
    fun `a closed screen that goes on late asks for no invoice`() = test {
        payBesideHeldScreen(isHeldClosed = true, heldRequestId = "other") { held ->
            held.complete(Unit)
            advanceTimeBy(1)
        }
        verifyLnurlPayment(invoices = 1)
    }

    @Test
    fun `an invoice that fails leaves the later one of its request in use`() = test {
        stubLnurlSends()
        val answers = List(4) { CompletableDeferred<Result<LightningInvoice>>() }
        val asked = answers.iterator()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }
            .doSuspendableAnswer { asked.next().await() }
        for (requestId in listOf("request", "other", "request")) {
            val session = QuickPaySession(requestId = requestId)
            sut.attach(session)
            backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        }
        advanceTimeBy(1)

        answers[0].complete(Result.failure(AppError("No invoice")))
        payOnNewScreen()
        answers[2].complete(testLnurlInvoices().first())
        advanceTimeBy(1)

        assertTrue(sut.hasOpen(TEST_HASH))
        verifyLnurlPayment(invoices = 3)
    }

    @Test
    fun `a screen closed while its payment is checked a last time pays nothing`() = test {
        val sends = payOnScreenClosedAtLastCheck()

        assertEquals(listOf(false), sends)
        assertEquals(0L, spentCents())
    }

    @Test
    fun `a request whose screen is closed while its payment is checked a last time is paid on its next one`() = test {
        val session = QuickPaySession(requestId = "request")
        val shown = mutableListOf<QuickPaySessionEvent>()

        val sends = payOnScreenClosedAtLastCheck {
            val events = sut.attach(session)
            backgroundScope.launch { events.collect { shown += it } }
            backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        }
        sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)

        assertEquals(1, sends.count { it })
        assertEquals(listOf<QuickPaySessionEvent>(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L)), shown)
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a payment that the next screen of its request follows goes out after the first one closed`() = test {
        val dispatched = stubLnurlSends()
        val held = CompletableDeferred<Unit>()
        val heldSettings = flow {
            held.await()
            emit(settingsData.value)
        }
        // Read before the invoice, before the payment is reserved, and before it goes out.
        whenever(settingsStore.data).thenReturn(settingsData, settingsData, heldSettings, settingsData)
        val (first, next) = List(2) { QuickPaySession(requestId = "request") }
        for (session in listOf(first, next)) {
            sut.attach(session)
            backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
            advanceTimeBy(1)
        }

        sut.detach(first)
        held.complete(Unit)
        advanceTimeBy(1)

        assertTrue(dispatched.isCompleted)
        verifyLnurlPayment(invoices = 1)
    }

    @Test
    fun `a payment that waits to be submitted isn't sent once its screen closed`() = test {
        val submission = CompletableDeferred<Unit>()
        val sends = holdSubmission(submission)
        val session = QuickPaySession(requestId = "request")
        sut.attach(session)
        backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        advanceTimeBy(1)
        assertTrue(sut.hasOpen(TEST_HASH))

        sut.detach(session)
        submission.complete(Unit)
        advanceTimeBy(1)
        assertEquals(listOf(false), sends)
        assertFalse(sut.hasOpen(TEST_HASH))
        assertEquals(0L, spentCents())

        payOnNewScreen()
        assertEquals(listOf(false, true), sends)
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a payment that waits to be submitted goes out for the next screen of its request`() = test {
        val submission = CompletableDeferred<Unit>()
        val sends = holdSubmission(submission)
        val (first, next) = List(2) { QuickPaySession(requestId = "request") }
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, testLnurlRequest()) }
        advanceTimeBy(1)

        sut.detach(first)
        sut.attach(next).test {
            submission.complete(Unit)
            advanceTimeBy(1)
            assertEquals(listOf(true), sends)
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
    }

    /** Has each payment wait for [submission] before its last check. Returns for each whether it was sent. */
    private fun holdSubmission(submission: CompletableDeferred<Unit>): List<Boolean> {
        val sends = mutableListOf<Boolean>()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.thenReturn(testLnurlInvoices().first())
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            submission.await()
            val isSent = invocation.getArgument<() -> Boolean>(2)()
            sends += isSent
            if (isSent) Result.success("pid") else Result.failure(AppError(ServiceError.PaymentStoppedAtSubmission()))
        }
        return sends
    }

    /**
     * Pays a request on a screen that is closed while the spending is read right before the payment goes out, which
     * [onClosed] follows. Returns for each send whether it went out.
     */
    private suspend fun TestScope.payOnScreenClosedAtLastCheck(onClosed: () -> Unit = {}): List<Boolean> {
        val sends = mutableListOf<Boolean>()
        val held = CompletableDeferred<Unit>()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.thenReturn(testLnurlInvoices().first())
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            if (!held.isCompleted) dataStore.heldRead = held
            val isSent = invocation.getArgument<suspend () -> Boolean>(3)()
            sends += isSent
            if (isSent) Result.success("pid") else Result.failure(PaymentAbortedBeforeSend())
        }
        val session = QuickPaySession(requestId = "request")
        sut.attach(session)
        backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        advanceTimeBy(1)
        assertNotNull(dataStore.heldRead)

        sut.detach(session)
        onClosed()
        dataStore.heldRead = null
        held.complete(Unit)
        advanceTimeBy(1)
        return sends
    }

    @Test
    fun `a closed screen that starts late leaves the payment to the open screen of its request`() = test {
        stubLnurlSends()
        val (closed, open) = List(2) { QuickPaySession(requestId = "request") }
        sut.attach(closed)
        sut.detach(closed)

        sut.attach(open).test {
            backgroundScope.launch { sut.payNow(open, testLnurlRequest()) }
            advanceTimeBy(1)
            sut.payNow(closed, testLnurlRequest())
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    /**
     * Pays a request on one screen while another one, of it or of [heldRequestId], is held before it has its invoice,
     * which is the same: before it asks for it, or [isHeldAtInvoice] until it gets it. Follows the events of the held
     * screen, or of the paying one when the held one [isHeldClosed].
     */
    private suspend fun TestScope.payBesideHeldScreen(
        isHeldClosed: Boolean = false,
        heldRequestId: String = "request",
        isHeldAtInvoice: Boolean = false,
        assertShown: suspend TurbineTestContext<QuickPaySessionEvent>.(CompletableDeferred<Unit>) -> Unit,
    ) {
        stubLnurlSends()
        val invoice = testLnurlInvoices().first()
        val held = CompletableDeferred<Unit>()
        val holds = listOf(isHeldAtInvoice).iterator()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            if (holds.hasNext() && holds.next()) held.await()
            invoice
        }
        val heldSettings = flow {
            held.await()
            emit(settingsData.value)
        }
        whenever(settingsStore.data).thenReturn(if (isHeldAtInvoice) settingsData else heldSettings, settingsData)
        val (waiting, paying) = listOf(heldRequestId, "request").map { QuickPaySession(requestId = it) }
        val events = listOf(waiting, paying).map { sut.attach(it) }
        backgroundScope.launch { sut.payNow(waiting, testLnurlRequest()) }
        advanceTimeBy(1)
        if (isHeldClosed) sut.detach(waiting)

        events[if (isHeldClosed) 1 else 0].test {
            backgroundScope.launch { sut.payNow(paying, testLnurlRequest()) }
            advanceTimeBy(1)
            assertTrue(sut.hasOpen(TEST_HASH))
            assertShown(held)
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    /** Pays the request on a screen that opens for it now. */
    private fun TestScope.payOnNewScreen() {
        val session = QuickPaySession(requestId = "request")
        sut.attach(session)
        backgroundScope.launch { sut.payNow(session, testLnurlRequest()) }
        advanceTimeBy(1)
    }

    /** Checks that one payment went out and that its request asked for as many [invoices]. */
    private suspend fun verifyLnurlPayment(invoices: Int) {
        verify(lightningRepo, times(invoices)).fetchLnurlInvoice(any(), any(), anyOrNull())
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    /** Holds the invoices of [testLnurlInvoices] back until the returned answer is completed. */
    private fun holdLnurlInvoices(): CompletableDeferred<Unit> {
        val answer = CompletableDeferred<Unit>()
        val invoices = testLnurlInvoices().iterator()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            answer.await()
            invoices.next()
        }
        return answer
    }

    private fun testLnurlRequest() = QuickPayPayRequest.LnurlPay(data = testLnurlPayData(), amountSats = 500u)

    @Test
    fun `a request keeps its payment when its screen opens again`() = test {
        val request = QuickPayPayRequest.LnurlPay(data = testLnurlPayData(), amountSats = 500u)
        val dispatched = stubLnurlSends()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, request) }
        dispatched.await()
        sut.detach(first)

        val second = QuickPaySession(requestId = "request")
        sut.attach(second).test {
            sut.payNow(second, request)
            advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT)
            assertEquals(TEST_HASH, assertIs<QuickPaySessionEvent.Pending>(awaitItem()).paymentHash)
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a request paid while no screen was attached shows its success on the next one`() = test {
        val request = QuickPayPayRequest.LnurlPay(data = testLnurlPayData(), amountSats = 500u)
        val dispatched = stubLnurlSends()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, request) }
        dispatched.await()
        sut.detach(first)
        advanceTimeBy(1)
        sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true, feePaidMsat = 2_000u)

        val second = QuickPaySession(requestId = "request")
        sut.attach(second).test {
            sut.payNow(second, request, canDispatch = { false })
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 502L), awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a request that failed while no screen was attached shows its failure until it is tried again`() = test {
        val request = QuickPayPayRequest.LnurlPay(data = testLnurlPayData(), amountSats = 500u)
        val dispatched = stubLnurlSends()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, request) }
        dispatched.await()
        sut.detach(first)
        advanceTimeBy(1)
        sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = false)

        repeat(2) {
            val rebuilt = QuickPaySession(requestId = "request")
            sut.attach(rebuilt).test {
                sut.payNow(rebuilt, request)
                assertIs<QuickPayPaymentFailedError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
            }
            sut.detach(rebuilt)
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())

        val retried = QuickPaySession(requestId = "tried again")
        sut.attach(retried)
        backgroundScope.launch { sut.payNow(retried, request) }
        advanceTimeBy(1)
        verify(lightningRepo, times(2)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a screen that opens again shows how its payment failed before it may pay itself`() = test {
        for (requestId in listOf("failed before", "fails after")) {
            stubLnurlSends()
            val (first, rebuilt) = List(2) { QuickPaySession(requestId = requestId) }
            sut.attach(first)
            backgroundScope.launch { sut.payNow(first, testLnurlRequest()) }
            advanceTimeBy(1)
            sut.detach(first)
            advanceTimeBy(1)

            if (requestId == "failed before") {
                sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = false)
            }
            sut.attach(rebuilt).test {
                if (requestId == "fails after") {
                    sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = false)
                }
                val shown = assertIs<QuickPaySessionEvent.Error>(awaitItem(), requestId)
                assertIs<QuickPayPaymentFailedError>(shown.error)
            }
        }
    }

    @Test
    fun `a request refused as already paid shows that again when its screen opens again`() = test {
        val (bolt11, hash) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }
        paymentRows = listOf(succeededRow(hash))
        repeat(2) {
            val session = QuickPaySession(requestId = "request")
            sut.attach(session).test {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
                assertIs<QuickPayAlreadyPaidError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
            }
            sut.detach(session)
            advanceTimeBy(1)
        }
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a request that follows an earlier payment shows that one's success when its screen opens again`() = test {
        stubLnurlSends()
        for ((bolt11, requestId) in listOf(TEST_BOLT11 to "earlier", NEXT_BOLT11 to "next")) {
            val session = QuickPaySession(requestId = requestId)
            sut.attach(session)
            backgroundScope.launch { sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11, amountSats = 500u)) }
            advanceTimeBy(1)
            sut.detach(session)
        }
        val follows = QuickPayPayRequest.Bolt11(TEST_BOLT11, amountSats = 500u)
        val first = QuickPaySession(requestId = "follows")
        sut.attach(first)
        sut.payNow(first, follows)
        sut.detach(first)
        advanceTimeBy(1)
        sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)

        val rebuilt = QuickPaySession(requestId = "follows")
        sut.attach(rebuilt).test {
            sut.payNow(rebuilt, follows)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        verify(lightningRepo, times(2)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a payment's result isn't kept past a wipe`() = test {
        val request = QuickPayPayRequest.Bolt11(TEST_BOLT11, amountSats = 500u)
        stubLnurlSends()
        val first = QuickPaySession(requestId = "request")
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, request) }
        advanceTimeBy(1)
        sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)

        sut.resetForWipe()

        val second = QuickPaySession(requestId = "request")
        sut.attach(second).test {
            sut.payNow(second, request, canDispatch = { false })
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
    }

    @Test
    fun `an open payment isn't kept past a wipe, so the next wallet can pay its invoice`() = test {
        val request = QuickPayPayRequest.Bolt11(TEST_BOLT11, amountSats = 500u)
        stubLnurlSends()
        val first = QuickPaySession()
        sut.attach(first)
        backgroundScope.launch { sut.payNow(first, request) }
        advanceTimeBy(1)
        assertTrue(sut.hasOpen(TEST_HASH))

        sut.resetForWipe()
        cacheStore.reset()

        assertFalse(sut.hasOpen(TEST_HASH))
        val second = QuickPaySession()
        sut.attach(second).test {
            backgroundScope.launch { sut.payNow(second, request) }
            advanceTimeBy(1)
            verify(lightningRepo, times(2)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
            sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
            assertEquals(QuickPaySessionEvent.Success(TEST_HASH, amountWithFee = 500L), awaitItem())
        }
        verify(pendingPaymentRepo, never()).track(any())
        assertEquals(250L, spentCents())
    }

    @Test
    fun `a payment that still waits to go out isn't sent after a wipe`() = test {
        val nodeReady = CompletableDeferred<Unit>()
        var isSent = false
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer {
            withContext(NonCancellable) { nodeReady.await() }
            isSent = it.getArgument<suspend () -> Boolean>(3)()
            if (isSent) Result.success("pid") else Result.failure(PaymentAbortedBeforeSend())
        }
        val session = QuickPaySession()
        sut.attach(session)
        backgroundScope.launch { sut.payNow(session, QuickPayPayRequest.Bolt11(TEST_BOLT11, amountSats = 500u)) }
        advanceTimeBy(1)

        sut.resetForWipe()
        cacheStore.reset()
        nodeReady.complete(Unit)
        advanceTimeBy(1)

        assertFalse(isSent)
        assertEquals(0L, spentCents())
    }

    @Test
    fun `an open settings check isn't kept past a wipe`() = test {
        stubSettingsUpdate()
        settingsData.value = pinSettings(quickPayAmount = 1)
        sut.requestSettingsChange(QuickPayChange.Amount(20)).await().getOrThrow()
        assertNotNull(sut.pendingSettingsChange.value)

        sut.resetForWipe()
        advanceTimeBy(1)

        assertNull(sut.pendingSettingsChange.value)
    }

    @Test
    fun `a payment that ends names the request it belongs to`() = test {
        stubLnurlSends()
        for ((requestId, bolt11) in listOf("first" to TEST_BOLT11, "follows" to TEST_BOLT11, "other" to NEXT_BOLT11)) {
            val session = QuickPaySession(requestId = requestId)
            sut.attach(session)
            backgroundScope.launch { sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11, amountSats = 500u)) }
            advanceTimeBy(1)
        }

        val paid = sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true)
        val failed = sut.signalCompletion(paymentId = null, paymentHash = NEXT_HASH, success = false)

        assertEquals("follows", paid.requestId)
        assertEquals("other", failed.requestId)
        assertNull(sut.signalCompletion(paymentId = null, paymentHash = TEST_HASH, success = true).requestId)
    }

    private fun stubLnurlSends(): CompletableDeferred<Unit> {
        val invoices = testLnurlInvoices()
        val dispatched = CompletableDeferred<Unit>()
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.thenReturn(invoices[0], invoices[1])
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            Result.success("pid")
        }
        return dispatched
    }

    private fun testLnurlInvoices() = listOf(TEST_BOLT11, NEXT_BOLT11).map { bolt11 ->
        LightningInvoice(
            bolt11 = bolt11,
            paymentHash = byteArrayOf(),
            amountSatoshis = 500u,
            timestampSeconds = 0u,
            expirySeconds = 3_600u,
            isExpired = false,
            description = null,
            networkType = NetworkType.REGTEST,
            payeeNodeId = null,
        ).let { Result.success(it) }
    }

    @Test
    fun `detachAll does not sweep a session attached after snapshot`() = test {
        val first = QuickPaySession()
        sut.attach(first)
        sut.detachAll()
        stubPayInvoiceFailure(NodeException.InvalidInvoice("bad"))
        val second = QuickPaySession()
        sut.attach(second).test {
            sut.payNow(second, QuickPayPayRequest.Bolt11(bolt11 = testInvoice().first, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }
    }

    @Test
    fun `hasOpen is true for a live op or recovered row`() = test {
        val (bolt11, hash) = testInvoice()
        assertFalse(sut.hasOpen(hash))
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        paymentRows = listOf(pendingRow(hash))
        val session = QuickPaySession()
        sut.attach(session)
        sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
        assertTrue(sut.hasOpen(hash))
        val recovered = "recovered-hash"
        assertNotNull(sut.reserveBound(recovered, 500u).getOrThrow())
        assertTrue(repo().hasOpen(recovered))
        sut.signalCompletion(paymentId = null, paymentHash = hash, success = true)
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `second pay of an in-flight hash does not fall back to confirm`() = test {
        val (bolt11, _) = testInvoice()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            started.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()
        sut.attach(session)
        backgroundScope.launch {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
        }
        started.await()
        sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))

        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        hold.complete(Result.success("pid"))
    }

    @Test
    fun `recovered submitting hash emits pending and does not pay`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        val reloaded = repo()
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
        }
        assertEquals(250L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo).track(hash)
    }

    @Test
    fun `a payment that ends while it is looked up leaves the next one of its invoice as it is`() = test {
        val (bolt11, hash) = testInvoice()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u)
        // Its screen and its failure both look it up. The one whose answer comes first ends it.
        for (isFailureLate in listOf(false, true)) {
            assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
            val lookup = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val reloaded = repo(
                paymentLookup = QuickPayPaymentLookup {
                    // Only the first one takes long.
                    if (lookup.complete(Unit)) answer.await()
                    listOf(failedRow(hash))
                },
            )
            val dispatched = stubAcceptedSend()
            val first = QuickPaySession()
            reloaded.attach(first).test {
                val lookUps = listOf(
                    suspend { reloaded.payNow(first, request) },
                    suspend { reloaded.signalCompletion(paymentId = "pid", paymentHash = hash, success = false) },
                ).let { if (isFailureLate) it.reversed() else it }
                val late = backgroundScope.launch { lookUps.first().invoke() }
                lookup.await()
                lookUps.last().invoke()
                assertIs<QuickPaySessionEvent.Error>(awaitItem(), "Failure late: $isFailureLate")

                val second = QuickPaySession()
                reloaded.attach(second).test {
                    backgroundScope.launch { reloaded.payNow(second, request) }
                    dispatched.await()
                    answer.complete(Unit)
                    late.join()

                    expectNoEvents()
                    val paid = reloaded.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
                    assertTrue(paid.wasQuickPay, "Failure late: $isFailureLate")
                    assertIs<QuickPaySessionEvent.Success>(awaitItem())
                }
            }
        }
        assertEquals(500L, spentCents(), "Each that was paid counts against the daily limit")
    }

    @Test
    fun `an earlier payment's failure leaves the next one of its invoice that goes out meanwhile as it is`() = test {
        val (bolt11, hash) = testInvoice()
        val lookup = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val sut = repo(
            paymentLookup = QuickPayPaymentLookup {
                lookup.complete(Unit)
                answer.await()
                listOf(failedRow(hash))
            },
        )
        val isPreparing = CompletableDeferred<Unit>()
        val isPrepared = CompletableDeferred<Unit>()
        val dispatched = stubAcceptedSend {
            isPreparing.complete(Unit)
            isPrepared.await()
        }
        val session = QuickPaySession()
        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            isPreparing.await()
            val failed = async { sut.signalCompletion(paymentId = "old", paymentHash = hash, success = false) }
            lookup.await()
            isPrepared.complete(Unit)
            dispatched.await()
            answer.complete(Unit)

            assertEquals(QuickPayCompletionOutcome(requestId = session.requestId), failed.await())
            expectNoEvents()
        }
        assertEquals(250L, spentCents(), "The one under way still counts against the daily limit")
    }

    @Test
    fun `an invoice that spark told as paid is neither sent nor counted again`() = test {
        val (bolt11, hash) = testInvoice()
        stubAcceptedSend()
        stubToldPaid(hash)
        // Spark's list can still show only an earlier try that failed.
        paymentRows = listOf(failedRow(hash))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPayAlreadyPaidError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
        }

        assertEquals(0L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `recovered hash that ldk already succeeded emits success`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        val reloaded = repo()
        paymentRows = listOf(succeededRow(hash))
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `an invoice opened again shows the fee that the one readable history lists`() = test {
        val (bolt11, hash) = testInvoice()
        val paid = PaymentDetails(
            id = hash,
            kind = PaymentKind.Bolt11(hash, preimage = null, secret = null, description = null, bolt11 = bolt11),
            amountMsat = 1_000_000uL,
            feePaidMsat = 2_000uL,
            direction = PaymentDirection.OUTBOUND,
            status = PaymentStatus.SUCCEEDED,
            latestUpdateTimestamp = 0uL,
        )
        val sparkRepo = mock<SparkRepo> { on { mayHaveSend(any()) } doReturn false }
        whenever(lightningRepo.mayHaveNodeSend(any())).thenReturn(false)
        whenever(lightningRepo.uncertainNodeSends()).thenReturn(emptySet())
        val sut = repo(paymentLookup = RepoModule.provideQuickPayPaymentLookup(lightningRepo, sparkRepo))
        for (isNode in listOf(true, false)) {
            assertNotNull(sut.reserveBound(hash, 1_000u).getOrThrow())
            whenever(lightningRepo.listPaymentsOrNull()).thenReturn(if (isNode) listOf(paid) else null)
            val sparkPaid = mapOf(hash to SparkSendStatus(SparkPaymentStatus.COMPLETED, feePaidMsat = 2_000uL))
            whenever(sparkRepo.lightningSendStatuses()).thenReturn(if (isNode) null else sparkPaid)
            val session = QuickPaySession()

            sut.attach(session).test {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 1_000u))
                assertEquals(QuickPaySessionEvent.Success(hash, amountWithFee = 1_002L), awaitItem(), "Node: $isNode")
            }
        }
    }

    @Test
    fun `an invoice opened again shows its payment as sent with its fee once spark told it as paid`() = test {
        val (bolt11, hash) = testInvoice()
        val listings = listOf(null, listOf(pendingRow(hash)), listOf(failedRow(hash)), listOf(succeededRow(hash)))

        val shown = listings.map { rows ->
            sut.reserveBound(hash, 500u).getOrThrow()
            shownWhenToldPaidDuringLookup(bolt11, hash, rows)
        }

        assertEquals(List(listings.size) { QuickPaySessionEvent.Success(hash, amountWithFee = 503L) }, shown)
        assertEquals(1_000L, spentCents(), "Each counts against the daily limit")
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a send that ended with an error is shown as sent with its fee once spark told it as paid`() = test {
        val (bolt11, hash) = testInvoice()
        stubPayInvoiceFailure(NodeException.PaymentSendingFailed("send"))
        val listings = listOf(null, listOf(pendingRow(hash)), listOf(failedRow(hash)), listOf(succeededRow(hash)))

        val shown = listings.map { rows -> shownWhenToldPaidDuringLookup(bolt11, hash, rows) }

        assertEquals(List(listings.size) { QuickPaySessionEvent.Success(hash, amountWithFee = 503L) }, shown)
        assertEquals(1_000L, spentCents(), "Each counts against the daily limit")
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `a payment that spark tells as paid right after its lookup is shown as sent with its fee`() = test {
        val (bolt11, hash) = testInvoice()
        // Opened again, where an earlier try that failed ends nothing once Spark told, or sent and ended with an error.
        val openedAgain = listOf(listOf(failedRow(hash)), listOf(pendingRow(hash)), null)
        val endedWithError = listOf(listOf(pendingRow(hash)), null)
        stubPayInvoiceFailure(NodeException.PaymentSendingFailed("send"))

        val shown = openedAgain.map { true to it }.plus(endedWithError.map { false to it }).map { (isOpen, rows) ->
            if (isOpen) assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
            shownWhenToldPaidDuringLookup(bolt11, hash, rows, isToldLate = true).also {
                assertTrue(sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true).wasQuickPay)
            }
        }

        assertEquals(List(shown.size) { QuickPaySessionEvent.Success(hash, amountWithFee = 503L) }, shown)
        verify(pendingPaymentRepo, never()).track(any())
        assertEquals(1_250L, spentCents(), "Each counts against the daily limit once")
    }

    @Test
    fun `a send refused for an earlier one that spark told as paid says that the invoice is paid`() = test {
        val (bolt11, hash) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { Result.failure(PaymentPendingException(hash)) }

        for (rows in listOf(null, listOf(pendingRow(hash)), listOf(failedRow(hash)))) {
            val shown = shownWhenToldPaidDuringLookup(bolt11, hash, rows)
            assertIs<QuickPayAlreadyPaidError>(assertIs<QuickPaySessionEvent.Error>(shown).error)
        }

        verify(pendingPaymentRepo, never()).track(any())
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `an earlier try's failure doesn't end a payment that spark told as paid`() = test {
        val (_, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, paymentId = "pid")
        paymentRows = listOf(failedRow(hash))
        stubToldPaid(hash)

        val failed = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = false)

        assertEquals(QuickPayCompletionKind.NONE, failed.kind)
        assertEquals(250L, spentCents())
        val paid = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
        assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, paid.kind)
        assertEquals(250L, spentCents())
    }

    @Test
    fun `an earlier try listed as failed doesn't free the daily limit of a payment that spark told as paid`() = test {
        val (_, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, paymentId = "pid")
        paymentRows = listOf(failedRow(hash))
        stubToldPaid(hash)

        sut.reconcileAgainstLdk()

        assertEquals(250L, spentCents())
        val paid = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
        assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, paid.kind)
    }

    @Test
    fun `a replay whose payment already ended falls back to confirm without waiting for the node`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.InvalidInvoice("node not running"))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u), canDispatch = { false })
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `disabled quickpay falls back to confirm and does not pay`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.InvalidInvoice("bad"))
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger?.records.orEmpty().isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `disabled quickpay does not pay after a failed record reconciles away`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        val reloaded = repo()
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        // the open record is what routes a disabled QuickPay to the observing screen
        assertTrue(reloaded.hasOpen(hash))
        paymentRows = listOf(failedRow(hash))
        reloaded.reconcileAgainstLdk()
        assertFalse(reloaded.hasOpen(hash))
        stubPayInvoiceFailure(NodeException.InvalidInvoice("bad"))
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }.records.isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `disabled quickpay still observes a recovered pending payment without paying`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        val reloaded = repo()
        paymentRows = listOf(pendingRow(hash))
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
        }
        assertEquals(250L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo).track(hash)
    }

    @Test
    fun `disabled quickpay still settles a recovered payment ldk already succeeded`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        val reloaded = repo()
        paymentRows = listOf(succeededRow(hash))
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }.records.isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `disabled quickpay falls back to confirm after a succeeded record reconciles away`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        val reloaded = repo()
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        assertTrue(reloaded.hasOpen(hash))
        paymentRows = listOf(succeededRow(hash))
        reloaded.reconcileAgainstLdk()
        assertFalse(reloaded.hasOpen(hash))
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }.records.isEmpty())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `conversion failure still observes a recovered pending payment without paying`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound(hash, 500u).getOrThrow())
        markSubmitted(hash, "pid")
        val reloaded = repo()
        paymentRows = listOf(pendingRow(hash))
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer {
            throw QuickPayConversionError()
        }
        val session = QuickPaySession()

        reloaded.attach(session).test {
            reloaded.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val pending = assertIs<QuickPaySessionEvent.Pending>(awaitItem())
            assertEquals(hash, pending.paymentHash)
        }
        assertEquals(250L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo).track(hash)
    }

    @Test
    fun `disabling quickpay before send aborts the dispatch and falls back to confirm`() = test {
        val (bolt11, hash) = testInvoice()
        val proceeded = CompletableDeferred<Boolean>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            assertEquals(250L, spentCents())
            settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
            val ok = onBeforeSend()
            proceeded.complete(ok)
            if (!ok) Result.failure(PaymentAbortedBeforeSend()) else Result.success("pid")
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertFalse(proceeded.await())
        assertEquals(0L, spentCents())
        assertTrue(checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }.records.isEmpty())
        assertFalse(sut.hasOpen(hash))
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `lowering the threshold before send aborts the dispatch without a rate lookup`() = test {
        val (bolt11, hash) = testInvoice()
        val proceeded = stubPayInvoiceChangingSettings {
            settingsData.value = settingsData.value.copy(quickPayAmount = 2)
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertFalse(proceeded.await())
        assertEquals(0L, spentCents())
        assertFalse(sut.hasOpen(hash))
        verify(currencyRepo, times(1)).convertFiatToSats(any<Double>(), anyOrNull())
        verify(currencyRepo, times(1)).convertSatsToFiat(any(), anyOrNull())
    }

    @Test
    fun `lowering the threshold below an amount that rounds down to it aborts the dispatch`() = test {
        val (bolt11, hash) = testInvoice()
        whenever(currencyRepo.convertFiatToSats(5.0, USD)).thenAnswer { 5000uL }
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer { invocation ->
            val sats = invocation.getArgument<Long>(0)
            val usd = BigDecimal.valueOf(sats).movePointLeft(3)
            ConvertedAmount(
                value = usd,
                formatted = usd.toPlainString(),
                symbol = "$",
                currency = "USD",
                flag = "",
                sats = sats,
                locale = Locale.US,
            )
        }
        val proceeded = stubPayInvoiceChangingSettings {
            settingsData.value = settingsData.value.copy(quickPayAmount = 1)
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 1004u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertFalse(proceeded.await())
        assertEquals(0L, spentCents())
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `lowering the daily limit before send aborts the dispatch`() = test {
        val (bolt11, hash) = testInvoice()
        assertNotNull(sut.reserveBound("other", 1000u).getOrThrow())
        val proceeded = stubPayInvoiceChangingSettings {
            settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 1)
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertFalse(proceeded.await())
        assertEquals(500L, spentCents())
        assertFalse(sut.hasOpen(hash))
        val ledger = checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }
        assertEquals(listOf("other"), ledger.records.map { it.invoicePaymentHash })
    }

    @Test
    fun `unreadable settings before send abort the dispatch`() = test {
        val (bolt11, hash) = testInvoice()
        val proceeded = stubPayInvoiceChangingSettings {
            whenever(settingsStore.data).thenReturn(flow { throw AppError("settings unavailable") })
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertFalse(proceeded.await())
        assertEquals(0L, spentCents())
        assertFalse(sut.hasOpen(hash))
    }

    @Test
    fun `unreadable settings fall back to confirm before a fresh reserve`() = test {
        val (bolt11, _) = testInvoice()
        whenever(settingsStore.data).thenReturn(flow { throw AppError("settings unavailable") })
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `conversion failure on a fresh pay emits an error`() = test {
        val (bolt11, _) = testInvoice()
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(QuickPayConversionError()))
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<QuickPayConversionError>(error.error)
        }
        assertEquals(0L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `throwing conversion on a fresh pay emits an error and does not pay`() = test {
        val (bolt11, _) = testInvoice()
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer { throw AppError("rates unavailable") }
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertIs<AppError>(error.error)
            assertEquals(bolt11, error.paymentRequest)
        }
        assertEquals(0L, spentCents())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `disabled quickpay does not fetch an lnurl invoice`() = test {
        settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
        val request = QuickPayPayRequest.LnurlPay(data = testLnurlPayData(), amountSats = 500u)
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, request)
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        verify(lightningRepo, never()).fetchLnurlInvoice(any(), any(), anyOrNull())
        verify(lightningRepo, never()).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `reserve persists before dispatch`() = test {
        val (bolt11, _) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            assertEquals(250L, spentCents())
            assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            Result.failure(LdkError(NodeException.InvalidInvoice("done")))
        }
        val session = QuickPaySession()
        sut.attach(session)
        sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
    }

    @Test
    fun `detach before dispatch aborts and releases`() = test {
        val (bolt11, _) = testInvoice()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val proceeded = CompletableDeferred<Boolean>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            entered.complete(Unit)
            withContext(NonCancellable) {
                gate.await()
                val ok = onBeforeSend()
                proceeded.complete(ok)
                if (!ok) Result.failure(PaymentAbortedBeforeSend()) else Result.success("pid")
            }
        }
        val session = QuickPaySession()
        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            entered.await()
            sut.detach(session)
            gate.complete(Unit)
            assertEquals(false, proceeded.await())
            expectNoEvents()
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `authorization lapsing before dispatch falls back to review and releases`() = test {
        val (bolt11, _) = testInvoice()
        val proceeded = CompletableDeferred<Boolean>()
        var isUnlocked = true
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            // The wallet locks while the invoice is being prepared
            isUnlocked = false
            val ok = invocation.getArgument<suspend () -> Boolean>(3)()
            proceeded.complete(ok)
            if (!ok) Result.failure(PaymentAbortedBeforeSend()) else Result.success("pid")
        }
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(
                session,
                QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u),
                canDispatch = { isUnlocked },
            )
            assertEquals(false, proceeded.await())
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `quickpay turned off after reserve stops dispatch even if refund fails`() = test {
        val (bolt11, hash) = testInvoice()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u)
        val preparing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            preparing.complete(Unit)
            resume.await()
            val ok = invocation.getArgument<suspend () -> Boolean>(3)()
            authorized.complete(ok)
            if (ok) Result.success("pid") else Result.failure(PaymentAbortedBeforeSend())
        }
        dataStore.refundFailuresRemaining = 3
        val session = QuickPaySession()

        sut.attach(session).test {
            val payment = backgroundScope.launch { sut.payNow(session, request) }
            preparing.await()
            assertEquals(250L, spentCents())
            settingsData.value = settingsData.value.copy(isQuickPayEnabled = false)
            resume.complete(Unit)
            assertFalse(authorized.await())
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
            payment.join()
            expectNoEvents()
        }

        assertEquals(1, dataStore.refundFailuresRemaining)
        assertEquals(250L, spentCents())
        val reservation = requireNotNull(cacheStore.data.first().quickPayLedger).records.single()
        assertEquals(hash, reservation.invoicePaymentHash)
        assertNull(reservation.paymentId)
        val rescan = QuickPaySession()
        sut.attach(rescan).test {
            sut.payNow(rescan, request)
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
            expectNoEvents()
        }

        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(listOf(reservation), requireNotNull(cacheStore.data.first().quickPayLedger).records)
        assertFalse(sut.hasOpen(hash))
        assertEquals(0L, spentCents())
        assertTrue(requireNotNull(cacheStore.data.first().quickPayLedger).records.isEmpty())
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `authorization lapsing while the node send waits in its queue falls back to review`() = test {
        val (bolt11, _) = testInvoice()
        var isUnlocked = true
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            val isAuthorizedAtSubmission = invocation.getArgument<() -> Boolean>(2)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            // The wallet locks while the send waits behind a wallet sync on the node's queue.
            isUnlocked = false
            if (!isAuthorizedAtSubmission()) {
                Result.failure(AppError(ServiceError.PaymentStoppedAtSubmission()))
            } else {
                Result.success("pid")
            }
        }
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(
                session,
                QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u),
                canDispatch = { isUnlocked },
            )
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `authorization lapsing at submission falls back even if refund fails`() = test {
        val (bolt11, hash) = testInvoice()
        var isUnlocked = true
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            isUnlocked = false
            assertFalse(invocation.getArgument<() -> Boolean>(2)())
            Result.failure(AppError(ServiceError.PaymentStoppedAtSubmission()))
        }
        dataStore.refundFailuresRemaining = 2
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(
                session,
                QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u),
                canDispatch = { isUnlocked },
            )
            assertEquals(QuickPaySessionEvent.FallBackToConfirm, awaitItem())
            expectNoEvents()
        }

        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(250L, spentCents())
        val reservation = requireNotNull(cacheStore.data.first().quickPayLedger).records.single()
        assertEquals(hash, reservation.invoicePaymentHash)
        assertNull(reservation.paymentId)
        assertFalse(sut.hasOpen(hash))
        assertEquals(0L, spentCents())
        assertTrue(requireNotNull(cacheStore.data.first().quickPayLedger).records.isEmpty())
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `ambiguous failure before dispatch refunds and errors`() = test {
        val (bolt11, _) = testInvoice()
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(AppError("Cannot execute 'payInvoice'")))
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `ambiguous failure before dispatch refunds even with succeeded ldk row`() = test {
        val (bolt11, hash) = testInvoice()
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(AppError("Cannot execute 'payInvoice'")))
        paymentRows = listOf(succeededRow(hash))
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `spark refusal restores daily spend capacity after a transient refund write failure`() = test {
        settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 2)
        val existing = assertNotNull(sut.reserveBound("other", 1000u).getOrThrow())
        val (bolt11, hash) = testInvoice()
        val refusal = SparkError.SendRefused("Spark could not prepare the payment")
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(refusal))
        dataStore.refundFailuresRemaining = 1
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 1000u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertSame(refusal, error.error)
            assertEquals(bolt11, error.paymentRequest)
        }

        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(500L, spentCents())
        assertEquals(listOf(existing), requireNotNull(cacheStore.data.first().quickPayLedger).records)
        assertTrue(sut.canApply(1000u).getOrThrow())
        assertFalse(sut.hasOpen(hash))
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `spark refusal still emits an error and keeps spend reserved when the refund cannot be written`() = test {
        settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 1)
        val (bolt11, hash) = testInvoice()
        val refusal = SparkError.SendRefused("Spark could not prepare the payment")
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(refusal))
        dataStore.refundFailuresRemaining = 4
        val session = QuickPaySession()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 1000u)

        sut.attach(session).test {
            sut.payNow(session, request)
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertSame(refusal, error.error)
            assertEquals(bolt11, error.paymentRequest)
            expectNoEvents()
        }

        assertEquals(2, dataStore.refundFailuresRemaining)
        assertFalse(sut.hasOpen(hash))
        val rescan = QuickPaySession()
        sut.attach(rescan).test {
            sut.payNow(rescan, request)
            assertSame(refusal, assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
            expectNoEvents()
        }

        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(500L, spentCents())
        val record = requireNotNull(cacheStore.data.first().quickPayLedger).records.single()
        assertEquals(hash, record.invoicePaymentHash)
        assertEquals(QuickPayRecordPhase.SUBMITTING, record.phase)
        assertNull(record.paymentId)
        assertNull(sut.reserveBound("other", 1000u).getOrThrow())
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `rescan after storage recovers from a spark refusal pays the invoice`() = test {
        val (bolt11, hash) = testInvoice()
        val request = QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u)
        val refusal = AppError(SparkError.SendRefused("Spark could not prepare the payment"))
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(refusal))
        dataStore.refundFailuresRemaining = 2
        val first = QuickPaySession()

        sut.attach(first).test {
            sut.payNow(first, request)
            assertSame(refusal, assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
        }
        assertEquals(0, dataStore.refundFailuresRemaining)
        val refused = requireNotNull(cacheStore.data.first().quickPayLedger).records.single()
        paymentRows = listOf(succeededRow(hash))
        sut.reconcileAgainstLdk()
        assertFalse(sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true).wasQuickPay)
        assertEquals(listOf(refused), requireNotNull(cacheStore.data.first().quickPayLedger).records)
        paymentRows = null

        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            Result.success("pid")
        }
        val retry = QuickPaySession()

        sut.attach(retry).test {
            backgroundScope.launch { sut.payNow(retry, request) }
            runCurrent()
            val reserved = requireNotNull(cacheStore.data.first().quickPayLedger).records.single()
            assertNotEquals(refused.id, reserved.id)
            assertEquals("pid", reserved.paymentId)
            val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
            assertTrue(outcome.wasQuickPay)
            assertEquals(hash, assertIs<QuickPaySessionEvent.Success>(awaitItem()).paymentHash)
        }

        assertEquals(250L, spentCents())
        verify(lightningRepo, times(2)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `pre-dispatch rejection refunds after dispatch`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.InvalidInvoice("bad"))
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPayPaymentFailedError>(assertIs<QuickPaySessionEvent.Error>(awaitItem()).error)
        }
        assertEquals(0L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    @Test
    fun `marked spark refusal reports failure even when its refund write fails`() = test {
        settingsData.value = settingsData.value.copy(quickPayDailyLimitMultiplier = 1)
        val (bolt11, hash) = testInvoice()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            Result.failure(SparkError.SendRefused("Spark is not connected"))
        }
        dataStore.refundFailuresRemaining = 2
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 1000u))
            val error = assertIs<QuickPaySessionEvent.Error>(awaitItem())
            assertEquals(hash, assertIs<QuickPayPaymentFailedError>(error.error).paymentHash)
            assertEquals(bolt11, error.paymentRequest)
            expectNoEvents()
        }

        assertEquals(0, dataStore.refundFailuresRemaining)
        assertEquals(500L, spentCents())
        assertTrue(sut.canApply(1000u).getOrThrow())
        assertEquals(0L, spentCents())
        assertTrue(requireNotNull(cacheStore.data.first().quickPayLedger).records.isEmpty())
        verify(pendingPaymentRepo, never()).track(any())
    }

    @Test
    fun `a refused refund cannot release a replacement reservation for the same invoice`() = test {
        val (bolt11, hash) = testInvoice()
        whenever(lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(SparkError.SendRefused("Spark could not prepare the payment")))
        dataStore.refundFailuresRemaining = 2
        val session = QuickPaySession()

        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Error>(awaitItem())
        }

        val ledger = requireNotNull(cacheStore.data.first().quickPayLedger)
        val replacement = ledger.records.single().copy(
            id = "replacement",
            paymentId = "replacement-pid",
            phase = QuickPayRecordPhase.SUBMITTED,
        )
        cacheStore.update { it.copy(quickPayLedger = ledger.copy(records = listOf(replacement))) }

        assertTrue(sut.hasOpen(hash))
        val rescan = QuickPaySession()
        sut.attach(rescan).test {
            sut.payNow(rescan, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertEquals(hash, assertIs<QuickPaySessionEvent.Pending>(awaitItem()).paymentHash)
        }
        assertEquals(250L, spentCents())
        assertEquals(listOf(replacement), requireNotNull(cacheStore.data.first().quickPayLedger).records)
        verify(lightningRepo, times(1)).payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `null payment rows mutate nothing on duplicate`() = test {
        val (bolt11, _) = testInvoice()
        stubPayInvoiceFailure(NodeException.DuplicatePayment("dup"))
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
    }

    @Test
    fun `reconcile during live dispatched op does not steal completion`() = test {
        val (bolt11, hash) = testInvoice()
        val dispatched = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Result<String>>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            hold.await()
        }
        val session = QuickPaySession()

        sut.attach(session).test {
            backgroundScope.launch {
                sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            }
            dispatched.await()
            paymentRows = listOf(succeededRow(hash))
            sut.reconcileAgainstLdk()
            assertEquals(250L, spentCents())
            assertEquals(1, cacheStore.data.first().quickPayLedger!!.records.size)
            hold.complete(Result.success("pid"))
            val outcome = sut.signalCompletion(paymentId = "pid", paymentHash = hash, success = true)
            assertEquals(QuickPayCompletionKind.SETTLED_SUCCESS, outcome.kind)
            assertTrue(outcome.wasQuickPay)
            assertIs<QuickPaySessionEvent.Success>(awaitItem())
        }
        assertEquals(250L, spentCents())
        assertTrue(cacheStore.data.first().quickPayLedger!!.records.isEmpty())
    }

    private suspend fun spentCents(): Long =
        cacheStore.data.first().quickPayLedger?.spentCents ?: 0L

    private suspend fun markSubmitted(invoiceHash: String, paymentId: String) {
        cacheStore.update { data ->
            val ledger = requireNotNull(data.quickPayLedger)
            val index = ledger.records.indexOfFirst { it.invoicePaymentHash == invoiceHash }
            val record = ledger.records[index].copy(
                paymentId = paymentId,
                phase = QuickPayRecordPhase.SUBMITTED,
            )
            val next = ledger.copy(records = ledger.records.toMutableList().also { it[index] = record })
            data.copy(quickPayLedger = next)
        }
    }

    /** Has the wallet accept the next send once it is [prepared]. Returns what completes once it went out. */
    private suspend fun stubAcceptedSend(prepared: suspend () -> Unit = {}): CompletableDeferred<Unit> {
        val dispatched = CompletableDeferred<Unit>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            prepared()
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            dispatched.complete(Unit)
            Result.success("pid")
        }
        return dispatched
    }

    /** Pays [bolt11] on [sut] with a send that ends in an error while nothing tells how the payment ended. */
    private suspend fun leavePending(sut: QuickPayRepo, bolt11: String) {
        stubPayInvoiceFailure(NodeException.PersistenceFailed("io"))
        paymentRows = null
        val session = QuickPaySession()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            assertIs<QuickPaySessionEvent.Pending>(expectMostRecentItem())
        }
    }

    private fun stubToldPaid(hash: String, isLate: Boolean = false) {
        val paid = Event.PaymentSuccessful(hash, hash, null, 3_000uL)
        whenever(lightningRepo.toldSparkSuccess(hash)).run { if (isLate) thenReturn(null, paid) else thenReturn(paid) }
    }

    /**
     * What a new screen of the invoice shows when Spark tells it as paid while [rows] are read, or, if [isToldLate],
     * right after [rows] were first gone by.
     */
    private suspend fun shownWhenToldPaidDuringLookup(
        bolt11: String,
        hash: String,
        rows: List<QuickPayReconcileRow>?,
        isToldLate: Boolean = false,
    ): QuickPaySessionEvent {
        whenever(lightningRepo.toldSparkSuccess(hash)).thenReturn(null)
        val sut = repo(
            paymentLookup = QuickPayPaymentLookup {
                stubToldPaid(hash, isLate = isToldLate)
                rows
            },
        )
        val session = QuickPaySession()
        val shown = CompletableDeferred<QuickPaySessionEvent>()
        sut.attach(session).test {
            sut.payNow(session, QuickPayPayRequest.Bolt11(bolt11 = bolt11, amountSats = 500u))
            shown.complete(awaitItem())
        }
        return shown.await()
    }

    private suspend fun stubPayInvoiceFailure(error: NodeException) {
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            if (!onBeforeSend()) return@doSuspendableAnswer Result.failure(PaymentAbortedBeforeSend())
            Result.failure(LdkError(error))
        }
    }

    /**
     * Has the next send end in [error] once it was authorized and [onAuthorized] ran, with its invoice listed as paid:
     * by an earlier Spark send if [isEarlier], else by a send that Spark was given since.
     */
    private fun stubPaidAfterFailedSend(
        error: Throwable,
        isEarlier: Boolean,
        onAuthorized: suspend () -> Unit = {},
    ) {
        paymentRows = listOf(succeededRow(TEST_HASH))
        whenever(lightningRepo.sparkSendMark()).thenReturn(7L)
        whenever(lightningRepo.isPaidByEarlierSparkSend(TEST_HASH, 7L)).thenReturn(isEarlier)
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            assertTrue(invocation.getArgument<suspend () -> Boolean>(3)())
            onAuthorized()
            Result.failure(error)
        }
    }

    private fun stubPayInvoiceChangingSettings(change: () -> Unit): CompletableDeferred<Boolean> {
        val proceeded = CompletableDeferred<Boolean>()
        whenever {
            lightningRepo.payInvoiceAuthorizedAtSubmission(any(), anyOrNull(), any(), any())
        }.doSuspendableAnswer { invocation ->
            val onBeforeSend = invocation.getArgument<suspend () -> Boolean>(3)
            val records = checkNotNull(cacheStore.data.first().quickPayLedger) { "ledger missing" }.records
            assertEquals(1, records.count { it.invoicePaymentHash == TEST_HASH })
            change()
            val ok = onBeforeSend()
            proceeded.complete(ok)
            if (!ok) Result.failure(PaymentAbortedBeforeSend()) else Result.success("pid")
        }
        return proceeded
    }

    private fun testLnurlPayData() = LnurlPayData(
        uri = "lnurl",
        callback = "https://example.com/pay",
        minSendable = 1_000u,
        maxSendable = 100_000_000u,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    private fun pendingRow(hash: String) = QuickPayReconcileRow(
        paymentId = "pid",
        invoicePaymentHash = hash,
        isOutboundBolt11 = true,
        status = QuickPayReconcileRow.Status.PENDING,
    )

    private fun succeededRow(hash: String) = QuickPayReconcileRow(
        paymentId = "pid",
        invoicePaymentHash = hash,
        isOutboundBolt11 = true,
        status = QuickPayReconcileRow.Status.SUCCEEDED,
    )

    private fun failedRow(hash: String) = QuickPayReconcileRow(
        paymentId = "pid",
        invoicePaymentHash = hash,
        isOutboundBolt11 = true,
        status = QuickPayReconcileRow.Status.FAILED,
    )

    private fun testInvoice(): Pair<String, String> = TEST_BOLT11 to TEST_HASH

    private fun stubSettingsUpdate() {
        whenever { settingsStore.update(any()) }.thenAnswer {
            settingsData.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settingsData.value)
            Unit
        }
    }

    private fun holdSettingsUpdates(): CompletableDeferred<Unit> {
        val release = CompletableDeferred<Unit>()
        whenever { settingsStore.update(any()) }.doSuspendableAnswer {
            release.await()
            settingsData.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settingsData.value)
            Unit
        }
        return release
    }

    private fun pinSettings(
        isBiometricEnabled: Boolean = false,
        isQuickPayEnabled: Boolean = true,
        quickPayAmount: Int = 5,
    ) = SettingsData(
        isPinEnabled = true,
        isPinForPaymentsEnabled = true,
        isBiometricEnabled = isBiometricEnabled,
        isQuickPayEnabled = isQuickPayEnabled,
        quickPayAmount = quickPayAmount,
        quickPayDailyLimitMultiplier = 5,
    )

    private fun repo(
        pendingPaymentRepo: PendingPaymentRepo = this.pendingPaymentRepo,
        paymentLookup: QuickPayPaymentLookup = object : QuickPayPaymentLookup {
            override suspend fun rows() =
                paymentRows ?: lightningRepo.listPaymentsOrNull()?.map { QuickPayReconcileRow(it) }

            override suspend fun listing(paymentHashes: Set<String>) =
                QuickPayListing(rows().orEmpty(), unread = if (isSendKept) paymentHashes else emptySet())
        },
    ): QuickPayRepo {
        return QuickPayRepo(
            cacheStore = cacheStore,
            settingsStore = settingsStore,
            currencyRepo = currencyRepo,
            lightningRepo = lightningRepo,
            pendingPaymentRepo = pendingPaymentRepo,
            invoiceParser = QuickPayInvoiceParser { bolt11 ->
                mapOf(TEST_BOLT11 to TEST_HASH, NEXT_BOLT11 to NEXT_HASH)[bolt11]
            },
            paymentLookup = paymentLookup,
            ioDispatcher = testDispatcher,
            clock = clock,
            watchGuards = watchGuards,
        )
    }

    private fun stubZeroCentConversion(dustSats: Long) {
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer { invocation ->
            val sats = invocation.getArgument<Long>(0)
            val usd = if (sats == dustSats) 0.004 else 5.0 * sats.toDouble() / 1000.0
            ConvertedAmount(
                value = BigDecimal.valueOf(usd),
                formatted = usd.toString(),
                symbol = "$",
                currency = "USD",
                flag = "",
                sats = sats,
                locale = Locale.US,
            )
        }
    }

    private class RefundFailingDataStore(
        private val delegate: DataStore<AppCacheData>,
    ) : DataStore<AppCacheData> by delegate {
        var refundFailuresRemaining = 0

        /** Holds each read back that begins while it is set. */
        var heldRead: CompletableDeferred<Unit>? = null

        override val data: Flow<AppCacheData> = delegate.data.onStart { heldRead?.await() }

        override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData =
            delegate.updateData { current ->
                val next = transform(current)
                if (refundFailuresRemaining > 0 &&
                    current.quickPayLedger?.records?.any { it.invoicePaymentHash == TEST_HASH } == true &&
                    next.quickPayLedger?.records?.none { it.invoicePaymentHash == TEST_HASH } == true
                ) {
                    refundFailuresRemaining--
                    throw IOException("QuickPay refund write failed")
                }
                next
            }
    }
}

private class MutableClock(var instant: Instant) : Clock {
    override fun now(): Instant = instant
}
