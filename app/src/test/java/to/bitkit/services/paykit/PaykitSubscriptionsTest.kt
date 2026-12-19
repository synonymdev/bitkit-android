package to.bitkit.services.paykit

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.PeriodView
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.stubbing.Answer
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSubscriptionsTest {
    companion object {
        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"
        private const val DAY = 86_400_000uL
        private const val START = 864_000_000uL
    }

    private val recurrence =
        Recurrence(every = 1uL, unit = RecurrenceUnit.DAY, anchor = START, startsAt = START, endsAt = null)

    private fun day(index: ULong) = BillingPeriod(START + index * DAY, START + (index + 1uL) * DAY)

    @Test
    fun `the next period is the first one after now that isn't paid`() = withDays {
        val now = (START + DAY + DAY / 2uL).toLong()

        assertEquals(day(0uL), PaykitBillingPeriods.next(recurrence, emptyList(), 0L))
        assertEquals(day(2uL), PaykitBillingPeriods.next(recurrence, emptyList(), now))
        assertEquals(day(4uL), PaykitBillingPeriods.next(recurrence, listOf(day(2uL), day(3uL)), now))
    }

    @Test
    fun `a period that doesn't move forward ends the search`() = withDays(stuckAt = day(2uL)) {
        val now = (START + DAY + DAY / 2uL).toLong()

        assertNull(PaykitBillingPeriods.next(recurrence, listOf(day(2uL)), now))
    }

    @Test
    fun `a running subscription is reminded at its next unpaid period`() = withDays {
        val running = incoming(RecurringRequestStatus.SUBSCRIBED, paid = listOf(day(0uL)), nowMs = START.toLong())
        val open = incoming(RecurringRequestStatus.OPEN, paid = emptyList(), nowMs = START.toLong())

        val reminders = PaykitSubscriptionReminders.reminders(listOf(running, open), START.toLong())

        assertEquals(listOf(day(1uL).startsAt.toLong()), reminders.map { it.atMs })
    }

    @Test
    fun `a recurring request is payable for its current unpaid period`() = withDays {
        val now = (START + DAY / 2uL).toLong()

        val open = incoming(RecurringRequestStatus.OPEN, paid = emptyList(), nowMs = now)
        val paid = incoming(RecurringRequestStatus.SUBSCRIBED, paid = listOf(day(0uL)), nowMs = now)

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, open.status)
        assertEquals(day(0uL), open.period)
        assertEquals(false, open.isSubscribed)
        assertNull(open.nextPeriod)
        assertEquals(PaykitIncomingRequest.Status.PAID, paid.status)
        assertNull(paid.period)
        assertEquals(day(1uL), paid.nextPeriod)
    }

    @Test
    fun `only an open proposal shows its expiry`() = withDays {
        val expiresAt = START + DAY

        val open = incoming(RecurringRequestStatus.OPEN, emptyList(), START.toLong(), proposalExpiresAt = expiresAt)
        val running = incoming(
            RecurringRequestStatus.SUBSCRIBED,
            emptyList(),
            START.toLong(),
            proposalExpiresAt = expiresAt,
        )

        assertEquals(expiresAt.toLong(), open.expiresAtMs)
        assertNull(running.expiresAtMs)
    }

    private val settings = MutableStateFlow(SettingsData(notificationsGranted = true))
    private val workManager = mock<WorkManager>()
    private var paykitEnabled: Flow<Boolean> = flowOf(true)
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn settings
        on { isPaykitEnabled } doAnswer { paykitEnabled }
    }
    private val reminders = PaykitSubscriptionReminders(
        settingsStore = settingsStore,
        workManager = { workManager },
        areNotificationsEnabled = { true },
        arePaymentsAvailable = true,
    )

    @Test
    fun `scheduling replaces the reminders with one unique work per running subscription`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())

            reminders.schedule(listOf(running), START.toLong())

            val work = argumentCaptor<OneTimeWorkRequest>()
            val order = inOrder(workManager)
            order.verify(workManager).cancelAllWorkByTag(PaykitSubscriptionReminders.WORK_TAG)
            order.verify(workManager).enqueueUniqueWork(
                eq("paykit-subscription-${running.key}"),
                eq(ExistingWorkPolicy.REPLACE),
                work.capture(),
            )
            val dueAt = PaykitSubscriptionReminders.reminders(listOf(running), START.toLong()).single().atMs
            assertEquals(dueAt, work.firstValue.workSpec.input.getLong(PaykitSubscriptionReminders.KEY_DUE_AT, 0L))
        }
    }

    @Test
    fun `nothing is scheduled while Bitkit's notifications are off`() = withDays {
        runTest {
            settings.value = SettingsData(notificationsGranted = false)

            reminders.schedule(listOf(incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())))

            verify(workManager, never()).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `a removal during a schedule leaves nothing enqueued after it`() = withDays {
        runTest {
            paykitEnabled = flow {
                reminders.removeAll()
                emit(true)
            }

            reminders.schedule(listOf(incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())))

            verify(workManager, never()).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `a removal while the requests are read schedules nothing from them`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())

            reminders.reschedule {
                reminders.removeAll()
                listOf(running)
            }

            verify(workManager, never()).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `a newer reschedule waits for an older read and replaces its reminders`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val older = launch {
                reminders.reschedule {
                    reading.complete(Unit)
                    release.await()
                    listOf(running)
                }
            }
            reading.await()
            val newer = launch { reminders.reschedule { emptyList() } }
            runCurrent()
            release.complete(Unit)
            older.join()
            newer.join()

            inOrder(workManager) {
                verify(workManager).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
                verify(workManager).cancelAllWorkByTag(any())
            }
        }
    }

    @Test
    fun `turning notifications off removes the reminders and on schedules them again, past a failure`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())
            var reads = 0
            val job = launch {
                reminders.followNotifications {
                    if (++reads == 1) throw PaykitWalletClosedError()
                    listOf(running)
                }
            }
            runCurrent()

            settings.value = SettingsData(notificationsGranted = false)
            runCurrent()
            verify(workManager).cancelAllWorkByTag(PaykitSubscriptionReminders.WORK_TAG)

            settings.value = SettingsData(notificationsGranted = true)
            runCurrent()
            settings.value = SettingsData(notificationsGranted = false)
            runCurrent()
            settings.value = SettingsData(notificationsGranted = true)
            runCurrent()

            assertEquals(2, reads)
            verify(workManager).enqueueUniqueWork(
                any<String>(),
                eq(ExistingWorkPolicy.REPLACE),
                any<OneTimeWorkRequest>(),
            )
            job.cancel()
        }
    }

    private fun incoming(
        status: RecurringRequestStatus,
        paid: List<BillingPeriod>,
        nowMs: Long,
        proposalExpiresAt: ULong? = null,
    ) =
        PaykitIncomingRequest.from(
            RecurringRequest(
                id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                record = ByteArray(0),
                amount = PaykitBitcoin.amount(1_000uL),
                paymentReference = "",
                label = "Gym",
                proposalExpiresAtMs = proposalExpiresAt,
                status = status,
                held = null,
                manualOnly = true,
                divergent = false,
                receipt = null,
                recurrence = recurrence,
                periods = paid.map { PeriodView(ByteArray(0), it, emptyList(), true, false, null) },
            ),
            payee = "payee",
            nowMs = nowMs,
        )

    /** Paykit's `billingPeriodAt` as whole days from [START]; [stuckAt] answers itself again for its end. */
    private fun withDays(stuckAt: BillingPeriod? = null, block: () -> Unit) {
        val answer = Answer<Any?> { call ->
            if (!call.method.name.startsWith("billingPeriodAt")) return@Answer null
            val atMs = (call.arguments[1] as Long).toULong()
            when {
                stuckAt != null && atMs == stuckAt.endsAt -> stuckAt
                atMs < START -> null
                else -> day((atMs - START) / DAY)
            }
        }
        mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer).use { block() }
    }
}
